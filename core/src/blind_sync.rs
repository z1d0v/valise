use anyhow::{anyhow, bail, Result};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::Instant;

use crate::blind::{
    gc_unreferenced_blind_chunks, has_blind_chunk, read_blind_chunk, write_blind_chunk,
    BlindChunkMap, BlindFileMeta, VaultKey,
};
use crate::chunker::ChunkMeta;
use crate::crypto::{EncryptedStream, FRAME_TYPE_BLOCK};
use crate::protocol::{
    decode_block_frame, encode_block_frame, BlindChunkHashWire, BlindEntryWire, ControlMsg,
    FileEntryWire,
};
use crate::state::{
    compare_vv, increment_vv, merge_vv, now_ms, BlindEntryRecord, FileRecord, FolderRecord,
    StateDb, VvOrdering,
};
use crate::sync::{
    assemble_and_commit_file, build_local_chunk_index, find_valid_staged_chunk, is_dir_wire,
    is_local_file_present, move_to_trash, read_local_chunk_slice, recv_ctrl, remove_staged_chunk,
    scan_folder_locked, send_ctrl, set_progress, should_download_bytes, validate_safe_rel_path,
    write_staged_chunk, PendingPullFile, ProgressHandle, SyncSessionOptions, TransferProgress,
};
use crate::{BLOCK_BATCH_SIZE, DIR_MARKER_HASH, DIR_MODE, INDEX_BATCH_SIZE, STAGE_DIR_NAME};

/// Blind Anchor PUSH role: serves opaque `blind_entries` + `.valise-blind/chunks/<ab>/<hash>.vls`
/// without ever knowing filenames, folder structure, or plaintext content.
pub(crate) async fn run_blind_anchor_push(
    stream: &mut EncryptedStream,
    db: &StateDb,
    peer_name: &str,
    shared_folders: &[FolderRecord],
    progress: &Option<ProgressHandle>,
) -> Result<(usize, u64)> {
    let mut bytes_sent = 0u64;
    let started_at = Instant::now();

    for folder in shared_folders {
        let entries: Vec<BlindEntryWire> = if folder.sync_mode == "receive_only" {
            Vec::new()
        } else {
            db.list_blind_entries_meta(&folder.folder_id)?
                .into_iter()
                .map(|r| r.to_wire())
                .collect()
        };

        if entries.is_empty() {
            send_ctrl(
                stream,
                &ControlMsg::BlindIndex {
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
                    &ControlMsg::BlindIndex {
                        folder_id: folder.folder_id.clone(),
                        entries: batch.to_vec(),
                        has_more: i + 1 < total_batches,
                    },
                )
                .await?;
            }
        }

        let req_blind_ids = match recv_ctrl(stream).await? {
            ControlMsg::RequestBlindChunks {
                folder_id,
                blind_ids,
            } if folder_id == folder.folder_id => blind_ids,
            other => bail!("expected RequestBlindChunks, got {:?}", other),
        };

        let mut expected_bytes = 0u64;
        let mut seen_hashes = HashSet::new();
        for bid in &req_blind_ids {
            if let Some(rec) = db.get_blind_entry(&folder.folder_id, bid)? {
                for c in &rec.enc_chunk_hashes {
                    if seen_hashes.insert(c.hash.clone()) {
                        expected_bytes += c.len as u64;
                    }
                }
                send_ctrl(
                    stream,
                    &ControlMsg::BlindChunks {
                        folder_id: folder.folder_id.clone(),
                        blind_id: rec.blind_id,
                        enc_chunks_b64: rec.enc_chunks_b64,
                        enc_chunk_hashes: rec.enc_chunk_hashes,
                    },
                )
                .await?;
            }
        }
        send_ctrl(
            stream,
            &ControlMsg::BlindChunksComplete {
                folder_id: folder.folder_id.clone(),
            },
        )
        .await?;

        let root = PathBuf::from(&folder.local_path);
        let mut sent_blocks = 0usize;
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
            let mut sent_count = 0usize;
            let mut missing_hashes = Vec::new();
            for enc_hash in requested {
                match read_blind_chunk(&root, &enc_hash) {
                    Ok(ct) => {
                        bytes_sent += ct.len() as u64;
                        sent_count += 1;
                        sent_blocks += 1;
                        let frame = encode_block_frame(&enc_hash, &ct);
                        stream.write_frame(FRAME_TYPE_BLOCK, &frame).await?;
                        let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
                        set_progress(
                            progress,
                            TransferProgress {
                                active: true,
                                phase: "pushing".into(),
                                peer_name: peer_name.to_string(),
                                folder_id: folder.folder_id.clone(),
                                current_file: format!("Encrypted blocks ({sent_blocks})"),
                                files_done: sent_blocks,
                                files_total: seen_hashes.len().max(sent_blocks),
                                bytes_done: bytes_sent,
                                bytes_total: expected_bytes.max(bytes_sent),
                                speed_bps: (bytes_sent as f64 / elapsed) as u64,
                            },
                        );
                    }
                    Err(_) => missing_hashes.push(enc_hash),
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

/// Blind Anchor PULL role: receives opaque encrypted metadata + AEAD ciphertext chunks,
/// verifies `SHA-256(ciphertext) == enc_hash`, commits entries incrementally, and GCs orphaned blobs.
pub(crate) async fn run_blind_anchor_pull(
    stream: &mut EncryptedStream,
    db: &StateDb,
    peer_id: &str,
    peer_name: &str,
    shared_folders: &[FolderRecord],
    progress: &Option<ProgressHandle>,
) -> Result<(usize, usize, usize, u64, usize)> {
    let mut files_pulled = 0usize;
    let mut files_deleted = 0usize;
    let mut bytes_received = 0u64;
    let mut resumed_chunks = 0usize;
    let started_at = Instant::now();

    for folder in shared_folders {
        let mut remote_entries: Vec<BlindEntryWire> = Vec::new();
        loop {
            match recv_ctrl(stream).await? {
                ControlMsg::BlindIndex {
                    folder_id,
                    entries,
                    has_more,
                } if folder_id == folder.folder_id => {
                    remote_entries.extend(entries);
                    if !has_more {
                        break;
                    }
                }
                other => bail!("expected BlindIndex, got {:?}", other),
            }
        }

        if folder.sync_mode == "send_only" {
            send_ctrl(
                stream,
                &ControlMsg::RequestBlindChunks {
                    folder_id: folder.folder_id.clone(),
                    blind_ids: Vec::new(),
                },
            )
            .await?;
            match recv_ctrl(stream).await? {
                ControlMsg::BlindChunksComplete { .. } => {}
                other => bail!("expected BlindChunksComplete, got {:?}", other),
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

        let local_map: HashMap<String, BlindEntryRecord> = db
            .list_blind_entries_meta(&folder.folder_id)?
            .into_iter()
            .map(|r| (r.blind_id.clone(), r))
            .collect();
        let root = PathBuf::from(&folder.local_path);

        let mut need_chunks_ids: Vec<String> = Vec::new();
        let mut incoming_live: HashMap<String, BlindEntryWire> = HashMap::new();
        let mut incoming_deletes: Vec<BlindEntryWire> = Vec::new();

        for remote in remote_entries {
            match local_map.get(&remote.blind_id) {
                None => {
                    if remote.deleted {
                        incoming_deletes.push(remote);
                    } else {
                        need_chunks_ids.push(remote.blind_id.clone());
                        incoming_live.insert(remote.blind_id.clone(), remote);
                    }
                }
                Some(local) => {
                    if local.deleted == remote.deleted && local.enc_meta_b64 == remote.enc_meta_b64
                    {
                        let merged = merge_vv(&local.version, &remote.version);
                        if merged != local.version {
                            db.update_blind_entry_version(
                                &folder.folder_id,
                                &local.blind_id,
                                &merged,
                                &local.modified_by,
                            )?;
                        }
                        continue;
                    }
                    match compare_vv(&local.version, &remote.version) {
                        VvOrdering::Equal | VvOrdering::LocalDominates => {}
                        VvOrdering::RemoteDominates => {
                            if remote.deleted {
                                incoming_deletes.push(remote);
                            } else {
                                need_chunks_ids.push(remote.blind_id.clone());
                                incoming_live.insert(remote.blind_id.clone(), remote);
                            }
                        }
                        VvOrdering::Concurrent => {
                            // Blind Anchor merges version vectors deterministically; end-user peers
                            // hold the vault key and handle semantic conflict preservation.
                            let merged = merge_vv(&local.version, &remote.version);
                            let mut winner = remote;
                            winner.version = merged;
                            if winner.deleted {
                                incoming_deletes.push(winner);
                            } else {
                                need_chunks_ids.push(winner.blind_id.clone());
                                incoming_live.insert(winner.blind_id.clone(), winner);
                            }
                        }
                    }
                }
            }
        }

        // Request encrypted chunk maps for all new/updated blind entries
        send_ctrl(
            stream,
            &ControlMsg::RequestBlindChunks {
                folder_id: folder.folder_id.clone(),
                blind_ids: need_chunks_ids,
            },
        )
        .await?;

        struct PendingBlind {
            entry: BlindEntryWire,
            enc_chunks_b64: String,
            enc_chunk_hashes: Vec<BlindChunkHashWire>,
        }

        let mut pending: Vec<Option<PendingBlind>> = Vec::new();
        let mut remaining_missing: Vec<usize> = Vec::new();
        let mut hash_to_entries: HashMap<String, Vec<usize>> = HashMap::new();
        let mut needed_hashes: Vec<String> = Vec::new();
        let mut needed_seen: HashSet<String> = HashSet::new();
        let mut resumed_seen: HashSet<String> = HashSet::new();
        let mut bytes_total = 0u64;

        loop {
            match recv_ctrl(stream).await? {
                ControlMsg::BlindChunks {
                    folder_id,
                    blind_id,
                    enc_chunks_b64,
                    enc_chunk_hashes,
                } if folder_id == folder.folder_id => {
                    if let Some(entry) = incoming_live.remove(&blind_id) {
                        let idx = pending.len();
                        let mut missing = 0usize;
                        let mut seen_in_entry = HashSet::new();
                        for c in &enc_chunk_hashes {
                            if !seen_in_entry.insert(c.hash.clone()) {
                                continue;
                            }
                            if has_blind_chunk(&root, &c.hash, Some(c.len)) {
                                if resumed_seen.insert(c.hash.clone()) {
                                    resumed_chunks += 1;
                                }
                                continue;
                            }
                            missing += 1;
                            hash_to_entries.entry(c.hash.clone()).or_default().push(idx);
                            if needed_seen.insert(c.hash.clone()) {
                                needed_hashes.push(c.hash.clone());
                                bytes_total += c.len as u64;
                            }
                        }
                        remaining_missing.push(missing);
                        pending.push(Some(PendingBlind {
                            entry,
                            enc_chunks_b64,
                            enc_chunk_hashes,
                        }));
                    }
                }
                ControlMsg::BlindChunksComplete { folder_id }
                    if folder_id == folder.folder_id =>
                {
                    break;
                }
                other => bail!("expected BlindChunks or BlindChunksComplete, got {:?}", other),
            }
        }

        // Any entries with 0 chunks (directories, empty files, or fully deduplicated/resumed) commit right away
        let total_entries = pending.len();
        let mut committed = 0usize;
        for idx in 0..pending.len() {
            if remaining_missing[idx] == 0 {
                if let Some(pb) = pending[idx].take() {
                    db.upsert_blind_entry(&BlindEntryRecord {
                        folder_id: folder.folder_id.clone(),
                        blind_id: pb.entry.blind_id,
                        enc_meta_b64: pb.entry.enc_meta_b64,
                        enc_chunks_b64: pb.enc_chunks_b64,
                        enc_chunk_hashes: pb.enc_chunk_hashes,
                        deleted: false,
                        version: pb.entry.version,
                        modified_by: pb.entry.modified_by,
                        updated_at: now_ms(),
                    })?;
                    files_pulled += 1;
                    committed += 1;
                }
            }
        }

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
                    let (enc_hash, ct) = decode_block_frame(&body)?;
                    write_blind_chunk(&root, &enc_hash, &ct)?;
                    bytes_received += ct.len() as u64;
                    folder_bytes_done += ct.len() as u64;

                    if let Some(waiters) = hash_to_entries.remove(&enc_hash) {
                        for idx in waiters {
                            remaining_missing[idx] = remaining_missing[idx].saturating_sub(1);
                            if remaining_missing[idx] == 0 {
                                if let Some(pb) = pending[idx].take() {
                                    db.upsert_blind_entry(&BlindEntryRecord {
                                        folder_id: folder.folder_id.clone(),
                                        blind_id: pb.entry.blind_id,
                                        enc_meta_b64: pb.entry.enc_meta_b64,
                                        enc_chunks_b64: pb.enc_chunks_b64,
                                        enc_chunk_hashes: pb.enc_chunk_hashes,
                                        deleted: false,
                                        version: pb.entry.version,
                                        modified_by: pb.entry.modified_by,
                                        updated_at: now_ms(),
                                    })?;
                                    files_pulled += 1;
                                    committed += 1;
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
                            current_file: format!("Encrypted items ({committed}/{total_entries})"),
                            files_done: committed,
                            files_total: total_entries,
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
                        other => bail!("unexpected frame during blind block pull: {:?}", other),
                    }
                }
            }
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

        // Apply deleted blind tombstones
        for del in incoming_deletes {
            db.upsert_blind_entry(&BlindEntryRecord {
                folder_id: folder.folder_id.clone(),
                blind_id: del.blind_id,
                enc_meta_b64: del.enc_meta_b64,
                enc_chunks_b64: String::new(),
                enc_chunk_hashes: Vec::new(),
                deleted: true,
                version: del.version,
                modified_by: del.modified_by,
                updated_at: now_ms(),
            })?;
            files_deleted += 1;
        }

        // Garbage-collect any opaque chunks no longer referenced by live blind entries
        if let Ok(live_hashes) = db.all_live_blind_chunk_hashes(&folder.folder_id) {
            let _ = gc_unreferenced_blind_chunks(&root, &live_hashes);
        }

        if files_pulled > 0 || files_deleted > 0 {
            let _ = db.log_event(
                "blind_sync",
                &folder.folder_id,
                peer_id,
                &format!("Stored {files_pulled} encrypted item(s), {files_deleted} removed"),
            );
        }
    }

    send_ctrl(
        stream,
        &ControlMsg::SyncDone {
            files_pulled,
            files_deleted,
            conflicts: 0,
            bytes_received,
        },
    )
    .await?;

    Ok((files_pulled, files_deleted, 0, bytes_received, resumed_chunks))
}

/// Normal end-user device PUSHING encrypted metadata & AEAD chunks to a Blind Anchor peer.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn run_normal_push_to_blind(
    stream: &mut EncryptedStream,
    db: &StateDb,
    local_device_id: &str,
    peer_name: &str,
    shared_folders: &[FolderRecord],
    vault_key: &VaultKey,
    opts: &SyncSessionOptions,
) -> Result<(usize, u64)> {
    let mut bytes_sent = 0u64;
    let started_at = Instant::now();
    let vls4 = opts.vls4_key.as_ref();

    for folder in shared_folders {
        if vls4.is_none() {
            scan_folder_locked(db, folder, local_device_id, &opts.fs_commit_lock).await;
        }
        let root = PathBuf::from(&folder.local_path);
        let records = if folder.sync_mode == "receive_only" {
            Vec::new()
        } else {
            db.list_files_meta(&folder.folder_id)?
        };

        let mut blind_entries: Vec<BlindEntryWire> = Vec::with_capacity(records.len());
        let mut blind_to_rec: HashMap<String, FileRecord> = HashMap::with_capacity(records.len());

        for rec in records {
            // In mobile selective mode, push directories, tombstones, locally cached blobs,
            // and locally renamed/moved entries that already hold chunk maps.
            if opts.selective_catalog_only
                && !rec.deleted
                && rec.file_hash != DIR_MARKER_HASH
                && !(rec.modified_by == local_device_id && !rec.chunks.is_empty())
                && !is_local_file_present(&root, &rec, vls4)
            {
                continue;
            }
            let bid = vault_key.blind_entry_id(&folder.folder_id, &rec.rel_path);
            let meta = BlindFileMeta {
                rel_path: rec.rel_path.clone(),
                size: rec.size,
                mtime_ms: rec.mtime_ms,
                mode: rec.mode,
                deleted: rec.deleted,
                file_hash: rec.file_hash.clone(),
            };
            let enc_meta_b64 = vault_key.seal_meta(&bid, &meta)?;
            blind_entries.push(BlindEntryWire {
                blind_id: bid.clone(),
                enc_meta_b64,
                deleted: rec.deleted,
                version: rec.version.clone(),
                modified_by: rec.modified_by.clone(),
            });
            blind_to_rec.insert(bid, rec);
        }

        if blind_entries.is_empty() {
            send_ctrl(
                stream,
                &ControlMsg::BlindIndex {
                    folder_id: folder.folder_id.clone(),
                    entries: Vec::new(),
                    has_more: false,
                },
            )
            .await?;
        } else {
            let total_batches = blind_entries.len().div_ceil(INDEX_BATCH_SIZE);
            for (i, batch) in blind_entries.chunks(INDEX_BATCH_SIZE).enumerate() {
                send_ctrl(
                    stream,
                    &ControlMsg::BlindIndex {
                        folder_id: folder.folder_id.clone(),
                        entries: batch.to_vec(),
                        has_more: i + 1 < total_batches,
                    },
                )
                .await?;
            }
        }

        let req_blind_ids = match recv_ctrl(stream).await? {
            ControlMsg::RequestBlindChunks {
                folder_id,
                blind_ids,
            } if folder_id == folder.folder_id => blind_ids,
            other => bail!("expected RequestBlindChunks, got {:?}", other),
        };

        // enc_hash -> (FileRecord, ChunkMeta) so RequestBlocks streams straight from disk without buffering GBs
        let mut enc_chunk_index: HashMap<String, (FileRecord, ChunkMeta)> = HashMap::new();
        let mut expected_bytes = 0u64;
        let total_req_files = req_blind_ids.len();

        for bid in &req_blind_ids {
            let Some(rec) = blind_to_rec.get(bid) else {
                continue;
            };
            if rec.deleted || rec.file_hash == DIR_MARKER_HASH || rec.size == 0 {
                send_ctrl(
                    stream,
                    &ControlMsg::BlindChunks {
                        folder_id: folder.folder_id.clone(),
                        blind_id: bid.clone(),
                        enc_chunks_b64: String::new(),
                        enc_chunk_hashes: Vec::new(),
                    },
                )
                .await?;
                continue;
            }
            let chunks = db.get_file_chunks(&folder.folder_id, &rec.rel_path)?;
            let mut maps = Vec::with_capacity(chunks.len());
            let mut enc_hashes = Vec::with_capacity(chunks.len());
            for c in chunks {
                let plain = read_local_chunk_slice(&root, rec, c.offset, c.len, vls4)?;
                let (enc_hash, ct) = vault_key.seal_chunk(&c.hash, &plain)?;
                let enc_len = ct.len() as u32;
                if !enc_chunk_index.contains_key(&enc_hash) {
                    expected_bytes += enc_len as u64;
                    enc_chunk_index.insert(enc_hash.clone(), (rec.clone(), c.clone()));
                }
                maps.push(BlindChunkMap {
                    plain_hash: c.hash,
                    enc_hash: enc_hash.clone(),
                    offset: c.offset,
                    plain_len: c.len,
                    enc_len,
                });
                enc_hashes.push(BlindChunkHashWire {
                    hash: enc_hash,
                    len: enc_len,
                });
            }
            let enc_chunks_b64 = vault_key.seal_chunks_list(bid, &maps)?;
            send_ctrl(
                stream,
                &ControlMsg::BlindChunks {
                    folder_id: folder.folder_id.clone(),
                    blind_id: bid.clone(),
                    enc_chunks_b64,
                    enc_chunk_hashes: enc_hashes,
                },
            )
            .await?;
        }
        send_ctrl(
            stream,
            &ControlMsg::BlindChunksComplete {
                folder_id: folder.folder_id.clone(),
            },
        )
        .await?;

        let mut touched_files: HashSet<String> = HashSet::new();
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
            let mut sent_count = 0usize;
            let mut missing_hashes = Vec::new();
            for enc_hash in requested {
                if let Some((rec, meta)) = enc_chunk_index.get(&enc_hash) {
                    match read_local_chunk_slice(&root, rec, meta.offset, meta.len, vls4)
                        .and_then(|plain| vault_key.seal_chunk(&meta.hash, &plain))
                    {
                        Ok((actual_enc_hash, ct)) if actual_enc_hash == enc_hash => {
                            bytes_sent += ct.len() as u64;
                            sent_count += 1;
                            touched_files.insert(rec.rel_path.clone());
                            let frame = encode_block_frame(&enc_hash, &ct);
                            stream.write_frame(FRAME_TYPE_BLOCK, &frame).await?;
                            let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
                            set_progress(
                                &opts.progress,
                                TransferProgress {
                                    active: true,
                                    phase: "pushing".into(),
                                    peer_name: peer_name.to_string(),
                                    folder_id: folder.folder_id.clone(),
                                    current_file: rec.rel_path.clone(),
                                    files_done: touched_files.len(),
                                    files_total: total_req_files.max(touched_files.len()),
                                    bytes_done: bytes_sent,
                                    bytes_total: expected_bytes.max(bytes_sent),
                                    speed_bps: (bytes_sent as f64 / elapsed) as u64,
                                },
                            );
                        }
                        _ => missing_hashes.push(enc_hash),
                    }
                } else {
                    missing_hashes.push(enc_hash);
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

/// Normal end-user device (PC or Android) PULLING & decrypting from a Blind Anchor peer.
/// Supports incremental folder-first & smallest-first materialization, selective mobile catalog,
/// single-file on-demand download, and VLS4 encrypted local blob storage.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn run_normal_pull_from_blind(
    stream: &mut EncryptedStream,
    db: &StateDb,
    local_device_id: &str,
    peer_id: &str,
    peer_name: &str,
    shared_folders: &[FolderRecord],
    vault_key: &VaultKey,
    opts: &SyncSessionOptions,
) -> Result<(usize, usize, usize, u64, usize)> {
    let mut files_pulled = 0usize;
    let mut files_deleted = 0usize;
    let mut conflicts = 0usize;
    let mut bytes_received = 0u64;
    let mut resumed_chunks = 0usize;
    let started_at = Instant::now();
    let vls4 = opts.vls4_key.as_ref();

    for folder in shared_folders {
        let mut raw_blind_entries: Vec<BlindEntryWire> = Vec::new();
        loop {
            match recv_ctrl(stream).await? {
                ControlMsg::BlindIndex {
                    folder_id,
                    entries,
                    has_more,
                } if folder_id == folder.folder_id => {
                    raw_blind_entries.extend(entries);
                    if !has_more {
                        break;
                    }
                }
                other => bail!("expected BlindIndex, got {:?}", other),
            }
        }

        if folder.sync_mode == "send_only" {
            send_ctrl(
                stream,
                &ControlMsg::RequestBlindChunks {
                    folder_id: folder.folder_id.clone(),
                    blind_ids: Vec::new(),
                },
            )
            .await?;
            match recv_ctrl(stream).await? {
                ControlMsg::BlindChunksComplete { .. } => {}
                other => bail!("expected BlindChunksComplete, got {:?}", other),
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

        // Decrypt opaque BlindIndex metadata locally using VaultKey
        let mut remote_entries: Vec<(String, FileEntryWire)> =
            Vec::with_capacity(raw_blind_entries.len());
        for be in raw_blind_entries {
            let meta = vault_key.open_meta(&be.blind_id, &be.enc_meta_b64)?;
            let wire = FileEntryWire {
                rel_path: meta.rel_path,
                size: meta.size,
                mtime_ms: meta.mtime_ms,
                mode: meta.mode,
                deleted: be.deleted || meta.deleted,
                file_hash: meta.file_hash,
                chunks: Vec::new(),
                version: be.version,
                modified_by: be.modified_by,
            };
            remote_entries.push((be.blind_id, wire));
        }

        let local_map: HashMap<String, FileRecord> = db
            .list_files_meta(&folder.folder_id)?
            .into_iter()
            .map(|r| (r.rel_path.clone(), r))
            .collect();
        let root = PathBuf::from(&folder.local_path);
        let stage_root = root.join(STAGE_DIR_NAME);
        let peer_stage_dir = stage_root.join(peer_id);

        let mut local_by_hash: HashMap<String, String> = HashMap::new();
        for rec in local_map.values() {
            if !rec.deleted
                && rec.file_hash != DIR_MARKER_HASH
                && !rec.file_hash.is_empty()
                && !local_by_hash.contains_key(&rec.file_hash)
                && is_local_file_present(&root, rec, vls4)
            {
                local_by_hash.insert(rec.file_hash.clone(), rec.rel_path.clone());
            }
        }

        let mut dir_actions: Vec<(FileEntryWire, Option<FileRecord>)> = Vec::new();
        let mut catalog_only_records: Vec<FileRecord> = Vec::new();
        let mut immediate_files: Vec<PendingPullFile> = Vec::new();
        let mut wire_files: Vec<(String, PendingPullFile)> = Vec::new();
        let mut delete_actions: Vec<FileEntryWire> = Vec::new();
        let mut tombstones: Vec<FileRecord> = Vec::new();
        let mut version_updates: Vec<(String, crate::protocol::VersionVector, String)> = Vec::new();
        let mut need_blind_ids: Vec<String> = Vec::new();
        let mut need_blind_seen: HashSet<String> = HashSet::new();

        let mut queue_pull = |blind_id: String,
                              remote: FileEntryWire,
                              existing: Option<FileRecord>,
                              is_conflict: bool| {
            if is_dir_wire(&remote) {
                dir_actions.push((remote, existing));
                return;
            }
            let want_bytes = should_download_bytes(
                db,
                &root,
                &remote.rel_path,
                existing.as_ref(),
                opts.selective_catalog_only,
                opts.only_rel_path.as_deref(),
                vls4,
            );
            if !want_bytes {
                catalog_only_records.push(FileRecord {
                    folder_id: folder.folder_id.clone(),
                    rel_path: remote.rel_path,
                    size: remote.size,
                    mtime_ms: remote.mtime_ms,
                    mode: remote.mode,
                    deleted: false,
                    file_hash: remote.file_hash,
                    chunks: remote.chunks,
                    version: remote.version,
                    modified_by: remote.modified_by,
                    updated_at: now_ms(),
                });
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
                if need_blind_seen.insert(blind_id.clone()) {
                    need_blind_ids.push(blind_id.clone());
                }
                wire_files.push((
                    blind_id,
                    PendingPullFile {
                        remote,
                        existing_local: existing,
                        is_conflict,
                        local_copy_src: None,
                    },
                ));
            }
        };

        for (blind_id, remote) in remote_entries {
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
                        queue_pull(blind_id, remote, None, false);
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
                        if !remote.deleted
                            && !is_dir_wire(&remote)
                            && should_download_bytes(
                                db,
                                &root,
                                &remote.rel_path,
                                Some(local),
                                opts.selective_catalog_only,
                                opts.only_rel_path.as_deref(),
                                vls4,
                            )
                            && !is_local_file_present(&root, local, vls4)
                        {
                            queue_pull(blind_id, remote, Some(local.clone()), false);
                        }
                        continue;
                    }
                    match compare_vv(&local.version, &remote.version) {
                        VvOrdering::Equal | VvOrdering::LocalDominates => {}
                        VvOrdering::RemoteDominates => {
                            if remote.deleted {
                                delete_actions.push(remote);
                            } else {
                                queue_pull(blind_id, remote, Some(local.clone()), false);
                            }
                        }
                        VvOrdering::Concurrent => {
                            if local.deleted && !remote.deleted {
                                queue_pull(blind_id, remote, Some(local.clone()), false);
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
                                queue_pull(blind_id, remote, Some(local.clone()), true);
                            }
                        }
                    }
                }
            }
        }

        let live_files_total = immediate_files.len() + wire_files.len();
        let mut assembled_in_folder = 0usize;

        for rec in tombstones {
            db.upsert_file(&rec)?;
        }
        for (rel, ver, mod_by) in version_updates {
            db.update_file_version(&folder.folder_id, &rel, &ver, &mod_by)?;
        }
        for rec in catalog_only_records {
            db.upsert_file(&rec)?;
        }
        dir_actions.sort_by(|a, b| a.0.rel_path.len().cmp(&b.0.rel_path.len()));
        for (remote, existing_local) in dir_actions {
            let final_version = match existing_local.as_ref() {
                Some(local) => merge_vv(&local.version, &remote.version),
                None => remote.version.clone(),
            };
            {
                let _guard = opts.fs_commit_lock.as_ref().and_then(|m| m.lock().ok());
                if vls4.is_none() {
                    let dst_path = root.join(validate_safe_rel_path(&remote.rel_path)?);
                    fs::create_dir_all(&dst_path)?;
                }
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
        }

        let empty_local_chunks: HashMap<String, (FileRecord, ChunkMeta)> = HashMap::new();
        for pf in immediate_files {
            let _ = assemble_and_commit_file(
                folder,
                &root,
                db,
                local_device_id,
                peer_id,
                pf,
                &peer_stage_dir,
                &stage_root,
                &empty_local_chunks,
                &opts.fs_commit_lock,
                vls4,
                &mut conflicts,
                &mut files_pulled,
                &mut assembled_in_folder,
            )?;
        }

        // Request encrypted chunk maps from Blind Anchor
        send_ctrl(
            stream,
            &ControlMsg::RequestBlindChunks {
                folder_id: folder.folder_id.clone(),
                blind_ids: need_blind_ids,
            },
        )
        .await?;

        let mut remote_chunk_maps: HashMap<String, Vec<BlindChunkMap>> = HashMap::new();
        loop {
            match recv_ctrl(stream).await? {
                ControlMsg::BlindChunks {
                    folder_id,
                    blind_id,
                    enc_chunks_b64,
                    ..
                } if folder_id == folder.folder_id => {
                    let maps = vault_key.open_chunks_list(&blind_id, &enc_chunks_b64)?;
                    remote_chunk_maps.insert(blind_id, maps);
                }
                ControlMsg::BlindChunksComplete { folder_id }
                    if folder_id == folder.folder_id =>
                {
                    break;
                }
                other => bail!("expected BlindChunks or BlindChunksComplete, got {:?}", other),
            }
        }

        // Smallest-first ordering so docs/photos materialize immediately
        wire_files.sort_by(|a, b| {
            a.1.remote
                .size
                .cmp(&b.1.remote.size)
                .then_with(|| a.1.remote.rel_path.cmp(&b.1.remote.rel_path))
        });

        let local_chunks = if wire_files.is_empty() {
            HashMap::new()
        } else {
            build_local_chunk_index(db, &folder.folder_id, &root, vls4)?
        };

        let mut pending_files: Vec<Option<PendingPullFile>> = Vec::with_capacity(wire_files.len());
        let mut file_staged_hashes: Vec<Vec<String>> = Vec::with_capacity(wire_files.len());
        let mut remaining_missing: Vec<usize> = vec![0usize; wire_files.len()];
        let mut enc_to_plain_hash: HashMap<String, String> = HashMap::new();
        let mut plain_hash_to_files: HashMap<String, Vec<usize>> = HashMap::new();
        let mut staged_refcount: HashMap<String, usize> = HashMap::new();
        let mut needed_enc_hashes: Vec<String> = Vec::new();
        let mut needed_enc_seen: HashSet<String> = HashSet::new();
        let mut resumed_seen: HashSet<String> = HashSet::new();
        let mut bytes_total = 0u64;

        for (idx, (bid, mut pf)) in wire_files.into_iter().enumerate() {
            let maps = remote_chunk_maps.remove(&bid).unwrap_or_default();
            pf.remote.chunks = maps
                .iter()
                .map(|m| ChunkMeta {
                    hash: m.plain_hash.clone(),
                    offset: m.offset,
                    len: m.plain_len,
                })
                .collect();
            let mut seen_in_file = HashSet::new();
            let mut staged_for_this_file = Vec::new();
            for m in &maps {
                if !seen_in_file.insert(m.plain_hash.clone()) {
                    continue;
                }
                if find_valid_staged_chunk(&peer_stage_dir, &stage_root, &m.plain_hash, m.plain_len, vls4)
                    .is_some()
                {
                    if resumed_seen.insert(m.plain_hash.clone()) {
                        resumed_chunks += 1;
                    }
                    *staged_refcount.entry(m.plain_hash.clone()).or_insert(0) += 1;
                    staged_for_this_file.push(m.plain_hash.clone());
                    continue;
                }
                if local_chunks.contains_key(&m.plain_hash) {
                    continue;
                }
                remaining_missing[idx] += 1;
                plain_hash_to_files
                    .entry(m.plain_hash.clone())
                    .or_default()
                    .push(idx);
                enc_to_plain_hash.insert(m.enc_hash.clone(), m.plain_hash.clone());
                *staged_refcount.entry(m.plain_hash.clone()).or_insert(0) += 1;
                staged_for_this_file.push(m.plain_hash.clone());
                if needed_enc_seen.insert(m.enc_hash.clone()) {
                    needed_enc_hashes.push(m.enc_hash.clone());
                    bytes_total += m.enc_len as u64;
                }
            }
            pending_files.push(Some(pf));
            file_staged_hashes.push(staged_for_this_file);
        }

        let release_staged = |hashes: &[String],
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

        for idx in 0..pending_files.len() {
            if remaining_missing[idx] == 0 {
                if let Some(pf) = pending_files[idx].take() {
                    let _ = assemble_and_commit_file(
                        folder,
                        &root,
                        db,
                        local_device_id,
                        peer_id,
                        pf,
                        &peer_stage_dir,
                        &stage_root,
                        &local_chunks,
                        &opts.fs_commit_lock,
                        vls4,
                        &mut conflicts,
                        &mut files_pulled,
                        &mut assembled_in_folder,
                    )?;
                    release_staged(
                        &file_staged_hashes[idx],
                        &mut staged_refcount,
                        &peer_stage_dir,
                        &stage_root,
                    );
                }
            }
        }

        let mut folder_bytes_done = 0u64;
        for batch in needed_enc_hashes.chunks(BLOCK_BATCH_SIZE) {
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
                    let (enc_hash, ct) = decode_block_frame(&body)?;
                    let plain_hash = enc_to_plain_hash
                        .get(&enc_hash)
                        .cloned()
                        .ok_or_else(|| anyhow!("unexpected blind block {enc_hash}"))?;
                    // Decrypt + verify both enc_hash AND plain_hash!
                    let plain = vault_key.open_chunk(&plain_hash, &enc_hash, &ct)?;
                    write_staged_chunk(&peer_stage_dir, &plain_hash, &plain, vls4)?;
                    bytes_received += ct.len() as u64;
                    folder_bytes_done += ct.len() as u64;

                    let mut active_label: Option<String> = None;
                    if let Some(waiters) = plain_hash_to_files.remove(&plain_hash) {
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
                                        &opts.fs_commit_lock,
                                        vls4,
                                        &mut conflicts,
                                        &mut files_pulled,
                                        &mut assembled_in_folder,
                                    )?;
                                    release_staged(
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
                        &opts.progress,
                        TransferProgress {
                            active: true,
                            phase: "pulling".into(),
                            peer_name: peer_name.to_string(),
                            folder_id: folder.folder_id.clone(),
                            current_file: active_label.unwrap_or_else(|| {
                                format!("Syncing ({assembled_in_folder}/{live_files_total})")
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
                        other => bail!("unexpected control frame during blind pull: {:?}", other),
                    }
                }
            }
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

        if let Some(pf) = pending_files.into_iter().flatten().next() {
            bail!(
                "missing encrypted chunk(s) from blind anchor while syncing {}",
                pf.remote.rel_path
            );
        }

        delete_actions.sort_by(|a, b| b.rel_path.len().cmp(&a.rel_path.len()));
        for remote in delete_actions {
            {
                let _guard = opts.fs_commit_lock.as_ref().and_then(|m| m.lock().ok());
                if vls4.is_none() {
                    let dst_path = root.join(validate_safe_rel_path(&remote.rel_path)?);
                    if is_dir_wire(&remote) || dst_path.is_dir() {
                        let _ = fs::remove_dir(&dst_path);
                    } else {
                        move_to_trash(&root, &remote.rel_path)?;
                    }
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
