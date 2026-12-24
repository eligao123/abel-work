#![cfg(feature = "agent-sandbox")]

use abel_hostd::planner::artifact::{
    compute_plan_intent_hash, load_frozen_plan_artifact,
};
use abel_hostd::planner::broadcast::{open_audited_sse_stream, seat_reservation_tokens};
use abel_hostd::planner::evidence::{load_evidence_pack, WorkspaceSnapshot};
use abel_hostd::planner::scout::phase0_evidence_pack;
use abel_hostd::planner::{
    LlmEndpoint, PlanStreamEvent, PlannerConfig, PlannerEngine, PrivacyMode, SeatConfig,
    WorkspaceSnapshot as ReexportedSnapshot,
};
use abel_hostd::proxy::ledger::{BlockedRequest, Ledger};
use abel_hostd::proxy::server::TargetScope;
use abel_hostd::proxy::sse::ProtocolKind;
use abel_hostd::proxy::taint::TaintScanner;
use abel_hostd::sandbox::approval_ledger::{
    ApprovalLedger, PendingApproval, PlanSessionRecord,
};
use axum::body::{Body, Bytes};
use axum::extract::State;
use axum::http::{header, StatusCode};
use axum::response::Response;
use axum::Router;
use futures_util::stream;
use serde_json::{json, Value};
use std::fs;
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::task::JoinHandle;
use tokio::time::timeout;

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or(0)
}

fn future_ms() -> i64 {
    now_ms() + 3_600_000
}

fn sha256_hex(bytes: &[u8]) -> String {
    abel_hostd::planner::sha256_hex_bytes(bytes)
}

struct TempRepo {
    root: PathBuf,
}

impl TempRepo {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicUsize = AtomicUsize::new(0);
        let count = COUNTER.fetch_add(1, Ordering::SeqCst);
        let root = std::env::temp_dir().join(format!(
            "abel-plan-{tag}-{}-{count}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).expect("create temp repo");
        let repo = Self { root };
        repo.git(&["init", "-q"]);
        repo.git(&["config", "user.email", "plan-test@example.com"]);
        repo.git(&["config", "user.name", "Plan Test"]);
        repo.write_file("README.md", "initial readme\n");
        repo.commit_all("initial");
        repo
    }

    fn git(&self, args: &[&str]) {
        let output = Command::new("git")
            .arg("-C")
            .arg(&self.root)
            .args(args)
            .output()
            .expect("run git");
        assert!(
            output.status.success(),
            "git {:?} failed: stdout={} stderr={}",
            args,
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
    }

    fn write_file(&self, relative: &str, content: &str) {
        let path = self.root.join(relative);
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).expect("create parent");
        }
        fs::write(&path, content).expect("write repo file");
    }

    fn commit_all(&self, message: &str) {
        self.git(&["add", "-A"]);
        self.git(&["commit", "-q", "-m", message]);
    }
}

impl Drop for TempRepo {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}

struct TestState {
    dir: PathBuf,
    db_path: PathBuf,
    ledger: Arc<ApprovalLedger>,
    proxy: Arc<Ledger>,
    taint: Arc<TaintScanner>,
}

impl TestState {
    fn new(tag: &str, session_id: &str, budget: i64) -> Self {
        static COUNTER: AtomicUsize = AtomicUsize::new(0);
        let count = COUNTER.fetch_add(1, Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!(
            "abel-plan-state-{tag}-{}-{count}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("create state dir");
        let ledger = Arc::new(ApprovalLedger::open(&dir).expect("open approval ledger"));
        let db_path = dir.join("abel_hostd.db");
        let proxy = Arc::new(Ledger::open(&db_path).expect("open proxy ledger"));
        proxy
            .create_session(
                session_id,
                &format!("raw-token-{session_id}"),
                "openai",
                budget,
                future_ms(),
                false,
            )
            .expect("create proxy session");
        let taint = Arc::new(TaintScanner::new());
        Self {
            dir,
            db_path,
            ledger,
            proxy,
            taint,
        }
    }
}

impl Drop for TestState {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
    }
}

#[derive(Clone)]
enum MockAction {
    Json(Value),
    Hang,
    Sse {
        chunks: Vec<String>,
        stall_after_first: bool,
    },
}

type MockHandler = Arc<dyn Fn(&Value) -> MockAction + Send + Sync>;

struct MockState {
    hits: AtomicUsize,
    requests: Mutex<Vec<Value>>,
    handler: MockHandler,
}

struct MockServer {
    base_url: String,
    state: Arc<MockState>,
    handle: JoinHandle<()>,
}

impl MockServer {
    fn hits(&self) -> usize {
        self.state.hits.load(Ordering::SeqCst)
    }

    fn requests(&self) -> Vec<Value> {
        self.state
            .requests
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_default()
    }
}

impl Drop for MockServer {
    fn drop(&mut self) {
        self.handle.abort();
    }
}

async fn mock_fallback(State(state): State<Arc<MockState>>, body: Bytes) -> Response {
    let value: Value = serde_json::from_slice(&body).unwrap_or(Value::Null);
    state.hits.fetch_add(1, Ordering::SeqCst);
    if let Ok(mut guard) = state.requests.lock() {
        guard.push(value.clone());
    }
    let action = (state.handler)(&value);
    match action {
        MockAction::Json(value) => Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(serde_json::to_vec(&value).unwrap_or_default()))
            .expect("json response"),
        MockAction::Hang => {
            tokio::time::sleep(Duration::from_secs(30)).await;
            Response::builder()
                .status(StatusCode::OK)
                .body(Body::from("late"))
                .expect("hang response")
        }
        MockAction::Sse {
            chunks,
            stall_after_first,
        } => {
            let body_stream = stream::unfold(
                (chunks, 0usize, stall_after_first),
                |(chunks, index, stall)| async move {
                    if index >= chunks.len() {
                        if stall {
                            tokio::time::sleep(Duration::from_secs(30)).await;
                        }
                        return None;
                    }
                    if index > 0 {
                        tokio::time::sleep(Duration::from_millis(5)).await;
                    }
                    let chunk = chunks[index].clone();
                    Some((
                        Ok::<Bytes, std::io::Error>(Bytes::from(chunk)),
                        (chunks, index + 1, stall),
                    ))
                },
            );
            Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, "text/event-stream")
                .body(Body::from_stream(body_stream))
                .expect("sse response")
        }
    }
}

async fn spawn_mock<F>(handler: F) -> MockServer
where
    F: Fn(&Value) -> MockAction + Send + Sync + 'static,
{
    let state = Arc::new(MockState {
        hits: AtomicUsize::new(0),
        requests: Mutex::new(Vec::new()),
        handler: Arc::new(handler),
    });
    let app = Router::new()
        .fallback(mock_fallback)
        .with_state(state.clone());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind mock listener");
    let addr = listener.local_addr().expect("mock addr");
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    MockServer {
        base_url: format!("http://{}", addr),
        state,
        handle,
    }
}

fn chat_json(content: &str) -> Value {
    json!({
        "id": "mock-chat",
        "object": "chat.completion",
        "choices": [{
            "index": 0,
            "message": {"role": "assistant", "content": content},
            "finish_reason": "stop"
        }],
        "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
    })
}

fn plan_reply(summary: &str, step_id: &str, title: &str) -> MockAction {
    let content = json!({
        "summary": summary,
        "plan_steps": [{
            "step_id": step_id,
            "title": title,
            "rationale": "grounded in the gathered evidence",
            "touched_files": ["README.md"]
        }],
        "touched_files": ["README.md"],
        "risks": [{"severity": "medium", "summary": "verify before execution"}],
        "missing_evidence": [],
        "need_more_evidence": false,
        "conflict": false
    })
    .to_string();
    MockAction::Json(chat_json(&content))
}

fn missing_reply(summary: &str, missing: Value) -> MockAction {
    let content = json!({
        "summary": summary,
        "plan_steps": [],
        "touched_files": [],
        "risks": [],
        "missing_evidence": missing,
        "need_more_evidence": true,
        "conflict": false
    })
    .to_string();
    MockAction::Json(chat_json(&content))
}

fn request_prompt_text(request: &Value) -> String {
    let mut parts = Vec::new();
    if let Some(messages) = request.get("messages").and_then(Value::as_array) {
        for message in messages {
            if let Some(content) = message.get("content").and_then(Value::as_str) {
                parts.push(content.to_string());
            }
        }
    }
    if let Some(system) = request.get("system").and_then(Value::as_str) {
        parts.push(system.to_string());
    }
    parts.join("\n")
}

fn request_user_json(request: &Value) -> Option<Value> {
    let messages = request.get("messages").and_then(Value::as_array)?;
    for message in messages {
        if message.get("role").and_then(Value::as_str) == Some("user") {
            let content = message.get("content").and_then(Value::as_str)?;
            return serde_json::from_str::<Value>(content).ok();
        }
    }
    None
}

fn request_hop(request: &Value) -> Option<u64> {
    request_user_json(request)?.get("hop")?.as_u64()
}

fn request_role(request: &Value) -> String {
    request_user_json(request)
        .and_then(|value| value.get("role").and_then(Value::as_str).map(str::to_string))
        .or_else(|| {
            let prompt = request_prompt_text(request);
            ["Architect", "RedTeam", "RealityCheck", "LocalSeat"]
                .iter()
                .find(|role| prompt.contains(**role))
                .map(|role| role.to_string())
        })
        .unwrap_or_else(|| "unknown".to_string())
}

fn endpoint(
    base_url: &str,
    model: &str,
    target_scope: TargetScope,
    timeout_ms: u64,
) -> LlmEndpoint {
    LlmEndpoint::new(
        "mock-provider",
        model,
        base_url,
        "mock-api-key",
        ProtocolKind::OpenAiChat,
        target_scope,
        timeout_ms,
    )
}

fn assert_monotonic_events(events: &[PlanStreamEvent]) {
    assert!(!events.is_empty(), "expected at least one stream event");
    for (index, event) in events.iter().enumerate() {
        assert_eq!(event.sequence, (index + 1) as u64, "sequence must be monotonic");
        assert!(!event.plan_id.is_empty());
        assert!(!event.stage.is_empty());
        assert!(event.hop <= 1, "hop must never exceed 1");
    }
}

async fn wait_until<F>(mut predicate: F, timeout_ms: u64) -> bool
where
    F: FnMut() -> bool,
{
    let started = Instant::now();
    loop {
        if predicate() {
            return true;
        }
        if started.elapsed() >= Duration::from_millis(timeout_ms) {
            return false;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
}

fn closed_local_url() -> String {
    let listener = TcpListener::bind("127.0.0.1:0").expect("reserve closed port");
    let port = listener.local_addr().expect("closed port addr").port();
    drop(listener);
    format!("http://127.0.0.1:{port}")
}

fn final_stage_event(events: &[PlanStreamEvent]) -> &PlanStreamEvent {
    events.last().expect("final event")
}

// ---------------------------------------------------------------------------
// 1. Offline no-drift + local single-seat degradation / fail-closed block.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_01_local_only_gate_blocked_then_local_degraded_single() {
    let repo = TempRepo::new("localonly");
    repo.write_file(".abel-local-only", "abel:scope=local_only\n");
    repo.commit_all("add local-only sentinel");

    // --- (a) local mock closed: fail-closed BLOCKED with zero cloud requests.
    let cloud_closed = spawn_mock(|request| {
        let role = request_role(request);
        plan_reply(&format!("{role} summary"), "1", "Cloud step")
    })
    .await;
    let cloud_endpoint = endpoint(
        &cloud_closed.base_url,
        "cloud-model",
        TargetScope::CloudByok,
        2_000,
    );
    let local_closed_endpoint = endpoint(
        &closed_local_url(),
        "local-model",
        TargetScope::LocalOnly,
        800,
    );
    let state_closed = TestState::new("t1a", "sess-1a", 1_000_000);
    let mut config_closed = PlannerConfig::new(
        "plan-1a",
        "sess-1a",
        "Plan a local-only refactor",
        &repo.root,
    );
    config_closed.seats = vec![
        SeatConfig::new("Architect", cloud_endpoint.clone()),
        SeatConfig::new("LocalSeat", local_closed_endpoint),
    ];
    config_closed.scout_endpoint = Some(cloud_endpoint.clone());
    let engine_closed = PlannerEngine::new(
        config_closed,
        state_closed.ledger.clone(),
        state_closed.proxy.clone(),
        state_closed.taint.clone(),
    )
    .expect("engine closed");
    let mut rx = engine_closed.subscribe();
    let outcome_closed = engine_closed.run().await;
    assert_eq!(outcome_closed.final_state, "BLOCKED");
    assert_eq!(outcome_closed.privacy_mode, PrivacyMode::LocalBlockedNoBackend);
    assert_eq!(
        outcome_closed.error_code.as_deref(),
        Some("ABEL_LOCAL_BACKEND_UNAVAILABLE")
    );
    assert_eq!(cloud_closed.hits(), 0, "cloud mock must see zero requests");
    let blocked_event = final_stage_event(&outcome_closed.events);
    assert_eq!(blocked_event.stage, "BLOCKED");
    assert_eq!(blocked_event.privacy_mode, PrivacyMode::LocalBlockedNoBackend);
    assert_eq!(
        blocked_event.error_code.as_deref(),
        Some("ABEL_LOCAL_BACKEND_UNAVAILABLE")
    );
    assert_monotonic_events(&outcome_closed.events);
    let mut received = Vec::new();
    while let Ok(event) = rx.try_recv() {
        received.push(event);
    }
    assert_eq!(received.len(), outcome_closed.events.len());
    let session_after_block = state_closed
        .proxy
        .get_session("sess-1a")
        .expect("session lookup")
        .expect("session exists");
    assert_eq!(session_after_block.taint_state, "LOCAL_ONLY_LATCHED");
    assert_eq!(
        session_after_block.taint_reason.as_deref(),
        Some("LOCAL_ONLY_EVIDENCE")
    );

    // --- (b) local mock open: LOCAL_DEGRADED_SINGLE, cloud still zero hits.
    let cloud_open = spawn_mock(|request| {
        let role = request_role(request);
        plan_reply(&format!("{role} summary"), "1", "Cloud step")
    })
    .await;
    let cloud_endpoint_open = endpoint(
        &cloud_open.base_url,
        "cloud-model",
        TargetScope::CloudByok,
        2_000,
    );
    let local_mock = spawn_mock(|_request| {
        plan_reply("local seat plan", "l1", "Local step")
    })
    .await;
    let local_open_endpoint = endpoint(
        &local_mock.base_url,
        "local-model",
        TargetScope::LocalOnly,
        2_000,
    );
    let state_open = TestState::new("t1b", "sess-1b", 1_000_000);
    let mut config_open = PlannerConfig::new(
        "plan-1b",
        "sess-1b",
        "Plan a local-only refactor with local seat",
        &repo.root,
    );
    config_open.seats = vec![
        SeatConfig::new("Architect", cloud_endpoint_open.clone()),
        SeatConfig::new("RedTeam", local_open_endpoint),
    ];
    config_open.scout_endpoint = Some(cloud_endpoint_open.clone());
    let engine_open = PlannerEngine::new(
        config_open,
        state_open.ledger.clone(),
        state_open.proxy.clone(),
        state_open.taint.clone(),
    )
    .expect("engine open");
    let outcome_open = engine_open.run().await;
    assert_eq!(outcome_open.final_state, "FROZEN");
    assert_eq!(
        outcome_open.privacy_mode,
        PrivacyMode::LocalDegradedSingle
    );
    assert!(outcome_open.quorum_degraded);
    assert_eq!(
        outcome_open.degradation_reason.as_deref(),
        Some("LOCAL_ONLY_SEAT_PRUNED")
    );
    assert_eq!(cloud_open.hits(), 0, "cloud mock must remain at zero");
    assert!(local_mock.hits() >= 1, "local mock must serve the plan");
    let artifact = outcome_open.frozen_artifact.as_ref().expect("artifact");
    assert_eq!(artifact.privacy_mode, PrivacyMode::LocalDegradedSingle);
    assert!(artifact.quorum_degraded);
    assert_eq!(
        artifact.degradation_reason.as_deref(),
        Some("LOCAL_ONLY_SEAT_PRUNED")
    );
    assert!(artifact.excluded_cloud_seats.contains(&"Architect".to_string()));
    assert!(artifact.active_seats.contains(&"RedTeam".to_string()));
    assert!(!artifact.active_seats.contains(&"Architect".to_string()));
    let frozen_event = final_stage_event(&outcome_open.events);
    assert_eq!(frozen_event.stage, "FROZEN");
    let frozen_json = serde_json::to_value(frozen_event).expect("serialize frozen event");
    assert_eq!(frozen_json["privacy_mode"], "LOCAL_DEGRADED_SINGLE");
    assert_eq!(frozen_json["quorum_degraded"], true);
    assert!(frozen_json["frozen_artifact"]["artifact_sha256"].is_string());
    assert_monotonic_events(&outcome_open.events);
    let session_open = state_open
        .proxy
        .get_session("sess-1b")
        .expect("session lookup")
        .expect("session exists");
    assert_eq!(session_open.taint_state, "LOCAL_ONLY_LATCHED");
    assert_eq!(session_open.tokens_reserved, 0);
    assert!(
        state_open
            .taint
            .active_document_count(abel_hostd::planner::planner_now_ms_u64())
            .expect("taint count")
            > 0
    );
}

// ---------------------------------------------------------------------------
// 2. Hop-1 deterministic refill taint is irreversible; cloud pruned on hop 1.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_02_hop1_refill_taint_second_gate_prunes_cloud() {
    let repo = TempRepo::new("hop1taint");
    repo.write_file(
        "docs/local/notes.txt",
        "internal-only note: abel:scope=local_only\n",
    );
    repo.write_file("docs/local/.abel-local-only", "abel:scope=local_only\n");
    repo.commit_all("add nested local-only directory");

    let cloud = spawn_mock(|request| {
        let role = request_role(request);
        if request_hop(request) == Some(0) {
            missing_reply(
                &format!("{role} needs the nested notes"),
                json!([{"kind": "ReadSlice", "path": "docs/local/notes.txt", "start_line": 1, "end_line": 10}]),
            )
        } else {
            plan_reply("unexpected cloud hop1", "unexpected", "Must never run")
        }
    })
    .await;
    let local = spawn_mock(|_request| {
        plan_reply("local hop plan", "l1", "Local refill step")
    })
    .await;
    let cloud_endpoint = endpoint(
        &cloud.base_url,
        "cloud-model",
        TargetScope::CloudByok,
        2_000,
    );
    let local_endpoint = endpoint(
        &local.base_url,
        "local-model",
        TargetScope::LocalOnly,
        2_000,
    );
    let state = TestState::new("t2", "sess-2", 1_000_000);
    let mut config = PlannerConfig::new(
        "plan-2",
        "sess-2",
        "Inspect the nested docs safely",
        &repo.root,
    );
    config.seats = vec![
        SeatConfig::new("Architect", cloud_endpoint.clone()),
        SeatConfig::new("RedTeam", cloud_endpoint.clone()),
        SeatConfig::new("LocalSeat", local_endpoint),
    ];
    let engine = PlannerEngine::new(
        config,
        state.ledger.clone(),
        state.proxy.clone(),
        state.taint.clone(),
    )
    .expect("engine");
    let outcome = engine.run().await;
    assert_eq!(outcome.final_state, "FROZEN");
    assert_eq!(outcome.refill_hop, 1);
    assert_eq!(outcome.privacy_mode, PrivacyMode::LocalDegradedSingle);
    assert!(outcome.quorum_degraded);
    let cloud_requests = cloud.requests();
    assert_eq!(cloud.hits(), 2, "cloud should only serve hop 0 (2 seats)");
    assert!(
        cloud_requests.iter().all(|request| request_hop(request) == Some(0)),
        "no cloud request may carry hop=1"
    );
    let local_requests = local.requests();
    assert_eq!(local_requests.len(), 2, "local seat serves hop 0 and hop 1");
    assert!(local_requests.iter().any(|request| request_hop(request) == Some(1)));
    let session = state
        .proxy
        .get_session("sess-2")
        .expect("session")
        .expect("session exists");
    assert_eq!(session.taint_state, "LOCAL_ONLY_LATCHED");
    assert_eq!(session.tokens_reserved, 0);
    assert!(
        state
            .taint
            .active_document_count(abel_hostd::planner::planner_now_ms_u64())
            .expect("taint count")
            > 0
    );
    let pack_sha = outcome.pack_sha256.as_ref().expect("pack sha");
    assert_ne!(pack_sha, "");
    let pack = load_evidence_pack(&state.ledger, pack_sha).expect("load pack v2");
    assert_eq!(pack.schema_version, 2);
    assert_eq!(pack.refill_rounds, 1);
    assert!(pack.contains_local_only);
    assert!(pack.slices.iter().any(|slice| {
        slice.path == "docs/local/notes.txt"
            && slice.privacy_scope == "local_only"
            && slice.kind == "ReadSlice"
    }));
    let artifact = outcome.frozen_artifact.as_ref().expect("artifact");
    assert_eq!(artifact.privacy_mode, PrivacyMode::LocalDegradedSingle);
    assert_eq!(
        artifact.excluded_cloud_seats,
        vec!["Architect".to_string(), "RedTeam".to_string()]
    );
    assert_eq!(artifact.active_seats, vec!["LocalSeat".to_string()]);
    assert!(outcome.events.iter().any(|event| {
        event.stage == "PRIVACY_GATE"
            && event.hop == 1
            && event.privacy_mode == PrivacyMode::LocalDegradedSingle
    }));
    assert!(outcome.events.iter().any(|event| {
        event.stage == "BROADCASTING" && event.hop == 1
    }));
    assert_eq!(
        final_stage_event(&outcome.events).stage,
        "FROZEN"
    );
    assert_monotonic_events(&outcome.events);
}

// ---------------------------------------------------------------------------
// 3. Strict single refill hop: persistent NEED_MORE_EVIDENCE becomes caveats.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_03_strict_single_hop_limit_turns_remaining_gaps_into_caveats() {
    let repo = TempRepo::new("onehop");
    let cloud = spawn_mock(|request| {
        let role = request_role(request);
        let needs = json!([{
            "kind": "RgSearch",
            "query": "TODO_NEVER_PRESENT",
            "max_hits": 5
        }]);
        missing_reply(&format!("{role} still needs more evidence"), needs)
    })
    .await;
    let cloud_endpoint = endpoint(
        &cloud.base_url,
        "cloud-model",
        TargetScope::CloudByok,
        2_000,
    );
    let state = TestState::new("t3", "sess-3", 1_000_000);
    let config = PlannerConfig::default_two_seat(
        "plan-3",
        "sess-3",
        "Keep asking for evidence forever",
        &repo.root,
        cloud_endpoint,
    );
    let engine = PlannerEngine::new(
        config,
        state.ledger.clone(),
        state.proxy.clone(),
        state.taint.clone(),
    )
    .expect("engine");
    let outcome = engine.run().await;
    assert_eq!(outcome.final_state, "FROZEN");
    assert_eq!(outcome.refill_hop, 1);
    assert_eq!(outcome.privacy_mode, PrivacyMode::CloudMultiSeat);
    let requests = cloud.requests();
    assert_eq!(requests.len(), 4, "2 seats * (hop0 + hop1) only");
    let hop0: usize = requests
        .iter()
        .filter(|request| request_hop(request) == Some(0))
        .count();
    let hop1: usize = requests
        .iter()
        .filter(|request| request_hop(request) == Some(1))
        .count();
    assert_eq!(hop0, 2);
    assert_eq!(hop1, 2);
    assert!(requests.iter().all(|request| request_hop(request) < Some(2)));
    let refilling_events: Vec<&PlanStreamEvent> = outcome
        .events
        .iter()
        .filter(|event| event.stage == "REFILLING")
        .collect();
    assert!(!refilling_events.is_empty());
    assert!(refilling_events.iter().all(|event| event.hop == 1));
    let artifact = outcome.frozen_artifact.as_ref().expect("artifact");
    assert!(
        artifact
            .unresolved_caveats
            .iter()
            .any(|caveat| caveat.contains("single allowed refill hop")),
        "remaining gaps must become unresolved_caveats: {:?}",
        artifact.unresolved_caveats
    );
    assert!(!artifact.plan_steps.is_empty());
    assert_eq!(final_stage_event(&outcome.events).stage, "FROZEN");
    assert_monotonic_events(&outcome.events);
}

// ---------------------------------------------------------------------------
// 4. TOCTOU workspace drift between hop 0 and hop 1 aborts fail-closed.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_04_workspace_drift_between_hops_aborts_with_rev_drift() {
    let repo = TempRepo::new("drift");
    let readme_path = repo.root.join("README.md");
    let mutate_path = readme_path.clone();
    let cloud = spawn_mock(move |request| {
        if request_hop(request) == Some(0) {
            let _ = fs::write(&mutate_path, "mutated between hop 0 and hop 1\n");
            missing_reply(
                &format!("{} requests readback", request_role(request)),
                json!([{"kind": "ReadSlice", "path": "README.md", "start_line": 1, "end_line": 2}]),
            )
        } else {
            plan_reply("unexpected hop1", "x", "must not run")
        }
    })
    .await;
    let cloud_endpoint = endpoint(
        &cloud.base_url,
        "cloud-model",
        TargetScope::CloudByok,
        2_000,
    );
    let state = TestState::new("t4", "sess-4", 1_000_000);
    let config = PlannerConfig::default_two_seat(
        "plan-4",
        "sess-4",
        "Detect workspace drift",
        &repo.root,
        cloud_endpoint,
    );
    let engine = PlannerEngine::new(
        config,
        state.ledger.clone(),
        state.proxy.clone(),
        state.taint.clone(),
    )
    .expect("engine");
    let outcome = engine.run().await;
    assert_eq!(outcome.final_state, "FAILED");
    assert_eq!(
        outcome.error_code.as_deref(),
        Some("ERR_WORKSPACE_REV_DRIFT")
    );
    assert_eq!(outcome.refill_hop, 1);
    assert!(outcome.frozen_artifact.is_none());
    assert!(
        cloud.requests().iter().all(|request| request_hop(request) == Some(0)),
        "hop 1 must abort before any broadcast"
    );
    assert!(state.ledger.list_pending().expect("pending").is_empty());
    let failed_event = final_stage_event(&outcome.events);
    assert_eq!(failed_event.stage, "FAILED");
    assert_eq!(
        failed_event.error_code.as_deref(),
        Some("ERR_WORKSPACE_REV_DRIFT")
    );
    let session = state
        .ledger
        .get_plan_session("plan-4")
        .expect("plan session")
        .expect("plan session row");
    assert_eq!(session.state, "FAILED");
    assert_eq!(session.error_code.as_deref(), Some("ERR_WORKSPACE_REV_DRIFT"));
    assert_eq!(session.hop, 1);
    assert_monotonic_events(&outcome.events);
}

// ---------------------------------------------------------------------------
// 5. Seat timeout partial quorum + SSE client abort settlement accounting.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_05_seat_timeout_partial_quorum_and_sse_drop_settlement() {
    let repo = TempRepo::new("timeout");
    let cloud = spawn_mock(|request| {
        let model = request
            .get("model")
            .and_then(Value::as_str)
            .unwrap_or_default();
        if model == "seat-two-hang" {
            MockAction::Hang
        } else {
            plan_reply("architect plan", "a1", "Architect step")
        }
    })
    .await;
    let state = TestState::new("t5", "sess-5", 1_000_000);
    let mut config = PlannerConfig::new(
        "plan-5",
        "sess-5",
        "Partial quorum and SSE abort",
        &repo.root,
    );
    config.seats = vec![
        SeatConfig::new(
            "Architect",
            endpoint(
                &cloud.base_url,
                "seat-one-fast",
                TargetScope::CloudByok,
                1_500,
            ),
        ),
        SeatConfig::new(
            "RedTeam",
            endpoint(
                &cloud.base_url,
                "seat-two-hang",
                TargetScope::CloudByok,
                250,
            ),
        ),
    ];
    let engine = PlannerEngine::new(
        config,
        state.ledger.clone(),
        state.proxy.clone(),
        state.taint.clone(),
    )
    .expect("engine");
    let started = Instant::now();
    let outcome = engine.run().await;
    assert!(
        started.elapsed() < Duration::from_secs(5),
        "seat timeout must be bounded"
    );
    assert_eq!(outcome.final_state, "FROZEN");
    assert!(outcome.quorum_degraded);
    assert_eq!(
        outcome.degradation_reason.as_deref(),
        Some("PARTIAL_QUORUM_SEAT_TIMEOUT")
    );
    let artifact = outcome.frozen_artifact.as_ref().expect("artifact");
    assert!(artifact.quorum_degraded);
    assert!(
        artifact
            .unresolved_caveats
            .iter()
            .any(|caveat| caveat.contains("timed out")),
        "timeout caveat missing: {:?}",
        artifact.unresolved_caveats
    );
    let frozen_event = final_stage_event(&outcome.events);
    assert_eq!(frozen_event.stage, "FROZEN");
    let statuses: std::collections::BTreeMap<String, String> = frozen_event
        .seats
        .iter()
        .map(|seat| (seat.role.clone(), seat.status.clone()))
        .collect();
    assert_eq!(statuses.get("Architect").map(String::as_str), Some("DONE"));
    assert_eq!(statuses.get("RedTeam").map(String::as_str), Some("TIMED_OUT"));
    let settled = wait_until(
        || {
            state
                .proxy
                .get_session("sess-5")
                .ok()
                .flatten()
                .map(|session| session.tokens_reserved == 0)
                .unwrap_or(false)
        },
        2_000,
    )
    .await;
    assert!(settled, "timed-out seat reservation must unwind to zero");
    let records = state
        .proxy
        .list_records_for_session("sess-5")
        .expect("list records");
    assert!(records.iter().all(|record| record.state != "IN_FLIGHT"));
    assert!(records.iter().any(|record| record.state == "COMPLETED"));

    // --- SSE Drop accounting check.
    let sse_content = json!({"choices": [{"delta": {"content": "partial"}}]}).to_string();
    let sse_chunk = format!("data: {}\n\n", sse_content);
    let sse_mock = spawn_mock(move |_request| MockAction::Sse {
        chunks: vec![sse_chunk.clone()],
        stall_after_first: true,
    })
    .await;
    state
        .proxy
        .create_session(
            "sse-session",
            "raw-token-sse",
            "openai",
            50_000,
            future_ms(),
            false,
        )
        .expect("sse session");
    let sse_endpoint = endpoint(
        &sse_mock.base_url,
        "sse-model",
        TargetScope::CloudByok,
        5_000,
    );
    let mut stream = open_audited_sse_stream(
        state.proxy.clone(),
        state.taint.clone(),
        "sse-session",
        &sse_endpoint,
        "sse system",
        "sse user",
        128,
    )
    .await
    .expect("open audited SSE");
    let first = timeout(Duration::from_secs(3), stream.next_chunk())
        .await
        .expect("SSE first chunk timeout")
        .expect("SSE next_chunk result");
    assert!(first.is_some(), "expected first SSE chunk");
    let reserved_before_drop = state
        .proxy
        .get_session("sse-session")
        .expect("session")
        .expect("exists")
        .tokens_reserved;
    assert!(reserved_before_drop > 0, "preflight must reserve before SSE");
    drop(stream);
    let sse_settled = wait_until(
        || {
            let session_ok = state
                .proxy
                .get_session("sse-session")
                .ok()
                .flatten()
                .map(|session| session.tokens_reserved == 0)
                .unwrap_or(false);
            let record_ok = state
                .proxy
                .list_records_for_session("sse-session")
                .map(|records| {
                    records
                        .iter()
                        .any(|record| record.state == "CLIENT_ABORTED")
                })
                .unwrap_or(false);
            session_ok && record_ok
        },
        3_000,
    )
    .await;
    assert!(sse_settled, "SSE Drop must settle CLIENT_ABORTED");
    let sse_records = state
        .proxy
        .list_records_for_session("sse-session")
        .expect("sse records");
    let aborted = sse_records
        .iter()
        .find(|record| record.state == "CLIENT_ABORTED")
        .expect("aborted record");
    assert_eq!(aborted.usage_source, "ESTIMATED_PARTIAL");
    let sse_session = state
        .proxy
        .get_session("sse-session")
        .expect("session")
        .expect("exists");
    assert_eq!(sse_session.tokens_reserved, 0);
    assert_monotonic_events(&outcome.events);
}

fn verify_v2_to_v3_migration() {
    static COUNTER: AtomicUsize = AtomicUsize::new(0);
    let count = COUNTER.fetch_add(1, Ordering::SeqCst);
    let dir = std::env::temp_dir().join(format!(
        "abel-plan-migrate-{}-{count}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).expect("migrate dir");
    let db = dir.join("abel_hostd.db");
    {
        let proxy = Ledger::open(&db).expect("open v1 proxy ledger");
        proxy
            .create_session(
                "sess-mig",
                "raw-token-mig",
                "openai",
                4_096,
                future_ms(),
                false,
            )
            .expect("mig session");
        proxy
            .record_blocked(&BlockedRequest {
                session_id: "sess-mig".to_string(),
                provider_id: "openai".to_string(),
                model_name: "gpt-test".to_string(),
                target_scope: "cloud_byok".to_string(),
                gate_decision: "BLOCK_LOCAL_ONLY".to_string(),
                matched_doc_hashes: vec!["doc-mig".to_string()],
                request_blob_sha256: "req-mig".to_string(),
                now_ms: now_ms(),
            })
            .expect("mig blocked row");
    }
    let ledger = ApprovalLedger::open(&dir).expect("open approval v1->v2");
    {
        let conn = rusqlite::Connection::open(&db).expect("inspect v2");
        let version: i64 = conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .expect("version");
        assert_eq!(version, 2, "v1 must migrate to v2 first");
    }
    let pending = PendingApproval {
        approval_id: "appr-v2".to_string(),
        session_id: "sess-mig".to_string(),
        backend_kind: "planner".to_string(),
        tool_name: "plan.freeze".to_string(),
        normalized_args_json: "{\"legacy\":true}".to_string(),
        workspace_base_rev: "rev-v2".to_string(),
        data_egress_scope: "local_only".to_string(),
        intent_hash: "intent-v2".to_string(),
        nonce: "nonce-v2".to_string(),
        expires_at_ms: now_ms() + 60_000,
        created_ms: now_ms(),
    };
    ledger.insert_pending(&pending).expect("insert v2 pending");
    let blob_sha = ledger
        .put_cas_blob("evidence_pack", b"legacy-v2-blob")
        .expect("put v2 cas");
    ledger
        .upsert_plan_session(&PlanSessionRecord {
            plan_id: "plan-mig".to_string(),
            session_id: "sess-mig".to_string(),
            goal: "migrate me".to_string(),
            workspace_rev: "rev-v2".to_string(),
            state: "SCOUTING".to_string(),
            hop: 0,
            privacy_mode: "CLOUD_MULTI_SEAT".to_string(),
            pack_sha256: Some(blob_sha.clone()),
            artifact_sha256: None,
            approval_id: None,
            error_code: None,
            created_ms: now_ms(),
            updated_ms: now_ms(),
        })
        .expect("upsert v2 plan session");
    drop(ledger);

    let ledger_v3 = ApprovalLedger::open(&dir).expect("reopen v2->v3");
    {
        let conn = rusqlite::Connection::open(&db).expect("inspect v3");
        let version: i64 = conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .expect("version");
        assert_eq!(version, 3, "v2 must migrate to v3");
        let session_count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM llm_proxy_sessions WHERE session_id = 'sess-mig'",
                [],
                |row| row.get(0),
            )
            .expect("session count");
        assert_eq!(session_count, 1);
        let ledger_count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM llm_proxy_ledger WHERE session_id = 'sess-mig'",
                [],
                |row| row.get(0),
            )
            .expect("ledger count");
        assert_eq!(ledger_count, 1);
        let tables: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('cas_blobs','plan_sessions','llm_proxy_sessions','llm_proxy_ledger','host_approval_ledger')",
                [],
                |row| row.get(0),
            )
            .expect("table count");
        assert_eq!(tables, 5);
    }
    assert_eq!(
        ledger_v3
            .get("appr-v2")
            .expect("approval lookup")
            .expect("approval preserved")
            .state,
        "PENDING_APPROVAL"
    );
    assert_eq!(
        ledger_v3
            .get_cas_blob(&blob_sha)
            .expect("cas lookup")
            .expect("cas preserved")
            .bytes,
        b"legacy-v2-blob"
    );
    assert_eq!(
        ledger_v3
            .get_plan_session("plan-mig")
            .expect("plan session lookup")
            .expect("plan session preserved")
            .state,
        "SCOUTING"
    );
    drop(ledger_v3);

    let ledger_idem = ApprovalLedger::open(&dir).expect("reopen v3 idempotent");
    {
        let conn = rusqlite::Connection::open(&db).expect("inspect v3 idem");
        let version: i64 = conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .expect("version");
        assert_eq!(version, 3);
    }
    assert!(ledger_idem.get("appr-v2").expect("lookup").is_some());
    drop(ledger_idem);
    let _ = fs::remove_dir_all(&dir);
}

// ---------------------------------------------------------------------------
// 6. Concurrent JoinSet budget hard cap + CAS/approval integrity + v2->v3.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_06_budget_hard_cap_cas_approval_integrity_and_migration() {
    let repo = TempRepo::new("budget");
    let cloud = spawn_mock(|request| {
        let role = request_role(request);
        plan_reply(&format!("{role} tight budget plan"), "1", "Budgeted step")
    })
    .await;
    let shared_endpoint = endpoint(
        &cloud.base_url,
        "budget-model",
        TargetScope::CloudByok,
        3_000,
    );
    let mut preview_config = PlannerConfig::default_two_seat(
        "plan-6",
        "sess-6",
        "Plan under a tight token budget",
        &repo.root,
        shared_endpoint.clone(),
    );
    preview_config.evidence_budget_tokens = 100;
    let snapshot = WorkspaceSnapshot::capture(&repo.root).expect("snapshot preview");
    let preview_pack =
        phase0_evidence_pack(&repo.root, &snapshot, preview_config.evidence_budget_tokens)
            .expect("phase0 preview");
    let reservation_a = seat_reservation_tokens(
        &preview_config,
        &preview_config.seats[0],
        &preview_pack,
        0,
    )
    .expect("reservation a");
    let reservation_b = seat_reservation_tokens(
        &preview_config,
        &preview_config.seats[1],
        &preview_pack,
        0,
    )
    .expect("reservation b");
    let tight_budget = reservation_a.max(reservation_b);
    assert!(tight_budget > 10);
    assert!(
        reservation_a.saturating_add(reservation_b) > tight_budget,
        "two seats must not both fit"
    );

    let state = TestState::new("t6", "sess-6", tight_budget);
    let config = PlannerConfig::default_two_seat(
        "plan-6",
        "sess-6",
        "Plan under a tight token budget",
        &repo.root,
        shared_endpoint,
    )
    .with_evidence_budget_tokens(100)
    .with_seat_timeout_ms(3_000);
    let engine = PlannerEngine::new(
        config,
        state.ledger.clone(),
        state.proxy.clone(),
        state.taint.clone(),
    )
    .expect("engine");
    let outcome = engine.run().await;
    assert_eq!(outcome.final_state, "FROZEN");
    assert!(outcome.quorum_degraded);
    assert_eq!(cloud.hits(), 1, "only one seat can fit the tight budget");
    let records = state
        .proxy
        .list_records_for_session("sess-6")
        .expect("records");
    assert!(
        records
            .iter()
            .any(|record| record.gate_decision == "BLOCK_BUDGET" && record.state == "BLOCKED"),
        "expected a BLOCK_BUDGET ledger row: {:?}",
        records
    );
    assert!(records.iter().any(|record| record.state == "COMPLETED"));
    let session = state
        .proxy
        .get_session("sess-6")
        .expect("session")
        .expect("exists");
    assert_eq!(session.tokens_reserved, 0);
    assert!(
        session.tokens_consumed <= session.token_budget_limit,
        "tokens_consumed {} must not exceed budget {}",
        session.tokens_consumed,
        session.token_budget_limit
    );
    for record in &records {
        assert!(record.reserved_tokens <= tight_budget);
    }
    let artifact = outcome.frozen_artifact.as_ref().expect("frozen artifact");
    assert!(artifact.quorum_degraded);
    assert!(
        artifact
            .unresolved_caveats
            .iter()
            .any(|caveat| caveat.contains("BLOCK_BUDGET")),
        "budget caveat missing: {:?}",
        artifact.unresolved_caveats
    );

    // CAS integrity + approval ledger linkage.
    let blob = state
        .ledger
        .get_cas_blob(&artifact.artifact_sha256)
        .expect("get cas blob")
        .expect("frozen_plan CAS blob exists");
    assert_eq!(blob.kind, "frozen_plan");
    assert_eq!(sha256_hex(&blob.bytes), artifact.artifact_sha256);
    let loaded = load_frozen_plan_artifact(&state.ledger, &artifact.artifact_sha256)
        .expect("load frozen artifact");
    assert_eq!(loaded, *artifact);
    assert_eq!(loaded.artifact_sha256, artifact.artifact_sha256);
    let approval = state
        .ledger
        .get(&artifact.approval_id)
        .expect("approval lookup")
        .expect("approval row");
    assert_eq!(approval.state, "PENDING_APPROVAL");
    assert_eq!(approval.seq_id, artifact.ledger_seq_id);
    assert_eq!(approval.nonce, artifact.nonce);
    assert_eq!(approval.expires_at_ms, artifact.expires_at_ms);
    assert_eq!(approval.workspace_base_rev, artifact.workspace_rev);
    assert_eq!(approval.data_egress_scope, artifact.data_egress_scope);
    assert_eq!(
        approval.intent_hash,
        compute_plan_intent_hash(
            &artifact.plan_id,
            &artifact.pack_sha256,
            &artifact.artifact_sha256,
            &artifact.workspace_rev
        )
    );
    let plan_session = state
        .ledger
        .get_plan_session("plan-6")
        .expect("plan session lookup")
        .expect("plan session row");
    assert_eq!(plan_session.state, "FROZEN");
    assert_eq!(
        plan_session.artifact_sha256.as_deref(),
        Some(artifact.artifact_sha256.as_str())
    );
    assert_eq!(
        plan_session.approval_id.as_deref(),
        Some(artifact.approval_id.as_str())
    );
    assert_eq!(
        plan_session.pack_sha256.as_deref(),
        Some(artifact.pack_sha256.as_str())
    );
    // User contract fields serialize with the locked names.
    let artifact_json = serde_json::to_value(artifact).expect("artifact json");
    for key in [
        "plan_id",
        "session_id",
        "goal",
        "workspace_rev",
        "pack_sha256",
        "artifact_sha256",
        "approval_id",
        "nonce",
        "expires_at_ms",
        "ledger_seq_id",
        "privacy_mode",
        "data_egress_scope",
        "quorum_degraded",
        "active_seats",
        "excluded_cloud_seats",
        "plan_steps",
        "touched_files",
        "risks_and_objections",
        "preserved_dissent",
        "unresolved_caveats",
        "created_ms",
    ] {
        assert!(artifact_json.get(key).is_some(), "missing artifact key {key}");
    }
    // Tampered CAS bytes must fail the digest re-check on readback.
    {
        let conn = rusqlite::Connection::open(&state.db_path).expect("open db for tamper");
        conn.execute(
            "UPDATE cas_blobs SET bytes = ?1, size_bytes = ?2 WHERE sha256 = ?3",
            rusqlite::params![vec![0xDEu8, 0xAD, 0xBE, 0xEF], 4i64, &artifact.artifact_sha256],
        )
        .expect("tamper cas blob");
    }
    assert!(
        state
            .ledger
            .get_cas_blob(&artifact.artifact_sha256)
            .is_err(),
        "CAS digest verification must reject tampered bytes"
    );
    assert_monotonic_events(&outcome.events);

    // Migration v2 -> v3 idempotence preserves existing proxy/approval tables.
    verify_v2_to_v3_migration();
    let _ = (&state.dir, &ReexportedSnapshot::capture(&repo.root));
}