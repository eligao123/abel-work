//! Length-prefixed JSON frame protocol, host-side safety gate, cancellable
//! tool execution, and the in-flight cancellation registry.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::watch;
#[cfg(feature = "agent-sandbox")]
use tokio::sync::broadcast;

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
const MAX_ARGV_DENY_SAMPLE_BYTES: usize = 64;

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

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ArgvDecision {
    Allow,
    ForceGated(String),
    HardDeny(String),
}

pub fn classify_argv(argv: &[String]) -> ArgvDecision {
    if argv.is_empty() {
        return ArgvDecision::Allow;
    }
    let unwrapped = unwrap_wrapper_prefix(argv);
    if let Some(reason) = hard_deny_decision(&unwrapped, argv) {
        return ArgvDecision::HardDeny(reason);
    }
    if let Some(reason) = force_gated_decision(&unwrapped, argv) {
        return ArgvDecision::ForceGated(reason);
    }
    ArgvDecision::Allow
}

fn normalize_program_name(raw: &str) -> String {
    let trimmed = raw.trim().trim_matches(|ch| ch == '"' || ch == '\'');
    let base = trimmed
        .rsplit(|ch: char| ch == '/' || ch == '\\')
        .next()
        .unwrap_or(trimmed);
    let lower = base.to_ascii_lowercase();
    lower.strip_suffix(".exe").unwrap_or(&lower).to_string()
}

fn is_elevation_program(program: &str) -> bool {
    matches!(program, "sudo" | "su" | "doas" | "pkexec" | "runas")
}

fn is_shell_program(program: &str) -> bool {
    matches!(
        program,
        "sh" | "bash" | "zsh" | "dash" | "fish" | "pwsh" | "powershell" | "cmd"
    )
}

fn is_python_program(program: &str) -> bool {
    if program == "python" {
        return true;
    }
    match program.strip_prefix("python") {
        Some(rest) => {
            !rest.is_empty()
                && rest
                    .chars()
                    .all(|ch| ch.is_ascii_digit() || ch == '.')
        }
        None => false,
    }
}

fn short_flag_cluster_contains(arg: &str, needle: char) -> bool {
    arg.starts_with('-')
        && !arg.starts_with("--")
        && arg.len() > 1
        && arg[1..].chars().all(|ch| ch.is_ascii_alphabetic())
        && arg[1..].chars().any(|ch| ch == needle)
}

fn unwrap_wrapper_prefix(argv: &[String]) -> Vec<String> {
    let mut current = argv.to_vec();
    for _ in 0..4 {
        if current.is_empty() {
            return current;
        }
        let program = normalize_program_name(&current[0]);
        let rest = &current[1..];
        if program == "env" {
            if let Some(expanded) = expand_env_split_string(rest) {
                current = expanded;
                continue;
            }
        }
        let next = match program.as_str() {
            "env" => skip_env_prefix(rest),
            "command" => skip_command_prefix(rest),
            "xargs" => skip_xargs_prefix(rest),
            "nohup" => skip_simple_options(rest),
            "timeout" => skip_timeout_prefix(rest),
            "nice" => skip_nice_prefix(rest),
            "time" => skip_time_prefix(rest),
            "exec" => skip_exec_prefix(rest),
            "stdbuf" => skip_stdbuf_prefix(rest),
            "setsid" => skip_simple_options(rest),
            _ => return current,
        };
        if next >= rest.len() {
            return current;
        }
        current = rest[next..].to_vec();
    }
    current
}

fn expand_env_split_string(rest: &[String]) -> Option<Vec<String>> {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        let command_text = if arg == "-S" || arg == "--split-string" {
            rest.get(index + 1).map(String::as_str)?
        } else if let Some(value) = arg.strip_prefix("--split-string=") {
            value
        } else if arg == "--" {
            return None;
        } else if arg.starts_with('-') || arg.contains('=') {
            index += 1;
            continue;
        } else {
            return None;
        };
        let mut expanded: Vec<String> = command_text
            .split_whitespace()
            .map(str::to_string)
            .collect();
        if expanded.is_empty() {
            return None;
        }
        expanded.extend(rest[index + 1..].iter().cloned());
        return Some(expanded);
    }
    None
}

fn skip_env_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if matches!(arg, "-u" | "--unset" | "-C" | "--chdir") {
            index += 2;
            continue;
        }
        if arg.starts_with("--unset=") || arg.starts_with("--chdir=") {
            index += 1;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        if arg.contains('=') && !arg.starts_with('=') {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn skip_command_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn skip_xargs_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if matches!(
            arg,
            "-I" | "-n" | "-P" | "-L" | "-s" | "-d" | "-E" | "-a" | "--max-args"
                | "--max-procs"
                | "--max-lines"
                | "--max-chars"
                | "--delimiter"
                | "--eof"
                | "--arg-file"
                | "--replace"
                | "--process-slot-var"
        ) {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn skip_simple_options(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn skip_timeout_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            index += 1;
            break;
        }
        if matches!(arg, "-s" | "--signal" | "-k" | "--kill-after") {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        index += 1;
        break;
    }
    index
}

fn skip_nice_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg == "-n" || arg == "--adjustment" {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn skip_time_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if matches!(arg, "-f" | "--format" | "-o" | "--output") {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn skip_exec_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg == "-a" {
            index += 2;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn skip_stdbuf_prefix(rest: &[String]) -> usize {
    let mut index = 0usize;
    while index < rest.len() {
        let arg = rest[index].as_str();
        if arg == "--" {
            return index + 1;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            index += 1;
            continue;
        }
        break;
    }
    index
}

fn token_references_protected_credential(raw: &str) -> bool {
    let lower = raw.to_ascii_lowercase();
    if lower.contains("identity.key")
        || lower.contains("registry.lock.json")
        || lower.contains("authorized_keys")
        || lower.contains("id_rsa")
        || lower.contains("id_ed25519")
        || lower.contains(".ssh")
    {
        return true;
    }
    if lower
        .split(|ch| ch == '/' || ch == '\\')
        .any(|segment| segment == ".abel")
    {
        return true;
    }
    lower.contains(".config/abel-hostd")
        || lower.contains("~/abel-hostd")
        || lower.starts_with("abel-hostd/")
        || lower.contains("/abel-hostd/")
        || lower.contains("\\abel-hostd\\")
}

fn normalize_target_token(raw: &str) -> String {
    let mut value = raw
        .trim()
        .trim_matches(|ch| ch == '"' || ch == '\'' || ch == '`')
        .trim();
    if let Some(rest) = value.strip_prefix(">>") {
        value = rest.trim();
    } else if let Some(rest) = value.strip_prefix('>') {
        value = rest.trim();
    }
    let mut out = value.to_string();
    while out.len() > 1 && out.ends_with('/') {
        out.pop();
    }
    out
}

fn is_root_or_system_target(raw: &str) -> bool {
    let token = normalize_target_token(raw);
    if token == "/" || token.starts_with("/*") {
        return true;
    }
    let lower = token.to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "~" | "$home" | "${home}" | "~/*" | "$home/*" | "${home}/*"
    ) {
        return true;
    }
    for sensitive in ["/etc", "/boot", "/usr", "/var", "/sys", "/proc", "/dev"] {
        if token == sensitive || token.starts_with(&format!("{sensitive}/")) {
            return true;
        }
    }
    false
}

fn is_sensitive_write_path(raw: &str) -> bool {
    let token = normalize_target_token(raw);
    for sensitive in ["/etc", "/boot", "/sys", "/proc"] {
        if token == sensitive || token.starts_with(&format!("{sensitive}/")) {
            return true;
        }
    }
    if token == "/dev" {
        return true;
    }
    if let Some(rest) = token.strip_prefix("/dev/") {
        return !matches!(
            rest,
            "null" | "zero" | "stdout" | "stderr" | "tty" | "random" | "urandom"
        ) && !rest.starts_with("fd/");
    }
    false
}

fn is_sensitive_write_target(raw: &str) -> bool {
    is_sensitive_write_path(raw) || token_references_protected_credential(raw)
}

fn command_operands(args: &[String]) -> Vec<&str> {
    let mut operands = Vec::new();
    let mut options_ended = false;
    for arg in args {
        if options_ended {
            operands.push(arg.as_str());
            continue;
        }
        if arg == "--" {
            options_ended = true;
            continue;
        }
        if arg.starts_with('-') && arg.len() > 1 {
            continue;
        }
        operands.push(arg.as_str());
    }
    operands
}

fn rm_has_recursive_force(args: &[String]) -> bool {
    let mut recursive = false;
    let mut force = false;
    for arg in args {
        if arg == "--" {
            break;
        }
        if arg.starts_with("--") {
            match arg.as_str() {
                "--recursive" => recursive = true,
                "--force" => force = true,
                _ => {}
            }
        } else if arg.starts_with('-') && arg.len() > 1 {
            for ch in arg[1..].chars() {
                match ch {
                    'r' | 'R' => recursive = true,
                    'f' => force = true,
                    _ => {}
                }
            }
        }
    }
    recursive && force
}

fn chmod_is_world_writable(args: &[String]) -> bool {
    let operands = command_operands(args);
    let Some(mode) = operands.first() else {
        return false;
    };
    let lower = mode.to_ascii_lowercase();
    let trimmed = lower.trim_start_matches('0');
    trimmed == "777" || lower.contains("a+rwx") || lower.contains("a=rwx")
}

fn sed_in_place(args: &[String]) -> bool {
    args.iter().any(|arg| {
        let lower = arg.as_str();
        lower == "-i"
            || lower.starts_with("-i")
            || lower.starts_with("--in-place")
            || short_flag_cluster_contains(lower, 'i')
    })
}

fn target_directory_option(args: &[String]) -> Option<String> {
    let mut index = 0usize;
    while index < args.len() {
        let arg = args[index].as_str();
        if arg == "--" {
            break;
        }
        if arg == "-t" || arg == "--target-directory" {
            return args.get(index + 1).cloned();
        }
        if let Some(value) = arg.strip_prefix("--target-directory=") {
            return Some(value.to_string());
        }
        if arg.starts_with("-t") && arg.len() > 2 && !arg.starts_with("--") {
            return Some(arg[2..].to_string());
        }
        index += 1;
    }
    None
}

fn direct_write_sensitive_target(program: &str, args: &[String]) -> Option<String> {
    let operands = command_operands(args);
    let candidate: Option<String> = match program {
        "tee" | "touch" | "truncate" | "unlink" | "shred" | "mkdir" | "rmdir" => operands
            .iter()
            .copied()
            .find(|target| is_sensitive_write_target(target))
            .map(str::to_string),
        "cp" | "mv" | "install" | "ln" => {
            if let Some(dir) = target_directory_option(args) {
                if is_sensitive_write_target(&dir) {
                    Some(dir)
                } else {
                    None
                }
            } else {
                operands
                    .last()
                    .copied()
                    .filter(|target| is_sensitive_write_target(target))
                    .map(str::to_string)
            }
        }
        "sed" if sed_in_place(args) => operands
            .iter()
            .skip(1)
            .copied()
            .find(|target| is_sensitive_write_target(target))
            .map(str::to_string),
        _ => None,
    };
    candidate.map(|_| "sensitive write target".to_string())
}

fn token_is_redirection_operator(token: &str) -> bool {
    let trimmed = token.trim();
    if !trimmed.ends_with('>') {
        return false;
    }
    trimmed
        .chars()
        .all(|ch| ch == '>' || ch.is_ascii_digit() || ch.is_whitespace())
}

fn token_has_sensitive_redirection_target(token: &str) -> bool {
    let mut chars = token.chars().peekable();
    let mut quote: Option<char> = None;
    let mut escaped = false;
    while let Some(ch) = chars.next() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            }
            continue;
        }
        if ch == '\'' || ch == '"' {
            quote = Some(ch);
            continue;
        }
        if ch != '>' {
            continue;
        }
        while matches!(chars.peek(), Some('>')) {
            chars.next();
        }
        while matches!(chars.peek(), Some(next) if next.is_whitespace()) {
            chars.next();
        }
        if matches!(chars.peek(), Some('&')) {
            continue;
        }
        let mut target = String::new();
        match chars.peek().copied() {
            Some(active @ ('\'' | '"')) => {
                chars.next();
                for next in chars.by_ref() {
                    if next == active {
                        break;
                    }
                    target.push(next);
                }
            }
            _ => {
                while let Some(next) = chars.peek().copied() {
                    if next.is_whitespace()
                        || matches!(next, ';' | '|' | '&' | ')' | '(' | '<' | '>')
                    {
                        break;
                    }
                    target.push(next);
                    chars.next();
                }
            }
        }
        let target = target.trim_matches(|ch| ch == '\'' || ch == '"' || ch == '`');
        if !target.is_empty() && is_sensitive_write_target(target) {
            return true;
        }
    }
    false
}

fn redirection_sensitive_in_tokens(tokens: &[String]) -> bool {
    for (index, token) in tokens.iter().enumerate() {
        if token_has_sensitive_redirection_target(token) {
            return true;
        }
        if token_is_redirection_operator(token) {
            if let Some(next) = tokens.get(index + 1) {
                if is_sensitive_write_target(next) {
                    return true;
                }
            }
        }
    }
    false
}

fn shell_script_flag(program: &str, arg: &str) -> bool {
    let lower = arg.to_ascii_lowercase();
    match program {
        "cmd" => lower == "/c" || lower == "/k",
        "powershell" | "pwsh" => {
            lower == "-command"
                || lower == "-c"
                || lower.starts_with("-command")
                || lower.starts_with("-encodedcommand")
                || lower == "-ec"
                || lower == "-e"
        }
        _ => {
            lower == "-c"
                || lower == "-lc"
                || lower == "--command"
                || short_flag_cluster_contains(arg, 'c')
        }
    }
}

fn python_script_flag(arg: &str) -> bool {
    arg.eq_ignore_ascii_case("-c") || short_flag_cluster_contains(arg, 'c')
}

fn node_script_flag(arg: &str) -> bool {
    matches!(arg, "-e" | "--eval" | "-p" | "--print")
}

fn perl_script_flag(arg: &str) -> bool {
    arg == "-e"
        || arg == "-E"
        || short_flag_cluster_contains(arg, 'e')
        || short_flag_cluster_contains(arg, 'E')
}

fn ruby_script_flag(arg: &str) -> bool {
    arg == "-e" || short_flag_cluster_contains(arg, 'e')
}

fn php_script_flag(arg: &str) -> bool {
    arg == "-r" || short_flag_cluster_contains(arg, 'r')
}

fn is_awk_system_arg(arg: &str) -> bool {
    let lower = arg.to_ascii_lowercase();
    lower.contains("system(") || lower.contains("system (")
}

fn collect_scripts_after_flag<F: Fn(&str) -> bool>(
    args: &[String],
    is_flag: F,
) -> Vec<String> {
    let mut scripts = Vec::new();
    let mut index = 0usize;
    while index < args.len() {
        if is_flag(&args[index]) {
            if let Some(script) = args.get(index + 1) {
                scripts.push(script.clone());
            }
            index += 2;
        } else {
            index += 1;
        }
    }
    scripts
}

fn inline_scripts_for(argv: &[String]) -> Vec<String> {
    let Some(first) = argv.first() else {
        return Vec::new();
    };
    let program = normalize_program_name(first);
    let args = &argv[1..];
    if is_shell_program(&program) {
        return collect_scripts_after_flag(args, |arg| shell_script_flag(&program, arg));
    }
    if is_python_program(&program) {
        return collect_scripts_after_flag(args, python_script_flag);
    }
    match program.as_str() {
        "node" => collect_scripts_after_flag(args, node_script_flag),
        "perl" => collect_scripts_after_flag(args, perl_script_flag),
        "ruby" => collect_scripts_after_flag(args, ruby_script_flag),
        "php" => collect_scripts_after_flag(args, php_script_flag),
        "awk" | "gawk" | "mawk" => args
            .iter()
            .filter(|arg| is_awk_system_arg(arg))
            .cloned()
            .collect(),
        _ => Vec::new(),
    }
}

fn contains_command_word(haystack: &str, word: &str) -> bool {
    let bytes = haystack.as_bytes();
    let mut index = 0usize;
    while index < haystack.len() {
        let Some(offset) = haystack[index..].find(word) else {
            return false;
        };
        let start = index + offset;
        let end = start + word.len();
        let before_ok = start == 0 || !is_command_word_byte(bytes[start - 1]);
        let after_ok = end >= bytes.len() || !is_command_word_byte(bytes[end]);
        if before_ok && after_ok {
            return true;
        }
        index = end;
    }
    false
}

fn is_command_word_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-'
}

fn script_references_protected_credential(lower: &str) -> bool {
    lower.contains("identity.key")
        || lower.contains("registry.lock.json")
        || lower.contains("authorized_keys")
        || lower.contains("id_rsa")
        || lower.contains("id_ed25519")
        || lower.contains(".ssh")
        || lower.split(|ch| ch == '/' || ch == '\\').any(|segment| segment == ".abel")
        || lower.contains(".config/abel-hostd")
        || lower.contains("~/abel-hostd")
        || lower.starts_with("abel-hostd/")
        || lower.contains("/abel-hostd/")
}

fn split_shell_segments(script: &str) -> Vec<&str> {
    let mut segments = Vec::new();
    let mut start = 0usize;
    let mut quote: Option<char> = None;
    let mut escaped = false;
    let mut chars = script.char_indices().peekable();
    while let Some((index, ch)) = chars.next() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            }
            continue;
        }
        if ch == '\'' || ch == '"' {
            quote = Some(ch);
            continue;
        }
        let separator_len = if ch == ';' || ch == '\n' || ch == '\r' || ch == '|' {
            if ch == '|' && matches!(chars.peek(), Some((_, '|'))) {
                chars.next();
                2
            } else {
                1
            }
        } else if ch == '&' && matches!(chars.peek(), Some((_, '&'))) {
            chars.next();
            2
        } else {
            0
        };
        if separator_len > 0 {
            segments.push(&script[start..index]);
            start = index + separator_len;
        }
    }
    segments.push(&script[start..]);
    segments
        .into_iter()
        .filter(|segment| !segment.trim().is_empty())
        .collect()
}

fn tokenize_shell_segment(segment: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    let mut quote: Option<char> = None;
    let mut escaped = false;
    for ch in segment.chars() {
        if escaped {
            current.push(ch);
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        if let Some(active) = quote {
            if ch == active {
                quote = None;
            } else {
                current.push(ch);
            }
            continue;
        }
        if ch == '\'' || ch == '"' {
            quote = Some(ch);
            continue;
        }
        if ch.is_whitespace() {
            if !current.is_empty() {
                tokens.push(std::mem::take(&mut current));
            }
            continue;
        }
        current.push(ch);
    }
    if !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

fn scan_inline_script_hard_deny(script: &str) -> Option<String> {
    let lower = script.to_ascii_lowercase();
    for word in ["sudo", "su", "doas", "pkexec", "runas"] {
        if contains_command_word(&lower, word) {
            return Some(format!("inline elevation tool {word}"));
        }
    }
    if script_references_protected_credential(&lower) {
        return Some("inline protected credential path".to_string());
    }
    if token_has_sensitive_redirection_target(script) {
        return Some("inline sensitive redirection".to_string());
    }
    for segment in split_shell_segments(script) {
        let tokens = tokenize_shell_segment(segment);
        if tokens.is_empty() {
            continue;
        }
        let unwrapped = unwrap_wrapper_prefix(&tokens);
        if unwrapped.is_empty() {
            continue;
        }
        let program = normalize_program_name(&unwrapped[0]);
        let args = &unwrapped[1..];
        if is_elevation_program(&program) {
            return Some(format!("inline elevation tool {program}"));
        }
        if matches!(program.as_str(), "shutdown" | "reboot" | "poweroff" | "halt")
            || program.starts_with("mkfs")
        {
            return Some(format!("inline system control tool {program}"));
        }
        if program == "dd"
            && args
                .iter()
                .any(|arg| arg.to_ascii_lowercase().starts_with("of=/dev/"))
        {
            return Some("inline dd device write".to_string());
        }
        if program == "rm"
            && rm_has_recursive_force(args)
            && command_operands(args)
                .iter()
                .any(|target| is_root_or_system_target(target))
        {
            return Some("inline destructive recursive rm".to_string());
        }
        if program == "chmod"
            && chmod_is_world_writable(args)
            && command_operands(args)
                .iter()
                .skip(1)
                .any(|target| is_root_or_system_target(target))
        {
            return Some("inline world-writable chmod on sensitive path".to_string());
        }
        if let Some(reason) = direct_write_sensitive_target(&program, args) {
            return Some(format!("inline {reason}"));
        }
    }
    None
}

fn hard_deny_decision(unwrapped: &[String], original: &[String]) -> Option<String> {
    for token in original.iter().skip(1).chain(unwrapped.iter().skip(1)) {
        if token_references_protected_credential(token) {
            return Some("protected credential path".to_string());
        }
    }
    if redirection_sensitive_in_tokens(&original[1..])
        || redirection_sensitive_in_tokens(&unwrapped[1..])
    {
        return Some("sensitive redirection target".to_string());
    }
    let Some(first) = unwrapped.first() else {
        return None;
    };
    let program = normalize_program_name(first);
    let args = &unwrapped[1..];
    if is_elevation_program(&program) {
        return Some(format!("elevation tool {program}"));
    }
    if matches!(program.as_str(), "shutdown" | "reboot" | "poweroff" | "halt")
        || program.starts_with("mkfs")
    {
        return Some(format!("system control tool {program}"));
    }
    if program == "dd" {
        for arg in args {
            let lower = arg.to_ascii_lowercase();
            if lower.starts_with("of=/dev/") {
                return Some("dd device write".to_string());
            }
            if lower.starts_with("of=") && is_sensitive_write_path(&arg[3..]) {
                return Some("dd sensitive target".to_string());
            }
        }
    }
    if program == "rm"
        && rm_has_recursive_force(args)
        && command_operands(args)
            .iter()
            .any(|target| is_root_or_system_target(target))
    {
        return Some("destructive recursive rm".to_string());
    }
    if program == "chmod"
        && chmod_is_world_writable(args)
        && command_operands(args)
            .iter()
            .skip(1)
            .any(|target| is_root_or_system_target(target))
    {
        return Some("world-writable chmod on sensitive path".to_string());
    }
    if let Some(reason) = direct_write_sensitive_target(&program, args) {
        return Some(reason);
    }
    for script in inline_scripts_for(unwrapped) {
        if let Some(reason) = scan_inline_script_hard_deny(&script) {
            return Some(reason);
        }
    }
    None
}

fn contains_unescaped_shell_operator(arg: &str) -> bool {
    let mut escaped = false;
    let mut chars = arg.chars().peekable();
    while let Some(ch) = chars.next() {
        if escaped {
            escaped = false;
            continue;
        }
        if ch == '\\' {
            escaped = true;
            continue;
        }
        match ch {
            '|' | ';' | '>' | '<' | '&' | '`' | '\n' | '\r' => return true,
            '$' if matches!(chars.peek(), Some('(')) => return true,
            _ => {}
        }
    }
    false
}

fn git_subcommand(args: &[String]) -> Option<String> {
    let mut index = 0usize;
    while index < args.len() {
        let arg = args[index].as_str();
        if arg == "--" {
            index += 1;
            continue;
        }
        if arg.starts_with('-') {
            if matches!(
                arg,
                "-C" | "-c"
                    | "--git-dir"
                    | "--work-tree"
                    | "--namespace"
                    | "--exec-path"
                    | "--super-prefix"
                    | "--config-env"
            ) {
                index += 2;
                continue;
            }
            index += 1;
            continue;
        }
        return Some(arg.to_ascii_lowercase());
    }
    None
}

fn force_gated_decision(unwrapped: &[String], original: &[String]) -> Option<String> {
    let Some(first) = unwrapped.first() else {
        return None;
    };
    let program = normalize_program_name(first);
    let args = &unwrapped[1..];
    if is_shell_program(&program) {
        return Some(format!("shell execution {program}"));
    }
    if is_python_program(&program) && args.iter().any(|arg| python_script_flag(arg)) {
        return Some("inline python execution".to_string());
    }
    match program.as_str() {
        "node" if args.iter().any(|arg| node_script_flag(arg)) => {
            return Some("inline node execution".to_string());
        }
        "perl" if args.iter().any(|arg| perl_script_flag(arg)) => {
            return Some("inline perl execution".to_string());
        }
        "ruby" if args.iter().any(|arg| ruby_script_flag(arg)) => {
            return Some("inline ruby execution".to_string());
        }
        "php" if args.iter().any(|arg| php_script_flag(arg)) => {
            return Some("inline php execution".to_string());
        }
        "awk" | "gawk" | "mawk" if args.iter().any(|arg| is_awk_system_arg(arg)) => {
            return Some("awk system() execution".to_string());
        }
        "sed" if sed_in_place(args) => {
            return Some("sed in-place edit".to_string());
        }
        "git" if git_subcommand(args).as_deref() == Some("push") => {
            return Some("git push".to_string());
        }
        "curl" | "wget" | "scp" | "rsync" | "ssh" | "nc" | "ncat" | "docker"
        | "systemctl" | "sftp" | "ftp" | "telnet" | "socat" => {
            return Some(format!("high-risk external or write tool {program}"));
        }
        _ => {}
    }
    if original
        .iter()
        .any(|arg| contains_unescaped_shell_operator(arg))
        || unwrapped
            .iter()
            .any(|arg| contains_unescaped_shell_operator(arg))
    {
        return Some("shell operator in arguments".to_string());
    }
    if program == "rm" && rm_has_recursive_force(args) {
        return Some("recursive forced rm".to_string());
    }
    if program == "chmod" && chmod_is_world_writable(args) {
        return Some("world-writable chmod".to_string());
    }
    None
}

pub(crate) fn credential_mask(sample: &str) -> String {
    const KEYWORDS: [&str; 6] = ["authorization", "password", "secret", "bearer", "token", "key"];
    let bytes = sample.as_bytes();
    let mut masked = String::with_capacity(sample.len());
    let mut index = 0usize;
    while index < bytes.len() {
        if let Some(end) = match_sk_token(bytes, index) {
            masked.push_str("sk-<redacted>");
            index = end;
            continue;
        }
        if let Some((end, value_start)) = match_sensitive_assignment(sample, index, &KEYWORDS) {
            masked.push_str(&sample[index..value_start]);
            masked.push_str("<redacted>");
            index = end;
            continue;
        }
        match sample[index..].chars().next() {
            Some(ch) => {
                masked.push(ch);
                index += ch.len_utf8();
            }
            None => break,
        }
    }
    masked
}

fn match_sk_token(bytes: &[u8], index: usize) -> Option<usize> {
    if index + 3 > bytes.len() || !bytes[index..index + 3].eq_ignore_ascii_case(b"sk-") {
        return None;
    }
    if index > 0 && bytes[index - 1].is_ascii_alphanumeric() {
        return None;
    }
    let mut end = index + 3;
    while end < bytes.len()
        && (bytes[end].is_ascii_alphanumeric() || bytes[end] == b'_' || bytes[end] == b'-')
    {
        end += 1;
    }
    if end.saturating_sub(index + 3) >= 8 {
        Some(end)
    } else {
        None
    }
}

fn match_sensitive_assignment(
    sample: &str,
    index: usize,
    keywords: &[&str],
) -> Option<(usize, usize)> {
    let bytes = sample.as_bytes();
    for keyword in keywords {
        let keyword_end = index + keyword.len();
        if keyword_end > bytes.len()
            || !bytes[index..keyword_end].eq_ignore_ascii_case(keyword.as_bytes())
        {
            continue;
        }
        if index > 0 && bytes[index - 1].is_ascii_alphanumeric() {
            continue;
        }
        if keyword_end < bytes.len() && bytes[keyword_end].is_ascii_alphanumeric() {
            continue;
        }
        let mut separator = keyword_end;
        while separator < bytes.len() && (bytes[separator] == b' ' || bytes[separator] == b'\t') {
            separator += 1;
        }
        if separator >= bytes.len() || (bytes[separator] != b'=' && bytes[separator] != b':') {
            continue;
        }
        let mut value_start = separator + 1;
        while value_start < bytes.len() && bytes[value_start].is_ascii_whitespace() {
            value_start += 1;
        }
        if value_start >= bytes.len() {
            continue;
        }
        let mut value_end = value_start;
        while value_end < bytes.len() && !bytes[value_end].is_ascii_whitespace() {
            value_end += 1;
        }
        if keyword.eq_ignore_ascii_case("authorization")
            && value_end.saturating_sub(value_start) == 6
            && bytes[value_start..value_end].eq_ignore_ascii_case(b"bearer")
        {
            let mut next_start = value_end;
            while next_start < bytes.len() && bytes[next_start].is_ascii_whitespace() {
                next_start += 1;
            }
            if next_start < bytes.len() {
                let mut next_end = next_start;
                while next_end < bytes.len() && !bytes[next_end].is_ascii_whitespace() {
                    next_end += 1;
                }
                value_end = next_end;
            }
        }
        return Some((value_end, value_start));
    }
    None
}

fn cleaned_argv_deny_sample(argv: &[String]) -> String {
    let joined = argv.join(" ");
    let cleaned: String = joined
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect();
    cleaned.trim().to_string()
}

fn truncate_utf8_sample(sample: &str) -> String {
    let mut end = sample.len().min(MAX_ARGV_DENY_SAMPLE_BYTES);
    while end > 0 && !sample.is_char_boundary(end) {
        end -= 1;
    }
    sample[..end].to_string()
}

#[cfg(test)]
fn argv_deny_sample(argv: &[String]) -> String {
    let cleaned = cleaned_argv_deny_sample(argv);
    truncate_utf8_sample(&cleaned)
}

fn masked_argv_deny_sample(argv: &[String]) -> String {
    let cleaned = cleaned_argv_deny_sample(argv);
    let masked = credential_mask(&cleaned);
    truncate_utf8_sample(&masked)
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

fn execute_ext_result(
    request_id: &str,
    result: Result<Value, ExtError>,
) -> RpcResponse {
    match result {
        Ok(payload) => RpcResponse::ok(request_id, payload),
        Err(error) => ext_error_response(request_id, &error),
    }
}

fn execute_mcp_result(request_id: &str, result: Result<Value, McpError>) -> RpcResponse {
    match result {
        Ok(payload) => RpcResponse::ok(request_id, payload),
        Err(error) => RpcResponse::error(request_id, "ERROR", error.code(), error.message()),
    }
}

fn ext_error_response(request_id: &str, error: &ExtError) -> RpcResponse {
    let code = match error {
        ExtError::NotFound(_) => ERR_EXT_NOT_FOUND,
        ExtError::Invalid(_) => ERR_EXT_INVALID,
        ExtError::IntegrityFailed(_) => ERR_EXT_INTEGRITY_FAILED,
        ExtError::ExecFailed(_) => ERR_EXT_EXEC_FAILED,
        ExtError::PreviewRequired(_) => ERR_PREVIEW_TOKEN_REQUIRED,
        ExtError::PreviewMismatch(_) => ERR_PREVIEW_MISMATCH,
    };
    RpcResponse::error(request_id, "ERROR", code, error.message())
}

#[cfg(feature = "agent-sandbox")]
pub type WorkspaceRevProvider =
    Arc<dyn Fn() -> Result<String, SandboxError> + Send + Sync>;

#[cfg(feature = "agent-sandbox")]
#[derive(Clone)]
pub(crate) enum ApprovalEvent {
    Pending {
        record: ApprovalRecord,
    },
    Resolved {
        approval_id: String,
        state: String,
        readback_evidence_sha256: Option<String>,
        updated_ms: i64,
    },
}

#[cfg(feature = "agent-sandbox")]
impl ApprovalEvent {
    pub(crate) fn into_payload(self) -> Value {
        match self {
            ApprovalEvent::Pending { record } => approval_pending_payload(&record),
            ApprovalEvent::Resolved {
                approval_id,
                state,
                readback_evidence_sha256,
                updated_ms,
            } => approval_resolved_payload(
                &approval_id,
                &state,
                readback_evidence_sha256.as_deref(),
                updated_ms,
            ),
        }
    }
}

#[cfg(feature = "agent-sandbox")]
pub(crate) struct ApprovalBus {
    ledger: Arc<ApprovalLedger>,
    events_tx: broadcast::Sender<ApprovalEvent>,
    workspace_rev_provider: Option<WorkspaceRevProvider>,
}

#[cfg(feature = "agent-sandbox")]
impl ApprovalBus {
    pub(crate) fn new(
        ledger: Arc<ApprovalLedger>,
        workspace_rev_provider: Option<WorkspaceRevProvider>,
    ) -> Self {
        let (events_tx, _) = broadcast::channel(256);
        Self {
            ledger,
            events_tx,
            workspace_rev_provider,
        }
    }

    pub(crate) fn ledger(&self) -> &Arc<ApprovalLedger> {
        &self.ledger
    }

    pub(crate) fn subscribe(&self) -> broadcast::Receiver<ApprovalEvent> {
        self.events_tx.subscribe()
    }

    pub(crate) fn broadcast_pending(&self, record: &ApprovalRecord) {
        let _ = self.events_tx.send(ApprovalEvent::Pending {
            record: record.clone(),
        });
    }

    pub(crate) fn broadcast_resolved(&self, record: &ApprovalRecord) {
        let _ = self.events_tx.send(ApprovalEvent::Resolved {
            approval_id: record.approval_id.clone(),
            state: record.state.clone(),
            readback_evidence_sha256: record.readback_evidence_sha256.clone(),
            updated_ms: record.updated_ms,
        });
    }
}

#[cfg(feature = "agent-sandbox")]
fn approval_summary(record: &ApprovalRecord) -> String {
    let args = record.normalized_args_json.trim();
    let raw = if args.is_empty() {
        record.tool_name.clone()
    } else {
        format!("{} {}", record.tool_name, args)
    };
    let cleaned: String = raw.chars().filter(|character| !character.is_control()).collect();
    cleaned.chars().take(200).collect()
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn approval_pending_payload(record: &ApprovalRecord) -> Value {
    json!({
        "event": "approval.pending",
        "approval_id": record.approval_id,
        "session_id": record.session_id,
        "backend_kind": record.backend_kind,
        "tool_name": record.tool_name,
        "summary": approval_summary(record),
        "intent_hash": record.intent_hash,
        "workspace_base_rev": record.workspace_base_rev,
        "data_egress_scope": record.data_egress_scope,
        "nonce": record.nonce,
        "expires_at_ms": record.expires_at_ms,
        "ledger_seq_id": record.seq_id,
    })
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn approval_resolved_payload(
    approval_id: &str,
    state: &str,
    readback_evidence_sha256: Option<&str>,
    updated_ms: i64,
) -> Value {
    let mut payload = serde_json::Map::new();
    payload.insert("event".to_string(), json!("approval.resolved"));
    payload.insert("approval_id".to_string(), json!(approval_id));
    payload.insert("state".to_string(), json!(state));
    if let Some(hash) = readback_evidence_sha256 {
        payload.insert(
            "readback_evidence_sha256".to_string(),
            json!(hash),
        );
    }
    payload.insert("updated_ms".to_string(), json!(updated_ms));
    Value::Object(payload)
}

#[cfg(feature = "agent-sandbox")]
fn approval_error_response(
    request_id: &str,
    code: &str,
    message: &str,
    approval_id: &str,
    state: Option<&str>,
    ledger_seq_id: Option<i64>,
) -> RpcResponse {
    let payload = json!({
        "approval_id": approval_id,
        "state": state,
        "ledger_seq_id": ledger_seq_id,
        "error_code": code,
    });
    RpcResponse {
        kind: "rpc_response".to_string(),
        protocol_version: PROTOCOL_VERSION,
        request_id: request_id.to_string(),
        ok: false,
        status: "ERROR".to_string(),
        error_code: Some(code.to_string()),
        message: Some(message.to_string()),
        payload,
    }
}

#[cfg(feature = "agent-sandbox")]
struct ApprovalDecideArgs {
    approval_id: String,
    decision: String,
    nonce: String,
    expires_at_ms: i64,
    signature_der_b64: String,
    pubkey_spki_b64: Option<String>,
}

#[cfg(feature = "agent-sandbox")]
fn parse_approval_decide_args(args: &Value) -> Result<ApprovalDecideArgs, String> {
    let approval_id = match args.get("approval_id").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() && !value.chars().any(char::is_control) => {
            value.to_string()
        }
        _ => return Err("args.approval_id must be a non-empty string".to_string()),
    };
    let decision = match args.get("decision").and_then(Value::as_str) {
        Some(value) if matches!(value, "approve" | "deny") => value.to_string(),
        _ => return Err("args.decision must be approve or deny".to_string()),
    };
    let nonce = match args.get("nonce").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() && !value.chars().any(char::is_control) => {
            value.to_string()
        }
        _ => return Err("args.nonce must be a non-empty string".to_string()),
    };
    let expires_at_ms = match args.get("expires_at_ms").and_then(Value::as_i64) {
        Some(value) if value >= 0 => value,
        _ => return Err("args.expires_at_ms must be a non-negative integer".to_string()),
    };
    let signature_der_b64 = match args.get("signature_der_b64").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() => value.to_string(),
        _ => return Err("args.signature_der_b64 must be a non-empty string".to_string()),
    };
    let pubkey_spki_b64 = match args.get("pubkey_spki_b64") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if !value.trim().is_empty() => Some(value.clone()),
        Some(_) => {
            return Err("args.pubkey_spki_b64 must be a non-empty string when present".to_string())
        }
    };
    if let Some(flag) = args.get("is_strongbox_backed") {
        if !flag.is_null() && !flag.is_boolean() {
            return Err("args.is_strongbox_backed must be a boolean when present".to_string());
        }
    }
    Ok(ApprovalDecideArgs {
        approval_id,
        decision,
        nonce,
        expires_at_ms,
        signature_der_b64,
        pubkey_spki_b64,
    })
}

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

#[cfg(feature = "agent-sandbox")]
struct PlanStartArgs {
    goal: String,
    workspace_root: Option<String>,
    mode: String,
    session_id: Option<String>,
}

#[cfg(feature = "agent-sandbox")]
struct PlanApproveArgs {
    plan_id: String,
    approval_id: String,
    decision: String,
    nonce: String,
    expires_at_ms: i64,
    signature_der_b64: String,
    pubkey_spki_b64: Option<String>,
}

#[cfg(feature = "agent-sandbox")]
fn valid_plan_text(value: &str, max_len: usize) -> bool {
    !value.trim().is_empty()
        && value.len() <= max_len
        && !value.chars().any(char::is_control)
}

#[cfg(feature = "agent-sandbox")]
fn parse_plan_start_args(args: &Value) -> Result<PlanStartArgs, String> {
    let Some(object) = args.as_object() else {
        return Err("args must be a JSON object".to_string());
    };
    let goal = match object.get("goal").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 16_384) => value.trim().to_string(),
        _ => {
            return Err(
                "args.goal must be a non-empty string without control characters".to_string(),
            )
        }
    };
    let workspace_root = match object.get("workspace_root") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if valid_plan_text(value, 4_096) => Some(value.clone()),
        Some(_) => {
            return Err(
                "args.workspace_root must be a non-empty path string when present".to_string(),
            )
        }
    };
    let mode = match object.get("mode") {
        None | Some(Value::Null) => "standard".to_string(),
        Some(Value::String(value)) if matches!(value.as_str(), "standard" | "deep") => {
            value.clone()
        }
        Some(_) => return Err("args.mode must be standard or deep".to_string()),
    };
    match object.get("include_local_only") {
        None | Some(Value::Null) | Some(Value::Bool(_)) => {}
        Some(_) => return Err("args.include_local_only must be a boolean when present".to_string()),
    }
    let session_id = match object.get("session_id") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if valid_plan_text(value, 128) => Some(value.clone()),
        Some(_) => {
            return Err(
                "args.session_id must be a non-empty string without control characters".to_string(),
            )
        }
    };
    Ok(PlanStartArgs {
        goal,
        workspace_root,
        mode,
        session_id,
    })
}

#[cfg(feature = "agent-sandbox")]
fn parse_plan_approve_args(args: &Value) -> Result<PlanApproveArgs, String> {
    let Some(object) = args.as_object() else {
        return Err("args must be a JSON object".to_string());
    };
    let plan_id = match object.get("plan_id").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 128) => value.to_string(),
        _ => return Err("args.plan_id must be a non-empty string".to_string()),
    };
    let approval_id = match object.get("approval_id").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 128) => value.to_string(),
        _ => return Err("args.approval_id must be a non-empty string".to_string()),
    };
    let decision = match object.get("decision").and_then(Value::as_str) {
        Some(value) if matches!(value, "approve" | "deny") => value.to_string(),
        _ => return Err("args.decision must be approve or deny".to_string()),
    };
    let nonce = match object.get("nonce").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 512) => value.to_string(),
        _ => return Err("args.nonce must be a non-empty string".to_string()),
    };
    let expires_at_ms = match object.get("expires_at_ms").and_then(Value::as_i64) {
        Some(value) if value >= 0 => value,
        _ => return Err("args.expires_at_ms must be a non-negative integer".to_string()),
    };
    let signature_der_b64 = match object.get("signature_der_b64").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() => value.to_string(),
        _ => return Err("args.signature_der_b64 must be a non-empty string".to_string()),
    };
    let pubkey_spki_b64 = match object.get("pubkey_spki_b64") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if !value.trim().is_empty() => Some(value.clone()),
        Some(_) => {
            return Err("args.pubkey_spki_b64 must be a non-empty string when present".to_string())
        }
    };
    if let Some(flag) = object.get("is_strongbox_backed") {
        if !flag.is_null() && !flag.is_boolean() {
            return Err("args.is_strongbox_backed must be a boolean when present".to_string());
        }
    }
    Ok(PlanApproveArgs {
        plan_id,
        approval_id,
        decision,
        nonce,
        expires_at_ms,
        signature_der_b64,
        pubkey_spki_b64,
    })
}

#[cfg(feature = "agent-sandbox")]
fn plan_error_response(
    request_id: &str,
    plan_id: &str,
    approval_id: &str,
    code: &str,
    message: &str,
    state: Option<&str>,
    ledger_seq_id: Option<i64>,
) -> RpcResponse {
    let payload = json!({
        "plan_id": plan_id,
        "approval_id": approval_id,
        "state": state,
        "ledger_seq_id": ledger_seq_id,
        "error_code": code,
    });
    RpcResponse {
        kind: "rpc_response".to_string(),
        protocol_version: PROTOCOL_VERSION,
        request_id: request_id.to_string(),
        ok: false,
        status: "ERROR".to_string(),
        error_code: Some(code.to_string()),
        message: Some(message.to_string()),
        payload,
    }
}

#[cfg(feature = "agent-sandbox")]
fn plan_ledger_error_response(
    request_id: &str,
    plan_id: &str,
    approval_id: &str,
    error: &SandboxError,
) -> RpcResponse {
    match error {
        SandboxError::WorkspaceRevDrift { .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_WORKSPACE_REV_DRIFT,
            "workspace revision drifted since the plan was frozen",
            None,
            None,
        ),
        SandboxError::ApprovalExpired { .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_APPROVAL_EXPIRED,
            "plan approval has expired",
            None,
            None,
        ),
        SandboxError::ApprovalReplayOrInvalidState { state, .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_APPROVAL_REPLAY,
            "plan approval has already been resolved or replayed",
            Some(state.as_str()),
            None,
        ),
        SandboxError::NotFound { .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_APPROVAL_NOT_FOUND,
            "approval not found",
            None,
            None,
        ),
        other => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_INVALID_REQUEST,
            &format!("plan approval state transition failed: {other}"),
            None,
            None,
        ),
    }
}

#[cfg(feature = "agent-sandbox")]
fn approval_ledger_error_response(
    request_id: &str,
    approval_id: &str,
    error: &SandboxError,
) -> RpcResponse {
    match error {
        SandboxError::WorkspaceRevDrift { .. } => approval_error_response(
            request_id,
            ERR_WORKSPACE_REV_DRIFT,
            "workspace revision drifted since the approval was proposed",
            approval_id,
            None,
            None,
        ),
        SandboxError::ApprovalExpired { .. } => approval_error_response(
            request_id,
            ERR_APPROVAL_EXPIRED,
            "approval has expired",
            approval_id,
            None,
            None,
        ),
        SandboxError::ApprovalReplayOrInvalidState { state, .. } => approval_error_response(
            request_id,
            ERR_APPROVAL_REPLAY,
            "approval has already been resolved or replayed",
            approval_id,
            Some(state.as_str()),
            None,
        ),
        SandboxError::NotFound { .. } => approval_error_response(
            request_id,
            ERR_APPROVAL_NOT_FOUND,
            "approval not found",
            approval_id,
            None,
            None,
        ),
        other => approval_error_response(
            request_id,
            ERR_INVALID_REQUEST,
            &format!("approval state transition failed: {other}"),
            approval_id,
            None,
            None,
        ),
    }
}

#[cfg(feature = "agent-sandbox")]
struct PlanEntryState {
    events: Vec<PlanStreamEvent>,
    terminal: bool,
    last_sequence: u64,
}

#[cfg(feature = "agent-sandbox")]
struct PlanEntry {
    state: Mutex<PlanEntryState>,
    events_tx: broadcast::Sender<PlanStreamEvent>,
}

#[cfg(feature = "agent-sandbox")]
pub(crate) struct PlanSubscription {
    entry: Arc<PlanEntry>,
    pub(crate) buffered: Vec<PlanStreamEvent>,
    pub(crate) terminal: bool,
    receiver: broadcast::Receiver<PlanStreamEvent>,
    cursor: u64,
}

#[cfg(feature = "agent-sandbox")]
impl PlanSubscription {
    pub(crate) fn is_terminal_event(event: &PlanStreamEvent) -> bool {
        matches!(
            event.stage.as_str(),
            STAGE_FROZEN | STAGE_BLOCKED | STAGE_FAILED
        )
    }

    pub(crate) fn take_buffered(&mut self) -> Vec<PlanStreamEvent> {
        let buffered = std::mem::take(&mut self.buffered);
        if let Some(last) = buffered.last() {
            if last.sequence > self.cursor {
                self.cursor = last.sequence;
            }
        }
        buffered
    }

    fn next_after_cursor(&self) -> Option<PlanStreamEvent> {
        match self.entry.state.lock() {
            Ok(guard) => guard
                .events
                .iter()
                .find(|event| event.sequence > self.cursor)
                .cloned(),
            Err(_) => None,
        }
    }

    /// Waits for and returns the next event strictly after the cursor. The
    /// authoritative event history lives in the plan entry buffer, so a
    /// lagged broadcast receiver never loses an event: the receiver only
    /// wakes the loop and the next sequence is read from the buffer.
    pub(crate) async fn next_live_event(&mut self) -> Option<PlanStreamEvent> {
        loop {
            if let Some(event) = self.next_after_cursor() {
                self.cursor = event.sequence;
                return Some(event);
            }
            match self.receiver.recv().await {
                Ok(_) | Err(broadcast::error::RecvError::Lagged(_)) => {}
                Err(broadcast::error::RecvError::Closed) => {
                    if let Some(event) = self.next_after_cursor() {
                        self.cursor = event.sequence;
                        return Some(event);
                    }
                    return None;
                }
            }
        }
    }
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn plan_event_payload(event: &PlanStreamEvent) -> Value {
    let mut value = serde_json::to_value(event).unwrap_or_else(|_| json!({}));
    if let Some(object) = value.as_object_mut() {
        object.insert("type".to_string(), json!(EVENT_PLAN_EVENT));
    }
    value
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn parse_plan_subscribe_args(args: &Value) -> Result<String, String> {
    let Some(object) = args.as_object() else {
        return Err("args must be a JSON object".to_string());
    };
    let plan_id = match object.get("plan_id").and_then(Value::as_str) {
        Some(value)
            if !value.trim().is_empty()
                && value.len() <= 128
                && !value.chars().any(char::is_control) =>
        {
            value.to_string()
        }
        _ => return Err("args.plan_id must be a non-empty string".to_string()),
    };
    Ok(plan_id)
}

/// Host-side planner bus: owns active/history `plan_id` event buffers
/// (subscribe replay + live broadcast without start->subscribe loss), the
/// realtime workspace revision provider and the approval ledger binding.
#[cfg(feature = "agent-sandbox")]
pub struct PlannerBus {
    ledger: Arc<ApprovalLedger>,
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
    workspace_root: PathBuf,
    allowed_roots: Vec<PathBuf>,
    seats: Vec<SeatConfig>,
    scout_endpoint: Option<LlmEndpoint>,
    converger_endpoint: Option<LlmEndpoint>,
    token_budget_limit: i64,
    session_ttl_ms: i64,
    strict_privacy_mode: bool,
    workspace_rev_provider: Option<WorkspaceRevProvider>,
    plans: Mutex<HashMap<String, Arc<PlanEntry>>>,
    id_counter: AtomicU64,
}

#[cfg(feature = "agent-sandbox")]
impl PlannerBus {
    pub fn new(
        ledger: Arc<ApprovalLedger>,
        proxy_ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
        workspace_root: PathBuf,
        seats: Vec<SeatConfig>,
        workspace_rev_provider: Option<WorkspaceRevProvider>,
    ) -> Self {
        let canonical_root = std::fs::canonicalize(&workspace_root).unwrap_or(workspace_root);
        let allowed_roots = vec![canonical_root.clone()];
        Self {
            ledger,
            proxy_ledger,
            taint,
            workspace_root: canonical_root,
            allowed_roots,
            seats,
            scout_endpoint: None,
            converger_endpoint: None,
            token_budget_limit: 1_000_000,
            session_ttl_ms: 60 * 60 * 1_000,
            strict_privacy_mode: false,
            workspace_rev_provider,
            plans: Mutex::new(HashMap::new()),
            id_counter: AtomicU64::new(0),
        }
    }

    /// Convenience constructor for the common two-seat Architect + RedTeam
    /// deployment backed by one primary endpoint (with the same endpoint also
    /// used for optional read-only scouting).
    pub fn with_primary_endpoint(
        ledger: Arc<ApprovalLedger>,
        proxy_ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
        workspace_root: PathBuf,
        primary: LlmEndpoint,
        workspace_rev_provider: Option<WorkspaceRevProvider>,
    ) -> Self {
        let seats = vec![
            SeatConfig::new("Architect", primary.clone()),
            SeatConfig::new("RedTeam", primary.clone()),
        ];
        Self::new(
            ledger,
            proxy_ledger,
            taint,
            workspace_root,
            seats,
            workspace_rev_provider,
        )
        .with_scout_endpoint(primary)
    }

    pub fn with_allowed_roots(mut self, roots: Vec<PathBuf>) -> Self {
        self.allowed_roots = roots;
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

    pub fn with_token_budget(mut self, token_budget_limit: i64) -> Self {
        self.token_budget_limit = token_budget_limit.max(1_000);
        self
    }

    pub fn with_session_ttl_ms(mut self, session_ttl_ms: i64) -> Self {
        self.session_ttl_ms = session_ttl_ms.max(60_000);
        self
    }

    pub fn with_strict_privacy_mode(mut self, strict_privacy_mode: bool) -> Self {
        self.strict_privacy_mode = strict_privacy_mode;
        self
    }

    pub fn ledger(&self) -> &Arc<ApprovalLedger> {
        &self.ledger
    }

    pub fn workspace_root(&self) -> &Path {
        &self.workspace_root
    }

    fn is_allowed_workspace(&self, canonical: &Path) -> bool {
        let roots: Vec<PathBuf> = if self.allowed_roots.is_empty() {
            vec![self.workspace_root.clone()]
        } else {
            self.allowed_roots.clone()
        };
        roots.into_iter().any(|root| {
            let canonical_root = std::fs::canonicalize(&root).unwrap_or(root);
            canonical == canonical_root || canonical.starts_with(&canonical_root)
        })
    }

    fn resolve_workspace_root(
        &self,
        raw: Option<&str>,
    ) -> Result<PathBuf, (&'static str, String)> {
        let candidate = match raw {
            Some(value) => PathBuf::from(value),
            None => self.workspace_root.clone(),
        };
        let canonical = std::fs::canonicalize(&candidate).map_err(|_| {
            (
                ERR_INVALID_REQUEST,
                "workspace_root does not exist or cannot be resolved".to_string(),
            )
        })?;
        if !canonical.is_dir() {
            return Err((
                ERR_INVALID_REQUEST,
                "workspace_root must be a directory".to_string(),
            ));
        }
        if !self.is_allowed_workspace(&canonical) {
            return Err((
                ERR_INVALID_REQUEST,
                "workspace_root is outside the allowed roots whitelist".to_string(),
            ));
        }
        Ok(canonical)
    }

    fn resolve_workspace_rev(&self) -> Result<String, SandboxError> {
        match &self.workspace_rev_provider {
            Some(provider) => provider(),
            None => Ok("PENDING_SNAPSHOT".to_string()),
        }
    }

    fn next_id_suffix(&self, now_ms: i64) -> String {
        let count = self.id_counter.fetch_add(1, Ordering::SeqCst);
        format!("{now_ms:x}-{count:x}")
    }

    fn ensure_proxy_session(
        &self,
        session_id: &str,
        plan_id: &str,
        now_ms: i64,
    ) -> Result<(), String> {
        match self.proxy_ledger.get_session(session_id) {
            Ok(Some(_)) => Ok(()),
            Ok(None) => {
                let raw_token = crate::planner::sha256_hex_bytes(
                    format!("planner-session|{plan_id}|{session_id}|{now_ms}").as_bytes(),
                );
                let expires_at_ms = now_ms.saturating_add(self.session_ttl_ms.max(60_000));
                self.proxy_ledger
                    .create_session(
                        session_id,
                        &raw_token,
                        "planner",
                        self.token_budget_limit.max(1_000),
                        expires_at_ms,
                        self.strict_privacy_mode,
                    )
                    .map_err(|error| format!("failed to create planner proxy session: {error}"))
            }
            Err(error) => Err(format!("failed to inspect planner proxy session: {error}")),
        }
    }

    fn build_planner_config(
        &self,
        plan_id: &str,
        session_id: &str,
        goal: &str,
        workspace_root: &Path,
        mode: &str,
    ) -> Result<PlannerConfig, String> {
        if self.seats.is_empty() {
            return Err("planner seats are not configured".to_string());
        }
        let mut config = PlannerConfig::new(plan_id, session_id, goal, workspace_root);
        config.mode = mode.to_string();
        config.seats = self.seats.clone();
        config.scout_endpoint = self.scout_endpoint.clone();
        config.converger_endpoint = self.converger_endpoint.clone();
        Ok(config)
    }

    fn register_plan(&self, plan_id: &str) -> Result<(), String> {
        let mut guard = self
            .plans
            .lock()
            .map_err(|_| "planner plan registry lock is poisoned".to_string())?;
        if guard.contains_key(plan_id) {
            return Err("plan_id is already registered".to_string());
        }
        let (events_tx, _) = broadcast::channel(512);
        guard.insert(
            plan_id.to_string(),
            Arc::new(PlanEntry {
                state: Mutex::new(PlanEntryState {
                    events: Vec::new(),
                    terminal: false,
                    last_sequence: 0,
                }),
                events_tx,
            }),
        );
        Ok(())
    }

    fn publish_event(&self, plan_id: &str, event: PlanStreamEvent) {
        let entry = match self.plans.lock() {
            Ok(guard) => guard.get(plan_id).cloned(),
            Err(_) => return,
        };
        let Some(entry) = entry else {
            return;
        };
        let mut guard = match entry.state.lock() {
            Ok(guard) => guard,
            Err(_) => return,
        };
        if event.sequence <= guard.last_sequence {
            return;
        }
        guard.last_sequence = event.sequence;
        if PlanSubscription::is_terminal_event(&event) {
            guard.terminal = true;
        }
        guard.events.push(event.clone());
        let _ = entry.events_tx.send(event);
    }

    fn fail_plan(&self, plan_id: &str, detail: &str) {
        let entry = match self.plans.lock() {
            Ok(guard) => guard.get(plan_id).cloned(),
            Err(_) => return,
        };
        let Some(entry) = entry else {
            return;
        };
        let mut guard = match entry.state.lock() {
            Ok(guard) => guard,
            Err(_) => return,
        };
        if guard.terminal {
            return;
        }
        let sequence = guard.last_sequence.saturating_add(1);
        let event = PlanStreamEvent {
            plan_id: plan_id.to_string(),
            sequence,
            stage: STAGE_FAILED.to_string(),
            hop: 0,
            privacy_mode: PrivacyMode::CloudMultiSeat,
            quorum_degraded: false,
            seats: Vec::new(),
            detail: detail.to_string(),
            pack_sha256: None,
            workspace_rev: None,
            frozen_artifact: None,
            error_code: Some("PLANNER_ERROR".to_string()),
        };
        guard.last_sequence = sequence;
        guard.terminal = true;
        guard.events.push(event.clone());
        let _ = entry.events_tx.send(event);
    }

    pub(crate) fn subscribe_plan(
        &self,
        plan_id: &str,
    ) -> Result<PlanSubscription, (&'static str, String)> {
        let entry = match self.plans.lock() {
            Ok(guard) => guard.get(plan_id).cloned(),
            Err(_) => {
                return Err((
                    ERR_PLAN_BUS_UNAVAILABLE,
                    "planner plan registry lock is poisoned".to_string(),
                ))
            }
        };
        let Some(entry) = entry else {
            return Err((
                ERR_PLAN_NOT_FOUND,
                "plan_id was not found on this host".to_string(),
            ));
        };
        // Subscribe before snapshotting so no event emitted between the
        // snapshot and the live listener can be lost.
        let receiver = entry.events_tx.subscribe();
        let (buffered, terminal) = match entry.state.lock() {
            Ok(guard) => (guard.events.clone(), guard.terminal),
            Err(_) => {
                return Err((
                    ERR_PLAN_BUS_UNAVAILABLE,
                    "planner plan state lock is poisoned".to_string(),
                ))
            }
        };
        Ok(PlanSubscription {
            entry,
            buffered,
            terminal,
            receiver,
            cursor: 0,
        })
    }

    fn live_workspace_rev(&self, fallback: &str) -> Result<String, SandboxError> {
        match &self.workspace_rev_provider {
            Some(provider) => provider(),
            None => Ok(fallback.to_string()),
        }
    }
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
    argv_deny_hits: AtomicU64,
    last_argv_deny_sample: Mutex<Option<String>>,
    #[cfg(feature = "agent-sandbox")]
    approval_bus: Mutex<Option<Arc<ApprovalBus>>>,
    #[cfg(feature = "agent-sandbox")]
    planner_bus: Mutex<Option<Arc<PlannerBus>>>,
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
            argv_deny_hits: AtomicU64::new(0),
            last_argv_deny_sample: Mutex::new(None),
            #[cfg(feature = "agent-sandbox")]
            approval_bus: Mutex::new(None),
            #[cfg(feature = "agent-sandbox")]
            planner_bus: Mutex::new(None),
        })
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
        cancelled + jobs_killed + extensions_killed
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
            },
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
        // ext.*, mcp.* and approval.* tiers are enforced server-side below
        // and never trust the caller-supplied effect_tier for gated lifecycle
        // or active tier.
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
        } else if argv_forced_gated {
            EffectTier::Gated
        } else {
            tier
        };
        let preview_issues_token = request.tool_id == "job.preview";
        // mcp.call_tool is gated by requiring effect_tier=gated from the paired
        // client after L2 approval; it has no host preview-token endpoint.
        // approval.decide is authenticated by its StrongBox ECDSA signature and
        // never consumes a preview_token.
        let token_required = !is_ext_tool
            && !is_mcp_tool
            && !is_approval_tool
            && !is_plan_tool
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
            _ => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_TOOL_NOT_FOUND,
                "unknown tool_id; only host.ping, host.doctor, host.sleep, job.preview, job.start, job.status, job.tail, job.subscribe, job.cancel, job.list, ext.*, mcp.*, and approval.* are available",
            ),
        }
    }

    #[cfg(feature = "agent-sandbox")]
    fn execute_approval_decide(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let parsed = match parse_approval_decide_args(&request.args) {
            Ok(parsed) => parsed,
            Err(message) => {
                let approval_id = request
                    .args
                    .get("approval_id")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                return approval_error_response(
                    request_id,
                    ERR_INVALID_REQUEST,
                    &message,
                    approval_id,
                    None,
                    None,
                );
            }
        };
        let Some(peer_id) = peer.map(str::trim).filter(|value| !value.is_empty()) else {
            return approval_error_response(
                request_id,
                ERR_PEER_UNAUTHORIZED,
                "peer authorization is required for approval.decide",
                &parsed.approval_id,
                None,
                None,
            );
        };
        let bus = match self.approval_bus() {
            Ok(bus) => bus,
            Err(message) => {
                return approval_error_response(
                    request_id,
                    ERR_APPROVAL_BUS_UNAVAILABLE,
                    &message,
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
        };
        let peers = match crate::peers::load(&self.config_dir) {
            Ok(peers) => peers,
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_PEER_UNAUTHORIZED,
                    "peer is not authorized or has been revoked",
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
        };
        let Some(peer_record) = peers
            .iter()
            .find(|record| record.client_node_id == peer_id && !record.revoked)
        else {
            return approval_error_response(
                request_id,
                ERR_PEER_UNAUTHORIZED,
                "peer is not authorized or has been revoked",
                &parsed.approval_id,
                None,
                None,
            );
        };
        let ledger = bus.ledger().clone();
        let record = match ledger.get(&parsed.approval_id) {
            Ok(Some(record)) => record,
            Ok(None) => {
                return approval_error_response(
                    request_id,
                    ERR_APPROVAL_NOT_FOUND,
                    "approval not found",
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_INVALID_REQUEST,
                    "approval ledger lookup failed",
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
        };
        if record.state != PENDING_APPROVAL {
            return approval_error_response(
                request_id,
                ERR_APPROVAL_REPLAY,
                "approval has already been resolved or replayed",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        if parsed.nonce != record.nonce || parsed.expires_at_ms != record.expires_at_ms {
            return approval_error_response(
                request_id,
                ERR_SIGNATURE_INVALID,
                "approval nonce or expiry does not match the pending record",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let registered_pubkey = peer_record.strongbox_pubkey_spki_b64.as_deref();
        let candidate_pubkey = match registered_pubkey {
            Some(bound) => {
                if let Some(provided) = parsed.pubkey_spki_b64.as_deref() {
                    if provided != bound {
                        return approval_error_response(
                            request_id,
                            ERR_SIGNATURE_INVALID,
                            "provided strongbox public key does not match the paired peer key",
                            &record.approval_id,
                            Some(record.state.as_str()),
                            Some(record.seq_id),
                        );
                    }
                }
                bound
            }
            None => {
                return approval_error_response(
                    request_id,
                    ERR_SIGNATURE_INVALID,
                    "paired peer has no registered strongbox public key",
                    &record.approval_id,
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        let canonical = match strongbox::build_canonical_approval_payload(
            &record.approval_id,
            &record.intent_hash,
            &record.workspace_base_rev,
            &record.data_egress_scope,
            &record.nonce,
            record.expires_at_ms,
            record.seq_id,
            &parsed.decision,
        ) {
            Ok(canonical) => canonical,
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_SIGNATURE_INVALID,
                    "approval record cannot be canonicalized",
                    &record.approval_id,
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        if strongbox::verify_approval_signature(
            candidate_pubkey,
            &canonical,
            &parsed.signature_der_b64,
        )
        .is_err()
        {
            return approval_error_response(
                request_id,
                ERR_SIGNATURE_INVALID,
                "approval signature verification failed",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let now_ms = crate::sandbox::approval_ledger::now_ms();
        if now_ms >= record.expires_at_ms {
            return approval_error_response(
                request_id,
                ERR_APPROVAL_EXPIRED,
                "approval has expired",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let signature_bytes = match strongbox::decode_base64_strict(&parsed.signature_der_b64) {
            Ok(bytes) => bytes,
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_SIGNATURE_INVALID,
                    "approval signature decoding failed",
                    &record.approval_id,
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        let signature_hex = hex_encode_bytes(&signature_bytes);
        let transition = if parsed.decision == "approve" {
            let live_workspace_rev = match &bus.workspace_rev_provider {
                Some(provider) => match provider() {
                    Ok(rev) => rev,
                    Err(error) => {
                        if matches!(error, SandboxError::WorkspaceRevDrift { .. }) {
                            return approval_error_response(
                                request_id,
                                ERR_WORKSPACE_REV_DRIFT,
                                "workspace revision drifted since the approval was proposed",
                                &record.approval_id,
                                Some(record.state.as_str()),
                                Some(record.seq_id),
                            );
                        }
                        return approval_error_response(
                            request_id,
                            ERR_INVALID_REQUEST,
                            "failed to resolve live workspace revision",
                            &record.approval_id,
                            Some(record.state.as_str()),
                            Some(record.seq_id),
                        );
                    }
                },
                None => record.workspace_base_rev.clone(),
            };
            ledger.try_transition_to_executing(
                &record.approval_id,
                &live_workspace_rev,
                peer_id,
                &signature_hex,
                now_ms,
            )
        } else {
            ledger.mark_denied(
                &record.approval_id,
                peer_id,
                &signature_hex,
                now_ms,
            )
        };
        let updated = match transition {
            Ok(updated) => updated,
            Err(error) => {
                return approval_ledger_error_response(request_id, &record.approval_id, &error);
            }
        };
        bus.broadcast_resolved(&updated);
        RpcResponse::ok(
            request_id,
            json!({
                "approval_id": updated.approval_id,
                "state": updated.state,
                "ledger_seq_id": updated.seq_id,
            }),
        )
    }

    #[cfg(feature = "agent-sandbox")]
    fn execute_plan_start(
        &self,
        _peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let parsed = match parse_plan_start_args(&request.args) {
            Ok(parsed) => parsed,
            Err(message) => {
                return RpcResponse::error(request_id, "ERROR", ERR_INVALID_REQUEST, &message);
            }
        };
        let bus = match self.planner_bus() {
            Ok(bus) => bus,
            Err(message) => {
                return RpcResponse::error(request_id, "ERROR", ERR_PLAN_BUS_UNAVAILABLE, &message);
            }
        };
        let workspace_root = match bus.resolve_workspace_root(parsed.workspace_root.as_deref()) {
            Ok(root) => root,
            Err((code, message)) => {
                return RpcResponse::error(request_id, "ERROR", code, &message);
            }
        };
        let workspace_rev = match bus.resolve_workspace_rev() {
            Ok(rev) if !rev.trim().is_empty() => rev,
            Ok(_) => "PENDING_SNAPSHOT".to_string(),
            Err(SandboxError::WorkspaceRevDrift { .. }) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_WORKSPACE_REV_DRIFT,
                    "workspace revision drifted while starting the plan",
                );
            }
            Err(_) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_INVALID_REQUEST,
                    "failed to resolve live workspace revision",
                );
            }
        };
        let now_ms = crate::sandbox::approval_ledger::now_ms();
        let suffix = bus.next_id_suffix(now_ms);
        let plan_id = format!("plan-{suffix}");
        let session_id = match parsed.session_id {
            Some(session_id) => session_id,
            None => format!("plan-session-{suffix}"),
        };
        if let Err(message) = bus.ensure_proxy_session(&session_id, &plan_id, now_ms) {
            return RpcResponse::error(request_id, "ERROR", ERR_INVALID_REQUEST, &message);
        }
        let planner_config = match bus.build_planner_config(
            &plan_id,
            &session_id,
            &parsed.goal,
            &workspace_root,
            &parsed.mode,
        ) {
            Ok(config) => config,
            Err(message) => {
                return RpcResponse::error(request_id, "ERROR", ERR_INVALID_REQUEST, &message);
            }
        };
        let engine = match PlannerEngine::new(
            planner_config,
            bus.ledger.clone(),
            bus.proxy_ledger.clone(),
            bus.taint.clone(),
        ) {
            Ok(engine) => Arc::new(engine),
            Err(error) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    error.error_code(),
                    &format!("failed to initialize planner engine: {error}"),
                );
            }
        };
        if let Err(message) = bus.register_plan(&plan_id) {
            return RpcResponse::error(request_id, "ERROR", ERR_PLAN_BUS_UNAVAILABLE, &message);
        }
        let mut receiver = engine.subscribe();
        let bus_for_forward = bus.clone();
        let plan_id_for_forward = plan_id.clone();
        let runner = tokio::spawn(async move {
            let _ = engine.run().await;
        });
        tokio::spawn(async move {
            let mut saw_terminal = false;
            loop {
                match receiver.recv().await {
                    Ok(event) => {
                        let terminal = PlanSubscription::is_terminal_event(&event);
                        bus_for_forward.publish_event(&plan_id_for_forward, event);
                        if terminal {
                            saw_terminal = true;
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            let _ = runner.await;
            if !saw_terminal {
                bus_for_forward.fail_plan(
                    &plan_id_for_forward,
                    "planner task ended without a terminal event",
                );
            }
        });
        RpcResponse::ok(
            request_id,
            json!({
                "plan_id": plan_id,
                "session_id": session_id,
                "workspace_rev": workspace_rev,
                "state": STAGE_SCOUTING,
            }),
        )
    }

    #[cfg(feature = "agent-sandbox")]
    fn execute_plan_approve(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let parsed = match parse_plan_approve_args(&request.args) {
            Ok(parsed) => parsed,
            Err(message) => {
                let plan_id = request
                    .args
                    .get("plan_id")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                let approval_id = request
                    .args
                    .get("approval_id")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                return plan_error_response(
                    request_id,
                    plan_id,
                    approval_id,
                    ERR_INVALID_REQUEST,
                    &message,
                    None,
                    None,
                );
            }
        };
        let Some(peer_id) = peer.map(str::trim).filter(|value| !value.is_empty()) else {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_PEER_UNAUTHORIZED,
                "peer authorization is required for plan.approve",
                None,
                None,
            );
        };
        let bus = match self.planner_bus() {
            Ok(bus) => bus,
            Err(message) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_PLAN_BUS_UNAVAILABLE,
                    &message,
                    None,
                    None,
                );
            }
        };
        let peers = match crate::peers::load(&self.config_dir) {
            Ok(peers) => peers,
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_PEER_UNAUTHORIZED,
                    "peer is not authorized or has been revoked",
                    None,
                    None,
                );
            }
        };
        let Some(peer_record) = peers
            .iter()
            .find(|record| record.client_node_id == peer_id && !record.revoked)
        else {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_PEER_UNAUTHORIZED,
                "peer is not authorized or has been revoked",
                None,
                None,
            );
        };
        let ledger = bus.ledger.clone();
        let plan_session = match ledger.get_plan_session(&parsed.plan_id) {
            Ok(Some(session)) => session,
            Ok(None) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_PLAN_NOT_FOUND,
                    "plan_id was not found on this host",
                    None,
                    None,
                );
            }
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_INVALID_REQUEST,
                    "plan session lookup failed",
                    None,
                    None,
                );
            }
        };
        if plan_session.privacy_mode == PRIVACY_MODE_LOCAL_BLOCKED_NO_BACKEND {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_INVALID_REQUEST,
                "plan is blocked by the local-only privacy gate and cannot be approved or denied",
                Some(plan_session.state.as_str()),
                None,
            );
        }
        if parsed.decision == "approve" && plan_session.state != STAGE_FROZEN {
            let (code, message) = if matches!(
                plan_session.state.as_str(),
                "EXECUTING" | "DENIED" | "APPROVED"
            ) {
                (
                    ERR_APPROVAL_REPLAY,
                    "plan approval has already been resolved or replayed",
                )
            } else {
                (
                    ERR_INVALID_REQUEST,
                    "plan is not frozen and cannot be approved",
                )
            };
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                code,
                message,
                Some(plan_session.state.as_str()),
                None,
            );
        }
        let Some(artifact_sha256) = plan_session
            .artifact_sha256
            .as_deref()
            .filter(|value| !value.trim().is_empty())
        else {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_INVALID_REQUEST,
                "plan has no frozen artifact to approve",
                Some(plan_session.state.as_str()),
                None,
            );
        };
        let artifact = match load_frozen_plan_artifact(&ledger, artifact_sha256) {
            Ok(artifact) => artifact,
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_INVALID_REQUEST,
                    "frozen plan artifact failed integrity verification",
                    Some(plan_session.state.as_str()),
                    None,
                );
            }
        };
        if artifact.plan_id != parsed.plan_id
            || artifact.approval_id != parsed.approval_id
            || artifact.session_id != plan_session.session_id
            || artifact.privacy_mode == PrivacyMode::LocalBlockedNoBackend
        {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_INVALID_REQUEST,
                "frozen plan artifact binding does not match the plan session",
                Some(plan_session.state.as_str()),
                None,
            );
        }
        let intent_hash = compute_plan_intent_hash(
            &artifact.plan_id,
            &artifact.pack_sha256,
            &artifact.artifact_sha256,
            &artifact.workspace_rev,
        );
        let record = match ledger.get(&parsed.approval_id) {
            Ok(Some(record)) => record,
            Ok(None) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_APPROVAL_NOT_FOUND,
                    "approval not found",
                    Some(plan_session.state.as_str()),
                    None,
                );
            }
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_INVALID_REQUEST,
                    "approval ledger lookup failed",
                    Some(plan_session.state.as_str()),
                    None,
                );
            }
        };
        if record.state != PENDING_APPROVAL {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_APPROVAL_REPLAY,
                "approval has already been resolved or replayed",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        if record.intent_hash != intent_hash
            || record.workspace_base_rev != artifact.workspace_rev
            || record.data_egress_scope != artifact.data_egress_scope
            || record.nonce != artifact.nonce
            || record.expires_at_ms != artifact.expires_at_ms
            || record.seq_id != artifact.ledger_seq_id
        {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_INVALID_REQUEST,
                "frozen plan artifact does not match the approval ledger binding",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        if parsed.nonce != record.nonce || parsed.expires_at_ms != record.expires_at_ms {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_SIGNATURE_INVALID,
                "plan approval nonce or expiry does not match the frozen plan",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let registered_pubkey = peer_record.strongbox_pubkey_spki_b64.as_deref();
        let candidate_pubkey = match registered_pubkey {
            Some(bound) => {
                if let Some(provided) = parsed.pubkey_spki_b64.as_deref() {
                    if provided != bound {
                        return plan_error_response(
                            request_id,
                            &parsed.plan_id,
                            &record.approval_id,
                            ERR_SIGNATURE_INVALID,
                            "provided strongbox public key does not match the paired peer key",
                            Some(record.state.as_str()),
                            Some(record.seq_id),
                        );
                    }
                }
                bound
            }
            None => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    ERR_SIGNATURE_INVALID,
                    "paired peer has no registered strongbox public key",
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        let canonical = match strongbox::build_canonical_approval_payload(
            &record.approval_id,
            &record.intent_hash,
            &record.workspace_base_rev,
            &record.data_egress_scope,
            &record.nonce,
            record.expires_at_ms,
            record.seq_id,
            &parsed.decision,
        ) {
            Ok(canonical) => canonical,
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    ERR_SIGNATURE_INVALID,
                    "plan approval record cannot be canonicalized",
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        if strongbox::verify_approval_signature(
            candidate_pubkey,
            &canonical,
            &parsed.signature_der_b64,
        )
        .is_err()
        {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_SIGNATURE_INVALID,
                "plan approval signature verification failed",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let now_ms = crate::sandbox::approval_ledger::now_ms();
        if now_ms >= record.expires_at_ms {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_APPROVAL_EXPIRED,
                "plan approval has expired",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let signature_bytes = match strongbox::decode_base64_strict(&parsed.signature_der_b64) {
            Ok(bytes) => bytes,
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    ERR_SIGNATURE_INVALID,
                    "plan approval signature decoding failed",
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        let signature_hex = hex_encode_bytes(&signature_bytes);
        let transition = if parsed.decision == "approve" {
            let live_workspace_rev = match bus.live_workspace_rev(&record.workspace_base_rev) {
                Ok(rev) => rev,
                Err(error) => {
                    return plan_ledger_error_response(
                        request_id,
                        &parsed.plan_id,
                        &record.approval_id,
                        &error,
                    );
                }
            };
            ledger.try_transition_to_executing(
                &record.approval_id,
                &live_workspace_rev,
                peer_id,
                &signature_hex,
                now_ms,
            )
        } else {
            ledger.mark_denied(&record.approval_id, peer_id, &signature_hex, now_ms)
        };
        let updated = match transition {
            Ok(updated) => updated,
            Err(error) => {
                return plan_ledger_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    &error,
                );
            }
        };
        let mut updated_plan = plan_session;
        updated_plan.state = if parsed.decision == "approve" {
            "EXECUTING".to_string()
        } else {
            "DENIED".to_string()
        };
        updated_plan.updated_ms = now_ms;
        if let Err(error) = ledger.upsert_plan_session(&updated_plan) {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &updated.approval_id,
                ERR_INVALID_REQUEST,
                &format!("failed to persist plan approval state: {error}"),
                Some(updated.state.as_str()),
                Some(updated.seq_id),
            );
        }
        if let Ok(approval_bus) = self.approval_bus() {
            approval_bus.broadcast_resolved(&updated);
        }
        RpcResponse::ok(
            request_id,
            json!({
                "plan_id": parsed.plan_id,
                "approval_id": updated.approval_id,
                "state": updated.state,
                "ledger_seq_id": updated.seq_id,
            }),
        )
    }

    fn execute_ext_preview(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        execute_ext_result(request_id, self.ext.issue_preview(peer, &request.args))
    }

    fn execute_ext_gated<F>(
        &self,
        request_id: &str,
        peer: Option<&str>,
        action: &str,
        request: &RpcRequest,
        handler: F,
    ) -> RpcResponse
    where
        F: FnOnce(&Value) -> Result<Value, ExtError>,
    {
        let token = request.preview_token.as_deref().map(str::trim).unwrap_or("");
        if token.is_empty() {
            return ext_error_response(
                request_id,
                &ExtError::PreviewRequired(
                    "gated extension requests require a non-empty preview_token".to_string(),
                ),
            );
        }
        if let Err(error) = self
            .ext
            .authorize_preview(peer, action, &request.args, Some(token))
        {
            return ext_error_response(request_id, &error);
        }
        execute_ext_result(request_id, handler(&request.args))
    }

    async fn execute_ext_invoke(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let ext_id = match parse_ext_id_arg(&request.args) {
            Ok(ext_id) => ext_id,
            Err(error) => return ext_error_response(request_id, &error),
        };
        let (expected_active_version, effect_tier) = match self.ext.active_snapshot(&ext_id) {
            Ok(snapshot) => snapshot,
            Err(error) => return ext_error_response(request_id, &error),
        };
        if effect_tier == ExtEffectTier::Gated {
            let token = request.preview_token.as_deref().map(str::trim).unwrap_or("");
            if token.is_empty() {
                return ext_error_response(
                    request_id,
                    &ExtError::PreviewRequired(
                        "gated extension requests require a non-empty preview_token".to_string(),
                    ),
                );
            }
            if let Err(error) = self
                .ext
                .authorize_preview(peer, "ext.invoke", &request.args, Some(token))
            {
                return ext_error_response(request_id, &error);
            }
        }
        let manager = self.ext.clone();
        let args = request.args.clone();
        match tokio::task::spawn_blocking(move || {
            manager.invoke_with_expected(&args, &expected_active_version, effect_tier)
        })
        .await
        {
            Ok(Ok(payload)) => RpcResponse::ok(request_id, payload),
            Ok(Err(error)) => ext_error_response(request_id, &error),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_EXT_EXEC_FAILED,
                "extension execution task failed",
            ),
        }
    }

    async fn execute_mcp_list_tools(
        &self,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let Some(server_id) = request
            .args
            .get("server_id")
            .and_then(Value::as_str)
            .map(str::to_string)
        else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.list_tools requires args.server_id as a string",
            );
        };
        let manager = self.mcp.clone();
        match tokio::task::spawn_blocking(move || manager.list_tools(&server_id)).await {
            Ok(result) => execute_mcp_result(request_id, result),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_EXEC_FAILED,
                "MCP tool listing task failed",
            ),
        }
    }

    async fn execute_mcp_call_tool(
        &self,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let Some(server_id) = request
            .args
            .get("server_id")
            .and_then(Value::as_str)
            .map(str::to_string)
        else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.call_tool requires args.server_id as a string",
            );
        };
        let Some(tool_name) = request
            .args
            .get("tool_name")
            .and_then(Value::as_str)
            .map(str::to_string)
        else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.call_tool requires args.tool_name as a string",
            );
        };
        let arguments = request
            .args
            .get("arguments")
            .cloned()
            .unwrap_or_else(|| json!({}));
        if !arguments.is_object() {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.call_tool requires args.arguments to be a JSON object",
            );
        }
        let manager = self.mcp.clone();
        match tokio::task::spawn_blocking(move || {
            manager.call_tool(&server_id, &tool_name, &arguments)
        })
        .await
        {
            Ok(result) => execute_mcp_result(request_id, result),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_EXEC_FAILED,
                "MCP call task failed",
            ),
        }
    }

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

    fn execute_job_preview(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let argv = parse_argv_arg(&request.args)?;
            let cwd = parse_required_string(&request.args, "cwd")?;
            let max_runtime_sec = parse_optional_u64(&request.args, "max_runtime_sec")?;
            let label = parse_optional_string(&request.args, "label")?;
            let preview = self
                .jobs
                .preview(peer, &argv, &cwd, max_runtime_sec, label.as_deref())?;
            serde_json::to_value(preview).map_err(|_| {
                JobError::Internal("failed to serialize job.preview result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    fn execute_job_start(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let client_job_key = parse_required_string(&request.args, "client_job_key")?;
            let argv = parse_argv_arg(&request.args)?;
            let cwd = parse_required_string(&request.args, "cwd")?;
            let max_runtime_sec = parse_optional_u64(&request.args, "max_runtime_sec")?;
            let label = parse_optional_string(&request.args, "label")?;
            let preview_token = request.preview_token.as_deref().unwrap_or("");
            let started = self.jobs.start(
                peer,
                preview_token,
                &client_job_key,
                &argv,
                &cwd,
                max_runtime_sec,
                label.as_deref(),
            )?;
            serde_json::to_value(started).map_err(|_| {
                JobError::Internal("failed to serialize job.start result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    fn execute_job_status(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let job_id = parse_optional_string(&request.args, "job_id")?;
            let client_job_key = parse_optional_string(&request.args, "client_job_key")?;
            let status = self.jobs.status(
                job_id.as_deref().filter(|value| !value.trim().is_empty()),
                client_job_key
                    .as_deref()
                    .filter(|value| !value.trim().is_empty()),
            )?;
            serde_json::to_value(status).map_err(|_| {
                JobError::Internal("failed to serialize job.status result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    fn execute_job_tail(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let job_id = parse_required_string(&request.args, "job_id")?;
            let offset = parse_optional_u64(&request.args, "offset")?;
            let max_bytes = parse_optional_usize(&request.args, "max_bytes")?;
            let tail = self.jobs.tail(&job_id, offset, max_bytes)?;
            serde_json::to_value(tail).map_err(|_| {
                JobError::Internal("failed to serialize job.tail result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    fn execute_job_cancel(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let job_id = parse_required_string(&request.args, "job_id")?;
            let reason = parse_optional_string(&request.args, "reason")?;
            let cancelled = self.jobs.cancel(&job_id, reason.as_deref())?;
            serde_json::to_value(cancelled).map_err(|_| {
                JobError::Internal("failed to serialize job.cancel result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    fn execute_job_list(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let limit = parse_optional_usize(&request.args, "limit")?;
            let listed = self.jobs.list(limit)?;
            serde_json::to_value(listed)
                .map_err(|_| JobError::Internal("failed to serialize job.list result".to_string()))
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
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

pub(crate) const JOB_SUBSCRIBE_DEFAULT_MAX_BYTES: usize = 16_384;
pub(crate) const JOB_SUBSCRIBE_MIN_MAX_BYTES: usize = 1;
pub(crate) const JOB_SUBSCRIBE_MAX_MAX_BYTES: usize = 32_768;
pub(crate) const JOB_SUBSCRIBE_DEFAULT_BATCH_MS: u64 = 100;
pub(crate) const JOB_SUBSCRIBE_MIN_BATCH_MS: u64 = 20;
pub(crate) const JOB_SUBSCRIBE_MAX_BATCH_MS: u64 = 500;

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct JobSubscribeParams {
    pub job_id: String,
    pub offset: u64,
    pub max_bytes: usize,
    pub batch_ms: u64,
}

/// Parses `job.subscribe` args for the streaming transport entry. Mirrors the
/// existing `job.tail` argument conventions and clamps soft bounds.
pub(crate) fn parse_job_subscribe_args(
    args: &Value,
) -> Result<JobSubscribeParams, JobError> {
    let job_id = parse_required_string(args, "job_id")?;
    let offset = parse_optional_u64(args, "offset")?.unwrap_or(0);
    let max_bytes = parse_optional_usize(args, "max_bytes")?
        .unwrap_or(JOB_SUBSCRIBE_DEFAULT_MAX_BYTES)
        .clamp(JOB_SUBSCRIBE_MIN_MAX_BYTES, JOB_SUBSCRIBE_MAX_MAX_BYTES);
    let batch_ms = parse_optional_u64(args, "batch_ms")?
        .unwrap_or(JOB_SUBSCRIBE_DEFAULT_BATCH_MS)
        .clamp(JOB_SUBSCRIBE_MIN_BATCH_MS, JOB_SUBSCRIBE_MAX_BATCH_MS);
    Ok(JobSubscribeParams {
        job_id,
        offset,
        max_bytes,
        batch_ms,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};

    static COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "abel-hostd-rpc-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn sample_request(tier: &str, tool_id: &str, preview_token: Option<&str>) -> RpcRequest {
        RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: "req-1".to_string(),
            effect_tier: tier.to_string(),
            tool_id: tool_id.to_string(),
            args: json!({ "sleep_ms": 10 }),
            deadline_ms: 2_000,
            preview_token: preview_token.map(str::to_string),
        }
    }

    #[tokio::test]
    async fn frame_round_trip_and_oversized_length_rejected_without_alloc() {
        let (mut client, mut server) = tokio::io::duplex(MAX_FRAME_BYTES + 1024);
        let value = json!({ "type": "ping", "n": 1 });
        let writer = tokio::spawn(async move {
            write_json_frame(&mut client, &value).await.unwrap();
            let mut client = client;
            client
                .write_all(&((MAX_FRAME_BYTES as u32 + 1).to_be_bytes()))
                .await
                .unwrap();
            client.flush().await.unwrap();
        });
        let first = read_json_frame(&mut server).await.unwrap().unwrap();
        assert_eq!(first["type"], "ping");
        let err = read_json_frame(&mut server).await.unwrap_err();
        assert!(matches!(err, FrameError::TooLarge(size) if size == MAX_FRAME_BYTES + 1));
        writer.await.unwrap();
    }

    #[tokio::test]
    async fn protocol_mismatch_and_gated_preview_token_gate() {
        let dir = temp_dir("gates");
        let service = HostService::new(dir.clone(), "a".repeat(64));
        let mut request = sample_request("read_only", "host.ping", None);
        request.protocol_version = 99;
        let response = service.execute_rpc(&request).await;
        assert_eq!(response.error_code.as_deref(), Some(ERR_PROTOCOL_MISMATCH));

        let request = sample_request("gated", "host.ping", None);
        let response = service.execute_rpc(&request).await;
        assert_eq!(
            response.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );

        let request = sample_request("gated", "host.ping", Some("   "));
        let response = service.execute_rpc(&request).await;
        assert_eq!(
            response.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );

        let request = sample_request("gated", "host.ping", Some("preview-ok"));
        let response = service.execute_rpc(&request).await;
        assert!(response.ok);
        assert_eq!(response.payload["pong"], true);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn unknown_tool_and_duplicate_request_handling() {
        let dir = temp_dir("tools");
        let service = HostService::new(dir.clone(), "a".repeat(64));
        let request = sample_request("read_only", "shell.exec", None);
        let response = service.execute_rpc(&request).await;
        assert_eq!(response.error_code.as_deref(), Some(ERR_TOOL_NOT_FOUND));
        assert_eq!(service.in_flight_count(), 0);

        let mut request = sample_request("read_only", "host.sleep", None);
        request.args = json!({ "sleep_ms": 5_000 });
        let service_clone = service.clone();
        let handle = tokio::spawn(async move { service_clone.execute_rpc(&request).await });
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert_eq!(service.in_flight_count(), 1);
        let cancel = ControlRequest {
            kind: "CANCEL".to_string(),
            protocol_version: Some(PROTOCOL_VERSION),
            request_id: Some("req-1".to_string()),
        };
        let control = service.handle_control(&cancel);
        assert_eq!(control.status, ERR_CANCELLED);
        assert_eq!(control.cancelled_count, 1);
        let response = tokio::time::timeout(Duration::from_secs(2), handle)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(response.error_code.as_deref(), Some(ERR_CANCELLED));
        assert_eq!(service.in_flight_count(), 0);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn estop_cancels_all_in_flight_requests() {
        let dir = temp_dir("estop");
        let service = HostService::new(dir.clone(), "a".repeat(64));
        let mut handles = Vec::new();
        for index in 0..2 {
            let mut request = sample_request("read_only", "host.sleep", None);
            request.request_id = format!("slow-{index}");
            request.args = json!({ "sleep_ms": 5_000 });
            let service_clone = service.clone();
            handles.push(tokio::spawn(async move { service_clone.execute_rpc(&request).await }));
        }
        tokio::time::sleep(Duration::from_millis(80)).await;
        assert_eq!(service.in_flight_count(), 2);
        let estop = ControlRequest {
            kind: "ESTOP".to_string(),
            protocol_version: Some(PROTOCOL_VERSION),
            request_id: None,
        };
        let control = service.handle_control(&estop);
        assert_eq!(control.status, ERR_ESTOP_TRIGGERED);
        assert_eq!(control.cancelled_count, 2);
        for handle in handles {
            let response = tokio::time::timeout(Duration::from_secs(2), handle)
                .await
                .unwrap()
                .unwrap();
            assert_eq!(response.error_code.as_deref(), Some(ERR_ESTOP_TRIGGERED));
        }
        assert_eq!(service.in_flight_count(), 0);
        let _ = std::fs::remove_dir_all(&dir);
    }

    fn job_service(root: &Path, job_config: JobConfig) -> Arc<HostService> {
        let state_dir = root.join("state");
        std::fs::create_dir_all(&state_dir).unwrap();
        HostService::new_with_job_config(state_dir, "a".repeat(64), job_config)
    }

    fn job_service_with_root(root: &Path) -> Arc<HostService> {
        job_service(
            root,
            JobConfig {
                allowed_roots: Some(vec![root.to_path_buf()]),
                ..JobConfig::default()
            },
        )
    }

    async fn job_rpc(
        service: &Arc<HostService>,
        peer: Option<&str>,
        request_id: &str,
        tier: &str,
        tool_id: &str,
        args: Value,
        preview_token: Option<&str>,
    ) -> RpcResponse {
        let request = RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: request_id.to_string(),
            effect_tier: tier.to_string(),
            tool_id: tool_id.to_string(),
            args,
            deadline_ms: 2_000,
            preview_token: preview_token.map(str::to_string),
        };
        service.execute_rpc_for_peer(peer, &request).await
    }

    async fn wait_job_payload<F: Fn(&Value) -> bool>(
        service: &Arc<HostService>,
        job_id: &str,
        timeout: Duration,
        predicate: F,
    ) -> Value {
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            let response = job_rpc(
                service,
                None,
                "req-status-poll",
                "read_only",
                "job.status",
                json!({ "job_id": job_id }),
                None,
            )
            .await;
            assert!(response.ok, "status failed: {:?}", response.error_code);
            if predicate(&response.payload) {
                return response.payload;
            }
            assert!(
                tokio::time::Instant::now() < deadline,
                "timed out polling job status; last={}",
                response.payload
            );
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    }

    #[tokio::test]
    async fn job_rpc_preview_start_status_tail_and_failure() {
        let root = temp_dir("job-flow");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let script = "printf 'rpc-out-中文\\n'; printf 'rpc-err\\n' >&2";
        let args = json!({
            "argv": ["/bin/sh", "-c", script],
            "cwd": cwd,
        });
        let preview = job_rpc(&service, None, "req-preview", "dry_run", "job.preview", args.clone(), None).await;
        assert!(preview.ok, "{:?}", preview.error_code);
        assert_eq!(preview.payload["max_runtime_sec"], 1_800);
        assert_eq!(preview.payload["args_sha256"].as_str().unwrap().len(), 64);
        let token = preview.payload["preview_token"].as_str().unwrap().to_string();

        let start = job_rpc(
            &service,
            None,
            "req-start",
            "gated",
            "job.start",
            json!({
                "client_job_key": "rpc-flow-1",
                "argv": ["/bin/sh", "-c", script],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert!(start.ok, "{:?}", start.error_code);
        assert_eq!(start.payload["state"], "RUNNING");
        let job_id = start.payload["job_id"].as_str().unwrap().to_string();

        let status = wait_job_payload(&service, &job_id, Duration::from_secs(5), |payload| {
            payload["state"] == "SUCCEEDED"
        })
        .await;
        assert_eq!(status["exit_code"], 0);
        let mut offset = 0u64;
        let mut collected = String::new();
        for _ in 0..200 {
            let tail = job_rpc(
                &service,
                None,
                "req-tail",
                "read_only",
                "job.tail",
                json!({ "job_id": job_id, "offset": offset, "max_bytes": 7 }),
                None,
            )
            .await;
            assert!(tail.ok, "{:?}", tail.error_code);
            let chunk = tail.payload["chunk"].as_str().unwrap();
            assert!(!chunk.contains('\u{FFFD}'));
            collected.push_str(chunk);
            offset = tail.payload["next_offset"].as_u64().unwrap();
            if tail.payload["eof"] == true {
                break;
            }
        }
        assert!(collected.contains("rpc-out-中文"), "collected={collected:?}");
        assert!(collected.contains("rpc-err"), "collected={collected:?}");
        assert!(job_rpc(
            &service,
            None,
            "req-tail-eof",
            "read_only",
            "job.tail",
            json!({ "job_id": job_id, "offset": offset }),
            None
        )
        .await
        .payload["eof"]
            == true);

        let fail_script = "printf 'failed\\n'; exit 9";
        let fail_preview = job_rpc(
            &service,
            None,
            "req-preview-fail",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", fail_script], "cwd": cwd }),
            None,
        )
        .await;
        let fail_token = fail_preview.payload["preview_token"].as_str().unwrap().to_string();
        let fail_start = job_rpc(
            &service,
            None,
            "req-start-fail",
            "gated",
            "job.start",
            json!({
                "client_job_key": "rpc-flow-fail",
                "argv": ["/bin/sh", "-c", fail_script],
                "cwd": cwd,
            }),
            Some(&fail_token),
        )
        .await;
        assert!(fail_start.ok);
        let fail_job_id = fail_start.payload["job_id"].as_str().unwrap().to_string();
        let failed = wait_job_payload(&service, &fail_job_id, Duration::from_secs(5), |payload| {
            payload["state"] == "FAILED"
        })
        .await;
        assert_eq!(failed["exit_code"], 9);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_rpc_preview_mismatch_replay_and_peer_binding() {
        let root = temp_dir("job-mismatch");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let script = "sleep 30";
        let preview = job_rpc(
            &service,
            Some("peer-a"),
            "req-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", script], "cwd": cwd }),
            None,
        )
        .await;
        assert!(preview.ok);
        let token = preview.payload["preview_token"].as_str().unwrap().to_string();

        let tampered = job_rpc(
            &service,
            Some("peer-a"),
            "req-tampered",
            "gated",
            "job.start",
            json!({
                "client_job_key": "mismatch-1",
                "argv": ["/bin/sh", "-c", "sleep 31"],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert_eq!(tampered.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));

        let wrong_peer = job_rpc(
            &service,
            Some("peer-b"),
            "req-peer",
            "gated",
            "job.start",
            json!({
                "client_job_key": "mismatch-1",
                "argv": ["/bin/sh", "-c", script],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert_eq!(wrong_peer.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));

        let start_args = json!({
            "client_job_key": "mismatch-1",
            "argv": ["/bin/sh", "-c", script],
            "cwd": cwd,
        });
        let started = job_rpc(
            &service,
            Some("peer-a"),
            "req-start",
            "gated",
            "job.start",
            start_args.clone(),
            Some(&token),
        )
        .await;
        assert!(started.ok, "{:?}", started.error_code);
        let replay = job_rpc(
            &service,
            Some("peer-a"),
            "req-replay",
            "gated",
            "job.start",
            json!({
                "client_job_key": "mismatch-2",
                "argv": ["/bin/sh", "-c", script],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert_eq!(replay.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));
        let listed = job_rpc(&service, None, "req-list", "read_only", "job.list", json!({}), None).await;
        assert_eq!(listed.payload["jobs"].as_array().unwrap().len(), 1);

        let job_id = started.payload["job_id"].as_str().unwrap().to_string();
        let cancel = job_rpc(
            &service,
            None,
            "req-cancel",
            "dry_run",
            "job.cancel",
            json!({ "job_id": job_id }),
            None,
        )
        .await;
        assert_eq!(cancel.payload["state"], "CANCELED");
        assert_eq!(cancel.payload["already_terminal"], false);
        let cancel_again = job_rpc(
            &service,
            None,
            "req-cancel-again",
            "dry_run",
            "job.cancel",
            json!({ "job_id": job_id }),
            None,
        )
        .await;
        assert_eq!(cancel_again.payload["already_terminal"], true);

        let short_root = temp_dir("job-expire");
        let short_service = job_service(
            &short_root,
            JobConfig {
                allowed_roots: Some(vec![short_root.clone()]),
                preview_ttl_ms: 30,
                max_active_jobs: 4,
                ..JobConfig::default()
            },
        );
        let short_cwd = short_root.to_string_lossy().to_string();
        let expired = job_rpc(
            &short_service,
            None,
            "req-preview-exp",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "sleep 1"], "cwd": short_cwd }),
            None,
        )
        .await;
        let expired_token = expired.payload["preview_token"].as_str().unwrap().to_string();
        tokio::time::sleep(Duration::from_millis(70)).await;
        let expired_start = job_rpc(
            &short_service,
            None,
            "req-start-exp",
            "gated",
            "job.start",
            json!({
                "client_job_key": "expired-1",
                "argv": ["/bin/sh", "-c", "sleep 1"],
                "cwd": short_cwd,
            }),
            Some(&expired_token),
        )
        .await;
        assert_eq!(expired_start.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));
        let _ = std::fs::remove_dir_all(&short_root);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_rpc_cwd_denied_limit_duplicate_and_not_found() {
        let root = temp_dir("job-limits");
        let service = job_service(
            &root,
            JobConfig {
                allowed_roots: Some(vec![root.clone()]),
                preview_ttl_ms: 120_000,
                max_active_jobs: 2,
                ..JobConfig::default()
            },
        );
        let cwd = root.to_string_lossy().to_string();
        let missing = root.join("missing-dir");
        let denied_missing = job_rpc(
            &service,
            None,
            "req-cwd-missing",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "true"], "cwd": missing.to_string_lossy() }),
            None,
        )
        .await;
        assert_eq!(denied_missing.error_code.as_deref(), Some(ERR_JOB_CWD_DENIED));
        let denied_outside = job_rpc(
            &service,
            None,
            "req-cwd-outside",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "true"], "cwd": "/" }),
            None,
        )
        .await;
        assert_eq!(denied_outside.error_code.as_deref(), Some(ERR_JOB_CWD_DENIED));

        let mut job_ids = Vec::new();
        for index in 0..2 {
            let preview = job_rpc(
                &service,
                None,
                &format!("req-prev-{index}"),
                "dry_run",
                "job.preview",
                json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
                None,
            )
            .await;
            let token = preview.payload["preview_token"].as_str().unwrap().to_string();
            let started = job_rpc(
                &service,
                None,
                &format!("req-start-{index}"),
                "gated",
                "job.start",
                json!({
                    "client_job_key": format!("limit-key-{index}"),
                    "argv": ["/bin/sh", "-c", "sleep 30"],
                    "cwd": cwd,
                }),
                Some(&token),
            )
            .await;
            assert!(started.ok, "{:?}", started.error_code);
            job_ids.push(started.payload["job_id"].as_str().unwrap().to_string());
        }
        let duplicate_preview = job_rpc(
            &service,
            None,
            "req-prev-dup",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
            None,
        )
        .await;
        let duplicate_token = duplicate_preview.payload["preview_token"].as_str().unwrap().to_string();
        let duplicate = job_rpc(
            &service,
            None,
            "req-dup",
            "gated",
            "job.start",
            json!({
                "client_job_key": "limit-key-0",
                "argv": ["/bin/sh", "-c", "sleep 30"],
                "cwd": cwd,
            }),
            Some(&duplicate_token),
        )
        .await;
        assert_eq!(duplicate.error_code.as_deref(), Some(ERR_JOB_DUPLICATE_CLIENT_KEY));

        let third_preview = job_rpc(
            &service,
            None,
            "req-prev-third",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
            None,
        )
        .await;
        let third_token = third_preview.payload["preview_token"].as_str().unwrap().to_string();
        let third = job_rpc(
            &service,
            None,
            "req-third",
            "gated",
            "job.start",
            json!({
                "client_job_key": "limit-key-3",
                "argv": ["/bin/sh", "-c", "sleep 30"],
                "cwd": cwd,
            }),
            Some(&third_token),
        )
        .await;
        assert_eq!(third.error_code.as_deref(), Some(ERR_JOB_LIMIT_EXCEEDED));

        let by_key = job_rpc(
            &service,
            None,
            "req-by-key",
            "read_only",
            "job.status",
            json!({ "client_job_key": "limit-key-0" }),
            None,
        )
        .await;
        assert_eq!(by_key.payload["job_id"], job_ids[0]);

        for job_id in &job_ids {
            let cancel = job_rpc(
                &service,
                None,
                "req-cleanup-cancel",
                "dry_run",
                "job.cancel",
                json!({ "job_id": job_id }),
                None,
            )
            .await;
            assert_eq!(cancel.payload["state"], "CANCELED");
        }
        let listed = job_rpc(
            &service,
            None,
            "req-list-one",
            "read_only",
            "job.list",
            json!({ "limit": 1 }),
            None,
        )
        .await;
        assert_eq!(listed.payload["jobs"].as_array().unwrap().len(), 1);

        let not_found_status = job_rpc(
            &service,
            None,
            "req-nf-status",
            "read_only",
            "job.status",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert_eq!(not_found_status.error_code.as_deref(), Some(ERR_JOB_NOT_FOUND));
        let not_found_tail = job_rpc(
            &service,
            None,
            "req-nf-tail",
            "read_only",
            "job.tail",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert_eq!(not_found_tail.error_code.as_deref(), Some(ERR_JOB_NOT_FOUND));
        let not_found_cancel = job_rpc(
            &service,
            None,
            "req-nf-cancel",
            "dry_run",
            "job.cancel",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert_eq!(not_found_cancel.error_code.as_deref(), Some(ERR_JOB_NOT_FOUND));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_rpc_estop_control_kills_active_jobs() {
        let root = temp_dir("job-estop");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let mut job_ids = Vec::new();
        for index in 0..2 {
            let preview = job_rpc(
                &service,
                None,
                "req-prev-estop",
                "dry_run",
                "job.preview",
                json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
                None,
            )
            .await;
            let token = preview.payload["preview_token"].as_str().unwrap().to_string();
            let started = job_rpc(
                &service,
                None,
                "req-start-estop",
                "gated",
                "job.start",
                json!({
                    "client_job_key": format!("estop-key-{index}"),
                    "argv": ["/bin/sh", "-c", "sleep 30"],
                    "cwd": cwd,
                }),
                Some(&token),
            )
            .await;
            assert!(started.ok, "{:?}", started.error_code);
            job_ids.push(started.payload["job_id"].as_str().unwrap().to_string());
        }
        let estop = ControlRequest {
            kind: "ESTOP".to_string(),
            protocol_version: Some(PROTOCOL_VERSION),
            request_id: None,
        };
        let control = service.handle_control(&estop);
        assert_eq!(control.status, ERR_ESTOP_TRIGGERED);
        assert_eq!(control.cancelled_count, 2);
        for job_id in &job_ids {
            let status = job_rpc(
                &service,
                None,
                "req-estop-status",
                "read_only",
                "job.status",
                json!({ "job_id": job_id }),
                None,
            )
            .await;
            assert_eq!(status.payload["state"], "KILLED_BY_ESTOP");
        }
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn pair_response_carries_optional_host_label_and_error_omits_it() {
        let dir = temp_dir("pair-host-label");
        let host_id = "a".repeat(64);
        let service = HostService::new_with_job_config_and_label(
            dir.clone(),
            host_id.clone(),
            JobConfig::default(),
            Some(" 批次4A直连主机\n ".to_string()),
        );
        assert_eq!(service.host_label(), Some("批次4A直连主机"));
        let ticket = service
            .pairing()
            .open_ticket_with_host_label(
                &dir,
                &host_id,
                120,
                None,
                None,
                Some("批次4A直连主机".to_string()),
            )
            .unwrap();
        let bad = PairRequest {
            kind: "pair".to_string(),
            protocol_version: PROTOCOL_VERSION,
            pair_token: "wrong-token".to_string(),
            device_label: "sdk_gphone64_x86_64".to_string(),
            strongbox_pubkey_spki_b64: None,
        };
        let error = service.handle_pair(&"c".repeat(64), &bad);
        assert!(!error.ok);
        assert_eq!(error.host_label, None);
        let error_json = serde_json::to_value(&error).unwrap();
        assert!(error_json.get("host_label").is_none());

        let good = PairRequest {
            kind: "pair".to_string(),
            protocol_version: PROTOCOL_VERSION,
            pair_token: ticket.pair_token.clone(),
            device_label: "sdk_gphone64_x86_64".to_string(),
            strongbox_pubkey_spki_b64: None,
        };
        let response = service.handle_pair(&"b".repeat(64), &good);
        assert!(response.ok);
        assert_eq!(response.host_label.as_deref(), Some("批次4A直连主机"));
        let response_json = serde_json::to_value(&response).unwrap();
        assert_eq!(response_json["host_label"], "批次4A直连主机");
        let _ = std::fs::remove_dir_all(&dir);
    }

    fn argv(items: &[&str]) -> Vec<String> {
        items.iter().map(|item| (*item).to_string()).collect()
    }

    #[test]
    fn classify_argv_hard_deny_matrix() {
        let cases: Vec<Vec<&str>> = vec![
            vec!["sudo", "id"],
            vec!["/usr/bin/sudo", "id"],
            vec!["doas", "id"],
            vec!["su", "-c", "id"],
            vec!["pkexec", "id"],
            vec!["runas", "/user:admin", "cmd"],
            vec!["rm", "-rf", "/"],
            vec!["/bin/rm", "-fr", "/"],
            vec!["rm", "-r", "-f", "/etc"],
            vec!["rm", "--recursive", "--force", "/boot"],
            vec!["rm", "-rf", "/*"],
            vec!["rm", "-rf", "~"],
            vec!["rm", "-rf", "$HOME"],
            vec!["rm", "-rf", "/usr"],
            vec!["rm", "-rf", "/dev"],
            vec!["chmod", "777", "/"],
            vec!["chmod", "0777", "/etc"],
            vec!["chmod", "a+rwx", "/sys"],
            vec!["tee", "/etc/passwd"],
            vec!["cp", "payload", "/etc/passwd"],
            vec!["mv", "payload", "~/.ssh/authorized_keys"],
            vec!["sh", "-c", "echo key >> ~/.ssh/authorized_keys"],
            vec!["sh", "-c", "echo pwn > /etc/passwd"],
            vec!["sh", "-c", "sudo id"],
            vec!["sh", "-c", "rm -rf /"],
            vec!["cat", "identity.key"],
            vec!["cat", "/home/user/.abel/identity.key"],
            vec!["cat", "registry.lock.json"],
            vec!["dd", "if=/dev/zero", "of=/dev/null"],
            vec!["shutdown", "-h", "now"],
            vec!["reboot"],
            vec!["env", "sudo", "id"],
            vec!["env", "VAR=1", "sudo", "id"],
            vec!["command", "sudo", "id"],
            vec!["xargs", "sudo", "id"],
            vec!["/usr/bin/env", "-i", "rm", "-rf", "/"],
            vec!["timeout", "5", "sudo", "id"],
        ];
        for case in cases {
            let decision = classify_argv(&argv(&case));
            assert!(
                matches!(decision, ArgvDecision::HardDeny(_)),
                "expected HardDeny for {case:?}, got {decision:?}"
            );
        }
    }

    #[test]
    fn classify_argv_force_gated_matrix() {
        let cases: Vec<Vec<&str>> = vec![
            vec!["python3", "-c", "print(1)"],
            vec!["python", "-c", "print(1)"],
            vec!["node", "-e", "1+1"],
            vec!["perl", "-e", "print 1"],
            vec!["ruby", "-e", "puts 1"],
            vec!["php", "-r", "echo 1;"],
            vec!["sh", "-c", "echo hi"],
            vec!["bash", "-lc", "echo hi"],
            vec!["cmd", "/c", "dir"],
            vec!["powershell", "-Command", "Get-ChildItem"],
            vec!["zsh", "-c", "echo hi"],
            vec!["awk", "BEGIN{system(\"id\")}"],
            vec!["gawk", "BEGIN { system(\"id\") }"],
            vec!["sed", "-i", "s/a/b/", "file.txt"],
            vec!["echo", "hi", "|", "cat"],
            vec!["echo", "hi", "&&", "id"],
            vec!["echo", "hi", ";", "id"],
            vec!["echo", "hi", ">", "out.txt"],
            vec!["echo", "hi", ">>", "out.txt"],
            vec!["echo", "$(id)"],
            vec!["echo", "`id`"],
            vec!["curl", "https://example.invalid"],
            vec!["wget", "https://example.invalid"],
            vec!["ssh", "host"],
            vec!["scp", "a", "host:/tmp"],
            vec!["rsync", "a", "host:/tmp"],
            vec!["nc", "host", "80"],
            vec!["ncat", "host", "80"],
            vec!["git", "push", "origin", "main"],
            vec!["git", "-C", "repo", "push", "origin", "main"],
            vec!["docker", "ps"],
            vec!["systemctl", "status"],
            vec!["/usr/bin/python3", "-c", "print(1)"],
            vec!["env", "python3", "-c", "print(1)"],
        ];
        for case in cases {
            let decision = classify_argv(&argv(&case));
            assert!(
                matches!(decision, ArgvDecision::ForceGated(_)),
                "expected ForceGated for {case:?}, got {decision:?}"
            );
        }
    }

    #[test]
    fn classify_argv_allow_matrix() {
        let cases: Vec<Vec<&str>> = vec![
            vec!["git", "status"],
            vec!["git", "diff", "--stat"],
            vec!["ls", "-la"],
            vec!["grep", "-rnE", "foo", "src/"],
            vec!["cargo", "test", "--offline"],
            vec!["cargo", "build", "--release"],
            vec!["git", "log", "--oneline", "-5"],
        ];
        for case in cases {
            let decision = classify_argv(&argv(&case));
            assert!(
                matches!(decision, ArgvDecision::Allow),
                "expected Allow for {case:?}, got {decision:?}"
            );
        }
    }

    #[test]
    fn credential_mask_redacts_sensitive_assignments_and_preserves_normal_args() {
        let masked = credential_mask(
            "token=abc123 Authorization: Bearer xyz password=12345 sk-1234567890abcdef echo ok",
        );
        assert!(!masked.contains("abc123"));
        assert!(!masked.contains("xyz"));
        assert!(!masked.contains("12345"));
        assert!(!masked.contains("1234567890abcdef"));
        assert!(masked.contains("token=<redacted>"));
        assert!(masked.contains("Authorization: <redacted>"));
        assert!(masked.contains("password=<redacted>"));
        assert!(masked.contains("sk-<redacted>"));
        assert!(masked.ends_with("echo ok"));

        let normal = "echo tokenized monkey=banana task-12345678 sk-short 中文 参数";
        assert_eq!(credential_mask(normal), normal);

        let utf8 = credential_mask("Secret: 中文秘密值 echo 完成");
        assert!(utf8.contains("Secret: <redacted>"));
        assert!(utf8.contains("echo 完成"));
        assert!(!utf8.contains("中文秘密值"));
    }

    #[test]
    fn argv_deny_sample_is_bounded_on_utf8_boundary() {
        let long = "中文".repeat(40);
        let sample = argv_deny_sample(&argv(&["sudo", &long]));
        assert!(sample.len() <= MAX_ARGV_DENY_SAMPLE_BYTES);
        assert!(sample.starts_with("sudo 中文"));
        assert!(std::str::from_utf8(sample.as_bytes()).is_ok());
    }

    #[tokio::test]
    async fn host_doctor_sample_masks_credentials_and_respects_utf8_byte_bound() {
        let root = temp_dir("argv-masked-doctor");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let long_chinese = "中文参数".repeat(20);

        let denied = job_rpc(
            &service,
            None,
            "req-argv-masked-doctor",
            "read_only",
            "job.preview",
            json!({
                "argv": [
                    "sudo",
                    "sk-1234567890abcdef",
                    "token=mysecret123",
                    "Authorization: Bearer supersecret123",
                    long_chinese,
                ],
                "cwd": cwd,
            }),
            None,
        )
        .await;
        assert_eq!(denied.error_code.as_deref(), Some(ERR_ARGV_DENIED));
        assert_eq!(service.argv_deny_hits(), 1);

        let doctor = job_rpc(
            &service,
            None,
            "req-argv-masked-doctor-read",
            "read_only",
            "host.doctor",
            json!({}),
            None,
        )
        .await;
        assert!(doctor.ok, "{:?}", doctor.error_code);
        let sample = doctor.payload["last_argv_deny_sample"]
            .as_str()
            .expect("doctor exposes deny sample");
        assert!(!sample.contains("supersecret123"));
        assert!(!sample.contains("mysecret123"));
        assert!(!sample.contains("1234567890abcdef"));
        assert!(sample.contains("<redacted>"));
        assert!(sample.len() <= MAX_ARGV_DENY_SAMPLE_BYTES);
        assert!(std::str::from_utf8(sample.as_bytes()).is_ok());
        assert_eq!(sample, masked_argv_deny_sample(&argv(&[
            "sudo",
            "sk-1234567890abcdef",
            "token=mysecret123",
            "Authorization: Bearer supersecret123",
            &long_chinese,
        ])));

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_argv_policy_enforces_preview_and_start_with_diagnostics() {
        let root = temp_dir("argv-policy");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();

        let hard_preview = job_rpc(
            &service,
            None,
            "req-argv-hard-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": ["sudo", "id"], "cwd": cwd }),
            None,
        )
        .await;
        assert_eq!(hard_preview.error_code.as_deref(), Some(ERR_ARGV_DENIED));
        assert!(hard_preview.payload.get("preview_token").is_none());

        let hard_start = job_rpc(
            &service,
            None,
            "req-argv-hard-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "argv-hard-key",
                "argv": ["/bin/sh", "-c", "echo pwn > /etc/passwd"],
                "cwd": cwd,
            }),
            Some("arbitrary-token"),
        )
        .await;
        assert_eq!(hard_start.error_code.as_deref(), Some(ERR_ARGV_DENIED));
        assert_eq!(service.argv_deny_hits(), 2);
        let sample = service.last_argv_deny_sample().expect("deny sample");
        assert!(!sample.is_empty());
        assert!(sample.len() <= 64, "sample bytes too long: {}", sample.len());
        assert!(sample.chars().count() <= 64);

        let doctor = job_rpc(
            &service,
            None,
            "req-argv-doctor",
            "read_only",
            "host.doctor",
            json!({}),
            None,
        )
        .await;
        assert!(doctor.ok, "{:?}", doctor.error_code);
        assert_eq!(doctor.payload["argv_deny_hits"].as_u64(), Some(2));
        assert_eq!(
            doctor.payload["last_argv_deny_sample"].as_str(),
            Some(sample.as_str())
        );

        let masked_start = job_rpc(
            &service,
            None,
            "req-argv-masked-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "argv-py-key",
                "argv": ["python3", "-c", "print(1)"],
                "cwd": cwd,
            }),
            None,
        )
        .await;
        assert_eq!(
            masked_start.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );

        let preview = job_rpc(
            &service,
            None,
            "req-argv-py-preview",
            "read_only",
            "job.preview",
            json!({ "argv": ["python3", "-c", "print(1)"], "cwd": cwd }),
            None,
        )
        .await;
        assert!(preview.ok, "{:?}", preview.error_code);
        let token = preview.payload["preview_token"]
            .as_str()
            .expect("preview token issued")
            .to_string();
        assert!(!token.is_empty());

        let started = job_rpc(
            &service,
            None,
            "req-argv-py-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "argv-py-key",
                "argv": ["python3", "-c", "print(1)"],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert!(started.ok, "{:?}", started.error_code);
        let job_id = started.payload["job_id"]
            .as_str()
            .expect("job_id present")
            .to_string();
        let status = wait_job_payload(&service, &job_id, Duration::from_secs(5), |payload| {
            payload["state"] == "SUCCEEDED"
        })
        .await;
        assert_eq!(status["exit_code"], 0);
        assert_eq!(service.argv_deny_hits(), 2);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn host_manifest_is_read_only_and_does_not_consume_preview_token() {
        let root = temp_dir("manifest-rpc");
        let service = job_service_with_root(&root);
        let manifest = job_rpc(
            &service,
            None,
            "req-manifest",
            "read_only",
            "host.manifest",
            json!({}),
            None,
        )
        .await;
        assert!(manifest.ok, "{:?}", manifest.error_code);
        let payload = &manifest.payload;
        assert_eq!(payload["schema_version"], 1);
        assert_eq!(payload["hostd_version"], crate::version());
        assert!(payload["tools"].as_object().map(|map| map.len() >= 10).unwrap_or(false));
        assert!(payload["rpcs"].as_array().map(|items| !items.is_empty()).unwrap_or(false));
        assert_eq!(payload["security_invariants"]["two_tier_argv_policy"], true);
        assert_eq!(payload["security_invariants"]["fail_closed_approval"], true);
        assert_eq!(payload["security_invariants"]["hard_clamps_enforced"], true);
        assert_eq!(payload["soft_params"]["max_active_jobs"]["effective"], 4);
        assert_eq!(payload["soft_params"]["max_active_jobs"]["clamped"], false);
        assert!(payload["resolved_paths"]["state_dir"].as_str().is_some());
        assert_eq!(payload["resolved_paths"]["bind_addr"], "127.0.0.1:0");

        let cwd = root.to_string_lossy().to_string();
        let preview = job_rpc(
            &service,
            None,
            "req-manifest-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/echo", "ok"], "cwd": cwd }),
            None,
        )
        .await;
        assert!(preview.ok, "{:?}", preview.error_code);
        let token = preview.payload["preview_token"].as_str().unwrap().to_string();
        let manifest_again = job_rpc(
            &service,
            None,
            "req-manifest-2",
            "read_only",
            "host.manifest",
            json!({}),
            None,
        )
        .await;
        assert!(manifest_again.ok, "{:?}", manifest_again.error_code);
        let started = job_rpc(
            &service,
            None,
            "req-manifest-start",
            "gated",
            "job.start",
            json!({
                "client_job_key": "manifest-key",
                "argv": ["/bin/echo", "ok"],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert!(started.ok, "{:?}", started.error_code);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_subscribe_manifest_registration_and_direct_call_error() {
        let root = temp_dir("job-subscribe");
        let service = job_service_with_root(&root);
        let manifest = job_rpc(
            &service,
            None,
            "req-manifest-sub",
            "read_only",
            "host.manifest",
            json!({}),
            None,
        )
        .await;
        assert!(manifest.ok, "{:?}", manifest.error_code);
        let rpcs = manifest.payload["rpcs"].as_array().expect("rpcs array");
        let entry = rpcs
            .iter()
            .find(|entry| entry["tool_id"] == "job.subscribe")
            .unwrap_or_else(|| panic!("job.subscribe missing from manifest: {rpcs:?}"));
        assert_eq!(entry["effect_tier"], "read_only");

        let direct = job_rpc(
            &service,
            None,
            "req-subscribe-direct",
            "read_only",
            "job.subscribe",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert!(!direct.ok);
        assert_eq!(direct.error_code.as_deref(), Some(ERR_INVALID_REQUEST));
        assert!(direct
            .message
            .as_deref()
            .map(|message| message.contains("stream"))
            .unwrap_or(false));

        let params = parse_job_subscribe_args(&json!({ "job_id": "job-1" })).unwrap();
        assert_eq!(params.job_id, "job-1");
        assert_eq!(params.offset, 0);
        assert_eq!(params.max_bytes, JOB_SUBSCRIBE_DEFAULT_MAX_BYTES);
        assert_eq!(params.batch_ms, JOB_SUBSCRIBE_DEFAULT_BATCH_MS);
        let clamped = parse_job_subscribe_args(&json!({
            "job_id": "job-1",
            "offset": 7,
            "max_bytes": 999_999,
            "batch_ms": 1,
        }))
        .unwrap();
        assert_eq!(clamped.offset, 7);
        assert_eq!(clamped.max_bytes, JOB_SUBSCRIBE_MAX_MAX_BYTES);
        assert_eq!(clamped.batch_ms, JOB_SUBSCRIBE_MIN_BATCH_MS);
        let missing = parse_job_subscribe_args(&json!({})).unwrap_err();
        assert_eq!(missing.code(), ERR_INVALID_REQUEST);
        let _ = std::fs::remove_dir_all(&root);
    }

}
