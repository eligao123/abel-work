//! `abel-hostd up`: single-process host state machine for home desktops and
//! always-on headless servers.

use std::env;
use std::fs;
use std::io::{IsTerminal, Write};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use serde::{Deserialize, Serialize};

use crate::doctor::SoftParams;
use crate::identity::HostIdentity;
use crate::jobs::JobConfig;
use crate::qr;
use crate::rpc::HostService;
use crate::scheduler::WatcherScheduler;
use crate::storage::atomic_write;
use crate::ticket;
use crate::transport::{
    bind_endpoint, prepare_ticket_addr_bundle, spawn_accept_loop, wait_for_shutdown_signal,
    EndpointMode, ENDPOINT_ADDR_WAIT,
};

pub const UP_CONFIG_FILE: &str = "hostd_config.json";
pub const UP_CONFIG_SCHEMA: &str = "abel-hostd.config.v1";
pub const DEFAULT_UP_TTL_SECS: u64 = crate::cli::DEFAULT_PAIR_TTL_SECS;
const MAX_LABEL_CHARS: usize = 64;

#[cfg(feature = "agent-sandbox")]
fn planner_workspace_rev_provider(workspace_dir: PathBuf) -> crate::rpc::WorkspaceRevProvider {
    std::sync::Arc::new(move || {
        crate::planner::WorkspaceSnapshot::capture(&workspace_dir)
            .map(|snapshot| snapshot.workspace_rev)
            .map_err(|error| crate::sandbox::SandboxError::InvalidInput(error.to_string()))
    })
}

/// Mounts the approval ledger and, when a valid provider vault exists, the
/// proxy ledger + planner bus used by `/plan`. Missing `providers.json` keeps
/// the approval bus and fail-closed agent runner available while leaving the
/// planner fail-closed.
#[cfg(feature = "agent-sandbox")]
pub fn mount_agent_sandbox_runtime(
    service: &HostService,
    state_dir: &Path,
    workspace_dir: &Path,
    allow_dirs: &[PathBuf],
) -> Result<Option<crate::provider_vault::ProviderVault>, String> {
    use crate::agent_runner::{AgentRunner, BwrapAgentLauncher};
    use crate::provider_vault::{ProviderVault, VaultLoadOutcome};
    use crate::proxy::ledger::Ledger;
    use crate::proxy::server::ProviderConfig;
    use crate::proxy::taint::TaintScanner;
    use crate::rpc::PlannerBus;
    use crate::sandbox::approval_ledger::ApprovalLedger;
    use std::collections::HashMap;
    use std::sync::Arc;

    let approval_ledger = Arc::new(
        ApprovalLedger::open(state_dir)
            .map_err(|error| format!("failed to open approval ledger: {error}"))?,
    );
    service.attach_approval_ledger(
        approval_ledger.clone(),
        Some(planner_workspace_rev_provider(workspace_dir.to_path_buf())),
    )?;

    let canonical_workspace = fs::canonicalize(workspace_dir)
        .map_err(|error| format!("failed to resolve planner workspace: {error}"))?;
    let runner_allowed_dirs = if allow_dirs.is_empty() {
        vec![canonical_workspace.clone()]
    } else {
        allow_dirs.to_vec()
    };

    let vault = match ProviderVault::load(Some(workspace_dir), allow_dirs)
        .map_err(|error| format!("failed to load provider vault: {error}"))?
    {
        VaultLoadOutcome::Missing => {
            let runner = AgentRunner::new(
                canonical_workspace,
                runner_allowed_dirs,
                state_dir.to_path_buf(),
                Arc::new(BwrapAgentLauncher::new()),
            )
            .map_err(|error| format!("failed to initialize agent runner: {error}"))?
            .with_approval_ledger(approval_ledger);
            service.attach_agent_runner(Arc::new(runner))?;
            return Ok(None);
        }
        VaultLoadOutcome::Loaded(vault) => vault,
    };

    let proxy_ledger = Arc::new(
        Ledger::open(state_dir.join("abel_hostd.db"))
            .map_err(|error| format!("failed to open proxy ledger: {error}"))?,
    );
    let taint = Arc::new(TaintScanner::new());
    service
        .extensions()
        .set_taint_hook(crate::proxy::make_local_rag_taint_hook(
            proxy_ledger.clone(),
            taint.clone(),
        ))
        .map_err(|error| format!("failed to attach local-rag taint hook: {error}"))?;

    let mut proxy_providers = HashMap::new();
    for seat in vault.seats() {
        let ep = &seat.endpoint;
        proxy_providers
            .entry(ep.provider_id.clone())
            .or_insert_with(|| {
                ProviderConfig::new(
                    ep.base_url.clone(),
                    ep.api_key.clone(),
                    ep.protocol,
                    ep.target_scope,
                    ep.inject_include_usage,
                )
            });
    }
    for ep in [vault.scout(), vault.converger()].into_iter().flatten() {
        proxy_providers
            .entry(ep.provider_id.clone())
            .or_insert_with(|| {
                ProviderConfig::new(
                    ep.base_url.clone(),
                    ep.api_key.clone(),
                    ep.protocol,
                    ep.target_scope,
                    ep.inject_include_usage,
                )
            });
    }
    let mut launcher = BwrapAgentLauncher::new().with_proxy(
        proxy_ledger.clone(),
        taint.clone(),
        proxy_providers,
    );
    if let Some(endpoint) = vault.converger().into_iter()
        .chain(vault.seats().iter().map(|seat| &seat.endpoint))
        .find(|endpoint| {
            !endpoint.is_local_only()
                && endpoint.protocol == crate::proxy::sse::ProtocolKind::OpenAiChat
        })
    {
        launcher = launcher.with_native_provider(
            endpoint.model.clone(),
            ProviderConfig::new(
                endpoint.base_url.clone(),
                endpoint.api_key.clone(),
                endpoint.protocol,
                endpoint.target_scope,
                endpoint.inject_include_usage,
            ),
        );
    }
    let runner = AgentRunner::new(
        canonical_workspace.clone(),
        runner_allowed_dirs,
        state_dir.to_path_buf(),
        Arc::new(launcher),
    )
    .map_err(|error| format!("failed to initialize agent runner: {error}"))?
    .with_approval_ledger(approval_ledger.clone())
    .with_proxy_ledger(proxy_ledger.clone())
    .with_taint_scanner(taint.clone())
    .with_token_budget_limit(vault.token_budget_limit());
    service.attach_agent_runner(Arc::new(runner))?;

    let mut planner = PlannerBus::new(
        approval_ledger.clone(),
        proxy_ledger.clone(),
        taint.clone(),
        canonical_workspace.clone(),
        vault.seat_configs(),
        Some(planner_workspace_rev_provider(canonical_workspace)),
    )
    .with_token_budget(vault.token_budget_limit());
    if !allow_dirs.is_empty() {
        planner = planner.with_allowed_roots(allow_dirs.to_vec());
    }
    if let Some(endpoint) = vault.scout_endpoint() {
        planner = planner.with_scout_endpoint(endpoint);
    }
    if let Some(endpoint) = vault.converger_endpoint() {
        planner = planner.with_converger_endpoint(endpoint);
    }
    service.attach_planner(Arc::new(planner))?;
    Ok(Some(vault))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UpOptions {
    pub state_dir: Option<PathBuf>,
    pub workspace_dir: Option<PathBuf>,
    pub allow_dirs: Vec<PathBuf>,
    pub label: Option<String>,
    pub pair: bool,
    pub no_qr: bool,
    pub daemon: bool,
    pub advertise_addrs: Vec<SocketAddr>,
    pub ttl_secs: u64,
}

impl Default for UpOptions {
    fn default() -> Self {
        Self {
            state_dir: None,
            workspace_dir: None,
            allow_dirs: Vec::new(),
            label: None,
            pair: false,
            no_qr: false,
            daemon: false,
            advertise_addrs: Vec::new(),
            ttl_secs: DEFAULT_UP_TTL_SECS,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UpPhase {
    Booting,
    AwaitingPair,
    Running,
    ShuttingDown,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UpStateMachine {
    phase: UpPhase,
    explicit_pair: bool,
    daemon: bool,
}

impl UpStateMachine {
    pub fn new(explicit_pair: bool, daemon: bool) -> Self {
        Self {
            phase: UpPhase::Booting,
            explicit_pair,
            daemon,
        }
    }

    pub fn phase(&self) -> UpPhase {
        self.phase
    }

    pub fn boot_complete(&mut self, paired_count: usize) -> UpPhase {
        self.phase = if self.explicit_pair || (!self.daemon && paired_count == 0) {
            UpPhase::AwaitingPair
        } else {
            UpPhase::Running
        };
        self.phase
    }

    pub fn pairing_succeeded(&mut self) -> UpPhase {
        if self.phase == UpPhase::AwaitingPair {
            self.phase = UpPhase::Running;
        }
        self.phase
    }

    pub fn pairing_expired(&mut self) -> UpPhase {
        if self.phase == UpPhase::AwaitingPair {
            self.phase = UpPhase::Running;
        }
        self.phase
    }

    pub fn begin_shutdown(&mut self) -> UpPhase {
        self.phase = UpPhase::ShuttingDown;
        self.phase
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DisplayOptions {
    pub daemon: bool,
    pub no_qr: bool,
    pub stdout_is_tty: bool,
}

impl DisplayOptions {
    pub fn show_qr(self) -> bool {
        !self.daemon && !self.no_qr && self.stdout_is_tty
    }
}

pub fn sanitize_host_label(raw: &str) -> String {
    let cleaned: String = raw.chars().filter(|c| !c.is_control()).collect();
    let trimmed = cleaned.trim();
    let limited: String = trimmed.chars().take(MAX_LABEL_CHARS).collect();
    if limited.is_empty() {
        "abel-host".to_string()
    } else {
        limited
    }
}

fn non_empty_host_label(raw: &str) -> Option<String> {
    crate::pairing::sanitize_optional_host_label(raw)
}

/// Returns the persisted `--label` for an existing up state directory, or
/// `None` when no usable label has been configured yet.
pub fn configured_host_label(state_dir: &Path) -> Option<String> {
    if let Some(value) = crate::uninstall::env_trimmed("ABEL_HOST_LABEL") {
        if let Some(label) = non_empty_host_label(&value) {
            return Some(label);
        }
    }
    PersistedUpConfig::load(state_dir)
        .ok()
        .and_then(|config| config.label)
        .and_then(|raw| non_empty_host_label(&raw))
}

pub(crate) fn resolve_host_label(
    explicit: Option<&str>,
    state_dir: &Path,
    persisted_label: Option<&str>,
) -> String {
    explicit
        .and_then(non_empty_host_label)
        .or_else(|| {
            crate::uninstall::env_trimmed("ABEL_HOST_LABEL")
                .and_then(|value| non_empty_host_label(&value))
        })
        .or_else(|| persisted_label.and_then(non_empty_host_label))
        .unwrap_or_else(|| configured_host_label(state_dir).unwrap_or_else(default_host_label))
}

pub fn default_host_label() -> String {
    if let Some(value) = crate::uninstall::env_trimmed("ABEL_HOST_LABEL") {
        if let Some(label) = non_empty_host_label(&value) {
            return label;
        }
    }
    if let Ok(value) = env::var("HOSTNAME") {
        if let Some(label) = non_empty_host_label(&value) {
            return label;
        }
    }
    if let Ok(contents) = fs::read_to_string("/etc/hostname") {
        if let Some(label) = non_empty_host_label(&contents) {
            return label;
        }
    }
    if let Ok(value) = env::var("COMPUTERNAME") {
        if let Some(label) = non_empty_host_label(&value) {
            return label;
        }
    }
    "abel-host".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
struct PersistedUpConfig {
    #[serde(default = "default_config_schema")]
    schema: String,
    #[serde(default)]
    label: Option<String>,
    #[serde(default)]
    allowed_dirs: Vec<String>,
    #[serde(default)]
    advertise_addrs: Vec<String>,
    #[serde(default)]
    workspace_dir: Option<String>,
    #[serde(default)]
    soft_params: SoftParams,
}

fn default_config_schema() -> String {
    UP_CONFIG_SCHEMA.to_string()
}

impl Default for PersistedUpConfig {
    fn default() -> Self {
        Self {
            schema: default_config_schema(),
            label: None,
            allowed_dirs: Vec::new(),
            advertise_addrs: Vec::new(),
            workspace_dir: None,
            soft_params: SoftParams::default(),
        }
    }
}

impl PersistedUpConfig {
    fn load(state_dir: &Path) -> Result<Self, String> {
        let path = state_dir.join(UP_CONFIG_FILE);
        if !path.exists() {
            return Ok(Self::default());
        }
        let raw = fs::read_to_string(&path)
            .map_err(|_| "failed to read hostd_config.json".to_string())?;
        crate::doctor::SoftParams::from_config_json(&raw)
            .map_err(|reason| format!("hostd_config.json has invalid soft_params: {reason}"))?;
        let parsed: Self = serde_json::from_str(&raw)
            .map_err(|_| "hostd_config.json is not valid JSON".to_string())?;
        if parsed.schema != UP_CONFIG_SCHEMA {
            return Err("hostd_config.json has an unsupported schema".to_string());
        }
        Ok(parsed)
    }

    fn save(&self, state_dir: &Path) -> Result<(), String> {
        let mut encoded = serde_json::to_string_pretty(self)
            .map_err(|_| "failed to serialize hostd_config.json".to_string())?;
        encoded.push('\n');
        atomic_write(&state_dir.join(UP_CONFIG_FILE), encoded.as_bytes(), 0o600)
    }
}

fn resolve_allow_dirs(
    state_dir: &Path,
    explicit: &[PathBuf],
    persisted: &[PathBuf],
) -> Result<Vec<PathBuf>, String> {
    let mut raw_dirs: Vec<PathBuf> = Vec::new();
    if !explicit.is_empty() {
        raw_dirs.extend(persisted.iter().cloned());
        raw_dirs.extend(explicit.iter().cloned());
    } else if let Some(value) = crate::uninstall::env_trimmed("ABEL_WORKSPACE_DIR") {
        for path in env::split_paths(&value) {
            if !path.as_os_str().is_empty() {
                raw_dirs.push(path);
            }
        }
    } else {
        raw_dirs.extend(persisted.iter().cloned());
    }
    if raw_dirs.is_empty() {
        if let Some(raw) = env::var_os("ABEL_HOSTD_ALLOWED_ROOTS") {
            if !raw.is_empty() {
                for path in env::split_paths(&raw) {
                    if !path.as_os_str().is_empty() {
                        raw_dirs.push(path);
                    }
                }
            }
        }
    }
    if raw_dirs.is_empty() {
        if let Ok(cwd) = env::current_dir() {
            raw_dirs.push(cwd);
        } else {
            raw_dirs.push(state_dir.to_path_buf());
        }
    }
    let mut resolved: Vec<PathBuf> = Vec::new();
    for path in raw_dirs {
        if path.as_os_str().is_empty() {
            continue;
        }
        if !path.exists() {
            fs::create_dir_all(&path)
                .map_err(|_| "failed to prepare allowed directory".to_string())?;
        }
        let canonical = fs::canonicalize(&path)
            .map_err(|_| "failed to resolve allowed directory".to_string())?;
        if !canonical.is_dir() {
            return Err("allowed directory is not a directory".to_string());
        }
        if !resolved.contains(&canonical) {
            resolved.push(canonical);
        }
    }
    if resolved.is_empty() {
        return Err("at least one allowed directory is required".to_string());
    }
    Ok(resolved)
}

fn merge_advertise(
    explicit: &[SocketAddr],
    persisted: &[String],
) -> Result<Vec<SocketAddr>, String> {
    let mut merged: Vec<SocketAddr> = Vec::new();
    for addr in explicit {
        if !merged.contains(addr) {
            merged.push(*addr);
        }
    }
    for raw in persisted {
        let addr: SocketAddr = raw
            .parse()
            .map_err(|_| "hostd_config.json contains an invalid advertise address".to_string())?;
        if !merged.contains(&addr) {
            merged.push(addr);
        }
    }
    Ok(merged)
}

/// Formats the interactive pairing output: optional half-block QR code, then
/// the bare single-line link on its own line, then short Chinese hints. Daemon
/// mode returns an empty string so no plaintext ticket can reach journal logs.
pub fn format_awaiting_output(
    link: &str,
    fingerprint: &str,
    ttl_secs: u64,
    options: DisplayOptions,
) -> Result<String, String> {
    if options.daemon {
        return Ok(String::new());
    }
    if link.is_empty()
        || link.trim() != link
        || link.contains('\n')
        || link.contains('\r')
        || link.chars().any(|c| c == '\u{1b}')
    {
        return Err("pairing link must be a plain single line".to_string());
    }
    let mut out = String::new();
    let show_qr = options.show_qr();
    if show_qr {
        let rendered = qr::render_terminal_qr(link)?;
        for line in rendered.lines {
            out.push_str(&line);
            out.push('\n');
        }
    }
    out.push_str(link);
    out.push('\n');
    if show_qr {
        out.push_str("请用手机扫描二维码，或复制上面一行配对短链粘贴到 Abel Work 手机端。\n");
    } else {
        out.push_str("请复制上面一行配对短链粘贴到 Abel Work 手机端。\n");
    }
    out.push_str(&format!("请核对指纹：{fingerprint}（需与手机端显示一致）。\n"));
    out.push_str(&format!("有效期：{ttl_secs} 秒，过期后请在电脑端重新生成。\n"));
    out.push_str("后续新增设备可运行 abel-hostd --pair 或 abel-hostd up --pair。\n");
    Ok(out)
}

fn display_path(path: &Path) -> String {
    path.display()
        .to_string()
        .chars()
        .filter(|c| !c.is_control())
        .collect()
}

pub fn render_running_summary(
    label: &str,
    paired_count: usize,
    allowed_dirs: &[PathBuf],
    direct_addr_count: usize,
    relay_ready: bool,
) -> String {
    let dirs = if allowed_dirs.is_empty() {
        "无".to_string()
    } else {
        allowed_dirs
            .iter()
            .map(|dir| display_path(dir))
            .collect::<Vec<_>>()
            .join("、")
    };
    let relay = if relay_ready {
        "已发现中继地址"
    } else {
        "未发现可用中继，仅使用直连/既有地址"
    };
    format!(
        "abel-hostd 已就绪\n\
  主机名：{}\n\
  已配对设备：{} 台\n\
  允许目录：{} 个（{}）\n\
  直连地址：{} 个\n\
  中继状态：{}\n",
        sanitize_host_label(label),
        paired_count,
        allowed_dirs.len(),
        dirs,
        direct_addr_count,
        relay,
    )
}

fn env_workspace_dir() -> Option<String> {
    crate::uninstall::env_trimmed("ABEL_WORKSPACE_DIR")
}

fn prepare_workspace_dir(raw: &Path) -> Result<PathBuf, String> {
    if !raw.exists() {
        fs::create_dir_all(raw).map_err(|_| "failed to prepare workspace directory".to_string())?;
    }
    let canonical = fs::canonicalize(raw)
        .map_err(|_| "failed to resolve workspace directory".to_string())?;
    if !canonical.is_dir() {
        return Err("workspace directory is not a directory".to_string());
    }
    Ok(canonical)
}

/// Workspace priority: explicit `--workspace-dir` > `ABEL_WORKSPACE_DIR` >
/// persisted `workspace_dir` > the already resolved allow-list fallback
/// (`ABEL_HOSTD_ALLOWED_ROOTS` / cwd / existing allow dirs).
pub(crate) fn resolve_workspace_dir(
    state_dir: &Path,
    explicit: Option<&Path>,
    env_value: Option<&str>,
    persisted: Option<&str>,
    allow_dirs: &[PathBuf],
) -> Result<PathBuf, String> {
    let chosen = explicit
        .filter(|path| !path.as_os_str().is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            env_value.and_then(|value| {
                let trimmed = value.trim();
                if trimmed.is_empty() {
                    None
                } else {
                    env::split_paths(trimmed)
                        .find(|path| !path.as_os_str().is_empty())
                }
            })
        })
        .or_else(|| {
            persisted
                .map(str::trim)
                .filter(|value| !value.is_empty())
                .map(PathBuf::from)
        });
    if let Some(path) = chosen {
        return prepare_workspace_dir(&path);
    }
    if let Some(first) = allow_dirs.first() {
        return Ok(first.clone());
    }
    if let Ok(cwd) = env::current_dir() {
        return prepare_workspace_dir(&cwd);
    }
    prepare_workspace_dir(state_dir)
}

fn resolve_up_state_dir(explicit: Option<&Path>) -> Result<PathBuf, String> {
    let raw = match explicit {
        Some(path) => path.to_path_buf(),
        None => crate::uninstall::Layout::from_process_env()
            .map(|layout| layout.config_dir)
            .map_err(|_| "failed to resolve user config directory".to_string())?,
    };
    fs::create_dir_all(&raw).map_err(|_| "failed to create state directory".to_string())?;
    let state_dir = fs::canonicalize(&raw)
        .map_err(|_| "failed to resolve state directory".to_string())?;
    if !state_dir.is_dir() {
        return Err("state directory is not a directory".to_string());
    }
    Ok(state_dir)
}

pub(crate) fn persisted_soft_params_for_config_dir(config_dir: &Path) -> SoftParams {
    PersistedUpConfig::load(config_dir)
        .map(|config| config.soft_params)
        .unwrap_or_default()
}

#[allow(dead_code)]
pub(crate) fn effective_soft_params_for_config_dir(config_dir: &Path) -> SoftParams {
    persisted_soft_params_for_config_dir(config_dir).clamped()
}

pub(crate) fn try_job_config_for_config_dir(config_dir: &Path) -> Result<JobConfig, String> {
    let persisted = PersistedUpConfig::load(config_dir)?;
    let soft = persisted.soft_params.clamped();
    let mut roots: Vec<PathBuf> = persisted
        .allowed_dirs
        .iter()
        .filter(|value| !value.trim().is_empty())
        .map(PathBuf::from)
        .collect();
    if let Some(workspace) = persisted
        .workspace_dir
        .as_deref()
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(PathBuf::from)
    {
        if !roots.contains(&workspace) {
            roots.push(workspace);
        }
    }
    let allowed_roots = if roots.is_empty() {
        None
    } else {
        Some(roots)
    };
    Ok(JobConfig {
        allowed_roots,
        default_max_runtime_sec: soft.default_max_runtime_sec,
        max_active_jobs: soft.max_active_jobs,
        max_log_bytes: soft.max_log_bytes,
        default_tail_bytes: soft.default_tail_bytes,
        job_gc_max_age_ms: soft.job_gc_max_age_ms,
        job_gc_max_total_bytes: soft.job_gc_max_total_bytes,
        ..JobConfig::default()
    })
}

enum AwaitOutcome {
    Paired,
    Expired,
    Signal,
}

pub async fn run_up(options: UpOptions) -> Result<(), String> {
    let state_dir = resolve_up_state_dir(options.state_dir.as_deref())?;

    let persisted = PersistedUpConfig::load(&state_dir)?;
    let raw_soft_params = persisted.soft_params;
    let effective_soft_params = raw_soft_params.clamped();
    let label = resolve_host_label(
        options.label.as_deref(),
        &state_dir,
        persisted.label.as_deref(),
    );
    let persisted_allow_dirs: Vec<PathBuf> = persisted
        .allowed_dirs
        .iter()
        .map(PathBuf::from)
        .collect();
    let mut allow_dirs = resolve_allow_dirs(&state_dir, &options.allow_dirs, &persisted_allow_dirs)?;
    let workspace_env = env_workspace_dir();
    let workspace_dir = resolve_workspace_dir(
        &state_dir,
        options.workspace_dir.as_deref(),
        workspace_env.as_deref(),
        persisted.workspace_dir.as_deref(),
        &allow_dirs,
    )?;
    if !allow_dirs.contains(&workspace_dir) {
        allow_dirs.push(workspace_dir.clone());
    }
    let advertise_addrs = merge_advertise(&options.advertise_addrs, &persisted.advertise_addrs)?;
    let next_config = PersistedUpConfig {
        schema: UP_CONFIG_SCHEMA.to_string(),
        label: Some(label.clone()),
        allowed_dirs: allow_dirs
            .iter()
            .map(|path| path.to_string_lossy().into_owned())
            .collect(),
        advertise_addrs: advertise_addrs.iter().map(|addr| addr.to_string()).collect(),
        workspace_dir: Some(workspace_dir.to_string_lossy().into_owned()),
        soft_params: raw_soft_params,
    };
    next_config.save(&state_dir)?;

    let mut machine = UpStateMachine::new(options.pair, options.daemon);
    let identity = HostIdentity::load_or_create(&state_dir)?;
    let endpoint = bind_endpoint(&identity, EndpointMode::Production).await?;
    let (ticket_endpoint_addr, addr_text, relay_hint) =
        prepare_ticket_addr_bundle(&endpoint, &advertise_addrs, ENDPOINT_ADDR_WAIT).await;
    let direct_addr_count = ticket_endpoint_addr.ip_addrs().count();
    let relay_ready = ticket_endpoint_addr.relay_urls().next().is_some() || relay_hint.is_some();

    let job_config = JobConfig {
        allowed_roots: Some(allow_dirs.clone()),
        default_max_runtime_sec: effective_soft_params.default_max_runtime_sec,
        max_active_jobs: effective_soft_params.max_active_jobs,
        max_log_bytes: effective_soft_params.max_log_bytes,
        default_tail_bytes: effective_soft_params.default_tail_bytes,
        job_gc_max_age_ms: effective_soft_params.job_gc_max_age_ms,
        job_gc_max_total_bytes: effective_soft_params.job_gc_max_total_bytes,
        ..JobConfig::default()
    };
    let service = HostService::new_with_job_config_and_label(
        state_dir.clone(),
        identity.node_id_string(),
        job_config,
        Some(label.clone()),
    );
    #[cfg(feature = "agent-sandbox")]
    {
        mount_agent_sandbox_runtime(&service, &state_dir, &workspace_dir, &allow_dirs)?;
    }
    let watcher_scheduler = Arc::new(
        WatcherScheduler::open(state_dir.clone(), allow_dirs.clone())
            .map_err(|error| format!("failed to open watcher scheduler: {}", error.message()))?,
    );
    service
        .attach_watcher_scheduler(watcher_scheduler.clone())
        .map_err(|error| format!("failed to mount watcher scheduler: {error}"))?;
    let watcher_loop = WatcherTickLoop::spawn(watcher_scheduler);
    let (shutdown_tx, join) = spawn_accept_loop(endpoint.clone(), service.clone());

    let paired_count = crate::peers::active_authorized_count(&state_dir);
    let phase = machine.boot_complete(paired_count);
    let mut shutting_down = false;
    if phase == UpPhase::AwaitingPair {
        let ticket = match service.pairing().open_ticket_with_host_label(
            &state_dir,
            &identity.node_id_string(),
            options.ttl_secs,
            addr_text,
            relay_hint,
            Some(label.clone()),
        ) {
            Ok(ticket) => ticket,
            Err(message) => {
                service.pairing().cancel_active(&state_dir);
                service.estop_all();
                let _ = shutdown_tx.send(());
                let _ = join.await;
                watcher_loop.shutdown().await;
                return Err(message);
            }
        };
        let compact_json = serde_json::to_string(&ticket)
            .map_err(|_| "failed to render pairing ticket".to_string())?;
        let link = ticket::encode_ticket_link(&compact_json);
        let display = DisplayOptions {
            daemon: options.daemon,
            no_qr: options.no_qr,
            stdout_is_tty: std::io::stdout().is_terminal(),
        };
        let rendered = match format_awaiting_output(
            &link,
            &ticket.fingerprint,
            ticket.ttl_secs,
            display,
        ) {
            Ok(rendered) => rendered,
            Err(message) => {
                service.pairing().cancel_active(&state_dir);
                service.estop_all();
                let _ = shutdown_tx.send(());
                let _ = join.await;
                watcher_loop.shutdown().await;
                return Err(message);
            }
        };
        if !rendered.is_empty() {
            print!("{rendered}");
            let _ = std::io::stdout().flush();
        }
        let success_wait = service.pairing().wait_for_success();
        tokio::pin!(success_wait);
        let ttl_sleep = tokio::time::sleep(Duration::from_secs(options.ttl_secs));
        tokio::pin!(ttl_sleep);
        let outcome = tokio::select! {
            _ = &mut success_wait => AwaitOutcome::Paired,
            _ = &mut ttl_sleep => AwaitOutcome::Expired,
            _ = wait_for_shutdown_signal() => AwaitOutcome::Signal,
        };
        match outcome {
            AwaitOutcome::Paired => {
                tokio::time::sleep(Duration::from_millis(200)).await;
                service.pairing().cancel_active(&state_dir);
                machine.pairing_succeeded();
            }
            AwaitOutcome::Expired => {
                service.pairing().cancel_active(&state_dir);
                machine.pairing_expired();
            }
            AwaitOutcome::Signal => {
                service.pairing().cancel_active(&state_dir);
                machine.begin_shutdown();
                shutting_down = true;
            }
        }
    }

    if !shutting_down && machine.phase() == UpPhase::Running {
        let active_pairs = crate::peers::active_authorized_count(&state_dir);
        println!(
            "{}",
            render_running_summary(
                &label,
                active_pairs,
                &allow_dirs,
                direct_addr_count,
                relay_ready,
            )
        );
        let _ = std::io::stdout().flush();
        wait_for_shutdown_signal().await;
        machine.begin_shutdown();
    }

    service.estop_all();
    let _ = shutdown_tx.send(());
    let _ = join.await;
    watcher_loop.shutdown().await;
    Ok(())
}

const WATCHER_TICK_INTERVAL: Duration = Duration::from_secs(15);

/// Lightweight background tick loop for persisted watchers. Fires immediately
/// on startup and then every [`WATCHER_TICK_INTERVAL`] seconds. Exits cleanly
/// when shutdown is signalled or when the scheduler enters estop.
struct WatcherTickLoop {
    shutdown_tx: tokio::sync::watch::Sender<bool>,
    join: tokio::task::JoinHandle<()>,
}

impl WatcherTickLoop {
    fn spawn(scheduler: Arc<WatcherScheduler>) -> Self {
        let (shutdown_tx, mut shutdown_rx) = tokio::sync::watch::channel(false);
        let mut estop_rx = scheduler.subscribe_estop();
        let join = tokio::spawn(async move {
            if scheduler.is_estop_triggered() {
                return;
            }
            let mut interval = tokio::time::interval(WATCHER_TICK_INTERVAL);
            interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                if scheduler.is_estop_triggered() {
                    break;
                }
                tokio::select! {
                    _ = shutdown_rx.changed() => break,
                    changed = estop_rx.changed() => {
                        if changed.is_err() || *estop_rx.borrow() {
                            break;
                        }
                    }
                    _ = interval.tick() => {
                        scheduler.tick_due(crate::jobs::now_unix_ms()).await;
                    }
                }
            }
        });
        Self { shutdown_tx, join }
    }

    async fn shutdown(mut self) {
        let _ = self.shutdown_tx.send(true);
        let _ = (&mut self.join).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::service::SystemdScope;
    use std::net::SocketAddr;

    fn link() -> String {
        ticket::encode_ticket_link(
            r#"{"schema":"abel-hostd.pairing.v1","host_node_id":"abc","pair_token":"deadbeef"}"#,
        )
    }

    #[test]
    fn state_machine_transitions_cover_unpaired_paired_pair_daemon_and_shutdown() {
        let mut unpaired = UpStateMachine::new(false, false);
        assert_eq!(unpaired.phase(), UpPhase::Booting);
        assert_eq!(unpaired.boot_complete(0), UpPhase::AwaitingPair);
        assert_eq!(unpaired.pairing_succeeded(), UpPhase::Running);
        assert_eq!(unpaired.begin_shutdown(), UpPhase::ShuttingDown);

        let mut paired = UpStateMachine::new(false, false);
        assert_eq!(paired.boot_complete(2), UpPhase::Running);

        let mut explicit = UpStateMachine::new(true, false);
        assert_eq!(explicit.boot_complete(2), UpPhase::AwaitingPair);
        assert_eq!(explicit.pairing_expired(), UpPhase::Running);

        let mut daemon = UpStateMachine::new(false, true);
        assert_eq!(daemon.boot_complete(0), UpPhase::Running);

        let mut daemon_pair = UpStateMachine::new(true, true);
        assert_eq!(daemon_pair.boot_complete(1), UpPhase::AwaitingPair);
        assert_eq!(daemon_pair.pairing_succeeded(), UpPhase::Running);
    }

    #[test]
    fn awaiting_output_hides_qr_in_daemon_and_non_tty_or_no_qr_modes() {
        let link = link();
        let daemon = format_awaiting_output(
            &link,
            "1a2b3c4d",
            120,
            DisplayOptions {
                daemon: true,
                no_qr: false,
                stdout_is_tty: true,
            },
        )
        .unwrap();
        assert!(daemon.is_empty());
        assert!(!daemon.contains("abel://p1/"));

        let non_tty = format_awaiting_output(
            &link,
            "1a2b3c4d",
            120,
            DisplayOptions {
                daemon: false,
                no_qr: false,
                stdout_is_tty: false,
            },
        )
        .unwrap();
        assert!(!non_tty.contains('▀'));
        assert!(!non_tty.contains('▄'));
        assert!(!non_tty.contains('█'));
        assert!(non_tty.lines().any(|line| line == link));

        let no_qr = format_awaiting_output(
            &link,
            "1a2b3c4d",
            120,
            DisplayOptions {
                daemon: false,
                no_qr: true,
                stdout_is_tty: true,
            },
        )
        .unwrap();
        assert!(!no_qr.contains('▀'));
        assert!(no_qr.lines().any(|line| line == link));
        assert!(!no_qr.contains('\u{1b}'));
    }

    #[test]
    fn awaiting_output_renders_qr_then_bare_link_and_chinese_hints() {
        let link = link();
        let output = format_awaiting_output(
            &link,
            "1a2b3c4d",
            120,
            DisplayOptions {
                daemon: false,
                no_qr: false,
                stdout_is_tty: true,
            },
        )
        .unwrap();
        let lines: Vec<&str> = output.lines().collect();
        let link_index = lines.iter().position(|line| *line == link).unwrap();
        assert!(link_index > 10);
        assert!(lines[..link_index]
            .iter()
            .any(|line| line.contains('▀') || line.contains('▄') || line.contains('█')));
        assert!(lines[link_index].starts_with("abel://p1/"));
        assert_eq!(lines[link_index], lines[link_index].trim());
        assert!(!lines[link_index].contains('\u{1b}'));
        assert!(output.contains("指纹：1a2b3c4d"));
        assert!(output.contains("有效期：120 秒"));
        assert!(output.contains("--pair"));
        assert!(!output.contains('\u{1b}'));
    }

    #[test]
    fn labels_and_running_summary_are_sanitized_and_secret_free() {
        assert_eq!(sanitize_host_label("客厅\n主机\t"), "客厅主机");
        assert_eq!(sanitize_host_label("   "), "abel-host");
        let summary = render_running_summary(
            "客厅主机",
            2,
            &[PathBuf::from("/home/me/work")],
            3,
            true,
        );
        assert!(summary.contains("主机名：客厅主机"));
        assert!(summary.contains("已配对设备：2 台"));
        assert!(summary.contains("/home/me/work"));
        assert!(summary.contains("直连地址：3 个"));
        assert!(summary.contains("中继状态：已发现中继地址"));
        for forbidden in ["pair_token", "abel://p1/", "PRIVATE KEY"] {
            assert!(!summary.contains(forbidden));
        }
        let fallback_relay = render_running_summary("host", 0, &[], 0, false);
        assert!(fallback_relay.contains("仅使用直连/既有地址"));
    }

    #[test]
    fn allow_dir_resolution_merges_dedupes_and_falls_back() {
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-test-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        let state = base.join("state");
        fs::create_dir_all(&state).unwrap();
        let one = base.join("one");
        let two = base.join("two");
        let resolved = resolve_allow_dirs(&state, &[one.clone(), one.clone()], &[two.clone()]).unwrap();
        assert_eq!(resolved.len(), 2);
        assert!(resolved.contains(&fs::canonicalize(&one).unwrap()));
        assert!(resolved.contains(&fs::canonicalize(&two).unwrap()));
        let fallback = resolve_allow_dirs(&state, &[], &[]).unwrap();
        assert!(!fallback.is_empty());
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn service_spec_keeps_absolute_binary_and_journal_defaults() {
        let spec = crate::service::SystemdUnitSpec {
            scope: SystemdScope::User,
            binary: "/opt/Abel Work/abel-hostd".to_string(),
            state_dir: Some("/var/lib/abel-hostd".to_string()),
            workspace_dir: None,
            allow_dirs: vec!["/home/me/work".to_string()],
            label: Some("客厅主机".to_string()),
            wants_mars_ops: false,
        };
        let unit = crate::service::render_systemd_unit(&spec).unwrap();
        assert!(unit.contains("up --daemon"));
        assert!(unit.contains("Restart=on-failure"));
        assert!(unit.contains("KillMode=mixed"));
        assert!(!unit.contains("pair_token"));
        let _ = "127.0.0.1:4000".parse::<SocketAddr>().unwrap();
    }

    #[test]
    fn configured_host_label_uses_persisted_label_and_ignores_blank() {
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-label-test-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        fs::create_dir_all(&base).unwrap();
        let config = PersistedUpConfig {
            label: Some("  批次4A直连主机\n ".to_string()),
            ..PersistedUpConfig::default()
        };
        config.save(&base).unwrap();
        assert_eq!(
            configured_host_label(&base).as_deref(),
            Some("批次4A直连主机")
        );
        let blank = PersistedUpConfig {
            label: Some(" \t\n ".to_string()),
            ..PersistedUpConfig::default()
        };
        blank.save(&base).unwrap();
        assert_eq!(configured_host_label(&base), None);
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn workspace_dir_priority_matrix_prefers_explicit_then_env_then_persisted_then_allow() {
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-workspace-priority-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        let state = base.join("state");
        fs::create_dir_all(&state).unwrap();
        let explicit = base.join("explicit");
        let env_dir = base.join("env");
        let persisted = base.join("persisted");
        let allowed = base.join("allowed");
        let from_explicit = resolve_workspace_dir(
            &state,
            Some(&explicit),
            Some(env_dir.to_string_lossy().as_ref()),
            Some(persisted.to_string_lossy().as_ref()),
            &[allowed.clone()],
        )
        .unwrap();
        assert_eq!(from_explicit, fs::canonicalize(&explicit).unwrap());
        let from_env = resolve_workspace_dir(
            &state,
            None,
            Some(&format!("  {}  ", env_dir.display())),
            Some(persisted.to_string_lossy().as_ref()),
            &[allowed.clone()],
        )
        .unwrap();
        assert_eq!(from_env, fs::canonicalize(&env_dir).unwrap());
        let from_persisted = resolve_workspace_dir(
            &state,
            None,
            Some("   "),
            Some(persisted.to_string_lossy().as_ref()),
            &[allowed.clone()],
        )
        .unwrap();
        assert_eq!(from_persisted, fs::canonicalize(&persisted).unwrap());
        let from_allow =
            resolve_workspace_dir(&state, None, None, None, &[allowed.clone()]).unwrap();
        assert_eq!(from_allow, allowed);
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn persisted_config_remains_legacy_compatible_and_soft_params_clamp() {
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-config-soft-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        fs::create_dir_all(&base).unwrap();
        let legacy = r#"{"schema":"abel-hostd.config.v1","label":"旧主机","allowed_dirs":["/tmp/legacy-work"],"advertise_addrs":["127.0.0.1:4000"]}"#;
        fs::write(base.join(UP_CONFIG_FILE), legacy).unwrap();
        let loaded = PersistedUpConfig::load(&base).unwrap();
        assert_eq!(loaded.label.as_deref(), Some("旧主机"));
        assert_eq!(loaded.allowed_dirs, vec!["/tmp/legacy-work".to_string()]);
        assert_eq!(loaded.advertise_addrs, vec!["127.0.0.1:4000".to_string()]);
        assert_eq!(loaded.workspace_dir, None);
        assert_eq!(loaded.soft_params, SoftParams::default());
        let legacy_job = try_job_config_for_config_dir(&base).unwrap();
        assert_eq!(
            legacy_job.allowed_roots,
            Some(vec![PathBuf::from("/tmp/legacy-work")])
        );
        assert_eq!(
            legacy_job.default_max_runtime_sec,
            crate::jobs::DEFAULT_MAX_RUNTIME_SEC
        );

        let tuned = r#"{"schema":"abel-hostd.config.v1","label":"调优主机","allowed_dirs":["/tmp/work"],"advertise_addrs":[],"workspace_dir":"/tmp/workspace","soft_params":{"default_max_runtime_sec":1,"max_active_jobs":99,"max_log_bytes":1,"default_tail_bytes":9999999,"job_gc_max_age_ms":1,"job_gc_max_total_bytes":999999999999}}"#;
        fs::write(base.join(UP_CONFIG_FILE), tuned).unwrap();
        let effective = effective_soft_params_for_config_dir(&base);
        assert_eq!(
            effective,
            SoftParams {
                default_max_runtime_sec: 10,
                max_active_jobs: 8,
                max_log_bytes: 1024 * 1024,
                default_tail_bytes: 32_768,
                job_gc_max_age_ms: 24 * 60 * 60 * 1_000,
                job_gc_max_total_bytes: 1024 * 1024 * 1024,
            }
        );
        let job = try_job_config_for_config_dir(&base).unwrap();
        assert_eq!(job.allowed_roots, Some(vec![
            PathBuf::from("/tmp/work"),
            PathBuf::from("/tmp/workspace"),
        ]));
        assert_eq!(job.default_max_runtime_sec, 10);
        assert_eq!(job.max_active_jobs, 8);
        assert_eq!(job.max_log_bytes, 1024 * 1024);
        assert_eq!(job.default_tail_bytes, 32_768);
        assert_eq!(job.job_gc_max_age_ms, 24 * 60 * 60 * 1_000);
        assert_eq!(job.job_gc_max_total_bytes, 1024 * 1024 * 1024);
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn up_state_dir_honors_abel_data_dir_override() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-state-override-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        fs::create_dir_all(&base).unwrap();
        let previous = env::var_os("ABEL_DATA_DIR");
        env::set_var("ABEL_DATA_DIR", &base);
        let resolved = resolve_up_state_dir(None).unwrap();
        assert_eq!(resolved, fs::canonicalize(&base).unwrap());
        let explicit = base.join("explicit-state");
        fs::create_dir_all(&explicit).unwrap();
        assert_eq!(
            resolve_up_state_dir(Some(&explicit)).unwrap(),
            fs::canonicalize(&explicit).unwrap()
        );
        PersistedUpConfig::default().save(&resolved).unwrap();
        assert!(resolved.join(UP_CONFIG_FILE).is_file());
        let identity = HostIdentity::load_or_create(&resolved).unwrap();
        assert!(resolved.join("identity.key").is_file());
        assert!(!identity.node_id_string().is_empty());
        match previous {
            Some(value) => env::set_var("ABEL_DATA_DIR", value),
            None => env::remove_var("ABEL_DATA_DIR"),
        }
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn persisted_config_rejects_unknown_or_wrong_typed_soft_params() {
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-config-invalid-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        fs::create_dir_all(&base).unwrap();
        let cases = [
            r#"{"schema":"abel-hostd.config.v1","label":"x","allowed_dirs":[],"advertise_addrs":[],"soft_params":{"unknown_key":1}}"#,
            r#"{"schema":"abel-hostd.config.v1","label":"x","allowed_dirs":[],"advertise_addrs":[],"soft_params":{"max_active_jobs":"4"}}"#,
            r#"{"schema":"abel-hostd.config.v1","label":"x","allowed_dirs":[],"advertise_addrs":[],"soft_params":{"max_active_jobs":-1}}"#,
            r#"{"schema":"abel-hostd.config.v1","label":"x","allowed_dirs":[],"advertise_addrs":[],"soft_params":{"default_tail_bytes":4.5}}"#,
            r#"{"schema":"abel-hostd.config.v1","label":"x","allowed_dirs":[],"advertise_addrs":[],"soft_params":[]}"#,
        ];
        for case in cases {
            fs::write(base.join(UP_CONFIG_FILE), case).unwrap();
            assert!(PersistedUpConfig::load(&base).is_err(), "case: {case}");
            assert!(try_job_config_for_config_dir(&base).is_err(), "case: {case}");
        }
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn workspace_dir_env_is_allow_dir_fallback_and_cli_explicit_wins() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-env-workspace-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        let state = base.join("state");
        let persisted = base.join("persisted");
        let env_one = base.join("env-one");
        let env_two = base.join("env-two");
        let explicit = base.join("explicit");
        for dir in [&state, &persisted, &env_one, &env_two, &explicit] {
            fs::create_dir_all(dir).unwrap();
        }
        let previous = env::var_os("ABEL_WORKSPACE_DIR");
        env::set_var(
            "ABEL_WORKSPACE_DIR",
            env::join_paths([&env_one, &env_two]).unwrap(),
        );
        let from_env = resolve_allow_dirs(&state, &[], &[persisted.clone()]).unwrap();
        assert_eq!(
            from_env,
            vec![
                fs::canonicalize(&env_one).unwrap(),
                fs::canonicalize(&env_two).unwrap()
            ]
        );
        let from_explicit = resolve_allow_dirs(&state, &[explicit.clone()], &[]).unwrap();
        assert_eq!(from_explicit, vec![fs::canonicalize(&explicit).unwrap()]);
        match previous {
            Some(value) => env::set_var("ABEL_WORKSPACE_DIR", value),
            None => env::remove_var("ABEL_WORKSPACE_DIR"),
        }
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn host_label_env_overrides_persisted_and_default() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let base = std::env::temp_dir().join(format!(
            "abel-hostd-up-env-label-{}-{}",
            std::process::id(),
            crate::storage::now_unix_secs()
        ));
        fs::create_dir_all(&base).unwrap();
        let config = r#"{"schema":"abel-hostd.config.v1","label":"持久化主机","allowed_dirs":[],"advertise_addrs":[]}"#;
        fs::write(base.join(UP_CONFIG_FILE), config).unwrap();
        let previous = env::var_os("ABEL_HOST_LABEL");
        env::remove_var("ABEL_HOST_LABEL");
        assert_eq!(
            configured_host_label(&base).as_deref(),
            Some("持久化主机")
        );
        env::set_var("ABEL_HOST_LABEL", " 环境主机 ");
        assert_eq!(configured_host_label(&base).as_deref(), Some("环境主机"));
        assert_eq!(default_host_label(), "环境主机");
        assert_eq!(
            resolve_host_label(Some(" 显式主机 "), &base, Some("持久化主机")),
            "显式主机"
        );
        match previous {
            Some(value) => env::set_var("ABEL_HOST_LABEL", value),
            None => env::remove_var("ABEL_HOST_LABEL"),
        }
        let _ = fs::remove_dir_all(&base);
    }

}
