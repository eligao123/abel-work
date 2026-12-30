//! External CLI backend adapters for Claude Code, Codex, and DSH (stub).
//!
//! Adapters never receive host API keys. They only generate launch specs that
//! point the external CLI at the local Abel proxy with a one-shot session token.

pub mod claude_code;
pub mod codex;
pub mod dsh;

use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::fmt;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};

use claude_code::ClaudeCodeAdapter;
use codex::CodexAdapter;
use dsh::DshAdapter;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BackendKind {
    Abel,
    ClaudeCode,
    Codex,
    Dsh,
}

impl BackendKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Abel => "abel",
            Self::ClaudeCode => "claude_code",
            Self::Codex => "codex",
            Self::Dsh => "dsh",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "abel" => Some(Self::Abel),
            "claude_code" | "claude-code" | "claude" => Some(Self::ClaudeCode),
            "codex" => Some(Self::Codex),
            "dsh" => Some(Self::Dsh),
            _ => None,
        }
    }
}

impl fmt::Display for BackendKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AdapterError {
    UnsupportedBackend(&'static str),
    InvalidArgument(String),
    Config(String),
    Io(String),
    Parse(String),
}

impl AdapterError {
    /// Stable machine-readable code for structured error reporting.
    pub fn code(&self) -> &'static str {
        match self {
            Self::UnsupportedBackend(_) => "ADAPTER_UNSUPPORTED_BACKEND",
            Self::InvalidArgument(_) => "ADAPTER_INVALID_ARGUMENT",
            Self::Config(_) => "ADAPTER_CONFIG",
            Self::Io(_) => "ADAPTER_IO",
            Self::Parse(_) => "ADAPTER_PARSE",
        }
    }
}

impl fmt::Display for AdapterError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnsupportedBackend(name) => write!(f, "unsupported backend: {name}"),
            Self::InvalidArgument(message) => write!(f, "invalid adapter argument: {message}"),
            Self::Config(message) => write!(f, "adapter configuration error: {message}"),
            Self::Io(message) => write!(f, "adapter io error: {message}"),
            Self::Parse(message) => write!(f, "adapter parse error: {message}"),
        }
    }
}

impl std::error::Error for AdapterError {}

impl From<std::io::Error> for AdapterError {
    fn from(error: std::io::Error) -> Self {
        Self::Io(error.to_string())
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AdapterFileArtifact {
    pub path_relative_to_home_or_cfg: String,
    pub content: String,
    pub read_only: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AdapterLaunchSpec {
    pub backend: BackendKind,
    pub program: String,
    pub args: Vec<String>,
    pub env: Vec<(String, String)>,
    pub artifacts: Vec<AdapterFileArtifact>,
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
pub struct AdapterUsage {
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub cache_read_tokens: i64,
    pub cache_write_tokens: i64,
    pub reasoning_tokens: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum AdapterEvent {
    SessionStarted {
        session_id: String,
    },
    AssistantDelta {
        text: String,
    },
    ToolCallProposed {
        tool_name: String,
        call_id: Option<String>,
        args: Value,
    },
    ToolCallResult {
        call_id: Option<String>,
        tool_name: Option<String>,
        result: Value,
        is_error: bool,
    },
    Usage {
        input_tokens: i64,
        output_tokens: i64,
        cache_read_tokens: i64,
        cache_write_tokens: i64,
        reasoning_tokens: i64,
    },
    Completed {
        session_id: Option<String>,
        result: Option<String>,
        usage: Option<AdapterUsage>,
    },
    Error {
        message: String,
    },
    RawIgnored,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdapterLaunchRequest {
    pub prompt: String,
    pub bridge_port: u16,
    pub session_token: String,
    pub abel_hostd_bin: PathBuf,
    pub broker_uds_path: PathBuf,
    pub ephemeral_home: Option<PathBuf>,
}

impl AdapterLaunchRequest {
    pub fn new(
        prompt: impl Into<String>,
        bridge_port: u16,
        session_token: impl Into<String>,
        abel_hostd_bin: impl Into<PathBuf>,
        broker_uds_path: impl Into<PathBuf>,
    ) -> Self {
        Self {
            prompt: prompt.into(),
            bridge_port,
            session_token: session_token.into(),
            abel_hostd_bin: abel_hostd_bin.into(),
            broker_uds_path: broker_uds_path.into(),
            ephemeral_home: None,
        }
    }

    pub fn with_ephemeral_home(mut self, path: impl Into<PathBuf>) -> Self {
        self.ephemeral_home = Some(path.into());
        self
    }

    pub fn resolve_ephemeral_home(&self, prefix: &str) -> PathBuf {
        if let Some(path) = &self.ephemeral_home {
            return path.clone();
        }
        static COUNTER: AtomicU64 = AtomicU64::new(0);
        let counter = COUNTER.fetch_add(1, Ordering::Relaxed);
        std::env::temp_dir().join(format!(
            "abel-{prefix}-{}-{counter}",
            std::process::id()
        ))
    }
}

pub trait BackendAdapter {
    fn kind(&self) -> BackendKind;
    fn build_launch_spec(
        &self,
        request: &AdapterLaunchRequest,
    ) -> Result<AdapterLaunchSpec, AdapterError>;
    fn parse_event_line(&self, line: &str) -> AdapterEvent;
}

/// Convenience factory for the built-in adapter implementations.
pub fn adapter_for(kind: BackendKind) -> Box<dyn BackendAdapter> {
    match kind {
        BackendKind::Abel => Box::new(AbelAdapter),
        BackendKind::ClaudeCode => Box::new(ClaudeCodeAdapter::new()),
        BackendKind::Codex => Box::new(CodexAdapter::new()),
        BackendKind::Dsh => Box::new(DshAdapter::new()),
    }
}

struct AbelAdapter;

impl BackendAdapter for AbelAdapter {
    fn kind(&self) -> BackendKind {
        BackendKind::Abel
    }

    fn build_launch_spec(
        &self,
        request: &AdapterLaunchRequest,
    ) -> Result<AdapterLaunchSpec, AdapterError> {
        validate_request(request)?;
        Ok(AdapterLaunchSpec {
            backend: self.kind(),
            program: request.abel_hostd_bin.to_string_lossy().into_owned(),
            args: vec!["__abel-agent".into(), request.prompt.clone()],
            env: vec![
                (
                    "OPENAI_BASE_URL".into(),
                    format!("http://127.0.0.1:{}/proxy/abel/v1", request.bridge_port),
                ),
                ("OPENAI_API_KEY".into(), request.session_token.clone()),
            ],
            artifacts: Vec::new(),
        })
    }

    fn parse_event_line(&self, line: &str) -> AdapterEvent {
        serde_json::from_str(line).unwrap_or(AdapterEvent::RawIgnored)
    }
}

pub(crate) fn validate_request(request: &AdapterLaunchRequest) -> Result<(), AdapterError> {
    if request.bridge_port == 0 || request.bridge_port == 1 {
        return Err(AdapterError::InvalidArgument(
            "bridge_port must be an allocated loopback port (not 0 or 1)".to_string(),
        ));
    }
    if request.prompt.is_empty() || request.prompt.chars().any(|ch| ch == '\0') {
        return Err(AdapterError::InvalidArgument(
            "prompt must be non-empty and contain no NUL".to_string(),
        ));
    }
    if request.session_token.is_empty()
        || request
            .session_token
            .chars()
            .any(|ch| ch.is_control() || ch == '\0')
    {
        return Err(AdapterError::InvalidArgument(
            "session_token must be non-empty and single-line".to_string(),
        ));
    }
    if request.abel_hostd_bin.as_os_str().is_empty()
        || request.broker_uds_path.as_os_str().is_empty()
    {
        return Err(AdapterError::InvalidArgument(
            "abel_hostd_bin and broker_uds_path are required".to_string(),
        ));
    }
    if request
        .abel_hostd_bin
        .to_string_lossy()
        .chars()
        .any(|ch| ch.is_control())
        || request
            .broker_uds_path
            .to_string_lossy()
            .chars()
            .any(|ch| ch.is_control())
    {
        return Err(AdapterError::InvalidArgument(
            "binary and broker paths must not contain control characters".to_string(),
        ));
    }
    Ok(())
}

pub(crate) fn shell_quote(value: &str) -> String {
    if !value.is_empty()
        && value.chars().all(|ch| {
            ch.is_ascii_alphanumeric()
                || matches!(ch, '/' | '.' | '_' | '-' | ':' | '@' | '+' | ',' | '=')
        })
    {
        return value.to_string();
    }
    format!("'{}'", value.replace('\'', "'\"'\"'"))
}

pub(crate) fn sanitize_text(input: &str, max_chars: usize) -> String {
    let mut out = String::new();
    for ch in input.chars() {
        if out.chars().count() >= max_chars {
            break;
        }
        if ch.is_control() {
            out.push(' ');
        } else {
            out.push(ch);
        }
    }
    out.trim().to_string()
}

pub(crate) fn nested_i64(map: &serde_json::Map<String, Value>, object: &str, field: &str) -> Option<i64> {
    map.get(object)
        .and_then(Value::as_object)
        .and_then(|details| details.get(field))
        .and_then(Value::as_i64)
}

pub(crate) fn usage_from_map(map: &serde_json::Map<String, Value>) -> AdapterUsage {
    let input_tokens = map
        .get("input_tokens")
        .or_else(|| map.get("prompt_tokens"))
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let output_tokens = map
        .get("output_tokens")
        .or_else(|| map.get("completion_tokens"))
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let cache_read_tokens = nested_i64(map, "input_tokens_details", "cached_tokens")
        .or_else(|| nested_i64(map, "prompt_tokens_details", "cached_tokens"))
        .or_else(|| {
            map.get("cache_read_input_tokens")
                .or_else(|| map.get("cache_read_tokens"))
                .and_then(Value::as_i64)
        })
        .unwrap_or(0);
    let cache_write_tokens = map
        .get("cache_creation_input_tokens")
        .or_else(|| map.get("cache_write_tokens"))
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let reasoning_tokens = nested_i64(map, "output_tokens_details", "reasoning_tokens")
        .or_else(|| nested_i64(map, "completion_tokens_details", "reasoning_tokens"))
        .or_else(|| map.get("reasoning_tokens").and_then(Value::as_i64))
        .unwrap_or(0);
    AdapterUsage {
        input_tokens,
        output_tokens,
        cache_read_tokens,
        cache_write_tokens,
        reasoning_tokens,
    }
}

pub(crate) fn usage_from_value(value: Option<&Value>) -> Option<AdapterUsage> {
    let map = value?.as_object()?;
    let usage = usage_from_map(map);
    if usage == AdapterUsage::default() {
        None
    } else {
        Some(usage)
    }
}

pub(crate) fn event_usage(usage: AdapterUsage) -> AdapterEvent {
    AdapterEvent::Usage {
        input_tokens: usage.input_tokens,
        output_tokens: usage.output_tokens,
        cache_read_tokens: usage.cache_read_tokens,
        cache_write_tokens: usage.cache_write_tokens,
        reasoning_tokens: usage.reasoning_tokens,
    }
}
