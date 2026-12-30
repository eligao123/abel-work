//! Length-prefixed JSON frame protocol, host-side safety gate, cancellable
//! tool execution, and the in-flight cancellation registry.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU16, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::watch;
#[cfg(feature = "agent-sandbox")]
use tokio::sync::broadcast;

#[cfg(feature = "agent-sandbox")]
use crate::agent_runner::{AgentRunRequest, AgentRunner, AgentRunnerError};
#[cfg(feature = "agent-sandbox")]
use crate::sandbox::approval_ledger::{ApprovalLedger, ApprovalRecord, PENDING_APPROVAL};
#[cfg(feature = "agent-sandbox")]
use crate::sandbox::{strongbox, SandboxError};
#[cfg(feature = "agent-sandbox")]
use crate::planner::artifact::{compute_plan_intent_hash, load_frozen_plan_artifact};
#[cfg(feature = "agent-sandbox")]
use crate::planner::{
    LlmEndpoint, PlanStreamEvent, PlannerConfig, PlannerEngine, PrivacyMode, SeatConfig,
    PRIVACY_MODE_LOCAL_BLOCKED_NO_BACKEND, STAGE_BLOCKED, STAGE_FAILED, STAGE_FROZEN,
    STAGE_SCOUTING,
};
#[cfg(feature = "agent-sandbox")]
use crate::proxy::ledger::Ledger;
#[cfg(feature = "agent-sandbox")]
use crate::proxy::taint::TaintScanner;
use crate::ext::{parse_ext_id_arg, ExtEffectTier, ExtError, ExtManager};
use crate::mcp::{McpError, McpManager};
use crate::jobs::{JobConfig, JobError, JobManager};
use crate::pairing::{HostCapabilities, PairError, PairingManager};
use crate::scheduler::{WatcherError, WatcherInput, WatcherScheduler};

pub const PROTOCOL_VERSION: u32 = 1;
pub const ALPN: &[u8] = b"/abel/hostd/v1";
pub const MAX_FRAME_BYTES: usize = 256 * 1024;
pub const MAX_SLEEP_MS: u64 = 60_000;
pub const DEFAULT_DEADLINE_MS: u64 = 30_000;

pub const ERR_PROTOCOL_MISMATCH: &str = "PROTOCOL_MISMATCH";
pub const ERR_PREVIEW_TOKEN_REQUIRED: &str = "PREVIEW_TOKEN_REQUIRED";
pub const ERR_PEER_UNAUTHORIZED: &str = "PEER_UNAUTHORIZED";
pub const ERR_PAIR_CODE_INVALID: &str = "PAIR_CODE_INVALID";
pub const ERR_PAIR_CODE_EXPIRED: &str = "PAIR_CODE_EXPIRED";
pub const ERR_PAIR_PERSIST_FAILED: &str = "PAIR_PERSIST_FAILED";
pub const ERR_CANCELLED: &str = "CANCELLED";
pub const ERR_ESTOP_TRIGGERED: &str = "ESTOP_TRIGGERED";
pub const ERR_DEADLINE_EXCEEDED: &str = "DEADLINE_EXCEEDED";
pub const ERR_TOOL_NOT_FOUND: &str = "TOOL_NOT_FOUND";
pub const ERR_INVALID_REQUEST: &str = "INVALID_REQUEST";
pub const ERR_FRAME_TOO_LARGE: &str = "FRAME_TOO_LARGE";
pub const ERR_JOB_NOT_FOUND: &str = "JOB_NOT_FOUND";
pub const ERR_JOB_LIMIT_EXCEEDED: &str = "JOB_LIMIT_EXCEEDED";
pub const ERR_JOB_CWD_DENIED: &str = "JOB_CWD_DENIED";
pub const ERR_PREVIEW_MISMATCH: &str = "PREVIEW_MISMATCH";
pub const ERR_JOB_DUPLICATE_CLIENT_KEY: &str = "JOB_DUPLICATE_CLIENT_KEY";
pub const ERR_JOB_SPAWN_FAILED: &str = "JOB_SPAWN_FAILED";
pub const ERR_JOB_INTERNAL: &str = "JOB_INTERNAL_ERROR";
pub const ERR_ARGV_DENIED: &str = "ARGV_DENIED";
pub const ERR_EXT_NOT_FOUND: &str = "EXT_NOT_FOUND";
pub const ERR_EXT_INVALID: &str = "EXT_INVALID";
pub const ERR_EXT_INTEGRITY_FAILED: &str = "EXT_INTEGRITY_FAILED";
pub const ERR_EXT_EXEC_FAILED: &str = "EXT_EXEC_FAILED";
pub const ERR_WORKSPACE_REV_DRIFT: &str = "WORKSPACE_REV_DRIFT";
pub const ERR_APPROVAL_EXPIRED: &str = "APPROVAL_EXPIRED";
pub const ERR_APPROVAL_REPLAY: &str = "APPROVAL_REPLAY";
pub const ERR_SIGNATURE_INVALID: &str = "SIGNATURE_INVALID";
pub const ERR_APPROVAL_BUS_UNAVAILABLE: &str = "APPROVAL_BUS_UNAVAILABLE";
pub const ERR_APPROVAL_NOT_FOUND: &str = "APPROVAL_NOT_FOUND";
pub const ERR_PLAN_BUS_UNAVAILABLE: &str = "PLAN_BUS_UNAVAILABLE";
pub const ERR_PLAN_NOT_FOUND: &str = "PLAN_NOT_FOUND";
pub const ERR_WATCHER_UNAVAILABLE: &str = "WATCHER_UNAVAILABLE";
pub const ERR_WATCHER_INVALID: &str = "WATCHER_INVALID_REQUEST";
pub const ERR_WATCHER_INTERNAL: &str = "WATCHER_INTERNAL_ERROR";
pub const ERR_AGENT_UNAVAILABLE: &str = "AGENT_UNAVAILABLE";
pub const ERR_AGENT_INVALID: &str = "AGENT_INVALID_REQUEST";
pub const ERR_AGENT_INTERNAL: &str = "AGENT_INTERNAL_ERROR";

mod agent;
mod approval;
mod argv_policy;
mod ext;
mod jobs;
mod mcp;
mod ops;
mod plan;
#[cfg(test)]
mod tests;
mod watcher;

use argv_policy::*;
use ext::*;
use mcp::*;
pub use ops::{
    ERR_OPS_INVALID_REQUEST, ERR_OPS_UNAVAILABLE, ERR_OPS_UPSTREAM_ERROR, MAX_DIAG_UPLOAD_BYTES,
    TOOL_OPS_HEALTH, TOOL_OPS_OTA_CHUNK, TOOL_OPS_OTA_LATEST, TOOL_OPS_UPLOAD_DIAGNOSTICS,
};

pub use argv_policy::{classify_argv, ArgvDecision};
pub(crate) use argv_policy::credential_mask;

#[cfg(feature = "agent-sandbox")]
pub(crate) use approval::{approval_pending_payload, ApprovalBus, ApprovalEvent};
#[allow(unused_imports)]
#[cfg(feature = "agent-sandbox")]
pub(crate) use approval::approval_resolved_payload;
#[cfg(feature = "agent-sandbox")]
pub use plan::PlannerBus;
#[cfg(feature = "agent-sandbox")]
pub(crate) use plan::{parse_plan_subscribe_args, plan_event_payload, PlanSubscription};
pub(crate) use jobs::parse_job_subscribe_args;
#[allow(unused_imports)]
pub(crate) use jobs::{
    JobSubscribeParams, JOB_SUBSCRIBE_DEFAULT_BATCH_MS, JOB_SUBSCRIBE_DEFAULT_MAX_BYTES,
    JOB_SUBSCRIBE_MAX_BATCH_MS, JOB_SUBSCRIBE_MAX_MAX_BYTES, JOB_SUBSCRIBE_MIN_BATCH_MS,
    JOB_SUBSCRIBE_MIN_MAX_BYTES,
};
#[derive(Debug)]
pub enum FrameError {
    Io,
    TooLarge(usize),
    InvalidUtf8,
    InvalidJson,
}

impl FrameError {
    pub fn code(&self) -> &'static str {
        match self {
            FrameError::TooLarge(_) => ERR_FRAME_TOO_LARGE,
            FrameError::Io | FrameError::InvalidUtf8 | FrameError::InvalidJson => {
                ERR_INVALID_REQUEST
            }
        }
    }
}

/// Reads one 4-byte big-endian length-prefixed UTF-8 JSON frame. Frames that
/// advertise more than `MAX_FRAME_BYTES` are rejected before allocation, and
/// the caller is expected to close the stream immediately.
pub async fn read_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
) -> Result<Option<Vec<u8>>, FrameError> {
    let mut length_bytes = [0u8; 4];
    match reader.read_exact(&mut length_bytes).await {
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(_) => return Err(FrameError::Io),
    }
    let length = u32::from_be_bytes(length_bytes) as usize;
    if length > MAX_FRAME_BYTES {
        return Err(FrameError::TooLarge(length));
    }
    if length == 0 {
        return Err(FrameError::InvalidJson);
    }
    let mut payload = vec![0u8; length];
    reader
        .read_exact(&mut payload)
        .await
        .map_err(|_| FrameError::Io)?;
    Ok(Some(payload))
}

pub async fn read_json_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
) -> Result<Option<Value>, FrameError> {
    let Some(payload) = read_frame(reader).await? else {
        return Ok(None);
    };
    std::str::from_utf8(&payload).map_err(|_| FrameError::InvalidUtf8)?;
    serde_json::from_slice::<Value>(&payload)
        .map(Some)
        .map_err(|_| FrameError::InvalidJson)
}

/// Writes one 4-byte big-endian length-prefixed UTF-8 JSON frame.
pub async fn write_json_frame<W: AsyncWrite + Unpin>(
    writer: &mut W,
    value: &Value,
) -> Result<(), FrameError> {
    let payload = serde_json::to_vec(value).map_err(|_| FrameError::InvalidJson)?;
    if payload.len() > MAX_FRAME_BYTES {
        return Err(FrameError::TooLarge(payload.len()));
    }
    let length = (payload.len() as u32).to_be_bytes();
    writer
        .write_all(&length)
        .await
        .map_err(|_| FrameError::Io)?;
    writer
        .write_all(&payload)
        .await
        .map_err(|_| FrameError::Io)?;
    writer.flush().await.map_err(|_| FrameError::Io)?;
    Ok(())
}

#[derive(Debug, Clone, Deserialize)]
pub struct PairRequest {
    #[serde(rename = "type")]
    pub kind: String,
    pub protocol_version: u32,
    pub pair_token: String,
    #[serde(default)]
    pub device_label: String,
    #[serde(default)]
    pub strongbox_pubkey_spki_b64: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct PairResponse {
    #[serde(rename = "type")]
    pub kind: &'static str,
    pub protocol_version: u32,
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub host_node_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub client_node_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub host_capabilities: Option<HostCapabilities>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub host_label: Option<String>,
}

impl PairResponse {
    pub fn error(error_code: &str, message: &str) -> Self {
        Self {
            kind: "pair_result",
            protocol_version: PROTOCOL_VERSION,
            ok: false,
            error_code: Some(error_code.to_string()),
            message: Some(message.to_string()),
            host_node_id: None,
            client_node_id: None,
            host_capabilities: None,
            host_label: None,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct ControlRequest {
    #[serde(rename = "type")]
    pub kind: String,
    #[serde(default)]
    pub protocol_version: Option<u32>,
    #[serde(default)]
    pub request_id: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct ControlResponse {
    #[serde(rename = "type")]
    pub kind: &'static str,
    pub protocol_version: u32,
    pub ok: bool,
    pub status: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub request_id: Option<String>,
    pub cancelled_count: usize,
}

impl ControlResponse {
    pub fn error(error_code: &str, message: &str, request_id: Option<String>) -> Self {
        Self {
            kind: "control_result",
            protocol_version: PROTOCOL_VERSION,
            ok: false,
            status: "ERROR".to_string(),
            error_code: Some(error_code.to_string()),
            message: Some(message.to_string()),
            request_id,
            cancelled_count: 0,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct RpcRequest {
    pub protocol_version: u32,
    pub request_id: String,
    pub effect_tier: String,
    pub tool_id: String,
    #[serde(default)]
    pub args: Value,
    #[serde(default)]
    pub deadline_ms: u64,
    #[serde(default)]
    pub preview_token: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EffectTier {
    ReadOnly,
    DryRun,
    Gated,
}

impl EffectTier {
    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "read_only" => Some(EffectTier::ReadOnly),
            "dry_run" => Some(EffectTier::DryRun),
            "gated" => Some(EffectTier::Gated),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RpcResponse {
    #[serde(rename = "type")]
    pub kind: String,
    pub protocol_version: u32,
    pub request_id: String,
    pub ok: bool,
    pub status: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(default)]
    pub payload: Value,
}

impl RpcResponse {
    pub fn ok(request_id: &str, payload: Value) -> Self {
        Self {
            kind: "rpc_response".to_string(),
            protocol_version: PROTOCOL_VERSION,
            request_id: request_id.to_string(),
            ok: true,
            status: "OK".to_string(),
            error_code: None,
            message: None,
            payload,
        }
    }

    pub fn error(request_id: &str, status: &str, error_code: &str, message: &str) -> Self {
        Self {
            kind: "rpc_response".to_string(),
            protocol_version: PROTOCOL_VERSION,
            request_id: request_id.to_string(),
            ok: false,
            status: status.to_string(),
            error_code: Some(error_code.to_string()),
            message: Some(message.to_string()),
            payload: Value::Null,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CancelReason {
    Cancelled,
    Estop,
}

#[derive(Clone, Default)]
pub struct InFlightRegistry {
    inner: Arc<Mutex<HashMap<String, watch::Sender<Option<CancelReason>>>>>,
}

pub struct InFlightGuard {
    registry: InFlightRegistry,
    request_id: String,
}

impl Drop for InFlightGuard {
    fn drop(&mut self) {
        if let Ok(mut guard) = self.registry.inner.lock() {
            guard.remove(&self.request_id);
        }
    }
}

impl InFlightRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(
        &self,
        request_id: &str,
    ) -> Result<(InFlightGuard, watch::Receiver<Option<CancelReason>>), String> {
        let mut guard = self
            .inner
            .lock()
            .map_err(|_| "in-flight registry lock is poisoned".to_string())?;
        if guard.contains_key(request_id) {
            return Err("request_id is already in flight".to_string());
        }
        let (sender, receiver) = watch::channel(None);
        guard.insert(request_id.to_string(), sender);
        drop(guard);
        Ok((
            InFlightGuard {
                registry: self.clone(),
                request_id: request_id.to_string(),
            },
            receiver,
        ))
    }

    pub fn cancel(&self, request_id: &str) -> usize {
        let Ok(guard) = self.inner.lock() else {
            return 0;
        };
        match guard.get(request_id) {
            Some(sender) => {
                let _ = sender.send(Some(CancelReason::Cancelled));
                1
            }
            None => 0,
        }
    }

    pub fn estop_all(&self) -> usize {
        let Ok(guard) = self.inner.lock() else {
            return 0;
        };
        let mut count = 0usize;
        for sender in guard.values() {
            if sender.send(Some(CancelReason::Estop)).is_ok() {
                count += 1;
            }
        }
        count
    }

    pub fn in_flight_count(&self) -> usize {
        self.inner
            .lock()
            .map(|guard| guard.len())
            .unwrap_or(0)
    }
}

#[cfg(feature = "agent-sandbox")]
pub type WorkspaceRevProvider =
    Arc<dyn Fn() -> Result<String, SandboxError> + Send + Sync>;

#[cfg(feature = "agent-sandbox")]
fn hex_encode_bytes(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

pub struct HostService {
    config_dir: PathBuf,
    host_node_id: String,
    host_label: Option<String>,
    pairing: Arc<PairingManager>,
    registry: InFlightRegistry,
    jobs: Arc<JobManager>,
    ext: ExtManager,
    mcp: McpManager,
    watcher_scheduler: Mutex<Option<Arc<WatcherScheduler>>>,
    ops_port: AtomicU16,
    ota_artifact: Arc<Mutex<Option<ops::OtaArtifact>>>,
    argv_deny_hits: AtomicU64,
    last_argv_deny_sample: Mutex<Option<String>>,
    #[cfg(feature = "agent-sandbox")]
    approval_bus: Mutex<Option<Arc<ApprovalBus>>>,
    #[cfg(feature = "agent-sandbox")]
    planner_bus: Mutex<Option<Arc<PlannerBus>>>,
    #[cfg(feature = "agent-sandbox")]
    agent_runner: Mutex<Option<Arc<AgentRunner>>>,
}

const MANIFEST_TOOLS: &[&str] = &[
    "git", "python3", "node", "cargo", "rustc", "docker", "grep", "rg", "sh", "bash",
];

pub const TOOL_APPROVAL_SUBSCRIBE: &str = "approval.subscribe";
pub const TOOL_APPROVAL_DECIDE: &str = "approval.decide";
pub const TOOL_PLAN_START: &str = "plan.start";
pub const TOOL_PLAN_SUBSCRIBE: &str = "plan.subscribe";
pub const TOOL_PLAN_APPROVE: &str = "plan.approve";
pub const EVENT_PLAN_EVENT: &str = "plan.event";
pub const TOOL_AGENT_RUN: &str = "agent.run";
pub const TOOL_AGENT_STATUS: &str = "agent.status";
pub const TOOL_AGENT_LIST: &str = "agent.list";
pub const TOOL_AGENT_CANCEL: &str = "agent.cancel";

const MANIFEST_RPCS: &[(&str, &str)] = &[
    ("host.ping", "read_only"),
    ("host.doctor", "read_only"),
    ("host.manifest", "read_only"),
    ("host.sleep", "read_only"),
    ("job.preview", "dry_run"),
    ("job.start", "gated"),
    ("job.status", "read_only"),
    ("job.tail", "read_only"),
    ("job.subscribe", "read_only"),
    ("job.list", "read_only"),
    ("job.cancel", "gated"),
    ("ext.preview", "dry_run"),
    ("ext.list", "read_only"),
    ("ext.verify", "read_only"),
    ("ext.stage", "gated"),
    ("ext.promote", "gated"),
    ("ext.rollback", "gated"),
    ("ext.invoke", "gated"),
    ("mcp.list_servers", "read_only"),
    ("mcp.list_tools", "read_only"),
    ("mcp.call_tool", "gated"),
    ("watcher.list", "read_only"),
    ("watcher.alerts", "read_only"),
    ("watcher.upsert", "gated"),
    ("watcher.delete", "gated"),
    ("watcher.run_now", "gated"),
    (TOOL_OPS_HEALTH, "read_only"),
    (TOOL_OPS_OTA_LATEST, "read_only"),
    (TOOL_OPS_OTA_CHUNK, "read_only"),
    (TOOL_OPS_UPLOAD_DIAGNOSTICS, "gated"),
];

fn manifest_tool_exists_in_dir(dir: &Path, tool: &str) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let candidate = dir.join(tool);
        match std::fs::metadata(&candidate) {
            Ok(meta) => meta.is_file() && (meta.permissions().mode() & 0o111 != 0),
            Err(_) => false,
        }
    }
    #[cfg(windows)]
    {
        ["exe", "cmd", "bat"].iter().any(|ext| {
            let candidate = dir.join(format!("{tool}.{ext}"));
            std::fs::metadata(&candidate)
                .map(|meta| meta.is_file())
                .unwrap_or(false)
        })
    }
    #[cfg(not(any(unix, windows)))]
    {
        let candidate = dir.join(tool);
        std::fs::metadata(&candidate)
            .map(|meta| meta.is_file())
            .unwrap_or(false)
    }
}

fn manifest_tool_available(tool: &str) -> bool {
    let Some(path_value) = std::env::var_os("PATH") else {
        return false;
    };
    std::env::split_paths(&path_value)
        .filter(|dir| !dir.as_os_str().is_empty())
        .any(|dir| manifest_tool_exists_in_dir(&dir, tool))
}

fn manifest_tools() -> Value {
    let mut map = serde_json::Map::new();
    for tool in MANIFEST_TOOLS {
        map.insert((*tool).to_string(), Value::Bool(manifest_tool_available(tool)));
    }
    Value::Object(map)
}

fn manifest_rpcs() -> Value {
    #[allow(unused_mut)]
    let mut entries: Vec<Value> = MANIFEST_RPCS
        .iter()
        .map(|(tool_id, effect_tier)| {
            json!({
                "tool_id": tool_id,
                "effect_tier": effect_tier,
            })
        })
        .collect();
    #[cfg(feature = "agent-sandbox")]
    {
        entries.push(json!({
            "tool_id": TOOL_APPROVAL_SUBSCRIBE,
            "effect_tier": "read_only",
        }));
        entries.push(json!({
            "tool_id": TOOL_APPROVAL_DECIDE,
            "effect_tier": "gated",
        }));
        entries.push(json!({
            "tool_id": TOOL_PLAN_START,
            "effect_tier": "gated",
        }));
        entries.push(json!({
            "tool_id": TOOL_PLAN_SUBSCRIBE,
            "effect_tier": "read_only",
        }));
        entries.push(json!({
            "tool_id": TOOL_PLAN_APPROVE,
            "effect_tier": "gated",
        }));
        entries.push(json!({
            "tool_id": TOOL_AGENT_RUN,
            "effect_tier": "gated",
        }));
        entries.push(json!({
            "tool_id": TOOL_AGENT_STATUS,
            "effect_tier": "read_only",
        }));
        entries.push(json!({
            "tool_id": TOOL_AGENT_LIST,
            "effect_tier": "read_only",
        }));
        entries.push(json!({
            "tool_id": TOOL_AGENT_CANCEL,
            "effect_tier": "gated",
        }));
    }
    Value::Array(entries)
}

impl HostService {
    pub fn new(config_dir: PathBuf, host_node_id: String) -> Arc<Self> {
        Self::new_with_job_config_and_label(config_dir, host_node_id, JobConfig::default(), None)
    }

    pub fn new_with_job_config(
        config_dir: PathBuf,
        host_node_id: String,
        job_config: JobConfig,
    ) -> Arc<Self> {
        Self::new_with_job_config_and_label(config_dir, host_node_id, job_config, None)
    }

    pub fn new_with_job_config_and_label(
        config_dir: PathBuf,
        host_node_id: String,
        job_config: JobConfig,
        host_label: Option<String>,
    ) -> Arc<Self> {
        let jobs = JobManager::with_config(config_dir.clone(), job_config)
            .unwrap_or_else(|_| JobManager::degraded(config_dir.clone()));
        let ext = ExtManager::new(&config_dir);
        let mcp = McpManager::new(&config_dir);
        Arc::new(Self {
            config_dir,
            host_node_id,
            host_label: host_label
                .as_deref()
                .and_then(crate::pairing::sanitize_optional_host_label),
            pairing: Arc::new(PairingManager::new()),
            registry: InFlightRegistry::new(),
            jobs: Arc::new(jobs),
            ext,
            mcp,
            watcher_scheduler: Mutex::new(None),
            ops_port: AtomicU16::new(ops::default_ops_port()),
            ota_artifact: Arc::new(Mutex::new(None)),
            argv_deny_hits: AtomicU64::new(0),
            last_argv_deny_sample: Mutex::new(None),
            #[cfg(feature = "agent-sandbox")]
            approval_bus: Mutex::new(None),
            #[cfg(feature = "agent-sandbox")]
            planner_bus: Mutex::new(None),
            #[cfg(feature = "agent-sandbox")]
            agent_runner: Mutex::new(None),
        })
    }

    pub fn with_ops_port(self: Arc<Self>, port: u16) -> Arc<Self> {
        if port >= 1024 {
            self.ops_port.store(port, Ordering::Relaxed);
        }
        self
    }

    pub fn ops_port(&self) -> u16 {
        self.ops_port.load(Ordering::Relaxed)
    }

    #[cfg(feature = "agent-sandbox")]
    pub fn attach_approval_ledger(
        &self,
        ledger: Arc<ApprovalLedger>,
        workspace_rev_provider: Option<WorkspaceRevProvider>,
    ) -> Result<(), String> {
        let bus = Arc::new(ApprovalBus::new(ledger, workspace_rev_provider));
        let mut guard = self
            .approval_bus
            .lock()
            .map_err(|_| "approval bus lock is poisoned".to_string())?;
        *guard = Some(bus);
        Ok(())
    }

    #[cfg(feature = "agent-sandbox")]
    pub(crate) fn approval_bus(&self) -> Result<Arc<ApprovalBus>, String> {
        let guard = self
            .approval_bus
            .lock()
            .map_err(|_| "approval bus lock is poisoned".to_string())?;
        guard
            .clone()
            .ok_or_else(|| "approval bus is not configured".to_string())
    }

    #[cfg(feature = "agent-sandbox")]
    pub fn notify_approval_pending(&self, record: &ApprovalRecord) -> Result<(), String> {
        let bus = self.approval_bus()?;
        bus.broadcast_pending(record);
        Ok(())
    }

    #[cfg(feature = "agent-sandbox")]
    pub fn attach_planner(&self, planner_bus: Arc<PlannerBus>) -> Result<(), String> {
        let mut guard = self
            .planner_bus
            .lock()
            .map_err(|_| "planner bus lock is poisoned".to_string())?;
        *guard = Some(planner_bus);
        Ok(())
    }

    #[cfg(feature = "agent-sandbox")]
    pub(crate) fn planner_bus(&self) -> Result<Arc<PlannerBus>, String> {
        let guard = self
            .planner_bus
            .lock()
            .map_err(|_| "planner bus lock is poisoned".to_string())?;
        guard
            .clone()
            .ok_or_else(|| "planner bus is not configured".to_string())
    }

    /// Mounts the managed CLI agent runner on this host. `agent.*` RPCs fail
    /// closed with `AGENT_UNAVAILABLE` until a runner is attached.
    #[cfg(feature = "agent-sandbox")]
    pub fn attach_agent_runner(&self, runner: Arc<AgentRunner>) -> Result<(), String> {
        let mut guard = self
            .agent_runner
            .lock()
            .map_err(|_| "agent runner lock is poisoned".to_string())?;
        *guard = Some(runner);
        Ok(())
    }

    #[cfg(feature = "agent-sandbox")]
    pub fn agent_runner(&self) -> Option<Arc<AgentRunner>> {
        self.agent_runner
            .lock()
            .ok()
            .and_then(|guard| guard.clone())
    }

    /// Mounts the background watcher scheduler on this host. Watcher RPCs fail
    /// closed with `WATCHER_UNAVAILABLE` until a scheduler is attached.
    pub fn attach_watcher_scheduler(
        &self,
        scheduler: Arc<WatcherScheduler>,
    ) -> Result<(), String> {
        let mut guard = self
            .watcher_scheduler
            .lock()
            .map_err(|_| "watcher scheduler lock is poisoned".to_string())?;
        *guard = Some(scheduler);
        Ok(())
    }

    pub fn watcher_scheduler(&self) -> Option<Arc<WatcherScheduler>> {
        self.watcher_scheduler
            .lock()
            .ok()
            .and_then(|guard| guard.clone())
    }

    pub fn jobs(&self) -> &Arc<JobManager> {
        &self.jobs
    }

    pub fn config_dir(&self) -> &Path {
        &self.config_dir
    }

    pub fn extensions(&self) -> &ExtManager {
        &self.ext
    }

    pub fn mcp(&self) -> &McpManager {
        &self.mcp
    }

    pub fn host_node_id(&self) -> &str {
        &self.host_node_id
    }

    pub fn host_label(&self) -> Option<&str> {
        self.host_label.as_deref()
    }

    pub fn pairing(&self) -> &Arc<PairingManager> {
        &self.pairing
    }

    pub fn registry(&self) -> &InFlightRegistry {
        &self.registry
    }

    pub fn in_flight_count(&self) -> usize {
        self.registry.in_flight_count()
    }

    pub fn argv_deny_hits(&self) -> u64 {
        self.argv_deny_hits.load(Ordering::Relaxed)
    }

    pub fn last_argv_deny_sample(&self) -> Option<String> {
        self.last_argv_deny_sample
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or(None)
    }

    fn record_argv_deny(&self, argv: &[String]) {
        self.argv_deny_hits.fetch_add(1, Ordering::Relaxed);
        let sample = masked_argv_deny_sample(argv);
        eprintln!(
            "abel-hostd argv_policy event=argv_deny tier=hard_deny sample={sample}"
        );
        if let Ok(mut guard) = self.last_argv_deny_sample.lock() {
            *guard = Some(sample);
        }
    }

    pub fn estop_all(&self) -> usize {
        let cancelled = self.registry.estop_all();
        let jobs_killed = self.jobs.kill_all_for_estop();
        let extensions_killed = self.ext.kill_all_for_estop();
        let watchers_killed = self
            .watcher_scheduler()
            .map(|scheduler| scheduler.trigger_estop())
            .unwrap_or(0);
        #[cfg(feature = "agent-sandbox")]
        let agents_killed = self
            .agent_runner()
            .map(|runner| runner.trigger_estop())
            .unwrap_or(0);
        #[cfg(not(feature = "agent-sandbox"))]
        let agents_killed = 0;
        cancelled + jobs_killed + extensions_killed + watchers_killed + agents_killed
    }

    pub fn is_authorized(&self, client_node_id: &str) -> bool {
        crate::peers::is_authorized(&self.config_dir, client_node_id)
    }

    pub fn host_capabilities(&self) -> HostCapabilities {
        HostCapabilities::current()
    }

    fn host_manifest_payload(&self) -> Value {
        let raw_soft = crate::up::persisted_soft_params_for_config_dir(&self.config_dir);
        let effective = raw_soft.clamped();
        let soft_params = json!({
            "default_max_runtime_sec": {
                "effective": effective.default_max_runtime_sec,
                "default": crate::doctor::SOFT_DEFAULT_MAX_RUNTIME_SEC,
                "min": crate::doctor::SOFT_MIN_DEFAULT_RUNTIME_SEC,
                "max": crate::doctor::SOFT_MAX_DEFAULT_RUNTIME_SEC,
                "clamped": effective.default_max_runtime_sec != raw_soft.default_max_runtime_sec,
            },
            "max_active_jobs": {
                "effective": effective.max_active_jobs,
                "default": crate::doctor::SOFT_DEFAULT_MAX_ACTIVE_JOBS,
                "min": crate::doctor::SOFT_MIN_ACTIVE_JOBS,
                "max": crate::doctor::SOFT_MAX_ACTIVE_JOBS,
                "clamped": effective.max_active_jobs != raw_soft.max_active_jobs,
            },
            "max_log_bytes": {
                "effective": effective.max_log_bytes,
                "default": crate::doctor::SOFT_DEFAULT_MAX_LOG_BYTES,
                "min": crate::doctor::SOFT_MIN_LOG_BYTES,
                "max": crate::doctor::SOFT_MAX_LOG_BYTES,
                "clamped": effective.max_log_bytes != raw_soft.max_log_bytes,
            },
            "default_tail_bytes": {
                "effective": effective.default_tail_bytes,
                "default": crate::doctor::SOFT_DEFAULT_TAIL_BYTES,
                "min": crate::doctor::SOFT_MIN_TAIL_BYTES,
                "max": crate::doctor::SOFT_MAX_TAIL_BYTES,
                "clamped": effective.default_tail_bytes != raw_soft.default_tail_bytes,
            },
            "job_gc_max_age_ms": {
                "effective": effective.job_gc_max_age_ms,
                "default": crate::doctor::SOFT_DEFAULT_JOB_GC_MAX_AGE_MS,
                "min": crate::doctor::SOFT_MIN_JOB_GC_MAX_AGE_MS,
                "max": crate::doctor::SOFT_MAX_JOB_GC_MAX_AGE_MS,
                "clamped": effective.job_gc_max_age_ms != raw_soft.job_gc_max_age_ms,
                "unit": "ms",
            },
            "job_gc_max_total_bytes": {
                "effective": effective.job_gc_max_total_bytes,
                "default": crate::doctor::SOFT_DEFAULT_JOB_GC_MAX_TOTAL_BYTES,
                "min": crate::doctor::SOFT_MIN_JOB_GC_MAX_TOTAL_BYTES,
                "max": crate::doctor::SOFT_MAX_JOB_GC_MAX_TOTAL_BYTES,
                "clamped": effective.job_gc_max_total_bytes != raw_soft.job_gc_max_total_bytes,
            },
        });
        let paths = crate::doctor::resolved_paths_for_config_dir(&self.config_dir);
        let host_label = self
            .host_label
            .clone()
            .or_else(|| crate::up::configured_host_label(&self.config_dir))
            .unwrap_or_else(crate::up::default_host_label);
        let tools = manifest_tools();
        let rpcs = manifest_rpcs();
        let extensions = self.ext.manifest_entries();
        #[cfg(feature = "agent-sandbox")]
        let agent_runner = json!({
            "mounted": self.agent_runner().is_some(),
            "backends": self.agent_runner().map(|runner| runner.supported_backends()).unwrap_or_default(),
        });
        #[cfg(not(feature = "agent-sandbox"))]
        let agent_runner = json!({
            "mounted": false,
            "backends": Vec::<&str>::new(),
        });
        json!({
            "schema": "abel-hostd.manifest.v1",
            "schema_version": 1,
            "product": "abel-hostd",
            "version": crate::version(),
            "hostd_version": crate::version(),
            "protocol_version": PROTOCOL_VERSION,
            "host_node_id": self.host_node_id,
            "host_label": host_label,
            "os": std::env::consts::OS,
            "arch": std::env::consts::ARCH,
            "tools": tools,
            "rpcs": rpcs,
            "extensions": extensions,
            "soft_params": soft_params,
            "security_invariants": {
                "two_tier_argv_policy": true,
                "fail_closed_approval": true,
                "hard_clamps_enforced": true,
                "extensions_sha256_locked": true,
                "watcher_argv_fail_closed": true,
            },
            "watcher_scheduler": {
                "mounted": self.watcher_scheduler().is_some(),
                "estop_triggered": self
                    .watcher_scheduler()
                    .map(|scheduler| scheduler.is_estop_triggered())
                    .unwrap_or(false),
            },
            "agent_runner": agent_runner,
            "resolved_paths": {
                "state_dir": paths.state_dir,
                "data_dir": paths.data_dir,
                "config_dir": paths.config_dir,
                "workspace_dir": paths.workspace_dir,
                "doctor_cache_dir": paths.doctor_cache_dir,
                "allowed_roots": paths.allowed_roots.len(),
                "allowed_roots_count": paths.allowed_roots.len(),
                "bind_addr": paths.bind_addr,
            },
        })
    }

    pub fn handle_pair(&self, remote_node_id: &str, request: &PairRequest) -> PairResponse {
        if request.protocol_version != PROTOCOL_VERSION {
            return PairResponse::error(
                ERR_PROTOCOL_MISMATCH,
                "unsupported protocol_version for pairing",
            );
        }
        if let Some(raw_key) = request.strongbox_pubkey_spki_b64.as_deref() {
            #[cfg(feature = "agent-sandbox")]
            {
                if crate::sandbox::strongbox::validate_p256_spki_b64(raw_key).is_err() {
                    return PairResponse::error(
                        ERR_INVALID_REQUEST,
                        "strongbox_pubkey_spki_b64 is not a valid P-256 SPKI public key",
                    );
                }
            }
            #[cfg(not(feature = "agent-sandbox"))]
            {
                let _ = raw_key;
                return PairResponse::error(
                    ERR_INVALID_REQUEST,
                    "strongbox_pubkey_spki_b64 requires the agent-sandbox feature",
                );
            }
        }
        match self.pairing.try_pair_with_strongbox_pubkey(
            remote_node_id,
            &request.pair_token,
            &request.device_label,
            request.strongbox_pubkey_spki_b64.as_deref(),
        ) {
            Ok(success) => PairResponse {
                kind: "pair_result",
                protocol_version: PROTOCOL_VERSION,
                ok: true,
                error_code: None,
                message: None,
                host_node_id: Some(self.host_node_id.clone()),
                client_node_id: Some(success.client_node_id),
                host_capabilities: Some(success.host_capabilities),
                host_label: self.host_label.clone(),
            },
            Err(error) => {
                let code = match error {
                    PairError::Invalid => ERR_PAIR_CODE_INVALID,
                    PairError::Expired => ERR_PAIR_CODE_EXPIRED,
                    PairError::PersistFailed => ERR_PAIR_PERSIST_FAILED,
                };
                PairResponse::error(code, error.message())
            }
        }
    }

    pub fn handle_control(&self, request: &ControlRequest) -> ControlResponse {
        if let Some(version) = request.protocol_version {
            if version != PROTOCOL_VERSION {
                return ControlResponse::error(
                    ERR_PROTOCOL_MISMATCH,
                    "unsupported protocol_version for control frame",
                    request.request_id.clone(),
                );
            }
        }
        match request.kind.as_str() {
            "CANCEL" => {
                let request_id = request.request_id.clone().unwrap_or_default();
                if request_id.trim().is_empty() {
                    return ControlResponse::error(
                        ERR_INVALID_REQUEST,
                        "CANCEL requires request_id",
                        None,
                    );
                }
                let cancelled = self.registry.cancel(&request_id);
                ControlResponse {
                    kind: "control_result",
                    protocol_version: PROTOCOL_VERSION,
                    ok: true,
                    status: ERR_CANCELLED.to_string(),
                    error_code: None,
                    message: Some("cancel dispatched".to_string()),
                    request_id: Some(request_id),
                    cancelled_count: cancelled,
                }
            }
            "ESTOP" => {
                let cancelled = self.estop_all();
                ControlResponse {
                    kind: "control_result",
                    protocol_version: PROTOCOL_VERSION,
                    ok: true,
                    status: ERR_ESTOP_TRIGGERED.to_string(),
                    error_code: None,
                    message: Some("emergency stop dispatched".to_string()),
                    request_id: None,
                    cancelled_count: cancelled,
                }
            }
            _ => ControlResponse::error(
                ERR_INVALID_REQUEST,
                "unsupported control frame type",
                request.request_id.clone(),
            ),
        }
    }

    /// Host-side second gate and built-in safe probe tool set plus the
    /// preview-gated asynchronous job tools (`job.preview`, `job.start`,
    /// `job.status`, `job.tail`, `job.subscribe`, `job.cancel`, `job.list`).
    pub async fn execute_rpc(&self, request: &RpcRequest) -> RpcResponse {
        self.execute_rpc_for_peer(None, request).await
    }

    pub async fn execute_rpc_for_peer(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
    ) -> RpcResponse {
        let request_id = request.request_id.as_str();
        if request.protocol_version != PROTOCOL_VERSION {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_PROTOCOL_MISMATCH,
                "unsupported protocol_version",
            );
        }
        if request_id.trim().is_empty() || request_id.len() > 128 {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_INVALID_REQUEST,
                "request_id is missing or too long",
            );
        }
        let Some(tier) = EffectTier::parse(&request.effect_tier) else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_INVALID_REQUEST,
                "effect_tier must be read_only, dry_run, or gated",
            );
        };
        let argv_policy = if matches!(request.tool_id.as_str(), "job.preview" | "job.start") {
            parse_argv_arg(&request.args)
                .ok()
                .map(|argv| {
                    let decision = classify_argv(&argv);
                    (argv, decision)
                })
        } else {
            None
        };
        if let Some((argv, ArgvDecision::HardDeny(reason))) = argv_policy.as_ref() {
            self.record_argv_deny(argv);
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_ARGV_DENIED,
                &format!("command denied by argv policy: {reason}"),
            );
        }
        let argv_forced_gated = matches!(
            argv_policy.as_ref().map(|(_, decision)| decision),
            Some(ArgvDecision::ForceGated(_))
        );
        if argv_forced_gated {
            if let Some((argv, _)) = argv_policy.as_ref() {
                eprintln!(
                    "abel-hostd argv_policy event=argv_gate tier=force_gated sample={}",
                    masked_argv_deny_sample(argv)
                );
            }
        }
        let is_ext_tool = matches!(
            request.tool_id.as_str(),
            "ext.preview"
                | "ext.list"
                | "ext.verify"
                | "ext.stage"
                | "ext.promote"
                | "ext.rollback"
                | "ext.invoke"
        );
        let is_mcp_tool = matches!(
            request.tool_id.as_str(),
            "mcp.list_servers" | "mcp.list_tools" | "mcp.call_tool"
        );
        let is_approval_tool = matches!(
            request.tool_id.as_str(),
            TOOL_APPROVAL_SUBSCRIBE | TOOL_APPROVAL_DECIDE
        );
        #[cfg(feature = "agent-sandbox")]
        let is_plan_tool = matches!(
            request.tool_id.as_str(),
            TOOL_PLAN_START | TOOL_PLAN_SUBSCRIBE | TOOL_PLAN_APPROVE
        );
        #[cfg(not(feature = "agent-sandbox"))]
        let is_plan_tool = false;
        #[cfg(feature = "agent-sandbox")]
        let is_agent_tool = matches!(
            request.tool_id.as_str(),
            TOOL_AGENT_RUN | TOOL_AGENT_STATUS | TOOL_AGENT_LIST | TOOL_AGENT_CANCEL
        );
        #[cfg(not(feature = "agent-sandbox"))]
        let is_agent_tool = false;
        let is_watcher_tool = matches!(
            request.tool_id.as_str(),
            "watcher.list"
                | "watcher.alerts"
                | "watcher.upsert"
                | "watcher.delete"
                | "watcher.run_now"
        );
        let is_gated_watcher_tool = matches!(
            request.tool_id.as_str(),
            "watcher.upsert" | "watcher.delete" | "watcher.run_now"
        );
        let is_ops_tool = matches!(
            request.tool_id.as_str(),
            TOOL_OPS_HEALTH | TOOL_OPS_OTA_LATEST | TOOL_OPS_OTA_CHUNK | TOOL_OPS_UPLOAD_DIAGNOSTICS
        );
        let is_gated_ops_tool = request.tool_id == TOOL_OPS_UPLOAD_DIAGNOSTICS;
        // ext.*, mcp.*, approval.*, watcher.* and ops.* tiers are enforced
        // server-side below and never trust the caller-supplied effect_tier.
        let effective_tier = if is_ext_tool {
            match request.tool_id.as_str() {
                "ext.list" | "ext.verify" => EffectTier::ReadOnly,
                "ext.preview" => EffectTier::DryRun,
                _ => EffectTier::Gated,
            }
        } else if is_mcp_tool {
            match request.tool_id.as_str() {
                "mcp.list_servers" | "mcp.list_tools" => EffectTier::ReadOnly,
                _ => EffectTier::Gated,
            }
        } else if is_approval_tool {
            match request.tool_id.as_str() {
                TOOL_APPROVAL_SUBSCRIBE => EffectTier::ReadOnly,
                _ => EffectTier::Gated,
            }
        } else if is_plan_tool {
            match request.tool_id.as_str() {
                TOOL_PLAN_SUBSCRIBE => EffectTier::ReadOnly,
                _ => EffectTier::Gated,
            }
        } else if is_agent_tool {
            match request.tool_id.as_str() {
                TOOL_AGENT_STATUS | TOOL_AGENT_LIST => EffectTier::ReadOnly,
                _ => EffectTier::Gated,
            }
        } else if is_watcher_tool {
            match request.tool_id.as_str() {
                "watcher.list" | "watcher.alerts" => EffectTier::ReadOnly,
                _ => EffectTier::Gated,
            }
        } else if is_ops_tool {
            match request.tool_id.as_str() {
                TOOL_OPS_HEALTH | TOOL_OPS_OTA_LATEST | TOOL_OPS_OTA_CHUNK => EffectTier::ReadOnly,
                _ => EffectTier::Gated,
            }
        } else if argv_forced_gated {
            EffectTier::Gated
        } else {
            tier
        };
        // Fail-closed paired-peer authorization for watcher & ops mutations.
        if is_gated_watcher_tool || is_gated_ops_tool {
            if let Err(response) =
                self.authorize_watcher_mutation(peer, request_id, request.tool_id.as_str())
            {
                return response;
            }
        }
        // Fail-closed: watcher tools are unusable until a scheduler is mounted.
        if is_watcher_tool && self.watcher_scheduler().is_none() {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_WATCHER_UNAVAILABLE,
                "watcher scheduler is not mounted on this host",
            );
        }
        // Fail-closed: managed CLI agent tools are unusable until a runner is mounted.
        #[cfg(feature = "agent-sandbox")]
        if is_agent_tool && self.agent_runner().is_none() {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_AGENT_UNAVAILABLE,
                "agent runner is not mounted on this host",
            );
        }
        let preview_issues_token = request.tool_id == "job.preview";
        // mcp.call_tool is gated by requiring effect_tier=gated from the paired
        // client after L2 approval; it has no host preview-token endpoint.
        // approval.decide is authenticated by its StrongBox ECDSA signature and
        // never consumes a preview_token.
        // agent.run / agent.cancel follow the plan.*/approval.* convention: no
        // host preview_token is issued for them, while paired-peer authorization,
        // EffectTier::Gated, and fail-closed AGENT_UNAVAILABLE remain enforced.
        // watcher.{upsert,delete,run_now} likewise authorize via the paired-peer
        // identity guard above; older clients may still send a preview_token,
        // which stays accepted and ignored.
        let token_required = !is_ext_tool
            && !is_mcp_tool
            && !is_approval_tool
            && !is_plan_tool
            && !is_agent_tool
            && !is_gated_watcher_tool
            && !is_gated_ops_tool
            && effective_tier == EffectTier::Gated
            && !preview_issues_token;
        if token_required
            && request
                .preview_token
                .as_deref()
                .map(str::trim)
                .unwrap_or("")
                .is_empty()
        {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_PREVIEW_TOKEN_REQUIRED,
                "gated requests require a non-empty preview_token",
            );
        }

        match request.tool_id.as_str() {
            "host.ping" => RpcResponse::ok(
                request_id,
                json!({
                    "pong": true,
                    "version": crate::version(),
                    "os": std::env::consts::OS,
                    "arch": std::env::consts::ARCH,
                    "effect_tier": request.effect_tier,
                }),
            ),
            "host.doctor" => {
                let report = crate::doctor::collect_for_config_dir(&self.config_dir);
                let text = report.to_json();
                match serde_json::from_str::<Value>(&text) {
                    Ok(mut payload) => {
                        if let Some(object) = payload.as_object_mut() {
                            object.insert(
                                "argv_deny_hits".to_string(),
                                json!(self.argv_deny_hits()),
                            );
                            object.insert(
                                "last_argv_deny_sample".to_string(),
                                match self.last_argv_deny_sample() {
                                    Some(sample) => Value::String(sample),
                                    None => Value::Null,
                                },
                            );
                        }
                        RpcResponse::ok(request_id, payload)
                    }
                    Err(_) => RpcResponse::error(
                        request_id,
                        "ERROR",
                        "DOCTOR_FAILED",
                        "failed to render doctor report",
                    ),
                }
            }
            "host.manifest" => RpcResponse::ok(request_id, self.host_manifest_payload()),
            "host.sleep" => self.execute_sleep(request, request_id).await,
            "job.preview" => self.execute_job_preview(peer, request, request_id),
            "job.start" => self.execute_job_start(peer, request, request_id),
            "job.status" => self.execute_job_status(request, request_id),
            "job.tail" => self.execute_job_tail(request, request_id),
            "job.subscribe" => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_INVALID_REQUEST,
                "job.subscribe is a streaming tool; use the dedicated stream transport entry",
            ),
            "job.cancel" => self.execute_job_cancel(request, request_id),
            "job.list" => self.execute_job_list(request, request_id),
            TOOL_APPROVAL_SUBSCRIBE => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_INVALID_REQUEST,
                "approval.subscribe is a streaming tool; use the dedicated stream transport entry",
            ),
            #[cfg(feature = "agent-sandbox")]
            TOOL_APPROVAL_DECIDE => self.execute_approval_decide(peer, request, request_id),
            #[cfg(feature = "agent-sandbox")]
            TOOL_PLAN_SUBSCRIBE => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_INVALID_REQUEST,
                "plan.subscribe is a streaming tool; use the dedicated stream transport entry",
            ),
            #[cfg(feature = "agent-sandbox")]
            TOOL_PLAN_START => self.execute_plan_start(peer, request, request_id),
            #[cfg(feature = "agent-sandbox")]
            TOOL_PLAN_APPROVE => self.execute_plan_approve(peer, request, request_id),
            #[cfg(feature = "agent-sandbox")]
            TOOL_AGENT_RUN => self.execute_agent_run(request, request_id),
            #[cfg(feature = "agent-sandbox")]
            TOOL_AGENT_STATUS => self.execute_agent_status(request, request_id),
            #[cfg(feature = "agent-sandbox")]
            TOOL_AGENT_LIST => self.execute_agent_list(request_id),
            #[cfg(feature = "agent-sandbox")]
            TOOL_AGENT_CANCEL => self.execute_agent_cancel(request, request_id),
            "ext.preview" => self.execute_ext_preview(peer, request, request_id),
            "ext.list" => execute_ext_result(request_id, self.ext.list_entries().map(|entries| json!({ "extensions": entries }))),
            "ext.verify" => execute_ext_result(request_id, self.ext.verify(&request.args)),
            "ext.stage" => self.execute_ext_gated(request_id, peer, "ext.stage", request, |args| self.ext.stage(args)),
            "ext.promote" => self.execute_ext_gated(request_id, peer, "ext.promote", request, |args| self.ext.promote(args)),
            "ext.rollback" => self.execute_ext_gated(request_id, peer, "ext.rollback", request, |args| self.ext.rollback(args)),
            "ext.invoke" => self.execute_ext_invoke(peer, request, request_id).await,
            "mcp.list_servers" => execute_mcp_result(request_id, self.mcp.list_servers()),
            "mcp.list_tools" => self.execute_mcp_list_tools(request, request_id).await,
            "mcp.call_tool" => {
                if tier != EffectTier::Gated {
                    return RpcResponse::error(
                        request_id,
                        "ERROR",
                        crate::mcp::ERR_MCP_INVALID_REQUEST,
                        "mcp.call_tool requires effect_tier=gated",
                    );
                }
                self.execute_mcp_call_tool(request, request_id).await
            }
            "watcher.list" => self.execute_watcher_list(request_id),
            "watcher.alerts" => self.execute_watcher_alerts(request, request_id),
            "watcher.upsert" => self.execute_watcher_upsert(peer, request, request_id),
            "watcher.delete" => self.execute_watcher_delete(peer, request, request_id),
            "watcher.run_now" => self.execute_watcher_run_now(peer, request, request_id).await,
            TOOL_OPS_HEALTH => self.execute_ops_health(request_id).await,
            TOOL_OPS_OTA_LATEST => self.execute_ops_ota_latest(peer, request, request_id).await,
            TOOL_OPS_OTA_CHUNK => self.execute_ops_ota_chunk(peer, request, request_id).await,
            TOOL_OPS_UPLOAD_DIAGNOSTICS => {
                self.execute_ops_upload_diagnostics(peer, request, request_id)
                    .await
            }
            _ => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_TOOL_NOT_FOUND,
                "unknown tool_id; only host.ping, host.doctor, host.sleep, job.preview, job.start, job.status, job.tail, job.subscribe, job.cancel, job.list, ext.*, mcp.*, and approval.* are available",
            ),
        }
    }

}

impl HostService {
    async fn execute_sleep(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let sleep_ms = match request.args.get("sleep_ms").and_then(Value::as_u64) {
            Some(value) if value <= MAX_SLEEP_MS => value,
            _ => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_INVALID_REQUEST,
                    "host.sleep requires args.sleep_ms within 0..=60000",
                );
            }
        };
        let deadline_ms = if request.deadline_ms == 0 {
            DEFAULT_DEADLINE_MS
        } else {
            request.deadline_ms
        };

        let (guard, mut cancel_rx) = match self.registry.register(request_id) {
            Ok(pair) => pair,
            Err(_) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_INVALID_REQUEST,
                    "request_id is already in flight",
                );
            }
        };

        enum SleepOutcome {
            Completed,
            Cancelled(CancelReason),
            Deadline,
        }

        let outcome = {
            let cancel_wait = async {
                loop {
                    let snapshot: Option<CancelReason> = *cancel_rx.borrow();
                    if let Some(reason) = snapshot {
                        return reason;
                    }
                    if cancel_rx.changed().await.is_err() {
                        std::future::pending::<CancelReason>().await;
                    }
                }
            };
            let sleep = tokio::time::sleep(Duration::from_millis(sleep_ms));
            let deadline = tokio::time::sleep(Duration::from_millis(deadline_ms));
            tokio::select! {
                reason = cancel_wait => SleepOutcome::Cancelled(reason),
                _ = sleep => SleepOutcome::Completed,
                _ = deadline => SleepOutcome::Deadline,
            }
        };
        drop(guard);

        match outcome {
            SleepOutcome::Completed => RpcResponse::ok(
                request_id,
                json!({ "slept_ms": sleep_ms, "tool": "host.sleep" }),
            ),
            SleepOutcome::Cancelled(CancelReason::Cancelled) => RpcResponse::error(
                request_id,
                ERR_CANCELLED,
                ERR_CANCELLED,
                "request cancelled by CANCEL",
            ),
            SleepOutcome::Cancelled(CancelReason::Estop) => RpcResponse::error(
                request_id,
                ERR_ESTOP_TRIGGERED,
                ERR_ESTOP_TRIGGERED,
                "request cancelled by ESTOP",
            ),
            SleepOutcome::Deadline => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_DEADLINE_EXCEEDED,
                "request deadline exceeded",
            ),
        }
    }
}

pub(crate) fn job_error_response(request_id: &str, error: &JobError) -> RpcResponse {
    RpcResponse::error(request_id, "ERROR", error.code(), &error.message())
}

fn parse_argv_arg(args: &Value) -> Result<Vec<String>, JobError> {
    let Some(value) = args.get("argv") else {
        return Err(JobError::InvalidRequest(
            "args.argv is required".to_string(),
        ));
    };
    let Some(items) = value.as_array() else {
        return Err(JobError::InvalidRequest(
            "args.argv must be an array of strings".to_string(),
        ));
    };
    if items.is_empty() {
        return Err(JobError::InvalidRequest(
            "args.argv must be a non-empty array".to_string(),
        ));
    }
    let mut argv = Vec::with_capacity(items.len());
    for item in items {
        let Some(text) = item.as_str() else {
            return Err(JobError::InvalidRequest(
                "args.argv entries must be strings".to_string(),
            ));
        };
        argv.push(text.to_string());
    }
    Ok(argv)
}

fn parse_required_string(args: &Value, key: &str) -> Result<String, JobError> {
    match args.get(key).and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() => Ok(value.to_string()),
        _ => Err(JobError::InvalidRequest(format!(
            "args.{key} must be a non-empty string"
        ))),
    }
}

fn parse_optional_string(args: &Value, key: &str) -> Result<Option<String>, JobError> {
    match args.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(value)) => Ok(Some(value.clone())),
        Some(_) => Err(JobError::InvalidRequest(format!(
            "args.{key} must be a string"
        ))),
    }
}

fn parse_optional_u64(args: &Value, key: &str) -> Result<Option<u64>, JobError> {
    match args.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(value) => value.as_u64().map(Some).ok_or_else(|| {
            JobError::InvalidRequest(format!("args.{key} must be a non-negative integer"))
        }),
    }
}

fn parse_optional_usize(args: &Value, key: &str) -> Result<Option<usize>, JobError> {
    match parse_optional_u64(args, key)? {
        None => Ok(None),
        Some(value) => usize::try_from(value).map(Some).map_err(|_| {
            JobError::InvalidRequest(format!("args.{key} is out of range"))
        }),
    }
}

