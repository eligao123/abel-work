//! Local LLM proxy core: session ledger, taint defenses, SSE auditing, and
//! UDS-fronted Axum router. Every public entry point fails closed on lock
//! poisoning and never persists plaintext prompts or credentials.

pub mod ledger;
pub mod server;
pub mod sse;
pub mod taint;
pub mod uds_bridge;

use sha2::{Digest, Sha256};
use std::fmt;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::storage::hex_encode;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProxyError {
    LockPoisoned,
    Sqlite(String),
    Io(String),
    InvalidInput(String),
    Unauthorized,
    SessionExpired,
    SessionRevoked,
    SessionNotFound,
    RecordNotFound,
    BudgetExceeded(i64),
    Blocked(String),
    Config(String),
    LocalBackendUnavailable,
    Upstream(String),
}

impl fmt::Display for ProxyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::LockPoisoned => write!(f, "internal lock poisoned"),
            Self::Sqlite(detail) => write!(f, "ledger sqlite error: {detail}"),
            Self::Io(detail) => write!(f, "io error: {detail}"),
            Self::InvalidInput(detail) => write!(f, "invalid input: {detail}"),
            Self::Unauthorized => write!(f, "unauthorized"),
            Self::SessionExpired => write!(f, "session expired"),
            Self::SessionRevoked => write!(f, "session revoked"),
            Self::SessionNotFound => write!(f, "session not found"),
            Self::RecordNotFound => write!(f, "ledger record not found"),
            Self::BudgetExceeded(seq_id) => write!(f, "budget exceeded at ledger record {seq_id}"),
            Self::Blocked(code) => write!(f, "blocked: {code}"),
            Self::Config(detail) => write!(f, "proxy configuration error: {detail}"),
            Self::LocalBackendUnavailable => write!(f, "local backend unavailable"),
            Self::Upstream(detail) => write!(f, "upstream error: {detail}"),
        }
    }
}

impl std::error::Error for ProxyError {}

impl From<rusqlite::Error> for ProxyError {
    fn from(error: rusqlite::Error) -> Self {
        Self::Sqlite(error.to_string())
    }
}

impl From<std::io::Error> for ProxyError {
    fn from(error: std::io::Error) -> Self {
        Self::Io(error.to_string())
    }
}

pub(crate) fn sha256_hex(bytes: &[u8]) -> String {
    hex_encode(&Sha256::digest(bytes))
}

pub(crate) fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(i64::MAX as u128) as i64)
        .unwrap_or(0)
}

pub(crate) fn now_ms_u64() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(u64::MAX as u128) as u64)
        .unwrap_or(0)
}

pub(crate) fn elapsed_ms(started: std::time::Instant) -> i64 {
    started.elapsed().as_millis().min(i64::MAX as u128) as i64
}

/// Builds a fail-closed `ExtManager` taint hook that atomically registers
/// returned `local_only` chunk fingerprints and latches the calling session
/// to `LOCAL_ONLY_LATCHED` before tool output is returned to the caller.
pub fn make_local_rag_taint_hook(
    ledger: std::sync::Arc<ledger::Ledger>,
    taint: std::sync::Arc<taint::TaintScanner>,
) -> crate::ext::TaintHook {
    std::sync::Arc::new(move |event: &crate::ext::LocalOnlyTaintEvent| {
        let now_u64 = now_ms_u64();
        for (_doc_hash, text) in &event.chunks {
            if !text.trim().is_empty() {
                taint
                    .register_document(text, now_u64)
                    .map_err(|err| err.to_string())?;
            }
        }
        if let Some(session_id) = event.session_id.as_deref() {
            ledger
                .latch_session_taint(session_id, "LOCAL_RAG_HIT", now_ms())
                .map_err(|err| err.to_string())?;
        }
        Ok(())
    })
}
