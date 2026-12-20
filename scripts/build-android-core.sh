#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CORE_DIR="${ROOT_DIR}/android-core"
ANDROID_DIR="${ROOT_DIR}/android"

# Auto-detect Android NDK
NDK_DIR="${ANDROID_NDK_HOME:-}"
if [[ -z "${NDK_DIR}" ]]; then
    SDK_BASE="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${HOME}/Android/Sdk}}"
    if [[ -d "${SDK_BASE}/ndk" ]]; then
        NDK_DIR="$(ls -1d "${SDK_BASE}/ndk/"* 2>/dev/null | sort -V | tail -n 1 || true)"
    fi
fi

if [[ -z "${NDK_DIR}" || ! -d "${NDK_DIR}" ]]; then
    echo "Error: Android NDK not found. Set ANDROID_NDK_HOME or install NDK via sdkmanager." >&2
    exit 1
fi

TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64"
CLANG="${TOOLCHAIN}/bin/aarch64-linux-android26-clang"
LLVM_AR="${TOOLCHAIN}/bin/llvm-ar"
LLVM_RANLIB="${TOOLCHAIN}/bin/llvm-ranlib"
LLVM_STRIP="${TOOLCHAIN}/bin/llvm-strip"

OFFLINE_FLAG=()
if [[ "${CARGO_NET_OFFLINE:-}" == "true" || "${1:-}" == "--offline" ]]; then
    OFFLINE_FLAG=(--offline)
fi

echo "==> Building host libvalise_uniffi.so + uniffi-bindgen..."
cargo build "${OFFLINE_FLAG[@]}" --release --manifest-path "${CORE_DIR}/Cargo.toml"

echo "==> Generating Kotlin UniFFI bindings..."
(
    cd "${CORE_DIR}"
    CARGO_NET_OFFLINE="${CARGO_NET_OFFLINE:-true}" "${CORE_DIR}/target/release/uniffi-bindgen" generate \
        --library "${CORE_DIR}/target/release/libvalise_uniffi.so" \
        --crate valise_uniffi \
        --language kotlin \
        --no-format \
        --out-dir "${ANDROID_DIR}/app/src/main/java"
)

mkdir -p "${ANDROID_DIR}/app/src/test/resources/linux-x86-64"
cp "${CORE_DIR}/target/release/libvalise_uniffi.so" \
    "${ANDROID_DIR}/app/src/test/resources/linux-x86-64/libvalise_uniffi.so"

echo "==> Cross-compiling libvalise_uniffi.so for Android arm64-v8a (16 KiB page aligned)..."
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${CLANG}" \
CC_aarch64_linux_android="${CLANG}" \
AR_aarch64_linux_android="${LLVM_AR}" \
RANLIB_aarch64_linux_android="${LLVM_RANLIB}" \
RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
cargo build "${OFFLINE_FLAG[@]}" --release --lib --target aarch64-linux-android \
    --manifest-path "${CORE_DIR}/Cargo.toml"

mkdir -p "${ANDROID_DIR}/app/src/main/jniLibs/arm64-v8a"
cp "${CORE_DIR}/target/aarch64-linux-android/release/libvalise_uniffi.so" \
    "${ANDROID_DIR}/app/src/main/jniLibs/arm64-v8a/libvalise_uniffi.so"

if [[ -x "${LLVM_STRIP}" ]]; then
    "${LLVM_STRIP}" "${ANDROID_DIR}/app/src/main/jniLibs/arm64-v8a/libvalise_uniffi.so"
fi

ls -lh \
    "${ANDROID_DIR}/app/src/main/jniLibs/arm64-v8a/libvalise_uniffi.so" \
    "${ANDROID_DIR}/app/src/test/resources/linux-x86-64/libvalise_uniffi.so" \
    "${ANDROID_DIR}/app/src/main/java/uniffi/valise_uniffi/valise_uniffi.kt"
echo "==> Android UniFFI core build complete."
