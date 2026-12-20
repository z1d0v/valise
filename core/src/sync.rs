use anyhow::{anyhow, bail, Context, Result};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use ring::digest::{Context as DigestContext, SHA256};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::Write;
use std::path::{Component, Path, PathBuf};
use std::sync::{Arc, RwLock};
use std::time::Instant;
use tokio::net::TcpStream;

use crate::chunker::{read_chunk_slice, ChunkMeta};
use crate::crypto::{
    handshake_client, handshake_server, DeviceIdentity, EncryptedStream, PeerHandshakeInfo,
    FRAME_TYPE_BLOCK, FRAME_TYPE_CONTROL,
};
use crate::protocol::{
    decode_block_frame, encode_block_frame, ControlMsg, FileEntryWire, FolderOffer,
};
use crate::scanner::{build_chunk_index, scan_folder};
use crate::state::{
    compare_vv, increment_vv, merge_vv, now_ms, FileRecord, FolderRecord, PendingPair, StateDb,
    TrustedPeer, VvOrdering,
};
use crate::{
    BLOCK_BATCH_SIZE, CHUNK_LIST_BATCH_SIZE, DIR_MARKER_HASH, DIR_MODE, INDEX_BATCH_SIZE,
    STAGE_DIR_NAME, TMP_PREFIX, TRASH_DIR_NAME,
};

fn is_dir_wire(entry: &FileEntryWire) -> bool {
    entry.file_hash == DIR_MARKER_HASH || (entry.mode & 0o170000) == 0o040000
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct TransferProgress {
    pub active: bool,
    pub phase: String, // "idle" | "pulling" | "pushing"
    pub peer_name: String,
    pub folder_id: String,
    pub current_file: String,
    pub files_done: usize,
    pub files_total: usize,
    pub bytes_done: u64,
    pub bytes_total: u64,
    pub speed_bps: u64,
}

pub type ProgressHandle = Arc<RwLock<TransferProgress>>;

pub fn new_progress_handle() -> ProgressHandle {
    Arc::new(RwLock::new(TransferProgress {
        active: false,
        phase: "idle".into(),
        ..Default::default()
    }))
}

fn set_progress(handle: &Option<ProgressHandle>, p: TransferProgress) {
    if let Some(h) = handle {
        if let Ok(mut w) = h.write() {
            *w = p;
        }
    }
}

fn clear_progress(handle: &Option<ProgressHandle>) {
    set_progress(
        handle,
        TransferProgress {
            active: false,
            phase: "idle".into(),
            ..Default::default()
        },
    );
}

#[derive(Default)]
pub struct PeerLockMap {
    locks: RwLock<HashMap<String, Arc<tokio::sync::Mutex<()>>>>,
}

impl PeerLockMap {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    fn get_or_create(&self, peer_id: &str) -> Arc<tokio::sync::Mutex<()>> {
        if let Ok(r) = self.locks.read() {
            if let Some(m) = r.get(peer_id) {
                return m.clone();
            }
        }
        let mut w = self.locks.write().unwrap();
        w.entry(peer_id.to_string())
            .or_insert_with(|| Arc::new(tokio::sync::Mutex::new(())))
            .clone()
    }

    pub fn is_busy(&self, peer_id: &str) -> bool {
        let lock = {
            let Ok(r) = self.locks.read() else {
                return false;
            };
            r.get(peer_id).cloned()
        };
        match lock {
            Some(m) => m.try_lock().is_err(),
            None => false,
        }
    }

    pub fn try_acquire_outbound(&self, peer_id: &str) -> Option<tokio::sync::OwnedMutexGuard<()>> {
        self.get_or_create(peer_id).try_lock_owned().ok()
    }

    pub async fn acquire_inbound(
        &self,
        local_device_id: &str,
        peer_id: &str,
    ) -> Result<tokio::sync::OwnedMutexGuard<()>> {
        let lock = self.get_or_create(peer_id);
        if let Ok(guard) = lock.clone().try_lock_owned() {
            return Ok(guard);
        }
        // Deterministic simultaneous-dial tie-breaker: larger ID yields its inbound immediately
        // so the smaller ID's outbound closes and releases its lock, avoiding AB-BA deadlock.
        if local_device_id > peer_id {
            bail!("session already active with peer {peer_id}");
        }
        tokio::time::timeout(std::time::Duration::from_secs(5), lock.lock_owned())
            .await
            .map_err(|_| anyhow!("session already active with peer {peer_id}"))
    }
}

#[derive(Clone, Default)]
pub struct SyncSessionOptions {
    pub progress: Option<ProgressHandle>,
    pub peer_locks: Option<Arc<PeerLockMap>>,
    pub fs_commit_lock: Option<Arc<std::sync::Mutex<()>>>,
}

#[derive(Debug, Clone, Default)]
pub struct SessionSummary {
    pub peer_id: String,
    pub peer_name: String,
    pub sas_code: String,
    pub trusted: bool,
    pub files_pulled: usize,
    pub files_pushed: usize,
    pub files_deleted: usize,
    pub conflicts: usize,
    pub bytes_received: u64,
    pub bytes_sent: u64,
    pub resumed_chunks: usize,
}

async fn send_ctrl(stream: &mut EncryptedStream, msg: &ControlMsg) -> Result<()> {
    let bytes = serde_json::to_vec(msg)?;
    stream.write_frame(FRAME_TYPE_CONTROL, &bytes).await
}

async fn recv_ctrl(stream: &mut EncryptedStream) -> Result<ControlMsg> {
    let (ft, body) = stream.read_frame().await?;
    if ft != FRAME_TYPE_CONTROL {
        bail!("expected control frame, got type {ft}");
    }
    Ok(serde_json::from_slice(&body)?)
}

fn validate_safe_rel_path(rel_path: &str) -> Result<PathBuf> {
    if rel_path.is_empty() || rel_path.starts_with('/') || rel_path.contains('\\') {
        bail!("unsafe relative path: {rel_path}");
    }
    let p = Path::new(rel_path);
    for comp in p.components() {
        match comp {
            Component::Normal(_) => {}
            _ => bail!("path traversal rejected: {rel_path}"),
        }
    }
    Ok(p.to_path_buf())
}

fn move_to_trash(root: &Path, rel_path: &str) -> Result<()> {
    let src = root.join(validate_safe_rel_path(rel_path)?);
    if !src.exists() {
        return Ok(());
    }
    let trash_base = root.join(TRASH_DIR_NAME).join(format!("{}", now_ms() / 1000));
    let dst = trash_base.join(rel_path);
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent)?;
    }
    if fs::rename(&src, &dst).is_err() {
        fs::copy(&src, &dst)?;
        fs::remove_file(&src)?;
    }
    Ok(())
}

fn make_conflict_rel_path(rel_path: &str, device_id: &str) -> String {
    let short_id = &device_id[..device_id.len().min(6)];
    let ts = now_ms() / 1000;
    let p = Path::new(rel_path);
    let parent = p.parent().and_then(|x| x.to_str()).unwrap_or("");
    let stem = p.file_stem().and_then(|x| x.to_str()).unwrap_or("file");
    let ext = p.extension().and_then(|x| x.to_str());
    let name = match ext {
        Some(e) => format!("{stem}.sync-conflict-{ts}-{short_id}.{e}"),
        None => format!("{stem}.sync-conflict-{ts}-{short_id}"),
    };
    if parent.is_empty() {
        name
    } else {
        format!("{parent}/{name}")
    }
}

fn set_file_mtime(path: &Path, mtime_ms: i64) {
    #[cfg(unix)]
    {
        use std::ffi::CString;
        use std::os::unix::ffi::OsStrExt;
        if let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) {
            let secs = mtime_ms / 1000;
            let nsecs = (mtime_ms % 1000) * 1_000_000;
            let times = [
                libc::timespec {
                    tv_sec: secs,
                    tv_nsec: nsecs,
                },
                libc::timespec {
                    tv_sec: secs,
                    tv_nsec: nsecs,
                },
            ];
            unsafe {
                libc::utimensat(libc::AT_FDCWD, cpath.as_ptr(), times.as_ptr(), 0);
            }
        }
    }
    #[cfg(not(unix))]
    {
        let _ = (path, mtime_ms);
    }
}

fn stage_chunk_path(stage_dir: &Path, hash: &str) -> Result<PathBuf> {
    if hash.is_empty() || !hash.chars().all(|c| c.is_ascii_hexdigit()) {
        bail!("invalid chunk hash: {hash}");
    }
    Ok(stage_dir.join(format!("{hash}.chk")))
}

fn find_valid_staged_chunk(
    peer_stage_dir: &Path,
    stage_root: &Path,
    hash: &str,
    expected_len: u32,
) -> Option<PathBuf> {
    if let Ok(p) = stage_chunk_path(peer_stage_dir, hash) {
        if fs::metadata(&p)
            .map(|m| m.is_file() && m.len() == expected_len as u64)
            .unwrap_or(false)
        {
            return Some(p);
        }
    }
    if let Ok(p) = stage_chunk_path(stage_root, hash) {
        if fs::metadata(&p)
            .map(|m| m.is_file() && m.len() == expected_len as u64)
            .unwrap_or(false)
        {
            return Some(p);
        }
    }
    None
}

fn read_chunk_from_stage_or_local(
    peer_stage_dir: &Path,
    stage_root: &Path,
    local_chunks: &HashMap<String, (String, ChunkMeta)>,
    root: &Path,
    hash: &str,
) -> Result<Vec<u8>> {
    let peer_staged = stage_chunk_path(peer_stage_dir, hash)?;
    if peer_staged.exists() {
        return Ok(fs::read(&peer_staged)?);
    }
    let root_staged = stage_chunk_path(stage_root, hash)?;
    if root_staged.exists() {
        return Ok(fs::read(&root_staged)?);
    }
    if let Some((src_rel, meta)) = local_chunks.get(hash) {
        return read_chunk_slice(&root.join(src_rel), meta.offset, meta.len);
    }
    Err(anyhow!("missing chunk {hash}"))
}

fn remove_staged_chunk(peer_stage_dir: &Path, stage_root: &Path, hash: &str) {
    if let Ok(p) = stage_chunk_path(peer_stage_dir, hash) {
        let _ = fs::remove_file(p);
    }
    if let Ok(p) = stage_chunk_path(stage_root, hash) {
        let _ = fs::remove_file(p);
    }
}

fn write_staged_chunk(stage_dir: &Path, hash: &str, data: &[u8]) -> Result<()> {
    fs::create_dir_all(stage_dir)?;
    let dst = stage_chunk_path(stage_dir, hash)?;
    let tmp = stage_dir.join(format!("{TMP_PREFIX}{}", uuid::Uuid::new_v4().simple()));
    fs::write(&tmp, data)?;
    fs::rename(&tmp, &dst)?;
    Ok(())
}

fn filter_offered_folders(db: &StateDb, peer: &TrustedPeer) -> Result<Vec<FolderRecord>> {
    let folders = db.list_folders()?;
    Ok(folders
        .into_iter()
        .filter(|f| {
            f.enabled
                && (peer.allowed_folders.is_empty()
                    || peer.allowed_folders.iter().any(|a| a == &f.folder_id))
        })
        .collect())
}

fn check_or_record_trust(
    db: &StateDb,
    peer_info: &PeerHandshakeInfo,
    remote_addr: &str,
    auto_trust_if_pairing: bool,
) -> Result<Option<TrustedPeer>> {
    let pub_b64 = B64.encode(&peer_info.identity_pub);
    if let Some(mut existing) = db.get_trusted_peer(&peer_info.device_id)? {
        if existing.identity_pub_b64 != pub_b64 {
            bail!(
                "SECURITY ALERT: peer {} presented a DIFFERENT public key!",
                peer_info.device_id
            );
        }
        existing.device_name = peer_info.device_name.clone();
        existing.last_seen = now_ms();
        existing.last_addr = Some(remote_addr.to_string());
        db.upsert_trusted_peer(&existing)?;
        return Ok(Some(existing));
    }

    if auto_trust_if_pairing {
        let now = now_ms();
        let tp = TrustedPeer {
            device_id: peer_info.device_id.clone(),
            device_name: peer_info.device_name.clone(),
            identity_pub_b64: pub_b64,
            paired_at: now,
            last_seen: now,
            last_addr: Some(remote_addr.to_string()),
            allowed_folders: Vec::new(),
        };
        db.upsert_trusted_peer(&tp)?;
        let _ = db.log_event(
            "paired",
            "",
            &tp.device_id,
            &format!("Paired with {} (SAS {})", tp.device_name, peer_info.sas_code),
        );
        return Ok(Some(tp));
    }

    db.record_pending_pair(&PendingPair {
        device_id: peer_info.device_id.clone(),
        device_name: peer_info.device_name.clone(),
        identity_pub_b64: pub_b64,
        sas_code: peer_info.sas_code.clone(),
        remote_addr: remote_addr.to_string(),
        seen_at: now_ms(),
    })?;
    let _ = db.log_event(
        "pair_request",
        "",
        &peer_info.device_id,
        &format!(
            "Pairing request from {} — verify SAS code {}",
            peer_info.device_name, peer_info.sas_code
        ),
    );
    Ok(None)
}

async fn scan_folder_locked(
    db: &StateDb,
    folder: &FolderRecord,
    local_device_id: &str,
    fs_commit_lock: &Option<Arc<std::sync::Mutex<()>>>,
) {
    let db = db.clone();
    let folder = folder.clone();
    let dev_id = local_device_id.to_string();
    let lock = fs_commit_lock.clone();
    let _ = tokio::task::spawn_blocking(move || {
        let _guard = lock.as_ref().and_then(|m| m.lock().ok());
        let _ = scan_folder(&db, &folder, &dev_id);
    })
    .await;
}

struct PendingPullFile {
    remote: FileEntryWire,
    existing_local: Option<FileRecord>,
    is_conflict: bool,
    local_copy_src: Option<String>,
}

#[allow(clippy::too_many_arguments)]
fn assemble_and_commit_file(
    folder: &FolderRecord,
    root: &Path,
    db: &StateDb,
    local_device_id: &str,
    peer_id: &str,
    pf: PendingPullFile,
    peer_stage_dir: &Path,
    stage_root: &Path,
    local_chunks: &HashMap<String, (String, ChunkMeta)>,
    fs_commit_lock: &Option<Arc<std::sync::Mutex<()>>>,
    conflicts: &mut usize,
    files_pulled: &mut usize,
    assembled_in_folder: &mut usize,
) -> Result<String> {
    let PendingPullFile {
        remote,
        existing_local,
        is_conflict,
        local_copy_src,
    } = pf;

    let target_rel = if is_conflict {
        let local = existing_local.as_ref().unwrap();
        let remote_wins =
            (remote.mtime_ms, &remote.modified_by) > (local.mtime_ms, &local.modified_by);
        if remote_wins {
            let conflict_rel = make_conflict_rel_path(&local.rel_path, local_device_id);
            let src = root.join(&local.rel_path);
            let dst = root.join(&conflict_rel);
            if src.exists() {
                if let Some(p) = dst.parent() {
                    fs::create_dir_all(p)?;
                }
                fs::copy(&src, &dst)?;
            }
            let mut conflict_rec = local.clone();
            conflict_rec.rel_path = conflict_rel.clone();
            conflict_rec.chunks = db.get_file_chunks(&folder.folder_id, &local.rel_path)?;
            conflict_rec.version = {
                let mut v = std::collections::BTreeMap::new();
                v.insert(local_device_id.to_string(), 1u64);
                v
            };
            conflict_rec.updated_at = now_ms();
            db.upsert_file(&conflict_rec)?;
            *conflicts += 1;
            let _ = db.log_event(
                "conflict",
                &folder.folder_id,
                peer_id,
                &format!(
                    "Conflict on {} -> saved local copy as {}",
                    remote.rel_path, conflict_rel
                ),
            );
            remote.rel_path.clone()
        } else {
            let kept_v = increment_vv(
                &merge_vv(&local.version, &remote.version),
                local_device_id,
            );
            db.update_file_version(
                &folder.folder_id,
                &local.rel_path,
                &kept_v,
                local_device_id,
            )?;

            let conflict_rel = make_conflict_rel_path(&remote.rel_path, &remote.modified_by);
            *conflicts += 1;
            let _ = db.log_event(
                "conflict",
                &folder.folder_id,
                peer_id,
                &format!(
                    "Conflict on {} -> saved remote copy as {}",
                    remote.rel_path, conflict_rel
                ),
            );
            conflict_rel
        }
    } else {
        remote.rel_path.clone()
    };

    let dst_path = root.join(validate_safe_rel_path(&target_rel)?);
    if let Some(parent) = dst_path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp_name = format!("{}{}", TMP_PREFIX, uuid::Uuid::new_v4().simple());
    let tmp_path = dst_path.parent().unwrap_or(root).join(tmp_name);

    let final_chunks = if let Some(ref src_rel) = local_copy_src {
        let src_path = root.join(validate_safe_rel_path(src_rel)?);
        fs::copy(&src_path, &tmp_path)
            .with_context(|| format!("failed local dedup copy from {}", src_path.display()))?;
        db.get_file_chunks(&folder.folder_id, src_rel)?
    } else {
        let mut out = File::create(&tmp_path)
            .with_context(|| format!("failed creating temp file {}", tmp_path.display()))?;
        let mut full_hasher = DigestContext::new(&SHA256);
        for c in &remote.chunks {
            let chunk_bytes = read_chunk_from_stage_or_local(
                peer_stage_dir,
                stage_root,
                local_chunks,
                root,
                &c.hash,
            )?;
            full_hasher.update(&chunk_bytes);
            out.write_all(&chunk_bytes)?;
        }
        out.sync_all()?;
        drop(out);

        let assembled_hash = hex::encode(full_hasher.finish().as_ref());
        if assembled_hash != remote.file_hash {
            let _ = fs::remove_file(&tmp_path);
            bail!(
                "integrity mismatch assembling {}: expected {}, got {}",
                target_rel,
                remote.file_hash,
                assembled_hash
            );
        }
        remote.chunks
    };

    set_file_mtime(&tmp_path, remote.mtime_ms);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if remote.mode != 0 {
            let _ = fs::set_permissions(&tmp_path, fs::Permissions::from_mode(remote.mode));
        }
    }

    let final_version = if is_conflict && target_rel == remote.rel_path {
        let local = existing_local.as_ref().unwrap();
        increment_vv(&merge_vv(&local.version, &remote.version), local_device_id)
    } else if is_conflict {
        let mut v = std::collections::BTreeMap::new();
        v.insert(local_device_id.to_string(), 1);
        v
    } else {
        remote.version.clone()
    };

    // Commit rename + SQLite row atomically with respect to folder scans so inotify never
    // observes an untracked file between fs::rename and db.upsert_file.
    {
        let _guard = fs_commit_lock.as_ref().and_then(|m| m.lock().ok());
        fs::rename(&tmp_path, &dst_path)?;
        db.upsert_file(&FileRecord {
            folder_id: folder.folder_id.clone(),
            rel_path: target_rel.clone(),
            size: remote.size,
            mtime_ms: remote.mtime_ms,
            mode: remote.mode,
            deleted: false,
            file_hash: remote.file_hash,
            chunks: final_chunks,
            version: final_version,
            modified_by: remote.modified_by,
            updated_at: now_ms(),
        })?;
    }

    *files_pulled += 1;
    *assembled_in_folder += 1;
    let _ = db.log_event(
        "pull",
        &folder.folder_id,
        peer_id,
        &format!("Synced {}", target_rel),
    );
    Ok(target_rel)
}

/// Pulling role: disk-streaming, resumable, incremental file-by-file batched block puller.
#[allow(clippy::too_many_arguments)]
async fn run_pull_phase(
    stream: &mut EncryptedStream,
    db: &StateDb,
    local_device_id: &str,
    peer_id: &str,
    peer_name: &str,
    shared_folders: &[FolderRecord],
    progress: &Option<ProgressHandle>,
    fs_commit_lock: &Option<Arc<std::sync::Mutex<()>>>,
) -> Result<(usize, usize, usize, u64, usize)> {
    let mut files_pulled = 0usize;
    let mut files_deleted = 0usize;
    let mut conflicts = 0usize;
    let mut bytes_received = 0u64;
    let mut resumed_chunks = 0usize;
    let started_at = Instant::now();

    for folder in shared_folders {
        // 1. Receive lightweight catalog metadata in bounded batches (chunks omitted)
        let mut remote_entries: Vec<FileEntryWire> = Vec::new();
        loop {
            match recv_ctrl(stream).await? {
                ControlMsg::FolderIndex {
                    folder_id,
                    entries,
                    has_more,
                } if folder_id == folder.folder_id => {
                    remote_entries.extend(entries);
                    if !has_more {
                        break;
                    }
                }
                other => bail!(
                    "expected FolderIndex for {}, got {:?}",
                    folder.folder_id,
                    other
                ),
            }
        }

        if folder.sync_mode == "send_only" {
            send_ctrl(
                stream,
                &ControlMsg::RequestFileChunks {
                    folder_id: folder.folder_id.clone(),
                    rel_paths: Vec::new(),
                },
            )
            .await?;
            match recv_ctrl(stream).await? {
                ControlMsg::FileChunksComplete { .. } => {}
                other => bail!("expected FileChunksComplete, got {:?}", other),
            }
            send_ctrl(
                stream,
                &ControlMsg::RequestBlocks {
                    folder_id: folder.folder_id.clone(),
                    hashes: Vec::new(),
                },
            )
            .await?;
            let _ = recv_ctrl(stream).await?;
            continue;
        }

        // Load lightweight metadata only — never deserializes chunks_json unless a download is needed
        let local_map: HashMap<String, FileRecord> = db
            .list_files_meta(&folder.folder_id)?
            .into_iter()
            .map(|r| (r.rel_path.clone(), r))
            .collect();
        let root = PathBuf::from(&folder.local_path);
        let stage_root = root.join(STAGE_DIR_NAME);
        let peer_stage_dir = stage_root.join(peer_id);

        // Exact content-hash index of existing local files (instant local copy for renames/moves!)
        let mut local_by_hash: HashMap<String, String> = HashMap::new();
        for rec in local_map.values() {
            if !rec.deleted
                && rec.file_hash != DIR_MARKER_HASH
                && !rec.file_hash.is_empty()
                && !local_by_hash.contains_key(&rec.file_hash)
            {
                if let Ok(safe) = validate_safe_rel_path(&rec.rel_path) {
                    if root.join(safe).is_file() {
                        local_by_hash.insert(rec.file_hash.clone(), rec.rel_path.clone());
                    }
                }
            }
        }

        let mut dir_actions: Vec<(FileEntryWire, Option<FileRecord>)> = Vec::new();
        let mut immediate_files: Vec<PendingPullFile> = Vec::new();
        let mut wire_files: Vec<PendingPullFile> = Vec::new();
        let mut delete_actions: Vec<FileEntryWire> = Vec::new();
        let mut tombstones: Vec<FileRecord> = Vec::new();
        let mut version_updates: Vec<(String, crate::protocol::VersionVector, String)> = Vec::new();
        let mut need_chunks_paths: Vec<String> = Vec::new();
        let mut need_chunks_seen: HashSet<String> = HashSet::new();

        let mut queue_pull = |remote: FileEntryWire,
                              existing: Option<FileRecord>,
                              is_conflict: bool| {
            if is_dir_wire(&remote) {
                dir_actions.push((remote, existing));
                return;
            }
            let local_copy = if remote.size > 0 {
                local_by_hash.get(&remote.file_hash).cloned()
            } else {
                None
            };
            if remote.size == 0 || local_copy.is_some() {
                immediate_files.push(PendingPullFile {
                    remote,
                    existing_local: existing,
                    is_conflict,
                    local_copy_src: local_copy,
                });
            } else {
                if need_chunks_seen.insert(remote.rel_path.clone()) {
                    need_chunks_paths.push(remote.rel_path.clone());
                }
                wire_files.push(PendingPullFile {
                    remote,
                    existing_local: existing,
                    is_conflict,
                    local_copy_src: None,
                });
            }
        };

        for remote in remote_entries {
            if validate_safe_rel_path(&remote.rel_path).is_err() {
                continue;
            }
            match local_map.get(&remote.rel_path) {
                None => {
                    if remote.deleted {
                        tombstones.push(FileRecord {
                            folder_id: folder.folder_id.clone(),
                            rel_path: remote.rel_path,
                            size: 0,
                            mtime_ms: remote.mtime_ms,
                            mode: remote.mode,
                            deleted: true,
                            file_hash: String::new(),
                            chunks: Vec::new(),
                            version: remote.version,
                            modified_by: remote.modified_by,
                            updated_at: now_ms(),
                        });
                    } else {
                        queue_pull(remote, None, false);
                    }
                }
                Some(local) => {
                    if local.deleted == remote.deleted && local.file_hash == remote.file_hash {
                        let merged = merge_vv(&local.version, &remote.version);
                        if merged != local.version {
                            version_updates.push((
                                local.rel_path.clone(),
                                merged,
                                local.modified_by.clone(),
                            ));
                        }
                        continue;
                    }

                    match compare_vv(&local.version, &remote.version) {
                        VvOrdering::Equal | VvOrdering::LocalDominates => {}
                        VvOrdering::RemoteDominates => {
                            if remote.deleted {
                                delete_actions.push(remote);
                            } else {
                                queue_pull(remote, Some(local.clone()), false);
                            }
                        }
                        VvOrdering::Concurrent => {
                            if local.deleted && !remote.deleted {
                                queue_pull(remote, Some(local.clone()), false);
                            } else if !local.deleted && remote.deleted {
                                let next_v = increment_vv(
                                    &merge_vv(&local.version, &remote.version),
                                    local_device_id,
                                );
                                version_updates.push((
                                    local.rel_path.clone(),
                                    next_v,
                                    local_device_id.to_string(),
                                ));
                            } else {
                                queue_pull(remote, Some(local.clone()), true);
                            }
                        }
                    }
                }
            }
        }

        let live_files_total = immediate_files.len() + wire_files.len();
        let mut assembled_in_folder = 0usize;

        // 1b. Materialize metadata updates & full directory hierarchy IMMEDIATELY so folders
        // appear right away in second 1 instead of waiting for bulk chunk transfers!
        for rec in tombstones {
            db.upsert_file(&rec)?;
        }
        for (rel, ver, mod_by) in version_updates {
            db.update_file_version(&folder.folder_id, &rel, &ver, &mod_by)?;
        }
        dir_actions.sort_by(|a, b| a.0.rel_path.len().cmp(&b.0.rel_path.len()));
        for (remote, existing_local) in dir_actions {
            let dst_path = root.join(validate_safe_rel_path(&remote.rel_path)?);
            let final_version = match existing_local.as_ref() {
                Some(local) => merge_vv(&local.version, &remote.version),
                None => remote.version.clone(),
            };
            {
                let _guard = fs_commit_lock.as_ref().and_then(|m| m.lock().ok());
                fs::create_dir_all(&dst_path)?;
                db.upsert_file(&FileRecord {
                    folder_id: folder.folder_id.clone(),
                    rel_path: remote.rel_path.clone(),
                    size: 0,
                    mtime_ms: remote.mtime_ms,
                    mode: DIR_MODE,
                    deleted: false,
                    file_hash: DIR_MARKER_HASH.to_string(),
                    chunks: Vec::new(),
                    version: final_version,
                    modified_by: remote.modified_by,
                    updated_at: now_ms(),
                })?;
            }
            let _ = db.log_event(
                "pull",
                &folder.folder_id,
                peer_id,
                &format!("Synced folder {}", remote.rel_path),
            );
        }

        // Materialize 0-byte files & local-hash dedup copies immediately before wire transfers
        let empty_local_chunks: HashMap<String, (String, ChunkMeta)> = HashMap::new();
        for pf in immediate_files {
            let target_rel = assemble_and_commit_file(
                folder,
                &root,
                db,
                local_device_id,
                peer_id,
                pf,
                &peer_stage_dir,
                &stage_root,
                &empty_local_chunks,
                fs_commit_lock,
                &mut conflicts,
                &mut files_pulled,
                &mut assembled_in_folder,
            )?;
            set_progress(
                progress,
                TransferProgress {
                    active: true,
                    phase: "pulling".into(),
                    peer_name: peer_name.to_string(),
                    folder_id: folder.folder_id.clone(),
                    current_file: target_rel,
                    files_done: assembled_in_folder,
                    files_total: live_files_total,
                    bytes_done: 0,
                    bytes_total: 0,
                    speed_bps: 0,
                },
            );
        }

        // 2. Lazily fetch chunk lists ONLY for files we genuinely need to download over the wire
        send_ctrl(
            stream,
            &ControlMsg::RequestFileChunks {
                folder_id: folder.folder_id.clone(),
                rel_paths: need_chunks_paths.clone(),
            },
        )
        .await?;

        let mut remote_chunks_map: HashMap<String, Vec<ChunkMeta>> = HashMap::new();
        loop {
            match recv_ctrl(stream).await? {
                ControlMsg::FileChunks {
                    folder_id,
                    rel_path,
                    chunks,
                } if folder_id == folder.folder_id => {
                    remote_chunks_map.entry(rel_path).or_default().extend(chunks);
                }
                ControlMsg::FileChunksComplete { folder_id } if folder_id == folder.folder_id => {
                    break;
                }
                ControlMsg::Error { message } => bail!("peer chunk list error: {message}"),
                other => bail!("expected FileChunks or FileChunksComplete, got {:?}", other),
            }
        }

        // Sort wire downloads smallest-first so documents & photos appear immediately in the first
        // seconds while large video/archive files stream smoothly afterward.
        wire_files.sort_by(|a, b| {
            a.remote
                .size
                .cmp(&b.remote.size)
                .then_with(|| a.remote.rel_path.cmp(&b.remote.rel_path))
        });

        // Attach received chunk lists and build local_chunks ONLY if we have wire downloads
        let local_chunks: HashMap<String, (String, ChunkMeta)> = if need_chunks_paths.is_empty() {
            HashMap::new()
        } else {
            build_chunk_index(db, &folder.folder_id)?
        };

        // Pre-stage any cross-file shared local chunks whose source file is also being overwritten
        // or deleted in this session so incremental assembly can never clobber a shared source.
        let mut mutated_paths: HashSet<String> = HashSet::new();
        for pf in &wire_files {
            mutated_paths.insert(pf.remote.rel_path.clone());
        }
        for del in &delete_actions {
            mutated_paths.insert(del.rel_path.clone());
        }

        let mut pending_files: Vec<Option<PendingPullFile>> = Vec::with_capacity(wire_files.len());
        let mut file_staged_hashes: Vec<Vec<String>> = Vec::with_capacity(wire_files.len());
        let mut remaining_missing: Vec<usize> = vec![0usize; wire_files.len()];
        let mut hash_to_files: HashMap<String, Vec<usize>> = HashMap::new();
        let mut staged_refcount: HashMap<String, usize> = HashMap::new();
        let mut needed_hashes: Vec<String> = Vec::new();
        let mut needed_seen: HashSet<String> = HashSet::new();
        let mut resumed_seen: HashSet<String> = HashSet::new();
        let mut bytes_total = 0u64;

        for (idx, mut pf) in wire_files.into_iter().enumerate() {
            if let Some(ch) = remote_chunks_map.remove(&pf.remote.rel_path) {
                pf.remote.chunks = ch;
            }
            let mut seen_in_file: HashSet<String> = HashSet::new();
            let mut staged_for_this_file: Vec<String> = Vec::new();
            for c in &pf.remote.chunks {
                if !seen_in_file.insert(c.hash.clone()) {
                    continue;
                }
                if find_valid_staged_chunk(&peer_stage_dir, &stage_root, &c.hash, c.len).is_some() {
                    if resumed_seen.insert(c.hash.clone()) {
                        resumed_chunks += 1;
                    }
                    *staged_refcount.entry(c.hash.clone()).or_insert(0) += 1;
                    staged_for_this_file.push(c.hash.clone());
                    continue;
                }
                if let Some((src_rel, meta)) = local_chunks.get(&c.hash) {
                    if src_rel != &pf.remote.rel_path && mutated_paths.contains(src_rel) {
                        if let Ok(bytes) =
                            read_chunk_slice(&root.join(src_rel), meta.offset, meta.len)
                        {
                            write_staged_chunk(&peer_stage_dir, &c.hash, &bytes)?;
                            *staged_refcount.entry(c.hash.clone()).or_insert(0) += 1;
                            staged_for_this_file.push(c.hash.clone());
                            continue;
                        }
                    } else {
                        continue;
                    }
                }
                remaining_missing[idx] += 1;
                hash_to_files.entry(c.hash.clone()).or_default().push(idx);
                *staged_refcount.entry(c.hash.clone()).or_insert(0) += 1;
                staged_for_this_file.push(c.hash.clone());
                if needed_seen.insert(c.hash.clone()) {
                    needed_hashes.push(c.hash.clone());
                    bytes_total += c.len as u64;
                }
            }
            pending_files.push(Some(pf));
            file_staged_hashes.push(staged_for_this_file);
        }

        // Helper to release staged chunks whose last dependent file has finished assembling.
        let release_staged_for_file = |hashes: &[String],
                                       refcounts: &mut HashMap<String, usize>,
                                       peer_stage_dir: &Path,
                                       stage_root: &Path| {
            for h in hashes {
                if let Some(cnt) = refcounts.get_mut(h) {
                    if *cnt <= 1 {
                        refcounts.remove(h);
                        remove_staged_chunk(peer_stage_dir, stage_root, h);
                    } else {
                        *cnt -= 1;
                    }
                }
            }
        };

        // Immediately assemble any files whose chunks were already 100% present locally/staged
        for idx in 0..pending_files.len() {
            if remaining_missing[idx] == 0 {
                if let Some(pf) = pending_files[idx].take() {
                    let target_rel = assemble_and_commit_file(
                        folder,
                        &root,
                        db,
                        local_device_id,
                        peer_id,
                        pf,
                        &peer_stage_dir,
                        &stage_root,
                        &local_chunks,
                        fs_commit_lock,
                        &mut conflicts,
                        &mut files_pulled,
                        &mut assembled_in_folder,
                    )?;
                    release_staged_for_file(
                        &file_staged_hashes[idx],
                        &mut staged_refcount,
                        &peer_stage_dir,
                        &stage_root,
                    );
                    set_progress(
                        progress,
                        TransferProgress {
                            active: true,
                            phase: "pulling".into(),
                            peer_name: peer_name.to_string(),
                            folder_id: folder.folder_id.clone(),
                            current_file: target_rel,
                            files_done: assembled_in_folder,
                            files_total: live_files_total,
                            bytes_done: 0,
                            bytes_total,
                            speed_bps: 0,
                        },
                    );
                }
            }
        }

        // Stream missing chunks directly to per-peer staging dir and assemble each file the instant
        // its final chunk arrives — keeping visible progress live and temp disk usage minimal!
        let mut folder_bytes_done = 0u64;
        for batch in needed_hashes.chunks(BLOCK_BATCH_SIZE) {
            send_ctrl(
                stream,
                &ControlMsg::RequestBlocks {
                    folder_id: folder.folder_id.clone(),
                    hashes: batch.to_vec(),
                },
            )
            .await?;

            loop {
                let (ft, body) = stream.read_frame().await?;
                if ft == FRAME_TYPE_BLOCK {
                    let (hash, data) = decode_block_frame(&body)?;
                    let mut h = DigestContext::new(&SHA256);
                    h.update(&data);
                    let actual = hex::encode(h.finish().as_ref());
                    if actual != hash {
                        bail!("corrupted block received: expected {hash}, got {actual}");
                    }
                    write_staged_chunk(&peer_stage_dir, &hash, &data)?;
                    bytes_received += data.len() as u64;
                    folder_bytes_done += data.len() as u64;

                    let mut active_label: Option<String> = None;
                    if let Some(waiters) = hash_to_files.remove(&hash) {
                        for file_idx in waiters {
                            if active_label.is_none() {
                                if let Some(ref pf) = pending_files[file_idx] {
                                    active_label = Some(pf.remote.rel_path.clone());
                                }
                            }
                            remaining_missing[file_idx] =
                                remaining_missing[file_idx].saturating_sub(1);
                            if remaining_missing[file_idx] == 0 {
                                if let Some(pf) = pending_files[file_idx].take() {
                                    let target_rel = assemble_and_commit_file(
                                        folder,
                                        &root,
                                        db,
                                        local_device_id,
                                        peer_id,
                                        pf,
                                        &peer_stage_dir,
                                        &stage_root,
                                        &local_chunks,
                                        fs_commit_lock,
                                        &mut conflicts,
                                        &mut files_pulled,
                                        &mut assembled_in_folder,
                                    )?;
                                    release_staged_for_file(
                                        &file_staged_hashes[file_idx],
                                        &mut staged_refcount,
                                        &peer_stage_dir,
                                        &stage_root,
                                    );
                                    active_label = Some(target_rel);
                                }
                            }
                        }
                    }

                    let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
                    set_progress(
                        progress,
                        TransferProgress {
                            active: true,
                            phase: "pulling".into(),
                            peer_name: peer_name.to_string(),
                            folder_id: folder.folder_id.clone(),
                            current_file: active_label.unwrap_or_else(|| {
                                format!("Syncing ({}/{})", assembled_in_folder, live_files_total)
                            }),
                            files_done: assembled_in_folder,
                            files_total: live_files_total,
                            bytes_done: folder_bytes_done,
                            bytes_total,
                            speed_bps: (bytes_received as f64 / elapsed) as u64,
                        },
                    );
                } else {
                    let msg: ControlMsg = serde_json::from_slice(&body)?;
                    match msg {
                        ControlMsg::BlocksComplete { .. } => break,
                        ControlMsg::Error { message } => bail!("peer block error: {message}"),
                        other => {
                            bail!("unexpected control frame during block transfer: {:?}", other)
                        }
                    }
                }
            }
        }

        // Send empty RequestBlocks sentinel to signal end of block pull for this folder
        send_ctrl(
            stream,
            &ControlMsg::RequestBlocks {
                folder_id: folder.folder_id.clone(),
                hashes: Vec::new(),
            },
        )
        .await?;
        let _ = recv_ctrl(stream).await?; // BlocksComplete sentinel ack

        // Verify no file was left incomplete (e.g., if peer reported missing chunks)
        if let Some(pf) = pending_files.into_iter().flatten().next() {
            bail!(
                "missing chunk(s) from peer while syncing {}",
                pf.remote.rel_path
            );
        }

        // Apply deletes deepest-path-first so files inside a deleted folder are trashed before removing the empty directory.
        delete_actions.sort_by(|a, b| b.rel_path.len().cmp(&a.rel_path.len()));
        for remote in delete_actions {
            let dst_path = root.join(validate_safe_rel_path(&remote.rel_path)?);
            {
                let _guard = fs_commit_lock.as_ref().and_then(|m| m.lock().ok());
                if is_dir_wire(&remote) || dst_path.is_dir() {
                    let _ = fs::remove_dir(&dst_path);
                } else {
                    move_to_trash(&root, &remote.rel_path)?;
                }
                db.upsert_file(&FileRecord {
                    folder_id: folder.folder_id.clone(),
                    rel_path: remote.rel_path.clone(),
                    size: 0,
                    mtime_ms: remote.mtime_ms,
                    mode: remote.mode,
                    deleted: true,
                    file_hash: String::new(),
                    chunks: Vec::new(),
                    version: remote.version,
                    modified_by: remote.modified_by,
                    updated_at: now_ms(),
                })?;
            }
            files_deleted += 1;
            let _ = db.log_event(
                "delete",
                &folder.folder_id,
                peer_id,
                &format!("Removed {} (deleted on peer)", remote.rel_path),
            );
        }

        // Clean empty staging dirs without disturbing any concurrent peer's active staging subdir
        let _ = fs::remove_dir(&peer_stage_dir);
        let _ = fs::remove_dir(&stage_root);
    }

    send_ctrl(
        stream,
        &ControlMsg::SyncDone {
            files_pulled,
            files_deleted,
            conflicts,
            bytes_received,
        },
    )
    .await?;

    Ok((
        files_pulled,
        files_deleted,
        conflicts,
        bytes_received,
        resumed_chunks,
    ))
}

/// Pushing role: sends FolderIndex and responds to bounded RequestBlocks batches until empty sentinel.
async fn run_push_phase(
    stream: &mut EncryptedStream,
    db: &StateDb,
    local_device_id: &str,
    peer_name: &str,
    shared_folders: &[FolderRecord],
    progress: &Option<ProgressHandle>,
    fs_commit_lock: &Option<Arc<std::sync::Mutex<()>>>,
) -> Result<(usize, u64)> {
    let mut bytes_sent = 0u64;
    let started_at = Instant::now();

    for folder in shared_folders {
        scan_folder_locked(db, folder, local_device_id, fs_commit_lock).await;
        let entries: Vec<FileEntryWire> = if folder.sync_mode == "receive_only" {
            Vec::new()
        } else {
            db.list_files_meta(&folder.folder_id)?
                .into_iter()
                .map(|r| r.to_wire_meta())
                .collect()
        };

        // 1. Stream lightweight catalog metadata in bounded frames (never exceeds MAX_FRAME_BYTES)
        if entries.is_empty() {
            send_ctrl(
                stream,
                &ControlMsg::FolderIndex {
                    folder_id: folder.folder_id.clone(),
                    entries: Vec::new(),
                    has_more: false,
                },
            )
            .await?;
        } else {
            let total_batches = entries.len().div_ceil(INDEX_BATCH_SIZE);
            for (i, batch) in entries.chunks(INDEX_BATCH_SIZE).enumerate() {
                send_ctrl(
                    stream,
                    &ControlMsg::FolderIndex {
                        folder_id: folder.folder_id.clone(),
                        entries: batch.to_vec(),
                        has_more: i + 1 < total_batches,
                    },
                )
                .await?;
            }
        }

        // 2. Lazily stream chunk lists ONLY for the files the puller actually wants to download
        let req_chunk_paths = match recv_ctrl(stream).await? {
            ControlMsg::RequestFileChunks {
                folder_id,
                rel_paths,
            } if folder_id == folder.folder_id => rel_paths,
            other => bail!("expected RequestFileChunks, got {:?}", other),
        };

        let mut chunk_index: HashMap<String, (String, ChunkMeta)> = HashMap::new();
        let mut expected_push_bytes = 0u64;
        let push_files_total = req_chunk_paths.len();
        let mut full_index_loaded = false;
        for rel_path in &req_chunk_paths {
            let chunks = db.get_file_chunks(&folder.folder_id, rel_path)?;
            for c in &chunks {
                if !chunk_index.contains_key(&c.hash) {
                    expected_push_bytes += c.len as u64;
                    chunk_index.insert(c.hash.clone(), (rel_path.clone(), c.clone()));
                }
            }
            for batch in chunks.chunks(CHUNK_LIST_BATCH_SIZE) {
                send_ctrl(
                    stream,
                    &ControlMsg::FileChunks {
                        folder_id: folder.folder_id.clone(),
                        rel_path: rel_path.clone(),
                        chunks: batch.to_vec(),
                    },
                )
                .await?;
            }
        }
        send_ctrl(
            stream,
            &ControlMsg::FileChunksComplete {
                folder_id: folder.folder_id.clone(),
            },
        )
        .await?;

        let root = PathBuf::from(&folder.local_path);
        let mut touched_push_files: HashSet<String> = HashSet::new();

        // 3. Stream requested blocks in bounded batches
        loop {
            let requested = match recv_ctrl(stream).await? {
                ControlMsg::RequestBlocks { folder_id, hashes }
                    if folder_id == folder.folder_id =>
                {
                    hashes
                }
                other => bail!("expected RequestBlocks, got {:?}", other),
            };

            if requested.is_empty() {
                send_ctrl(
                    stream,
                    &ControlMsg::BlocksComplete {
                        folder_id: folder.folder_id.clone(),
                        sent_count: 0,
                        missing_hashes: Vec::new(),
                    },
                )
                .await?;
                break;
            }

            if !full_index_loaded && requested.iter().any(|h| !chunk_index.contains_key(h)) {
                chunk_index.extend(build_chunk_index(db, &folder.folder_id)?);
                full_index_loaded = true;
            }

            let mut sent_count = 0usize;
            let mut missing_hashes = Vec::new();
            for hash in requested {
                if let Some((rel_path, meta)) = chunk_index.get(&hash) {
                    match read_chunk_slice(&root.join(rel_path), meta.offset, meta.len) {
                        Ok(bytes) => {
                            bytes_sent += bytes.len() as u64;
                            let frame = encode_block_frame(&hash, &bytes);
                            stream.write_frame(FRAME_TYPE_BLOCK, &frame).await?;
                            sent_count += 1;
                            touched_push_files.insert(rel_path.clone());
                            let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
                            set_progress(
                                progress,
                                TransferProgress {
                                    active: true,
                                    phase: "pushing".into(),
                                    peer_name: peer_name.to_string(),
                                    folder_id: folder.folder_id.clone(),
                                    current_file: rel_path.clone(),
                                    files_done: touched_push_files.len(),
                                    files_total: push_files_total.max(touched_push_files.len()),
                                    bytes_done: bytes_sent,
                                    bytes_total: expected_push_bytes.max(bytes_sent),
                                    speed_bps: (bytes_sent as f64 / elapsed) as u64,
                                },
                            );
                        }
                        Err(_) => missing_hashes.push(hash),
                    }
                } else {
                    missing_hashes.push(hash);
                }
            }

            send_ctrl(
                stream,
                &ControlMsg::BlocksComplete {
                    folder_id: folder.folder_id.clone(),
                    sent_count,
                    missing_hashes,
                },
            )
            .await?;
        }
    }

    let peer_pulled = match recv_ctrl(stream).await? {
        ControlMsg::SyncDone { files_pulled, .. } => files_pulled,
        other => bail!("expected SyncDone, got {:?}", other),
    };

    Ok((peer_pulled, bytes_sent))
}

pub async fn handle_incoming_session(
    stream: TcpStream,
    identity: &DeviceIdentity,
    device_name: &str,
    db: &StateDb,
    pairing_mode_open: bool,
) -> Result<SessionSummary> {
    handle_incoming_session_with_options(
        stream,
        identity,
        device_name,
        db,
        pairing_mode_open,
        SyncSessionOptions::default(),
    )
    .await
}

pub async fn handle_incoming_session_with_progress(
    stream: TcpStream,
    identity: &DeviceIdentity,
    device_name: &str,
    db: &StateDb,
    pairing_mode_open: bool,
    progress: Option<ProgressHandle>,
) -> Result<SessionSummary> {
    handle_incoming_session_with_options(
        stream,
        identity,
        device_name,
        db,
        pairing_mode_open,
        SyncSessionOptions {
            progress,
            ..Default::default()
        },
    )
    .await
}

pub async fn handle_incoming_session_with_options(
    stream: TcpStream,
    identity: &DeviceIdentity,
    device_name: &str,
    db: &StateDb,
    pairing_mode_open: bool,
    opts: SyncSessionOptions,
) -> Result<SessionSummary> {
    let remote_addr = stream
        .peer_addr()
        .map(|a| format!("{}:{}", a.ip(), crate::DEFAULT_SYNC_PORT))
        .unwrap_or_else(|_| "unknown".into());
    // Handshake and trust negotiation run completely lock-free so pairing requests and
    // sessions from other devices NEVER stall behind a multi-GB transfer to a different peer.
    let (mut enc, peer_info) = tokio::time::timeout(
        std::time::Duration::from_secs(10),
        handshake_server(stream, identity, device_name),
    )
    .await
    .map_err(|_| anyhow!("handshake timed out from {remote_addr}"))??;
    if peer_info.device_id == identity.device_id {
        bail!("ignoring self-connection from {remote_addr}");
    }

    let mut summary = SessionSummary {
        peer_id: peer_info.device_id.clone(),
        peer_name: peer_info.device_name.clone(),
        sas_code: peer_info.sas_code.clone(),
        ..Default::default()
    };

    let trusted_peer = check_or_record_trust(db, &peer_info, &remote_addr, pairing_mode_open)?;
    let is_trusted = trusted_peer.is_some();

    send_ctrl(
        &mut enc,
        &ControlMsg::TrustStatus {
            trusted: is_trusted,
            pairing_pending: !is_trusted,
            message: if is_trusted {
                "trusted".into()
            } else {
                format!(
                    "Awaiting approval on {device_name} (SAS {})",
                    peer_info.sas_code
                )
            },
        },
    )
    .await?;

    let client_trust = recv_ctrl(&mut enc).await?;
    let client_trusted = matches!(client_trust, ControlMsg::TrustStatus { trusted: true, .. });

    if !is_trusted || !client_trusted {
        summary.trusted = false;
        return Ok(summary);
    }

    summary.trusted = true;
    let peer = trusted_peer.unwrap();

    // Per-peer lock: different peers sync fully concurrently; duplicate connections from the
    // exact same peer serialize cleanly without AB-BA deadlock.
    let _peer_guard = if let Some(ref locks) = opts.peer_locks {
        Some(locks.acquire_inbound(&identity.device_id, &peer.device_id).await?)
    } else {
        None
    };

    let my_folders = filter_offered_folders(db, &peer)?;
    let client_folders = match recv_ctrl(&mut enc).await? {
        ControlMsg::FolderList { folders } => folders,
        other => bail!("expected FolderList from client, got {:?}", other),
    };
    send_ctrl(
        &mut enc,
        &ControlMsg::FolderList {
            folders: my_folders
                .iter()
                .map(|f| FolderOffer {
                    folder_id: f.folder_id.clone(),
                    label: f.label.clone(),
                    sync_mode: f.sync_mode.clone(),
                })
                .collect(),
        },
    )
    .await?;

    let client_ids: HashSet<String> = client_folders.into_iter().map(|f| f.folder_id).collect();
    let mut shared: Vec<FolderRecord> = my_folders
        .into_iter()
        .filter(|f| client_ids.contains(&f.folder_id))
        .collect();
    shared.sort_by(|a, b| a.folder_id.cmp(&b.folder_id));

    let res = async {
        set_progress(
            &opts.progress,
            TransferProgress {
                active: true,
                phase: "syncing".into(),
                peer_name: peer.device_name.clone(),
                folder_id: String::new(),
                current_file: format!("Syncing with {}", peer.device_name),
                ..Default::default()
            },
        );
        let (pushed, bytes_sent) = run_push_phase(
            &mut enc,
            db,
            &identity.device_id,
            &peer.device_name,
            &shared,
            &opts.progress,
            &opts.fs_commit_lock,
        )
        .await?;
        let (pulled, deleted, conflicts, bytes_received, resumed) = run_pull_phase(
            &mut enc,
            db,
            &identity.device_id,
            &peer.device_id,
            &peer.device_name,
            &shared,
            &opts.progress,
            &opts.fs_commit_lock,
        )
        .await?;
        Ok::<_, anyhow::Error>((
            pushed,
            bytes_sent,
            pulled,
            deleted,
            conflicts,
            bytes_received,
            resumed,
        ))
    }
    .await;

    clear_progress(&opts.progress);
    let (pushed, bytes_sent, pulled, deleted, conflicts, bytes_received, resumed) = res?;
    summary.files_pushed = pushed;
    summary.bytes_sent = bytes_sent;
    summary.files_pulled = pulled;
    summary.files_deleted = deleted;
    summary.conflicts = conflicts;
    summary.bytes_received = bytes_received;
    summary.resumed_chunks = resumed;
    Ok(summary)
}

pub async fn sync_with_peer(
    addr: &str,
    identity: &DeviceIdentity,
    device_name: &str,
    db: &StateDb,
    trust_peer_now: bool,
) -> Result<SessionSummary> {
    sync_with_peer_with_options(
        addr,
        identity,
        device_name,
        db,
        trust_peer_now,
        SyncSessionOptions::default(),
    )
    .await
}

pub async fn sync_with_peer_progress(
    addr: &str,
    identity: &DeviceIdentity,
    device_name: &str,
    db: &StateDb,
    trust_peer_now: bool,
    progress: Option<ProgressHandle>,
) -> Result<SessionSummary> {
    sync_with_peer_with_options(
        addr,
        identity,
        device_name,
        db,
        trust_peer_now,
        SyncSessionOptions {
            progress,
            ..Default::default()
        },
    )
    .await
}

pub async fn sync_with_peer_with_options(
    addr: &str,
    identity: &DeviceIdentity,
    device_name: &str,
    db: &StateDb,
    trust_peer_now: bool,
    opts: SyncSessionOptions,
) -> Result<SessionSummary> {
    let stream = tokio::time::timeout(
        std::time::Duration::from_secs(4),
        TcpStream::connect(addr),
    )
    .await
    .map_err(|_| anyhow!("timed out connecting to peer at {addr}"))?
    .with_context(|| format!("failed connecting to peer at {addr}"))?;
    let (mut enc, peer_info) = tokio::time::timeout(
        std::time::Duration::from_secs(10),
        handshake_client(stream, identity, device_name),
    )
    .await
    .map_err(|_| anyhow!("handshake timed out with {addr}"))??;
    if peer_info.device_id == identity.device_id {
        bail!("refusing self-connection to {addr}");
    }

    let mut summary = SessionSummary {
        peer_id: peer_info.device_id.clone(),
        peer_name: peer_info.device_name.clone(),
        sas_code: peer_info.sas_code.clone(),
        ..Default::default()
    };

    let server_trust = recv_ctrl(&mut enc).await?;
    let server_trusted = matches!(server_trust, ControlMsg::TrustStatus { trusted: true, .. });

    let trusted_peer = check_or_record_trust(db, &peer_info, addr, trust_peer_now)?;
    let is_trusted = trusted_peer.is_some();

    send_ctrl(
        &mut enc,
        &ControlMsg::TrustStatus {
            trusted: is_trusted,
            pairing_pending: !is_trusted,
            message: if is_trusted {
                "trusted".into()
            } else {
                format!(
                    "Awaiting approval on {device_name} (SAS {})",
                    peer_info.sas_code
                )
            },
        },
    )
    .await?;

    if !is_trusted || !server_trusted {
        summary.trusted = false;
        return Ok(summary);
    }

    summary.trusted = true;
    let peer = trusted_peer.unwrap();

    // Per-peer outbound lock: non-blocking so duplicate dials to an already-syncing peer
    // exit cleanly without blocking other peers or deadlocking.
    let _peer_guard = if let Some(ref locks) = opts.peer_locks {
        match locks.try_acquire_outbound(&peer.device_id) {
            Some(g) => Some(g),
            None => bail!("session already active with {}", peer.device_name),
        }
    } else {
        None
    };

    let my_folders = filter_offered_folders(db, &peer)?;
    send_ctrl(
        &mut enc,
        &ControlMsg::FolderList {
            folders: my_folders
                .iter()
                .map(|f| FolderOffer {
                    folder_id: f.folder_id.clone(),
                    label: f.label.clone(),
                    sync_mode: f.sync_mode.clone(),
                })
                .collect(),
        },
    )
    .await?;

    let server_folders = match recv_ctrl(&mut enc).await? {
        ControlMsg::FolderList { folders } => folders,
        other => bail!("expected FolderList from server, got {:?}", other),
    };

    let server_ids: HashSet<String> = server_folders.into_iter().map(|f| f.folder_id).collect();
    let mut shared: Vec<FolderRecord> = my_folders
        .into_iter()
        .filter(|f| server_ids.contains(&f.folder_id))
        .collect();
    shared.sort_by(|a, b| a.folder_id.cmp(&b.folder_id));

    for folder in &shared {
        scan_folder_locked(db, folder, &identity.device_id, &opts.fs_commit_lock).await;
    }

    let res = async {
        set_progress(
            &opts.progress,
            TransferProgress {
                active: true,
                phase: "syncing".into(),
                peer_name: peer.device_name.clone(),
                folder_id: String::new(),
                current_file: format!("Syncing with {}", peer.device_name),
                ..Default::default()
            },
        );
        let (pulled, deleted, conflicts, bytes_received, resumed) = run_pull_phase(
            &mut enc,
            db,
            &identity.device_id,
            &peer.device_id,
            &peer.device_name,
            &shared,
            &opts.progress,
            &opts.fs_commit_lock,
        )
        .await?;
        let (pushed, bytes_sent) = run_push_phase(
            &mut enc,
            db,
            &identity.device_id,
            &peer.device_name,
            &shared,
            &opts.progress,
            &opts.fs_commit_lock,
        )
        .await?;
        Ok::<_, anyhow::Error>((
            pulled,
            deleted,
            conflicts,
            bytes_received,
            resumed,
            pushed,
            bytes_sent,
        ))
    }
    .await;

    clear_progress(&opts.progress);
    let (pulled, deleted, conflicts, bytes_received, resumed, pushed, bytes_sent) = res?;
    summary.files_pulled = pulled;
    summary.files_deleted = deleted;
    summary.conflicts = conflicts;
    summary.bytes_received = bytes_received;
    summary.resumed_chunks = resumed;
    summary.files_pushed = pushed;
    summary.bytes_sent = bytes_sent;
    Ok(summary)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chunker::chunk_bytes;
    use crate::scanner::{list_conflicts, list_trash, resolve_conflict, restore_trash_item};
    use tempfile::TempDir;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn test_full_bidirectional_sync_and_conflict_resolution() {
        let dir_a = TempDir::new().unwrap();
        let dir_b = TempDir::new().unwrap();

        let vault_a = dir_a.path().join("docs");
        let vault_b = dir_b.path().join("docs");
        fs::create_dir_all(&vault_a).unwrap();
        fs::create_dir_all(&vault_b).unwrap();

        fs::write(vault_a.join("from_server.txt"), b"hello from server").unwrap();
        fs::write(vault_b.join("from_pc.txt"), b"hello from pc").unwrap();

        let id_a = DeviceIdentity::load_or_generate(&dir_a.path().join("id.key")).unwrap();
        let id_b = DeviceIdentity::load_or_generate(&dir_b.path().join("id.key")).unwrap();

        let db_a = StateDb::open(&dir_a.path().join("state.db")).unwrap();
        let db_b = StateDb::open(&dir_b.path().join("state.db")).unwrap();

        db_a.upsert_folder("docs", "Docs", vault_a.to_str().unwrap(), true, "send_receive")
            .unwrap();
        db_b.upsert_folder("docs", "Docs", vault_b.to_str().unwrap(), true, "send_receive")
            .unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap().to_string();

        let server_task = tokio::spawn({
            let db_a = db_a.clone();
            async move {
                let (sock, _) = listener.accept().await.unwrap();
                let res = handle_incoming_session(sock, &id_a, "server", &db_a, true)
                    .await
                    .unwrap();
                (res, id_a, listener)
            }
        });

        let summary = sync_with_peer(&addr, &id_b, "pc", &db_b, true)
            .await
            .unwrap();
        let (srv_res, id_a_back, listener) = server_task.await.unwrap();

        assert!(summary.trusted && srv_res.trusted);
        assert_eq!(
            fs::read_to_string(vault_b.join("from_server.txt")).unwrap(),
            "hello from server"
        );
        assert_eq!(
            fs::read_to_string(vault_a.join("from_pc.txt")).unwrap(),
            "hello from pc"
        );

        // Offline conflict -> non-destructive conflict copy -> resolve via API helper!
        std::thread::sleep(std::time::Duration::from_millis(20));
        fs::write(vault_a.join("from_server.txt"), b"edited on server").unwrap();
        std::thread::sleep(std::time::Duration::from_millis(20));
        fs::write(vault_b.join("from_server.txt"), b"edited on pc later").unwrap();

        let server_task2 = tokio::spawn({
            let db_a = db_a.clone();
            async move {
                let (sock, _) = listener.accept().await.unwrap();
                handle_incoming_session(sock, &id_a_back, "server", &db_a, false)
                    .await
                    .unwrap()
            }
        });

        let summary2 = sync_with_peer(&addr, &id_b, "pc", &db_b, false)
            .await
            .unwrap();
        let _ = server_task2.await.unwrap();

        assert_eq!(summary2.conflicts, 1);
        let conflicts = list_conflicts(&db_b).unwrap();
        assert_eq!(conflicts.len(), 1);
        resolve_conflict(
            &db_b,
            &id_b.device_id,
            "docs",
            &conflicts[0].conflict_rel_path,
            "keep_canonical",
        )
        .unwrap();
        assert_eq!(list_conflicts(&db_b).unwrap().len(), 0);
        // The discarded conflict copy is safely in .lanvault-trash and restorable!
        let trash = list_trash(&db_b).unwrap();
        assert_eq!(trash.len(), 1);
        restore_trash_item(&db_b, &id_b.device_id, "docs", &trash[0].trash_id).unwrap();
        assert_eq!(list_conflicts(&db_b).unwrap().len(), 1);
    }

    #[tokio::test]
    async fn test_large_streaming_and_resumable_stage_chunks() {
        let dir_a = TempDir::new().unwrap();
        let dir_b = TempDir::new().unwrap();
        let vault_a = dir_a.path().join("media");
        let vault_b = dir_b.path().join("media");
        fs::create_dir_all(&vault_a).unwrap();
        fs::create_dir_all(&vault_b).unwrap();

        // Generate a 4.5 MiB pseudo-random binary file (70+ FastCDC chunks -> multiple batches!)
        let mut big = vec![0u8; 4 * 1024 * 1024 + 512 * 1024];
        let mut x: u64 = 0x9988_7766_5544_3322;
        for b in &mut big {
            x = x.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            *b = (x >> 56) as u8;
        }
        fs::write(vault_a.join("clip.bin"), &big).unwrap();

        // Pre-stage half the chunks on B to simulate resuming after a Wi-Fi drop!
        let chunked = chunk_bytes(&big);
        let half = chunked.chunks.len() / 2;
        let stage_dir = vault_b.join(STAGE_DIR_NAME);
        for c in &chunked.chunks[..half] {
            let slice = &big[c.offset as usize..c.offset as usize + c.len as usize];
            write_staged_chunk(&stage_dir, &c.hash, slice).unwrap();
        }

        let id_a = DeviceIdentity::load_or_generate(&dir_a.path().join("id.key")).unwrap();
        let id_b = DeviceIdentity::load_or_generate(&dir_b.path().join("id.key")).unwrap();
        let db_a = StateDb::open(&dir_a.path().join("state.db")).unwrap();
        let db_b = StateDb::open(&dir_b.path().join("state.db")).unwrap();
        db_a.upsert_folder("media", "Media", vault_a.to_str().unwrap(), true, "send_receive")
            .unwrap();
        db_b.upsert_folder("media", "Media", vault_b.to_str().unwrap(), true, "send_receive")
            .unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap().to_string();

        let srv = tokio::spawn({
            let db_a = db_a.clone();
            async move {
                let (sock, _) = listener.accept().await.unwrap();
                handle_incoming_session(sock, &id_a, "server", &db_a, true)
                    .await
                    .unwrap()
            }
        });

        let summary = sync_with_peer(&addr, &id_b, "pc", &db_b, true)
            .await
            .unwrap();
        let _ = srv.await.unwrap();

        assert!(summary.trusted);
        assert_eq!(summary.files_pulled, 1);
        assert_eq!(summary.resumed_chunks, half, "must resume pre-staged chunks without re-transferring!");
        assert!(summary.bytes_received < (big.len() as u64) * 3 / 4);
        assert_eq!(fs::read(vault_b.join("clip.bin")).unwrap(), big);
        assert!(!stage_dir.exists(), "staging directory must be cleaned after completion");
    }

    #[tokio::test]
    async fn test_three_node_triangle_and_soft_delete_trash() {
        let d_srv = TempDir::new().unwrap();
        let d_pc = TempDir::new().unwrap();
        let d_phone = TempDir::new().unwrap();

        let v_srv = d_srv.path().join("vault");
        let v_pc = d_pc.path().join("vault");
        let v_phone = d_phone.path().join("vault");
        fs::create_dir_all(&v_srv).unwrap();
        fs::create_dir_all(&v_pc).unwrap();
        fs::create_dir_all(&v_phone).unwrap();

        fs::write(v_srv.join("notes.md"), b"# Notes v1").unwrap();
        fs::write(v_srv.join("old.txt"), b"remove me later").unwrap();

        let id_srv = DeviceIdentity::load_or_generate(&d_srv.path().join("id.key")).unwrap();
        let id_pc = DeviceIdentity::load_or_generate(&d_pc.path().join("id.key")).unwrap();
        let id_phone = DeviceIdentity::load_or_generate(&d_phone.path().join("id.key")).unwrap();

        let db_srv = StateDb::open(&d_srv.path().join("state.db")).unwrap();
        let db_pc = StateDb::open(&d_pc.path().join("state.db")).unwrap();
        let db_phone = StateDb::open(&d_phone.path().join("state.db")).unwrap();

        for (db, path) in [(&db_srv, &v_srv), (&db_pc, &v_pc), (&db_phone, &v_phone)] {
            db.upsert_folder("notes", "Notes", path.to_str().unwrap(), true, "send_receive")
                .unwrap();
        }

        let srv_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let srv_addr = srv_listener.local_addr().unwrap().to_string();
        let srv_t1 = tokio::spawn({
            let db = db_srv.clone();
            let id = DeviceIdentity::load_or_generate(&d_srv.path().join("id.key")).unwrap();
            async move {
                let (s, _) = srv_listener.accept().await.unwrap();
                let _ = handle_incoming_session(s, &id, "omarchy-server", &db, true)
                    .await
                    .unwrap();
                srv_listener
            }
        });
        let r1 = sync_with_peer(&srv_addr, &id_pc, "omarchy-pc", &db_pc, true)
            .await
            .unwrap();
        let srv_listener = srv_t1.await.unwrap();
        assert!(r1.trusted);

        let pc_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let pc_addr = pc_listener.local_addr().unwrap().to_string();
        let pc_t1 = tokio::spawn({
            let db = db_pc.clone();
            let id = DeviceIdentity::load_or_generate(&d_pc.path().join("id.key")).unwrap();
            async move {
                let (s, _) = pc_listener.accept().await.unwrap();
                let _ = handle_incoming_session(s, &id, "omarchy-pc", &db, true)
                    .await
                    .unwrap();
                pc_listener
            }
        });
        let _ = sync_with_peer(&pc_addr, &id_phone, "android-phone", &db_phone, true)
            .await
            .unwrap();
        let pc_listener = pc_t1.await.unwrap();

        std::thread::sleep(std::time::Duration::from_millis(20));
        fs::write(v_phone.join("notes.md"), b"# Notes v2 from Android").unwrap();
        fs::remove_file(v_phone.join("old.txt")).unwrap();

        let pc_t2 = tokio::spawn({
            let db = db_pc.clone();
            let id = DeviceIdentity::load_or_generate(&d_pc.path().join("id.key")).unwrap();
            async move {
                let (s, _) = pc_listener.accept().await.unwrap();
                handle_incoming_session(s, &id, "omarchy-pc", &db, false)
                    .await
                    .unwrap()
            }
        });
        let _ = sync_with_peer(&pc_addr, &id_phone, "android-phone", &db_phone, false)
            .await
            .unwrap();
        let _ = pc_t2.await.unwrap();

        let srv_t2 = tokio::spawn({
            let db = db_srv.clone();
            async move {
                let (s, _) = srv_listener.accept().await.unwrap();
                handle_incoming_session(s, &id_srv, "omarchy-server", &db, false)
                    .await
                    .unwrap()
            }
        });
        let _ = sync_with_peer(&srv_addr, &id_pc, "omarchy-pc", &db_pc, false)
            .await
            .unwrap();
        let _ = srv_t2.await.unwrap();

        assert_eq!(
            fs::read_to_string(v_srv.join("notes.md")).unwrap(),
            "# Notes v2 from Android"
        );
        assert!(!v_srv.join("old.txt").exists());
        let trash = list_trash(&db_srv).unwrap();
        assert_eq!(trash.len(), 1);
        assert_eq!(trash[0].original_rel_path, "old.txt");
    }

    #[tokio::test]
    async fn test_empty_folder_sync_and_delete() {
        let d_a = tempfile::tempdir().unwrap();
        let d_b = tempfile::tempdir().unwrap();
        let v_a = d_a.path().join("vault");
        let v_b = d_b.path().join("vault");
        fs::create_dir_all(v_a.join("Projects/EmptyNested")).unwrap();
        fs::create_dir_all(v_b.join("FromB")).unwrap();

        let id_a = DeviceIdentity::load_or_generate(&d_a.path().join("id.key")).unwrap();
        let id_b = DeviceIdentity::load_or_generate(&d_b.path().join("id.key")).unwrap();
        let db_a = StateDb::open(&d_a.path().join("state.db")).unwrap();
        let db_b = StateDb::open(&d_b.path().join("state.db")).unwrap();
        db_a.upsert_folder("vault", "Vault", v_a.to_str().unwrap(), true, "send_receive").unwrap();
        db_b.upsert_folder("vault", "Vault", v_b.to_str().unwrap(), true, "send_receive").unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap().to_string();

        // Sync 1: empty folders propagate in both directions
        let srv1 = tokio::spawn({
            let db = db_a.clone();
            let id = DeviceIdentity::load_or_generate(&d_a.path().join("id.key")).unwrap();
            async move {
                let (s, _) = listener.accept().await.unwrap();
                let _ = handle_incoming_session(s, &id, "peer-a", &db, true).await.unwrap();
                listener
            }
        });
        let r1 = sync_with_peer(&addr, &id_b, "peer-b", &db_b, true).await.unwrap();
        let listener = srv1.await.unwrap();
        assert!(r1.trusted);
        assert!(v_b.join("Projects/EmptyNested").is_dir());
        assert!(v_a.join("FromB").is_dir());
        // File count excludes empty folders
        assert_eq!(db_a.get_folder("vault").unwrap().unwrap().file_count, 0);

        // Sync 2: deleting an empty nested folder removes it cleanly on the peer
        fs::remove_dir(v_a.join("Projects/EmptyNested")).unwrap();
        let srv2 = tokio::spawn({
            let db = db_a.clone();
            async move {
                let (s, _) = listener.accept().await.unwrap();
                handle_incoming_session(s, &id_a, "peer-a", &db, false).await.unwrap()
            }
        });
        let _ = sync_with_peer(&addr, &id_b, "peer-b", &db_b, false).await.unwrap();
        let _ = srv2.await.unwrap();
        assert!(!v_b.join("Projects/EmptyNested").exists());
        assert!(v_b.join("Projects").is_dir());
    }

    #[tokio::test]
    async fn test_batched_index_and_local_hash_dedup_rename() {
        let d_a = TempDir::new().unwrap();
        let d_b = TempDir::new().unwrap();
        let v_a = d_a.path().join("vault");
        let v_b = d_b.path().join("vault");
        fs::create_dir_all(&v_a).unwrap();
        fs::create_dir_all(&v_b).unwrap();

        // Create 620 files (> INDEX_BATCH_SIZE = 500) so FolderIndex MUST span multiple frames!
        for i in 0..620 {
            fs::write(
                v_a.join(format!("item_{i:04}.txt")),
                format!("payload-{i:04}").as_bytes(),
            )
            .unwrap();
        }
        // Plus a 256 KiB binary file to verify zero-byte local hash copy on rename
        let big = vec![0xABu8; 256 * 1024];
        fs::write(v_a.join("archive.bin"), &big).unwrap();

        let id_a = DeviceIdentity::load_or_generate(&d_a.path().join("id.key")).unwrap();
        let id_b = DeviceIdentity::load_or_generate(&d_b.path().join("id.key")).unwrap();
        let db_a = StateDb::open(&d_a.path().join("state.db")).unwrap();
        let db_b = StateDb::open(&d_b.path().join("state.db")).unwrap();
        db_a.upsert_folder("vault", "Vault", v_a.to_str().unwrap(), true, "send_receive")
            .unwrap();
        db_b.upsert_folder("vault", "Vault", v_b.to_str().unwrap(), true, "send_receive")
            .unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap().to_string();

        let srv1 = tokio::spawn({
            let db = db_a.clone();
            let id = DeviceIdentity::load_or_generate(&d_a.path().join("id.key")).unwrap();
            async move {
                let (s, _) = listener.accept().await.unwrap();
                let _ = handle_incoming_session(s, &id, "peer-a", &db, true)
                    .await
                    .unwrap();
                listener
            }
        });
        let r1 = sync_with_peer(&addr, &id_b, "peer-b", &db_b, true)
            .await
            .unwrap();
        let listener = srv1.await.unwrap();
        assert!(r1.trusted);
        assert_eq!(r1.files_pulled, 621);
        assert_eq!(fs::read(v_b.join("item_0619.txt")).unwrap(), b"payload-0619");
        assert_eq!(fs::read(v_b.join("archive.bin")).unwrap(), big);

        // Rename archive.bin on A -> B must copy locally by hash with ZERO bytes transferred!
        fs::rename(v_a.join("archive.bin"), v_a.join("archive_renamed.bin")).unwrap();
        let srv2 = tokio::spawn({
            let db = db_a.clone();
            async move {
                let (s, _) = listener.accept().await.unwrap();
                handle_incoming_session(s, &id_a, "peer-a", &db, false)
                    .await
                    .unwrap()
            }
        });
        let r2 = sync_with_peer(&addr, &id_b, "peer-b", &db_b, false)
            .await
            .unwrap();
        let _ = srv2.await.unwrap();
        assert_eq!(r2.bytes_received, 0, "rename must copy locally by hash with zero wire blocks");
        assert!(v_b.join("archive_renamed.bin").is_file());
        assert!(!v_b.join("archive.bin").exists());
        assert_eq!(fs::read(v_b.join("archive_renamed.bin")).unwrap(), big);
    }

    #[tokio::test]
    async fn test_concurrent_multi_peer_sessions_and_lock_free_pairing() {
        let d_hub = TempDir::new().unwrap();
        let d_phone = TempDir::new().unwrap();
        let d_new = TempDir::new().unwrap();
        let v_hub = d_hub.path().join("vault");
        let v_phone = d_phone.path().join("vault");
        let v_new = d_new.path().join("vault");
        fs::create_dir_all(v_hub.join("Notes")).unwrap();
        fs::create_dir_all(&v_phone).unwrap();
        fs::create_dir_all(&v_new).unwrap();
        fs::write(v_hub.join("Notes/hello.txt"), b"concurrent ok").unwrap();

        let id_hub = DeviceIdentity::load_or_generate(&d_hub.path().join("id.key")).unwrap();
        let id_phone = DeviceIdentity::load_or_generate(&d_phone.path().join("id.key")).unwrap();
        let id_new = DeviceIdentity::load_or_generate(&d_new.path().join("id.key")).unwrap();
        let db_hub = StateDb::open(&d_hub.path().join("state.db")).unwrap();
        let db_phone = StateDb::open(&d_phone.path().join("state.db")).unwrap();
        let db_new = StateDb::open(&d_new.path().join("state.db")).unwrap();
        db_hub.upsert_folder("vault", "Vault", v_hub.to_str().unwrap(), true, "send_receive").unwrap();
        db_phone.upsert_folder("vault", "Vault", v_phone.to_str().unwrap(), true, "send_receive").unwrap();
        db_new.upsert_folder("vault", "Vault", v_new.to_str().unwrap(), true, "send_receive").unwrap();

        let peer_locks = PeerLockMap::new();
        let fs_commit_lock = Arc::new(std::sync::Mutex::new(()));
        // Simulate a long-running multi-GB sync holding the per-peer lock for another peer
        let _slow_peer_guard = peer_locks
            .try_acquire_outbound("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
            .expect("slow peer lock must acquire");
        assert!(peer_locks.is_busy("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
        assert!(!peer_locks.is_busy(&id_phone.device_id));

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap().to_string();

        // Spawn a mini concurrent server handling two connections while slow_peer_guard stays held
        let srv = tokio::spawn({
            let db_hub = db_hub.clone();
            let peer_locks = peer_locks.clone();
            let fs_commit_lock = fs_commit_lock.clone();
            async move {
                // Connection 1: trusted phone syncs immediately even while slow_peer is locked
                let (s1, _) = listener.accept().await.unwrap();
                let opts1 = SyncSessionOptions {
                    progress: None,
                    peer_locks: Some(peer_locks.clone()),
                    fs_commit_lock: Some(fs_commit_lock.clone()),
                };
                let r1 = handle_incoming_session_with_options(s1, &id_hub, "hub", &db_hub, true, opts1)
                    .await
                    .unwrap();

                // Connection 2: unpaired device sends a pairing request without blocking
                let (s2, _) = listener.accept().await.unwrap();
                let opts2 = SyncSessionOptions {
                    progress: None,
                    peer_locks: Some(peer_locks.clone()),
                    fs_commit_lock: Some(fs_commit_lock.clone()),
                };
                let r2 = handle_incoming_session_with_options(s2, &id_hub, "hub", &db_hub, false, opts2)
                    .await
                    .unwrap();
                (r1, r2)
            }
        });

        let phone_res = tokio::time::timeout(
            std::time::Duration::from_secs(5),
            sync_with_peer(&addr, &id_phone, "phone", &db_phone, true),
        )
        .await
        .expect("phone sync must not block behind slow peer")
        .unwrap();
        assert!(phone_res.trusted);
        assert_eq!(phone_res.files_pulled, 1);
        assert_eq!(fs::read(v_phone.join("Notes/hello.txt")).unwrap(), b"concurrent ok");

        let pair_res = tokio::time::timeout(
            std::time::Duration::from_secs(5),
            sync_with_peer(&addr, &id_new, "tablet", &db_new, true),
        )
        .await
        .expect("pairing handshake must not block behind slow peer")
        .unwrap();
        assert!(!pair_res.trusted);
        assert_eq!(db_hub.list_pending_pairs().unwrap().len(), 1);

        let (srv_r1, srv_r2) = srv.await.unwrap();
        assert!(srv_r1.trusted);
        assert!(!srv_r2.trusted);
    }

    #[tokio::test]
    async fn test_incremental_materialization_commits_folders_and_small_files_mid_sync() {
        let d_a = TempDir::new().unwrap();
        let d_b = TempDir::new().unwrap();
        let v_a = d_a.path().join("vault");
        let v_b = d_b.path().join("vault");
        fs::create_dir_all(v_a.join("Docs/Nested")).unwrap();
        fs::create_dir_all(v_a.join("Media")).unwrap();
        fs::create_dir_all(&v_b).unwrap();

        fs::write(v_a.join("Docs/Nested/note.txt"), b"small doc appears first").unwrap();
        let mut big = vec![0u8; 3 * 1024 * 1024];
        let mut x: u64 = 0x1122_3344_5566_7788;
        for b in &mut big {
            x = x.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            *b = (x >> 56) as u8;
        }
        fs::write(v_a.join("Media/big.bin"), &big).unwrap();

        let id_a = DeviceIdentity::load_or_generate(&d_a.path().join("id.key")).unwrap();
        let id_b = DeviceIdentity::load_or_generate(&d_b.path().join("id.key")).unwrap();
        let db_a = StateDb::open(&d_a.path().join("state.db")).unwrap();
        let db_b = StateDb::open(&d_b.path().join("state.db")).unwrap();
        db_a.upsert_folder("vault", "Vault", v_a.to_str().unwrap(), true, "send_receive").unwrap();
        db_b.upsert_folder("vault", "Vault", v_b.to_str().unwrap(), true, "send_receive").unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap().to_string();

        // Verify Docs/Nested/note.txt materializes on disk while Media/big.bin is still streaming
        let srv = tokio::spawn({
            let db_a = db_a.clone();
            async move {
                let (s, _) = listener.accept().await.unwrap();
                let _ = handle_incoming_session(s, &id_a, "peer-a", &db_a, true).await;
            }
        });

        let prog = new_progress_handle();
        let seen_small_before_done = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let poll_flag = seen_small_before_done.clone();
        let poll_v_b = v_b.clone();
        let poll_task = tokio::spawn(async move {
            for _ in 0..2000 {
                let small_exists = poll_v_b.join("Docs/Nested/note.txt").is_file();
                let big_exists = poll_v_b.join("Media/big.bin").is_file();
                if small_exists && !big_exists {
                    poll_flag.store(true, std::sync::atomic::Ordering::SeqCst);
                    break;
                }
                if big_exists {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(1)).await;
            }
        });

        let res = sync_with_peer_progress(&addr, &id_b, "peer-b", &db_b, true, Some(prog))
            .await
            .unwrap();
        let _ = srv.await;
        let _ = poll_task.await;

        assert!(res.trusted);
        assert_eq!(res.files_pulled, 2);
        assert_eq!(fs::read(v_b.join("Docs/Nested/note.txt")).unwrap(), b"small doc appears first");
        assert_eq!(fs::read(v_b.join("Media/big.bin")).unwrap(), big);
        assert!(!v_b.join(STAGE_DIR_NAME).exists(), "stage dir must be removed after incremental GC");
        assert!(
            seen_small_before_done.load(std::sync::atomic::Ordering::SeqCst),
            "Docs/Nested/note.txt must materialize on disk before Media/big.bin finishes"
        );
    }
}
