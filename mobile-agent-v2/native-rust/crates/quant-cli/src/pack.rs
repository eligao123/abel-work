use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};

use quant_core::vault::SYMBOL_NAME_BYTES;
use quant_core::{encode_mkb_v1, MkbDatasetInput, MkbFreq, MkbLayout, SymbolEntry};

const EXPECTED_HEADER: &str = "ts,symbol,open,high,low,close,volume,valid_mask";
const UTF8_BOM: &[u8; 3] = b"\xEF\xBB\xBF";
const HAO_SCALE_F32: f32 = 10_000.0_f32;
const HAO_SCALE_F64: f64 = 10_000.0_f64;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FixedPointRow {
    pub ts: i64,
    pub symbol: String,
    pub open_hao: i64,
    pub high_hao: i64,
    pub low_hao: i64,
    pub close_hao: i64,
    pub volume: i64,
    pub valid_mask: u8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PackSummary {
    pub bars: usize,
    pub output: String,
}

/// RAII cleanup guard ensuring `<output>.tmp` is deleted on any error path.
struct TempFileGuard {
    path: PathBuf,
    armed: bool,
}

impl TempFileGuard {
    fn new(path: PathBuf) -> Self {
        Self { path, armed: true }
    }

    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        if self.armed {
            let _ = fs::remove_file(&self.path);
        }
    }
}

/// Packs a strict 8-column BOM-free UTF-8 fixed-point CSV into an `.mkb` v1 file atomically.
pub fn pack_csv_to_mkb(input_csv: &Path, output_mkb: &Path) -> Result<PackSummary, String> {
    let raw_bytes = fs::read(input_csv)
        .map_err(|e| format!("failed to read input CSV '{}': {e}", input_csv.display()))?;
    let rows = parse_and_validate_csv_bytes(&raw_bytes)?;
    let mkb_bytes = encode_rows_to_mkb(&rows)?;
    write_atomic_mkb(output_mkb, &mkb_bytes)?;
    Ok(PackSummary {
        bars: rows.len(),
        output: output_mkb.display().to_string(),
    })
}

/// Strictly parses and validates BOM-free UTF-8 fixed-point CSV bytes without using `f64`.
/// Returns rows deterministically sorted by `(ts, symbol)` lexicographical order.
pub fn parse_and_validate_csv_bytes(raw_bytes: &[u8]) -> Result<Vec<FixedPointRow>, String> {
    if raw_bytes.starts_with(UTF8_BOM) {
        return Err("UTF-8 BOM is not allowed in fixed-point CSV".into());
    }
    let text = std::str::from_utf8(raw_bytes)
        .map_err(|e| format!("input CSV is not valid UTF-8: {e}"))?;

    let mut lines = text.lines();
    let header_raw = lines
        .next()
        .ok_or_else(|| "input CSV is empty (missing header)".to_string())?;
    let header = header_raw.strip_suffix('\r').unwrap_or(header_raw);
    if header != EXPECTED_HEADER {
        return Err(format!(
            "invalid CSV header: expected '{EXPECTED_HEADER}', got '{header}'"
        ));
    }

    let mut last_ts_by_symbol: BTreeMap<String, i64> = BTreeMap::new();
    let mut rows: Vec<FixedPointRow> = Vec::new();

    for (idx, line_raw) in lines.enumerate() {
        let line_no = idx + 2; // 1-based line number including header
        let line = line_raw.strip_suffix('\r').unwrap_or(line_raw);
        let cols: Vec<&str> = line.split(',').collect();
        if cols.len() != 8 {
            return Err(format!(
                "line {line_no}: expected 8 columns, got {}",
                cols.len()
            ));
        }

        let ts = parse_strict_i64(cols[0], "ts", line_no)?;
        let symbol = validate_symbol(cols[1], line_no)?;
        let open_hao = parse_strict_i64(cols[2], "open", line_no)?;
        let high_hao = parse_strict_i64(cols[3], "high", line_no)?;
        let low_hao = parse_strict_i64(cols[4], "low", line_no)?;
        let close_hao = parse_strict_i64(cols[5], "close", line_no)?;
        let volume = parse_strict_i64(cols[6], "volume", line_no)?;
        let valid_mask_i64 = parse_strict_i64(cols[7], "valid_mask", line_no)?;

        if volume < 0 {
            return Err(format!("line {line_no}: volume must be >= 0, got {volume}"));
        }
        let valid_mask = match valid_mask_i64 {
            0 => 0u8,
            1 => 1u8,
            other => {
                return Err(format!(
                    "line {line_no}: valid_mask must be 0 or 1, got {other}"
                ));
            }
        };

        if let Some(&prev_ts) = last_ts_by_symbol.get(&symbol) {
            if ts <= prev_ts {
                return Err(format!(
                    "line {line_no}: non-monotonic or duplicate timestamp for symbol '{symbol}': {ts} <= {prev_ts}"
                ));
            }
        }
        last_ts_by_symbol.insert(symbol.clone(), ts);

        if valid_mask == 1 {
            if open_hao <= 0 || high_hao <= 0 || low_hao <= 0 || close_hao <= 0 {
                return Err(format!(
                    "line {line_no}: OHLC prices must be > 0 when valid_mask == 1"
                ));
            }
            if low_hao > open_hao || open_hao > high_hao || low_hao > close_hao || close_hao > high_hao
            {
                return Err(format!(
                    "line {line_no}: OHLC inversion detected (low={low_hao}, open={open_hao}, close={close_hao}, high={high_hao})"
                ));
            }
        } else if open_hao < 0 || high_hao < 0 || low_hao < 0 || close_hao < 0 {
            return Err(format!(
                "line {line_no}: negative OHLC price not allowed even when valid_mask == 0"
            ));
        }

        rows.push(FixedPointRow {
            ts,
            symbol,
            open_hao,
            high_hao,
            low_hao,
            close_hao,
            volume,
            valid_mask,
        });
    }

    if rows.is_empty() {
        return Err("input CSV contains header only (0 data rows)".into());
    }

    // Deterministic canonical sort by (ts, symbol) for bit-exact cross-platform output.
    rows.sort_by(|a, b| a.ts.cmp(&b.ts).then_with(|| a.symbol.cmp(&b.symbol)));
    Ok(rows)
}

fn parse_strict_i64(field: &str, col_name: &str, line_no: usize) -> Result<i64, String> {
    if field.is_empty() {
        return Err(format!("line {line_no}: column '{col_name}' is empty"));
    }
    if field.contains('.') || field.contains('e') || field.contains('E') {
        return Err(format!(
            "line {line_no}: column '{col_name}' contains floating-point syntax '{field}'; strict i64 required"
        ));
    }
    let digits = field.strip_prefix('-').unwrap_or(field);
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return Err(format!(
            "line {line_no}: column '{col_name}' is not a strict i64 integer: '{field}'"
        ));
    }
    field
        .parse::<i64>()
        .map_err(|e| format!("line {line_no}: column '{col_name}' i64 overflow '{field}': {e}"))
}

fn validate_symbol(field: &str, line_no: usize) -> Result<String, String> {
    let bytes = field.as_bytes();
    if bytes.is_empty() || bytes.len() > SYMBOL_NAME_BYTES {
        return Err(format!(
            "line {line_no}: symbol '{field}' must be 1..={SYMBOL_NAME_BYTES} UTF-8 bytes"
        ));
    }
    if bytes
        .iter()
        .any(|&b| b == 0 || b.is_ascii_whitespace() || b.is_ascii_control())
    {
        return Err(format!(
            "line {line_no}: symbol '{field}' contains illegal whitespace or control bytes"
        ));
    }
    Ok(field.to_string())
}

/// Encodes validated, deterministically sorted fixed-point rows into `.mkb` v1 bytes
/// using `quant_core::encode_mkb_v1` (with 64-byte header + CRC32).
pub fn encode_rows_to_mkb(sorted_rows: &[FixedPointRow]) -> Result<Vec<u8>, String> {
    if sorted_rows.is_empty() {
        return Err("cannot encode empty row list".into());
    }

    let mut ts_set: BTreeSet<i64> = BTreeSet::new();
    let mut sym_set: BTreeSet<String> = BTreeSet::new();
    for row in sorted_rows {
        ts_set.insert(row.ts);
        sym_set.insert(row.symbol.clone());
    }

    let timestamps: Vec<i64> = ts_set.into_iter().collect();
    let ts_to_idx: BTreeMap<i64, usize> = timestamps
        .iter()
        .enumerate()
        .map(|(idx, &ts)| (ts, idx))
        .collect();

    let symbol_names: Vec<String> = sym_set.into_iter().collect();
    let sym_to_idx: BTreeMap<String, usize> = symbol_names
        .iter()
        .enumerate()
        .map(|(idx, name)| (name.clone(), idx))
        .collect();

    let num_symbols = symbol_names.len();
    let num_bars = timestamps.len();
    let total_cells = num_symbols
        .checked_mul(num_bars)
        .ok_or_else(|| "num_symbols * num_bars overflow".to_string())?;
    let mask_bytes = total_cells.div_ceil(8);

    let mut pit_min = vec![usize::MAX; num_symbols];
    let mut pit_max = vec![0usize; num_symbols];
    let mut valid_mask = vec![0u8; mask_bytes];
    let mut open = vec![0.0_f32; total_cells];
    let mut high = vec![0.0_f32; total_cells];
    let mut low = vec![0.0_f32; total_cells];
    let mut close = vec![0.0_f32; total_cells];
    let mut volume = vec![0.0_f64; total_cells];
    let mut amount = vec![0.0_f64; total_cells];

    for row in sorted_rows {
        let sym_idx = sym_to_idx[&row.symbol];
        let bar_idx = ts_to_idx[&row.ts];
        let cell = sym_idx * num_bars + bar_idx;

        if bar_idx < pit_min[sym_idx] {
            pit_min[sym_idx] = bar_idx;
        }
        if bar_idx >= pit_max[sym_idx] {
            pit_max[sym_idx] = bar_idx + 1;
        }

        if row.valid_mask == 1 {
            valid_mask[cell >> 3] |= 1u8 << (cell & 7);
        }
        open[cell] = (row.open_hao as f32) / HAO_SCALE_F32;
        high[cell] = (row.high_hao as f32) / HAO_SCALE_F32;
        low[cell] = (row.low_hao as f32) / HAO_SCALE_F32;
        close[cell] = (row.close_hao as f32) / HAO_SCALE_F32;
        volume[cell] = row.volume as f64;
        let notional_hao = (row.volume as i128) * (row.close_hao as i128);
        amount[cell] = (notional_hao as f64) / HAO_SCALE_F64;
    }

    let symbols: Vec<SymbolEntry> = symbol_names
        .into_iter()
        .enumerate()
        .map(|(idx, symbol)| SymbolEntry {
            symbol,
            start_idx: pit_min[idx] as u32,
            end_idx: pit_max[idx] as u32,
        })
        .collect();

    encode_mkb_v1(&MkbDatasetInput {
        freq: MkbFreq::Daily,
        layout: MkbLayout::SymbolMajor,
        flags: 0,
        symbols,
        timestamps,
        valid_mask,
        open,
        high,
        low,
        close,
        volume,
        amount,
    })
    .map_err(|e| e.to_string())
}

fn write_atomic_mkb(output: &Path, bytes: &[u8]) -> Result<(), String> {
    if let Some(parent) = output.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("failed to create directory '{}': {e}", parent.display()))?;
        }
    }

    let tmp_path = PathBuf::from(format!("{}.tmp", output.display()));
    let mut guard = TempFileGuard::new(tmp_path.clone());

    {
        let mut file = File::create(&tmp_path)
            .map_err(|e| format!("failed to create temp file '{}': {e}", tmp_path.display()))?;
        file.write_all(bytes)
            .map_err(|e| format!("failed to write temp file '{}': {e}", tmp_path.display()))?;
        file.flush()
            .map_err(|e| format!("failed to flush temp file '{}': {e}", tmp_path.display()))?;
        file.sync_all()
            .map_err(|e| format!("failed to fsync temp file '{}': {e}", tmp_path.display()))?;
    }

    fs::rename(&tmp_path, output).map_err(|e| {
        format!(
            "failed to rename '{}' -> '{}': {e}",
            tmp_path.display(),
            output.display()
        )
    })?;
    guard.disarm();
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_valid_csv_and_sorts_deterministically_by_ts_then_symbol() {
        let csv_a = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\n",
            "1700000000,510500.SH,52000,52500,51800,52200,100000,1\n",
            "1700000000,510300.SH,38000,38500,37900,38200,200000,1\n",
            "1700086400,510500.SH,0,0,0,0,0,0\n",
            "1700086400,510300.SH,38300,38900,38100,38750,250000,1\n",
        );
        let csv_b = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\r\n",
            "1700000000,510300.SH,38000,38500,37900,38200,200000,1\r\n",
            "1700086400,510300.SH,38300,38900,38100,38750,250000,1\r\n",
            "1700000000,510500.SH,52000,52500,51800,52200,100000,1\r\n",
            "1700086400,510500.SH,0,0,0,0,0,0\r\n",
        );

        let rows_a = parse_and_validate_csv_bytes(csv_a.as_bytes()).expect("parse csv_a");
        let rows_b = parse_and_validate_csv_bytes(csv_b.as_bytes()).expect("parse csv_b");

        assert_eq!(rows_a, rows_b);
        assert_eq!(rows_a.len(), 4);
        assert_eq!((rows_a[0].ts, rows_a[0].symbol.as_str()), (1700000000, "510300.SH"));
        assert_eq!((rows_a[1].ts, rows_a[1].symbol.as_str()), (1700000000, "510500.SH"));
        assert_eq!((rows_a[2].ts, rows_a[2].symbol.as_str()), (1700086400, "510300.SH"));
        assert_eq!((rows_a[3].ts, rows_a[3].symbol.as_str()), (1700086400, "510500.SH"));

        // Bit-identical .mkb output regardless of input symbol grouping order.
        let bytes_a = encode_rows_to_mkb(&rows_a).expect("encode a");
        let bytes_b = encode_rows_to_mkb(&rows_b).expect("encode b");
        assert_eq!(bytes_a, bytes_b);
    }

    #[test]
    fn rejects_floating_point_strings_and_scientific_notation() {
        for bad_val in ["38000.0", "3.8e4", "3.8E4", "1e5"] {
            let csv = format!(
                "ts,symbol,open,high,low,close,volume,valid_mask\n\
                 1700000000,510300.SH,{bad_val},38500,37900,38200,1000,1\n"
            );
            let err = parse_and_validate_csv_bytes(csv.as_bytes()).unwrap_err();
            assert!(
                err.contains("floating-point"),
                "expected floating-point error for '{bad_val}', got: {err}"
            );
        }
    }

    #[test]
    fn rejects_bom_and_wrong_header() {
        let mut with_bom = UTF8_BOM.to_vec();
        with_bom.extend_from_slice(
            b"ts,symbol,open,high,low,close,volume,valid_mask\n1700000000,510300.SH,10,12,9,11,100,1\n",
        );
        assert!(parse_and_validate_csv_bytes(&with_bom)
            .unwrap_err()
            .contains("BOM"));

        let bad_hdr = b"date,symbol,open,high,low,close,volume,valid_mask\n1700000000,510300.SH,10,12,9,11,100,1\n";
        assert!(parse_and_validate_csv_bytes(bad_hdr)
            .unwrap_err()
            .contains("header"));
    }

    #[test]
    fn rejects_out_of_order_and_duplicate_timestamps_per_symbol() {
        let out_of_order = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\n",
            "1700086400,510300.SH,38000,38500,37900,38200,1000,1\n",
            "1700000000,510300.SH,38100,38600,38000,38300,1000,1\n",
        );
        assert!(parse_and_validate_csv_bytes(out_of_order.as_bytes())
            .unwrap_err()
            .contains("non-monotonic"));

        let duplicate = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\n",
            "1700000000,510300.SH,38000,38500,37900,38200,1000,1\n",
            "1700000000,510300.SH,38100,38600,38000,38300,1000,1\n",
        );
        assert!(parse_and_validate_csv_bytes(duplicate.as_bytes())
            .unwrap_err()
            .contains("non-monotonic"));
    }

    #[test]
    fn rejects_invalid_valid_mask_and_negative_volume() {
        for bad_mask in ["-1", "2", "true"] {
            let csv = format!(
                "ts,symbol,open,high,low,close,volume,valid_mask\n\
                 1700000000,510300.SH,38000,38500,37900,38200,1000,{bad_mask}\n"
            );
            assert!(
                parse_and_validate_csv_bytes(csv.as_bytes()).is_err(),
                "expected error for valid_mask={bad_mask}"
            );
        }

        let neg_vol = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\n",
            "1700000000,510300.SH,38000,38500,37900,38200,-1,1\n",
        );
        assert!(parse_and_validate_csv_bytes(neg_vol.as_bytes())
            .unwrap_err()
            .contains("volume"));
    }

    #[test]
    fn rejects_ohlc_inversion_and_non_positive_prices_when_valid() {
        // high < open
        let inv_high = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\n",
            "1700000000,510300.SH,39000,38500,37900,38200,1000,1\n",
        );
        assert!(parse_and_validate_csv_bytes(inv_high.as_bytes())
            .unwrap_err()
            .contains("OHLC inversion"));

        // low > close
        let inv_low = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\n",
            "1700000000,510300.SH,38200,38500,38100,38000,1000,1\n",
        );
        assert!(parse_and_validate_csv_bytes(inv_low.as_bytes())
            .unwrap_err()
            .contains("OHLC inversion"));

        // zero price when valid_mask == 1
        let zero_valid = concat!(
            "ts,symbol,open,high,low,close,volume,valid_mask\n",
            "1700000000,510300.SH,0,38500,0,38200,1000,1\n",
        );
        assert!(parse_and_validate_csv_bytes(zero_valid.as_bytes())
            .unwrap_err()
            .contains("must be > 0"));
    }
}
