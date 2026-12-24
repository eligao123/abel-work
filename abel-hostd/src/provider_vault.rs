//! Host-side provider vault loader for `/plan` seats.
//!
//! The vault file lives outside any repository/workspace (default
//! `$XDG_CONFIG_HOME/abel-hostd/providers.json` or
//! `$HOME/.config/abel-hostd/providers.json`, overridable through
//! `ABEL_PROVIDERS_CONFIG`). Loading is strictly fail-closed:
//!
//! * symlinks and non-regular files are rejected;
//! * any ancestor containing `.git`, or a path inside `workspace_dir` /
//!   `allow_dirs`, is rejected;
//! * Unix mode must not grant group/other permissions (`mode & 0o077 == 0`);
//! * files above 256 KiB are rejected;
//! * every `local_only` endpoint (seats, scout, converger) must target a
//!   loopback host (`127.0.0.1`, `::1`, `[::1]`, `localhost`);
//! * API keys are resolved from `api_key_env` first, then `api_key`, and are
//!   never rendered by `Debug`/`Display`.

use std::fmt;
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};

use serde::Deserialize;

use crate::planner::{LlmEndpoint, SeatConfig};
use crate::proxy::server::TargetScope;
use crate::proxy::sse::ProtocolKind;

pub const PROVIDERS_FILE_NAME: &str = "providers.json";
pub const PROVIDERS_CONFIG_ENV: &str = "ABEL_PROVIDERS_CONFIG";
pub const PROVIDERS_VERSION: u32 = 1;
pub const MAX_PROVIDERS_FILE_BYTES: u64 = 256 * 1024;
pub const DEFAULT_PROVIDER_TIMEOUT_MS: u64 = 60_000;
pub const DEFAULT_TOKEN_BUDGET_LIMIT: i64 = 200_000;
const MAX_TIMEOUT_MS: u64 = 3_600_000;
const MAX_FIELD_CHARS: usize = 512;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VaultPathSource {
    Env,
    Default,
    None,
}

impl VaultPathSource {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Env => "env",
            Self::Default => "default",
            Self::None => "none",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VaultError {
    PathUnavailable,
    SymlinkNotAllowed,
    NotRegularFile,
    TooLarge,
    InsecurePermissions,
    InsideRepositoryOrWorkspace,
    Io(String),
    InvalidConfig(String),
}

impl VaultError {
    fn config(detail: impl Into<String>) -> Self {
        Self::InvalidConfig(detail.into())
    }
}

impl fmt::Display for VaultError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::PathUnavailable => {
                write!(formatter, "provider vault path could not be resolved")
            }
            Self::SymlinkNotAllowed => {
                write!(formatter, "providers.json must not be a symbolic link")
            }
            Self::NotRegularFile => {
                write!(formatter, "providers.json must be a regular file")
            }
            Self::TooLarge => write!(
                formatter,
                "providers.json exceeds the {} byte limit",
                MAX_PROVIDERS_FILE_BYTES
            ),
            Self::InsecurePermissions => write!(
                formatter,
                "providers.json permissions are too permissive (group/other access is forbidden; use 0600 or 0400)"
            ),
            Self::InsideRepositoryOrWorkspace => write!(
                formatter,
                "providers.json must be stored outside repositories and workspace directories"
            ),
            Self::Io(detail) => write!(formatter, "provider vault io error: {detail}"),
            Self::InvalidConfig(detail) => write!(formatter, "invalid providers.json: {detail}"),
        }
    }
}

impl std::error::Error for VaultError {}

/// One endpoint definition. `Debug` redacts the API key.
#[derive(Clone)]
pub struct VaultEndpoint {
    pub provider_id: String,
    pub base_url: String,
    pub api_key: String,
    pub model: String,
    pub protocol: ProtocolKind,
    pub target_scope: TargetScope,
    pub timeout_ms: u64,
    pub inject_include_usage: bool,
}

impl fmt::Debug for VaultEndpoint {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("VaultEndpoint")
            .field("provider_id", &self.provider_id)
            .field("base_url", &self.base_url)
            .field("api_key", &"<redacted>")
            .field("model", &self.model)
            .field("protocol", &self.protocol)
            .field("target_scope", &self.target_scope)
            .field("timeout_ms", &self.timeout_ms)
            .field("inject_include_usage", &self.inject_include_usage)
            .finish()
    }
}

impl VaultEndpoint {
    pub fn to_llm_endpoint(&self) -> LlmEndpoint {
        LlmEndpoint::new(
            self.provider_id.clone(),
            self.model.clone(),
            self.base_url.clone(),
            self.api_key.clone(),
            self.protocol,
            self.target_scope,
            self.timeout_ms,
        )
    }

    pub fn is_local_only(&self) -> bool {
        self.target_scope == TargetScope::LocalOnly
    }
}

#[derive(Clone)]
pub struct VaultSeat {
    pub role: String,
    pub endpoint: VaultEndpoint,
}

impl fmt::Debug for VaultSeat {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("VaultSeat")
            .field("role", &self.role)
            .field("endpoint", &self.endpoint)
            .finish()
    }
}

#[derive(Clone)]
pub struct ProviderVault {
    path: PathBuf,
    version: u32,
    seats: Vec<VaultSeat>,
    scout: Option<VaultEndpoint>,
    converger: Option<VaultEndpoint>,
    token_budget_limit: i64,
}

impl fmt::Debug for ProviderVault {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("ProviderVault")
            .field("path", &self.path)
            .field("version", &self.version)
            .field("seats", &self.seats)
            .field("scout", &self.scout)
            .field("converger", &self.converger)
            .field("token_budget_limit", &self.token_budget_limit)
            .finish()
    }
}

impl ProviderVault {
    pub fn load(
        workspace_dir: Option<&Path>,
        allow_dirs: &[PathBuf],
    ) -> Result<VaultLoadOutcome, VaultError> {
        let Some((path, _source)) = resolve_vault_path() else {
            return Ok(VaultLoadOutcome::Missing);
        };
        Self::load_from_path(&path, workspace_dir, allow_dirs)
    }

    pub fn load_from_path(
        path: &Path,
        workspace_dir: Option<&Path>,
        allow_dirs: &[PathBuf],
    ) -> Result<VaultLoadOutcome, VaultError> {
        match fs::symlink_metadata(path) {
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                Ok(VaultLoadOutcome::Missing)
            }
            Err(_) => Err(VaultError::Io(
                "failed to inspect providers.json metadata".to_string(),
            )),
            Ok(metadata) => {
                let vault = load_existing_vault(path, &metadata, workspace_dir, allow_dirs)?;
                Ok(VaultLoadOutcome::Loaded(vault))
            }
        }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn version(&self) -> u32 {
        self.version
    }

    pub fn seats(&self) -> &[VaultSeat] {
        &self.seats
    }

    pub fn scout(&self) -> Option<&VaultEndpoint> {
        self.scout.as_ref()
    }

    pub fn converger(&self) -> Option<&VaultEndpoint> {
        self.converger.as_ref()
    }

    pub fn token_budget_limit(&self) -> i64 {
        self.token_budget_limit
    }

    pub fn local_only_seat_count(&self) -> usize {
        self.seats
            .iter()
            .filter(|seat| seat.endpoint.is_local_only())
            .count()
    }

    pub fn seat_configs(&self) -> Vec<SeatConfig> {
        self.seats
            .iter()
            .map(|seat| SeatConfig::new(seat.role.clone(), seat.endpoint.to_llm_endpoint()))
            .collect()
    }

    pub fn scout_endpoint(&self) -> Option<LlmEndpoint> {
        self.scout.as_ref().map(VaultEndpoint::to_llm_endpoint)
    }

    pub fn converger_endpoint(&self) -> Option<LlmEndpoint> {
        self.converger
            .as_ref()
            .map(VaultEndpoint::to_llm_endpoint)
    }
}

#[derive(Debug)]
pub enum VaultLoadOutcome {
    Missing,
    Loaded(ProviderVault),
}

impl VaultLoadOutcome {
    pub fn is_missing(&self) -> bool {
        matches!(self, Self::Missing)
    }

    pub fn into_vault(self) -> Option<ProviderVault> {
        match self {
            Self::Loaded(vault) => Some(vault),
            Self::Missing => None,
        }
    }
}

/// Secret-free readiness summary suitable for `doctor` output.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VaultStatus {
    pub configured: bool,
    pub path_source: &'static str,
    pub mode_ok: bool,
    pub seat_count: usize,
    pub local_only_seat_count: usize,
    pub error: Option<String>,
}

/// Resolves the vault path from `ABEL_PROVIDERS_CONFIG`, then
/// `$XDG_CONFIG_HOME/abel-hostd/providers.json`, then
/// `$HOME/.config/abel-hostd/providers.json`.
pub fn resolve_vault_path() -> Option<(PathBuf, VaultPathSource)> {
    if let Some(raw) = env_trimmed(PROVIDERS_CONFIG_ENV) {
        return Some((PathBuf::from(raw), VaultPathSource::Env));
    }
    if let Some(xdg) = env_trimmed("XDG_CONFIG_HOME") {
        return Some((
            PathBuf::from(xdg)
                .join("abel-hostd")
                .join(PROVIDERS_FILE_NAME),
            VaultPathSource::Default,
        ));
    }
    if let Some(home) = env_trimmed("HOME") {
        return Some((
            PathBuf::from(home)
                .join(".config")
                .join("abel-hostd")
                .join(PROVIDERS_FILE_NAME),
            VaultPathSource::Default,
        ));
    }
    None
}

fn env_trimmed(name: &str) -> Option<String> {
    std::env::var(name).ok().map(|value| value.trim().to_string()).filter(|value| !value.is_empty())
}

/// Inspects the vault without ever returning key material. `doctor` uses this
/// to report a secret-free readiness summary.
pub fn diagnose_provider_vault(
    workspace_dir: Option<&Path>,
    allow_dirs: &[PathBuf],
) -> VaultStatus {
    let Some((path, source)) = resolve_vault_path() else {
        return VaultStatus {
            configured: false,
            path_source: VaultPathSource::None.as_str(),
            mode_ok: false,
            seat_count: 0,
            local_only_seat_count: 0,
            error: None,
        };
    };
    let source_str = source.as_str();
    let metadata = match fs::symlink_metadata(&path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return VaultStatus {
                configured: false,
                path_source: source_str,
                mode_ok: false,
                seat_count: 0,
                local_only_seat_count: 0,
                error: None,
            };
        }
        Err(_) => {
            return VaultStatus {
                configured: false,
                path_source: source_str,
                mode_ok: false,
                seat_count: 0,
                local_only_seat_count: 0,
                error: Some("failed to inspect providers.json metadata".to_string()),
            };
        }
    };
    let mode_ok = match check_file_type_and_mode(&metadata) {
        Ok(()) => true,
        Err(error) => {
            return VaultStatus {
                configured: false,
                path_source: source_str,
                mode_ok: false,
                seat_count: 0,
                local_only_seat_count: 0,
                error: Some(error.to_string()),
            };
        }
    };
    match load_existing_vault(&path, &metadata, workspace_dir, allow_dirs) {
        Ok(vault) => VaultStatus {
            configured: true,
            path_source: source_str,
            mode_ok,
            seat_count: vault.seats.len(),
            local_only_seat_count: vault.local_only_seat_count(),
            error: None,
        },
        Err(error) => VaultStatus {
            configured: false,
            path_source: source_str,
            mode_ok: !matches!(
                error,
                VaultError::InsecurePermissions
                    | VaultError::Io(_)
                    | VaultError::SymlinkNotAllowed
                    | VaultError::NotRegularFile
            ),
            seat_count: 0,
            local_only_seat_count: 0,
            error: Some(error.to_string()),
        },
    }
}

fn load_existing_vault(
    path: &Path,
    metadata: &fs::Metadata,
    workspace_dir: Option<&Path>,
    allow_dirs: &[PathBuf],
) -> Result<ProviderVault, VaultError> {
    check_file_type_and_mode(metadata)?;
    if metadata.len() > MAX_PROVIDERS_FILE_BYTES {
        return Err(VaultError::TooLarge);
    }
    let canonical_path = fs::canonicalize(path)
        .map_err(|_| VaultError::Io("failed to resolve providers.json path".to_string()))?;
    reject_repository_or_workspace_location(&canonical_path, workspace_dir, allow_dirs)?;

    let mut file = fs::File::open(&canonical_path)
        .map_err(|_| VaultError::Io("failed to open providers.json".to_string()))?;
    let mut bytes = Vec::new();
    file.by_ref()
        .take(MAX_PROVIDERS_FILE_BYTES + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| VaultError::Io("failed to read providers.json".to_string()))?;
    if bytes.len() as u64 > MAX_PROVIDERS_FILE_BYTES {
        return Err(VaultError::TooLarge);
    }
    let raw: RawVaultConfig = serde_json::from_slice(&bytes).map_err(|error| {
        VaultError::config(format!(
            "JSON parse failed at line {} column {}",
            error.line(),
            error.column()
        ))
    })?;
    validate_raw_vault(raw, canonical_path)
}

fn check_file_type_and_mode(metadata: &fs::Metadata) -> Result<(), VaultError> {
    let file_type = metadata.file_type();
    if file_type.is_symlink() {
        return Err(VaultError::SymlinkNotAllowed);
    }
    if !file_type.is_file() {
        return Err(VaultError::NotRegularFile);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mode = metadata.permissions().mode();
        if mode & 0o077 != 0 {
            return Err(VaultError::InsecurePermissions);
        }
    }
    Ok(())
}

fn reject_repository_or_workspace_location(
    canonical_file: &Path,
    workspace_dir: Option<&Path>,
    allow_dirs: &[PathBuf],
) -> Result<(), VaultError> {
    let mut cursor = canonical_file.parent();
    while let Some(dir) = cursor {
        if fs::symlink_metadata(dir.join(".git")).is_ok() {
            return Err(VaultError::InsideRepositoryOrWorkspace);
        }
        match dir.parent() {
            Some(parent) if parent != dir => cursor = Some(parent),
            _ => break,
        }
    }
    if let Some(workspace) = workspace_dir {
        if path_is_inside_root(canonical_file, workspace) {
            return Err(VaultError::InsideRepositoryOrWorkspace);
        }
    }
    for allowed in allow_dirs {
        if path_is_inside_root(canonical_file, allowed) {
            return Err(VaultError::InsideRepositoryOrWorkspace);
        }
    }
    Ok(())
}

fn path_is_inside_root(canonical_file: &Path, root: &Path) -> bool {
    let resolved_root = match fs::canonicalize(root) {
        Ok(path) => path,
        Err(_) => normalize_absolute(root),
    };
    canonical_file.starts_with(&resolved_root)
}

fn normalize_absolute(path: &Path) -> PathBuf {
    let mut output = PathBuf::new();
    for component in path.components() {
        use std::path::Component;
        match component {
            Component::CurDir => {}
            Component::ParentDir => {
                output.pop();
            }
            other => output.push(other.as_os_str()),
        }
    }
    output
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct RawVaultConfig {
    version: u32,
    #[serde(default)]
    scout: Option<RawEndpointConfig>,
    #[serde(default)]
    converger: Option<RawEndpointConfig>,
    seats: Vec<RawSeatConfig>,
    #[serde(default)]
    token_budget_limit: Option<i64>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RawSeatConfig {
    role: String,
    provider_id: String,
    base_url: String,
    #[serde(default)]
    api_key_env: Option<String>,
    #[serde(default)]
    api_key: Option<String>,
    model: String,
    protocol: String,
    target_scope: String,
    #[serde(default)]
    timeout_ms: Option<u64>,
    #[serde(default)]
    inject_include_usage: Option<bool>,
}

impl fmt::Debug for RawSeatConfig {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("RawSeatConfig")
            .field("role", &self.role)
            .field("provider_id", &self.provider_id)
            .field("base_url", &self.base_url)
            .field("api_key_env", &self.api_key_env)
            .field("api_key", &"<redacted>")
            .field("model", &self.model)
            .field("protocol", &self.protocol)
            .field("target_scope", &self.target_scope)
            .field("timeout_ms", &self.timeout_ms)
            .field("inject_include_usage", &self.inject_include_usage)
            .finish()
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RawEndpointConfig {
    provider_id: String,
    base_url: String,
    #[serde(default)]
    api_key_env: Option<String>,
    #[serde(default)]
    api_key: Option<String>,
    model: String,
    protocol: String,
    target_scope: String,
    #[serde(default)]
    timeout_ms: Option<u64>,
    #[serde(default)]
    inject_include_usage: Option<bool>,
}

impl fmt::Debug for RawEndpointConfig {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("RawEndpointConfig")
            .field("provider_id", &self.provider_id)
            .field("base_url", &self.base_url)
            .field("api_key_env", &self.api_key_env)
            .field("api_key", &"<redacted>")
            .field("model", &self.model)
            .field("protocol", &self.protocol)
            .field("target_scope", &self.target_scope)
            .field("timeout_ms", &self.timeout_ms)
            .field("inject_include_usage", &self.inject_include_usage)
            .finish()
    }
}

fn validate_raw_vault(raw: RawVaultConfig, canonical_path: PathBuf) -> Result<ProviderVault, VaultError> {
    if raw.version != PROVIDERS_VERSION {
        return Err(VaultError::config("unsupported version (expected 1)"));
    }
    if raw.seats.is_empty() {
        return Err(VaultError::config("seats must contain at least one seat"));
    }
    let mut seats = Vec::with_capacity(raw.seats.len());
    for raw_seat in raw.seats {
        let role = validate_role(&raw_seat.role)?;
        if seats.iter().any(|seat: &VaultSeat| seat.role == role) {
            return Err(VaultError::config(format!(
                "duplicate seat role: {role}"
            )));
        }
        let endpoint = validate_endpoint(
            RawEndpointConfig {
                provider_id: raw_seat.provider_id,
                base_url: raw_seat.base_url,
                api_key_env: raw_seat.api_key_env,
                api_key: raw_seat.api_key,
                model: raw_seat.model,
                protocol: raw_seat.protocol,
                target_scope: raw_seat.target_scope,
                timeout_ms: raw_seat.timeout_ms,
                inject_include_usage: raw_seat.inject_include_usage,
            },
            &format!("seat {role}"),
        )?;
        seats.push(VaultSeat { role, endpoint });
    }
    let scout = match raw.scout {
        Some(endpoint) => Some(validate_endpoint(endpoint, "scout")?),
        None => None,
    };
    let converger = match raw.converger {
        Some(endpoint) => Some(validate_endpoint(endpoint, "converger")?),
        None => None,
    };
    let token_budget_limit = raw.token_budget_limit.unwrap_or(DEFAULT_TOKEN_BUDGET_LIMIT);
    if token_budget_limit <= 0 {
        return Err(VaultError::config("token_budget_limit must be positive"));
    }
    Ok(ProviderVault {
        path: canonical_path,
        version: raw.version,
        seats,
        scout,
        converger,
        token_budget_limit,
    })
}

fn validate_role(raw: &str) -> Result<String, VaultError> {
    let normalized = raw.trim().to_ascii_lowercase();
    match normalized.as_str() {
        "architect" => Ok("Architect".to_string()),
        "redteam" | "red_team" | "red-team" => Ok("RedTeam".to_string()),
        "realitycheck" | "reality_check" | "reality-check" => Ok("RealityCheck".to_string()),
        _ => Err(VaultError::config(
            "seat role must be Architect, RedTeam, or RealityCheck",
        )),
    }
}

fn validate_plain_field(raw: &str, label: &str) -> Result<String, VaultError> {
    let value = raw.trim();
    if value.is_empty() {
        return Err(VaultError::config(format!("{label} must not be empty")));
    }
    if value.len() > MAX_FIELD_CHARS || value.chars().any(char::is_control) {
        return Err(VaultError::config(format!("{label} is invalid")));
    }
    Ok(value.to_string())
}

fn validate_endpoint(
    raw: RawEndpointConfig,
    label: &str,
) -> Result<VaultEndpoint, VaultError> {
    let provider_id = validate_plain_field(&raw.provider_id, &format!("{label} provider_id"))?;
    let model = validate_plain_field(&raw.model, &format!("{label} model"))?;
    let target_scope = match raw.target_scope.as_str() {
        "cloud_byok" => TargetScope::CloudByok,
        "local_only" => TargetScope::LocalOnly,
        _ => {
            return Err(VaultError::config(format!(
                "{label} target_scope must be cloud_byok or local_only"
            )))
        }
    };
    let base_url = normalize_base_url(&raw.base_url, label)?;
    validate_base_url(&base_url, target_scope, label)?;
    let protocol = match raw.protocol.as_str() {
        "openai_chat" => ProtocolKind::OpenAiChat,
        "openai_responses" => ProtocolKind::OpenAiResponses,
        "anthropic" => ProtocolKind::Anthropic,
        _ => {
            return Err(VaultError::config(format!(
                "{label} protocol must be openai_chat, openai_responses, or anthropic"
            )))
        }
    };
    let timeout_ms = raw.timeout_ms.unwrap_or(DEFAULT_PROVIDER_TIMEOUT_MS);
    if timeout_ms == 0 || timeout_ms > MAX_TIMEOUT_MS {
        return Err(VaultError::config(format!("{label} timeout_ms is out of range")));
    }
    let api_key = resolve_api_key(raw.api_key_env.as_deref(), raw.api_key.as_deref(), label, target_scope)?;
    Ok(VaultEndpoint {
        provider_id,
        base_url,
        api_key,
        model,
        protocol,
        target_scope,
        timeout_ms,
        inject_include_usage: raw.inject_include_usage.unwrap_or(false),
    })
}

fn resolve_api_key(
    api_key_env: Option<&str>,
    api_key: Option<&str>,
    label: &str,
    target_scope: TargetScope,
) -> Result<String, VaultError> {
    if let Some(env_name) = api_key_env {
        let env_name = env_name.trim();
        if env_name.is_empty()
            || env_name.len() > 256
            || env_name.chars().any(char::is_control)
        {
            return Err(VaultError::config(format!(
                "{label} api_key_env is invalid"
            )));
        }
        let value = std::env::var(env_name).map_err(|_| {
            VaultError::config(format!(
                "{label} api_key_env variable is not set"
            ))
        })?;
        let trimmed = value.trim();
        if trimmed.is_empty() || trimmed.chars().any(char::is_control) {
            return Err(VaultError::config(format!(
                "{label} api_key_env variable is empty or invalid"
            )));
        }
        return Ok(trimmed.to_string());
    }
    if let Some(value) = api_key {
        let trimmed = value.trim();
        if trimmed.chars().any(char::is_control) {
            return Err(VaultError::config(format!("{label} api_key is invalid")));
        }
        if !trimmed.is_empty() {
            return Ok(trimmed.to_string());
        }
    }
    match target_scope {
        TargetScope::LocalOnly => Ok(String::new()),
        TargetScope::CloudByok => Err(VaultError::config(format!(
            "{label} cloud_byok requires api_key_env or api_key"
        ))),
    }
}

fn normalize_base_url(raw: &str, label: &str) -> Result<String, VaultError> {
    // Reject control characters (including CR/LF) before trimming whitespace so
    // header/log-injection payloads are always rejected fail-closed.
    if raw.chars().any(char::is_control) {
        return Err(VaultError::config(format!("{label} base_url is invalid")));
    }
    let mut url = raw.trim_matches(|ch| ch == ' ' || ch == '\t').to_string();
    let _host = parse_base_url_host(&url, label)?;
    // Strip trailing slashes and a single exact trailing `/v1` segment (case-insensitive)
    // so callers appending `/v1/chat/completions` never produce `/v1/v1/...`.
    let trimmed_slashes = url.trim_end_matches('/').len();
    url.truncate(trimmed_slashes);
    if url.len() >= 3 {
        let tail = &url[url.len() - 3..];
        if tail.eq_ignore_ascii_case("/v1") {
            let prefix_len = url.len() - 3;
            url.truncate(prefix_len);
            let after_slashes = url.trim_end_matches('/').len();
            url.truncate(after_slashes);
        }
    }
    let _host_after = parse_base_url_host(&url, label)?;
    Ok(url)
}

fn validate_base_url(
    raw: &str,
    target_scope: TargetScope,
    label: &str,
) -> Result<(), VaultError> {
    let host = parse_base_url_host(raw, label)?;
    if target_scope == TargetScope::LocalOnly {
        let allowed = matches!(
            host.as_str(),
            "127.0.0.1" | "::1" | "[::1]" | "localhost"
        );
        if !allowed {
            return Err(VaultError::config(format!(
                "{label} local_only base_url must target a loopback host (127.0.0.1, ::1, [::1], or localhost)"
            )));
        }
    }
    Ok(())
}

fn parse_base_url_host(raw: &str, label: &str) -> Result<String, VaultError> {
    if raw.is_empty()
        || raw.len() > 2048
        || raw.chars().any(|character| character.is_control() || character.is_whitespace())
        || raw.contains('@')
        || raw.contains("..")
        || raw.contains('\\')
    {
        return Err(VaultError::config(format!("{label} base_url is invalid")));
    }
    let rest = if let Some(rest) = raw.strip_prefix("http://") {
        rest
    } else if let Some(rest) = raw.strip_prefix("https://") {
        rest
    } else {
        return Err(VaultError::config(format!(
            "{label} base_url scheme must be http or https"
        )));
    };
    if rest.is_empty() {
        return Err(VaultError::config(format!("{label} base_url is missing a host")));
    }
    let authority = rest
        .split(|character| character == '/' || character == '?' || character == '#')
        .next()
        .unwrap_or("");
    if authority.is_empty() {
        return Err(VaultError::config(format!("{label} base_url is missing a host")));
    }
    // Support the literal unbracketed `::1` form listed by the vault contract.
    if authority.eq_ignore_ascii_case("::1") {
        return Ok("::1".to_string());
    }
    if let Some(port) = authority.strip_prefix("::1:") {
        validate_port(port, label)?;
        return Ok("::1".to_string());
    }
    if let Some(after_bracket) = authority.strip_prefix('[') {
        let Some(close) = after_bracket.find(']') else {
            return Err(VaultError::config(format!("{label} base_url host is invalid")));
        };
        let host_inner = &after_bracket[..close];
        if host_inner.is_empty()
            || !host_inner
                .chars()
                .all(|character| character.is_ascii_hexdigit() || character == ':')
        {
            return Err(VaultError::config(format!("{label} base_url host is invalid")));
        }
        let suffix = &after_bracket[close + 1..];
        if !suffix.is_empty() {
            let Some(port) = suffix.strip_prefix(':') else {
                return Err(VaultError::config(format!("{label} base_url host is invalid")));
            };
            validate_port(port, label)?;
        }
        return Ok(format!("[{}]", host_inner.to_ascii_lowercase()));
    }
    if authority.matches(':').count() > 1 {
        return Err(VaultError::config(format!("{label} base_url host is invalid")));
    }
    let (host, port) = match authority.split_once(':') {
        Some((host, port)) => (host, Some(port)),
        None => (authority, None),
    };
    if let Some(port) = port {
        validate_port(port, label)?;
    }
    if host.is_empty()
        || host.len() > 253
        || !host
            .chars()
            .all(|character| character.is_ascii_alphanumeric() || character == '.' || character == '-')
    {
        return Err(VaultError::config(format!("{label} base_url host is invalid")));
    }
    Ok(host.to_ascii_lowercase())
}

fn validate_port(port: &str, label: &str) -> Result<(), VaultError> {
    if port.is_empty() || port.len() > 5 || !port.bytes().all(|byte| byte.is_ascii_digit()) {
        return Err(VaultError::config(format!("{label} base_url port is invalid")));
    }
    match port.parse::<u16>() {
        Ok(0) | Err(_) => Err(VaultError::config(format!(
            "{label} base_url port is invalid"
        ))),
        Ok(_) => Ok(()),
    }
}
