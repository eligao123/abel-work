#![cfg(feature = "iroh-transport")]

//! Real two-node iroh loopback integration coverage for the nine Batch 2A
//! scenarios. Every endpoint binds only to 127.0.0.1 with relays and address
//! lookup disabled, so no public network dependency is required.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use abel_hostd::identity::HostIdentity;
use abel_hostd::pairing::PairingManager;
use abel_hostd::peers::{self, RevokeSelector};
use abel_hostd::rpc::{
    read_json_frame, write_json_frame, ALPN, ERR_ARGV_DENIED, ERR_CANCELLED, ERR_ESTOP_TRIGGERED,
    ERR_PAIR_CODE_EXPIRED, ERR_PAIR_CODE_INVALID, ERR_PEER_UNAUTHORIZED,
    ERR_PREVIEW_TOKEN_REQUIRED, PROTOCOL_VERSION,
};
use abel_hostd::transport::{bind_endpoint, EndpointMode, HostRuntime};
use iroh::endpoint::Connection;
use iroh::{Endpoint, EndpointAddr};
use serde_json::{json, Value};
use tokio::io::AsyncWriteExt;

static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

struct TempDir(PathBuf);

impl TempDir {
    fn new(label: &str) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "abel-hostd-loopback-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        std::fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn hex_encode(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push_str(&format!("{:02x}", byte));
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

fn control_frame(kind: &str, request_id: Option<&str>) -> Value {
    json!({
        "type": kind,
        "protocol_version": PROTOCOL_VERSION,
        "request_id": request_id,
    })
}

async fn wait_until<F: FnMut() -> bool>(mut predicate: F, timeout: Duration) -> bool {
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
        if predicate() {
            return true;
        }
        if tokio::time::Instant::now() >= deadline {
            return false;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
}

async fn pair_client(
    runtime: &HostRuntime,
    config_dir: &Path,
    client_endpoint: &Endpoint,
    host_addr: &EndpointAddr,
    label: &str,
) -> Value {
    let ticket = runtime
        .service()
        .pairing()
        .open_ticket(
            config_dir,
            &runtime.node_id().to_string(),
            120,
            None,
            None,
        )
        .expect("pairing ticket opens");
    let connection = connect(client_endpoint, host_addr).await;
    let response = send_frame(&connection, &pair_frame(&ticket.pair_token, label)).await;
    assert_eq!(response["ok"], true, "pairing failed: {response}");
    response
}

#[tokio::test]
async fn scenario_01_pair_then_reconnect_ping_and_doctor_succeed() {
    let host_dir = TempDir::new("host-s01");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (client_dir, endpoint) = new_client("client-s01").await;
    let client_id = endpoint.id().to_string();

    let ticket = runtime
        .service()
        .pairing()
        .open_ticket(
            host_dir.path(),
            &runtime.node_id().to_string(),
            120,
            None,
            None,
        )
        .unwrap();
    let connection = connect(&endpoint, &host_addr).await;
    let pair_response = send_frame(
        &connection,
        &pair_frame(&ticket.pair_token, "loopback-phone"),
    )
    .await;
    assert_eq!(pair_response["ok"], true, "{pair_response}");
    assert_eq!(pair_response["client_node_id"], client_id);
    assert_eq!(pair_response["host_node_id"], runtime.node_id().to_string());
    assert_eq!(
        pair_response["host_capabilities"]["supported_tiers"],
        json!(["read_only", "dry_run", "gated"])
    );
    assert!(pair_response["host_capabilities"]["version"].is_string());
    assert!(pair_response["host_capabilities"]["os"].is_string());
    assert!(pair_response["host_capabilities"]["arch"].is_string());
    drop(connection);

    assert!(peers::is_authorized(host_dir.path(), &client_id));
    assert!(runtime.service().is_authorized(&client_id));
    let _keep_client_dir = &client_dir;

    // Reconnect without a pairing code: host.ping then host.doctor.
    let reconnected = connect(&endpoint, &host_addr).await;
    let ping = send_frame(
        &reconnected,
        &rpc_frame("req-ping", "read_only", "host.ping", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(ping["ok"], true, "{ping}");
    assert_eq!(ping["payload"]["pong"], true);

    let doctor = send_frame(
        &reconnected,
        &rpc_frame("req-doctor", "read_only", "host.doctor", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(doctor["ok"], true, "{doctor}");
    assert_eq!(doctor["payload"]["schema"], "abel-hostd.doctor.v1");
    assert_eq!(doctor["payload"]["identity_present"], true);
    assert!(doctor["payload"]["authorized_peer_count"].as_u64().unwrap() >= 1);
    assert_eq!(
        doctor["payload"]["node_id_prefix"]
            .as_str()
            .unwrap()
            .len(),
        8
    );

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_02_reused_pair_code_is_rejected_as_invalid() {
    let host_dir = TempDir::new("host-s02");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let ticket = runtime
        .service()
        .pairing()
        .open_ticket(
            host_dir.path(),
            &runtime.node_id().to_string(),
            120,
            None,
            None,
        )
        .unwrap();

    let (_client_a_dir, endpoint_a) = new_client("client-s02-a").await;
    let connection_a = connect(&endpoint_a, &host_addr).await;
    let first = send_frame(&connection_a, &pair_frame(&ticket.pair_token, "phone-a")).await;
    assert_eq!(first["ok"], true, "{first}");

    let (_client_b_dir, endpoint_b) = new_client("client-s02-b").await;
    let connection_b = connect(&endpoint_b, &host_addr).await;
    let second = send_frame(&connection_b, &pair_frame(&ticket.pair_token, "phone-b")).await;
    assert_eq!(second["ok"], false, "{second}");
    assert_eq!(second["error_code"], ERR_PAIR_CODE_INVALID);

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_03_expired_pair_code_returns_pair_code_expired() {
    let host_dir = TempDir::new("host-s03");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let ticket = runtime
        .service()
        .pairing()
        .open_ticket_for_duration(
            host_dir.path(),
            &runtime.node_id().to_string(),
            Duration::from_millis(150),
            None,
            None,
        )
        .unwrap();
    tokio::time::sleep(Duration::from_millis(300)).await;

    let (_client_dir, endpoint) = new_client("client-s03").await;
    let connection = connect(&endpoint, &host_addr).await;
    let response = send_frame(&connection, &pair_frame(&ticket.pair_token, "late-phone")).await;
    assert_eq!(response["ok"], false, "{response}");
    assert_eq!(response["error_code"], ERR_PAIR_CODE_EXPIRED);

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_04_three_wrong_attempts_burn_ticket_even_for_correct_code() {
    let host_dir = TempDir::new("host-s04");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let ticket = runtime
        .service()
        .pairing()
        .open_ticket(
            host_dir.path(),
            &runtime.node_id().to_string(),
            120,
            None,
            None,
        )
        .unwrap();
    let (client_dir, endpoint) = new_client("client-s04").await;
    let client_id = endpoint.id().to_string();
    let connection = connect(&endpoint, &host_addr).await;

    for attempt in 0..3 {
        let response = send_frame(
            &connection,
            &pair_frame(&format!("wrong-token-{attempt}"), "attacker"),
        )
        .await;
        assert_eq!(response["ok"], false);
        assert_eq!(response["error_code"], ERR_PAIR_CODE_INVALID);
    }
    let fourth = send_frame(&connection, &pair_frame(&ticket.pair_token, "too-late")).await;
    assert_eq!(fourth["ok"], false, "{fourth}");
    assert_eq!(fourth["error_code"], ERR_PAIR_CODE_INVALID);
    assert!(!peers::is_authorized(host_dir.path(), &client_id));
    let _keep = &client_dir;

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_05_unpaired_client_is_rejected_fail_closed() {
    let host_dir = TempDir::new("host-s05");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s05").await;
    let connection = connect(&endpoint, &host_addr).await;

    let response = send_frame(
        &connection,
        &rpc_frame("req-unpaired", "read_only", "host.ping", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(response["ok"], false, "{response}");
    assert_eq!(response["error_code"], ERR_PEER_UNAUTHORIZED);

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_06_revoke_denies_reconnecting_client_immediately() {
    let host_dir = TempDir::new("host-s06");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s06").await;
    let client_id = endpoint.id().to_string();

    pair_client(&runtime, host_dir.path(), &endpoint, &host_addr, "phone-s06").await;
    let before = connect(&endpoint, &host_addr).await;
    let ping_before = send_frame(
        &before,
        &rpc_frame("req-before", "read_only", "host.ping", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(ping_before["ok"], true, "{ping_before}");

    let outcome = peers::revoke(host_dir.path(), RevokeSelector::One(&client_id)).unwrap();
    assert_eq!(outcome.changed, 1);
    assert!(!peers::is_authorized(host_dir.path(), &client_id));

    let after = connect(&endpoint, &host_addr).await;
    let ping_after = send_frame(
        &after,
        &rpc_frame("req-after", "read_only", "host.ping", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(ping_after["ok"], false, "{ping_after}");
    assert_eq!(ping_after["error_code"], ERR_PEER_UNAUTHORIZED);

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_07_gated_request_without_preview_token_is_denied() {
    let host_dir = TempDir::new("host-s07");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s07").await;
    pair_client(&runtime, host_dir.path(), &endpoint, &host_addr, "phone-s07").await;
    let connection = connect(&endpoint, &host_addr).await;

    let missing = send_frame(
        &connection,
        &rpc_frame("req-gated-missing", "gated", "host.ping", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(missing["ok"], false, "{missing}");
    assert_eq!(missing["error_code"], ERR_PREVIEW_TOKEN_REQUIRED);

    let whitespace = send_frame(
        &connection,
        &rpc_frame(
            "req-gated-blank",
            "gated",
            "host.ping",
            json!({}),
            5_000,
            Some("   "),
        ),
    )
    .await;
    assert_eq!(whitespace["ok"], false, "{whitespace}");
    assert_eq!(whitespace["error_code"], ERR_PREVIEW_TOKEN_REQUIRED);

    let allowed = send_frame(
        &connection,
        &rpc_frame(
            "req-gated-ok",
            "gated",
            "host.ping",
            json!({}),
            5_000,
            Some("preview-token-ok"),
        ),
    )
    .await;
    assert_eq!(allowed["ok"], true, "{allowed}");

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_08_cancel_and_estop_interrupt_slow_tasks_without_leaks() {
    let host_dir = TempDir::new("host-s08");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s08").await;
    pair_client(&runtime, host_dir.path(), &endpoint, &host_addr, "phone-s08").await;
    let connection = connect(&endpoint, &host_addr).await;

    // CANCEL by request_id.
    let (mut slow_send, mut slow_recv) = connection.open_bi().await.unwrap();
    write_json_frame(
        &mut slow_send,
        &rpc_frame(
            "slow-cancel",
            "read_only",
            "host.sleep",
            json!({ "sleep_ms": 5000 }),
            4000,
            None,
        ),
    )
    .await
    .unwrap();
    let _ = slow_send.shutdown().await;
    assert!(
        wait_until(
            || runtime.service().in_flight_count() == 1,
            Duration::from_secs(3)
        )
        .await,
        "slow request should be registered in-flight"
    );
    let cancel = send_frame(&connection, &control_frame("CANCEL", Some("slow-cancel"))).await;
    assert_eq!(cancel["ok"], true, "{cancel}");
    assert_eq!(cancel["status"], ERR_CANCELLED);
    assert_eq!(cancel["cancelled_count"], 1);
    let slow_response = tokio::time::timeout(
        Duration::from_secs(2),
        read_json_frame(&mut slow_recv),
    )
    .await
    .expect("CANCEL interrupts slow task promptly")
    .unwrap()
    .unwrap();
    assert_eq!(slow_response["ok"], false, "{slow_response}");
    assert_eq!(slow_response["error_code"], ERR_CANCELLED);
    assert_eq!(slow_response["status"], ERR_CANCELLED);
    assert!(
        wait_until(
            || runtime.service().in_flight_count() == 0,
            Duration::from_secs(2)
        )
        .await,
        "no in-flight task leaks after CANCEL"
    );

    // ESTOP cancels all in-flight tasks.
    let mut slow_streams = Vec::new();
    for index in 0..2 {
        let (mut send, recv) = connection.open_bi().await.unwrap();
        write_json_frame(
            &mut send,
            &rpc_frame(
                &format!("slow-estop-{index}"),
                "read_only",
                "host.sleep",
                json!({ "sleep_ms": 5000 }),
                4000,
                None,
            ),
        )
        .await
        .unwrap();
        let _ = send.shutdown().await;
        slow_streams.push(recv);
    }
    assert!(
        wait_until(
            || runtime.service().in_flight_count() == 2,
            Duration::from_secs(3)
        )
        .await,
        "both slow requests should be in-flight before ESTOP"
    );
    let estop = send_frame(&connection, &control_frame("ESTOP", None)).await;
    assert_eq!(estop["ok"], true, "{estop}");
    assert_eq!(estop["status"], ERR_ESTOP_TRIGGERED);
    assert_eq!(estop["cancelled_count"], 2);
    for mut recv in slow_streams {
        let response = tokio::time::timeout(
            Duration::from_secs(2),
            read_json_frame(&mut recv),
        )
        .await
        .expect("ESTOP interrupts every slow task promptly")
        .unwrap()
        .unwrap();
        assert_eq!(response["ok"], false, "{response}");
        assert_eq!(response["error_code"], ERR_ESTOP_TRIGGERED);
        assert_eq!(response["status"], ERR_ESTOP_TRIGGERED);
    }
    assert!(
        wait_until(
            || runtime.service().in_flight_count() == 0,
            Duration::from_secs(2)
        )
        .await,
        "no in-flight task leaks after ESTOP"
    );

    runtime.shutdown().await;
}

#[test]
fn scenario_09_doctor_json_with_secrets_on_disk_never_leaks_them() {
    let tree = TempDir::new("doctor-s09");
    let config_dir = tree.path().join("xdg-config").join("abel-hostd");
    std::fs::create_dir_all(&config_dir).unwrap();
    let data_dir = tree.path().join("xdg-data");
    let cache_dir = tree.path().join("xdg-cache");
    std::fs::create_dir_all(&data_dir).unwrap();
    std::fs::create_dir_all(&cache_dir).unwrap();

    let identity = HostIdentity::load_or_create(&config_dir).unwrap();
    let private_hex = hex_encode(&identity.secret_key().to_bytes());
    peers::authorize(
        &config_dir,
        &"ab".repeat(32),
        "phone-s09",
        "2026-12-19T00:00:00Z",
    )
    .unwrap();
    let manager = PairingManager::new();
    let ticket = manager
        .open_ticket(&config_dir, &identity.node_id_string(), 120, None, None)
        .unwrap();

    let output = std::process::Command::new(env!("CARGO_BIN_EXE_abel-hostd"))
        .arg("--doctor")
        .arg("--json")
        .env("HOME", tree.path().join("home"))
        .env("XDG_CONFIG_HOME", tree.path().join("xdg-config"))
        .env("XDG_DATA_HOME", &data_dir)
        .env("XDG_CACHE_HOME", &cache_dir)
        .env_remove("ABEL_HOSTD_CONFIG")
        .env_remove("ABEL_HOSTD_CONFIG_PATH")
        .output()
        .expect("spawn abel-hostd --doctor --json");
    let stdout = String::from_utf8(output.stdout).unwrap();
    let stderr = String::from_utf8(output.stderr).unwrap();
    assert!(
        output.status.success(),
        "doctor exited with {:?}; stderr={stderr}",
        output.status.code()
    );
    let parsed: Value = serde_json::from_str(&stdout).expect("doctor stdout is valid JSON");
    assert_eq!(parsed["schema"], "abel-hostd.doctor.v1");
    assert_eq!(parsed["identity_present"], true);
    assert_eq!(parsed["node_id_prefix"].as_str().unwrap().len(), 8);
    assert_eq!(parsed["authorized_peer_count"], 1);
    assert_eq!(parsed["active_pairing_ticket"], true);
    assert_eq!(parsed["features"]["iroh_transport"], true);
    for forbidden in [private_hex.as_str(), ticket.pair_token.as_str()] {
        assert!(!stdout.contains(forbidden), "stdout leaked a secret");
        assert!(!stderr.contains(forbidden), "stderr leaked a secret");
    }
}

#[tokio::test]
async fn scenario_10_job_survives_client_disconnect_and_resumes_tail() {
    let host_dir = TempDir::new("host-s10");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s10").await;
    pair_client(&runtime, host_dir.path(), &endpoint, &host_addr, "phone-s10").await;
    let connection = connect(&endpoint, &host_addr).await;

    let cwd = host_dir.path().to_string_lossy().to_string();
    let script = "for i in 1 2 3 4; do printf \"tick-$i 中文日志-$i\\n\"; sleep 0.35; done; printf \"完成\\n\"";
    let argv = json!(["/bin/sh", "-c", script]);
    let preview = send_frame(
        &connection,
        &rpc_frame(
            "s10-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": argv, "cwd": cwd }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(preview["ok"], true, "{preview}");
    let preview_token = preview["payload"]["preview_token"]
        .as_str()
        .expect("preview_token is present")
        .to_string();

    let started = send_frame(
        &connection,
        &rpc_frame(
            "s10-start",
            "gated",
            "job.start",
            json!({
                "client_job_key": "loopback-job-s10",
                "argv": argv,
                "cwd": cwd,
            }),
            5_000,
            Some(&preview_token),
        ),
    )
    .await;
    assert_eq!(started["ok"], true, "{started}");
    assert_eq!(started["payload"]["state"], "RUNNING");
    let job_id = started["payload"]["job_id"]
        .as_str()
        .expect("job_id is present")
        .to_string();

    // Drop the active QUIC connection while the job is still running.
    connection.close(0u32.into(), b"client disconnect");
    drop(connection);

    // Reconnect with the same authorized identity on a brand new connection.
    let reconnected = connect(&endpoint, &host_addr).await;
    let status = tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            let response = send_frame(
                &reconnected,
                &rpc_frame(
                    "s10-status",
                    "read_only",
                    "job.status",
                    json!({ "job_id": job_id }),
                    5_000,
                    None,
                ),
            )
            .await;
            if response["ok"] == true && response["payload"]["state"] == "SUCCEEDED" {
                return response["payload"].clone();
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    })
    .await
    .expect("job reaches SUCCEEDED after client reconnect");
    assert_eq!(status["exit_code"], 0, "{status}");
    let log_bytes = status["log_bytes"].as_u64().expect("log_bytes is u64");

    let mut offset = 0u64;
    let mut collected = String::new();
    let mut last_eof = false;
    for _ in 0..500 {
        let tail = send_frame(
            &reconnected,
            &rpc_frame(
                "s10-tail",
                "read_only",
                "job.tail",
                json!({ "job_id": job_id, "offset": offset, "max_bytes": 9 }),
                5_000,
                None,
            ),
        )
        .await;
        assert_eq!(tail["ok"], true, "{tail}");
        let chunk = tail["payload"]["chunk"].as_str().expect("chunk is string");
        assert!(
            !chunk.contains('\u{FFFD}'),
            "tail chunk contains U+FFFD: {chunk:?}"
        );
        collected.push_str(chunk);
        offset = tail["payload"]["next_offset"].as_u64().expect("next_offset");
        last_eof = tail["payload"]["eof"] == true;
        if last_eof {
            break;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(last_eof, "tail never reached eof");
    assert_eq!(offset, log_bytes);
    assert!(collected.contains("tick-1 中文日志-1"), "{collected:?}");
    assert!(collected.contains("tick-4 中文日志-4"), "{collected:?}");
    assert!(collected.trim_end().ends_with("完成"), "{collected:?}");

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_11_job_argv_policy_enforced_over_loopback() {
    let host_dir = TempDir::new("host-s11");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s11").await;
    pair_client(&runtime, host_dir.path(), &endpoint, &host_addr, "phone-s11").await;
    let connection = connect(&endpoint, &host_addr).await;
    let cwd = host_dir.path().to_string_lossy().to_string();

    let hard_preview = send_frame(
        &connection,
        &rpc_frame(
            "s11-hard-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": ["sudo", "id"], "cwd": cwd }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(hard_preview["ok"], false, "{hard_preview}");
    assert_eq!(hard_preview["error_code"], ERR_ARGV_DENIED, "{hard_preview}");
    assert!(
        hard_preview["payload"].get("preview_token").is_none(),
        "{hard_preview}"
    );

    let hard_start = send_frame(
        &connection,
        &rpc_frame(
            "s11-hard-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "loopback-job-s11-hard",
                "argv": ["/bin/sh", "-c", "echo pwn > /etc/passwd"],
                "cwd": cwd,
            }),
            5_000,
            Some("arbitrary-token"),
        ),
    )
    .await;
    assert_eq!(hard_start["ok"], false, "{hard_start}");
    assert_eq!(hard_start["error_code"], ERR_ARGV_DENIED, "{hard_start}");

    let doctor = send_frame(
        &connection,
        &rpc_frame(
            "s11-doctor",
            "read_only",
            "host.doctor",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(doctor["ok"], true, "{doctor}");
    assert_eq!(doctor["payload"]["argv_deny_hits"], 2, "{doctor}");
    let sample = doctor["payload"]["last_argv_deny_sample"]
        .as_str()
        .expect("deny sample is string");
    assert!(!sample.is_empty());
    assert!(sample.len() <= 64, "sample too long: {sample}");

    let python_argv = json!(["python3", "-c", "print(1)"]);
    let masked_start = send_frame(
        &connection,
        &rpc_frame(
            "s11-masked-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "loopback-job-s11-py",
                "argv": python_argv,
                "cwd": cwd,
            }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(masked_start["ok"], false, "{masked_start}");
    assert_eq!(
        masked_start["error_code"], ERR_PREVIEW_TOKEN_REQUIRED,
        "{masked_start}"
    );

    let preview = send_frame(
        &connection,
        &rpc_frame(
            "s11-preview",
            "read_only",
            "job.preview",
            json!({ "argv": python_argv, "cwd": cwd }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(preview["ok"], true, "{preview}");
    let preview_token = preview["payload"]["preview_token"]
        .as_str()
        .expect("preview_token is present")
        .to_string();

    let started = send_frame(
        &connection,
        &rpc_frame(
            "s11-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "loopback-job-s11-py",
                "argv": python_argv,
                "cwd": cwd,
            }),
            5_000,
            Some(&preview_token),
        ),
    )
    .await;
    assert_eq!(started["ok"], true, "{started}");
    let job_id = started["payload"]["job_id"]
        .as_str()
        .expect("job_id is present")
        .to_string();
    let status = tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            let response = send_frame(
                &connection,
                &rpc_frame(
                    "s11-status",
                    "read_only",
                    "job.status",
                    json!({ "job_id": job_id }),
                    5_000,
                    None,
                ),
            )
            .await;
            if response["ok"] == true && response["payload"]["state"] == "SUCCEEDED" {
                return response["payload"].clone();
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    })
    .await
    .expect("python job reaches SUCCEEDED");
    assert_eq!(status["exit_code"], 0, "{status}");

    let doctor_after = send_frame(
        &connection,
        &rpc_frame(
            "s11-doctor-after",
            "read_only",
            "host.doctor",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(doctor_after["payload"]["argv_deny_hits"], 2, "{doctor_after}");

    runtime.shutdown().await;
}

#[tokio::test]
async fn scenario_12_host_manifest_reports_config_paths_and_soft_params() {
    let host_dir = TempDir::new("host-s12");
    let workspace = host_dir.path().join("workspace");
    std::fs::create_dir_all(&workspace).unwrap();
    let workspace_text = workspace.to_string_lossy().replace('\\', "\\\\");
    let config = format!(
        "{{\"schema\":\"abel-hostd.config.v1\",\"label\":\"巡检主机\",\"allowed_dirs\":[\"{}\"],\"advertise_addrs\":[],\"workspace_dir\":\"{}\",\"soft_params\":{{\"default_max_runtime_sec\":99999,\"max_active_jobs\":99,\"max_log_bytes\":1,\"default_tail_bytes\":9999999,\"job_gc_max_age_ms\":1,\"job_gc_max_total_bytes\":1}}}}",
        workspace_text, workspace_text
    );
    std::fs::write(host_dir.path().join("hostd_config.json"), config).unwrap();
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s12").await;
    pair_client(&runtime, host_dir.path(), &endpoint, &host_addr, "phone-s12").await;
    let connection = connect(&endpoint, &host_addr).await;

    let manifest = send_frame(
        &connection,
        &rpc_frame("s12-manifest", "read_only", "host.manifest", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(manifest["ok"], true, "{manifest}");
    let payload = &manifest["payload"];
    assert_eq!(payload["schema"], "abel-hostd.manifest.v1");
    assert_eq!(payload["schema_version"], 1);
    assert_eq!(payload["product"], "abel-hostd");
    assert_eq!(payload["version"], abel_hostd::version());
    assert_eq!(payload["hostd_version"], abel_hostd::version());
    assert_eq!(payload["protocol_version"], PROTOCOL_VERSION);
    assert_eq!(payload["host_label"], "巡检主机");
    assert!(payload["os"].as_str().map(|value| !value.is_empty()).unwrap_or(false));
    assert!(payload["arch"].as_str().map(|value| !value.is_empty()).unwrap_or(false));

    let tools = payload["tools"].as_object().expect("tools object");
    for tool in ["git", "python3", "node", "cargo", "rustc", "docker", "grep", "rg", "sh", "bash"] {
        assert!(tools.get(tool).map(|value| value.is_boolean()).unwrap_or(false), "missing tool {tool}: {manifest}");
    }
    let rpcs = payload["rpcs"].as_array().expect("rpcs array");
    for expected in [
        "host.ping",
        "host.doctor",
        "host.manifest",
        "job.preview",
        "job.start",
        "job.status",
        "job.tail",
        "job.list",
        "job.cancel",
    ] {
        let found = rpcs.iter().any(|entry| {
            entry["tool_id"] == expected
                && entry["effect_tier"].as_str().map(|tier| !tier.is_empty()).unwrap_or(false)
        });
        assert!(found, "missing rpc {expected}: {manifest}");
    }
    assert_eq!(payload["security_invariants"]["two_tier_argv_policy"], true);
    assert_eq!(payload["security_invariants"]["fail_closed_approval"], true);
    assert_eq!(payload["security_invariants"]["hard_clamps_enforced"], true);

    let soft = &payload["soft_params"];
    let expected_soft: [(&str, i64, i64, i64, i64); 6] = [
        ("default_max_runtime_sec", 7_200, 1_800, 10, 7_200),
        ("max_active_jobs", 8, 4, 1, 8),
        ("max_log_bytes", 1024 * 1024, 10 * 1024 * 1024, 1024 * 1024, 64 * 1024 * 1024),
        ("default_tail_bytes", 32_768, 16_384, 1024, 32_768),
        ("job_gc_max_age_ms", 24 * 60 * 60 * 1_000, 7 * 24 * 60 * 60 * 1_000, 24 * 60 * 60 * 1_000, 30 * 24 * 60 * 60 * 1_000),
        ("job_gc_max_total_bytes", 50 * 1024 * 1024, 200 * 1024 * 1024, 50 * 1024 * 1024, 1024 * 1024 * 1024),
    ];
    for (name, effective, default, min, max) in expected_soft {
        assert_eq!(soft[name]["effective"], effective, "{name}: {manifest}");
        assert_eq!(soft[name]["default"], default, "{name}: {manifest}");
        assert_eq!(soft[name]["min"], min, "{name}: {manifest}");
        assert_eq!(soft[name]["max"], max, "{name}: {manifest}");
        assert_eq!(soft[name]["clamped"], true, "{name}: {manifest}");
    }

    let resolved = &payload["resolved_paths"];
    let host_dir_text = host_dir.path().to_string_lossy().to_string();
    assert_eq!(resolved["config_dir"].as_str().unwrap(), host_dir_text);
    assert_eq!(resolved["state_dir"].as_str().unwrap(), host_dir_text);
    let canonical_workspace = std::fs::canonicalize(&workspace).unwrap();
    assert_eq!(
        resolved["workspace_dir"].as_str().unwrap(),
        canonical_workspace.to_string_lossy()
    );
    let allowed_roots_count = resolved["allowed_roots_count"].as_u64().expect("allowed_roots_count");
    assert!(allowed_roots_count >= 1);
    assert_eq!(resolved["allowed_roots"].as_u64(), Some(allowed_roots_count));
    assert_eq!(resolved["bind_addr"], "127.0.0.1:0");

    let doctor = send_frame(
        &connection,
        &rpc_frame("s12-doctor", "read_only", "host.doctor", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(doctor["ok"], true, "{doctor}");
    assert_eq!(resolved["data_dir"], doctor["payload"]["paths"]["data_dir"], "{doctor}");
    assert_eq!(resolved["doctor_cache_dir"], doctor["payload"]["paths"]["cache_dir"], "{doctor}");
    assert_eq!(resolved["config_dir"], doctor["payload"]["paths"]["config_dir"], "{doctor}");
    assert_eq!(resolved["state_dir"], doctor["payload"]["resolved_paths"]["state_dir"], "{doctor}");
    assert_eq!(resolved["workspace_dir"], doctor["payload"]["resolved_paths"]["workspace_dir"], "{doctor}");
    assert_eq!(resolved["allowed_roots"], doctor["payload"]["resolved_paths"]["allowed_roots"], "{doctor}");
    assert_eq!(resolved["allowed_roots_count"], doctor["payload"]["resolved_paths"]["allowed_roots_count"], "{doctor}");
    assert_eq!(resolved["bind_addr"], doctor["payload"]["resolved_paths"]["bind_addr"], "{doctor}");
    assert_eq!(payload["soft_params"], doctor["payload"]["soft_params"], "{doctor}");

    let cwd = canonical_workspace.to_string_lossy().to_string();
    let preview = send_frame(
        &connection,
        &rpc_frame(
            "s12-preview",
            "read_only",
            "job.preview",
            json!({ "argv": ["/bin/echo", "ok"], "cwd": cwd }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(preview["ok"], true, "{preview}");
    assert_eq!(preview["payload"]["max_runtime_sec"], 7_200, "{preview}");

    runtime.shutdown().await;
}

fn ext_loopback_manifest(ext_id: &str, version: &str) -> String {
    json!({
        "schema_version": 1,
        "ext_id": ext_id,
        "version": version,
        "entrypoint": "run.sh",
        "effect_tier": "read_only",
        "timeout_ms": 5000,
        "description": "loopback extension",
    })
    .to_string()
}

fn ext_loopback_stage_args(ext_id: &str, version: &str, script: &str) -> Value {
    json!({
        "ext_id": ext_id,
        "version": version,
        "files": [
            {
                "path": "extension.json",
                "content": ext_loopback_manifest(ext_id, version),
                "executable": false,
            },
            {
                "path": "run.sh",
                "content": script,
                "executable": true,
            },
        ],
    })
}

async fn ext_loopback_preview(
    connection: &Connection,
    prefix: &str,
    action: &str,
    mut args: Value,
) -> String {
    args.as_object_mut()
        .expect("preview args object")
        .insert("action".to_string(), json!(action));
    let response = send_frame(
        connection,
        &rpc_frame(
            &format!("{prefix}-preview"),
            "dry_run",
            "ext.preview",
            args,
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(response["ok"], true, "ext.preview failed: {response}");
    response["payload"]["preview_token"]
        .as_str()
        .expect("preview token string")
        .to_string()
}

async fn ext_loopback_stage_verify_promote(
    connection: &Connection,
    prefix: &str,
    ext_id: &str,
    version: &str,
    script: &str,
) -> String {
    let stage_args = ext_loopback_stage_args(ext_id, version, script);
    let token = ext_loopback_preview(connection, &format!("{prefix}-stage"), "ext.stage", stage_args.clone()).await;
    let staged = send_frame(
        connection,
        &rpc_frame(
            &format!("{prefix}-stage-call"),
            "gated",
            "ext.stage",
            stage_args,
            5_000,
            Some(&token),
        ),
    )
    .await;
    assert_eq!(staged["ok"], true, "ext.stage failed: {staged}");
    assert_eq!(staged["payload"]["staged_files"], 2, "{staged}");

    let verify = send_frame(
        connection,
        &rpc_frame(
            &format!("{prefix}-verify"),
            "read_only",
            "ext.verify",
            json!({ "ext_id": ext_id, "version": version }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(verify["ok"], true, "ext.verify failed: {verify}");
    let package_sha256 = verify["payload"]["package_sha256"]
        .as_str()
        .expect("package_sha256 string")
        .to_string();
    assert_eq!(package_sha256.len(), 64);
    assert!(package_sha256.bytes().all(|byte| byte.is_ascii_hexdigit()));

    let promote_args = json!({
        "ext_id": ext_id,
        "version": version,
        "expected_sha256": package_sha256,
    });
    let token = ext_loopback_preview(
        connection,
        &format!("{prefix}-promote"),
        "ext.promote",
        promote_args.clone(),
    )
    .await;
    let promoted = send_frame(
        connection,
        &rpc_frame(
            &format!("{prefix}-promote-call"),
            "gated",
            "ext.promote",
            promote_args,
            5_000,
            Some(&token),
        ),
    )
    .await;
    assert_eq!(promoted["ok"], true, "ext.promote failed: {promoted}");
    assert_eq!(promoted["payload"]["active_version"], version);
    package_sha256
}

#[tokio::test]
async fn scenario_13_extensions_lifecycle_over_loopback() {
    let host_dir = TempDir::new("host-s13");
    let mut runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("client-s13").await;
    pair_client(&runtime, host_dir.path(), &endpoint, &host_addr, "phone-s13").await;
    let connection = connect(&endpoint, &host_addr).await;

    let ext_id = "loop-ext";
    let v1 = "1.0.0";
    let v2 = "2.0.0";
    let script_v1 = "#!/bin/sh\ninput=$(cat)\nprintf '{\"version\":\"v1\",\"input\":%s}\\n' \"$input\"\n";
    let script_v2 = "#!/bin/sh\ninput=$(cat)\nprintf '{\"version\":\"v2\",\"input\":%s}\\n' \"$input\"\n";

    let sha_v1 = ext_loopback_stage_verify_promote(&connection, "s13-v1", ext_id, v1, script_v1).await;

    let manifest = send_frame(
        &connection,
        &rpc_frame("s13-manifest", "read_only", "host.manifest", json!({}), 5_000, None),
    )
    .await;
    assert_eq!(manifest["ok"], true, "{manifest}");
    assert_eq!(
        manifest["payload"]["security_invariants"]["extensions_sha256_locked"],
        true,
        "{manifest}"
    );
    let extensions = manifest["payload"]["extensions"]
        .as_array()
        .expect("manifest extensions array");
    let prefix = &sha_v1[..12];
    assert!(
        extensions.iter().any(|entry| {
            entry["ext_id"] == ext_id
                && entry["active_version"] == v1
                && entry["effect_tier"] == "read_only"
                && entry["package_sha256_prefix"] == prefix
        }),
        "manifest missing activated extension: {manifest}"
    );

    let invoke_v1 = send_frame(
        &connection,
        &rpc_frame(
            "s13-invoke-v1",
            "read_only",
            "ext.invoke",
            json!({ "ext_id": ext_id, "input": { "msg": "hello" } }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(invoke_v1["ok"], true, "{invoke_v1}");
    assert_eq!(invoke_v1["payload"]["ok"], true, "{invoke_v1}");
    assert_eq!(invoke_v1["payload"]["version"], v1, "{invoke_v1}");
    assert_eq!(invoke_v1["payload"]["exit_code"], 0, "{invoke_v1}");
    assert_eq!(invoke_v1["payload"]["output"]["version"], "v1", "{invoke_v1}");
    assert_eq!(invoke_v1["payload"]["output"]["input"]["msg"], "hello", "{invoke_v1}");

    let active_script = host_dir
        .path()
        .join("extensions/active")
        .join(ext_id)
        .join(v1)
        .join("run.sh");
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mut permissions = std::fs::metadata(&active_script)
            .expect("active script metadata")
            .permissions();
        permissions.set_mode(0o700);
        std::fs::set_permissions(&active_script, permissions).expect("make active script writable");
    }
    let original_script = std::fs::read_to_string(&active_script).expect("read active script");
    let mut tampered_script = original_script.clone();
    tampered_script.push_str("# loopback-tamper\n");
    std::fs::write(&active_script, tampered_script).expect("tamper active script");
    let tampered = send_frame(
        &connection,
        &rpc_frame(
            "s13-invoke-tampered",
            "read_only",
            "ext.invoke",
            json!({ "ext_id": ext_id, "input": { "msg": "blocked" } }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(tampered["ok"], false, "{tampered}");
    assert_eq!(
        tampered["error_code"].as_str(),
        Some(abel_hostd::rpc::ERR_EXT_INTEGRITY_FAILED),
        "{tampered}"
    );

    std::fs::write(&active_script, &original_script).expect("restore active script");
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mut permissions = std::fs::metadata(&active_script)
            .expect("active script metadata")
            .permissions();
        permissions.set_mode(0o500);
        std::fs::set_permissions(&active_script, permissions).expect("restore entrypoint mode");
    }

    let sha_v2 = ext_loopback_stage_verify_promote(&connection, "s13-v2", ext_id, v2, script_v2).await;
    assert_ne!(sha_v1, sha_v2);
    let invoke_v2 = send_frame(
        &connection,
        &rpc_frame(
            "s13-invoke-v2",
            "read_only",
            "ext.invoke",
            json!({ "ext_id": ext_id, "input": { "msg": "v2" } }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(invoke_v2["ok"], true, "{invoke_v2}");
    assert_eq!(invoke_v2["payload"]["version"], v2, "{invoke_v2}");
    assert_eq!(invoke_v2["payload"]["output"]["version"], "v2", "{invoke_v2}");

    let rollback_args = json!({ "ext_id": ext_id });
    let token = ext_loopback_preview(&connection, "s13-rollback", "ext.rollback", rollback_args.clone()).await;
    let rolled_back = send_frame(
        &connection,
        &rpc_frame(
            "s13-rollback-call",
            "gated",
            "ext.rollback",
            rollback_args,
            5_000,
            Some(&token),
        ),
    )
    .await;
    assert_eq!(rolled_back["ok"], true, "{rolled_back}");
    assert_eq!(rolled_back["payload"]["active_version"], v1, "{rolled_back}");
    assert_eq!(rolled_back["payload"]["previous_version"], v2, "{rolled_back}");
    let invoke_after_rollback = send_frame(
        &connection,
        &rpc_frame(
            "s13-invoke-after-rollback",
            "read_only",
            "ext.invoke",
            json!({ "ext_id": ext_id, "input": { "msg": "rolled-back" } }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(invoke_after_rollback["ok"], true, "{invoke_after_rollback}");
    assert_eq!(
        invoke_after_rollback["payload"]["version"], v1,
        "{invoke_after_rollback}"
    );
    assert_eq!(
        invoke_after_rollback["payload"]["output"]["version"], "v1",
        "{invoke_after_rollback}"
    );
    assert_eq!(
        invoke_after_rollback["payload"]["output"]["input"]["msg"], "rolled-back",
        "{invoke_after_rollback}"
    );

    runtime.shutdown().await;
}
