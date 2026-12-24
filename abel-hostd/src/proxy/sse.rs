//! Protocol-aware SSE audit stream and non-streaming usage extraction.

use bytes::Bytes;
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use std::sync::Arc;
use std::time::Instant;

use crate::proxy::ledger::{Ledger, SettleRequest};
use crate::proxy::{elapsed_ms, now_ms, sha256_hex};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProtocolKind {
    Anthropic,
    OpenAiChat,
    OpenAiResponses,
}

impl ProtocolKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Anthropic => "anthropic",
            Self::OpenAiChat => "openai_chat",
            Self::OpenAiResponses => "openai_responses",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value.to_ascii_lowercase().as_str() {
            "anthropic" | "claude" => Some(Self::Anthropic),
            "openai_chat" | "openai-chat" | "chat" | "chat_completions" => Some(Self::OpenAiChat),
            "openai_responses" | "openai-responses" | "responses" => Some(Self::OpenAiResponses),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct UsageTotals {
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub cache_read_tokens: i64,
    pub cache_write_tokens: i64,
    pub reasoning_tokens: i64,
    pub usage_source: String,
}

impl UsageTotals {
    pub fn estimated(input_tokens: i64, output_tokens: i64) -> Self {
        Self {
            input_tokens: input_tokens.max(0),
            output_tokens: output_tokens.max(0),
            cache_read_tokens: 0,
            cache_write_tokens: 0,
            reasoning_tokens: 0,
            usage_source: "ESTIMATED_PARTIAL".to_string(),
        }
    }
}

pub fn estimate_tokens_for_bytes(bytes: usize) -> i64 {
    if bytes == 0 {
        0
    } else {
        ((bytes as i64).saturating_add(3) / 4).max(1)
    }
}

pub fn estimate_tokens_for_chars(chars: usize) -> i64 {
    if chars == 0 {
        0
    } else {
        ((chars as i64).saturating_add(3) / 4).max(1)
    }
}

fn number_from(map: &Map<String, Value>, keys: &[&str]) -> Option<i64> {
    keys.iter().find_map(|key| {
        map.get(*key).and_then(|value| {
            value
                .as_i64()
                .or_else(|| value.as_u64().map(|v| v.min(i64::MAX as u64) as i64))
        })
    })
}

fn nested_number(map: &Map<String, Value>, object_key: &str, field: &str) -> Option<i64> {
    map.get(object_key)
        .and_then(Value::as_object)
        .and_then(|object| object.get(field))
        .and_then(|value| {
            value
                .as_i64()
                .or_else(|| value.as_u64().map(|v| v.min(i64::MAX as u64) as i64))
        })
}

fn parse_usage_object(map: &Map<String, Value>) -> Option<UsageTotals> {
    let has_any = [
        "input_tokens",
        "output_tokens",
        "prompt_tokens",
        "completion_tokens",
        "cache_read_input_tokens",
        "cache_creation_input_tokens",
    ]
    .iter()
    .any(|key| map.contains_key(*key));
    if !has_any {
        return None;
    }
    let input_tokens = number_from(map, &["input_tokens", "prompt_tokens"]).unwrap_or(0);
    let output_tokens = number_from(map, &["output_tokens", "completion_tokens"]).unwrap_or(0);
    let cache_read_tokens = nested_number(map, "input_tokens_details", "cached_tokens")
        .or_else(|| nested_number(map, "prompt_tokens_details", "cached_tokens"))
        .or_else(|| number_from(map, &["cache_read_input_tokens", "cache_read_tokens"]))
        .unwrap_or(0);
    let cache_write_tokens =
        number_from(map, &["cache_creation_input_tokens", "cache_write_tokens"]).unwrap_or(0);
    let reasoning_tokens = nested_number(map, "output_tokens_details", "reasoning_tokens")
        .or_else(|| nested_number(map, "completion_tokens_details", "reasoning_tokens"))
        .or_else(|| number_from(map, &["reasoning_tokens"]))
        .unwrap_or(0);
    Some(UsageTotals {
        input_tokens,
        output_tokens,
        cache_read_tokens,
        cache_write_tokens,
        reasoning_tokens,
        usage_source: "PROVIDER_EXACT".to_string(),
    })
}

/// Finds provider usage on either a streamed event/document or a final response.
pub fn extract_provider_usage(protocol: ProtocolKind, value: &Value) -> Option<UsageTotals> {
    if let Some(usage) = value.get("usage").and_then(Value::as_object) {
        if let Some(parsed) = parse_usage_object(usage) {
            return Some(parsed);
        }
    }
    match protocol {
        ProtocolKind::Anthropic => value
            .get("message")
            .and_then(|message| message.get("usage"))
            .and_then(Value::as_object)
            .and_then(parse_usage_object),
        ProtocolKind::OpenAiResponses => value
            .get("response")
            .and_then(|response| response.get("usage"))
            .and_then(Value::as_object)
            .and_then(parse_usage_object),
        ProtocolKind::OpenAiChat => value
            .get("response")
            .and_then(|response| response.get("usage"))
            .and_then(Value::as_object)
            .and_then(parse_usage_object),
    }
}

fn merge_usage(existing: &mut UsageTotals, update: UsageTotals) {
    if update.input_tokens > 0 {
        existing.input_tokens = update.input_tokens;
    }
    if update.output_tokens > 0 {
        existing.output_tokens = update.output_tokens;
    }
    if update.cache_read_tokens > 0 {
        existing.cache_read_tokens = update.cache_read_tokens;
    }
    if update.cache_write_tokens > 0 {
        existing.cache_write_tokens = update.cache_write_tokens;
    }
    if update.reasoning_tokens > 0 {
        existing.reasoning_tokens = update.reasoning_tokens;
    }
    existing.usage_source = "PROVIDER_EXACT".to_string();
}

fn collect_text_field_chars(value: &Value, keys: &[&str]) -> usize {
    match value {
        Value::Object(map) => {
            let mut total = 0usize;
            for (key, child) in map {
                if keys.contains(&key.as_str()) {
                    if let Value::String(text) = child {
                        total = total.saturating_add(text.chars().count());
                    }
                }
                total = total.saturating_add(collect_text_field_chars(child, keys));
            }
            total
        }
        Value::Array(items) => items
            .iter()
            .map(|item| collect_text_field_chars(item, keys))
            .fold(0usize, usize::saturating_add),
        _ => 0,
    }
}

/// Extracts non-streaming usage. Missing usage degrades to `ESTIMATED_PARTIAL`.
pub fn parse_non_streaming_usage(
    protocol: ProtocolKind,
    body_bytes: &[u8],
    estimated_input_tokens: i64,
) -> UsageTotals {
    let estimated_input = estimated_input_tokens.max(0);
    if let Ok(value) = serde_json::from_slice::<Value>(body_bytes) {
        if let Some(mut usage) = extract_provider_usage(protocol, &value) {
            usage.usage_source = "PROVIDER_EXACT".to_string();
            return usage;
        }
        let keys: &[&str] = match protocol {
            ProtocolKind::Anthropic => &["text", "partial_json"],
            ProtocolKind::OpenAiChat => &["content", "reasoning_content", "arguments"],
            ProtocolKind::OpenAiResponses => &["text", "arguments"],
        };
        let chars = collect_text_field_chars(&value, keys);
        return UsageTotals::estimated(estimated_input, estimate_tokens_for_chars(chars));
    }
    UsageTotals::estimated(estimated_input, 0)
}

struct SseParser {
    protocol: ProtocolKind,
    line_buf: Vec<u8>,
    event_data: String,
    usage: Option<UsageTotals>,
    output_chars: usize,
    first_event_ms: Option<i64>,
    started_at: Instant,
    saw_done: bool,
}

impl SseParser {
    fn new(protocol: ProtocolKind) -> Self {
        Self {
            protocol,
            line_buf: Vec::new(),
            event_data: String::new(),
            usage: None,
            output_chars: 0,
            first_event_ms: None,
            started_at: Instant::now(),
            saw_done: false,
        }
    }

    fn feed_bytes(&mut self, bytes: &[u8]) {
        self.line_buf.extend_from_slice(bytes);
        let mut consumed = 0usize;
        while let Some(relative) = self.line_buf[consumed..].iter().position(|byte| *byte == b'\n') {
            let end = consumed + relative;
            let mut line = self.line_buf[consumed..end].to_vec();
            if line.last() == Some(&b'\r') {
                line.pop();
            }
            consumed = end + 1;
            let line_text = String::from_utf8_lossy(&line).into_owned();
            self.process_line(&line_text);
        }
        if consumed > 0 {
            self.line_buf.drain(..consumed);
        }
    }

    fn finish(&mut self) {
        if !self.line_buf.is_empty() {
            let mut line = std::mem::take(&mut self.line_buf);
            if line.last() == Some(&b'\r') {
                line.pop();
            }
            let line_text = String::from_utf8_lossy(&line).into_owned();
            self.process_line(&line_text);
        }
        if !self.event_data.is_empty() {
            self.dispatch_event();
        }
    }

    fn process_line(&mut self, line: &str) {
        if line.is_empty() {
            if !self.event_data.is_empty() {
                self.dispatch_event();
            }
            return;
        }
        if line.starts_with(':') {
            return;
        }
        if let Some(rest) = line.strip_prefix("data:") {
            let payload = rest.strip_prefix(' ').unwrap_or(rest);
            if !self.event_data.is_empty() {
                self.event_data.push('\n');
            }
            self.event_data.push_str(payload);
        } else {
            // Other SSE fields (event:, id:, retry:) are not needed for auditing.
        }
    }

    fn dispatch_event(&mut self) {
        let data = std::mem::take(&mut self.event_data);
        let trimmed = data.trim();
        if trimmed.is_empty() {
            return;
        }
        if self.first_event_ms.is_none() {
            self.first_event_ms = Some(elapsed_ms(self.started_at));
        }
        if trimmed == "[DONE]" {
            self.saw_done = true;
            return;
        }
        if let Ok(value) = serde_json::from_str::<Value>(trimmed) {
            self.handle_value(&value);
        }
    }

    fn handle_value(&mut self, value: &Value) {
        if let Some(update) = extract_provider_usage(self.protocol, value) {
            match self.usage.as_mut() {
                Some(existing) => merge_usage(existing, update),
                None => self.usage = Some(update),
            }
        }
        match self.protocol {
            ProtocolKind::Anthropic => {
                // Fix #7: count both text_delta.text and input_json_delta.partial_json.
                if value.get("type").and_then(Value::as_str) == Some("content_block_delta") {
                    if let Some(delta) = value.get("delta").and_then(Value::as_object) {
                        if let Some(text) = delta.get("text").and_then(Value::as_str) {
                            self.output_chars = self.output_chars.saturating_add(text.chars().count());
                        }
                        if let Some(partial) = delta.get("partial_json").and_then(Value::as_str) {
                            self.output_chars =
                                self.output_chars.saturating_add(partial.chars().count());
                        }
                    }
                }
            }
            ProtocolKind::OpenAiChat => {
                if let Some(choices) = value.get("choices").and_then(Value::as_array) {
                    for choice in choices {
                        if let Some(delta) = choice.get("delta").and_then(Value::as_object) {
                            if let Some(content) = delta.get("content").and_then(Value::as_str) {
                                self.output_chars =
                                    self.output_chars.saturating_add(content.chars().count());
                            }
                            if let Some(reasoning) =
                                delta.get("reasoning_content").and_then(Value::as_str)
                            {
                                self.output_chars =
                                    self.output_chars.saturating_add(reasoning.chars().count());
                            }
                            if let Some(tool_calls) =
                                delta.get("tool_calls").and_then(Value::as_array)
                            {
                                for call in tool_calls {
                                    if let Some(arguments) = call
                                        .pointer("/function/arguments")
                                        .and_then(Value::as_str)
                                    {
                                        self.output_chars = self
                                            .output_chars
                                            .saturating_add(arguments.chars().count());
                                    }
                                }
                            }
                        }
                    }
                }
            }
            ProtocolKind::OpenAiResponses => {
                if let Some(delta) = value.get("delta").and_then(Value::as_str) {
                    self.output_chars = self.output_chars.saturating_add(delta.chars().count());
                } else if let Some(text) = value
                    .get("delta")
                    .and_then(|delta| delta.get("text"))
                    .and_then(Value::as_str)
                {
                    self.output_chars = self.output_chars.saturating_add(text.chars().count());
                }
            }
        }
    }
}

#[derive(Debug, Clone)]
pub struct SseAuditContext {
    pub seq_id: i64,
    pub session_id: String,
    pub estimated_input_tokens: i64,
}

enum FinalizeMode {
    Natural,
    Aborted,
    UpstreamError,
}

pub struct SseAuditStream {
    parser: SseParser,
    ledger: Arc<Ledger>,
    context: SseAuditContext,
    hasher: Sha256,
    started_at: Instant,
    finalized: bool,
}

impl SseAuditStream {
    pub fn new(protocol: ProtocolKind, ledger: Arc<Ledger>, context: SseAuditContext) -> Self {
        Self {
            parser: SseParser::new(protocol),
            ledger,
            context,
            hasher: Sha256::new(),
            started_at: Instant::now(),
            finalized: false,
        }
    }

    pub fn feed_bytes(&mut self, bytes: &[u8]) {
        self.hasher.update(bytes);
        self.parser.feed_bytes(bytes);
    }

    pub fn is_finalized(&self) -> bool {
        self.finalized
    }

    pub fn finish_natural(&mut self) {
        self.finalize(FinalizeMode::Natural);
    }

    pub fn finish_aborted(&mut self) {
        self.finalize(FinalizeMode::Aborted);
    }

    pub fn finish_upstream_error(&mut self) {
        self.finalize(FinalizeMode::UpstreamError);
    }

    fn finalize(&mut self, mode: FinalizeMode) {
        if self.finalized {
            return;
        }
        self.finalized = true;
        self.parser.finish();
        let total_ms = Some(elapsed_ms(self.started_at));
        let ttfb_ms = self.parser.first_event_ms;
        let response_hash = sha256_hex(self.hasher.clone().finalize().as_slice());
        let response_sha = Some(response_hash);
        let estimated_input = self.context.estimated_input_tokens.max(0);
        let estimated_output = estimate_tokens_for_chars(self.parser.output_chars);
        let parsed_usage = self.parser.usage.clone();
        let request = match mode {
            FinalizeMode::Natural => match parsed_usage {
                Some(usage) => SettleRequest {
                    seq_id: self.context.seq_id,
                    session_id: self.context.session_id.clone(),
                    final_state: "COMPLETED".to_string(),
                    input_tokens: usage.input_tokens.max(0),
                    output_tokens: usage.output_tokens.max(0),
                    cache_read_tokens: usage.cache_read_tokens.max(0),
                    cache_write_tokens: usage.cache_write_tokens.max(0),
                    reasoning_tokens: usage.reasoning_tokens.max(0),
                    usage_source: "PROVIDER_EXACT".to_string(),
                    response_blob_sha256: response_sha,
                    ttfb_ms,
                    total_ms,
                    now_ms: now_ms(),
                },
                None => SettleRequest {
                    seq_id: self.context.seq_id,
                    session_id: self.context.session_id.clone(),
                    final_state: "COMPLETED".to_string(),
                    input_tokens: estimated_input,
                    output_tokens: estimated_output,
                    cache_read_tokens: 0,
                    cache_write_tokens: 0,
                    reasoning_tokens: 0,
                    usage_source: "ESTIMATED_PARTIAL".to_string(),
                    response_blob_sha256: response_sha,
                    ttfb_ms,
                    total_ms,
                    now_ms: now_ms(),
                },
            },
            FinalizeMode::Aborted | FinalizeMode::UpstreamError => {
                let (input, output, cache_read, cache_write, reasoning) = match parsed_usage {
                    Some(usage) => (
                        if usage.input_tokens > 0 {
                            usage.input_tokens
                        } else {
                            estimated_input
                        },
                        if usage.output_tokens > 0 {
                            usage.output_tokens
                        } else {
                            estimated_output
                        },
                        usage.cache_read_tokens.max(0),
                        usage.cache_write_tokens.max(0),
                        usage.reasoning_tokens.max(0),
                    ),
                    None => (estimated_input, estimated_output, 0, 0, 0),
                };
                let final_state = match mode {
                    FinalizeMode::Aborted => "CLIENT_ABORTED",
                    FinalizeMode::UpstreamError => "UPSTREAM_ERROR",
                    FinalizeMode::Natural => "COMPLETED",
                };
                SettleRequest {
                    seq_id: self.context.seq_id,
                    session_id: self.context.session_id.clone(),
                    final_state: final_state.to_string(),
                    input_tokens: input,
                    output_tokens: output,
                    cache_read_tokens: cache_read,
                    cache_write_tokens: cache_write,
                    reasoning_tokens: reasoning,
                    usage_source: "ESTIMATED_PARTIAL".to_string(),
                    response_blob_sha256: response_sha,
                    ttfb_ms,
                    total_ms,
                    now_ms: now_ms(),
                }
            }
        };
        spawn_settle_blocking(self.ledger.clone(), request);
    }
}

impl Drop for SseAuditStream {
    fn drop(&mut self) {
        if !self.finalized {
            self.finalize(FinalizeMode::Aborted);
        }
    }
}

fn spawn_settle_blocking(ledger: Arc<Ledger>, request: SettleRequest) {
    if let Ok(handle) = tokio::runtime::Handle::try_current() {
        let _ = handle.spawn_blocking(move || {
            let _ = ledger.settle_record(&request);
        });
    } else {
        let _ = std::thread::Builder::new()
            .name("abel-sse-settle".to_string())
            .spawn(move || {
                let _ = ledger.settle_record(&request);
            });
    }
}

/// Convenience helper returning the parsed byte count estimate for a body.
pub fn estimated_input_tokens(body: &Bytes) -> i64 {
    estimate_tokens_for_bytes(body.len())
}
