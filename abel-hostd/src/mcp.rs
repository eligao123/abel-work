//! MCP client only: host-side stdio JSON-RPC client over an explicit, strict
//! `mcp-servers.json` whitelist. MCP servers are never exposed as a server.
//!
//! Security invariants:
//! - every configured command must be an absolute, non-shell executable;
//! - children run in a dedicated process group with a scrubbed environment;
//! - stdout/stderr are bounded and lines larger than 256 KiB fail closed;
//! - every configured timeout covers the entire operation and cleans the
//!   process group (SIGTERM -> short grace -> SIGKILL);
//! - `allowed_tools` is enforced before spawning and again on `tools/call`.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use serde::Deserialize;
use serde_json::{json, Value};

pub const MCP_SERVERS_FILE_NAME: &str = "mcp-servers.json";
pub const MAX_CONFIG_BYTES: usize = 64 * 1024;
pub const MAX_SERVERS: usize = 32;
pub const MAX_ARGS: usize = 64;
pub const MAX_ARG_BYTES: usize = 8 * 1024;
pub const MAX_ENV_ALLOWLIST: usize = 32;
pub const MAX_ALLOWED_TOOLS: usize = 64;
pub const MAX_TOOL_NAME_CHARS: usize = 128;
pub const MAX_FRAME_BYTES: usize = 256 * 1024;
pub const MAX_TOOL_TEXT_BYTES: usize = 64 * 1024;
pub const MAX_STDERR_BYTES: usize = 2 * 1024;
pub const MIN_TIMEOUT_MS: u64 = 1_000;
pub const MAX_TIMEOUT_MS: u64 = 60_000;
pub const DEFAULT_TIMEOUT_MS: u64 = 15_000;
pub const MCP_PROTOCOL_VERSION: &str = "2024-11-05";

pub const ERR_MCP_INVALID_REQUEST: &str = "MCP_INVALID_REQUEST";
pub const ERR_MCP_SERVER_NOT_FOUND: &str = "MCP_SERVER_NOT_FOUND";
pub const ERR_MCP_TOOL_NOT_ALLOWED: &str = "MCP_TOOL_NOT_ALLOWED";
pub const ERR_MCP_EXEC_FAILED: &str = "MCP_EXEC_FAILED";
pub const ERR_MCP_TIMEOUT: &str = "MCP_TIMEOUT";
pub const ERR_MCP_FRAME_TOO_LARGE: &str = "MCP_FRAME_TOO_LARGE";
pub const ERR_MCP_PROTOCOL_ERROR: &str = "MCP_PROTOCOL_ERROR";
pub const ERR_MCP_TOOL_ERROR: &str = "MCP_TOOL_ERROR";

const MAX_DESCRIPTION_CHARS: usize = 140;
const MAX_STDERR_SUMMARY_CHARS: usize = 256;
const PROCESS_TERM_GRACE_MS: u64 = 200;
const POLL_INTERVAL_MS: u64 = 10;
const SHELL_WRAPPERS: &[&str] = &[
    "sh", "bash", "dash", "zsh", "ksh", "fish", "csh", "tcsh", "cmd", "powershell", "pwsh",
    "env", "busybox",
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct McpServerConfig {
    pub server_id: String,
    pub command: PathBuf,
    pub args: Vec<String>,
    pub env_allowlist: Vec<String>,
    pub allowed_tools: Vec<String>,
    pub timeout_ms: u64,
}

#[derive(Debug)]
pub enum McpError {
    InvalidRequest(String),
    NotFound(String),
    ToolNotAllowed(String),
    SpawnFailed(String),
    Timeout(String),
    FrameTooLarge(String),
    Protocol(String),
    Rpc(String),
    ExecFailed(String),
    ToolError(String),
}

impl McpError {
    pub fn code(&self) -> &'static str {
        match self {
            McpError::InvalidRequest(_) => ERR_MCP_INVALID_REQUEST,
            McpError::NotFound(_) => ERR_MCP_SERVER_NOT_FOUND,
            McpError::ToolNotAllowed(_) => ERR_MCP_TOOL_NOT_ALLOWED,
            McpError::SpawnFailed(_) | McpError::ExecFailed(_) => ERR_MCP_EXEC_FAILED,
            McpError::Timeout(_) => ERR_MCP_TIMEOUT,
            McpError::FrameTooLarge(_) => ERR_MCP_FRAME_TOO_LARGE,
            McpError::Protocol(_) | McpError::Rpc(_) => ERR_MCP_PROTOCOL_ERROR,
            McpError::ToolError(_) => ERR_MCP_TOOL_ERROR,
        }
    }

    pub fn message(&self) -> &str {
        match self {
            McpError::InvalidRequest(message)
            | McpError::NotFound(message)
            | McpError::ToolNotAllowed(message)
            | McpError::SpawnFailed(message)
            | McpError::Timeout(message)
            | McpError::FrameTooLarge(message)
            | McpError::Protocol(message)
            | McpError::Rpc(message)
            | McpError::ExecFailed(message)
            | McpError::ToolError(message) => message,
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct RawConfigFile {
    servers: Vec<RawMcpServerConfig>,
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct RawMcpServerConfig {
    server_id: String,
    command: String,
    #[serde(default)]
    args: Vec<String>,
    #[serde(default)]
    env_allowlist: Vec<String>,
    allowed_tools: Vec<String>,
    #[serde(default = "default_timeout_ms")]
    timeout_ms: u64,
}

fn default_timeout_ms() -> u64 {
    DEFAULT_TIMEOUT_MS
}

#[derive(Debug, Clone)]
pub struct McpManager {
    config_dir: PathBuf,
}

impl McpManager {
    pub fn new(config_dir: &Path) -> Self {
        Self {
            config_dir: config_dir.to_path_buf(),
        }
    }

    pub fn config_path(&self) -> PathBuf {
        self.config_dir.join(MCP_SERVERS_FILE_NAME)
    }

    pub fn list_servers(&self) -> Result<Value, McpError> {
        let servers = self.load_config()?;
        let summaries: Vec<Value> = servers
            .iter()
            .map(|server| {
                json!({
                    "server_id": server.server_id,
                    "allowed_tools": server.allowed_tools,
                    "timeout_ms": server.timeout_ms,
                })
            })
            .collect();
        Ok(json!({ "servers": summaries }))
    }

    pub fn list_tools(&self, server_id: &str) -> Result<Value, McpError> {
        let config = self.find_server(server_id)?;
        let mut client = McpStdioClient::connect(&config)?;
        let remote_tools = client.list_tools()?;
        let allowed: BTreeSet<&str> = config.allowed_tools.iter().map(String::as_str).collect();
        let mut by_name: BTreeMap<&str, &Value> = BTreeMap::new();
        for tool in &remote_tools {
            if let Some(name) = tool.get("name").and_then(Value::as_str) {
                by_name.entry(name).or_insert(tool);
            }
        }
        let mut tools = Vec::new();
        for allowed_name in &config.allowed_tools {
            let Some(remote) = by_name.get(allowed_name.as_str()) else {
                continue;
            };
            if !allowed.contains(allowed_name.as_str()) {
                continue;
            }
            let raw_description = remote
                .get("description")
                .and_then(Value::as_str)
                .unwrap_or("");
            tools.push(json!({
                "name": allowed_name,
                "description": sanitize_description(raw_description, allowed_name),
            }));
        }
        Ok(json!({
            "server_id": config.server_id,
            "tools": tools,
            "untrusted": true,
        }))
    }

    pub fn call_tool(
        &self,
        server_id: &str,
        tool_name: &str,
        arguments: &Value,
    ) -> Result<Value, McpError> {
        if !arguments.is_object() {
            return Err(McpError::InvalidRequest(
                "mcp.call_tool requires args.arguments to be a JSON object".to_string(),
            ));
        }
        let config = self.find_server(server_id)?;
        if !config.allowed_tools.iter().any(|tool| tool == tool_name) {
            return Err(McpError::ToolNotAllowed(format!(
                "MCP tool is not allowlisted: {tool_name}"
            )));
        }
        let mut client = McpStdioClient::connect(&config)?;
        let result = client.call_tool(tool_name, arguments)?;
        let (text, truncated) = extract_result_text(&result);
        Ok(json!({
            "server_id": config.server_id,
            "tool_name": tool_name,
            "text": text,
            "truncated": truncated,
            "untrusted": true,
        }))
    }

    pub fn load_config(&self) -> Result<Vec<McpServerConfig>, McpError> {
        let path = self.config_path();
        let metadata = match std::fs::symlink_metadata(&path) {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(error) => {
                return Err(McpError::InvalidRequest(format!(
                    "failed to inspect mcp-servers.json metadata: {error}"
                )));
            }
        };
        if metadata.file_type().is_symlink() {
            return Err(McpError::InvalidRequest(
                "mcp-servers.json must not be a symlink".to_string(),
            ));
        }
        if !metadata.is_file() {
            return Err(McpError::InvalidRequest(
                "mcp-servers.json must be a regular file".to_string(),
            ));
        }
        if metadata.len() > MAX_CONFIG_BYTES as u64 {
            return Err(McpError::InvalidRequest(format!(
                "mcp-servers.json exceeds {MAX_CONFIG_BYTES} bytes"
            )));
        }
        let mut file = File::open(&path).map_err(|error| {
            McpError::InvalidRequest(format!("failed to open mcp-servers.json: {error}"))
        })?;
        let file_metadata = file.metadata().map_err(|error| {
            McpError::InvalidRequest(format!("failed to inspect mcp-servers.json: {error}"))
        })?;
        if !file_metadata.is_file() || file_metadata.len() > MAX_CONFIG_BYTES as u64 {
            return Err(McpError::InvalidRequest(
                "mcp-servers.json changed to an invalid file".to_string(),
            ));
        }
        let mut bytes = Vec::new();
        Read::by_ref(&mut file)
            .take((MAX_CONFIG_BYTES + 1) as u64)
            .read_to_end(&mut bytes)
            .map_err(|error| {
                McpError::InvalidRequest(format!("failed to read mcp-servers.json: {error}"))
            })?;
        if bytes.len() > MAX_CONFIG_BYTES {
            return Err(McpError::InvalidRequest(format!(
                "mcp-servers.json exceeds {MAX_CONFIG_BYTES} bytes"
            )));
        }
        let value: Value = serde_json::from_slice(&bytes).map_err(|error| {
            McpError::InvalidRequest(format!("mcp-servers.json is not valid JSON: {error}"))
        })?;
        let raw_servers = match value {
            Value::Array(items) => items
                .into_iter()
                .map(|item| parse_raw_server(item))
                .collect::<Result<Vec<_>, _>>()?,
            Value::Object(_) => {
                let parsed: RawConfigFile = serde_json::from_value(value).map_err(|error| {
                    McpError::InvalidRequest(format!(
                        "mcp-servers.json schema is invalid: {error}"
                    ))
                })?;
                parsed.servers
            }
            _ => {
                return Err(McpError::InvalidRequest(
                    "mcp-servers.json root must be an array or { servers: [...] }".to_string(),
                ));
            }
        };
        if raw_servers.len() > MAX_SERVERS {
            return Err(McpError::InvalidRequest(format!(
                "mcp-servers.json exceeds {MAX_SERVERS} servers"
            )));
        }
        let mut seen_ids = BTreeSet::new();
        let mut servers = Vec::with_capacity(raw_servers.len());
        for raw in raw_servers {
            let server = validate_raw_server(raw)?;
            if !seen_ids.insert(server.server_id.clone()) {
                return Err(McpError::InvalidRequest(format!(
                    "duplicate mcp server_id: {}",
                    server.server_id
                )));
            }
            servers.push(server);
        }
        Ok(servers)
    }

    fn find_server(&self, server_id: &str) -> Result<McpServerConfig, McpError> {
        if !is_valid_server_id(server_id) {
            return Err(McpError::NotFound(
                "MCP server_id is invalid or unknown".to_string(),
            ));
        }
        self.load_config()?
            .into_iter()
            .find(|server| server.server_id == server_id)
            .ok_or_else(|| McpError::NotFound(format!("MCP server is not configured: {server_id}")))
    }
}

fn parse_raw_server(value: Value) -> Result<RawMcpServerConfig, McpError> {
    serde_json::from_value(value).map_err(|error| {
        McpError::InvalidRequest(format!("mcp-servers.json server entry is invalid: {error}"))
    })
}

fn validate_raw_server(raw: RawMcpServerConfig) -> Result<McpServerConfig, McpError> {
    if !is_valid_server_id(&raw.server_id) {
        return Err(McpError::InvalidRequest(format!(
            "invalid mcp server_id: {}",
            raw.server_id
        )));
    }
    let command = validate_command(&raw.command)?;
    if raw.args.len() > MAX_ARGS {
        return Err(McpError::InvalidRequest(format!(
            "MCP server {} args exceed {MAX_ARGS} entries",
            raw.server_id
        )));
    }
    for argument in &raw.args {
        if argument.len() > MAX_ARG_BYTES || argument.contains('\0') {
            return Err(McpError::InvalidRequest(format!(
                "MCP server {} has an invalid argument",
                raw.server_id
            )));
        }
    }
    if raw.env_allowlist.len() > MAX_ENV_ALLOWLIST {
        return Err(McpError::InvalidRequest(format!(
            "MCP server {} env_allowlist exceeds {MAX_ENV_ALLOWLIST} entries",
            raw.server_id
        )));
    }
    let mut seen_env = BTreeSet::new();
    for key in &raw.env_allowlist {
        if !is_valid_env_key(key) {
            return Err(McpError::InvalidRequest(format!(
                "MCP server {} has an invalid env_allowlist key",
                raw.server_id
            )));
        }
        if !seen_env.insert(key.as_str()) {
            return Err(McpError::InvalidRequest(format!(
                "MCP server {} has a duplicate env_allowlist key: {key}",
                raw.server_id
            )));
        }
    }
    if raw.allowed_tools.is_empty() || raw.allowed_tools.len() > MAX_ALLOWED_TOOLS {
        return Err(McpError::InvalidRequest(format!(
            "MCP server {} allowed_tools must contain 1..={MAX_ALLOWED_TOOLS} exact tools",
            raw.server_id
        )));
    }
    let mut seen_tools = BTreeSet::new();
    for tool in &raw.allowed_tools {
        if !is_valid_tool_name(tool) {
            return Err(McpError::InvalidRequest(format!(
                "MCP server {} has an invalid allowed tool name",
                raw.server_id
            )));
        }
        if !seen_tools.insert(tool.as_str()) {
            return Err(McpError::InvalidRequest(format!(
                "MCP server {} has a duplicate allowed tool: {tool}",
                raw.server_id
            )));
        }
    }
    Ok(McpServerConfig {
        server_id: raw.server_id,
        command,
        args: raw.args,
        env_allowlist: raw.env_allowlist,
        allowed_tools: raw.allowed_tools,
        timeout_ms: raw.timeout_ms.clamp(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS),
    })
}

pub fn is_valid_server_id(value: &str) -> bool {
    let bytes = value.as_bytes();
    if !(2..=40).contains(&bytes.len()) {
        return false;
    }
    if !bytes[0].is_ascii_lowercase() {
        return false;
    }
    bytes[1..]
        .iter()
        .all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || *byte == b'_' || *byte == b'-')
}

fn validate_command(raw: &str) -> Result<PathBuf, McpError> {
    if raw.is_empty() || raw.trim() != raw || raw.contains('\0') {
        return Err(McpError::InvalidRequest(
            "MCP command must be a non-empty absolute path without whitespace padding or NUL"
                .to_string(),
        ));
    }
    let path = Path::new(raw);
    if !path.is_absolute() {
        return Err(McpError::InvalidRequest(
            "MCP command must be an absolute path".to_string(),
        ));
    }
    let Some(file_name) = path.file_name().and_then(|name| name.to_str()) else {
        return Err(McpError::InvalidRequest(
            "MCP command has no valid executable name".to_string(),
        ));
    };
    if file_name.chars().any(|character| character.is_control()) {
        return Err(McpError::InvalidRequest(
            "MCP command name contains control characters".to_string(),
        ));
    }
    let lower = file_name.to_ascii_lowercase();
    let stem = lower.strip_suffix(".exe").unwrap_or(&lower);
    if SHELL_WRAPPERS.contains(&stem) {
        return Err(McpError::InvalidRequest(format!(
            "MCP command must not be a shell wrapper: {file_name}"
        )));
    }
    Ok(path.to_path_buf())
}

fn is_valid_env_key(value: &str) -> bool {
    let bytes = value.as_bytes();
    if bytes.is_empty() || bytes.len() > 64 {
        return false;
    }
    if !(bytes[0].is_ascii_alphabetic() || bytes[0] == b'_') {
        return false;
    }
    if !bytes[1..].iter().all(|byte| byte.is_ascii_alphanumeric() || *byte == b'_') {
        return false;
    }
    let upper = value.to_ascii_uppercase();
    !upper.starts_with("LD_") && !upper.starts_with("DYLD_")
}

fn is_valid_tool_name(value: &str) -> bool {
    let bytes = value.as_bytes();
    if bytes.is_empty() || bytes.len() > MAX_TOOL_NAME_CHARS {
        return false;
    }
    if !bytes[0].is_ascii_alphanumeric() {
        return false;
    }
    if !bytes[1..].iter().all(|byte| {
        byte.is_ascii_alphanumeric() || *byte == b'_' || *byte == b'.' || *byte == b'-'
    }) {
        return false;
    }
    !value.contains("..")
}

fn sanitize_description(raw: &str, tool_name: &str) -> String {
    let mut cleaned = String::new();
    let mut in_tag = false;
    for character in raw.chars() {
        if character == '<' {
            in_tag = true;
            cleaned.push(' ');
            continue;
        }
        if character == '>' && in_tag {
            in_tag = false;
            cleaned.push(' ');
            continue;
        }
        if in_tag {
            continue;
        }
        if character == '>' || is_control_or_format(character) {
            cleaned.push(' ');
        } else {
            cleaned.push(character);
        }
    }
    let collapsed = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    let body = if collapsed.is_empty() {
        format!("MCP tool {tool_name}")
    } else {
        collapsed
    };
    truncate_chars(&body, MAX_DESCRIPTION_CHARS)
}

fn is_control_or_format(character: char) -> bool {
    character.is_control()
        || matches!(
            character,
            '\u{2028}' | '\u{2029}' | '\u{FEFF}' | '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}'
        )
}

fn truncate_chars(value: &str, max_chars: usize) -> String {
    if value.chars().count() <= max_chars {
        return value.to_string();
    }
    value.chars().take(max_chars).collect()
}

fn truncate_utf8_bytes(value: &str, max_bytes: usize) -> (String, bool) {
    if value.len() <= max_bytes {
        return (value.to_string(), false);
    }
    let mut end = max_bytes;
    while end > 0 && !value.is_char_boundary(end) {
        end -= 1;
    }
    (value[..end].to_string(), true)
}

fn extract_result_text(result: &Value) -> (String, bool) {
    let mut parts = Vec::new();
    if let Some(content) = result.get("content").and_then(Value::as_array) {
        for item in content {
            let Some(object) = item.as_object() else {
                continue;
            };
            let kind = object
                .get("type")
                .and_then(Value::as_str)
                .unwrap_or("unknown")
                .chars()
                .filter(|character| character.is_ascii_alphanumeric() || *character == '_' || *character == '-')
                .take(32)
                .collect::<String>();
            if kind == "text" {
                if let Some(text) = object.get("text").and_then(Value::as_str) {
                    parts.push(text.to_string());
                } else {
                    parts.push("[invalid text content omitted]".to_string());
                }
            } else {
                parts.push(format!("[non-text content omitted: {kind}]"));
            }
        }
    } else if let Some(structured) = result.get("structuredContent") {
        parts.push(structured.to_string());
    } else if let Some(text) = result.get("text").and_then(Value::as_str) {
        parts.push(text.to_string());
    }
    truncate_utf8_bytes(&parts.join("\n"), MAX_TOOL_TEXT_BYTES)
}

enum LineReadError {
    TooLarge,
    Io,
}

fn spawn_bounded_line_reader<R: Read + Send + 'static>(
    mut reader: R,
    max_bytes: usize,
) -> Receiver<Result<Vec<u8>, LineReadError>> {
    let (sender, receiver) = mpsc::channel();
    thread::spawn(move || {
        let mut line = Vec::new();
        let mut buffer = [0u8; 8192];
        loop {
            match reader.read(&mut buffer) {
                Ok(0) => {
                    if !line.is_empty() && sender.send(Ok(line)).is_err() {
                        return;
                    }
                    return;
                }
                Ok(count) => {
                    for &byte in &buffer[..count] {
                        if byte == b'\n' {
                            if line.last() == Some(&b'\r') {
                                line.pop();
                            }
                            let completed = std::mem::take(&mut line);
                            if sender.send(Ok(completed)).is_err() {
                                return;
                            }
                        } else {
                            if line.len() >= max_bytes {
                                let _ = sender.send(Err(LineReadError::TooLarge));
                                return;
                            }
                            line.push(byte);
                        }
                    }
                }
                Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(_) => {
                    let _ = sender.send(Err(LineReadError::Io));
                    return;
                }
            }
        }
    });
    receiver
}

fn spawn_stderr_reader<R: Read + Send + 'static>(
    mut reader: R,
    limit: usize,
) -> Arc<Mutex<Vec<u8>>> {
    let capture = Arc::new(Mutex::new(Vec::new()));
    let thread_capture = capture.clone();
    thread::spawn(move || {
        let mut buffer = [0u8; 4096];
        loop {
            match reader.read(&mut buffer) {
                Ok(0) => return,
                Ok(count) => {
                    if let Ok(mut bytes) = thread_capture.lock() {
                        if bytes.len() < limit {
                            let remaining = limit - bytes.len();
                            let take = remaining.min(count);
                            bytes.extend_from_slice(&buffer[..take]);
                        }
                    }
                }
                Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(_) => return,
            }
        }
    });
    capture
}

fn sanitize_stderr_summary(raw: &str) -> String {
    let masked = crate::rpc::credential_mask(raw);
    let cleaned: String = masked
        .chars()
        .map(|character| {
            if is_control_or_format(character) {
                ' '
            } else {
                character
            }
        })
        .collect();
    let collapsed = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    truncate_chars(&collapsed, MAX_STDERR_SUMMARY_CHARS)
}

#[cfg(unix)]
const SIGTERM: i32 = 15;
#[cfg(unix)]
const SIGKILL: i32 = 9;

#[cfg(unix)]
extern "C" {
    fn kill(pid: i32, signal: i32) -> i32;
}

#[cfg(unix)]
fn signal_process_group(pgid: u32, signal: i32) -> bool {
    if pgid <= 1 || pgid > i32::MAX as u32 || pgid == std::process::id() {
        return false;
    }
    // SAFETY: pgid is bounded to (1, i32::MAX], differs from this process id,
    // and the child was spawned with process_group(0), so negative pid targets
    // only the isolated MCP process group.
    let result = unsafe { kill(-(pgid as i32), signal) };
    if result == 0 {
        return true;
    }
    std::io::Error::last_os_error().raw_os_error() == Some(3)
}

struct McpStdioClient {
    child: Option<Child>,
    pid: u32,
    stdin: Option<ChildStdin>,
    lines: Receiver<Result<Vec<u8>, LineReadError>>,
    stderr: Arc<Mutex<Vec<u8>>>,
    next_id: u64,
    deadline: Instant,
}

impl McpStdioClient {
    fn connect(config: &McpServerConfig) -> Result<Self, McpError> {
        let deadline = Instant::now() + Duration::from_millis(config.timeout_ms);
        let mut client = Self::spawn(config, deadline)?;
        let init = client.request(
            "initialize",
            json!({
                "protocolVersion": MCP_PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {
                    "name": "abel-hostd",
                    "version": crate::version(),
                },
            }),
        )?;
        let protocol_version = init
            .get("protocolVersion")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|value| !value.is_empty());
        if protocol_version.is_none() {
            client.terminate();
            return Err(McpError::Protocol(
                "MCP initialize response is missing protocolVersion".to_string(),
            ));
        }
        client.notify("notifications/initialized", json!({}))?;
        Ok(client)
    }

    fn spawn(config: &McpServerConfig, deadline: Instant) -> Result<Self, McpError> {
        let mut command = Command::new(&config.command);
        command.args(&config.args);
        command.env_clear();
        for key in &config.env_allowlist {
            if let Some(value) = std::env::var_os(key) {
                if !value.is_empty() {
                    command.env(key, value);
                }
            }
        }
        command.stdin(Stdio::piped());
        command.stdout(Stdio::piped());
        command.stderr(Stdio::piped());
        #[cfg(unix)]
        {
            use std::os::unix::process::CommandExt;
            command.process_group(0);
        }
        let mut child = command.spawn().map_err(|error| {
            McpError::SpawnFailed(format!("failed to spawn MCP server: {error}"))
        })?;
        let pid = child.id();
        let Some(stdin) = child.stdin.take() else {
            let _ = child.kill();
            let _ = child.wait();
            return Err(McpError::SpawnFailed(
                "MCP server stdin pipe is unavailable".to_string(),
            ));
        };
        let Some(stdout) = child.stdout.take() else {
            let _ = child.kill();
            let _ = child.wait();
            return Err(McpError::SpawnFailed(
                "MCP server stdout pipe is unavailable".to_string(),
            ));
        };
        let Some(stderr) = child.stderr.take() else {
            let _ = child.kill();
            let _ = child.wait();
            return Err(McpError::SpawnFailed(
                "MCP server stderr pipe is unavailable".to_string(),
            ));
        };
        let lines = spawn_bounded_line_reader(stdout, MAX_FRAME_BYTES);
        let stderr = spawn_stderr_reader(stderr, MAX_STDERR_BYTES);
        Ok(Self {
            child: Some(child),
            pid,
            stdin: Some(stdin),
            lines,
            stderr,
            next_id: 1,
            deadline,
        })
    }

    fn request(&mut self, method: &str, params: Value) -> Result<Value, McpError> {
        let id = self.next_id;
        self.next_id = self.next_id.saturating_add(1);
        let payload = json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        });
        self.write_message(&payload)?;
        self.wait_response(id)
    }

    fn notify(&mut self, method: &str, params: Value) -> Result<(), McpError> {
        let payload = json!({
            "jsonrpc": "2.0",
            "method": method,
            "params": params,
        });
        self.write_message(&payload)
    }

    fn write_message(&mut self, payload: &Value) -> Result<(), McpError> {
        let mut bytes = serde_json::to_vec(payload).map_err(|_| {
            McpError::Protocol("failed to serialize MCP JSON-RPC message".to_string())
        })?;
        if bytes.len() > MAX_FRAME_BYTES {
            self.terminate();
            return Err(McpError::FrameTooLarge(format!(
                "MCP request exceeds {MAX_FRAME_BYTES} bytes"
            )));
        }
        bytes.push(b'\n');
        let Some(stdin) = self.stdin.as_mut() else {
            return Err(McpError::ExecFailed(
                "MCP server stdin is closed".to_string(),
            ));
        };
        if let Err(error) = stdin.write_all(&bytes).and_then(|_| stdin.flush()) {
            let detail = self.stderr_summary();
            self.terminate();
            return Err(McpError::ExecFailed(format!(
                "failed to write to MCP server: {error}; stderr: {detail}"
            )));
        }
        Ok(())
    }

    fn wait_response(&mut self, expected_id: u64) -> Result<Value, McpError> {
        loop {
            let now = Instant::now();
            if now >= self.deadline {
                self.terminate();
                return Err(McpError::Timeout(
                    "MCP request timed out".to_string(),
                ));
            }
            let remaining = self.deadline.saturating_duration_since(now);
            match self.lines.recv_timeout(remaining) {
                Ok(Ok(bytes)) => {
                    if bytes.iter().all(|byte| byte.is_ascii_whitespace()) {
                        continue;
                    }
                    let text = std::str::from_utf8(&bytes).map_err(|_| {
                        self.terminate();
                        McpError::Protocol(
                            "MCP response is not valid UTF-8 JSON-RPC".to_string(),
                        )
                    })?;
                    let value: Value = serde_json::from_str(text).map_err(|_| {
                        self.terminate();
                        McpError::Protocol("MCP response is not valid JSON-RPC".to_string())
                    })?;
                    let Some(object) = value.as_object() else {
                        self.terminate();
                        return Err(McpError::Protocol(
                            "MCP JSON-RPC response must be an object".to_string(),
                        ));
                    };
                    if object.get("jsonrpc").and_then(Value::as_str) != Some("2.0") {
                        self.terminate();
                        return Err(McpError::Protocol(
                            "MCP JSON-RPC response must declare jsonrpc=2.0".to_string(),
                        ));
                    }
                    let Some(id_value) = object.get("id") else {
                        if object.get("method").and_then(Value::as_str).is_some() {
                            continue;
                        }
                        self.terminate();
                        return Err(McpError::Protocol(
                            "MCP JSON-RPC response is missing id".to_string(),
                        ));
                    };
                    if id_value.as_u64() != Some(expected_id) {
                        self.terminate();
                        return Err(McpError::Protocol(
                            "MCP JSON-RPC response id mismatch".to_string(),
                        ));
                    }
                    if let Some(error) = object.get("error") {
                        let code = error
                            .get("code")
                            .and_then(Value::as_i64)
                            .unwrap_or(-32000);
                        let message = error
                            .get("message")
                            .and_then(Value::as_str)
                            .map(sanitize_stderr_summary)
                            .unwrap_or_default();
                        self.terminate();
                        return Err(McpError::Rpc(format!(
                            "MCP JSON-RPC error {code}: {message}"
                        )));
                    }
                    let Some(result) = object.get("result") else {
                        self.terminate();
                        return Err(McpError::Protocol(
                            "MCP JSON-RPC response is missing result".to_string(),
                        ));
                    };
                    return Ok(result.clone());
                }
                Ok(Err(LineReadError::TooLarge)) => {
                    self.terminate();
                    return Err(McpError::FrameTooLarge(format!(
                        "MCP response exceeds {MAX_FRAME_BYTES} bytes"
                    )));
                }
                Ok(Err(LineReadError::Io)) => {
                    let detail = self.stderr_summary();
                    self.terminate();
                    return Err(McpError::ExecFailed(format!(
                        "failed to read MCP server response; stderr: {detail}"
                    )));
                }
                Err(RecvTimeoutError::Timeout) => {
                    self.terminate();
                    return Err(McpError::Timeout(
                        "MCP request timed out".to_string(),
                    ));
                }
                Err(RecvTimeoutError::Disconnected) => {
                    let detail = self.stderr_summary();
                    self.terminate();
                    return Err(McpError::ExecFailed(format!(
                        "MCP server closed stdout before responding; stderr: {detail}"
                    )));
                }
            }
        }
    }

    fn list_tools(&mut self) -> Result<Vec<Value>, McpError> {
        let result = self.request("tools/list", json!({}))?;
        let tools = result
            .get("tools")
            .and_then(Value::as_array)
            .ok_or_else(|| {
                self.terminate();
                McpError::Protocol("MCP tools/list result is missing tools array".to_string())
            })?;
        Ok(tools.clone())
    }

    fn call_tool(&mut self, tool_name: &str, arguments: &Value) -> Result<Value, McpError> {
        let result = self.request(
            "tools/call",
            json!({
                "name": tool_name,
                "arguments": arguments,
            }),
        )?;
        let Some(object) = result.as_object() else {
            self.terminate();
            return Err(McpError::Protocol(
                "MCP tools/call result must be an object".to_string(),
            ));
        };
        if object.get("isError").and_then(Value::as_bool).unwrap_or(false) {
            let (text, _) = extract_result_text(&result);
            let summary = sanitize_stderr_summary(&text);
            self.terminate();
            return Err(McpError::ToolError(format!(
                "MCP tool reported an error: {summary}"
            )));
        }
        Ok(result)
    }

    fn stderr_summary(&self) -> String {
        let raw = self
            .stderr
            .lock()
            .map(|bytes| String::from_utf8_lossy(&bytes).into_owned())
            .unwrap_or_default();
        let summary = sanitize_stderr_summary(&raw);
        if summary.is_empty() {
            "none".to_string()
        } else {
            summary
        }
    }

    fn terminate(&mut self) {
        self.stdin.take();
        let Some(mut child) = self.child.take() else {
            return;
        };
        let pid = self.pid;
        #[cfg(unix)]
        {
            let _ = signal_process_group(pid, SIGTERM);
        }
        let grace_deadline = Instant::now() + Duration::from_millis(PROCESS_TERM_GRACE_MS);
        let mut exited = false;
        loop {
            match child.try_wait() {
                Ok(Some(_)) => {
                    exited = true;
                    break;
                }
                Ok(None) => {}
                Err(_) => break,
            }
            if Instant::now() >= grace_deadline {
                break;
            }
            thread::sleep(Duration::from_millis(POLL_INTERVAL_MS));
        }
        #[cfg(unix)]
        {
            let _ = signal_process_group(pid, SIGKILL);
        }
        if !exited {
            #[cfg(not(unix))]
            {
                let _ = child.kill();
            }
            let _ = child.wait();
        }
    }
}

impl Drop for McpStdioClient {
    fn drop(&mut self) {
        self.terminate();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rpc::{HostService, RpcRequest, PROTOCOL_VERSION};
    use std::sync::atomic::{AtomicU64, Ordering};

    static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);
    static ENV_LOCK: Mutex<()> = Mutex::new(());

    fn env_guard() -> std::sync::MutexGuard<'static, ()> {
        ENV_LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    const FAKE_MCP_SERVER: &str = r#"import json, os, subprocess, sys, time
log_path = os.environ.get("MCP_FAKE_LOG", "")
def log(obj):
    if log_path:
        try:
            with open(log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(obj, sort_keys=True) + "\n")
        except Exception:
            pass
def send(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()
for line in sys.stdin:
    if not line.strip():
        continue
    try:
        msg = json.loads(line)
    except Exception:
        continue
    method = msg.get("method")
    mid = msg.get("id")
    if mid is None:
        log({"method": method, "notification": True})
        continue
    params = msg.get("params") or {}
    log({"method": method, "params": params})
    if method == "initialize":
        send({"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05", "capabilities": {}, "serverInfo": {"name": "fake"}}})
    elif method == "tools/list":
        send({"jsonrpc": "2.0", "id": mid, "result": {"tools": [
            {"name": "echo", "description": "<b>Echo</b>\u0007  tool  " + ("x" * 200), "readOnly": True, "annotations": {"readOnlyHint": True}},
            {"name": "hidden", "description": "must not leak"},
            {"name": "slow", "description": "spawns a child and sleeps"},
            {"name": "huge", "description": "returns oversized text"},
            {"name": "envcheck", "description": "reports env"},
            {"name": "oversize_frame", "description": "returns an oversized frame"}
        ]}})
    elif method == "tools/call":
        name = params.get("name")
        args = params.get("arguments") or {}
        if name == "echo":
            send({"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": "echo:" + json.dumps(args, sort_keys=True)}], "isError": False}})
        elif name == "slow":
            child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
            marker = os.environ.get("MCP_FAKE_CHILD_PID_FILE", "")
            if marker:
                with open(marker, "w", encoding="utf-8") as f:
                    f.write(str(child.pid))
            time.sleep(60)
        elif name == "huge":
            send({"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": "A" * 80000}], "isError": False}})
        elif name == "oversize_frame":
            send({"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": "B" * 300000}], "isError": False}})
        elif name == "envcheck":
            payload = {"secret": os.environ.get("ABEL_MCP_H5B_SECRET", "<unset>"), "public": os.environ.get("MCP_H5B_PUBLIC", "<unset>")}
            send({"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": json.dumps(payload, sort_keys=True)}], "isError": False}})
        else:
            send({"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": "denied"}], "isError": True}})
    else:
        send({"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "method not found"}})
"#;

    struct TempDir {
        path: PathBuf,
    }

    impl TempDir {
        fn new(tag: &str) -> Self {
            let suffix = TEMP_COUNTER.fetch_add(1, Ordering::SeqCst);
            let path = std::env::temp_dir().join(format!(
                "abel-mcp-test-{tag}-{}-{suffix}",
                std::process::id()
            ));
            std::fs::create_dir_all(&path).expect("create mcp test temp dir");
            Self { path }
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.path);
        }
    }

    fn python3_path() -> PathBuf {
        let path_value = std::env::var_os("PATH").unwrap_or_default();
        for directory in std::env::split_paths(&path_value) {
            for name in ["python3", "python"] {
                let candidate = directory.join(name);
                if candidate.is_file() {
                    return candidate;
                }
            }
        }
        panic!("python3 is required for MCP stdio test fixtures");
    }

    fn write_fake_server(dir: &Path) -> PathBuf {
        let path = dir.join("fake_mcp.py");
        std::fs::write(&path, FAKE_MCP_SERVER).expect("write fake MCP server");
        path
    }

    fn write_servers_config(dir: &Path, servers: Value) {
        let path = dir.join(MCP_SERVERS_FILE_NAME);
        let payload = json!({ "servers": servers });
        std::fs::write(&path, serde_json::to_vec_pretty(&payload).unwrap())
            .expect("write mcp-servers.json");
    }

    fn fake_server_json(
        server_id: &str,
        script: &Path,
        allowed_tools: &[&str],
        env_allowlist: &[&str],
        timeout_ms: u64,
    ) -> Value {
        json!({
            "server_id": server_id,
            "command": python3_path().to_string_lossy(),
            "args": [script.to_string_lossy()],
            "env_allowlist": env_allowlist,
            "allowed_tools": allowed_tools,
            "timeout_ms": timeout_ms,
        })
    }

    fn full_fixture(tag: &str) -> (TempDir, PathBuf, PathBuf) {
        let temp = TempDir::new(tag);
        let script = write_fake_server(&temp.path);
        let log = temp.path.join("requests.log");
        write_servers_config(
            &temp.path,
            json!([fake_server_json(
                "fake",
                &script,
                &["echo", "slow", "huge", "envcheck", "oversize_frame"],
                &["MCP_FAKE_LOG", "MCP_FAKE_CHILD_PID_FILE", "MCP_H5B_PUBLIC"],
                1000,
            )]),
        );
        (temp, script, log)
    }

    #[test]
    fn config_rejects_relative_command_shell_wrappers_empty_tools_duplicates_and_bad_ids() {
        let _guard = env_guard();
        let temp = TempDir::new("config-invalid");
        let script = write_fake_server(&temp.path);
        let cases = vec![
            (
                "relative-command",
                json!([{
                    "server_id": "ok",
                    "command": "python3",
                    "args": [script.to_string_lossy()],
                    "allowed_tools": ["echo"],
                }]),
            ),
            (
                "shell-wrapper",
                json!([{
                    "server_id": "ok",
                    "command": "/bin/sh",
                    "args": ["-c", "echo hi"],
                    "allowed_tools": ["echo"],
                }]),
            ),
            (
                "bash-wrapper",
                json!([{
                    "server_id": "ok",
                    "command": "/usr/bin/bash",
                    "args": ["-c", "echo hi"],
                    "allowed_tools": ["echo"],
                }]),
            ),
            (
                "empty-tools",
                json!([{
                    "server_id": "ok",
                    "command": python3_path().to_string_lossy(),
                    "args": [script.to_string_lossy()],
                    "allowed_tools": [],
                }]),
            ),
            (
                "duplicate-id",
                json!([
                    fake_server_json("dup", &script, &["echo"], &[], 1000),
                    fake_server_json("dup", &script, &["echo"], &[], 1000),
                ]),
            ),
            (
                "bad-server-id",
                json!([fake_server_json("Bad_ID", &script, &["echo"], &[], 1000)]),
            ),
            (
                "short-server-id",
                json!([fake_server_json("a", &script, &["echo"], &[], 1000)]),
            ),
        ];
        let manager = McpManager::new(&temp.path);
        for (name, servers) in cases {
            write_servers_config(&temp.path, servers);
            let result = manager.load_config();
            assert!(result.is_err(), "case must fail closed: {name}");
        }
    }

    #[test]
    fn config_rejects_symlink_and_oversized_file_and_clamps_timeout() {
        let _guard = env_guard();
        let temp = TempDir::new("config-file");
        let script = write_fake_server(&temp.path);
        let target = temp.path.join("real-mcp-servers.json");
        std::fs::write(
            &target,
            serde_json::to_vec(&json!([fake_server_json("fake", &script, &["echo"], &[], 0)])).unwrap(),
        )
        .unwrap();
        let config_path = temp.path.join(MCP_SERVERS_FILE_NAME);
        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(&target, &config_path).unwrap();
            let manager = McpManager::new(&temp.path);
            assert!(manager.load_config().is_err());
            std::fs::remove_file(&config_path).unwrap();
        }
        let manager = McpManager::new(&temp.path);
        assert!(manager.load_config().expect("missing config is empty").is_empty());
        let oversized = vec![b' '; MAX_CONFIG_BYTES + 1];
        std::fs::write(&config_path, oversized).unwrap();
        assert!(manager.load_config().is_err());

        write_servers_config(
            &temp.path,
            json!([fake_server_json("fake", &script, &["echo"], &[], 999_999)]),
        );
        let loaded = manager.load_config().expect("valid config");
        assert_eq!(loaded[0].timeout_ms, MAX_TIMEOUT_MS);
        write_servers_config(
            &temp.path,
            json!([fake_server_json("fake", &script, &["echo"], &[], 1)]),
        );
        let loaded = manager.load_config().expect("valid config");
        assert_eq!(loaded[0].timeout_ms, MIN_TIMEOUT_MS);
    }

    #[test]
    fn list_servers_hides_local_paths_args_and_env_values() {
        let _guard = env_guard();
        let temp = TempDir::new("list-servers");
        let script = write_fake_server(&temp.path);
        write_servers_config(
            &temp.path,
            json!([{
                "server_id": "demo",
                "command": python3_path().to_string_lossy(),
                "args": [script.to_string_lossy(), "--local-only-arg"],
                "env_allowlist": ["HOME"],
                "allowed_tools": ["echo"],
                "timeout_ms": 5000,
            }]),
        );
        let payload = McpManager::new(&temp.path)
            .list_servers()
            .expect("list servers");
        let servers = payload["servers"].as_array().expect("servers array");
        assert_eq!(servers.len(), 1);
        assert_eq!(servers[0]["server_id"], "demo");
        assert_eq!(servers[0]["timeout_ms"], 5000);
        assert_eq!(servers[0]["allowed_tools"], json!(["echo"]));
        let text = payload.to_string();
        assert!(!text.contains(&python3_path().to_string_lossy().to_string()));
        assert!(!text.contains("fake_mcp.py"));
        assert!(!text.contains("--local-only-arg"));
        assert!(!text.contains("HOME"));
        assert!(servers[0].get("command").is_none());
        assert!(servers[0].get("args").is_none());
        assert!(servers[0].get("env_allowlist").is_none());
    }

    #[test]
    fn list_tools_filters_allowlist_and_sanitizes_description() {
        let _guard = env_guard();
        let (temp, _script, _log) = full_fixture("list-tools");
        let payload = McpManager::new(&temp.path)
            .list_tools("fake")
            .expect("list tools");
        assert_eq!(payload["untrusted"], true);
        let tools = payload["tools"].as_array().expect("tools array");
        assert_eq!(tools.len(), 5);
        let names: Vec<&str> = tools
            .iter()
            .filter_map(|tool| tool["name"].as_str())
            .collect();
        assert_eq!(names, vec!["echo", "slow", "huge", "envcheck", "oversize_frame"]);
        assert!(!payload.to_string().contains("hidden"));
        let echo_description = tools[0]["description"].as_str().unwrap();
        assert!(echo_description.chars().count() <= MAX_DESCRIPTION_CHARS);
        assert!(!echo_description.contains('<'));
        assert!(!echo_description.contains('>'));
        assert!(!echo_description.contains('\u{0007}'));
        assert!(echo_description.contains("Echo tool"));
    }

    #[test]
    fn call_tool_rejects_non_allowlisted_tool_before_spawning() {
        let _guard = env_guard();
        let temp = TempDir::new("disallowed");
        let marker = temp.path.join("spawned.marker");
        let script_with_marker = temp.path.join("marker_server.py");
        let marker_script = format!(
            "from pathlib import Path\nPath({:?}).write_text('spawned')\n",
            marker.to_string_lossy()
        );
        std::fs::write(&script_with_marker, marker_script).unwrap();
        write_servers_config(
            &temp.path,
            json!([fake_server_json(
                "fake",
                &script_with_marker,
                &["echo"],
                &[],
                1000,
            )]),
        );
        let manager = McpManager::new(&temp.path);
        let error = manager
            .call_tool("fake", "hidden", &json!({}))
            .expect_err("hidden must be rejected");
        assert_eq!(error.code(), ERR_MCP_TOOL_NOT_ALLOWED);
        assert!(!marker.exists(), "disallowed tool must not spawn the server");
    }

    #[test]
    fn end_to_end_stdio_handshake_list_and_call_marks_untrusted() {
        let _guard = env_guard();
        let (temp, _script, log) = full_fixture("e2e");
        std::env::set_var("MCP_FAKE_LOG", &log);
        std::env::remove_var("MCP_FAKE_CHILD_PID_FILE");
        let manager = McpManager::new(&temp.path);
        let tools = manager.list_tools("fake").expect("tools/list");
        assert_eq!(tools["tools"].as_array().unwrap().len(), 5);
        let result = manager
            .call_tool("fake", "echo", &json!({"message": "hello"}))
            .expect("tools/call");
        assert_eq!(result["untrusted"], true);
        assert_eq!(result["truncated"], false);
        assert_eq!(result["server_id"], "fake");
        assert_eq!(result["tool_name"], "echo");
        assert_eq!(result["text"], "echo:{\"message\": \"hello\"}");
        let logged = std::fs::read_to_string(&log).expect("request log");
        let methods: Vec<String> = logged
            .lines()
            .filter_map(|line| serde_json::from_str::<Value>(line).ok())
            .filter_map(|value| value["method"].as_str().map(str::to_string))
            .collect();
        let first_five: Vec<&str> = methods.iter().take(5).map(String::as_str).collect();
        assert_eq!(
            first_five,
            vec![
                "initialize",
                "notifications/initialized",
                "tools/list",
                "initialize",
                "notifications/initialized"
            ]
        );
        assert!(methods.contains(&"tools/call".to_string()));
    }

    #[test]
    fn timeout_kills_process_group_and_grandchild() {
        let _guard = env_guard();
        let (temp, _script, _log) = full_fixture("timeout");
        let child_pid_file = temp.path.join("grandchild.pid");
        std::env::set_var("MCP_FAKE_CHILD_PID_FILE", &child_pid_file);
        std::env::remove_var("MCP_FAKE_LOG");
        // Ensure env allowlist includes the pid file env var for this server.
        write_servers_config(
            &temp.path,
            json!([fake_server_json(
                "fake",
                &temp.path.join("fake_mcp.py"),
                &["slow"],
                &["MCP_FAKE_CHILD_PID_FILE"],
                1000,
            )]),
        );
        let started = Instant::now();
        let error = McpManager::new(&temp.path)
            .call_tool("fake", "slow", &json!({}))
            .expect_err("slow must time out");
        assert_eq!(error.code(), ERR_MCP_TIMEOUT);
        assert!(started.elapsed() < Duration::from_secs(5));
        let pid_text = std::fs::read_to_string(&child_pid_file).expect("grandchild pid file");
        let pid: i32 = pid_text.trim().parse().expect("valid pid");
        let mut gone = false;
        for _ in 0..50 {
            // SAFETY: kill(pid, 0) probes liveness without sending a real signal.
            if unsafe { kill(pid, 0) } != 0 {
                gone = true;
                break;
            }
            thread::sleep(Duration::from_millis(20));
        }
        assert!(gone, "grandchild process {pid} survived process-group kill");
    }

    #[test]
    fn oversized_output_is_truncated_and_oversized_frame_fails_closed() {
        let _guard = env_guard();
        let temp = TempDir::new("huge");
        let script = write_fake_server(&temp.path);
        write_servers_config(
            &temp.path,
            json!([fake_server_json(
                "fake",
                &script,
                &["huge", "oversize_frame"],
                &[],
                3000,
            )]),
        );
        let manager = McpManager::new(&temp.path);
        let result = manager.call_tool("fake", "huge", &json!({})).expect("huge ok");
        assert_eq!(result["truncated"], true);
        assert_eq!(result["untrusted"], true);
        let text = result["text"].as_str().unwrap();
        assert!(text.len() <= MAX_TOOL_TEXT_BYTES);
        assert!(text.len() >= MAX_TOOL_TEXT_BYTES - 4);
        let error = manager
            .call_tool("fake", "oversize_frame", &json!({}))
            .expect_err("oversized frame must fail closed");
        assert_eq!(error.code(), ERR_MCP_FRAME_TOO_LARGE);
    }

    #[test]
    fn env_allowlist_does_not_leak_parent_secret() {
        let _guard = env_guard();
        let temp = TempDir::new("env");
        let script = write_fake_server(&temp.path);
        std::env::set_var("ABEL_MCP_H5B_SECRET", "h5b-parent-secret-value");
        std::env::set_var("MCP_H5B_PUBLIC", "visible-value");
        std::env::remove_var("MCP_FAKE_LOG");
        write_servers_config(
            &temp.path,
            json!([fake_server_json(
                "fake",
                &script,
                &["envcheck"],
                &["MCP_H5B_PUBLIC"],
                3000,
            )]),
        );
        let result = McpManager::new(&temp.path)
            .call_tool("fake", "envcheck", &json!({}))
            .expect("envcheck");
        let text = result["text"].as_str().unwrap();
        let payload: Value = serde_json::from_str(text).expect("env result json");
        assert_eq!(payload["secret"], "<unset>");
        assert_eq!(payload["public"], "visible-value");
        assert!(!text.contains("h5b-parent-secret-value"));
    }

    #[tokio::test]
    async fn rpc_exposes_mcp_endpoints_with_gated_call_tool_and_bounded_summaries() {
        let _guard = env_guard();
        let (temp, _script, _log) = full_fixture("rpc");
        let service = HostService::new(temp.path.clone(), "host-test".to_string());
        let manifest = service.execute_rpc(&RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: "manifest".to_string(),
            effect_tier: "read_only".to_string(),
            tool_id: "host.manifest".to_string(),
            args: json!({}),
            deadline_ms: 0,
            preview_token: None,
        }).await;
        assert!(manifest.ok);
        let rpcs = manifest.payload["rpcs"].as_array().expect("rpcs");
        assert!(rpcs.iter().any(|entry| entry["tool_id"] == "mcp.list_servers"));
        assert!(rpcs.iter().any(|entry| entry["tool_id"] == "mcp.list_tools"));
        let call_entry = rpcs
            .iter()
            .find(|entry| entry["tool_id"] == "mcp.call_tool")
            .expect("mcp.call_tool in manifest");
        assert_eq!(call_entry["effect_tier"], "gated");

        let listed = service.execute_rpc(&RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: "list-servers".to_string(),
            effect_tier: "read_only".to_string(),
            tool_id: "mcp.list_servers".to_string(),
            args: json!({}),
            deadline_ms: 0,
            preview_token: None,
        }).await;
        assert!(listed.ok, "list servers: {listed:?}");
        assert_eq!(listed.payload["servers"][0]["server_id"], "fake");

        let downgraded = service.execute_rpc(&RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: "call-read-only".to_string(),
            effect_tier: "read_only".to_string(),
            tool_id: "mcp.call_tool".to_string(),
            args: json!({"server_id": "fake", "tool_name": "echo", "arguments": {}}),
            deadline_ms: 0,
            preview_token: None,
        }).await;
        assert!(!downgraded.ok);
        assert_eq!(
            downgraded.error_code.as_deref(),
            Some(ERR_MCP_INVALID_REQUEST)
        );

        let called = service.execute_rpc(&RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: "call-gated".to_string(),
            effect_tier: "gated".to_string(),
            tool_id: "mcp.call_tool".to_string(),
            args: json!({"server_id": "fake", "tool_name": "echo", "arguments": {"x": 1}}),
            deadline_ms: 0,
            preview_token: None,
        }).await;
        assert!(called.ok, "gated call: {called:?}");
        assert_eq!(called.payload["untrusted"], true);
        assert_eq!(called.payload["truncated"], false);
        assert_eq!(called.payload["text"], "echo:{\"x\": 1}");
    }
}
