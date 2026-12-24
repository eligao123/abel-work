//! Wire protocol constants, length-prefixed JSON framing, endpoint parsing,
//! and fail-closed request/response validation shared with abel-hostd.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use iroh::{EndpointAddr, EndpointId, RelayUrl, TransportAddr};
use serde_json::{json, Map, Value};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const ALPN: &[u8] = b"/abel/hostd/v1";
pub const PROTOCOL_VERSION: u32 = 1;
pub const MAX_FRAME_BYTES: usize = 256 * 1024;
pub const DEFAULT_DEADLINE_MS: u64 = 30_000;
pub const MAX_DEADLINE_MS: u64 = 3_600_000;
pub const MAX_REQUEST_ID_CHARS: usize = 128;
pub const MAX_DEVICE_LABEL_CHARS: usize = 120;

pub const ERR_PROTOCOL_MISMATCH: &str = "PROTOCOL_MISMATCH";
pub const ERR_PREVIEW_TOKEN_REQUIRED: &str = "PREVIEW_TOKEN_REQUIRED";
pub const ERR_PEER_UNAUTHORIZED: &str = "PEER_UNAUTHORIZED";
pub const ERR_PAIR_CODE_INVALID: &str = "PAIR_CODE_INVALID";
pub const ERR_PAIR_CODE_EXPIRED: &str = "PAIR_CODE_EXPIRED";
pub const ERR_PAIR_PERSIST_FAILED: &str = "PAIR_PERSIST_FAILED";
pub const ERR_CANCELLED: &str = "CANCELLED";
pub const ERR_ESTOP_TRIGGERED: &str = "ESTOP_TRIGGERED";
pub const ERR_DEADLINE_EXCEEDED: &str = "DEADLINE_EXCEEDED";
pub const ERR_TOOL_NOT_FOUND: &str = "TOOL_NOT_FOUND";
pub const ERR_INVALID_REQUEST: &str = "INVALID_REQUEST";
pub const ERR_FRAME_TOO_LARGE: &str = "FRAME_TOO_LARGE";
pub const ERR_TRANSPORT_UNAVAILABLE: &str = "TRANSPORT_UNAVAILABLE";
pub const ERR_CONNECT_TIMEOUT: &str = "CONNECT_TIMEOUT";
pub const ERR_STREAM_RESET: &str = "STREAM_RESET";
pub const ERR_STALE_CONNECTION: &str = "STALE_CONNECTION";
pub const ERR_BACKEND_NOT_LINKED: &str = "BACKEND_NOT_LINKED";

const MAX_MESSAGE_CHARS: usize = 240;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NativeError {
    pub code: String,
    pub message: String,
}

impl NativeError {
    pub fn new(code: &str, message: &str) -> Self {
        let normalized_code = sanitize_error_code(code);
        let normalized_message = sanitize_message(message);
        Self {
            code: if normalized_code.is_empty() {
                ERR_INVALID_REQUEST.to_string()
            } else {
                normalized_code
            },
            message: if normalized_message.is_empty() {
                "operation failed".to_string()
            } else {
                normalized_message
            },
        }
    }

    pub fn redact(mut self, secret: &str) -> Self {
        if !secret.is_empty() && self.message.contains(secret) {
            self.message = self.message.replace(secret, "<redacted>");
        }
        self
    }
}

pub fn sanitize_error_code(raw: &str) -> String {
    raw.trim()
        .chars()
        .filter(|ch| ch.is_ascii_alphanumeric() || *ch == '_')
        .take(64)
        .collect::<String>()
        .to_ascii_uppercase()
}

pub fn sanitize_message(raw: &str) -> String {
    let mut output = String::with_capacity(raw.len().min(MAX_MESSAGE_CHARS));
    let mut last_space = false;
    for ch in raw.chars() {
        let normalized = if ch.is_control() { ' ' } else { ch };
        if normalized == ' ' {
            if last_space {
                continue;
            }
            last_space = true;
        } else {
            last_space = false;
        }
        if output.chars().count() >= MAX_MESSAGE_CHARS {
            break;
        }
        output.push(normalized);
    }
    output.trim().to_string()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameError {
    Io,
    TooLarge(usize),
    Empty,
    InvalidUtf8,
    InvalidJson,
}

impl FrameError {
    pub fn code(self) -> &'static str {
        match self {
            FrameError::TooLarge(_) => ERR_FRAME_TOO_LARGE,
            FrameError::Io => ERR_STREAM_RESET,
            FrameError::Empty | FrameError::InvalidUtf8 | FrameError::InvalidJson => {
                ERR_INVALID_REQUEST
            }
        }
    }

    pub fn message(self) -> &'static str {
        match self {
            FrameError::Io => "frame stream ended unexpectedly",
            FrameError::TooLarge(_) => "frame exceeds the maximum allowed size",
            FrameError::Empty => "frame payload is empty",
            FrameError::InvalidUtf8 => "frame payload is not valid UTF-8",
            FrameError::InvalidJson => "frame payload is not valid JSON",
        }
    }

    pub fn into_native(self) -> NativeError {
        NativeError::new(self.code(), self.message())
    }
}

/// Reads one 4-byte big-endian length-prefixed payload. The declared length is
/// checked against `MAX_FRAME_BYTES` before any payload allocation.
pub async fn read_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
) -> Result<Option<Vec<u8>>, FrameError> {
    let mut length_bytes = [0u8; 4];
    match reader.read_exact(&mut length_bytes).await {
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(_) => return Err(FrameError::Io),
    }
    let length = u32::from_be_bytes(length_bytes) as usize;
    if length > MAX_FRAME_BYTES {
        return Err(FrameError::TooLarge(length));
    }
    if length == 0 {
        return Err(FrameError::Empty);
    }
    let mut payload = vec![0u8; length];
    reader
        .read_exact(&mut payload)
        .await
        .map_err(|_| FrameError::Io)?;
    Ok(Some(payload))
}

pub async fn read_json_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
) -> Result<Option<Value>, FrameError> {
    let Some(payload) = read_frame(reader).await? else {
        return Ok(None);
    };
    std::str::from_utf8(&payload).map_err(|_| FrameError::InvalidUtf8)?;
    serde_json::from_slice::<Value>(&payload)
        .map(Some)
        .map_err(|_| FrameError::InvalidJson)
}

/// Writes one 4-byte big-endian length-prefixed UTF-8 JSON frame.
pub async fn write_json_frame<W: AsyncWrite + Unpin>(
    writer: &mut W,
    value: &Value,
) -> Result<(), FrameError> {
    let payload = serde_json::to_vec(value).map_err(|_| FrameError::InvalidJson)?;
    if payload.is_empty() {
        return Err(FrameError::Empty);
    }
    if payload.len() > MAX_FRAME_BYTES {
        return Err(FrameError::TooLarge(payload.len()));
    }
    let length = (payload.len() as u32).to_be_bytes();
    writer
        .write_all(&length)
        .await
        .map_err(|_| FrameError::Io)?;
    writer
        .write_all(&payload)
        .await
        .map_err(|_| FrameError::Io)?;
    writer.flush().await.map_err(|_| FrameError::Io)?;
    Ok(())
}

pub struct ParsedEndpoint {
    pub host_node_id: String,
    pub endpoint_id: EndpointId,
    pub addr: Option<EndpointAddr>,
    pub relay_hint: Option<String>,
}

pub fn parse_endpoint_json(raw: &str) -> Result<ParsedEndpoint, NativeError> {
    let value: Value = serde_json::from_str(raw)
        .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid endpoint payload"))?;
    let obj = value
        .as_object()
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "endpoint payload must be an object"))?;
    let host_node_id = required_nonblank_string(obj, "host_node_id")
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "host_node_id is required"))?;
    let endpoint_id = parse_endpoint_id(&host_node_id)?;
    let addr = match obj.get("addr") {
        None | Some(Value::Null) => None,
        Some(Value::String(text)) => {
            if text.trim().is_empty() {
                None
            } else {
                Some(parse_endpoint_addr_text(endpoint_id, text)?)
            }
        }
        Some(other) if other.is_object() => {
            let parsed: EndpointAddr = serde_json::from_value(other.clone())
                .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid endpoint address"))?;
            if parsed.id != endpoint_id {
                return Err(NativeError::new(
                    ERR_INVALID_REQUEST,
                    "endpoint address node id mismatch",
                ));
            }
            Some(normalize_endpoint_addr(parsed))
        }
        Some(_) => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "endpoint addr must be a string or object",
            ))
        }
    };
    let relay_hint = match obj.get("relay_hint") {
        None | Some(Value::Null) => None,
        Some(Value::String(text)) if !text.trim().is_empty() => {
            text.trim()
                .parse::<RelayUrl>()
                .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid relay_hint"))?;
            Some(text.trim().to_string())
        }
        Some(Value::String(_)) => None,
        Some(_) => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "relay_hint must be a string",
            ))
        }
    };
    Ok(ParsedEndpoint {
        host_node_id,
        endpoint_id,
        addr,
        relay_hint,
    })
}

pub fn parse_endpoint_id(raw: &str) -> Result<EndpointId, NativeError> {
    raw.trim()
        .parse::<EndpointId>()
        .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid host_node_id"))
}

pub fn parse_endpoint_addr_text(
    expected_id: EndpointId,
    text: &str,
) -> Result<EndpointAddr, NativeError> {
    if let Ok(parsed) = serde_json::from_str::<EndpointAddr>(text) {
        if parsed.id != expected_id {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "endpoint address node id mismatch",
            ));
        }
        return Ok(normalize_endpoint_addr(parsed));
    }
    if let Ok(socket) = text.parse::<SocketAddr>() {
        return Ok(normalize_endpoint_addr(
            EndpointAddr::new(expected_id).with_ip_addr(socket),
        ));
    }
    Err(NativeError::new(
        ERR_INVALID_REQUEST,
        "invalid endpoint address",
    ))
}

pub fn apply_relay_hint(
    mut addr: EndpointAddr,
    relay_hint: Option<&str>,
) -> Result<EndpointAddr, NativeError> {
    if let Some(hint) = relay_hint {
        let relay = hint
            .trim()
            .parse::<RelayUrl>()
            .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid relay_hint"))?;
        addr = addr.with_relay_url(relay);
    }
    Ok(addr)
}

fn normalize_endpoint_addr(addr: EndpointAddr) -> EndpointAddr {
    let id = addr.id;
    let mut normalized = Vec::new();
    for transport in addr.addrs {
        match transport {
            TransportAddr::Ip(socket) => {
                let ip = match socket.ip() {
                    IpAddr::V4(v4) if v4.is_unspecified() => IpAddr::V4(Ipv4Addr::LOCALHOST),
                    IpAddr::V6(v6) if v6.is_unspecified() => IpAddr::V6(Ipv6Addr::LOCALHOST),
                    other => other,
                };
                normalized.push(TransportAddr::Ip(SocketAddr::new(ip, socket.port())));
            }
            other => normalized.push(other),
        }
    }
    EndpointAddr::from_parts(id, normalized)
}

pub struct PairContext {
    pub host_node_id: Option<String>,
    pub addr: Option<String>,
    pub relay_hint: Option<String>,
    pub pair_token: String,
    pub strongbox_pubkey_spki_b64: Option<String>,
}

pub fn parse_pair_context(raw: &str) -> Result<PairContext, NativeError> {
    let value: Value = serde_json::from_str(raw)
        .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid pairing payload"))?;
    let obj = value
        .as_object()
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "pairing payload must be an object"))?;
    if let Some(schema) = obj.get("schema").and_then(Value::as_str) {
        if schema != "abel-hostd.pairing.v1" {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "unsupported pairing ticket schema",
            ));
        }
    }
    let host_node_id = match obj.get("host_node_id") {
        None | Some(Value::Null) => None,
        Some(Value::String(text)) if !text.trim().is_empty() => Some(text.trim().to_string()),
        Some(_) => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "invalid pairing host_node_id",
            ))
        }
    };
    let addr = match obj.get("addr") {
        None | Some(Value::Null) => None,
        Some(Value::String(text)) if !text.trim().is_empty() => Some(text.clone()),
        Some(Value::String(_)) => None,
        Some(_) => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "invalid pairing addr",
            ))
        }
    };
    let relay_hint = match obj.get("relay_hint") {
        None | Some(Value::Null) => None,
        Some(Value::String(text)) if !text.trim().is_empty() => Some(text.trim().to_string()),
        Some(Value::String(_)) => None,
        Some(_) => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "invalid pairing relay_hint",
            ))
        }
    };
    let pair_token = match obj.get("pair_token") {
        Some(Value::String(text)) if !text.trim().is_empty() && text.len() <= 512 => text.clone(),
        _ => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "pairing payload is missing pair_token",
            ))
        }
    };
    let strongbox_pubkey_spki_b64 = match obj.get("strongbox_pubkey_spki_b64") {
        None | Some(Value::Null) => None,
        Some(Value::String(text)) => {
            let trimmed = text.trim();
            if trimmed.is_empty() {
                None
            } else if trimmed.len() > 1024
                || trimmed
                    .chars()
                    .any(|ch| ch.is_control() || ch.is_whitespace())
            {
                return Err(NativeError::new(
                    ERR_INVALID_REQUEST,
                    "invalid pairing strongbox_pubkey_spki_b64",
                ));
            } else {
                Some(trimmed.to_string())
            }
        }
        Some(_) => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "invalid pairing strongbox_pubkey_spki_b64",
            ))
        }
    };
    Ok(PairContext {
        host_node_id,
        addr,
        relay_hint,
        pair_token,
        strongbox_pubkey_spki_b64,
    })
}

pub fn normalize_device_label(primary: &str, fallback: Option<&str>) -> String {
    let candidate = if primary.trim().is_empty() {
        fallback.unwrap_or("")
    } else {
        primary
    };
    let cleaned: String = candidate
        .chars()
        .filter(|ch| !ch.is_control())
        .collect::<String>()
        .trim()
        .chars()
        .take(MAX_DEVICE_LABEL_CHARS)
        .collect();
    if cleaned.is_empty() {
        "android".to_string()
    } else {
        cleaned
    }
}

pub fn parse_request_id_arg(raw: &str) -> Result<String, NativeError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.chars().count() > MAX_REQUEST_ID_CHARS {
        return Err(NativeError::new(
            ERR_INVALID_REQUEST,
            "request_id is missing or too long",
        ));
    }
    Ok(trimmed.to_string())
}

#[derive(Debug)]
pub struct ValidatedRpcRequest {
    pub request_id: String,
    pub deadline_ms: u64,
}

pub fn validate_rpc_request(value: &Value) -> Result<ValidatedRpcRequest, NativeError> {
    let obj = value
        .as_object()
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "rpc request must be an object"))?;
    match obj.get("protocol_version") {
        Some(version) if version.as_u64() == Some(PROTOCOL_VERSION as u64) => {}
        Some(_) => {
            return Err(NativeError::new(
                ERR_PROTOCOL_MISMATCH,
                "unsupported protocol_version",
            ))
        }
        None => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "protocol_version is required",
            ))
        }
    }
    let request_id = match obj.get("request_id").and_then(Value::as_str) {
        Some(text) if !text.trim().is_empty() && text.chars().count() <= MAX_REQUEST_ID_CHARS => {
            text.trim().to_string()
        }
        _ => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "request_id is missing or too long",
            ))
        }
    };
    let tier = obj
        .get("effect_tier")
        .and_then(Value::as_str)
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "effect_tier is required"))?;
    match tier {
        "read_only" | "dry_run" | "gated" => {}
        _ => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "effect_tier must be read_only, dry_run, or gated",
            ))
        }
    }
const SIGNATURE_AUTHORIZED_GATED_TOOLS: &[&str] =
    &["plan.start", "plan.approve", "approval.decide"];

    let tool_id = obj
        .get("tool_id")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or("");
    if tool_id.is_empty() {
        return Err(NativeError::new(
            ERR_INVALID_REQUEST,
            "tool_id is required",
        ));
    }
    if tier == "gated" {
        let preview = match obj.get("preview_token") {
            None | Some(Value::Null) => "",
            Some(Value::String(text)) => text.trim(),
            Some(_) => {
                return Err(NativeError::new(
                    ERR_INVALID_REQUEST,
                    "preview_token must be a string",
                ))
            }
        };
        if preview.is_empty() && !SIGNATURE_AUTHORIZED_GATED_TOOLS.contains(&tool_id) {
            return Err(NativeError::new(
                ERR_PREVIEW_TOKEN_REQUIRED,
                "gated requests require a non-empty preview_token",
            ));
        }
    }
    let deadline_raw = match obj.get("deadline_ms") {
        None | Some(Value::Null) => 0,
        Some(value) => value
            .as_u64()
            .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "deadline_ms must be a non-negative integer"))?,
    };
    if deadline_raw > MAX_DEADLINE_MS {
        return Err(NativeError::new(
            ERR_INVALID_REQUEST,
            "deadline_ms exceeds the supported maximum",
        ));
    }
    let deadline_ms = if deadline_raw == 0 {
        DEFAULT_DEADLINE_MS
    } else {
        deadline_raw
    };
    Ok(ValidatedRpcRequest {
        request_id,
        deadline_ms,
    })
}

pub fn interpret_pair_response(value: Value) -> Result<Value, NativeError> {
    host_status_response(value, "pair_result")
}

pub fn interpret_rpc_response(
    value: Value,
    expected_request_id: &str,
) -> Result<Value, NativeError> {
    let obj = checked_response_object(&value, "rpc_response")?;
    let actual_request_id = obj
        .get("request_id")
        .and_then(Value::as_str)
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "response is missing request_id"))?;
    if actual_request_id != expected_request_id {
        return Err(NativeError::new(
            ERR_INVALID_REQUEST,
            "response request_id mismatch",
        ));
    }
    match_host_ok(value)
}

pub fn interpret_control_response(
    value: Value,
    expected_request_id: Option<&str>,
) -> Result<Value, NativeError> {
    {
        let obj = checked_response_object(&value, "control_result")?;
        if let Some(expected) = expected_request_id {
            match obj.get("request_id").and_then(Value::as_str) {
                Some(actual) if actual == expected => {}
                _ => {
                    return Err(NativeError::new(
                        ERR_INVALID_REQUEST,
                        "control response request_id mismatch",
                    ))
                }
            }
        }
    }
    match_host_ok(value)
}

fn checked_response_object<'a>(
    value: &'a Value,
    expected_type: &str,
) -> Result<&'a Map<String, Value>, NativeError> {
    let obj = value
        .as_object()
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "host response must be an object"))?;
    if obj.get("type").and_then(Value::as_str) != Some(expected_type) {
        return Err(NativeError::new(
            ERR_INVALID_REQUEST,
            "host response type mismatch",
        ));
    }
    match obj.get("protocol_version") {
        Some(version) if version.as_u64() == Some(PROTOCOL_VERSION as u64) => {}
        Some(_) => {
            return Err(NativeError::new(
                ERR_PROTOCOL_MISMATCH,
                "host returned an unsupported protocol_version",
            ))
        }
        None => {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "host response is missing protocol_version",
            ))
        }
    }
    Ok(obj)
}

fn host_status_response(value: Value, expected_type: &str) -> Result<Value, NativeError> {
    let _ = checked_response_object(&value, expected_type)?;
    match_host_ok(value)
}

fn match_host_ok(value: Value) -> Result<Value, NativeError> {
    let obj = value
        .as_object()
        .ok_or_else(|| NativeError::new(ERR_INVALID_REQUEST, "host response must be an object"))?;
    match obj.get("ok").and_then(Value::as_bool) {
        Some(true) => Ok(value),
        Some(false) => {
            let code = obj
                .get("error_code")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|text| !text.is_empty())
                .ok_or_else(|| {
                    NativeError::new(ERR_INVALID_REQUEST, "host error response is missing error_code")
                })?;
            let message = obj
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("host rejected the request");
            Err(NativeError::new(code, message))
        }
        None => Err(NativeError::new(
            ERR_INVALID_REQUEST,
            "host response is missing ok",
        )),
    }
}

fn required_nonblank_string(obj: &Map<String, Value>, key: &str) -> Option<String> {
    obj.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|text| !text.is_empty())
        .map(str::to_string)
}

pub fn pair_request_frame(
    pair_token: &str,
    device_label: &str,
    strongbox_pubkey_spki_b64: Option<&str>,
) -> Value {
    let mut frame = json!({
        "type": "pair",
        "protocol_version": PROTOCOL_VERSION,
        "pair_token": pair_token,
        "device_label": device_label,
    });
    if let Some(pubkey) = strongbox_pubkey_spki_b64.map(str::trim).filter(|s| !s.is_empty()) {
        if let Some(map) = frame.as_object_mut() {
            map.insert(
                "strongbox_pubkey_spki_b64".to_string(),
                Value::String(pubkey.to_string()),
            );
        }
    }
    frame
}

pub fn control_cancel_frame(request_id: &str) -> Value {
    json!({
        "type": "CANCEL",
        "protocol_version": PROTOCOL_VERSION,
        "request_id": request_id,
    })
}

pub fn control_estop_frame() -> Value {
    json!({
        "type": "ESTOP",
        "protocol_version": PROTOCOL_VERSION,
        "request_id": Value::Null,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use iroh::SecretKey;

    #[test]
    fn validates_rpc_protocol_and_gated_preview_token() {
        let mut request = json!({
            "protocol_version": 1,
            "request_id": "req-1",
            "effect_tier": "read_only",
            "tool_id": "host.ping",
            "args": {},
            "deadline_ms": 1000
        });
        let valid = validate_rpc_request(&request).unwrap();
        assert_eq!(valid.request_id, "req-1");
        assert_eq!(valid.deadline_ms, 1000);

        request["protocol_version"] = json!(2);
        let mismatch = validate_rpc_request(&request).unwrap_err();
        assert_eq!(mismatch.code, ERR_PROTOCOL_MISMATCH);

        let mut gated = json!({
            "protocol_version": 1,
            "request_id": "req-2",
            "effect_tier": "gated",
            "tool_id": "host.ping",
            "args": {}
        });
        let missing = validate_rpc_request(&gated).unwrap_err();
        assert_eq!(missing.code, ERR_PREVIEW_TOKEN_REQUIRED);
        gated["preview_token"] = json!("   ");
        let blank = validate_rpc_request(&gated).unwrap_err();
        assert_eq!(blank.code, ERR_PREVIEW_TOKEN_REQUIRED);
        gated["preview_token"] = json!("preview-ok");
        assert!(validate_rpc_request(&gated).is_ok());
    }

    #[tokio::test]
    async fn frames_roundtrip_and_reject_oversized_length_before_reading() {
        let (mut writer, mut reader) = tokio::io::duplex(4096);
        let frame = json!({"type": "host.ping", "value": 1});
        let frame_to_write = frame.clone();
        let write_task = tokio::spawn(async move {
            write_json_frame(&mut writer, &frame_to_write).await.unwrap();
        });
        let decoded = read_json_frame(&mut reader).await.unwrap().unwrap();
        write_task.await.unwrap();
        assert_eq!(decoded, frame);

        let oversized_header = ((MAX_FRAME_BYTES + 1) as u32).to_be_bytes();
        let mut input: &[u8] = &oversized_header;
        let error = read_json_frame(&mut input).await.unwrap_err();
        assert_eq!(error, FrameError::TooLarge(MAX_FRAME_BYTES + 1));
        assert_eq!(error.code(), ERR_FRAME_TOO_LARGE);

        let huge = json!({"payload": "x".repeat(MAX_FRAME_BYTES + 16)});
        let mut sink = tokio::io::sink();
        let write_error = write_json_frame(&mut sink, &huge).await.unwrap_err();
        assert_eq!(write_error.code(), ERR_FRAME_TOO_LARGE);
    }

    #[test]
    fn host_errors_map_without_losing_codes() {
        let pair_error = json!({
            "type": "pair_result",
            "protocol_version": 1,
            "ok": false,
            "error_code": "PAIR_CODE_INVALID",
            "message": "pairing code is invalid"
        });
        assert_eq!(
            interpret_pair_response(pair_error).unwrap_err().code,
            ERR_PAIR_CODE_INVALID
        );
        let rpc_error = json!({
            "type": "rpc_response",
            "protocol_version": 1,
            "request_id": "req-1",
            "ok": false,
            "status": "ERROR",
            "error_code": "PEER_UNAUTHORIZED",
            "message": "peer is not authorized"
        });
        assert_eq!(
            interpret_rpc_response(rpc_error, "req-1").unwrap_err().code,
            ERR_PEER_UNAUTHORIZED
        );
        let control_error = json!({
            "type": "control_result",
            "protocol_version": 1,
            "ok": false,
            "status": "ERROR",
            "error_code": "CANCELLED",
            "request_id": "req-1",
            "cancelled_count": 0
        });
        assert_eq!(
            interpret_control_response(control_error, Some("req-1"))
                .unwrap_err()
                .code,
            ERR_CANCELLED
        );
        let version_drift = json!({
            "type": "rpc_response",
            "protocol_version": 2,
            "request_id": "req-1",
            "ok": true,
            "status": "OK",
            "payload": null
        });
        assert_eq!(
            interpret_rpc_response(version_drift, "req-1").unwrap_err().code,
            ERR_PROTOCOL_MISMATCH
        );
    }

    #[test]
    fn parses_endpoint_json_and_normalizes_unspecified_address() {
        let id = SecretKey::generate().public();
        let addr = EndpointAddr::new(id).with_ip_addr("0.0.0.0:4242".parse().unwrap());
        let payload = json!({
            "host_node_id": id.to_string(),
            "addr": serde_json::to_string(&addr).unwrap(),
        })
        .to_string();
        let parsed = parse_endpoint_json(&payload).unwrap();
        let parsed_addr = parsed.addr.unwrap();
        let sockets: Vec<SocketAddr> = parsed_addr.ip_addrs().copied().collect();
        assert_eq!(sockets, vec!["127.0.0.1:4242".parse::<SocketAddr>().unwrap()]);
    }

    #[test]
    fn pair_context_and_frame_forward_optional_strongbox_pubkey() {
        let pubkey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtestKeyMaterial1234567890";
        let with_key = json!({
            "schema": "abel-hostd.pairing.v1",
            "pair_token": "tok_test",
            "strongbox_pubkey_spki_b64": format!("  {pubkey}  "),
        })
        .to_string();
        let parsed = parse_pair_context(&with_key).unwrap();
        assert_eq!(parsed.strongbox_pubkey_spki_b64.as_deref(), Some(pubkey));
        let frame = pair_request_frame("tok_test", "pixel", parsed.strongbox_pubkey_spki_b64.as_deref());
        assert_eq!(
            frame.get("strongbox_pubkey_spki_b64").and_then(Value::as_str),
            Some(pubkey)
        );

        let without_key = json!({
            "schema": "abel-hostd.pairing.v1",
            "pair_token": "tok_test",
        })
        .to_string();
        let parsed_empty = parse_pair_context(&without_key).unwrap();
        assert_eq!(parsed_empty.strongbox_pubkey_spki_b64, None);
        let frame_empty = pair_request_frame("tok_test", "pixel", None);
        assert!(frame_empty.get("strongbox_pubkey_spki_b64").is_none());

        let bad_type = json!({
            "pair_token": "tok_test",
            "strongbox_pubkey_spki_b64": 123,
        })
        .to_string();
        match parse_pair_context(&bad_type) {
            Err(err) => assert_eq!(err.code, ERR_INVALID_REQUEST),
            Ok(_) => panic!("expected invalid strongbox_pubkey_spki_b64 error"),
        }

        let bad_ws = json!({
            "pair_token": "tok_test",
            "strongbox_pubkey_spki_b64": "MFkw bad",
        })
        .to_string();
        match parse_pair_context(&bad_ws) {
            Err(err) => assert_eq!(err.code, ERR_INVALID_REQUEST),
            Ok(_) => panic!("expected whitespace strongbox_pubkey_spki_b64 error"),
        }
    }

    #[test]
    fn validate_rpc_request_exempts_signature_gated_tools_from_preview_token() {
        for tool in ["plan.start", "plan.approve", "approval.decide"] {
            let req = json!({
                "protocol_version": PROTOCOL_VERSION,
                "request_id": "req-sig-1",
                "effect_tier": "gated",
                "tool_id": tool,
            });
            assert!(
                validate_rpc_request(&req).is_ok(),
                "{tool} should not require preview_token"
            );
        }

        let job_req = json!({
            "protocol_version": PROTOCOL_VERSION,
            "request_id": "req-job-1",
            "effect_tier": "gated",
            "tool_id": "job.start",
        });
        assert_eq!(
            validate_rpc_request(&job_req).unwrap_err().code,
            ERR_PREVIEW_TOKEN_REQUIRED
        );

        let bad_preview = json!({
            "protocol_version": PROTOCOL_VERSION,
            "request_id": "req-sig-2",
            "effect_tier": "gated",
            "tool_id": "plan.approve",
            "preview_token": 42,
        });
        assert_eq!(
            validate_rpc_request(&bad_preview).unwrap_err().code,
            ERR_INVALID_REQUEST
        );
    }
}
