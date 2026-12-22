use std::collections::BTreeMap;
use std::fs::File;
use std::io::{BufReader, Read};
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};

use crc32fast::Hasher as Crc32Hasher;
use serde::{Deserialize, Serialize};

use crate::backtest::{backtest_ma60_single, BacktestResult, Ma60BacktestParams};
use crate::error::QuantEngineError;
use crate::sandbox::{run_sandboxed_strategy, SandboxResult};

pub const MKB_MAGIC: [u8; 4] = *b"MKB1";
pub const MKB_VERSION: u16 = 1;
pub const MKB_HEADER_BYTES: usize = 64;
pub const SYMBOL_SLOT_BYTES: usize = 24;
pub const SYMBOL_NAME_BYTES: usize = 16;
pub const MAX_VAULT_FILE_BYTES: u64 = 256 * 1024 * 1024; // 256 MiB hard cap

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[repr(u8)]
pub enum MkbFreq {
    Daily = 0,
    FiveMin = 1,
}

impl MkbFreq {
    pub fn from_u8(v: u8) -> Result<Self, QuantEngineError> {
        match v {
            0 => Ok(Self::Daily),
            1 => Ok(Self::FiveMin),
            other => Err(QuantEngineError::CorruptMkbHeader(format!(
                "unsupported freq code {other}"
            ))),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[repr(u8)]
pub enum MkbLayout {
    SymbolMajor = 0,
    TimeMajor = 1,
}

impl MkbLayout {
    pub fn from_u8(v: u8) -> Result<Self, QuantEngineError> {
        match v {
            0 => Ok(Self::SymbolMajor),
            1 => Ok(Self::TimeMajor),
            other => Err(QuantEngineError::CorruptMkbHeader(format!(
                "unsupported layout code {other}"
            ))),
        }
    }
}

/// Fixed symbol slot with PIT (point-in-time) half-open trading index window `[start_idx, end_idx)`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SymbolEntry {
    pub symbol: String,
    pub start_idx: u32,
    pub end_idx: u32,
}

/// Input bundle used by `encode_mkb_v1` to build a standard `.mkb` v1 binary buffer.
#[derive(Debug, Clone)]
pub struct MkbDatasetInput {
    pub freq: MkbFreq,
    pub layout: MkbLayout,
    pub flags: u32,
    pub symbols: Vec<SymbolEntry>,
    pub timestamps: Vec<i64>,
    pub valid_mask: Vec<u8>,
    pub open: Vec<f32>,
    pub high: Vec<f32>,
    pub low: Vec<f32>,
    pub close: Vec<f32>,
    pub volume: Vec<f64>,
    pub amount: Vec<f64>,
}

/// Verified metadata returned by `QuantVault::verify_and_register`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DatasetSummary {
    pub dataset_id: String,
    pub freq: MkbFreq,
    pub layout: MkbLayout,
    pub num_symbols: u32,
    pub num_bars: u32,
    pub flags: u32,
    pub payload_crc32: u32,
    pub file_bytes: u64,
    pub symbols: Vec<String>,
}

/// In-memory SoA dataset safely loaded into Rust heap via `BufReader` (never `mmap`).
#[derive(Debug, Clone)]
pub struct LoadedDataset {
    pub dataset_id: String,
    pub freq: MkbFreq,
    pub layout: MkbLayout,
    pub num_symbols: u32,
    pub num_bars: u32,
    pub flags: u32,
    pub payload_crc32: u32,
    pub file_bytes: u64,
    pub symbols: Vec<SymbolEntry>,
    pub symbol_index: BTreeMap<String, usize>,
    pub timestamps: Vec<i64>,
    pub valid_mask: Vec<u8>,
    pub open: Vec<f32>,
    pub high: Vec<f32>,
    pub low: Vec<f32>,
    pub close: Vec<f32>,
    pub volume: Vec<f64>,
    pub amount: Vec<f64>,
}

impl LoadedDataset {
    pub fn summary(&self) -> DatasetSummary {
        DatasetSummary {
            dataset_id: self.dataset_id.clone(),
            freq: self.freq,
            layout: self.layout,
            num_symbols: self.num_symbols,
            num_bars: self.num_bars,
            flags: self.flags,
            payload_crc32: self.payload_crc32,
            file_bytes: self.file_bytes,
            symbols: self.symbols.iter().map(|s| s.symbol.clone()).collect(),
        }
    }

    pub fn find_symbol(&self, symbol: &str) -> Option<usize> {
        self.symbol_index.get(symbol).copied()
    }

    #[inline]
    pub fn cell_index(&self, sym_idx: usize, bar_idx: usize) -> usize {
        match self.layout {
            MkbLayout::SymbolMajor => sym_idx * (self.num_bars as usize) + bar_idx,
            MkbLayout::TimeMajor => bar_idx * (self.num_symbols as usize) + sym_idx,
        }
    }

    #[inline]
    pub fn is_valid(&self, sym_idx: usize, bar_idx: usize) -> bool {
        let cell = self.cell_index(sym_idx, bar_idx);
        let byte = self.valid_mask[cell >> 3];
        ((byte >> (cell & 7)) & 1) == 1
    }

    #[inline]
    pub fn in_pit_range(&self, sym_idx: usize, bar_idx: usize) -> bool {
        let entry = &self.symbols[sym_idx];
        let idx = bar_idx as u32;
        idx >= entry.start_idx && idx < entry.end_idx
    }

    #[inline]
    pub fn close_at(&self, sym_idx: usize, bar_idx: usize) -> f32 {
        self.close[self.cell_index(sym_idx, bar_idx)]
    }

    /// Extracts valid, PIT-bounded close prices in ascending bar order for a symbol.
    pub fn valid_closes_for_symbol(&self, symbol: &str) -> Result<Vec<f64>, QuantEngineError> {
        let sym_idx = self
            .find_symbol(symbol)
            .ok_or_else(|| QuantEngineError::SymbolNotFound(symbol.to_string()))?;
        let entry = &self.symbols[sym_idx];
        let start = entry.start_idx as usize;
        let end = entry.end_idx as usize;
        let mut closes = Vec::with_capacity(end.saturating_sub(start));
        for bar_idx in start..end {
            if !self.is_valid(sym_idx, bar_idx) {
                continue;
            }
            let c = self.close_at(sym_idx, bar_idx) as f64;
            if !c.is_finite() || c <= 0.0 {
                return Err(QuantEngineError::CorruptMkbHeader(format!(
                    "non-finite or non-positive close at bar {bar_idx}"
                )));
            }
            closes.push(c);
        }
        Ok(closes)
    }
}

/// Validates that `dataset_id` matches `^[a-zA-Z0-9_-]{1,64}$`.
pub fn validate_dataset_id(dataset_id: &str) -> Result<(), QuantEngineError> {
    if dataset_id.is_empty() || dataset_id.len() > 64 {
        return Err(QuantEngineError::InvalidDatasetId(
            "dataset_id length must be 1..=64".into(),
        ));
    }
    if !dataset_id
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    {
        return Err(QuantEngineError::InvalidDatasetId(
            "dataset_id may only contain [a-zA-Z0-9_-]".into(),
        ));
    }
    Ok(())
}

/// Computes exact expected `.mkb` v1 byte counts using checked arithmetic before any allocation.
fn compute_expected_layout_sizes(
    num_symbols: u32,
    num_bars: u32,
) -> Result<(usize, usize, u64), QuantEngineError> {
    if num_symbols == 0 || num_bars == 0 {
        return Err(QuantEngineError::CorruptMkbHeader(
            "num_symbols and num_bars must be non-zero".into(),
        ));
    }
    let n = num_symbols as u64;
    let t = num_bars as u64;

    let total_cells = n
        .checked_mul(t)
        .ok_or_else(|| QuantEngineError::CorruptMkbHeader("num_symbols * num_bars overflow".into()))?;
    let mask_bytes = total_cells
        .checked_add(7)
        .map(|v| v / 8)
        .ok_or_else(|| QuantEngineError::CorruptMkbHeader("valid_mask size overflow".into()))?;

    let sym_table_bytes = n
        .checked_mul(SYMBOL_SLOT_BYTES as u64)
        .ok_or_else(|| QuantEngineError::CorruptMkbHeader("symbol table size overflow".into()))?;
    let timestamps_bytes = t
        .checked_mul(8)
        .ok_or_else(|| QuantEngineError::CorruptMkbHeader("timestamps size overflow".into()))?;
    // 4 * f32 (16B) + 2 * f64 (16B) = 32 bytes per cell across all six SoA columns
    let columns_bytes = total_cells
        .checked_mul(32)
        .ok_or_else(|| QuantEngineError::CorruptMkbHeader("SoA columns size overflow".into()))?;

    let payload_bytes = sym_table_bytes
        .checked_add(timestamps_bytes)
        .and_then(|v| v.checked_add(mask_bytes))
        .and_then(|v| v.checked_add(columns_bytes))
        .ok_or_else(|| QuantEngineError::CorruptMkbHeader("payload byte size overflow".into()))?;
    let expected_total = (MKB_HEADER_BYTES as u64)
        .checked_add(payload_bytes)
        .ok_or_else(|| QuantEngineError::CorruptMkbHeader("total file size overflow".into()))?;

    if expected_total > MAX_VAULT_FILE_BYTES {
        return Err(QuantEngineError::FileTooLarge {
            actual: expected_total,
            max: MAX_VAULT_FILE_BYTES,
        });
    }

    let cells_usize = usize::try_from(total_cells)
        .map_err(|_| QuantEngineError::CorruptMkbHeader("cell count exceeds usize".into()))?;
    let mask_usize = usize::try_from(mask_bytes)
        .map_err(|_| QuantEngineError::CorruptMkbHeader("mask bytes exceed usize".into()))?;
    Ok((cells_usize, mask_usize, expected_total))
}

/// Pure-Rust `.mkb` v1 encoder for fixture generation and round-trip testing.
pub fn encode_mkb_v1(input: &MkbDatasetInput) -> Result<Vec<u8>, QuantEngineError> {
    let num_symbols = u32::try_from(input.symbols.len())
        .map_err(|_| QuantEngineError::InvalidArgument("too many symbols".into()))?;
    let num_bars = u32::try_from(input.timestamps.len())
        .map_err(|_| QuantEngineError::InvalidArgument("too many bars".into()))?;
    let (total_cells, mask_bytes, expected_total) =
        compute_expected_layout_sizes(num_symbols, num_bars)?;

    if input.valid_mask.len() != mask_bytes
        || input.open.len() != total_cells
        || input.high.len() != total_cells
        || input.low.len() != total_cells
        || input.close.len() != total_cells
        || input.volume.len() != total_cells
        || input.amount.len() != total_cells
    {
        return Err(QuantEngineError::InvalidArgument(
            "input slice lengths do not match num_symbols * num_bars".into(),
        ));
    }

    let mut seen_symbols = BTreeMap::new();
    for entry in &input.symbols {
        let bytes = entry.symbol.as_bytes();
        if bytes.is_empty() || bytes.len() > SYMBOL_NAME_BYTES || bytes.contains(&0) {
            return Err(QuantEngineError::InvalidArgument(format!(
                "symbol '{}' must be 1..=16 UTF-8 bytes without NUL",
                entry.symbol
            )));
        }
        if entry.start_idx > entry.end_idx || entry.end_idx > num_bars {
            return Err(QuantEngineError::InvalidArgument(format!(
                "invalid PIT window [{}, {}) for symbol '{}'",
                entry.start_idx, entry.end_idx, entry.symbol
            )));
        }
        if seen_symbols.insert(entry.symbol.clone(), ()).is_some() {
            return Err(QuantEngineError::InvalidArgument(format!(
                "duplicate symbol '{}'",
                entry.symbol
            )));
        }
    }

    let payload_capacity = (expected_total as usize) - MKB_HEADER_BYTES;
    let mut payload = Vec::with_capacity(payload_capacity);

    for entry in &input.symbols {
        let mut slot = [0u8; SYMBOL_NAME_BYTES];
        let bytes = entry.symbol.as_bytes();
        slot[..bytes.len()].copy_from_slice(bytes);
        payload.extend_from_slice(&slot);
        payload.extend_from_slice(&entry.start_idx.to_le_bytes());
        payload.extend_from_slice(&entry.end_idx.to_le_bytes());
    }
    for &ts in &input.timestamps {
        payload.extend_from_slice(&ts.to_le_bytes());
    }
    payload.extend_from_slice(&input.valid_mask);
    for &v in &input.open {
        payload.extend_from_slice(&v.to_le_bytes());
    }
    for &v in &input.high {
        payload.extend_from_slice(&v.to_le_bytes());
    }
    for &v in &input.low {
        payload.extend_from_slice(&v.to_le_bytes());
    }
    for &v in &input.close {
        payload.extend_from_slice(&v.to_le_bytes());
    }
    for &v in &input.volume {
        payload.extend_from_slice(&v.to_le_bytes());
    }
    for &v in &input.amount {
        payload.extend_from_slice(&v.to_le_bytes());
    }

    debug_assert_eq!(payload.len(), payload_capacity);
    let payload_crc32 = crc32fast::hash(&payload);

    let mut out = Vec::with_capacity(expected_total as usize);
    out.extend_from_slice(&MKB_MAGIC);
    out.extend_from_slice(&MKB_VERSION.to_le_bytes());
    out.push(input.freq as u8);
    out.push(input.layout as u8);
    out.extend_from_slice(&num_symbols.to_le_bytes());
    out.extend_from_slice(&num_bars.to_le_bytes());
    out.extend_from_slice(&input.flags.to_le_bytes());
    out.extend_from_slice(&payload_crc32.to_le_bytes());
    out.extend_from_slice(&[0u8; MKB_HEADER_BYTES - 24]);
    out.extend_from_slice(&payload);

    debug_assert_eq!(out.len(), expected_total as usize);
    Ok(out)
}

/// Streaming reader wrapper that incrementally computes CRC32 while filling typed buffers
/// so we never hold both raw payload bytes and decoded SoA columns in memory simultaneously.
struct CrcReader<R: Read> {
    inner: R,
    hasher: Crc32Hasher,
}

impl<R: Read> CrcReader<R> {
    fn new(inner: R) -> Self {
        Self {
            inner,
            hasher: Crc32Hasher::new(),
        }
    }

    fn read_exact_checked(&mut self, buf: &mut [u8]) -> Result<(), QuantEngineError> {
        self.inner
            .read_exact(buf)
            .map_err(|e| QuantEngineError::IoError(format!("read failed: {}", e.kind())))?;
        self.hasher.update(buf);
        Ok(())
    }

    fn read_f32_vec(&mut self, count: usize) -> Result<Vec<f32>, QuantEngineError> {
        let mut out = Vec::with_capacity(count);
        let mut chunk = [0u8; 4096];
        let mut remaining = count;
        while remaining > 0 {
            let batch = remaining.min(chunk.len() / 4);
            let bytes = batch * 4;
            self.read_exact_checked(&mut chunk[..bytes])?;
            for word in chunk[..bytes].chunks_exact(4) {
                out.push(f32::from_le_bytes([word[0], word[1], word[2], word[3]]));
            }
            remaining -= batch;
        }
        Ok(out)
    }

    fn read_f64_vec(&mut self, count: usize) -> Result<Vec<f64>, QuantEngineError> {
        let mut out = Vec::with_capacity(count);
        let mut chunk = [0u8; 4096];
        let mut remaining = count;
        while remaining > 0 {
            let batch = remaining.min(chunk.len() / 8);
            let bytes = batch * 8;
            self.read_exact_checked(&mut chunk[..bytes])?;
            for word in chunk[..bytes].chunks_exact(8) {
                out.push(f64::from_le_bytes([
                    word[0], word[1], word[2], word[3], word[4], word[5], word[6], word[7],
                ]));
            }
            remaining -= batch;
        }
        Ok(out)
    }

    fn read_i64_vec(&mut self, count: usize) -> Result<Vec<i64>, QuantEngineError> {
        let mut out = Vec::with_capacity(count);
        let mut chunk = [0u8; 4096];
        let mut remaining = count;
        while remaining > 0 {
            let batch = remaining.min(chunk.len() / 8);
            let bytes = batch * 8;
            self.read_exact_checked(&mut chunk[..bytes])?;
            for word in chunk[..bytes].chunks_exact(8) {
                out.push(i64::from_le_bytes([
                    word[0], word[1], word[2], word[3], word[4], word[5], word[6], word[7],
                ]));
            }
            remaining -= batch;
        }
        Ok(out)
    }

    fn finalize(self) -> u32 {
        self.hasher.finalize()
    }
}

fn read_mkb_file(dataset_id: &str, path: &Path) -> Result<LoadedDataset, QuantEngineError> {
    let file =
        File::open(path).map_err(|e| QuantEngineError::IoError(format!("open failed: {}", e.kind())))?;
    let metadata = file
        .metadata()
        .map_err(|e| QuantEngineError::IoError(format!("metadata failed: {}", e.kind())))?;
    let actual_len = metadata.len();
    if actual_len > MAX_VAULT_FILE_BYTES {
        return Err(QuantEngineError::FileTooLarge {
            actual: actual_len,
            max: MAX_VAULT_FILE_BYTES,
        });
    }
    if actual_len < MKB_HEADER_BYTES as u64 {
        return Err(QuantEngineError::CorruptMkbHeader(
            "file smaller than 64-byte header".into(),
        ));
    }

    let mut buf_reader = BufReader::with_capacity(64 * 1024, file);
    let mut header = [0u8; MKB_HEADER_BYTES];
    buf_reader
        .read_exact(&mut header)
        .map_err(|e| QuantEngineError::IoError(format!("header read failed: {}", e.kind())))?;

    if header[0..4] != MKB_MAGIC {
        return Err(QuantEngineError::CorruptMkbHeader(
            "invalid magic bytes (expected MKB1)".into(),
        ));
    }
    let version = u16::from_le_bytes([header[4], header[5]]);
    if version != MKB_VERSION {
        return Err(QuantEngineError::CorruptMkbHeader(format!(
            "unsupported version {version}"
        )));
    }
    let freq = MkbFreq::from_u8(header[6])?;
    let layout = MkbLayout::from_u8(header[7])?;
    let num_symbols = u32::from_le_bytes([header[8], header[9], header[10], header[11]]);
    let num_bars = u32::from_le_bytes([header[12], header[13], header[14], header[15]]);
    let flags = u32::from_le_bytes([header[16], header[17], header[18], header[19]]);
    let expected_crc32 = u32::from_le_bytes([header[20], header[21], header[22], header[23]]);
    if header[24..MKB_HEADER_BYTES].iter().any(|&b| b != 0) {
        return Err(QuantEngineError::CorruptMkbHeader(
            "non-zero reserved header bytes".into(),
        ));
    }

    let (total_cells, mask_bytes, expected_total) =
        compute_expected_layout_sizes(num_symbols, num_bars)?;
    if actual_len != expected_total {
        return Err(QuantEngineError::CorruptMkbHeader(format!(
            "file length mismatch: header expects {expected_total} bytes, actual {actual_len} bytes"
        )));
    }

    let mut reader = CrcReader::new(buf_reader);

    let mut symbols = Vec::with_capacity(num_symbols as usize);
    let mut symbol_index = BTreeMap::new();
    let mut slot_buf = [0u8; SYMBOL_SLOT_BYTES];
    for idx in 0..(num_symbols as usize) {
        reader.read_exact_checked(&mut slot_buf)?;
        let raw_name = &slot_buf[0..SYMBOL_NAME_BYTES];
        let name_end = raw_name
            .iter()
            .position(|&b| b == 0)
            .unwrap_or(SYMBOL_NAME_BYTES);
        if raw_name[name_end..].iter().any(|&b| b != 0) {
            return Err(QuantEngineError::CorruptMkbHeader(
                "non-zero trailing bytes after NUL in symbol slot".into(),
            ));
        }
        let name = std::str::from_utf8(&raw_name[..name_end])
            .map_err(|_| QuantEngineError::CorruptMkbHeader("invalid UTF-8 symbol name".into()))?
            .to_string();
        if name.is_empty() {
            return Err(QuantEngineError::CorruptMkbHeader(
                "empty symbol name".into(),
            ));
        }
        let start_idx = u32::from_le_bytes([slot_buf[16], slot_buf[17], slot_buf[18], slot_buf[19]]);
        let end_idx = u32::from_le_bytes([slot_buf[20], slot_buf[21], slot_buf[22], slot_buf[23]]);
        if start_idx > end_idx || end_idx > num_bars {
            return Err(QuantEngineError::CorruptMkbHeader(format!(
                "invalid PIT range [{start_idx}, {end_idx}) for symbol '{name}'"
            )));
        }
        if symbol_index.insert(name.clone(), idx).is_some() {
            return Err(QuantEngineError::CorruptMkbHeader(format!(
                "duplicate symbol '{name}'"
            )));
        }
        symbols.push(SymbolEntry {
            symbol: name,
            start_idx,
            end_idx,
        });
    }

    let timestamps = reader.read_i64_vec(num_bars as usize)?;
    let mut valid_mask = vec![0u8; mask_bytes];
    reader.read_exact_checked(&mut valid_mask)?;

    let open = reader.read_f32_vec(total_cells)?;
    let high = reader.read_f32_vec(total_cells)?;
    let low = reader.read_f32_vec(total_cells)?;
    let close = reader.read_f32_vec(total_cells)?;
    let volume = reader.read_f64_vec(total_cells)?;
    let amount = reader.read_f64_vec(total_cells)?;

    let actual_crc32 = reader.finalize();
    if actual_crc32 != expected_crc32 {
        return Err(QuantEngineError::Crc32Mismatch {
            expected: expected_crc32,
            actual: actual_crc32,
        });
    }

    Ok(LoadedDataset {
        dataset_id: dataset_id.to_string(),
        freq,
        layout,
        num_symbols,
        num_bars,
        flags,
        payload_crc32: actual_crc32,
        file_bytes: actual_len,
        symbols,
        symbol_index,
        timestamps,
        valid_mask,
        open,
        high,
        low,
        close,
        volume,
        amount,
    })
}

/// Directory-jailed, single-slot cached vault for `.mkb` v1 market datasets.
#[derive(Debug)]
pub struct QuantVault {
    root_dir: PathBuf,
    cache: RwLock<Option<Arc<LoadedDataset>>>,
}

impl QuantVault {
    /// Opens a vault locked strictly to `vault_root_dir`.
    pub fn open(vault_root_dir: impl AsRef<Path>) -> Result<Self, QuantEngineError> {
        let canonical = vault_root_dir.as_ref().canonicalize().map_err(|e| {
            QuantEngineError::IoError(format!("vault root unavailable: {}", e.kind()))
        })?;
        if !canonical.is_dir() {
            return Err(QuantEngineError::InvalidArgument(
                "vault_root_dir must be a directory".into(),
            ));
        }
        Ok(Self {
            root_dir: canonical,
            cache: RwLock::new(None),
        })
    }

    pub fn root_dir(&self) -> &Path {
        &self.root_dir
    }

    /// Evicts the single-slot dataset cache to release native heap (e.g. Android `onTrimMemory`).
    pub fn evict_cache(&self) {
        if let Ok(mut guard) = self.cache.write() {
            *guard = None;
        }
    }

    /// Returns true if a dataset is currently resident in the single-slot cache.
    pub fn is_cached(&self, dataset_id: &str) -> bool {
        self.cache
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|d| d.dataset_id == dataset_id))
            .unwrap_or(false)
    }

    fn resolve_dataset_path(&self, dataset_id: &str) -> Result<PathBuf, QuantEngineError> {
        validate_dataset_id(dataset_id)?;
        let candidate = self.root_dir.join(format!("{dataset_id}.mkb"));
        let canonical = candidate.canonicalize().map_err(|e| {
            QuantEngineError::IoError(format!("dataset not accessible: {}", e.kind()))
        })?;
        if !canonical.starts_with(&self.root_dir) {
            return Err(QuantEngineError::PathTraversalDenied);
        }
        if !canonical.is_file() {
            return Err(QuantEngineError::InvalidArgument(
                "resolved dataset path is not a regular file".into(),
            ));
        }
        Ok(canonical)
    }

    /// Verifies file bounds, header, and CRC32 from disk, installs the dataset into the
    /// single-slot cache, and returns its verified summary.
    pub fn verify_and_register(&self, dataset_id: &str) -> Result<DatasetSummary, QuantEngineError> {
        let path = self.resolve_dataset_path(dataset_id)?;
        let loaded = Arc::new(read_mkb_file(dataset_id, &path)?);
        let summary = loaded.summary();
        let mut guard = self
            .cache
            .write()
            .map_err(|_| QuantEngineError::LockPoisoned)?;
        *guard = Some(loaded);
        Ok(summary)
    }

    /// Loads `dataset_id` from the single-slot cache or reads and verifies it from disk.
    pub fn load_dataset(&self, dataset_id: &str) -> Result<Arc<LoadedDataset>, QuantEngineError> {
        validate_dataset_id(dataset_id)?;
        {
            let guard = self
                .cache
                .read()
                .map_err(|_| QuantEngineError::LockPoisoned)?;
            if let Some(existing) = guard.as_ref() {
                if existing.dataset_id == dataset_id {
                    return Ok(Arc::clone(existing));
                }
            }
        }
        let path = self.resolve_dataset_path(dataset_id)?;
        let loaded = Arc::new(read_mkb_file(dataset_id, &path)?);
        let mut guard = self
            .cache
            .write()
            .map_err(|_| QuantEngineError::LockPoisoned)?;
        *guard = Some(Arc::clone(&loaded));
        Ok(loaded)
    }

    /// Runs the deterministic MA60 single-symbol A-share backtest against `dataset_id`.
    pub fn run_ma60_backtest(
        &self,
        dataset_id: &str,
        params: &Ma60BacktestParams,
    ) -> Result<BacktestResult, QuantEngineError> {
        let dataset = self.load_dataset(dataset_id)?;
        backtest_ma60_single(&dataset, params)
    }

    /// Executes a fail-closed Rhai strategy script against valid PIT-filtered closes of `symbol`.
    pub fn run_rhai_on_dataset(
        &self,
        dataset_id: &str,
        symbol: &str,
        script: &str,
        max_ops: u64,
    ) -> Result<SandboxResult, QuantEngineError> {
        let dataset = self.load_dataset(dataset_id)?;
        let closes = dataset.valid_closes_for_symbol(symbol)?;
        run_sandboxed_strategy(&closes, script, max_ops)
    }
}
