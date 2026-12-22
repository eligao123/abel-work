#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"

FIXTURES_DIR="$ROOT_DIR/fixtures"
MKB_FILE="$FIXTURES_DIR/golden_ma60.mkb"
SCRIPT_FILE="$FIXTURES_DIR/ma60.rhai"

if [[ ! -f "$MKB_FILE" || ! -f "$SCRIPT_FILE" ]]; then
    echo "[INFO] Generating golden fixtures..."
    cargo run --quiet --manifest-path "$ROOT_DIR/Cargo.toml" -p quant-cli -- \
        gen-fixture --out-mkb "$MKB_FILE" --out-script "$SCRIPT_FILE" >/dev/null
fi

CLI_JSON="$(cargo run --quiet --manifest-path "$ROOT_DIR/Cargo.toml" -p quant-cli -- \
    verify \
    --vault-dir "$FIXTURES_DIR" \
    --dataset golden_ma60 \
    --symbol 510300.SH \
    --script "$SCRIPT_FILE")"

echo "$CLI_JSON"

python3 - "$CLI_JSON" "$FIXTURES_DIR" "$SCRIPT_FILE" <<'PY'
import json
import sys

cli_report = json.loads(sys.argv[1])
fixtures_dir = sys.argv[2]
script_file = sys.argv[3]

cli_bt_hash = cli_report["parity_sha256"]
cli_sb_hash = cli_report["sandbox_parity_sha256"]

assert len(cli_bt_hash) == 64, f"unexpected backtest digest length: {cli_bt_hash}"
assert len(cli_sb_hash) == 64, f"unexpected sandbox digest length: {cli_sb_hash}"
print(f"[CLI] backtest parity_sha256 = {cli_bt_hash}")
print(f"[CLI] sandbox  parity_sha256 = {cli_sb_hash}")

try:
    import mars_quant_py
except ImportError:
    print("[SKIP] mars_quant_py is not installed; run scripts/build-python.sh to enable CLI vs Python parity verification.")
    sys.exit(0)

with open(script_file, "r", encoding="utf-8") as fh:
    script = fh.read()

vault = mars_quant_py.QuantVault.open(fixtures_dir)
vault.verify_and_register("golden_ma60")
py_bt = vault.run_ma60_backtest("golden_ma60", "510300.SH", 100000.0, 0.00025, 5.0, 100)
py_sb = vault.run_rhai_on_dataset("golden_ma60", "510300.SH", script, 100000)

py_bt_hash = py_bt["parity_sha256"]
py_sb_hash = py_sb["parity_sha256"]

print(f"[PY ] backtest parity_sha256 = {py_bt_hash}")
print(f"[PY ] sandbox  parity_sha256 = {py_sb_hash}")

if py_bt_hash != cli_bt_hash:
    print(f"[FAIL] Backtest parity_sha256 mismatch: CLI={cli_bt_hash} vs PY={py_bt_hash}", file=sys.stderr)
    sys.exit(1)
if py_sb_hash != cli_sb_hash:
    print(f"[FAIL] Sandbox parity_sha256 mismatch: CLI={cli_sb_hash} vs PY={py_sb_hash}", file=sys.stderr)
    sys.exit(1)

print("[PASS] Bit-exact zero-drift parity verified between quant-cli and mars_quant_py!")
PY
