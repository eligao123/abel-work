#!/usr/bin/env bash
# Build the Abel tunnel JNI library for Android arm64-v8a and verify the ELF output.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"
cd "${ROOT_DIR}"

export PATH="${HOME}/.cargo/bin:${PATH}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-/home/user/Android/Sdk/ndk/27.2.12479018}"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-/tmp/abel-tunnel-jni-target}"
export CARGO_NET_OFFLINE="${CARGO_NET_OFFLINE:-true}"

if [[ ! -d "${ANDROID_NDK_HOME}" ]]; then
    echo "error: ANDROID_NDK_HOME does not exist: ${ANDROID_NDK_HOME}" >&2
    exit 1
fi
if ! command -v cargo-ndk >/dev/null 2>&1; then
    echo "error: cargo-ndk is not installed in PATH" >&2
    exit 1
fi

GRADLE_FILE="mobile-agent-v2/app/build.gradle.kts"
DETECTED_MIN_SDK=""
if [[ -f "${GRADLE_FILE}" ]]; then
    DETECTED_MIN_SDK="$(grep -E '^[[:space:]]*minSdk[[:space:]]*=[[:space:]]*[0-9]+' "${GRADLE_FILE}" \
        | sed -E 's/.*=[[:space:]]*([0-9]+).*/\1/' \
        | sort -n \
        | head -n 1 || true)"
fi
MIN_SDK="${ABEL_ANDROID_MIN_SDK:-${DETECTED_MIN_SDK:-28}}"

JNI_LIBS_DIR="${ROOT_DIR}/mobile-agent-v2/app/src/main/jniLibs"
OUTPUT_FILE="${JNI_LIBS_DIR}/arm64-v8a/libabel_tunnel_jni.so"

echo "workspace: ${ROOT_DIR}"
echo "ndk: ${ANDROID_NDK_HOME}"
echo "min_sdk: ${MIN_SDK}"
echo "target_dir: ${CARGO_TARGET_DIR}"

# cargo-ndk 4.1.2 invokes `cargo metadata` in the current directory, so run it
# from the JNI crate directory while keeping the output path absolute.
(
    cd "${ROOT_DIR}/abel-tunnel-jni"
    cargo ndk -t arm64-v8a -P "${MIN_SDK}" -o "${JNI_LIBS_DIR}" build --release --manifest-path "${ROOT_DIR}/abel-tunnel-jni/Cargo.toml"
)

if [[ ! -f "${OUTPUT_FILE}" ]]; then
    echo "error: expected JNI library was not produced: ${OUTPUT_FILE}" >&2
    exit 1
fi

READELF_BIN=""
if command -v readelf >/dev/null 2>&1; then
    READELF_BIN="readelf"
elif [[ -x "${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" ]]; then
    READELF_BIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
fi
if [[ -z "${READELF_BIN}" ]]; then
    echo "error: no readelf implementation available for ELF verification" >&2
    exit 1
fi

MACHINE="$("${READELF_BIN}" -h "${OUTPUT_FILE}" | awk -F: '/Machine:/ {gsub(/^[ \t]+/, "", $2); print $2}')"
if [[ "${MACHINE}" != *AArch64* ]]; then
    echo "error: output is not an AArch64 ELF (machine: ${MACHINE})" >&2
    exit 1
fi

SIZE_BYTES="$(stat -c '%s' "${OUTPUT_FILE}")"
SIZE_MB="$(awk -v bytes="${SIZE_BYTES}" 'BEGIN { printf "%.2f", bytes / 1048576 }')"
SHA256="$(sha256sum "${OUTPUT_FILE}" | awk '{print $1}')"

echo "output: ${OUTPUT_FILE}"
echo "machine: ${MACHINE}"
echo "size_bytes: ${SIZE_BYTES}"
echo "size_mb: ${SIZE_MB}"
echo "sha256: ${SHA256}"
