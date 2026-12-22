use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::error::QuantEngineError;
use crate::math::{
    canonical_f64_bits, compute_commission_hao, det_ln, det_sqrt, hao_to_yuan, max_affordable_lots,
    neumaier_sum, price_to_hao, rate_to_ppb, yuan_to_hao,
};
use crate::vault::LoadedDataset;

/// Maximum equity curve points emitted to FFI callers to bound bridge payload size.
pub const MAX_EQUITY_POINTS: usize = 500;

/// Trade direction in deterministic backtest records.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TradeSide {
    Buy,
    Sell,
}

impl TradeSide {
    #[inline]
    pub fn as_u8(self) -> u8 {
        match self {
            Self::Buy => 1,
            Self::Sell => 2,
        }
    }
}

/// Deterministic trade execution record with fixed-point hao accounting.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TradeRecord {
    pub bar_index: u32,
    pub timestamp: i64,
    pub side: TradeSide,
    pub shares: u64,
    pub price_hao: i64,
    pub notional_hao: i64,
    pub commission_hao: i64,
}

/// Downsampled equity curve point.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct EquityPoint {
    pub bar_index: u32,
    pub timestamp: i64,
    pub equity_hao: i64,
    pub equity_yuan: f64,
}

/// Result of evaluating the latest bar against MA60 defense line.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Ma60DefenseEvaluation {
    pub latest_close: f64,
    pub latest_ma60: f64,
    pub above_ma60: bool,
    pub deviation_pct: f64,
    pub min_efficient_order_yuan: f64,
}

/// Parameters for `backtest_ma60_single`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Ma60BacktestParams {
    pub symbol: String,
    pub initial_cash_yuan: f64,
    pub commission_rate: f64,
    pub min_fee_yuan: f64,
    pub lot_size: u32,
    pub ma_window: u32,
}

impl Ma60BacktestParams {
    pub fn a_share_default(symbol: impl Into<String>) -> Self {
        Self {
            symbol: symbol.into(),
            initial_cash_yuan: 100_000.0,
            commission_rate: 0.00025,
            min_fee_yuan: 5.0,
            lot_size: 100,
            ma_window: 60,
        }
    }
}

/// Full deterministic backtest output including canonical SHA-256 parity digest.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct BacktestResult {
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
    pub trades: Vec<TradeRecord>,
    pub equity_curve: Vec<EquityPoint>,
    pub parity_sha256: String,
}

/// Canonical SHA-256 accumulator for cross-architecture bit-level parity verification.
#[derive(Debug, Clone)]
pub struct CanonicalDigest {
    hasher: Sha256,
}

impl CanonicalDigest {
    pub fn new(domain: &[u8]) -> Self {
        let mut hasher = Sha256::new();
        hasher.update(domain);
        Self { hasher }
    }

    pub fn update_u8(&mut self, value: u8) {
        self.hasher.update([value]);
    }

    pub fn update_u32(&mut self, value: u32) {
        self.hasher.update(value.to_le_bytes());
    }

    pub fn update_u64(&mut self, value: u64) {
        self.hasher.update(value.to_le_bytes());
    }

    pub fn update_i64(&mut self, value: i64) {
        self.hasher.update(value.to_le_bytes());
    }

    pub fn update_f64(&mut self, value: f64) {
        self.hasher.update(canonical_f64_bits(value).to_le_bytes());
    }

    pub fn update_str(&mut self, value: &str) {
        let bytes = value.as_bytes();
        self.update_u32(bytes.len() as u32);
        self.hasher.update(bytes);
    }

    pub fn finalize_hex(self) -> String {
        let bytes = self.hasher.finalize();
        let mut hex = String::with_capacity(64);
        const HEX_DIGITS: &[u8; 16] = b"0123456789abcdef";
        for byte in bytes {
            hex.push(HEX_DIGITS[(byte >> 4) as usize] as char);
            hex.push(HEX_DIGITS[(byte & 0x0f) as usize] as char);
        }
        hex
    }
}

/// Computes exact windowed simple moving average using Neumaier compensated summation.
/// Leading `window - 1` elements are `f64::NAN`.
pub fn compute_ma(closes: &[f64], window: u32) -> Result<Vec<f64>, QuantEngineError> {
    if window < 1 {
        return Err(QuantEngineError::InvalidArgument(
            "window must be >= 1".into(),
        ));
    }
    for (idx, &v) in closes.iter().enumerate() {
        if !v.is_finite() {
            return Err(QuantEngineError::InvalidArgument(format!(
                "closes[{idx}] is not finite"
            )));
        }
    }
    let w = window as usize;
    let mut out = vec![f64::NAN; closes.len()];
    if closes.len() < w {
        return Ok(out);
    }
    let denom = w as f64;
    for i in (w - 1)..closes.len() {
        let slice = &closes[(i + 1 - w)..=i];
        out[i] = neumaier_sum(slice) / denom;
    }
    Ok(out)
}

/// Evaluates MA60 defense posture on the latest close and estimates minimum fee-efficient order size.
pub fn evaluate_ma60_defense(
    closes: &[f64],
    commission_rate: f64,
    min_fee_yuan: f64,
) -> Result<Ma60DefenseEvaluation, QuantEngineError> {
    if closes.len() < 60 {
        return Err(QuantEngineError::InsufficientData {
            required: 60,
            actual: closes.len(),
        });
    }
    if !commission_rate.is_finite() || commission_rate < 0.0 || commission_rate >= 1.0 {
        return Err(QuantEngineError::InvalidArgument(
            "commission_rate must be finite and in [0.0, 1.0)".into(),
        ));
    }
    if !min_fee_yuan.is_finite() || min_fee_yuan < 0.0 {
        return Err(QuantEngineError::InvalidArgument(
            "min_fee_yuan must be finite and >= 0.0".into(),
        ));
    }
    for (idx, &v) in closes.iter().enumerate() {
        if !v.is_finite() || v <= 0.0 {
            return Err(QuantEngineError::InvalidArgument(format!(
                "closes[{idx}] must be finite and positive"
            )));
        }
    }

    let ma60 = compute_ma(closes, 60)?;
    let latest_close = *closes.last().unwrap();
    let latest_ma60 = *ma60.last().unwrap();

    // Quantize both sides to fixed integer hao before deciding signal boundary.
    let close_hao = price_to_hao(latest_close)?;
    let ma60_hao = price_to_hao(latest_ma60)?;
    let above_ma60 = close_hao > ma60_hao;
    let deviation_pct = ((latest_close - latest_ma60) / latest_ma60) * 100.0;
    let min_efficient_order_yuan = if commission_rate > 0.0 && min_fee_yuan > 0.0 {
        min_fee_yuan / commission_rate
    } else {
        0.0
    };

    Ok(Ma60DefenseEvaluation {
        latest_close,
        latest_ma60,
        above_ma60,
        deviation_pct,
        min_efficient_order_yuan,
    })
}

/// Runs a deterministic single-symbol A-share MA defense backtest over a verified `.mkb` dataset.
pub fn backtest_ma60_single(
    dataset: &LoadedDataset,
    params: &Ma60BacktestParams,
) -> Result<BacktestResult, QuantEngineError> {
    if params.lot_size == 0 {
        return Err(QuantEngineError::InvalidArgument(
            "lot_size must be >= 1".into(),
        ));
    }
    if params.ma_window == 0 {
        return Err(QuantEngineError::InvalidArgument(
            "ma_window must be >= 1".into(),
        ));
    }
    if !params.initial_cash_yuan.is_finite() || params.initial_cash_yuan <= 0.0 {
        return Err(QuantEngineError::InvalidArgument(
            "initial_cash_yuan must be finite and positive".into(),
        ));
    }
    if !params.min_fee_yuan.is_finite() || params.min_fee_yuan < 0.0 {
        return Err(QuantEngineError::InvalidArgument(
            "min_fee_yuan must be finite and non-negative".into(),
        ));
    }

    let sym_idx = dataset
        .find_symbol(&params.symbol)
        .ok_or_else(|| QuantEngineError::SymbolNotFound(params.symbol.clone()))?;
    let entry = &dataset.symbols[sym_idx];

    let initial_cash_hao = yuan_to_hao(params.initial_cash_yuan)?;
    if initial_cash_hao <= 0 {
        return Err(QuantEngineError::InvalidArgument(
            "initial_cash_yuan quantizes to <= 0 hao".into(),
        ));
    }
    let rate_ppb = rate_to_ppb(params.commission_rate)?;
    let min_fee_hao = yuan_to_hao(params.min_fee_yuan)?;

    let window = params.ma_window as usize;
    let start = entry.start_idx as usize;
    let end = entry.end_idx as usize;

    let mut cash_hao: i64 = initial_cash_hao;
    let mut shares_held: i64 = 0;
    let mut total_commission_hao: i64 = 0;
    let mut active_entry_cost_hao: i64 = 0;
    let mut completed_round_trips: u32 = 0;
    let mut winning_round_trips: u32 = 0;

    let mut valid_closes: Vec<f64> = Vec::with_capacity(end.saturating_sub(start));
    let mut full_equity: Vec<EquityPoint> = Vec::with_capacity(end.saturating_sub(start));
    let mut trades: Vec<TradeRecord> = Vec::new();
    let mut skipped_invalid_bars: u32 = 0;
    let mut last_close_hao: Option<i64> = None;

    for bar_idx in start..end {
        if !dataset.is_valid(sym_idx, bar_idx) {
            skipped_invalid_bars += 1;
            continue;
        }
        let close = dataset.close_at(sym_idx, bar_idx) as f64;
        let close_hao = price_to_hao(close)?;
        valid_closes.push(close);
        last_close_hao = Some(close_hao);

        if valid_closes.len() >= window {
            let slice = &valid_closes[(valid_closes.len() - window)..];
            let ma = neumaier_sum(slice) / (window as f64);
            let ma_hao = price_to_hao(ma)?;

            if shares_held == 0 && close_hao > ma_hao {
                let lots = max_affordable_lots(
                    cash_hao,
                    close_hao,
                    params.lot_size,
                    rate_ppb,
                    min_fee_hao,
                )?;
                if lots > 0 {
                    let qty = lots
                        .checked_mul(params.lot_size as i64)
                        .ok_or_else(|| QuantEngineError::NumericOverflow("share qty overflow".into()))?;
                    let notional_hao = qty
                        .checked_mul(close_hao)
                        .ok_or_else(|| QuantEngineError::NumericOverflow("buy notional overflow".into()))?;
                    let fee_hao = compute_commission_hao(notional_hao, rate_ppb, min_fee_hao)?;
                    let total_cost_hao = notional_hao
                        .checked_add(fee_hao)
                        .ok_or_else(|| QuantEngineError::NumericOverflow("buy total cost overflow".into()))?;
                    cash_hao = cash_hao
                        .checked_sub(total_cost_hao)
                        .ok_or_else(|| QuantEngineError::NumericOverflow("cash underflow".into()))?;
                    total_commission_hao = total_commission_hao
                        .checked_add(fee_hao)
                        .ok_or_else(|| QuantEngineError::NumericOverflow("commission sum overflow".into()))?;
                    shares_held = qty;
                    active_entry_cost_hao = total_cost_hao;
                    trades.push(TradeRecord {
                        bar_index: bar_idx as u32,
                        timestamp: dataset.timestamps[bar_idx],
                        side: TradeSide::Buy,
                        shares: qty as u64,
                        price_hao: close_hao,
                        notional_hao,
                        commission_hao: fee_hao,
                    });
                }
            } else if shares_held > 0 && close_hao <= ma_hao {
                let notional_hao = shares_held
                    .checked_mul(close_hao)
                    .ok_or_else(|| QuantEngineError::NumericOverflow("sell notional overflow".into()))?;
                let fee_hao = compute_commission_hao(notional_hao, rate_ppb, min_fee_hao)?;
                let net_proceeds_hao = notional_hao
                    .checked_sub(fee_hao)
                    .ok_or_else(|| QuantEngineError::NumericOverflow("sell net proceeds overflow".into()))?;
                cash_hao = cash_hao
                    .checked_add(net_proceeds_hao)
                    .ok_or_else(|| QuantEngineError::NumericOverflow("cash overflow on sell".into()))?;
                total_commission_hao = total_commission_hao
                    .checked_add(fee_hao)
                    .ok_or_else(|| QuantEngineError::NumericOverflow("commission sum overflow".into()))?;

                completed_round_trips += 1;
                if net_proceeds_hao > active_entry_cost_hao {
                    winning_round_trips += 1;
                }
                trades.push(TradeRecord {
                    bar_index: bar_idx as u32,
                    timestamp: dataset.timestamps[bar_idx],
                    side: TradeSide::Sell,
                    shares: shares_held as u64,
                    price_hao: close_hao,
                    notional_hao,
                    commission_hao: fee_hao,
                });
                shares_held = 0;
                active_entry_cost_hao = 0;
            }
        }

        let position_hao = shares_held
            .checked_mul(close_hao)
            .ok_or_else(|| QuantEngineError::NumericOverflow("position mark overflow".into()))?;
        let equity_hao = cash_hao
            .checked_add(position_hao)
            .ok_or_else(|| QuantEngineError::NumericOverflow("equity overflow".into()))?;
        full_equity.push(EquityPoint {
            bar_index: bar_idx as u32,
            timestamp: dataset.timestamps[bar_idx],
            equity_hao,
            equity_yuan: hao_to_yuan(equity_hao),
        });
    }

    if valid_closes.len() < window {
        return Err(QuantEngineError::InsufficientData {
            required: window,
            actual: valid_closes.len(),
        });
    }

    let final_close_hao = last_close_hao.unwrap();
    let final_position_hao = shares_held
        .checked_mul(final_close_hao)
        .ok_or_else(|| QuantEngineError::NumericOverflow("final position overflow".into()))?;
    let final_equity_hao = cash_hao
        .checked_add(final_position_hao)
        .ok_or_else(|| QuantEngineError::NumericOverflow("final equity overflow".into()))?;

    let final_equity_yuan = hao_to_yuan(final_equity_hao);
    let total_commission_yuan = hao_to_yuan(total_commission_hao);
    let total_return_pct =
        ((final_equity_hao - initial_cash_hao) as f64 / (initial_cash_hao as f64)) * 100.0;

    let mut peak_hao = initial_cash_hao;
    let mut max_drawdown_pct = 0.0_f64;
    for pt in &full_equity {
        if pt.equity_hao > peak_hao {
            peak_hao = pt.equity_hao;
        }
        if peak_hao > 0 {
            let dd = ((peak_hao - pt.equity_hao) as f64 / (peak_hao as f64)) * 100.0;
            if dd > max_drawdown_pct {
                max_drawdown_pct = dd;
            }
        }
    }

    let sharpe_ratio = compute_annualized_sharpe(&full_equity);
    let win_rate_pct = if completed_round_trips > 0 {
        (winning_round_trips as f64 / completed_round_trips as f64) * 100.0
    } else {
        0.0
    };

    let equity_curve = downsample_equity(&full_equity, MAX_EQUITY_POINTS);

    let mut digest = CanonicalDigest::new(b"MARS_QUANT_BACKTEST_V1\0");
    digest.update_str(&params.symbol);
    digest.update_u32(valid_closes.len() as u32);
    digest.update_u32(skipped_invalid_bars);
    digest.update_i64(initial_cash_hao);
    digest.update_i64(cash_hao);
    digest.update_u64(shares_held as u64);
    digest.update_i64(final_equity_hao);
    digest.update_i64(total_commission_hao);
    digest.update_u32(trades.len() as u32);
    for trade in &trades {
        digest.update_u32(trade.bar_index);
        digest.update_u8(trade.side.as_u8());
        digest.update_u64(trade.shares);
        digest.update_i64(trade.price_hao);
        digest.update_i64(trade.notional_hao);
        digest.update_i64(trade.commission_hao);
    }
    digest.update_f64(final_equity_yuan);
    digest.update_f64(total_commission_yuan);
    digest.update_f64(total_return_pct);
    digest.update_f64(max_drawdown_pct);
    digest.update_f64(sharpe_ratio);
    digest.update_f64(win_rate_pct);
    let parity_sha256 = digest.finalize_hex();

    Ok(BacktestResult {
        symbol: params.symbol.clone(),
        bars_evaluated: valid_closes.len() as u32,
        skipped_invalid_bars,
        initial_cash_hao,
        final_cash_hao: cash_hao,
        final_shares: shares_held as u64,
        final_equity_hao,
        final_equity_yuan,
        total_commission_hao,
        total_commission_yuan,
        total_return_pct,
        max_drawdown_pct,
        sharpe_ratio,
        win_rate_pct,
        trade_count: trades.len() as u32,
        trades,
        equity_curve,
        parity_sha256,
    })
}

fn compute_annualized_sharpe(equity: &[EquityPoint]) -> f64 {
    if equity.len() < 3 {
        return 0.0;
    }
    let mut log_returns = Vec::with_capacity(equity.len() - 1);
    for pair in equity.windows(2) {
        let prev = pair[0].equity_hao;
        let curr = pair[1].equity_hao;
        if prev > 0 && curr > 0 {
            log_returns.push(det_ln((curr as f64) / (prev as f64)));
        }
    }
    let n = log_returns.len();
    if n < 2 {
        return 0.0;
    }
    let mean = neumaier_sum(&log_returns) / (n as f64);
    let mut sq_diffs = Vec::with_capacity(n);
    for &r in &log_returns {
        let d = r - mean;
        sq_diffs.push(d * d);
    }
    let variance = neumaier_sum(&sq_diffs) / ((n - 1) as f64);
    if variance <= 0.0 || !variance.is_finite() {
        return 0.0;
    }
    (mean / det_sqrt(variance)) * det_sqrt(252.0)
}

fn downsample_equity(points: &[EquityPoint], max_points: usize) -> Vec<EquityPoint> {
    if points.len() <= max_points || max_points < 2 {
        return points.to_vec();
    }
    let last_idx = points.len() - 1;
    let denom = max_points - 1;
    let mut sampled = Vec::with_capacity(max_points);
    for i in 0..max_points {
        let src_idx = (i * last_idx) / denom;
        sampled.push(points[src_idx].clone());
    }
    sampled
}
