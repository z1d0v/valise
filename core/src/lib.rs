pub mod api;
pub mod blind_sync;
pub mod chunker;
pub mod daemon;
pub mod protocol;
pub mod scanner;
pub mod state;
pub mod sync;
pub mod watcher;

// Re-export the standardized, app-agnostic zero-cloud sovereign P2P mesh layer
pub use sovereign_sync::blind;
pub use sovereign_sync::crypto;
pub use sovereign_sync::mdns;
pub use sovereign_sync::peer_lock;
pub use sovereign_sync::vls4;
pub use sovereign_sync::vv;
pub use sovereign_sync::wifi_direct;
pub use sovereign_sync::MeshProfile;

pub const PROTOCOL_VERSION: u32 = 3;
pub const DEFAULT_VAULT_ID: &str = "vault";
pub const DEFAULT_SYNC_PORT: u16 = 47747;
pub const DEFAULT_API_PORT: u16 = 47748;
pub const MDNS_SERVICE_TYPE: &str = "_valise._tcp.local.";
pub const TRASH_DIR_NAME: &str = ".valise-trash";
pub const STAGE_DIR_NAME: &str = ".valise-stage";
pub const BLIND_DIR_NAME: &str = ".valise-blind";
pub const BLOBS_DIR_NAME: &str = "blobs";
pub const TMP_PREFIX: &str = ".valise-tmp.";
pub const BLOCK_BATCH_SIZE: usize = 32;
pub const INDEX_BATCH_SIZE: usize = 500;
pub const CHUNK_LIST_BATCH_SIZE: usize = 2000;
pub const PAIRING_WINDOW_SECS: u64 = 120;
pub const DISCOVERABLE_WINDOW_SECS: u64 = 180;
pub const DIR_MARKER_HASH: &str = "__dir__";
pub const DIR_MODE: u32 = 0o040755;
