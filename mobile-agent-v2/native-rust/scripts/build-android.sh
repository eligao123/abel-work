#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"

cd "$ROOT_DIR"

echo "[1/5] Running Rust workspace unit tests..."
cargo test --workspace --manifest-path "$ROOT_DIR/Cargo.toml"

MISSING=()
if ! cargo ndk --version >/dev/null 2>&1; then
    MISSING+=("cargo ndk (install via: cargo install cargo-ndk)")
fi
if ! command -v rustup >/dev/null 2>&1 || ! rustup target list --installed | grep -q '^aarch64-linux-android$'; then
    MISSING+=("rustup target aarch64-linux-android (install via: rustup target add aarch64-linux-android)")
fi

DEFAULT_NDK="${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.2.12479018"
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -d "$DEFAULT_NDK" ]]; then
        export ANDROID_NDK_HOME="$DEFAULT_NDK"
    elif [[ -d "${ANDROID_HOME:-$HOME/Android/Sdk}/ndk" ]]; then
        LATEST_NDK="$(ls -1d "${ANDROID_HOME:-$HOME/Android/Sdk}/ndk"/* 2>/dev/null | sort -V | tail -n 1 || true)"
        if [[ -n "$LATEST_NDK" ]]; then
            export ANDROID_NDK_HOME="$LATEST_NDK"
        fi
    fi
fi
if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME:-}" ]]; then
    MISSING+=("Android NDK (set ANDROID_NDK_HOME or install ndk;27.2.12479018)")
fi

if (( ${#MISSING[@]} > 0 )); then
    echo "[ERROR] Missing Android native build prerequisites:" >&2
    for item in "${MISSING[@]}"; do
        echo "  - $item" >&2
    done
    exit 2
fi

JNI_LIBS_DIR="$ROOT_DIR/../app/src/main/jniLibs"
OUT_DIR="$ROOT_DIR/generated/kotlin"

echo "[2/5] Cleaning legacy quant-only .so and Kotlin bindings..."
rm -f "$JNI_LIBS_DIR/arm64-v8a/libmars_quant_engine.so"
rm -rf "$OUT_DIR/org/mobileagent/v2/nativequant"

echo "[3/5] Building unified arm64-v8a release cdylib via cargo ndk (ANDROID_NDK_HOME=$ANDROID_NDK_HOME)..."
mkdir -p "$JNI_LIBS_DIR"
cargo ndk -t arm64-v8a --platform 31 -o "$JNI_LIBS_DIR" build --release -p mars-android

SO_PATH="$JNI_LIBS_DIR/arm64-v8a/libmars_native.so"
if [[ ! -f "$SO_PATH" ]]; then
    echo "[ERROR] Expected unified .so not found at $SO_PATH" >&2
    exit 1
fi
if [[ -f "$JNI_LIBS_DIR/arm64-v8a/libmars_quant_engine.so" ]]; then
    echo "[ERROR] Legacy libmars_quant_engine.so still exists!" >&2
    exit 1
fi

echo "[4/5] Generating unified UniFFI Kotlin bindings into $OUT_DIR..."
mkdir -p "$OUT_DIR"
# Build unstripped host cdylib so uniffi-bindgen can inspect full .symtab metadata
# while the Android release arm64-v8a .so remains symbol-stripped for minimal APK size.
cargo build --manifest-path "$ROOT_DIR/Cargo.toml" -p mars-android --lib
HOST_SO_PATH="$ROOT_DIR/target/debug/libmars_native.so"
cargo run --manifest-path "$ROOT_DIR/Cargo.toml" -p mars-android --bin uniffi-bindgen -- \
    generate \
    --library "$HOST_SO_PATH" \
    --language kotlin \
    --config "$ROOT_DIR/crates/mars-android/uniffi.toml" \
    --out-dir "$OUT_DIR"

KT_PATH="$OUT_DIR/org/mobileagent/v2/marsnative/mars_native.kt"
if [[ ! -f "$KT_PATH" ]]; then
    echo "[ERROR] Expected Kotlin binding not found at $KT_PATH" >&2
    exit 1
fi
echo "Generated Kotlin bindings:"
find "$OUT_DIR" -type f | sort

echo "[5/5] Syncing golden fixtures and verifying .so artifact..."
ASSETS_DIR="$ROOT_DIR/../app/src/main/assets/quant"
if [[ -f "$ROOT_DIR/fixtures/golden_ma60.mkb" && -f "$ROOT_DIR/fixtures/ma60.rhai" ]]; then
    mkdir -p "$ASSETS_DIR"
    cp "$ROOT_DIR/fixtures/golden_ma60.mkb" "$ASSETS_DIR/golden_ma60.mkb"
    cp "$ROOT_DIR/fixtures/ma60.rhai" "$ASSETS_DIR/ma60.rhai"
    echo "Synced golden fixtures into $ASSETS_DIR"
fi

file "$SO_PATH"
ls -lh "$SO_PATH"
