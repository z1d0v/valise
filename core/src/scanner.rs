use anyhow::{bail, Result};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Instant, UNIX_EPOCH};
use walkdir::WalkDir;

use crate::chunker::{chunk_file, ChunkMeta};
use crate::state::{increment_vv, now_ms, FileRecord, FolderRecord, StateDb};
use crate::sync::{ProgressHandle, TransferProgress};
use crate::{DIR_MARKER_HASH, DIR_MODE, STAGE_DIR_NAME, TMP_PREFIX, TRASH_DIR_NAME};

fn update_progress(progress: &Option<ProgressHandle>, p: TransferProgress) {
    if let Some(h) = progress {
        if let Ok(mut w) = h.write() {
            *w = p;
        }
    }
}

fn reset_progress(progress: &Option<ProgressHandle>) {
    update_progress(
        progress,
        TransferProgress {
            active: false,
            phase: "idle".into(),
            ..Default::default()
        },
    );
}

fn is_cancelled(cancel: Option<&AtomicBool>) -> bool {
    cancel.map(|c| c.load(Ordering::SeqCst)).unwrap_or(false)
}

#[cfg(target_os = "linux")]
fn copy_file_fast(src: &Path, dst: &Path, cancel: Option<&AtomicBool>) -> Result<u64> {
    use std::os::unix::io::AsRawFd;
    const FICLONE: libc::c_ulong = 0x4004_9409;
    if is_cancelled(cancel) {
        bail!("Import cancelled");
    }
    let mut src_file = fs::File::open(src)?;
    let meta = src_file.metadata()?;
    let mut dst_file = fs::File::create(dst)?;
    let rc = unsafe { libc::ioctl(dst_file.as_raw_fd(), FICLONE as _, src_file.as_raw_fd()) };
    if rc == 0 {
        let _ = dst_file.set_permissions(meta.permissions());
        drop(dst_file);
        return Ok(meta.len());
    }
    let mut buf = vec![0u8; 256 * 1024];
    let mut total = 0u64;
    loop {
        if is_cancelled(cancel) {
            drop(dst_file);
            let _ = fs::remove_file(dst);
            bail!("Import cancelled");
        }
        let n = src_file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        dst_file.write_all(&buf[..n])?;
        total += n as u64;
    }
    let _ = dst_file.set_permissions(meta.permissions());
    Ok(total)
}

#[cfg(not(target_os = "linux"))]
fn copy_file_fast(src: &Path, dst: &Path, cancel: Option<&AtomicBool>) -> Result<u64> {
    if is_cancelled(cancel) {
        bail!("Import cancelled");
    }
    let mut src_file = fs::File::open(src)?;
    let mut dst_file = fs::File::create(dst)?;
    let mut buf = vec![0u8; 256 * 1024];
    let mut total = 0u64;
    loop {
        if is_cancelled(cancel) {
            drop(dst_file);
            let _ = fs::remove_file(dst);
            bail!("Import cancelled");
        }
        let n = src_file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        dst_file.write_all(&buf[..n])?;
        total += n as u64;
    }
    Ok(total)
}

#[derive(Debug, Default, Clone)]
pub struct ScanStats {
    pub scanned: usize,
    pub added_or_updated: usize,
    pub deleted: usize,
    pub changed_paths: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConflictItem {
    pub folder_id: String,
    pub conflict_rel_path: String,
    pub canonical_rel_path: String,
    pub conflict_size: u64,
    pub canonical_size: Option<u64>,
    pub conflict_mtime_ms: i64,
    pub canonical_mtime_ms: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrashItem {
    pub folder_id: String,
    pub trash_id: String, // "<timestamp>/<rel_path>"
    pub original_rel_path: String,
    pub deleted_at_secs: i64,
    pub size: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DriveEntry {
    pub name: String,
    pub rel_path: String,
    pub is_dir: bool,
    pub size: u64,
    pub mtime_ms: i64,
    pub ext: String,
    pub item_count: usize,
}

fn is_internal_name(name: &str) -> bool {
    name == TRASH_DIR_NAME
        || name == STAGE_DIR_NAME
        || name.starts_with(TMP_PREFIX)
        || name == ".DS_Store"
        || name == "Thumbs.db"
        || name == ".valiseignore"
}

fn dir_direct_item_count(dir: &Path) -> usize {
    fs::read_dir(dir)
        .map(|rd| {
            rd.flatten()
                .filter(|e| !is_internal_name(&e.file_name().to_string_lossy()))
                .count()
        })
        .unwrap_or(0)
}

fn dir_recursive_size(dir: &Path) -> u64 {
    let mut total = 0u64;
    for entry in WalkDir::new(dir)
        .min_depth(1)
        .follow_links(false)
        .into_iter()
        .filter_entry(|e| !is_internal_name(&e.file_name().to_string_lossy()))
        .flatten()
    {
        if entry.file_type().is_file() {
            total = total.saturating_add(entry.metadata().map(|m| m.len()).unwrap_or(0));
        }
    }
    total
}

pub fn list_drive_dir(root: &Path, rel_dir: &str, query: Option<&str>) -> Result<Vec<DriveEntry>> {
    if !root.exists() {
        fs::create_dir_all(root)?;
    }
    let clean_dir = rel_dir.trim_matches('/');
    let target = if clean_dir.is_empty() {
        root.to_path_buf()
    } else {
        root.join(validate_rel(clean_dir)?)
    };
    if !target.exists() || !target.is_dir() {
        return Ok(Vec::new());
    }

    let q_lower = query
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty());

    let mut entries = Vec::new();
    if let Some(q) = q_lower {
        // Recursive search within current directory
        for entry in WalkDir::new(&target)
            .min_depth(1)
            .follow_links(false)
            .into_iter()
            .filter_entry(|e| !is_internal_name(&e.file_name().to_string_lossy()))
            .flatten()
        {
            let name = entry.file_name().to_string_lossy().into_owned();
            if !name.to_lowercase().contains(&q) {
                continue;
            }
            let Some(rel_path) = normalize_rel_path(root, entry.path()) else {
                continue;
            };
            let Ok(meta) = entry.metadata() else {
                continue;
            };
            let is_dir = meta.is_dir();
            let ext = if is_dir {
                String::new()
            } else {
                entry
                    .path()
                    .extension()
                    .and_then(|e| e.to_str())
                    .unwrap_or("")
                    .to_lowercase()
            };
            entries.push(DriveEntry {
                name,
                rel_path,
                is_dir,
                size: if is_dir {
                    dir_recursive_size(entry.path())
                } else {
                    meta.len()
                },
                mtime_ms: file_mtime_ms(&meta),
                ext,
                item_count: if is_dir {
                    dir_direct_item_count(entry.path())
                } else {
                    0
                },
            });
        }
    } else {
        for item in fs::read_dir(&target)?.flatten() {
            let name = item.file_name().to_string_lossy().into_owned();
            if is_internal_name(&name) {
                continue;
            }
            let path = item.path();
            let Ok(meta) = item.metadata() else {
                continue;
            };
            let is_dir = meta.is_dir();
            let rel_path = if clean_dir.is_empty() {
                name.clone()
            } else {
                format!("{clean_dir}/{name}")
            };
            let item_count = if is_dir {
                dir_direct_item_count(&path)
            } else {
                0
            };
            let ext = if is_dir {
                String::new()
            } else {
                path.extension()
                    .and_then(|e| e.to_str())
                    .unwrap_or("")
                    .to_lowercase()
            };
            entries.push(DriveEntry {
                name,
                rel_path,
                is_dir,
                size: if is_dir {
                    dir_recursive_size(&path)
                } else {
                    meta.len()
                },
                mtime_ms: file_mtime_ms(&meta),
                ext,
                item_count,
            });
        }
    }

    entries.sort_by(|a, b| {
        b.is_dir
            .cmp(&a.is_dir)
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
    Ok(entries)
}

pub fn create_drive_dir(root: &Path, rel_path: &str) -> Result<String> {
    let clean = rel_path.trim_matches('/');
    let safe = validate_rel(clean)?;
    fs::create_dir_all(root.join(&safe))?;
    Ok(clean.to_string())
}

fn copy_dir_recursive(src: &Path, dst: &Path) -> Result<usize> {
    fs::create_dir_all(dst)?;
    let mut count = 0usize;
    for entry in fs::read_dir(src)?.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if is_internal_name(&name) {
            continue;
        }
        let s = entry.path();
        let d = dst.join(&name);
        if s.is_dir() {
            count += copy_dir_recursive(&s, &d)?;
        } else if s.is_file() {
            copy_file_fast(&s, &d, None)?;
            count += 1;
        }
    }
    Ok(count)
}

fn copy_dir_recursive_progress(
    src: &Path,
    dst: &Path,
    files_done: &mut usize,
    files_total: usize,
    bytes_done: &mut u64,
    bytes_total: u64,
    started_at: Instant,
    progress: &Option<ProgressHandle>,
    cancel: Option<&AtomicBool>,
) -> Result<usize> {
    if is_cancelled(cancel) {
        bail!("Import cancelled");
    }
    fs::create_dir_all(dst)?;
    let mut count = 0usize;
    for entry in fs::read_dir(src)?.flatten() {
        if is_cancelled(cancel) {
            bail!("Import cancelled");
        }
        let name = entry.file_name().to_string_lossy().into_owned();
        if is_internal_name(&name) {
            continue;
        }
        let s = entry.path();
        let d = dst.join(&name);
        if s.is_dir() {
            count += copy_dir_recursive_progress(
                &s,
                &d,
                files_done,
                files_total,
                bytes_done,
                bytes_total,
                started_at,
                progress,
                cancel,
            )?;
        } else if s.is_file() {
            let copied = copy_file_fast(&s, &d, cancel)?;
            *files_done += 1;
            *bytes_done += copied;
            count += 1;
            let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
            update_progress(
                progress,
                TransferProgress {
                    active: true,
                    phase: "importing".into(),
                    peer_name: String::new(),
                    folder_id: crate::DEFAULT_VAULT_ID.into(),
                    current_file: name,
                    files_done: *files_done,
                    files_total,
                    bytes_done: *bytes_done,
                    bytes_total,
                    speed_bps: (*bytes_done as f64 / elapsed) as u64,
                },
            );
        }
    }
    Ok(count)
}

fn unique_dest_path(dir: &Path, base_name: &str) -> PathBuf {
    let candidate = dir.join(base_name);
    if !candidate.exists() {
        return candidate;
    }
    let p = Path::new(base_name);
    let stem = p.file_stem().and_then(|s| s.to_str()).unwrap_or(base_name);
    let ext = p.extension().and_then(|s| s.to_str());
    for i in 2..1000 {
        let name = match ext {
            Some(e) => format!("{stem} ({i}).{e}"),
            None => format!("{stem} ({i})"),
        };
        let next = dir.join(name);
        if !next.exists() {
            return next;
        }
    }
    dir.join(format!("{base_name}-{}", now_ms()))
}

pub fn validate_import_sources(root: &Path, target_rel_dir: &str, source_paths: &[String]) -> Result<Vec<PathBuf>> {
    let clean_dir = target_rel_dir.trim_matches('/');
    let dst_dir = if clean_dir.is_empty() {
        root.to_path_buf()
    } else {
        root.join(validate_rel(clean_dir)?)
    };
    let mut valid = Vec::new();
    for src_str in source_paths {
        let src = PathBuf::from(src_str.trim());
        if !src.exists() {
            continue;
        }
        if src.is_dir() {
            if let (Ok(cs), Ok(cd)) = (fs::canonicalize(&src), fs::canonicalize(&dst_dir)) {
                if cd.starts_with(&cs) {
                    bail!("Cannot import a folder into itself");
                }
            }
        }
        valid.push(src);
    }
    if valid.is_empty() {
        bail!("No valid files or folders selected");
    }
    Ok(valid)
}

pub fn import_into_drive(root: &Path, target_rel_dir: &str, source_paths: &[String]) -> Result<usize> {
    import_into_drive_with_progress(root, target_rel_dir, source_paths, &None, None)
}

pub fn import_into_drive_with_progress(
    root: &Path,
    target_rel_dir: &str,
    source_paths: &[String],
    progress: &Option<ProgressHandle>,
    cancel: Option<&AtomicBool>,
) -> Result<usize> {
    if !root.exists() {
        fs::create_dir_all(root)?;
    }
    let clean_dir = target_rel_dir.trim_matches('/');
    let dst_dir = if clean_dir.is_empty() {
        root.to_path_buf()
    } else {
        root.join(validate_rel(clean_dir)?)
    };
    fs::create_dir_all(&dst_dir)?;

    let sources = validate_import_sources(root, target_rel_dir, source_paths)?;

    // Fast metadata pre-pass so UI shows accurate file count & byte progress
    let mut files_total = 0usize;
    let mut bytes_total = 0u64;
    for src in &sources {
        if is_cancelled(cancel) {
            reset_progress(progress);
            bail!("Import cancelled");
        }
        if src.is_dir() {
            for e in WalkDir::new(src)
                .follow_links(false)
                .into_iter()
                .filter_entry(|e| !is_internal_name(&e.file_name().to_string_lossy()))
                .flatten()
            {
                if e.file_type().is_file() {
                    files_total += 1;
                    bytes_total += e.metadata().map(|m| m.len()).unwrap_or(0);
                }
            }
        } else if src.is_file() {
            files_total += 1;
            bytes_total += fs::metadata(src).map(|m| m.len()).unwrap_or(0);
        }
    }

    let started_at = Instant::now();
    let mut files_done = 0usize;
    let mut bytes_done = 0u64;

    if files_total > 0 {
        let first_name = sources[0]
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("files")
            .to_string();
        update_progress(
            progress,
            TransferProgress {
                active: true,
                phase: "importing".into(),
                peer_name: String::new(),
                folder_id: crate::DEFAULT_VAULT_ID.into(),
                current_file: first_name,
                files_done: 0,
                files_total,
                bytes_done: 0,
                bytes_total,
                speed_bps: 0,
            },
        );
    }

    let mut imported = 0usize;
    let mut created_targets: Vec<PathBuf> = Vec::new();
    let res: Result<usize> = (|| {
        for src in &sources {
            if is_cancelled(cancel) {
                bail!("Import cancelled");
            }
            let Some(base_name) = src.file_name().and_then(|n| n.to_str()) else {
                continue;
            };
            let dst = unique_dest_path(&dst_dir, base_name);
            created_targets.push(dst.clone());
            if src.is_dir() {
                imported += copy_dir_recursive_progress(
                    src,
                    &dst,
                    &mut files_done,
                    files_total,
                    &mut bytes_done,
                    bytes_total,
                    started_at,
                    progress,
                    cancel,
                )?;
            } else if src.is_file() {
                let copied = copy_file_fast(src, &dst, cancel)?;
                files_done += 1;
                bytes_done += copied;
                imported += 1;
                let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
                update_progress(
                    progress,
                    TransferProgress {
                        active: true,
                        phase: "importing".into(),
                        peer_name: String::new(),
                        folder_id: crate::DEFAULT_VAULT_ID.into(),
                        current_file: base_name.to_string(),
                        files_done,
                        files_total,
                        bytes_done,
                        bytes_total,
                        speed_bps: (bytes_done as f64 / elapsed) as u64,
                    },
                );
            }
        }
        Ok(imported)
    })();

    reset_progress(progress);
    if res.is_err() && is_cancelled(cancel) {
        // Roll back partial destination folders/files created by this cancelled import
        for path in created_targets {
            if path.is_dir() {
                let _ = fs::remove_dir_all(&path);
            } else if path.is_file() {
                let _ = fs::remove_file(&path);
            }
        }
    }
    res
}

pub fn delete_drive_item(root: &Path, rel_path: &str) -> Result<()> {
    let clean = rel_path.trim_matches('/');
    let safe = validate_rel(clean)?;
    let src = root.join(&safe);
    if !src.exists() {
        return Ok(());
    }
    let trash_dst = root
        .join(TRASH_DIR_NAME)
        .join(format!("{}", now_ms() / 1000))
        .join(&safe);
    if let Some(p) = trash_dst.parent() {
        fs::create_dir_all(p)?;
    }
    if fs::rename(&src, &trash_dst).is_err() {
        if src.is_dir() {
            copy_dir_recursive(&src, &trash_dst)?;
            fs::remove_dir_all(&src)?;
        } else {
            fs::copy(&src, &trash_dst)?;
            fs::remove_file(&src)?;
        }
    }
    Ok(())
}

pub fn rename_drive_item(root: &Path, rel_path: &str, new_name: &str) -> Result<String> {
    let clean_old = rel_path.trim_matches('/');
    let safe_old = validate_rel(clean_old)?;
    let clean_name = new_name.trim().replace('/', "_").replace('\\', "_");
    if clean_name.is_empty() || clean_name == "." || clean_name == ".." {
        bail!("Invalid name");
    }
    let parent = clean_old.rsplit_once('/').map(|(p, _)| p).unwrap_or("");
    let new_rel = if parent.is_empty() {
        clean_name
    } else {
        format!("{parent}/{clean_name}")
    };
    if new_rel == clean_old {
        return Ok(new_rel);
    }
    let safe_new = validate_rel(&new_rel)?;
    let src = root.join(&safe_old);
    let dst = root.join(&safe_new);
    if !src.exists() {
        bail!("Item not found");
    }
    if dst.exists() {
        bail!("An item with that name already exists");
    }
    fs::rename(&src, &dst)?;
    Ok(new_rel)
}

pub fn move_drive_item(root: &Path, rel_path: &str, target_dir: &str) -> Result<String> {
    let clean_old = rel_path.trim_matches('/');
    let safe_old = validate_rel(clean_old)?;
    let clean_target = target_dir.trim_matches('/');
    let base_name = clean_old.rsplit_once('/').map(|(_, n)| n).unwrap_or(clean_old);
    let new_rel = if clean_target.is_empty() {
        base_name.to_string()
    } else {
        format!("{clean_target}/{base_name}")
    };
    if new_rel == clean_old {
        return Ok(new_rel);
    }
    if new_rel.starts_with(&format!("{clean_old}/")) {
        bail!("Cannot move a folder into itself");
    }
    let safe_new = validate_rel(&new_rel)?;
    let src = root.join(&safe_old);
    let dst = root.join(&safe_new);
    if !src.exists() {
        bail!("Item not found");
    }
    if dst.exists() {
        bail!("An item named '{base_name}' already exists there");
    }
    if let Some(p) = dst.parent() {
        fs::create_dir_all(p)?;
    }
    fs::rename(&src, &dst)?;
    Ok(new_rel)
}

pub fn list_all_drive_dirs(root: &Path) -> Result<Vec<String>> {
    let mut dirs = vec![String::new()];
    if !root.exists() {
        return Ok(dirs);
    }
    let patterns = load_ignore_patterns(root);
    for entry in WalkDir::new(root)
        .min_depth(1)
        .into_iter()
        .filter_entry(|e| {
            let name = e.file_name().to_string_lossy();
            !is_internal_name(&name)
        })
        .flatten()
    {
        if !entry.file_type().is_dir() {
            continue;
        }
        if let Some(rel) = normalize_rel_path(root, entry.path()) {
            if !is_ignored(&rel, &patterns) {
                dirs.push(rel);
            }
        }
    }
    dirs.sort();
    Ok(dirs)
}

fn load_ignore_patterns(root: &Path) -> Vec<String> {
    let ignore_file = root.join(".valiseignore");
    let Ok(text) = fs::read_to_string(ignore_file) else {
        return Vec::new();
    };
    text.lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(ToString::to_string)
        .collect()
}

pub fn is_ignored(rel_path: &str, patterns: &[String]) -> bool {
    for part in rel_path.split('/') {
        if part == TRASH_DIR_NAME
            || part == STAGE_DIR_NAME
            || part.starts_with(TMP_PREFIX)
            || part == ".DS_Store"
            || part == "Thumbs.db"
            || part == ".valiseignore"
        {
            return true;
        }
    }
    for pat in patterns {
        if let Some(suffix) = pat.strip_prefix('*') {
            if rel_path.ends_with(suffix) {
                return true;
            }
        } else if rel_path == pat || rel_path.starts_with(&format!("{pat}/")) {
            return true;
        }
    }
    false
}

fn normalize_rel_path(root: &Path, path: &Path) -> Option<String> {
    let rel = path.strip_prefix(root).ok()?;
    let parts: Vec<String> = rel
        .components()
        .map(|c| c.as_os_str().to_string_lossy().into_owned())
        .collect();
    if parts.is_empty() {
        return None;
    }
    Some(parts.join("/"))
}

fn file_mtime_ms(meta: &fs::Metadata) -> i64 {
    meta.modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(unix)]
fn file_mode(meta: &fs::Metadata) -> u32 {
    use std::os::unix::fs::PermissionsExt;
    meta.permissions().mode() & 0o777
}

#[cfg(not(unix))]
fn file_mode(_meta: &fs::Metadata) -> u32 {
    0o644
}

/// Scans a single folder, updating the SQLite index incrementally.
/// Unchanged files (same size & mtime_ms) are skipped without re-hashing.
pub fn scan_folder(db: &StateDb, folder: &FolderRecord, device_id: &str) -> Result<ScanStats> {
    scan_folder_with_progress(db, folder, device_id, &None, None)
}

pub fn scan_folder_with_progress(
    db: &StateDb,
    folder: &FolderRecord,
    device_id: &str,
    progress: &Option<ProgressHandle>,
    cancel: Option<&AtomicBool>,
) -> Result<ScanStats> {
    let root = PathBuf::from(&folder.local_path);
    if !root.exists() {
        fs::create_dir_all(&root)?;
    }

    let patterns = load_ignore_patterns(&root);
    let existing: HashMap<String, FileRecord> = db
        .list_files_meta(&folder.folder_id)?
        .into_iter()
        .map(|r| (r.rel_path.clone(), r))
        .collect();

    let mut seen_paths = HashSet::new();
    let mut stats = ScanStats::default();
    let mut to_chunk: Vec<(PathBuf, String, u64, i64, u32)> = Vec::new();

    for entry in WalkDir::new(&root)
        .follow_links(false)
        .into_iter()
        .filter_entry(|e| {
            let name = e.file_name().to_string_lossy();
            name != TRASH_DIR_NAME && name != STAGE_DIR_NAME && !name.starts_with(TMP_PREFIX)
        })
        .flatten()
    {
        let is_dir = entry.file_type().is_dir();
        let is_file = entry.file_type().is_file();
        if !is_dir && !is_file {
            continue;
        }
        let Some(rel_path) = normalize_rel_path(&root, entry.path()) else {
            continue;
        };
        if is_ignored(&rel_path, &patterns) {
            continue;
        }

        seen_paths.insert(rel_path.clone());
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        let mtime_ms = file_mtime_ms(&meta);

        if is_dir {
            if let Some(prev) = existing.get(&rel_path) {
                if !prev.deleted && prev.file_hash == DIR_MARKER_HASH {
                    continue;
                }
            }
            let next_version = match existing.get(&rel_path) {
                Some(prev) => increment_vv(&prev.version, device_id),
                None => {
                    let mut v = std::collections::BTreeMap::new();
                    v.insert(device_id.to_string(), 1);
                    v
                }
            };
            let record = FileRecord {
                folder_id: folder.folder_id.clone(),
                rel_path: rel_path.clone(),
                size: 0,
                mtime_ms,
                mode: DIR_MODE,
                deleted: false,
                file_hash: DIR_MARKER_HASH.to_string(),
                chunks: Vec::new(),
                version: next_version,
                modified_by: device_id.to_string(),
                updated_at: now_ms(),
            };
            db.upsert_file(&record)?;
            stats.added_or_updated += 1;
            stats.changed_paths.push(rel_path);
            continue;
        }

        stats.scanned += 1;

        let size = meta.len();
        let mode = file_mode(&meta);

        if let Some(prev) = existing.get(&rel_path) {
            if !prev.deleted && prev.file_hash != DIR_MARKER_HASH && prev.size == size && prev.mtime_ms == mtime_ms {
                continue;
            }
        }
        to_chunk.push((entry.path().to_path_buf(), rel_path, size, mtime_ms, mode));
    }

    let bytes_total: u64 = to_chunk.iter().map(|x| x.2).sum();
    let files_total = to_chunk.len();
    let report_indexing = progress.is_some() && (bytes_total >= 2 * 1024 * 1024 || files_total >= 8);
    let started_at = Instant::now();
    let mut bytes_done = 0u64;

    for (idx, (abs_path, rel_path, size, mtime_ms, mode)) in to_chunk.into_iter().enumerate() {
        if is_cancelled(cancel) {
            if report_indexing {
                reset_progress(progress);
            }
            return Ok(stats);
        }
        if report_indexing {
            let short_name = rel_path.rsplit('/').next().unwrap_or(&rel_path).to_string();
            let elapsed = started_at.elapsed().as_secs_f64().max(0.05);
            update_progress(
                progress,
                TransferProgress {
                    active: true,
                    phase: "indexing".into(),
                    peer_name: String::new(),
                    folder_id: folder.folder_id.clone(),
                    current_file: short_name,
                    files_done: idx,
                    files_total,
                    bytes_done,
                    bytes_total,
                    speed_bps: (bytes_done as f64 / elapsed) as u64,
                },
            );
        }

        let chunked = chunk_file(&abs_path)?;
        bytes_done += size;
        let next_version = match existing.get(&rel_path) {
            Some(prev) if !prev.deleted && prev.file_hash == chunked.file_hash => {
                prev.version.clone()
            }
            Some(prev) => increment_vv(&prev.version, device_id),
            None => {
                let mut v = std::collections::BTreeMap::new();
                v.insert(device_id.to_string(), 1);
                v
            }
        };

        let record = FileRecord {
            folder_id: folder.folder_id.clone(),
            rel_path: rel_path.clone(),
            size: chunked.total_size,
            mtime_ms,
            mode,
            deleted: false,
            file_hash: chunked.file_hash,
            chunks: chunked.chunks,
            version: next_version,
            modified_by: device_id.to_string(),
            updated_at: now_ms(),
        };
        db.upsert_file(&record)?;
        stats.added_or_updated += 1;
        stats.changed_paths.push(rel_path);
    }

    if report_indexing {
        reset_progress(progress);
    }

    for (rel_path, prev) in existing {
        if !prev.deleted && !seen_paths.contains(&rel_path) {
            let mut tomb = prev.clone();
            tomb.deleted = true;
            tomb.size = 0;
            tomb.chunks = Vec::new();
            tomb.file_hash = String::new();
            tomb.version = increment_vv(&prev.version, device_id);
            tomb.modified_by = device_id.to_string();
            tomb.updated_at = now_ms();
            db.upsert_file(&tomb)?;
            stats.deleted += 1;
        }
    }

    Ok(stats)
}

/// Builds a map of chunk_hash -> (rel_path, ChunkMeta) for local chunk reuse & block serving.
pub fn build_chunk_index(db: &StateDb, folder_id: &str) -> Result<HashMap<String, (String, ChunkMeta)>> {
    let mut map = HashMap::new();
    for file in db.list_files(folder_id)? {
        if file.deleted {
            continue;
        }
        for c in file.chunks {
            map.entry(c.hash.clone())
                .or_insert_with(|| (file.rel_path.clone(), c));
        }
    }
    Ok(map)
}

fn derive_canonical_from_conflict(conflict_rel: &str) -> Option<String> {
    let marker = ".sync-conflict-";
    let idx = conflict_rel.find(marker)?;
    let prefix = &conflict_rel[..idx];
    let rest = &conflict_rel[idx + marker.len()..];
    // rest looks like "<ts>-<shortid>.<ext>" or "<ts>-<shortid>"
    if let Some(dot) = rest.find('.') {
        Some(format!("{prefix}{}", &rest[dot..]))
    } else {
        Some(prefix.to_string())
    }
}

pub fn list_conflicts(db: &StateDb) -> Result<Vec<ConflictItem>> {
    let mut out = Vec::new();
    for folder in db.list_folders()? {
        let root = PathBuf::from(&folder.local_path);
        let files = db.list_files_meta(&folder.folder_id)?;
        let by_path: HashMap<&str, &FileRecord> = files
            .iter()
            .filter(|f| !f.deleted)
            .map(|f| (f.rel_path.as_str(), f))
            .collect();

        for f in &files {
            if f.deleted || !f.rel_path.contains(".sync-conflict-") {
                continue;
            }
            if !root.join(&f.rel_path).exists() {
                continue;
            }
            let canonical_rel = derive_canonical_from_conflict(&f.rel_path)
                .unwrap_or_else(|| f.rel_path.clone());
            let canonical = by_path.get(canonical_rel.as_str());
            out.push(ConflictItem {
                folder_id: folder.folder_id.clone(),
                conflict_rel_path: f.rel_path.clone(),
                canonical_rel_path: canonical_rel,
                conflict_size: f.size,
                canonical_size: canonical.map(|c| c.size),
                conflict_mtime_ms: f.mtime_ms,
                canonical_mtime_ms: canonical.map(|c| c.mtime_ms),
            });
        }
    }
    Ok(out)
}

fn validate_rel(rel: &str) -> Result<PathBuf> {
    if rel.is_empty() || rel.starts_with('/') || rel.contains('\\') {
        bail!("unsafe relative path: {rel}");
    }
    let p = Path::new(rel);
    for comp in p.components() {
        if !matches!(comp, Component::Normal(_)) {
            bail!("unsafe path component: {rel}");
        }
    }
    Ok(p.to_path_buf())
}

fn move_file_to_trash(root: &Path, rel: &str) -> Result<()> {
    let src = root.join(validate_rel(rel)?);
    if !src.exists() {
        return Ok(());
    }
    let dst = root
        .join(TRASH_DIR_NAME)
        .join(format!("{}", now_ms() / 1000))
        .join(rel);
    if let Some(p) = dst.parent() {
        fs::create_dir_all(p)?;
    }
    if fs::rename(&src, &dst).is_err() {
        fs::copy(&src, &dst)?;
        fs::remove_file(&src)?;
    }
    Ok(())
}

/// Resolve a conflict:
/// - "keep_canonical": moves conflict copy into `.lanvault-trash/`
/// - "keep_conflict": moves canonical into `.lanvault-trash/`, replaces canonical with conflict copy
pub fn resolve_conflict(
    db: &StateDb,
    device_id: &str,
    folder_id: &str,
    conflict_rel_path: &str,
    strategy: &str,
) -> Result<()> {
    let folder = db
        .get_folder(folder_id)?
        .ok_or_else(|| anyhow::anyhow!("folder not found: {folder_id}"))?;
    let root = PathBuf::from(&folder.local_path);
    let canonical_rel = derive_canonical_from_conflict(conflict_rel_path)
        .ok_or_else(|| anyhow::anyhow!("not a conflict filename: {conflict_rel_path}"))?;

    match strategy {
        "keep_canonical" => {
            move_file_to_trash(&root, conflict_rel_path)?;
        }
        "keep_conflict" => {
            let conflict_abs = root.join(validate_rel(conflict_rel_path)?);
            let canonical_abs = root.join(validate_rel(&canonical_rel)?);
            if !conflict_abs.exists() {
                bail!("conflict file no longer exists");
            }
            if canonical_abs.exists() {
                move_file_to_trash(&root, &canonical_rel)?;
            }
            fs::rename(&conflict_abs, &canonical_abs)?;
        }
        other => bail!("unknown conflict resolution strategy: {other}"),
    }

    let _ = scan_folder(db, &folder, device_id);
    let _ = db.log_event(
        "resolved",
        folder_id,
        device_id,
        &format!("Resolved conflict on {canonical_rel} ({strategy})"),
    );
    Ok(())
}

pub fn list_trash(db: &StateDb) -> Result<Vec<TrashItem>> {
    let mut out = Vec::new();
    for folder in db.list_folders()? {
        let trash_root = PathBuf::from(&folder.local_path).join(TRASH_DIR_NAME);
        if !trash_root.exists() {
            continue;
        }
        for entry in WalkDir::new(&trash_root).follow_links(false).into_iter().flatten() {
            if !entry.file_type().is_file() {
                continue;
            }
            let Some(rel) = normalize_rel_path(&trash_root, entry.path()) else {
                continue;
            };
            let Some((ts_str, orig_rel)) = rel.split_once('/') else {
                continue;
            };
            let ts = ts_str.parse::<i64>().unwrap_or(0);
            let size = entry.metadata().map(|m| m.len()).unwrap_or(0);
            out.push(TrashItem {
                folder_id: folder.folder_id.clone(),
                trash_id: rel.clone(),
                original_rel_path: orig_rel.to_string(),
                deleted_at_secs: ts,
                size,
            });
        }
    }
    out.sort_by(|a, b| b.deleted_at_secs.cmp(&a.deleted_at_secs));
    Ok(out)
}

pub fn restore_trash_item(
    db: &StateDb,
    device_id: &str,
    folder_id: &str,
    trash_id: &str,
) -> Result<String> {
    let folder = db
        .get_folder(folder_id)?
        .ok_or_else(|| anyhow::anyhow!("folder not found: {folder_id}"))?;
    let root = PathBuf::from(&folder.local_path);
    let trash_rel = validate_rel(trash_id)?;
    let src = root.join(TRASH_DIR_NAME).join(&trash_rel);
    if !src.exists() {
        bail!("trash item not found");
    }
    let (_, orig_rel) = trash_id
        .split_once('/')
        .ok_or_else(|| anyhow::anyhow!("invalid trash_id"))?;
    let dst = root.join(validate_rel(orig_rel)?);
    if let Some(p) = dst.parent() {
        fs::create_dir_all(p)?;
    }
    if fs::rename(&src, &dst).is_err() {
        fs::copy(&src, &dst)?;
        fs::remove_file(&src)?;
    }
    let _ = scan_folder(db, &folder, device_id);
    let _ = db.log_event(
        "restore",
        folder_id,
        device_id,
        &format!("Restored {orig_rel} from trash"),
    );
    Ok(orig_rel.to_string())
}

pub fn empty_trash(db: &StateDb, folder_id: &str) -> Result<usize> {
    let folder = db
        .get_folder(folder_id)?
        .ok_or_else(|| anyhow::anyhow!("folder not found: {folder_id}"))?;
    let trash_root = PathBuf::from(&folder.local_path).join(TRASH_DIR_NAME);
    if !trash_root.exists() {
        return Ok(0);
    }
    let count = WalkDir::new(&trash_root)
        .into_iter()
        .flatten()
        .filter(|e| e.file_type().is_file())
        .count();
    fs::remove_dir_all(&trash_root)?;
    Ok(count)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn list_drive_dir_computes_recursive_folder_sizes() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();

        fs::create_dir_all(root.join("Docs/Nested")).unwrap();
        fs::create_dir_all(root.join("Docs/.valise-trash")).unwrap();
        fs::create_dir_all(root.join("EmptyDir")).unwrap();

        fs::write(root.join("Docs/a.txt"), vec![b'a'; 120]).unwrap();
        fs::write(root.join("Docs/Nested/b.bin"), vec![b'b'; 380]).unwrap();
        // Internal files & trash inside folder must not inflate folder size
        fs::write(root.join("Docs/.DS_Store"), vec![0u8; 999]).unwrap();
        fs::write(root.join("Docs/.valise-trash/old.bin"), vec![0u8; 5000]).unwrap();
        fs::write(root.join("root.txt"), vec![b'r'; 42]).unwrap();

        let entries = list_drive_dir(root, "", None).unwrap();
        let docs = entries.iter().find(|e| e.name == "Docs").unwrap();
        let empty = entries.iter().find(|e| e.name == "EmptyDir").unwrap();
        let root_file = entries.iter().find(|e| e.name == "root.txt").unwrap();

        assert!(docs.is_dir);
        assert_eq!(docs.size, 500);
        assert_eq!(docs.item_count, 2);
        assert!(empty.is_dir);
        assert_eq!(empty.size, 0);
        assert_eq!(empty.item_count, 0);
        assert!(!root_file.is_dir);
        assert_eq!(root_file.size, 42);

        // Search mode also reports recursive folder size & direct item count
        let found = list_drive_dir(root, "", Some("docs")).unwrap();
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].size, 500);
        assert_eq!(found[0].item_count, 2);
    }
}
