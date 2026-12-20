use anyhow::Result;
use serde::Serialize;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;
use tokio::net::TcpListener;
use tokio::sync::{mpsc, Notify};

use crate::api::run_api_server;
use crate::blind::VaultKey;
use crate::crypto::DeviceIdentity;
use crate::mdns::{run_mdns_service, DiscoveredPeer, LocalAdvertiseInfo};
use crate::scanner::{scan_folder, scan_folder_with_progress};
use crate::state::{now_ms, StateDb, TrustedPeer};
use crate::sync::{
    handle_incoming_session_with_options, new_progress_handle, sync_with_peer_with_options,
    PeerLockMap, ProgressHandle, SessionSummary, SyncSessionOptions, TransferProgress,
};
use crate::watcher::spawn_folder_watcher;
use crate::wifi_direct::WifiDirectManager;
use crate::{DEFAULT_VAULT_ID, DISCOVERABLE_WINDOW_SECS, PAIRING_WINDOW_SECS};

#[derive(Debug, Clone, Serialize)]
pub struct SyncHealth {
    pub state: String, // "unpaired" | "idle" | "syncing" | "pending" | "synced"
    pub synced_peers: usize,
    pub total_peers: usize,
    pub pending_paths: Vec<String>,
    pub last_sync_ms: i64,
}

pub struct DaemonHandle {
    pub identity: Arc<DeviceIdentity>,
    pub device_name: String,
    pub sync_port: u16,
    pub api_port: u16,
    pub api_token: String,
    pub blind_anchor: bool,
    pub vault_key: Arc<RwLock<Option<VaultKey>>>,
    pub vault_key_path: PathBuf,
    pub db: StateDb,
    pub discovered: Arc<RwLock<HashMap<String, DiscoveredPeer>>>,
    pub wifi_direct: WifiDirectManager,
    pub progress: ProgressHandle,
    pub cancel_flag: Arc<AtomicBool>,
    cancel_notify: Arc<Notify>,
    peer_locks: Arc<PeerLockMap>,
    fs_commit_lock: Arc<std::sync::Mutex<()>>,
    last_scan_ms: AtomicI64,
    active_sessions: Arc<RwLock<HashMap<u64, ProgressHandle>>>,
    next_session_id: AtomicU64,
    relay_tx: RwLock<Option<mpsc::UnboundedSender<()>>>,
    local_rev: AtomicU64,
    peer_synced_rev: RwLock<HashMap<String, u64>>,
    pending_paths: RwLock<HashMap<String, u64>>,
    last_sync_ok_ms: AtomicI64,
    pairing_until_ms: AtomicI64,
    discoverable_until_ms: AtomicI64,
    always_discoverable: AtomicBool,
}

struct SessionProgressGuard {
    id: u64,
    handle: ProgressHandle,
    sessions: Arc<RwLock<HashMap<u64, ProgressHandle>>>,
}

impl SessionProgressGuard {
    fn handle(&self) -> ProgressHandle {
        self.handle.clone()
    }
}

impl Drop for SessionProgressGuard {
    fn drop(&mut self) {
        if let Ok(mut map) = self.sessions.write() {
            map.remove(&self.id);
        }
    }
}

pub fn default_vault_dir() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
    PathBuf::from(home).join("Valise")
}

/// Loads or creates a 256-bit random hex bearer token with strict 0600 permissions for the local
/// loopback control API so unauthenticated browser tabs or other local users cannot invoke it.
pub fn load_or_generate_api_token(path: &std::path::Path) -> Result<String> {
    if let Ok(existing) = std::fs::read_to_string(path) {
        let trimmed = existing.trim().to_string();
        if trimmed.len() >= 32 && trimmed.chars().all(|c| c.is_ascii_hexdigit()) {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
            }
            return Ok(trimmed);
        }
    }

    use ring::rand::{SecureRandom, SystemRandom};
    let rng = SystemRandom::new();
    let mut raw = [0u8; 32];
    rng.fill(&mut raw)
        .map_err(|_| anyhow::anyhow!("CSPRNG failure generating API token"))?;
    let token = hex::encode(raw);

    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("token.tmp");
    #[cfg(unix)]
    {
        use std::io::Write;
        use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
        let mut f = std::fs::OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .mode(0o600)
            .open(&tmp)?;
        f.write_all(token.as_bytes())?;
        f.write_all(b"\n")?;
        f.sync_all()?;
        let _ = std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o600));
    }
    #[cfg(not(unix))]
    {
        std::fs::write(&tmp, format!("{token}\n"))?;
    }
    std::fs::rename(&tmp, path)?;
    Ok(token)
}

impl DaemonHandle {
    pub fn new(
        data_dir: &PathBuf,
        device_name: String,
        sync_port: u16,
        api_port: u16,
    ) -> Result<Arc<Self>> {
        Self::new_with_mode(data_dir, device_name, sync_port, api_port, false)
    }

    pub fn new_with_mode(
        data_dir: &PathBuf,
        device_name: String,
        sync_port: u16,
        api_port: u16,
        blind_anchor: bool,
    ) -> Result<Arc<Self>> {
        std::fs::create_dir_all(data_dir)?;
        let id_path = data_dir.join("identity.key");
        let identity = Arc::new(DeviceIdentity::load_or_generate(&id_path)?);
        let api_token = load_or_generate_api_token(&data_dir.join("api.token"))?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&id_path, std::fs::Permissions::from_mode(0o600));
        }
        let vault_key_path = data_dir.join("vault.key");
        let vault_key = if blind_anchor {
            // Zero-Knowledge Blind Anchor NEVER creates, loads, or stores a VaultKey!
            None
        } else {
            Some(VaultKey::load_or_generate(&vault_key_path)?)
        };
        let db = StateDb::open(&data_dir.join("state.db"))?;

        // Zero-setup unified Drive: ensure default "vault" folder exists automatically
        if db.list_folders()?.is_empty() {
            let vdir = default_vault_dir();
            let _ = std::fs::create_dir_all(&vdir);
            let abs = std::fs::canonicalize(&vdir).unwrap_or(vdir);
            let _ = db.upsert_folder(
                DEFAULT_VAULT_ID,
                "Vault",
                abs.to_string_lossy().as_ref(),
                true,
                "send_receive",
            );
        }

        Ok(Arc::new(Self {
            identity,
            device_name,
            sync_port,
            api_port,
            api_token,
            blind_anchor,
            vault_key: Arc::new(RwLock::new(vault_key)),
            vault_key_path,
            db,
            discovered: Arc::new(RwLock::new(HashMap::new())),
            wifi_direct: WifiDirectManager::new(sync_port),
            progress: new_progress_handle(),
            cancel_flag: Arc::new(AtomicBool::new(false)),
            cancel_notify: Arc::new(Notify::new()),
            peer_locks: PeerLockMap::new(),
            fs_commit_lock: Arc::new(std::sync::Mutex::new(())),
            last_scan_ms: AtomicI64::new(0),
            active_sessions: Arc::new(RwLock::new(HashMap::new())),
            next_session_id: AtomicU64::new(1),
            relay_tx: RwLock::new(None),
            local_rev: AtomicU64::new(0),
            peer_synced_rev: RwLock::new(HashMap::new()),
            pending_paths: RwLock::new(HashMap::new()),
            last_sync_ok_ms: AtomicI64::new(0),
            pairing_until_ms: AtomicI64::new(0),
            discoverable_until_ms: AtomicI64::new(0),
            always_discoverable: AtomicBool::new(false),
        }))
    }

    fn begin_session_progress(&self) -> SessionProgressGuard {
        let id = self.next_session_id.fetch_add(1, Ordering::SeqCst);
        let handle = new_progress_handle();
        if let Ok(mut map) = self.active_sessions.write() {
            map.insert(id, handle.clone());
        }
        SessionProgressGuard {
            id,
            handle,
            sessions: self.active_sessions.clone(),
        }
    }

    pub fn reset_cancel(&self) {
        self.cancel_flag.store(false, Ordering::SeqCst);
    }

    pub fn cancel_active(&self) {
        self.cancel_flag.store(true, Ordering::SeqCst);
        self.cancel_notify.notify_waiters();
        if let Ok(mut w) = self.progress.write() {
            *w = TransferProgress {
                active: false,
                phase: "idle".into(),
                ..Default::default()
            };
        }
        if let Ok(map) = self.active_sessions.read() {
            for h in map.values() {
                if let Ok(mut w) = h.write() {
                    *w = TransferProgress {
                        active: false,
                        phase: "idle".into(),
                        ..Default::default()
                    };
                }
            }
        }
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancel_flag.load(Ordering::SeqCst)
    }

    pub fn trigger_mesh_relay(&self) {
        if let Ok(guard) = self.relay_tx.read() {
            if let Some(ref tx) = *guard {
                let _ = tx.send(());
            }
        }
    }

    fn note_local_changes(&self, changed_paths: &[String], had_deletes: bool) {
        if changed_paths.is_empty() && !had_deletes {
            return;
        }
        let trusted_count = self.db.list_trusted_peers().map(|v| v.len()).unwrap_or(0);
        if trusted_count == 0 {
            return;
        }
        let rev = self.local_rev.fetch_add(1, Ordering::SeqCst) + 1;
        if let Ok(mut map) = self.pending_paths.write() {
            for rel in changed_paths {
                let clean = rel.trim_matches('/');
                if clean.is_empty() {
                    continue;
                }
                map.insert(clean.to_string(), rev);
                // Mark ancestor folders pending too so root view reflects nested uploads
                let mut cur = clean;
                while let Some((parent, _)) = cur.rsplit_once('/') {
                    if parent.is_empty() {
                        break;
                    }
                    map.insert(parent.to_string(), rev);
                    cur = parent;
                }
            }
        }
    }

    fn note_peer_synced(&self, summary: &SessionSummary) {
        if !summary.trusted {
            return;
        }
        let trusted = self.db.list_trusted_peers().unwrap_or_default();
        let target_rev = if (summary.files_pulled > 0 || summary.files_deleted > 0) && trusted.len() > 1 {
            self.local_rev.fetch_add(1, Ordering::SeqCst) + 1
        } else {
            self.local_rev.load(Ordering::SeqCst)
        };
        if let Ok(mut revs) = self.peer_synced_rev.write() {
            revs.insert(summary.peer_id.clone(), target_rev);
            let min_rev = if trusted.is_empty() {
                target_rev
            } else {
                trusted
                    .iter()
                    .map(|p| revs.get(&p.device_id).copied().unwrap_or(0))
                    .min()
                    .unwrap_or(0)
            };
            let all_synced = !trusted.is_empty()
                && trusted
                    .iter()
                    .all(|p| revs.get(&p.device_id).copied().map(|r| r >= target_rev).unwrap_or(false));
            if let Ok(mut pending) = self.pending_paths.write() {
                if all_synced {
                    pending.clear();
                } else {
                    pending.retain(|_, r| *r > min_rev);
                }
            }
        }
        self.last_sync_ok_ms.store(now_ms(), Ordering::SeqCst);
    }

    pub fn sync_health(&self) -> SyncHealth {
        let trusted = self.db.list_trusted_peers().unwrap_or_default();
        let total_peers = trusted.len();
        let last_sync_ms = self.last_sync_ok_ms.load(Ordering::SeqCst);
        if total_peers == 0 {
            return SyncHealth {
                state: "unpaired".into(),
                synced_peers: 0,
                total_peers: 0,
                pending_paths: Vec::new(),
                last_sync_ms,
            };
        }

        let local_rev = self.local_rev.load(Ordering::SeqCst);
        let synced_peers = self
            .peer_synced_rev
            .read()
            .map(|revs| {
                trusted
                    .iter()
                    .filter(|p| {
                        revs.get(&p.device_id)
                            .copied()
                            .map(|r| r >= local_rev)
                            .unwrap_or(false)
                    })
                    .count()
            })
            .unwrap_or(0);

        let mut pending_paths: Vec<String> = self
            .pending_paths
            .read()
            .map(|m| m.keys().cloned().collect())
            .unwrap_or_default();
        pending_paths.sort();

        let actively_syncing = self.current_progress().active;
        let state = if actively_syncing {
            "syncing"
        } else if local_rev > 0 && synced_peers < total_peers {
            "pending"
        } else if synced_peers == total_peers && last_sync_ms > 0 {
            "synced"
        } else {
            "idle"
        };

        SyncHealth {
            state: state.into(),
            synced_peers,
            total_peers,
            pending_paths,
            last_sync_ms,
        }
    }

    fn resolve_peer_addr(
        &self,
        peer: &TrustedPeer,
        discovered_map: &HashMap<String, DiscoveredPeer>,
    ) -> Option<String> {
        if let Some(d) = discovered_map.get(&peer.device_id) {
            return Some(format!("{}:{}", d.ip, d.port));
        }
        peer.last_addr.as_deref().and_then(|raw| {
            let trimmed = raw.trim().trim_start_matches('/');
            if trimmed.is_empty() || trimmed == "unknown" {
                return None;
            }
            if let Some((ip, port_str)) = trimmed.rsplit_once(':') {
                let port = port_str.parse::<u16>().unwrap_or(self.sync_port);
                if ip.is_empty() {
                    None
                } else {
                    Some(format!("{ip}:{port}"))
                }
            } else {
                Some(format!("{trimmed}:{}", self.sync_port))
            }
        })
    }

    pub fn is_discoverable(&self) -> bool {
        self.always_discoverable.load(Ordering::SeqCst)
            || self.discoverable_until_ms.load(Ordering::SeqCst) > now_ms()
            || self.wifi_direct.status().active
    }

    pub fn discoverable_expires_in_secs(&self) -> u64 {
        if self.always_discoverable.load(Ordering::SeqCst) {
            return 0;
        }
        let rem = self.discoverable_until_ms.load(Ordering::SeqCst) - now_ms();
        if rem > 0 {
            (rem / 1000) as u64
        } else {
            0
        }
    }

    pub fn set_discoverable(&self, enabled: bool) {
        if enabled {
            self.discoverable_until_ms.store(
                now_ms() + (DISCOVERABLE_WINDOW_SECS as i64 * 1000),
                Ordering::SeqCst,
            );
        } else {
            self.always_discoverable.store(false, Ordering::SeqCst);
            self.discoverable_until_ms.store(0, Ordering::SeqCst);
        }
    }

    pub fn set_always_discoverable(&self, always: bool) {
        self.always_discoverable.store(always, Ordering::SeqCst);
    }

    pub fn primary_vault_root(&self) -> PathBuf {
        if let Ok(Some(f)) = self.db.get_folder(DEFAULT_VAULT_ID) {
            return PathBuf::from(f.local_path);
        }
        if let Ok(folders) = self.db.list_folders() {
            if let Some(first) = folders.into_iter().next() {
                return PathBuf::from(first.local_path);
            }
        }
        default_vault_dir()
    }

    pub fn is_pairing_open(&self) -> bool {
        let until = self.pairing_until_ms.load(Ordering::SeqCst);
        until > now_ms()
    }

    pub fn pairing_expires_in_secs(&self) -> u64 {
        let rem = self.pairing_until_ms.load(Ordering::SeqCst) - now_ms();
        if rem > 0 {
            (rem / 1000) as u64
        } else {
            0
        }
    }

    pub fn set_pairing_open(&self, open: bool) {
        if open {
            self.pairing_until_ms.store(
                now_ms() + (PAIRING_WINDOW_SECS as i64 * 1000),
                Ordering::SeqCst,
            );
        } else {
            self.pairing_until_ms.store(0, Ordering::SeqCst);
        }
    }

    pub fn current_progress(&self) -> TransferProgress {
        if let Ok(p) = self.progress.read() {
            if p.active {
                return p.clone();
            }
        }
        if let Ok(map) = self.active_sessions.read() {
            let mut best: Option<TransferProgress> = None;
            for h in map.values() {
                if let Ok(p) = h.read() {
                    if !p.active {
                        continue;
                    }
                    let replace = match &best {
                        None => true,
                        Some(cur) => {
                            (p.bytes_total > 0 && cur.bytes_total == 0)
                                || (p.bytes_total > cur.bytes_total)
                                || (p.bytes_total == cur.bytes_total && p.bytes_done > cur.bytes_done)
                        }
                    };
                    if replace {
                        best = Some(p.clone());
                    }
                }
            }
            if let Some(p) = best {
                return p;
            }
        }
        TransferProgress {
            active: false,
            phase: "idle".into(),
            ..Default::default()
        }
    }

    pub fn add_folder(
        &self,
        folder_id: &str,
        label: &str,
        local_path: &str,
        sync_mode: &str,
    ) -> Result<()> {
        let p = PathBuf::from(local_path);
        std::fs::create_dir_all(&p)?;
        let abs = std::fs::canonicalize(&p).unwrap_or(p);
        self.db.upsert_folder(
            folder_id,
            label,
            abs.to_string_lossy().as_ref(),
            true,
            sync_mode,
        )?;
        if let Some(f) = self.db.get_folder(folder_id)? {
            let _ = scan_folder(&self.db, &f, &self.identity.device_id);
        }
        Ok(())
    }

    pub fn vault_key_fingerprint(&self) -> Option<String> {
        if self.blind_anchor {
            return None;
        }
        self.vault_key
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|k| k.fingerprint()))
    }

    pub fn rescan_all_folders(&self) {
        if self.blind_anchor {
            return;
        }
        self.rescan_all_folders_with_progress(false);
    }

    pub async fn rescan_if_stale_async(self: &Arc<Self>, min_interval_ms: i64) {
        let now = now_ms();
        let last = self.last_scan_ms.load(Ordering::SeqCst);
        if last > 0 && now.saturating_sub(last) < min_interval_ms {
            return;
        }
        let d = self.clone();
        let _ = tokio::task::spawn_blocking(move || {
            d.rescan_all_folders();
        })
        .await;
    }

    pub fn rescan_all_folders_with_progress(&self, report_progress: bool) {
        let _guard = self.fs_commit_lock.lock().ok();
        let prog = if report_progress {
            Some(self.progress.clone())
        } else {
            None
        };
        let cancel = if report_progress {
            Some(self.cancel_flag.as_ref())
        } else {
            None
        };
        if let Ok(folders) = self.db.list_folders() {
            for f in folders.into_iter().filter(|f| f.enabled) {
                match scan_folder_with_progress(
                    &self.db,
                    &f,
                    &self.identity.device_id,
                    &prog,
                    cancel,
                ) {
                    Ok(stats) => {
                        if stats.added_or_updated > 0 || stats.deleted > 0 {
                            self.note_local_changes(&stats.changed_paths, stats.deleted > 0);
                        }
                    }
                    Err(e) => {
                        tracing::warn!("scan error on {}: {e}", f.folder_id);
                    }
                }
            }
        }
        self.last_scan_ms.store(now_ms(), Ordering::SeqCst);
    }

    async fn run_cancellable_outbound(&self, addr: &str, trust_now: bool) -> Result<SessionSummary> {
        self.reset_cancel();
        let session_prog = self.begin_session_progress();
        let opts = SyncSessionOptions {
            progress: Some(session_prog.handle()),
            peer_locks: Some(self.peer_locks.clone()),
            fs_commit_lock: Some(self.fs_commit_lock.clone()),
            local_blind_anchor: self.blind_anchor,
            vault_key: if self.blind_anchor {
                None
            } else {
                Some(self.vault_key.clone())
            },
            vault_key_path: if self.blind_anchor {
                None
            } else {
                Some(self.vault_key_path.clone())
            },
            ..Default::default()
        };
        tokio::select! {
            r = sync_with_peer_with_options(
                addr,
                &self.identity,
                &self.device_name,
                &self.db,
                trust_now,
                opts,
            ) => r,
            _ = self.cancel_notify.notified() => {
                Err(anyhow::anyhow!("Transfer cancelled"))
            }
        }
    }

    pub async fn sync_addr(self: &Arc<Self>, addr: &str, trust_now: bool) -> Result<SessionSummary> {
        self.rescan_if_stale_async(1500).await;
        let summary = self.run_cancellable_outbound(addr, trust_now).await?;
        if summary.trusted {
            self.note_peer_synced(&summary);
            if summary.files_pulled > 0 || summary.files_deleted > 0 {
                self.trigger_mesh_relay();
            }
        }
        Ok(summary)
    }

    pub async fn approve_pending(self: &Arc<Self>, device_id: &str) -> Result<Option<TrustedPeer>> {
        let approved = self.db.approve_pending_pair(device_id)?;
        if let Some(ref tp) = approved {
            // Return to Stealth automatically after approving pairing (unless Server --discoverable)
            self.discoverable_until_ms.store(0, Ordering::SeqCst);
            let _ = self.db.log_event(
                "paired",
                "",
                &tp.device_id,
                &format!("Paired with {}", tp.device_name),
            );
            let discovered_map = self
                .discovered
                .read()
                .map(|m| m.clone())
                .unwrap_or_default();
            if let Some(addr) = self.resolve_peer_addr(tp, &discovered_map) {
                // Kick off immediate sync asynchronously so POST /api/peers/approve returns right away
                let d = self.clone();
                tokio::spawn(async move {
                    let _ = d.sync_addr(&addr, false).await;
                });
            }
        }
        Ok(approved)
    }

    pub async fn sync_all_reachable(self: &Arc<Self>) -> usize {
        self.rescan_if_stale_async(1500).await;
        let trusted = self.db.list_trusted_peers().unwrap_or_default();
        let discovered_map = self
            .discovered
            .read()
            .map(|m| m.clone())
            .unwrap_or_default();

        let mut join_set = tokio::task::JoinSet::new();
        for peer in &trusted {
            if self.peer_locks.is_busy(&peer.device_id) {
                continue;
            }
            if let Some(addr) = self.resolve_peer_addr(peer, &discovered_map) {
                let d = self.clone();
                join_set.spawn(async move {
                    let res = d.run_cancellable_outbound(&addr, false).await;
                    (addr, res)
                });
            }
        }

        let mut synced = 0usize;
        let mut pulled_any = false;
        while let Some(joined) = join_set.join_next().await {
            if let Ok((addr, res)) = joined {
                match res {
                    Ok(res) => {
                        if res.trusted {
                            self.note_peer_synced(&res);
                            synced += 1;
                            if res.files_pulled > 0 || res.files_deleted > 0 {
                                pulled_any = true;
                            }
                        }
                    }
                    Err(e) => {
                        let msg = format!("{e:#}");
                        if !msg.contains("timed out")
                            && !msg.contains("Connection refused")
                            && !msg.contains("No route to host")
                            && !msg.contains("session already active")
                        {
                            eprintln!("[valise] sync error ({addr}): {msg}");
                        }
                    }
                }
            }
        }
        // In a 3-device mesh, if a later peer delivered new files, run one quick fan-out pass
        if pulled_any && trusted.len() > 1 {
            self.trigger_mesh_relay();
        }
        synced
    }
}

pub async fn run_daemon(daemon: Arc<DaemonHandle>) -> Result<()> {
    daemon.rescan_all_folders();

    // 1. Spawn TCP sync listener
    let listener = TcpListener::bind(("0.0.0.0", daemon.sync_port)).await?;
    tracing::info!(
        "Valise daemon '{}' (ID {}) listening on TCP :{}",
        daemon.device_name,
        crate::crypto::format_device_id(&daemon.identity.device_id),
        daemon.sync_port
    );

    let accept_daemon = daemon.clone();
    tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else {
                continue;
            };
            let d = accept_daemon.clone();
            tokio::spawn(async move {
                // Fully concurrent across peers: handshake + pairing run immediately without any
                // global lock, and per-peer locks prevent blocking other devices during big transfers.
                let pairing = d.is_pairing_open();
                d.reset_cancel();
                let session_prog = d.begin_session_progress();
                let opts = SyncSessionOptions {
                    progress: Some(session_prog.handle()),
                    peer_locks: Some(d.peer_locks.clone()),
                    fs_commit_lock: Some(d.fs_commit_lock.clone()),
                    local_blind_anchor: d.blind_anchor,
                    vault_key: if d.blind_anchor {
                        None
                    } else {
                        Some(d.vault_key.clone())
                    },
                    vault_key_path: if d.blind_anchor {
                        None
                    } else {
                        Some(d.vault_key_path.clone())
                    },
                    ..Default::default()
                };
                let res = tokio::select! {
                    r = handle_incoming_session_with_options(
                        stream,
                        &d.identity,
                        &d.device_name,
                        &d.db,
                        pairing,
                        opts,
                    ) => r,
                    _ = d.cancel_notify.notified() => {
                        Err(anyhow::anyhow!("Transfer cancelled"))
                    }
                };
                match res {
                    Ok(summary) => {
                        if summary.trusted {
                            d.note_peer_synced(&summary);
                            if summary.files_pulled > 0 || summary.files_deleted > 0 {
                                d.trigger_mesh_relay();
                            }
                        }
                    }
                    Err(e) => {
                        let msg = format!("{e:#}");
                        if !msg.contains("session already active") {
                            eprintln!("[valise] incoming sync error: {msg}");
                            tracing::warn!("incoming sync session error: {msg}");
                        }
                    }
                }
            });
        }
    });

    // 2. Spawn mDNS LAN / Wi-Fi Direct advertiser & browser with dynamic interface hot-plug
    //    (skip when VALISE_DISABLE_MDNS=1 so local test daemons never advertise onto the host LAN)
    if std::env::var("VALISE_DISABLE_MDNS").as_deref() != Ok("1") {
        let mdns_daemon = daemon.clone();
        let info_provider = Arc::new(move || {
            let folders = mdns_daemon
                .db
                .list_folders()
                .unwrap_or_default()
                .into_iter()
                .filter(|f| f.enabled)
                .map(|f| f.folder_id)
                .collect();
            LocalAdvertiseInfo {
                device_id: mdns_daemon.identity.device_id.clone(),
                device_name: mdns_daemon.device_name.clone(),
                port: mdns_daemon.sync_port,
                folders,
            }
        });
        let disc_daemon = daemon.clone();
        let discoverable_check = Arc::new(move || disc_daemon.is_discoverable());
        let discovered = daemon.discovered.clone();
        let own_id = daemon.identity.device_id.clone();
        tokio::spawn(async move {
            run_mdns_service(info_provider, discoverable_check, discovered, own_id).await;
        });
    }

    // 3. Real-time Linux inotify watcher -> triggers instant rescan & push within ~400ms!
    //    (Skipped on Blind Anchors since they store only opaque encrypted chunks.)
    let (watch_tx, mut watch_rx) = mpsc::unbounded_channel::<()>();
    if let Ok(mut guard) = daemon.relay_tx.write() {
        *guard = Some(watch_tx.clone());
    }
    if !daemon.blind_anchor {
        let watch_daemon = daemon.clone();
        spawn_folder_watcher(
            Arc::new(move || {
                watch_daemon
                    .db
                    .list_folders()
                    .unwrap_or_default()
                    .into_iter()
                    .filter(|f| f.enabled)
                    .map(|f| PathBuf::from(f.local_path))
                    .collect()
            }),
            watch_tx,
        );
    }

    let sync_daemon = daemon.clone();
    tokio::spawn(async move {
        let mut tick = tokio::time::interval(Duration::from_secs(15));
        loop {
            let instant_push = tokio::select! {
                _ = tick.tick() => false,
                Some(()) = watch_rx.recv() => {
                    // Drain any queued coalesced events
                    while watch_rx.try_recv().is_ok() {}
                    true
                }
            };
            let trusted = sync_daemon.db.list_trusted_peers().unwrap_or_default();
            if trusted.is_empty() {
                continue;
            }
            let discovered_map = sync_daemon
                .discovered
                .read()
                .map(|m| m.clone())
                .unwrap_or_default();
            if instant_push {
                sync_daemon.rescan_if_stale_async(300).await;
            }
            for peer in trusted {
                if sync_daemon.peer_locks.is_busy(&peer.device_id) {
                    continue;
                }
                if let Some(addr) = sync_daemon.resolve_peer_addr(&peer, &discovered_map) {
                    // Instant local edits/relays push immediately; periodic ticks use tie-breaker
                    if instant_push || sync_daemon.identity.device_id < peer.device_id {
                        let d = sync_daemon.clone();
                        tokio::spawn(async move {
                            d.rescan_if_stale_async(1500).await;
                            if let Ok(summary) = d.run_cancellable_outbound(&addr, false).await {
                                if summary.trusted {
                                    d.note_peer_synced(&summary);
                                }
                            }
                        });
                    }
                }
            }
        }
    });

    // Run one initial sync pass shortly after boot so desktop status dot reflects live peer state immediately
    let boot_daemon = daemon.clone();
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(800)).await;
        if !boot_daemon.db.list_trusted_peers().unwrap_or_default().is_empty() {
            boot_daemon.trigger_mesh_relay();
        }
    });

    // 4. Local loopback control API & embedded web dashboard
    run_api_server(daemon.clone(), daemon.api_port).await
}
