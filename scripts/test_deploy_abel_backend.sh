#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
DEPLOY_SCRIPT="$SCRIPT_DIR/deploy_abel_backend.sh"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "$TMP_ROOT"' EXIT

export XDG_CONFIG_HOME="$TMP_ROOT/config"
export XDG_DATA_HOME="$TMP_ROOT/data"
export XDG_STATE_HOME="$TMP_ROOT/state"
mkdir -p "$TMP_ROOT/bin"

FAKE_HOSTD="$TMP_ROOT/bin/abel-hostd"
cat >"$FAKE_HOSTD" <<'EOF'
#!/usr/bin/env bash
echo "fake-hostd $*"
EOF
chmod +x "$FAKE_HOSTD"
export ABEL_HOSTD_BIN="$FAKE_HOSTD"

echo "[1/7] bash syntax check"
bash -n "$DEPLOY_SCRIPT"

echo "[2/7] dry-run core only"
out_core="$(bash "$DEPLOY_SCRIPT" --dry-run --modules core)"
grep -q "模块组合：core" <<<"$out_core"
grep -q "Mars Ops：0" <<<"$out_core"
! grep -q "mars-ops.service" <<<"$out_core"

echo "[3/7] dry-run core,rag,ops with custom port and --lan-ota"
out_full="$(bash "$DEPLOY_SCRIPT" --dry-run --modules core,rag,ops --ops-port 9200 --lan-ota)"
grep -q "模块组合：core,rag,ops" <<<"$out_full"
grep -q "WorkingDirectory=${REPO_ROOT}/mars-ops" <<<"$out_full"
grep -q "MARS_OPS_HOST=0.0.0.0" <<<"$out_full"
grep -q "MARS_OPS_PORT=9200" <<<"$out_full"
! grep -q "/home/user/Desktop/mobile-agent-project" <<<"$out_full"
grep -q "extensions/local-rag" <<<"$out_full"
grep -q -- "--with-ops" <<<"$out_full"

echo "[4/7] dry-run --profile full --pair"
out_pair="$(bash "$DEPLOY_SCRIPT" --dry-run --profile full --pair)"
grep -q "模块组合：core,rag,ops" <<<"$out_pair"
grep -q "完成后自动配对：1" <<<"$out_pair"
grep -q -- "--pair" <<<"$out_pair"

echo "[5/7] --status read-only & zero secrets"
out_status="$(bash "$DEPLOY_SCRIPT" --status --ops-port 9200)"
grep -q "core (abel-hostd bin): installed" <<<"$out_status"
! grep -qiE "sk-|bearer|pair_token" <<<"$out_status"

echo "[6/7] fail-closed validation checks"
if bash "$DEPLOY_SCRIPT" --dry-run --modules core,unknown_mod >/dev/null 2>&1; then
  echo "FAIL: unknown_mod should have been rejected"; exit 1
fi
if bash "$DEPLOY_SCRIPT" --dry-run --ops-port 80 >/dev/null 2>&1; then
  echo "FAIL: privileged port 80 should have been rejected"; exit 1
fi
if bash "$DEPLOY_SCRIPT" --dry-run --workspace-dir relative/dir >/dev/null 2>&1; then
  echo "FAIL: relative workspace-dir should have been rejected"; exit 1
fi
if bash "$DEPLOY_SCRIPT" --dry-run --install-dir relative/bin >/dev/null 2>&1; then
  echo "FAIL: relative install-dir should have been rejected"; exit 1
fi

echo "[7/7] dry-run wrote zero files into isolated XDG dirs"
[[ ! -e "$XDG_CONFIG_HOME/systemd/user/abel-hostd.service" ]]
[[ ! -e "$XDG_CONFIG_HOME/systemd/user/mars-ops.service" ]]
[[ ! -e "$XDG_DATA_HOME/abel-hostd/extensions/local-rag" ]]

echo "ALL_DEPLOY_SCRIPT_TESTS_PASSED=1"
