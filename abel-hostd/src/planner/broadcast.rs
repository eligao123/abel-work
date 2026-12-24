//! Single-point pre-broadcast privacy gate, concurrent seat broadcasting via
//! `tokio::task::JoinSet`, atomic ledger reservations, and audited SSE streams.

use std::sync::Arc;
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::StreamExt;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::task::JoinSet;
use tokio::time::timeout;

use crate::proxy::ledger::{Ledger, PreflightRequest, SettleRequest};
use crate::proxy::server::TargetScope;
use crate::proxy::sse::{
    estimate_tokens_for_bytes, parse_non_streaming_usage, ProtocolKind, SseAuditContext,
    SseAuditStream, UsageTotals,
};
use crate::proxy::taint::TaintScanner;

use super::evidence::{self, EvidencePack, PRIVACY_SCOPE_LOCAL_ONLY};
use super::{
    extract_json_value, parse_missing_evidence_request, planner_now_ms, planner_now_ms_u64,
    sha256_hex_bytes, LlmEndpoint, MissingEvidenceRequest, PlanStep, PlannerConfig, PlannerError,
    PrivacyMode, SeatConfig, SeatProgress, DEGRADATION_REASON_LOCAL_ONLY_SEAT_PRUNED,
    DEGRADATION_REASON_PARTIAL_QUORUM, DEGRADATION_REASON_SEAT_TIMEOUT, ERROR_CODE_BLOCK_BUDGET,
    ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE, ERROR_CODE_SEAT_TIMEOUT, ERROR_CODE_TAINT_BLOCKED,
    ERROR_CODE_UPSTREAM_ERROR, SEAT_STATUS_DONE, SEAT_STATUS_PRUNED, SEAT_STATUS_TIMED_OUT,
};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PreBroadcastGateOutcome {
    pub privacy_mode: PrivacyMode,
    pub quorum_degraded: bool,
    pub degradation_reason: Option<String>,
    pub active_seat_indices: Vec<usize>,
    pub active_seats: Vec<String>,
    pub excluded_cloud_seats: Vec<String>,
    pub tainted: bool,
    pub latch_reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SeatRisk {
    pub severity: String,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
pub struct SeatOutput {
    pub summary: String,
    #[serde(default)]
    pub plan_steps: Vec<PlanStep>,
    #[serde(default)]
    pub touched_files: Vec<String>,
    #[serde(default)]
    pub risks: Vec<SeatRisk>,
    #[serde(default)]
    pub missing_evidence: Vec<MissingEvidenceRequest>,
    #[serde(default)]
    pub needs_more_evidence: bool,
    #[serde(default)]
    pub conflict: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dissent: Option<String>,
}

#[derive(Debug, Clone)]
pub struct SeatRunResult {
    pub seat_index: usize,
    pub role: String,
    pub model_id: String,
    pub status: String,
    pub elapsed_ms: u64,
    pub output: Option<SeatOutput>,
    pub error_code: Option<String>,
    pub error_detail: Option<String>,
    pub local_unavailable: bool,
}

#[derive(Debug, Clone)]
pub struct BroadcastRound {
    pub gate: PreBroadcastGateOutcome,
    pub results: Vec<SeatRunResult>,
    pub progress: Vec<SeatProgress>,
    pub quorum_degraded: bool,
    pub degradation_reason: Option<String>,
    pub local_unavailable_count: usize,
}

/// Scans text against the taint scanner, atomically latching the session on any
/// explicit marker, fingerprint match, or opaque-payload hit.
pub fn scan_and_latch_text(
    proxy_ledger: &Ledger,
    taint: &TaintScanner,
    session_id: &str,
    text: &str,
) -> Result<bool, PlannerError> {
    let session = proxy_ledger
        .get_session(session_id)?
        .ok_or_else(|| PlannerError::InvalidInput(format!("proxy session not found: {session_id}")))?;
    if session.taint_state == "LOCAL_ONLY_LATCHED" {
        return Ok(true);
    }
    let now_u64 = planner_now_ms_u64();
    let now_i = planner_now_ms();
    let scan = taint.scan_text(text, now_u64)?;
    if scan.explicit_local_marker {
        proxy_ledger.latch_session_taint(session_id, "EXPLICIT_LOCAL_MARKER", now_i)?;
        return Ok(true);
    }
    if !scan.matched_doc_hashes.is_empty() {
        proxy_ledger.latch_session_taint(session_id, "FINGERPRINT_MATCH", now_i)?;
        return Ok(true);
    }
    if let Some(reason) = taint.scan_opaque_payload(text, session.strict_privacy_mode)? {
        proxy_ledger.latch_session_taint(session_id, &reason, now_i)?;
        return Ok(true);
    }
    Ok(false)
}

/// Single-point pre-broadcast privacy gate. Checks (a) the existing session
/// latch, (b) `EvidencePack.contains_local_only`, and (c) taint/explicit-marker
/// / opaque-payload scans. Any hit atomically latches `LOCAL_ONLY_LATCHED`,
/// registers local-only slice fingerprints, and hard-prunes every `CloudByok`
/// seat before any cloud request is allowed to leave the process.
pub fn evaluate_pre_broadcast_gate(
    proxy_ledger: &Ledger,
    taint: &TaintScanner,
    session_id: &str,
    pack: &EvidencePack,
    seats: &[SeatConfig],
) -> Result<PreBroadcastGateOutcome, PlannerError> {
    if seats.is_empty() {
        return Err(PlannerError::InvalidInput(
            "planner requires at least one configured seat".to_string(),
        ));
    }
    let session = proxy_ledger
        .get_session(session_id)?
        .ok_or_else(|| PlannerError::InvalidInput(format!("proxy session not found: {session_id}")))?;
    let now_u64 = planner_now_ms_u64();
    let now_i = planner_now_ms();
    let pack_json = serde_json::to_string(pack)?;
    let pack_scan = taint.scan_text(&pack_json, now_u64)?;
    let pack_opaque = taint.scan_opaque_payload(&pack_json, session.strict_privacy_mode)?;
    let mut explicit_slice_marker = false;
    let mut slice_fingerprint_hit = false;
    let mut slice_opaque_hit: Option<String> = None;
    for slice in &pack.slices {
        let scan = taint.scan_text(&slice.content, now_u64)?;
        if scan.explicit_local_marker {
            explicit_slice_marker = true;
        }
        if !scan.matched_doc_hashes.is_empty() {
            slice_fingerprint_hit = true;
        }
        if slice_opaque_hit.is_none() {
            slice_opaque_hit = taint
                .scan_opaque_payload(&slice.content, session.strict_privacy_mode)?;
        }
    }
    let session_latched = session.taint_state == "LOCAL_ONLY_LATCHED";
    let tainted = session_latched
        || pack.contains_local_only
        || pack_scan.is_match()
        || pack_opaque.is_some()
        || explicit_slice_marker
        || slice_fingerprint_hit
        || slice_opaque_hit.is_some();
    if !tainted {
        let active_seat_indices: Vec<usize> = (0..seats.len()).collect();
        let active_seats: Vec<String> = seats.iter().map(|seat| seat.role.clone()).collect();
        let has_cloud = seats
            .iter()
            .any(|seat| seat.endpoint.target_scope == TargetScope::CloudByok);
        let (privacy_mode, quorum_degraded, degradation_reason) = if has_cloud {
            let degraded = active_seat_indices.len() < 2;
            (
                PrivacyMode::CloudMultiSeat,
                degraded,
                degraded.then(|| "SINGLE_SEAT".to_string()),
            )
        } else {
            (
                PrivacyMode::LocalDegradedSingle,
                true,
                Some("LOCAL_ONLY_ONLY_SEATS_CONFIGURED".to_string()),
            )
        };
        return Ok(PreBroadcastGateOutcome {
            privacy_mode,
            quorum_degraded,
            degradation_reason,
            active_seat_indices,
            active_seats,
            excluded_cloud_seats: Vec::new(),
            tainted: false,
            latch_reason: None,
        });
    }

    let latch_reason = if session.taint_state == "LOCAL_ONLY_LATCHED" {
        session
            .taint_reason
            .clone()
            .unwrap_or_else(|| "ALREADY_LOCAL_ONLY_LATCHED".to_string())
    } else if pack.contains_local_only {
        "LOCAL_ONLY_EVIDENCE".to_string()
    } else if pack_scan.explicit_local_marker || explicit_slice_marker {
        "EXPLICIT_LOCAL_MARKER".to_string()
    } else if !pack_scan.matched_doc_hashes.is_empty() || slice_fingerprint_hit {
        "FINGERPRINT_MATCH".to_string()
    } else {
        pack_opaque
            .clone()
            .or(slice_opaque_hit.clone())
            .unwrap_or_else(|| "OPAQUE_PAYLOAD_BLOCK".to_string())
    };
    for slice in &pack.slices {
        let slice_scan = taint.scan_text(&slice.content, now_u64)?;
        if slice.privacy_scope == PRIVACY_SCOPE_LOCAL_ONLY || slice_scan.explicit_local_marker {
            if !slice.content.trim().is_empty() {
                taint.register_document(&slice.content, now_u64)?;
            } else if !slice.path.trim().is_empty() {
                let marker_text = format!("{PRIVACY_SCOPE_LOCAL_ONLY}|{}", slice.path);
                taint.register_document(&marker_text, now_u64)?;
            }
        }
    }
    proxy_ledger.latch_session_taint(session_id, &latch_reason, now_i)?;

    let mut active_seat_indices = Vec::new();
    let mut active_seats = Vec::new();
    let mut excluded_cloud_seats = Vec::new();
    for (index, seat) in seats.iter().enumerate() {
        if seat.endpoint.target_scope == TargetScope::CloudByok {
            excluded_cloud_seats.push(seat.role.clone());
        } else {
            active_seat_indices.push(index);
            active_seats.push(seat.role.clone());
        }
    }
    if active_seat_indices.is_empty() {
        return Err(PlannerError::LocalBackendUnavailable);
    }
    Ok(PreBroadcastGateOutcome {
        privacy_mode: PrivacyMode::LocalDegradedSingle,
        quorum_degraded: true,
        degradation_reason: Some(DEGRADATION_REASON_LOCAL_ONLY_SEAT_PRUNED.to_string()),
        active_seat_indices,
        active_seats,
        excluded_cloud_seats,
        tainted: true,
        latch_reason: Some(latch_reason),
    })
}

fn endpoint_url(endpoint: &LlmEndpoint) -> String {
    let base = endpoint.base_url.trim_end_matches('/');
    match endpoint.protocol {
        ProtocolKind::OpenAiChat => format!("{base}/v1/chat/completions"),
        ProtocolKind::Anthropic => format!("{base}/v1/messages"),
        ProtocolKind::OpenAiResponses => format!("{base}/v1/responses"),
    }
}

pub fn build_llm_request_body(
    endpoint: &LlmEndpoint,
    system_prompt: &str,
    user_prompt: &str,
    max_tokens: i64,
    stream: bool,
) -> Result<Vec<u8>, PlannerError> {
    let value = match endpoint.protocol {
        ProtocolKind::OpenAiChat => json!({
            "model": endpoint.model_id,
            "stream": stream,
            "max_tokens": max_tokens.max(1),
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_prompt}
            ]
        }),
        ProtocolKind::Anthropic => json!({
            "model": endpoint.model_id,
            "stream": stream,
            "max_tokens": max_tokens.max(1),
            "system": system_prompt,
            "messages": [{"role": "user", "content": user_prompt}]
        }),
        ProtocolKind::OpenAiResponses => json!({
            "model": endpoint.model_id,
            "stream": stream,
            "max_output_tokens": max_tokens.max(1),
            "instructions": system_prompt,
            "input": user_prompt
        }),
    };
    Ok(serde_json::to_vec(&value)?)
}

pub fn reserved_tokens_for_body(body: &[u8], max_output_tokens: i64) -> i64 {
    estimate_tokens_for_bytes(body.len()).saturating_add(max_output_tokens.max(0))
}

fn spawn_abort_settle(
    ledger: Arc<Ledger>,
    seq_id: i64,
    session_id: String,
    estimated_input: i64,
    started_at: Instant,
) {
    let total_ms = Some(started_at.elapsed().as_millis().min(i64::MAX as u128) as i64);
    let request = SettleRequest {
        seq_id,
        session_id,
        final_state: "CLIENT_ABORTED".to_string(),
        input_tokens: estimated_input.max(0),
        output_tokens: 0,
        cache_read_tokens: 0,
        cache_write_tokens: 0,
        reasoning_tokens: 0,
        usage_source: "ESTIMATED_PARTIAL".to_string(),
        response_blob_sha256: None,
        ttfb_ms: None,
        total_ms,
        now_ms: planner_now_ms(),
    };
    if let Ok(handle) = tokio::runtime::Handle::try_current() {
        let _ = handle.spawn_blocking(move || {
            let _ = ledger.settle_record(&request);
        });
    } else {
        let _ = std::thread::Builder::new()
            .name("abel-plan-settle".to_string())
            .spawn(move || {
                let _ = ledger.settle_record(&request);
            });
    }
}

struct ReservationGuard {
    ledger: Arc<Ledger>,
    seq_id: i64,
    session_id: String,
    estimated_input: i64,
    started_at: Instant,
    settled: bool,
}

impl ReservationGuard {
    fn settle(
        &mut self,
        final_state: &str,
        usage: UsageTotals,
        response_blob_sha256: Option<String>,
        ttfb_ms: Option<i64>,
    ) -> Result<(), PlannerError> {
        self.settled = true;
        let request = SettleRequest {
            seq_id: self.seq_id,
            session_id: self.session_id.clone(),
            final_state: final_state.to_string(),
            input_tokens: usage.input_tokens.max(0),
            output_tokens: usage.output_tokens.max(0),
            cache_read_tokens: usage.cache_read_tokens.max(0),
            cache_write_tokens: usage.cache_write_tokens.max(0),
            reasoning_tokens: usage.reasoning_tokens.max(0),
            usage_source: usage.usage_source,
            response_blob_sha256,
            ttfb_ms,
            total_ms: Some(self.started_at.elapsed().as_millis().min(i64::MAX as u128) as i64),
            now_ms: planner_now_ms(),
        };
        self.ledger.settle_record(&request)?;
        Ok(())
    }
}

impl Drop for ReservationGuard {
    fn drop(&mut self) {
        if !self.settled {
            spawn_abort_settle(
                self.ledger.clone(),
                self.seq_id,
                self.session_id.clone(),
                self.estimated_input,
                self.started_at,
            );
        }
    }
}

fn http_client() -> Result<reqwest::Client, PlannerError> {
    reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|error| PlannerError::Http(format!("failed to build http client: {error}")))
}

fn response_transport_error(endpoint: &LlmEndpoint, detail: String) -> PlannerError {
    if endpoint.target_scope == TargetScope::LocalOnly {
        PlannerError::LocalBackendUnavailable
    } else {
        PlannerError::Http(detail)
    }
}

fn build_http_request(
    client: &reqwest::Client,
    endpoint: &LlmEndpoint,
    body: &[u8],
) -> reqwest::RequestBuilder {
    let mut builder = client
        .post(endpoint_url(endpoint))
        .header("content-type", "application/json")
        .body(body.to_vec());
    match endpoint.protocol {
        ProtocolKind::Anthropic => {
            builder = builder
                .header("x-api-key", &endpoint.api_key)
                .header("anthropic-version", "2023-06-01");
        }
        _ => {
            builder = builder.header("authorization", format!("Bearer {}", endpoint.api_key));
        }
    }
    builder
}

fn extract_content_from_value(protocol: ProtocolKind, value: &Value) -> String {
    match protocol {
        ProtocolKind::OpenAiChat => {
            if let Some(content) = value
                .pointer("/choices/0/message/content")
                .and_then(Value::as_str)
            {
                return content.to_string();
            }
            if let Some(parts) = value
                .pointer("/choices/0/message/content")
                .and_then(Value::as_array)
            {
                let mut out = String::new();
                for part in parts {
                    if let Some(text) = part.get("text").and_then(Value::as_str) {
                        out.push_str(text);
                    }
                }
                return out;
            }
        }
        ProtocolKind::Anthropic => {
            if let Some(parts) = value.get("content").and_then(Value::as_array) {
                let mut out = String::new();
                for part in parts {
                    if let Some(text) = part.get("text").and_then(Value::as_str) {
                        out.push_str(text);
                    }
                }
                return out;
            }
        }
        ProtocolKind::OpenAiResponses => {
            if let Some(text) = value.get("output_text").and_then(Value::as_str) {
                return text.to_string();
            }
            if let Some(items) = value.get("output").and_then(Value::as_array) {
                let mut out = String::new();
                for item in items {
                    if let Some(contents) = item.get("content").and_then(Value::as_array) {
                        for content in contents {
                            if let Some(text) = content.get("text").and_then(Value::as_str) {
                                out.push_str(text);
                            }
                        }
                    }
                }
                return out;
            }
        }
    }
    String::new()
}

fn extract_sse_delta(protocol: ProtocolKind, data: &str) -> String {
    if data == "[DONE]" {
        return String::new();
    }
    let Ok(value) = serde_json::from_str::<Value>(data) else {
        return String::new();
    };
    match protocol {
        ProtocolKind::OpenAiChat => {
            let mut out = String::new();
            if let Some(choices) = value.get("choices").and_then(Value::as_array) {
                for choice in choices {
                    if let Some(content) = choice
                        .pointer("/delta/content")
                        .and_then(Value::as_str)
                    {
                        out.push_str(content);
                    }
                }
            }
            out
        }
        ProtocolKind::Anthropic => {
            let mut out = String::new();
            if value.get("type").and_then(Value::as_str) == Some("content_block_delta") {
                if let Some(text) = value.pointer("/delta/text").and_then(Value::as_str) {
                    out.push_str(text);
                }
            }
            out
        }
        ProtocolKind::OpenAiResponses => value
            .get("delta")
            .and_then(Value::as_str)
            .or_else(|| value.pointer("/delta/text").and_then(Value::as_str))
            .unwrap_or("")
            .to_string(),
    }
}

fn feed_sse_collector(
    protocol: ProtocolKind,
    line_buf: &mut Vec<u8>,
    bytes: &[u8],
    output: &mut String,
) {
    line_buf.extend_from_slice(bytes);
    let mut consumed = 0usize;
    while let Some(relative) = line_buf[consumed..].iter().position(|byte| *byte == b'\n') {
        let end = consumed + relative;
        let mut line = line_buf[consumed..end].to_vec();
        if line.last() == Some(&b'\r') {
            line.pop();
        }
        consumed = end + 1;
        let text = String::from_utf8_lossy(&line);
        if let Some(rest) = text.strip_prefix("data:") {
            let payload = rest.strip_prefix(' ').unwrap_or(rest).trim();
            output.push_str(&extract_sse_delta(protocol, payload));
        }
    }
    if consumed > 0 {
        line_buf.drain(..consumed);
    }
}

/// Executes one non-tool LLM completion against a seat/scout/converger
/// endpoint, enforcing taint checks, atomic preflight reservation, settle, and
/// SSE abort accounting. Cancellation or future drop settles as
/// `CLIENT_ABORTED` / `ESTIMATED_PARTIAL` so `tokens_reserved` always unwinds.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn call_llm_completion(
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
    session_id: &str,
    endpoint: &LlmEndpoint,
    system_prompt: &str,
    user_prompt: &str,
    max_tokens: i64,
) -> Result<String, PlannerError> {
    let combined_prompt = format!("{system_prompt}\n{user_prompt}");
    let tainted = scan_and_latch_text(&proxy_ledger, &taint, session_id, &combined_prompt)?;
    if tainted && endpoint.target_scope == TargetScope::CloudByok {
        return Err(PlannerError::TaintBlocked(
            "session or prompt tainted for cloud seat".to_string(),
        ));
    }
    let body = build_llm_request_body(endpoint, system_prompt, user_prompt, max_tokens, false)?;
    let request_sha = sha256_hex_bytes(&body);
    let estimated_input = estimate_tokens_for_bytes(body.len());
    let reserved_tokens = reserved_tokens_for_body(&body, max_tokens);
    let gate_decision = match endpoint.target_scope {
        TargetScope::CloudByok => "ALLOW_CLOUD_BYOK",
        TargetScope::LocalOnly => "ALLOW_LOCAL_ONLY",
    };
    let receipt = match proxy_ledger.record_preflight(&PreflightRequest {
        session_id: session_id.to_string(),
        provider_id: endpoint.provider_id.clone(),
        model_name: endpoint.model_id.clone(),
        target_scope: endpoint.target_scope.as_str().to_string(),
        gate_decision: gate_decision.to_string(),
        matched_doc_hashes: Vec::new(),
        request_blob_sha256: request_sha,
        reserved_tokens,
        now_ms: planner_now_ms(),
    }) {
        Ok(receipt) => receipt,
        Err(crate::proxy::ProxyError::BudgetExceeded(seq_id)) => {
            return Err(PlannerError::BudgetExceeded {
                detail: format!("ledger seq_id={seq_id}"),
            });
        }
        Err(error) => return Err(PlannerError::Proxy(error)),
    };
    let mut guard = ReservationGuard {
        ledger: proxy_ledger.clone(),
        seq_id: receipt.seq_id,
        session_id: session_id.to_string(),
        estimated_input,
        started_at: Instant::now(),
        settled: false,
    };
    let client = http_client()?;
    let request = build_http_request(&client, endpoint, &body);
    let response = match request.send().await {
        Ok(response) => response,
        Err(error) => {
            let _ = guard.settle(
                "UPSTREAM_ERROR",
                UsageTotals::estimated(estimated_input, 0),
                None,
                None,
            );
            return Err(response_transport_error(
                endpoint,
                format!("request failed: {error}"),
            ));
        }
    };
    let status = response.status();
    if !status.is_success() {
        let body_text = response.text().await.unwrap_or_default();
        let _ = guard.settle(
            "UPSTREAM_ERROR",
            UsageTotals::estimated(estimated_input, 0),
            None,
            None,
        );
        return Err(PlannerError::Http(format!(
            "upstream returned status {}: {}",
            status.as_u16(),
            text_preview(&body_text, 240)
        )));
    }
    let content_type = response
        .headers()
        .get("content-type")
        .and_then(|value| value.to_str().ok())
        .unwrap_or("")
        .to_ascii_lowercase();
    if content_type.contains("text/event-stream") {
        guard.settled = true;
        let mut audit = SseAuditStream::new(
            endpoint.protocol,
            proxy_ledger.clone(),
            SseAuditContext {
                seq_id: guard.seq_id,
                session_id: guard.session_id.clone(),
                estimated_input_tokens: guard.estimated_input,
            },
        );
        let mut byte_stream = response.bytes_stream();
        let mut line_buf = Vec::new();
        let mut output = String::new();
        loop {
            match byte_stream.next().await {
                None => {
                    audit.finish_natural();
                    return Ok(output);
                }
                Some(Ok(chunk)) => {
                    audit.feed_bytes(&chunk);
                    feed_sse_collector(endpoint.protocol, &mut line_buf, &chunk, &mut output);
                }
                Some(Err(error)) => {
                    audit.finish_upstream_error();
                    return Err(response_transport_error(
                        endpoint,
                        format!("SSE stream error: {error}"),
                    ));
                }
            }
        }
    }
    let response_bytes = match response.bytes().await {
        Ok(bytes) => bytes,
        Err(error) => {
            let _ = guard.settle(
                "UPSTREAM_ERROR",
                UsageTotals::estimated(estimated_input, 0),
                None,
                None,
            );
            return Err(response_transport_error(
                endpoint,
                format!("response body error: {error}"),
            ));
        }
    };
    let Ok(value) = serde_json::from_slice::<Value>(&response_bytes) else {
        let _ = guard.settle(
            "UPSTREAM_ERROR",
            UsageTotals::estimated(estimated_input, 0),
            None,
            None,
        );
        return Err(PlannerError::Http(
            "upstream returned non-JSON non-SSE response".to_string(),
        ));
    };
    let content = extract_content_from_value(endpoint.protocol, &value);
    let usage = parse_non_streaming_usage(endpoint.protocol, &response_bytes, estimated_input);
    let response_sha = sha256_hex_bytes(&response_bytes);
    let ttfb_ms = Some(guard.started_at.elapsed().as_millis().min(i64::MAX as u128) as i64);
    guard.settle("COMPLETED", usage, Some(response_sha), ttfb_ms)?;
    Ok(content)
}

fn text_preview(text: &str, max_chars: usize) -> String {
    text.chars().take(max_chars).collect()
}

/// Public audited SSE helper used to exercise stream-cancel accounting. When
/// dropped before natural completion, `SseAuditStream::Drop` settles the
/// in-flight ledger row as `CLIENT_ABORTED` + `ESTIMATED_PARTIAL`.
pub struct AuditedSseStream {
    audit: Option<SseAuditStream>,
    stream: std::pin::Pin<
        Box<dyn futures_util::Stream<Item = Result<Bytes, reqwest::Error>> + Send>,
    >,
    protocol: ProtocolKind,
    line_buf: Vec<u8>,
    collected: String,
}

impl AuditedSseStream {
    pub async fn next_chunk(&mut self) -> Result<Option<Vec<u8>>, PlannerError> {
        let next = match self.stream.as_mut().next().await {
            Some(Ok(bytes)) => {
                if let Some(audit) = self.audit.as_mut() {
                    audit.feed_bytes(&bytes);
                }
                feed_sse_collector(
                    self.protocol,
                    &mut self.line_buf,
                    &bytes,
                    &mut self.collected,
                );
                Ok(Some(bytes.to_vec()))
            }
            None => {
                if let Some(mut audit) = self.audit.take() {
                    audit.finish_natural();
                }
                Ok(None)
            }
            Some(Err(error)) => {
                if let Some(mut audit) = self.audit.take() {
                    audit.finish_upstream_error();
                }
                Err(PlannerError::Http(format!("SSE stream error: {error}")))
            }
        };
        next
    }

    pub fn collected_text(&self) -> &str {
        &self.collected
    }
}

impl Drop for AuditedSseStream {
    fn drop(&mut self) {
        if let Some(mut audit) = self.audit.take() {
            audit.finish_aborted();
        }
    }
}

pub async fn open_audited_sse_stream(
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
    session_id: &str,
    endpoint: &LlmEndpoint,
    system_prompt: &str,
    user_prompt: &str,
    max_tokens: i64,
) -> Result<AuditedSseStream, PlannerError> {
    let combined_prompt = format!("{system_prompt}\n{user_prompt}");
    let tainted = scan_and_latch_text(&proxy_ledger, &taint, session_id, &combined_prompt)?;
    if tainted && endpoint.target_scope == TargetScope::CloudByok {
        return Err(PlannerError::TaintBlocked(
            "session or prompt tainted for cloud seat".to_string(),
        ));
    }
    let body = build_llm_request_body(endpoint, system_prompt, user_prompt, max_tokens, true)?;
    let request_sha = sha256_hex_bytes(&body);
    let estimated_input = estimate_tokens_for_bytes(body.len());
    let reserved_tokens = reserved_tokens_for_body(&body, max_tokens);
    let gate_decision = match endpoint.target_scope {
        TargetScope::CloudByok => "ALLOW_CLOUD_BYOK",
        TargetScope::LocalOnly => "ALLOW_LOCAL_ONLY",
    };
    let receipt = proxy_ledger.record_preflight(&PreflightRequest {
        session_id: session_id.to_string(),
        provider_id: endpoint.provider_id.clone(),
        model_name: endpoint.model_id.clone(),
        target_scope: endpoint.target_scope.as_str().to_string(),
        gate_decision: gate_decision.to_string(),
        matched_doc_hashes: Vec::new(),
        request_blob_sha256: request_sha,
        reserved_tokens,
        now_ms: planner_now_ms(),
    })?;
    let mut guard = ReservationGuard {
        ledger: proxy_ledger.clone(),
        seq_id: receipt.seq_id,
        session_id: session_id.to_string(),
        estimated_input,
        started_at: Instant::now(),
        settled: false,
    };
    let client = http_client()?;
    let request = build_http_request(&client, endpoint, &body);
    let response = request.send().await.map_err(|error| {
        response_transport_error(endpoint, format!("SSE request failed: {error}"))
    })?;
    if !response.status().is_success() {
        let _ = guard.settle(
            "UPSTREAM_ERROR",
            UsageTotals::estimated(estimated_input, 0),
            None,
            None,
        );
        return Err(PlannerError::Http(format!(
            "upstream SSE returned status {}",
            response.status().as_u16()
        )));
    }
    let content_type = response
        .headers()
        .get("content-type")
        .and_then(|value| value.to_str().ok())
        .unwrap_or("")
        .to_ascii_lowercase();
    if !content_type.contains("text/event-stream") {
        let _ = guard.settle(
            "UPSTREAM_ERROR",
            UsageTotals::estimated(estimated_input, 0),
            None,
            None,
        );
        return Err(PlannerError::Http(format!(
            "expected text/event-stream, got {content_type}"
        )));
    }
    let seq_id = guard.seq_id;
    let guard_session = guard.session_id.clone();
    let guard_input = guard.estimated_input;
    guard.settled = true;
    let audit = SseAuditStream::new(
        endpoint.protocol,
        proxy_ledger,
        SseAuditContext {
            seq_id,
            session_id: guard_session,
            estimated_input_tokens: guard_input,
        },
    );
    let stream = response.bytes_stream();
    Ok(AuditedSseStream {
        audit: Some(audit),
        stream: Box::pin(stream),
        protocol: endpoint.protocol,
        line_buf: Vec::new(),
        collected: String::new(),
    })
}

/// Tolerant parser for seat structured JSON (or bare `NEED_MORE_EVIDENCE`).
pub fn parse_seat_output(role: &str, content: &str) -> SeatOutput {
    let _ = role;
    let trimmed = content.trim();
    let Some(value) = extract_json_value(trimmed) else {
        let (summary, _) = evidence::redact_secrets(text_preview(trimmed, 600).as_str());
        let needs_more_token = trimmed
            .to_ascii_uppercase()
            .contains("NEED_MORE_EVIDENCE");
        return SeatOutput {
            summary,
            needs_more_evidence: needs_more_token,
            ..SeatOutput::default()
        };
    };
    let mut output = SeatOutput::default();
    let mut needs_more = value
            .get("need_more_evidence")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || value
            .get("needs_more_evidence")
            .and_then(Value::as_bool)
            .unwrap_or(false)
        || value
            .get("status")
            .and_then(Value::as_str)
            .map(|status| status.to_ascii_uppercase().contains("NEED_MORE_EVIDENCE"))
            .unwrap_or(false);
    if let Some(summary) = value.get("summary").and_then(Value::as_str) {
        output.summary = evidence::redact_secrets(&text_preview(summary, 2_000)).0;
    }
    if let Some(steps) = value
        .get("plan_steps")
        .or_else(|| value.get("steps"))
        .and_then(Value::as_array)
    {
        for (index, step) in steps.iter().take(40).enumerate() {
            let Some(object) = step.as_object() else {
                continue;
            };
            let step_id = object
                .get("step_id")
                .or_else(|| object.get("id"))
                .and_then(Value::as_str)
                .map(ToOwned::to_owned)
                .unwrap_or_else(|| (index + 1).to_string());
            let title = object
                .get("title")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            if title.is_empty() {
                continue;
            }
            let rationale = object
                .get("rationale")
                .and_then(Value::as_str)
                .unwrap_or("");
            let touched_files = object
                .get("touched_files")
                .and_then(Value::as_array)
                .map(|items| {
                    items
                        .iter()
                        .filter_map(Value::as_str)
                        .map(|item| item.trim().to_string())
                        .filter(|item| !item.is_empty())
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            output.plan_steps.push(PlanStep {
                step_id,
                title: evidence::redact_secrets(&text_preview(title, 300)).0,
                rationale: evidence::redact_secrets(&text_preview(rationale, 1_200)).0,
                touched_files,
            });
        }
    }
    if let Some(files) = value.get("touched_files").and_then(Value::as_array) {
        for file in files {
            if let Some(text) = file.as_str() {
                let trimmed = text.trim();
                if !trimmed.is_empty() {
                    output.touched_files.push(trimmed.to_string());
                }
            }
        }
    }
    for step in &output.plan_steps {
        for file in &step.touched_files {
            if !output.touched_files.contains(file) {
                output.touched_files.push(file.clone());
            }
        }
    }
    if let Some(risks) = value
        .get("risks")
        .or_else(|| value.get("risks_and_objections"))
        .and_then(Value::as_array)
    {
        for risk in risks.iter().take(30) {
            let Some(object) = risk.as_object() else {
                continue;
            };
            let severity = object
                .get("severity")
                .and_then(Value::as_str)
                .unwrap_or("medium");
            let summary = object
                .get("summary")
                .and_then(Value::as_str)
                .unwrap_or("");
            if summary.trim().is_empty() {
                continue;
            }
            output.risks.push(SeatRisk {
                severity: evidence::redact_secrets(&text_preview(severity, 40)).0,
                summary: evidence::redact_secrets(&text_preview(summary, 1_000)).0,
            });
        }
    }
    if let Some(requests) = value
        .get("missing_evidence")
        .or_else(|| value.get("evidence_requests"))
        .and_then(Value::as_array)
    {
        for request in requests {
            if let Some(parsed) = parse_missing_evidence_request(request) {
                output.missing_evidence.push(parsed);
            }
        }
    }
    needs_more = needs_more || !output.missing_evidence.is_empty();
    output.needs_more_evidence = needs_more;
    output.conflict = value
        .get("conflict")
        .and_then(Value::as_bool)
        .unwrap_or(false)
        || value
            .get("blocking_disagreement")
            .and_then(Value::as_bool)
            .unwrap_or(false);
    if let Some(dissent) = value.get("dissent").and_then(Value::as_str) {
        let trimmed = dissent.trim();
        if !trimmed.is_empty() {
            output.dissent = Some(evidence::redact_secrets(&text_preview(trimmed, 1_500)).0);
            output.conflict = true;
        }
    }
    output
}

fn evidence_prompt_view(pack: &EvidencePack) -> Value {
    let slices: Vec<Value> = pack
        .slices
        .iter()
        .map(|slice| {
            json!({
                "path": slice.path,
                "kind": slice.kind,
                "start_line": slice.start_line,
                "end_line": slice.end_line,
                "priority": slice.priority,
                "privacy_scope": slice.privacy_scope,
                "tokens": slice.tokens,
                "content": slice.content,
            })
        })
        .collect();
    json!({
        "schema_version": pack.schema_version,
        "workspace_rev": pack.workspace_rev,
        "contains_local_only": pack.contains_local_only,
        "refill_rounds": pack.refill_rounds,
        "scout_hypothesis_non_authoritative": pack.scout_hypothesis,
        "slices": slices,
    })
}

fn seat_system_prompt(role: &str) -> String {
    format!(
        "You are the {role} planning seat in a read-only planning broadcast. \
         Analyze only the supplied evidence, never assume missing files, and return a single JSON object with keys: \
         summary (string), plan_steps (array of {{step_id,title,rationale,touched_files}}), \
         touched_files (array of strings), risks (array of {{severity,summary}}), \
         missing_evidence (array of {{kind:\"ReadSlice\",path,start_line,end_line}} or {{kind:\"RgSearch\",query,max_hits}}), \
         need_more_evidence (boolean), conflict (boolean), dissent (optional string). \
         If you require more evidence, include structured missing_evidence requests and set need_more_evidence=true. \
         Do not call tools; this is a single-shot structured response."
    )
}

fn seat_user_prompt(
    plan_id: &str,
    goal: &str,
    role: &str,
    hop: u8,
    pack: &EvidencePack,
) -> String {
    serde_json::to_string(&json!({
        "task": "plan.seat",
        "plan_id": plan_id,
        "goal": goal,
        "role": role,
        "hop": hop,
        "evidence": evidence_prompt_view(pack),
    }))
    .unwrap_or_else(|_| "{}".to_string())
}

/// Builds the exact seat request body used by `broadcast_seats` (deterministic
/// given the evidence pack), allowing callers/tests to compute the atomic
/// preflight reservation for a tight budget.
pub fn seat_request_body_preview(
    config: &PlannerConfig,
    seat: &SeatConfig,
    pack: &EvidencePack,
    hop: u8,
) -> Result<Vec<u8>, PlannerError> {
    let system = seat_system_prompt(&seat.role);
    let user = seat_user_prompt(
        &config.plan_id,
        &config.goal,
        &seat.role,
        hop,
        pack,
    );
    build_llm_request_body(
        &seat.endpoint,
        &system,
        &user,
        config.max_output_tokens.max(1),
        false,
    )
}

pub fn seat_reservation_tokens(
    config: &PlannerConfig,
    seat: &SeatConfig,
    pack: &EvidencePack,
    hop: u8,
) -> Result<i64, PlannerError> {
    let body = seat_request_body_preview(config, seat, pack, hop)?;
    Ok(reserved_tokens_for_body(&body, config.max_output_tokens))
}

/// Broadcasts concurrently to all gate-approved seats with per-seat hard
/// timeouts and partial-quorum degradation. Zero tool loop: every seat gets
/// exactly one completion request.
pub async fn broadcast_seats(
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
    config: &PlannerConfig,
    session_id: &str,
    goal: &str,
    hop: u8,
    pack: &EvidencePack,
    all_seats: &[SeatConfig],
    gate: &PreBroadcastGateOutcome,
) -> Result<BroadcastRound, PlannerError> {
    let evidence_view = evidence_prompt_view(pack);
    let mut tasks = JoinSet::new();
    for seat_index in gate.active_seat_indices.clone() {
        let Some(seat) = all_seats.get(seat_index).cloned() else {
            continue;
        };
        let proxy_ledger = proxy_ledger.clone();
        let taint = taint.clone();
        let plan_id = config.plan_id.clone();
        let goal = goal.to_string();
        let session_id = session_id.to_string();
        let max_tokens = config.max_output_tokens.max(1);
        let evidence_view = evidence_view.clone();
        let timeout_ms = if seat.endpoint.timeout_ms > 0 {
            seat.endpoint.timeout_ms
        } else {
            config.seat_timeout_ms.max(1)
        };
        tasks.spawn(async move {
            let started = Instant::now();
            let role = seat.role.clone();
            let model_id = seat.endpoint.model_id.clone();
            let system = seat_system_prompt(&role);
            let user = serde_json::to_string(&json!({
                "task": "plan.seat",
                "plan_id": plan_id,
                "goal": goal,
                "role": role,
                "hop": hop,
                "evidence": evidence_view,
            }))
            .unwrap_or_else(|_| "{}".to_string());
            let outcome = timeout(
                Duration::from_millis(timeout_ms),
                call_llm_completion(
                    proxy_ledger,
                    taint,
                    &session_id,
                    &seat.endpoint,
                    &system,
                    &user,
                    max_tokens,
                ),
            )
            .await;
            let elapsed_ms = started.elapsed().as_millis().min(u64::MAX as u128) as u64;
            match outcome {
                Ok(Ok(content)) => {
                    let output = parse_seat_output(&role, &content);
                    SeatRunResult {
                        seat_index,
                        role,
                        model_id,
                        status: SEAT_STATUS_DONE.to_string(),
                        elapsed_ms,
                        output: Some(output),
                        error_code: None,
                        error_detail: None,
                        local_unavailable: false,
                    }
                }
                Ok(Err(error)) => {
                    let local_unavailable =
                        matches!(error, PlannerError::LocalBackendUnavailable)
                            || matches!(
                                error,
                                PlannerError::Proxy(
                                    crate::proxy::ProxyError::LocalBackendUnavailable
                                )
                            );
                    let status = if matches!(error, PlannerError::BudgetExceeded { .. })
                        || matches!(
                            error,
                            PlannerError::Proxy(crate::proxy::ProxyError::BudgetExceeded(_))
                        )
                    {
                        SEAT_STATUS_PRUNED.to_string()
                    } else if matches!(error, PlannerError::TaintBlocked(_)) {
                        SEAT_STATUS_PRUNED.to_string()
                    } else if local_unavailable {
                        SEAT_STATUS_PRUNED.to_string()
                    } else {
                        SEAT_STATUS_PRUNED.to_string()
                    };
                    SeatRunResult {
                        seat_index,
                        role,
                        model_id,
                        status,
                        elapsed_ms,
                        output: None,
                        error_code: Some(error.error_code().to_string()),
                        error_detail: Some(error.to_string()),
                        local_unavailable,
                    }
                }
                Err(_) => SeatRunResult {
                    seat_index,
                    role,
                    model_id,
                    status: SEAT_STATUS_TIMED_OUT.to_string(),
                    elapsed_ms,
                    output: None,
                    error_code: Some(ERROR_CODE_SEAT_TIMEOUT.to_string()),
                    error_detail: Some(format!("seat timed out after {timeout_ms}ms")),
                    local_unavailable: false,
                },
            }
        });
    }
    let mut results = Vec::new();
    while let Some(joined) = tasks.join_next().await {
        match joined {
            Ok(result) => results.push(result),
            Err(error) => {
                results.push(SeatRunResult {
                    seat_index: usize::MAX,
                    role: "unknown".to_string(),
                    model_id: "unknown".to_string(),
                    status: SEAT_STATUS_PRUNED.to_string(),
                    elapsed_ms: 0,
                    output: None,
                    error_code: Some("SEAT_TASK_JOIN_ERROR".to_string()),
                    error_detail: Some(error.to_string()),
                    local_unavailable: false,
                });
            }
        }
    }
    results.sort_by_key(|result| result.seat_index);
    let local_unavailable_count = results
        .iter()
        .filter(|result| result.local_unavailable)
        .count();
    let done_count = results
        .iter()
        .filter(|result| result.status == SEAT_STATUS_DONE)
        .count();
    let active_count = gate.active_seat_indices.len();
    let any_timeout = results
        .iter()
        .any(|result| result.status == SEAT_STATUS_TIMED_OUT);
    let any_budget = results
        .iter()
        .any(|result| result.error_code.as_deref() == Some(ERROR_CODE_BLOCK_BUDGET));
    let partial = active_count > 0 && done_count < active_count;
    let quorum_degraded = gate.quorum_degraded || partial || active_count <= 1;
    let degradation_reason = if gate.degradation_reason.is_some() {
        gate.degradation_reason.clone()
    } else if partial {
        if any_budget {
            Some("PARTIAL_QUORUM_BUDGET_BLOCKED".to_string())
        } else if any_timeout {
            Some(DEGRADATION_REASON_SEAT_TIMEOUT.to_string())
        } else {
            Some(DEGRADATION_REASON_PARTIAL_QUORUM.to_string())
        }
    } else if active_count <= 1 {
        Some("SINGLE_SEAT".to_string())
    } else {
        None
    };
    let progress: Vec<SeatProgress> = all_seats
        .iter()
        .enumerate()
        .map(|(index, seat)| {
            if gate.excluded_cloud_seats.contains(&seat.role) {
                return SeatProgress {
                    role: seat.role.clone(),
                    model_id: seat.endpoint.model_id.clone(),
                    status: SEAT_STATUS_PRUNED.to_string(),
                    elapsed_ms: 0,
                };
            }
            if let Some(result) = results.iter().find(|result| result.seat_index == index) {
                SeatProgress {
                    role: result.role.clone(),
                    model_id: result.model_id.clone(),
                    status: result.status.clone(),
                    elapsed_ms: result.elapsed_ms,
                }
            } else {
                SeatProgress {
                    role: seat.role.clone(),
                    model_id: seat.endpoint.model_id.clone(),
                    status: SEAT_STATUS_PRUNED.to_string(),
                    elapsed_ms: 0,
                }
            }
        })
        .collect();
    Ok(BroadcastRound {
        gate: gate.clone(),
        results,
        progress,
        quorum_degraded,
        degradation_reason,
        local_unavailable_count,
    })
}

pub fn provisional_error_code(round: &BroadcastRound) -> String {
    if round
        .results
        .iter()
        .any(|result| result.error_code.as_deref() == Some(ERROR_CODE_BLOCK_BUDGET))
    {
        ERROR_CODE_BLOCK_BUDGET.to_string()
    } else if round
        .results
        .iter()
        .any(|result| result.status == SEAT_STATUS_TIMED_OUT)
    {
        ERROR_CODE_SEAT_TIMEOUT.to_string()
    } else if round
        .results
        .iter()
        .any(|result| result.error_code.as_deref() == Some(ERROR_CODE_TAINT_BLOCKED))
    {
        ERROR_CODE_TAINT_BLOCKED.to_string()
    } else if round.results.iter().any(|result| {
        result.error_code.as_deref() == Some(ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE)
    }) {
        ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE.to_string()
    } else {
        ERROR_CODE_UPSTREAM_ERROR.to_string()
    }
}