use anyhow::Result;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::collections::HashMap;
use std::sync::Arc;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

use crate::crypto::format_device_id;
use crate::daemon::{DaemonHandle, SyncHealth};
use crate::mdns::list_local_ipv4_interfaces;
use crate::scanner::{
    create_drive_dir, delete_drive_item, empty_trash, import_into_drive_with_progress,
    list_all_drive_dirs, list_conflicts, list_drive_dir, list_trash, move_drive_item,
    rename_drive_item, resolve_conflict, restore_trash_item, validate_import_sources, ConflictItem,
    TrashItem,
};
use crate::sync::TransferProgress;

#[derive(Deserialize)]
struct AddFolderReq {
    folder_id: String,
    label: Option<String>,
    local_path: String,
    sync_mode: Option<String>,
}

#[derive(Deserialize)]
struct ToggleFolderReq {
    folder_id: String,
    enabled: bool,
}

#[derive(Deserialize)]
struct FolderIdReq {
    folder_id: String,
}

#[derive(Deserialize)]
struct PairModeReq {
    open: bool,
}

#[derive(Deserialize)]
struct PairPeerReq {
    addr: String,
}

#[derive(Deserialize)]
struct DeviceIdReq {
    device_id: String,
}

#[derive(Deserialize)]
struct PeerFoldersReq {
    device_id: String,
    allowed_folders: Vec<String>,
}

#[derive(Deserialize)]
struct SyncReq {
    addr: Option<String>,
}

#[derive(Deserialize)]
struct ResolveConflictReq {
    folder_id: String,
    conflict_rel_path: String,
    strategy: String,
}

#[derive(Deserialize)]
struct RestoreTrashReq {
    folder_id: String,
    trash_id: String,
}

#[derive(Deserialize)]
struct MkdirReq {
    rel_path: String,
}

#[derive(Deserialize)]
struct ImportReq {
    target_dir: String,
    source_paths: Vec<String>,
}

#[derive(Deserialize)]
struct DeleteFileReq {
    rel_path: String,
}

#[derive(Deserialize)]
struct DeleteBatchReq {
    rel_paths: Vec<String>,
}

#[derive(Deserialize)]
struct RenameFileReq {
    rel_path: String,
    new_name: String,
}

#[derive(Deserialize)]
struct MoveFileReq {
    rel_path: String,
    target_dir: String,
}

#[derive(Deserialize)]
struct MoveBatchReq {
    rel_paths: Vec<String>,
    target_dir: String,
}

#[derive(Deserialize)]
struct DiscoverableReq {
    enabled: bool,
}

#[derive(Serialize)]
struct StatusResponse {
    device_id: String,
    formatted_id: String,
    device_name: String,
    vault_root: String,
    sync_port: u16,
    api_port: u16,
    blind_anchor: bool,
    vault_key_fp: Option<String>,
    discoverable: bool,
    discoverable_expires_in_secs: u64,
    pairing_open: bool,
    pairing_expires_in_secs: u64,
    pair_qr_payload: String,
    local_ips: Vec<String>,
    progress: TransferProgress,
    sync_health: SyncHealth,
    folders: Vec<crate::state::FolderRecord>,
    trusted_peers: Vec<crate::state::TrustedPeer>,
    discovered_peers: Vec<crate::mdns::DiscoveredPeer>,
    pending_pairs: Vec<crate::state::PendingPair>,
    conflicts: Vec<ConflictItem>,
    trash: Vec<TrashItem>,
    wifi_direct: crate::wifi_direct::WifiDirectStatus,
    events: Vec<crate::state::SyncEvent>,
}

pub async fn run_api_server(daemon: Arc<DaemonHandle>, api_port: u16) -> Result<()> {
    let listener = TcpListener::bind(("127.0.0.1", api_port)).await?;
    tracing::info!("Control API & local Web UI listening on http://127.0.0.1:{api_port}");
    loop {
        let (stream, _) = listener.accept().await?;
        let d = daemon.clone();
        tokio::spawn(async move {
            let _ = handle_http(stream, d).await;
        });
    }
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'+' {
            out.push(b' ');
            i += 1;
        } else if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(hex_str) = std::str::from_utf8(&bytes[i + 1..i + 3]) {
                if let Ok(val) = u8::from_str_radix(hex_str, 16) {
                    out.push(val);
                    i += 3;
                    continue;
                }
            }
            out.push(bytes[i]);
            i += 1;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn parse_query_params(raw_path: &str) -> HashMap<String, String> {
    let mut map = HashMap::new();
    let Some((_, qs)) = raw_path.split_once('?') else {
        return map;
    };
    for pair in qs.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            map.insert(percent_decode(k), percent_decode(v));
        }
    }
    map
}

async fn handle_http(mut stream: TcpStream, daemon: Arc<DaemonHandle>) -> Result<()> {
    let mut buf = vec![0u8; 64 * 1024];
    let mut total = 0usize;
    let header_end;

    loop {
        let n = stream.read(&mut buf[total..]).await?;
        if n == 0 {
            return Ok(());
        }
        total += n;
        if let Some(pos) = find_subsequence(&buf[..total], b"\r\n\r\n") {
            header_end = pos + 4;
            break;
        }
        if total >= buf.len() {
            send_response(&mut stream, 413, "text/plain", b"Request too large").await?;
            return Ok(());
        }
    }

    let header_str = String::from_utf8_lossy(&buf[..header_end]).into_owned();
    let mut lines = header_str.lines();
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("GET").to_string();
    let raw_path = parts.next().unwrap_or("/").to_string();
    let path = raw_path.split('?').next().unwrap_or("/").to_string();
    let query = parse_query_params(&raw_path);

    let mut content_len = 0usize;
    let mut host_header: Option<String> = None;
    let mut origin_header: Option<String> = None;
    let mut auth_token: Option<String> = None;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let val = v.trim();
            if k.eq_ignore_ascii_case("content-length") {
                content_len = val.parse().unwrap_or(0);
            } else if k.eq_ignore_ascii_case("host") {
                host_header = Some(val.to_string());
            } else if k.eq_ignore_ascii_case("origin") {
                origin_header = Some(val.to_string());
            } else if k.eq_ignore_ascii_case("authorization") {
                if let Some(tok) = val
                    .strip_prefix("Bearer ")
                    .or_else(|| val.strip_prefix("bearer "))
                {
                    auth_token = Some(tok.trim().to_string());
                }
            } else if k.eq_ignore_ascii_case("x-valise-token") && auth_token.is_none() {
                auth_token = Some(val.to_string());
            }
        }
    }

    // Defend against DNS rebinding and cross-origin browser requests from untrusted pages.
    if let Some(ref host) = host_header {
        if !is_valid_local_host(host, daemon.api_port) {
            send_json(&mut stream, 403, json!({ "error": "forbidden host" })).await?;
            return Ok(());
        }
    }
    if let Some(ref origin) = origin_header {
        if !is_valid_local_origin(origin, daemon.api_port) {
            send_json(&mut stream, 403, json!({ "error": "cross-origin requests are blocked" }))
                .await?;
            return Ok(());
        }
    }

    while total < header_end + content_len && total < buf.len() {
        let n = stream.read(&mut buf[total..]).await?;
        if n == 0 {
            break;
        }
        total += n;
    }

    let body = &buf[header_end..(header_end + content_len).min(total)];

    if method == "OPTIONS" {
        send_response(&mut stream, 403, "text/plain", b"Forbidden").await?;
        return Ok(());
    }

    if path.starts_with("/api/") {
        let authorized = auth_token
            .as_deref()
            .map(|tok| constant_time_eq(tok.as_bytes(), daemon.api_token.as_bytes()))
            .unwrap_or(false);
        if !authorized {
            send_json(&mut stream, 401, json!({ "error": "unauthorized" })).await?;
            return Ok(());
        }
    }

    match (method.as_str(), path.as_str()) {
        ("GET", "/") | ("GET", "/index.html") => {
            send_response(&mut stream, 200, "text/html; charset=utf-8", DASHBOARD_HTML.as_bytes())
                .await?;
        }
        ("GET", "/api/status") => {
            let status = build_status(&daemon);
            let json_bytes = serde_json::to_vec(&status)?;
            send_response(&mut stream, 200, "application/json", &json_bytes).await?;
        }
        // === Unified Drive File Browser Endpoints ===
        ("GET", "/api/files") => {
            let root = daemon.primary_vault_root();
            let rel_dir = query.get("path").cloned().unwrap_or_default();
            let q = query.get("q").cloned();
            let root_clone = root.clone();
            let rel_clone = rel_dir.clone();
            let res = tokio::task::spawn_blocking(move || {
                list_drive_dir(&root_clone, &rel_clone, q.as_deref())
            })
            .await;
            match res {
                Ok(Ok(entries)) => {
                    send_json(
                        &mut stream,
                        200,
                        json!({
                            "vault_root": root.to_string_lossy(),
                            "current_path": rel_dir.trim_matches('/'),
                            "entries": entries
                        }),
                    )
                    .await?
                }
                Ok(Err(e)) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                Err(e) => send_json(&mut stream, 500, json!({ "error": e.to_string() })).await?,
            }
        }
        ("POST", "/api/files/mkdir") => match serde_json::from_slice::<MkdirReq>(body) {
            Ok(req) => {
                let root = daemon.primary_vault_root();
                match create_drive_dir(&root, &req.rel_path) {
                    Ok(created) => {
                        daemon.rescan_all_folders();
                        daemon.trigger_mesh_relay();
                        send_json(&mut stream, 200, json!({ "ok": true, "rel_path": created })).await?
                    }
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/files/import") => match serde_json::from_slice::<ImportReq>(body) {
            Ok(req) => {
                let root = daemon.primary_vault_root();
                match validate_import_sources(&root, &req.target_dir, &req.source_paths) {
                    Ok(_) => {
                        let d = daemon.clone();
                        let target_dir = req.target_dir.clone();
                        let source_paths = req.source_paths.clone();
                        d.reset_cancel();
                        tokio::task::spawn_blocking(move || {
                            let prog = Some(d.progress.clone());
                            if let Err(e) = import_into_drive_with_progress(
                                &root,
                                &target_dir,
                                &source_paths,
                                &prog,
                                Some(d.cancel_flag.as_ref()),
                            ) {
                                if !d.is_cancelled() {
                                    eprintln!("[valise] import error: {e:#}");
                                }
                                return;
                            }
                            if d.is_cancelled() {
                                return;
                            }
                            d.rescan_all_folders_with_progress(true);
                            if !d.is_cancelled() {
                                d.trigger_mesh_relay();
                            }
                        });
                        send_json(&mut stream, 200, json!({ "ok": true, "queued": true })).await?
                    }
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/files/delete") => match serde_json::from_slice::<DeleteFileReq>(body) {
            Ok(req) => {
                let root = daemon.primary_vault_root();
                match delete_drive_item(&root, &req.rel_path) {
                    Ok(()) => {
                        let d = daemon.clone();
                        tokio::task::spawn_blocking(move || {
                            d.rescan_all_folders();
                            d.trigger_mesh_relay();
                        });
                        send_json(&mut stream, 200, json!({ "ok": true })).await?
                    }
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/files/delete-batch") => match serde_json::from_slice::<DeleteBatchReq>(body) {
            Ok(req) => {
                let root = daemon.primary_vault_root();
                let mut deleted = 0usize;
                let mut first_err: Option<String> = None;
                for rel in &req.rel_paths {
                    let trimmed = rel.trim();
                    if trimmed.is_empty() {
                        continue;
                    }
                    match delete_drive_item(&root, trimmed) {
                        Ok(()) => deleted += 1,
                        Err(e) => {
                            if first_err.is_none() {
                                first_err = Some(e.to_string());
                            }
                        }
                    }
                }
                if deleted > 0 {
                    let d = daemon.clone();
                    tokio::task::spawn_blocking(move || {
                        d.rescan_all_folders();
                        d.trigger_mesh_relay();
                    });
                    send_json(&mut stream, 200, json!({ "ok": true, "deleted": deleted })).await?
                } else {
                    let msg = first_err.unwrap_or_else(|| "No items selected".into());
                    send_json(&mut stream, 400, json!({ "error": msg })).await?
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("GET", "/api/files/dirs") => {
            let root = daemon.primary_vault_root();
            match list_all_drive_dirs(&root) {
                Ok(dirs) => send_json(&mut stream, 200, json!({ "dirs": dirs })).await?,
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            }
        }
        ("POST", "/api/files/rename") => match serde_json::from_slice::<RenameFileReq>(body) {
            Ok(req) => {
                let root = daemon.primary_vault_root();
                match rename_drive_item(&root, &req.rel_path, &req.new_name) {
                    Ok(new_rel) => {
                        daemon.rescan_all_folders();
                        daemon.trigger_mesh_relay();
                        send_json(&mut stream, 200, json!({ "ok": true, "rel_path": new_rel })).await?
                    }
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/files/move") => match serde_json::from_slice::<MoveFileReq>(body) {
            Ok(req) => {
                let root = daemon.primary_vault_root();
                match move_drive_item(&root, &req.rel_path, &req.target_dir) {
                    Ok(new_rel) => {
                        let d = daemon.clone();
                        tokio::task::spawn_blocking(move || {
                            d.rescan_all_folders();
                            d.trigger_mesh_relay();
                        });
                        send_json(&mut stream, 200, json!({ "ok": true, "rel_path": new_rel })).await?
                    }
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/files/move-batch") => match serde_json::from_slice::<MoveBatchReq>(body) {
            Ok(req) => {
                let root = daemon.primary_vault_root();
                let mut moved = 0usize;
                let mut first_err: Option<String> = None;
                for rel in &req.rel_paths {
                    let trimmed = rel.trim();
                    if trimmed.is_empty() {
                        continue;
                    }
                    match move_drive_item(&root, trimmed, &req.target_dir) {
                        Ok(_) => moved += 1,
                        Err(e) => {
                            if first_err.is_none() {
                                first_err = Some(e.to_string());
                            }
                        }
                    }
                }
                if moved > 0 {
                    let d = daemon.clone();
                    tokio::task::spawn_blocking(move || {
                        d.rescan_all_folders();
                        d.trigger_mesh_relay();
                    });
                    send_json(&mut stream, 200, json!({ "ok": true, "moved": moved })).await?
                } else {
                    let msg = first_err.unwrap_or_else(|| "No items moved".into());
                    send_json(&mut stream, 400, json!({ "error": msg })).await?
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        // === Conflicts & Trash ===
        ("GET", "/api/conflicts") => {
            let items = list_conflicts(&daemon.db).unwrap_or_default();
            send_json(&mut stream, 200, json!({ "conflicts": items })).await?;
        }
        ("POST", "/api/conflicts/resolve") => {
            match serde_json::from_slice::<ResolveConflictReq>(body) {
                Ok(req) => match resolve_conflict(
                    &daemon.db,
                    &daemon.identity.device_id,
                    &req.folder_id,
                    &req.conflict_rel_path,
                    &req.strategy,
                ) {
                    Ok(()) => send_json(&mut stream, 200, json!({ "ok": true })).await?,
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                },
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            }
        }
        ("GET", "/api/trash") => {
            let items = list_trash(&daemon.db).unwrap_or_default();
            send_json(&mut stream, 200, json!({ "trash": items })).await?;
        }
        ("POST", "/api/trash/restore") => match serde_json::from_slice::<RestoreTrashReq>(body) {
            Ok(req) => match restore_trash_item(
                &daemon.db,
                &daemon.identity.device_id,
                &req.folder_id,
                &req.trash_id,
            ) {
                Ok(restored) => {
                    daemon.rescan_all_folders();
                    daemon.trigger_mesh_relay();
                    send_json(&mut stream, 200, json!({ "ok": true, "restored": restored })).await?
                }
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            },
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/trash/empty") => match serde_json::from_slice::<FolderIdReq>(body) {
            Ok(req) => match empty_trash(&daemon.db, &req.folder_id) {
                Ok(removed) => {
                    send_json(&mut stream, 200, json!({ "ok": true, "removed": removed })).await?
                }
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            },
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        // === Folders & Pairing ===
        ("POST", "/api/folders") => match serde_json::from_slice::<AddFolderReq>(body) {
            Ok(req) => {
                let label = req.label.unwrap_or_else(|| req.folder_id.clone());
                let mode = req.sync_mode.unwrap_or_else(|| "send_receive".into());
                match daemon.add_folder(&req.folder_id, &label, &req.local_path, &mode) {
                    Ok(()) => send_json(&mut stream, 200, json!({ "ok": true })).await?,
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                }
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/folders/toggle") => match serde_json::from_slice::<ToggleFolderReq>(body) {
            Ok(req) => match daemon.db.set_folder_enabled(&req.folder_id, req.enabled) {
                Ok(_) => send_json(&mut stream, 200, json!({ "ok": true })).await?,
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            },
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/folders/remove") => match serde_json::from_slice::<FolderIdReq>(body) {
            Ok(req) => match daemon.db.remove_folder(&req.folder_id) {
                Ok(_) => send_json(&mut stream, 200, json!({ "ok": true })).await?,
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            },
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/discoverable") => match serde_json::from_slice::<DiscoverableReq>(body) {
            Ok(req) => {
                daemon.set_discoverable(req.enabled);
                send_json(
                    &mut stream,
                    200,
                    json!({
                        "ok": true,
                        "discoverable": daemon.is_discoverable(),
                        "expires_in_secs": daemon.discoverable_expires_in_secs()
                    }),
                )
                .await?;
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/pairing/mode") => match serde_json::from_slice::<PairModeReq>(body) {
            Ok(req) => {
                daemon.set_pairing_open(req.open);
                send_json(
                    &mut stream,
                    200,
                    json!({
                        "ok": true,
                        "pairing_open": daemon.is_pairing_open(),
                        "expires_in_secs": daemon.pairing_expires_in_secs()
                    }),
                )
                .await?;
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/peers/pair") => match serde_json::from_slice::<PairPeerReq>(body) {
            Ok(req) => match daemon.sync_addr(&req.addr, true).await {
                Ok(summary) => {
                    send_json(
                        &mut stream,
                        200,
                        json!({
                            "ok": true,
                            "trusted": summary.trusted,
                            "peer_id": summary.peer_id,
                            "peer_name": summary.peer_name,
                            "sas_code": summary.sas_code
                        }),
                    )
                    .await?
                }
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            },
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/peers/approve") => match serde_json::from_slice::<DeviceIdReq>(body) {
            Ok(req) => match daemon.approve_pending(&req.device_id).await {
                Ok(Some(tp)) => send_json(&mut stream, 200, json!({ "ok": true, "peer": tp })).await?,
                Ok(None) => {
                    send_json(&mut stream, 404, json!({ "error": "pending pair not found" })).await?
                }
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            },
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/peers/reject") => match serde_json::from_slice::<DeviceIdReq>(body) {
            Ok(req) => {
                let _ = daemon.db.reject_pending_pair(&req.device_id);
                send_json(&mut stream, 200, json!({ "ok": true })).await?;
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/peers/remove") => match serde_json::from_slice::<DeviceIdReq>(body) {
            Ok(req) => {
                let _ = daemon.db.remove_trusted_peer(&req.device_id);
                send_json(&mut stream, 200, json!({ "ok": true })).await?;
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/peers/folders") => match serde_json::from_slice::<PeerFoldersReq>(body) {
            Ok(req) => {
                let _ = daemon
                    .db
                    .update_peer_allowed_folders(&req.device_id, &req.allowed_folders);
                send_json(&mut stream, 200, json!({ "ok": true })).await?;
            }
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/transfer/cancel") => {
            daemon.cancel_active();
            send_json(&mut stream, 200, json!({ "ok": true })).await?;
        }
        ("POST", "/api/sync") => {
            let req = serde_json::from_slice::<SyncReq>(body).unwrap_or(SyncReq { addr: None });
            if let Some(addr) = req.addr {
                match daemon.sync_addr(&addr, false).await {
                    Ok(s) => {
                        send_json(
                            &mut stream,
                            200,
                            json!({
                                "ok": true,
                                "pulled": s.files_pulled,
                                "pushed": s.files_pushed,
                                "deleted": s.files_deleted,
                                "conflicts": s.conflicts,
                                "resumed_chunks": s.resumed_chunks,
                                "bytes_received": s.bytes_received,
                                "bytes_sent": s.bytes_sent
                            }),
                        )
                        .await?
                    }
                    Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
                }
            } else {
                let synced = daemon.sync_all_reachable().await;
                send_json(&mut stream, 200, json!({ "ok": true, "peers_synced": synced })).await?;
            }
        }
        ("POST", "/api/wifi-direct/start") => {
            match daemon.wifi_direct.start(&daemon.identity.device_id) {
                Ok(st) => {
                    send_json(&mut stream, 200, json!({ "ok": true, "wifi_direct": st })).await?
                }
                Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
            }
        }
        ("POST", "/api/wifi-direct/stop") => match daemon.wifi_direct.stop() {
            Ok(st) => send_json(&mut stream, 200, json!({ "ok": true, "wifi_direct": st })).await?,
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        ("POST", "/api/wifi-direct/wps") => match daemon.wifi_direct.trigger_wps_pbc() {
            Ok(msg) => send_json(&mut stream, 200, json!({ "ok": true, "message": msg })).await?,
            Err(e) => send_json(&mut stream, 400, json!({ "error": e.to_string() })).await?,
        },
        _ => {
            send_json(&mut stream, 404, json!({ "error": "not found" })).await?;
        }
    }

    Ok(())
}

fn build_status(daemon: &DaemonHandle) -> StatusResponse {
    let folders = daemon.db.list_folders().unwrap_or_default();
    let trusted_peers = daemon.db.list_trusted_peers().unwrap_or_default();
    let pending_pairs = daemon.db.list_pending_pairs().unwrap_or_default();
    let discovered_peers = daemon
        .discovered
        .read()
        .map(|m| m.values().cloned().collect())
        .unwrap_or_default();
    let conflicts = list_conflicts(&daemon.db).unwrap_or_default();
    let trash = list_trash(&daemon.db).unwrap_or_default();
    let events = daemon.db.list_events(80).unwrap_or_default();
    let ifaces = list_local_ipv4_interfaces();
    let primary_ip = ifaces
        .first()
        .map(|(_, ip)| ip.to_string())
        .unwrap_or_else(|| "127.0.0.1".into());
    let local_ips = ifaces
        .into_iter()
        .map(|(n, ip)| format!("{n}: {ip}"))
        .collect();
    let pair_qr_payload = format!(
        "valise://pair?ip={}&port={}&id={}&name={}",
        primary_ip, daemon.sync_port, daemon.identity.device_id, daemon.device_name
    );

    StatusResponse {
        device_id: daemon.identity.device_id.clone(),
        formatted_id: format_device_id(&daemon.identity.device_id),
        device_name: daemon.device_name.clone(),
        vault_root: daemon.primary_vault_root().to_string_lossy().into_owned(),
        sync_port: daemon.sync_port,
        api_port: daemon.api_port,
        blind_anchor: daemon.blind_anchor,
        vault_key_fp: daemon.vault_key_fingerprint(),
        discoverable: daemon.is_discoverable(),
        discoverable_expires_in_secs: daemon.discoverable_expires_in_secs(),
        pairing_open: daemon.is_pairing_open(),
        pairing_expires_in_secs: daemon.pairing_expires_in_secs(),
        pair_qr_payload,
        local_ips,
        progress: daemon.current_progress(),
        sync_health: daemon.sync_health(),
        folders,
        trusted_peers,
        discovered_peers,
        pending_pairs,
        conflicts,
        trash,
        wifi_direct: daemon.wifi_direct.status(),
        events,
    }
}

async fn send_json(stream: &mut TcpStream, code: u16, val: serde_json::Value) -> Result<()> {
    let bytes = serde_json::to_vec(&val)?;
    send_response(stream, code, "application/json", &bytes).await
}

async fn send_response(
    stream: &mut TcpStream,
    code: u16,
    content_type: &str,
    body: &[u8],
) -> Result<()> {
    let reason = match code {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        413 => "Payload Too Large",
        _ => "Error",
    };
    let header = format!(
        "HTTP/1.1 {code} {reason}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n\r\n",
        body.len()
    );
    stream.write_all(header.as_bytes()).await?;
    stream.write_all(body).await?;
    stream.flush().await?;
    Ok(())
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn is_valid_local_host(host: &str, api_port: u16) -> bool {
    let h = host.trim().to_ascii_lowercase();
    h == "127.0.0.1"
        || h == format!("127.0.0.1:{api_port}")
        || h == "localhost"
        || h == format!("localhost:{api_port}")
        || h == "[::1]"
        || h == format!("[::1]:{api_port}")
}

fn is_valid_local_origin(origin: &str, api_port: u16) -> bool {
    let o = origin.trim().to_ascii_lowercase();
    o == format!("http://127.0.0.1:{api_port}")
        || o == format!("http://localhost:{api_port}")
        || o == format!("http://[::1]:{api_port}")
}

fn find_subsequence(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack.windows(needle.len()).position(|w| w == needle)
}

const DASHBOARD_HTML: &str = r##"<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Valise</title>
<style>
  :root { --bg:#08080A; --rail:#0E1014; --surface:#12141A; --hover:#1A1D25; --border:#232630; --text:#EEF1F6; --muted:#868C9B; --accent:#C5A164; --accent-hi:#DFC28C; --ok:#46C985; --warn:#DFC28C; --danger:#E06666; }
  * { box-sizing:border-box; }
  body { margin:0; font-family:Inter,ui-sans-serif,system-ui,-apple-system,sans-serif; background:var(--bg); color:var(--text); display:flex; min-height:100vh; }
  nav { width:220px; background:var(--rail); border-right:1px solid var(--border); padding:20px 14px; display:flex; flex-direction:column; gap:4px; }
  .brand { font-size:15px; font-weight:600; padding:6px 10px 18px; letter-spacing:0.22em; display:flex; align-items:center; gap:10px; color:var(--accent-hi); }
  .nav-item { padding:10px 12px; border-radius:9px; color:var(--muted); cursor:pointer; font-size:14px; font-weight:500; display:flex; justify-content:space-between; }
  .nav-item.active { background:rgba(197,161,100,0.14); color:var(--text); }
  .nav-item:hover:not(.active) { background:var(--hover); color:var(--text); }
  main { flex:1; padding:28px 36px; max-width:1080px; }
  .topbar { display:flex; justify-content:space-between; align-items:center; gap:12px; margin-bottom:20px; }
  .crumb { font-size:18px; font-weight:600; display:flex; gap:8px; align-items:center; }
  .crumb span { cursor:pointer; color:var(--muted); }
  .crumb span:last-child { color:var(--text); cursor:default; }
  .btn { border:1px solid var(--border); background:var(--surface); color:var(--text); padding:7px 13px; border-radius:8px; cursor:pointer; font-size:13px; font-weight:500; }
  .btn.primary { background:var(--accent); color:#0b0e14; border-color:transparent; font-weight:600; }
  .btn.ok { background:var(--ok); color:#08160e; border-color:transparent; font-weight:600; }
  .btn.ghost { border:none; background:transparent; color:var(--muted); }
  .btn.ghost:hover { color:var(--danger); }
  table { width:100%; border-collapse:collapse; }
  th { text-align:left; font-size:11px; text-transform:uppercase; letter-spacing:0.06em; color:var(--muted); padding:8px 12px; border-bottom:1px solid var(--border); }
  td { padding:11px 12px; border-bottom:1px solid rgba(37,44,59,0.6); font-size:13.5px; }
  tr.item:hover { background:var(--hover); cursor:pointer; }
  .card { background:var(--surface); border:1px solid var(--border); border-radius:12px; padding:18px; margin-bottom:14px; }
  .row { display:flex; justify-content:space-between; align-items:center; gap:12px; padding:10px 0; border-bottom:1px solid rgba(37,44,59,0.5); }
  .row:last-child { border-bottom:none; }
  .muted { color:var(--muted); font-size:12px; }
  input { background:var(--surface); color:var(--text); border:1px solid var(--border); border-radius:8px; padding:7px 11px; font-size:13px; }
</style>
</head>
<body>
<nav>
  <div class="brand"><svg width="24" height="24" viewBox="0 0 108 108"><rect width="108" height="108" rx="22" fill="#08080A" stroke="#232630" stroke-width="2"/><path d="M35,23 H73 L85,35 V73 L73,85 H35 L23,73 V35 Z" fill="none" stroke="#C5A164" stroke-width="5" stroke-linejoin="round"/><path d="M37,39 L54,71 L71,39" fill="none" stroke="#C5A164" stroke-width="5.2" stroke-linecap="round" stroke-linejoin="round"/><rect x="44.5" y="37" width="19" height="4.4" rx="1.2" fill="#DFC28C"/><rect x="48.5" y="45.5" width="11" height="4.4" rx="1.2" fill="#C5A164"/></svg>VALISE</div>
  <div class="nav-item active" id="n-files" onclick="tab('files')">Files</div>
  <div class="nav-item" id="n-sync" onclick="tab('sync')">Sync</div>
  <div class="nav-item" id="n-pair" onclick="tab('pair')">Pairing</div>
  <div style="flex:1"></div>
  <div class="muted" id="foot" style="padding:8px 10px"></div>
</nav>
<main id="view"></main>
<script>
let curTab='files', curPath='', curQ='', st=null, files=[], authPrompted=false;
function apiHeaders(extra){ const t = sessionStorage.getItem('valise_token')||''; return Object.assign(t?{'Authorization':'Bearer '+t}:{}, extra||{}); }
async function apiFetch(u, opts){
  const r = await fetch(u, Object.assign({}, opts||{}, {headers: apiHeaders((opts&&opts.headers)||{})}));
  if(r.status===401 && !authPrompted){
    authPrompted=true;
    const tok = prompt('Enter local Valise API token (run `valise token` in a terminal):');
    if(tok && tok.trim()){ sessionStorage.setItem('valise_token', tok.trim()); authPrompted=false; return apiFetch(u, opts); }
  }
  return r;
}
async function post(u,b){ await apiFetch(u,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(b)}); await load(); }
function fmtB(b){ if(!b)return '—'; if(b<1024)return b+' B'; if(b<1048576)return (b/1024).toFixed(1)+' KB'; return (b/1048576).toFixed(1)+' MB'; }
function fmtD(ms){ return ms ? new Date(ms).toLocaleDateString() : '—'; }
function tab(t){ curTab=t; ['files','sync','pair'].forEach(x=>document.getElementById('n-'+x).classList.toggle('active',x===t)); render(); }
async function load(){
  const sr = await apiFetch('/api/status');
  if(!sr.ok) return;
  st = await sr.json();
  const fr = await (await apiFetch(`/api/files?path=${encodeURIComponent(curPath)}&q=${encodeURIComponent(curQ)}`)).json();
  files = fr.entries || [];
  document.getElementById('foot').textContent = st.device_name;
  render();
}
function render(){
  const v = document.getElementById('view');
  if(!st) return;
  if(curTab==='files'){
    const parts = curPath ? curPath.split('/') : [];
    let acc='', crumbs = `<span onclick="curPath='';load()">Vault</span>`;
    parts.forEach(p=>{ acc = acc? acc+'/'+p : p; const target=acc; crumbs += ` / <span onclick="curPath='${target}';load()">${p}</span>`; });
    v.innerHTML = `<div class="topbar"><div class="crumb">${crumbs}</div>
      <div style="display:flex;gap:8px;align-items:center">
        <input placeholder="Search files..." value="${curQ}" oninput="curQ=this.value;load()" />
        <button class="btn" onclick="newDir()">+ Folder</button>
      </div></div>
      <table><thead><tr><th>Name</th><th style="width:120px">Modified</th><th style="width:100px">Size</th><th style="width:70px"></th></tr></thead><tbody>
      ${files.length ? files.map(f=>`<tr class="item" onclick="${f.is_dir?`curPath='${f.rel_path}';curQ='';load()`:''}">
        <td>${f.is_dir?'📁':'📄'} ${f.name}</td><td class="muted">${fmtD(f.mtime_ms)}</td><td class="muted">${f.is_dir?(f.item_count+' items'):fmtB(f.size)}</td>
        <td><button class="btn ghost" onclick="event.stopPropagation();post('/api/files/delete',{rel_path:'${f.rel_path}'})">Trash</button></td></tr>`).join('')
      : `<tr><td colspan="4" class="muted" style="padding:36px;text-align:center">This folder is empty.</td></tr>`}
      </tbody></table>`;
  } else if(curTab==='sync'){
    v.innerHTML = `<div class="topbar"><div class="crumb"><span>Sync</span></div><button class="btn primary" onclick="post('/api/sync',{})">Sync Now</button></div>
      <div class="card"><strong>${st.progress.active?('Syncing '+st.progress.current_file):'Up to date'}</strong><div class="muted" style="margin-top:4px">${st.vault_root}</div></div>
      ${st.trash.length?`<div class="card"><strong>Recently Deleted</strong>${st.trash.slice(0,8).map(t=>`<div class="row"><span>${t.original_rel_path}</span><button class="btn ok" onclick="post('/api/trash/restore',{folder_id:'${t.folder_id}',trash_id:'${t.trash_id}'})">Restore</button></div>`).join('')}</div>`:''}`;
  } else {
    const tids = new Set(st.trusted_peers.map(p=>p.device_id));
    v.innerHTML = `<div class="topbar"><div class="crumb"><span>Pairing</span></div></div>
      ${st.pending_pairs.map(p=>`<div class="card" style="border-color:var(--warn)"><div class="row"><div><strong>Allow ${p.device_name}?</strong><div class="muted">Verification code: ${p.sas_code}</div></div>
      <div style="display:flex;gap:8px"><button class="btn ok" onclick="post('/api/peers/approve',{device_id:'${p.device_id}'})">Allow</button><button class="btn" onclick="post('/api/peers/reject',{device_id:'${p.device_id}'})">Decline</button></div></div></div>`).join('')}
      <div class="card"><strong>Nearby on Home Wi-Fi</strong>${st.discovered_peers.map(p=>`<div class="row"><div>${p.device_name} <span class="muted">${p.ip}</span></div>
      ${tids.has(p.device_id)?'<span class="muted">Paired</span>':`<button class="btn primary" onclick="post('/api/peers/pair',{addr:'${p.ip}:${p.port}'})">Pair</button>`}</div>`).join('')||'<div class="muted" style="padding-top:8px">Looking for devices on your network...</div>'}</div>
      <div class="card"><div class="row"><div><strong>Direct Connect (Away from home)</strong><div class="muted">${st.wifi_direct.active?(st.wifi_direct.ssid+' • '+st.wifi_direct.passphrase):'Sync PC and phone directly without a router'}</div></div>
      <button class="btn ${st.wifi_direct.active?'':'primary'}" onclick="post('/api/wifi-direct/${st.wifi_direct.active?'stop':'start'}',{})">${st.wifi_direct.active?'Turn Off':'Turn On'}</button></div></div>`;
  }
}
function newDir(){ const n = prompt('Folder name'); if(n&&n.trim()) post('/api/files/mkdir',{rel_path:curPath?curPath+'/'+n.trim():n.trim()}); }
load(); setInterval(load, 2500);
</script>
</body>
</html>
"##;

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    async fn send_raw(addr: std::net::SocketAddr, req: &str) -> String {
        let mut s = TcpStream::connect(addr).await.unwrap();
        s.write_all(req.as_bytes()).await.unwrap();
        let mut out = Vec::new();
        s.read_to_end(&mut out).await.unwrap();
        String::from_utf8_lossy(&out).into_owned()
    }

    #[tokio::test]
    async fn test_api_enforces_bearer_token_and_blocks_cors_and_dns_rebinding() {
        let dir = TempDir::new().unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let daemon = DaemonHandle::new(&dir.path().to_path_buf(), "test-node".into(), 0, addr.port())
            .unwrap();
        let token = daemon.api_token.clone();
        assert_eq!(token.len(), 64);

        let srv_daemon = daemon.clone();
        let srv = tokio::spawn(async move {
            for _ in 0..5 {
                let (stream, _) = listener.accept().await.unwrap();
                let _ = handle_http(stream, srv_daemon.clone()).await;
            }
        });

        // 1. Unauthenticated request must fail with 401
        let r1 = send_raw(
            addr,
            &format!("GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n\r\n", addr.port()),
        )
        .await;
        assert!(r1.starts_with("HTTP/1.1 401 "), "got: {r1}");
        assert!(!r1.contains("Access-Control-Allow-Origin"));

        // 2. Wrong bearer token must fail with 401
        let r2 = send_raw(
            addr,
            &format!(
                "GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer deadbeef\r\n\r\n",
                addr.port()
            ),
        )
        .await;
        assert!(r2.starts_with("HTTP/1.1 401 "), "got: {r2}");

        // 3. Cross-origin Origin header must be blocked with 403 even with valid token
        let r3 = send_raw(
            addr,
            &format!(
                "GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: https://evil.example\r\nAuthorization: Bearer {}\r\n\r\n",
                addr.port(),
                token
            ),
        )
        .await;
        assert!(r3.starts_with("HTTP/1.1 403 "), "got: {r3}");

        // 4. Non-loopback Host header (DNS rebinding) must be blocked with 403
        let r4 = send_raw(
            addr,
            &format!(
                "GET /api/status HTTP/1.1\r\nHost: rebind.evil.example:{}\r\nAuthorization: Bearer {}\r\n\r\n",
                addr.port(),
                token
            ),
        )
        .await;
        assert!(r4.starts_with("HTTP/1.1 403 "), "got: {r4}");

        // 5. Valid loopback request with Bearer token succeeds with 200 and no wildcard CORS
        let r5 = send_raw(
            addr,
            &format!(
                "GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {}\r\n\r\n",
                addr.port(),
                token
            ),
        )
        .await;
        assert!(r5.starts_with("HTTP/1.1 200 OK"), "got: {r5}");
        assert!(!r5.contains("Access-Control-Allow-Origin"));
        assert!(r5.contains("\"device_name\":\"test-node\""));

        let _ = srv.await;
    }
}
