//! Host-side `/plan` gather-broadcast engine (PLAN-M1).
//!
//! The engine scouts a bounded, redacted read-only evidence pack in-process,
//! enforces a single pre-broadcast privacy gate backed by the existing proxy
//! ledger and taint scanner, broadcasts the goal to 2+ planning seats with
//! atomic budget reservations, performs at most one deterministic structured
//! evidence refill hop, and freezes an immutable approval-bound plan artifact
//! in the v3 approval ledger CAS store.

use std::fmt;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};

use crate::proxy::server::TargetScope;
use crate::proxy::sse::ProtocolKind;
use crate::proxy::ProxyError;
use crate::sandbox::SandboxError;

pub mod artifact;
pub mod broadcast;
pub mod evidence;
pub mod fsm;
pub mod scout;

pub use artifact::{FrozenPlanArtifact, PlanArtifactBundle};
pub use broadcast::{
    AuditedSseStream, BroadcastRound, PreBroadcastGateOutcome, SeatOutput, SeatRunResult,
    SeatRisk,
};
pub use evidence::{
    EvidencePack, EvidenceSlice, EvidenceTreeEntry, ReadSliceResult, SearchHit, WorkspaceSnapshot,
    DEFAULT_EVIDENCE_BUDGET_TOKENS, P0_BUDGET_PERCENT, P1_BUDGET_PERCENT, P2_BUDGET_PERCENT,
    SCOUT_HYPOTHESIS_MAX_TOKENS,
};
pub use fsm::{PlanOutcome, PlannerEngine};

pub const PRIVACY_MODE_CLOUD_MULTI_SEAT: &str = "CLOUD_MULTI_SEAT";
pub const PRIVACY_MODE_LOCAL_DEGRADED_SINGLE: &str = "LOCAL_DEGRADED_SINGLE";
pub const PRIVACY_MODE_LOCAL_BLOCKED_NO_BACKEND: &str = "LOCAL_BLOCKED_NO_BACKEND";

pub const DEGRADATION_REASON_LOCAL_ONLY_SEAT_PRUNED: &str = "LOCAL_ONLY_SEAT_PRUNED";
pub const DEGRADATION_REASON_PARTIAL_QUORUM: &str = "PARTIAL_QUORUM_SEAT_LOST";
pub const DEGRADATION_REASON_SEAT_TIMEOUT: &str = "PARTIAL_QUORUM_SEAT_TIMEOUT";

pub const ERROR_CODE_WORKSPACE_REV_DRIFT: &str = "ERR_WORKSPACE_REV_DRIFT";
pub const ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE: &str = "ABEL_LOCAL_BACKEND_UNAVAILABLE";
pub const ERROR_CODE_BLOCK_BUDGET: &str = "BLOCK_BUDGET";
pub const ERROR_CODE_SEAT_TIMEOUT: &str = "SEAT_TIMEOUT";
pub const ERROR_CODE_UPSTREAM_ERROR: &str = "UPSTREAM_ERROR";
pub const ERROR_CODE_TAINT_BLOCKED: &str = "TAINT_BLOCKED";

pub const STAGE_SCOUTING: &str = "SCOUTING";
pub const STAGE_PRIVACY_GATE: &str = "PRIVACY_GATE";
pub const STAGE_BROADCASTING: &str = "BROADCASTING";
pub const STAGE_REFILLING: &str = "REFILLING";
pub const STAGE_CONVERGING: &str = "CONVERGING";
pub const STAGE_FROZEN: &str = "FROZEN";
pub const STAGE_BLOCKED: &str = "BLOCKED";
pub const STAGE_FAILED: &str = "FAILED";

pub const SEAT_STATUS_PENDING: &str = "PENDING";
pub const SEAT_STATUS_RUNNING: &str = "RUNNING";
pub const SEAT_STATUS_DONE: &str = "DONE";
pub const SEAT_STATUS_TIMED_OUT: &str = "TIMED_OUT";
pub const SEAT_STATUS_PRUNED: &str = "PRUNED";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum PrivacyMode {
    #[serde(rename = "CLOUD_MULTI_SEAT")]
    CloudMultiSeat,
    #[serde(rename = "LOCAL_DEGRADED_SINGLE")]
    LocalDegradedSingle,
    #[serde(rename = "LOCAL_BLOCKED_NO_BACKEND")]
    LocalBlockedNoBackend,
}

impl PrivacyMode {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::CloudMultiSeat => PRIVACY_MODE_CLOUD_MULTI_SEAT,
            Self::LocalDegradedSingle => PRIVACY_MODE_LOCAL_DEGRADED_SINGLE,
            Self::LocalBlockedNoBackend => PRIVACY_MODE_LOCAL_BLOCKED_NO_BACKEND,
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value {
            PRIVACY_MODE_CLOUD_MULTI_SEAT => Some(Self::CloudMultiSeat),
            PRIVACY_MODE_LOCAL_DEGRADED_SINGLE => Some(Self::LocalDegradedSingle),
            PRIVACY_MODE_LOCAL_BLOCKED_NO_BACKEND => Some(Self::LocalBlockedNoBackend),
            _ => None,
        }
    }
}

impl fmt::Display for PrivacyMode {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PlannerError {
    InvalidInput(String),
    Io(String),
    Sqlite(String),
    Sandbox(SandboxError),
    Proxy(ProxyError),
    WorkspaceRevDrift { expected: String, actual: String },
    LocalBackendUnavailable,
    BudgetExceeded { detail: String },
    TaintBlocked(String),
    Http(String),
    ArtifactIntegrity(String),
}

impl PlannerError {
    pub fn error_code(&self) -> &'static str {
        match self {
            Self::WorkspaceRevDrift { .. } | Self::Sandbox(SandboxError::WorkspaceRevDrift { .. }) => {
                ERROR_CODE_WORKSPACE_REV_DRIFT
            }
            Self::LocalBackendUnavailable
            | Self::Proxy(ProxyError::LocalBackendUnavailable) => {
                ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE
            }
            Self::BudgetExceeded { .. }
            | Self::Proxy(ProxyError::BudgetExceeded(_)) => ERROR_CODE_BLOCK_BUDGET,
            Self::TaintBlocked(_) => ERROR_CODE_TAINT_BLOCKED,
            Self::ArtifactIntegrity(_) => "ARTIFACT_INTEGRITY",
            Self::InvalidInput(_) => "INVALID_INPUT",
            Self::Io(_) => "IO_ERROR",
            Self::Sqlite(_) | Self::Sandbox(SandboxError::Sqlite(_)) => "SQLITE_ERROR",
            Self::Proxy(ProxyError::Upstream(_)) | Self::Http(_) => ERROR_CODE_UPSTREAM_ERROR,
            _ => "PLANNER_ERROR",
        }
    }
}

impl fmt::Display for PlannerError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidInput(detail) => write!(f, "invalid planner input: {detail}"),
            Self::Io(detail) => write!(f, "planner io error: {detail}"),
            Self::Sqlite(detail) => write!(f, "planner sqlite error: {detail}"),
            Self::Sandbox(error) => write!(f, "planner sandbox error: {error}"),
            Self::Proxy(error) => write!(f, "planner proxy error: {error}"),
            Self::WorkspaceRevDrift { expected, actual } => {
                write!(f, "workspace revision drifted: expected {expected}, actual {actual}")
            }
            Self::LocalBackendUnavailable => write!(f, "local planning backend unavailable"),
            Self::BudgetExceeded { detail } => write!(f, "planner budget exceeded: {detail}"),
            Self::TaintBlocked(detail) => write!(f, "planner taint block: {detail}"),
            Self::Http(detail) => write!(f, "planner upstream HTTP error: {detail}"),
            Self::ArtifactIntegrity(detail) => {
                write!(f, "planner artifact integrity error: {detail}")
            }
        }
    }
}

impl std::error::Error for PlannerError {}

impl From<std::io::Error> for PlannerError {
    fn from(error: std::io::Error) -> Self {
        Self::Io(error.to_string())
    }
}

impl From<serde_json::Error> for PlannerError {
    fn from(error: serde_json::Error) -> Self {
        Self::InvalidInput(format!("json error: {error}"))
    }
}

impl From<SandboxError> for PlannerError {
    fn from(error: SandboxError) -> Self {
        Self::Sandbox(error)
    }
}

impl From<ProxyError> for PlannerError {
    fn from(error: ProxyError) -> Self {
        Self::Proxy(error)
    }
}

pub fn planner_now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(i64::MAX as u128) as i64)
        .unwrap_or(0)
}

pub fn planner_now_ms_u64() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(u64::MAX as u128) as u64)
        .unwrap_or(0)
}

pub fn sha256_hex_bytes(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(digest.len() * 2);
    for byte in digest {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

#[derive(Clone)]
pub struct LlmEndpoint {
    pub provider_id: String,
    pub model_id: String,
    pub base_url: String,
    pub api_key: String,
    pub protocol: ProtocolKind,
    pub target_scope: TargetScope,
    pub timeout_ms: u64,
}

impl fmt::Debug for LlmEndpoint {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("LlmEndpoint")
            .field("provider_id", &self.provider_id)
            .field("model_id", &self.model_id)
            .field("base_url", &self.base_url)
            .field("api_key", &"<redacted>")
            .field("protocol", &self.protocol)
            .field("target_scope", &self.target_scope)
            .field("timeout_ms", &self.timeout_ms)
            .finish()
    }
}

impl LlmEndpoint {
    pub fn new(
        provider_id: impl Into<String>,
        model_id: impl Into<String>,
        base_url: impl Into<String>,
        api_key: impl Into<String>,
        protocol: ProtocolKind,
        target_scope: TargetScope,
        timeout_ms: u64,
    ) -> Self {
        Self {
            provider_id: provider_id.into(),
            model_id: model_id.into(),
            base_url: base_url.into(),
            api_key: api_key.into(),
            protocol,
            target_scope,
            timeout_ms: timeout_ms.max(1),
        }
    }
}

#[derive(Debug, Clone)]
pub struct SeatConfig {
    pub role: String,
    pub endpoint: LlmEndpoint,
}

impl SeatConfig {
    pub fn new(role: impl Into<String>, endpoint: LlmEndpoint) -> Self {
        Self {
            role: role.into(),
            endpoint,
        }
    }
}

#[derive(Debug, Clone)]
pub struct PlannerConfig {
    pub plan_id: String,
    pub session_id: String,
    pub goal: String,
    pub workspace_root: PathBuf,
    pub mode: String,
    pub seats: Vec<SeatConfig>,
    pub scout_endpoint: Option<LlmEndpoint>,
    pub converger_endpoint: Option<LlmEndpoint>,
    pub evidence_budget_tokens: usize,
    pub scout_max_rounds: usize,
    pub seat_timeout_ms: u64,
    pub converger_timeout_ms: u64,
    pub max_output_tokens: i64,
    pub approval_ttl_ms: i64,
    pub strict_privacy_mode: bool,
}

impl PlannerConfig {
    pub fn new(
        plan_id: impl Into<String>,
        session_id: impl Into<String>,
        goal: impl Into<String>,
        workspace_root: impl Into<PathBuf>,
    ) -> Self {
        Self {
            plan_id: plan_id.into(),
            session_id: session_id.into(),
            goal: goal.into(),
            workspace_root: workspace_root.into(),
            mode: "default".to_string(),
            seats: Vec::new(),
            scout_endpoint: None,
            converger_endpoint: None,
            evidence_budget_tokens: DEFAULT_EVIDENCE_BUDGET_TOKENS,
            scout_max_rounds: 3,
            seat_timeout_ms: 45_000,
            converger_timeout_ms: 45_000,
            max_output_tokens: 512,
            approval_ttl_ms: 15 * 60 * 1_000,
            strict_privacy_mode: false,
        }
    }

    /// Default 2 seats: `Architect` + `RedTeam` (same provider/model is
    /// allowed for role-specialized self-consistency; callers may swap either
    /// seat's endpoint for a true heterogeneous second provider).
    pub fn default_two_seat(
        plan_id: impl Into<String>,
        session_id: impl Into<String>,
        goal: impl Into<String>,
        workspace_root: impl Into<PathBuf>,
        primary: LlmEndpoint,
    ) -> Self {
        let mut config = Self::new(plan_id, session_id, goal, workspace_root);
        config.seats = vec![
            SeatConfig::new("Architect", primary.clone()),
            SeatConfig::new("RedTeam", primary),
        ];
        config.seat_timeout_ms = config
            .seats
            .first()
            .map(|seat| seat.endpoint.timeout_ms)
            .unwrap_or(45_000);
        config
    }

    /// Deep mode adds the optional third `RealityCheck` seat.
    pub fn deep_three_seat(
        plan_id: impl Into<String>,
        session_id: impl Into<String>,
        goal: impl Into<String>,
        workspace_root: impl Into<PathBuf>,
        primary: LlmEndpoint,
        reality_check: LlmEndpoint,
    ) -> Self {
        let mut config = Self::default_two_seat(plan_id, session_id, goal, workspace_root, primary);
        config.mode = "deep".to_string();
        config.seats.push(SeatConfig::new("RealityCheck", reality_check));
        config
    }

    pub fn with_seats(mut self, seats: Vec<SeatConfig>) -> Self {
        self.seats = seats;
        self
    }

    pub fn with_scout_endpoint(mut self, endpoint: LlmEndpoint) -> Self {
        self.scout_endpoint = Some(endpoint);
        self
    }

    pub fn with_converger_endpoint(mut self, endpoint: LlmEndpoint) -> Self {
        self.converger_endpoint = Some(endpoint);
        self
    }

    pub fn with_mode(mut self, mode: impl Into<String>) -> Self {
        self.mode = mode.into();
        self
    }

    pub fn with_evidence_budget_tokens(mut self, budget: usize) -> Self {
        self.evidence_budget_tokens = budget.max(1);
        self
    }

    pub fn with_seat_timeout_ms(mut self, timeout_ms: u64) -> Self {
        self.seat_timeout_ms = timeout_ms.max(1);
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind")]
pub enum MissingEvidenceRequest {
    ReadSlice {
        path: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        start_line: Option<u64>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        end_line: Option<u64>,
    },
    RgSearch {
        query: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        max_hits: Option<usize>,
    },
}

impl MissingEvidenceRequest {
    pub fn dedup_key(&self) -> String {
        match self {
            Self::ReadSlice {
                path,
                start_line,
                end_line,
            } => format!(
                "ReadSlice|{}|{}|{}",
                path,
                start_line.map(|v| v.to_string()).unwrap_or_default(),
                end_line.map(|v| v.to_string()).unwrap_or_default()
            ),
            Self::RgSearch { query, max_hits } => format!(
                "RgSearch|{}|{}",
                query,
                max_hits.map(|v| v.to_string()).unwrap_or_default()
            ),
        }
    }

    pub fn describe(&self) -> String {
        match self {
            Self::ReadSlice {
                path,
                start_line,
                end_line,
            } => format!(
                "ReadSlice({}:{}-{})",
                path,
                start_line.unwrap_or(1),
                end_line.map(|v| v.to_string()).unwrap_or_else(|| "end".to_string())
            ),
            Self::RgSearch { query, max_hits } => format!(
                "RgSearch({:?}, max_hits={})",
                query,
                max_hits.unwrap_or(20)
            ),
        }
    }
}

pub fn parse_missing_evidence_request(value: &Value) -> Option<MissingEvidenceRequest> {
    let Some(object) = value.as_object() else {
        return None;
    };
    let kind = object
        .get("kind")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_ascii_lowercase();
    let path = object
        .get("path")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(ToOwned::to_owned);
    let query = object
        .get("query")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(ToOwned::to_owned);
    if matches!(kind.as_str(), "readslice" | "read_slice" | "read")
        || (kind.is_empty() && path.is_some())
    {
        let path = path?;
        let start_line = object
            .get("start_line")
            .or_else(|| object.get("start"))
            .and_then(Value::as_u64);
        let end_line = object
            .get("end_line")
            .or_else(|| object.get("end"))
            .and_then(Value::as_u64);
        return Some(MissingEvidenceRequest::ReadSlice {
            path,
            start_line,
            end_line,
        });
    }
    if matches!(kind.as_str(), "rgsearch" | "rg_search" | "search" | "grep")
        || (kind.is_empty() && query.is_some())
    {
        let query = query?;
        let max_hits = object
            .get("max_hits")
            .and_then(Value::as_u64)
            .map(|value| value.min(100) as usize);
        return Some(MissingEvidenceRequest::RgSearch { query, max_hits });
    }
    None
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlanStep {
    pub step_id: String,
    pub title: String,
    pub rationale: String,
    #[serde(default)]
    pub touched_files: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RiskAndObjection {
    pub seat: String,
    pub severity: String,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SeatProgress {
    pub role: String,
    pub model_id: String,
    pub status: String,
    pub elapsed_ms: u64,
}

impl SeatProgress {
    pub fn pending(seat: &SeatConfig) -> Self {
        Self {
            role: seat.role.clone(),
            model_id: seat.endpoint.model_id.clone(),
            status: SEAT_STATUS_PENDING.to_string(),
            elapsed_ms: 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlanStreamEvent {
    pub plan_id: String,
    pub sequence: u64,
    pub stage: String,
    pub hop: u8,
    pub privacy_mode: PrivacyMode,
    pub quorum_degraded: bool,
    pub seats: Vec<SeatProgress>,
    pub detail: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pack_sha256: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub workspace_rev: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub frozen_artifact: Option<FrozenPlanArtifact>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
}

/// Extracts the first JSON object from an LLM response, tolerating markdown
/// fences and surrounding prose.
pub fn extract_json_value(content: &str) -> Option<Value> {
    let trimmed = content.trim();
    if let Ok(value) = serde_json::from_str::<Value>(trimmed) {
        return Some(value);
    }
    let start = trimmed.find('{')?;
    let end = trimmed.rfind('}')?;
    if end <= start {
        return None;
    }
    serde_json::from_str::<Value>(&trimmed[start..=end]).ok()
}