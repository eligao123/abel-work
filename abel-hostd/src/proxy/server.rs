//! Axum-based local LLM proxy server with strict path whitelisting, taint
//! gates, atomic budget preflight, and SSE/non-stream settlement.

use axum::body::{Body, Bytes};
use axum::extract::{DefaultBodyLimit, State};
use axum::http::header::{self, HeaderValue};
use axum::http::{HeaderMap, StatusCode, Uri};
use axum::response::Response;
use axum::routing::post;
use axum::Router;
use futures_util::StreamExt;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::future::Future;
use std::path::Path;
use std::pin::Pin;
use std::sync::Arc;
use std::time::Duration;

use crate::proxy::ledger::{BlockedRequest, Ledger, PreflightReceipt, PreflightRequest, SettleRequest};
use crate::proxy::sse::{
    estimate_tokens_for_bytes, parse_non_streaming_usage, ProtocolKind, SseAuditContext,
    SseAuditStream,
};
use crate::proxy::taint::TaintScanner;
use crate::proxy::{now_ms, now_ms_u64, sha256_hex, ProxyError};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TargetScope {
    LocalOnly,
    CloudByok,
}

impl TargetScope {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::LocalOnly => "local_only",
            Self::CloudByok => "cloud_byok",
        }
    }
}

#[derive(Clone)]
pub struct ProviderConfig {
    pub base_url: String,
    pub api_key: String,
    pub protocol: ProtocolKind,
    pub target_scope: TargetScope,
    pub inject_include_usage: bool,
}

impl std::fmt::Debug for ProviderConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ProviderConfig")
            .field("base_url", &self.base_url)
            .field("api_key", &"<redacted>")
            .field("protocol", &self.protocol)
            .field("target_scope", &self.target_scope)
            .field("inject_include_usage", &self.inject_include_usage)
            .finish()
    }
}

impl ProviderConfig {
    pub fn new(
        base_url: impl Into<String>,
        api_key: impl Into<String>,
        protocol: ProtocolKind,
        target_scope: TargetScope,
        inject_include_usage: bool,
    ) -> Self {
        Self {
            base_url: base_url.into(),
            api_key: api_key.into(),
            protocol,
            target_scope,
            inject_include_usage,
        }
    }
}

pub struct ProxyState {
    pub ledger: Arc<Ledger>,
    pub taint: Arc<TaintScanner>,
    pub providers: HashMap<String, ProviderConfig>,
    pub client: reqwest::Client,
}

impl std::fmt::Debug for ProxyState {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let mut provider_ids: Vec<&String> = self.providers.keys().collect();
        provider_ids.sort();
        f.debug_struct("ProxyState")
            .field("providers", &provider_ids)
            .finish()
    }
}

impl ProxyState {
    pub fn new(
        ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
        providers: HashMap<String, ProviderConfig>,
    ) -> Result<Self, ProxyError> {
        Self::with_https_proxy(ledger, taint, providers, None)
    }

    pub(crate) fn with_https_proxy(
        ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
        providers: HashMap<String, ProviderConfig>,
        https_proxy: Option<&str>,
    ) -> Result<Self, ProxyError> {
        let mut builder = reqwest::Client::builder()
            .user_agent(concat!("AbelWork/", env!("CARGO_PKG_VERSION")))
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(120));
        if let Some(proxy) = https_proxy {
            builder = builder.proxy(reqwest::Proxy::https(proxy)
                .map_err(|_| ProxyError::Config("invalid Abel HTTPS proxy".to_string()))?);
        }
        let client = builder
            .build()
            .map_err(|_| ProxyError::Config("failed to build upstream HTTP client".to_string()))?;
        Ok(Self {
            ledger,
            taint,
            providers,
            client,
        })
    }
}

pub fn build_router(state: Arc<ProxyState>) -> Router {
    Router::new()
        .route("/proxy/{provider}/{*tail}", post(proxy_handler))
        .layer(DefaultBodyLimit::max(16 * 1024 * 1024))
        .with_state(state)
}

fn error_response(status: StatusCode, code: &'static str, message: &str) -> Response {
    let payload = json!({
        "error": {
            "type": "abel_proxy_error",
            "code": code,
            "message": message,
        }
    });
    let bytes = serde_json::to_vec(&payload)
        .unwrap_or_else(|_| br#"{"error":{"type":"abel_proxy_error","code":"ABEL_INTERNAL_ERROR","message":"proxy error"}}"#.to_vec());
    let mut response = Response::new(Body::from(bytes));
    *response.status_mut() = status;
    response
        .headers_mut()
        .insert(header::CONTENT_TYPE, HeaderValue::from_static("application/json"));
    response
}

fn validate_raw_path(raw_path: &str, query_present: bool) -> Option<(String, String)> {
    if query_present {
        return None;
    }
    let rest = raw_path.strip_prefix("/proxy/")?;
    let (provider_id, tail) = rest.split_once('/')?;
    if provider_id.is_empty()
        || tail.is_empty()
        || provider_id.contains("..")
        || provider_id.starts_with('/')
        || provider_id.contains('%')
        || provider_id.chars().any(|ch| ch.is_control())
    {
        return None;
    }
    if tail.starts_with('/')
        || tail.contains("..")
        || tail.contains('%')
        || tail.contains('?')
        || tail.contains('#')
        || tail.chars().any(|ch| ch.is_control())
    {
        return None;
    }
    Some((provider_id.to_string(), tail.to_string()))
}

fn whitelist_protocol(provider_protocol: ProtocolKind, tail: &str) -> Option<ProtocolKind> {
    match provider_protocol {
        ProtocolKind::Anthropic => {
            if tail == "v1/messages" {
                Some(ProtocolKind::Anthropic)
            } else {
                None
            }
        }
        ProtocolKind::OpenAiChat => {
            if tail == "v1/chat/completions" {
                Some(ProtocolKind::OpenAiChat)
            } else if tail == "v1/responses" {
                Some(ProtocolKind::OpenAiResponses)
            } else {
                None
            }
        }
        ProtocolKind::OpenAiResponses => {
            if tail == "v1/responses" {
                Some(ProtocolKind::OpenAiResponses)
            } else {
                None
            }
        }
    }
}

fn extract_session_token(headers: &HeaderMap) -> Option<String> {
    if let Some(value) = headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
    {
        let trimmed = value.trim();
        if let Some((scheme, token)) = trimmed.split_once(' ') {
            if scheme.eq_ignore_ascii_case("bearer") && !token.trim().is_empty() {
                return Some(token.trim().to_string());
            }
        }
    }
    for name in ["x-api-key", "x-abel-session-token"] {
        if let Some(value) = headers.get(name).and_then(|value| value.to_str().ok()) {
            let trimmed = value.trim();
            if !trimmed.is_empty() {
                return Some(trimmed.to_string());
            }
        }
    }
    None
}

fn prepare_outbound_body(
    body: &Bytes,
    parsed_body: Option<&Value>,
    is_streaming: bool,
    effective_protocol: ProtocolKind,
    provider: &ProviderConfig,
) -> Bytes {
    if !(is_streaming
        && effective_protocol == ProtocolKind::OpenAiChat
        && provider.inject_include_usage)
    {
        return body.clone();
    }
    let Some(parsed) = parsed_body else {
        return body.clone();
    };
    let mut value = parsed.clone();
    let Some(object) = value.as_object_mut() else {
        return body.clone();
    };
    match object
        .entry("stream_options".to_string())
        .or_insert_with(|| json!({}))
        .as_object_mut()
    {
        Some(stream_options) => {
            stream_options.insert("include_usage".to_string(), Value::Bool(true));
        }
        None => {
            object.insert(
                "stream_options".to_string(),
                json!({ "include_usage": true }),
            );
        }
    }
    serde_json::to_vec(&value)
        .map(Bytes::from)
        .unwrap_or_else(|_| body.clone())
}

fn record_gate_block(
    state: &ProxyState,
    session_id: &str,
    provider_id: &str,
    model_name: &str,
    target_scope: &str,
    gate_decision: &str,
    matched_doc_hashes: &[String],
    request_sha: &str,
    now: i64,
) {
    let _ = state.ledger.record_blocked(&BlockedRequest {
        session_id: session_id.to_string(),
        provider_id: provider_id.to_string(),
        model_name: model_name.to_string(),
        target_scope: target_scope.to_string(),
        gate_decision: gate_decision.to_string(),
        matched_doc_hashes: matched_doc_hashes.to_vec(),
        request_blob_sha256: request_sha.to_string(),
        now_ms: now,
    });
}

fn settle_upstream_error(
    state: &ProxyState,
    receipt: &PreflightReceipt,
    session_id: &str,
    response_sha: Option<String>,
    ttfb_ms: Option<i64>,
    total_ms: Option<i64>,
) {
    let _ = state.ledger.settle_record(&SettleRequest {
        seq_id: receipt.seq_id,
        session_id: session_id.to_string(),
        final_state: "UPSTREAM_ERROR".to_string(),
        input_tokens: 0,
        output_tokens: 0,
        cache_read_tokens: 0,
        cache_write_tokens: 0,
        reasoning_tokens: 0,
        usage_source: "NONE".to_string(),
        response_blob_sha256: response_sha,
        ttfb_ms,
        total_ms,
        now_ms: now_ms(),
    });
}

async fn proxy_handler(
    State(state): State<Arc<ProxyState>>,
    headers: HeaderMap,
    uri: Uri,
    body: Bytes,
) -> Response {
    let raw_path = uri.path();
    let Some((provider_id, tail)) = validate_raw_path(raw_path, uri.query().is_some()) else {
        return error_response(
            StatusCode::FORBIDDEN,
            "ABEL_PATH_NOT_ALLOWED",
            "proxied path is not allowed",
        );
    };

    let token = match extract_session_token(&headers) {
        Some(token) => token,
        None => {
            return error_response(
                StatusCode::UNAUTHORIZED,
                "ABEL_UNAUTHORIZED",
                "missing session token",
            )
        }
    };
    let auth_now = now_ms();
    let session = match state.ledger.authenticate_token(&token, auth_now) {
        Ok(session) => session,
        Err(ProxyError::Unauthorized) => {
            return error_response(
                StatusCode::UNAUTHORIZED,
                "ABEL_UNAUTHORIZED",
                "invalid session token",
            )
        }
        Err(ProxyError::SessionExpired) => {
            return error_response(
                StatusCode::UNAUTHORIZED,
                "ABEL_SESSION_EXPIRED",
                "session expired",
            )
        }
        Err(ProxyError::SessionRevoked) => {
            return error_response(
                StatusCode::FORBIDDEN,
                "ABEL_SESSION_REVOKED",
                "session revoked",
            )
        }
        Err(_) => {
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "ABEL_LEDGER_ERROR",
                "ledger unavailable",
            )
        }
    };

    let provider = match state.providers.get(&provider_id) {
        Some(provider) => provider.clone(),
        None => {
            return error_response(
                StatusCode::NOT_FOUND,
                "ABEL_UNKNOWN_PROVIDER",
                "unknown provider",
            )
        }
    };
    let Some(effective_protocol) = whitelist_protocol(provider.protocol, &tail) else {
        return error_response(
            StatusCode::FORBIDDEN,
            "ABEL_PATH_NOT_ALLOWED",
            "proxied path is not allowed",
        );
    };

    let body_text = String::from_utf8_lossy(&body).into_owned();
    let parsed_body = serde_json::from_str::<Value>(&body_text).ok();
    let model_name = parsed_body
        .as_ref()
        .and_then(|value| value.get("model"))
        .and_then(Value::as_str)
        .unwrap_or("unknown")
        .to_string();
    let is_streaming = parsed_body
        .as_ref()
        .and_then(|value| value.get("stream"))
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let request_sha = sha256_hex(&body);
    let now = now_ms();
    let now_u = now_ms_u64();
    let target_scope = provider.target_scope.as_str();

    // Defense 1: irreversible session taint latch blocks cloud routes.
    if session.taint_state == "LOCAL_ONLY_LATCHED" && provider.target_scope == TargetScope::CloudByok
    {
        record_gate_block(
            &state,
            &session.session_id,
            &provider_id,
            &model_name,
            target_scope,
            "BLOCK_SESSION_TAINT",
            &[],
            &request_sha,
            now,
        );
        return error_response(
            StatusCode::FORBIDDEN,
            "BLOCK_SESSION_TAINT",
            "session is latched to local-only scope",
        );
    }

    // Defense 2: explicit local-only marker and Winnowing fingerprint match.
    let taint_scan = match state.taint.scan_text(&body_text, now_u) {
        Ok(result) => result,
        Err(_) => {
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "ABEL_TAINT_SCANNER_ERROR",
                "taint scanner unavailable",
            )
        }
    };
    if taint_scan.is_match() {
        let reason = if taint_scan.explicit_local_marker {
            "EXPLICIT_LOCAL_MARKER"
        } else {
            "FINGERPRINT_MATCH"
        };
        let _ = state
            .ledger
            .latch_session_taint(&session.session_id, reason, now);
        record_gate_block(
            &state,
            &session.session_id,
            &provider_id,
            &model_name,
            target_scope,
            "BLOCK_TAINT",
            &taint_scan.matched_doc_hashes,
            &request_sha,
            now,
        );
        return error_response(
            StatusCode::FORBIDDEN,
            "BLOCK_TAINT",
            "request blocked by local-only taint policy",
        );
    }

    // Defense 3: opaque payload and forbidden attachment gate.
    let opaque = match state
        .taint
        .scan_opaque_payload(&body_text, session.strict_privacy_mode)
    {
        Ok(result) => result,
        Err(_) => {
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "ABEL_TAINT_SCANNER_ERROR",
                "taint scanner unavailable",
            )
        }
    };
    if let Some(reason) = opaque {
        let code = match reason.as_str() {
            "BLOCK_ATTACHMENT" => "BLOCK_ATTACHMENT",
            _ => "BLOCK_OPAQUE_PAYLOAD",
        };
        let _ = state.ledger.latch_session_taint(&session.session_id, code, now);
        record_gate_block(
            &state,
            &session.session_id,
            &provider_id,
            &model_name,
            target_scope,
            code,
            &[],
            &request_sha,
            now,
        );
        return error_response(
            StatusCode::FORBIDDEN,
            code,
            "opaque payload or attachment is not allowed",
        );
    }

    // Atomic preflight budget reservation and IN_FLIGHT ledger row.
    let estimated_tokens = estimate_tokens_for_bytes(body.len());
    let gate_allow = match provider.target_scope {
        TargetScope::LocalOnly => "ALLOW_LOCAL_ONLY",
        TargetScope::CloudByok => "ALLOW_CLOUD_BYOK",
    };
    let receipt = match state.ledger.record_preflight(&PreflightRequest {
        session_id: session.session_id.clone(),
        provider_id: provider_id.clone(),
        model_name: model_name.clone(),
        target_scope: target_scope.to_string(),
        gate_decision: gate_allow.to_string(),
        matched_doc_hashes: Vec::new(),
        request_blob_sha256: request_sha,
        reserved_tokens: estimated_tokens,
        now_ms: now,
    }) {
        Ok(receipt) => receipt,
        Err(ProxyError::BudgetExceeded(_)) => {
            return error_response(
                StatusCode::TOO_MANY_REQUESTS,
                "ABEL_BUDGET_EXCEEDED",
                "session token budget exceeded",
            )
        }
        Err(_) => {
            return error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "ABEL_LEDGER_ERROR",
                "ledger unavailable",
            )
        }
    };

    // Build upstream request with strict URL validation and no redirects.
    let url = format!("{}/{}", provider.base_url.trim_end_matches('/'), tail);
    if reqwest::Url::parse(&url).is_err() {
        settle_upstream_error(
            &state,
            &receipt,
            &session.session_id,
            None,
            None,
            Some(0),
        );
        if provider.target_scope == TargetScope::LocalOnly {
            return error_response(
                StatusCode::SERVICE_UNAVAILABLE,
                "ABEL_LOCAL_BACKEND_UNAVAILABLE",
                "local backend unavailable",
            );
        }
        return error_response(
            StatusCode::BAD_GATEWAY,
            "ABEL_UPSTREAM_ERROR",
            "upstream endpoint unavailable",
        );
    }
    let outbound_body = prepare_outbound_body(
        &body,
        parsed_body.as_ref(),
        is_streaming,
        effective_protocol,
        &provider,
    );
    let incoming_content_type = headers
        .get(header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .unwrap_or("application/json")
        .to_string();
    let mut request_builder = state
        .client
        .post(url)
        .header(reqwest::header::CONTENT_TYPE, incoming_content_type)
        .body(outbound_body);
    for name in ["accept", "anthropic-beta"] {
        if let Some(value) = headers.get(name).and_then(|value| value.to_str().ok()) {
            request_builder = request_builder.header(name, value);
        }
    }
    if let Some(version) = headers
        .get("anthropic-version")
        .and_then(|value| value.to_str().ok())
    {
        request_builder = request_builder.header("anthropic-version", version);
    }
    if !provider.api_key.is_empty() {
        match effective_protocol {
            ProtocolKind::Anthropic => {
                request_builder = request_builder.header("x-api-key", provider.api_key.as_str());
                if !headers.contains_key("anthropic-version") {
                    request_builder = request_builder.header("anthropic-version", "2023-06-01");
                }
            }
            ProtocolKind::OpenAiChat | ProtocolKind::OpenAiResponses => {
                request_builder = request_builder.bearer_auth(provider.api_key.as_str());
            }
        }
    }

    let started = std::time::Instant::now();
    let response = match request_builder.send().await {
        Ok(response) => response,
        Err(_) => {
            settle_upstream_error(
                &state,
                &receipt,
                &session.session_id,
                None,
                None,
                Some(crate::proxy::elapsed_ms(started)),
            );
            // Defense 4: local backend unreachable is fail-closed 503, never cloud fallback.
            if provider.target_scope == TargetScope::LocalOnly {
                return error_response(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "ABEL_LOCAL_BACKEND_UNAVAILABLE",
                    "local backend unavailable",
                );
            }
            return error_response(
                StatusCode::BAD_GATEWAY,
                "ABEL_UPSTREAM_ERROR",
                "upstream request failed",
            );
        }
    };

    let upstream_status = response.status();
    if !upstream_status.is_success() {
        let error_bytes = match response.bytes().await {
            Ok(bytes) => bytes,
            Err(_) => Bytes::new(),
        };
        let response_sha = Some(sha256_hex(&error_bytes));
        settle_upstream_error(
            &state,
            &receipt,
            &session.session_id,
            response_sha,
            None,
            Some(crate::proxy::elapsed_ms(started)),
        );
        let client_status =
            StatusCode::from_u16(upstream_status.as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
        return error_response(
            client_status,
            "ABEL_UPSTREAM_ERROR",
            "upstream returned an error",
        );
    }

    let content_type = response
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .unwrap_or("application/json")
        .to_string();
    let is_sse = content_type
        .to_ascii_lowercase()
        .contains("text/event-stream");

    if is_streaming && is_sse {
        let audit = SseAuditStream::new(
            effective_protocol,
            state.ledger.clone(),
            SseAuditContext {
                seq_id: receipt.seq_id,
                session_id: session.session_id.clone(),
                estimated_input_tokens: estimated_tokens,
            },
        );
        let upstream_stream = response.bytes_stream();
        let audited = audited_body(upstream_stream, audit);
        let builder = Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, content_type)
            .header(header::CACHE_CONTROL, "no-cache");
        return match builder.body(audited) {
            Ok(response) => response,
            Err(_) => error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                "ABEL_RESPONSE_BUILD_ERROR",
                "failed to build streaming response",
            ),
        };
    }

    let response_bytes = match response.bytes().await {
        Ok(bytes) => bytes,
        Err(_) => {
            settle_upstream_error(
                &state,
                &receipt,
                &session.session_id,
                None,
                None,
                Some(crate::proxy::elapsed_ms(started)),
            );
            return error_response(
                StatusCode::BAD_GATEWAY,
                "ABEL_UPSTREAM_ERROR",
                "failed to read upstream response",
            );
        }
    };
    let total_ms = crate::proxy::elapsed_ms(started);
    let usage = parse_non_streaming_usage(effective_protocol, &response_bytes, estimated_tokens);
    let response_sha = Some(sha256_hex(&response_bytes));
    let _ = state.ledger.settle_record(&SettleRequest {
        seq_id: receipt.seq_id,
        session_id: session.session_id.clone(),
        final_state: "COMPLETED".to_string(),
        input_tokens: usage.input_tokens,
        output_tokens: usage.output_tokens,
        cache_read_tokens: usage.cache_read_tokens,
        cache_write_tokens: usage.cache_write_tokens,
        reasoning_tokens: usage.reasoning_tokens,
        usage_source: usage.usage_source,
        response_blob_sha256: response_sha,
        ttfb_ms: Some(total_ms),
        total_ms: Some(total_ms),
        now_ms: now_ms(),
    });
    let builder = Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, content_type);
    match builder.body(Body::from(response_bytes)) {
        Ok(response) => response,
        Err(_) => error_response(
            StatusCode::INTERNAL_SERVER_ERROR,
            "ABEL_RESPONSE_BUILD_ERROR",
            "failed to build response",
        ),
    }
}

fn audited_body(
    upstream: impl futures_util::Stream<Item = Result<Bytes, reqwest::Error>> + Send + 'static,
    audit: SseAuditStream,
) -> Body {
    struct AuditState<S> {
        upstream: Pin<Box<S>>,
        audit: Option<SseAuditStream>,
    }
    let initial = AuditState {
        upstream: Box::pin(upstream),
        audit: Some(audit),
    };
    let stream = futures_util::stream::unfold(initial, |mut state| async move {
        match state.upstream.next().await {
            Some(Ok(chunk)) => {
                if let Some(audit) = state.audit.as_mut() {
                    audit.feed_bytes(&chunk);
                }
                Some((Ok::<Bytes, std::io::Error>(chunk), state))
            }
            Some(Err(_)) => {
                if let Some(mut audit) = state.audit.take() {
                    audit.finish_upstream_error();
                }
                Some((
                    Err(std::io::Error::other("upstream stream interrupted")),
                    state,
                ))
            }
            None => {
                if let Some(mut audit) = state.audit.take() {
                    audit.finish_natural();
                }
                None
            }
        }
    });
    Body::from_stream(stream)
}

#[cfg(unix)]
pub async fn serve_uds<F>(
    socket_path: impl AsRef<Path>,
    router: Router,
    shutdown: F,
) -> Result<(), ProxyError>
where
    F: Future<Output = ()> + Send + 'static,
{
    use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
    let socket_path = socket_path.as_ref();
    if let Some(parent) = socket_path.parent() {
        if !parent.as_os_str().is_empty() {
            if !parent.exists() {
                std::fs::DirBuilder::new()
                    .recursive(true)
                    .mode(0o700)
                    .create(parent)?;
            }
            if !is_shared_parent(parent) {
                let _ = std::fs::set_permissions(parent, std::fs::Permissions::from_mode(0o700));
            }
        }
    }
    match std::fs::symlink_metadata(socket_path) {
        Ok(metadata) => {
            if metadata.file_type().is_dir() {
                return Err(ProxyError::Io(
                    "socket path refers to a directory".to_string(),
                ));
            }
            std::fs::remove_file(socket_path)?;
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(ProxyError::from(error)),
    }
    let listener = tokio::net::UnixListener::bind(socket_path)?;
    std::fs::set_permissions(socket_path, std::fs::Permissions::from_mode(0o600))?;
    axum::serve(listener, router)
        .with_graceful_shutdown(shutdown)
        .await
        .map_err(|error| ProxyError::Io(error.to_string()))
}

#[cfg(not(unix))]
pub async fn serve_uds<F>(
    _socket_path: impl AsRef<Path>,
    _router: Router,
    _shutdown: F,
) -> Result<(), ProxyError>
where
    F: Future<Output = ()> + Send + 'static,
{
    Err(ProxyError::Io("UDS proxy server requires Unix".to_string()))
}

#[cfg(unix)]
fn is_shared_parent(path: &Path) -> bool {
    if matches!(
        path.to_str(),
        Some("/") | Some("/tmp") | Some("/var/tmp") | Some("/home") | Some("/run")
    ) {
        return true;
    }
    std::env::var_os("HOME").is_some_and(|home| path == Path::new(&home))
}
