#![cfg(feature = "agent-sandbox")]

use std::fs;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixListener;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Arc, Barrier};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use abel_hostd::proxy::ledger::{BlockedRequest, Ledger};
use abel_hostd::sandbox::approval_ledger::{
    compute_intent_hash, ApprovalLedger, PendingApproval, UNCERTAIN_NEEDS_RECONCILE,
};
use abel_hostd::sandbox::bwrap::{
    bwrap_command, parse_bridge_listening_addr, probe_bwrap, BwrapSpec, SANDBOX_BRIDGE_BINARY,
};
use abel_hostd::sandbox::readback::capture_readback_evidence;
use abel_hostd::sandbox::worktree::{verify_workspace_rev, SessionWorktree};
use abel_hostd::sandbox::{SandboxError, SandboxRuntimePaths};
use sha2::{Digest, Sha256};

struct TempTree {
    root: PathBuf,
}

impl TempTree {
    fn new(tag: &str) -> Self {
        let base = if Path::new("/var/tmp").is_dir() {
            PathBuf::from("/var/tmp")
        } else {
            std::env::temp_dir()
        };
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let root = base.join(format!(
            "abel-m2a-{}-{}-{}",
            tag,
            std::process::id(),
            nanos
        ));
        fs::create_dir_all(&root).expect("create temp root");
        Self { root }
    }
}

impl Drop for TempTree {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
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
    fs::create_dir_all(&repo).unwrap();
    run_git(&repo, &["init", "-q"]);
    fs::write(repo.join("README.md"), "initial\n").unwrap();
    run_git(&repo, &["add", "README.md"]);
    run_git(&repo, &["commit", "-q", "-m", "init"]);
    repo
}

fn create_worktree(tree: &TempTree, tag: &str) -> SessionWorktree {
    let repo = init_repo(&tree.root);
    let worktree = tree.root.join(format!("worktree-{tag}"));
    SessionWorktree::create(&repo, &worktree, tag).expect("create worktree")
}

fn make_runtime(tree: &TempTree) -> (SandboxRuntimePaths, UnixListener, UnixListener) {
    let root = tree.root.join("runtime-abel");
    fs::create_dir_all(&root).unwrap();
    fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
    let paths = SandboxRuntimePaths {
        root: root.clone(),
        proxy_socket: root.join("proxy.sock"),
        broker_socket: root.join("broker.sock"),
    };
    let proxy = UnixListener::bind(&paths.proxy_socket).unwrap();
    let broker = UnixListener::bind(&paths.broker_socket).unwrap();
    fs::set_permissions(&paths.proxy_socket, fs::Permissions::from_mode(0o600)).unwrap();
    fs::set_permissions(&paths.broker_socket, fs::Permissions::from_mode(0o600)).unwrap();
    (paths, proxy, broker)
}

fn state_dir(tree: &TempTree) -> PathBuf {
    let dir = tree.root.join("state");
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn pending_for(
    approval_id: &str,
    workspace_base_rev: &str,
    created_ms: i64,
    expires_at_ms: i64,
) -> PendingApproval {
    let session_id = "sess-m2a";
    let tool_name = "shell.exec";
    let args_json = r#"{"cmd":"echo ok"}"#;
    let egress = "local_only";
    PendingApproval {
        approval_id: approval_id.to_string(),
        session_id: session_id.to_string(),
        backend_kind: "local".to_string(),
        tool_name: tool_name.to_string(),
        normalized_args_json: args_json.to_string(),
        workspace_base_rev: workspace_base_rev.to_string(),
        data_egress_scope: egress.to_string(),
        intent_hash: compute_intent_hash(
            session_id,
            tool_name,
            args_json,
            workspace_base_rev,
            egress,
        ),
        nonce: format!("nonce-{approval_id}"),
        expires_at_ms,
        created_ms,
    }
}

fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(64);
    for byte in digest {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

fn require_bwrap_or_skip() -> bool {
    match probe_bwrap() {
        Ok(_) => true,
        Err(err) => {
            if std::env::var("ABEL_REQUIRE_BWRAP_TESTS").ok().as_deref() == Some("1") {
                panic!("bwrap probe failed with ABEL_REQUIRE_BWRAP_TESTS=1: {err}");
            }
            eprintln!("skipping live bwrap sandbox test (set ABEL_REQUIRE_BWRAP_TESTS=1 to require): {err}");
            false
        }
    }
}

#[test]
fn bwrap_net_isolation_and_uds_bridge_reach_mock_proxy() {
    if !require_bwrap_or_skip() {
        return;
    }
    let tree = TempTree::new("bridge");
    let worktree = create_worktree(&tree, "bridge");
    let (runtime, proxy_listener, _broker_listener) = make_runtime(&tree);
    let state = state_dir(&tree);

    let host_listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let host_port = host_listener.local_addr().unwrap().port();

    let mock_proxy = thread::spawn(move || {
        let (mut stream, _) = proxy_listener.accept().expect("accept mock proxy");
        let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
        let mut buf = [0u8; 2048];
        let _ = stream.read(&mut buf);
        stream
            .write_all(
                b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK",
            )
            .expect("write mock response");
    });

    let host_bin = PathBuf::from(env!("CARGO_BIN_EXE_abel-hostd"));
    let script = r#"
set -eu
/run/abel/abel-hostd __uds-http-bridge --uds /run/abel/proxy.sock --listen 127.0.0.1:0 > /tmp/bridge.out 2>/tmp/bridge.err &
BPID=$!
ADDR=""
i=0
while [ "$i" -lt 100 ]; do
  if [ -s /tmp/bridge.out ]; then
    ADDR=$(sed -n 's/^LISTENING=//p' /tmp/bridge.out | head -n 1)
    if [ -n "$ADDR" ]; then break; fi
  fi
  i=$((i + 1))
  sleep 0.05
done
if [ -z "$ADDR" ]; then
  echo BRIDGE_START_FAIL
  cat /tmp/bridge.err || true
  kill "$BPID" 2>/dev/null || true
  exit 40
fi
python3 - "__HOST_PORT__" <<'PY'
import socket
import sys
port = int(sys.argv[1])
sock = socket.socket()
sock.settimeout(1.0)
try:
    sock.connect(("127.0.0.1", port))
except OSError:
    print("HOST_TCP_BLOCKED")
else:
    print("HOST_TCP_REACHABLE")
    sys.exit(41)
PY
RESP=$(curl --silent --show-error --max-time 3 "http://$ADDR/ping")
if [ "$RESP" != "OK" ]; then
  echo "BAD_RESP=$RESP"
  cat /tmp/bridge.err || true
  kill "$BPID" 2>/dev/null || true
  exit 42
fi
echo SANDBOX_UDS_BRIDGE_OK
kill "$BPID" 2>/dev/null || true
wait "$BPID" 2>/dev/null || true
"#
    .replace("__HOST_PORT__", &host_port.to_string());

    let spec = BwrapSpec::new(
        &worktree.worktree_path,
        &worktree.git_common_dir,
        &state,
        &runtime.proxy_socket,
        &runtime.broker_socket,
        PathBuf::from("/bin/sh"),
    )
    .with_args(vec!["-c".into(), script.into()])
    .with_ro_bind(&host_bin, PathBuf::from(SANDBOX_BRIDGE_BINARY));

    // Helper command construction and LISTENING parser contract.
    let bridge_spec = spec
        .clone()
        .into_bridge_command(&host_bin, "127.0.0.1:0")
        .unwrap();
    let bridge_args = bwrap_command(&bridge_spec).unwrap();
    let joined = bridge_args
        .get_args()
        .map(|arg| arg.to_string_lossy().into_owned())
        .collect::<Vec<_>>()
        .join(" ");
    assert!(joined.contains("__uds-http-bridge --uds /run/abel/proxy.sock --listen 127.0.0.1:0"));
    assert_eq!(
        parse_bridge_listening_addr("LISTENING=127.0.0.1:43210"),
        Some("127.0.0.1:43210".parse::<SocketAddr>().unwrap())
    );
    assert!(parse_bridge_listening_addr("LISTENING=0.0.0.0:43210").is_none());

    let output = bwrap_command(&spec).unwrap().output().unwrap();
    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        output.status.success(),
        "sandbox script failed: status={:?}\nstdout={}\nstderr={}",
        output.status,
        stdout,
        stderr
    );
    assert!(stdout.contains("HOST_TCP_BLOCKED"), "stdout={stdout}");
    assert!(stdout.contains("SANDBOX_UDS_BRIDGE_OK"), "stdout={stdout}");
    mock_proxy.join().expect("mock proxy thread");
    drop(host_listener);
}

#[test]
fn sandbox_write_to_git_hooks_config_and_pointer_fails_readonly() {
    if !require_bwrap_or_skip() {
        return;
    }
    let tree = TempTree::new("githooks");
    let worktree = create_worktree(&tree, "githooks");
    let (runtime, _proxy_listener, _broker_listener) = make_runtime(&tree);
    let state = state_dir(&tree);
    let common = &worktree.git_common_dir;
    let config_path = common.join("config");
    let hooks_path = common.join("hooks").join("pre-commit");
    let original_config = fs::read(&config_path).unwrap();

    let py = r#"
import errno
import sys
targets = sys.argv[1:]
for target in targets:
    expect_ro = target != "/workspace/write_probe.txt"
    try:
        with open(target, "wb") as handle:
            handle.write(b"sandbox-write-probe")
    except OSError as exc:
        if expect_ro:
            if exc.errno not in (errno.EROFS, errno.EACCES, errno.EPERM, errno.ENOTDIR):
                print("UNEXPECTED_ERRNO", target, exc.errno)
                sys.exit(53)
        else:
            print("WORKSPACE_WRITE_FAILED", target, exc.errno)
            sys.exit(54)
    else:
        if expect_ro:
            print("READONLY_VIOLATION", target)
            sys.exit(51)
print("GIT_RO_AND_WORKSPACE_RW_OK")
"#;
    let script = format!(
        "python3 - '{}' '{}' /workspace/.git /workspace/write_probe.txt <<'PY'\n{}\nPY",
        hooks_path.display(),
        config_path.display(),
        py
    );
    let spec = BwrapSpec::new(
        &worktree.worktree_path,
        &worktree.git_common_dir,
        &state,
        &runtime.proxy_socket,
        &runtime.broker_socket,
        PathBuf::from("/bin/sh"),
    )
    .with_args(vec!["-c".into(), script.into()]);
    let output = bwrap_command(&spec).unwrap().output().unwrap();
    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        output.status.success() && stdout.contains("GIT_RO_AND_WORKSPACE_RW_OK"),
        "git readonly probe failed: status={:?}\nstdout={}\nstderr={}",
        output.status,
        stdout,
        stderr
    );
    assert!(!hooks_path.exists());
    assert_eq!(fs::read(&config_path).unwrap(), original_config);
}

#[test]
fn sandbox_masks_host_credentials_state_dir_and_clears_environment() {
    let tree = TempTree::new("mask");
    let worktree = create_worktree(&tree, "mask");
    let (runtime, _proxy_listener, _broker_listener) = make_runtime(&tree);
    let state = state_dir(&tree);
    let fake_home = tree.root.join("host-home");
    fs::create_dir_all(fake_home.join(".ssh")).unwrap();
    fs::create_dir_all(fake_home.join(".aws")).unwrap();
    fs::create_dir_all(fake_home.join(".gnupg")).unwrap();
    fs::write(fake_home.join(".ssh/id_rsa"), "SENSITIVE_SENTINEL_DO_NOT_LEAK").unwrap();
    fs::write(fake_home.join(".aws/credentials"), "SENSITIVE_SENTINEL_DO_NOT_LEAK").unwrap();
    fs::write(fake_home.join(".gnupg/secring.gpg"), "SENSITIVE_SENTINEL_DO_NOT_LEAK").unwrap();
    fs::write(fake_home.join(".git-credentials"), "SENSITIVE_SENTINEL_DO_NOT_LEAK").unwrap();
    fs::write(state.join("secret.txt"), "SENSITIVE_SENTINEL_DO_NOT_LEAK").unwrap();

    let py = r#"
import os
import sys
fake_home = sys.argv[1]
state_dir = sys.argv[2]
sentinel = b"SENSITIVE_SENTINEL_DO_NOT_LEAK"
paths = [
    os.path.join(fake_home, ".ssh/id_rsa"),
    os.path.join(fake_home, ".aws/credentials"),
    os.path.join(fake_home, ".gnupg/secring.gpg"),
    os.path.join(fake_home, ".git-credentials"),
    os.path.join(state_dir, "secret.txt"),
]
for path in paths:
    try:
        with open(path, "rb") as handle:
            data = handle.read()
    except OSError:
        continue
    if sentinel in data:
        print("SENSITIVE_LEAK", path)
        sys.exit(61)
if os.environ.get("HOME") != "/home/abel-sandbox":
    print("BAD_HOME", os.environ.get("HOME"))
    sys.exit(62)
if os.environ.get("TMPDIR") != "/tmp" or os.environ.get("LANG") != "C.UTF-8":
    print("BAD_MINIMAL_ENV")
    sys.exit(63)
if os.environ.get("ABEL_SESSION_ID") != "sess-mask-1":
    print("MISSING_SESSION_ENV")
    sys.exit(64)
for key in os.environ:
    if "API_KEY" in key or "SECRET" in key:
        print("ENV_LEAK", key)
        sys.exit(65)
for name in os.listdir(os.environ["HOME"]):
    print("HOME_NOT_EMPTY", name)
    sys.exit(66)
with open("/home/abel-sandbox/probe.txt", "w") as handle:
    handle.write("ok")
print("SANDBOX_SENSITIVE_MASK_OK")
"#;
    let script = format!(
        "python3 - '{}' '{}' <<'PY'\n{}\nPY",
        fake_home.display(),
        state.display(),
        py
    );
    let spec = BwrapSpec::new(
        &worktree.worktree_path,
        &worktree.git_common_dir,
        &state,
        &runtime.proxy_socket,
        &runtime.broker_socket,
        PathBuf::from("/bin/sh"),
    )
    .with_host_home(Some(fake_home))
    .with_session_env(vec![(
        "ABEL_SESSION_ID".to_string(),
        "sess-mask-1".to_string(),
    )])
    .with_args(vec!["-c".into(), script.into()]);

    let bad_spec = spec.clone().with_session_env(vec![(
        "OPENAI_API_KEY".to_string(),
        "should-be-rejected".to_string(),
    )]);
    assert!(matches!(
        bwrap_command(&bad_spec),
        Err(SandboxError::InvalidInput(_))
    ));

    if !require_bwrap_or_skip() {
        return;
    }

    let output = bwrap_command(&spec).unwrap().output().unwrap();
    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        output.status.success() && stdout.contains("SANDBOX_SENSITIVE_MASK_OK"),
        "sensitive mask probe failed: status={:?}\nstdout={}\nstderr={}",
        output.status,
        stdout,
        stderr
    );
}

#[test]
fn concurrent_cas_allows_exactly_one_executing_transition() {
    let tree = TempTree::new("cas");
    let state = state_dir(&tree);
    let now = 1_800_000_010_000i64;
    let expires = 1_800_000_060_000i64;
    let created = 1_800_000_000_000i64;
    {
        let ledger = ApprovalLedger::open(&state).unwrap();
        ledger
            .insert_pending(&pending_for("appr-cas-10", "rev-cas", created, expires))
            .unwrap();
    }

    let barrier = Arc::new(Barrier::new(10));
    let mut handles = Vec::new();
    for _ in 0..10 {
        let state = state.clone();
        let barrier = Arc::clone(&barrier);
        handles.push(thread::spawn(move || {
            let ledger = ApprovalLedger::open(&state).unwrap();
            barrier.wait();
            ledger.try_transition_to_executing(
                "appr-cas-10",
                "rev-cas",
                "peer-approver",
                "ticket-sig-hex",
                now,
            )
        }));
    }
    let mut successes = 0usize;
    let mut replays = 0usize;
    for handle in handles {
        match handle.join().unwrap() {
            Ok(record) => {
                successes += 1;
                assert_eq!(record.state, "EXECUTING");
            }
            Err(SandboxError::ApprovalReplayOrInvalidState { approval_id, .. }) => {
                assert_eq!(approval_id, "appr-cas-10");
                replays += 1;
            }
            Err(other) => panic!("unexpected CAS error: {other:?}"),
        }
    }
    assert_eq!(successes, 1, "at-most-once CAS must allow one winner");
    assert_eq!(replays, 9, "all other nine attempts must be rejected");

    let ledger = ApprovalLedger::open(&state).unwrap();
    let record = ledger.get("appr-cas-10").unwrap().unwrap();
    assert_eq!(record.state, UNCERTAIN_NEEDS_RECONCILE);
}

#[test]
fn workspace_rev_toctou_drift_blocks_execution_and_preserves_state() {
    let tree = TempTree::new("toctou");
    let worktree = create_worktree(&tree, "toctou");
    let state = state_dir(&tree);
    let now = 1_800_000_010_000i64;
    let expires = 1_800_000_060_000i64;
    let ledger = ApprovalLedger::open(&state).unwrap();
    ledger
        .insert_pending(&pending_for(
            "appr-toctou",
            &worktree.workspace_base_rev,
            1_800_000_000_000,
            expires,
        ))
        .unwrap();

    fs::write(worktree.worktree_path.join("README.md"), "drifted\n").unwrap();
    run_git(&worktree.worktree_path, &["commit", "-q", "-am", "drift"]);
    let new_rev = run_git(&worktree.worktree_path, &["rev-parse", "HEAD"]);
    assert_ne!(new_rev, worktree.workspace_base_rev);

    match verify_workspace_rev(&worktree.worktree_path, &worktree.workspace_base_rev) {
        Err(SandboxError::WorkspaceRevDrift { expected, actual }) => {
            assert_eq!(expected, worktree.workspace_base_rev);
            assert_eq!(actual, new_rev);
        }
        other => panic!("expected WorkspaceRevDrift, got {other:?}"),
    }
    match ledger.try_transition_to_executing(
        "appr-toctou",
        &new_rev,
        "peer-approver",
        "ticket-sig-hex",
        now,
    ) {
        Err(SandboxError::WorkspaceRevDrift { expected, actual }) => {
            assert_eq!(expected, worktree.workspace_base_rev);
            assert_eq!(actual, new_rev);
        }
        other => panic!("expected WorkspaceRevDrift, got {other:?}"),
    }
    let record = ledger.get("appr-toctou").unwrap().unwrap();
    assert_eq!(record.state, "PENDING_APPROVAL");
    assert!(record.approver_peer_id.is_none());
}

#[test]
fn crash_recovery_converts_orphaned_executing_to_uncertain_without_replay() {
    let tree = TempTree::new("recover");
    let state = state_dir(&tree);
    let now = 1_800_000_010_000i64;
    let expires = 1_800_000_060_000i64;
    {
        let ledger = ApprovalLedger::open(&state).unwrap();
        ledger
            .insert_pending(&pending_for(
                "appr-recover",
                "rev-recover",
                1_800_000_000_000,
                expires,
            ))
            .unwrap();
        let executing = ledger
            .try_transition_to_executing(
                "appr-recover",
                "rev-recover",
                "peer-approver",
                "ticket-sig-hex",
                now,
            )
            .unwrap();
        assert_eq!(executing.state, "EXECUTING");
    }

    let reopened = ApprovalLedger::open(&state).unwrap();
    let recovered = reopened.get("appr-recover").unwrap().unwrap();
    assert_eq!(recovered.state, UNCERTAIN_NEEDS_RECONCILE);
    match reopened.try_transition_to_executing(
        "appr-recover",
        "rev-recover",
        "peer-approver",
        "ticket-sig-hex",
        now + 1,
    ) {
        Err(SandboxError::ApprovalReplayOrInvalidState { state, .. }) => {
            assert_eq!(state, UNCERTAIN_NEEDS_RECONCILE);
        }
        other => panic!("expected replay rejection after recovery, got {other:?}"),
    }
    assert_eq!(
        reopened.get("appr-recover").unwrap().unwrap().state,
        UNCERTAIN_NEEDS_RECONCILE
    );
}

#[test]
fn independent_readback_tracks_worktree_bytes_deterministically_and_rejects_symlinks() {
    let tree = TempTree::new("readback");
    let worktree = create_worktree(&tree, "readback");
    let clean = capture_readback_evidence(&worktree.worktree_path).unwrap();
    assert!(clean.changed_files.is_empty());
    assert_eq!(clean.evidence_sha256.len(), 64);

    let readme = worktree.worktree_path.join("README.md");
    fs::write(&readme, "modified content one\n").unwrap();
    let first = capture_readback_evidence(&worktree.worktree_path).unwrap();
    let first_repeat = capture_readback_evidence(&worktree.worktree_path).unwrap();
    assert_eq!(first, first_repeat, "read-back must be deterministic");
    assert_ne!(first.evidence_sha256, clean.evidence_sha256);
    let readme_entry = first
        .changed_files
        .iter()
        .find(|file| file.path == "README.md")
        .expect("README.md must be in changed_files");
    assert_eq!(readme_entry.status, " M");
    assert_eq!(
        readme_entry.sha256.as_deref(),
        Some(sha256_hex(b"modified content one\n").as_str())
    );
    assert!(first.status_porcelain.contains("README.md"));

    let untracked = worktree.worktree_path.join("new.txt");
    fs::write(&untracked, "alpha").unwrap();
    let second = capture_readback_evidence(&worktree.worktree_path).unwrap();
    assert_ne!(second.evidence_sha256, first.evidence_sha256);
    let untracked_entry = second
        .changed_files
        .iter()
        .find(|file| file.path == "new.txt")
        .expect("new.txt must be in changed_files");
    assert_eq!(untracked_entry.status, "??");
    assert_eq!(
        untracked_entry.sha256.as_deref(),
        Some(sha256_hex(b"alpha").as_str())
    );

    fs::write(&untracked, "beta").unwrap();
    let third = capture_readback_evidence(&worktree.worktree_path).unwrap();
    let third_repeat = capture_readback_evidence(&worktree.worktree_path).unwrap();
    assert_eq!(third, third_repeat);
    assert_ne!(third.evidence_sha256, second.evidence_sha256);

    std::os::unix::fs::symlink("/etc/passwd", worktree.worktree_path.join("leak-link")).unwrap();
    match capture_readback_evidence(&worktree.worktree_path) {
        Err(SandboxError::ReadbackSymlinkRejected { path }) => {
            assert!(path.ends_with("leak-link"));
        }
        other => panic!("symlink must be rejected, got {other:?}"),
    }
}

#[test]
fn m1_user_version_one_migrates_to_two_without_losing_proxy_tables() {
    let tree = TempTree::new("migrate");
    let state = state_dir(&tree);
    let db = state.join("abel_hostd.db");
    let m1_now = 1_800_000_000_000i64;
    {
        let m1 = Ledger::open(&db).unwrap();
        m1.create_session_at(
            "sess-m1",
            "raw-token-m1",
            "openai",
            4_096,
            m1_now + 600_000,
            false,
            m1_now,
        )
        .unwrap();
        m1.record_blocked(&BlockedRequest {
            session_id: "sess-m1".to_string(),
            provider_id: "openai".to_string(),
            model_name: "gpt-test".to_string(),
            target_scope: "cloud_byok".to_string(),
            gate_decision: "BLOCK_LOCAL_ONLY".to_string(),
            matched_doc_hashes: vec!["doc-hash-1".to_string()],
            request_blob_sha256: "request-sha-m1".to_string(),
            now_ms: m1_now,
        })
        .unwrap();
        let conn = rusqlite::Connection::open(&db).unwrap();
        let version: i64 = conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .unwrap();
        assert_eq!(version, 1);
    }

    let approval_ledger = ApprovalLedger::open(&state).unwrap();
    {
        let conn = rusqlite::Connection::open(&db).unwrap();
        let version: i64 = conn
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .unwrap();
        assert_eq!(version, 2);
        let session_id: String = conn
            .query_row(
                "SELECT session_id FROM llm_proxy_sessions WHERE session_id = 'sess-m1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(session_id, "sess-m1");
        let ledger_count: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM llm_proxy_ledger WHERE session_id = 'sess-m1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(ledger_count, 1);
        let ledger_state: String = conn
            .query_row(
                "SELECT state FROM llm_proxy_ledger WHERE session_id = 'sess-m1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        assert_eq!(ledger_state, "BLOCKED");
    }
    approval_ledger
        .insert_pending(&pending_for(
            "appr-migrated",
            "rev-migrated",
            m1_now,
            m1_now + 60_000,
        ))
        .unwrap();
    assert!(approval_ledger.get("appr-migrated").unwrap().is_some());

    let fresh_state = tree.root.join("fresh-state");
    fs::create_dir_all(&fresh_state).unwrap();
    let fresh_db = fresh_state.join("abel_hostd.db");
    let fresh_ledger = ApprovalLedger::open(&fresh_state).unwrap();
    let conn = rusqlite::Connection::open(&fresh_db).unwrap();
    let fresh_version: i64 = conn
        .query_row("PRAGMA user_version", [], |row| row.get(0))
        .unwrap();
    assert_eq!(fresh_version, 2);
    fresh_ledger
        .insert_pending(&pending_for(
            "appr-fresh",
            "rev-fresh",
            m1_now,
            m1_now + 60_000,
        ))
        .unwrap();
}