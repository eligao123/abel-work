//! Local loopback Mars Ops proxy RPCs (`ops.*`).
//!
//! All upstream traffic is strictly pinned to `127.0.0.1:<ops_port>` using pure
//! `std::net::TcpStream` with zero redirects and bounded reads so paired Abel
//! Work clients can talk to the host's local Mars Ops instance over the
//! encrypted Iroh tunnel without cleartext LAN HTTP or manual token entry.
//!
//! Security invariant: tokens retrieved from `/api/v1/auth/local-bootstrap`
//! stay strictly in process memory for the single loopback upload request and
//! are never logged, formatted into errors, or returned in any RPC payload.

use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::time::{Duration, Instant};

use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};

use super::*;

pub const TOOL_OPS_HEALTH: &str = "ops.health";
pub const TOOL_OPS_OTA_LATEST: &str = "ops.ota_latest";
pub const TOOL_OPS_OTA_CHUNK: &str = "ops.ota_chunk";
pub const TOOL_OPS_UPLOAD_DIAGNOSTICS: &str = "ops.upload_diagnostics";

pub const ERR_OPS_UNAVAILABLE: &str = "OPS_UNAVAILABLE";
pub const ERR_OPS_INVALID_REQUEST: &str = "OPS_INVALID_REQUEST";
pub const ERR_OPS_UPSTREAM_ERROR: &str = "OPS_UPSTREAM_ERROR";

pub const DEFAULT_MARS_OPS_PORT: u16 = 9100;
pub const MAX_OPS_RESPONSE_BYTES: usize = 256 * 1024;
pub const MAX_DIAG_UPLOAD_BYTES: usize = 192 * 1024;
const MAX_HTTP_HEADER_BYTES: usize = 16 * 1024;
const LOOPBACK_TIMEOUT: Duration = Duration::from_secs(10);
const UPLOAD_TIMEOUT: Duration = Duration::from_secs(20);
const MAX_APK_BYTES: usize = 250 * 1024 * 1024;
const OTA_CHUNK_BYTES: usize = 180 * 1024;
const OTA_CACHE_WINDOW: Duration = Duration::from_secs(120);

pub(super) struct OtaArtifact {
    port: u16,
    release_id: u64,
    sha256: String,
    bytes: Vec<u8>,
    last_access: Instant,
}

pub(super) fn default_ops_port() -> u16 {
    std::env::var("MARS_OPS_PORT")
        .ok()
        .and_then(|raw| raw.trim().parse::<u16>().ok())
        .filter(|port| *port >= 1024)
        .unwrap_or(DEFAULT_MARS_OPS_PORT)
}

#[derive(Debug)]
struct LoopbackHttpResponse {
    status: u16,
    body: Vec<u8>,
}

#[derive(Debug)]
enum LoopbackHttpError {
    Unavailable,
    RedirectRejected(u16),
    ResponseTooLarge,
    Protocol(String),
}

impl LoopbackHttpError {
    fn into_rpc_response(self, request_id: &str) -> RpcResponse {
        match self {
            Self::Unavailable => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_UNAVAILABLE,
                "local Mars Ops service is unavailable",
            ),
            Self::RedirectRejected(status) => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                &format!("local Mars Ops returned unexpected redirect status {status}"),
            ),
            Self::ResponseTooLarge => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                "local Mars Ops response exceeded size limit",
            ),
            Self::Protocol(message) => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                &message,
            ),
        }
    }
}

fn is_valid_target_segment(raw: &str) -> bool {
    !raw.is_empty()
        && raw.len() <= 32
        && raw
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
}

fn is_valid_header_token(raw: &str) -> bool {
    !raw.is_empty() && raw.bytes().all(|byte| (0x21..=0x7e).contains(&byte))
}

fn find_header_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|window| window == b"\r\n\r\n")
}

fn decode_chunked_body(raw: &[u8], max_bytes: usize) -> Result<Vec<u8>, LoopbackHttpError> {
    let mut out = Vec::new();
    let mut cursor = 0usize;
    loop {
        let Some(rel_end) = raw[cursor..].windows(2).position(|window| window == b"\r\n") else {
            return Err(LoopbackHttpError::Protocol(
                "malformed chunked response from local Mars Ops".to_string(),
            ));
        };
        let size_line = std::str::from_utf8(&raw[cursor..cursor + rel_end]).map_err(|_| {
            LoopbackHttpError::Protocol("invalid chunk size encoding".to_string())
        })?;
        let size_hex = size_line.split(';').next().unwrap_or("").trim();
        let chunk_len = usize::from_str_radix(size_hex, 16).map_err(|_| {
            LoopbackHttpError::Protocol("invalid chunk size value".to_string())
        })?;
        cursor += rel_end + 2;
        if chunk_len == 0 {
            break;
        }
        if out.len().saturating_add(chunk_len) > max_bytes {
            return Err(LoopbackHttpError::ResponseTooLarge);
        }
        if raw.len().saturating_sub(cursor) < chunk_len + 2 {
            return Err(LoopbackHttpError::Protocol(
                "truncated chunked response from local Mars Ops".to_string(),
            ));
        }
        out.extend_from_slice(&raw[cursor..cursor + chunk_len]);
        cursor += chunk_len;
        if &raw[cursor..cursor + 2] != b"\r\n" {
            return Err(LoopbackHttpError::Protocol(
                "invalid chunk terminator from local Mars Ops".to_string(),
            ));
        }
        cursor += 2;
    }
    Ok(out)
}

/// Strictly pinned loopback HTTP/1.1 client (`127.0.0.1:<port>`, no redirects,
/// bounded read). Uses only `std::net::TcpStream` so `abel-hostd` adds zero
/// dependencies.
fn loopback_http_request(
    port: u16,
    method: &str,
    path: &str,
    extra_headers: &[(&str, &str)],
    body: Option<&[u8]>,
    timeout: Duration,
) -> Result<LoopbackHttpResponse, LoopbackHttpError> {
    loopback_http_request_bounded(port, method, path, extra_headers, body, timeout, MAX_OPS_RESPONSE_BYTES)
}

fn loopback_http_request_bounded(
    port: u16,
    method: &str,
    path: &str,
    extra_headers: &[(&str, &str)],
    body: Option<&[u8]>,
    timeout: Duration,
    max_body_bytes: usize,
) -> Result<LoopbackHttpResponse, LoopbackHttpError> {
    if port < 1024 {
        return Err(LoopbackHttpError::Unavailable);
    }
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let mut stream = TcpStream::connect_timeout(&addr, timeout)
        .map_err(|_| LoopbackHttpError::Unavailable)?;
    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_write_timeout(Some(timeout));

    let mut request = String::with_capacity(256);
    request.push_str(method);
    request.push(' ');
    request.push_str(path);
    request.push_str(" HTTP/1.1\r\n");
    request.push_str(&format!("Host: 127.0.0.1:{port}\r\n"));
    request.push_str("Connection: close\r\n");
    for (name, value) in extra_headers {
        request.push_str(name);
        request.push_str(": ");
        request.push_str(value);
        request.push_str("\r\n");
    }
    if let Some(payload) = body {
        request.push_str(&format!("Content-Length: {}\r\n", payload.len()));
    }
    request.push_str("\r\n");

    stream
        .write_all(request.as_bytes())
        .map_err(|_| LoopbackHttpError::Unavailable)?;
    if let Some(payload) = body {
        stream
            .write_all(payload)
            .map_err(|_| LoopbackHttpError::Unavailable)?;
    }
    let _ = stream.flush();

    let max_wire_bytes = MAX_HTTP_HEADER_BYTES + max_body_bytes + 4096;
    let mut raw = Vec::new();
    let mut chunk = [0u8; 8192];
    loop {
        let remaining = max_wire_bytes.saturating_sub(raw.len());
        if remaining == 0 {
            return Err(LoopbackHttpError::ResponseTooLarge);
        }
        let read_len = chunk.len().min(remaining);
        match stream.read(&mut chunk[..read_len]) {
            Ok(0) => break,
            Ok(n) => raw.extend_from_slice(&chunk[..n]),
            Err(err)
                if err.kind() == std::io::ErrorKind::Interrupted =>
            {
                continue
            }
            Err(err) => {
                return Err(LoopbackHttpError::Protocol(format!(
                    "failed reading from local Mars Ops: {}",
                    err.kind()
                )));
            }
        }
    }

    let Some(header_end) = find_header_end(&raw) else {
        return Err(LoopbackHttpError::Protocol(
            "incomplete HTTP headers from local Mars Ops".to_string(),
        ));
    };
    if header_end > MAX_HTTP_HEADER_BYTES {
        return Err(LoopbackHttpError::ResponseTooLarge);
    }
    let header_text = std::str::from_utf8(&raw[..header_end]).map_err(|_| {
        LoopbackHttpError::Protocol("non-UTF8 HTTP headers from local Mars Ops".to_string())
    })?;
    let mut lines = header_text.split("\r\n");
    let status_line = lines.next().unwrap_or("");
    let status = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|code| code.parse::<u16>().ok())
        .ok_or_else(|| {
            LoopbackHttpError::Protocol("invalid HTTP status line from local Mars Ops".to_string())
        })?;
    if (300..400).contains(&status) {
        return Err(LoopbackHttpError::RedirectRejected(status));
    }

    let mut is_chunked = false;
    let mut content_length: Option<usize> = None;
    for line in lines {
        if let Some((name, value)) = line.split_once(':') {
            let lower = name.trim().to_ascii_lowercase();
            let val = value.trim();
            if lower == "transfer-encoding" && val.to_ascii_lowercase().contains("chunked") {
                is_chunked = true;
            } else if lower == "content-length" {
                content_length = val.parse::<usize>().ok();
            }
        }
    }

    raw.drain(..header_end + 4);
    let body = if is_chunked {
        decode_chunked_body(&raw, max_body_bytes)?
    } else if let Some(expected) = content_length {
        if expected > max_body_bytes {
            return Err(LoopbackHttpError::ResponseTooLarge);
        }
        if raw.len() < expected {
            return Err(LoopbackHttpError::Protocol(
                "truncated HTTP body from local Mars Ops".to_string(),
            ));
        }
        raw.truncate(expected);
        raw
    } else {
        if raw.len() > max_body_bytes {
            return Err(LoopbackHttpError::ResponseTooLarge);
        }
        raw
    };

    Ok(LoopbackHttpResponse { status, body })
}

fn fetch_ota(
    port: u16,
    path: &str,
    max_bytes: usize,
    paired: bool,
) -> Result<LoopbackHttpResponse, LoopbackHttpError> {
    let response = loopback_http_request_bounded(port, "GET", path, &[], None, UPLOAD_TIMEOUT, max_bytes)?;
    if response.status != 401 || !paired {
        return Ok(response);
    }
    let bootstrap = loopback_http_request(port, "GET", "/api/v1/auth/local-bootstrap", &[], None, LOOPBACK_TIMEOUT)?;
    if bootstrap.status != 200 {
        return Ok(response);
    }
    let body = parse_json_object(&bootstrap.body)?;
    let Some(token) = body.get("token").and_then(Value::as_str).filter(|token| is_valid_header_token(token)) else {
        return Ok(response);
    };
    loopback_http_request_bounded(
        port, "GET", path, &[("X-Mars-Ops-Token", token)], None, UPLOAD_TIMEOUT, max_bytes,
    )
}

fn sanitize_release_object(raw: &Value) -> Option<Value> {
    let obj = raw.as_object()?;
    const ALLOWED_KEYS: &[&str] = &[
        "id",
        "flavor",
        "channel",
        "version_code",
        "version_name",
        "git_sha",
        "sha256",
        "size_bytes",
        "filename",
        "changelog",
        "published_at_ms",
        "download_path",
    ];
    let mut clean = Map::new();
    for key in ALLOWED_KEYS {
        if let Some(value) = obj.get(*key) {
            clean.insert((*key).to_string(), value.clone());
        }
    }
    Some(Value::Object(clean))
}

fn sanitize_report_summary(raw: &Value, token_to_scrub: &str) -> Option<Value> {
    let obj = raw.as_object()?;
    let id = obj.get("id").and_then(Value::as_i64).filter(|v| *v > 0)?;
    let scrub_str = |v: &str| -> String {
        if token_to_scrub.is_empty() {
            v.to_string()
        } else {
            v.replace(token_to_scrub, "[REDACTED]")
        }
    };
    let mut clean = Map::new();
    clean.insert("id".to_string(), json!(id));
    clean.insert("report_id".to_string(), json!(id));
    for key in [
        "session_count",
        "step_count",
        "transition_count",
        "diag_line_count",
    ] {
        let count = obj.get(key).and_then(Value::as_u64).unwrap_or(0);
        clean.insert(key.to_string(), json!(count));
    }
    if let Some(created) = obj.get("created_at_ms").and_then(Value::as_i64) {
        clean.insert("created_at_ms".to_string(), json!(created));
    }
    if let Some(source) = obj.get("source").and_then(Value::as_str) {
        clean.insert("source".to_string(), Value::String(scrub_str(source)));
    }
    if let Some(summary) = obj.get("summary").and_then(Value::as_str) {
        clean.insert("summary".to_string(), Value::String(scrub_str(summary)));
    }
    Some(Value::Object(clean))
}

fn parse_json_object(body: &[u8]) -> Result<Value, LoopbackHttpError> {
    let parsed: Value = serde_json::from_slice(body).map_err(|_| {
        LoopbackHttpError::Protocol("invalid JSON response from local Mars Ops".to_string())
    })?;
    if !parsed.is_object() {
        return Err(LoopbackHttpError::Protocol(
            "expected JSON object from local Mars Ops".to_string(),
        ));
    }
    Ok(parsed)
}

impl HostService {
    pub(super) async fn execute_ops_health(&self, request_id: &str) -> RpcResponse {
        let port = self.ops_port();
        let req_id = request_id.to_string();
        let outcome = tokio::task::spawn_blocking(move || {
            loopback_http_request(port, "GET", "/api/v1/health", &[], None, LOOPBACK_TIMEOUT)
        })
        .await;
        match outcome {
            Ok(Ok(response)) if response.status == 200 => match parse_json_object(&response.body) {
                Ok(health) => RpcResponse::ok(
                    &req_id,
                    json!({
                        "ops_port": port,
                        "healthy": true,
                        "health": health,
                    }),
                ),
                Err(err) => err.into_rpc_response(&req_id),
            },
            Ok(Ok(response)) => RpcResponse::error(
                &req_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                &format!("local Mars Ops health check returned HTTP {}", response.status),
            ),
            Ok(Err(err)) => err.into_rpc_response(&req_id),
            Err(_) => RpcResponse::error(
                &req_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                "local Mars Ops health check task failed",
            ),
        }
    }

    pub(super) async fn execute_ops_ota_latest(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let flavor = request
            .args
            .get("flavor")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        let channel = request
            .args
            .get("channel")
            .and_then(Value::as_str)
            .map(str::trim)
            .unwrap_or("");
        if !is_valid_target_segment(flavor) || !is_valid_target_segment(channel) {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_INVALID_REQUEST,
                "ops.ota_latest requires flavor and channel matching [A-Za-z0-9_-]{1,32}",
            );
        }

        let port = self.ops_port();
        let paired = peer.is_some_and(|id| self.is_authorized(id));
        let path = format!("/api/v1/ota/latest?flavor={flavor}&channel={channel}");
        let req_id = request_id.to_string();
        let outcome = tokio::task::spawn_blocking(move || {
            fetch_ota(port, &path, MAX_OPS_RESPONSE_BYTES, paired)
        })
        .await;

        match outcome {
            Ok(Ok(response)) if response.status == 200 => match parse_json_object(&response.body) {
                Ok(root) => {
                    if root.get("ok").and_then(Value::as_bool) != Some(true) {
                        return RpcResponse::error(
                            &req_id,
                            "ERROR",
                            ERR_OPS_UPSTREAM_ERROR,
                            "local Mars Ops returned unexpected OTA response",
                        );
                    }
                    let Some(release) = root.get("release").and_then(sanitize_release_object) else {
                        return RpcResponse::error(
                            &req_id,
                            "ERROR",
                            ERR_OPS_UPSTREAM_ERROR,
                            "local Mars Ops returned invalid OTA release payload",
                        );
                    };
                    RpcResponse::ok(
                        &req_id,
                        json!({
                            "found": true,
                            "paired_download": true,
                            "release": release,
                        }),
                    )
                }
                Err(err) => err.into_rpc_response(&req_id),
            },
            Ok(Ok(response)) if response.status == 404 => RpcResponse::ok(
                &req_id,
                json!({
                    "found": false,
                    "release": Value::Null,
                }),
            ),
            Ok(Ok(response)) => RpcResponse::error(
                &req_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                &format!("local Mars Ops OTA lookup returned HTTP {}", response.status),
            ),
            Ok(Err(err)) => err.into_rpc_response(&req_id),
            Err(_) => RpcResponse::error(
                &req_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                "local Mars Ops OTA lookup task failed",
            ),
        }
    }

    pub(super) async fn execute_ops_ota_chunk(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        if !peer.is_some_and(|id| self.is_authorized(id)) {
            return RpcResponse::error(request_id, "ERROR", ERR_PEER_UNAUTHORIZED, "paired peer required");
        }
        let args = &request.args;
        let size = args["size_bytes"].as_u64().and_then(|size| usize::try_from(size).ok())
            .filter(|size| (1..=MAX_APK_BYTES).contains(size));
        let offset = args["offset"].as_u64().and_then(|offset| usize::try_from(offset).ok());
        let release_id = args["release_id"].as_u64().filter(|id| *id > 0);
        let sha = args["sha256"].as_str().filter(|sha| sha.len() == 64 && sha.bytes().all(|b| b.is_ascii_hexdigit()));
        let (Some(size), Some(offset), Some(release_id), Some(sha)) = (size, offset, release_id, sha) else {
            return RpcResponse::error(request_id, "ERROR", ERR_OPS_INVALID_REQUEST, "invalid OTA artifact reference");
        };
        if offset >= size || offset % OTA_CHUNK_BYTES != 0 {
            return RpcResponse::error(request_id, "ERROR", ERR_OPS_INVALID_REQUEST, "invalid OTA chunk offset");
        }

        let cache = Arc::clone(&self.ota_artifact);
        let port = self.ops_port();
        let sha = sha.to_ascii_lowercase();
        let result = tokio::task::spawn_blocking(move || {
            let mut cached = cache.lock().map_err(|_| LoopbackHttpError::Unavailable)?;
            let matches = cached.as_ref().is_some_and(|entry| entry.port == port &&
                entry.release_id == release_id && entry.sha256 == sha && entry.bytes.len() == size &&
                entry.last_access.elapsed() < OTA_CACHE_WINDOW);
            if !matches {
                *cached = None;
                let path = format!("/api/v1/ota/releases/{release_id}/download");
                let response = fetch_ota(port, &path, size.max(4096), true)?;
                if response.status != 200 || response.body.len() != size ||
                    format!("{:x}", Sha256::digest(&response.body)) != sha
                {
                    return Err(LoopbackHttpError::Protocol("OTA artifact did not match the release".to_string()));
                }
                *cached = Some(OtaArtifact {
                    port, release_id, sha256: sha, bytes: response.body, last_access: Instant::now(),
                });
            }
            let entry = cached.as_mut().ok_or(LoopbackHttpError::Unavailable)?;
            entry.last_access = Instant::now();
            let end = (offset + OTA_CHUNK_BYTES).min(size);
            let chunk = crate::ticket::base64url_encode_nopad(&entry.bytes[offset..end]);
            if end == size {
                *cached = None;
            }
            Ok::<_, LoopbackHttpError>(json!({ "offset": offset, "data": chunk }))
        }).await;
        match result {
            Ok(Ok(payload)) => RpcResponse::ok(request_id, payload),
            Ok(Err(err)) => err.into_rpc_response(request_id),
            Err(_) => RpcResponse::error(request_id, "ERROR", ERR_OPS_UPSTREAM_ERROR, "OTA chunk task failed"),
        }
    }

    pub(super) async fn execute_ops_upload_diagnostics(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        if let Err(response) =
            self.authorize_watcher_mutation(peer, request_id, TOOL_OPS_UPLOAD_DIAGNOSTICS)
        {
            return response;
        }
        let Some(payload) = request.args.get("payload").filter(|value| value.is_object()) else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_INVALID_REQUEST,
                "ops.upload_diagnostics requires args.payload to be a JSON object",
            );
        };
        let encoded = match serde_json::to_vec(payload) {
            Ok(bytes) => bytes,
            Err(_) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_OPS_INVALID_REQUEST,
                    "ops.upload_diagnostics failed to encode payload",
                );
            }
        };
        if encoded.len() > MAX_DIAG_UPLOAD_BYTES {
            return RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_INVALID_REQUEST,
                "diagnostics payload exceeds the 192 KiB tunnel limit",
            );
        }

        let port = self.ops_port();
        let req_id = request_id.to_string();
        let outcome = tokio::task::spawn_blocking(move || -> Result<RpcResponse, LoopbackHttpError> {
            let bootstrap = loopback_http_request(
                port,
                "GET",
                "/api/v1/auth/local-bootstrap",
                &[],
                None,
                LOOPBACK_TIMEOUT,
            )?;
            if bootstrap.status != 200 {
                return Ok(RpcResponse::error(
                    &req_id,
                    "ERROR",
                    ERR_OPS_UPSTREAM_ERROR,
                    &format!(
                        "local Mars Ops bootstrap failed with HTTP {}",
                        bootstrap.status
                    ),
                ));
            }
            let bootstrap_json = parse_json_object(&bootstrap.body)?;
            let token = bootstrap_json
                .get("token")
                .and_then(Value::as_str)
                .map(str::trim)
                .unwrap_or("");
            if !is_valid_header_token(token) {
                return Ok(RpcResponse::error(
                    &req_id,
                    "ERROR",
                    ERR_OPS_UPSTREAM_ERROR,
                    "local Mars Ops bootstrap returned an unusable credential",
                ));
            }
            let upload = loopback_http_request(
                port,
                "POST",
                "/api/v1/diagnostics/upload",
                &[
                    ("Content-Type", "application/json; charset=utf-8"),
                    ("X-Mars-Ops-Token", token),
                ],
                Some(&encoded),
                UPLOAD_TIMEOUT,
            )?;
            if upload.status != 201 {
                return Ok(RpcResponse::error(
                    &req_id,
                    "ERROR",
                    ERR_OPS_UPSTREAM_ERROR,
                    &format!(
                        "local Mars Ops diagnostics upload returned HTTP {}",
                        upload.status
                    ),
                ));
            }
            let root = parse_json_object(&upload.body)?;
            if root.get("ok").and_then(Value::as_bool) != Some(true) {
                return Ok(RpcResponse::error(
                    &req_id,
                    "ERROR",
                    ERR_OPS_UPSTREAM_ERROR,
                    "local Mars Ops returned unexpected diagnostics upload response",
                ));
            }
            let Some(report) = root
                .get("report")
                .and_then(|value| sanitize_report_summary(value, token))
            else {
                return Ok(RpcResponse::error(
                    &req_id,
                    "ERROR",
                    ERR_OPS_UPSTREAM_ERROR,
                    "local Mars Ops returned invalid diagnostics report summary",
                ));
            };
            Ok(RpcResponse::ok(
                &req_id,
                json!({
                    "ok": true,
                    "report": report,
                }),
            ))
        })
        .await;

        match outcome {
            Ok(Ok(response)) => response,
            Ok(Err(err)) => err.into_rpc_response(request_id),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_OPS_UPSTREAM_ERROR,
                "local Mars Ops diagnostics upload task failed",
            ),
        }
    }
}
