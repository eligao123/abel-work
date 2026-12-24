//! Hidden CLI adapters around the approval broker:
//! - `__hook-gate --broker <uds>`: Claude Code PreToolUse hook gate (Fail-Closed exit 2)
//! - `__mcp-broker-stdio --broker <uds>`: minimal JSON-RPC 2.0 stdio MCP server

use super::uds_ipc::{send_proposal, MAX_IPC_LINE_BYTES};
use super::{
    now_unix_ms, sanitize_broker_text, BrokerDecision, ToolProposal,
};
use serde_json::{json, Value};
use std::io::{BufRead, Read, Write};
use std::path::Path;
use std::time::Duration;

pub const EXIT_OK: u8 = 0;
pub const EXIT_HOOK_DENIED: u8 = 2;
pub const MAX_STDIO_LINE_BYTES: usize = MAX_IPC_LINE_BYTES;

const DEFAULT_BROKER_TIMEOUT_MS: u64 = 2_000;
const MIN_BROKER_TIMEOUT_MS: u64 = 50;
const MAX_BROKER_TIMEOUT_MS: u64 = 30_000;

fn broker_timeout() -> Duration {
    let millis = std::env::var("ABEL_BROKER_TIMEOUT_MS")
        .ok()
        .and_then(|value| value.parse::<u64>().ok())
        .filter(|value| (MIN_BROKER_TIMEOUT_MS..=MAX_BROKER_TIMEOUT_MS).contains(value))
        .unwrap_or(DEFAULT_BROKER_TIMEOUT_MS);
    Duration::from_millis(millis)
}

fn write_stderr_line(line: &str) {
    let stderr = std::io::stderr();
    let mut lock = stderr.lock();
    let _ = writeln!(lock, "{line}");
}

fn hook_denied(code: &str, reason: &str) -> u8 {
    let safe_code = sanitize_broker_text(code, 64);
    let safe_reason = sanitize_broker_text(reason, 256);
    write_stderr_line(&format!("ABEL_HOOK_DENIED: {safe_code}: {safe_reason}"));
    EXIT_HOOK_DENIED
}

fn read_stdin_bounded(max_bytes: usize) -> Result<Vec<u8>, ()> {
    let stdin = std::io::stdin();
    let mut limited = Read::take(stdin.lock(), (max_bytes as u64).saturating_add(1));
    let mut buffer = Vec::new();
    match limited.read_to_end(&mut buffer) {
        Ok(_) => {
            if buffer.len() > max_bytes {
                Err(())
            } else {
                Ok(buffer)
            }
        }
        Err(_) => Err(()),
    }
}

/// Runs the Claude Code `PreToolUse` hook gate. Only an explicit `Allow`
/// decision returns 0 with permission JSON; everything else exits 2.
pub fn run_hook_gate(broker_uds: &Path) -> u8 {
    let raw = match read_stdin_bounded(MAX_STDIO_LINE_BYTES) {
        Ok(raw) => raw,
        Err(_) => return hook_denied("DENY_INVALID_HOOK_INPUT", "hook input rejected"),
    };
    let value: Value = match serde_json::from_slice(&raw) {
        Ok(value) => value,
        Err(_) => return hook_denied("DENY_INVALID_HOOK_INPUT", "malformed hook JSON"),
    };
    if let Some(event_name) = value.get("hook_event_name").and_then(Value::as_str) {
        if event_name != "PreToolUse" {
            return hook_denied("DENY_UNEXPECTED_HOOK", "unexpected hook event");
        }
    }
    let tool_name = match value
        .get("tool_name")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|name| !name.is_empty())
    {
        Some(name) => name.to_string(),
        None => return hook_denied("DENY_INVALID_HOOK_INPUT", "tool_name is required"),
    };
    let tool_input = match value.get("tool_input") {
        Some(input) if input.is_object() => input.clone(),
        _ => return hook_denied("DENY_INVALID_HOOK_INPUT", "tool_input object is required"),
    };
    let session_id = value
        .get("session_id")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let proposal_id = value
        .get("tool_use_id")
        .and_then(Value::as_str)
        .filter(|id| !id.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| format!("claude-hook-{}-{}", std::process::id(), now_unix_ms()));
    let proposal = ToolProposal {
        proposal_id,
        session_id,
        backend_kind: "claude_code".to_string(),
        tool_name,
        args: tool_input,
        workspace_base_rev: String::new(),
        data_egress_scope: "local_only".to_string(),
    };

    match send_proposal(broker_uds, &proposal, broker_timeout()) {
        Ok(BrokerDecision::Allow { approval_id, .. }) => {
            let safe_approval = sanitize_broker_text(&approval_id, 128);
            let allow_output = json!({
                "hookSpecificOutput": {
                    "hookEventName": "PreToolUse",
                    "permissionDecision": "allow",
                    "permissionDecisionReason": format!("approved by Abel broker: {safe_approval}")
                },
                "approval_id": safe_approval
            });
            let serialized = match serde_json::to_string(&allow_output) {
                Ok(serialized) => serialized,
                Err(_) => return hook_denied("DENY_INTERNAL", "failed to encode hook output"),
            };
            let stdout = std::io::stdout();
            let mut lock = stdout.lock();
            if writeln!(lock, "{serialized}").is_err() || lock.flush().is_err() {
                return EXIT_HOOK_DENIED;
            }
            EXIT_OK
        }
        Ok(BrokerDecision::Deny { code, reason }) => hook_denied(&code, &reason),
        Err(_) => hook_denied("DENY_BROKER_UNAVAILABLE", "approval broker unavailable or timed out"),
    }
}

enum BoundedLine {
    Eof,
    Line(Vec<u8>),
    TooLarge,
}

fn read_bounded_line<R: BufRead>(
    reader: &mut R,
    max_bytes: usize,
) -> std::io::Result<BoundedLine> {
    let mut out = Vec::new();
    let mut too_large = false;
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            if too_large {
                return Ok(BoundedLine::TooLarge);
            }
            if out.is_empty() {
                return Ok(BoundedLine::Eof);
            }
            return Ok(BoundedLine::Line(out));
        }
        let newline = available.iter().position(|byte| *byte == b'\n');
        let consume_len = newline.map(|pos| pos + 1).unwrap_or(available.len());
        if !too_large {
            if out.len().saturating_add(consume_len) > max_bytes {
                too_large = true;
            } else {
                out.extend_from_slice(&available[..consume_len]);
            }
        }
        reader.consume(consume_len);
        if newline.is_some() {
            if too_large {
                return Ok(BoundedLine::TooLarge);
            }
            return Ok(BoundedLine::Line(out));
        }
    }
}

fn write_json_line<W: Write>(out: &mut W, value: &Value) -> std::io::Result<()> {
    let serialized = serde_json::to_string(value)
        .map_err(|_| std::io::Error::new(std::io::ErrorKind::InvalidData, "json encode failed"))?;
    out.write_all(serialized.as_bytes())?;
    out.write_all(b"\n")?;
    out.flush()
}

fn jsonrpc_error(id: Value, code: i64, message: &str) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": {
            "code": code,
            "message": message
        }
    })
}

fn tool_definitions() -> Value {
    json!([
        {
            "name": "Bash",
            "description": "Approval-gated shell command through Abel broker",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "command": { "type": "string" },
                    "preview_token": { "type": "string" }
                },
                "required": ["command"]
            }
        },
        {
            "name": "Write",
            "description": "Approval-gated file write through Abel broker",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": { "type": "string" },
                    "content": { "type": "string" },
                    "preview_token": { "type": "string" }
                },
                "required": ["path", "content"]
            }
        },
        {
            "name": "Edit",
            "description": "Approval-gated file edit through Abel broker",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "path": { "type": "string" },
                    "preview_token": { "type": "string" }
                },
                "required": ["path"]
            }
        },
        {
            "name": "WebFetch",
            "description": "Approval-gated web fetch through Abel broker",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "url": { "type": "string" },
                    "preview_token": { "type": "string" }
                },
                "required": ["url"]
            }
        },
        {
            "name": "abel_gate",
            "description": "Generic approval-gated tool call through Abel broker",
            "inputSchema": {
                "type": "object",
                "additionalProperties": true
            }
        }
    ])
}

fn denied_tool_result(code: &str, reason: &str) -> Value {
    let safe_code = sanitize_broker_text(code, 64);
    let safe_reason = sanitize_broker_text(reason, 256);
    let wrapped = json!({
        "untrusted": true,
        "denied": true,
        "code": safe_code,
        "reason": safe_reason
    });
    json!({
        "isError": true,
        "untrusted": true,
        "content": [
            {
                "type": "text",
                "text": wrapped.to_string()
            }
        ],
        "structuredContent": wrapped
    })
}

fn id_to_string(id: &Value) -> String {
    match id {
        Value::String(value) => value.clone(),
        other => other.to_string(),
    }
}

fn handle_tools_call(broker_uds: &Path, params: &Value) -> Value {
    let tool_name = params
        .get("name")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or("")
        .to_string();
    if tool_name.is_empty() {
        return denied_tool_result("DENY_INVALID_PROPOSAL", "tool name is required");
    }
    let args = match params.get("arguments") {
        None | Some(Value::Null) => json!({}),
        Some(value) => value.clone(),
    };
    let proposal_id = params
        .get("id")
        .map(|id| format!("mcp-call-{}", id_to_string(id)))
        .unwrap_or_else(|| format!("mcp-call-{}", now_unix_ms()));
    let session_id = params
        .pointer("/_meta/session_id")
        .and_then(Value::as_str)
        .unwrap_or("mcp-stdio")
        .to_string();
    let workspace_base_rev = params
        .pointer("/_meta/workspace_base_rev")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let data_egress_scope = params
        .pointer("/_meta/data_egress_scope")
        .and_then(Value::as_str)
        .unwrap_or("local_only")
        .to_string();
    let proposal = ToolProposal {
        proposal_id,
        session_id,
        backend_kind: "codex".to_string(),
        tool_name,
        args,
        workspace_base_rev,
        data_egress_scope,
    };

    match send_proposal(broker_uds, &proposal, broker_timeout()) {
        Ok(BrokerDecision::Allow {
            approval_id,
            result_json,
        }) => {
            let safe_approval = sanitize_broker_text(&approval_id, 128);
            let wrapped = json!({
                "untrusted": true,
                "approval_id": safe_approval,
                "result": result_json
            });
            json!({
                "isError": false,
                "untrusted": true,
                "content": [
                    {
                        "type": "text",
                        "text": wrapped.to_string()
                    }
                ],
                "structuredContent": wrapped
            })
        }
        Ok(BrokerDecision::Deny { code, reason }) => denied_tool_result(&code, &reason),
        Err(_) => denied_tool_result(
            "BROKER_UNAVAILABLE",
            "approval broker unavailable or timed out",
        ),
    }
}

fn handle_jsonrpc_request(broker_uds: &Path, request: &Value) -> Option<Value> {
    let id = request.get("id").cloned();
    let method = request.get("method").and_then(Value::as_str).unwrap_or("");
    let params = request.get("params").cloned().unwrap_or(Value::Null);
    if method.is_empty() {
        return id.map(|id| jsonrpc_error(id, -32600, "invalid request"));
    }
    match method {
        "initialize" => id.map(|id| {
            let protocol = params
                .get("protocolVersion")
                .and_then(Value::as_str)
                .filter(|value| !value.is_empty())
                .unwrap_or("2024-11-05");
            json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "protocolVersion": protocol,
                    "capabilities": {
                        "tools": {}
                    },
                    "serverInfo": {
                        "name": "abel-mcp-broker",
                        "version": crate::version()
                    }
                }
            })
        }),
        "notifications/initialized" => None,
        "ping" => id.map(|id| json!({ "jsonrpc": "2.0", "id": id, "result": {} })),
        "tools/list" => id.map(|id| {
            json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "tools": tool_definitions()
                }
            })
        }),
        "tools/call" => {
            let result = handle_tools_call(broker_uds, &params);
            id.map(|id| json!({ "jsonrpc": "2.0", "id": id, "result": result }))
        }
        _ => id.map(|id| jsonrpc_error(id, -32601, "method not found")),
    }
}

/// Runs the minimal JSON-RPC 2.0 MCP stdio server until stdin reaches EOF.
pub fn run_mcp_broker_stdio(broker_uds: &Path) -> u8 {
    let stdin = std::io::stdin();
    let mut reader = std::io::BufReader::new(stdin.lock());
    let stdout = std::io::stdout();
    let mut out = stdout.lock();
    loop {
        match read_bounded_line(&mut reader, MAX_STDIO_LINE_BYTES) {
            Ok(BoundedLine::Eof) => return 0,
            Ok(BoundedLine::TooLarge) => {
                if write_json_line(&mut out, &jsonrpc_error(Value::Null, -32700, "request too large"))
                    .is_err()
                {
                    return 2;
                }
            }
            Ok(BoundedLine::Line(bytes)) => {
                let line = String::from_utf8_lossy(&bytes);
                let trimmed = line.trim();
                if trimmed.is_empty() {
                    continue;
                }
                let request: Value = match serde_json::from_str(trimmed) {
                    Ok(request) => request,
                    Err(_) => {
                        if write_json_line(&mut out, &jsonrpc_error(Value::Null, -32700, "parse error"))
                            .is_err()
                        {
                            return 2;
                        }
                        continue;
                    }
                };
                if let Some(response) = handle_jsonrpc_request(broker_uds, &request) {
                    if write_json_line(&mut out, &response).is_err() {
                        return 2;
                    }
                }
            }
            Err(_) => {
                write_stderr_line("ABEL_MCP_BROKER_ERROR: stdin read failed");
                return 2;
            }
        }
    }
}
