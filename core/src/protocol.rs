use anyhow::{bail, Result};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

use crate::chunker::ChunkMeta;

pub type VersionVector = BTreeMap<String, u64>;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FolderOffer {
    pub folder_id: String,
    pub label: String,
    pub sync_mode: String, // "send_receive" | "send_only" | "receive_only"
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FileEntryWire {
    pub rel_path: String,
    pub size: u64,
    pub mtime_ms: i64,
    pub mode: u32,
    pub deleted: bool,
    pub file_hash: String,
    #[serde(default)]
    pub chunks: Vec<ChunkMeta>,
    pub version: VersionVector,
    pub modified_by: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ControlMsg {
    /// Trust gate after mutual auth handshake.
    TrustStatus {
        trusted: bool,
        pairing_pending: bool,
        message: String,
    },
    /// Advertise which selected folders this peer has enabled.
    FolderList {
        folders: Vec<FolderOffer>,
    },
    /// Send a bounded batch of lightweight file metadata (chunks omitted) for a shared folder.
    FolderIndex {
        folder_id: String,
        entries: Vec<FileEntryWire>,
        #[serde(default)]
        has_more: bool,
    },
    /// Request chunk lists ONLY for the specific files the puller actually needs to download.
    RequestFileChunks {
        folder_id: String,
        rel_paths: Vec<String>,
    },
    /// Streamed bounded batch of ChunkMeta entries for a single requested file.
    FileChunks {
        folder_id: String,
        rel_path: String,
        chunks: Vec<ChunkMeta>,
    },
    /// Signals all requested file chunk lists for this folder have been transmitted.
    FileChunksComplete {
        folder_id: String,
    },
    /// Request a bounded batch of missing block hashes (streaming, zero-OOM).
    /// An empty `hashes` list signals the puller is finished requesting blocks for this folder.
    RequestBlocks {
        folder_id: String,
        hashes: Vec<String>,
    },
    /// Signals all requested blocks in the current batch have been transmitted.
    BlocksComplete {
        folder_id: String,
        sent_count: usize,
        missing_hashes: Vec<String>,
    },
    /// Signals this peer is finished pulling updates for all shared folders.
    SyncDone {
        files_pulled: usize,
        files_deleted: usize,
        conflicts: usize,
        bytes_received: u64,
    },
    Error {
        message: String,
    },
}

/// Binary block frame payload: u16_be(hash_len) || hash_utf8 || raw_bytes
pub fn encode_block_frame(hash: &str, data: &[u8]) -> Vec<u8> {
    let hb = hash.as_bytes();
    let mut out = Vec::with_capacity(2 + hb.len() + data.len());
    out.extend_from_slice(&(hb.len() as u16).to_be_bytes());
    out.extend_from_slice(hb);
    out.extend_from_slice(data);
    out
}

pub fn decode_block_frame(frame: &[u8]) -> Result<(String, Vec<u8>)> {
    if frame.len() < 2 {
        bail!("truncated block frame");
    }
    let hlen = u16::from_be_bytes([frame[0], frame[1]]) as usize;
    if frame.len() < 2 + hlen {
        bail!("truncated block frame hash");
    }
    let hash = std::str::from_utf8(&frame[2..2 + hlen])?.to_string();
    let data = frame[2 + hlen..].to_vec();
    Ok((hash, data))
}
