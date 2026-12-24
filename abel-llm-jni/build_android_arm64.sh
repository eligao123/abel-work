#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
source "${SCRIPT_DIR}/PINNED_LLAMA_CPP.env"

SDK_DIR="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-${HOME}/Android/Sdk}}"
NDK_DIR="${NDK_DIR:-${ANDROID_NDK_HOME:-${SDK_DIR}/ndk/${ANDROID_NDK_VERSION}}}"
CMAKE_BIN="${CMAKE_BIN:-$(command -v cmake || echo "${SDK_DIR}/cmake/${ANDROID_CMAKE_VERSION}/bin/cmake")}"
NINJA_BIN="${NINJA_BIN:-$(command -v ninja || echo "${SDK_DIR}/cmake/${ANDROID_CMAKE_VERSION}/bin/ninja")}"
STRIP_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
LLAMA_CPP_DIR="${LLAMA_CPP_DIR:-/tmp/abel-e2c-deps/llama.cpp}"
BUILD_DIR="${BUILD_DIR:-/tmp/abel-e2c-build-android}"
OUT_DIR="${REPO_ROOT}/mobile-agent-v2/app/src/main/jniLibs/arm64-v8a"
ARCH_FLAGS="${ABEL_ARM64_ARCH_FLAGS:--march=armv8.2-a+fp16+dotprod}"

if [[ ! -d "${NDK_DIR}" ]]; then
  echo "ERROR: NDK not found at ${NDK_DIR}" >&2
  exit 1
fi
if [[ ! -x "${CMAKE_BIN}" ]]; then
  echo "ERROR: CMake not found at ${CMAKE_BIN}" >&2
  exit 1
fi
if [[ ! -f "${LLAMA_CPP_DIR}/CMakeLists.txt" ]]; then
  echo "ERROR: llama.cpp checkout not found at ${LLAMA_CPP_DIR}" >&2
  exit 1
fi

if [[ -d "${LLAMA_CPP_DIR}/.git" ]]; then
  ACTUAL_SHA="$(git -C "${LLAMA_CPP_DIR}" rev-parse HEAD)"
  echo "PINNED_LLAMA_CPP_SHA=${ACTUAL_SHA}"
else
  echo "PINNED_LLAMA_CPP_TAG=${LLAMA_CPP_TAG} (expected commit ${LLAMA_CPP_COMMIT})"
fi
echo "ARCH_FLAGS=${ARCH_FLAGS}"

rm -rf "${BUILD_DIR}"
"${CMAKE_BIN}" -G Ninja -S "${SCRIPT_DIR}" -B "${BUILD_DIR}" \
  -DCMAKE_MAKE_PROGRAM="${NINJA_BIN}" \
  -DCMAKE_TOOLCHAIN_FILE="${NDK_DIR}/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="${ANDROID_ABI}" \
  -DANDROID_PLATFORM="${ANDROID_PLATFORM}" \
  -DANDROID_STL=c++_static \
  -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_C_FLAGS="${ARCH_FLAGS} -O3" \
  -DCMAKE_CXX_FLAGS="${ARCH_FLAGS} -O3" \
  -DLLAMA_CPP_DIR="${LLAMA_CPP_DIR}" \
  -DABEL_BUILD_JNI=ON \
  -DABEL_BUILD_HOST_TESTS=OFF

"${CMAKE_BIN}" --build "${BUILD_DIR}" --target abel_llm_jni -j "$(nproc)"

mkdir -p "${OUT_DIR}"
cp "${BUILD_DIR}/libabel_llm_jni.so" "${OUT_DIR}/libabel_llm_jni.so"
"${STRIP_BIN}" --strip-unneeded "${OUT_DIR}/libabel_llm_jni.so"
ls -lh "${OUT_DIR}/libabel_llm_jni.so"
sha256sum "${OUT_DIR}/libabel_llm_jni.so"
