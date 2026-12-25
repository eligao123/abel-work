#![cfg(feature = "llm-proxy")]

use abel_hostd::adapter::claude_code::ClaudeCodeAdapter;
use abel_hostd::adapter::codex::CodexAdapter;
use abel_hostd::adapter::dsh::DshAdapter;
use abel_hostd::adapter::{
    AdapterError, AdapterEvent, AdapterLaunchRequest, BackendAdapter, BackendKind,
};
use abel_hostd::broker::uds_ipc::{send_proposal, serve_uds_gate_until};
use abel_hostd::broker::{
    now_unix_ms, BrokerDecision, BrokerError, PreviewTokenApprovalGate, ToolProposal,
};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, ChildStdout, Command};
use tokio::task::JoinHandle;

static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);

struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(tag: &str) -> Self {
        let counter = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "abel-m2b-test-{tag}-{}-{counter}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&path);
        std::fs::create_dir_all(&path).expect("create temp dir");
        Self { path }
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.path);
    }
}

struct RunningBroker {
    #[allow(dead_code)]
    dir: TempDir,
    socket: PathBuf,
    gate: Arc<PreviewTokenApprovalGate>,
    shutdown_tx: Option<tokio::sync::oneshot::Sender<()>>,
    join: JoinHandle<Result<(), BrokerError>>,
}

impl Drop for RunningBroker {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
        self.join.abort();
    }
}

async fn start_broker(tag: &str) -> RunningBroker {
    let dir = TempDir::new(tag);
    let socket = dir.path().join("broker.sock");
    let gate = Arc::new(PreviewTokenApprovalGate::new());
    let (shutdown_tx, shutdown_rx) = tokio::sync::oneshot::channel::<()>();
    let gate_for_server = gate.clone();
    let socket_for_server = socket.clone();
    let join = tokio::spawn(async move {
        serve_uds_gate_until(socket_for_server, gate_for_server, async move {
            let _ = shutdown_rx.await;
        })
        .await
    });
    for _ in 0..100 {
        if socket.exists() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(socket.exists(), "broker socket was not created");
    RunningBroker {
        dir,
        socket,
        gate,
        shutdown_tx: Some(shutdown_tx),
        join,
    }
}

fn hook_payload(tool_name: &str, tool_input: Value, tool_use_id: &str) -> Vec<u8> {
    serde_json::to_vec(&json!({
        "hook_event_name": "PreToolUse",
        "session_id": "sess-m2b-test",
        "tool_name": tool_name,
        "tool_input": tool_input,
        "tool_use_id": tool_use_id,
        "cwd": "/tmp/workspace"
    }))
    .expect("encode hook payload")
}

async fn run_hook_gate(
    broker: &Path,
    stdin_data: &[u8],
    extra_env: &[(&str, &str)],
) -> std::process::Output {
    let mut command = Command::new(env!("CARGO_BIN_EXE_abel-hostd"));
    command
        .arg("__hook-gate")
        .arg("--broker")
        .arg(broker)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    for (key, value) in extra_env {
        command.env(key, value);
    }
    let mut child = command.spawn().expect("spawn __hook-gate");
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(stdin_data).await;
        drop(stdin);
    }
    tokio::time::timeout(Duration::from_secs(10), child.wait_with_output())
        .await
        .expect("hook gate timed out")
        .expect("wait __hook-gate")
}

struct McpChild {
    child: Child,
    stdin: Option<ChildStdin>,
    stdout: BufReader<ChildStdout>,
    next_id: u64,
}

impl McpChild {
    async fn spawn(broker: &Path) -> Self {
        let mut child = Command::new(env!("CARGO_BIN_EXE_abel-hostd"))
            .arg("__mcp-broker-stdio")
            .arg("--broker")
            .arg(broker)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true)
            .spawn()
            .expect("spawn __mcp-broker-stdio");
        let stdin = child.stdin.take().expect("mcp stdin");
        let stdout = BufReader::new(child.stdout.take().expect("mcp stdout"));
        Self {
            child,
            stdin: Some(stdin),
            stdout,
            next_id: 1,
        }
    }

    async fn send_raw(&mut self, line: &str) {
        let stdin = self.stdin.as_mut().expect("mcp stdin open");
        stdin
            .write_all(line.as_bytes())
            .await
            .expect("write mcp line");
        if !line.ends_with('\n') {
            stdin.write_all(b"\n").await.expect("write newline");
        }
        stdin.flush().await.expect("flush mcp line");
    }

    async fn send_value(&mut self, value: &Value) {
        let line = serde_json::to_string(value).expect("encode json-rpc line");
        self.send_raw(&line).await;
    }

    async fn read_response(&mut self) -> Value {
        let mut line = String::new();
        let read = tokio::time::timeout(Duration::from_secs(5), self.stdout.read_line(&mut line))
            .await
            .expect("mcp response timeout")
            .expect("read mcp response");
        assert!(read > 0, "mcp server closed stdout unexpectedly");
        serde_json::from_str(line.trim()).expect("valid json-rpc response")
    }

    async fn request(&mut self, method: &str, params: Value) -> Value {
        let id = self.next_id;
        self.next_id += 1;
        self.send_value(&json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params
        }))
        .await;
        let response = self.read_response().await;
        assert_eq!(response["id"], json!(id));
        response
    }

    async fn close_and_wait(mut self) -> std::process::Output {
        drop(self.stdin.take());
        tokio::time::timeout(Duration::from_secs(5), self.child.wait_with_output())
            .await
            .expect("mcp close timeout")
            .expect("wait mcp child")
    }
}

fn cli_version_and_help(candidates: &[&str], help_args: &[&str]) -> Result<(String, String, String), String> {
    let mut last_error = String::new();
    for candidate in candidates {
        let version = match std::process::Command::new(candidate).arg("--version").output() {
            Ok(output) if output.status.success() => {
                let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
                let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
                if stdout.is_empty() && stderr.is_empty() {
                    last_error = format!("{candidate}: empty --version output");
                    continue;
                }
                if stdout.is_empty() {
                    stderr
                } else {
                    stdout
                }
            }
            Ok(output) => {
                last_error = format!("{candidate}: --version exited {:?}", output.status.code());
                continue;
            }
            Err(error) => {
                last_error = format!("{candidate}: {error}");
                continue;
            }
        };
        let help = match std::process::Command::new(candidate)
            .args(help_args)
            .output()
        {
            Ok(output) if output.status.success() => {
                format!(
                    "{}\n{}",
                    String::from_utf8_lossy(&output.stdout),
                    String::from_utf8_lossy(&output.stderr)
                )
            }
            Ok(output) => {
                last_error = format!("{candidate}: help exited {:?}", output.status.code());
                continue;
            }
            Err(error) => {
                last_error = format!("{candidate}: help failed: {error}");
                continue;
            }
        };
        return Ok(((*candidate).to_string(), version, help));
    }
    Err(format!("no usable local CLI found: {last_error}"))
}

#[test]
fn local_claude_and_codex_cli_contracts_available_without_cloud_calls() {
    let require_local = std::env::var("ABEL_REQUIRE_LOCAL_CLI_TESTS").ok().as_deref() == Some("1");
    let home = std::env::var_os("HOME").map(PathBuf::from);
    let claude_local = home
        .as_ref()
        .map(|h| h.join(".local/bin/claude").to_string_lossy().into_owned());
    let mut claude_candidates: Vec<&str> = Vec::new();
    if let Some(ref p) = claude_local {
        claude_candidates.push(p.as_str());
    }
    claude_candidates.push("claude");
    let (claude_program, claude_version, claude_help) = match cli_version_and_help(
        &claude_candidates,
        &["--help"],
    ) {
        Ok(found) => found,
        Err(err) if require_local => panic!("{err}"),
        Err(err) => {
            eprintln!("skipping local CLI contract check (set ABEL_REQUIRE_LOCAL_CLI_TESTS=1 to require): {err}");
            return;
        }
    };
    assert!(
        claude_version.contains("Claude Code") || claude_version.contains("2.1."),
        "unexpected claude version from {claude_program}: {claude_version}"
    );
    for required in [
        "-p, --print",
        "--output-format",
        "stream-json",
        "--verbose",
        "--settings",
        "--include-hook-events",
    ] {
        assert!(
            claude_help.contains(required),
            "claude --help missing expected flag {required}"
        );
    }

    let codex_local = home
        .as_ref()
        .map(|h| h.join(".local/bin/codex").to_string_lossy().into_owned());
    let mut codex_candidates: Vec<&str> = Vec::new();
    if let Some(ref p) = codex_local {
        codex_candidates.push(p.as_str());
    }
    codex_candidates.push("codex");
    let (codex_program, codex_version, codex_exec_help) = match cli_version_and_help(
        &codex_candidates,
        &["exec", "--help"],
    ) {
        Ok(found) => found,
        Err(err) if require_local => panic!("{err}"),
        Err(err) => {
            eprintln!("skipping local CLI contract check (set ABEL_REQUIRE_LOCAL_CLI_TESTS=1 to require): {err}");
            return;
        }
    };
    assert!(
        codex_version.contains("codex-cli") || codex_version.contains("0.177."),
        "unexpected codex version from {codex_program}: {codex_version}"
    );
    for required in ["--json", "--sandbox", "--cd", "--ephemeral"] {
        assert!(
            codex_exec_help.contains(required),
            "codex exec --help missing expected flag {required}"
        );
    }
    println!("local claude: {claude_version}; local codex: {codex_version}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn hook_gate_fails_closed_and_enforces_one_time_approval() {
    let broker = start_broker("hook").await;

    let socket_mode = std::fs::symlink_metadata(&broker.socket)
        .expect("socket metadata")
        .permissions()
        .mode()
        & 0o777;
    assert_eq!(socket_mode, 0o600, "broker socket must be mode 0600");
    let dir_mode = std::fs::metadata(broker.dir.path())
        .expect("dir metadata")
        .permissions()
        .mode()
        & 0o777;
    assert_eq!(dir_mode, 0o700, "broker parent dir must be mode 0700");

    let bash_payload = hook_payload("Bash", json!({"command": "echo unapproved"}), "toolu_bash");
    let output = run_hook_gate(&broker.socket, &bash_payload, &[]).await;
    assert_eq!(output.status.code(), Some(2));
    assert!(output.stdout.is_empty());
    assert!(String::from_utf8_lossy(&output.stderr).contains("ABEL_HOOK_DENIED"));

    let write_payload = hook_payload(
        "Write",
        json!({"path": "/tmp/x", "content": "nope"}),
        "toolu_write",
    );
    let output = run_hook_gate(&broker.socket, &write_payload, &[]).await;
    assert_eq!(output.status.code(), Some(2));
    assert!(String::from_utf8_lossy(&output.stderr).contains("ABEL_HOOK_DENIED"));

    let malformed = b"{not-valid-json";
    let output = run_hook_gate(&broker.socket, malformed, &[]).await;
    assert_eq!(output.status.code(), Some(2));
    assert!(String::from_utf8_lossy(&output.stderr).contains("ABEL_HOOK_DENIED"));

    let missing_socket = broker.dir.path().join("missing-broker.sock");
    let output = run_hook_gate(&missing_socket, &bash_payload, &[]).await;
    assert_eq!(output.status.code(), Some(2));
    assert!(String::from_utf8_lossy(&output.stderr).contains("ABEL_HOOK_DENIED"));

    // Authorized exact one-time call -> exit 0 with Claude allow JSON.
    let approved_args = json!({"command": "echo approved", "preview_token": "pt-hook-once"});
    broker
        .gate
        .authorize_call(
            "pt-hook-once",
            "approval-hook-1",
            "Bash",
            &approved_args,
            now_unix_ms() + 60_000,
            json!({"ok": true}),
        )
        .expect("authorize hook call");
    let approved_payload = hook_payload("Bash", approved_args.clone(), "toolu_approved");
    let output = run_hook_gate(&broker.socket, &approved_payload, &[]).await;
    assert_eq!(
        output.status.code(),
        Some(0),
        "stderr={}",
        String::from_utf8_lossy(&output.stderr)
    );
    let allow_json: Value =
        serde_json::from_slice(&output.stdout).expect("allow output must be JSON");
    assert_eq!(
        allow_json["hookSpecificOutput"]["hookEventName"],
        json!("PreToolUse")
    );
    assert_eq!(
        allow_json["hookSpecificOutput"]["permissionDecision"],
        json!("allow")
    );
    assert_eq!(allow_json["approval_id"], json!("approval-hook-1"));

    // Replay of the same authorized call -> exit 2 and no token leakage.
    let replay = run_hook_gate(&broker.socket, &approved_payload, &[]).await;
    assert_eq!(replay.status.code(), Some(2));
    assert!(replay.stdout.is_empty());
    let replay_stderr = String::from_utf8_lossy(&replay.stderr);
    assert!(replay_stderr.contains("ABEL_HOOK_DENIED"));
    assert!(!replay_stderr.contains("pt-hook-once"));

    // Broker accepts but never responds -> hook timeout fails closed.
    let hang_dir = TempDir::new("hang");
    let hang_socket = hang_dir.path().join("hang.sock");
    let listener = tokio::net::UnixListener::bind(&hang_socket).expect("bind hang socket");
    let hang_task = tokio::spawn(async move {
        if let Ok((stream, _)) = listener.accept().await {
            let _held = stream;
            tokio::time::sleep(Duration::from_secs(30)).await;
        }
    });
    let timeout_output = run_hook_gate(
        &hang_socket,
        &bash_payload,
        &[("ABEL_BROKER_TIMEOUT_MS", "250")],
    )
    .await;
    hang_task.abort();
    assert_eq!(timeout_output.status.code(), Some(2));
    assert!(String::from_utf8_lossy(&timeout_output.stderr).contains("ABEL_HOOK_DENIED"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn broker_uds_rejects_malformed_json_and_binding_mismatches() {
    let broker = start_broker("bind").await;

    // Malformed JSON over raw UDS -> fail-closed Deny decision.
    let mut stream = tokio::net::UnixStream::connect(&broker.socket)
        .await
        .expect("connect broker");
    stream
        .write_all(b"{broken proposal}\n")
        .await
        .expect("write malformed proposal");
    let mut reader = BufReader::new(stream);
    let mut line = String::new();
    let read = reader.read_line(&mut line).await.expect("read decision");
    assert!(read > 0);
    let decision: BrokerDecision = serde_json::from_str(line.trim()).expect("deny JSON");
    assert!(matches!(decision, BrokerDecision::Deny { .. }));

    let base_args = json!({"command": "ls", "preview_token": "pt-bind"});
    broker
        .gate
        .authorize_call(
            "pt-bind",
            "approval-bind",
            "Bash",
            &base_args,
            now_unix_ms() + 60_000,
            json!({"ok": true}),
        )
        .expect("authorize bind");
    let wrong_args = ToolProposal::new(
        "prop-2",
        "sess-1",
        "claude_code",
        "Bash",
        json!({"command": "ls -la", "preview_token": "pt-bind"}),
    );
    let decision = send_proposal(&broker.socket, &wrong_args, Duration::from_secs(2))
        .expect("send wrong args");
    assert!(matches!(
        decision,
        BrokerDecision::Deny { code, .. } if code == "ARGS_BINDING_MISMATCH"
    ));
    let wrong_tool = ToolProposal::new(
        "prop-3",
        "sess-1",
        "claude_code",
        "Write",
        base_args.clone(),
    );
    let decision = send_proposal(&broker.socket, &wrong_tool, Duration::from_secs(2))
        .expect("send wrong tool");
    assert!(matches!(
        decision,
        BrokerDecision::Deny { code, .. } if code == "TOOL_BINDING_MISMATCH"
    ));
    let expired_args = json!({"command": "pwd", "preview_token": "pt-expired"});
    broker
        .gate
        .authorize_call(
            "pt-expired",
            "approval-expired",
            "Bash",
            &expired_args,
            now_unix_ms() - 1,
            json!({"ok": true}),
        )
        .expect("authorize expired");
    let expired = ToolProposal::new(
        "prop-4",
        "sess-1",
        "claude_code",
        "Bash",
        expired_args,
    );
    let decision = send_proposal(&broker.socket, &expired, Duration::from_secs(2))
        .expect("send expired");
    assert!(matches!(
        decision,
        BrokerDecision::Deny { code, .. } if code == "PREVIEW_TOKEN_EXPIRED"
    ));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn mcp_broker_stdio_gates_tool_calls_and_wraps_untrusted() {
    let broker = start_broker("mcp").await;
    let mut mcp = McpChild::spawn(&broker.socket).await;

    // Malformed JSON line receives a JSON-RPC parse error, server stays alive.
    mcp.send_raw("{bad").await;
    let parse_error = mcp.read_response().await;
    assert_eq!(parse_error["error"]["code"], json!(-32700));

    let initialize = mcp
        .request(
            "initialize",
            json!({
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": "abel-test", "version": "0.1"}
            }),
        )
        .await;
    assert_eq!(initialize["result"]["protocolVersion"], json!("2025-03-26"));
    assert_eq!(
        initialize["result"]["serverInfo"]["name"],
        json!("abel-mcp-broker")
    );
    assert!(initialize["result"]["capabilities"]["tools"].is_object());

    mcp.send_value(&json!({
        "jsonrpc": "2.0",
        "method": "notifications/initialized",
        "params": {}
    }))
    .await;

    let tools = mcp.request("tools/list", json!({})).await;
    let tool_list = tools["result"]["tools"]
        .as_array()
        .expect("tools/list returns array");
    assert!(!tool_list.is_empty());
    assert!(tool_list.iter().any(|tool| tool["name"] == json!("Bash")));

    let unauthorized_args = json!({"command": "echo nope", "preview_token": "pt-mcp-unauth"});
    let denied = mcp
        .request(
            "tools/call",
            json!({"name": "Bash", "arguments": unauthorized_args}),
        )
        .await;
    assert_eq!(denied["result"]["isError"], json!(true));
    assert_eq!(denied["result"]["untrusted"], json!(true));
    assert_eq!(
        denied["result"]["structuredContent"]["untrusted"],
        json!(true)
    );

    let approved_args = json!({"command": "echo mcp-ok", "preview_token": "pt-mcp-approved"});
    broker
        .gate
        .authorize_call(
            "pt-mcp-approved",
            "approval-mcp-1",
            "Bash",
            &approved_args,
            now_unix_ms() + 60_000,
            json!({"stdout": "mcp-ok"}),
        )
        .expect("authorize mcp call");
    let allowed = mcp
        .request(
            "tools/call",
            json!({"name": "Bash", "arguments": approved_args}),
        )
        .await;
    assert_eq!(allowed["result"]["isError"], json!(false));
    assert_eq!(allowed["result"]["untrusted"], json!(true));
    assert_eq!(
        allowed["result"]["structuredContent"]["untrusted"],
        json!(true)
    );
    assert_eq!(
        allowed["result"]["structuredContent"]["approval_id"],
        json!("approval-mcp-1")
    );
    assert_eq!(
        allowed["result"]["structuredContent"]["result"]["stdout"],
        json!("mcp-ok")
    );

    let replay = mcp
        .request(
            "tools/call",
            json!({"name": "Bash", "arguments": approved_args}),
        )
        .await;
    assert_eq!(replay["result"]["isError"], json!(true));
    assert_eq!(replay["result"]["untrusted"], json!(true));
    assert_eq!(
        replay["result"]["structuredContent"]["code"],
        json!("PREVIEW_TOKEN_REPLAYED")
    );

    let output = mcp.close_and_wait().await;
    assert_eq!(
        output.status.code(),
        Some(0),
        "mcp stderr={}",
        String::from_utf8_lossy(&output.stderr)
    );
}

#[test]
fn claude_adapter_generates_zero_key_spec_and_parses_stream_json() {
    let adapter = ClaudeCodeAdapter::new();
    assert_eq!(adapter.kind(), BackendKind::ClaudeCode);
    let temp = TempDir::new("claude-adapter");
    let home = temp.path().join("claude-home");
    let request = AdapterLaunchRequest::new(
        "inspect the repository",
        43210,
        "oneshot-token-claude",
        "/opt/abel/bin/abel-hostd",
        "/run/user/1000/abel/broker.sock",
    )
    .with_ephemeral_home(&home);
    let spec = adapter.build_launch_spec(&request).expect("claude spec");
    assert_eq!(spec.backend, BackendKind::ClaudeCode);
    assert_eq!(spec.program, "claude");
    let settings_path = home.join(".claude/settings.json");
    assert_eq!(
        spec.args,
        vec![
            "-p".to_string(),
            "inspect the repository".to_string(),
            "--output-format".to_string(),
            "stream-json".to_string(),
            "--verbose".to_string(),
            "--settings".to_string(),
            settings_path.to_string_lossy().into_owned(),
            "--include-hook-events".to_string(),
        ]
    );

    let env: HashMap<String, String> = spec.env.iter().cloned().collect();
    assert_eq!(spec.env.len(), 2, "zero-key env must only inject proxy URL + one-shot token");
    assert_eq!(
        env.get("ANTHROPIC_BASE_URL").map(String::as_str),
        Some("http://127.0.0.1:43210/proxy/anthropic")
    );
    assert_eq!(
        env.get("ANTHROPIC_API_KEY").map(String::as_str),
        Some("oneshot-token-claude")
    );
    assert!(!env.keys().any(|key| key.contains("OPENAI") || key.contains("AUTH_TOKEN")));
    assert!(!spec.env.iter().any(|(_, value)| value.contains("sk-")));

    assert_eq!(spec.artifacts.len(), 1);
    let artifact = &spec.artifacts[0];
    assert_eq!(artifact.path_relative_to_home_or_cfg, ".claude/settings.json");
    assert!(artifact.read_only);
    let settings: Value =
        serde_json::from_str(&artifact.content).expect("settings JSON must be valid");
    let matcher = settings["hooks"]["PreToolUse"][0]["matcher"]
        .as_str()
        .expect("matcher string");
    for tool in ["Bash", "Write", "Edit", "MultiEdit", "NotebookEdit", "WebFetch"] {
        assert!(
            matcher.split('|').any(|entry| entry == tool),
            "matcher missing {tool}"
        );
    }
    let hook = &settings["hooks"]["PreToolUse"][0]["hooks"][0];
    assert_eq!(hook["type"], json!("command"));
    assert_eq!(
        hook["command"],
        json!("/opt/abel/bin/abel-hostd __hook-gate --broker /run/user/1000/abel/broker.sock")
    );

    let started = adapter.parse_event_line(
        r#"{"type":"system","subtype":"init","session_id":"sess-claude-1"}"#,
    );
    assert!(matches!(
        started,
        AdapterEvent::SessionStarted { session_id } if session_id == "sess-claude-1"
    ));
    let text = adapter.parse_event_line(
        r#"{"type":"assistant","message":{"content":[{"type":"text","text":"hello"}]}}"#,
    );
    assert!(matches!(
        text,
        AdapterEvent::AssistantDelta { text } if text == "hello"
    ));
    let delta = adapter.parse_event_line(
        r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":" world"}}}"#,
    );
    assert!(matches!(
        delta,
        AdapterEvent::AssistantDelta { text } if text == " world"
    ));
    let tool_call = adapter.parse_event_line(
        r#"{"type":"assistant","message":{"content":[{"type":"tool_use","id":"toolu_1","name":"Bash","input":{"command":"ls"}}]}}"#,
    );
    assert!(matches!(
        tool_call,
        AdapterEvent::ToolCallProposed { tool_name, call_id, args }
            if tool_name == "Bash"
                && call_id.as_deref() == Some("toolu_1")
                && args["command"] == json!("ls")
    ));
    let tool_result = adapter.parse_event_line(
        r#"{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"ok","is_error":false}]}}"#,
    );
    assert!(matches!(
        tool_result,
        AdapterEvent::ToolCallResult { call_id, is_error, result, .. }
            if call_id.as_deref() == Some("toolu_1")
                && !is_error
                && result == json!("ok")
    ));
    let completed = adapter.parse_event_line(
        r#"{"type":"result","session_id":"sess-claude-1","is_error":false,"result":"done","usage":{"input_tokens":12,"output_tokens":3,"cache_read_input_tokens":4}}"#,
    );
    assert!(matches!(
        completed,
        AdapterEvent::Completed { session_id, result, usage }
            if session_id.as_deref() == Some("sess-claude-1")
                && result.as_deref() == Some("done")
                && usage.as_ref().map(|u| (u.input_tokens, u.output_tokens, u.cache_read_tokens))
                    == Some((12, 3, 4))
    ));
    let ignored = adapter.parse_event_line(
        r#"{"type":"system","subtype":"hook_started","hook_name":"PreToolUse"}"#,
    );
    assert_eq!(ignored, AdapterEvent::RawIgnored);
    let malformed = adapter.parse_event_line("{not json");
    assert!(matches!(malformed, AdapterEvent::Error { .. }));
}

#[test]
fn codex_adapter_generates_sandboxed_mcp_config_and_parses_jsonl() {
    let adapter = CodexAdapter::new();
    assert_eq!(adapter.kind(), BackendKind::Codex);
    let temp = TempDir::new("codex-adapter");
    let codex_home = temp.path().join("codex-home");
    let request = AdapterLaunchRequest::new(
        "fix the failing test",
        43211,
        "oneshot-token-codex",
        "/opt/abel/bin/abel-hostd",
        "/run/user/1000/abel/broker.sock",
    )
    .with_ephemeral_home(&codex_home);
    let spec = adapter.build_launch_spec(&request).expect("codex spec");
    assert_eq!(spec.backend, BackendKind::Codex);
    assert_eq!(spec.program, "codex");
    assert_eq!(
        spec.args,
        vec![
            "exec".to_string(),
            "--json".to_string(),
            "fix the failing test".to_string()
        ]
    );

    let env: HashMap<String, String> = spec.env.iter().cloned().collect();
    assert_eq!(spec.env.len(), 3, "codex env must only inject proxy URL, one-shot token, CODEX_HOME");
    assert_eq!(
        env.get("OPENAI_BASE_URL").map(String::as_str),
        Some("http://127.0.0.1:43211/proxy/openai")
    );
    assert_eq!(
        env.get("OPENAI_API_KEY").map(String::as_str),
        Some("oneshot-token-codex")
    );
    assert_eq!(
        env.get("CODEX_HOME").map(String::as_str),
        Some(codex_home.to_string_lossy().as_ref())
    );
    assert!(!env.keys().any(|key| key.contains("ANTHROPIC")));
    assert!(!spec.env.iter().any(|(_, value)| value.contains("sk-")));

    assert_eq!(spec.artifacts.len(), 1);
    let artifact = &spec.artifacts[0];
    assert_eq!(artifact.path_relative_to_home_or_cfg, "config.toml");
    assert!(artifact.read_only);
    assert!(artifact.content.contains("approval_policy = \"never\""));
    assert!(artifact.content.contains("sandbox_mode = \"read-only\""));
    assert!(artifact.content.contains("[mcp_servers.abel_broker]"));
    assert!(artifact
        .content
        .contains("command = \"/opt/abel/bin/abel-hostd\""));
    assert!(artifact.content.contains(
        "args = [\"__mcp-broker-stdio\", \"--broker\", \"/run/user/1000/abel/broker.sock\"]"
    ));

    let started = adapter.parse_event_line(r#"{"type":"thread.started","thread_id":"thr-1"}"#);
    assert!(matches!(
        started,
        AdapterEvent::SessionStarted { session_id } if session_id == "thr-1"
    ));
    let proposed = adapter.parse_event_line(
        r#"{"type":"item.started","item":{"id":"cmd-1","type":"command_execution","command":"echo hi","status":"in_progress"}}"#,
    );
    assert!(matches!(
        proposed,
        AdapterEvent::ToolCallProposed { tool_name, call_id, args }
            if tool_name == "command_execution"
                && call_id.as_deref() == Some("cmd-1")
                && args["command"] == json!("echo hi")
    ));
    let result = adapter.parse_event_line(
        r#"{"type":"item.completed","item":{"id":"cmd-1","type":"command_execution","command":"echo hi","aggregated_output":"hi\n","exit_code":0,"status":"completed"}}"#,
    );
    assert!(matches!(
        result,
        AdapterEvent::ToolCallResult { call_id, is_error, result, .. }
            if call_id.as_deref() == Some("cmd-1")
                && !is_error
                && result["exit_code"] == json!(0)
    ));
    let mcp_proposed = adapter.parse_event_line(
        r#"{"type":"item.started","item":{"id":"mcp-1","type":"mcp_tool_call","server":"abel","tool":"Bash","arguments":{"command":"pwd"}}}"#,
    );
    assert!(matches!(
        mcp_proposed,
        AdapterEvent::ToolCallProposed { tool_name, args, .. }
            if tool_name == "Bash" && args["command"] == json!("pwd")
    ));
    let mcp_result = adapter.parse_event_line(
        r#"{"type":"item.completed","item":{"id":"mcp-1","type":"mcp_tool_call","server":"abel","tool":"Bash","result":{"untrusted":true,"ok":true}}}"#,
    );
    assert!(matches!(
        mcp_result,
        AdapterEvent::ToolCallResult { tool_name, result, is_error, .. }
            if tool_name.as_deref() == Some("Bash")
                && !is_error
                && result["untrusted"] == json!(true)
    ));
    let message = adapter.parse_event_line(
        r#"{"type":"item.completed","item":{"id":"msg-1","type":"agent_message","text":"all done"}}"#,
    );
    assert!(matches!(
        message,
        AdapterEvent::AssistantDelta { text } if text == "all done"
    ));
    let completed = adapter.parse_event_line(
        r#"{"type":"turn.completed","thread_id":"thr-1","usage":{"input_tokens":10,"output_tokens":5,"input_tokens_details":{"cached_tokens":2},"output_tokens_details":{"reasoning_tokens":1}}}"#,
    );
    assert!(matches!(
        completed,
        AdapterEvent::Completed { usage, .. }
            if usage.as_ref().map(|u| (u.input_tokens, u.output_tokens, u.cache_read_tokens, u.reasoning_tokens))
                == Some((10, 5, 2, 1))
    ));
    let malformed = adapter.parse_event_line("not-json");
    assert!(matches!(malformed, AdapterEvent::Error { .. }));
}

#[test]
fn dsh_adapter_stub_is_unsupported() {
    let adapter = DshAdapter::new();
    assert_eq!(adapter.kind(), BackendKind::Dsh);
    let request = AdapterLaunchRequest::new(
        "hello",
        12345,
        "oneshot-token-dsh",
        "/opt/abel/bin/abel-hostd",
        "/tmp/broker.sock",
    );
    let error = adapter
        .build_launch_spec(&request)
        .expect_err("dsh must fail closed");
    assert_eq!(error, AdapterError::UnsupportedBackend("dsh"));
    assert_eq!(error.to_string(), "unsupported backend: dsh");
}
