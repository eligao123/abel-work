use crate::error::QuantEngineError;

/// Fixed-point monetary scaling factor: 1.0000 yuan = 10_000 hao (毫).
pub const HAO_SCALE: i64 = 10_000;
pub const HAO_SCALE_F64: f64 = 10_000.0;

/// Fixed-point rate scaling factor (parts per billion, 1e9) for exact commission math.
pub const RATE_SCALE: i128 = 1_000_000_000;

/// Maximum safe yuan magnitude that fits comfortably in `i64` hao without overflow.
const MAX_SAFE_YUAN: f64 = 9.0e14;

/// Pure-Rust deterministic natural logarithm (`libm::log`), identical across glibc and Bionic.
#[inline]
pub fn det_ln(x: f64) -> f64 {
    libm::log(x)
}

/// Pure-Rust deterministic exponential (`libm::exp`), identical across glibc and Bionic.
#[inline]
pub fn det_exp(x: f64) -> f64 {
    libm::exp(x)
}

/// Pure-Rust deterministic power (`libm::pow`), identical across glibc and Bionic.
#[inline]
pub fn det_pow(base: f64, exp: f64) -> f64 {
    libm::pow(base, exp)
}

/// Pure-Rust deterministic square root (`libm::sqrt`).
#[inline]
pub fn det_sqrt(x: f64) -> f64 {
    libm::sqrt(x)
}

/// Pure-Rust deterministic half-away-from-zero rounding (`libm::round`).
#[inline]
pub fn det_round(x: f64) -> f64 {
    libm::round(x)
}

/// Pure-Rust deterministic absolute value (`libm::fabs`).
#[inline]
pub fn det_fabs(x: f64) -> f64 {
    libm::fabs(x)
}

/// Canonical IEEE-754 bit pattern for hashing: normalizes `-0.0` to `+0.0` and all NaNs
/// to one canonical quiet NaN bit pattern.
#[inline]
pub fn canonical_f64_bits(value: f64) -> u64 {
    if value.is_nan() {
        0x7ff8_0000_0000_0000
    } else if value == 0.0 {
        0.0_f64.to_bits()
    } else {
        value.to_bits()
    }
}

/// Neumaier compensated summation: avoids sliding-window subtraction drift and never uses FMA.
pub fn neumaier_sum(values: &[f64]) -> f64 {
    let mut sum = 0.0_f64;
    let mut comp = 0.0_f64;
    for &x in values {
        let t = sum + x;
        if det_fabs(sum) >= det_fabs(x) {
            comp += (sum - t) + x;
        } else {
            comp += (x - t) + sum;
        }
        sum = t;
    }
    sum + comp
}

/// Converts a finite yuan amount to fixed-point `i64` hao (`1.0000` yuan = `10_000`).
pub fn yuan_to_hao(yuan: f64) -> Result<i64, QuantEngineError> {
    if !yuan.is_finite() {
        return Err(QuantEngineError::InvalidArgument(
            "monetary value must be finite".into(),
        ));
    }
    if det_fabs(yuan) > MAX_SAFE_YUAN {
        return Err(QuantEngineError::NumericOverflow(
            "monetary value exceeds safe fixed-point range".into(),
        ));
    }
    let scaled = det_round(yuan * HAO_SCALE_F64);
    if !scaled.is_finite() || scaled < (i64::MIN as f64) || scaled > (i64::MAX as f64) {
        return Err(QuantEngineError::NumericOverflow(
            "scaled hao value out of i64 range".into(),
        ));
    }
    Ok(scaled as i64)
}

/// Converts a strictly positive finite price to fixed-point `i64` hao.
pub fn price_to_hao(price: f64) -> Result<i64, QuantEngineError> {
    if !price.is_finite() || price <= 0.0 {
        return Err(QuantEngineError::InvalidArgument(
            "price must be finite and positive".into(),
        ));
    }
    let hao = yuan_to_hao(price)?;
    if hao <= 0 {
        return Err(QuantEngineError::InvalidArgument(
            "quantized price must be at least 1 hao".into(),
        ));
    }
    Ok(hao)
}

/// Converts fixed-point `i64` hao back to `f64` yuan for reporting.
#[inline]
pub fn hao_to_yuan(hao: i64) -> f64 {
    (hao as f64) / HAO_SCALE_F64
}

/// Quantizes a commission rate in `[0.0, 1.0)` to fixed-point parts-per-billion (`1e9`).
pub fn rate_to_ppb(rate: f64) -> Result<i128, QuantEngineError> {
    if !rate.is_finite() || rate < 0.0 || rate >= 1.0 {
        return Err(QuantEngineError::InvalidArgument(
            "commission_rate must be finite and in [0.0, 1.0)".into(),
        ));
    }
    let ppb = det_round(rate * (RATE_SCALE as f64)) as i128;
    if !(0..RATE_SCALE).contains(&ppb) {
        return Err(QuantEngineError::InvalidArgument(
            "quantized commission_rate out of range".into(),
        ));
    }
    Ok(ppb)
}

/// Computes fixed-point bilateral commission in hao: `max(round(notional * rate), min_fee)`.
pub fn compute_commission_hao(
    notional_hao: i64,
    rate_ppb: i128,
    min_fee_hao: i64,
) -> Result<i64, QuantEngineError> {
    if notional_hao < 0 || min_fee_hao < 0 || rate_ppb < 0 {
        return Err(QuantEngineError::InvalidArgument(
            "commission inputs must be non-negative".into(),
        ));
    }
    if notional_hao == 0 {
        return Ok(0);
    }
    let scaled = (notional_hao as i128)
        .checked_mul(rate_ppb)
        .and_then(|v| v.checked_add(RATE_SCALE / 2))
        .ok_or_else(|| QuantEngineError::NumericOverflow("commission multiplication overflow".into()))?;
    let proportional = scaled / RATE_SCALE;
    let fee = proportional.max(min_fee_hao as i128);
    i64::try_from(fee)
        .map_err(|_| QuantEngineError::NumericOverflow("commission exceeds i64".into()))
}

/// Computes the exact maximum whole number of lots affordable given `cash_hao`, `price_hao`,
/// `lot_size`, `rate_ppb`, and `min_fee_hao` using pure integer arithmetic (`i128`).
pub fn max_affordable_lots(
    cash_hao: i64,
    price_hao: i64,
    lot_size: u32,
    rate_ppb: i128,
    min_fee_hao: i64,
) -> Result<i64, QuantEngineError> {
    if price_hao <= 0 || lot_size == 0 || min_fee_hao < 0 || rate_ppb < 0 {
        return Err(QuantEngineError::InvalidArgument(
            "invalid order sizing parameters".into(),
        ));
    }
    if cash_hao <= 0 {
        return Ok(0);
    }
    let lot_notional = (price_hao as i128)
        .checked_mul(lot_size as i128)
        .ok_or_else(|| QuantEngineError::NumericOverflow("lot notional overflow".into()))?;
    let cash_128 = cash_hao as i128;
    let mut high = cash_128 / lot_notional;
    if high == 0 {
        return Ok(0);
    }
    let mut low: i128 = 0;

    while low < high {
        let mid = low + (high - low + 1) / 2;
        let notional = mid
            .checked_mul(lot_notional)
            .ok_or_else(|| QuantEngineError::NumericOverflow("order notional overflow".into()))?;
        let prop_fee = notional
            .checked_mul(rate_ppb)
            .and_then(|v| v.checked_add(RATE_SCALE / 2))
            .map(|v| v / RATE_SCALE)
            .ok_or_else(|| QuantEngineError::NumericOverflow("order fee overflow".into()))?;
        let fee = prop_fee.max(min_fee_hao as i128);
        let total = notional
            .checked_add(fee)
            .ok_or_else(|| QuantEngineError::NumericOverflow("order total cost overflow".into()))?;
        if total <= cash_128 {
            low = mid;
        } else {
            high = mid - 1;
        }
    }

    i64::try_from(low).map_err(|_| QuantEngineError::NumericOverflow("lots exceed i64".into()))
}
