//! Claude Code headless adapter (`claude -p ... --output-format stream-json`).

use super::{
    event_usage, sanitize_text, shell_quote, usage_from_value, validate_request, AdapterError,
    AdapterEvent, AdapterFileArtifact, AdapterLaunchRequest, AdapterLaunchSpec, BackendAdapter,
    BackendKind,
};
use serde_json::Value;

pub const CLAUDE_PRE_TOOL_USE_MATCHER: &str =
    "Bash|Write|Edit|MultiEdit|NotebookEdit|WebFetch";

#[derive(Debug, Clone, Copy, Default)]
pub struct ClaudeCodeAdapter;

impl ClaudeCodeAdapter {
    pub fn new() -> Self {
        Self
    }
}

impl BackendAdapter for ClaudeCodeAdapter {
    fn kind(&self) -> BackendKind {
        BackendKind::ClaudeCode
    }

    fn build_launch_spec(
        &self,
        request: &AdapterLaunchRequest,
    ) -> Result<AdapterLaunchSpec, AdapterError> {
        validate_request(request)?;

        let home = request.resolve_ephemeral_home("claude-home");
        let settings_rel = ".claude/settings.json";
        let settings_path = home.join(settings_rel);
        let hook_command = format!(
            "{} __hook-gate --broker {}",
            shell_quote(&request.abel_hostd_bin.to_string_lossy()),
            shell_quote(&request.broker_uds_path.to_string_lossy())
        );
        let settings = serde_json::json!({
            "hooks": {
                "PreToolUse": [
                    {
                        "matcher": CLAUDE_PRE_TOOL_USE_MATCHER,
                        "hooks": [
                            {
                                "type": "command",
                                "command": hook_command,
                                "timeout": 30
                            }
                        ]
                    }
                ]
            }
        });
        let mut content = serde_json::to_string_pretty(&settings)
            .map_err(|_| AdapterError::Config("failed to serialize Claude settings".to_string()))?;
        content.push('\n');

        let args = vec![
            "-p".to_string(),
            request.prompt.clone(),
            "--output-format".to_string(),
            "stream-json".to_string(),
            "--verbose".to_string(),
            "--settings".to_string(),
            settings_path.to_string_lossy().into_owned(),
            "--include-hook-events".to_string(),
        ];

        // Zero-key rule: only the one-shot session token and local proxy URL are injected.
        let env = vec![
            (
                "ANTHROPIC_BASE_URL".to_string(),
                format!("http://127.0.0.1:{}/proxy/anthropic", request.bridge_port),
            ),
            ("ANTHROPIC_API_KEY".to_string(), request.session_token.clone()),
        ];

        Ok(AdapterLaunchSpec {
            backend: BackendKind::ClaudeCode,
            program: "claude".to_string(),
            args,
            env,
            artifacts: vec![AdapterFileArtifact {
                path_relative_to_home_or_cfg: settings_rel.to_string(),
                content,
                read_only: true,
            }],
        })
    }

    fn parse_event_line(&self, line: &str) -> AdapterEvent {
        parse_claude_event_line(line)
    }
}

pub fn parse_claude_event_line(line: &str) -> AdapterEvent {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return AdapterEvent::RawIgnored;
    }
    let value: Value = match serde_json::from_str(trimmed) {
        Ok(value) => value,
        Err(_) => {
            return AdapterEvent::Error {
                message: "invalid Claude stream-json line".to_string(),
            }
        }
    };

    match value.get("type").and_then(Value::as_str).unwrap_or("") {
        "system" => match value.get("subtype").and_then(Value::as_str) {
            Some("init") => AdapterEvent::SessionStarted {
                session_id: value
                    .get("session_id")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string(),
            },
            _ => AdapterEvent::RawIgnored,
        },
        "assistant" => {
            let message = value.get("message");
            if let Some(blocks) = message
                .and_then(|m| m.get("content"))
                .and_then(Value::as_array)
            {
                for block in blocks {
                    match block.get("type").and_then(Value::as_str) {
                        Some("text") => {
                            if let Some(text) = block.get("text").and_then(Value::as_str) {
                                if !text.is_empty() {
                                    return AdapterEvent::AssistantDelta {
                                        text: text.to_string(),
                                    };
                                }
                            }
                        }
                        Some("tool_use") => {
                            let tool_name = block
                                .get("name")
                                .and_then(Value::as_str)
                                .unwrap_or("")
                                .to_string();
                            let call_id = block
                                .get("id")
                                .and_then(Value::as_str)
                                .map(str::to_string);
                            let args = block.get("input").cloned().unwrap_or(Value::Null);
                            return AdapterEvent::ToolCallProposed {
                                tool_name,
                                call_id,
                                args,
                            };
                        }
                        _ => {}
                    }
                }
            }
            if let Some(usage) = usage_from_value(
                message
                    .and_then(|m| m.get("usage"))
                    .or_else(|| value.get("usage")),
            ) {
                return event_usage(usage);
            }
            AdapterEvent::RawIgnored
        }
        "stream_event" => {
            let event = value.get("event");
            if event
                .and_then(|e| e.get("type"))
                .and_then(Value::as_str)
                == Some("content_block_delta")
            {
                if let Some(delta) = event.and_then(|e| e.get("delta")) {
                    if delta.get("type").and_then(Value::as_str) == Some("text_delta")
                        || delta.get("text").is_some()
                    {
                        if let Some(text) = delta.get("text").and_then(Value::as_str) {
                            if !text.is_empty() {
                                return AdapterEvent::AssistantDelta {
                                    text: text.to_string(),
                                };
                            }
                        }
                    }
                }
            }
            AdapterEvent::RawIgnored
        }
        "user" => {
            if let Some(blocks) = value
                .get("message")
                .and_then(|m| m.get("content"))
                .and_then(Value::as_array)
            {
                for block in blocks {
                    if block.get("type").and_then(Value::as_str) == Some("tool_result") {
                        let call_id = block
                            .get("tool_use_id")
                            .and_then(Value::as_str)
                            .map(str::to_string);
                        let result = block.get("content").cloned().unwrap_or(Value::Null);
                        let is_error = block
                            .get("is_error")
                            .and_then(Value::as_bool)
                            .unwrap_or(false);
                        return AdapterEvent::ToolCallResult {
                            call_id,
                            tool_name: None,
                            result,
                            is_error,
                        };
                    }
                }
            }
            AdapterEvent::RawIgnored
        }
        "result" => {
            let session_id = value
                .get("session_id")
                .and_then(Value::as_str)
                .map(str::to_string);
            let is_error = value
                .get("is_error")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let result_text = value
                .get("result")
                .and_then(Value::as_str)
                .map(|text| sanitize_text(text, 512));
            if is_error {
                AdapterEvent::Error {
                    message: result_text.unwrap_or_else(|| "Claude result error".to_string()),
                }
            } else {
                AdapterEvent::Completed {
                    session_id,
                    result: result_text,
                    usage: usage_from_value(value.get("usage")),
                }
            }
        }
        "error" => {
            let raw = value
                .get("message")
                .or_else(|| value.get("error"))
                .and_then(Value::as_str)
                .unwrap_or("Claude error");
            AdapterEvent::Error {
                message: sanitize_text(raw, 512),
            }
        }
        _ => AdapterEvent::RawIgnored,
    }
}
