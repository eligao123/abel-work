//! Content-taint defenses: explicit local-only markers, deterministic
//! CJK-aware Winnowing fingerprints (no plaintext retained), and the opaque
//! payload / attachment gate.

use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::sync::RwLock;
use unicode_normalization::UnicodeNormalization;

use crate::proxy::{now_ms_u64, sha256_hex, ProxyError};

pub const DEFAULT_TTL_MS: u64 = 24 * 60 * 60 * 1_000;
pub const DEFAULT_BUCKET_CAPACITY: usize = 32;
pub const CJK_K: usize = 10;
pub const CJK_W: usize = 5;
pub const DEFAULT_K: usize = 16;
pub const DEFAULT_W: usize = 8;
pub const MIN_HITS: usize = 2;
pub const BASE64_MIN_RUN: usize = 1_024;
pub const HEX_MIN_RUN: usize = 512;

const ZERO_WIDTH_CHARS: [char; 6] = [
    '\u{200B}', '\u{200C}', '\u{200D}', '\u{2060}', '\u{FEFF}', '\u{00AD}',
];
const EXPLICIT_MARKERS: [&str; 3] = [
    "abel:scope=local_only",
    "includelocalonly=true",
    "\"includelocalonly\":true",
];
const FORBIDDEN_ATTACHMENT_TYPES: [&str; 6] = [
    "image",
    "image_url",
    "document",
    "file",
    "input_file",
    "input_image",
];

const POLY_BASE: u64 = 0x9e37_79b1_85eb_ca87;

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct TaintScanResult {
    pub explicit_local_marker: bool,
    pub matched_doc_hashes: Vec<String>,
}

impl TaintScanResult {
    pub fn is_match(&self) -> bool {
        self.explicit_local_marker || !self.matched_doc_hashes.is_empty()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct StoredDoc {
    fingerprints: Vec<u64>,
    expires_at_ms: u64,
}

#[derive(Debug, Default)]
struct StoreInner {
    docs: HashMap<String, StoredDoc>,
    buckets: HashMap<u64, Vec<String>>,
}

#[derive(Debug)]
pub struct TaintScanner {
    inner: RwLock<StoreInner>,
    bucket_capacity: usize,
    default_ttl_ms: u64,
}

impl Default for TaintScanner {
    fn default() -> Self {
        Self::new()
    }
}

impl TaintScanner {
    pub fn new() -> Self {
        Self::with_limits(DEFAULT_BUCKET_CAPACITY, DEFAULT_TTL_MS)
    }

    pub fn with_limits(bucket_capacity: usize, default_ttl_ms: u64) -> Self {
        Self {
            inner: RwLock::new(StoreInner::default()),
            bucket_capacity: bucket_capacity.max(1),
            default_ttl_ms: default_ttl_ms.max(1),
        }
    }

    pub fn register_document(&self, text: &str, now_ms: u64) -> Result<String, ProxyError> {
        self.register_document_with_ttl(text, self.default_ttl_ms, now_ms)
    }

    pub fn register_document_with_ttl(
        &self,
        text: &str,
        ttl_ms: u64,
        now_ms: u64,
    ) -> Result<String, ProxyError> {
        let normalized = normalize_text(text);
        let fingerprints = winnow_fingerprints(&normalized);
        let doc_hash = sha256_hex(normalized.as_bytes());
        let expires_at_ms = now_ms.saturating_add(ttl_ms.max(1));
        let mut guard = self.inner.write().map_err(|_| ProxyError::LockPoisoned)?;
        purge_expired(&mut guard, now_ms);
        remove_doc(&mut guard, &doc_hash);
        for fingerprint in &fingerprints {
            loop {
                let at_capacity = match guard.buckets.get(fingerprint) {
                    Some(bucket) => bucket.len() >= self.bucket_capacity,
                    None => false,
                };
                if !at_capacity {
                    break;
                }
                let oldest = match guard
                    .buckets
                    .get(fingerprint)
                    .and_then(|bucket| bucket.first().cloned())
                {
                    Some(doc_hash) => doc_hash,
                    None => break,
                };
                remove_doc(&mut guard, &oldest);
            }
        }
        guard.docs.insert(
            doc_hash.clone(),
            StoredDoc {
                fingerprints: fingerprints.clone(),
                expires_at_ms,
            },
        );
        for fingerprint in fingerprints {
            guard
                .buckets
                .entry(fingerprint)
                .or_default()
                .push(doc_hash.clone());
        }
        Ok(doc_hash)
    }

    pub fn scan_text(&self, text: &str, now_ms: u64) -> Result<TaintScanResult, ProxyError> {
        let normalized = normalize_text(text);
        let explicit_local_marker = scan_explicit_local_marker_normalized(&normalized);
        let query_fingerprints = winnow_fingerprints(&normalized);
        let mut guard = self.inner.write().map_err(|_| ProxyError::LockPoisoned)?;
        purge_expired(&mut guard, now_ms);
        let mut counts: HashMap<String, usize> = HashMap::new();
        for fingerprint in query_fingerprints {
            if let Some(bucket) = guard.buckets.get(&fingerprint) {
                for doc_hash in bucket {
                    *counts.entry(doc_hash.clone()).or_insert(0) += 1;
                }
            }
        }
        let mut matched_doc_hashes: Vec<String> = counts
            .into_iter()
            .filter_map(|(doc_hash, hits)| (hits >= MIN_HITS).then_some(doc_hash))
            .collect();
        matched_doc_hashes.sort();
        Ok(TaintScanResult {
            explicit_local_marker,
            matched_doc_hashes,
        })
    }

    pub fn has_active_fingerprints(&self) -> Result<bool, ProxyError> {
        self.has_active_fingerprints_at(now_ms_u64())
    }

    pub fn has_active_fingerprints_at(&self, now_ms: u64) -> Result<bool, ProxyError> {
        let mut guard = self.inner.write().map_err(|_| ProxyError::LockPoisoned)?;
        purge_expired(&mut guard, now_ms);
        Ok(!guard.docs.is_empty())
    }

    pub fn active_document_count(&self, now_ms: u64) -> Result<usize, ProxyError> {
        let mut guard = self.inner.write().map_err(|_| ProxyError::LockPoisoned)?;
        purge_expired(&mut guard, now_ms);
        Ok(guard.docs.len())
    }

    pub fn clear(&self) -> Result<(), ProxyError> {
        let mut guard = self.inner.write().map_err(|_| ProxyError::LockPoisoned)?;
        guard.docs.clear();
        guard.buckets.clear();
        Ok(())
    }

    pub fn scan_opaque_payload(
        &self,
        payload: &str,
        strict_privacy_mode: bool,
    ) -> Result<Option<String>, ProxyError> {
        let enabled = self.has_active_fingerprints()? || strict_privacy_mode;
        Ok(scan_opaque_payload(payload, enabled))
    }
}

pub fn scan_opaque_payload(payload: &str, enabled: bool) -> Option<String> {
    if !enabled {
        return None;
    }
    if has_long_hex_run(payload) {
        return Some("BLOCK_OPAQUE_PAYLOAD".to_string());
    }
    if has_long_base64_run(payload) {
        return Some("BLOCK_OPAQUE_PAYLOAD".to_string());
    }
    if has_forbidden_attachment(payload) {
        return Some("BLOCK_ATTACHMENT".to_string());
    }
    None
}

pub fn normalize_text(input: &str) -> String {
    let without_tags = strip_markup_tags(input);
    let normalized: String = without_tags.nfkc().collect();
    let mut out = String::with_capacity(normalized.len());
    let mut in_space = true;
    for ch in normalized.chars() {
        if ZERO_WIDTH_CHARS.contains(&ch) {
            continue;
        }
        if ch.is_whitespace() {
            if !in_space && !out.is_empty() {
                out.push(' ');
            }
            in_space = true;
        } else {
            for lower in ch.to_lowercase() {
                out.push(lower);
            }
            in_space = false;
        }
    }
    if out.ends_with(' ') {
        out.pop();
    }
    out
}

pub fn scan_explicit_local_marker(text: &str) -> bool {
    let normalized = normalize_text(text);
    scan_explicit_local_marker_normalized(&normalized)
}

/// Removes simple HTML/XML-style markup tags before normalization so tag
/// wrappers cannot break fingerprint or marker matching.
fn strip_markup_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    while let Some(ch) = chars.next() {
        if ch == '<' {
            let mut candidate = String::new();
            let mut closed = false;
            while let Some(next) = chars.peek().copied() {
                if next == '>' {
                    chars.next();
                    closed = true;
                    break;
                }
                if next == '<' || candidate.len() > 128 {
                    break;
                }
                candidate.push(next);
                chars.next();
            }
            if closed {
                out.push(' ');
            } else {
                out.push('<');
                out.push_str(&candidate);
            }
        } else {
            out.push(ch);
        }
    }
    out
}

fn scan_explicit_local_marker_normalized(normalized: &str) -> bool {
    let compact: String = normalized.chars().filter(|ch| !ch.is_whitespace()).collect();
    EXPLICIT_MARKERS
        .iter()
        .any(|marker| normalized.contains(marker) || compact.contains(marker))
}

pub fn is_cjk_char(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3040..=0x30FF
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xAC00..=0xD7AF
            | 0xF900..=0xFAFF
            | 0x20000..=0x2FA1F
    )
}

fn winnow_params(normalized: &str) -> (usize, usize) {
    // Measure CJK ratio over meaningful alphanumeric/CJK characters so JSON
    // envelopes and punctuation cannot flip a short Chinese request to the
    // English k=16 parameters.
    let meaningful = filtered_chars(normalized);
    if meaningful.is_empty() {
        return (DEFAULT_K, DEFAULT_W);
    }
    let cjk = meaningful
        .iter()
        .filter(|ch| is_cjk_char(**ch))
        .count() as f64;
    let ratio = cjk / meaningful.len() as f64;
    if ratio > 0.30 {
        (CJK_K, CJK_W)
    } else {
        (DEFAULT_K, DEFAULT_W)
    }
}

fn filtered_chars(normalized: &str) -> Vec<char> {
    normalized
        .chars()
        .filter(|ch| is_cjk_char(*ch) || ch.is_alphanumeric())
        .collect()
}

fn splitmix64(mut value: u64) -> u64 {
    value = value.wrapping_add(0x9e37_79b9_7f4a_7c15);
    value = (value ^ (value >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
    value = (value ^ (value >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
    value ^ (value >> 31)
}

fn pow_base(mut exponent: usize) -> u64 {
    let mut result = 1u64;
    let mut base = POLY_BASE;
    while exponent > 0 {
        if exponent & 1 == 1 {
            result = result.wrapping_mul(base);
        }
        base = base.wrapping_mul(base);
        exponent >>= 1;
    }
    result
}

fn rolling_kgram_hashes(chars: &[char], k: usize) -> Vec<u64> {
    if k == 0 || chars.len() < k {
        return Vec::new();
    }
    let high_power = pow_base(k - 1);
    let mut hash = 0u64;
    for &ch in &chars[..k] {
        hash = hash
            .wrapping_mul(POLY_BASE)
            .wrapping_add((ch as u64).wrapping_add(1));
    }
    let mut hashes = Vec::with_capacity(chars.len() - k + 1);
    hashes.push(splitmix64(hash));
    for index in k..chars.len() {
        let outgoing = (chars[index - k] as u64).wrapping_add(1);
        let incoming = (chars[index] as u64).wrapping_add(1);
        hash = hash
            .wrapping_sub(outgoing.wrapping_mul(high_power))
            .wrapping_mul(POLY_BASE)
            .wrapping_add(incoming);
        hashes.push(splitmix64(hash));
    }
    hashes
}

/// Deterministic Winnowing over k-gram polynomial hashes mixed with SplitMix64.
/// Returns only 64-bit fingerprints; the caller never persists source text.
pub fn winnow_fingerprints(normalized: &str) -> Vec<u64> {
    let (k, w) = winnow_params(normalized);
    let chars = filtered_chars(normalized);
    let hashes = rolling_kgram_hashes(&chars, k);
    if hashes.is_empty() {
        return Vec::new();
    }
    let window = w.max(1).min(hashes.len());
    let mut selected = Vec::new();
    for start in 0..=hashes.len() - window {
        let slice = &hashes[start..start + window];
        let mut min_index = 0usize;
        for index in 1..slice.len() {
            if slice[index] <= slice[min_index] {
                min_index = index;
            }
        }
        selected.push(slice[min_index]);
    }
    selected.sort_unstable();
    selected.dedup();
    selected
}

fn purge_expired(inner: &mut StoreInner, now_ms: u64) {
    let expired: Vec<String> = inner
        .docs
        .iter()
        .filter_map(|(doc_hash, doc)| (doc.expires_at_ms <= now_ms).then_some(doc_hash.clone()))
        .collect();
    for doc_hash in expired {
        remove_doc(inner, &doc_hash);
    }
}

fn remove_doc(inner: &mut StoreInner, doc_hash: &str) {
    if let Some(doc) = inner.docs.remove(doc_hash) {
        for fingerprint in doc.fingerprints {
            let empty = match inner.buckets.get_mut(&fingerprint) {
                Some(bucket) => {
                    bucket.retain(|candidate| candidate != doc_hash);
                    bucket.is_empty()
                }
                None => false,
            };
            if empty {
                inner.buckets.remove(&fingerprint);
            }
        }
    }
}

fn has_long_hex_run(payload: &str) -> bool {
    let bytes = payload.as_bytes();
    let mut index = 0usize;
    while index < bytes.len() {
        if is_hex_byte(bytes[index]) {
            let start = index;
            while index < bytes.len() && is_hex_byte(bytes[index]) {
                index += 1;
            }
            if index - start >= HEX_MIN_RUN {
                return true;
            }
        } else {
            index += 1;
        }
    }
    false
}

fn has_long_base64_run(payload: &str) -> bool {
    let bytes = payload.as_bytes();
    let mut index = 0usize;
    while index < bytes.len() {
        if is_base64_byte(bytes[index]) {
            let start = index;
            while index < bytes.len() && is_base64_byte(bytes[index]) {
                index += 1;
            }
            if index - start >= BASE64_MIN_RUN {
                let run = &payload[start..index];
                if is_valid_base64_run(run) && base64_entropy_ok(run) {
                    return true;
                }
            }
        } else {
            index += 1;
        }
    }
    false
}

fn is_hex_byte(byte: u8) -> bool {
    byte.is_ascii_hexdigit()
}

fn is_base64_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || matches!(byte, b'+' | b'/' | b'=')
}

fn is_valid_base64_run(run: &str) -> bool {
    if let Some(eq_index) = run.find('=') {
        if run.len() - eq_index > 2 {
            return false;
        }
        if !run[eq_index..].bytes().all(|byte| byte == b'=') {
            return false;
        }
    }
    true
}

fn base64_entropy_ok(run: &str) -> bool {
    let mut counts = [0usize; 256];
    let mut total = 0usize;
    let mut distinct = 0usize;
    for byte in run.bytes().filter(|byte| *byte != b'=') {
        if counts[byte as usize] == 0 {
            distinct += 1;
        }
        counts[byte as usize] += 1;
        total += 1;
    }
    if total == 0 || distinct < 8 {
        return false;
    }
    let mut entropy = 0.0f64;
    for count in counts.into_iter().filter(|count| *count > 0) {
        let probability = count as f64 / total as f64;
        entropy -= probability * probability.log2();
    }
    entropy >= 2.0
}

fn has_forbidden_attachment(payload: &str) -> bool {
    if let Ok(value) = serde_json::from_str::<Value>(payload) {
        return value_has_forbidden_attachment(&value);
    }
    // Fallback for truncated/non-JSON bodies that still embed a data URI.
    payload.contains("\"data:") && payload.contains(";base64,")
}

fn value_has_forbidden_attachment(value: &Value) -> bool {
    match value {
        Value::Object(map) => {
            if let Some(Value::String(kind)) = map.get("type") {
                if FORBIDDEN_ATTACHMENT_TYPES.contains(&kind.as_str()) {
                    return true;
                }
            }
            for (_, child) in map {
                if let Value::String(text) = child {
                    if text.starts_with("data:") && text.contains(";base64,") {
                        return true;
                    }
                }
                if value_has_forbidden_attachment(child) {
                    return true;
                }
            }
            false
        }
        Value::Array(items) => items.iter().any(value_has_forbidden_attachment),
        Value::String(text) => text.starts_with("data:") && text.contains(";base64,"),
        _ => false,
    }
}

/// Exposed for unit diagnostics/tests without retaining source text.
pub fn fingerprint_set_size(normalized: &str) -> usize {
    let unique: HashSet<u64> = winnow_fingerprints(normalized).into_iter().collect();
    unique.len()
}
