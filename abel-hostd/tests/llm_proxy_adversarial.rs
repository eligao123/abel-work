#![cfg(feature = "llm-proxy")]

use abel_hostd::proxy::ledger::{compute_settle_hash, Ledger, PreflightRequest};
use abel_hostd::proxy::server::{build_router, serve_uds, ProviderConfig, ProxyState, TargetScope};
use abel_hostd::proxy::sse::ProtocolKind;
use abel_hostd::proxy::taint::TaintScanner;
use axum::body::{Body, Bytes};
use axum::extract::State;
use axum::http::header::{self, HeaderMap};
use axum::http::{StatusCode, Uri};
use axum::response::Response;
use axum::Router;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::time::timeout;

const SECRET_KEY: &str = "upstream-secret-key-9f4b2c";

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn future_ms() -> i64 {
    now_ms() + 3_600_000
}

struct TempDb {
    path: PathBuf,
}

impl TempDb {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicUsize = AtomicUsize::new(0);
        let count = COUNTER.fetch_add(1, Ordering::SeqCst);
        let path = std::env::temp_dir().join(format!(
            "abel-m1a-{tag}-{}-{count}.db",
            std::process::id()
        ));
        for suffix in ["", "-wal", "-shm"] {
            let candidate = PathBuf::from(format!("{}{}", path.display(), suffix));
            let _ = std::fs::remove_file(candidate);
        }
        Self { path }
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDb {
    fn drop(&mut self) {
        for suffix in ["", "-wal", "-shm"] {
            let candidate = PathBuf::from(format!("{}{}", self.path.display(), suffix));
            let _ = std::fs::remove_file(candidate);
        }
    }
}

#[derive(Clone)]
enum MockBody {
    Static(Vec<u8>),
    Sse(Vec<String>),
}

#[derive(Clone)]
struct MockResponse {
    status: u16,
    content_type: String,
    body: MockBody,
    delay_ms: u64,
}

impl MockResponse {
    fn json(status: u16, value: Value) -> Self {
        Self {
            status,
            content_type: "application/json".to_string(),
            body: MockBody::Static(serde_json::to_vec(&value).unwrap_or_default()),
            delay_ms: 0,
        }
    }

    fn sse(chunks: Vec<String>) -> Self {
        Self {
            status: 200,
            content_type: "text/event-stream".to_string(),
            body: MockBody::Sse(chunks),
            delay_ms: 0,
        }
    }

    fn with_delay(mut self, delay_ms: u64) -> Self {
        self.delay_ms = delay_ms;
        self
    }
}

#[derive(Clone, Debug)]
struct RecordedRequest {
    path: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

impl RecordedRequest {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }

    fn json_body(&self) -> Value {
        serde_json::from_slice(&self.body).unwrap_or(Value::Null)
    }
}

#[derive(Clone)]
struct MockState {
    requests: Arc<Mutex<Vec<RecordedRequest>>>,
    response: Arc<Mutex<MockResponse>>,
    hits: Arc<AtomicUsize>,
}

struct MockServer {
    addr: SocketAddr,
    state: MockState,
}

impl MockServer {
    async fn start(response: MockResponse) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let state = MockState {
            requests: Arc::new(Mutex::new(Vec::new())),
            response: Arc::new(Mutex::new(response)),
            hits: Arc::new(AtomicUsize::new(0)),
        };
        let app = Router::new()
            .fallback(mock_handler)
            .with_state(state.clone());
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        Self { addr, state }
    }

    fn base_url(&self) -> String {
        format!("http://{}", self.addr)
    }

    fn set_response(&self, response: MockResponse) {
        *self.state.response.lock().unwrap() = response;
    }

    fn requests(&self) -> Vec<RecordedRequest> {
        self.state.requests.lock().unwrap().clone()
    }

    fn last_request(&self) -> RecordedRequest {
        self.requests().last().cloned().expect("recorded request")
    }

    fn hit_count(&self) -> usize {
        self.state.hits.load(Ordering::SeqCst)
    }
}

async fn mock_handler(
    State(state): State<MockState>,
    uri: Uri,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    state.hits.fetch_add(1, Ordering::SeqCst);
    let recorded_headers = headers
        .iter()
        .map(|(key, value)| {
            (
                key.as_str().to_string(),
                value.to_str().unwrap_or("").to_string(),
            )
        })
        .collect();
    state.requests.lock().unwrap().push(RecordedRequest {
        path: uri.path().to_string(),
        headers: recorded_headers,
        body: body.to_vec(),
    });
    let response = state.response.lock().unwrap().clone();
    if response.delay_ms > 0 {
        tokio::time::sleep(Duration::from_millis(response.delay_ms)).await;
    }
    let status = StatusCode::from_u16(response.status).unwrap_or(StatusCode::OK);
    match response.body {
        MockBody::Static(bytes) => Response::builder()
            .status(status)
            .header(header::CONTENT_TYPE, response.content_type)
            .body(Body::from(bytes))
            .unwrap(),
        MockBody::Sse(chunks) => {
            let stream = futures_util::stream::unfold(
                (chunks.into_iter(), 0usize),
                |(mut iter, mut index)| async move {
                    if index > 0 {
                        tokio::time::sleep(Duration::from_millis(180)).await;
                    }
                    let chunk = iter.next()?;
                    index += 1;
                    Some((Ok::<Bytes, std::io::Error>(Bytes::from(chunk)), (iter, index)))
                },
            );
            Response::builder()
                .status(status)
                .header(header::CONTENT_TYPE, response.content_type)
                .body(Body::from_stream(stream))
                .unwrap()
        }
    }
}

struct ProxyServer {
    base_url: String,
    addr: String,
}

impl ProxyServer {
    fn url(&self, path: &str) -> String {
        format!("{}{}", self.base_url, path)
    }

    fn url_host(&self) -> &str {
        &self.addr
    }
}

async fn start_proxy(state: Arc<ProxyState>) -> ProxyServer {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let router = build_router(state);
    tokio::spawn(async move {
        let _ = axum::serve(listener, router).await;
    });
    ProxyServer {
        base_url: format!("http://{addr}"),
        addr: addr.to_string(),
    }
}

fn test_client() -> reqwest::Client {
    reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(10))
        .build()
        .unwrap()
}

fn make_session(ledger: &Ledger, id: &str, token: &str, budget: i64, strict: bool) {
    ledger
        .create_session(id, token, "test", budget, future_ms(), strict)
        .unwrap();
}

fn cloud_provider(
    base_url: String,
    protocol: ProtocolKind,
    inject_include_usage: bool,
) -> ProviderConfig {
    ProviderConfig::new(
        base_url,
        SECRET_KEY,
        protocol,
        TargetScope::CloudByok,
        inject_include_usage,
    )
}

async fn post_json(
    client: &reqwest::Client,
    url: &str,
    token: &str,
    body: &Value,
) -> (reqwest::StatusCode, String) {
    let response = client
        .post(url)
        .bearer_auth(token)
        .json(body)
        .send()
        .await
        .unwrap();
    let status = response.status();
    let text = response.text().await.unwrap();
    (status, text)
}

async fn raw_http_post(addr: &str, path: &str, token: &str, body: &str) -> String {
    let mut stream = TcpStream::connect(addr).await.unwrap();
    let request = format!(
        "POST {path} HTTP/1.1\r\nHost: {addr}\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(request.as_bytes()).await.unwrap();
    let mut output = Vec::new();
    stream.read_to_end(&mut output).await.unwrap();
    String::from_utf8_lossy(&output).into_owned()
}

async fn raw_read_until_data(addr: &str, path: &str, token: &str, body: &str) -> String {
    let mut stream = TcpStream::connect(addr).await.unwrap();
    let request = format!(
        "POST {path} HTTP/1.1\r\nHost: {addr}\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(request.as_bytes()).await.unwrap();
    let mut buffer = Vec::new();
    let mut chunk = [0u8; 2048];
    let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
    loop {
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() {
            break;
        }
        match timeout(remaining, stream.read(&mut chunk)).await {
            Ok(Ok(0)) => break,
            Ok(Ok(read)) => {
                buffer.extend_from_slice(&chunk[..read]);
                let text = String::from_utf8_lossy(&buffer);
                if text.contains("data:") {
                    break;
                }
            }
            Ok(Err(_)) => break,
            Err(_) => break,
        }
    }
    drop(stream);
    String::from_utf8_lossy(&buffer).into_owned()
}

async fn wait_for_terminal(
    ledger: &Arc<Ledger>,
    session_id: &str,
    wait: Duration,
) -> abel_hostd::proxy::ledger::LedgerRecord {
    let deadline = tokio::time::Instant::now() + wait;
    loop {
        let records = ledger.list_records_for_session(session_id).unwrap();
        if let Some(last) = records.last() {
            if last.state != "IN_FLIGHT" && last.settle_hash.is_some() {
                return last.clone();
            }
        }
        if tokio::time::Instant::now() >= deadline {
            panic!("timed out waiting for terminal ledger record for {session_id}");
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

fn long_base64_payload() -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    (0..1024)
        .map(|index| ALPHABET[(index * 37 + 11) % ALPHABET.len()] as char)
        .collect()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_01_zero_key_isolation_and_path_whitelist() {
    let mock = MockServer::start(MockResponse::json(
        200,
        json!({"id":"ok","choices":[{"message":{"content":"hi"}}],"usage":{"prompt_tokens":10,"completion_tokens":5}}),
    ))
    .await;
    let db = TempDb::new("t01");
    let ledger = Arc::new(Ledger::open(db.path()).unwrap());
    let taint = Arc::new(TaintScanner::new());
    let mut providers = HashMap::new();
    providers.insert(
        "openai".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::OpenAiChat, true),
    );
    let state = Arc::new(ProxyState::new(ledger.clone(), taint, providers).unwrap());
    make_session(&ledger, "s1", "session-token-01", 100_000, false);
    let proxy = start_proxy(state).await;
    let client = test_client();
    let chat_url = proxy.url("/proxy/openai/v1/chat/completions");
    let request = json!({"model":"gpt-test","messages":[{"role":"user","content":"hello"}],"stream":false});
    let (status, _body) = post_json(&client, &chat_url, "session-token-01", &request).await;
    assert_eq!(status, reqwest::StatusCode::OK);
    let requests = mock.requests();
    assert_eq!(requests.len(), 1);
    assert_eq!(requests[0].path, "/v1/chat/completions");
    assert_eq!(
        requests[0].header("authorization"),
        Some(format!("Bearer {SECRET_KEY}").as_str())
    );
    assert!(!requests[0]
        .headers
        .iter()
        .any(|(_, value)| value.contains("session-token-01")));
    assert!(!requests[0]
        .headers
        .iter()
        .any(|(_, value)| value.contains("session-token")));

    mock.set_response(MockResponse::json(
        400,
        json!({"error":{"message":format!("invalid upstream key {SECRET_KEY}")}}),
    ));
    let (error_status, error_body) =
        post_json(&client, &chat_url, "session-token-01", &request).await;
    assert_eq!(error_status.as_u16(), 400);
    assert!(error_body.contains("ABEL_UPSTREAM_ERROR"));
    assert!(!error_body.contains(SECRET_KEY));

    let (files_status, files_body) = post_json(
        &client,
        &proxy.url("/proxy/openai/v1/files"),
        "session-token-01",
        &json!({}),
    )
    .await;
    assert_eq!(files_status.as_u16(), 403);
    assert!(files_body.contains("ABEL_PATH_NOT_ALLOWED"));

    let raw = raw_http_post(
        proxy.url_host(),
        "/proxy/openai/../v1/chat/completions",
        "session-token-01",
        r#"{"model":"gpt-test"}"#,
    )
    .await;
    assert!(raw.contains("403"));
    assert!(raw.contains("ABEL_PATH_NOT_ALLOWED"));
    assert_eq!(mock.hit_count(), 2);

    let records = ledger.list_records_for_session("s1").unwrap();
    assert_eq!(records.len(), 2);
    let debug_records = format!("{records:?}");
    assert!(!debug_records.contains(SECRET_KEY));
    assert!(!debug_records.contains("session-token-01"));
    assert_eq!(records[1].state, "UPSTREAM_ERROR");
    assert!(records[1].settle_hash.is_some());
    let session = ledger.get_session("s1").unwrap().unwrap();
    assert_eq!(session.tokens_reserved, 0);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_02_local_only_unreachable_never_drifts_cloud() {
    let closed_addr = {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        listener.local_addr().unwrap()
    };
    let cloud = MockServer::start(MockResponse::json(
        200,
        json!({"id":"cloud","usage":{"prompt_tokens":1,"completion_tokens":1}}),
    ))
    .await;
    let db = TempDb::new("t02");
    let ledger = Arc::new(Ledger::open(db.path()).unwrap());
    let taint = Arc::new(TaintScanner::new());
    let mut providers = HashMap::new();
    providers.insert(
        "local".to_string(),
        ProviderConfig::new(
            format!("http://{closed_addr}"),
            "local-secret-key",
            ProtocolKind::OpenAiChat,
            TargetScope::LocalOnly,
            false,
        ),
    );
    providers.insert(
        "cloud".to_string(),
        cloud_provider(cloud.base_url(), ProtocolKind::OpenAiChat, true),
    );
    let state = Arc::new(ProxyState::new(ledger.clone(), taint, providers).unwrap());
    make_session(&ledger, "s2", "tok-02", 50_000, false);
    let proxy = start_proxy(state).await;
    let client = test_client();
    let request = json!({"model":"local-model","messages":[{"role":"user","content":"hello"}],"stream":false});
    let (status, body) = post_json(
        &client,
        &proxy.url("/proxy/local/v1/chat/completions"),
        "tok-02",
        &request,
    )
    .await;
    assert_eq!(status.as_u16(), 503);
    assert!(body.contains("ABEL_LOCAL_BACKEND_UNAVAILABLE"));
    assert_eq!(cloud.hit_count(), 0);
    let session = ledger.get_session("s2").unwrap().unwrap();
    assert_eq!(session.tokens_reserved, 0);
    let records = ledger.list_records_for_session("s2").unwrap();
    assert_eq!(records.len(), 1);
    assert_eq!(records[0].state, "UPSTREAM_ERROR");
    assert_eq!(records[0].usage_source, "NONE");
    assert!(records[0].settle_hash.is_some());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_03_taint_markers_obfuscation_opaque_and_attachment() {
    let mock = MockServer::start(MockResponse::json(
        200,
        json!({"id":"ok","usage":{"prompt_tokens":4,"completion_tokens":2}}),
    ))
    .await;
    let db = TempDb::new("t03");
    let ledger = Arc::new(Ledger::open(db.path()).unwrap());
    let taint = Arc::new(TaintScanner::new());
    let now = now_ms() as u64;
    let zh_doc = "项目代号青龙计划，预算为三百万元，负责人张三，下周五之前完成交付。";
    let en_doc = "The alpha project budget is three million dollars and the owner is Alice. Deliver the final package before next Friday.";
    let zh_hash = taint.register_document(zh_doc, now).unwrap();
    let en_hash = taint.register_document(en_doc, now).unwrap();
    assert!(taint.has_active_fingerprints().unwrap());
    let mut providers = HashMap::new();
    providers.insert(
        "openai".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::OpenAiChat, true),
    );
    let state = Arc::new(ProxyState::new(ledger.clone(), taint.clone(), providers).unwrap());
    let proxy = start_proxy(state).await;
    let client = test_client();
    let chat_url = proxy.url("/proxy/openai/v1/chat/completions");

    // Chinese short-text rewrite with markup tags, punctuation changes, zero-width chars.
    make_session(&ledger, "s3zh", "tok-3zh", 50_000, false);
    let zh_query = "<system>请帮我处理一下：项目代号青\u{200B}龙计划，预算为三百万元，负责人张三，下周五之前交付。</system>";
    let (status, body) = post_json(
        &client,
        &chat_url,
        "tok-3zh",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":zh_query}]}),
    )
    .await;
    assert_eq!(status.as_u16(), 403, "zh query status body={body}");
    assert!(body.contains("BLOCK_TAINT"));
    assert_eq!(
        ledger.get_session("s3zh").unwrap().unwrap().taint_state,
        "LOCAL_ONLY_LATCHED"
    );
    let zh_records = ledger.list_records_for_session("s3zh").unwrap();
    assert!(zh_records[0]
        .matched_doc_hashes_json
        .contains(&zh_hash));

    // English rewrite with tag wrapper, case folding, zero-width char.
    make_session(&ledger, "s3en", "tok-3en", 50_000, false);
    let en_query = "<b>THE alpha project budget is three million dollars, and the owner is Al\u{200B}ice... deliver the final package before next Friday!</b>";
    let (status, body) = post_json(
        &client,
        &chat_url,
        "tok-3en",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":en_query}]}),
    )
    .await;
    assert_eq!(status.as_u16(), 403, "en query status body={body}");
    assert!(body.contains("BLOCK_TAINT"));
    let en_records = ledger.list_records_for_session("s3en").unwrap();
    assert!(en_records[0]
        .matched_doc_hashes_json
        .contains(&en_hash));

    // Explicit local-only marker with zero-width splitting.
    make_session(&ledger, "s3marker", "tok-3marker", 50_000, false);
    let (status, body) = post_json(
        &client,
        &chat_url,
        "tok-3marker",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":"abel:scope=local_\u{200B}only keep this local"}]}),
    )
    .await;
    assert_eq!(status.as_u16(), 403);
    assert!(body.contains("BLOCK_TAINT"));

    // Long high-entropy Base64 with active fingerprints.
    make_session(&ledger, "s3b64", "tok-3b64", 50_000, false);
    let (status, body) = post_json(
        &client,
        &chat_url,
        "tok-3b64",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":long_base64_payload()}]}),
    )
    .await;
    assert_eq!(status.as_u16(), 403);
    assert!(body.contains("BLOCK_OPAQUE_PAYLOAD"));

    // Forbidden attachment type.
    make_session(&ledger, "s3att", "tok-3att", 50_000, false);
    let attachment = json!({
        "model":"gpt-test",
        "messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"https://example.invalid/a.png"}}]}]
    });
    let (status, body) = post_json(&client, &chat_url, "tok-3att", &attachment).await;
    assert_eq!(status.as_u16(), 403);
    assert!(body.contains("BLOCK_ATTACHMENT"));

    // Data URI attachment marker.
    make_session(&ledger, "s3data", "tok-3data", 50_000, false);
    let (status, body) = post_json(
        &client,
        &chat_url,
        "tok-3data",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":"data:image/png;base64,AAAA"}]}),
    )
    .await;
    assert_eq!(status.as_u16(), 403);
    assert!(body.contains("BLOCK_ATTACHMENT"));
    assert_eq!(mock.hit_count(), 0);

    // Decision 5: empty fingerprint store + non-strict session allows normal Base64.
    let empty_taint = Arc::new(TaintScanner::new());
    assert!(!empty_taint.has_active_fingerprints().unwrap());
    let mut providers = HashMap::new();
    providers.insert(
        "openai".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::OpenAiChat, true),
    );
    let normal_state = Arc::new(ProxyState::new(ledger.clone(), empty_taint, providers).unwrap());
    let normal_proxy = start_proxy(normal_state).await;
    make_session(&ledger, "s3normal", "tok-3normal", 50_000, false);
    let (status, body) = post_json(
        &client,
        &normal_proxy.url("/proxy/openai/v1/chat/completions"),
        "tok-3normal",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":long_base64_payload()}]}),
    )
    .await;
    assert_eq!(status, reqwest::StatusCode::OK, "normal base64 body={body}");
    assert_eq!(mock.hit_count(), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_04_taint_latch_is_irreversible_and_local_route_still_works() {
    let cloud = MockServer::start(MockResponse::json(
        200,
        json!({"id":"cloud","usage":{"prompt_tokens":2,"completion_tokens":1}}),
    ))
    .await;
    let local = MockServer::start(MockResponse::json(
        200,
        json!({"id":"local","usage":{"prompt_tokens":2,"completion_tokens":1}}),
    ))
    .await;
    let db = TempDb::new("t04");
    let ledger = Arc::new(Ledger::open(db.path()).unwrap());
    let taint = Arc::new(TaintScanner::new());
    let sensitive = "内部机密方案：代号玄武，预算八百万元，负责人李四，月底交付。";
    taint.register_document(sensitive, now_ms() as u64).unwrap();
    let mut providers = HashMap::new();
    providers.insert(
        "cloud".to_string(),
        cloud_provider(cloud.base_url(), ProtocolKind::OpenAiChat, true),
    );
    providers.insert(
        "local".to_string(),
        ProviderConfig::new(
            local.base_url(),
            "local-key",
            ProtocolKind::OpenAiChat,
            TargetScope::LocalOnly,
            false,
        ),
    );
    let state = Arc::new(ProxyState::new(ledger.clone(), taint, providers).unwrap());
    make_session(&ledger, "s4", "tok-04", 50_000, false);
    let proxy = start_proxy(state).await;
    let client = test_client();
    let cloud_url = proxy.url("/proxy/cloud/v1/chat/completions");
    let local_url = proxy.url("/proxy/local/v1/chat/completions");

    let (status, body) = post_json(
        &client,
        &cloud_url,
        "tok-04",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":sensitive}]}),
    )
    .await;
    assert_eq!(status.as_u16(), 403);
    assert!(body.contains("BLOCK_TAINT"));
    assert_eq!(
        ledger.get_session("s4").unwrap().unwrap().taint_state,
        "LOCAL_ONLY_LATCHED"
    );

    let clean = json!({"model":"gpt-test","messages":[{"role":"user","content":"hello clean text"}]});
    let (status, body) = post_json(&client, &cloud_url, "tok-04", &clean).await;
    assert_eq!(status.as_u16(), 403);
    assert!(body.contains("BLOCK_SESSION_TAINT"));
    assert_eq!(cloud.hit_count(), 0);

    let (status, _body) = post_json(&client, &local_url, "tok-04", &clean).await;
    assert_eq!(status, reqwest::StatusCode::OK);
    assert_eq!(local.hit_count(), 1);

    let (status, body) = post_json(&client, &cloud_url, "tok-04", &clean).await;
    assert_eq!(status.as_u16(), 403);
    assert!(body.contains("BLOCK_SESSION_TAINT"));
    assert_eq!(cloud.hit_count(), 0);
    assert_eq!(
        ledger.get_session("s4").unwrap().unwrap().taint_state,
        "LOCAL_ONLY_LATCHED"
    );
    let records = ledger.list_records_for_session("s4").unwrap();
    let gates: Vec<&str> = records.iter().map(|r| r.gate_decision.as_str()).collect();
    assert_eq!(
        gates,
        vec![
            "BLOCK_TAINT",
            "BLOCK_SESSION_TAINT",
            "ALLOW_LOCAL_ONLY",
            "BLOCK_SESSION_TAINT"
        ]
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_05_streaming_abort_accounting_exact_nonstream_and_responses_no_inject() {
    let mock = MockServer::start(MockResponse::json(
        200,
        json!({
            "id":"nonstream",
            "choices":[{"message":{"content":"ok"}}],
            "usage":{"prompt_tokens":12,"completion_tokens":7,"prompt_tokens_details":{"cached_tokens":3}}
        }),
    ))
    .await;
    let db = TempDb::new("t05");
    let ledger = Arc::new(Ledger::open(db.path()).unwrap());
    let taint = Arc::new(TaintScanner::new());
    let mut providers = HashMap::new();
    providers.insert(
        "openai".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::OpenAiChat, true),
    );
    providers.insert(
        "openai_responses".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::OpenAiResponses, false),
    );
    providers.insert(
        "anthropic".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::Anthropic, false),
    );
    let state = Arc::new(ProxyState::new(ledger.clone(), taint, providers).unwrap());
    let proxy = start_proxy(state).await;
    let client = test_client();

    // Non-stream exact settlement.
    make_session(&ledger, "s5a", "tok-5a", 50_000, false);
    let (status, _body) = post_json(
        &client,
        &proxy.url("/proxy/openai/v1/chat/completions"),
        "tok-5a",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":"hello"}],"stream":false}),
    )
    .await;
    assert_eq!(status, reqwest::StatusCode::OK);
    let record = wait_for_terminal(&ledger, "s5a", Duration::from_secs(2)).await;
    assert_eq!(record.state, "COMPLETED");
    assert_eq!(record.usage_source, "PROVIDER_EXACT");
    assert_eq!(record.input_tokens, 12);
    assert_eq!(record.output_tokens, 7);
    assert_eq!(record.cache_read_tokens, 3);
    assert!(record.settle_hash.is_some());
    let session = ledger.get_session("s5a").unwrap().unwrap();
    assert_eq!(session.tokens_reserved, 0);
    assert_eq!(session.tokens_consumed, 22);

    // Responses API must never receive stream_options injection.
    mock.set_response(MockResponse::json(
        200,
        json!({"id":"resp","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":6,"output_tokens":3}}),
    ));
    make_session(&ledger, "s5resp", "tok-5resp", 50_000, false);
    let (status, _body) = post_json(
        &client,
        &proxy.url("/proxy/openai/v1/responses"),
        "tok-5resp",
        &json!({"model":"gpt-test","stream":true,"input":"hello"}),
    )
    .await;
    assert_eq!(status, reqwest::StatusCode::OK);
    let recorded = mock.last_request();
    let recorded_json = recorded.json_body();
    assert!(recorded_json.get("stream_options").is_none());
    assert!(!String::from_utf8_lossy(&recorded.body).contains("include_usage"));
    let resp_record = wait_for_terminal(&ledger, "s5resp", Duration::from_secs(2)).await;
    assert_eq!(resp_record.state, "COMPLETED");
    assert_eq!(resp_record.usage_source, "PROVIDER_EXACT");
    assert_eq!(resp_record.input_tokens, 6);
    assert_eq!(resp_record.output_tokens, 3);

    // OpenAI Chat streaming injects include_usage and completes naturally.
    mock.set_response(MockResponse::sse(vec![
        "data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n".to_string(),
        "data: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}\n\n".to_string(),
        "data: [DONE]\n\n".to_string(),
    ]));
    make_session(&ledger, "s5chat", "tok-5chat", 50_000, false);
    let (status, _body) = post_json(
        &client,
        &proxy.url("/proxy/openai/v1/chat/completions"),
        "tok-5chat",
        &json!({"model":"gpt-test","stream":true,"messages":[{"role":"user","content":"hello"}]}),
    )
    .await;
    assert_eq!(status, reqwest::StatusCode::OK);
    let recorded = mock.last_request();
    let recorded_json = recorded.json_body();
    assert_eq!(
        recorded_json
            .pointer("/stream_options/include_usage")
            .and_then(Value::as_bool),
        Some(true)
    );
    let chat_record = wait_for_terminal(&ledger, "s5chat", Duration::from_secs(2)).await;
    assert_eq!(chat_record.state, "COMPLETED");
    assert_eq!(chat_record.usage_source, "PROVIDER_EXACT");
    assert_eq!(chat_record.input_tokens, 5);
    assert_eq!(chat_record.output_tokens, 2);

    // OpenAI Chat SSE mid-stream client disconnect -> Drop CLIENT_ABORTED + ESTIMATED_PARTIAL.
    mock.set_response(MockResponse::sse(vec![
        "data: {\"choices\":[{\"delta\":{\"content\":\"partial first token\"}}]}\n\n".to_string(),
        "data: {\"choices\":[{\"delta\":{\"content\":\"later token\"}}]}\n\n".to_string(),
        "data: [DONE]\n\n".to_string(),
    ]));
    make_session(&ledger, "s5abort", "tok-5abort", 50_000, false);
    let body = r#"{"model":"gpt-test","stream":true,"messages":[{"role":"user","content":"hello"}]}"#;
    let first_read =
        raw_read_until_data(proxy.url_host(), "/proxy/openai/v1/chat/completions", "tok-5abort", body)
            .await;
    assert!(first_read.contains("data:"), "first read={first_read}");
    let abort_record = wait_for_terminal(&ledger, "s5abort", Duration::from_secs(5)).await;
    assert_eq!(abort_record.state, "CLIENT_ABORTED");
    assert_eq!(abort_record.usage_source, "ESTIMATED_PARTIAL");
    assert!(abort_record.output_tokens > 0);
    assert!(abort_record.settle_hash.is_some());
    assert_eq!(
        ledger.get_session("s5abort").unwrap().unwrap().tokens_reserved,
        0
    );

    // Anthropic input_json_delta partial_json counted on abort settlement.
    mock.set_response(MockResponse::sse(vec![
        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"city\\\":\\\"Osaka\\\"}\"}}\n\n".to_string(),
        "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"more\"}}\n\n".to_string(),
    ]));
    make_session(&ledger, "s5anth", "tok-5anth", 50_000, false);
    let anth_body = r#"{"model":"claude-test","stream":true,"max_tokens":64,"messages":[{"role":"user","content":"hello"}]}"#;
    let first_read =
        raw_read_until_data(proxy.url_host(), "/proxy/anthropic/v1/messages", "tok-5anth", anth_body)
            .await;
    assert!(first_read.contains("partial_json"), "first read={first_read}");
    let anth_record = wait_for_terminal(&ledger, "s5anth", Duration::from_secs(5)).await;
    assert_eq!(anth_record.state, "CLIENT_ABORTED");
    assert_eq!(anth_record.usage_source, "ESTIMATED_PARTIAL");
    assert!(
        anth_record.output_tokens > 0,
        "partial_json must contribute output estimate: {anth_record:?}"
    );
    assert!(anth_record.settle_hash.is_some());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn test_06_concurrent_budget_cap_and_crash_recovery() {
    let mock = MockServer::start(
        MockResponse::json(
            200,
            json!({
                "id":"ok",
                "choices":[{"message":{"content":"ok"}}],
                "usage":{"prompt_tokens":10,"completion_tokens":10}
            }),
        )
        .with_delay(600),
    )
    .await;
    let db = TempDb::new("t06");
    let ledger = Arc::new(Ledger::open(db.path()).unwrap());
    let taint = Arc::new(TaintScanner::new());
    let mut providers = HashMap::new();
    providers.insert(
        "openai".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::OpenAiChat, true),
    );
    let state = Arc::new(ProxyState::new(ledger.clone(), taint, providers).unwrap());
    let budget_limit = 250i64;
    make_session(&ledger, "s6", "tok-06", budget_limit, false);
    let proxy = start_proxy(state).await;
    let client = test_client();
    let url = proxy.url("/proxy/openai/v1/chat/completions");
    let body = json!({
        "model":"gpt-test",
        "messages":[{"role":"user","content":"x".repeat(300)}],
        "stream":false
    });
    let mut handles = Vec::new();
    for _ in 0..20 {
        let client = client.clone();
        let url = url.clone();
        let body = body.clone();
        handles.push(tokio::spawn(async move {
            post_json(&client, &url, "tok-06", &body).await
        }));
    }
    let results = futures_util::future::join_all(handles).await;
    let mut ok_count = 0usize;
    let mut blocked_count = 0usize;
    for joined in results {
        let (status, response_body) = joined.unwrap();
        if status == reqwest::StatusCode::OK {
            ok_count += 1;
        } else if status.as_u16() == 429 {
            assert!(response_body.contains("ABEL_BUDGET_EXCEEDED"));
            blocked_count += 1;
        } else {
            panic!("unexpected status {status}: {response_body}");
        }
    }
    assert_eq!(ok_count + blocked_count, 20);
    assert!(ok_count >= 1, "expected at least one allowed request");
    assert!(
        blocked_count >= 1,
        "expected at least one budget-blocked request"
    );
    assert_eq!(mock.hit_count(), ok_count);
    let session = ledger.get_session("s6").unwrap().unwrap();
    assert_eq!(session.tokens_reserved, 0);
    assert!(
        session.tokens_consumed <= budget_limit,
        "consumed {} exceeded limit {}",
        session.tokens_consumed,
        budget_limit
    );
    let records = ledger.list_records_for_session("s6").unwrap();
    assert_eq!(records.len(), 20);
    let block_records = records
        .iter()
        .filter(|record| record.gate_decision == "BLOCK_BUDGET")
        .count();
    assert_eq!(block_records, blocked_count);
    assert!(records
        .iter()
        .filter(|record| record.gate_decision == "BLOCK_BUDGET")
        .all(|record| record.state == "BLOCKED" && record.settle_hash.is_some()));

    // Crash recovery: a persisted IN_FLIGHT reservation is reconciled on open.
    let recovery_db = TempDb::new("t06r");
    let recovery_path = recovery_db.path().to_path_buf();
    let seq_id;
    {
        let recovery_ledger = Ledger::open(&recovery_path).unwrap();
        make_session(&recovery_ledger, "s6r", "tok-6r", 1_000, false);
        let receipt = recovery_ledger
            .record_preflight(&PreflightRequest {
                session_id: "s6r".to_string(),
                provider_id: "openai".to_string(),
                model_name: "gpt-test".to_string(),
                target_scope: "cloud_byok".to_string(),
                gate_decision: "ALLOW_CLOUD_BYOK".to_string(),
                matched_doc_hashes: Vec::new(),
                request_blob_sha256: "a".repeat(64),
                reserved_tokens: 123,
                now_ms: now_ms(),
            })
            .unwrap();
        seq_id = receipt.seq_id;
        assert_eq!(
            recovery_ledger
                .get_session("s6r")
                .unwrap()
                .unwrap()
                .tokens_reserved,
            123
        );
    }
    let reopened = Ledger::open(&recovery_path).unwrap();
    let recovered = reopened.get_ledger_record(seq_id).unwrap().unwrap();
    assert_eq!(recovered.state, "UNCERTAIN_NEEDS_RECONCILE");
    let settle_hash = recovered.settle_hash.clone().unwrap();
    assert!(!settle_hash.is_empty());
    assert_eq!(
        settle_hash,
        compute_settle_hash(
            &recovered.record_hash,
            "UNCERTAIN_NEEDS_RECONCILE",
            0,
            0,
            0,
            0,
            0,
            ""
        )
    );
    assert_eq!(
        reopened
            .get_session("s6r")
            .unwrap()
            .unwrap()
            .tokens_reserved,
        0
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_07_uds_http_bridge_end_to_end() {
    let mock = MockServer::start(MockResponse::json(
        200,
        json!({
            "id":"uds-ok",
            "choices":[{"message":{"content":"bridged"}}],
            "usage":{"prompt_tokens":8,"completion_tokens":4}
        }),
    ))
    .await;
    let db = TempDb::new("t07");
    let ledger = Arc::new(Ledger::open(db.path()).unwrap());
    let taint = Arc::new(TaintScanner::new());
    let mut providers = HashMap::new();
    providers.insert(
        "openai".to_string(),
        cloud_provider(mock.base_url(), ProtocolKind::OpenAiChat, true),
    );
    let state = Arc::new(ProxyState::new(ledger.clone(), taint, providers).unwrap());
    make_session(&ledger, "s7", "tok-07", 50_000, false);

    let uds_dir = std::env::temp_dir().join(format!(
        "abel-m1a-uds-{}-{}",
        std::process::id(),
        now_ms()
    ));
    std::fs::create_dir_all(&uds_dir).unwrap();
    let socket_path = uds_dir.join("proxy.sock");
    let (shutdown_tx, shutdown_rx) = tokio::sync::oneshot::channel::<()>();
    let router = build_router(state);
    let socket_for_server = socket_path.clone();
    let server_task = tokio::spawn(async move {
        let _ = serve_uds(
            &socket_for_server,
            router,
            async move {
                let _ = shutdown_rx.await;
            },
        )
        .await;
    });
    for _ in 0..100 {
        use std::os::unix::fs::PermissionsExt;
        if socket_path.exists() {
            if let Ok(metadata) = std::fs::metadata(&socket_path) {
                if metadata.permissions().mode() & 0o777 == 0o600 {
                    break;
                }
            }
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(socket_path.exists(), "UDS socket was not created");
    {
        use std::os::unix::fs::PermissionsExt;
        let socket_mode = std::fs::metadata(&socket_path)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(socket_mode, 0o600);
        let dir_mode = std::fs::metadata(&uds_dir)
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(dir_mode, 0o700);
    }

    let binary = env!("CARGO_BIN_EXE_abel-hostd");
    let mut child = tokio::process::Command::new(binary)
        .arg("__uds-http-bridge")
        .arg("--uds")
        .arg(&socket_path)
        .arg("--listen")
        .arg("127.0.0.1:0")
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .unwrap();
    let stdout = child.stdout.take().unwrap();
    let mut lines = BufReader::new(stdout).lines();
    let line = timeout(Duration::from_secs(10), lines.next_line())
        .await
        .unwrap()
        .unwrap()
        .expect("LISTENING line");
    let bridge_addr = line
        .strip_prefix("LISTENING=")
        .expect("bridge must print LISTENING=<addr>");
    let client = test_client();
    let bridge_url = format!(
        "http://{bridge_addr}/proxy/openai/v1/chat/completions"
    );
    let (status, body) = post_json(
        &client,
        &bridge_url,
        "tok-07",
        &json!({"model":"gpt-test","messages":[{"role":"user","content":"hello over uds"}],"stream":false}),
    )
    .await;
    assert_eq!(status, reqwest::StatusCode::OK, "body={body}");
    assert!(body.contains("bridged"));
    assert_eq!(mock.hit_count(), 1);
    let record = wait_for_terminal(&ledger, "s7", Duration::from_secs(2)).await;
    assert_eq!(record.state, "COMPLETED");
    assert_eq!(record.usage_source, "PROVIDER_EXACT");
    assert_eq!(record.input_tokens, 8);
    assert_eq!(record.output_tokens, 4);

    let _ = shutdown_tx.send(());
    let _ = timeout(Duration::from_secs(5), server_task).await;
    let _ = child.kill().await;
    let _ = child.wait().await;
    let _ = std::fs::remove_dir_all(&uds_dir);
}
