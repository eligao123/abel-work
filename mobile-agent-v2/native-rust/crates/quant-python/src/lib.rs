use pyo3::exceptions::{PyIOError, PyOverflowError, PyRuntimeError, PyValueError};
use pyo3::prelude::*;
use pyo3::types::{PyDict, PyList};

use quant_core::{
    BacktestResult, DatasetSummary, Ma60BacktestParams, Ma60DefenseEvaluation, MkbFreq, MkbLayout,
    QuantEngineError, SandboxResult, TradeSide,
};

fn to_py_err(err: QuantEngineError) -> PyErr {
    match err {
        QuantEngineError::InvalidArgument(m)
        | QuantEngineError::InvalidDatasetId(m)
        | QuantEngineError::SymbolNotFound(m)
        | QuantEngineError::CorruptMkbHeader(m)
        | QuantEngineError::SandboxSyntaxError(m) => PyValueError::new_err(m),
        QuantEngineError::PathTraversalDenied => PyValueError::new_err("path traversal denied"),
        QuantEngineError::IoError(m) => PyIOError::new_err(m),
        QuantEngineError::FileTooLarge { actual, max } => {
            PyValueError::new_err(format!("file too large: {actual} > {max}"))
        }
        QuantEngineError::Crc32Mismatch { expected, actual } => PyValueError::new_err(format!(
            "crc32 mismatch: expected 0x{expected:08x}, got 0x{actual:08x}"
        )),
        QuantEngineError::InsufficientData { required, actual } => {
            PyValueError::new_err(format!("insufficient data: required {required}, actual {actual}"))
        }
        QuantEngineError::NumericOverflow(m) => PyOverflowError::new_err(m),
        QuantEngineError::OpLimitExceeded { limit } => {
            PyRuntimeError::new_err(format!("sandbox op limit exceeded (limit={limit})"))
        }
        QuantEngineError::SandboxResourceLimit(m) | QuantEngineError::SandboxRuntimeError(m) => {
            PyRuntimeError::new_err(m)
        }
        QuantEngineError::LockPoisoned => PyRuntimeError::new_err("internal cache lock poisoned"),
    }
}

fn summary_to_pydict<'py>(py: Python<'py>, s: DatasetSummary) -> PyResult<Bound<'py, PyDict>> {
    let d = PyDict::new(py);
    d.set_item("dataset_id", s.dataset_id)?;
    d.set_item(
        "freq",
        match s.freq {
            MkbFreq::Daily => "Daily",
            MkbFreq::FiveMin => "FiveMin",
        },
    )?;
    d.set_item(
        "layout",
        match s.layout {
            MkbLayout::SymbolMajor => "SymbolMajor",
            MkbLayout::TimeMajor => "TimeMajor",
        },
    )?;
    d.set_item("num_symbols", s.num_symbols)?;
    d.set_item("num_bars", s.num_bars)?;
    d.set_item("flags", s.flags)?;
    d.set_item("payload_crc32", s.payload_crc32)?;
    d.set_item("file_bytes", s.file_bytes)?;
    d.set_item("symbols", s.symbols)?;
    Ok(d)
}

fn defense_to_pydict<'py>(
    py: Python<'py>,
    e: Ma60DefenseEvaluation,
) -> PyResult<Bound<'py, PyDict>> {
    let d = PyDict::new(py);
    d.set_item("latest_close", e.latest_close)?;
    d.set_item("latest_ma60", e.latest_ma60)?;
    d.set_item("above_ma60", e.above_ma60)?;
    d.set_item("deviation_pct", e.deviation_pct)?;
    d.set_item("min_efficient_order_yuan", e.min_efficient_order_yuan)?;
    Ok(d)
}

fn backtest_to_pydict<'py>(py: Python<'py>, r: BacktestResult) -> PyResult<Bound<'py, PyDict>> {
    let d = PyDict::new(py);
    d.set_item("symbol", r.symbol)?;
    d.set_item("bars_evaluated", r.bars_evaluated)?;
    d.set_item("skipped_invalid_bars", r.skipped_invalid_bars)?;
    d.set_item("initial_cash_hao", r.initial_cash_hao)?;
    d.set_item("final_cash_hao", r.final_cash_hao)?;
    d.set_item("final_shares", r.final_shares)?;
    d.set_item("final_equity_hao", r.final_equity_hao)?;
    d.set_item("final_equity_yuan", r.final_equity_yuan)?;
    d.set_item("total_commission_hao", r.total_commission_hao)?;
    d.set_item("total_commission_yuan", r.total_commission_yuan)?;
    d.set_item("total_return_pct", r.total_return_pct)?;
    d.set_item("max_drawdown_pct", r.max_drawdown_pct)?;
    d.set_item("sharpe_ratio", r.sharpe_ratio)?;
    d.set_item("win_rate_pct", r.win_rate_pct)?;
    d.set_item("trade_count", r.trade_count)?;

    let trades = PyList::empty(py);
    for t in r.trades {
        let td = PyDict::new(py);
        td.set_item("bar_index", t.bar_index)?;
        td.set_item("timestamp", t.timestamp)?;
        td.set_item(
            "side",
            match t.side {
                TradeSide::Buy => "BUY",
                TradeSide::Sell => "SELL",
            },
        )?;
        td.set_item("shares", t.shares)?;
        td.set_item("price_hao", t.price_hao)?;
        td.set_item("notional_hao", t.notional_hao)?;
        td.set_item("commission_hao", t.commission_hao)?;
        trades.append(td)?;
    }
    d.set_item("trades", trades)?;

    let curve = PyList::empty(py);
    for p in r.equity_curve {
        let pd = PyDict::new(py);
        pd.set_item("bar_index", p.bar_index)?;
        pd.set_item("timestamp", p.timestamp)?;
        pd.set_item("equity_hao", p.equity_hao)?;
        pd.set_item("equity_yuan", p.equity_yuan)?;
        curve.append(pd)?;
    }
    d.set_item("equity_curve", curve)?;
    d.set_item("parity_sha256", r.parity_sha256)?;
    Ok(d)
}

fn sandbox_to_pydict<'py>(py: Python<'py>, s: SandboxResult) -> PyResult<Bound<'py, PyDict>> {
    let d = PyDict::new(py);
    d.set_item("signal", s.signal)?;
    d.set_item("signal_active", s.signal_active)?;
    d.set_item("ops_used", s.ops_used)?;
    d.set_item("elapsed_micros", s.elapsed_micros)?;
    d.set_item("parity_sha256", s.parity_sha256)?;
    Ok(d)
}

#[pyclass(name = "QuantVault")]
pub struct PyQuantVault {
    inner: quant_core::QuantVault,
}

#[pymethods]
impl PyQuantVault {
    #[staticmethod]
    pub fn open(vault_root_dir: &str) -> PyResult<Self> {
        let inner = quant_core::QuantVault::open(vault_root_dir).map_err(to_py_err)?;
        Ok(Self { inner })
    }

    pub fn verify_and_register<'py>(
        &self,
        py: Python<'py>,
        dataset_id: &str,
    ) -> PyResult<Bound<'py, PyDict>> {
        let summary = self
            .inner
            .verify_and_register(dataset_id)
            .map_err(to_py_err)?;
        summary_to_pydict(py, summary)
    }

    #[pyo3(signature = (dataset_id, symbol, initial_cash_yuan=100_000.0, commission_rate=0.00025, min_fee_yuan=5.0, lot_size=100))]
    pub fn run_ma60_backtest<'py>(
        &self,
        py: Python<'py>,
        dataset_id: &str,
        symbol: &str,
        initial_cash_yuan: f64,
        commission_rate: f64,
        min_fee_yuan: f64,
        lot_size: u32,
    ) -> PyResult<Bound<'py, PyDict>> {
        let params = Ma60BacktestParams {
            symbol: symbol.to_string(),
            initial_cash_yuan,
            commission_rate,
            min_fee_yuan,
            lot_size,
            ma_window: 60,
        };
        let result = self
            .inner
            .run_ma60_backtest(dataset_id, &params)
            .map_err(to_py_err)?;
        backtest_to_pydict(py, result)
    }

    #[pyo3(signature = (dataset_id, symbol, script, max_ops=100_000))]
    pub fn run_rhai_on_dataset<'py>(
        &self,
        py: Python<'py>,
        dataset_id: &str,
        symbol: &str,
        script: &str,
        max_ops: u64,
    ) -> PyResult<Bound<'py, PyDict>> {
        let result = self
            .inner
            .run_rhai_on_dataset(dataset_id, symbol, script, max_ops)
            .map_err(to_py_err)?;
        sandbox_to_pydict(py, result)
    }

    pub fn evict_cache(&self) {
        self.inner.evict_cache();
    }
}

#[pyfunction]
pub fn compute_ma(closes: Vec<f64>, window: u32) -> PyResult<Vec<f64>> {
    quant_core::compute_ma(&closes, window).map_err(to_py_err)
}

#[pyfunction]
#[pyo3(signature = (closes, commission_rate=0.00025, min_fee_yuan=5.0))]
pub fn evaluate_ma60_defense<'py>(
    py: Python<'py>,
    closes: Vec<f64>,
    commission_rate: f64,
    min_fee_yuan: f64,
) -> PyResult<Bound<'py, PyDict>> {
    let eval =
        quant_core::evaluate_ma60_defense(&closes, commission_rate, min_fee_yuan).map_err(to_py_err)?;
    defense_to_pydict(py, eval)
}

#[pyfunction]
#[pyo3(signature = (closes, script, max_ops=100_000))]
pub fn run_sandboxed_strategy<'py>(
    py: Python<'py>,
    closes: Vec<f64>,
    script: &str,
    max_ops: u64,
) -> PyResult<Bound<'py, PyDict>> {
    let res = quant_core::run_sandboxed_strategy(&closes, script, max_ops).map_err(to_py_err)?;
    sandbox_to_pydict(py, res)
}

#[pymodule]
fn mars_quant_py(m: &Bound<'_, PyModule>) -> PyResult<()> {
    m.add_class::<PyQuantVault>()?;
    m.add_function(wrap_pyfunction!(compute_ma, m)?)?;
    m.add_function(wrap_pyfunction!(evaluate_ma60_defense, m)?)?;
    m.add_function(wrap_pyfunction!(run_sandboxed_strategy, m)?)?;
    Ok(())
}
