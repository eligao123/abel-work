#!/usr/bin/env python3
"""Export generic OHLCV CSV into deterministic fixed-point `.mkb` v1 + manifest JSON.

Uses pure Python standard library (`decimal.Decimal` with `ROUND_HALF_UP`) and never
touches `float` for price scaling. Delegates binary encoding/CRC32 to `quant-cli pack`
and parity fingerprinting to `quant-cli verify`.
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

DATASET_ID_RE = re.compile(r"^[a-zA-Z0-9_-]{1,64}$")
HAO_FACTOR = Decimal("10000")
ONE = Decimal("1")
SHA256_CHUNK_BYTES = 64 * 1024


def validate_dataset_id(dataset_id: str) -> str:
    if not DATASET_ID_RE.fullmatch(dataset_id):
        raise ValueError(
            f"invalid dataset_id {dataset_id!r}: must match ^[a-zA-Z0-9_-]{{1,64}}$"
        )
    return dataset_id


def parse_timestamp_seconds(raw: str, row_no: int) -> int:
    text = raw.strip()
    if not text:
        raise ValueError(f"row {row_no}: empty timestamp")
    if re.fullmatch(r"-?\d+", text):
        return int(text)
    if re.fullmatch(r"\d{8}", text):
        parsed = dt.datetime.strptime(text, "%Y%m%d").replace(tzinfo=dt.timezone.utc)
        return int(parsed.timestamp())
    try:
        iso = text.replace("Z", "+00:00")
        parsed = dt.datetime.fromisoformat(iso)
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=dt.timezone.utc)
        return int(parsed.timestamp())
    except ValueError as exc:
        raise ValueError(f"row {row_no}: unsupported timestamp format {raw!r}") from exc


def scale_price_to_hao(raw: str, col: str, row_no: int) -> int:
    text = str(raw).strip()
    if not text:
        raise ValueError(f"row {row_no}: empty price column '{col}'")
    try:
        dec = Decimal(text)
    except InvalidOperation as exc:
        raise ValueError(f"row {row_no}: invalid Decimal in '{col}': {raw!r}") from exc
    if not dec.is_finite():
        raise ValueError(f"row {row_no}: non-finite Decimal in '{col}': {raw!r}")
    scaled = (dec * HAO_FACTOR).quantize(ONE, rounding=ROUND_HALF_UP)
    return int(scaled)


def parse_volume_int(raw: str, row_no: int) -> int:
    text = str(raw).strip()
    if not text:
        raise ValueError(f"row {row_no}: empty volume column")
    try:
        dec = Decimal(text)
    except InvalidOperation as exc:
        raise ValueError(f"row {row_no}: invalid Decimal in 'volume': {raw!r}") from exc
    if not dec.is_finite():
        raise ValueError(f"row {row_no}: non-finite Decimal in 'volume': {raw!r}")
    val = int(dec.quantize(ONE, rounding=ROUND_HALF_UP))
    if val < 0:
        raise ValueError(f"row {row_no}: negative volume {val}")
    return val


def resolve_column(fieldnames: list[str], candidates: tuple[str, ...]) -> str | None:
    lower_map = {name.strip().lower(): name for name in fieldnames}
    for cand in candidates:
        if cand in lower_map:
            return lower_map[cand]
    return None


def convert_ohlcv_csv_to_fixed_csv(
    input_csv: Path,
    tmp_fixed_csv: Path,
    default_symbol: str | None,
) -> list[str]:
    symbols_seen: set[str] = set()
    row_count = 0

    with input_csv.open("r", encoding="utf-8-sig", newline="") as src:
        reader = csv.DictReader(src)
        if not reader.fieldnames:
            raise ValueError("input CSV is empty or missing header")

        ts_col = resolve_column(reader.fieldnames, ("ts", "timestamp", "date", "datetime", "trade_date"))
        sym_col = resolve_column(reader.fieldnames, ("symbol", "ts_code", "code"))
        open_col = resolve_column(reader.fieldnames, ("open",))
        high_col = resolve_column(reader.fieldnames, ("high",))
        low_col = resolve_column(reader.fieldnames, ("low",))
        close_col = resolve_column(reader.fieldnames, ("close",))
        vol_col = resolve_column(reader.fieldnames, ("volume", "vol"))
        mask_col = resolve_column(reader.fieldnames, ("valid_mask", "valid"))

        missing = [
            name
            for name, col in (
                ("ts/date", ts_col),
                ("open", open_col),
                ("high", high_col),
                ("low", low_col),
                ("close", close_col),
                ("volume", vol_col),
            )
            if col is None
        ]
        if missing:
            raise ValueError(f"input CSV missing required column(s): {', '.join(missing)}")
        if sym_col is None and not default_symbol:
            raise ValueError("input CSV has no symbol column; pass --symbol explicitly")

        with tmp_fixed_csv.open("w", encoding="utf-8", newline="") as dst:
            writer = csv.writer(dst, lineterminator="\n")
            writer.writerow(["ts", "symbol", "open", "high", "low", "close", "volume", "valid_mask"])

            for row_no, row in enumerate(reader, start=2):
                ts = parse_timestamp_seconds(row[ts_col], row_no)  # type: ignore[index]
                symbol = (row[sym_col] if sym_col is not None else default_symbol or "").strip()
                if not symbol:
                    raise ValueError(f"row {row_no}: empty symbol")
                open_hao = scale_price_to_hao(row[open_col], "open", row_no)  # type: ignore[index]
                high_hao = scale_price_to_hao(row[high_col], "high", row_no)  # type: ignore[index]
                low_hao = scale_price_to_hao(row[low_col], "low", row_no)  # type: ignore[index]
                close_hao = scale_price_to_hao(row[close_col], "close", row_no)  # type: ignore[index]
                volume = parse_volume_int(row[vol_col], row_no)  # type: ignore[index]

                if mask_col is not None and row[mask_col] is not None and str(row[mask_col]).strip() != "":
                    raw_mask = str(row[mask_col]).strip()
                    if raw_mask not in ("0", "1"):
                        raise ValueError(f"row {row_no}: valid_mask must be 0 or 1, got {raw_mask!r}")
                    valid_mask = int(raw_mask)
                else:
                    valid_mask = 1 if (open_hao > 0 and high_hao > 0 and low_hao > 0 and close_hao > 0) else 0

                writer.writerow([ts, symbol, open_hao, high_hao, low_hao, close_hao, volume, valid_mask])
                symbols_seen.add(symbol)
                row_count += 1

    if row_count == 0:
        raise ValueError("input CSV contained 0 data rows")
    return sorted(symbols_seen)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(SHA256_CHUNK_BYTES)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def resolve_quant_cli_cmd(quant_cli_arg: str | None, native_rust_root: Path) -> list[str]:
    if quant_cli_arg:
        return [quant_cli_arg]
    for candidate in (
        native_rust_root / "target" / "release" / "quant-cli",
        native_rust_root / "target" / "debug" / "quant-cli",
    ):
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return [str(candidate)]
    return [
        "cargo",
        "run",
        "--quiet",
        "--manifest-path",
        str(native_rust_root / "Cargo.toml"),
        "-p",
        "quant-cli",
        "--",
    ]


def run_cmd_json(cmd: list[str], label: str) -> dict:
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        stderr = proc.stderr.strip() or proc.stdout.strip()
        raise RuntimeError(f"{label} failed (exit={proc.returncode}): {stderr}")
    try:
        return json.loads(proc.stdout)
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"{label} returned invalid JSON: {proc.stdout!r}") from exc


def write_manifest_atomic(manifest_path: Path, payload: dict) -> None:
    tmp_path = Path(f"{manifest_path}.tmp")
    try:
        with tmp_path.open("w", encoding="utf-8") as fh:
            json.dump(payload, fh, indent=2, sort_keys=True)
            fh.write("\n")
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_path, manifest_path)
    finally:
        if tmp_path.exists():
            tmp_path.unlink()


def parse_args(argv: list[str]) -> argparse.Namespace:
    native_rust_root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description="Convert generic OHLCV CSV to verified `.mkb` v1 and golden manifest JSON."
    )
    parser.add_argument("--input", "-i", required=True, help="Path to source OHLCV CSV file")
    parser.add_argument("--dataset-id", required=True, help="Dataset ID matching ^[a-zA-Z0-9_-]{1,64}$")
    parser.add_argument("--out-dir", "-o", required=True, help="Output directory for .mkb and .manifest.json")
    parser.add_argument("--symbol", default=None, help="Symbol for verify (defaults to first sorted symbol in CSV)")
    parser.add_argument("--quant-cli", default=None, help="Path to quant-cli binary")
    parser.add_argument(
        "--rhai-script",
        default=str(native_rust_root / "fixtures" / "ma60.rhai"),
        help="Path to Rhai script used during `quant-cli verify`",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    native_rust_root = Path(__file__).resolve().parent.parent

    dataset_id = validate_dataset_id(args.dataset_id)
    input_csv = Path(args.input).resolve()
    out_dir = Path(args.out_dir).resolve()
    rhai_script = Path(args.rhai_script).resolve()
    if not input_csv.is_file():
        raise FileNotFoundError(f"input CSV not found: {input_csv}")
    if not rhai_script.is_file():
        raise FileNotFoundError(f"Rhai script not found: {rhai_script}")

    out_dir.mkdir(parents=True, exist_ok=True)
    mkb_path = out_dir / f"{dataset_id}.mkb"
    manifest_path = out_dir / f"{dataset_id}.manifest.json"
    cli_prefix = resolve_quant_cli_cmd(args.quant_cli, native_rust_root)

    fd, tmp_csv_str = tempfile.mkstemp(prefix=f"{dataset_id}_", suffix=".fixed.csv", dir=str(out_dir))
    os.close(fd)
    tmp_csv = Path(tmp_csv_str)

    try:
        symbols = convert_ohlcv_csv_to_fixed_csv(input_csv, tmp_csv, args.symbol)
        verify_symbol = args.symbol.strip() if args.symbol else symbols[0]

        pack_res = run_cmd_json(
            [*cli_prefix, "pack", "--input", str(tmp_csv), "--output", str(mkb_path)],
            "quant-cli pack",
        )
        if pack_res.get("status") != "ok":
            raise RuntimeError(f"quant-cli pack returned non-ok status: {pack_res}")

        verify_res = run_cmd_json(
            [
                *cli_prefix,
                "verify",
                "--vault-dir",
                str(out_dir),
                "--dataset",
                dataset_id,
                "--symbol",
                verify_symbol,
                "--script",
                str(rhai_script),
            ],
            "quant-cli verify",
        )

        manifest = {
            "dataset_id": dataset_id,
            "mkb_file": mkb_path.name,
            "symbol": verify_symbol,
            "bars": pack_res["bars"],
            "file_sha256": sha256_file(mkb_path),
            "size_bytes": mkb_path.stat().st_size,
            "backtest_parity_sha256": verify_res["parity_sha256"],
            "sandbox_parity_sha256": verify_res["sandbox_parity_sha256"],
        }
        write_manifest_atomic(manifest_path, manifest)
        print(json.dumps(manifest, sort_keys=True))
        return 0
    finally:
        if tmp_csv.exists():
            tmp_csv.unlink()


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(1)
