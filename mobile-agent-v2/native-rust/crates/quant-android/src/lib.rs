use std::sync::Arc;

use quant_core::{
    BacktestResult, DatasetSummary, EquityPoint, Ma60BacktestParams, Ma60DefenseEvaluation,
    MkbFreq, MkbLayout, QuantEngineError, SandboxResult, TradeRecord, TradeSide,
};

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum NativeQuantError {
    #[error("invalid argument: {detail}")]
    InvalidArgument { detail: String },
    #[error("invalid dataset id: {detail}")]
    InvalidDatasetId { detail: String },
    #[error("path traversal denied")]
    PathTraversalDenied,
    #[error("io error: {detail}")]
    IoError { detail: String },
    #[error("file too large: {actual} > {max}")]
    FileTooLarge { actual: u64, max: u64 },
    #[error("corrupt mkb file: {detail}")]
    CorruptMkbHeader { detail: String },
    #[error("crc32 mismatch: expected {expected}, actual {actual}")]
    Crc32Mismatch { expected: u32, actual: u32 },
    #[error("symbol not found: {symbol}")]
    SymbolNotFound { symbol: String },
    #[error("insufficient data: required {required}, actual {actual}")]
    InsufficientData { required: u64, actual: u64 },
    #[error("sandbox op limit exceeded: {limit}")]
    OpLimitExceeded { limit: u64 },
    #[error("sandbox syntax error: {detail}")]
    SandboxSyntaxError { detail: String },
    #[error("sandbox resource limit: {detail}")]
    SandboxResourceLimit { detail: String },
    #[error("sandbox runtime error: {detail}")]
    SandboxRuntimeError { detail: String },
    #[error("numeric overflow: {detail}")]
    NumericOverflow { detail: String },
    #[error("internal cache lock poisoned")]
    LockPoisoned,
}

impl From<QuantEngineError> for NativeQuantError {
    fn from(err: QuantEngineError) -> Self {
        match err {
            QuantEngineError::InvalidArgument(detail) => Self::InvalidArgument { detail },
            QuantEngineError::InvalidDatasetId(detail) => Self::InvalidDatasetId { detail },
            QuantEngineError::PathTraversalDenied => Self::PathTraversalDenied,
            QuantEngineError::IoError(detail) => Self::IoError { detail },
            QuantEngineError::FileTooLarge { actual, max } => Self::FileTooLarge { actual, max },
            QuantEngineError::CorruptMkbHeader(detail) => Self::CorruptMkbHeader { detail },
            QuantEngineError::Crc32Mismatch { expected, actual } => {
                Self::Crc32Mismatch { expected, actual }
            }
            QuantEngineError::SymbolNotFound(symbol) => Self::SymbolNotFound { symbol },
            QuantEngineError::InsufficientData { required, actual } => Self::InsufficientData {
                required: required as u64,
                actual: actual as u64,
            },
            QuantEngineError::OpLimitExceeded { limit } => Self::OpLimitExceeded { limit },
            QuantEngineError::SandboxSyntaxError(detail) => Self::SandboxSyntaxError { detail },
            QuantEngineError::SandboxResourceLimit(detail) => {
                Self::SandboxResourceLimit { detail }
            }
            QuantEngineError::SandboxRuntimeError(detail) => {
                Self::SandboxRuntimeError { detail }
            }
            QuantEngineError::NumericOverflow(detail) => Self::NumericOverflow { detail },
            QuantEngineError::LockPoisoned => Self::LockPoisoned,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum MkbFreqDto {
    Daily,
    FiveMin,
}

impl From<MkbFreq> for MkbFreqDto {
    fn from(value: MkbFreq) -> Self {
        match value {
            MkbFreq::Daily => Self::Daily,
            MkbFreq::FiveMin => Self::FiveMin,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum MkbLayoutDto {
    SymbolMajor,
    TimeMajor,
}

impl From<MkbLayout> for MkbLayoutDto {
    fn from(value: MkbLayout) -> Self {
        match value {
            MkbLayout::SymbolMajor => Self::SymbolMajor,
            MkbLayout::TimeMajor => Self::TimeMajor,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TradeSideDto {
    Buy,
    Sell,
}

impl From<TradeSide> for TradeSideDto {
    fn from(value: TradeSide) -> Self {
        match value {
            TradeSide::Buy => Self::Buy,
            TradeSide::Sell => Self::Sell,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DatasetSummaryDto {
    pub dataset_id: String,
    pub freq: MkbFreqDto,
    pub layout: MkbLayoutDto,
    pub num_symbols: u32,
    pub num_bars: u32,
    pub flags: u32,
    pub payload_crc32: u32,
    pub file_bytes: u64,
    pub symbols: Vec<String>,
}

impl From<DatasetSummary> for DatasetSummaryDto {
    fn from(s: DatasetSummary) -> Self {
        Self {
            dataset_id: s.dataset_id,
            freq: s.freq.into(),
            layout: s.layout.into(),
            num_symbols: s.num_symbols,
            num_bars: s.num_bars,
            flags: s.flags,
            payload_crc32: s.payload_crc32,
            file_bytes: s.file_bytes,
            symbols: s.symbols,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Ma60DefenseDto {
    pub latest_close: f64,
    pub latest_ma60: f64,
    pub above_ma60: bool,
    pub deviation_pct: f64,
    pub min_efficient_order_yuan: f64,
}

impl From<Ma60DefenseEvaluation> for Ma60DefenseDto {
    fn from(e: Ma60DefenseEvaluation) -> Self {
        Self {
            latest_close: e.latest_close,
            latest_ma60: e.latest_ma60,
            above_ma60: e.above_ma60,
            deviation_pct: e.deviation_pct,
            min_efficient_order_yuan: e.min_efficient_order_yuan,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TradeRecordDto {
    pub bar_index: u32,
    pub timestamp: i64,
    pub side: TradeSideDto,
    pub shares: u64,
    pub price_hao: i64,
    pub notional_hao: i64,
    pub commission_hao: i64,
}

impl From<TradeRecord> for TradeRecordDto {
    fn from(t: TradeRecord) -> Self {
        Self {
            bar_index: t.bar_index,
            timestamp: t.timestamp,
            side: t.side.into(),
            shares: t.shares,
            price_hao: t.price_hao,
            notional_hao: t.notional_hao,
            commission_hao: t.commission_hao,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct EquityPointDto {
    pub bar_index: u32,
    pub timestamp: i64,
    pub equity_hao: i64,
    pub equity_yuan: f64,
}

impl From<EquityPoint> for EquityPointDto {
    fn from(p: EquityPoint) -> Self {
        Self {
            bar_index: p.bar_index,
            timestamp: p.timestamp,
            equity_hao: p.equity_hao,
            equity_yuan: p.equity_yuan,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct BacktestResultDto {
    pub symbol: String,
    pub bars_evaluated: u32,
    pub skipped_invalid_bars: u32,
    pub initial_cash_hao: i64,
    pub final_cash_hao: i64,
    pub final_shares: u64,
    pub final_equity_hao: i64,
    pub final_equity_yuan: f64,
    pub total_commission_hao: i64,
    pub total_commission_yuan: f64,
    pub total_return_pct: f64,
    pub max_drawdown_pct: f64,
    pub sharpe_ratio: f64,
    pub win_rate_pct: f64,
    pub trade_count: u32,
    pub trades: Vec<TradeRecordDto>,
    pub equity_curve: Vec<EquityPointDto>,
    pub parity_sha256: String,
}

impl From<BacktestResult> for BacktestResultDto {
    fn from(r: BacktestResult) -> Self {
        Self {
            symbol: r.symbol,
            bars_evaluated: r.bars_evaluated,
            skipped_invalid_bars: r.skipped_invalid_bars,
            initial_cash_hao: r.initial_cash_hao,
            final_cash_hao: r.final_cash_hao,
            final_shares: r.final_shares,
            final_equity_hao: r.final_equity_hao,
            final_equity_yuan: r.final_equity_yuan,
            total_commission_hao: r.total_commission_hao,
            total_commission_yuan: r.total_commission_yuan,
            total_return_pct: r.total_return_pct,
            max_drawdown_pct: r.max_drawdown_pct,
            sharpe_ratio: r.sharpe_ratio,
            win_rate_pct: r.win_rate_pct,
            trade_count: r.trade_count,
            trades: r.trades.into_iter().map(Into::into).collect(),
            equity_curve: r.equity_curve.into_iter().map(Into::into).collect(),
            parity_sha256: r.parity_sha256,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SandboxResultDto {
    pub signal: f64,
    pub signal_active: bool,
    pub ops_used: u64,
    pub elapsed_micros: u64,
    pub parity_sha256: String,
}

impl From<SandboxResult> for SandboxResultDto {
    fn from(s: SandboxResult) -> Self {
        Self {
            signal: s.signal,
            signal_active: s.signal_active,
            ops_used: s.ops_used,
            elapsed_micros: s.elapsed_micros,
            parity_sha256: s.parity_sha256,
        }
    }
}

#[derive(uniffi::Object)]
pub struct QuantVault {
    inner: quant_core::QuantVault,
}

#[uniffi::export]
impl QuantVault {
    #[uniffi::constructor]
    pub fn open(vault_root_dir: String) -> Result<Arc<Self>, NativeQuantError> {
        let inner = quant_core::QuantVault::open(vault_root_dir)?;
        Ok(Arc::new(Self { inner }))
    }

    pub fn verify_and_register(&self, dataset_id: String) -> Result<DatasetSummaryDto, NativeQuantError> {
        Ok(self.inner.verify_and_register(&dataset_id)?.into())
    }

    pub fn run_ma60_backtest(
        &self,
        dataset_id: String,
        symbol: String,
        initial_cash_yuan: f64,
        commission_rate: f64,
        min_fee_yuan: f64,
        lot_size: u32,
    ) -> Result<BacktestResultDto, NativeQuantError> {
        let params = Ma60BacktestParams {
            symbol,
            initial_cash_yuan,
            commission_rate,
            min_fee_yuan,
            lot_size,
            ma_window: 60,
        };
        Ok(self.inner.run_ma60_backtest(&dataset_id, &params)?.into())
    }

    pub fn run_rhai_on_dataset(
        &self,
        dataset_id: String,
        symbol: String,
        script: String,
        max_ops: u64,
    ) -> Result<SandboxResultDto, NativeQuantError> {
        Ok(self
            .inner
            .run_rhai_on_dataset(&dataset_id, &symbol, &script, max_ops)?
            .into())
    }

    pub fn evict_cache(&self) {
        self.inner.evict_cache();
    }
}

#[uniffi::export]
pub fn compute_ma(closes: Vec<f64>, window: u32) -> Result<Vec<f64>, NativeQuantError> {
    Ok(quant_core::compute_ma(&closes, window)?)
}

#[uniffi::export]
pub fn evaluate_ma60_defense(
    closes: Vec<f64>,
    commission_rate: f64,
    min_fee_yuan: f64,
) -> Result<Ma60DefenseDto, NativeQuantError> {
    Ok(quant_core::evaluate_ma60_defense(&closes, commission_rate, min_fee_yuan)?.into())
}

#[uniffi::export]
pub fn run_sandboxed_strategy(
    closes: Vec<f64>,
    script: String,
    max_ops: u64,
) -> Result<SandboxResultDto, NativeQuantError> {
    Ok(quant_core::run_sandboxed_strategy(&closes, &script, max_ops)?.into())
}
