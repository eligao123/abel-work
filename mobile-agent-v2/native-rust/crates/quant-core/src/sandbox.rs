use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Instant;

use rhai::packages::{
    ArithmeticPackage, BasicArrayPackage, BasicIteratorPackage, BasicStringPackage, LogicPackage,
    Package,
};
use rhai::{Dynamic, Engine, EvalAltResult};
use serde::{Deserialize, Serialize};

use crate::backtest::CanonicalDigest;
use crate::error::QuantEngineError;
use crate::math::neumaier_sum;

/// Hard upper bound for Rhai operations inside the fail-closed sandbox.
pub const MAX_SANDBOX_OPS: u64 = 500_000;

/// Deterministic sandbox execution output with wall-clock telemetry excluded from `parity_sha256`.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SandboxResult {
    pub signal: f64,
    pub signal_active: bool,
    pub ops_used: u64,
    pub elapsed_micros: u64,
    pub parity_sha256: String,
}

/// Runs a Rhai strategy expression inside a strict `Engine::new_raw()` sandbox.
/// Only basic arithmetic/logic/array/string primitives and read-only market helpers
/// (`ma(period)`, `last_close()`, `bar_count()`) are registered.
pub fn run_sandboxed_strategy(
    closes: &[f64],
    script: &str,
    max_ops: u64,
) -> Result<SandboxResult, QuantEngineError> {
    if script.trim().is_empty() {
        return Err(QuantEngineError::InvalidArgument(
            "script must not be empty".into(),
        ));
    }
    if script.len() > 16 * 1024 {
        return Err(QuantEngineError::SandboxResourceLimit(
            "script source exceeds 16 KiB limit".into(),
        ));
    }
    for (idx, &v) in closes.iter().enumerate() {
        if !v.is_finite() || v <= 0.0 {
            return Err(QuantEngineError::InvalidArgument(format!(
                "closes[{idx}] must be finite and positive"
            )));
        }
    }

    let op_limit = max_ops.clamp(1, MAX_SANDBOX_OPS);
    let shared_closes: Arc<[f64]> = Arc::from(closes);
    let ops_counter = Arc::new(AtomicU64::new(0));

    let mut engine = Engine::new_raw();
    engine.register_global_module(ArithmeticPackage::new().as_shared_module());
    engine.register_global_module(LogicPackage::new().as_shared_module());
    engine.register_global_module(BasicArrayPackage::new().as_shared_module());
    engine.register_global_module(BasicIteratorPackage::new().as_shared_module());
    engine.register_global_module(BasicStringPackage::new().as_shared_module());

    // Strict fail-closed symbol disablement & resource ceilings.
    engine.disable_symbol("eval");
    engine.disable_symbol("print");
    engine.disable_symbol("debug");
    engine.disable_symbol("import");
    engine.disable_symbol("export");
    engine.set_max_operations(op_limit);
    engine.set_max_call_levels(16);
    engine.set_max_expr_depths(32, 16);
    engine.set_max_string_size(4096);
    engine.set_max_array_size(10_000);
    engine.set_max_map_size(256);

    let counter_hook = Arc::clone(&ops_counter);
    engine.on_progress(move |ops| {
        counter_hook.store(ops, Ordering::Relaxed);
        None
    });

    // Read-only market helpers over the immutable close slice.
    let closes_ma = Arc::clone(&shared_closes);
    engine.register_fn("ma", move |period: i64| -> Result<f64, Box<EvalAltResult>> {
        if period < 1 {
            return Err(Box::new(EvalAltResult::ErrorRuntime(
                Dynamic::from("ma period must be >= 1"),
                rhai::Position::NONE,
            )));
        }
        let p = period as usize;
        if p > closes_ma.len() {
            return Err(Box::new(EvalAltResult::ErrorRuntime(
                Dynamic::from(format!(
                    "insufficient bars for ma({p}): have {}",
                    closes_ma.len()
                )),
                rhai::Position::NONE,
            )));
        }
        let slice = &closes_ma[(closes_ma.len() - p)..];
        Ok(neumaier_sum(slice) / (p as f64))
    });

    let closes_last = Arc::clone(&shared_closes);
    engine.register_fn("last_close", move || -> Result<f64, Box<EvalAltResult>> {
        closes_last.last().copied().ok_or_else(|| {
            Box::new(EvalAltResult::ErrorRuntime(
                Dynamic::from("empty close series"),
                rhai::Position::NONE,
            ))
        })
    });

    let closes_len = Arc::clone(&shared_closes);
    engine.register_fn("bar_count", move || -> i64 { closes_len.len() as i64 });

    let started = Instant::now();
    let ast = engine
        .compile(script)
        .map_err(|e| QuantEngineError::SandboxSyntaxError(sanitize_message(&e.to_string())))?;
    let value: Dynamic = engine
        .eval_ast(&ast)
        .map_err(|err| map_rhai_error(*err, op_limit))?;
    let elapsed_micros = u64::try_from(started.elapsed().as_micros()).unwrap_or(u64::MAX);
    let ops_used = ops_counter.load(Ordering::Relaxed);

    let signal = extract_signal(&value)?;
    let signal_active = signal > 0.0;

    // Exclude elapsed_micros so parity_sha256 is bit-identical across runs and architectures.
    let mut digest = CanonicalDigest::new(b"MARS_QUANT_SANDBOX_V1\0");
    digest.update_u64(shared_closes.len() as u64);
    digest.update_f64(signal);
    digest.update_u8(u8::from(signal_active));
    digest.update_u64(ops_used);
    let parity_sha256 = digest.finalize_hex();

    Ok(SandboxResult {
        signal,
        signal_active,
        ops_used,
        elapsed_micros,
        parity_sha256,
    })
}

fn extract_signal(value: &Dynamic) -> Result<f64, QuantEngineError> {
    if let Ok(b) = value.as_bool() {
        return Ok(if b { 1.0 } else { 0.0 });
    }
    if let Ok(i) = value.as_int() {
        return Ok(i as f64);
    }
    if let Ok(f) = value.as_float() {
        if !f.is_finite() {
            return Err(QuantEngineError::SandboxRuntimeError(
                "script returned non-finite float".into(),
            ));
        }
        return Ok(f);
    }
    Err(QuantEngineError::SandboxRuntimeError(format!(
        "unsupported script return type: {}",
        value.type_name()
    )))
}

fn map_rhai_error(err: EvalAltResult, op_limit: u64) -> QuantEngineError {
    match err {
        EvalAltResult::ErrorTooManyOperations(_) => QuantEngineError::OpLimitExceeded {
            limit: op_limit,
        },
        EvalAltResult::ErrorDataTooLarge(kind, _) => {
            QuantEngineError::SandboxResourceLimit(format!("data limit exceeded: {kind}"))
        }
        EvalAltResult::ErrorStackOverflow(_) => {
            QuantEngineError::SandboxResourceLimit("call stack limit exceeded".into())
        }
        EvalAltResult::ErrorFunctionNotFound(name, _) => QuantEngineError::SandboxRuntimeError(
            format!("unauthorized or unknown function: {}", sanitize_message(&name)),
        ),
        EvalAltResult::ErrorParsing(parse_err, _) => {
            QuantEngineError::SandboxSyntaxError(sanitize_message(&parse_err.to_string()))
        }
        EvalAltResult::ErrorArrayBounds(len, idx, _) => QuantEngineError::SandboxRuntimeError(
            format!("array index {idx} out of bounds (len {len})"),
        ),
        EvalAltResult::ErrorStringBounds(len, idx, _) => QuantEngineError::SandboxRuntimeError(
            format!("string index {idx} out of bounds (len {len})"),
        ),
        other => QuantEngineError::SandboxRuntimeError(sanitize_message(&other.to_string())),
    }
}

fn sanitize_message(msg: &str) -> String {
    let cleaned: String = msg
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .take(180)
        .collect();
    cleaned.trim().to_string()
}
