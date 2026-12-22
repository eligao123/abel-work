#![forbid(unsafe_code)]

mod pack;

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process;

use quant_core::{
    encode_mkb_v1, hao_to_yuan, DatasetSummary, Ma60BacktestParams, MkbDatasetInput, MkbFreq,
    MkbLayout, QuantVault, SymbolEntry,
};
use serde::Serialize;

const GOLDEN_RHAI_SCRIPT: &str = r#"// Standard MA60 defense signal script for Mars Quant Engine.
// Returns true (signal = 1.0) when the latest valid close is strictly above MA60.
if bar_count() < 60 {
    false
} else {
    last_close() > ma(60)
}
"#;

#[derive(Debug, Serialize)]
struct VerifyBacktestReport {
    symbol: String,
    bars_evaluated: u32,
    skipped_invalid_bars: u32,
    initial_cash_yuan: f64,
    final_cash_yuan: f64,
    final_shares: u64,
    final_equity_yuan: f64,
    total_commission_yuan: f64,
    total_return_pct: f64,
    max_drawdown_pct: f64,
    sharpe_ratio: f64,
    win_rate_pct: f64,
    trade_count: u32,
    equity_curve_points: usize,
    parity_sha256: String,
}

#[derive(Debug, Serialize)]
struct VerifySandboxReport {
    signal: f64,
    signal_active: bool,
    ops_used: u64,
    elapsed_micros: u64,
    parity_sha256: String,
}

#[derive(Debug, Serialize)]
struct VerifyReport {
    dataset: DatasetSummary,
    backtest: VerifyBacktestReport,
    sandbox: VerifySandboxReport,
    parity_sha256: String,
    sandbox_parity_sha256: String,
}

fn main() {
    if let Err(msg) = run(env::args().skip(1).collect()) {
        eprintln!("error: {msg}");
        process::exit(1);
    }
}

fn run(args: Vec<String>) -> Result<(), String> {
    if args.is_empty() {
        return Err(usage());
    }
    match args[0].as_str() {
        "gen-fixture" => cmd_gen_fixture(&args[1..]),
        "verify" => cmd_verify(&args[1..]),
        "pack" => cmd_pack(&args[1..]),
        "-h" | "--help" | "help" => {
            println!("{}", usage());
            Ok(())
        }
        other => Err(format!("unknown subcommand '{other}'\n\n{}", usage())),
    }
}

fn usage() -> String {
    [
        "Usage:",
        "  quant-cli gen-fixture --out-mkb <path> --out-script <path>",
        "  quant-cli pack --input|-i <csv> --output|-o <mkb>",
        "  quant-cli verify --vault-dir <dir> --dataset <id> --symbol <sym> --script <path> [--initial-cash 100000] [--commission-rate 0.00025] [--min-fee 5.0] [--lot-size 100] [--max-ops 100000]",
    ]
    .join("\n")
}

fn require_arg_any(args: &[String], flags: &[&str]) -> Result<String, String> {
    let mut iter = args.iter();
    while let Some(arg) = iter.next() {
        if flags.iter().any(|f| arg == f) {
            return iter
                .next()
                .cloned()
                .ok_or_else(|| format!("missing value for {arg}"));
        }
    }
    Err(format!("missing required option {}", flags.join("|")))
}

fn cmd_pack(args: &[String]) -> Result<(), String> {
    let input_csv = PathBuf::from(require_arg_any(args, &["--input", "-i"])?);
    let output_mkb = PathBuf::from(require_arg_any(args, &["--output", "-o"])?);

    let summary = pack::pack_csv_to_mkb(&input_csv, &output_mkb)?;
    let out = serde_json::json!({
        "status": "ok",
        "bars": summary.bars,
        "output": summary.output,
    });
    println!("{}", serde_json::to_string(&out).map_err(|e| e.to_string())?);
    Ok(())
}

fn require_arg(args: &[String], flag: &str) -> Result<String, String> {
    let mut iter = args.iter();
    while let Some(arg) = iter.next() {
        if arg == flag {
            return iter
                .next()
                .cloned()
                .ok_or_else(|| format!("missing value for {flag}"));
        }
    }
    Err(format!("missing required option {flag}"))
}

fn optional_arg(args: &[String], flag: &str) -> Result<Option<String>, String> {
    let mut iter = args.iter();
    while let Some(arg) = iter.next() {
        if arg == flag {
            let val = iter
                .next()
                .cloned()
                .ok_or_else(|| format!("missing value for {flag}"))?;
            return Ok(Some(val));
        }
    }
    Ok(None)
}

fn cmd_gen_fixture(args: &[String]) -> Result<(), String> {
    let out_mkb = PathBuf::from(require_arg(args, "--out-mkb")?);
    let out_script = PathBuf::from(require_arg(args, "--out-script")?);

    let mkb_bytes = build_golden_mkb_bytes()?;
    write_with_parents(&out_mkb, &mkb_bytes)?;
    write_with_parents(&out_script, GOLDEN_RHAI_SCRIPT.as_bytes())?;

    let summary = serde_json::json!({
        "status": "ok",
        "out_mkb": out_mkb.display().to_string(),
        "mkb_bytes": mkb_bytes.len(),
        "out_script": out_script.display().to_string(),
        "symbols": ["510300.SH", "510500.SH"],
        "num_bars": 180
    });
    println!(
        "{}",
        serde_json::to_string_pretty(&summary).map_err(|e| e.to_string())?
    );
    Ok(())
}

fn cmd_verify(args: &[String]) -> Result<(), String> {
    let vault_dir = require_arg(args, "--vault-dir")?;
    let dataset_id = require_arg(args, "--dataset")?;
    let symbol = require_arg(args, "--symbol")?;
    let script_path = require_arg(args, "--script")?;

    let initial_cash: f64 = optional_arg(args, "--initial-cash")?
        .map(|s| s.parse::<f64>().map_err(|e| format!("bad --initial-cash: {e}")))
        .transpose()?
        .unwrap_or(100_000.0);
    let commission_rate: f64 = optional_arg(args, "--commission-rate")?
        .map(|s| {
            s.parse::<f64>()
                .map_err(|e| format!("bad --commission-rate: {e}"))
        })
        .transpose()?
        .unwrap_or(0.00025);
    let min_fee: f64 = optional_arg(args, "--min-fee")?
        .map(|s| s.parse::<f64>().map_err(|e| format!("bad --min-fee: {e}")))
        .transpose()?
        .unwrap_or(5.0);
    let lot_size: u32 = optional_arg(args, "--lot-size")?
        .map(|s| s.parse::<u32>().map_err(|e| format!("bad --lot-size: {e}")))
        .transpose()?
        .unwrap_or(100);
    let max_ops: u64 = optional_arg(args, "--max-ops")?
        .map(|s| s.parse::<u64>().map_err(|e| format!("bad --max-ops: {e}")))
        .transpose()?
        .unwrap_or(100_000);

    let script = fs::read_to_string(&script_path)
        .map_err(|e| format!("failed to read script '{script_path}': {e}"))?;

    let vault = QuantVault::open(&vault_dir).map_err(|e| e.to_string())?;
    let dataset_summary = vault
        .verify_and_register(&dataset_id)
        .map_err(|e| e.to_string())?;

    let params = Ma60BacktestParams {
        symbol: symbol.clone(),
        initial_cash_yuan: initial_cash,
        commission_rate,
        min_fee_yuan: min_fee,
        lot_size,
        ma_window: 60,
    };
    let bt = vault
        .run_ma60_backtest(&dataset_id, &params)
        .map_err(|e| e.to_string())?;
    let sb = vault
        .run_rhai_on_dataset(&dataset_id, &symbol, &script, max_ops)
        .map_err(|e| e.to_string())?;

    let parity_sha256 = bt.parity_sha256.clone();
    let sandbox_parity_sha256 = sb.parity_sha256.clone();
    let report = VerifyReport {
        dataset: dataset_summary,
        backtest: VerifyBacktestReport {
            symbol: bt.symbol,
            bars_evaluated: bt.bars_evaluated,
            skipped_invalid_bars: bt.skipped_invalid_bars,
            initial_cash_yuan: hao_to_yuan(bt.initial_cash_hao),
            final_cash_yuan: hao_to_yuan(bt.final_cash_hao),
            final_shares: bt.final_shares,
            final_equity_yuan: bt.final_equity_yuan,
            total_commission_yuan: bt.total_commission_yuan,
            total_return_pct: bt.total_return_pct,
            max_drawdown_pct: bt.max_drawdown_pct,
            sharpe_ratio: bt.sharpe_ratio,
            win_rate_pct: bt.win_rate_pct,
            trade_count: bt.trade_count,
            equity_curve_points: bt.equity_curve.len(),
            parity_sha256: bt.parity_sha256,
        },
        sandbox: VerifySandboxReport {
            signal: sb.signal,
            signal_active: sb.signal_active,
            ops_used: sb.ops_used,
            elapsed_micros: sb.elapsed_micros,
            parity_sha256: sb.parity_sha256,
        },
        parity_sha256,
        sandbox_parity_sha256,
    };

    println!(
        "{}",
        serde_json::to_string_pretty(&report).map_err(|e| e.to_string())?
    );
    Ok(())
}

fn write_with_parents(path: &Path, bytes: &[u8]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("failed to create directory '{}': {e}", parent.display()))?;
        }
    }
    fs::write(path, bytes).map_err(|e| format!("failed to write '{}': {e}", path.display()))
}

/// Builds a 100% deterministic 180-bar synthetic ETF `.mkb` v1 dataset with:
/// - `510300.SH` (full range `[0, 180)`): consolidation -> rally -> pullback -> recovery,
///   plus suspended mask bits at bars 42, 95, and 145.
/// - `510500.SH` (PIT window `[15, 165)`): exercises PIT listing/delisting masking.
fn build_golden_mkb_bytes() -> Result<Vec<u8>, String> {
    const NUM_SYMBOLS: usize = 2;
    const NUM_BARS: usize = 180;
    const BASE_TS: i64 = 1_735_776_000; // 2025-01-02T00:00:00Z
    const DAY_SECS: i64 = 86_400;

    let symbols = vec![
        SymbolEntry {
            symbol: "510300.SH".into(),
            start_idx: 0,
            end_idx: NUM_BARS as u32,
        },
        SymbolEntry {
            symbol: "510500.SH".into(),
            start_idx: 15,
            end_idx: 165,
        },
    ];
    let timestamps: Vec<i64> = (0..NUM_BARS)
        .map(|i| BASE_TS + (i as i64) * DAY_SECS)
        .collect();

    let total_cells = NUM_SYMBOLS * NUM_BARS;
    let mask_bytes = total_cells.div_ceil(8);
    let mut valid_mask = vec![0u8; mask_bytes];
    let mut open = vec![0.0_f32; total_cells];
    let mut high = vec![0.0_f32; total_cells];
    let mut low = vec![0.0_f32; total_cells];
    let mut close = vec![0.0_f32; total_cells];
    let mut volume = vec![0.0_f64; total_cells];
    let mut amount = vec![0.0_f64; total_cells];

    let suspended_300 = [42usize, 95usize, 145usize];
    let suspended_500 = [60usize, 120usize];

    for sym_idx in 0..NUM_SYMBOLS {
        for bar_idx in 0..NUM_BARS {
            let cell = sym_idx * NUM_BARS + bar_idx;
            let is_suspended = if sym_idx == 0 {
                suspended_300.contains(&bar_idx)
            } else {
                bar_idx < 15 || bar_idx >= 165 || suspended_500.contains(&bar_idx)
            };
            if !is_suspended {
                valid_mask[cell >> 3] |= 1u8 << (cell & 7);
            }

            // Piecewise deterministic millicent trajectory (pure integer formula -> f32)
            let milli = if sym_idx == 0 {
                synthetic_510300_milli(bar_idx)
            } else {
                synthetic_510500_milli(bar_idx)
            };
            let c = (milli as f32) / 1000.0_f32;
            let o = ((milli - 6 + ((bar_idx as i32 * 3) % 13)) as f32) / 1000.0_f32;
            let h = c.max(o) + 0.025_f32;
            let l = (c.min(o) - 0.022_f32).max(0.5_f32);
            let vol = if is_suspended {
                0.0
            } else {
                (12_000_000u64 + ((bar_idx as u64 * 137_513) % 4_500_000)) as f64
            };
            let amt = vol * (c as f64);

            open[cell] = o;
            high[cell] = h;
            low[cell] = l;
            close[cell] = c;
            volume[cell] = vol;
            amount[cell] = amt;
        }
    }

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

fn synthetic_510300_milli(bar: usize) -> i32 {
    let b = bar as i32;
    let ripple = ((b * 7) % 19) - 9;
    if bar < 60 {
        // Gentle drift down from 3.880 to ~3.680
        3880 - b * 3 + ripple
    } else if bar < 105 {
        // Sustained rally from 3.700 up to ~4.420 (breaks cleanly above MA60)
        3700 + (b - 60) * 16 + ripple
    } else if bar < 140 {
        // Sharp reversal from 4.420 down to ~3.790 (breaks cleanly below MA60)
        4420 - (b - 105) * 18 + ripple
    } else {
        // Second uptrend from 3.790 up to ~4.310 (re-enters above MA60)
        3790 + (b - 140) * 13 + ripple
    }
}

fn synthetic_510500_milli(bar: usize) -> i32 {
    let b = bar as i32;
    let ripple = ((b * 11) % 23) - 11;
    if bar < 80 {
        5600 - b * 4 + ripple
    } else if bar < 130 {
        5280 + (b - 80) * 18 + ripple
    } else {
        6180 - (b - 130) * 14 + ripple
    }
}
