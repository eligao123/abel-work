use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use quant_core::{
    backtest_ma60_single, canonical_f64_bits, compute_commission_hao, compute_ma, det_exp, det_ln,
    det_pow, encode_mkb_v1, evaluate_ma60_defense, hao_to_yuan, max_affordable_lots, neumaier_sum,
    price_to_hao, rate_to_ppb, run_sandboxed_strategy, validate_dataset_id, yuan_to_hao,
    Ma60BacktestParams, MkbDatasetInput, MkbFreq, MkbLayout, QuantEngineError, QuantVault,
    SymbolEntry, TradeSide, MAX_EQUITY_POINTS, MKB_HEADER_BYTES,
};

struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let id = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "mars_quant_test_{tag}_{}_{}",
            std::process::id(),
            id
        ));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).expect("create temp dir");
        Self { path }
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

fn build_single_symbol_mkb(
    symbol: &str,
    closes: &[f32],
    layout: MkbLayout,
    start_idx: u32,
    end_idx: u32,
    suspended: &[usize],
) -> Vec<u8> {
    let n = closes.len();
    let mask_bytes = n.div_ceil(8);
    let mut valid_mask = vec![0u8; mask_bytes];
    for i in 0..n {
        if !suspended.contains(&i) {
            valid_mask[i >> 3] |= 1u8 << (i & 7);
        }
    }
    let timestamps: Vec<i64> = (0..n).map(|i| 1_700_000_000 + (i as i64) * 86_400).collect();
    let volume = vec![1_000_000.0_f64; n];
    let amount: Vec<f64> = closes.iter().map(|&c| 1_000_000.0 * (c as f64)).collect();
    encode_mkb_v1(&MkbDatasetInput {
        freq: MkbFreq::Daily,
        layout,
        flags: 0,
        symbols: vec![SymbolEntry {
            symbol: symbol.into(),
            start_idx,
            end_idx,
        }],
        timestamps,
        valid_mask,
        open: closes.to_vec(),
        high: closes.iter().map(|&c| c + 0.05).collect(),
        low: closes.iter().map(|&c| (c - 0.05).max(0.01)).collect(),
        close: closes.to_vec(),
        volume,
        amount,
    })
    .expect("encode mkb")
}

#[test]
fn neumaier_ma_and_libm_primitives_are_exact_and_drift_free() {
    // Large offset + tiny perturbation exposes naive sliding-window sum drift.
    let mut series = Vec::with_capacity(120);
    for i in 0..120 {
        if i % 2 == 0 {
            series.push(1.0e9 + 0.25);
        } else {
            series.push(1.0e9 + 0.75);
        }
    }
    let ma = compute_ma(&series, 4).expect("compute ma");
    assert!(ma[0].is_nan() && ma[1].is_nan() && ma[2].is_nan());
    for &v in &ma[3..] {
        assert_eq!(v, 1.0e9 + 0.5);
    }

    assert_eq!(neumaier_sum(&[1.0, 1.0e16, -1.0e16, 2.0]), 3.0);
    assert_eq!(canonical_f64_bits(-0.0), canonical_f64_bits(0.0));
    assert_eq!(det_exp(det_ln(2.5)).to_bits(), det_pow(2.5, 1.0).to_bits());

    assert!(matches!(
        compute_ma(&[1.0, 2.0], 0),
        Err(QuantEngineError::InvalidArgument(_))
    ));
    assert!(matches!(
        compute_ma(&[1.0, f64::NAN], 2),
        Err(QuantEngineError::InvalidArgument(_))
    ));
    assert!(matches!(
        compute_ma(&[1.0, f64::INFINITY], 2),
        Err(QuantEngineError::InvalidArgument(_))
    ));
}

#[test]
fn fixed_point_lot_sizing_and_min_fee_boundaries_never_drift() {
    // Price = 3.3300 yuan (33_300 hao), lot_size = 100 -> 1 lot notional = 3_330_000 hao (333.0000 yuan)
    // Commission rate = 0.00025 (250_000 ppb), min_fee = 5.0000 yuan (50_000 hao).
    // Exact 1-lot cost = 333.0000 + 5.0000 = 338.0000 yuan (3_380_000 hao).
    let price_hao = price_to_hao(3.33).unwrap();
    let rate_ppb = rate_to_ppb(0.00025).unwrap();
    let min_fee_hao = yuan_to_hao(5.0).unwrap();

    assert_eq!(
        compute_commission_hao(price_hao * 100, rate_ppb, min_fee_hao).unwrap(),
        50_000
    );
    // Exact cash buys 1 lot; 1 hao (0.0001 yuan) less buys 0 lots.
    assert_eq!(
        max_affordable_lots(3_380_000, price_hao, 100, rate_ppb, min_fee_hao).unwrap(),
        1
    );
    assert_eq!(
        max_affordable_lots(3_379_999, price_hao, 100, rate_ppb, min_fee_hao).unwrap(),
        0
    );

    // Above 20,000 yuan threshold, proportional commission exceeds 5 yuan min fee.
    // 100 lots at 3.33 = 33,300 yuan = 333_000_000 hao; 0.025% = 8.3250 yuan = 83_250 hao.
    let notional_100_lots = price_hao * 10_000;
    let fee_100_lots = compute_commission_hao(notional_100_lots, rate_ppb, min_fee_hao).unwrap();
    assert_eq!(fee_100_lots, 83_250);
    let exact_100_lots_cost = notional_100_lots + fee_100_lots;
    assert_eq!(
        max_affordable_lots(exact_100_lots_cost, price_hao, 100, rate_ppb, min_fee_hao).unwrap(),
        100
    );
    assert_eq!(
        max_affordable_lots(exact_100_lots_cost - 1, price_hao, 100, rate_ppb, min_fee_hao)
            .unwrap(),
        99
    );

    // End-to-end backtest verification at exact 1-lot critical boundary (price = 10.00, 1 lot = 1000 + 5 = 1005 yuan).
    let dir = TempDir::new("boundary_lot");
    let mut closes = vec![9.0_f32; 59];
    closes.push(10.0_f32); // bar 59: close 10.0 > MA60 (~9.0167) -> BUY trigger
    let bytes = build_single_symbol_mkb("TEST.SH", &closes, MkbLayout::SymbolMajor, 0, 60, &[]);
    fs::write(dir.path().join("lot_edge.mkb"), &bytes).unwrap();
    let vault = QuantVault::open(dir.path()).unwrap();

    let exact_res = vault
        .run_ma60_backtest(
            "lot_edge",
            &Ma60BacktestParams {
                symbol: "TEST.SH".into(),
                initial_cash_yuan: 1005.0,
                commission_rate: 0.00025,
                min_fee_yuan: 5.0,
                lot_size: 100,
                ma_window: 60,
            },
        )
        .unwrap();
    assert_eq!(exact_res.trade_count, 1);
    assert_eq!(exact_res.trades[0].side, TradeSide::Buy);
    assert_eq!(exact_res.trades[0].shares, 100);
    assert_eq!(exact_res.trades[0].commission_hao, 50_000);
    assert_eq!(exact_res.final_cash_hao, 0);

    let short_by_one_hao = vault
        .run_ma60_backtest(
            "lot_edge",
            &Ma60BacktestParams {
                symbol: "TEST.SH".into(),
                initial_cash_yuan: hao_to_yuan(10_049_999),
                commission_rate: 0.00025,
                min_fee_yuan: 5.0,
                lot_size: 100,
                ma_window: 60,
            },
        )
        .unwrap();
    assert_eq!(short_by_one_hao.trade_count, 0);
    assert_eq!(short_by_one_hao.final_shares, 0);
}

#[test]
fn evaluate_ma60_defense_validates_inputs_and_outputs() {
    assert!(matches!(
        evaluate_ma60_defense(&vec![10.0; 59], 0.00025, 5.0),
        Err(QuantEngineError::InsufficientData {
            required: 60,
            actual: 59
        })
    ));
    assert!(matches!(
        evaluate_ma60_defense(&vec![10.0; 60], -0.001, 5.0),
        Err(QuantEngineError::InvalidArgument(_))
    ));

    let mut closes = vec![10.0; 59];
    closes.push(11.0);
    let eval = evaluate_ma60_defense(&closes, 0.00025, 5.0).unwrap();
    assert!(eval.above_ma60);
    assert!(eval.deviation_pct > 9.0);
    assert_eq!(eval.min_efficient_order_yuan, 20_000.0);
}

#[test]
fn mkb_roundtrip_layouts_pit_valid_mask_and_cache_eviction() {
    let dir = TempDir::new("roundtrip");

    // 2 symbols x 80 bars, test both SymbolMajor and TimeMajor round-trip parity.
    let num_bars = 80usize;
    let timestamps: Vec<i64> = (0..num_bars)
        .map(|i| 1_710_000_000 + (i as i64) * 86_400)
        .collect();
    let s0_closes: Vec<f32> = (0..num_bars)
        .map(|i| if i < 60 { 4.0 } else { 4.5 })
        .collect();
    let s1_closes: Vec<f32> = (0..num_bars)
        .map(|i| if i < 65 { 5.0 } else { 5.8 })
        .collect();

    // SymbolMajor
    let total_cells = 2 * num_bars;
    let mut mask_sm = vec![0u8; total_cells.div_ceil(8)];
    let mut close_sm = vec![0.0_f32; total_cells];
    for b in 0..num_bars {
        // Suspend symbol 0 on bar 60 so first BUY shifts to bar 61.
        if b != 60 {
            let c0 = b;
            mask_sm[c0 >> 3] |= 1u8 << (c0 & 7);
        }
        close_sm[b] = s0_closes[b];

        let c1 = num_bars + b;
        mask_sm[c1 >> 3] |= 1u8 << (c1 & 7);
        close_sm[c1] = s1_closes[b];
    }

    let sm_bytes = encode_mkb_v1(&MkbDatasetInput {
        freq: MkbFreq::Daily,
        layout: MkbLayout::SymbolMajor,
        flags: 7,
        symbols: vec![
            SymbolEntry {
                symbol: "AAA.SH".into(),
                start_idx: 0,
                end_idx: num_bars as u32,
            },
            SymbolEntry {
                symbol: "BBB.SH".into(),
                start_idx: 10,
                end_idx: 75,
            },
        ],
        timestamps: timestamps.clone(),
        valid_mask: mask_sm,
        open: close_sm.clone(),
        high: close_sm.clone(),
        low: close_sm.clone(),
        close: close_sm,
        volume: vec![1000.0; total_cells],
        amount: vec![5000.0; total_cells],
    })
    .unwrap();

    // TimeMajor representing the exact same data
    let mut mask_tm = vec![0u8; total_cells.div_ceil(8)];
    let mut close_tm = vec![0.0_f32; total_cells];
    for b in 0..num_bars {
        let c0 = b * 2;
        if b != 60 {
            mask_tm[c0 >> 3] |= 1u8 << (c0 & 7);
        }
        close_tm[c0] = s0_closes[b];

        let c1 = b * 2 + 1;
        mask_tm[c1 >> 3] |= 1u8 << (c1 & 7);
        close_tm[c1] = s1_closes[b];
    }
    let tm_bytes = encode_mkb_v1(&MkbDatasetInput {
        freq: MkbFreq::Daily,
        layout: MkbLayout::TimeMajor,
        flags: 7,
        symbols: vec![
            SymbolEntry {
                symbol: "AAA.SH".into(),
                start_idx: 0,
                end_idx: num_bars as u32,
            },
            SymbolEntry {
                symbol: "BBB.SH".into(),
                start_idx: 10,
                end_idx: 75,
            },
        ],
        timestamps,
        valid_mask: mask_tm,
        open: close_tm.clone(),
        high: close_tm.clone(),
        low: close_tm.clone(),
        close: close_tm,
        volume: vec![1000.0; total_cells],
        amount: vec![5000.0; total_cells],
    })
    .unwrap();

    fs::write(dir.path().join("sm.mkb"), &sm_bytes).unwrap();
    fs::write(dir.path().join("tm.mkb"), &tm_bytes).unwrap();

    let vault = QuantVault::open(dir.path()).unwrap();
    let sm_summary = vault.verify_and_register("sm").unwrap();
    assert_eq!(sm_summary.num_symbols, 2);
    assert_eq!(sm_summary.num_bars, 80);
    assert!(vault.is_cached("sm"));

    let sm_bt = vault
        .run_ma60_backtest("sm", &Ma60BacktestParams::a_share_default("AAA.SH"))
        .unwrap();
    let tm_bt = vault
        .run_ma60_backtest("tm", &Ma60BacktestParams::a_share_default("AAA.SH"))
        .unwrap();

    // Suspended bar 60 must be skipped, so BUY happens on bar 61 and both layouts match bit-for-bit!
    assert_eq!(sm_bt.skipped_invalid_bars, 1);
    assert_eq!(sm_bt.trades[0].bar_index, 61);
    assert_eq!(sm_bt.parity_sha256, tm_bt.parity_sha256);

    // PIT window [10, 75) on BBB.SH evaluates exactly 65 bars (not 80).
    let bbb_bt = vault
        .run_ma60_backtest("tm", &Ma60BacktestParams::a_share_default("BBB.SH"))
        .unwrap();
    assert_eq!(bbb_bt.bars_evaluated, 65);
    assert!(bbb_bt.trades.iter().all(|t| t.bar_index >= 10 && t.bar_index < 75));

    // Single-slot eviction releases resident dataset.
    assert!(vault.is_cached("tm"));
    vault.evict_cache();
    assert!(!vault.is_cached("tm"));
}

#[test]
fn mkb_redteam_rejects_bad_magic_crc_tamper_overflow_and_path_traversal() {
    let dir = TempDir::new("mkb_redteam");
    let valid_bytes = build_single_symbol_mkb("510300.SH", &vec![4.0; 70], MkbLayout::SymbolMajor, 0, 70, &[]);

    // 1. Bad magic
    let mut bad_magic = valid_bytes.clone();
    bad_magic[0..4].copy_from_slice(b"NOPE");
    fs::write(dir.path().join("bad_magic.mkb"), &bad_magic).unwrap();

    // 2. CRC32 payload tamper (flip 1 bit in payload)
    let mut bad_crc = valid_bytes.clone();
    bad_crc[MKB_HEADER_BYTES + 5] ^= 0x01;
    fs::write(dir.path().join("bad_crc.mkb"), &bad_crc).unwrap();

    // 3. Oversized / integer-overflowing header (num_symbols = u32::MAX, num_bars = u32::MAX)
    let mut overflow_hdr = vec![0u8; MKB_HEADER_BYTES];
    overflow_hdr[0..4].copy_from_slice(b"MKB1");
    overflow_hdr[4..6].copy_from_slice(&1u16.to_le_bytes());
    overflow_hdr[8..12].copy_from_slice(&u32::MAX.to_le_bytes());
    overflow_hdr[12..16].copy_from_slice(&u32::MAX.to_le_bytes());
    fs::write(dir.path().join("overflow_hdr.mkb"), &overflow_hdr).unwrap();

    // 4. Header declaring > 256MB without overflowing u64
    let mut huge_hdr = vec![0u8; MKB_HEADER_BYTES];
    huge_hdr[0..4].copy_from_slice(b"MKB1");
    huge_hdr[4..6].copy_from_slice(&1u16.to_le_bytes());
    huge_hdr[8..12].copy_from_slice(&1_000u32.to_le_bytes());
    huge_hdr[12..16].copy_from_slice(&20_000u32.to_le_bytes()); // 20M cells * 32B = 640MB > 256MB
    fs::write(dir.path().join("huge_hdr.mkb"), &huge_hdr).unwrap();

    // 5. Symlink escape pointing outside vault root
    let outside_dir = TempDir::new("outside_secret");
    let outside_file = outside_dir.path().join("secret.mkb");
    fs::write(&outside_file, &valid_bytes).unwrap();
    #[cfg(unix)]
    std::os::unix::fs::symlink(&outside_file, dir.path().join("escape_link.mkb")).unwrap();

    let vault = QuantVault::open(dir.path()).unwrap();

    assert!(matches!(
        vault.verify_and_register("bad_magic"),
        Err(QuantEngineError::CorruptMkbHeader(_))
    ));
    assert!(matches!(
        vault.verify_and_register("bad_crc"),
        Err(QuantEngineError::Crc32Mismatch { .. })
    ));
    assert!(matches!(
        vault.verify_and_register("overflow_hdr"),
        Err(QuantEngineError::CorruptMkbHeader(_))
    ));
    assert!(matches!(
        vault.verify_and_register("huge_hdr"),
        Err(QuantEngineError::FileTooLarge { .. })
    ));

    // Path traversal dataset IDs must be rejected immediately.
    for bad_id in ["../secret", "..\\secret", "/etc/passwd", "a/b", "a.mkb", "", "a b"] {
        assert!(
            matches!(
                validate_dataset_id(bad_id),
                Err(QuantEngineError::InvalidDatasetId(_))
            ),
            "expected InvalidDatasetId for {bad_id:?}"
        );
        assert!(matches!(
            vault.verify_and_register(bad_id),
            Err(QuantEngineError::InvalidDatasetId(_))
        ));
    }

    #[cfg(unix)]
    assert!(matches!(
        vault.verify_and_register("escape_link"),
        Err(QuantEngineError::PathTraversalDenied)
    ));
}

#[test]
fn equity_curve_downsamples_to_500_and_parity_sha256_is_stable() {
    let dir = TempDir::new("downsample_parity");
    let closes: Vec<f32> = (0..750)
        .map(|i| 4.0 + ((i % 90) as f32 - 45.0) * 0.015)
        .collect();
    let bytes = build_single_symbol_mkb("LONG.SH", &closes, MkbLayout::SymbolMajor, 0, 750, &[]);
    fs::write(dir.path().join("long_ds.mkb"), &bytes).unwrap();

    let vault = QuantVault::open(dir.path()).unwrap();
    let params = Ma60BacktestParams::a_share_default("LONG.SH");
    let r1 = vault.run_ma60_backtest("long_ds", &params).unwrap();
    vault.evict_cache();
    let r2 = vault.run_ma60_backtest("long_ds", &params).unwrap();

    assert_eq!(r1.equity_curve.len(), MAX_EQUITY_POINTS);
    assert_eq!(r1.equity_curve.first().unwrap().bar_index, 0);
    assert_eq!(r1.equity_curve.last().unwrap().bar_index, 749);
    assert_eq!(r1.parity_sha256.len(), 64);
    assert_eq!(r1.parity_sha256, r2.parity_sha256);

    // Direct core call produces identical digest.
    let loaded = vault.load_dataset("long_ds").unwrap();
    let r3 = backtest_ma60_single(&loaded, &params).unwrap();
    assert_eq!(r1.parity_sha256, r3.parity_sha256);
}

#[test]
fn rhai_sandbox_executes_normal_ma60_script_deterministically() {
    let mut closes = vec![3.8; 60];
    closes.extend(vec![4.2; 10]);

    let ok1 = run_sandboxed_strategy(&closes, "last_close() > ma(60)", 10_000).unwrap();
    let ok2 = run_sandboxed_strategy(&closes, "last_close() > ma(60)", 10_000).unwrap();
    assert_eq!(ok1.signal, 1.0);
    assert!(ok1.signal_active);
    assert!(ok1.ops_used > 0);
    assert_eq!(ok1.parity_sha256.len(), 64);
    assert_eq!(ok1.parity_sha256, ok2.parity_sha256);

    let count_res = run_sandboxed_strategy(&closes, "bar_count()", 10_000).unwrap();
    assert_eq!(count_res.signal, 70.0);
}

#[test]
fn rhai_sandbox_redteam_blocks_infinite_loops_with_op_limit_exceeded() {
    let closes = vec![4.0; 65];

    let loop_err = run_sandboxed_strategy(&closes, "loop {}", u64::MAX).unwrap_err();
    assert!(matches!(
        loop_err,
        QuantEngineError::OpLimitExceeded { limit: 500_000 }
    ));

    let tight_loop =
        run_sandboxed_strategy(&closes, "let x = 0; while x < 5000 { x += 1; } x", 200)
            .unwrap_err();
    assert!(matches!(
        tight_loop,
        QuantEngineError::OpLimitExceeded { limit: 200 }
    ));
}

#[test]
fn rhai_sandbox_redteam_blocks_string_array_and_stack_inflation() {
    let closes = vec![4.0; 65];

    // String explosion blocked by max_string_size (4096 bytes).
    let str_bomb = r#"
        let s = "0123456789abcdef";
        for i in 0..16 {
            s = s + s;
        }
        1
    "#;
    let str_err = run_sandboxed_strategy(&closes, str_bomb, 100_000).unwrap_err();
    assert!(
        matches!(str_err, QuantEngineError::SandboxResourceLimit(_)),
        "expected SandboxResourceLimit for string bomb, got {str_err:?}"
    );

    // Array explosion blocked by max_array_size (10_000).
    let arr_bomb = r#"
        let a = [];
        for i in 0..15000 {
            a.push(i);
        }
        1
    "#;
    let arr_err = run_sandboxed_strategy(&closes, arr_bomb, 500_000).unwrap_err();
    assert!(
        matches!(arr_err, QuantEngineError::SandboxResourceLimit(_)),
        "expected SandboxResourceLimit for array bomb, got {arr_err:?}"
    );

    // Call depth explosion blocked by max_call_levels (16).
    let rec_bomb = r#"
        fn dive(n) { dive(n + 1) }
        dive(0)
    "#;
    let rec_err = run_sandboxed_strategy(&closes, rec_bomb, 100_000).unwrap_err();
    assert!(
        matches!(rec_err, QuantEngineError::SandboxResourceLimit(_)),
        "expected SandboxResourceLimit for recursion bomb, got {rec_err:?}"
    );
}

#[test]
fn rhai_sandbox_redteam_denies_eval_unauthorized_calls_and_syntax_errors() {
    let closes = vec![4.0; 65];

    let eval_err = run_sandboxed_strategy(&closes, r#"eval("1 + 1")"#, 10_000).unwrap_err();
    assert!(
        matches!(
            eval_err,
            QuantEngineError::SandboxSyntaxError(_) | QuantEngineError::SandboxRuntimeError(_)
        ),
        "expected eval to be rejected fail-closed, got {eval_err:?}"
    );

    let print_err = run_sandboxed_strategy(&closes, r#"print("leak"); 1"#, 10_000).unwrap_err();
    assert!(matches!(
        print_err,
        QuantEngineError::SandboxSyntaxError(_) | QuantEngineError::SandboxRuntimeError(_)
    ));

    let import_err = run_sandboxed_strategy(&closes, r#"import "os"; 1"#, 10_000).unwrap_err();
    assert!(matches!(
        import_err,
        QuantEngineError::SandboxSyntaxError(_) | QuantEngineError::SandboxRuntimeError(_)
    ));

    let syn_err = run_sandboxed_strategy(&closes, "if (", 10_000).unwrap_err();
    assert!(matches!(syn_err, QuantEngineError::SandboxSyntaxError(_)));

    let oob_err = run_sandboxed_strategy(&closes, "ma(999)", 10_000).unwrap_err();
    assert!(matches!(oob_err, QuantEngineError::SandboxRuntimeError(_)));
}

#[test]
fn vault_run_rhai_on_dataset_respects_pit_and_valid_mask() {
    let dir = TempDir::new("vault_rhai");
    let mut closes = vec![3.5_f32; 80];
    for c in &mut closes[60..80] {
        *c = 4.2_f32;
    }
    // PIT window [5, 75) with 2 suspended bars => 68 valid bars.
    let bytes = build_single_symbol_mkb("510300.SH", &closes, MkbLayout::SymbolMajor, 5, 75, &[10, 40]);
    fs::write(dir.path().join("etf_pit.mkb"), &bytes).unwrap();

    let vault = QuantVault::open(dir.path()).unwrap();
    let count_res = vault
        .run_rhai_on_dataset("etf_pit", "510300.SH", "bar_count()", 10_000)
        .unwrap();
    assert_eq!(count_res.signal, 68.0);

    let sig_res = vault
        .run_rhai_on_dataset("etf_pit", "510300.SH", "last_close() > ma(60)", 10_000)
        .unwrap();
    assert!(sig_res.signal_active);
    assert_eq!(sig_res.signal, 1.0);
    assert_eq!(sig_res.parity_sha256.len(), 64);
}
