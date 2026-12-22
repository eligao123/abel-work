use std::fs;
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};

struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let id = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "mars_quant_cli_test_{tag}_{}_{}",
            std::process::id(),
            id
        ));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).expect("create temp dir");
        Self { path }
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

#[test]
fn cli_gen_fixture_and_verify_produce_reproducible_golden_parity_json() {
    let dir = TempDir::new("e2e");
    let mkb_path = dir.path.join("golden_ma60.mkb");
    let script_path = dir.path.join("ma60.rhai");
    let bin = env!("CARGO_BIN_EXE_quant-cli");

    let gen_out = Command::new(bin)
        .args([
            "gen-fixture",
            "--out-mkb",
            mkb_path.to_str().unwrap(),
            "--out-script",
            script_path.to_str().unwrap(),
        ])
        .output()
        .expect("run gen-fixture");
    assert!(
        gen_out.status.success(),
        "gen-fixture failed: {}",
        String::from_utf8_lossy(&gen_out.stderr)
    );
    assert!(mkb_path.is_file());
    assert!(script_path.is_file());

    let run_verify = || {
        let out = Command::new(bin)
            .args([
                "verify",
                "--vault-dir",
                dir.path.to_str().unwrap(),
                "--dataset",
                "golden_ma60",
                "--symbol",
                "510300.SH",
                "--script",
                script_path.to_str().unwrap(),
            ])
            .output()
            .expect("run verify");
        assert!(
            out.status.success(),
            "verify failed: {}",
            String::from_utf8_lossy(&out.stderr)
        );
        let json: serde_json::Value =
            serde_json::from_slice(&out.stdout).expect("parse verify JSON output");
        json
    };

    let report1 = run_verify();
    let report2 = run_verify();

    let digest1 = report1["parity_sha256"].as_str().expect("parity_sha256");
    let digest2 = report2["parity_sha256"].as_str().expect("parity_sha256");
    assert_eq!(digest1.len(), 64);
    assert!(digest1.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')));
    assert_eq!(digest1, digest2);

    let sb_digest1 = report1["sandbox_parity_sha256"]
        .as_str()
        .expect("sandbox_parity_sha256");
    let sb_digest2 = report2["sandbox_parity_sha256"]
        .as_str()
        .expect("sandbox_parity_sha256");
    assert_eq!(sb_digest1.len(), 64);
    assert_eq!(sb_digest1, sb_digest2);

    assert_eq!(report1["dataset"]["num_bars"].as_u64(), Some(180));
    assert_eq!(report1["dataset"]["num_symbols"].as_u64(), Some(2));
    assert_eq!(report1["backtest"]["bars_evaluated"].as_u64(), Some(177));
    assert_eq!(report1["backtest"]["skipped_invalid_bars"].as_u64(), Some(3));
    assert!(report1["backtest"]["trade_count"].as_u64().unwrap() >= 2);
    assert_eq!(report1["sandbox"]["signal_active"].as_bool(), Some(true));
}

#[test]
fn cli_pack_builds_verified_mkb_without_tmp_leftover_and_passes_verify() {
    let dir = TempDir::new("pack_e2e");
    let csv_path = dir.path.join("fixed_etf.csv");
    let mkb_path = dir.path.join("packed_etf.mkb");
    let tmp_path = dir.path.join("packed_etf.mkb.tmp");
    let script_path = dir.path.join("ma60.rhai");
    let bin = env!("CARGO_BIN_EXE_quant-cli");

    // 80 daily bars for 510300.SH with 1 suspended bar (bar 30) and a clear uptrend after bar 60.
    let mut csv = String::from("ts,symbol,open,high,low,close,volume,valid_mask\n");
    let base_ts: i64 = 1_735_776_000;
    for i in 0..80i64 {
        let ts = base_ts + i * 86_400;
        if i == 30 {
            csv.push_str(&format!("{ts},510300.SH,0,0,0,0,0,0\n"));
        } else {
            let close = if i < 60 { 38000 } else { 41500 + (i - 60) * 100 };
            let open = close - 50;
            let high = close + 120;
            let low = close - 150;
            let vol = 1_000_000 + i * 1000;
            csv.push_str(&format!(
                "{ts},510300.SH,{open},{high},{low},{close},{vol},1\n"
            ));
        }
    }
    fs::write(&csv_path, &csv).expect("write csv");
    fs::write(&script_path, "last_close() > ma(60)\n").expect("write rhai script");

    let pack_out = Command::new(bin)
        .args([
            "pack",
            "-i",
            csv_path.to_str().unwrap(),
            "-o",
            mkb_path.to_str().unwrap(),
        ])
        .output()
        .expect("run pack");
    assert!(
        pack_out.status.success(),
        "pack failed: {}",
        String::from_utf8_lossy(&pack_out.stderr)
    );
    let stdout_str = String::from_utf8(pack_out.stdout).expect("utf8 stdout");
    assert_eq!(
        stdout_str.trim().lines().count(),
        1,
        "pack must output single-line JSON, got: {stdout_str}"
    );
    let pack_json: serde_json::Value =
        serde_json::from_str(stdout_str.trim()).expect("parse pack json");
    assert_eq!(pack_json["status"].as_str(), Some("ok"));
    assert_eq!(pack_json["bars"].as_u64(), Some(80));
    assert_eq!(pack_json["output"].as_str(), mkb_path.to_str());
    assert!(mkb_path.is_file());
    assert!(!tmp_path.exists(), "no .tmp file may remain after pack");

    // Verify directly via quant-core QuantVault.
    let vault = quant_core::QuantVault::open(&dir.path).expect("open vault");
    let summary = vault.verify_and_register("packed_etf").expect("verify mkb");
    assert_eq!(summary.num_symbols, 1);
    assert_eq!(summary.num_bars, 80);
    assert_eq!(summary.symbols, vec!["510300.SH"]);

    // Verify end-to-end via `quant-cli verify`.
    let verify_out = Command::new(bin)
        .args([
            "verify",
            "--vault-dir",
            dir.path.to_str().unwrap(),
            "--dataset",
            "packed_etf",
            "--symbol",
            "510300.SH",
            "--script",
            script_path.to_str().unwrap(),
        ])
        .output()
        .expect("run verify");
    assert!(
        verify_out.status.success(),
        "verify failed: {}",
        String::from_utf8_lossy(&verify_out.stderr)
    );
    let verify_json: serde_json::Value =
        serde_json::from_slice(&verify_out.stdout).expect("parse verify json");
    assert_eq!(verify_json["backtest"]["bars_evaluated"].as_u64(), Some(79));
    assert_eq!(
        verify_json["backtest"]["skipped_invalid_bars"].as_u64(),
        Some(1)
    );
    assert_eq!(
        verify_json["parity_sha256"].as_str().map(str::len),
        Some(64)
    );
    assert_eq!(
        verify_json["sandbox_parity_sha256"].as_str().map(str::len),
        Some(64)
    );
    assert_eq!(verify_json["sandbox"]["signal_active"].as_bool(), Some(true));

    // Failing pack must also leave zero .tmp artifacts behind.
    let bad_csv = dir.path.join("bad.csv");
    let bad_mkb = dir.path.join("bad.mkb");
    fs::write(
        &bad_csv,
        "ts,symbol,open,high,low,close,volume,valid_mask\n1700000000,510300.SH,3.85,3.90,3.80,3.88,100,1\n",
    )
    .expect("write bad csv");
    let bad_out = Command::new(bin)
        .args([
            "pack",
            "--input",
            bad_csv.to_str().unwrap(),
            "--output",
            bad_mkb.to_str().unwrap(),
        ])
        .output()
        .expect("run bad pack");
    assert!(!bad_out.status.success());
    assert!(!bad_mkb.exists());
    assert!(!dir.path.join("bad.mkb.tmp").exists());
}
