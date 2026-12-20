use anyhow::Result;
use clap::{Parser, Subcommand};
use std::path::PathBuf;
use std::sync::{Arc, RwLock};

use valise::blind::VaultKey;
use valise::crypto::{format_device_id, DeviceIdentity};
use valise::daemon::{load_or_generate_api_token, run_daemon, DaemonHandle};
use valise::scanner::scan_folder;
use valise::state::StateDb;
use valise::sync::{sync_with_peer_with_options, SyncSessionOptions};
use valise::{DEFAULT_API_PORT, DEFAULT_SYNC_PORT};

#[derive(Parser)]
#[command(name = "valise", about = "Valise — Private, local-first LAN & Wi-Fi Direct file sync")]
struct Cli {
    /// Custom data directory (defaults to ~/.local/share/valise)
    #[arg(long, global = true)]
    data_dir: Option<PathBuf>,

    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Run the background sync daemon (TCP sync + mDNS + local control API)
    Daemon {
        #[arg(long)]
        name: Option<String>,
        #[arg(long, default_value_t = DEFAULT_SYNC_PORT)]
        port: u16,
        #[arg(long, default_value_t = DEFAULT_API_PORT)]
        api_port: u16,
        /// Start with pairing mode open immediately
        #[arg(long, default_value_t = false)]
        open_pairing: bool,
        /// Stay permanently discoverable on Wi-Fi (recommended for home Server)
        #[arg(long, default_value_t = false)]
        discoverable: bool,
        /// Zero-Knowledge Blind Anchor mode: store & relay encrypted blobs without ever holding vault.key or plaintext filenames
        #[arg(long, default_value_t = false)]
        blind_anchor: bool,
    },
    /// Show this device's cryptographic Device ID
    Id,
    /// Print the local 0600 bearer token for authenticating to the loopback control API
    Token,
    /// Inspect, export, or import the symmetric Zero-Knowledge Vault Key (never used on Blind Anchors)
    VaultKey {
        /// Print base64 vault key for secure offline backup
        #[arg(long, default_value_t = false)]
        export: bool,
        /// Import a base64 vault key (overwrites local vault.key)
        #[arg(long)]
        import: Option<String>,
    },
    /// Manage selected sync folders
    Folder {
        #[command(subcommand)]
        action: FolderCmd,
    },
    /// Manage trusted peers and pairing
    Peer {
        #[command(subcommand)]
        action: PeerCmd,
    },
    /// Perform an immediate one-shot sync with a peer (ip:port)
    Sync {
        addr: String,
        #[arg(long)]
        name: Option<String>,
        /// Trust this peer during pairing
        #[arg(long, default_value_t = false)]
        pair: bool,
    },
    /// Manage Wi-Fi Direct sessions for PC <-> Phone sync away from home
    WifiDirect {
        #[command(subcommand)]
        action: WifiDirectCmd,
    },
}

#[derive(Subcommand)]
enum FolderCmd {
    Add {
        folder_id: String,
        local_path: PathBuf,
        #[arg(long)]
        label: Option<String>,
        #[arg(long, default_value = "send_receive")]
        mode: String,
    },
    List,
    Enable {
        folder_id: String,
    },
    Disable {
        folder_id: String,
    },
    Remove {
        folder_id: String,
    },
}

#[derive(Subcommand)]
enum PeerCmd {
    List,
    Pending,
    Approve {
        device_id: String,
    },
    Remove {
        device_id: String,
    },
}

#[derive(Subcommand)]
enum WifiDirectCmd {
    Start,
    Stop,
    Status,
}

fn default_data_dir() -> PathBuf {
    if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
        if !xdg.is_empty() {
            return PathBuf::from(xdg).join("valise");
        }
    }
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".into());
    PathBuf::from(home).join(".local/share/valise")
}

fn default_device_name() -> String {
    std::fs::read_to_string("/etc/hostname")
        .map(|s| s.trim().to_string())
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "omarchy-node".into())
}

#[tokio::main]
async fn main() -> Result<()> {
    let cli = Cli::parse();
    let data_dir = cli.data_dir.unwrap_or_else(default_data_dir);
    std::fs::create_dir_all(&data_dir)?;

    match cli.command {
        Commands::Daemon {
            name,
            port,
            api_port,
            open_pairing,
            discoverable,
            blind_anchor,
        } => {
            let dev_name = name.unwrap_or_else(default_device_name);
            let daemon =
                DaemonHandle::new_with_mode(&data_dir, dev_name, port, api_port, blind_anchor)?;
            if open_pairing {
                daemon.set_pairing_open(true);
            }
            if discoverable {
                daemon.set_always_discoverable(true);
            }
            println!(
                "Valise '{}' | Device ID: {}{}",
                daemon.device_name,
                format_device_id(&daemon.identity.device_id),
                if blind_anchor {
                    " [ZERO-KNOWLEDGE BLIND ANCHOR]"
                } else {
                    ""
                }
            );
            println!("  Sync TCP : 0.0.0.0:{}", daemon.sync_port);
            println!("  Web/API  : http://127.0.0.1:{}", daemon.api_port);
            if let Some(fp) = daemon.vault_key_fingerprint() {
                println!("  VaultKey : {fp}");
            }
            run_daemon(daemon).await?;
        }
        Commands::Id => {
            let id = DeviceIdentity::load_or_generate(&data_dir.join("identity.key"))?;
            println!("Device ID (raw)      : {}", id.device_id);
            println!("Device ID (formatted): {}", format_device_id(&id.device_id));
            println!("Public Key (base64)  : {}", id.public_key_b64());
        }
        Commands::Token => {
            let token = load_or_generate_api_token(&data_dir.join("api.token"))?;
            println!("{token}");
        }
        Commands::VaultKey { export, import } => {
            let vk_path = data_dir.join("vault.key");
            if let Some(b64) = import {
                let vk = VaultKey::from_base64(&b64)?;
                vk.save_to(&vk_path)?;
                println!("Imported Vault Key | Fingerprint: {}", vk.fingerprint());
            } else {
                let vk = VaultKey::load_or_generate(&vk_path)?;
                if export {
                    println!("{}", vk.to_base64());
                } else {
                    println!("Vault Key Fingerprint : {}", vk.fingerprint());
                    println!("Stored (0600)         : {}", vk_path.display());
                }
            }
        }
        Commands::Folder { action } => {
            let id = DeviceIdentity::load_or_generate(&data_dir.join("identity.key"))?;
            let db = StateDb::open(&data_dir.join("state.db"))?;
            match action {
                FolderCmd::Add {
                    folder_id,
                    local_path,
                    label,
                    mode,
                } => {
                    std::fs::create_dir_all(&local_path)?;
                    let abs = std::fs::canonicalize(&local_path).unwrap_or(local_path);
                    let lbl = label.unwrap_or_else(|| folder_id.clone());
                    db.upsert_folder(&folder_id, &lbl, abs.to_string_lossy().as_ref(), true, &mode)?;
                    if let Some(f) = db.get_folder(&folder_id)? {
                        let stats = scan_folder(&db, &f, &id.device_id)?;
                        println!(
                            "Added selected folder '{}' -> {} ({} files indexed)",
                            folder_id,
                            abs.display(),
                            stats.scanned
                        );
                    }
                }
                FolderCmd::List => {
                    for f in db.list_folders()? {
                        println!(
                            "[{}] {} ({}) -> {} | {} files ({} bytes)",
                            if f.enabled { "ON " } else { "OFF" },
                            f.folder_id,
                            f.sync_mode,
                            f.local_path,
                            f.file_count,
                            f.total_bytes
                        );
                    }
                }
                FolderCmd::Enable { folder_id } => {
                    db.set_folder_enabled(&folder_id, true)?;
                    println!("Enabled folder '{folder_id}'");
                }
                FolderCmd::Disable { folder_id } => {
                    db.set_folder_enabled(&folder_id, false)?;
                    println!("Disabled folder '{folder_id}'");
                }
                FolderCmd::Remove { folder_id } => {
                    db.remove_folder(&folder_id)?;
                    println!("Removed folder '{folder_id}' from sync (local files preserved)");
                }
            }
        }
        Commands::Peer { action } => {
            let db = StateDb::open(&data_dir.join("state.db"))?;
            match action {
                PeerCmd::List => {
                    for p in db.list_trusted_peers()? {
                        println!(
                            "{} | {} | last_addr={}",
                            format_device_id(&p.device_id),
                            p.device_name,
                            p.last_addr.unwrap_or_else(|| "-".into())
                        );
                    }
                }
                PeerCmd::Pending => {
                    for p in db.list_pending_pairs()? {
                        println!(
                            "PENDING {} | {} | SAS {} | {}",
                            p.device_id, p.device_name, p.sas_code, p.remote_addr
                        );
                    }
                }
                PeerCmd::Approve { device_id } => {
                    if let Some(tp) = db.approve_pending_pair(&device_id)? {
                        println!("Approved peer '{}' ({})", tp.device_name, tp.device_id);
                    } else {
                        println!("No pending pair request for {device_id}");
                    }
                }
                PeerCmd::Remove { device_id } => {
                    db.remove_trusted_peer(&device_id)?;
                    println!("Removed peer {device_id}");
                }
            }
        }
        Commands::Sync { addr, name, pair } => {
            let id = DeviceIdentity::load_or_generate(&data_dir.join("identity.key"))?;
            let db = StateDb::open(&data_dir.join("state.db"))?;
            let vk_path = data_dir.join("vault.key");
            let vk = VaultKey::load_or_generate(&vk_path)?;
            for f in db.list_folders()?.into_iter().filter(|f| f.enabled) {
                let _ = scan_folder(&db, &f, &id.device_id);
            }
            let dev_name = name.unwrap_or_else(default_device_name);
            let opts = SyncSessionOptions {
                vault_key: Some(Arc::new(RwLock::new(Some(vk)))),
                vault_key_path: Some(vk_path),
                ..Default::default()
            };
            let res = sync_with_peer_with_options(&addr, &id, &dev_name, &db, pair, opts).await?;
            println!(
                "Session with {} ({}){} | SAS {} | trusted={}",
                res.peer_name,
                res.peer_id,
                if res.peer_is_blind_anchor { " [Blind Anchor]" } else { "" },
                res.sas_code,
                res.trusted
            );
            if res.trusted {
                println!(
                    "  pulled={}, pushed={}, deleted={}, conflicts={}, rx={}B, tx={}B",
                    res.files_pulled,
                    res.files_pushed,
                    res.files_deleted,
                    res.conflicts,
                    res.bytes_received,
                    res.bytes_sent
                );
            } else {
                println!("  Verify SAS {} on both devices and approve pairing.", res.sas_code);
            }
        }
        Commands::WifiDirect { action } => {
            let id = DeviceIdentity::load_or_generate(&data_dir.join("identity.key"))?;
            let mgr = valise::wifi_direct::WifiDirectManager::new(DEFAULT_SYNC_PORT);
            match action {
                WifiDirectCmd::Start => {
                    let st = mgr.start(&id.device_id)?;
                    println!("{}", serde_json::to_string_pretty(&st)?);
                }
                WifiDirectCmd::Stop => {
                    let st = mgr.stop()?;
                    println!("{}", serde_json::to_string_pretty(&st)?);
                }
                WifiDirectCmd::Status => {
                    let st = mgr.status();
                    println!("{}", serde_json::to_string_pretty(&st)?);
                }
            }
        }
    }

    Ok(())
}
