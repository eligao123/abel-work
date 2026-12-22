#![forbid(unsafe_code)]

pub mod backtest;
pub mod error;
pub mod math;
pub mod sandbox;
pub mod vault;

pub use backtest::{
    backtest_ma60_single, compute_ma, evaluate_ma60_defense, BacktestResult, CanonicalDigest,
    EquityPoint, Ma60BacktestParams, Ma60DefenseEvaluation, TradeRecord, TradeSide,
    MAX_EQUITY_POINTS,
};
pub use error::QuantEngineError;
pub use math::{
    canonical_f64_bits, compute_commission_hao, det_exp, det_fabs, det_ln, det_pow, det_round,
    det_sqrt, hao_to_yuan, max_affordable_lots, neumaier_sum, price_to_hao, rate_to_ppb,
    yuan_to_hao, HAO_SCALE, HAO_SCALE_F64, RATE_SCALE,
};
pub use sandbox::{run_sandboxed_strategy, SandboxResult, MAX_SANDBOX_OPS};
pub use vault::{
    encode_mkb_v1, validate_dataset_id, DatasetSummary, LoadedDataset, MkbDatasetInput, MkbFreq,
    MkbLayout, QuantVault, SymbolEntry, MAX_VAULT_FILE_BYTES, MKB_HEADER_BYTES, MKB_MAGIC,
    MKB_VERSION, SYMBOL_SLOT_BYTES,
};
