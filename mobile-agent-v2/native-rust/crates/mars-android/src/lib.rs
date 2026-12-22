#![forbid(unsafe_code)]

use std::path::Path;
use std::sync::{Arc, Mutex};

use quant_core::{
    BacktestResult, DatasetSummary, EquityPoint, Ma60BacktestParams, Ma60DefenseEvaluation,
    MkbFreq, MkbLayout, QuantEngineError, SandboxResult, TradeRecord, TradeSide,
};
use terminal_core::{
    BootstrapExtractReport, ExitStatus, ScreenLine, ScreenSpan, TerminalColor, TerminalConfig,
    TerminalError, TerminalSession,
};

uniffi::setup_scaffolding!();

mod offline_kb;
mod pkg_verify;
mod rescue_nav;
pub use offline_kb::{tokenize_for_kb, OfflineKbStore};
pub use pkg_verify::OfflinePackageVerifier;
pub use rescue_nav::{bearing_to_direction_zh, RescueNavEngine};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum OfflineNativeError {
    #[error("invalid input: {msg}")]
    InvalidInput { msg: String },
    #[error("database error: {msg}")]
    Database { msg: String },
    #[error("parse error: {msg}")]
    Parse { msg: String },
    #[error("file I/O error: {msg}")]
    Io { msg: String },
    #[error("file size mismatch: expected {expected} bytes, got {actual}")]
    SizeMismatch { expected: u64, actual: u64 },
    #[error("file SHA-256 mismatch")]
    Sha256Mismatch,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum RescueCategoryDto {
    All,
    Hospital,
    Shelter,
    FirePolice,
    Water,
    Fuel,
    Hub,
    Town,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct CoordinateDto {
    pub lat: f64,
    pub lon: f64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RouteWaypointDto {
    pub index: u32,
    pub lat: f64,
    pub lon: f64,
    pub name: Option<String>,
    pub kind: Option<String>,
    pub ele: Option<f64>,
    pub desc: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct KbHitDto {
    pub id: i64,
    pub source: String,
    pub title: String,
    pub section: String,
    pub snippet: String,
    pub score: f64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RescuePoiDto {
    pub id: String,
    pub name: String,
    pub category: String,
    pub lat: f64,
    pub lon: f64,
    pub description: Option<String>,
    pub distance_m: f64,
    pub bearing_deg: f64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RouteGuidanceDto {
    pub nearest_waypoint_index: u32,
    pub target_waypoint_index: u32,
    pub distance_to_target_m: f64,
    pub bearing_to_target_deg: f64,
    pub direction_zh: String,
    pub remaining_route_m: f64,
    pub total_gain_m: f64,
}

fn offline_database_error(err: rusqlite::Error) -> OfflineNativeError {
    OfflineNativeError::Database {
        msg: sanitize_detail(err.to_string()),
    }
}

fn open_offline_database(path: &Path) -> Result<rusqlite::Connection, OfflineNativeError> {
    use rusqlite::{Connection, OpenFlags};

    if !path.is_file() {
        return Err(OfflineNativeError::Database {
            msg: "database is not a readable file".into(),
        });
    }
    let conn = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .map_err(offline_database_error)?;
    conn.pragma_update(None, "trusted_schema", false)
        .map_err(offline_database_error)?;
    Ok(conn)
}

const MAX_ERROR_DETAIL_CHARS: usize = 240;

fn sanitize_detail(raw: impl AsRef<str>) -> String {
    let mut cleaned = String::new();
    let mut prev_ws = false;
    for ch in raw.as_ref().chars() {
        let mapped = if ch.is_control() { ' ' } else { ch };
        if mapped.is_whitespace() {
            if !prev_ws && !cleaned.is_empty() {
                cleaned.push(' ');
            }
            prev_ws = true;
        } else {
            cleaned.push(mapped);
            prev_ws = false;
        }
        if cleaned.chars().count() >= MAX_ERROR_DETAIL_CHARS {
            break;
        }
    }
    cleaned.trim().to_string()
}

// ============================================================================
// Quant Engine UniFFI Exports (100% behavior-equivalent to quant-android)
// ============================================================================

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
            QuantEngineError::InvalidArgument(detail) => Self::InvalidArgument {
                detail: sanitize_detail(detail),
            },
            QuantEngineError::InvalidDatasetId(detail) => Self::InvalidDatasetId {
                detail: sanitize_detail(detail),
            },
            QuantEngineError::PathTraversalDenied => Self::PathTraversalDenied,
            QuantEngineError::IoError(detail) => Self::IoError {
                detail: sanitize_detail(detail),
            },
            QuantEngineError::FileTooLarge { actual, max } => Self::FileTooLarge { actual, max },
            QuantEngineError::CorruptMkbHeader(detail) => Self::CorruptMkbHeader {
                detail: sanitize_detail(detail),
            },
            QuantEngineError::Crc32Mismatch { expected, actual } => {
                Self::Crc32Mismatch { expected, actual }
            }
            QuantEngineError::SymbolNotFound(symbol) => Self::SymbolNotFound {
                symbol: sanitize_detail(symbol),
            },
            QuantEngineError::InsufficientData { required, actual } => Self::InsufficientData {
                required: required as u64,
                actual: actual as u64,
            },
            QuantEngineError::OpLimitExceeded { limit } => Self::OpLimitExceeded { limit },
            QuantEngineError::SandboxSyntaxError(detail) => Self::SandboxSyntaxError {
                detail: sanitize_detail(detail),
            },
            QuantEngineError::SandboxResourceLimit(detail) => Self::SandboxResourceLimit {
                detail: sanitize_detail(detail),
            },
            QuantEngineError::SandboxRuntimeError(detail) => Self::SandboxRuntimeError {
                detail: sanitize_detail(detail),
            },
            QuantEngineError::NumericOverflow(detail) => Self::NumericOverflow {
                detail: sanitize_detail(detail),
            },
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

    pub fn verify_and_register(
        &self,
        dataset_id: String,
    ) -> Result<DatasetSummaryDto, NativeQuantError> {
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

// ============================================================================
// Terminal Core UniFFI Exports
// ============================================================================

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum NativeTerminalError {
    #[error("invalid terminal config: {detail}")]
    InvalidConfig { detail: String },
    #[error("pty operation failed: {detail}")]
    PtyFailed { detail: String },
    #[error("spawn failed: {detail}")]
    SpawnFailed { detail: String },
    #[error("io failed: {detail}")]
    IoFailed { detail: String },
    #[error("security violation: {detail}")]
    SecurityViolation { detail: String },
    #[error("bootstrap limit exceeded: {detail}")]
    BootstrapLimitExceeded { detail: String },
    #[error("bootstrap invalid format: {detail}")]
    BootstrapInvalidFormat { detail: String },
    #[error("internal terminal state error: {detail}")]
    InternalState { detail: String },
}

impl From<TerminalError> for NativeTerminalError {
    fn from(err: TerminalError) -> Self {
        match err {
            TerminalError::InvalidConfig { detail } => Self::InvalidConfig {
                detail: sanitize_detail(detail),
            },
            TerminalError::PtyFailed { detail } => Self::PtyFailed {
                detail: sanitize_detail(detail),
            },
            TerminalError::SpawnFailed { detail } => Self::SpawnFailed {
                detail: sanitize_detail(detail),
            },
            TerminalError::IoFailed { detail } => Self::IoFailed {
                detail: sanitize_detail(detail),
            },
            TerminalError::SecurityViolation { detail } => Self::SecurityViolation {
                detail: sanitize_detail(detail),
            },
            TerminalError::BootstrapLimitExceeded { detail } => Self::BootstrapLimitExceeded {
                detail: sanitize_detail(detail),
            },
            TerminalError::BootstrapInvalidFormat { detail } => Self::BootstrapInvalidFormat {
                detail: sanitize_detail(detail),
            },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeEnvVar {
    pub key: String,
    pub value: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeTerminalConfig {
    pub program: String,
    pub args: Vec<String>,
    pub env: Vec<NativeEnvVar>,
    pub inherit_env: bool,
    pub working_dir: Option<String>,
    pub cols: u16,
    pub rows: u16,
    pub scrollback_limit: u32,
}

impl From<NativeTerminalConfig> for TerminalConfig {
    fn from(cfg: NativeTerminalConfig) -> Self {
        Self {
            program: cfg.program,
            args: cfg.args,
            working_dir: cfg.working_dir,
            env: cfg.env.into_iter().map(|e| (e.key, e.value)).collect(),
            inherit_env: cfg.inherit_env,
            cols: cfg.cols,
            rows: cfg.rows,
            scrollback_limit: cfg.scrollback_limit as usize,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct NativeExitStatus {
    pub code: Option<i32>,
    pub signal: Option<i32>,
    pub success: bool,
}

impl From<ExitStatus> for NativeExitStatus {
    fn from(s: ExitStatus) -> Self {
        Self {
            code: s.code,
            signal: s.signal,
            success: s.success(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum NativeTerminalColorDto {
    Default,
    Indexed { index: u8 },
    Rgb { r: u8, g: u8, b: u8 },
}

impl From<TerminalColor> for NativeTerminalColorDto {
    fn from(c: TerminalColor) -> Self {
        match c {
            TerminalColor::Default => Self::Default,
            TerminalColor::Indexed(index) => Self::Indexed { index },
            TerminalColor::Rgb { r, g, b } => Self::Rgb { r, g, b },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeScreenSpanDto {
    pub text: String,
    pub fg: NativeTerminalColorDto,
    pub bg: NativeTerminalColorDto,
    pub bold: bool,
    pub italic: bool,
    pub underline: bool,
    pub inverse: bool,
}

impl From<ScreenSpan> for NativeScreenSpanDto {
    fn from(s: ScreenSpan) -> Self {
        Self {
            text: s.text,
            fg: s.fg.into(),
            bg: s.bg.into(),
            bold: s.bold,
            italic: s.italic,
            underline: s.underline,
            inverse: s.inverse,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeScreenLineDto {
    pub row: u16,
    pub text: String,
    pub spans: Vec<NativeScreenSpanDto>,
}

impl From<ScreenLine> for NativeScreenLineDto {
    fn from(line: ScreenLine) -> Self {
        Self {
            row: line.row,
            text: line.text,
            spans: line.spans.into_iter().map(Into::into).collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NativeScreenSnapshotDto {
    pub dirty_version: u64,
    pub cols: u16,
    pub rows: u16,
    pub lines: Vec<NativeScreenLineDto>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct BootstrapExtractSummaryDto {
    pub files_extracted: u64,
    pub symlinks_created: u64,
    pub executables_chmodded: u64,
    pub total_bytes: u64,
}

impl From<BootstrapExtractReport> for BootstrapExtractSummaryDto {
    fn from(r: BootstrapExtractReport) -> Self {
        Self {
            files_extracted: r.files_extracted,
            symlinks_created: r.symlinks_created,
            executables_chmodded: r.executables_chmodded,
            total_bytes: r.total_bytes,
        }
    }
}

#[derive(uniffi::Object)]
pub struct NativeTerminalSession {
    inner: Mutex<Arc<TerminalSession>>,
}

impl NativeTerminalSession {
    fn session(&self) -> Result<Arc<TerminalSession>, NativeTerminalError> {
        self.inner
            .lock()
            .map(|guard| Arc::clone(&guard))
            .map_err(|_| NativeTerminalError::InternalState {
                detail: "terminal session handle lock poisoned".to_string(),
            })
    }
}

#[uniffi::export]
impl NativeTerminalSession {
    #[uniffi::constructor]
    pub fn spawn(config: NativeTerminalConfig) -> Result<Arc<Self>, NativeTerminalError> {
        let session = TerminalSession::spawn(config.into())?;
        Ok(Arc::new(Self {
            inner: Mutex::new(Arc::new(session)),
        }))
    }

    pub fn write_input(&self, data: Vec<u8>) -> Result<u64, NativeTerminalError> {
        let session = self.session()?;
        let written = session.write_input(&data)?;
        Ok(written as u64)
    }

    pub fn resize(&self, cols: u16, rows: u16) -> Result<(), NativeTerminalError> {
        let session = self.session()?;
        session.resize(cols, rows)?;
        Ok(())
    }

    pub fn try_wait(&self) -> Result<Option<NativeExitStatus>, NativeTerminalError> {
        let session = self.session()?;
        Ok(session.try_wait()?.map(Into::into))
    }

    pub fn plain_text_snapshot(&self, max_lines: u32) -> Result<String, NativeTerminalError> {
        let session = self.session()?;
        Ok(session.plain_text_snapshot(max_lines as usize))
    }

    pub fn screen_snapshot(&self) -> Result<NativeScreenSnapshotDto, NativeTerminalError> {
        let session = self.session()?;
        let (cols, rows) = session.dimensions();
        let dirty_version = session.dirty_version();
        let lines = session.screen_lines().into_iter().map(Into::into).collect();
        Ok(NativeScreenSnapshotDto {
            dirty_version,
            cols,
            rows,
            lines,
        })
    }

    pub fn kill_process_group(&self) -> Result<NativeExitStatus, NativeTerminalError> {
        let session = self.session()?;
        Ok(session.kill_process_group()?.into())
    }

    pub fn child_pid(&self) -> Result<u32, NativeTerminalError> {
        let session = self.session()?;
        Ok(session.child_pid())
    }
}

#[uniffi::export]
pub fn extract_bootstrap_zip(
    zip_path: String,
    target_usr_dir: String,
) -> Result<BootstrapExtractSummaryDto, NativeTerminalError> {
    let report =
        terminal_core::extract_bootstrap_zip(Path::new(&zip_path), Path::new(&target_usr_dir))?;
    Ok(report.into())
}

#[cfg(test)]
mod tests {
    use std::fs::{self, File};
    use std::io::Write;
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{Duration, Instant};

    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    use crate::{
        extract_bootstrap_zip, NativeEnvVar, NativeTerminalConfig, NativeTerminalError,
        NativeTerminalSession, QuantVault,
    };

    const GOLDEN_BACKTEST_SHA256: &str =
        "b43d24bf656b5c79516f00b52342b0875e57ab1b527b9f0e88feee13da04fdc3";
    const GOLDEN_SANDBOX_SHA256: &str =
        "b8b20ba41d07fff7a49c5ed7f4efcd4401156a41fbea17d9f222bab57543e5e0";

    static TEMP_SEQ: AtomicU64 = AtomicU64::new(0);

    pub(super) struct TempDirGuard(PathBuf);

    impl TempDirGuard {
        pub(super) fn new(tag: &str) -> Self {
            let seq = TEMP_SEQ.fetch_add(1, Ordering::Relaxed);
            let dir = std::env::temp_dir()
                .join(format!("mars_android_test_{tag}_{}_{seq}", std::process::id()));
            let _ = fs::remove_dir_all(&dir);
            fs::create_dir_all(&dir).expect("create temp dir");
            Self(dir)
        }

        pub(super) fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDirGuard {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn mars_native_quant_vault_preserves_golden_double_parity_hashes() {
        let fixtures_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../fixtures");
        let script = fs::read_to_string(fixtures_dir.join("ma60.rhai")).expect("read ma60.rhai");

        let vault = QuantVault::open(fixtures_dir.to_string_lossy().into_owned())
            .expect("open fixtures vault");
        let summary = vault
            .verify_and_register("golden_ma60".to_string())
            .expect("verify golden_ma60");
        assert_eq!(summary.dataset_id, "golden_ma60");
        assert!(summary.symbols.iter().any(|s| s == "510300.SH"));

        let backtest = vault
            .run_ma60_backtest(
                "golden_ma60".to_string(),
                "510300.SH".to_string(),
                100_000.0,
                0.00025,
                5.0,
                100,
            )
            .expect("run golden ma60 backtest");
        assert_eq!(backtest.parity_sha256, GOLDEN_BACKTEST_SHA256);

        let sandbox = vault
            .run_rhai_on_dataset(
                "golden_ma60".to_string(),
                "510300.SH".to_string(),
                script,
                50_000,
            )
            .expect("run golden ma60 rhai sandbox");
        assert_eq!(sandbox.parity_sha256, GOLDEN_SANDBOX_SHA256);

        vault.evict_cache();
    }

    #[test]
    fn mars_native_terminal_session_and_bootstrap_facade_end_to_end() {
        // 1. Short-lived command output, exit code, and screen snapshot.
        let session = NativeTerminalSession::spawn(NativeTerminalConfig {
            program: "/bin/sh".to_string(),
            args: vec![
                "-c".to_string(),
                "printf 'mars_unified_%s\\n' \"$MARS_TAG\"; exit 5".to_string(),
            ],
            env: vec![NativeEnvVar {
                key: "MARS_TAG".to_string(),
                value: "ok".to_string(),
            }],
            inherit_env: true,
            working_dir: None,
            cols: 80,
            rows: 24,
            scrollback_limit: 500,
        })
        .expect("spawn short-lived sh");

        let deadline = Instant::now() + Duration::from_secs(3);
        let mut exit_status = None;
        while Instant::now() < deadline {
            if let Some(status) = session.try_wait().expect("try_wait") {
                exit_status = Some(status);
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let status = exit_status.expect("sh should exit");
        assert_eq!(status.code, Some(5));
        assert!(!status.success);

        let wait_out = Instant::now() + Duration::from_secs(2);
        let mut text = String::new();
        while Instant::now() < wait_out {
            text = session.plain_text_snapshot(20).expect("plain_text_snapshot");
            if text.contains("mars_unified_ok") {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(text.trim(), "mars_unified_ok");

        let screen = session.screen_snapshot().expect("screen_snapshot");
        assert_eq!(screen.cols, 80);
        assert_eq!(screen.rows, 24);
        assert!(screen.dirty_version > 0);
        assert_eq!(screen.lines.len(), 24);

        // 2. Resize + hard process-group emergency stop.
        let long_session = NativeTerminalSession::spawn(NativeTerminalConfig {
            program: "/bin/sh".to_string(),
            args: vec!["-c".to_string(), "sleep 60".to_string()],
            env: Vec::new(),
            inherit_env: true,
            working_dir: None,
            cols: 80,
            rows: 24,
            scrollback_limit: 200,
        })
        .expect("spawn long-running sh");

        long_session.resize(100, 30).expect("resize 100x30");
        let resized = long_session.screen_snapshot().expect("resized snapshot");
        assert_eq!((resized.cols, resized.rows), (100, 30));

        let kill_status = long_session
            .kill_process_group()
            .expect("kill_process_group");
        assert_eq!(kill_status.signal, Some(9));
        assert_eq!(
            long_session.try_wait().expect("try_wait after kill"),
            Some(kill_status)
        );

        // 3. Bootstrap atomic extraction & Zip-Slip rejection through unified facade.
        let tmp = TempDirGuard::new("bootstrap");
        let zip_path = tmp.path().join("bootstrap.zip");
        {
            let file = File::create(&zip_path).expect("create bootstrap zip");
            let mut zip = ZipWriter::new(file);
            let opts = SimpleFileOptions::default();
            zip.start_file("bin/mars_tool", opts).expect("start tool");
            zip.write_all(b"#!/bin/sh\necho mars\n")
                .expect("write tool");
            zip.start_file("SYMLINKS.txt", opts).expect("start symlinks");
            zip.write_all("mars_tool\u{2190}bin/mt\n".as_bytes())
                .expect("write symlinks");
            zip.finish().expect("finish zip");
        }

        let target_usr = tmp.path().join("usr");
        let summary = extract_bootstrap_zip(
            zip_path.to_string_lossy().into_owned(),
            target_usr.to_string_lossy().into_owned(),
        )
        .expect("extract bootstrap");
        assert_eq!(summary.files_extracted, 1);
        assert_eq!(summary.symlinks_created, 1);
        assert_eq!(summary.executables_chmodded, 1);
        assert!(summary.total_bytes > 0);
        assert_eq!(
            fs::read_to_string(target_usr.join("bin/mt")).expect("read symlink"),
            "#!/bin/sh\necho mars\n"
        );

        let evil_zip = tmp.path().join("evil.zip");
        {
            let file = File::create(&evil_zip).expect("create evil zip");
            let mut zip = ZipWriter::new(file);
            zip.start_file("../escape.txt", SimpleFileOptions::default())
                .expect("start escape");
            zip.write_all(b"bad").expect("write escape");
            zip.finish().expect("finish evil zip");
        }
        let err = extract_bootstrap_zip(
            evil_zip.to_string_lossy().into_owned(),
            tmp.path().join("evil_usr").to_string_lossy().into_owned(),
        )
        .expect_err("zip-slip must fail");
        assert!(matches!(err, NativeTerminalError::SecurityViolation { .. }));
    }
}
