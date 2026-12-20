use anyhow::{Context, Result};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashSet};
use std::path::Path;
use std::sync::{Arc, Mutex};

use crate::chunker::ChunkMeta;
use crate::protocol::{BlindChunkHashWire, BlindEntryWire, FileEntryWire, VersionVector};
pub use sovereign_sync::now_ms;
pub use sovereign_sync::vv::{compare_vv, increment_vv, merge_vv, VvOrdering};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FolderRecord {
    pub folder_id: String,
    pub label: String,
    pub local_path: String,
    pub enabled: bool,
    pub sync_mode: String, // send_receive | send_only | receive_only
    pub file_count: usize,
    pub total_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrustedPeer {
    pub device_id: String,
    pub device_name: String,
    pub identity_pub_b64: String,
    pub paired_at: i64,
    pub last_seen: i64,
    pub last_addr: Option<String>,
    pub allowed_folders: Vec<String>, // empty = all enabled folders
    #[serde(default)]
    pub is_blind_anchor: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BlindEntryRecord {
    pub folder_id: String,
    pub blind_id: String,
    pub enc_meta_b64: String,
    pub enc_chunks_b64: String,
    pub enc_chunk_hashes: Vec<BlindChunkHashWire>,
    pub deleted: bool,
    pub version: VersionVector,
    pub modified_by: String,
    pub updated_at: i64,
}

impl BlindEntryRecord {
    pub fn to_wire(&self) -> BlindEntryWire {
        BlindEntryWire {
            blind_id: self.blind_id.clone(),
            enc_meta_b64: self.enc_meta_b64.clone(),
            deleted: self.deleted,
            version: self.version.clone(),
            modified_by: self.modified_by.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PendingPair {
    pub device_id: String,
    pub device_name: String,
    pub identity_pub_b64: String,
    pub sas_code: String,
    pub remote_addr: String,
    pub seen_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileRecord {
    pub folder_id: String,
    pub rel_path: String,
    pub size: u64,
    pub mtime_ms: i64,
    pub mode: u32,
    pub deleted: bool,
    pub file_hash: String,
    pub chunks: Vec<ChunkMeta>,
    pub version: VersionVector,
    pub modified_by: String,
    pub updated_at: i64,
}

impl FileRecord {
    pub fn to_wire(&self) -> FileEntryWire {
        FileEntryWire {
            rel_path: self.rel_path.clone(),
            size: self.size,
            mtime_ms: self.mtime_ms,
            mode: self.mode,
            deleted: self.deleted,
            file_hash: self.file_hash.clone(),
            chunks: self.chunks.clone(),
            version: self.version.clone(),
            modified_by: self.modified_by.clone(),
        }
    }

    pub fn to_wire_meta(&self) -> FileEntryWire {
        FileEntryWire {
            rel_path: self.rel_path.clone(),
            size: self.size,
            mtime_ms: self.mtime_ms,
            mode: self.mode,
            deleted: self.deleted,
            file_hash: self.file_hash.clone(),
            chunks: Vec::new(),
            version: self.version.clone(),
            modified_by: self.modified_by.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncEvent {
    pub id: i64,
    pub ts: i64,
    pub kind: String,
    pub folder_id: String,
    pub peer_id: String,
    pub message: String,
}

#[derive(Clone)]
pub struct StateDb {
    conn: Arc<Mutex<Connection>>,
}

impl StateDb {
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let conn = Connection::open(path)
            .with_context(|| format!("failed to open sqlite db at {}", path.display()))?;
        conn.execute_batch(
            "
            PRAGMA journal_mode = WAL;
            PRAGMA foreign_keys = ON;
            PRAGMA synchronous = NORMAL;

            CREATE TABLE IF NOT EXISTS folders (
                folder_id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                local_path TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                sync_mode TEXT NOT NULL DEFAULT 'send_receive'
            );

            CREATE TABLE IF NOT EXISTS trusted_peers (
                device_id TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                identity_pub_b64 TEXT NOT NULL,
                paired_at INTEGER NOT NULL,
                last_seen INTEGER NOT NULL,
                last_addr TEXT,
                allowed_folders_json TEXT NOT NULL DEFAULT '[]'
            );

            CREATE TABLE IF NOT EXISTS pending_pairs (
                device_id TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                identity_pub_b64 TEXT NOT NULL,
                sas_code TEXT NOT NULL,
                remote_addr TEXT NOT NULL,
                seen_at INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS files (
                folder_id TEXT NOT NULL,
                rel_path TEXT NOT NULL,
                size INTEGER NOT NULL,
                mtime_ms INTEGER NOT NULL,
                mode INTEGER NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0,
                file_hash TEXT NOT NULL,
                chunks_json TEXT NOT NULL,
                version_json TEXT NOT NULL,
                modified_by TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (folder_id, rel_path)
            );

            CREATE INDEX IF NOT EXISTS idx_files_folder ON files(folder_id);
            CREATE INDEX IF NOT EXISTS idx_files_hash ON files(file_hash);

            CREATE TABLE IF NOT EXISTS sync_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                kind TEXT NOT NULL,
                folder_id TEXT NOT NULL,
                peer_id TEXT NOT NULL,
                message TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS blind_entries (
                folder_id TEXT NOT NULL,
                blind_id TEXT NOT NULL,
                enc_meta_b64 TEXT NOT NULL,
                enc_chunks_b64 TEXT NOT NULL DEFAULT '',
                enc_chunk_hashes_json TEXT NOT NULL DEFAULT '[]',
                deleted INTEGER NOT NULL DEFAULT 0,
                version_json TEXT NOT NULL,
                modified_by TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (folder_id, blind_id)
            );
            CREATE INDEX IF NOT EXISTS idx_blind_folder ON blind_entries(folder_id);

            CREATE TABLE IF NOT EXISTS pinned_paths (
                rel_path TEXT PRIMARY KEY
            );
            ",
        )?;
        // Non-destructive migration for existing v0.9.x databases
        let _ = conn.execute(
            "ALTER TABLE trusted_peers ADD COLUMN is_blind_anchor INTEGER NOT NULL DEFAULT 0",
            [],
        );
        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    pub fn upsert_folder(
        &self,
        folder_id: &str,
        label: &str,
        local_path: &str,
        enabled: bool,
        sync_mode: &str,
    ) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO folders (folder_id, label, local_path, enabled, sync_mode)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(folder_id) DO UPDATE SET
               label = excluded.label,
               local_path = excluded.local_path,
               enabled = excluded.enabled,
               sync_mode = excluded.sync_mode",
            params![folder_id, label, local_path, enabled as i32, sync_mode],
        )?;
        Ok(())
    }

    pub fn set_folder_enabled(&self, folder_id: &str, enabled: bool) -> Result<bool> {
        let conn = self.conn.lock().unwrap();
        let rows = conn.execute(
            "UPDATE folders SET enabled = ?1 WHERE folder_id = ?2",
            params![enabled as i32, folder_id],
        )?;
        Ok(rows > 0)
    }

    pub fn remove_folder(&self, folder_id: &str) -> Result<bool> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM files WHERE folder_id = ?1", params![folder_id])?;
        let rows = conn.execute(
            "DELETE FROM folders WHERE folder_id = ?1",
            params![folder_id],
        )?;
        Ok(rows > 0)
    }

    pub fn list_folders(&self) -> Result<Vec<FolderRecord>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT f.folder_id, f.label, f.local_path, f.enabled, f.sync_mode,
                    COUNT(CASE WHEN fi.deleted = 0 AND fi.file_hash != '__dir__' THEN 1 END) AS fcount,
                    COALESCE(SUM(CASE WHEN fi.deleted = 0 AND fi.file_hash != '__dir__' THEN fi.size ELSE 0 END), 0) AS tbytes
             FROM folders f
             LEFT JOIN files fi ON f.folder_id = fi.folder_id
             GROUP BY f.folder_id
             ORDER BY f.folder_id",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(FolderRecord {
                folder_id: row.get(0)?,
                label: row.get(1)?,
                local_path: row.get(2)?,
                enabled: row.get::<_, i32>(3)? != 0,
                sync_mode: row.get(4)?,
                file_count: row.get::<_, i64>(5)? as usize,
                total_bytes: row.get::<_, i64>(6)? as u64,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn get_folder(&self, folder_id: &str) -> Result<Option<FolderRecord>> {
        let all = self.list_folders()?;
        Ok(all.into_iter().find(|f| f.folder_id == folder_id))
    }

    pub fn upsert_trusted_peer(&self, peer: &TrustedPeer) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        let folders_json = serde_json::to_string(&peer.allowed_folders)?;
        conn.execute(
            "INSERT INTO trusted_peers (device_id, device_name, identity_pub_b64, paired_at, last_seen, last_addr, allowed_folders_json, is_blind_anchor)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(device_id) DO UPDATE SET
               device_name = excluded.device_name,
               identity_pub_b64 = excluded.identity_pub_b64,
               last_seen = excluded.last_seen,
               last_addr = COALESCE(excluded.last_addr, trusted_peers.last_addr),
               allowed_folders_json = excluded.allowed_folders_json,
               is_blind_anchor = excluded.is_blind_anchor",
            params![
                peer.device_id,
                peer.device_name,
                peer.identity_pub_b64,
                peer.paired_at,
                peer.last_seen,
                peer.last_addr,
                folders_json,
                peer.is_blind_anchor as i32
            ],
        )?;
        conn.execute(
            "DELETE FROM pending_pairs WHERE device_id = ?1",
            params![peer.device_id],
        )?;
        Ok(())
    }

    pub fn set_peer_blind_anchor(&self, device_id: &str, is_blind: bool) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "UPDATE trusted_peers SET is_blind_anchor = ?1 WHERE device_id = ?2",
            params![is_blind as i32, device_id],
        )?;
        Ok(())
    }

    pub fn get_trusted_peer(&self, device_id: &str) -> Result<Option<TrustedPeer>> {
        let conn = self.conn.lock().unwrap();
        conn.query_row(
            "SELECT device_id, device_name, identity_pub_b64, paired_at, last_seen, last_addr, allowed_folders_json, is_blind_anchor
             FROM trusted_peers WHERE device_id = ?1",
            params![device_id],
            |row| {
                let af_json: String = row.get(6)?;
                let allowed_folders = serde_json::from_str(&af_json).unwrap_or_default();
                Ok(TrustedPeer {
                    device_id: row.get(0)?,
                    device_name: row.get(1)?,
                    identity_pub_b64: row.get(2)?,
                    paired_at: row.get(3)?,
                    last_seen: row.get(4)?,
                    last_addr: row.get(5)?,
                    allowed_folders,
                    is_blind_anchor: row.get::<_, i32>(7).unwrap_or(0) != 0,
                })
            },
        )
        .optional()
        .map_err(Into::into)
    }

    pub fn list_trusted_peers(&self) -> Result<Vec<TrustedPeer>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT device_id, device_name, identity_pub_b64, paired_at, last_seen, last_addr, allowed_folders_json, is_blind_anchor
             FROM trusted_peers ORDER BY device_name",
        )?;
        let rows = stmt.query_map([], |row| {
            let af_json: String = row.get(6)?;
            let allowed_folders = serde_json::from_str(&af_json).unwrap_or_default();
            Ok(TrustedPeer {
                device_id: row.get(0)?,
                device_name: row.get(1)?,
                identity_pub_b64: row.get(2)?,
                paired_at: row.get(3)?,
                last_seen: row.get(4)?,
                last_addr: row.get(5)?,
                allowed_folders,
                is_blind_anchor: row.get::<_, i32>(7).unwrap_or(0) != 0,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn remove_trusted_peer(&self, device_id: &str) -> Result<bool> {
        let conn = self.conn.lock().unwrap();
        let rows = conn.execute(
            "DELETE FROM trusted_peers WHERE device_id = ?1",
            params![device_id],
        )?;
        Ok(rows > 0)
    }

    pub fn update_peer_allowed_folders(
        &self,
        device_id: &str,
        allowed_folders: &[String],
    ) -> Result<bool> {
        let conn = self.conn.lock().unwrap();
        let json = serde_json::to_string(allowed_folders)?;
        let rows = conn.execute(
            "UPDATE trusted_peers SET allowed_folders_json = ?1 WHERE device_id = ?2",
            params![json, device_id],
        )?;
        Ok(rows > 0)
    }

    pub fn record_pending_pair(&self, p: &PendingPair) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO pending_pairs (device_id, device_name, identity_pub_b64, sas_code, remote_addr, seen_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(device_id) DO UPDATE SET
               device_name = excluded.device_name,
               identity_pub_b64 = excluded.identity_pub_b64,
               sas_code = excluded.sas_code,
               remote_addr = excluded.remote_addr,
               seen_at = excluded.seen_at",
            params![
                p.device_id,
                p.device_name,
                p.identity_pub_b64,
                p.sas_code,
                p.remote_addr,
                p.seen_at
            ],
        )?;
        Ok(())
    }

    pub fn list_pending_pairs(&self) -> Result<Vec<PendingPair>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT device_id, device_name, identity_pub_b64, sas_code, remote_addr, seen_at
             FROM pending_pairs ORDER BY seen_at DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(PendingPair {
                device_id: row.get(0)?,
                device_name: row.get(1)?,
                identity_pub_b64: row.get(2)?,
                sas_code: row.get(3)?,
                remote_addr: row.get(4)?,
                seen_at: row.get(5)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn approve_pending_pair(&self, device_id: &str) -> Result<Option<TrustedPeer>> {
        let pending = self
            .list_pending_pairs()?
            .into_iter()
            .find(|p| p.device_id == device_id);
        let Some(p) = pending else {
            return Ok(None);
        };
        let now = now_ms();
        let tp = TrustedPeer {
            device_id: p.device_id,
            device_name: p.device_name,
            identity_pub_b64: p.identity_pub_b64,
            paired_at: now,
            last_seen: now,
            last_addr: Some(p.remote_addr),
            allowed_folders: Vec::new(),
            is_blind_anchor: false,
        };
        self.upsert_trusted_peer(&tp)?;
        Ok(Some(tp))
    }

    pub fn reject_pending_pair(&self, device_id: &str) -> Result<bool> {
        let conn = self.conn.lock().unwrap();
        let rows = conn.execute(
            "DELETE FROM pending_pairs WHERE device_id = ?1",
            params![device_id],
        )?;
        Ok(rows > 0)
    }

    pub fn upsert_file(&self, f: &FileRecord) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        let chunks_json = serde_json::to_string(&f.chunks)?;
        let version_json = serde_json::to_string(&f.version)?;
        conn.execute(
            "INSERT INTO files (folder_id, rel_path, size, mtime_ms, mode, deleted, file_hash, chunks_json, version_json, modified_by, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
             ON CONFLICT(folder_id, rel_path) DO UPDATE SET
               size = excluded.size,
               mtime_ms = excluded.mtime_ms,
               mode = excluded.mode,
               deleted = excluded.deleted,
               file_hash = excluded.file_hash,
               chunks_json = excluded.chunks_json,
               version_json = excluded.version_json,
               modified_by = excluded.modified_by,
               updated_at = excluded.updated_at",
            params![
                f.folder_id,
                f.rel_path,
                f.size as i64,
                f.mtime_ms,
                f.mode as i64,
                f.deleted as i32,
                f.file_hash,
                chunks_json,
                version_json,
                f.modified_by,
                f.updated_at,
            ],
        )?;
        Ok(())
    }

    pub fn list_files(&self, folder_id: &str) -> Result<Vec<FileRecord>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT folder_id, rel_path, size, mtime_ms, mode, deleted, file_hash, chunks_json, version_json, modified_by, updated_at
             FROM files WHERE folder_id = ?1 ORDER BY rel_path",
        )?;
        let rows = stmt.query_map(params![folder_id], |row| {
            let chunks_json: String = row.get(7)?;
            let version_json: String = row.get(8)?;
            Ok(FileRecord {
                folder_id: row.get(0)?,
                rel_path: row.get(1)?,
                size: row.get::<_, i64>(2)? as u64,
                mtime_ms: row.get(3)?,
                mode: row.get::<_, i64>(4)? as u32,
                deleted: row.get::<_, i32>(5)? != 0,
                file_hash: row.get(6)?,
                chunks: serde_json::from_str(&chunks_json).unwrap_or_default(),
                version: serde_json::from_str(&version_json).unwrap_or_else(|_| BTreeMap::new()),
                modified_by: row.get(9)?,
                updated_at: row.get(10)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    /// Lightweight metadata listing that skips selecting/deserializing `chunks_json`.
    /// Essential for huge vaults so scans, `/api/status`, and catalog sync stay < 2 ms and low RAM.
    pub fn list_files_meta(&self, folder_id: &str) -> Result<Vec<FileRecord>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT folder_id, rel_path, size, mtime_ms, mode, deleted, file_hash, version_json, modified_by, updated_at
             FROM files WHERE folder_id = ?1 ORDER BY rel_path",
        )?;
        let rows = stmt.query_map(params![folder_id], |row| {
            let version_json: String = row.get(7)?;
            Ok(FileRecord {
                folder_id: row.get(0)?,
                rel_path: row.get(1)?,
                size: row.get::<_, i64>(2)? as u64,
                mtime_ms: row.get(3)?,
                mode: row.get::<_, i64>(4)? as u32,
                deleted: row.get::<_, i32>(5)? != 0,
                file_hash: row.get(6)?,
                chunks: Vec::new(),
                version: serde_json::from_str(&version_json).unwrap_or_else(|_| BTreeMap::new()),
                modified_by: row.get(8)?,
                updated_at: row.get(9)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    /// Fetch only the chunk list for a single file via indexed primary-key lookup.
    pub fn get_file_chunks(&self, folder_id: &str, rel_path: &str) -> Result<Vec<ChunkMeta>> {
        let conn = self.conn.lock().unwrap();
        let chunks_json: Option<String> = conn
            .query_row(
                "SELECT chunks_json FROM files WHERE folder_id = ?1 AND rel_path = ?2 AND deleted = 0",
                params![folder_id, rel_path],
                |row| row.get(0),
            )
            .optional()?;
        Ok(chunks_json
            .and_then(|j| serde_json::from_str(&j).ok())
            .unwrap_or_default())
    }

    /// Update only version vector metadata for an existing file without touching `chunks_json`.
    pub fn update_file_version(
        &self,
        folder_id: &str,
        rel_path: &str,
        version: &VersionVector,
        modified_by: &str,
    ) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        let version_json = serde_json::to_string(version)?;
        conn.execute(
            "UPDATE files SET version_json = ?1, modified_by = ?2, updated_at = ?3
             WHERE folder_id = ?4 AND rel_path = ?5",
            params![version_json, modified_by, now_ms(), folder_id, rel_path],
        )?;
        Ok(())
    }

    pub fn get_file(&self, folder_id: &str, rel_path: &str) -> Result<Option<FileRecord>> {
        let conn = self.conn.lock().unwrap();
        conn.query_row(
            "SELECT folder_id, rel_path, size, mtime_ms, mode, deleted, file_hash, chunks_json, version_json, modified_by, updated_at
             FROM files WHERE folder_id = ?1 AND rel_path = ?2",
            params![folder_id, rel_path],
            |row| {
                let chunks_json: String = row.get(7)?;
                let version_json: String = row.get(8)?;
                Ok(FileRecord {
                    folder_id: row.get(0)?,
                    rel_path: row.get(1)?,
                    size: row.get::<_, i64>(2)? as u64,
                    mtime_ms: row.get(3)?,
                    mode: row.get::<_, i64>(4)? as u32,
                    deleted: row.get::<_, i32>(5)? != 0,
                    file_hash: row.get(6)?,
                    chunks: serde_json::from_str(&chunks_json).unwrap_or_default(),
                    version: serde_json::from_str(&version_json).unwrap_or_default(),
                    modified_by: row.get(9)?,
                    updated_at: row.get(10)?,
                })
            },
        )
        .optional()
        .map_err(Into::into)
    }

    pub fn log_event(&self, kind: &str, folder_id: &str, peer_id: &str, message: &str) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO sync_events (ts, kind, folder_id, peer_id, message) VALUES (?1, ?2, ?3, ?4, ?5)",
            params![now_ms(), kind, folder_id, peer_id, message],
        )?;
        // Keep last 500 events
        conn.execute(
            "DELETE FROM sync_events WHERE id NOT IN (SELECT id FROM sync_events ORDER BY id DESC LIMIT 500)",
            [],
        )?;
        Ok(())
    }

    pub fn list_events(&self, limit: usize) -> Result<Vec<SyncEvent>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT id, ts, kind, folder_id, peer_id, message FROM sync_events ORDER BY id DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit as i64], |row| {
            Ok(SyncEvent {
                id: row.get(0)?,
                ts: row.get(1)?,
                kind: row.get(2)?,
                folder_id: row.get(3)?,
                peer_id: row.get(4)?,
                message: row.get(5)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    // === Zero-Knowledge Blind Anchor Store ===

    pub fn upsert_blind_entry(&self, rec: &BlindEntryRecord) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        let hashes_json = serde_json::to_string(&rec.enc_chunk_hashes)?;
        let version_json = serde_json::to_string(&rec.version)?;
        conn.execute(
            "INSERT INTO blind_entries (folder_id, blind_id, enc_meta_b64, enc_chunks_b64, enc_chunk_hashes_json, deleted, version_json, modified_by, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(folder_id, blind_id) DO UPDATE SET
               enc_meta_b64 = excluded.enc_meta_b64,
               enc_chunks_b64 = excluded.enc_chunks_b64,
               enc_chunk_hashes_json = excluded.enc_chunk_hashes_json,
               deleted = excluded.deleted,
               version_json = excluded.version_json,
               modified_by = excluded.modified_by,
               updated_at = excluded.updated_at",
            params![
                rec.folder_id,
                rec.blind_id,
                rec.enc_meta_b64,
                rec.enc_chunks_b64,
                hashes_json,
                rec.deleted as i32,
                version_json,
                rec.modified_by,
                rec.updated_at,
            ],
        )?;
        Ok(())
    }

    pub fn list_blind_entries_meta(&self, folder_id: &str) -> Result<Vec<BlindEntryRecord>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT folder_id, blind_id, enc_meta_b64, deleted, version_json, modified_by, updated_at
             FROM blind_entries WHERE folder_id = ?1 ORDER BY blind_id",
        )?;
        let rows = stmt.query_map(params![folder_id], |row| {
            let version_json: String = row.get(4)?;
            Ok(BlindEntryRecord {
                folder_id: row.get(0)?,
                blind_id: row.get(1)?,
                enc_meta_b64: row.get(2)?,
                enc_chunks_b64: String::new(),
                enc_chunk_hashes: Vec::new(),
                deleted: row.get::<_, i32>(3)? != 0,
                version: serde_json::from_str(&version_json).unwrap_or_default(),
                modified_by: row.get(5)?,
                updated_at: row.get(6)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn get_blind_entry(
        &self,
        folder_id: &str,
        blind_id: &str,
    ) -> Result<Option<BlindEntryRecord>> {
        let conn = self.conn.lock().unwrap();
        conn.query_row(
            "SELECT folder_id, blind_id, enc_meta_b64, enc_chunks_b64, enc_chunk_hashes_json, deleted, version_json, modified_by, updated_at
             FROM blind_entries WHERE folder_id = ?1 AND blind_id = ?2",
            params![folder_id, blind_id],
            |row| {
                let hashes_json: String = row.get(4)?;
                let version_json: String = row.get(6)?;
                Ok(BlindEntryRecord {
                    folder_id: row.get(0)?,
                    blind_id: row.get(1)?,
                    enc_meta_b64: row.get(2)?,
                    enc_chunks_b64: row.get(3)?,
                    enc_chunk_hashes: serde_json::from_str(&hashes_json).unwrap_or_default(),
                    deleted: row.get::<_, i32>(5)? != 0,
                    version: serde_json::from_str(&version_json).unwrap_or_default(),
                    modified_by: row.get(7)?,
                    updated_at: row.get(8)?,
                })
            },
        )
        .optional()
        .map_err(Into::into)
    }

    pub fn update_blind_entry_version(
        &self,
        folder_id: &str,
        blind_id: &str,
        version: &VersionVector,
        modified_by: &str,
    ) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        let version_json = serde_json::to_string(version)?;
        conn.execute(
            "UPDATE blind_entries SET version_json = ?1, modified_by = ?2, updated_at = ?3
             WHERE folder_id = ?4 AND blind_id = ?5",
            params![version_json, modified_by, now_ms(), folder_id, blind_id],
        )?;
        Ok(())
    }

    pub fn all_live_blind_chunk_hashes(&self, folder_id: &str) -> Result<HashSet<String>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare(
            "SELECT enc_chunk_hashes_json FROM blind_entries WHERE folder_id = ?1 AND deleted = 0",
        )?;
        let rows = stmt.query_map(params![folder_id], |row| row.get::<_, String>(0))?;
        let mut set = HashSet::new();
        for r in rows {
            let j = r?;
            if let Ok(list) = serde_json::from_str::<Vec<BlindChunkHashWire>>(&j) {
                for c in list {
                    set.insert(c.hash);
                }
            }
        }
        Ok(set)
    }

    // === Mobile Selective Pinned Paths ===

    pub fn set_pinned_path(&self, rel_path: &str, pinned: bool) -> Result<()> {
        let clean = rel_path.trim_matches('/');
        if clean.is_empty() {
            return Ok(());
        }
        let conn = self.conn.lock().unwrap();
        if pinned {
            conn.execute(
                "INSERT OR IGNORE INTO pinned_paths (rel_path) VALUES (?1)",
                params![clean],
            )?;
        } else {
            conn.execute(
                "DELETE FROM pinned_paths WHERE rel_path = ?1",
                params![clean],
            )?;
        }
        Ok(())
    }

    pub fn list_pinned_paths(&self) -> Result<HashSet<String>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn.prepare("SELECT rel_path FROM pinned_paths")?;
        let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
        let mut set = HashSet::new();
        for r in rows {
            set.insert(r?);
        }
        Ok(set)
    }

    pub fn clear_all_pins(&self) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM pinned_paths", [])?;
        Ok(())
    }

    pub fn is_path_pinned(&self, rel_path: &str) -> bool {
        let clean = rel_path.trim_matches('/');
        if clean.is_empty() {
            return false;
        }
        let Ok(pins) = self.list_pinned_paths() else {
            return false;
        };
        if pins.contains(clean) {
            return true;
        }
        pins.iter().any(|p| clean.starts_with(&format!("{p}/")))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_version_vector_ordering() {
        let mut a = VersionVector::new();
        a.insert("pc".into(), 2);
        a.insert("phone".into(), 1);

        let mut b = VersionVector::new();
        b.insert("pc".into(), 2);
        b.insert("phone".into(), 2);

        assert_eq!(compare_vv(&a, &b), VvOrdering::RemoteDominates);
        assert_eq!(compare_vv(&b, &a), VvOrdering::LocalDominates);

        let mut c = VersionVector::new();
        c.insert("pc".into(), 3);
        c.insert("phone".into(), 1);
        assert_eq!(compare_vv(&b, &c), VvOrdering::Concurrent);

        let m = merge_vv(&b, &c);
        assert_eq!(m.get("pc"), Some(&3));
        assert_eq!(m.get("phone"), Some(&2));
    }
}
