#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"

if ! command -v maturin >/dev/null 2>&1; then
    echo "[SKIP] 'maturin' not found in PATH."
    echo "To build the Python extension module (mars_quant_py):"
    echo "  1. Ensure Python development headers are installed (e.g. sudo apt-get install python3-dev)."
    echo "  2. Install maturin in a venv or user env (e.g. pip install maturin or cargo install maturin)."
    echo "  3. Re-run: $0"
    exit 0
fi

echo "[1/2] Building crates/quant-python with maturin..."
cd "$ROOT_DIR"
if [[ -n "${VIRTUAL_ENV:-}" ]]; then
    maturin develop --release -m "$ROOT_DIR/crates/quant-python/Cargo.toml"
else
    maturin build --release -m "$ROOT_DIR/crates/quant-python/Cargo.toml" -o "$ROOT_DIR/target/wheels"
    echo "Built wheel(s) in $ROOT_DIR/target/wheels:"
    ls -lh "$ROOT_DIR/target/wheels"/*.whl
fi

echo "[2/2] Checking mars_quant_py importability..."
if python3 -c "import mars_quant_py; print('mars_quant_py ready:', dir(mars_quant_py))" 2>/dev/null; then
    echo "[OK] mars_quant_py imported successfully."
else
    echo "[INFO] Wheel built; install it into your Python environment with 'pip install target/wheels/mars_quant_py-*.whl' to enable Python parity verification."
fi
