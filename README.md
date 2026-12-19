<p align="center">
  <img src="assets/valise-logo.svg" alt="Valise Logo" width="108" height="108" />
</p>

<h1 align="center">V A L I S E</h1>

<p align="center">
  <strong>Your private pocket vault.</strong><br/>
  Local-first, zero-cloud encrypted file sync for <strong>Linux (Omarchy PC &amp; Server)</strong> and <strong>Android</strong>.
</p>

---

## Why Valise?

Valise replaces cloud drives (Proton Drive, Dropbox, Google Drive) with a fast, private, peer-to-peer vault that runs **exclusively over your home Wi-Fi (LAN) or direct Wi-Fi Direct** — with zero cloud servers, zero relays, and zero accounts.

- **Zero cloud, zero third parties:** Data never leaves your home network or your direct PC ↔ Phone link.
- **Home Wi-Fi + Away-from-Home Direct Connect:** Auto-discovers devices on LAN via Avahi/mDNS, and syncs routerless anywhere via Wi-Fi Direct / Direct Connect QR code.
- **Stealth by default:** Devices stay hidden from Wi-Fi discovery until you flip **Discoverable on Wi-Fi** on for a 3-minute pairing window (auto-reverts to Stealth after pairing).
- **Clean local-first UX:** Focused file browser on Desktop (`Files` · `Pairing` · `Trash` + Settings modal) and Android (`Files` · `Pairing` + top-right Settings sheet) with on-demand catalog browsing, encrypted mobile vault, **Keep on device** pinning, **Store locally** (`Downloads/Valise`), and in-app image, PDF, and text viewers.
- **End-to-end authenticated encryption (`valise-v2`):** Noise-style handshake (ephemeral **ECDH P-256** → **HKDF-SHA256** → **AES-256-GCM** encrypted device identities & **ECDSA P-256** signatures → 6-digit SAS verification).
- **Hardware-backed Android protection:** Hardware `AndroidKeyStore` ECDSA P-256 device identity, encrypted catalog database (`VLS2` AES-256-GCM) with opaque content-addressed encrypted blobs (`VLS1` — zero plaintext filenames or folder trees on Android disk), RAM-only thumbnails/image decoding, in-app PDF/text viewer, and optional Biometric/PIN App Lock.
- **Resumable delta sync:** FastCDC content-defined chunking (16K–256K blocks), disk-staged resumable transfers, empty-folder sync, multi-master version vectors, non-destructive conflict copies, and `.valise-trash/` recovery.

---

## Architecture

```mermaid
flowchart LR
    SRV["Omarchy Server\n(valise daemon)"] <-->|"Home Wi-Fi • Noise v2 TCP :47747"| PC["Omarchy PC\n(valise daemon + valise-desktop)"]
    SRV <-->|"Home Wi-Fi • Noise v2 TCP :47747"| PH["Android Phone\n(Valise APK • Encrypted Cache)"]
    PC <-->|"LAN or Direct Connect QR\n(No Router Needed)"| PH
```

| Component | Path | Tech Stack | Role |
|---|---|---|---|
| **`valise`** | [`core/`](core) | Rust (`tokio`, `ring`, `rusqlite`) | Background sync daemon, CLI, `inotify` watcher, Avahi mDNS delegation, Noise v2 sync engine, loopback API (`127.0.0.1:47748`) |
| **`valise-desktop`** | [`desktop/`](desktop) | C++20, Qt 6 Quick / QML | Native Omarchy desktop app with live theme bridge, file browser, in-app lightbox, QR Direct Connect |
| **Valise Android** | [`android/`](android) | Kotlin, Jetpack Compose | Self-contained encrypted mobile vault, on-demand catalog, in-app photo viewer, Background Sync service |

---

## Quick Start

### 1. Arch / Omarchy Package (Recommended)

Valise ships a split Arch/Omarchy [`PKGBUILD`](packaging/arch/PKGBUILD) that builds two clean `pacman` packages:
- **`valise`** — headless Rust daemon, CLI, and `systemd --user` unit (`/usr/lib/systemd/user/valise.service`) with zero GUI dependencies (ideal for home servers).
- **`valise-desktop`** — native Qt 6 desktop app, icon, and launcher entry.

```bash
cd packaging/arch
makepkg -s

# On Omarchy PC (daemon + desktop app):
sudo pacman -U valise-*.pkg.tar.zst valise-desktop-*.pkg.tar.zst

# On a headless Omarchy Server (daemon only):
sudo pacman -U valise-*.pkg.tar.zst

systemctl --user daemon-reload
systemctl --user enable --now valise.service
```

Allow Valise through your local firewall (`ufw`) so your phone and server can connect on LAN:

```bash
sudo ufw allow 47747/tcp comment "Valise encrypted sync"
sudo ufw allow 5353/udp comment "mDNS discovery"
```

Launch **Valise** from your app launcher (or run `valise-desktop`). Your synced folder defaults to `~/Valise`.

### 2. Local User Install (Without `pacman`)

```bash
./scripts/install-omarchy.sh
```

### 3. Android Phone

Build the signed, R8-minified release APK (reads version from [`VERSION`](VERSION)):

```bash
# Optional: create your own persistent release keystore once (stored outside git in ~/.config/valise/)
./scripts/create-android-keystore.sh

# Build release APK -> android/app/build/outputs/apk/release/valise-v<VERSION>.apk
gradle -p android assembleRelease
```

Install `android/app/build/outputs/apk/release/valise-v0.9.8.apk` on your phone, open **Pairing**, toggle **Discoverable on Wi-Fi** on one device, tap **Pair** on the other, and confirm the matching 6-digit verification code.

---

## Development & Tests

```bash
# 1. Rust core unit & 3-node integration tests
cargo test --manifest-path core/Cargo.toml
cargo build --manifest-path core/Cargo.toml

# 2. Desktop Qt 6 build & offscreen QML smoke check
cmake -S desktop -B desktop/build -DCMAKE_BUILD_TYPE=Release
cmake --build desktop/build -j
QT_QPA_PLATFORM=offscreen timeout 3 desktop/build/valise-desktop || true

# 3. Android unit tests + live Kotlin <-> Rust interop test suite + release APK
gradle -p android testDebugUnitTest assembleRelease
```

### GitHub Actions Release Signing

For automated signed releases, configure these repository secrets:
- `VALISE_KEYSTORE` (path to decoded `.jks` file)
- `VALISE_KEYSTORE_PASSWORD`
- `VALISE_KEY_ALIAS`
- `VALISE_KEY_PASSWORD`

---

## License

MIT — see [LICENSE](LICENSE).
