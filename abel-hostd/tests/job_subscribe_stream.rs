#![cfg(feature = "iroh-transport")]

//! Streaming `job.subscribe` loopback coverage (S1-T2 / S1-T3 / S1-T4).

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use abel_hostd::identity::HostIdentity;
use abel_hostd::rpc::{
    read_json_frame, write_json_frame, ALPN, ERR_INVALID_REQUEST, ERR_JOB_NOT_FOUND,
    PROTOCOL_VERSION,
};
use abel_hostd::transport::{bind_endpoint, EndpointMode, HostRuntime};
use iroh::endpoint::{Connection, RecvStream, SendStream};
use iroh::Endpoint;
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
            "abel-hostd-subscribe-{label}-{}-{nonce}-{count}",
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

struct Harness {
    _host_dir: TempDir,
    _client_dir: TempDir,
    runtime: HostRuntime,
    _endpoint: Endpoint,
    connection: Connection,
    cwd: String,
}

impl Harness {
    async fn shutdown(mut self) {
        self.runtime.shutdown().await;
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

async fn start_harness(label: &str) -> Harness {
    let host_dir = TempDir::new(&format!("{label}-host"));
    let runtime = HostRuntime::start(host_dir.path().to_path_buf(), EndpointMode::Local)
        .await
        .expect("host runtime starts locally");
    let host_addr = runtime.addr();
    let client_dir = TempDir::new(&format!("{label}-client"));
    let identity = HostIdentity::load_or_create(client_dir.path()).expect("client identity");
    let endpoint = bind_endpoint(&identity, EndpointMode::Local)
        .await
        .expect("client endpoint binds locally");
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
        .expect("pairing ticket opens");
    let connection = tokio::time::timeout(
        Duration::from_secs(10),
        endpoint.connect(host_addr.clone(), ALPN),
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
        }),
    )
    .await;
    assert_eq!(pair["ok"], true, "pairing failed: {pair}");
    Harness {
        cwd: host_dir.path().to_string_lossy().to_string(),
        _host_dir: host_dir,
        _client_dir: client_dir,
        runtime,
        _endpoint: endpoint,
        connection,
    }
}

async fn start_job(harness: &Harness, key: &str, script: &str) -> String {
    let preview = send_frame(
        &harness.connection,
        &rpc_frame(
            &format!("{key}-preview"),
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", script], "cwd": harness.cwd }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(preview["ok"], true, "preview failed: {preview}");
    let token = preview["payload"]["preview_token"]
        .as_str()
        .expect("preview token")
        .to_string();
    let start = send_frame(
        &harness.connection,
        &rpc_frame(
            &format!("{key}-start"),
            "gated",
            "job.start",
            json!({
                "client_job_key": key,
                "argv": ["/bin/sh", "-c", script],
                "cwd": harness.cwd,
            }),
            5_000,
            Some(&token),
        ),
    )
    .await;
    assert_eq!(start["ok"], true, "start failed: {start}");
    start["payload"]["job_id"]
        .as_str()
        .expect("job id")
        .to_string()
}

async fn open_subscribe_raw(
    connection: &Connection,
    frame: &Value,
) -> (SendStream, RecvStream) {
    let (mut send, recv) = connection.open_bi().await.expect("open subscribe stream");
    write_json_frame(&mut send, frame)
        .await
        .expect("write subscribe frame");
    // Keep `send` alive in the caller until the server finishes the stream.
    (send, recv)
}

async fn open_subscribe(
    connection: &Connection,
    request_id: &str,
    job_id: &str,
    extra_args: Value,
) -> (SendStream, RecvStream) {
    let mut args = json!({ "job_id": job_id });
    if let (Some(target), Some(extra)) = (args.as_object_mut(), extra_args.as_object()) {
        for (key, value) in extra {
            target.insert(key.clone(), value.clone());
        }
    }
    let frame = rpc_frame(request_id, "read_only", "job.subscribe", args, 5_000, None);
    open_subscribe_raw(connection, &frame).await
}

async fn read_until_stream_end(recv: &mut RecvStream, idle_timeout: Duration) -> Vec<Value> {
    let mut frames = Vec::new();
    loop {
        match tokio::time::timeout(idle_timeout, read_json_frame(recv)).await {
            Ok(Ok(Some(value))) => frames.push(value),
            Ok(Ok(None)) => return frames,
            Ok(Err(error)) => panic!("invalid subscribe frame: {error:?}; frames={frames:?}"),
            Err(_) => panic!("timed out waiting for subscribe frame; frames={frames:?}"),
        }
    }
}

#[tokio::test]
async fn s1_t2_running_job_streams_multiple_chunks_then_terminal_eof() {
    let harness = start_harness("s1-t2").await;
    let job_id = start_job(
        &harness,
        "s1-t2-key",
        "printf 'line1\\n'; sleep 0.2; printf 'line2\\n'",
    )
    .await;
    let (_send, mut recv) = open_subscribe(
        &harness.connection,
        "s1-t2-sub",
        &job_id,
        json!({ "offset": 0, "max_bytes": 4096, "batch_ms": 20 }),
    )
    .await;
    let frames = read_until_stream_end(&mut recv, Duration::from_secs(10)).await;
    assert!(
        frames.len() >= 2,
        "expected multiple pushed frames ending with eof: {frames:?}"
    );
    let mut collected = String::new();
    let mut last_next_offset = 0u64;
    let mut chunk_frames = 0usize;
    let last = frames.last().unwrap();
    for frame in &frames {
        assert_eq!(frame["ok"], true, "{frame}");
        assert_eq!(frame["request_id"], "s1-t2-sub");
        let payload = &frame["payload"];
        assert_eq!(payload["job_id"], job_id);
        let offset = payload["offset"].as_u64().unwrap();
        let next_offset = payload["next_offset"].as_u64().unwrap();
        assert!(offset >= last_next_offset, "offsets must progress: {frames:?}");
        assert!(next_offset > offset, "each frame must advance: {frames:?}");
        last_next_offset = next_offset;
        let chunk = payload["chunk"].as_str().unwrap();
        assert!(payload["log_truncated"].is_boolean(), "{frame}");
        collected.push_str(chunk);
        if !std::ptr::eq(frame, last) {
            assert_eq!(payload["event"], "chunk", "{frame}");
            assert_eq!(payload["eof"], false, "{frame}");
            assert!(!chunk.is_empty(), "{frame}");
            chunk_frames += 1;
        }
    }
    assert_eq!(last["payload"]["event"], "eof");
    assert_eq!(last["payload"]["eof"], true);
    assert_eq!(last["payload"]["state"], "SUCCEEDED");
    assert!(
        chunk_frames >= 1,
        "expected at least two frames carrying chunks: {frames:?}"
    );
    assert_eq!(collected, "line1\nline2\n");
    harness.shutdown().await;
}

#[tokio::test]
async fn s1_t3_terminal_job_replays_then_eof_and_missing_job_returns_error() {
    let harness = start_harness("s1-t3").await;
    let job_id = start_job(&harness, "s1-t3-key", "printf 'done-log\\n'").await;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    loop {
        let status = send_frame(
            &harness.connection,
            &rpc_frame(
                "s1-t3-status",
                "read_only",
                "job.status",
                json!({ "job_id": job_id }),
                5_000,
                None,
            ),
        )
        .await;
        if status["ok"] == true && status["payload"]["state"] == "SUCCEEDED" {
            break;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "job did not reach SUCCEEDED: {status}"
        );
        tokio::time::sleep(Duration::from_millis(50)).await;
    }

    let (_send, mut recv) = open_subscribe(
        &harness.connection,
        "s1-t3-sub",
        &job_id,
        json!({ "offset": 0, "max_bytes": 32768 }),
    )
    .await;
    let frames = read_until_stream_end(&mut recv, Duration::from_secs(10)).await;
    assert_eq!(frames.len(), 1, "{frames:?}");
    let frame = &frames[0];
    assert_eq!(frame["ok"], true, "{frame}");
    assert_eq!(frame["payload"]["event"], "eof");
    assert_eq!(frame["payload"]["chunk"], "done-log\n");
    assert_eq!(frame["payload"]["eof"], true);
    assert_eq!(frame["payload"]["state"], "SUCCEEDED");
    assert_eq!(
        frame["payload"]["next_offset"],
        "done-log\n".len() as u64
    );

    // Unknown job id: single error frame then stream close.
    let (_send2, mut recv2) = open_subscribe(
        &harness.connection,
        "s1-t3-missing",
        "job-does-not-exist",
        json!({}),
    )
    .await;
    let frames = read_until_stream_end(&mut recv2, Duration::from_secs(10)).await;
    assert_eq!(frames.len(), 1, "{frames:?}");
    assert_eq!(frames[0]["ok"], false, "{frames:?}");
    assert_eq!(frames[0]["error_code"], ERR_JOB_NOT_FOUND);
    assert_eq!(frames[0]["status"], "ERROR");

    // Missing required job_id: INVALID_REQUEST error frame then close.
    let (_send3, mut recv3) = open_subscribe_raw(
        &harness.connection,
        &rpc_frame(
            "s1-t3-invalid",
            "read_only",
            "job.subscribe",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    let frames = read_until_stream_end(&mut recv3, Duration::from_secs(10)).await;
    assert_eq!(frames.len(), 1, "{frames:?}");
    assert_eq!(frames[0]["ok"], false, "{frames:?}");
    assert_eq!(frames[0]["error_code"], ERR_INVALID_REQUEST);
    harness.shutdown().await;
}

#[tokio::test]
async fn s1_t4_cancel_and_estop_terminate_stream_promptly() {
    let harness = start_harness("s1-t4").await;

    // Cancel path.
    let job_id = start_job(&harness, "s1-t4-cancel", "sleep 30").await;
    let (_send, mut recv) = open_subscribe(
        &harness.connection,
        "s1-t4-sub-cancel",
        &job_id,
        json!({ "batch_ms": 20 }),
    )
    .await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    let cancel_started = tokio::time::Instant::now();
    let cancel = send_frame(
        &harness.connection,
        &rpc_frame(
            "s1-t4-cancel",
            "read_only",
            "job.cancel",
            json!({ "job_id": job_id }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(cancel["ok"], true, "{cancel}");
    let frames = tokio::time::timeout(
        Duration::from_secs(3),
        read_until_stream_end(&mut recv, Duration::from_secs(3)),
    )
    .await
    .expect("cancel must close subscribe stream within 3s");
    assert!(cancel_started.elapsed() < Duration::from_secs(3));
    let last = frames.last().expect("eof frame");
    assert_eq!(last["payload"]["event"], "eof", "{frames:?}");
    assert_eq!(last["payload"]["eof"], true, "{frames:?}");
    assert_eq!(last["payload"]["state"], "CANCELED", "{frames:?}");

    // ESTOP path.
    let kill_job_id = start_job(&harness, "s1-t4-estop", "sleep 30").await;
    let (_send2, mut recv2) = open_subscribe(
        &harness.connection,
        "s1-t4-sub-estop",
        &kill_job_id,
        json!({ "batch_ms": 20 }),
    )
    .await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    let estop_started = tokio::time::Instant::now();
    let estop = send_frame(
        &harness.connection,
        &json!({
            "type": "ESTOP",
            "protocol_version": PROTOCOL_VERSION,
            "request_id": Value::Null,
        }),
    )
    .await;
    assert_eq!(estop["ok"], true, "{estop}");
    let frames = tokio::time::timeout(
        Duration::from_secs(3),
        read_until_stream_end(&mut recv2, Duration::from_secs(3)),
    )
    .await
    .expect("estop must close subscribe stream within 3s");
    assert!(estop_started.elapsed() < Duration::from_secs(3));
    let last = frames.last().expect("eof frame");
    assert_eq!(last["payload"]["event"], "eof", "{frames:?}");
    assert_eq!(last["payload"]["eof"], true, "{frames:?}");
    assert_eq!(
        last["payload"]["state"], "KILLED_BY_ESTOP",
        "{frames:?}"
    );
    harness.shutdown().await;
}
