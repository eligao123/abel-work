#![cfg(feature = "agent-sandbox")]

//! Offline loopback integration coverage for managed CLI agent RPCs:
//! - unmounted runner returns `AGENT_UNAVAILABLE` fail-closed;
//! - unsupported backends (`dsh`, `unknown`) and escaped `workspace_dir` fail closed;
//! - valid `claude_code` and `codex` runs create real isolated `SessionWorktree`s,
//!   leave the primary branch clean, parse `AdapterEvent`s, and capture real
//!   independent `ReadBackEvidence` SHA-256 hashes;
//! - `agent.cancel` transitions an in-flight run to `cancelled`, and `estop`
//!   transitions an in-flight run to `estop_killed` and blocks subsequent runs;
//! - secret/API-key material emitted by the worker is masked in `agent.status`.

use std::fs;
use std::future::Future;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use abel_hostd::adapter::{adapter_for, AdapterEvent, BackendKind};
use abel_hostd::agent_runner::{
    AgentLaunchContext, AgentLaunchOutcome, AgentLauncher, AgentRunner, AgentRunnerError,
    EventSink, StopReason,
};
use abel_hostd::identity::HostIdentity;
use abel_hostd::rpc::{
    read_json_frame, write_json_frame, ALPN, ERR_AGENT_UNAVAILABLE, ERR_ESTOP_TRIGGERED,
    PROTOCOL_VERSION, TOOL_AGENT_CANCEL, TOOL_AGENT_LIST, TOOL_AGENT_RUN, TOOL_AGENT_STATUS,
};
use abel_hostd::transport::{bind_endpoint, EndpointMode, HostRuntime};
use iroh::endpoint::Connection;
use iroh::{Endpoint, EndpointAddr};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio::io::AsyncWriteExt;
use tokio::sync::watch;

static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

struct TempDir(PathBuf);

impl TempDir {
    fn new(label: &str) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let count = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "abel-hostd-agent-rpc-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        fs::create_dir_all(&path).expect("create temp dir");
        Self(path)
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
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

fn init_repo(root: &Path, name: &str) -> PathBuf {
    let repo = root.join(name);
    fs::create_dir_all(&repo).expect("create repo dir");
    run_git(&repo, &["init"]);
    fs::write(repo.join("README.md"), "initial\n").expect("write readme");
    run_git(&repo, &["add", "README.md"]);
    run_git(&repo, &["commit", "-m", "init"]);
    repo
}

fn sha256_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(digest.len() * 2);
    for byte in digest {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

async fn start_host(dir: &TempDir) -> HostRuntime {
    HostRuntime::start(dir.path().to_path_buf(), EndpointMode::Local)
        .await
        .expect("host runtime starts locally")
}

async fn new_client(label: &str) -> (TempDir, Endpoint) {
    let dir = TempDir::new(label);
    let identity = HostIdentity::load_or_create(dir.path()).expect("client identity");
    let endpoint = bind_endpoint(&identity, EndpointMode::Local)
        .await
        .expect("client endpoint binds locally");
    (dir, endpoint)
}

async fn connect(endpoint: &Endpoint, host_addr: &EndpointAddr) -> Connection {
    tokio::time::timeout(
        Duration::from_secs(10),
        endpoint.connect(host_addr.clone(), ALPN),
    )
    .await
    .expect("connect does not hang")
    .expect("connect succeeds")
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

fn pair_frame(token: &str, label: &str) -> Value {
    json!({
        "type": "pair",
        "protocol_version": PROTOCOL_VERSION,
        "pair_token": token,
        "device_label": label,
    })
}

fn rpc_frame(request_id: &str, tier: &str, tool_id: &str, args: Value) -> Value {
    json!({
        "protocol_version": PROTOCOL_VERSION,
        "request_id": request_id,
        "effect_tier": tier,
        "tool_id": tool_id,
        "args": args,
        "deadline_ms": 10_000,
    })
}

fn control_frame(kind: &str) -> Value {
    json!({
        "type": kind,
        "protocol_version": PROTOCOL_VERSION,
        "request_id": Value::Null,
    })
}

async fn pair_client(runtime: &HostRuntime, state_dir: &Path, endpoint: &Endpoint) -> Connection {
    let ticket = runtime
        .service()
        .pairing()
        .open_ticket(
            state_dir,
            runtime.service().host_node_id(),
            60,
            None,
            None,
        )
        .expect("open ticket");
    let host_addr = runtime.addr();
    let conn = connect(endpoint, &host_addr).await;
    let resp = send_frame(&conn, &pair_frame(&ticket.pair_token, "agent-test-client")).await;
    assert_eq!(resp["ok"], true, "pair failed: {resp}");
    drop(conn);
    connect(endpoint, &host_addr).await
}

async fn wait_for_terminal(conn: &Connection, run_id: &str) -> Value {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    loop {
        let resp = send_frame(
            conn,
            &rpc_frame(
                &format!("status-{run_id}"),
                "read_only",
                TOOL_AGENT_STATUS,
                json!({ "run_id": run_id }),
            ),
        )
        .await;
        assert_eq!(resp["ok"], true, "agent.status failed: {resp}");
        let state = resp["payload"]["state"].as_str().unwrap_or("");
        if !matches!(state, "queued" | "running") {
            return resp["payload"].clone();
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "run {run_id} did not finish in time; last={resp}"
        );
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

/// Deterministic mock launcher that supports:
/// - modifying a real file inside the isolated worktree
/// - emitting realistic Claude Code / Codex JSONL event lines (including secrets)
/// - blocking until cancelled/estop-killed when prompt contains `WAIT_FOREVER`
struct MockAgentLauncher;

impl AgentLauncher for MockAgentLauncher {
    fn launch<'a>(
        &'a self,
        ctx: AgentLaunchContext,
        mut stop_rx: watch::Receiver<Option<StopReason>>,
        on_event: EventSink,
    ) -> Pin<Box<dyn Future<Output = Result<AgentLaunchOutcome, AgentRunnerError>> + Send + 'a>> {
        Box::pin(async move {
            let prompt = ctx
                .launch_spec
                .args
                .iter()
                .find(|arg| arg.contains("WAIT_FOREVER") || arg.contains("EDIT_FILE") || arg.contains("LEAK_SECRET"))
                .cloned()
                .unwrap_or_default();

            if prompt.contains("WAIT_FOREVER") {
                on_event(AdapterEvent::AssistantDelta {
                    text: "waiting for stop signal".to_string(),
                });
                loop {
                    if let Some(reason) = *stop_rx.borrow() {
                        return Ok(AgentLaunchOutcome::stopped(reason));
                    }
                    if stop_rx.changed().await.is_err() {
                        return Ok(AgentLaunchOutcome::stopped(StopReason::Cancel));
                    }
                }
            }

            let adapter = adapter_for(ctx.backend);
            let lines: Vec<String> = match ctx.backend {
                BackendKind::ClaudeCode => vec![
                    json!({"type": "system", "subtype": "init", "session_id": "cli-cc-1"}).to_string(),
                    json!({
                        "type": "assistant",
                        "message": {
                            "content": [{"type": "text", "text": format!("working with {} and sk-ant-api03-SECRET9988776655", ctx.session_token)}],
                            "usage": {"input_tokens": 11, "output_tokens": 7}
                        }
                    }).to_string(),
                    json!({
                        "type": "result",
                        "session_id": "cli-cc-1",
                        "is_error": false,
                        "result": "done editing",
                        "usage": {"input_tokens": 11, "output_tokens": 7}
                    }).to_string(),
                ],
                BackendKind::Codex => vec![
                    json!({"type": "thread.started", "thread_id": "cli-cx-1"}).to_string(),
                    json!({
                        "type": "item.completed",
                        "item": {"type": "agent_message", "text": "codex finished work"}
                    }).to_string(),
                    json!({
                        "type": "turn.completed",
                        "thread_id": "cli-cx-1",
                        "usage": {"input_tokens": 23, "output_tokens": 9}
                    }).to_string(),
                ],
                BackendKind::Abel | BackendKind::Dsh => Vec::new(),
            };

            if prompt.contains("EDIT_FILE") {
                let target = ctx.worktree.worktree_path.join("agent_out.txt");
                let content = format!("written-by-{}-{}\n", ctx.backend.as_str(), ctx.run_id);
                fs::write(&target, content.as_bytes()).map_err(|e| {
                    AgentRunnerError::Internal(format!("mock write failed: {e}"))
                })?;
            }

            for line in lines {
                let parsed = adapter.parse_event_line(&line);
                if !matches!(parsed, AdapterEvent::RawIgnored) {
                    on_event(parsed);
                }
            }

            if prompt.contains("LEAK_SECRET") {
                return Ok(AgentLaunchOutcome::failed(
                    "MOCK_FAIL",
                    format!(
                        "upstream rejected token={} api_key=sk-test-ABCDEFGH12345678",
                        ctx.session_token
                    ),
                ));
            }

            Ok(AgentLaunchOutcome::completed(0))
        })
    }
}

#[tokio::test]
async fn agent_rpc_unmounted_validation_worktree_readback_cancel_estop_and_masking() {
    let host_dir = TempDir::new("host");
    let state_dir = host_dir.path().join("state");
    fs::create_dir_all(&state_dir).unwrap();
    let repo = init_repo(host_dir.path(), "workspace");
    let outside = init_repo(host_dir.path(), "outside");

    let mut runtime = start_host(&host_dir).await;
    let (_client_dir, endpoint) = new_client("client").await;
    let conn = pair_client(&runtime, host_dir.path(), &endpoint).await;

    // 1. Unmounted runner fails closed with AGENT_UNAVAILABLE.
    let unmounted = send_frame(
        &conn,
        &rpc_frame(
            "unmounted-1",
            "read_only",
            TOOL_AGENT_LIST,
            json!({}),
        ),
    )
    .await;
    assert_eq!(unmounted["ok"], false);
    assert_eq!(unmounted["error_code"], ERR_AGENT_UNAVAILABLE, "{unmounted}");

    let unmounted_run = send_frame(
        &conn,
        &rpc_frame(
            "unmounted-2",
            "gated",
            TOOL_AGENT_RUN,
            json!({ "backend": "claude_code", "prompt": "hello" }),
        ),
    )
    .await;
    assert_eq!(unmounted_run["ok"], false);
    assert_eq!(unmounted_run["error_code"], ERR_AGENT_UNAVAILABLE, "{unmounted_run}");

    // Mount AgentRunner with deterministic mock launcher.
    let runner = Arc::new(
        AgentRunner::new(
            repo.clone(),
            vec![repo.clone()],
            state_dir.clone(),
            Arc::new(MockAgentLauncher),
        )
        .expect("create AgentRunner"),
    );
    runtime
        .service()
        .attach_agent_runner(runner.clone())
        .expect("attach AgentRunner");

    // Manifest advertises the mounted runner and only runnable backends
    // (`claude_code`, `codex`); the DSH stub is never advertised.
    let manifest = send_frame(
        &conn,
        &rpc_frame("agent-manifest", "read_only", "host.manifest", json!({})),
    )
    .await;
    assert_eq!(manifest["ok"], true, "{manifest}");
    assert_eq!(manifest["payload"]["agent_runner"]["mounted"], true);
    assert_eq!(
        manifest["payload"]["agent_runner"]["backends"],
        json!(["claude_code", "codex"])
    );
    assert!(
        !manifest["payload"]["agent_runner"]["backends"]
            .as_array()
            .unwrap()
            .iter()
            .any(|backend| backend == "dsh"),
        "dsh must not be advertised: {manifest}"
    );

    // 2. Unsupported backends (dsh, unknown) and escaped workspace_dir fail closed.
    for bad_backend in ["dsh", "unknown"] {
        let resp = send_frame(
            &conn,
            &rpc_frame(
                &format!("bad-backend-{bad_backend}"),
                "gated",
                TOOL_AGENT_RUN,
                json!({ "backend": bad_backend, "prompt": "hi" }),
            ),
        )
        .await;
        assert_eq!(resp["ok"], false, "expected rejection for {bad_backend}: {resp}");
        assert_eq!(resp["error_code"], "AGENT_INVALID_REQUEST", "{resp}");
    }

    let escaped = send_frame(
        &conn,
        &rpc_frame(
            "escaped-ws",
            "gated",
            TOOL_AGENT_RUN,
            json!({
                "backend": "claude_code",
                "prompt": "hi",
                "workspace_dir": outside.to_string_lossy(),
            }),
        ),
    )
    .await;
    assert_eq!(escaped["ok"], false, "escaped workspace must be denied: {escaped}");
    assert_eq!(escaped["error_code"], "AGENT_DENIED", "{escaped}");

    // 3. Valid claude_code and codex runs isolate worktrees, leave primary clean,
    //    parse events, capture independent ReadBackEvidence SHA-256, and mask secrets.
    let cc_start = send_frame(
        &conn,
        &rpc_frame(
            "cc-run",
            "gated",
            TOOL_AGENT_RUN,
            json!({
                "backend": "claude_code",
                "prompt": "EDIT_FILE",
                "run_id": "cc-run-01",
            }),
        ),
    )
    .await;
    assert_eq!(cc_start["ok"], true, "claude_code start failed: {cc_start}");
    let cc_done = wait_for_terminal(&conn, "cc-run-01").await;
    assert_eq!(cc_done["state"], "completed", "cc_done={cc_done}");
    assert_eq!(cc_done["backend"], "claude_code");
    let cc_expected_bytes = b"written-by-claude_code-cc-run-01\n";
    let cc_expected_sha = sha256_hex(cc_expected_bytes);
    let cc_files = cc_done["readback"]["changed_files"]
        .as_array()
        .expect("changed_files array");
    assert!(
        cc_files.iter().any(|f| {
            f["path"] == "agent_out.txt" && f["sha256"] == cc_expected_sha
        }),
        "missing expected sha256 in readback: {cc_done}"
    );
    // Dirty worktree is preserved for inspection.
    assert!(
        Path::new(cc_done["worktree_path"].as_str().unwrap())
            .join("agent_out.txt")
            .is_file(),
        "dirty worktree must not be deleted"
    );
    // Secret masking in parsed events.
    let cc_json = cc_done.to_string();
    assert!(!cc_json.contains("abel-sess-"), "session token leaked: {cc_json}");
    assert!(!cc_json.contains("SECRET9988776655"), "api key leaked: {cc_json}");
    assert!(cc_done["usage"]["input_tokens"].as_i64().unwrap() >= 11);

    let cx_start = send_frame(
        &conn,
        &rpc_frame(
            "cx-run",
            "gated",
            TOOL_AGENT_RUN,
            json!({
                "backend": "codex",
                "prompt": "EDIT_FILE",
                "run_id": "cx-run-01",
            }),
        ),
    )
    .await;
    assert_eq!(cx_start["ok"], true, "codex start failed: {cx_start}");
    let cx_done = wait_for_terminal(&conn, "cx-run-01").await;
    assert_eq!(cx_done["state"], "completed", "cx_done={cx_done}");
    assert_eq!(cx_done["backend"], "codex");
    let cx_expected_sha = sha256_hex(b"written-by-codex-cx-run-01\n");
    assert!(cx_done["readback"]["changed_files"]
        .as_array()
        .unwrap()
        .iter()
        .any(|f| f["path"] == "agent_out.txt" && f["sha256"] == cx_expected_sha));

    // Primary repository must remain completely clean.
    assert_eq!(
        run_git(&repo, &["status", "--porcelain"]),
        "",
        "primary repo must stay clean"
    );

    // 5. Secret/API-key emitted in failure error_message is masked in agent.status.
    let leak_start = send_frame(
        &conn,
        &rpc_frame(
            "leak-run",
            "gated",
            TOOL_AGENT_RUN,
            json!({
                "backend": "claude_code",
                "prompt": "LEAK_SECRET",
                "run_id": "leak-run-01",
            }),
        ),
    )
    .await;
    assert_eq!(leak_start["ok"], true, "leak start failed: {leak_start}");
    let leak_done = wait_for_terminal(&conn, "leak-run-01").await;
    assert_eq!(leak_done["state"], "failed");
    let err_msg = leak_done["error_message"].as_str().unwrap_or("");
    assert!(!err_msg.contains("abel-sess-"), "session token leaked in error: {err_msg}");
    assert!(!err_msg.contains("ABCDEFGH12345678"), "api key leaked in error: {err_msg}");

    // 4a. agent.cancel transitions an in-flight run to cancelled.
    let cancel_start = send_frame(
        &conn,
        &rpc_frame(
            "cancel-start",
            "gated",
            TOOL_AGENT_RUN,
            json!({
                "backend": "claude_code",
                "prompt": "WAIT_FOREVER",
                "run_id": "cancel-run-01",
            }),
        ),
    )
    .await;
    assert_eq!(cancel_start["ok"], true, "cancel start failed: {cancel_start}");
    let cancel_resp = send_frame(
        &conn,
        &rpc_frame(
            "cancel-cmd",
            "gated",
            TOOL_AGENT_CANCEL,
            json!({ "run_id": "cancel-run-01" }),
        ),
    )
    .await;
    assert_eq!(cancel_resp["ok"], true, "agent.cancel failed: {cancel_resp}");
    let cancel_done = wait_for_terminal(&conn, "cancel-run-01").await;
    assert_eq!(cancel_done["state"], "cancelled", "cancel_done={cancel_done}");

    // 4b. ESTOP transitions an in-flight run to estop_killed and blocks new runs.
    let estop_start = send_frame(
        &conn,
        &rpc_frame(
            "estop-start",
            "gated",
            TOOL_AGENT_RUN,
            json!({
                "backend": "codex",
                "prompt": "WAIT_FOREVER",
                "run_id": "estop-run-01",
            }),
        ),
    )
    .await;
    assert_eq!(estop_start["ok"], true, "estop start failed: {estop_start}");
    let estop_resp = send_frame(&conn, &control_frame("ESTOP")).await;
    assert_eq!(estop_resp["ok"], true, "estop failed: {estop_resp}");
    let estop_done = wait_for_terminal(&conn, "estop-run-01").await;
    assert_eq!(estop_done["state"], "estop_killed", "estop_done={estop_done}");

    let blocked = send_frame(
        &conn,
        &rpc_frame(
            "post-estop",
            "gated",
            TOOL_AGENT_RUN,
            json!({ "backend": "claude_code", "prompt": "blocked" }),
        ),
    )
    .await;
    assert_eq!(blocked["ok"], false, "post-estop agent.run must fail closed");
    assert_eq!(blocked["error_code"], ERR_ESTOP_TRIGGERED, "{blocked}");

    // agent.list includes newest-first history.
    let list_resp = send_frame(
        &conn,
        &rpc_frame("list-all", "read_only", TOOL_AGENT_LIST, json!({})),
    )
    .await;
    assert_eq!(list_resp["ok"], true);
    let runs = list_resp["payload"]["runs"].as_array().unwrap();
    assert!(runs.len() >= 5);
    assert_eq!(runs[0]["run_id"], "estop-run-01");

    runtime.shutdown().await;
}

#[tokio::test]
async fn native_abel_reads_patches_and_verifies_through_paired_rpc() {
    use abel_hostd::agent_runner::BwrapAgentLauncher;
    use abel_hostd::proxy::ledger::Ledger;
    use abel_hostd::proxy::server::{ProviderConfig, TargetScope};
    use abel_hostd::proxy::sse::ProtocolKind;
    use abel_hostd::proxy::taint::TaintScanner;
    use axum::{routing::post, Json, Router};

    if let Err(error) = abel_hostd::sandbox::bwrap::probe_bwrap() {
        eprintln!("Skipping the sandbox integration test: {error}");
        return;
    }
    let host_dir = TempDir::new("native");
    let state_dir = host_dir.path().join("state");
    let repo = init_repo(host_dir.path(), "workspace");
    let provider = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base_url = format!("http://{}", provider.local_addr().unwrap());
    let upstream = tokio::spawn(async move {
        axum::serve(provider, Router::new().route("/v1/chat/completions", post(
            |headers: axum::http::HeaderMap, Json(body): Json<Value>| async move {
                assert_eq!(headers["authorization"], "Bearer test-provider-key");
                assert_eq!(body["model"], "test-model");
                let messages = body["messages"].as_array().unwrap();
                let action = match messages.len() {
                    2 => json!({"action":"command","argv":["cat","README.md"]}),
                    4 => {
                        assert!(messages[3]["content"].as_str().unwrap().contains("initial"));
                        json!({"action":"command","argv":["grep","-qx","fixed","README.md"],"verify":true})
                    }
                    6 => {
                        assert!(messages[5]["content"].as_str().unwrap().contains("\"exit_code\":1"));
                        json!({"action":"patch","diff":"diff --git a/README.md b/README.md\n--- a/README.md\n+++ b/README.md\n@@ -1 +1 @@\n-initial\n+fixed\n"})
                    }
                    8 => json!({"action":"command","argv":["grep","-qx","fixed","README.md"],"verify":true}),
                    10 => {
                        assert!(messages[9]["content"].as_str().unwrap().contains("\"exit_code\":0"));
                        json!({"action":"finish","summary":"Updated the fixture and verified it.","success":true})
                    }
                    n => panic!("unexpected message count: {n}"),
                };
                Json(json!({
                    "choices": [{"message": {"role":"assistant","content":action.to_string()}}],
                    "usage": {"prompt_tokens": 100, "completion_tokens": 30},
                }))
            }
        ))).await.unwrap();
    });
    let ledger = Arc::new(Ledger::open(state_dir.join("native.db")).unwrap());
    let launcher = BwrapAgentLauncher::new()
        .with_hostd_binary(env!("CARGO_BIN_EXE_abel-hostd"))
        .with_proxy(ledger, Arc::new(TaintScanner::new()), Default::default())
        .with_native_provider(
            "test-model".into(),
            ProviderConfig::new(
                base_url,
                "test-provider-key",
                ProtocolKind::OpenAiChat,
                TargetScope::CloudByok,
                false,
            ),
        );
    let runner = AgentRunner::new(
        repo.clone(),
        vec![repo.clone()],
        state_dir,
        Arc::new(launcher),
    )
    .unwrap();
    let mut runtime = start_host(&host_dir).await;
    runtime
        .service()
        .attach_agent_runner(Arc::new(runner))
        .unwrap();
    let (_client_dir, endpoint) = new_client("native-client").await;
    let conn = pair_client(&runtime, host_dir.path(), &endpoint).await;
    let manifest = send_frame(
        &conn,
        &rpc_frame("native-manifest", "read_only", "host.manifest", json!({})),
    )
    .await;
    assert_eq!(manifest["payload"]["agent_runner"]["backends"][0], "abel");
    let started = send_frame(
        &conn,
        &rpc_frame(
            "native-start",
            "gated",
            TOOL_AGENT_RUN,
            json!({
                "backend": "abel",
                "prompt": "Make the README contain the word fixed and verify it.",
                "run_id": "native-smoke",
            }),
        ),
    )
    .await;
    assert_eq!(started["ok"], true, "{started}");
    let result = wait_for_terminal(&conn, "native-smoke").await;
    assert_eq!(result["state"], "completed", "{result}");
    assert_eq!(result["readback"]["changed_files"][0]["path"], "README.md");
    assert!(result["diff_preview"]
        .as_str()
        .unwrap()
        .contains("-initial\n+fixed"));
    let checks: Vec<_> = result["events"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|event| event["tool_name"] == "verify")
        .map(|event| &event["result"]["exit_code"])
        .collect();
    assert_eq!(checks, [&json!(1), &json!(0)]);
    assert_eq!(
        fs::read_to_string(repo.join("README.md")).unwrap(),
        "initial\n"
    );
    assert_eq!(
        fs::read_to_string(Path::new(result["worktree_path"].as_str().unwrap()).join("README.md"))
            .unwrap(),
        "fixed\n"
    );
    assert!(!result.to_string().contains("test-provider-key"));
    upstream.abort();
    runtime.shutdown().await;
}
