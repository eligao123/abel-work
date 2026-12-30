#![cfg(feature = "iroh-transport")]

use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{SystemTime, UNIX_EPOCH};

use abel_hostd::rpc::{
    HostService, PairRequest, RpcRequest, ERR_OPS_INVALID_REQUEST, ERR_OPS_UNAVAILABLE,
    ERR_PEER_UNAUTHORIZED, MAX_DIAG_UPLOAD_BYTES, PROTOCOL_VERSION, TOOL_OPS_HEALTH,
    TOOL_OPS_OTA_CHUNK, TOOL_OPS_OTA_LATEST, TOOL_OPS_UPLOAD_DIAGNOSTICS,
};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

const TEST_TOKEN: &str = "fake-loopback-bootstrap-secret-do-not-leak";
const OTA_FIXTURE_BYTES: usize = 180 * 1024 + 19;

#[derive(Default)]
struct MockOpsState {
    seen_upload_token: Option<String>,
    seen_upload_body: Option<String>,
    bootstrap_calls: usize,
    ota_downloads: usize,
}

fn spawn_mock_ops() -> (u16, Arc<Mutex<MockOpsState>>) {
    let listener = TcpListener::bind(("127.0.0.1", 0)).expect("bind mock mars ops");
    let port = listener.local_addr().unwrap().port();
    let state = Arc::new(Mutex::new(MockOpsState::default()));
    let state_bg = Arc::clone(&state);

    thread::spawn(move || {
        for stream in listener.incoming() {
            let Ok(mut stream) = stream else { break };
            let mut buf = Vec::new();
            let mut tmp = [0u8; 4096];
            let header_end = loop {
                match stream.read(&mut tmp) {
                    Ok(0) => break None,
                    Ok(n) => {
                        buf.extend_from_slice(&tmp[..n]);
                        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                            break Some(pos);
                        }
                    }
                    Err(_) => break None,
                }
            };
            let Some(header_end) = header_end else {
                continue;
            };
            let header_text = String::from_utf8_lossy(&buf[..header_end]).to_string();
            let mut lines = header_text.split("\r\n");
            let req_line = lines.next().unwrap_or("");
            let mut parts = req_line.split_whitespace();
            let method = parts.next().unwrap_or("");
            let path = parts.next().unwrap_or("");

            let mut content_length = 0usize;
            let mut ops_token = None;
            for line in lines {
                if let Some((name, value)) = line.split_once(':') {
                    let lower = name.trim().to_ascii_lowercase();
                    if lower == "content-length" {
                        content_length = value.trim().parse::<usize>().unwrap_or(0);
                    } else if lower == "x-mars-ops-token" {
                        ops_token = Some(value.trim().to_string());
                    }
                }
            }
            let mut body = buf[header_end + 4..].to_vec();
            while body.len() < content_length {
                match stream.read(&mut tmp) {
                    Ok(0) => break,
                    Ok(n) => body.extend_from_slice(&tmp[..n]),
                    Err(_) => break,
                }
            }
            body.truncate(content_length);

            let (status, reason, resp_body) = match (method, path) {
                ("GET", "/api/v1/health") => (
                    200,
                    "OK",
                    json!({ "ok": true, "service": "mars-ops", "version": "test" }).to_string(),
                ),
                ("GET", "/api/v1/auth/local-bootstrap") => {
                    state_bg.lock().unwrap().bootstrap_calls += 1;
                    (
                        200,
                        "OK",
                        json!({ "ok": true, "token": TEST_TOKEN }).to_string(),
                    )
                }
                ("GET", "/api/v1/ota/latest?flavor=standard&channel=debug") => (
                    200,
                    "OK",
                    json!({
                        "ok": true,
                        "release": {
                            "id": 7,
                            "flavor": "standard",
                            "channel": "debug",
                            "version_code": 360,
                            "version_name": "3.6.0",
                            "git_sha": "abc1234",
                            "sha256": "0".repeat(64),
                            "size_bytes": 123456,
                            "filename": "mars.apk",
                            "changelog": "test release",
                            "published_at_ms": 1700000000000i64,
                            "download_path": "/api/v1/ota/releases/7/download",
                            "unexpected_secret": TEST_TOKEN
                        }
                    })
                    .to_string(),
                ),
                ("GET", "/api/v1/ota/latest?flavor=workstation&channel=release") => (
                    404,
                    "Not Found",
                    json!({ "ok": false, "error": "No OTA release found for target" }).to_string(),
                ),
                ("GET", "/api/v1/ota/releases/7/download") if ops_token.as_deref() == Some(TEST_TOKEN) => {
                    state_bg.lock().unwrap().ota_downloads += 1;
                    (200, "OK", "a".repeat(OTA_FIXTURE_BYTES))
                }
                ("GET", "/api/v1/ota/releases/7/download") => (401, "Unauthorized", String::new()),
                ("POST", "/api/v1/diagnostics/upload") => {
                    let mut guard = state_bg.lock().unwrap();
                    guard.seen_upload_token = ops_token.clone();
                    guard.seen_upload_body = Some(String::from_utf8_lossy(&body).to_string());
                    if ops_token.as_deref() != Some(TEST_TOKEN) {
                        (
                            401,
                            "Unauthorized",
                            json!({ "ok": false, "error": "unauthorized" }).to_string(),
                        )
                    } else {
                        (
                            201,
                            "Created",
                            json!({
                                "ok": true,
                                "report": {
                                    "id": 42,
                                    "session_count": 2,
                                    "step_count": 5,
                                    "transition_count": 3,
                                    "diag_line_count": 9,
                                    "created_at_ms": 1700000000001i64,
                                    "source": "app_upload",
                                    "summary": format!("echoed {TEST_TOKEN} should be scrubbed"),
                                    "api_token": TEST_TOKEN
                                }
                            })
                            .to_string(),
                        )
                    }
                }
                _ => (404, "Not Found", json!({ "ok": false }).to_string()),
            };

            let resp = format!(
                "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{resp_body}",
                resp_body.len()
            );
            let _ = stream.write_all(resp.as_bytes());
            let _ = stream.flush();
        }
    });

    (port, state)
}

fn temp_config_dir(tag: &str) -> std::path::PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("abel-ops-proxy-test-{tag}-{nanos}"));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn make_request(id: &str, tool_id: &str, effect_tier: &str, args: Value) -> RpcRequest {
    RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: id.to_string(),
        effect_tier: effect_tier.to_string(),
        tool_id: tool_id.to_string(),
        args,
        deadline_ms: 5_000,
        preview_token: None,
    }
}

fn pair_peer(service: &HostService, config_dir: &std::path::Path, peer_node_id: &str) {
    let ticket = service
        .pairing()
        .open_ticket(config_dir, service.host_node_id(), 60, None, None)
        .unwrap();
    let req = PairRequest {
        kind: "pair".to_string(),
        protocol_version: PROTOCOL_VERSION,
        pair_token: ticket.pair_token,
        device_label: "test-phone".to_string(),
        strongbox_pubkey_spki_b64: None,
    };
    let resp = service.handle_pair(peer_node_id, &req);
    assert!(resp.ok, "expected pair success: {resp:?}");
}

#[tokio::test]
async fn ops_health_ota_and_zero_token_upload_proxy() {
    let (port, mock_state) = spawn_mock_ops();
    let dir = temp_config_dir("happy");
    let service = HostService::new(dir.clone(), "a".repeat(64)).with_ops_port(port);
    let peer = "b".repeat(64);
    pair_peer(&service, &dir, &peer);

    // 1. ops.health
    let health_resp = service
        .execute_rpc_for_peer(
            Some(&peer),
            &make_request("req-health", TOOL_OPS_HEALTH, "read_only", json!({})),
        )
        .await;
    assert!(health_resp.ok, "expected ok health response: {health_resp:?}");
    let health_payload = &health_resp.payload;
    assert_eq!(health_payload["ops_port"], json!(port));
    assert_eq!(health_payload["healthy"], json!(true));
    assert_eq!(health_payload["health"]["service"], json!("mars-ops"));

    // 2. ops.ota_latest (200 found + strips unexpected fields)
    let ota_found = service
        .execute_rpc_for_peer(
            Some(&peer),
            &make_request(
                "req-ota-1",
                TOOL_OPS_OTA_LATEST,
                "read_only",
                json!({ "flavor": "standard", "channel": "debug" }),
            ),
        )
        .await;
    assert!(ota_found.ok, "expected ok ota found: {ota_found:?}");
    let ota_found_json = serde_json::to_string(&ota_found).unwrap();
    assert!(!ota_found_json.contains(TEST_TOKEN), "secret leaked in ota response");
    let ota_payload = &ota_found.payload;
    assert_eq!(ota_payload["found"], json!(true));
    assert_eq!(ota_payload["paired_download"], json!(true));
    assert_eq!(ota_payload["release"]["version_name"], json!("3.6.0"));
    assert!(ota_payload["release"].get("unexpected_secret").is_none());

    // 3. ops.ota_latest (404 not found)
    let ota_missing = service
        .execute_rpc_for_peer(
            Some(&peer),
            &make_request(
                "req-ota-2",
                TOOL_OPS_OTA_LATEST,
                "read_only",
                json!({ "flavor": "workstation", "channel": "release" }),
            ),
        )
        .await;
    assert!(ota_missing.ok);
    assert_eq!(ota_missing.payload["found"], json!(false));

    // 4. ops.ota_latest rejects path traversal flavor
    let ota_bad = service
        .execute_rpc_for_peer(
            Some(&peer),
            &make_request(
                "req-ota-bad",
                TOOL_OPS_OTA_LATEST,
                "read_only",
                json!({ "flavor": "../etc", "channel": "debug" }),
            ),
        )
        .await;
    assert!(!ota_bad.ok);
    assert_eq!(ota_bad.error_code.as_deref(), Some(ERR_OPS_INVALID_REQUEST));

    // 5. ops.upload_diagnostics rejects unauthenticated peer (fail-closed)
    let unauth = service
        .execute_rpc_for_peer(
            None,
            &make_request(
                "req-up-unauth",
                TOOL_OPS_UPLOAD_DIAGNOSTICS,
                "gated",
                json!({ "payload": { "source": "app_upload" } }),
            ),
        )
        .await;
    assert!(!unauth.ok);
    assert_eq!(unauth.error_code.as_deref(), Some(ERR_PEER_UNAUTHORIZED));

    // 6. ops.upload_diagnostics rejects oversized payload
    let big = "x".repeat(MAX_DIAG_UPLOAD_BYTES + 16);
    let too_big = service
        .execute_rpc_for_peer(
            Some(&peer),
            &make_request(
                "req-up-big",
                TOOL_OPS_UPLOAD_DIAGNOSTICS,
                "gated",
                json!({ "payload": { "summary": big } }),
            ),
        )
        .await;
    assert!(!too_big.ok);
    assert_eq!(too_big.error_code.as_deref(), Some(ERR_OPS_INVALID_REQUEST));

    // 7. ops.upload_diagnostics fetches loopback token, uploads, and NEVER leaks token
    let upload_resp = service
        .execute_rpc_for_peer(
            Some(&peer),
            &make_request(
                "req-up-ok",
                TOOL_OPS_UPLOAD_DIAGNOSTICS,
                "gated",
                json!({ "payload": { "source": "app_upload", "summary": "unit test" } }),
            ),
        )
        .await;
    assert!(upload_resp.ok, "expected ok upload: {upload_resp:?}");
    let serialized = serde_json::to_string(&upload_resp).unwrap();
    assert!(!serialized.contains(TEST_TOKEN), "bootstrap token leaked in RPC response!");
    let report = &upload_resp.payload["report"];
    assert_eq!(report["id"], json!(42));
    assert_eq!(report["report_id"], json!(42));
    assert_eq!(report["session_count"], json!(2));
    assert_eq!(report["step_count"], json!(5));
    assert!(report.get("api_token").is_none());

    let recorded = mock_state.lock().unwrap();
    assert_eq!(recorded.bootstrap_calls, 1);
    assert_eq!(recorded.seen_upload_token.as_deref(), Some(TEST_TOKEN));
    assert!(recorded
        .seen_upload_body
        .as_deref()
        .unwrap_or("")
        .contains("unit test"));

    let _ = std::fs::remove_dir_all(&dir);
}

#[tokio::test]
async fn paired_ota_download_checks_artifact_and_reuses_it_across_chunks() {
    let dir = temp_config_dir("ota-chunks");
    let peer = "d".repeat(64);
    let (port, state) = spawn_mock_ops();
    let service = HostService::new(dir.clone(), "c".repeat(64)).with_ops_port(port);
    pair_peer(&service, &dir, &peer);
    let fixture = vec![b'a'; OTA_FIXTURE_BYTES];
    let sha = format!("{:x}", Sha256::digest(&fixture));
    let request = |offset, digest: &str| make_request(
        "ota-chunk", TOOL_OPS_OTA_CHUNK, "read_only",
        json!({"release_id": 7, "offset": offset, "size_bytes": OTA_FIXTURE_BYTES, "sha256": digest}),
    );

    let unauthorized = service.execute_rpc(&request(0, &sha)).await;
    assert_eq!(unauthorized.error_code.as_deref(), Some(ERR_PEER_UNAUTHORIZED));
    let invalid = service.execute_rpc_for_peer(Some(&peer), &request(1, &sha)).await;
    assert_eq!(invalid.error_code.as_deref(), Some(ERR_OPS_INVALID_REQUEST));
    assert_eq!(state.lock().unwrap().ota_downloads, 0);

    let first = service.execute_rpc_for_peer(Some(&peer), &request(0, &sha)).await;
    let next = service.execute_rpc_for_peer(Some(&peer), &request(180 * 1024, &sha)).await;
    let mut received = Vec::new();
    for (response, offset) in [(first, 0), (next, 180 * 1024)] {
        assert!(response.ok, "expected OTA bytes: {:?}", response.error_code);
        assert_eq!(response.payload["offset"], json!(offset));
        received.extend(abel_hostd::ticket::base64url_decode_nopad(response.payload["data"].as_str().unwrap()).unwrap());
    }
    assert_eq!(received, fixture);
    assert_eq!(state.lock().unwrap().ota_downloads, 1);
    assert_eq!(state.lock().unwrap().bootstrap_calls, 1);
    let wrong = service.execute_rpc_for_peer(Some(&peer), &request(0, &"0".repeat(64))).await;
    assert!(!wrong.ok);
    assert!(wrong.payload.get("data").is_none());
    std::fs::remove_dir_all(dir).unwrap();
}

#[tokio::test]
async fn ops_health_returns_unavailable_when_port_closed() {
    let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
    let closed_port = listener.local_addr().unwrap().port();
    drop(listener);

    let dir = temp_config_dir("closed");
    let service = HostService::new(dir.clone(), "a".repeat(64)).with_ops_port(closed_port);
    let resp = service
        .execute_rpc_for_peer(
            None,
            &make_request("req-down", TOOL_OPS_HEALTH, "read_only", json!({})),
        )
        .await;
    assert!(!resp.ok);
    assert_eq!(resp.error_code.as_deref(), Some(ERR_OPS_UNAVAILABLE));
    let _ = std::fs::remove_dir_all(&dir);
}
