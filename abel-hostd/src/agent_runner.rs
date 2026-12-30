//! Managed agent runner isolated in git
//! worktrees and bubblewrap namespaces.
//!
//! Security contract:
//! - Abel requires a configured remote model. Unknown backends fail closed.
//! - Workspaces must canonicalize strictly inside `allowed_dirs`.
//! - Host API keys are never passed into adapters or sandboxed processes; only
//!   a fresh ephemeral session token is created per run and revoked on exit.
//! - `BwrapAgentLauncher` probes bubblewrap (`probe_bwrap()`) fail-closed and
//!   never falls back to unsandboxed execution.
//! - After every run (including failed, cancelled, timed-out, or estop-killed
//!   runs), the host independently captures `ReadBackEvidence` from the git
//!   worktree and never trusts CLI stdout.
//! - Dirty worktrees containing unreviewed changes are never deleted.
//! - Every recorded event string and error message is masked via
//!   `crate::rpc::credential_mask` with the ephemeral session token redacted.

use std::collections::{HashMap, VecDeque};
use std::ffi::OsString;
use std::fmt;
use std::fs;
use std::future::Future;
use std::path::{Component, Path, PathBuf};
use std::pin::Pin;
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::sync::{oneshot, watch};

use crate::adapter::{
    adapter_for, AdapterEvent, AdapterFileArtifact, AdapterLaunchRequest, AdapterLaunchSpec,
    AdapterUsage, BackendKind,
};
use crate::broker::{uds_ipc, ApprovalGate, BrokerDecision, BrokerError, ToolProposal};
use crate::proxy::ledger::Ledger;
use crate::proxy::server::{self as proxy_server, ProviderConfig, ProxyState};
use crate::proxy::taint::TaintScanner;
use crate::rpc::credential_mask;
use crate::sandbox::approval_ledger::ApprovalLedger;
use crate::sandbox::bwrap::{
    build_bwrap_args, is_ephemeral_session_token, loopback_bridge_listen_addr, probe_bwrap,
    session_env_entry_allowed, validate_session_env, BwrapSpec, SANDBOX_HOME,
};
use crate::sandbox::SandboxError;
use crate::sandbox::readback::{capture_readback, ReadBackEvidence};
use crate::sandbox::worktree::{verify_workspace_rev, SessionWorktree};
use crate::storage::{hex_encode, random_bytes};

pub const MAX_PROMPT_BYTES: usize = 16 * 1024;
pub const DEFAULT_TIMEOUT_SECS: u64 = 300;
pub const MIN_TIMEOUT_SECS: u64 = 15;
pub const MAX_TIMEOUT_SECS: u64 = 1800;
pub const MAX_CONCURRENT_RUNS: usize = 2;
pub const MAX_HISTORY: usize = 32;
pub const MAX_EVENTS: usize = 200;

pub const DEFAULT_TOKEN_BUDGET_LIMIT: i64 = 200_000;
const KILL_GRACE: Duration = Duration::from_millis(500);
const KILL_GIVE_UP: Duration = Duration::from_secs(2);
const SIGTERM: i32 = 15;
const SIGKILL: i32 = 9;
const MIN_RUN_ID_BYTES: usize = 2;
const MAX_RUN_ID_BYTES: usize = 48;

pub const RUNNABLE_AGENT_BACKENDS: [&str; 3] = ["abel", "claude_code", "codex"];

pub fn runnable_agent_backends() -> &'static [&'static str] {
    &RUNNABLE_AGENT_BACKENDS
}

static RUN_COUNTER: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AgentRunnerError {
    Unavailable(String),
    Invalid(String),
    Denied(String),
    NotFound(String),
    LimitExceeded(String),
    Estop(String),
    Internal(String),
}

impl AgentRunnerError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::Unavailable(_) => "AGENT_UNAVAILABLE",
            Self::Invalid(_) => "AGENT_INVALID_REQUEST",
            Self::Denied(_) => "AGENT_DENIED",
            Self::NotFound(_) => "AGENT_NOT_FOUND",
            Self::LimitExceeded(_) => "AGENT_LIMIT_EXCEEDED",
            Self::Estop(_) => "ESTOP_TRIGGERED",
            Self::Internal(_) => "AGENT_INTERNAL_ERROR",
        }
    }

    pub fn message(&self) -> String {
        match self {
            Self::Unavailable(msg)
            | Self::Invalid(msg)
            | Self::Denied(msg)
            | Self::NotFound(msg)
            | Self::LimitExceeded(msg)
            | Self::Estop(msg)
            | Self::Internal(msg) => msg.clone(),
        }
    }
}

impl fmt::Display for AgentRunnerError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message())
    }
}

impl std::error::Error for AgentRunnerError {}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AgentRunRequest {
    pub backend: String,
    pub prompt: String,
    #[serde(default)]
    pub workspace_dir: Option<String>,
    #[serde(default)]
    pub timeout_secs: Option<u64>,
    #[serde(default)]
    pub token_budget_limit: Option<i64>,
    #[serde(default)]
    pub run_id: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StopReason {
    Cancel,
    Estop,
    Timeout,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AgentRunState {
    Queued,
    Running,
    Completed,
    Failed,
    Cancelled,
    EstopKilled,
    TimedOut,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AgentRunSnapshot {
    pub run_id: String,
    pub backend: String,
    pub session_id: String,
    pub workspace_base_rev: String,
    pub worktree_path: String,
    pub branch_name: String,
    pub state: AgentRunState,
    pub events: Vec<AdapterEvent>,
    pub readback: Option<ReadBackEvidence>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub diff_preview: Option<String>,
    pub usage: AdapterUsage,
    pub error_code: Option<String>,
    pub error_message: Option<String>,
    pub started_ms: u64,
    pub finished_ms: Option<u64>,
}

#[derive(Debug, Clone)]
pub struct AgentLaunchContext {
    pub run_id: String,
    pub session_id: String,
    pub backend: BackendKind,
    pub worktree: SessionWorktree,
    pub state_dir: PathBuf,
    pub launch_spec: AdapterLaunchSpec,
    pub session_token: String,
    pub token_budget_limit: i64,
    pub timeout_secs: u64,
    pub ephemeral_home: PathBuf,
    pub proxy_uds_path: PathBuf,
    pub broker_uds_path: PathBuf,
    /// Concrete loopback port for the in-sandbox `__uds-http-bridge-exec`
    /// listener. Must be non-zero and never the rejected placeholder port 1.
    pub bridge_port: u16,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AgentLaunchOutcome {
    pub exit_code: Option<i32>,
    pub stop_reason: Option<StopReason>,
    pub error_code: Option<String>,
    pub error_message: Option<String>,
}

impl AgentLaunchOutcome {
    pub fn completed(exit_code: i32) -> Self {
        Self {
            exit_code: Some(exit_code),
            stop_reason: None,
            error_code: None,
            error_message: None,
        }
    }

    pub fn stopped(reason: StopReason) -> Self {
        Self {
            exit_code: None,
            stop_reason: Some(reason),
            error_code: None,
            error_message: None,
        }
    }

    pub fn failed(code: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            exit_code: None,
            stop_reason: None,
            error_code: Some(code.into()),
            error_message: Some(message.into()),
        }
    }
}

pub type EventSink = Arc<dyn Fn(AdapterEvent) + Send + Sync>;

pub trait AgentLauncher: Send + Sync {
    fn native_available(&self) -> bool {
        false
    }

    fn launch<'a>(
        &'a self,
        ctx: AgentLaunchContext,
        stop_rx: watch::Receiver<Option<StopReason>>,
        on_event: EventSink,
    ) -> Pin<Box<dyn Future<Output = Result<AgentLaunchOutcome, AgentRunnerError>> + Send + 'a>>;
}

/// Fail-closed default approval gate used when no interactive host approval
/// callback is wired into the UDS broker socket.
struct DenyAllApprovalGate;

impl ApprovalGate for DenyAllApprovalGate {
    fn evaluate(&self, _proposal: &ToolProposal) -> Result<BrokerDecision, BrokerError> {
        Ok(BrokerDecision::deny(
            "DENY_NO_APPROVAL",
            "managed agent tool proposal requires explicit host approval",
        ))
    }
}

struct SharedApprovalGate(Arc<dyn ApprovalGate>);

impl ApprovalGate for SharedApprovalGate {
    fn evaluate(&self, proposal: &ToolProposal) -> Result<BrokerDecision, BrokerError> {
        self.0.evaluate(proposal)
    }
}

/// Default production launcher executing CLI agents inside bubblewrap with
/// unshared user/net/pid namespaces, read-only git common/pointer mounts,
/// ephemeral home artifacts, and per-run UDS proxy + broker endpoints.
pub struct BwrapAgentLauncher {
    proxy_ledger: Option<Arc<Ledger>>,
    taint: Option<Arc<TaintScanner>>,
    providers: HashMap<String, ProviderConfig>,
    native_provider: Option<(String, ProviderConfig)>,
    approval_gate: Arc<dyn ApprovalGate>,
    /// Absolute path of the `abel-hostd` binary mounted into the sandbox as
    /// `/run/abel/abel-hostd` to run `__uds-http-bridge-exec`. Defaults to
    /// `std::env::current_exe()`.
    hostd_binary: Option<PathBuf>,
}

impl Default for BwrapAgentLauncher {
    fn default() -> Self {
        Self::new()
    }
}

impl BwrapAgentLauncher {
    pub fn new() -> Self {
        Self {
            proxy_ledger: None,
            taint: None,
            providers: HashMap::new(),
            native_provider: None,
            approval_gate: Arc::new(DenyAllApprovalGate),
            hostd_binary: None,
        }
    }

    pub fn with_proxy(
        mut self,
        ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
        providers: HashMap<String, ProviderConfig>,
    ) -> Self {
        self.proxy_ledger = Some(ledger);
        self.taint = Some(taint);
        self.providers = providers;
        self
    }

    pub fn with_approval_gate(mut self, gate: Arc<dyn ApprovalGate>) -> Self {
        self.approval_gate = gate;
        self
    }

    pub fn with_native_provider(mut self, model: String, provider: ProviderConfig) -> Self {
        self.native_provider = Some((model, provider));
        self
    }

    /// Overrides the `abel-hostd` binary mounted as the sandbox bridge
    /// supervisor. Production uses `current_exe()`; tests point this at the
    /// built `abel-hostd` executable.
    pub fn with_hostd_binary(mut self, binary: impl Into<PathBuf>) -> Self {
        self.hostd_binary = Some(binary.into());
        self
    }

    fn resolve_hostd_binary(&self) -> Result<PathBuf, AgentRunnerError> {
        if let Some(path) = &self.hostd_binary {
            return Ok(path.clone());
        }
        std::env::current_exe().map_err(|error| {
            AgentRunnerError::Unavailable(format!(
                "failed to resolve abel-hostd binary for sandbox bridge: {error}"
            ))
        })
    }
}

impl AgentLauncher for BwrapAgentLauncher {
    fn native_available(&self) -> bool {
        self.native_provider.is_some() && self.proxy_ledger.is_some()
    }

    fn launch<'a>(
        &'a self,
        mut ctx: AgentLaunchContext,
        mut stop_rx: watch::Receiver<Option<StopReason>>,
        on_event: EventSink,
    ) -> Pin<Box<dyn Future<Output = Result<AgentLaunchOutcome, AgentRunnerError>> + Send + 'a>> {
        Box::pin(async move {
            // Fail-closed: refuse to execute if bubblewrap or unprivileged
            // namespaces are unavailable. Never fall back unsandboxed.
            let bwrap = probe_bwrap()
                .map_err(|error| AgentRunnerError::Unavailable(error.to_string()))?;

            // Fail closed before touching runtime dirs: the bridge must listen
            // on a concrete loopback port (never the old placeholder port 1)
            // and may only carry an ephemeral proxy session token.
            let bridge_listen = loopback_bridge_listen_addr(ctx.bridge_port)
                .map_err(|error| AgentRunnerError::Denied(error.to_string()))?;
            if !is_ephemeral_session_token(&ctx.session_token) {
                return Err(AgentRunnerError::Denied(
                    "refusing to launch sandbox with a non-ephemeral session token".to_string(),
                ));
            }
            validate_bridge_env_port(&ctx.launch_spec.env, ctx.bridge_port)?;
            let hostd_binary = self.resolve_hostd_binary()?;

            let (program_path, providers) = if ctx.backend == BackendKind::Abel {
                let (model, provider) = self.native_provider.as_ref().ok_or_else(|| {
                    AgentRunnerError::Unavailable("Abel remote model is not configured".into())
                })?;
                ctx.launch_spec.env.push(("ABEL_AGENT_MODEL".into(), model.clone()));
                (
                    PathBuf::from(crate::sandbox::bwrap::SANDBOX_BRIDGE_BINARY),
                    HashMap::from([("abel".into(), provider.clone())]),
                )
            } else {
                let program = resolve_executable_on_path(&ctx.launch_spec.program)
                    .ok_or_else(|| {
                        AgentRunnerError::Unavailable(format!(
                            "backend CLI binary '{}' was not found on PATH",
                            ctx.launch_spec.program
                        ))
                    })?;
                (program, self.providers.clone())
            };

            prepare_dir_0700(&ctx.ephemeral_home)?;
            write_artifacts(&ctx.ephemeral_home, &ctx.launch_spec.artifacts)?;

            if let Some(parent) = ctx.broker_uds_path.parent() {
                prepare_dir_0700(parent)?;
            }
            if let Some(parent) = ctx.proxy_uds_path.parent() {
                prepare_dir_0700(parent)?;
            }

            let proxy_state = match (&self.proxy_ledger, &self.taint) {
                (Some(ledger), Some(taint)) => {
                    let https_proxy = if ctx.backend == BackendKind::Abel {
                        std::env::var("ABEL_AGENT_HTTPS_PROXY").ok().filter(|value| !value.trim().is_empty())
                    } else {
                        None
                    };
                    let state = ProxyState::with_https_proxy(
                        ledger.clone(), taint.clone(), providers, https_proxy.as_deref(),
                    )
                    .map_err(|error| AgentRunnerError::Unavailable(error.to_string()))?;
                    let expires_at_ms = now_ms_i64()
                        .saturating_add((ctx.timeout_secs.saturating_add(60)) as i64 * 1000);
                    ledger
                        .create_session(
                            &ctx.session_id,
                            &ctx.session_token,
                            ctx.backend.as_str(),
                            ctx.token_budget_limit,
                            expires_at_ms,
                            false,
                        )
                        .map_err(|error| AgentRunnerError::Internal(format!(
                            "failed to register proxy session: {error}"
                        )))?;
                    Some(Arc::new(state))
                }
                _ => None,
            };

            // Spawn per-run UDS broker gate (fail-closed).
            let (broker_shutdown_tx, broker_shutdown_rx) = oneshot::channel::<()>();
            let broker_gate = Arc::new(SharedApprovalGate(self.approval_gate.clone()));
            let broker_path = ctx.broker_uds_path.clone();
            let broker_task = tokio::spawn(async move {
                let _ = uds_ipc::serve_uds_gate_until(broker_path, broker_gate, async move {
                    let _ = broker_shutdown_rx.await;
                })
                .await;
            });

            // Spawn per-run UDS proxy server when ledger + taint are configured,
            // or a fail-closed 503 UDS responder otherwise so no host credentials
            // are ever reachable.
            let (proxy_shutdown_tx, proxy_shutdown_rx) = oneshot::channel::<()>();
            let created_proxy_session = proxy_state.is_some();
            let proxy_task = match proxy_state {
                Some(state) => {
                    let router = proxy_server::build_router(state);
                    let proxy_path = ctx.proxy_uds_path.clone();
                    tokio::spawn(async move {
                        let _ = proxy_server::serve_uds(proxy_path, router, async move {
                            let _ = proxy_shutdown_rx.await;
                        })
                        .await;
                    })
                }
                None => {
                    let proxy_path = ctx.proxy_uds_path.clone();
                    tokio::spawn(async move {
                        let _ = serve_unavailable_uds(proxy_path, async move {
                            let _ = proxy_shutdown_rx.await;
                        })
                        .await;
                    })
                }
            };

            // Wait briefly for both UDS sockets to bind before launching bwrap.
            let sockets = tokio::try_join!(
                wait_for_socket(&ctx.broker_uds_path, Duration::from_secs(2)),
                wait_for_socket(&ctx.proxy_uds_path, Duration::from_secs(2)),
            );
            if let Err(error) = sockets {
                stop_runtime_tasks(
                    broker_shutdown_tx, proxy_shutdown_tx, broker_task, proxy_task,
                    self.proxy_ledger.as_ref(), created_proxy_session, &ctx.session_id,
                ).await;
                return Err(error);
            }

            // Preserve bwrap.rs strict session_env allowlist: zero real API keys
            // or secret-named vars are ever forwarded into the sandbox
            // environment; only the ephemeral proxy session token rides along
            // in the proxy credential variable consumed by the CLI adapter.
            let safe_env = filter_safe_bwrap_env(&ctx.launch_spec.env);
            let spec_result = BwrapSpec::new(
                &ctx.worktree.worktree_path,
                &ctx.worktree.git_common_dir,
                &ctx.state_dir,
                &ctx.proxy_uds_path,
                &ctx.broker_uds_path,
                &program_path,
            )
            .with_args(ctx.launch_spec.args.iter().map(OsString::from).collect())
            .with_session_env(safe_env)
            .with_ro_bind(&ctx.ephemeral_home, SANDBOX_HOME)
            // Wrap the CLI behind `/run/abel/abel-hostd __uds-http-bridge-exec`
            // so `127.0.0.1:<bridge_port>` inside `--unshare-net` reaches the
            // mounted `/run/abel/proxy.sock` UDS.
            .into_bridge_wrapped_command(&hostd_binary, &bridge_listen)
            .map_err(map_sandbox_launch_error)
            .and_then(|spec| {
                // Re-run bwrap.rs validation (strict env allowlist, command,
                // sockets, bridge listen port) before spawning; fail closed.
                validate_session_env(&spec.session_env).map_err(map_sandbox_launch_error)?;
                let bwrap_args = build_bwrap_args(&spec).map_err(map_sandbox_launch_error)?;
                Ok((spec, bwrap_args))
            });

            let (spec, bwrap_args) = match spec_result {
                Ok(built) => built,
                Err(error) => {
                    stop_runtime_tasks(
                        broker_shutdown_tx,
                        proxy_shutdown_tx,
                        broker_task,
                        proxy_task,
                        self.proxy_ledger.as_ref(),
                        created_proxy_session,
                        &ctx.session_id,
                    )
                    .await;
                    return Err(error);
                }
            };

            let mut command = Command::new(&bwrap);
            command.args(&bwrap_args);
            command.env_clear();
            command
                .env(
                    "PATH",
                    "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                )
                .env("HOME", SANDBOX_HOME)
                .env("TMPDIR", "/tmp")
                .env("LANG", "C.UTF-8");
            for (key, value) in &spec.session_env {
                command.env(key, value);
            }
            command.stdin(Stdio::null());
            command.stdout(Stdio::piped());
            command.stderr(Stdio::piped());
            #[cfg(unix)]
            {
                command.process_group(0);
            }

            let spawn_result = command.spawn();
            let mut child = match spawn_result {
                Ok(child) => child,
                Err(error) => {
                    stop_runtime_tasks(
                        broker_shutdown_tx,
                        proxy_shutdown_tx,
                        broker_task,
                        proxy_task,
                        self.proxy_ledger.as_ref(),
                        created_proxy_session,
                        &ctx.session_id,
                    )
                    .await;
                    return Err(AgentRunnerError::Unavailable(format!(
                        "failed to spawn bwrap: {error}"
                    )));
                }
            };

            let pgid = child.id().unwrap_or(0);
            let stdout = child.stdout.take();
            let stderr = child.stderr.take();
            let backend = ctx.backend;
            let on_event_stdout = on_event.clone();
            let stdout_task = stdout.map(|out| {
                tokio::spawn(async move {
                    let mut lines = BufReader::new(out).lines();
                    while let Ok(Some(line)) = lines.next_line().await {
                        let event = adapter_for(backend).parse_event_line(&line);
                        if !matches!(event, AdapterEvent::RawIgnored) {
                            on_event_stdout(event);
                        }
                    }
                })
            });
            let stderr_task = stderr.map(|err| {
                tokio::spawn(async move {
                    let mut buf = Vec::new();
                    let _ = err.take(8192).read_to_end(&mut buf).await;
                    String::from_utf8_lossy(&buf).trim().to_string()
                })
            });

            let mut stop_reason: Option<StopReason> = *stop_rx.borrow();
            let mut kill_deadline: Option<tokio::time::Instant> = None;
            let mut give_up_deadline: Option<tokio::time::Instant> = None;
            let mut kill_sent = false;
            if stop_reason.is_some() {
                let _ = signal_group(pgid, SIGTERM);
                kill_deadline = Some(tokio::time::Instant::now() + KILL_GRACE);
            }

            let status = loop {
                let kill_at = kill_deadline
                    .unwrap_or_else(|| tokio::time::Instant::now() + Duration::from_secs(86_400));
                let give_up_at = give_up_deadline
                    .unwrap_or_else(|| tokio::time::Instant::now() + Duration::from_secs(86_400));
                tokio::select! {
                    result = child.wait() => break result.ok(),
                    changed = stop_rx.changed(), if stop_reason.is_none() => {
                        let next_reason = if changed.is_err() {
                            Some(StopReason::Cancel)
                        } else {
                            *stop_rx.borrow()
                        };
                        if let Some(reason) = next_reason {
                            stop_reason = Some(reason);
                            let _ = signal_group(pgid, SIGTERM);
                            kill_deadline = Some(tokio::time::Instant::now() + KILL_GRACE);
                        }
                    }
                    _ = tokio::time::sleep_until(kill_at), if kill_deadline.is_some() && !kill_sent => {
                        kill_sent = true;
                        let _ = signal_group(pgid, SIGKILL);
                        give_up_deadline = Some(tokio::time::Instant::now() + KILL_GIVE_UP);
                    }
                    _ = tokio::time::sleep_until(give_up_at), if give_up_deadline.is_some() => {
                        let _ = child.start_kill();
                        break None;
                    }
                }
            };

            if let Some(task) = stdout_task {
                let _ = tokio::time::timeout(Duration::from_secs(2), task).await;
            }
            let stderr_text = if let Some(task) = stderr_task {
                tokio::time::timeout(Duration::from_secs(2), task)
                    .await
                    .ok()
                    .and_then(Result::ok)
                    .unwrap_or_default()
            } else {
                String::new()
            };

            stop_runtime_tasks(
                broker_shutdown_tx,
                proxy_shutdown_tx,
                broker_task,
                proxy_task,
                self.proxy_ledger.as_ref(),
                created_proxy_session,
                &ctx.session_id,
            )
            .await;

            if let Some(reason) = stop_reason {
                return Ok(AgentLaunchOutcome::stopped(reason));
            }
            match status {
                Some(exit) => {
                    let code = exit.code().unwrap_or(-1);
                    if code == 0 {
                        Ok(AgentLaunchOutcome::completed(0))
                    } else {
                        let detail = if stderr_text.is_empty() {
                            format!("agent exited with status {code}")
                        } else {
                            format!("agent exited with status {code}: {stderr_text}")
                        };
                        Ok(AgentLaunchOutcome {
                            exit_code: Some(code),
                            stop_reason: None,
                            error_code: Some("AGENT_EXIT_NONZERO".to_string()),
                            error_message: Some(detail),
                        })
                    }
                }
                None => Ok(AgentLaunchOutcome::failed(
                    "AGENT_INTERNAL_ERROR",
                    "failed to wait for sandboxed agent process",
                )),
            }
        })
    }
}

struct ActiveRunHandle {
    stop_tx: watch::Sender<Option<StopReason>>,
}

struct RunnerState {
    active: HashMap<String, ActiveRunHandle>,
    history: VecDeque<String>,
    runs: HashMap<String, AgentRunSnapshot>,
}

pub struct AgentRunner {
    default_workspace_dir: PathBuf,
    allowed_dirs: Vec<PathBuf>,
    state_dir: PathBuf,
    launcher: Arc<dyn AgentLauncher>,
    approval_ledger: Option<Arc<ApprovalLedger>>,
    proxy_ledger: Option<Arc<Ledger>>,
    taint: Option<Arc<TaintScanner>>,
    default_token_budget_limit: i64,
    estop_triggered: AtomicBool,
    state: Arc<Mutex<RunnerState>>,
}

impl AgentRunner {
    pub fn new(
        default_workspace_dir: PathBuf,
        allowed_dirs: Vec<PathBuf>,
        state_dir: PathBuf,
        launcher: Arc<dyn AgentLauncher>,
    ) -> Result<Self, AgentRunnerError> {
        if allowed_dirs.is_empty() {
            return Err(AgentRunnerError::Invalid(
                "allowed_dirs must not be empty".to_string(),
            ));
        }
        let mut canonical_allowed = Vec::with_capacity(allowed_dirs.len());
        for dir in allowed_dirs {
            let canonical = fs::canonicalize(&dir).map_err(|error| {
                AgentRunnerError::Invalid(format!(
                    "allowed directory is not accessible: {}: {error}",
                    dir.display()
                ))
            })?;
            if !canonical.is_dir() {
                return Err(AgentRunnerError::Invalid(format!(
                    "allowed directory is not a directory: {}",
                    canonical.display()
                )));
            }
            if !canonical_allowed.contains(&canonical) {
                canonical_allowed.push(canonical);
            }
        }
        let canonical_default = fs::canonicalize(&default_workspace_dir).map_err(|error| {
            AgentRunnerError::Invalid(format!(
                "default workspace directory is not accessible: {}: {error}",
                default_workspace_dir.display()
            ))
        })?;
        if !canonical_default.is_dir() {
            return Err(AgentRunnerError::Invalid(format!(
                "default workspace directory is not a directory: {}",
                canonical_default.display()
            )));
        }
        if !canonical_allowed
            .iter()
            .any(|root| canonical_default.starts_with(root))
        {
            return Err(AgentRunnerError::Denied(
                "default workspace directory must be inside allowed_dirs".to_string(),
            ));
        }
        fs::create_dir_all(&state_dir).map_err(|error| {
            AgentRunnerError::Internal(format!("failed to create state directory: {error}"))
        })?;
        let canonical_state = fs::canonicalize(&state_dir).map_err(|error| {
            AgentRunnerError::Internal(format!("failed to resolve state directory: {error}"))
        })?;
        Ok(Self {
            default_workspace_dir: canonical_default,
            allowed_dirs: canonical_allowed,
            state_dir: canonical_state,
            launcher,
            approval_ledger: None,
            proxy_ledger: None,
            taint: None,
            default_token_budget_limit: DEFAULT_TOKEN_BUDGET_LIMIT,
            estop_triggered: AtomicBool::new(false),
            state: Arc::new(Mutex::new(RunnerState {
                active: HashMap::new(),
                history: VecDeque::new(),
                runs: HashMap::new(),
            })),
        })
    }

    pub fn with_approval_ledger(mut self, ledger: Arc<ApprovalLedger>) -> Self {
        self.approval_ledger = Some(ledger);
        self
    }

    pub fn with_proxy_ledger(mut self, ledger: Arc<Ledger>) -> Self {
        self.proxy_ledger = Some(ledger);
        self
    }

    pub fn with_taint_scanner(mut self, taint: Arc<TaintScanner>) -> Self {
        self.taint = Some(taint);
        self
    }

    pub fn with_token_budget_limit(mut self, limit: i64) -> Self {
        if limit > 0 {
            self.default_token_budget_limit = limit;
        }
        self
    }

    pub fn is_estop_triggered(&self) -> bool {
        self.estop_triggered.load(Ordering::SeqCst)
    }

    pub fn approval_ledger(&self) -> Option<&Arc<ApprovalLedger>> {
        self.approval_ledger.as_ref()
    }

    pub fn proxy_ledger(&self) -> Option<&Arc<Ledger>> {
        self.proxy_ledger.as_ref()
    }

    pub fn taint_scanner(&self) -> Option<&Arc<TaintScanner>> {
        self.taint.as_ref()
    }

    pub fn supported_backends(&self) -> Vec<&'static str> {
        runnable_agent_backends()
            .iter()
            .copied()
            .filter(|backend| *backend != "abel" || self.launcher.native_available())
            .collect()
    }

    /// Starts a managed agent run in a fresh isolated git worktree.
    pub fn start(&self, req: AgentRunRequest) -> Result<AgentRunSnapshot, AgentRunnerError> {
        if self.is_estop_triggered() {
            return Err(AgentRunnerError::Estop(
                "emergency stop is active; new agent runs are refused".to_string(),
            ));
        }
        let backend = parse_allowed_backend(&req.backend)?;
        if backend == BackendKind::Abel && !self.launcher.native_available() {
            return Err(AgentRunnerError::Unavailable(
                "Abel requires a remote OpenAI-compatible chat model in the host provider vault".into(),
            ));
        }
        validate_prompt(&req.prompt)?;
        let workspace_dir = self.resolve_workspace(req.workspace_dir.as_deref())?;
        let timeout_secs = req
            .timeout_secs
            .unwrap_or(DEFAULT_TIMEOUT_SECS)
            .clamp(MIN_TIMEOUT_SECS, MAX_TIMEOUT_SECS);
        let token_budget_limit = match req.token_budget_limit {
            Some(limit) if limit > 0 => limit,
            Some(_) => {
                return Err(AgentRunnerError::Invalid(
                    "token_budget_limit must be positive".to_string(),
                ))
            }
            None => self.default_token_budget_limit,
        };
        let run_id = match req.run_id.as_deref() {
            Some(raw) => {
                validate_run_id(raw)?;
                raw.to_string()
            }
            None => generate_run_id()?,
        };
        let session_id = format!("agent-{run_id}");

        // Reserve concurrency slot and verify run_id uniqueness before touching git.
        {
            let state = lock_state(&self.state);
            if state.active.len() >= MAX_CONCURRENT_RUNS {
                return Err(AgentRunnerError::LimitExceeded(format!(
                    "maximum concurrent agent runs ({MAX_CONCURRENT_RUNS}) reached"
                )));
            }
            if state.runs.contains_key(&run_id) || state.active.contains_key(&run_id) {
                return Err(AgentRunnerError::Invalid(format!(
                    "run_id '{run_id}' already exists"
                )));
            }
        }

        let worktree_root = self.state_dir.join("agent-worktrees");
        let worktree_path = worktree_root.join(&run_id);
        let worktree = SessionWorktree::create(&workspace_dir, &worktree_path, &session_id)
            .map_err(|error| {
                AgentRunnerError::Invalid(format!("failed to create session worktree: {error}"))
            })?;
        let base_rev = worktree.workspace_base_rev.clone();
        let short_rev = &base_rev[..base_rev.len().min(12)];
        let branch_name = format!("detached@{short_rev}");

        let run_runtime_dir = self.state_dir.join("agent-runs").join(&run_id);
        let ephemeral_home = run_runtime_dir.join("home");
        let proxy_uds_path = run_runtime_dir.join("proxy.sock");
        let broker_uds_path = run_runtime_dir.join("broker.sock");

        let session_token = generate_session_token().inspect_err(|_| {
            let _ = worktree.remove_self();
        })?;
        // Allocate a concrete loopback port for the in-sandbox bridge before
        // building the adapter spec so `*_BASE_URL` points at it. The sandbox
        // runs in its own network namespace (`--unshare-net`), so this port
        // only needs to be a valid non-zero loopback port inside that namespace.
        let bridge_port = allocate_bridge_port().inspect_err(|_| {
            let _ = worktree.remove_self();
        })?;
        let hostd_bin = std::env::current_exe().unwrap_or_else(|_| PathBuf::from("abel-hostd"));
        let adapter_req = AdapterLaunchRequest::new(
            req.prompt.clone(),
            bridge_port,
            session_token.clone(),
            hostd_bin,
            broker_uds_path.clone(),
        )
        .with_ephemeral_home(ephemeral_home.clone());

        let launch_spec = adapter_for(backend)
            .build_launch_spec(&adapter_req)
            .map_err(|error| {
                let _ = worktree.remove_self();
                AgentRunnerError::Invalid(format!("failed to build launch spec: {error}"))
            })?;

        let started_ms = now_ms_u64();
        let initial_snapshot = AgentRunSnapshot {
            run_id: run_id.clone(),
            backend: backend.as_str().to_string(),
            session_id: session_id.clone(),
            workspace_base_rev: base_rev.clone(),
            worktree_path: worktree.worktree_path.to_string_lossy().into_owned(),
            branch_name,
            state: AgentRunState::Running,
            events: Vec::new(),
            readback: None,
            diff_preview: None,
            usage: AdapterUsage::default(),
            error_code: None,
            error_message: None,
            started_ms,
            finished_ms: None,
        };

        let (stop_tx, stop_rx) = watch::channel(None);
        {
            let mut state = lock_state(&self.state);
            if self.is_estop_triggered() {
                drop(state);
                let _ = worktree.remove_self();
                return Err(AgentRunnerError::Estop(
                    "emergency stop is active; new agent runs are refused".to_string(),
                ));
            }
            if state.active.len() >= MAX_CONCURRENT_RUNS {
                drop(state);
                let _ = worktree.remove_self();
                return Err(AgentRunnerError::LimitExceeded(format!(
                    "maximum concurrent agent runs ({MAX_CONCURRENT_RUNS}) reached"
                )));
            }
            if state.runs.contains_key(&run_id) || state.active.contains_key(&run_id) {
                drop(state);
                let _ = worktree.remove_self();
                return Err(AgentRunnerError::Invalid(format!(
                    "run_id '{run_id}' already exists"
                )));
            }
            state.active.insert(run_id.clone(), ActiveRunHandle { stop_tx: stop_tx.clone() });
            insert_history_locked(&mut state, initial_snapshot.clone());
        }

        let launcher = self.launcher.clone();
        let state_arc = self.state.clone();
        let state_dir = self.state_dir.clone();
        let run_id_task = run_id.clone();
        let session_token_task = session_token.clone();
        let worktree_for_task = worktree.clone();
        let runtime_dir_for_cleanup = run_runtime_dir.clone();

        let on_event_state = self.state.clone();
        let on_event_run_id = run_id.clone();
        let on_event_token = session_token.clone();
        let on_event: EventSink = Arc::new(move |event: AdapterEvent| {
            let sanitized = sanitize_event(event, &on_event_token);
            let mut state = lock_state(&on_event_state);
            if let Some(snapshot) = state.runs.get_mut(&on_event_run_id) {
                apply_usage_from_event(&mut snapshot.usage, &sanitized);
                push_bounded_event(&mut snapshot.events, sanitized);
            }
        });

        let ctx = AgentLaunchContext {
            run_id: run_id.clone(),
            session_id,
            backend,
            worktree: worktree_for_task.clone(),
            state_dir,
            launch_spec,
            session_token,
            token_budget_limit,
            timeout_secs,
            ephemeral_home,
            proxy_uds_path,
            broker_uds_path,
            bridge_port,
        };

        tokio::spawn(async move {
            let launch_future = launcher.launch(ctx, stop_rx, on_event);
            tokio::pin!(launch_future);
            let timeout_sleep = tokio::time::sleep(Duration::from_secs(timeout_secs));
            tokio::pin!(timeout_sleep);

            let launch_result = tokio::select! {
                res = &mut launch_future => res,
                _ = &mut timeout_sleep => {
                    let _ = stop_tx.send(Some(StopReason::Timeout));
                    match tokio::time::timeout(Duration::from_secs(5), &mut launch_future).await {
                        Ok(res) => res,
                        Err(_) => Ok(AgentLaunchOutcome::stopped(StopReason::Timeout)),
                    }
                }
            };

            // Always capture independent read-back evidence from the git worktree.
            let readback_result = capture_readback(&worktree_for_task.worktree_path);
            let rev_ok = verify_workspace_rev(&worktree_for_task.worktree_path, &base_rev);
            let (readback, diff_preview, readback_err) = match readback_result {
                Ok((evidence, diff)) => {
                    let preview = (backend == BackendKind::Abel && !diff.is_empty()).then(|| {
                        let masked = mask_secrets(&String::from_utf8_lossy(&diff), &session_token_task);
                        let limit = masked.floor_char_boundary(6000);
                        let mut preview = masked[..limit].to_string();
                        if limit < masked.len() {
                            preview.push_str("\n[diff truncated]");
                        }
                        preview
                    });
                    (Some(evidence), preview, None)
                }
                Err(error) => (None, None, Some(error.to_string())),
            };

            let (final_state, mut error_code, mut error_message) = match launch_result {
                Ok(outcome) => match outcome.stop_reason {
                    Some(StopReason::Estop) => (
                        AgentRunState::EstopKilled,
                        Some("ESTOP_TRIGGERED".to_string()),
                        Some("run terminated by emergency stop".to_string()),
                    ),
                    Some(StopReason::Cancel) => (
                        AgentRunState::Cancelled,
                        Some("AGENT_CANCELLED".to_string()),
                        Some("run cancelled by host request".to_string()),
                    ),
                    Some(StopReason::Timeout) => (
                        AgentRunState::TimedOut,
                        Some("AGENT_TIMED_OUT".to_string()),
                        Some(format!("run exceeded timeout of {timeout_secs}s")),
                    ),
                    None => {
                        if outcome.exit_code == Some(0) && outcome.error_code.is_none() {
                            (AgentRunState::Completed, None, None)
                        } else {
                            (
                                AgentRunState::Failed,
                                outcome
                                    .error_code
                                    .or_else(|| Some("AGENT_EXIT_NONZERO".to_string())),
                                outcome
                                    .error_message
                                    .or_else(|| Some("agent run failed".to_string())),
                            )
                        }
                    }
                },
                Err(error) => (
                    AgentRunState::Failed,
                    Some(error.code().to_string()),
                    Some(error.message()),
                ),
            };

            if error_code.is_none() {
                if let Err(drift) = rev_ok {
                    error_code = Some("WORKSPACE_REV_DRIFT".to_string());
                    error_message = Some(drift.to_string());
                } else if let Some(err) = readback_err {
                    error_code = Some("READBACK_FAILED".to_string());
                    error_message = Some(err);
                }
            }

            let final_state = if final_state == AgentRunState::Completed
                && matches!(error_code.as_deref(), Some("WORKSPACE_REV_DRIFT" | "READBACK_FAILED"))
            {
                AgentRunState::Failed
            } else {
                final_state
            };

            let masked_error = error_message.map(|msg| mask_secrets(&msg, &session_token_task));

            // Clean up ephemeral home & runtime sockets. Never delete a dirty
            // worktree containing unreviewed changes.
            let _ = fs::remove_dir_all(&runtime_dir_for_cleanup);
            let is_clean_worktree = readback
                .as_ref()
                .map(|rb| rb.changed_files.is_empty() && rb.status_porcelain.trim().is_empty())
                .unwrap_or(false);
            if is_clean_worktree && final_state == AgentRunState::Completed {
                let _ = worktree_for_task.remove_self();
            }

            let finished_ms = now_ms_u64();
            let mut state = lock_state(&state_arc);
            state.active.remove(&run_id_task);
            if let Some(snapshot) = state.runs.get_mut(&run_id_task) {
                snapshot.state = final_state;
                snapshot.readback = readback;
                snapshot.diff_preview = diff_preview;
                snapshot.error_code = error_code;
                snapshot.error_message = masked_error;
                snapshot.finished_ms = Some(finished_ms);
            }
        });

        Ok(initial_snapshot)
    }

    pub fn status(&self, run_id: &str) -> Result<AgentRunSnapshot, AgentRunnerError> {
        validate_run_id(run_id)?;
        let state = lock_state(&self.state);
        state
            .runs
            .get(run_id)
            .cloned()
            .ok_or_else(|| AgentRunnerError::NotFound(format!("agent run '{run_id}' not found")))
    }

    /// Lists recorded runs newest-first, bounded by `MAX_HISTORY`.
    pub fn list(&self) -> Vec<AgentRunSnapshot> {
        let state = lock_state(&self.state);
        state
            .history
            .iter()
            .rev()
            .filter_map(|id| state.runs.get(id).cloned())
            .collect()
    }

    pub fn cancel(&self, run_id: &str) -> Result<AgentRunSnapshot, AgentRunnerError> {
        validate_run_id(run_id)?;
        let state = lock_state(&self.state);
        if let Some(handle) = state.active.get(run_id) {
            let _ = handle.stop_tx.send(Some(StopReason::Cancel));
        }
        state
            .runs
            .get(run_id)
            .cloned()
            .ok_or_else(|| AgentRunnerError::NotFound(format!("agent run '{run_id}' not found")))
    }

    /// Latches emergency stop and immediately signals every active run.
    pub fn trigger_estop(&self) -> usize {
        self.estop_triggered.store(true, Ordering::SeqCst);
        let state = lock_state(&self.state);
        let count = state.active.len();
        for handle in state.active.values() {
            let _ = handle.stop_tx.send(Some(StopReason::Estop));
        }
        count
    }

    fn resolve_workspace(&self, requested: Option<&str>) -> Result<PathBuf, AgentRunnerError> {
        let Some(raw) = requested.map(str::trim).filter(|value| !value.is_empty()) else {
            return Ok(self.default_workspace_dir.clone());
        };
        if raw.chars().any(|ch| ch.is_control() || ch == '\0') {
            return Err(AgentRunnerError::Invalid(
                "workspace_dir must not contain control characters".to_string(),
            ));
        }
        let path = Path::new(raw);
        if !path.is_absolute() {
            return Err(AgentRunnerError::Denied(
                "workspace_dir must be an absolute path inside allowed_dirs".to_string(),
            ));
        }
        let canonical = fs::canonicalize(path).map_err(|_| {
            AgentRunnerError::Denied("workspace_dir is not accessible".to_string())
        })?;
        if !canonical.is_dir() {
            return Err(AgentRunnerError::Denied(
                "workspace_dir is not a directory".to_string(),
            ));
        }
        if !self.allowed_dirs.iter().any(|root| canonical.starts_with(root)) {
            return Err(AgentRunnerError::Denied(
                "workspace_dir is outside allowed_dirs".to_string(),
            ));
        }
        Ok(canonical)
    }
}

fn lock_state(mutex: &Mutex<RunnerState>) -> MutexGuard<'_, RunnerState> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn insert_history_locked(state: &mut RunnerState, snapshot: AgentRunSnapshot) {
    let run_id = snapshot.run_id.clone();
    state.history.push_back(run_id.clone());
    state.runs.insert(run_id, snapshot);
    while state.history.len() > MAX_HISTORY {
        if let Some(evicted) = state.history.pop_front() {
            if !state.active.contains_key(&evicted) {
                state.runs.remove(&evicted);
            } else {
                // Keep active entries visible even under extreme churn.
                state.history.push_back(evicted);
                break;
            }
        }
    }
}

fn push_bounded_event(events: &mut Vec<AdapterEvent>, event: AdapterEvent) {
    if events.len() >= MAX_EVENTS {
        events.remove(0);
    }
    events.push(event);
}

fn apply_usage_from_event(usage: &mut AdapterUsage, event: &AdapterEvent) {
    match event {
        AdapterEvent::Usage {
            input_tokens,
            output_tokens,
            cache_read_tokens,
            cache_write_tokens,
            reasoning_tokens,
        } => {
            usage.input_tokens = usage.input_tokens.saturating_add((*input_tokens).max(0));
            usage.output_tokens = usage.output_tokens.saturating_add((*output_tokens).max(0));
            usage.cache_read_tokens = usage
                .cache_read_tokens
                .saturating_add((*cache_read_tokens).max(0));
            usage.cache_write_tokens = usage
                .cache_write_tokens
                .saturating_add((*cache_write_tokens).max(0));
            usage.reasoning_tokens = usage
                .reasoning_tokens
                .saturating_add((*reasoning_tokens).max(0));
        }
        AdapterEvent::Completed {
            usage: Some(final_usage),
            ..
        } => {
            usage.input_tokens = usage.input_tokens.max(final_usage.input_tokens.max(0));
            usage.output_tokens = usage.output_tokens.max(final_usage.output_tokens.max(0));
            usage.cache_read_tokens = usage
                .cache_read_tokens
                .max(final_usage.cache_read_tokens.max(0));
            usage.cache_write_tokens = usage
                .cache_write_tokens
                .max(final_usage.cache_write_tokens.max(0));
            usage.reasoning_tokens = usage
                .reasoning_tokens
                .max(final_usage.reasoning_tokens.max(0));
        }
        _ => {}
    }
}

/// Strictly accepts only runnable backends. `dsh`
/// and all unknown backends fail closed.
pub fn parse_allowed_backend(raw: &str) -> Result<BackendKind, AgentRunnerError> {
    match BackendKind::parse(raw) {
        Some(kind) if RUNNABLE_AGENT_BACKENDS.contains(&kind.as_str()) => Ok(kind),
        Some(kind) => Err(AgentRunnerError::Invalid(format!(
            "backend '{}' is not supported; runnable backends: {}",
            kind.as_str(),
            RUNNABLE_AGENT_BACKENDS.join(", ")
        ))),
        None => Err(AgentRunnerError::Invalid(format!(
            "unsupported backend; runnable backends: {}",
            RUNNABLE_AGENT_BACKENDS.join(", ")
        ))),
    }
}

pub fn validate_prompt(prompt: &str) -> Result<(), AgentRunnerError> {
    if prompt.trim().is_empty() {
        return Err(AgentRunnerError::Invalid(
            "prompt must not be empty".to_string(),
        ));
    }
    if prompt.len() > MAX_PROMPT_BYTES {
        return Err(AgentRunnerError::Invalid(format!(
            "prompt exceeds maximum size of {MAX_PROMPT_BYTES} bytes"
        )));
    }
    if prompt.contains('\0') {
        return Err(AgentRunnerError::Invalid(
            "prompt must not contain NUL bytes".to_string(),
        ));
    }
    Ok(())
}

pub fn validate_run_id(run_id: &str) -> Result<(), AgentRunnerError> {
    if run_id.len() < MIN_RUN_ID_BYTES || run_id.len() > MAX_RUN_ID_BYTES {
        return Err(AgentRunnerError::Invalid(format!(
            "run_id length must be between {MIN_RUN_ID_BYTES} and {MAX_RUN_ID_BYTES}"
        )));
    }
    if !run_id
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
    {
        return Err(AgentRunnerError::Invalid(
            "run_id must match ^[a-z0-9_-]{2,48}$".to_string(),
        ));
    }
    Ok(())
}

fn generate_run_id() -> Result<String, AgentRunnerError> {
    let bytes = random_bytes::<6>()
        .map_err(|error| AgentRunnerError::Internal(format!("random run_id failed: {error}")))?;
    let seq = RUN_COUNTER.fetch_add(1, Ordering::Relaxed);
    let candidate = format!("run-{}-{seq}", hex_encode(&bytes));
    Ok(candidate.chars().take(MAX_RUN_ID_BYTES).collect())
}

fn generate_session_token() -> Result<String, AgentRunnerError> {
    let bytes = random_bytes::<24>().map_err(|error| {
        AgentRunnerError::Internal(format!("random session token failed: {error}"))
    })?;
    Ok(format!("abel-sess-{}", hex_encode(&bytes)))
}

/// Redacts both the run's ephemeral session token and any credential-like
/// substrings via `crate::rpc::credential_mask`.
pub fn mask_secrets(text: &str, session_token: &str) -> String {
    let stripped = if !session_token.is_empty() && text.contains(session_token) {
        text.replace(session_token, "<redacted>")
    } else {
        text.to_string()
    };
    credential_mask(&stripped)
}

fn sanitize_json_value(value: Value, session_token: &str) -> Value {
    match value {
        Value::String(s) => Value::String(mask_secrets(&s, session_token)),
        Value::Array(items) => Value::Array(
            items
                .into_iter()
                .map(|item| sanitize_json_value(item, session_token))
                .collect(),
        ),
        Value::Object(map) => Value::Object(
            map.into_iter()
                .map(|(k, v)| (k, sanitize_json_value(v, session_token)))
                .collect(),
        ),
        other => other,
    }
}

pub fn sanitize_event(event: AdapterEvent, session_token: &str) -> AdapterEvent {
    match event {
        AdapterEvent::SessionStarted { session_id } => AdapterEvent::SessionStarted {
            session_id: mask_secrets(&session_id, session_token),
        },
        AdapterEvent::AssistantDelta { text } => AdapterEvent::AssistantDelta {
            text: mask_secrets(&text, session_token),
        },
        AdapterEvent::ToolCallProposed {
            tool_name,
            call_id,
            args,
        } => AdapterEvent::ToolCallProposed {
            tool_name: mask_secrets(&tool_name, session_token),
            call_id: call_id.map(|id| mask_secrets(&id, session_token)),
            args: sanitize_json_value(args, session_token),
        },
        AdapterEvent::ToolCallResult {
            call_id,
            tool_name,
            result,
            is_error,
        } => AdapterEvent::ToolCallResult {
            call_id: call_id.map(|id| mask_secrets(&id, session_token)),
            tool_name: tool_name.map(|name| mask_secrets(&name, session_token)),
            result: sanitize_json_value(result, session_token),
            is_error,
        },
        AdapterEvent::Usage { .. } => event,
        AdapterEvent::Completed {
            session_id,
            result,
            usage,
        } => AdapterEvent::Completed {
            session_id: session_id.map(|id| mask_secrets(&id, session_token)),
            result: result.map(|text| mask_secrets(&text, session_token)),
            usage,
        },
        AdapterEvent::Error { message } => AdapterEvent::Error {
            message: mask_secrets(&message, session_token),
        },
        AdapterEvent::RawIgnored => AdapterEvent::RawIgnored,
    }
}

fn filter_safe_bwrap_env(env: &[(String, String)]) -> Vec<(String, String)> {
    env.iter()
        .filter(|(key, value)| session_env_entry_allowed(key, value))
        .cloned()
        .collect()
}

/// Binds an ephemeral TCP listener on loopback and returns the allocated port
/// for the in-sandbox bridge. Ports `0` and `1` are rejected.
fn allocate_bridge_port() -> Result<u16, AgentRunnerError> {
    let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).map_err(|error| {
        AgentRunnerError::Internal(format!("failed to allocate sandbox bridge port: {error}"))
    })?;
    let port = listener
        .local_addr()
        .map_err(|error| {
            AgentRunnerError::Internal(format!("failed to inspect sandbox bridge port: {error}"))
        })?
        .port();
    drop(listener);
    if port == 0 || port == 1 {
        return Err(AgentRunnerError::Internal(format!(
            "allocated invalid sandbox bridge port: {port}"
        )));
    }
    Ok(port)
}

/// Ensures any proxy base URL baked into the adapter environment targets the
/// same concrete loopback bridge port the sandbox supervisor will listen on.
fn validate_bridge_env_port(
    env: &[(String, String)],
    bridge_port: u16,
) -> Result<(), AgentRunnerError> {
    let expected_prefix = format!("http://127.0.0.1:{bridge_port}/proxy/");
    for (key, value) in env {
        if key == "ANTHROPIC_BASE_URL" || key == "OPENAI_BASE_URL" {
            if !value.starts_with(&expected_prefix) {
                return Err(AgentRunnerError::Denied(format!(
                    "{key} must target the in-sandbox bridge at {expected_prefix}"
                )));
            }
        }
    }
    Ok(())
}

fn map_sandbox_launch_error(error: SandboxError) -> AgentRunnerError {
    match error {
        SandboxError::BwrapUnavailable(detail) => AgentRunnerError::Unavailable(detail),
        other => AgentRunnerError::Denied(other.to_string()),
    }
}

#[allow(clippy::too_many_arguments)]
async fn stop_runtime_tasks(
    broker_shutdown_tx: oneshot::Sender<()>,
    proxy_shutdown_tx: oneshot::Sender<()>,
    broker_task: tokio::task::JoinHandle<()>,
    proxy_task: tokio::task::JoinHandle<()>,
    proxy_ledger: Option<&Arc<Ledger>>,
    created_proxy_session: bool,
    session_id: &str,
) {
    let _ = broker_shutdown_tx.send(());
    let _ = proxy_shutdown_tx.send(());
    let _ = tokio::time::timeout(Duration::from_secs(2), broker_task).await;
    let _ = tokio::time::timeout(Duration::from_secs(2), proxy_task).await;
    if created_proxy_session {
        if let Some(ledger) = proxy_ledger {
            let _ = ledger.revoke_session(session_id, now_ms_i64());
        }
    }
}

fn prepare_dir_0700(path: &Path) -> Result<(), AgentRunnerError> {
    match fs::symlink_metadata(path) {
        Ok(meta) => {
            if meta.file_type().is_symlink() || !meta.is_dir() {
                return Err(AgentRunnerError::Denied(format!(
                    "runtime path is not a regular directory: {}",
                    path.display()
                )));
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir_all(path).map_err(|err| {
                AgentRunnerError::Internal(format!("failed to create runtime dir: {err}"))
            })?;
        }
        Err(error) => {
            return Err(AgentRunnerError::Internal(format!(
                "failed to inspect runtime dir: {error}"
            )))
        }
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).map_err(|err| {
            AgentRunnerError::Internal(format!("failed to chmod runtime dir: {err}"))
        })?;
    }
    Ok(())
}

fn write_artifacts(home: &Path, artifacts: &[AdapterFileArtifact]) -> Result<(), AgentRunnerError> {
    for artifact in artifacts {
        let rel = Path::new(&artifact.path_relative_to_home_or_cfg);
        if rel.as_os_str().is_empty() || rel.is_absolute() {
            return Err(AgentRunnerError::Invalid(
                "artifact path must be relative".to_string(),
            ));
        }
        for component in rel.components() {
            if !matches!(component, Component::Normal(_) | Component::CurDir) {
                return Err(AgentRunnerError::Denied(
                    "artifact path traversal rejected".to_string(),
                ));
            }
        }
        let full = home.join(rel);
        if let Some(parent) = full.parent() {
            fs::create_dir_all(parent).map_err(|err| {
                AgentRunnerError::Internal(format!("failed to create artifact dir: {err}"))
            })?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
            }
        }
        fs::write(&full, artifact.content.as_bytes()).map_err(|err| {
            AgentRunnerError::Internal(format!("failed to write artifact: {err}"))
        })?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = if artifact.read_only { 0o400 } else { 0o600 };
            let _ = fs::set_permissions(&full, fs::Permissions::from_mode(mode));
        }
    }
    Ok(())
}

fn resolve_executable_on_path(program: &str) -> Option<PathBuf> {
    let candidate = Path::new(program);
    if candidate.is_absolute() {
        return is_executable_file(candidate).then(|| candidate.to_path_buf());
    }
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        if dir.as_os_str().is_empty() {
            continue;
        }
        let full = dir.join(program);
        if is_executable_file(&full) {
            return fs::canonicalize(&full).ok().or(Some(full));
        }
    }
    None
}

fn is_executable_file(path: &Path) -> bool {
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        meta.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

#[cfg(unix)]
async fn serve_unavailable_uds<F>(socket_path: PathBuf, shutdown: F) -> Result<(), String>
where
    F: Future<Output = ()> + Send + 'static,
{
    use std::os::unix::fs::PermissionsExt;
    match fs::symlink_metadata(&socket_path) {
        Ok(meta) if !meta.file_type().is_dir() => {
            let _ = fs::remove_file(&socket_path);
        }
        Ok(_) => return Err("proxy socket path is a directory".to_string()),
        Err(_) => {}
    }
    let listener = tokio::net::UnixListener::bind(&socket_path)
        .map_err(|_| "failed to bind unavailable proxy socket".to_string())?;
    let _ = fs::set_permissions(&socket_path, fs::Permissions::from_mode(0o600));
    let mut shutdown = Box::pin(shutdown);
    loop {
        tokio::select! {
            _ = &mut shutdown => break,
            accepted = listener.accept() => {
                if let Ok((mut stream, _)) = accepted {
                    tokio::spawn(async move {
                        let body = br#"{"error":{"code":"ABEL_PROXY_UNAVAILABLE","message":"provider vault not configured"}}"#;
                        let resp = format!(
                            "HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            body.len()
                        );
                        let _ = stream.write_all(resp.as_bytes()).await;
                        let _ = stream.write_all(body).await;
                        let _ = stream.flush().await;
                    });
                }
            }
        }
    }
    Ok(())
}

#[cfg(not(unix))]
async fn serve_unavailable_uds<F>(_socket_path: PathBuf, _shutdown: F) -> Result<(), String>
where
    F: Future<Output = ()> + Send + 'static,
{
    Err("UDS proxy server requires Unix".to_string())
}

async fn wait_for_socket(path: &Path, timeout: Duration) -> Result<(), AgentRunnerError> {
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
        if let Ok(meta) = fs::symlink_metadata(path) {
            #[cfg(unix)]
            {
                use std::os::unix::fs::FileTypeExt;
                if meta.file_type().is_socket() {
                    return Ok(());
                }
            }
            #[cfg(not(unix))]
            {
                let _ = meta;
                return Ok(());
            }
        }
        if tokio::time::Instant::now() >= deadline {
            return Err(AgentRunnerError::Internal(format!(
                "timed out waiting for runtime socket {}",
                path.display()
            )));
        }
        tokio::time::sleep(Duration::from_millis(15)).await;
    }
}

fn now_ms_u64() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(u64::MAX as u128) as u64)
        .unwrap_or(0)
}

fn now_ms_i64() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(i64::MAX as u128) as i64)
        .unwrap_or(0)
}

#[cfg(unix)]
extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
}

#[cfg(unix)]
fn signal_group(pgid: u32, sig: i32) -> std::io::Result<()> {
    if pgid <= 1 || pgid > i32::MAX as u32 || pgid == std::process::id() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("refusing to signal unsafe pgid={pgid}"),
        ));
    }
    // SAFETY: pgid is validated in (1, i32::MAX] and distinct from self;
    // child is spawned with process_group(0).
    let rc = unsafe { kill(-(pgid as i32), sig) };
    if rc == 0 {
        return Ok(());
    }
    let error = std::io::Error::last_os_error();
    if error.raw_os_error() == Some(3) {
        Ok(())
    } else {
        Err(error)
    }
}

#[cfg(not(unix))]
fn signal_group(_pgid: u32, _sig: i32) -> std::io::Result<()> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn backend_validation_allows_only_claude_code_and_codex() {
        assert_eq!(parse_allowed_backend("claude_code"), Ok(BackendKind::ClaudeCode));
        assert_eq!(parse_allowed_backend("claude-code"), Ok(BackendKind::ClaudeCode));
        assert_eq!(parse_allowed_backend("codex"), Ok(BackendKind::Codex));
        assert!(parse_allowed_backend("dsh").is_err());
        assert!(parse_allowed_backend("unknown").is_err());
        assert!(parse_allowed_backend("").is_err());
    }

    #[test]
    fn run_id_and_prompt_validation_fail_closed() {
        assert!(validate_run_id("ab").is_ok());
        assert!(validate_run_id("run_01-ok").is_ok());
        assert!(validate_run_id("a").is_err());
        assert!(validate_run_id("UPPER").is_err());
        assert!(validate_run_id("../escape").is_err());
        assert!(validate_run_id(&"a".repeat(49)).is_err());

        assert!(validate_prompt("hello").is_ok());
        assert!(validate_prompt("   ").is_err());
        assert!(validate_prompt("bad\0prompt").is_err());
        assert!(validate_prompt(&"x".repeat(MAX_PROMPT_BYTES + 1)).is_err());
    }

    #[test]
    fn secret_masking_redacts_session_token_and_api_keys() {
        let token = "abel-sess-deadbeefdeadbeef";
        let sample = format!("token leaked: {token} and sk-ant-api03-1234567890abcdef");
        let masked = mask_secrets(&sample, token);
        assert!(!masked.contains(token));
        assert!(!masked.contains("1234567890abcdef"));
        assert!(masked.contains("<redacted>"));
    }

    #[test]
    fn filter_safe_bwrap_env_delivers_only_ephemeral_proxy_token() {
        let env = vec![
            ("ANTHROPIC_BASE_URL".to_string(), "http://127.0.0.1:43210/proxy/anthropic".to_string()),
            ("ANTHROPIC_API_KEY".to_string(), "abel-sess-abc123".to_string()),
            ("OPENAI_API_KEY".to_string(), "abel_sess_def456".to_string()),
            ("CODEX_HOME".to_string(), "/home/abel-sandbox".to_string()),
            ("MY_TOKEN".to_string(), "nope".to_string()),
            ("AWS_SECRET_ACCESS_KEY".to_string(), "sk-real-secret".to_string()),
        ];
        let safe = filter_safe_bwrap_env(&env);
        let keys: Vec<&str> = safe.iter().map(|(k, _)| k.as_str()).collect();
        assert_eq!(
            keys,
            vec![
                "ANTHROPIC_BASE_URL",
                "ANTHROPIC_API_KEY",
                "OPENAI_API_KEY",
                "CODEX_HOME"
            ]
        );
    }

    #[test]
    fn filter_safe_bwrap_env_strips_real_provider_keys_and_non_ephemeral_values() {
        let env = vec![
            ("ANTHROPIC_API_KEY".to_string(), "sk-ant-api03-realkey".to_string()),
            ("OPENAI_API_KEY".to_string(), "sk-proj-realkey".to_string()),
            ("MY_TOKEN".to_string(), "abel-sess-abc123".to_string()),
            ("GITHUB_TOKEN".to_string(), "ghp_123".to_string()),
            ("ANTHROPIC_BASE_URL".to_string(), "http://127.0.0.1:43210/proxy/anthropic".to_string()),
        ];
        let safe = filter_safe_bwrap_env(&env);
        let keys: Vec<&str> = safe.iter().map(|(k, _)| k.as_str()).collect();
        assert_eq!(keys, vec!["ANTHROPIC_BASE_URL"]);
    }

    #[test]
    fn bridge_validation_rejects_port_one_and_non_ephemeral_tokens() {
        assert!(loopback_bridge_listen_addr(0).is_err());
        assert!(loopback_bridge_listen_addr(1).is_err());
        assert_eq!(
            loopback_bridge_listen_addr(43210).unwrap(),
            "127.0.0.1:43210"
        );
        assert!(!is_ephemeral_session_token("sk-ant-api03-realkey"));
        assert!(!is_ephemeral_session_token("abel-sess-"));
        assert!(!is_ephemeral_session_token("abel-sess-bad token"));
        assert!(is_ephemeral_session_token("abel-sess-deadbeef"));
        assert!(is_ephemeral_session_token("abel_sess_deadbeef"));
        assert!(validate_session_env(&[(
            "ANTHROPIC_API_KEY".to_string(),
            "sk-ant-api03-realkey".to_string()
        )])
        .is_err());
        assert!(validate_session_env(&[(
            "MY_TOKEN".to_string(),
            "abel-sess-deadbeef".to_string()
        )])
        .is_err());
        assert!(validate_session_env(&[(
            "ANTHROPIC_API_KEY".to_string(),
            "abel-sess-deadbeef".to_string()
        )])
        .is_ok());
    }

    #[test]
    fn runnable_backend_allowlist_only_advertises_claude_code_and_codex() {
        assert_eq!(runnable_agent_backends(), &["abel", "claude_code", "codex"]);
        assert!(!runnable_agent_backends().contains(&"dsh"));
    }

    #[test]
    fn allocate_bridge_port_never_returns_placeholder_port() {
        let port = allocate_bridge_port().expect("allocate bridge port");
        assert!(port > 1, "bridge port must never be 0 or 1: {port}");
        assert!(valid_bridge_env_port(port));
    }

    fn valid_bridge_env_port(port: u16) -> bool {
        validate_bridge_env_port(
            &[(
                "ANTHROPIC_BASE_URL".to_string(),
                format!("http://127.0.0.1:{port}/proxy/anthropic"),
            )],
            port,
        )
        .is_ok()
    }
}
