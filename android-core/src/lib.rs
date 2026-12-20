use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{self, File};
use std::io::{BufReader, Read};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use tokio::net::TcpListener;
use tokio::sync::Notify;

use valise::blind::VaultKey;
use valise::chunker::{chunk_file, ChunkMeta};
use valise::crypto::{DeviceIdentity, ExternalP256Signer};
use valise::state::{increment_vv, now_ms, FileRecord, StateDb, TrustedPeer};
use valise::sync::{
    handle_incoming_session_with_options, new_progress_handle, sync_with_peer_with_options,
    PeerLockMap, SyncSessionOptions, TransferProgress,
};
use valise::vls4::{Vls4FileWriter, Vls4Key};
use valise::{BLOBS_DIR_NAME, DEFAULT_VAULT_ID, DIR_MARKER_HASH, DIR_MODE, TMP_PREFIX};

uniffi::setup_scaffolding!();

#[derive(Debug, uniffi::Error)]
pub enum ValiseError {
    Message { msg: String },
}

impl std::fmt::Display for ValiseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ValiseError::Message { msg } => write!(f, "{msg}"),
        }
    }
}

impl std::error::Error for ValiseError {}

impl From<anyhow::Error> for ValiseError {
    fn from(e: anyhow::Error) -> Self {
        ValiseError::Message {
            msg: format!("{e:#}"),
        }
    }
}

impl From<std::io::Error> for ValiseError {
    fn from(e: std::io::Error) -> Self {
        ValiseError::Message { msg: e.to_string() }
    }
}

#[uniffi::export(callback_interface)]
pub trait MobileHardwareSigner: Send + Sync {
    fn sign_p1363(&self, message: Vec<u8>) -> Result<Vec<u8>, ValiseError>;
}

#[uniffi::export(callback_interface)]
pub trait MobileProgressCallback: Send + Sync {
    fn on_progress(&self, progress: MobileTransferProgress);
}

#[uniffi::export(callback_interface)]
pub trait MobileInboundCallback: Send + Sync {
    fn on_session_complete(&self, result: MobileSyncResult);
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileTransferProgress {
    pub active: bool,
    pub phase: String,
    pub peer_name: String,
    pub current_file: String,
    pub bytes_done: u64,
    pub bytes_total: u64,
    pub speed_bps: u64,
}

impl From<&TransferProgress> for MobileTransferProgress {
    fn from(p: &TransferProgress) -> Self {
        Self {
            active: p.active,
            phase: p.phase.clone(),
            peer_name: p.peer_name.clone(),
            current_file: p.current_file.clone(),
            bytes_done: p.bytes_done,
            bytes_total: p.bytes_total,
            speed_bps: p.speed_bps,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileSyncResult {
    pub peer_id: String,
    pub peer_name: String,
    pub sas_code: String,
    pub trusted: bool,
    pub peer_is_blind_anchor: bool,
    pub files_pulled: u32,
    pub files_pushed: u32,
    pub files_deleted: u32,
    pub conflicts: u32,
    pub resumed_chunks: u32,
    pub bytes_received: u64,
    pub bytes_sent: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileBrowserItem {
    pub name: String,
    pub rel_path: String,
    pub is_dir: bool,
    pub size: u64,
    pub mtime_ms: i64,
    pub is_cached: bool,
    pub is_pinned: bool,
    pub item_count: u32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileTrustedPeer {
    pub device_id: String,
    pub device_name: String,
    pub identity_pub_b64: String,
    pub last_addr: String,
    pub is_blind_anchor: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobilePendingPair {
    pub device_id: String,
    pub device_name: String,
    pub identity_pub_b64: String,
    pub sas_code: String,
    pub remote_addr: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileSyncEvent {
    pub id: i64,
    pub ts: i64,
    pub kind: String,
    pub message: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileCacheSummary {
    pub cached_files: u32,
    pub total_bytes: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MobileCatalogFile {
    pub rel_path: String,
    pub size: u64,
    pub mtime_ms: i64,
    pub mode: u32,
    pub file_hash: String,
    pub is_dir: bool,
    pub is_cached: bool,
}

struct SignerAdapter {
    cb: Box<dyn MobileHardwareSigner>,
}

impl ExternalP256Signer for SignerAdapter {
    fn sign_p1363(&self, message: &[u8]) -> anyhow::Result<Vec<u8>> {
        self.cb
            .sign_p1363(message.to_vec())
            .map_err(|e| anyhow::anyhow!("{e}"))
    }
}

fn blob_path_for_hash(vault_root: &Path, file_hash: &str) -> Option<PathBuf> {
    if file_hash.is_empty() || !file_hash.chars().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    Some(vault_root.join(BLOBS_DIR_NAME).join(format!("{file_hash}.vls")))
}

fn sanitize_rel_path(rel: &str) -> Result<String, ValiseError> {
    let clean = rel.trim().trim_matches('/');
    if clean.is_empty() || clean.contains("..") || clean.contains('\\') || clean.starts_with('/') {
        return Err(ValiseError::Message {
            msg: format!("Invalid path: {rel}"),
        });
    }
    Ok(clean.to_string())
}

#[derive(uniffi::Object)]
pub struct ValiseMobileEngine {
    rt: tokio::runtime::Runtime,
    identity: Arc<DeviceIdentity>,
    device_name: String,
    vault_dir: PathBuf,
    db: StateDb,
    vls4_key: Vls4Key,
    vault_key: Arc<RwLock<Option<VaultKey>>>,
    vault_key_path: PathBuf,
    peer_locks: Arc<PeerLockMap>,
    fs_commit_lock: Arc<Mutex<()>>,
    cancel_notify: Arc<Notify>,
    inbound_running: Arc<AtomicBool>,
    inbound_pairing_open: Arc<AtomicBool>,
    inbound_stop: Arc<Notify>,
    inbound_task: Mutex<Option<tokio::task::JoinHandle<()>>>,
}

#[uniffi::export]
impl ValiseMobileEngine {
    #[uniffi::constructor]
    pub fn new(
        data_dir: String,
        vault_dir: String,
        device_name: String,
        identity_pub_bytes: Vec<u8>,
        hardware_signer: Box<dyn MobileHardwareSigner>,
        vls4_dek_bytes: Vec<u8>,
    ) -> Result<Arc<Self>, ValiseError> {
        let data_path = PathBuf::from(&data_dir);
        let vault_path = PathBuf::from(&vault_dir);
        fs::create_dir_all(&data_path)?;
        fs::create_dir_all(vault_path.join(BLOBS_DIR_NAME))?;

        let identity = Arc::new(DeviceIdentity::from_external_signer(
            identity_pub_bytes,
            Arc::new(SignerAdapter {
                cb: hardware_signer,
            }),
        )?);
        let vls4_key = Vls4Key::from_slice(&vls4_dek_bytes)?;
        let db = StateDb::open(&data_path.join("valise_core.db"))?;

        db.upsert_folder(
            DEFAULT_VAULT_ID,
            "Vault",
            vault_path.to_string_lossy().as_ref(),
            true,
            "send_receive",
        )?;

        let vault_key_path = data_path.join("vault.key");
        let existing_vk = VaultKey::load_if_exists(&vault_key_path)?;

        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|e| ValiseError::Message {
                msg: format!("Failed starting Rust async runtime: {e}"),
            })?;

        Ok(Arc::new(Self {
            rt,
            identity,
            device_name,
            vault_dir: vault_path,
            db,
            vls4_key,
            vault_key: Arc::new(RwLock::new(existing_vk)),
            vault_key_path,
            peer_locks: PeerLockMap::new(),
            fs_commit_lock: Arc::new(Mutex::new(())),
            cancel_notify: Arc::new(Notify::new()),
            inbound_running: Arc::new(AtomicBool::new(false)),
            inbound_pairing_open: Arc::new(AtomicBool::new(false)),
            inbound_stop: Arc::new(Notify::new()),
            inbound_task: Mutex::new(None),
        }))
    }

    pub fn device_id(&self) -> String {
        self.identity.device_id.clone()
    }

    pub fn vault_key_fingerprint(&self) -> Option<String> {
        self.vault_key
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|k| k.fingerprint()))
    }

    pub fn export_vault_key_b64(&self) -> Option<String> {
        self.vault_key
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|k| k.to_base64()))
    }

    pub fn import_vault_key_b64(&self, b64: String) -> Result<String, ValiseError> {
        let vk = VaultKey::from_base64(&b64)?;
        let fp = vk.fingerprint();
        vk.save_to(&self.vault_key_path)?;
        if let Ok(mut w) = self.vault_key.write() {
            *w = Some(vk);
        }
        Ok(fp)
    }

    /// One-time migration helper so existing Android upgrades preserve paired devices with zero re-pairing.
    pub fn seed_trusted_peer(
        &self,
        device_id: String,
        device_name: String,
        identity_pub_b64: String,
        last_addr: String,
        is_blind_anchor: bool,
    ) -> Result<(), ValiseError> {
        if self.db.get_trusted_peer(&device_id)?.is_some() {
            return Ok(());
        }
        let now = now_ms();
        self.db.upsert_trusted_peer(&TrustedPeer {
            device_id,
            device_name,
            identity_pub_b64,
            paired_at: now,
            last_seen: now,
            last_addr: if last_addr.trim().is_empty() {
                None
            } else {
                Some(last_addr)
            },
            allowed_folders: Vec::new(),
            is_blind_anchor,
        })?;
        Ok(())
    }

    pub fn seed_pinned_path(&self, rel_path: String) -> Result<(), ValiseError> {
        self.db.set_pinned_path(&rel_path, true)?;
        Ok(())
    }

    pub fn cancel_active_transfer(&self) {
        self.cancel_notify.notify_waiters();
    }

    pub fn sync_with_peer(
        &self,
        host: String,
        port: u16,
        trust_peer_now: bool,
        selective_catalog_only: bool,
        only_rel_path: Option<String>,
        progress_cb: Option<Box<dyn MobileProgressCallback>>,
    ) -> Result<MobileSyncResult, ValiseError> {
        let addr = format!("{host}:{port}");
        let progress = new_progress_handle();
        let cb = progress_cb.map(Arc::new);
        let poll_done = Arc::new(AtomicBool::new(false));

        let opts = SyncSessionOptions {
            progress: Some(progress.clone()),
            peer_locks: Some(self.peer_locks.clone()),
            fs_commit_lock: Some(self.fs_commit_lock.clone()),
            local_blind_anchor: false,
            vault_key: Some(self.vault_key.clone()),
            vault_key_path: Some(self.vault_key_path.clone()),
            selective_catalog_only,
            only_rel_path,
            vls4_key: Some(self.vls4_key.clone()),
        };

        let identity = self.identity.clone();
        let device_name = self.device_name.clone();
        let db = self.db.clone();
        let cancel = self.cancel_notify.clone();

        let summary = self.rt.block_on(async move {
            let poller = if let Some(ref callback) = cb {
                let cb_c = callback.clone();
                let prog_c = progress.clone();
                let done_c = poll_done.clone();
                Some(tokio::spawn(async move {
                    let mut tick = tokio::time::interval(std::time::Duration::from_millis(120));
                    while !done_c.load(Ordering::SeqCst) {
                        tick.tick().await;
                        if let Ok(p) = prog_c.read() {
                            if p.active {
                                cb_c.on_progress(MobileTransferProgress::from(&*p));
                            }
                        }
                    }
                }))
            } else {
                None
            };

            let res = tokio::select! {
                r = sync_with_peer_with_options(&addr, &identity, &device_name, &db, trust_peer_now, opts) => r,
                _ = cancel.notified() => Err(anyhow::anyhow!("Transfer cancelled")),
            };

            poll_done.store(true, Ordering::SeqCst);
            if let Some(handle) = poller {
                let _ = handle.await;
            }
            if let Some(ref callback) = cb {
                callback.on_progress(MobileTransferProgress {
                    active: false,
                    phase: "idle".into(),
                    peer_name: String::new(),
                    current_file: String::new(),
                    bytes_done: 0,
                    bytes_total: 0,
                    speed_bps: 0,
                });
            }
            res
        })?;

        self.gc_unreferenced_blobs();

        Ok(MobileSyncResult {
            peer_id: summary.peer_id,
            peer_name: summary.peer_name,
            sas_code: summary.sas_code,
            trusted: summary.trusted,
            peer_is_blind_anchor: summary.peer_is_blind_anchor,
            files_pulled: summary.files_pulled as u32,
            files_pushed: summary.files_pushed as u32,
            files_deleted: summary.files_deleted as u32,
            conflicts: summary.conflicts as u32,
            resumed_chunks: summary.resumed_chunks as u32,
            bytes_received: summary.bytes_received,
            bytes_sent: summary.bytes_sent,
        })
    }

    pub fn set_inbound_pairing_open(&self, open: bool) {
        self.inbound_pairing_open.store(open, Ordering::SeqCst);
    }

    pub fn start_inbound_listener(
        &self,
        port: u16,
        pairing_open: bool,
        progress_cb: Option<Box<dyn MobileProgressCallback>>,
        inbound_cb: Option<Box<dyn MobileInboundCallback>>,
    ) -> Result<u16, ValiseError> {
        self.inbound_pairing_open.store(pairing_open, Ordering::SeqCst);
        if self.inbound_running.swap(true, Ordering::SeqCst) {
            return Ok(port);
        }

        let listener = self
            .rt
            .block_on(TcpListener::bind(("0.0.0.0", port)))
            .map_err(|e| {
                self.inbound_running.store(false, Ordering::SeqCst);
                ValiseError::Message {
                    msg: format!("Failed binding inbound sync port {port}: {e}"),
                }
            })?;
        let bound_port = listener.local_addr()?.port();

        let identity = self.identity.clone();
        let device_name = self.device_name.clone();
        let db = self.db.clone();
        let vls4_key = self.vls4_key.clone();
        let vault_key = self.vault_key.clone();
        let vault_key_path = self.vault_key_path.clone();
        let peer_locks = self.peer_locks.clone();
        let fs_commit_lock = self.fs_commit_lock.clone();
        let running = self.inbound_running.clone();
        let pairing_flag = self.inbound_pairing_open.clone();
        let stop = self.inbound_stop.clone();
        let cb = progress_cb.map(Arc::new);
        let in_cb = inbound_cb.map(Arc::new);

        let handle = self.rt.spawn(async move {
            loop {
                tokio::select! {
                    _ = stop.notified() => break,
                    accepted = listener.accept() => {
                        let Ok((stream, _)) = accepted else { continue };
                        let id = identity.clone();
                        let name = device_name.clone();
                        let db_c = db.clone();
                        let vls = vls4_key.clone();
                        let vk = vault_key.clone();
                        let vk_path = vault_key_path.clone();
                        let locks = peer_locks.clone();
                        let commit = fs_commit_lock.clone();
                        let open = pairing_flag.load(Ordering::SeqCst);
                        let cb_c = cb.clone();
                        let in_cb_c = in_cb.clone();
                        tokio::spawn(async move {
                            let progress = new_progress_handle();
                            let opts = SyncSessionOptions {
                                progress: Some(progress.clone()),
                                peer_locks: Some(locks),
                                fs_commit_lock: Some(commit),
                                local_blind_anchor: false,
                                vault_key: Some(vk),
                                vault_key_path: Some(vk_path),
                                selective_catalog_only: true,
                                only_rel_path: None,
                                vls4_key: Some(vls),
                            };
                            let res = handle_incoming_session_with_options(stream, &id, &name, &db_c, open, opts).await;
                            if let Some(callback) = cb_c {
                                callback.on_progress(MobileTransferProgress {
                                    active: false,
                                    phase: "idle".into(),
                                    peer_name: String::new(),
                                    current_file: String::new(),
                                    bytes_done: 0,
                                    bytes_total: 0,
                                    speed_bps: 0,
                                });
                            }
                            if let (Ok(summary), Some(callback)) = (res, in_cb_c) {
                                callback.on_session_complete(MobileSyncResult {
                                    peer_id: summary.peer_id,
                                    peer_name: summary.peer_name,
                                    sas_code: summary.sas_code,
                                    trusted: summary.trusted,
                                    peer_is_blind_anchor: summary.peer_is_blind_anchor,
                                    files_pulled: summary.files_pulled as u32,
                                    files_pushed: summary.files_pushed as u32,
                                    files_deleted: summary.files_deleted as u32,
                                    conflicts: summary.conflicts as u32,
                                    resumed_chunks: summary.resumed_chunks as u32,
                                    bytes_received: summary.bytes_received,
                                    bytes_sent: summary.bytes_sent,
                                });
                            }
                        });
                    }
                }
            }
            running.store(false, Ordering::SeqCst);
        });

        if let Ok(mut slot) = self.inbound_task.lock() {
            *slot = Some(handle);
        }

        Ok(bound_port)
    }

    pub fn stop_inbound_listener(&self) {
        self.inbound_stop.notify_waiters();
        let handle = self.inbound_task.lock().ok().and_then(|mut g| g.take());
        if let Some(h) = handle {
            h.abort();
            let _ = self.rt.block_on(async {
                let _ = h.await;
            });
        }
        self.inbound_running.store(false, Ordering::SeqCst);
    }

    /// Streams an arbitrary local file through Rust FastCDC + VLS4 AES-256-GCM into
    /// `blobs/<sha256>.vls` and registers it in the vault catalog.
    pub fn import_file_from_path(
        &self,
        src_path: String,
        target_rel_path: String,
    ) -> Result<String, ValiseError> {
        let rel = sanitize_rel_path(&target_rel_path)?;
        let src = PathBuf::from(&src_path);
        if !src.is_file() {
            return Err(ValiseError::Message {
                msg: format!("Source file not found: {src_path}"),
            });
        }

        // Ensure parent directory marker entries exist in catalog
        let parts: Vec<&str> = rel.split('/').collect();
        if parts.len() > 1 {
            let mut acc = String::new();
            for dir_part in &parts[..parts.len() - 1] {
                if !acc.is_empty() {
                    acc.push('/');
                }
                acc.push_str(dir_part);
                if self
                    .db
                    .get_file(DEFAULT_VAULT_ID, &acc)?
                    .map(|r| r.deleted)
                    .unwrap_or(true)
                {
                    let _ = self.create_folder(acc.clone());
                }
            }
        }

        // Pass 1: FastCDC chunking + SHA-256 in native ARM64 Rust
        let chunked = chunk_file(&src)?;

        // Pass 2: Stream into hardware-DEK VLS4 opaque blob if not already present by hash
        let dst_blob = blob_path_for_hash(&self.vault_dir, &chunked.file_hash).ok_or_else(|| {
            ValiseError::Message {
                msg: "Invalid file hash".into(),
            }
        })?;
        if !dst_blob.is_file() {
            let blobs_dir = self.vault_dir.join(BLOBS_DIR_NAME);
            fs::create_dir_all(&blobs_dir)?;
            let tmp = blobs_dir.join(format!("{TMP_PREFIX}{}", now_ms()));
            let mut reader = BufReader::new(File::open(&src)?);
            let mut writer = Vls4FileWriter::create(&tmp, &self.vls4_key)?;
            let mut buf = vec![0u8; 64 * 1024];
            loop {
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                writer.write_all_plain(&buf[..n])?;
            }
            writer.finish()?;
            fs::rename(&tmp, &dst_blob)?;
        }

        let prev = self.db.get_file(DEFAULT_VAULT_ID, &rel)?;
        let next_ver = match prev {
            Some(p) if !p.deleted && p.file_hash == chunked.file_hash => p.version,
            Some(p) => increment_vv(&p.version, &self.identity.device_id),
            None => {
                let mut m = BTreeMap::new();
                m.insert(self.identity.device_id.clone(), 1);
                m
            }
        };

        let chunks: Vec<ChunkMeta> = chunked.chunks;
        self.db.upsert_file(&FileRecord {
            folder_id: DEFAULT_VAULT_ID.into(),
            rel_path: rel.clone(),
            size: chunked.total_size,
            mtime_ms: now_ms(),
            mode: 0o644,
            deleted: false,
            file_hash: chunked.file_hash,
            chunks,
            version: next_ver,
            modified_by: self.identity.device_id.clone(),
            updated_at: now_ms(),
        })?;
        let _ = self
            .db
            .log_event("import", DEFAULT_VAULT_ID, "", &format!("Added {rel}"));
        Ok(rel)
    }

    pub fn create_folder(&self, rel_path: String) -> Result<String, ValiseError> {
        let rel = sanitize_rel_path(&rel_path)?;
        let parts: Vec<&str> = rel.split('/').collect();
        let mut acc = String::new();
        for (idx, part) in parts.iter().enumerate() {
            if idx > 0 {
                acc.push('/');
            }
            acc.push_str(part);
            let prev = self.db.get_file(DEFAULT_VAULT_ID, &acc)?;
            if let Some(ref p) = prev {
                if !p.deleted && (p.file_hash == DIR_MARKER_HASH || (p.mode & 0o170000) == 0o040000) {
                    continue;
                }
            }
            let next_ver = match prev {
                Some(p) => increment_vv(&p.version, &self.identity.device_id),
                None => {
                    let mut m = BTreeMap::new();
                    m.insert(self.identity.device_id.clone(), 1);
                    m
                }
            };
            self.db.upsert_file(&FileRecord {
                folder_id: DEFAULT_VAULT_ID.into(),
                rel_path: acc.clone(),
                size: 0,
                mtime_ms: now_ms(),
                mode: DIR_MODE,
                deleted: false,
                file_hash: DIR_MARKER_HASH.into(),
                chunks: Vec::new(),
                version: next_ver,
                modified_by: self.identity.device_id.clone(),
                updated_at: now_ms(),
            })?;
        }
        let _ = self
            .db
            .log_event("mkdir", DEFAULT_VAULT_ID, "", &format!("Created folder {rel}"));
        Ok(rel)
    }

    pub fn delete_item(&self, rel_path: String) -> Result<u32, ValiseError> {
        let rel = sanitize_rel_path(&rel_path)?;
        let prefix = format!("{rel}/");
        let files = self.db.list_files_meta(DEFAULT_VAULT_ID)?;
        let mut count = 0u32;
        for f in files {
            if !f.deleted && (f.rel_path == rel || f.rel_path.starts_with(&prefix)) {
                let next_ver = increment_vv(&f.version, &self.identity.device_id);
                self.db.upsert_file(&FileRecord {
                    folder_id: DEFAULT_VAULT_ID.into(),
                    rel_path: f.rel_path.clone(),
                    size: 0,
                    mtime_ms: now_ms(),
                    mode: f.mode,
                    deleted: true,
                    file_hash: String::new(),
                    chunks: Vec::new(),
                    version: next_ver,
                    modified_by: self.identity.device_id.clone(),
                    updated_at: now_ms(),
                })?;
                let _ = self.db.set_pinned_path(&f.rel_path, false);
                count += 1;
            }
        }
        let _ = self.db.set_pinned_path(&rel, false);
        self.gc_unreferenced_blobs();
        let _ = self
            .db
            .log_event("delete", DEFAULT_VAULT_ID, "", &format!("Deleted {rel}"));
        Ok(count)
    }

    pub fn rename_item(&self, old_rel: String, new_name: String) -> Result<String, ValiseError> {
        let clean_old = sanitize_rel_path(&old_rel)?;
        let clean_name = new_name.trim().trim_matches('/');
        if clean_name.is_empty() || clean_name.contains('/') || clean_name.contains('\\') {
            return Err(ValiseError::Message {
                msg: format!("Invalid name: {new_name}"),
            });
        }
        let target_dir = clean_old
            .rsplit_once('/')
            .map(|(p, _)| p.to_string())
            .unwrap_or_default();
        self.move_item_to_full_path(
            &clean_old,
            &if target_dir.is_empty() {
                clean_name.to_string()
            } else {
                format!("{target_dir}/{clean_name}")
            },
        )
    }

    pub fn move_item(&self, old_rel: String, target_dir: String) -> Result<String, ValiseError> {
        let clean_old = sanitize_rel_path(&old_rel)?;
        let leaf = clean_old.rsplit('/').next().unwrap_or(&clean_old);
        let clean_dir = target_dir.trim().trim_matches('/');
        let dest = if clean_dir.is_empty() {
            leaf.to_string()
        } else {
            format!("{clean_dir}/{leaf}")
        };
        self.move_item_to_full_path(&clean_old, &dest)
    }

    pub fn list_dir(
        &self,
        rel_dir: String,
        query: Option<String>,
    ) -> Result<Vec<MobileBrowserItem>, ValiseError> {
        let clean_dir = rel_dir.trim().trim_matches('/');
        let q = query
            .as_deref()
            .map(|s| s.trim().to_lowercase())
            .filter(|s| !s.is_empty());

        let active: Vec<FileRecord> = self
            .db
            .list_files_meta(DEFAULT_VAULT_ID)?
            .into_iter()
            .filter(|r| !r.deleted)
            .collect();
        let pins = self.db.list_pinned_paths().unwrap_or_default();
        let is_pinned = |p: &str| {
            pins.contains(p) || pins.iter().any(|pin| p.starts_with(&format!("{pin}/")))
        };

        if let Some(ref query_str) = q {
            let mut results: Vec<MobileBrowserItem> = active
                .iter()
                .filter(|r| {
                    let in_scope = clean_dir.is_empty()
                        || r.rel_path == clean_dir
                        || r.rel_path.starts_with(&format!("{clean_dir}/"));
                    in_scope && r.rel_path.to_lowercase().contains(query_str)
                })
                .map(|r| {
                    let is_dir = r.file_hash == DIR_MARKER_HASH || (r.mode & 0o170000) == 0o040000;
                    let is_cached = !is_dir
                        && blob_path_for_hash(&self.vault_dir, &r.file_hash)
                            .map(|p| p.is_file())
                            .unwrap_or(false);
                    MobileBrowserItem {
                        name: r.rel_path.rsplit('/').next().unwrap_or(&r.rel_path).to_string(),
                        rel_path: r.rel_path.clone(),
                        is_dir,
                        size: r.size,
                        mtime_ms: r.mtime_ms,
                        is_cached,
                        is_pinned: is_pinned(&r.rel_path),
                        item_count: 0,
                    }
                })
                .collect();
            results.sort_by(|a, b| {
                b.is_dir
                    .cmp(&a.is_dir)
                    .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
            });
            return Ok(results);
        }

        let prefix = if clean_dir.is_empty() {
            String::new()
        } else {
            format!("{clean_dir}/")
        };

        let mut dir_children: HashMap<String, HashSet<String>> = HashMap::new();
        let mut dir_mtime: HashMap<String, i64> = HashMap::new();
        let mut dir_size: HashMap<String, u64> = HashMap::new();
        let mut dir_file_counts: HashMap<String, (u32, u32)> = HashMap::new(); // (total_files, cached_files)
        let mut direct_files: HashMap<String, MobileBrowserItem> = HashMap::new();

        for r in &active {
            if !prefix.is_empty() && !r.rel_path.starts_with(&prefix) {
                continue;
            }
            let rest = if prefix.is_empty() {
                r.rel_path.as_str()
            } else {
                &r.rel_path[prefix.len()..]
            };
            if rest.is_empty() {
                continue;
            }
            let is_dir_entry = r.file_hash == DIR_MARKER_HASH || (r.mode & 0o170000) == 0o040000;
            if let Some((top_dir, sub_rest)) = rest.split_once('/') {
                let top_rel = if clean_dir.is_empty() {
                    top_dir.to_string()
                } else {
                    format!("{clean_dir}/{top_dir}")
                };
                let direct_child = sub_rest.split('/').next().unwrap_or(sub_rest);
                if !direct_child.is_empty() {
                    dir_children
                        .entry(top_rel.clone())
                        .or_default()
                        .insert(direct_child.to_string());
                }
                let e = dir_mtime.entry(top_rel.clone()).or_insert(r.mtime_ms);
                if r.mtime_ms > *e {
                    *e = r.mtime_ms;
                }
                if !is_dir_entry {
                    *dir_size.entry(top_rel.clone()).or_insert(0) += r.size;
                    let cached = blob_path_for_hash(&self.vault_dir, &r.file_hash)
                        .map(|p| p.is_file())
                        .unwrap_or(false);
                    let counts = dir_file_counts.entry(top_rel).or_insert((0, 0));
                    counts.0 += 1;
                    if cached {
                        counts.1 += 1;
                    }
                }
            } else if is_dir_entry {
                dir_children.entry(r.rel_path.clone()).or_default();
                let e = dir_mtime.entry(r.rel_path.clone()).or_insert(r.mtime_ms);
                if r.mtime_ms > *e {
                    *e = r.mtime_ms;
                }
            } else {
                let is_cached = blob_path_for_hash(&self.vault_dir, &r.file_hash)
                    .map(|p| p.is_file())
                    .unwrap_or(false);
                direct_files.insert(
                    r.rel_path.clone(),
                    MobileBrowserItem {
                        name: rest.to_string(),
                        rel_path: r.rel_path.clone(),
                        is_dir: false,
                        size: r.size,
                        mtime_ms: r.mtime_ms,
                        is_cached,
                        is_pinned: is_pinned(&r.rel_path),
                        item_count: 0,
                    },
                );
            }
        }

        let mut items: Vec<MobileBrowserItem> = Vec::new();
        for (dir_rel, children) in dir_children {
            let name = dir_rel.rsplit('/').next().unwrap_or(&dir_rel).to_string();
            let (total_f, cached_f) = dir_file_counts.get(&dir_rel).copied().unwrap_or((0, 0));
            items.push(MobileBrowserItem {
                name,
                rel_path: dir_rel.clone(),
                is_dir: true,
                size: dir_size.get(&dir_rel).copied().unwrap_or(0),
                mtime_ms: dir_mtime.get(&dir_rel).copied().unwrap_or(0),
                is_cached: total_f > 0 && total_f == cached_f,
                is_pinned: is_pinned(&dir_rel),
                item_count: children.len() as u32,
            });
        }
        items.extend(direct_files.into_values());
        items.sort_by(|a, b| {
            b.is_dir
                .cmp(&a.is_dir)
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        Ok(items)
    }

    pub fn list_all_folders(&self) -> Result<Vec<String>, ValiseError> {
        let active = self.db.list_files_meta(DEFAULT_VAULT_ID)?;
        let mut dirs: HashSet<String> = HashSet::new();
        for r in active.into_iter().filter(|r| !r.deleted) {
            let is_dir = r.file_hash == DIR_MARKER_HASH || (r.mode & 0o170000) == 0o040000;
            if is_dir {
                dirs.insert(r.rel_path.clone());
            }
            let mut cur = r.rel_path.as_str();
            while let Some((parent, _)) = cur.rsplit_once('/') {
                if parent.is_empty() {
                    break;
                }
                dirs.insert(parent.to_string());
                cur = parent;
            }
        }
        let mut list: Vec<String> = dirs.into_iter().collect();
        list.sort();
        Ok(list)
    }

    pub fn resolve_cached_blob_path(&self, rel_path: String) -> Option<String> {
        let clean = rel_path.trim().trim_matches('/');
        let rec = self.db.get_file(DEFAULT_VAULT_ID, clean).ok().flatten()?;
        if rec.deleted || rec.file_hash == DIR_MARKER_HASH {
            return None;
        }
        let p = blob_path_for_hash(&self.vault_dir, &rec.file_hash)?;
        if p.is_file() {
            Some(p.to_string_lossy().into_owned())
        } else {
            None
        }
    }

    pub fn cached_storage_summary(&self) -> MobileCacheSummary {
        let active = self
            .db
            .list_files_meta(DEFAULT_VAULT_ID)
            .unwrap_or_default();
        let mut cached_files = 0u32;
        let mut total_bytes = 0u64;
        let mut seen_blobs = HashSet::new();
        for rec in active {
            if rec.deleted || rec.file_hash == DIR_MARKER_HASH {
                continue;
            }
            if let Some(p) = blob_path_for_hash(&self.vault_dir, &rec.file_hash) {
                if let Ok(m) = fs::metadata(&p) {
                    if m.is_file() {
                        cached_files += 1;
                        if seen_blobs.insert(p) {
                            total_bytes += m.len();
                        }
                    }
                }
            }
        }
        MobileCacheSummary {
            cached_files,
            total_bytes,
        }
    }

    pub fn set_pinned(&self, rel_path: String, pinned: bool) -> Result<(), ValiseError> {
        self.db.set_pinned_path(&rel_path, pinned)?;
        Ok(())
    }

    pub fn list_pinned_paths(&self) -> Vec<String> {
        let mut v: Vec<String> = self
            .db
            .list_pinned_paths()
            .unwrap_or_default()
            .into_iter()
            .collect();
        v.sort();
        v
    }

    pub fn list_active_catalog_files(&self) -> Vec<MobileCatalogFile> {
        self.db
            .list_files_meta(DEFAULT_VAULT_ID)
            .unwrap_or_default()
            .into_iter()
            .filter(|r| !r.deleted)
            .map(|r| {
                let is_dir = r.file_hash == DIR_MARKER_HASH || (r.mode & 0o170000) == 0o040000;
                let is_cached = !is_dir
                    && blob_path_for_hash(&self.vault_dir, &r.file_hash)
                        .map(|p| p.is_file())
                        .unwrap_or(false);
                MobileCatalogFile {
                    rel_path: r.rel_path,
                    size: r.size,
                    mtime_ms: r.mtime_ms,
                    mode: r.mode,
                    file_hash: r.file_hash,
                    is_dir,
                    is_cached,
                }
            })
            .collect()
    }

    pub fn evict_local_cache(&self, rel_path: String) -> bool {
        let clean = rel_path.trim().trim_matches('/');
        let _ = self.db.set_pinned_path(clean, false);
        let Ok(Some(rec)) = self.db.get_file(DEFAULT_VAULT_ID, clean) else {
            return false;
        };
        if rec.deleted || rec.file_hash == DIR_MARKER_HASH || rec.file_hash.is_empty() {
            return false;
        }
        // Only remove the blob file if no other active pinned or un-evicted entry references this exact hash
        let other_uses = self
            .db
            .list_files_meta(DEFAULT_VAULT_ID)
            .unwrap_or_default()
            .into_iter()
            .any(|r| !r.deleted && r.rel_path != clean && r.file_hash == rec.file_hash);
        if other_uses {
            return false;
        }
        blob_path_for_hash(&self.vault_dir, &rec.file_hash)
            .map(|p| p.is_file() && fs::remove_file(p).is_ok())
            .unwrap_or(false)
    }

    pub fn clear_unpinned_cache(&self) -> u32 {
        let active = self
            .db
            .list_files_meta(DEFAULT_VAULT_ID)
            .unwrap_or_default();
        let pins = self.db.list_pinned_paths().unwrap_or_default();
        let is_pinned = |p: &str| {
            pins.contains(p) || pins.iter().any(|pin| p.starts_with(&format!("{pin}/")))
        };
        let pinned_hashes: HashSet<String> = active
            .iter()
            .filter(|r| !r.deleted && r.file_hash != DIR_MARKER_HASH && is_pinned(&r.rel_path))
            .map(|r| r.file_hash.clone())
            .collect();
        let mut freed = 0u32;
        let mut deleted_paths = HashSet::new();
        for r in &active {
            if r.deleted || r.file_hash == DIR_MARKER_HASH || is_pinned(&r.rel_path) {
                continue;
            }
            if !pinned_hashes.contains(&r.file_hash) {
                if let Some(p) = blob_path_for_hash(&self.vault_dir, &r.file_hash) {
                    if p.is_file() && deleted_paths.insert(p.clone()) && fs::remove_file(p).is_ok()
                    {
                        freed += 1;
                    }
                }
            }
        }
        freed
    }

    /// Travel/panic wipe: removes ALL local cached encrypted blobs and pins without emitting
    /// delete tombstones (workstation & server files remain completely untouched).
    pub fn wipe_all_cache_and_pins(&self) -> u32 {
        let _ = self.db.clear_all_pins();
        let bdir = self.vault_dir.join(BLOBS_DIR_NAME);
        let mut freed = 0u32;
        if let Ok(entries) = fs::read_dir(&bdir) {
            for e in entries.flatten() {
                if e.path().is_file() && fs::remove_file(e.path()).is_ok() {
                    freed += 1;
                }
            }
        }
        freed
    }

    pub fn list_trusted_peers(&self) -> Vec<MobileTrustedPeer> {
        self.db
            .list_trusted_peers()
            .unwrap_or_default()
            .into_iter()
            .map(|p| MobileTrustedPeer {
                device_id: p.device_id,
                device_name: p.device_name,
                identity_pub_b64: p.identity_pub_b64,
                last_addr: p.last_addr.unwrap_or_default(),
                is_blind_anchor: p.is_blind_anchor,
            })
            .collect()
    }

    pub fn list_pending_pairs(&self) -> Vec<MobilePendingPair> {
        self.db
            .list_pending_pairs()
            .unwrap_or_default()
            .into_iter()
            .map(|p| MobilePendingPair {
                device_id: p.device_id,
                device_name: p.device_name,
                identity_pub_b64: p.identity_pub_b64,
                sas_code: p.sas_code,
                remote_addr: p.remote_addr,
            })
            .collect()
    }

    pub fn approve_pending_pair(
        &self,
        device_id: String,
    ) -> Result<Option<MobileTrustedPeer>, ValiseError> {
        let approved = self.db.approve_pending_pair(&device_id)?;
        Ok(approved.map(|p| MobileTrustedPeer {
            device_id: p.device_id,
            device_name: p.device_name,
            identity_pub_b64: p.identity_pub_b64,
            last_addr: p.last_addr.unwrap_or_default(),
            is_blind_anchor: p.is_blind_anchor,
        }))
    }

    pub fn reject_pending_pair(&self, device_id: String) -> Result<(), ValiseError> {
        let _ = self.db.reject_pending_pair(&device_id)?;
        Ok(())
    }

    pub fn remove_trusted_peer(&self, device_id: String) -> Result<(), ValiseError> {
        let _ = self.db.remove_trusted_peer(&device_id)?;
        Ok(())
    }

    pub fn list_events(&self, limit: u32) -> Vec<MobileSyncEvent> {
        self.db
            .list_events(limit as usize)
            .unwrap_or_default()
            .into_iter()
            .map(|e| MobileSyncEvent {
                id: e.id,
                ts: e.ts,
                kind: e.kind,
                message: e.message,
            })
            .collect()
    }
}

impl ValiseMobileEngine {
    fn gc_unreferenced_blobs(&self) {
        let bdir = self.vault_dir.join(BLOBS_DIR_NAME);
        if !bdir.is_dir() {
            return;
        }
        let active_names: HashSet<String> = self
            .db
            .list_files_meta(DEFAULT_VAULT_ID)
            .unwrap_or_default()
            .into_iter()
            .filter(|r| !r.deleted && r.file_hash != DIR_MARKER_HASH && !r.file_hash.is_empty())
            .map(|r| format!("{}.vls", r.file_hash))
            .collect();
        if let Ok(entries) = fs::read_dir(&bdir) {
            for e in entries.flatten() {
                let p = e.path();
                if let Some(name) = p.file_name().and_then(|s| s.to_str()) {
                    if p.is_file() && !name.starts_with(TMP_PREFIX) && !active_names.contains(name)
                    {
                        let _ = fs::remove_file(p);
                    }
                }
            }
        }
    }

    fn move_item_to_full_path(&self, clean_old: &str, dest: &str) -> Result<String, ValiseError> {
        let clean_new = sanitize_rel_path(dest)?;
        if clean_new == clean_old || clean_new.starts_with(&format!("{clean_old}/")) {
            return Err(ValiseError::Message {
                msg: "Invalid move target".into(),
            });
        }
        let all = self.db.list_files(DEFAULT_VAULT_ID)?;
        let prefix = format!("{clean_old}/");
        let existing_by_path: HashMap<String, FileRecord> =
            all.iter().map(|r| (r.rel_path.clone(), r.clone())).collect();
        if existing_by_path.get(&clean_new).map(|r| !r.deleted).unwrap_or(false) {
            return Err(ValiseError::Message {
                msg: format!(
                    "An item named '{}' already exists there",
                    clean_new.rsplit('/').next().unwrap_or(&clean_new)
                ),
            });
        }
        let pins = self.db.list_pinned_paths().unwrap_or_default();

        for rec in all
            .into_iter()
            .filter(|r| !r.deleted && (r.rel_path == clean_old || r.rel_path.starts_with(&prefix)))
        {
            let suffix = &rec.rel_path[clean_old.len()..];
            let mapped = format!("{clean_new}{suffix}");
            let next_dest_ver = match existing_by_path.get(&mapped) {
                Some(prev) => increment_vv(&prev.version, &self.identity.device_id),
                None => {
                    let mut m = BTreeMap::new();
                    m.insert(self.identity.device_id.clone(), 1);
                    m
                }
            };
            self.db.upsert_file(&FileRecord {
                folder_id: DEFAULT_VAULT_ID.into(),
                rel_path: mapped.clone(),
                size: rec.size,
                mtime_ms: rec.mtime_ms,
                mode: rec.mode,
                deleted: false,
                file_hash: rec.file_hash.clone(),
                chunks: rec.chunks.clone(),
                version: next_dest_ver,
                modified_by: self.identity.device_id.clone(),
                updated_at: now_ms(),
            })?;
            let tomb_ver = increment_vv(&rec.version, &self.identity.device_id);
            self.db.upsert_file(&FileRecord {
                folder_id: DEFAULT_VAULT_ID.into(),
                rel_path: rec.rel_path.clone(),
                size: 0,
                mtime_ms: now_ms(),
                mode: rec.mode,
                deleted: true,
                file_hash: String::new(),
                chunks: Vec::new(),
                version: tomb_ver,
                modified_by: self.identity.device_id.clone(),
                updated_at: now_ms(),
            })?;
            if pins.contains(&rec.rel_path) {
                let _ = self.db.set_pinned_path(&rec.rel_path, false);
                let _ = self.db.set_pinned_path(&mapped, true);
            }
        }
        let _ = self.db.log_event(
            "move",
            DEFAULT_VAULT_ID,
            "",
            &format!("Moved {clean_old} -> {clean_new}"),
        );
        Ok(clean_new)
    }
}
