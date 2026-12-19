use anyhow::Result;
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;
use tokio::net::TcpListener;
use tokio::sync::mpsc;

use crate::api::run_api_server;
use crate::crypto::DeviceIdentity;
use crate::mdns::{run_mdns_service, DiscoveredPeer, LocalAdvertiseInfo};
use crate::scanner::scan_folder;
use crate::state::{now_ms, StateDb, TrustedPeer};
use crate::sync::{
    handle_incoming_session_with_progress, new_progress_handle, sync_with_peer_progress,
    ProgressHandle, SessionSummary, TransferProgress,
};
use crate::watcher::spawn_folder_watcher;
use crate::wifi_direct::WifiDirectManager;
use crate::{DEFAULT_VAULT_ID, DISCOVERABLE_WINDOW_SECS, PAIRING_WINDOW_SECS};

pub struct DaemonHandle {
    pub identity: Arc<DeviceIdentity>,
    pub device_name: String,
    pub sync_port: u16,
    pub api_port: u16,
    pub db: StateDb,
    pub discovered: Arc<RwLock<HashMap<String, DiscoveredPeer>>>,
    pub wifi_direct: WifiDirectManager,
    pub progress: ProgressHandle,
    sync_lock: Arc<tokio::sync::Mutex<()>>,
    relay_tx: RwLock<Option<mpsc::UnboundedSender<()>>>,
    pairing_until_ms: AtomicI64,
    discoverable_until_ms: AtomicI64,
    always_discoverable: AtomicBool,
}

pub fn default_vault_dir() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
    PathBuf::from(home).join("Valise")
}

impl DaemonHandle {
    pub fn new(
        data_dir: &PathBuf,
        device_name: String,
        sync_port: u16,
        api_port: u16,
    ) -> Result<Arc<Self>> {
        std::fs::create_dir_all(data_dir)?;
        let identity = Arc::new(DeviceIdentity::load_or_generate(&data_dir.join("identity.key"))?);
        let db = StateDb::open(&data_dir.join("state.db"))?;

        // Zero-setup unified Drive: ensure default "vault" folder exists automatically
        if db.list_folders()?.is_empty() {
            let vdir = default_vault_dir();
            let _ = std::fs::create_dir_all(&vdir);
            let abs = std::fs::canonicalize(&vdir).unwrap_or(vdir);
            let _ = db.upsert_folder(
                DEFAULT_VAULT_ID,
                "My Files",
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
            db,
            discovered: Arc::new(RwLock::new(HashMap::new())),
            wifi_direct: WifiDirectManager::new(sync_port),
            progress: new_progress_handle(),
            sync_lock: Arc::new(tokio::sync::Mutex::new(())),
            relay_tx: RwLock::new(None),
            pairing_until_ms: AtomicI64::new(0),
            discoverable_until_ms: AtomicI64::new(0),
            always_discoverable: AtomicBool::new(false),
        }))
    }

    fn trigger_mesh_relay(&self) {
        if let Ok(guard) = self.relay_tx.read() {
            if let Some(ref tx) = *guard {
                let _ = tx.send(());
            }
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
        self.progress
            .read()
            .map(|p| p.clone())
            .unwrap_or_default()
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

    pub fn rescan_all_folders(&self) {
        if let Ok(folders) = self.db.list_folders() {
            for f in folders.into_iter().filter(|f| f.enabled) {
                if let Err(e) = scan_folder(&self.db, &f, &self.identity.device_id) {
                    tracing::warn!("scan error on {}: {e}", f.folder_id);
                }
            }
        }
    }

    pub async fn sync_addr(&self, addr: &str, trust_now: bool) -> Result<SessionSummary> {
        let _guard = self.sync_lock.lock().await;
        self.rescan_all_folders();
        let res = sync_with_peer_progress(
            addr,
            &self.identity,
            &self.device_name,
            &self.db,
            trust_now,
            Some(self.progress.clone()),
        )
        .await?;
        if res.trusted && (res.files_pulled > 0 || res.files_deleted > 0) {
            self.trigger_mesh_relay();
        }
        Ok(res)
    }

    pub async fn approve_pending(&self, device_id: &str) -> Result<Option<TrustedPeer>> {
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
                let _ = self.sync_addr(&addr, false).await;
            }
        }
        Ok(approved)
    }

    pub async fn sync_all_reachable(&self) -> usize {
        let trusted = self.db.list_trusted_peers().unwrap_or_default();
        let discovered_map = self
            .discovered
            .read()
            .map(|m| m.clone())
            .unwrap_or_default();

        let mut synced = 0usize;
        let mut pulled_any = false;
        for peer in &trusted {
            if let Some(addr) = self.resolve_peer_addr(peer, &discovered_map) {
                let _guard = self.sync_lock.lock().await;
                self.rescan_all_folders();
                if let Ok(res) = sync_with_peer_progress(
                    &addr,
                    &self.identity,
                    &self.device_name,
                    &self.db,
                    false,
                    Some(self.progress.clone()),
                )
                .await
                {
                    if res.trusted {
                        synced += 1;
                        if res.files_pulled > 0 || res.files_deleted > 0 {
                            pulled_any = true;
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
                let _guard = d.sync_lock.lock().await;
                d.rescan_all_folders();
                let pairing = d.is_pairing_open();
                match handle_incoming_session_with_progress(
                    stream,
                    &d.identity,
                    &d.device_name,
                    &d.db,
                    pairing,
                    Some(d.progress.clone()),
                )
                .await
                {
                    Ok(summary) => {
                        if summary.trusted && (summary.files_pulled > 0 || summary.files_deleted > 0) {
                            d.trigger_mesh_relay();
                        }
                    }
                    Err(e) => {
                        tracing::warn!("incoming sync session error: {e}");
                    }
                }
            });
        }
    });

    // 2. Spawn mDNS LAN / Wi-Fi Direct advertiser & browser with dynamic interface hot-plug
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

    // 3. Real-time Linux inotify watcher -> triggers instant rescan & push within ~400ms!
    let (watch_tx, mut watch_rx) = mpsc::unbounded_channel::<()>();
    if let Ok(mut guard) = daemon.relay_tx.write() {
        *guard = Some(watch_tx.clone());
    }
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
            for peer in trusted {
                if let Some(addr) = sync_daemon.resolve_peer_addr(&peer, &discovered_map) {
                    // Instant local edits/relays push immediately; periodic ticks use tie-breaker
                    if instant_push || sync_daemon.identity.device_id < peer.device_id {
                        let _guard = sync_daemon.sync_lock.lock().await;
                        sync_daemon.rescan_all_folders();
                        let _ = sync_with_peer_progress(
                            &addr,
                            &sync_daemon.identity,
                            &sync_daemon.device_name,
                            &sync_daemon.db,
                            false,
                            Some(sync_daemon.progress.clone()),
                        )
                        .await;
                    }
                }
            }
        }
    });

    // 4. Local loopback control API & embedded web dashboard
    run_api_server(daemon.clone(), daemon.api_port).await
}
