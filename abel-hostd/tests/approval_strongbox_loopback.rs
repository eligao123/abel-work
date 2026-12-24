#![cfg(all(feature = "iroh-transport", feature = "agent-sandbox"))]

//! End-to-end M3-A StrongBox approval verification coverage:
//! cross-language Kotlin/JVM vector, real iroh loopback `approval.subscribe`
//! and `approval.decide`, replay/expiry/tamper/TOCTOU rejection, deny branch,
//! and legacy `authorized_peers.json` compatibility.

use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use abel_hostd::identity::HostIdentity;
use abel_hostd::peers::{self, authorize, register_peer_strongbox_pubkey, PEERS_FILE};
use abel_hostd::rpc::{
    read_json_frame, write_json_frame, HostService, RpcRequest, WorkspaceRevProvider, ALPN,
    ERR_APPROVAL_BUS_UNAVAILABLE, ERR_APPROVAL_EXPIRED, ERR_APPROVAL_REPLAY, ERR_SIGNATURE_INVALID,
    ERR_WORKSPACE_REV_DRIFT, PROTOCOL_VERSION, TOOL_APPROVAL_DECIDE, TOOL_APPROVAL_SUBSCRIBE,
};
use abel_hostd::sandbox::approval_ledger::{
    compute_intent_hash, now_ms, ApprovalLedger, ApprovalRecord, PendingApproval, PENDING_APPROVAL,
};
use abel_hostd::sandbox::strongbox::{
    build_canonical_approval_payload, build_p256_spki_b64_from_uncompressed_point, encode_base64,
    validate_p256_spki_b64, verify_approval_signature,
};
use abel_hostd::sandbox::worktree::{head_rev, SessionWorktree};
use abel_hostd::transport::{bind_endpoint, EndpointMode, HostRuntime};
use iroh::endpoint::{Connection, RecvStream, SendStream};
use iroh::Endpoint;
use ring::rand::SystemRandom;
use ring::signature::{EcdsaKeyPair, KeyPair, ECDSA_P256_SHA256_ASN1_SIGNING};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio::io::AsyncWriteExt;

const VECTOR_APPROVAL_ID: &str = "appr-001";
const VECTOR_INTENT_HASH: &str =
    "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
const VECTOR_WORKSPACE_REV: &str = "0123456789abcdef0123456789abcdef01234567";
const VECTOR_EGRESS: &str = "cloud_byok";
const VECTOR_NONCE: &str = "nonce-7f3c9a2b4d6e8f10";
const VECTOR_EXPIRES_MS: i64 = 1_800_000_120_000;
const VECTOR_LEDGER_SEQ: i64 = 42;
const VECTOR_DECISION: &str = "approve";
const VECTOR_PAYLOAD_SHA256: &str =
    "c2610bf792c7891a2b74b7e9c80bc7bd017d4252789d316354d47e56f4847aaf";
const VECTOR_PUBKEY_SPKI_B64: &str =
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE9GS4+/7lBGJyi3ay+hlf4n51N2h4YKCvD0MqQp8Lm89xFzaR72X6lxI54+r8T3MvUZ6V3lPbT+zMSX6IhNTaJg==";
const VECTOR_SIGNATURE_DER_B64: &str =
    "MEQCIEJ7/XFc5bjfRuHFyAB19pq3lLy57IjWjIXbgxKS0o7sAiBA2hhcpNzvEfQ/xERXFYWO4/OS+MlfSZC/aXhkANoTww==";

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
            "abel-hostd-m3a-{label}-{}-{nonce}-{count}",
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
    fs::write(repo.join("README.md"), "initial\n").expect("write README");
    run_git(&repo, &["add", "README.md"]);
    run_git(&repo, &["commit", "-q", "-m", "init"]);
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

fn sign_record(key: &EcdsaKeyPair, record: &ApprovalRecord, decision: &str) -> (String, String) {
    let canonical = build_canonical_approval_payload(
        &record.approval_id,
        &record.intent_hash,
        &record.workspace_base_rev,
        &record.data_egress_scope,
        &record.nonce,
        record.expires_at_ms,
        record.seq_id,
        decision,
    )
    .expect("canonical payload");
    let rng = SystemRandom::new();
    let signature = key
        .sign(&rng, canonical.as_bytes())
        .expect("sign canonical payload");
    (canonical, encode_base64(signature.as_ref()))
}

fn pending_approval(
    approval_id: &str,
    workspace_base_rev: &str,
    created_ms: i64,
    expires_at_ms: i64,
) -> PendingApproval {
    let session_id = "sess-m3a-loopback";
    let backend_kind = "claude_code";
    let tool_name = "Bash";
    let args_json = r#"{"command":"echo hello"}"#;
    let data_egress_scope = "cloud_byok";
    PendingApproval {
        approval_id: approval_id.to_string(),
        session_id: session_id.to_string(),
        backend_kind: backend_kind.to_string(),
        tool_name: tool_name.to_string(),
        normalized_args_json: args_json.to_string(),
        workspace_base_rev: workspace_base_rev.to_string(),
        data_egress_scope: data_egress_scope.to_string(),
        intent_hash: compute_intent_hash(
            session_id,
            tool_name,
            args_json,
            workspace_base_rev,
            data_egress_scope,
        ),
        nonce: format!("nonce-{approval_id}"),
        expires_at_ms,
        created_ms,
    }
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
        .expect("subscribe frame arrives before timeout")
        .expect("subscribe frame is valid")
        .expect("subscribe frame is present")
}

async fn open_approval_subscribe(
    connection: &Connection,
    request_id: &str,
) -> (SendStream, RecvStream) {
    let (mut send, recv) = connection.open_bi().await.expect("open subscribe stream");
    let frame = rpc_frame(
        request_id,
        "read_only",
        TOOL_APPROVAL_SUBSCRIBE,
        json!({}),
        5_000,
        None,
    );
    write_json_frame(&mut send, &frame)
        .await
        .expect("write approval.subscribe frame");
    (send, recv)
}

async fn decide(
    connection: &Connection,
    request_id: &str,
    record: &ApprovalRecord,
    decision: &str,
    signature_der_b64: &str,
    pubkey_spki_b64: Option<&str>,
) -> Value {
    let mut args = json!({
        "approval_id": record.approval_id,
        "decision": decision,
        "nonce": record.nonce,
        "expires_at_ms": record.expires_at_ms,
        "signature_der_b64": signature_der_b64,
        "is_strongbox_backed": true,
    });
    if let Some(pubkey) = pubkey_spki_b64 {
        args["pubkey_spki_b64"] = json!(pubkey);
    }
    send_frame(
        connection,
        &rpc_frame(
            request_id,
            "gated",
            TOOL_APPROVAL_DECIDE,
            args,
            5_000,
            None,
        ),
    )
    .await
}

struct Harness {
    root: TempDir,
    runtime: HostRuntime,
    endpoint: Endpoint,
    connection: Connection,
    ledger: Arc<ApprovalLedger>,
    worktree: SessionWorktree,
    key: EcdsaKeyPair,
    pubkey_b64: String,
    client_node_id: String,
}

impl Harness {
    async fn start(label: &str) -> Self {
        let root = TempDir::new(label);
        let repo = init_repo(&root.path);
        let worktree = SessionWorktree::create(&repo, root.path.join("worktree"), "sess-m3a")
            .expect("create worktree");
        let host_dir = root.path.join("host");
        fs::create_dir_all(&host_dir).expect("create host dir");
        let runtime = HostRuntime::start(host_dir.clone(), EndpointMode::Local)
            .await
            .expect("host runtime starts locally");
        let ledger = Arc::new(ApprovalLedger::open(&host_dir).expect("open approval ledger"));
        let worktree_path = worktree.worktree_path.clone();
        let provider: WorkspaceRevProvider =
            Arc::new(move || head_rev(&worktree_path));
        runtime
            .service()
            .attach_approval_ledger(ledger.clone(), Some(provider))
            .expect("attach approval ledger");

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
        let registered =
            register_peer_strongbox_pubkey(&host_dir, &client_node_id, &pubkey_b64)
                .expect("idempotent strongbox pubkey registration");
        assert_eq!(
            registered.strongbox_pubkey_spki_b64.as_deref(),
            Some(pubkey_b64.as_str())
        );
        Self {
            root,
            runtime,
            endpoint,
            connection,
            ledger,
            worktree,
            key,
            pubkey_b64,
            client_node_id,
        }
    }

    async fn shutdown(mut self) {
        self.runtime.shutdown().await;
        drop(self.endpoint);
        drop(self.root);
    }
}

#[test]
fn m3b_cross_language_vector_verifies_and_tampering_fails() {
    let canonical = build_canonical_approval_payload(
        VECTOR_APPROVAL_ID,
        VECTOR_INTENT_HASH,
        VECTOR_WORKSPACE_REV,
        VECTOR_EGRESS,
        VECTOR_NONCE,
        VECTOR_EXPIRES_MS,
        VECTOR_LEDGER_SEQ,
        VECTOR_DECISION,
    )
    .expect("canonical payload");
    assert_eq!(canonical.len(), 190);
    assert!(!canonical.ends_with('\n'));
    assert_eq!(sha256_hex(canonical.as_bytes()), VECTOR_PAYLOAD_SHA256);
    assert_eq!(validate_p256_spki_b64(VECTOR_PUBKEY_SPKI_B64).unwrap().len(), 65);
    verify_approval_signature(
        VECTOR_PUBKEY_SPKI_B64,
        &canonical,
        VECTOR_SIGNATURE_DER_B64,
    )
    .expect("M3-B Kotlin/JVM signature must verify in Rust");

    let tampered_rev = build_canonical_approval_payload(
        VECTOR_APPROVAL_ID,
        VECTOR_INTENT_HASH,
        "1123456789abcdef0123456789abcdef01234567",
        VECTOR_EGRESS,
        VECTOR_NONCE,
        VECTOR_EXPIRES_MS,
        VECTOR_LEDGER_SEQ,
        VECTOR_DECISION,
    )
    .unwrap();
    assert!(verify_approval_signature(
        VECTOR_PUBKEY_SPKI_B64,
        &tampered_rev,
        VECTOR_SIGNATURE_DER_B64
    )
    .is_err());

    let tampered_intent = build_canonical_approval_payload(
        VECTOR_APPROVAL_ID,
        "b1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
        VECTOR_WORKSPACE_REV,
        VECTOR_EGRESS,
        VECTOR_NONCE,
        VECTOR_EXPIRES_MS,
        VECTOR_LEDGER_SEQ,
        VECTOR_DECISION,
    )
    .unwrap();
    assert!(verify_approval_signature(
        VECTOR_PUBKEY_SPKI_B64,
        &tampered_intent,
        VECTOR_SIGNATURE_DER_B64
    )
    .is_err());

    let tampered_decision = build_canonical_approval_payload(
        VECTOR_APPROVAL_ID,
        VECTOR_INTENT_HASH,
        VECTOR_WORKSPACE_REV,
        VECTOR_EGRESS,
        VECTOR_NONCE,
        VECTOR_EXPIRES_MS,
        VECTOR_LEDGER_SEQ,
        "deny",
    )
    .unwrap();
    assert!(verify_approval_signature(
        VECTOR_PUBKEY_SPKI_B64,
        &tampered_decision,
        VECTOR_SIGNATURE_DER_B64
    )
    .is_err());

    // Canonicalization rejects newline/control injection and bad base64/SPKI.
    assert!(build_canonical_approval_payload(
        "appr-001\ninjected",
        VECTOR_INTENT_HASH,
        VECTOR_WORKSPACE_REV,
        VECTOR_EGRESS,
        VECTOR_NONCE,
        VECTOR_EXPIRES_MS,
        VECTOR_LEDGER_SEQ,
        VECTOR_DECISION
    )
    .is_err());
    assert!(validate_p256_spki_b64("not-base64!").is_err());
    let mut wrong_prefix_der = validate_p256_spki_b64(VECTOR_PUBKEY_SPKI_B64).unwrap().to_vec();
    wrong_prefix_der[0] = 0x31;
    assert!(validate_p256_spki_b64(&encode_base64(&wrong_prefix_der)).is_err());
}

#[tokio::test]
async fn approval_subscribe_replays_live_pending_and_approve_transitions_with_resolved_event() {
    let harness = Harness::start("approve").await;
    let base_rev = harness.worktree.workspace_base_rev.clone();
    let created = now_ms();
    let expires = created + 600_000;
    let record = harness
        .ledger
        .insert_pending(&pending_approval(
            "appr-loop-1",
            &base_rev,
            created,
            expires,
        ))
        .expect("insert pending approval");
    assert_eq!(record.state, PENDING_APPROVAL);

    let (_send, mut recv) = open_approval_subscribe(&harness.connection, "sub-approve-1").await;
    let first = read_frame_timeout(&mut recv, Duration::from_secs(10)).await;
    assert_eq!(first["ok"], true, "{first}");
    assert_eq!(first["request_id"], "sub-approve-1");
    let pending = &first["payload"];
    assert_eq!(pending["event"], "approval.pending");
    assert_eq!(pending["approval_id"], "appr-loop-1");
    assert_eq!(pending["session_id"], "sess-m3a-loopback");
    assert_eq!(pending["backend_kind"], "claude_code");
    assert_eq!(pending["tool_name"], "Bash");
    assert!(pending["summary"].as_str().map(|s| !s.is_empty()).unwrap_or(false));
    assert_eq!(pending["intent_hash"], record.intent_hash);
    assert_eq!(pending["workspace_base_rev"], base_rev);
    assert_eq!(pending["data_egress_scope"], "cloud_byok");
    assert_eq!(pending["nonce"], record.nonce);
    assert_eq!(pending["expires_at_ms"], expires);
    assert_eq!(pending["ledger_seq_id"], record.seq_id);

    // A newly inserted pending approval must be pushed live by the poller.
    let live_record = harness
        .ledger
        .insert_pending(&pending_approval(
            "appr-loop-live-2",
            &base_rev,
            now_ms(),
            now_ms() + 600_000,
        ))
        .expect("insert live pending");
    let live = read_frame_timeout(&mut recv, Duration::from_secs(10)).await;
    assert_eq!(live["ok"], true, "{live}");
    assert_eq!(live["payload"]["event"], "approval.pending");
    assert_eq!(live["payload"]["approval_id"], "appr-loop-live-2");
    assert_eq!(live["payload"]["ledger_seq_id"], live_record.seq_id);

    let (canonical, signature_b64) = sign_record(&harness.key, &record, "approve");
    verify_approval_signature(&harness.pubkey_b64, &canonical, &signature_b64)
        .expect("locally signed payload verifies");
    let response = decide(
        &harness.connection,
        "decide-approve-1",
        &record,
        "approve",
        &signature_b64,
        None,
    )
    .await;
    assert_eq!(response["ok"], true, "{response}");
    assert_eq!(response["payload"]["approval_id"], "appr-loop-1");
    assert_eq!(response["payload"]["state"], "EXECUTING");
    assert_eq!(response["payload"]["ledger_seq_id"], record.seq_id);

    let resolved = read_frame_timeout(&mut recv, Duration::from_secs(10)).await;
    assert_eq!(resolved["ok"], true, "{resolved}");
    assert_eq!(resolved["payload"]["event"], "approval.resolved");
    assert_eq!(resolved["payload"]["approval_id"], "appr-loop-1");
    assert_eq!(resolved["payload"]["state"], "EXECUTING");
    assert!(resolved["payload"]["updated_ms"].as_i64().is_some());
    assert!(resolved["payload"].get("readback_evidence_sha256").is_none());

    let stored = harness.ledger.get("appr-loop-1").unwrap().unwrap();
    assert_eq!(stored.state, "EXECUTING");

    // Same signed approval replayed: At-Most-Once rejects it.
    let replay = decide(
        &harness.connection,
        "decide-approve-replay",
        &record,
        "approve",
        &signature_b64,
        None,
    )
    .await;
    assert_eq!(replay["ok"], false, "{replay}");
    assert_eq!(replay["error_code"], ERR_APPROVAL_REPLAY);
    assert_eq!(replay["payload"]["error_code"], ERR_APPROVAL_REPLAY);

    harness.shutdown().await;
}

#[tokio::test]
async fn approval_decide_rejects_expired_tampered_wrong_key_and_workspace_drift() {
    let harness = Harness::start("reject").await;
    let base_rev = harness.worktree.workspace_base_rev.clone();

    // Expired pending approval: valid signature, stale expires_at_ms.
    let expired_created = now_ms() - 5_000;
    let expired_record = harness
        .ledger
        .insert_pending(&pending_approval(
            "appr-expired",
            &base_rev,
            expired_created,
            now_ms() - 1_000,
        ))
        .expect("insert expired pending");
    let (_canonical, expired_sig) = sign_record(&harness.key, &expired_record, "approve");
    let expired = decide(
        &harness.connection,
        "decide-expired",
        &expired_record,
        "approve",
        &expired_sig,
        None,
    )
    .await;
    assert_eq!(expired["ok"], false, "{expired}");
    assert_eq!(expired["error_code"], ERR_APPROVAL_EXPIRED);
    assert_eq!(
        harness.ledger.get("appr-expired").unwrap().unwrap().state,
        PENDING_APPROVAL
    );

    // Tampered workspace_base_rev in the signed payload -> signature invalid.
    let created = now_ms();
    let record = harness
        .ledger
        .insert_pending(&pending_approval(
            "appr-tamper",
            &base_rev,
            created,
            created + 600_000,
        ))
        .expect("insert pending");
    let tampered_canonical = build_canonical_approval_payload(
        &record.approval_id,
        &record.intent_hash,
        "fedcba9876543210fedcba9876543210fedcba98",
        &record.data_egress_scope,
        &record.nonce,
        record.expires_at_ms,
        record.seq_id,
        "approve",
    )
    .unwrap();
    let rng = SystemRandom::new();
    let tampered_sig = encode_base64(
        harness
            .key
            .sign(&rng, tampered_canonical.as_bytes())
            .unwrap()
            .as_ref(),
    );
    let tampered = decide(
        &harness.connection,
        "decide-tampered-rev",
        &record,
        "approve",
        &tampered_sig,
        None,
    )
    .await;
    assert_eq!(tampered["ok"], false, "{tampered}");
    assert_eq!(tampered["error_code"], ERR_SIGNATURE_INVALID);

    // Signature by an unregistered key (and supplied unregistered pubkey).
    let (other_key, other_pubkey) = generate_key();
    let (_canonical, wrong_key_sig) = sign_record(&other_key, &record, "approve");
    let wrong_key = decide(
        &harness.connection,
        "decide-wrong-key",
        &record,
        "approve",
        &wrong_key_sig,
        Some(&other_pubkey),
    )
    .await;
    assert_eq!(wrong_key["ok"], false, "{wrong_key}");
    assert_eq!(wrong_key["error_code"], ERR_SIGNATURE_INVALID);

    let (_canonical, valid_sig) = sign_record(&harness.key, &record, "approve");
    let wrong_registered_sig = decide(
        &harness.connection,
        "decide-wrong-key-2",
        &record,
        "approve",
        &wrong_key_sig,
        None,
    )
    .await;
    assert_eq!(wrong_registered_sig["ok"], false, "{wrong_registered_sig}");
    assert_eq!(wrong_registered_sig["error_code"], ERR_SIGNATURE_INVALID);

    // Live HEAD drifts after proposal -> TOCTOU drift fails closed, valid
    // signature notwithstanding, and the ledger row stays PENDING_APPROVAL.
    let drift_created = now_ms();
    let drift_record = harness
        .ledger
        .insert_pending(&pending_approval(
            "appr-drift",
            &base_rev,
            drift_created,
            drift_created + 600_000,
        ))
        .expect("insert drift pending");
    let (_canonical, drift_sig) = sign_record(&harness.key, &drift_record, "approve");
    fs::write(
        harness.worktree.worktree_path.join("README.md"),
        "drifted head\n",
    )
    .unwrap();
    run_git(&harness.worktree.worktree_path, &["commit", "-q", "-am", "drift"]);
    let new_head = head_rev(&harness.worktree.worktree_path).unwrap();
    assert_ne!(new_head, base_rev);
    let drift = decide(
        &harness.connection,
        "decide-drift",
        &drift_record,
        "approve",
        &drift_sig,
        None,
    )
    .await;
    assert_eq!(drift["ok"], false, "{drift}");
    assert_eq!(drift["error_code"], ERR_WORKSPACE_REV_DRIFT);
    assert_eq!(
        harness.ledger.get("appr-drift").unwrap().unwrap().state,
        PENDING_APPROVAL
    );

    // Sanity: valid signature still decodes (the happy path is covered above).
    assert!(verify_approval_signature(&harness.pubkey_b64, &build_canonical_approval_payload(
        &record.approval_id,
        &record.intent_hash,
        &record.workspace_base_rev,
        &record.data_egress_scope,
        &record.nonce,
        record.expires_at_ms,
        record.seq_id,
        "approve",
    ).unwrap(), &valid_sig).is_ok());

    harness.shutdown().await;
}

#[tokio::test]
async fn approval_decide_deny_marks_denied_and_broadcasts_resolved() {
    let harness = Harness::start("deny").await;
    let base_rev = harness.worktree.workspace_base_rev.clone();
    let created = now_ms();
    let record = harness
        .ledger
        .insert_pending(&pending_approval(
            "appr-deny-1",
            &base_rev,
            created,
            created + 600_000,
        ))
        .expect("insert pending");
    let (_send, mut recv) = open_approval_subscribe(&harness.connection, "sub-deny-1").await;
    let pending = read_frame_timeout(&mut recv, Duration::from_secs(10)).await;
    assert_eq!(pending["payload"]["event"], "approval.pending");
    assert_eq!(pending["payload"]["approval_id"], "appr-deny-1");

    let (_canonical, signature_b64) = sign_record(&harness.key, &record, "deny");
    let response = decide(
        &harness.connection,
        "decide-deny-1",
        &record,
        "deny",
        &signature_b64,
        None,
    )
    .await;
    assert_eq!(response["ok"], true, "{response}");
    assert_eq!(response["payload"]["state"], "DENIED");
    assert_eq!(response["payload"]["ledger_seq_id"], record.seq_id);

    let resolved = read_frame_timeout(&mut recv, Duration::from_secs(10)).await;
    assert_eq!(resolved["payload"]["event"], "approval.resolved");
    assert_eq!(resolved["payload"]["approval_id"], "appr-deny-1");
    assert_eq!(resolved["payload"]["state"], "DENIED");
    assert!(resolved["payload"]["updated_ms"].as_i64().is_some());

    let stored = harness.ledger.get("appr-deny-1").unwrap().unwrap();
    assert_eq!(stored.state, "DENIED");
    assert_eq!(stored.approver_peer_id.as_deref(), Some(harness.client_node_id.as_str()));

    let replay = decide(
        &harness.connection,
        "decide-deny-replay",
        &record,
        "deny",
        &signature_b64,
        None,
    )
    .await;
    assert_eq!(replay["ok"], false, "{replay}");
    assert_eq!(replay["error_code"], ERR_APPROVAL_REPLAY);

    harness.shutdown().await;
}

#[tokio::test]
async fn approval_bus_unavailable_fails_closed_and_existing_rpc_still_works() {
    let dir = TempDir::new("no-bus");
    let service = HostService::new(dir.path.clone(), "a".repeat(64));
    let decide_request = RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: "decide-no-bus".to_string(),
        effect_tier: "gated".to_string(),
        tool_id: TOOL_APPROVAL_DECIDE.to_string(),
        args: json!({
            "approval_id": "appr-none",
            "decision": "approve",
            "nonce": "nonce-none",
            "expires_at_ms": 1_800_000_120_000i64,
            "signature_der_b64": VECTOR_SIGNATURE_DER_B64,
        }),
        deadline_ms: 5_000,
        preview_token: None,
    };
    let response = service
        .execute_rpc_for_peer(Some("peer-no-bus"), &decide_request)
        .await;
    assert!(!response.ok);
    assert_eq!(
        response.error_code.as_deref(),
        Some(ERR_APPROVAL_BUS_UNAVAILABLE)
    );

    let ping = service
        .execute_rpc_for_peer(
            None,
            &RpcRequest {
                protocol_version: PROTOCOL_VERSION,
                request_id: "ping-no-bus".to_string(),
                effect_tier: "read_only".to_string(),
                tool_id: "host.ping".to_string(),
                args: json!({}),
                deadline_ms: 5_000,
                preview_token: None,
            },
        )
        .await;
    assert!(ping.ok, "existing RPCs must remain healthy without approval bus");
}

#[test]
fn legacy_peers_json_deserializes_without_strongbox_field_and_registration_is_bound() {
    let dir = TempDir::new("legacy-peers");
    let peer_id = "e".repeat(64);
    let legacy = json!({
        "schema": "abel-hostd.peers.v1",
        "peers": [{
            "client_node_id": peer_id,
            "device_label": "legacy-phone",
            "paired_at": "2026-12-19T00:00:00Z",
            "revoked": false
        }]
    });
    fs::write(
        dir.path.join(PEERS_FILE),
        format!("{}\n", serde_json::to_string_pretty(&legacy).unwrap()),
    )
    .unwrap();
    let loaded = peers::load(&dir.path).expect("legacy peers.json loads");
    assert_eq!(loaded.len(), 1);
    assert_eq!(loaded[0].strongbox_pubkey_spki_b64, None);
    assert!(peers::is_authorized(&dir.path, &peer_id));

    let registered =
        register_peer_strongbox_pubkey(&dir.path, &peer_id, VECTOR_PUBKEY_SPKI_B64)
            .expect("register StrongBox pubkey");
    assert_eq!(
        registered.strongbox_pubkey_spki_b64.as_deref(),
        Some(VECTOR_PUBKEY_SPKI_B64)
    );
    let again = register_peer_strongbox_pubkey(&dir.path, &peer_id, VECTOR_PUBKEY_SPKI_B64)
        .expect("same key registration is idempotent");
    assert_eq!(again.strongbox_pubkey_spki_b64.as_deref(), Some(VECTOR_PUBKEY_SPKI_B64));

    let (_, other_pubkey) = generate_key();
    assert!(register_peer_strongbox_pubkey(&dir.path, &peer_id, &other_pubkey).is_err());
    let still = peers::load(&dir.path).unwrap();
    assert_eq!(
        still[0].strongbox_pubkey_spki_b64.as_deref(),
        Some(VECTOR_PUBKEY_SPKI_B64)
    );
    assert!(register_peer_strongbox_pubkey(&dir.path, "unknown-peer", VECTOR_PUBKEY_SPKI_B64).is_err());
    assert!(register_peer_strongbox_pubkey(&dir.path, &peer_id, "bad-key").is_err());

    // Existing authorize() callers remain backward compatible.
    let added = authorize(&dir.path, &"f".repeat(64), "new-phone", "2026-12-23T00:00:00Z")
        .expect("authorize still works");
    assert_eq!(added.strongbox_pubkey_spki_b64, None);
}