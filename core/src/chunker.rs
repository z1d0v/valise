use anyhow::Result;
use ring::digest::{Context, SHA256};
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::Read;
use std::path::Path;

/// Content-Defined Chunking (FastCDC) parameters.
/// Kept deterministic across Rust (Linux) and Kotlin (Android).
pub const MIN_CHUNK: usize = 16 * 1024; // 16 KiB
pub const AVG_CHUNK: usize = 64 * 1024; // 64 KiB
pub const MAX_CHUNK: usize = 256 * 1024; // 256 KiB

// Normalized chunking masks for 64 KiB average size
const MASK_S: u64 = 0x0000_d903_0353_0000;
const MASK_L: u64 = 0x0000_d900_0353_0000;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ChunkMeta {
    pub offset: u64,
    pub len: u32,
    pub hash: String, // lowercase hex SHA-256
}

#[derive(Debug, Clone)]
pub struct ChunkedFile {
    pub total_size: u64,
    pub file_hash: String,
    pub chunks: Vec<ChunkMeta>,
}

/// Deterministic SplitMix64-generated 256-entry Gear hash table.
/// Identical algorithm in Android Kotlin so both platforms produce identical cutpoints.
fn build_gear_table() -> [u64; 256] {
    let mut table = [0u64; 256];
    let mut state: u64 = 0x4c41_4e56_4155_4c54; // "LANVAULT"
    for slot in &mut table {
        state = state.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut z = state;
        z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        *slot = z ^ (z >> 31);
    }
    table
}

fn find_cutpoint(data: &[u8], table: &[u64; 256]) -> usize {
    let len = data.len();
    if len <= MIN_CHUNK {
        return len;
    }
    let max_pos = len.min(MAX_CHUNK);
    let normal_pos = len.min(AVG_CHUNK);
    let mut fp: u64 = 0;
    let mut i = MIN_CHUNK;

    while i < normal_pos {
        fp = (fp << 1).wrapping_add(table[data[i] as usize]);
        if (fp & MASK_S) == 0 {
            return i + 1;
        }
        i += 1;
    }
    while i < max_pos {
        fp = (fp << 1).wrapping_add(table[data[i] as usize]);
        if (fp & MASK_L) == 0 {
            return i + 1;
        }
        i += 1;
    }
    max_pos
}

pub fn chunk_bytes(data: &[u8]) -> ChunkedFile {
    let table = build_gear_table();
    let mut full_hasher = Context::new(&SHA256);
    full_hasher.update(data);
    let file_hash = hex::encode(full_hasher.finish().as_ref());

    let mut chunks = Vec::new();
    let mut offset = 0usize;
    while offset < data.len() {
        let cut = find_cutpoint(&data[offset..], &table);
        let slice = &data[offset..offset + cut];
        let mut h = Context::new(&SHA256);
        h.update(slice);
        chunks.push(ChunkMeta {
            offset: offset as u64,
            len: cut as u32,
            hash: hex::encode(h.finish().as_ref()),
        });
        offset += cut;
    }

    ChunkedFile {
        total_size: data.len() as u64,
        file_hash,
        chunks,
    }
}

pub fn chunk_file(path: &Path) -> Result<ChunkedFile> {
    let table = build_gear_table();
    let mut file = File::open(path)?;
    let mut full_hasher = Context::new(&SHA256);
    let mut buf = Vec::with_capacity(MAX_CHUNK * 2);
    let mut read_tmp = [0u8; 64 * 1024];
    let mut chunks = Vec::new();
    let mut file_offset: u64 = 0;

    loop {
        while buf.len() < MAX_CHUNK {
            let n = file.read(&mut read_tmp)?;
            if n == 0 {
                break;
            }
            full_hasher.update(&read_tmp[..n]);
            buf.extend_from_slice(&read_tmp[..n]);
        }

        if buf.is_empty() {
            break;
        }

        let cut = find_cutpoint(&buf, &table);
        let mut h = Context::new(&SHA256);
        h.update(&buf[..cut]);
        chunks.push(ChunkMeta {
            offset: file_offset,
            len: cut as u32,
            hash: hex::encode(h.finish().as_ref()),
        });
        file_offset += cut as u64;
        buf.drain(..cut);
    }

    Ok(ChunkedFile {
        total_size: file_offset,
        file_hash: hex::encode(full_hasher.finish().as_ref()),
        chunks,
    })
}

pub fn read_chunk_slice(path: &Path, offset: u64, len: u32) -> Result<Vec<u8>> {
    use std::io::{Seek, SeekFrom};
    let mut file = File::open(path)?;
    file.seek(SeekFrom::Start(offset))?;
    let mut out = vec![0u8; len as usize];
    file.read_exact(&mut out)?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_fastcdc_insertion_resilience() {
        // Create 512 KiB pseudo-random buffer
        let mut data = vec![0u8; 512 * 1024];
        let mut x: u64 = 0x123456789abcdef0;
        for b in &mut data {
            x = x.wrapping_mul(6364136223846793005).wrapping_add(1);
            *b = (x >> 56) as u8;
        }
        let orig = chunk_bytes(&data);
        assert!(orig.chunks.len() >= 3);

        // Insert 500 bytes near the start
        let mut modified = vec![42u8; 500];
        modified.extend_from_slice(&data);
        let next = chunk_bytes(&modified);

        // Majority of trailing chunks should be identical (delta efficiency!)
        let orig_hashes: std::collections::HashSet<_> =
            orig.chunks.iter().map(|c| c.hash.as_str()).collect();
        let reused = next
            .chunks
            .iter()
            .filter(|c| orig_hashes.contains(c.hash.as_str()))
            .count();
        assert!(reused >= orig.chunks.len() / 2, "expected high chunk reuse, got {reused}/{}", orig.chunks.len());
    }
}
