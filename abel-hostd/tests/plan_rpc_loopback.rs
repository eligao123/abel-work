#![cfg(all(feature = "iroh-transport", feature = "agent-sandbox"))]

//! PLAN-M2 end-to-end host RPC coverage over a real iroh loopback:
//! `plan.start` -> `plan.subscribe` (buffered replay + live frames) ->
//! StrongBox-signed `plan.approve`, tamper/drift/replay rejection, the
//! `LOCAL_BLOCKED_NO_BACKEND` fail-closed chain with zero cloud requests,
//! and unattached `PlannerBus` fail-closed behavior.

use std::fs;
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use abel_hostd::identity::HostIdentity;
use abel_hostd::peers::{register_peer_strongbox_pubkey, PEERS_FILE};
use abel_hostd::planner::artifact::compute_plan_intent_hash;
use abel_hostd::planner::{LlmEndpoint, SeatConfig};
use abel_hostd::proxy::ledger::Ledger;
use abel_hostd::proxy::server::TargetScope;
use abel_hostd::proxy::sse::ProtocolKind;
use abel_hostd::proxy::taint::TaintScanner;
use abel_hostd::rpc::{
    read_json_frame, write_json_frame, HostService, PlannerBus, RpcRequest, WorkspaceRevProvider,
    ALPN, ERR_APPROVAL_REPLAY, ERR_INVALID_REQUEST, ERR_PLAN_BUS_UNAVAILABLE, ERR_SIGNATURE_INVALID,
    ERR_WORKSPACE_REV_DRIFT, EVENT_PLAN_EVENT, PROTOCOL_VERSION, TOOL_PLAN_APPROVE,
    TOOL_PLAN_START, TOOL_PLAN_SUBSCRIBE,
};
use abel_hostd::sandbox::approval_ledger::{now_ms, ApprovalLedger, PENDING_APPROVAL};
use abel_hostd::sandbox::strongbox::{
    build_canonical_approval_payload, build_p256_spki_b64_from_uncompressed_point, encode_base64,
};
use abel_hostd::sandbox::worktree::{head_rev, SessionWorktree};
use abel_hostd::transport::{bind_endpoint, EndpointMode, HostRuntime};
use axum::body::Bytes;
use axum::extract::State;
use axum::http::{header, StatusCode};
use axum::response::Response;
use axum::Router;
use iroh::endpoint::{Connection, RecvStream, SendStream};
use iroh::Endpoint;
use ring::rand::SystemRandom;
use ring::signature::{EcdsaKeyPair, KeyPair, ECDSA_P256_SHA256_ASN1_SIGNING};
use serde_json::{json, Value};
use tokio::io::AsyncWriteExt;

static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(label: &str) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "abel-hostd-plan-m2-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        fs::create_dir_all(&path).expect("create temp root");
        Self { path }
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

fn run_git(cwd: &Path, args: &[&str]) -> String {
    let output = Command::new("git")
        .arg("-C")
        .arg(cwd)
        .args(args)
        .env("GIT_CONFIG_NOSYSTEM", "1")
        .env("GIT_AUTHOR_NAME", "Abel Test")
        .env("GIT_AUTHOR_EMAIL", "abel-test@example.invalid")
        .env("GIT_COMMITTER_NAME", "Abel Test")
        .env("GIT_COMMITTER_EMAIL", "abel-test@example.invalid")
        .output()
        .expect("run git");
    assert!(
        output.status.success(),
        "git {:?} failed: {}",
        args,
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8_lossy(&output.stdout).trim().to_string()
}

fn init_repo(root: &Path) -> PathBuf {
    let repo = root.join("repo");
    fs::create_dir_all(&repo).expect("create repo dir");
    run_git(&repo, &["init", "-q"]);
    run_git(&repo, &["config", "user.email", "abel-test@example.invalid"]);
    run_git(&repo, &["config", "user.name", "Abel Test"]);
    fs::write(repo.join("README.md"), "initial readme\n").expect("write README");
    run_git(&repo, &["add", "-A"]);
    run_git(&repo, &["commit", "-q", "-m", "initial"]);
    repo
}

fn generate_key() -> (EcdsaKeyPair, String) {
    let rng = SystemRandom::new();
    let pkcs8 = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, &rng)
        .expect("generate P-256 PKCS8");
    let key_pair =
        EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, pkcs8.as_ref(), &rng)
            .expect("load P-256 key pair");
    let pubkey_b64 =
        build_p256_spki_b64_from_uncompressed_point(key_pair.public_key().as_ref())
            .expect("encode SPKI");
    (key_pair, pubkey_b64)
}

struct MockState {
    hits: AtomicUsize,
}

struct MockServer {
    base_url: String,
    state: Arc<MockState>,
    handle: tokio::task::JoinHandle<()>,
}

impl MockServer {
    fn hits(&self) -> usize {
        self.state.hits.load(Ordering::SeqCst)
    }
}

impl Drop for MockServer {
    fn drop(&mut self) {
        self.handle.abort();
    }
}

async fn mock_llm(State(state): State<Arc<MockState>>, _body: Bytes) -> Response {
    state.hits.fetch_add(1, Ordering::SeqCst);
    let content = json!({
        "summary": "mock seat plan grounded in evidence",
        "plan_steps": [{
            "step_id": "1",
            "title": "Update README with the approved plan",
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
    let body = json!({
        "id": "mock-chat",
        "object": "chat.completion",
        "choices": [{
            "index": 0,
            "message": {"role": "assistant", "content": content},
            "finish_reason": "stop"
        }],
        "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}
    });
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "application/json")
        .body(axum::body::Body::from(serde_json::to_vec(&body).unwrap_or_default()))
        .expect("mock json response")
}

async fn spawn_mock() -> MockServer {
    let state = Arc::new(MockState {
        hits: AtomicUsize::new(0),
    });
    let app = Router::new()
        .fallback(mock_llm)
        .with_state(state.clone());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind mock listener");
    let addr = listener.local_addr().expect("mock addr");
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    MockServer {
        base_url: format!("http://{addr}"),
        state,
        handle,
    }
}

fn closed_local_url() -> String {
    let listener = TcpListener::bind("127.0.0.1:0").expect("reserve closed port");
    let port = listener.local_addr().expect("closed port addr").port();
    drop(listener);
    format!("http://127.0.0.1:{port}")
}

fn endpoint(base_url: &str, model: &str, scope: TargetScope, timeout_ms: u64) -> LlmEndpoint {
    LlmEndpoint::new(
        "mock-provider",
        model,
        base_url,
        "mock-api-key",
        ProtocolKind::OpenAiChat,
        scope,
        timeout_ms,
    )
}

async fn send_frame(connection: &Connection, frame: &Value) -> Value {
    let (mut send, mut recv) = connection.open_bi().await.expect("open bi stream");
    write_json_frame(&mut send, frame)
        .await
        .expect("write frame");
    let _ = send.shutdown().await;
    tokio::time::timeout(Duration::from_secs(10), read_json_frame(&mut recv))
        .await
        .expect("response frame arrives")
        .expect("response frame is valid")
        .expect("response frame is present")
}

fn rpc_frame(
    request_id: &str,
    tier: &str,
    tool_id: &str,
    args: Value,
    deadline_ms: u64,
    preview_token: Option<&str>,
) -> Value {
    json!({
        "protocol_version": PROTOCOL_VERSION,
        "request_id": request_id,
        "effect_tier": tier,
        "tool_id": tool_id,
        "args": args,
        "deadline_ms": deadline_ms,
        "preview_token": preview_token,
    })
}

async fn read_frame_timeout(recv: &mut RecvStream, wait: Duration) -> Value {
    tokio::time::timeout(wait, read_json_frame(recv))
        .await
        .expect("stream frame arrives before timeout")
        .expect("stream frame is valid")
        .expect("stream frame is present")
}

async fn open_plan_subscribe(
    connection: &Connection,
    request_id: &str,
    plan_id: &str,
) -> (SendStream, RecvStream) {
    let (mut send, recv) = connection.open_bi().await.expect("open subscribe stream");
    let frame = rpc_frame(
        request_id,
        "read_only",
        TOOL_PLAN_SUBSCRIBE,
        json!({"plan_id": plan_id}),
        5_000,
        None,
    );
    write_json_frame(&mut send, &frame)
        .await
        .expect("write plan.subscribe frame");
    (send, recv)
}

async fn collect_plan_events(
    recv: &mut RecvStream,
    plan_id: &str,
) -> Vec<Value> {
    let mut events = Vec::new();
    let mut last_sequence = -1i64;
    loop {
        let frame = read_frame_timeout(recv, Duration::from_secs(15)).await;
        assert_eq!(frame["ok"], true, "plan.subscribe frame failed: {frame}");
        let payload = frame["payload"].clone();
        assert_eq!(payload["type"], EVENT_PLAN_EVENT, "payload: {payload}");
        assert_eq!(payload["plan_id"], plan_id, "payload: {payload}");
        let sequence = payload["sequence"].as_i64().expect("sequence integer");
        assert!(sequence > last_sequence, "sequence must be strictly monotonic");
        last_sequence = sequence;
        let stage = payload["stage"].as_str().expect("stage string").to_string();
        events.push(payload);
        if matches!(stage.as_str(), "FROZEN" | "BLOCKED" | "FAILED") {
            break;
        }
    }
    events
}

fn assert_stage_order(stages: &[String], expected: &[&str]) {
    let mut index = 0usize;
    for stage in stages {
        if index < expected.len() && stage == expected[index] {
            index += 1;
        }
    }
    assert_eq!(
        index,
        expected.len(),
        "missing/out-of-order stages: got {stages:?}, expected {expected:?}"
    );
}

fn sign_intent(
    key: &EcdsaKeyPair,
    approval_id: &str,
    intent_hash: &str,
    workspace_rev: &str,
    data_egress_scope: &str,
    nonce: &str,
    expires_at_ms: i64,
    ledger_seq_id: i64,
    decision: &str,
) -> String {
    let canonical = build_canonical_approval_payload(
        approval_id,
        intent_hash,
        workspace_rev,
        data_egress_scope,
        nonce,
        expires_at_ms,
        ledger_seq_id,
        decision,
    )
    .expect("canonical payload");
    let rng = SystemRandom::new();
    let signature = key
        .sign(&rng, canonical.as_bytes())
        .expect("sign canonical payload");
    encode_base64(signature.as_ref())
}

fn approve_args_from_artifact(
    plan_id: &str,
    artifact: &Value,
    decision: &str,
    signature_der_b64: &str,
) -> Value {
    json!({
        "plan_id": plan_id,
        "approval_id": artifact["approval_id"],
        "decision": decision,
        "nonce": artifact["nonce"],
        "expires_at_ms": artifact["expires_at_ms"],
        "signature_der_b64": signature_der_b64,
        "is_strongbox_backed": true,
    })
}

struct Harness {
    root: TempDir,
    runtime: HostRuntime,
    endpoint: Endpoint,
    connection: Connection,
    ledger: Arc<ApprovalLedger>,
    #[allow(dead_code)]
    proxy: Arc<Ledger>,
    #[allow(dead_code)]
    taint: Arc<TaintScanner>,
    worktree: SessionWorktree,
    key: EcdsaKeyPair,
    pubkey_b64: String,
    client_node_id: String,
}

impl Harness {
    async fn start(label: &str, seats: Vec<SeatConfig>) -> Self {
        let root = TempDir::new(label);
        let repo = init_repo(&root.path);
        let worktree = SessionWorktree::create(&repo, root.path.join("worktree"), "sess-plan-m2")
            .expect("create worktree");
        let host_dir = root.path.join("host");
        fs::create_dir_all(&host_dir).expect("create host dir");
        let runtime = HostRuntime::start(host_dir.clone(), EndpointMode::Local)
            .await
            .expect("host runtime starts locally");
        let ledger = Arc::new(ApprovalLedger::open(&host_dir).expect("open approval ledger"));
        let proxy = Arc::new(
            Ledger::open(host_dir.join("abel_hostd.db")).expect("open proxy ledger"),
        );
        let taint = Arc::new(TaintScanner::new());
        let worktree_path = worktree.worktree_path.clone();
        let provider: WorkspaceRevProvider = Arc::new(move || head_rev(&worktree_path));
        runtime
            .service()
            .attach_approval_ledger(ledger.clone(), Some(provider))
            .expect("attach approval ledger");
        let planner_provider: WorkspaceRevProvider = {
            let path = worktree.worktree_path.clone();
            Arc::new(move || {
                abel_hostd::planner::WorkspaceSnapshot::capture(&path)
                    .map(|snapshot| snapshot.workspace_rev)
                    .map_err(|error| {
                        abel_hostd::sandbox::SandboxError::InvalidInput(error.to_string())
                    })
            })
        };
        let planner_bus = PlannerBus::new(
            ledger.clone(),
            proxy.clone(),
            taint.clone(),
            worktree.worktree_path.clone(),
            seats,
            Some(planner_provider),
        );
        runtime
            .service()
            .attach_planner(Arc::new(planner_bus))
            .expect("attach planner bus");

        let client_dir = root.path.join("client");
        fs::create_dir_all(&client_dir).expect("create client dir");
        let identity = HostIdentity::load_or_create(&client_dir).expect("client identity");
        let endpoint = bind_endpoint(&identity, EndpointMode::Local)
            .await
            .expect("client endpoint binds locally");
        let (key, pubkey_b64) = generate_key();
        let ticket = runtime
            .service()
            .pairing()
            .open_ticket(
                &host_dir,
                &runtime.node_id().to_string(),
                120,
                None,
                None,
            )
            .expect("open pairing ticket");
        let connection = tokio::time::timeout(
            Duration::from_secs(10),
            endpoint.connect(runtime.addr(), ALPN),
        )
        .await
        .expect("connect does not hang")
        .expect("connect succeeds");
        let pair = send_frame(
            &connection,
            &json!({
                "type": "pair",
                "protocol_version": PROTOCOL_VERSION,
                "pair_token": ticket.pair_token,
                "device_label": label,
                "strongbox_pubkey_spki_b64": pubkey_b64,
            }),
        )
        .await;
        assert_eq!(pair["ok"], true, "pairing failed: {pair}");
        let client_node_id = endpoint.id().to_string();
        let registered = register_peer_strongbox_pubkey(&host_dir, &client_node_id, &pubkey_b64)
            .expect("idempotent strongbox pubkey registration");
        assert_eq!(
            registered.strongbox_pubkey_spki_b64.as_deref(),
            Some(pubkey_b64.as_str())
        );
        assert!(host_dir.join(PEERS_FILE).exists());
        Self {
            root,
            runtime,
            endpoint,
            connection,
            ledger,
            proxy,
            taint,
            worktree,
            key,
            pubkey_b64,
            client_node_id,
        }
    }

    fn workspace_root(&self) -> String {
        self.worktree
            .worktree_path
            .to_string_lossy()
            .into_owned()
    }

    async fn shutdown(mut self) {
        self.runtime.shutdown().await;
        drop(self.endpoint);
        drop(self.root);
    }
}

async fn start_plan(
    harness: &Harness,
    request_id: &str,
    goal: &str,
) -> (String, Value) {
    let response = send_frame(
        &harness.connection,
        &rpc_frame(
            request_id,
            "gated",
            TOOL_PLAN_START,
            json!({
                "goal": goal,
                "workspace_root": harness.workspace_root(),
                "mode": "standard",
            }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(response["ok"], true, "plan.start failed: {response}");
    let payload = &response["payload"];
    let plan_id = payload["plan_id"]
        .as_str()
        .expect("plan_id string")
        .to_string();
    assert!(!plan_id.is_empty());
    assert!(payload["session_id"].as_str().map(|s| !s.is_empty()).unwrap_or(false));
    let expected_rev = abel_hostd::planner::WorkspaceSnapshot::capture(
        &harness.worktree.worktree_path,
    )
    .expect("workspace snapshot")
    .workspace_rev;
    assert_eq!(payload["workspace_rev"], expected_rev);
    assert_eq!(payload["state"], "SCOUTING");
    (plan_id, payload.clone())
}

async fn start_and_freeze(harness: &Harness, tag: &str) -> (String, Value) {
    let (plan_id, _start_payload) =
        start_plan(harness, &format!("start-{tag}"), "Plan the README refactor").await;
    let (_send, mut recv) =
        open_plan_subscribe(&harness.connection, &format!("sub-{tag}"), &plan_id).await;
    let events = collect_plan_events(&mut recv, &plan_id).await;
    let terminal = events.last().expect("terminal event");
    assert_eq!(terminal["stage"], "FROZEN", "terminal: {terminal}");
    let artifact = terminal["frozen_artifact"].clone();
    assert!(artifact.is_object(), "frozen_artifact missing: {terminal}");
    (plan_id, artifact)
}

// ---------------------------------------------------------------------------
// 1. Happy path: start -> subscribe (buffered/live) -> approve -> replay.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn plan_start_subscribe_and_signed_approve_happy_path_over_iroh_loopback() {
    let mock = spawn_mock().await;
    let cloud = endpoint(
        &mock.base_url,
        "mock-model",
        TargetScope::CloudByok,
        3_000,
    );
    let harness = Harness::start(
        "happy",
        vec![
            SeatConfig::new("Architect", cloud.clone()),
            SeatConfig::new("RedTeam", cloud),
        ],
    )
    .await;

    let (plan_id, start_payload) =
        start_plan(&harness, "start-happy", "Plan the README refactor").await;
    assert_eq!(start_payload["plan_id"], plan_id);

    let (_send, mut recv) =
        open_plan_subscribe(&harness.connection, "sub-happy", &plan_id).await;
    let events = collect_plan_events(&mut recv, &plan_id).await;
    let stages: Vec<String> = events
        .iter()
        .map(|event| event["stage"].as_str().unwrap_or_default().to_string())
        .collect();
    assert_stage_order(
        &stages,
        &[
            "SCOUTING",
            "PRIVACY_GATE",
            "BROADCASTING",
            "CONVERGING",
            "FROZEN",
        ],
    );
    let terminal = events.last().expect("terminal event");
    assert_eq!(terminal["privacy_mode"], "CLOUD_MULTI_SEAT");
    assert_eq!(terminal["quorum_degraded"], false);
    assert!(terminal["pack_sha256"].as_str().map(|s| !s.is_empty()).unwrap_or(false));
    let artifact = terminal["frozen_artifact"].clone();
    assert_eq!(artifact["plan_id"], plan_id);
    assert_eq!(artifact["privacy_mode"], "CLOUD_MULTI_SEAT");
    assert_eq!(artifact["data_egress_scope"], "cloud_byok");
    assert_eq!(artifact["workspace_rev"], terminal["workspace_rev"]);
    assert_eq!(artifact["workspace_rev"], start_payload["workspace_rev"]);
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
        assert!(
            artifact.get(key).is_some(),
            "frozen_artifact missing locked field {key}: {artifact}"
        );
    }
    assert!(
        artifact["plan_steps"]
            .as_array()
            .map(|steps| !steps.is_empty())
            .unwrap_or(false),
        "plan_steps must not be empty"
    );
    assert!(
        artifact["risks_and_objections"]
            .as_array()
            .map(|risks| !risks.is_empty())
            .unwrap_or(false),
        "risks_and_objections must not be empty"
    );
    assert_eq!(
        artifact["ledger_seq_id"].as_i64(),
        some_ledger_seq_id(&artifact)
    );

    // A second subscriber after completion must replay the full buffered history.
    let (_send2, mut recv2) =
        open_plan_subscribe(&harness.connection, "sub-happy-replay", &plan_id).await;
    let replayed = collect_plan_events(&mut recv2, &plan_id).await;
    assert_eq!(replayed.len(), events.len(), "buffer replay must not lose events");
    assert_eq!(replayed.last().unwrap()["stage"], "FROZEN");

    // Sign the frozen plan with the paired StrongBox P-256 key.
    let approval_id = artifact["approval_id"].as_str().expect("approval_id").to_string();
    let intent_hash = compute_plan_intent_hash(
        plan_id.as_str(),
        artifact["pack_sha256"].as_str().expect("pack_sha256"),
        artifact["artifact_sha256"].as_str().expect("artifact_sha256"),
        artifact["workspace_rev"].as_str().expect("workspace_rev"),
    );
    let signature = sign_intent(
        &harness.key,
        &approval_id,
        &intent_hash,
        artifact["workspace_rev"].as_str().unwrap(),
        artifact["data_egress_scope"].as_str().unwrap(),
        artifact["nonce"].as_str().unwrap(),
        artifact["expires_at_ms"].as_i64().unwrap(),
        artifact["ledger_seq_id"].as_i64().unwrap(),
        "approve",
    );
    let mut approve_args =
        approve_args_from_artifact(&plan_id, &artifact, "approve", &signature);
    approve_args["pubkey_spki_b64"] = json!(harness.pubkey_b64);
    let approve_frame = rpc_frame(
        "approve-happy",
        "gated",
        TOOL_PLAN_APPROVE,
        approve_args,
        5_000,
        None,
    );
    let approve = send_frame(&harness.connection, &approve_frame).await;
    assert_eq!(approve["ok"], true, "plan.approve failed: {approve}");
    assert_eq!(approve["payload"]["plan_id"], plan_id);
    assert_eq!(approve["payload"]["approval_id"], approval_id);
    assert_eq!(approve["payload"]["state"], "EXECUTING");
    assert_eq!(
        approve["payload"]["ledger_seq_id"],
        artifact["ledger_seq_id"]
    );
    let stored = harness
        .ledger
        .get(&approval_id)
        .expect("approval lookup")
        .expect("approval row");
    assert_eq!(stored.state, "EXECUTING");
    assert_eq!(
        stored.approver_peer_id.as_deref(),
        Some(harness.client_node_id.as_str())
    );
    let plan_session = harness
        .ledger
        .get_plan_session(&plan_id)
        .expect("plan session lookup")
        .expect("plan session row");
    assert_eq!(plan_session.state, "EXECUTING");

    // Replaying the identical signed approval is rejected At-Most-Once.
    let mut replay_frame = approve_frame.clone();
    replay_frame["request_id"] = json!("approve-happy-replay");
    let replay = send_frame(&harness.connection, &replay_frame).await;
    assert_eq!(replay["ok"], false, "replay must fail: {replay}");
    assert_eq!(replay["error_code"], ERR_APPROVAL_REPLAY);
    assert_eq!(replay["payload"]["error_code"], ERR_APPROVAL_REPLAY);

    assert!(mock.hits() >= 2, "both planning seats must call the local mock upstream");
    harness.shutdown().await;
}

fn some_ledger_seq_id(artifact: &Value) -> Option<i64> {
    artifact["ledger_seq_id"].as_i64()
}

// ---------------------------------------------------------------------------
// 2. Tampered pack signature and workspace drift both fail closed.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn plan_approve_rejects_tampered_pack_and_workspace_drift() {
    let mock = spawn_mock().await;
    let cloud = endpoint(
        &mock.base_url,
        "mock-model",
        TargetScope::CloudByok,
        3_000,
    );
    let harness = Harness::start(
        "reject",
        vec![
            SeatConfig::new("Architect", cloud.clone()),
            SeatConfig::new("RedTeam", cloud),
        ],
    )
    .await;
    let (plan_id, artifact) = start_and_freeze(&harness, "reject").await;
    let approval_id = artifact["approval_id"].as_str().unwrap().to_string();

    // (a) Tampered pack_sha256 produces a different intent hash; the host
    // verifies against the ledger-bound hash, so the signature is invalid.
    let tampered_pack = "f".repeat(64);
    assert_ne!(tampered_pack, artifact["pack_sha256"].as_str().unwrap());
    let tampered_intent = compute_plan_intent_hash(
        &plan_id,
        &tampered_pack,
        artifact["artifact_sha256"].as_str().unwrap(),
        artifact["workspace_rev"].as_str().unwrap(),
    );
    let tampered_signature = sign_intent(
        &harness.key,
        &approval_id,
        &tampered_intent,
        artifact["workspace_rev"].as_str().unwrap(),
        artifact["data_egress_scope"].as_str().unwrap(),
        artifact["nonce"].as_str().unwrap(),
        artifact["expires_at_ms"].as_i64().unwrap(),
        artifact["ledger_seq_id"].as_i64().unwrap(),
        "approve",
    );
    let tampered = send_frame(
        &harness.connection,
        &rpc_frame(
            "approve-tampered-pack",
            "gated",
            TOOL_PLAN_APPROVE,
            approve_args_from_artifact(&plan_id, &artifact, "approve", &tampered_signature),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(tampered["ok"], false, "tampered pack must fail: {tampered}");
    assert_eq!(tampered["error_code"], ERR_SIGNATURE_INVALID);
    assert_eq!(tampered["payload"]["error_code"], ERR_SIGNATURE_INVALID);
    assert_eq!(
        harness.ledger.get(&approval_id).unwrap().unwrap().state,
        PENDING_APPROVAL
    );

    // (b) A valid signature still fails closed if the workspace HEAD drifted.
    let valid_intent = compute_plan_intent_hash(
        &plan_id,
        artifact["pack_sha256"].as_str().unwrap(),
        artifact["artifact_sha256"].as_str().unwrap(),
        artifact["workspace_rev"].as_str().unwrap(),
    );
    let valid_signature = sign_intent(
        &harness.key,
        &approval_id,
        &valid_intent,
        artifact["workspace_rev"].as_str().unwrap(),
        artifact["data_egress_scope"].as_str().unwrap(),
        artifact["nonce"].as_str().unwrap(),
        artifact["expires_at_ms"].as_i64().unwrap(),
        artifact["ledger_seq_id"].as_i64().unwrap(),
        "approve",
    );
    fs::write(
        harness.worktree.worktree_path.join("README.md"),
        "drifted after freeze\n",
    )
    .expect("write drifted file");
    run_git(&harness.worktree.worktree_path, &["add", "-A"]);
    run_git(&harness.worktree.worktree_path, &["commit", "-q", "-m", "drift"]);
    let drifted_rev = head_rev(&harness.worktree.worktree_path).unwrap();
    assert_ne!(
        drifted_rev,
        artifact["workspace_rev"].as_str().unwrap(),
        "worktree HEAD must move"
    );
    let drift = send_frame(
        &harness.connection,
        &rpc_frame(
            "approve-drift",
            "gated",
            TOOL_PLAN_APPROVE,
            approve_args_from_artifact(&plan_id, &artifact, "approve", &valid_signature),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(drift["ok"], false, "workspace drift must fail: {drift}");
    assert_eq!(drift["error_code"], ERR_WORKSPACE_REV_DRIFT);
    assert_eq!(drift["payload"]["error_code"], ERR_WORKSPACE_REV_DRIFT);
    assert_eq!(
        harness.ledger.get(&approval_id).unwrap().unwrap().state,
        PENDING_APPROVAL
    );
    assert_eq!(
        harness
            .ledger
            .get_plan_session(&plan_id)
            .unwrap()
            .unwrap()
            .state,
        "FROZEN"
    );

    harness.shutdown().await;
}

// ---------------------------------------------------------------------------
// 3. LOCAL_BLOCKED_NO_BACKEND chain: BLOCKED, zero cloud hits, approve denied.
// ---------------------------------------------------------------------------
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn plan_local_only_blocked_is_fail_closed_with_zero_cloud_requests() {
    let cloud_mock = spawn_mock().await;
    let cloud = endpoint(
        &cloud_mock.base_url,
        "cloud-model",
        TargetScope::CloudByok,
        3_000,
    );
    let local_closed = endpoint(
        &closed_local_url(),
        "local-model",
        TargetScope::LocalOnly,
        800,
    );
    let harness = Harness::start(
        "blocked",
        vec![
            SeatConfig::new("Architect", cloud.clone()),
            SeatConfig::new("RedTeam", cloud),
            SeatConfig::new("LocalSeat", local_closed),
        ],
    )
    .await;

    // Mark the workspace local-only in the live worktree and advance HEAD.
    fs::write(
        harness.worktree.worktree_path.join(".abel-local-only"),
        "abel:scope=local_only\n",
    )
    .expect("write local-only sentinel");
    run_git(&harness.worktree.worktree_path, &["add", "-A"]);
    run_git(
        &harness.worktree.worktree_path,
        &["commit", "-q", "-m", "mark local-only"],
    );

    let (plan_id, _start_payload) =
        start_plan(&harness, "start-blocked", "Plan a local-only refactor").await;
    let (_send, mut recv) =
        open_plan_subscribe(&harness.connection, "sub-blocked", &plan_id).await;
    let events = collect_plan_events(&mut recv, &plan_id).await;
    let terminal = events.last().expect("terminal event");
    assert_eq!(terminal["stage"], "BLOCKED");
    assert_eq!(terminal["privacy_mode"], "LOCAL_BLOCKED_NO_BACKEND");
    assert_eq!(terminal["error_code"], "ABEL_LOCAL_BACKEND_UNAVAILABLE");
    assert!(terminal.get("frozen_artifact").map(Value::is_null).unwrap_or(true));
    assert_eq!(
        cloud_mock.hits(),
        0,
        "cloud upstream must receive zero requests when local-only blocks"
    );

    let plan_session = harness
        .ledger
        .get_plan_session(&plan_id)
        .unwrap()
        .expect("blocked plan session");
    assert_eq!(plan_session.state, "BLOCKED");
    assert_eq!(plan_session.privacy_mode, "LOCAL_BLOCKED_NO_BACKEND");

    // No approve/deny transition may be issued for a blocked plan.
    let blocked_approve = send_frame(
        &harness.connection,
        &rpc_frame(
            "approve-blocked",
            "gated",
            TOOL_PLAN_APPROVE,
            json!({
                "plan_id": plan_id,
                "approval_id": "appr-plan-blocked",
                "decision": "approve",
                "nonce": "nonce-blocked",
                "expires_at_ms": now_ms() + 600_000,
                "signature_der_b64": "AAAA",
                "is_strongbox_backed": true,
            }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(blocked_approve["ok"], false, "{blocked_approve}");
    assert_eq!(blocked_approve["error_code"], ERR_INVALID_REQUEST);
    assert!(harness
        .ledger
        .get("appr-plan-blocked")
        .expect("ledger lookup")
        .is_none());
    assert_eq!(
        harness
            .ledger
            .get_plan_session(&plan_id)
            .unwrap()
            .unwrap()
            .state,
        "BLOCKED"
    );

    harness.shutdown().await;
}

// ---------------------------------------------------------------------------
// 4. Unattached PlannerBus fails closed without affecting existing RPCs.
// ---------------------------------------------------------------------------
#[tokio::test]
async fn plan_rpc_unavailable_fails_closed_and_existing_rpc_still_works() {
    let dir = TempDir::new("no-bus");
    let service = HostService::new(dir.path.clone(), "a".repeat(64));

    let start_request = RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: "plan-start-no-bus".to_string(),
        effect_tier: "gated".to_string(),
        tool_id: TOOL_PLAN_START.to_string(),
        args: json!({
            "goal": "Plan without a configured planner bus",
            "workspace_root": dir.path.to_string_lossy(),
            "mode": "standard",
        }),
        deadline_ms: 5_000,
        preview_token: None,
    };
    let start = service
        .execute_rpc_for_peer(Some("peer-no-bus"), &start_request)
        .await;
    assert!(!start.ok);
    assert_eq!(start.error_code.as_deref(), Some(ERR_PLAN_BUS_UNAVAILABLE));

    let approve_request = RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: "plan-approve-no-bus".to_string(),
        effect_tier: "gated".to_string(),
        tool_id: TOOL_PLAN_APPROVE.to_string(),
        args: json!({
            "plan_id": "plan-none",
            "approval_id": "appr-none",
            "decision": "approve",
            "nonce": "nonce-none",
            "expires_at_ms": 1_800_000_120_000i64,
            "signature_der_b64": "AAAA",
        }),
        deadline_ms: 5_000,
        preview_token: None,
    };
    let approve = service
        .execute_rpc_for_peer(Some("peer-no-bus"), &approve_request)
        .await;
    assert!(!approve.ok);
    assert_eq!(approve.error_code.as_deref(), Some(ERR_PLAN_BUS_UNAVAILABLE));

    let subscribe_request = RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: "plan-subscribe-rpc".to_string(),
        effect_tier: "read_only".to_string(),
        tool_id: TOOL_PLAN_SUBSCRIBE.to_string(),
        args: json!({"plan_id": "plan-none"}),
        deadline_ms: 5_000,
        preview_token: None,
    };
    let subscribe = service
        .execute_rpc_for_peer(None, &subscribe_request)
        .await;
    assert!(!subscribe.ok);
    assert_eq!(subscribe.error_code.as_deref(), Some(ERR_INVALID_REQUEST));

    let ping = service
        .execute_rpc_for_peer(
            None,
            &RpcRequest {
                protocol_version: PROTOCOL_VERSION,
                request_id: "ping-no-plan-bus".to_string(),
                effect_tier: "read_only".to_string(),
                tool_id: "host.ping".to_string(),
                args: json!({}),
                deadline_ms: 5_000,
                preview_token: None,
            },
        )
        .await;
    assert!(ping.ok, "host.ping must keep working: {:?}", ping.error_code);
    assert_eq!(ping.payload["pong"], true);

    let manifest = service
        .execute_rpc_for_peer(
            None,
            &RpcRequest {
                protocol_version: PROTOCOL_VERSION,
                request_id: "manifest-plan-bus".to_string(),
                effect_tier: "read_only".to_string(),
                tool_id: "host.manifest".to_string(),
                args: json!({}),
                deadline_ms: 5_000,
                preview_token: None,
            },
        )
        .await;
    assert!(manifest.ok);
    let rpcs = manifest.payload["rpcs"].as_array().expect("manifest rpcs");
    for tool in [TOOL_PLAN_START, TOOL_PLAN_SUBSCRIBE, TOOL_PLAN_APPROVE] {
        assert!(
            rpcs.iter().any(|entry| entry["tool_id"] == tool),
            "manifest missing {tool}: {rpcs:?}"
        );
    }
}
