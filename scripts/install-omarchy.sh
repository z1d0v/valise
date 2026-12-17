#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$HOME/.local/bin" "$HOME/.config/systemd/user" "$HOME/.local/share/applications" "$HOME/.local/share/icons/hicolor/scalable/apps"

if [[ ! -x "$ROOT/core/target/release/valise" ]]; then
    cargo build --release --manifest-path "$ROOT/core/Cargo.toml"
fi

if [[ ! -x "$ROOT/desktop/build/valise-desktop" ]] && command -v cmake >/dev/null 2>&1; then
    cmake -S "$ROOT/desktop" -B "$ROOT/desktop/build" -DCMAKE_BUILD_TYPE=Release
    cmake --build "$ROOT/desktop/build" -j"$(nproc)"
fi

install -m 755 "$ROOT/core/target/release/valise" "$HOME/.local/bin/valise"
install -m 644 "$ROOT/assets/valise-logo.svg" "$HOME/.local/share/icons/hicolor/scalable/apps/valise.svg"
if [[ -x "$ROOT/desktop/build/valise-desktop" ]]; then
    install -m 755 "$ROOT/desktop/build/valise-desktop" "$HOME/.local/bin/valise-desktop"
    install -m 644 "$ROOT/deploy/valise.desktop" "$HOME/.local/share/applications/valise.desktop"
fi
install -m 644 "$ROOT/deploy/valise.service" "$HOME/.config/systemd/user/valise.service"

if command -v systemctl >/dev/null 2>&1; then
    systemctl --user daemon-reload
    systemctl --user enable --now valise.service
    systemctl --user restart valise.service
fi

echo "Installed & started Valise cleanly!"
