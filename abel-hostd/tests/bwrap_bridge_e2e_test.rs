#![cfg(feature = "agent-sandbox")]

//! Offline coverage for the real bwrap UDS↔HTTP bridge and ephemeral token
//! delivery:
//! - `BwrapSpec::into_bridge_wrapped_command` produces a concrete loopback
//!   `__uds-http-bridge-exec` command targeting `/run/abel/proxy.sock` and
//!   rejects port 1 / port 0 / non-loopback listen addresses fail-closed;
//! - the hidden bridge exec subcommand relays HTTP to the mounted UDS and
//!   refuses to spawn the agent when the proxy socket is missing;
//! - `BwrapAgentLauncher` runs the CLI behind the real bridge inside bwrap,
//!   delivers only the ephemeral proxy session token, and strips real API keys;
//! - an unavailable proxy socket makes the launch fail closed.

use std::ffi::OsString;
use std::fs;
use std::io::{Read, Write};
use std::os::unix::net::UnixListener;
use std::path::{Path, PathBuf};
use std::process::Command as StdCommand;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use abel_hostd::adapter::claude_code::ClaudeCodeAdapter;
use abel_hostd::adapter::codex::CodexAdapter;
use abel_hostd::adapter::{
    AdapterEvent, AdapterLaunchRequest, AdapterLaunchSpec, BackendAdapter, BackendKind,
};
use abel_hostd::agent_runner::{
    AgentLaunchContext, AgentLauncher, BwrapAgentLauncher, EventSink,
};
use abel_hostd::sandbox::bwrap::{
    loopback_bridge_listen_addr, probe_bwrap, BwrapSpec, SANDBOX_BRIDGE_BINARY,
    SANDBOX_BRIDGE_EXEC_SUBCOMMAND, SANDBOX_PROXY_SOCKET,
};
use abel_hostd::sandbox::worktree::SessionWorktree;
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
            "abel-hostd-bridge-e2e-{label}-{}-{nonce}-{count}",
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
    let output = StdCommand::new("git")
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

fn init_repo_and_worktree(tree: &TempDir, tag: &str) -> SessionWorktree {
    let repo = tree.path().join("repo");
    fs::create_dir_all(&repo).unwrap();
    run_git(&repo, &["init", "-q"]);
    fs::write(repo.join("README.md"), "initial\n").unwrap();
    run_git(&repo, &["add", "README.md"]);
    run_git(&repo, &["commit", "-q", "-m", "init"]);
    let worktree_path = tree.path().join(format!("worktree-{tag}"));
    SessionWorktree::create(&repo, &worktree_path, tag).expect("create worktree")
}

fn allocate_test_port() -> u16 {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind ephemeral port");
    let port = listener.local_addr().unwrap().port();
    drop(listener);
    assert_ne!(port, 0);
    assert_ne!(port, 1);
    port
}

fn require_bwrap_or_skip() -> bool {
    match probe_bwrap() {
        Ok(_) => true,
        Err(err) => {
            if std::env::var("ABEL_REQUIRE_BWRAP_TESTS").ok().as_deref() == Some("1") {
                panic!("bwrap probe failed with ABEL_REQUIRE_BWRAP_TESTS=1: {err}");
            }
            eprintln!("skipping live bwrap bridge test (set ABEL_REQUIRE_BWRAP_TESTS=1 to require): {err}");
            false
        }
    }
}

#[test]
fn bridge_wrapped_spec_targets_mounted_proxy_sock_with_concrete_loopback_port() {
    let host_bin = PathBuf::from(env!("CARGO_BIN_EXE_abel-hostd"));
    let spec = BwrapSpec::new(
        PathBuf::from("/tmp/worktree"),
        PathBuf::from("/tmp/git-common"),
        PathBuf::from("/tmp/state"),
        PathBuf::from("/tmp/proxy.sock"),
        PathBuf::from("/tmp/broker.sock"),
        PathBuf::from("/usr/bin/python3"),
    )
    .with_args(vec![OsString::from("-c"), OsString::from("print('hi')")]);

    let wrapped = spec
        .clone()
        .into_bridge_wrapped_command(&host_bin, "127.0.0.1:43210")
        .expect("wrap bridge command");
    assert_eq!(wrapped.command, PathBuf::from(SANDBOX_BRIDGE_BINARY));
    let args: Vec<String> = wrapped
        .args
        .iter()
        .map(|arg| arg.to_string_lossy().into_owned())
        .collect();
    assert_eq!(
        args,
        vec![
            SANDBOX_BRIDGE_EXEC_SUBCOMMAND.to_string(),
            "--uds".to_string(),
            SANDBOX_PROXY_SOCKET.to_string(),
            "--listen".to_string(),
            "127.0.0.1:43210".to_string(),
            "--".to_string(),
            "/usr/bin/python3".to_string(),
            "-c".to_string(),
            "print('hi')".to_string(),
        ]
    );
    let canonical_host = fs::canonicalize(&host_bin).unwrap();
    assert!(wrapped
        .extra_ro_binds
        .contains(&(canonical_host, PathBuf::from(SANDBOX_BRIDGE_BINARY))));

    // Never port 1 / port 0 / non-loopback / malformed listen addresses.
    for bad in [
        "127.0.0.1:1",
        "127.0.0.1:0",
        "0.0.0.0:43210",
        "192.168.1.10:43210",
        "[::]:43210",
        "not-an-addr",
    ] {
        assert!(
            spec.clone()
                .into_bridge_wrapped_command(&host_bin, bad)
                .is_err(),
            "listen address {bad} must be rejected"
        );
    }
    assert!(loopback_bridge_listen_addr(1).is_err());
    assert!(loopback_bridge_listen_addr(0).is_err());
    assert_eq!(loopback_bridge_listen_addr(43210).unwrap(), "127.0.0.1:43210");

    // Missing host binary fails closed during bridge validation.
    let missing = PathBuf::from("/nonexistent/abel-hostd-binary");
    assert!(spec
        .clone()
        .into_bridge_wrapped_command(&missing, "127.0.0.1:43210")
        .is_err());
}

#[test]
fn adapter_launch_specs_reject_placeholder_bridge_ports() {
    for adapter in [
        Box::new(ClaudeCodeAdapter::new()) as Box<dyn BackendAdapter>,
        Box::new(CodexAdapter::new()),
    ] {
        for bad_port in [0u16, 1u16] {
            let request = AdapterLaunchRequest::new(
                "hello",
                bad_port,
                "abel-sess-deadbeef",
                "/opt/abel/abel-hostd",
                "/tmp/broker.sock",
            );
            let error = adapter
                .build_launch_spec(&request)
                .expect_err("placeholder bridge port must be rejected");
            assert_eq!(error.code(), "ADAPTER_INVALID_ARGUMENT");
        }
    }
}

#[test]
fn bridge_exec_subcommand_relays_http_to_unix_socket() {
    let temp = TempDir::new("direct");
    let socket_path = temp.path().join("proxy.sock");
    let listener = UnixListener::bind(&socket_path).expect("bind mock proxy UDS");
    let server = std::thread::spawn(move || {
        let (mut stream, _) = listener.accept().expect("accept bridge connection");
        let _ = stream.set_read_timeout(Some(Duration::from_secs(3)));
        let mut buf = [0u8; 2048];
        let _ = stream.read(&mut buf);
        stream
            .write_all(
                b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 16\r\nConnection: close\r\n\r\nBRIDGE_DIRECT_OK",
            )
            .expect("write mock response");
    });
    let port = allocate_test_port();
    let listen = format!("127.0.0.1:{port}");
    let script = r#"
import sys, urllib.request
data = urllib.request.urlopen(sys.argv[1], timeout=5).read().decode()
print("GOT=" + data)
"#;
    let output = StdCommand::new(env!("CARGO_BIN_EXE_abel-hostd"))
        .env_clear()
        .env("PATH", "/usr/local/bin:/usr/bin:/bin")
        .args([
            SANDBOX_BRIDGE_EXEC_SUBCOMMAND,
            "--uds",
            socket_path.to_str().unwrap(),
            "--listen",
            &listen,
            "--",
            "/usr/bin/python3",
            "-c",
            script,
            &format!("http://{listen}/ping"),
        ])
        .output()
        .expect("run bridge exec");
    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        output.status.success(),
        "bridge exec failed: status={:?} stdout={stdout} stderr={stderr}",
        output.status
    );
    assert!(stdout.contains("GOT=BRIDGE_DIRECT_OK"), "stdout={stdout}");
    assert!(stderr.contains("LISTENING=127.0.0.1:"), "stderr={stderr}");
    server.join().expect("mock proxy thread");
}

#[test]
fn bridge_exec_fails_closed_when_proxy_socket_is_missing_or_not_a_socket() {
    let temp = TempDir::new("failclosed");
    let missing = temp.path().join("missing.sock");
    let not_a_socket = temp.path().join("regular.file");
    fs::write(&not_a_socket, b"not a socket").unwrap();
    let port = allocate_test_port();
    let listen = format!("127.0.0.1:{port}");

    for uds_path in [&missing, &not_a_socket] {
        let output = StdCommand::new(env!("CARGO_BIN_EXE_abel-hostd"))
            .args([
                SANDBOX_BRIDGE_EXEC_SUBCOMMAND,
                "--uds",
                uds_path.to_str().unwrap(),
                "--listen",
                &listen,
                "--",
                "/bin/echo",
                "SHOULD_NOT_RUN",
            ])
            .output()
            .expect("run bridge exec");
        let stdout = String::from_utf8_lossy(&output.stdout);
        assert!(
            !output.status.success(),
            "bridge exec must fail closed for {}",
            uds_path.display()
        );
        assert!(
            !stdout.contains("SHOULD_NOT_RUN"),
            "wrapped command must not run when proxy socket is unavailable: {stdout}"
        );
    }

    // The CLI parser also rejects placeholder port 1 before doing anything.
    let parsed_bad = StdCommand::new(env!("CARGO_BIN_EXE_abel-hostd"))
        .args([
            SANDBOX_BRIDGE_EXEC_SUBCOMMAND,
            "--uds",
            missing.to_str().unwrap(),
            "--listen",
            "127.0.0.1:1",
            "--",
            "/bin/echo",
            "SHOULD_NOT_RUN",
        ])
        .output()
        .expect("run bridge exec with port 1");
    assert!(!parsed_bad.status.success());
    assert!(!String::from_utf8_lossy(&parsed_bad.stdout).contains("SHOULD_NOT_RUN"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn bwrap_launcher_uses_real_bridge_and_delivers_only_ephemeral_token() {
    if !require_bwrap_or_skip() {
        return;
    }
    let temp = TempDir::new("launcher");
    let worktree = init_repo_and_worktree(&temp, "bridge-e2e");
    let state_dir = temp.path().join("state");
    fs::create_dir_all(&state_dir).unwrap();
    let runtime_dir = temp.path().join("agent-runs").join("run-bridge");
    let ephemeral_home = runtime_dir.join("home");
    let proxy_uds_path = runtime_dir.join("proxy.sock");
    let broker_uds_path = runtime_dir.join("broker.sock");

    let bridge_port = allocate_test_port();
    let base_url = format!("http://127.0.0.1:{bridge_port}/proxy/anthropic");
    let session_token = format!("abel-sess-{}", "ab".repeat(24));
    let real_anthropic_key = "sk-ant-api03-REALKEYMUSTNEVERLEAK";
    let spec = AdapterLaunchSpec {
        backend: BackendKind::ClaudeCode,
        program: "/usr/bin/python3".to_string(),
        args: vec![
            "-c".to_string(),
            r#"
import json, os, sys, urllib.error, urllib.request
expected_token, expected_base = sys.argv[1], sys.argv[2]
base = os.environ.get("ANTHROPIC_BASE_URL", "")
token = os.environ.get("ANTHROPIC_API_KEY", "")
if base != expected_base:
    raise SystemExit("bad ANTHROPIC_BASE_URL: " + base)
if token != expected_token:
    raise SystemExit("ephemeral token was not delivered verbatim")
if not token.startswith(("abel-sess-", "abel_sess_")):
    raise SystemExit("token prefix is not ephemeral")
for leaked in ("OPENAI_API_KEY", "AWS_SECRET_ACCESS_KEY", "MY_TOKEN"):
    if leaked in os.environ:
        raise SystemExit("secret leaked into sandbox: " + leaked)
if os.environ.get("HOME") != "/home/abel-sandbox":
    raise SystemExit("unexpected HOME")
status = None
body = ""
try:
    urllib.request.urlopen(base + "/v1/messages", timeout=5)
except urllib.error.HTTPError as error:
    status = error.code
    body = error.read().decode("utf-8", "replace")
except Exception as error:
    print(json.dumps({"type": "result", "subtype": "success", "result": "BRIDGE_FAILED " + repr(error), "session_id": "sess-bridge"}))
    raise SystemExit(0)
if status == 503 and "ABEL_PROXY_UNAVAILABLE" in body:
    result = "BRIDGE_OK"
else:
    result = "BRIDGE_BAD status=%s body=%s" % (status, body[:200])
print(json.dumps({"type": "result", "subtype": "success", "result": result, "session_id": "sess-bridge"}))
"#
            .to_string(),
            session_token.clone(),
            base_url.clone(),
        ],
        env: vec![
            ("ANTHROPIC_BASE_URL".to_string(), base_url.clone()),
            ("ANTHROPIC_API_KEY".to_string(), session_token.clone()),
            // Zero-key contract: these must all be stripped before reaching bwrap.
            ("OPENAI_API_KEY".to_string(), "sk-proj-REALKEYMUSTNEVERLEAK".to_string()),
            ("AWS_SECRET_ACCESS_KEY".to_string(), "aws-secret-must-not-leak".to_string()),
            ("MY_TOKEN".to_string(), "abel-sess-not-a-proxy-key".to_string()),
            ("ANTHROPIC_AUTH_TOKEN".to_string(), "bearer-must-not-leak".to_string()),
        ],
        artifacts: Vec::new(),
    };

    let events: Arc<Mutex<Vec<AdapterEvent>>> = Arc::new(Mutex::new(Vec::new()));
    let events_sink = events.clone();
    let on_event: EventSink = Arc::new(move |event| {
        events_sink.lock().unwrap().push(event);
    });
    let launcher = BwrapAgentLauncher::new()
        .with_hostd_binary(PathBuf::from(env!("CARGO_BIN_EXE_abel-hostd")));
    let ctx = AgentLaunchContext {
        run_id: "run-bridge".to_string(),
        session_id: "sess-bridge".to_string(),
        backend: BackendKind::ClaudeCode,
        worktree,
        state_dir,
        launch_spec: spec,
        session_token: session_token.clone(),
        token_budget_limit: 10_000,
        timeout_secs: 60,
        ephemeral_home,
        proxy_uds_path,
        broker_uds_path,
        bridge_port,
    };
    let (_stop_tx, stop_rx) = watch::channel(None);
    let outcome = launcher
        .launch(ctx, stop_rx, on_event)
        .await
        .expect("launcher bridge run");
    let recorded = events.lock().unwrap().clone();
    assert!(
        outcome.exit_code == Some(0) && outcome.stop_reason.is_none(),
        "bridge run failed: {outcome:?} events={recorded:?}"
    );
    let completed_result = recorded.iter().find_map(|event| match event {
        AdapterEvent::Completed { result, .. } => result.clone(),
        _ => None,
    });
    assert_eq!(
        completed_result.as_deref(),
        Some("BRIDGE_OK"),
        "sandbox CLI did not reach proxy UDS through the real bridge: {recorded:?}"
    );
    // The real provider key must never appear anywhere in observed events.
    let serialized = serde_json::to_string(&recorded).unwrap_or_default();
    assert!(!serialized.contains(real_anthropic_key));
    assert!(!serialized.contains("REALKEYMUSTNEVERLEAK"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn bwrap_launcher_fails_closed_when_proxy_socket_is_unavailable() {
    if !require_bwrap_or_skip() {
        return;
    }
    let temp = TempDir::new("unavailable");
    let worktree = init_repo_and_worktree(&temp, "proxy-unavailable");
    let state_dir = temp.path().join("state");
    fs::create_dir_all(&state_dir).unwrap();
    let runtime_dir = temp.path().join("agent-runs").join("run-unavailable");
    let ephemeral_home = runtime_dir.join("home");
    let proxy_uds_path = runtime_dir.join("proxy.sock");
    let broker_uds_path = runtime_dir.join("broker.sock");
    fs::create_dir_all(runtime_dir.join("proxy.sock")).unwrap();

    let bridge_port = allocate_test_port();
    let base_url = format!("http://127.0.0.1:{bridge_port}/proxy/anthropic");
    let session_token = format!("abel-sess-{}", "cd".repeat(24));
    let spec = AdapterLaunchSpec {
        backend: BackendKind::ClaudeCode,
        program: "/usr/bin/python3".to_string(),
        args: vec!["-c".to_string(), "print('SHOULD_NOT_RUN')".to_string()],
        env: vec![
            ("ANTHROPIC_BASE_URL".to_string(), base_url),
            ("ANTHROPIC_API_KEY".to_string(), session_token.clone()),
        ],
        artifacts: Vec::new(),
    };
    let on_event: EventSink = Arc::new(|_event| {});
    let launcher = BwrapAgentLauncher::new()
        .with_hostd_binary(PathBuf::from(env!("CARGO_BIN_EXE_abel-hostd")));
    let ctx = AgentLaunchContext {
        run_id: "run-unavailable".to_string(),
        session_id: "sess-unavailable".to_string(),
        backend: BackendKind::ClaudeCode,
        worktree,
        state_dir,
        launch_spec: spec,
        session_token,
        token_budget_limit: 10_000,
        timeout_secs: 30,
        ephemeral_home,
        proxy_uds_path,
        broker_uds_path,
        bridge_port,
    };
    let (_stop_tx, stop_rx) = watch::channel(None);
    let result = launcher.launch(ctx, stop_rx, on_event).await;
    let error = result.expect_err("unavailable proxy socket must fail closed");
    assert_eq!(error.code(), "AGENT_INTERNAL_ERROR", "message={}", error.message());
    assert!(error.message().contains("runtime socket"), "message={}", error.message());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn bwrap_launcher_rejects_non_ephemeral_session_token_before_spawn() {
    if !require_bwrap_or_skip() {
        return;
    }
    let temp = TempDir::new("badtoken");
    let worktree = init_repo_and_worktree(&temp, "bad-token");
    let state_dir = temp.path().join("state");
    fs::create_dir_all(&state_dir).unwrap();
    let runtime_dir = temp.path().join("agent-runs").join("run-bad-token");
    let bridge_port = allocate_test_port();
    let spec = AdapterLaunchSpec {
        backend: BackendKind::ClaudeCode,
        program: "/usr/bin/python3".to_string(),
        args: vec!["-c".to_string(), "print('SHOULD_NOT_RUN')".to_string()],
        env: vec![
            (
                "ANTHROPIC_BASE_URL".to_string(),
                format!("http://127.0.0.1:{bridge_port}/proxy/anthropic"),
            ),
            (
                "ANTHROPIC_API_KEY".to_string(),
                "sk-ant-api03-realkey".to_string(),
            ),
        ],
        artifacts: Vec::new(),
    };
    let on_event: EventSink = Arc::new(|_event| {});
    let launcher = BwrapAgentLauncher::new()
        .with_hostd_binary(PathBuf::from(env!("CARGO_BIN_EXE_abel-hostd")));
    let ctx = AgentLaunchContext {
        run_id: "run-bad-token".to_string(),
        session_id: "sess-bad-token".to_string(),
        backend: BackendKind::ClaudeCode,
        worktree,
        state_dir,
        launch_spec: spec,
        session_token: "sk-ant-api03-realkey".to_string(),
        token_budget_limit: 10_000,
        timeout_secs: 30,
        ephemeral_home: runtime_dir.join("home"),
        proxy_uds_path: runtime_dir.join("proxy.sock"),
        broker_uds_path: runtime_dir.join("broker.sock"),
        bridge_port,
    };
    let (_stop_tx, stop_rx) = watch::channel(None);
    let result = launcher.launch(ctx, stop_rx, on_event).await;
    let error = result.expect_err("non-ephemeral token must be rejected");
    assert_eq!(error.code(), "AGENT_DENIED", "message={}", error.message());
}