#!/usr/bin/env bash
# Fetch the pinned sherpa-onnx Android AAR with fail-closed SHA-256 verification.
set -euo pipefail

VERSION="2.0.3"
EXPECTED_SHA256="4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50"
DEFAULT_URL="https://github.com/eligao123/abel-work/releases/download/deps-sherpa-onnx-2.0.3/sherpa-onnx-2.0.3.aar"
DEST="${SHERPA_ONNX_AAR_DEST:-mobile-agent-v2/app/libs/sherpa-onnx-${VERSION}.aar}"
URL="${SHERPA_ONNX_AAR_URL:-${DEFAULT_URL}}"

if [ -f "${DEST}" ]; then
  actual_sha256="$(sha256sum "${DEST}" | awk '{print $1}')"
  if [ "${actual_sha256}" = "${EXPECTED_SHA256}" ]; then
    echo "[deps] OK (cached)"
    exit 0
  fi
  echo "[deps] ERROR: existing file failed SHA-256 check: ${DEST}" >&2
  echo "[deps] expected=${EXPECTED_SHA256}" >&2
  echo "[deps] actual=${actual_sha256}" >&2
  echo "[deps] refusing to overwrite; remove the file or fix the path and retry." >&2
  exit 1
fi

mkdir -p "$(dirname "${DEST}")"
tmp_path="${DEST}.tmp.$$"
cleanup() {
  rm -f "${tmp_path}"
}
trap cleanup EXIT

echo "[deps] downloading sherpa-onnx ${VERSION} from ${URL}"
if ! curl -fsSL --retry 3 --retry-delay 2 -o "${tmp_path}" "${URL}"; then
  echo "[deps] ERROR: download failed: ${URL}" >&2
  echo "[deps] expected_sha256=${EXPECTED_SHA256}" >&2
  echo "[deps] release_tag=deps-sherpa-onnx-${VERSION}" >&2
  exit 1
fi

actual_sha256="$(sha256sum "${tmp_path}" | awk '{print $1}')"
if [ "${actual_sha256}" != "${EXPECTED_SHA256}" ]; then
  echo "[deps] ERROR: downloaded file failed SHA-256 check" >&2
  echo "[deps] url=${URL}" >&2
  echo "[deps] release_tag=deps-sherpa-onnx-${VERSION}" >&2
  echo "[deps] expected=${EXPECTED_SHA256}" >&2
  echo "[deps] actual=${actual_sha256}" >&2
  rm -f "${tmp_path}"
  exit 1
fi

mv -f "${tmp_path}" "${DEST}"
trap - EXIT
echo "[deps] OK (verified sha256=${EXPECTED_SHA256})"
