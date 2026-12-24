//! Codex headless adapter (`codex exec --json ...`).

use super::{
    event_usage, sanitize_text, usage_from_value, validate_request, AdapterError, AdapterEvent,
    AdapterFileArtifact, AdapterLaunchRequest, AdapterLaunchSpec, BackendAdapter, BackendKind,
};
use serde_json::Value;

#[derive(Debug, Clone, Copy, Default)]
pub struct CodexAdapter;

impl CodexAdapter {
    pub fn new() -> Self {
        Self
    }
}

impl BackendAdapter for CodexAdapter {
    fn kind(&self) -> BackendKind {
        BackendKind::Codex
    }

    fn build_launch_spec(
        &self,
        request: &AdapterLaunchRequest,
    ) -> Result<AdapterLaunchSpec, AdapterError> {
        validate_request(request)?;

        let codex_home = request.resolve_ephemeral_home("codex-home");
        let config_path_rel = "config.toml";
        let command = toml_string(&request.abel_hostd_bin.to_string_lossy());
        let broker = toml_string(&request.broker_uds_path.to_string_lossy());
        let config = format!(
            concat!(
                "approval_policy = \"never\"\n",
                "sandbox_mode = \"read-only\"\n",
                "\n",
                "[mcp_servers.abel_broker]\n",
                "command = {command}\n",
                "args = [\"__mcp-broker-stdio\", \"--broker\", {broker}]\n"
            ),
            command = command,
            broker = broker,
        );

        // `codex exec --help` (0.177.4) supports `--json` for JSONL stdout.
        let args = vec![
            "exec".to_string(),
            "--json".to_string(),
            request.prompt.clone(),
        ];

        // Zero-key rule: only the one-shot session token, local proxy URL and
        // ephemeral CODEX_HOME are injected.
        let env = vec![
            (
                "OPENAI_BASE_URL".to_string(),
                format!("http://127.0.0.1:{}/proxy/openai", request.bridge_port),
            ),
            ("OPENAI_API_KEY".to_string(), request.session_token.clone()),
            (
                "CODEX_HOME".to_string(),
                codex_home.to_string_lossy().into_owned(),
            ),
        ];

        Ok(AdapterLaunchSpec {
            backend: BackendKind::Codex,
            program: "codex".to_string(),
            args,
            env,
            artifacts: vec![AdapterFileArtifact {
                path_relative_to_home_or_cfg: config_path_rel.to_string(),
                content: config,
                read_only: true,
            }],
        })
    }

    fn parse_event_line(&self, line: &str) -> AdapterEvent {
        parse_codex_event_line(line)
    }
}

fn toml_string(value: &str) -> String {
    let mut out = String::with_capacity(value.len() + 2);
    out.push('"');
    for ch in value.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            ch if ch.is_control() => out.push(' '),
            ch => out.push(ch),
        }
    }
    out.push('"');
    out
}

pub fn parse_codex_event_line(line: &str) -> AdapterEvent {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return AdapterEvent::RawIgnored;
    }
    let value: Value = match serde_json::from_str(trimmed) {
        Ok(value) => value,
        Err(_) => {
            return AdapterEvent::Error {
                message: "invalid Codex JSONL line".to_string(),
            }
        }
    };

    match value.get("type").and_then(Value::as_str).unwrap_or("") {
        "thread.started" => AdapterEvent::SessionStarted {
            session_id: value
                .get("thread_id")
                .or_else(|| value.get("session_id"))
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string(),
        },
        "turn.started" => AdapterEvent::RawIgnored,
        "turn.completed" => AdapterEvent::Completed {
            session_id: value
                .get("thread_id")
                .and_then(Value::as_str)
                .map(str::to_string),
            result: None,
            usage: usage_from_value(value.get("usage")),
        },
        "turn.failed" => {
            let message = value
                .get("error")
                .and_then(|error| error.get("message"))
                .and_then(Value::as_str)
                .or_else(|| value.get("message").and_then(Value::as_str))
                .unwrap_or("Codex turn failed");
            AdapterEvent::Error {
                message: sanitize_text(message, 512),
            }
        }
        "error" => {
            let message = value
                .get("message")
                .and_then(Value::as_str)
                .or_else(|| {
                    value
                        .get("error")
                        .and_then(|error| error.get("message"))
                        .and_then(Value::as_str)
                })
                .unwrap_or("Codex error");
            AdapterEvent::Error {
                message: sanitize_text(message, 512),
            }
        }
        "usage" => match usage_from_value(value.get("usage").or(Some(&value))) {
            Some(usage) => event_usage(usage),
            None => AdapterEvent::RawIgnored,
        },
        "item.started" | "item.updated" | "item.completed" => {
            let phase = value.get("type").and_then(Value::as_str).unwrap_or("");
            let item = match value.get("item") {
                Some(item) if item.is_object() => item,
                _ => return AdapterEvent::RawIgnored,
            };
            let item_type = item.get("type").and_then(Value::as_str).unwrap_or("");
            let call_id = item
                .get("id")
                .and_then(Value::as_str)
                .map(str::to_string);
            match item_type {
                "agent_message" => {
                    if let Some(text) = item.get("text").and_then(Value::as_str) {
                        if !text.is_empty() {
                            return AdapterEvent::AssistantDelta {
                                text: text.to_string(),
                            };
                        }
                    }
                    AdapterEvent::RawIgnored
                }
                "command_execution" | "file_change" => {
                    if phase == "item.started" {
                        let args = if item_type == "command_execution" {
                            serde_json::json!({
                                "command": item.get("command").cloned().unwrap_or(Value::Null)
                            })
                        } else {
                            serde_json::json!({
                                "changes": item.get("changes").cloned().unwrap_or(Value::Null)
                            })
                        };
                        AdapterEvent::ToolCallProposed {
                            tool_name: item_type.to_string(),
                            call_id,
                            args,
                        }
                    } else if phase == "item.completed" {
                        let exit_code = item.get("exit_code").and_then(Value::as_i64);
                        let status = item
                            .get("status")
                            .and_then(Value::as_str)
                            .unwrap_or("");
                        let is_error = exit_code.map(|code| code != 0).unwrap_or(false)
                            || matches!(status, "failed" | "error");
                        let result = if item_type == "command_execution" {
                            serde_json::json!({
                                "command": item.get("command").cloned().unwrap_or(Value::Null),
                                "aggregated_output": item
                                    .get("aggregated_output")
                                    .cloned()
                                    .unwrap_or(Value::Null),
                                "exit_code": item.get("exit_code").cloned().unwrap_or(Value::Null),
                                "status": item.get("status").cloned().unwrap_or(Value::Null)
                            })
                        } else {
                            serde_json::json!({
                                "changes": item.get("changes").cloned().unwrap_or(Value::Null),
                                "status": item.get("status").cloned().unwrap_or(Value::Null)
                            })
                        };
                        AdapterEvent::ToolCallResult {
                            call_id,
                            tool_name: Some(item_type.to_string()),
                            result,
                            is_error,
                        }
                    } else {
                        AdapterEvent::RawIgnored
                    }
                }
                "mcp_tool_call" => {
                    let tool_name = item
                        .get("tool")
                        .and_then(Value::as_str)
                        .filter(|name| !name.is_empty())
                        .unwrap_or("mcp_tool_call")
                        .to_string();
                    if phase == "item.started" {
                        AdapterEvent::ToolCallProposed {
                            tool_name,
                            call_id,
                            args: item.get("arguments").cloned().unwrap_or(Value::Null),
                        }
                    } else if phase == "item.completed" {
                        let is_error = item.get("error").map(|v| !v.is_null()).unwrap_or(false)
                            || item.get("status").and_then(Value::as_str) == Some("failed");
                        let result = if let Some(error) = item.get("error") {
                            serde_json::json!({ "error": error })
                        } else {
                            item.get("result").cloned().unwrap_or(Value::Null)
                        };
                        AdapterEvent::ToolCallResult {
                            call_id,
                            tool_name: Some(tool_name),
                            result,
                            is_error,
                        }
                    } else {
                        AdapterEvent::RawIgnored
                    }
                }
                _ => AdapterEvent::RawIgnored,
            }
        }
        _ => AdapterEvent::RawIgnored,
    }
}
