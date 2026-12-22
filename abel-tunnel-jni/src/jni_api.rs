//! JNI export layer with panic containment, a thread-safe handle table, and a
//! uniform JSON envelope for every call.

use std::collections::HashMap;
use std::panic::{self, AssertUnwindSafe};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{JObject, JString};
use jni::sys::{jlong, jstring};
use jni::JNIEnv;
use serde_json::{json, Value};

use crate::client::{ClientSession, ClientStream};
use crate::protocol::{
    NativeError, ERR_INVALID_REQUEST, ERR_TRANSPORT_UNAVAILABLE,
};

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn sessions() -> &'static Mutex<HashMap<i64, Arc<ClientSession>>> {
    static SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<ClientSession>>>> = OnceLock::new();
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

static NEXT_STREAM_HANDLE: AtomicI64 = AtomicI64::new(1);

const ERR_INVALID_HANDLE: &str = "INVALID_HANDLE";

fn streams() -> &'static Mutex<HashMap<i64, Arc<ClientStream>>> {
    static STREAMS: OnceLock<Mutex<HashMap<i64, Arc<ClientStream>>>> = OnceLock::new();
    STREAMS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn unavailable(message: &str) -> NativeError {
    NativeError::new(ERR_TRANSPORT_UNAVAILABLE, message)
}

fn lookup(handle: i64) -> Result<Arc<ClientSession>, NativeError> {
    if handle <= 0 {
        return Err(unavailable("handle is closed or invalid"));
    }
    let table = sessions()
        .lock()
        .map_err(|_| unavailable("session table is unavailable"))?;
    table
        .get(&handle)
        .cloned()
        .ok_or_else(|| unavailable("handle is closed or invalid"))
}

pub(crate) fn handle_create(state_dir: &str) -> Result<Value, NativeError> {
    let session = Arc::new(ClientSession::new(state_dir)?);
    let client_node_id = session.client_node_id().to_string();
    let mut table = sessions()
        .lock()
        .map_err(|_| unavailable("session table is unavailable"))?;
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    if handle <= 0 {
        return Err(unavailable("session handle space is exhausted"));
    }
    table.insert(handle, session);
    Ok(json!({
        "handle": handle,
        "client_node_id": client_node_id,
    }))
}

pub(crate) fn handle_client_node_id(handle: i64) -> Result<Value, NativeError> {
    let session = lookup(handle)?;
    Ok(json!({
        "client_node_id": session.client_node_id(),
    }))
}

pub(crate) fn handle_connect(handle: i64, endpoint_json: &str) -> Result<Value, NativeError> {
    let session = lookup(handle)?;
    session.connect(endpoint_json)
}

pub(crate) fn handle_pair(
    handle: i64,
    ticket_json: &str,
    device_label: &str,
) -> Result<Value, NativeError> {
    let session = lookup(handle)?;
    session.pair(ticket_json, device_label)
}

pub(crate) fn handle_call(handle: i64, request_json: &str) -> Result<Value, NativeError> {
    let session = lookup(handle)?;
    session.call(request_json)
}

pub(crate) fn handle_cancel(handle: i64, request_id: &str) -> Result<Value, NativeError> {
    let session = lookup(handle)?;
    session.cancel(request_id)
}

pub(crate) fn handle_estop(handle: i64) -> Result<Value, NativeError> {
    let session = lookup(handle)?;
    session.estop()
}

pub(crate) fn handle_close(handle: i64) -> Result<Value, NativeError> {
    if handle <= 0 {
        return Err(unavailable("handle is closed or invalid"));
    }
    let removed = {
        let mut table = sessions()
            .lock()
            .map_err(|_| unavailable("session table is unavailable"))?;
        table.remove(&handle)
    };
    let Some(session) = removed else {
        return Err(unavailable("handle is closed or invalid"));
    };
    session.shutdown();
    Ok(json!({ "closed": true }))
}

fn invalid_stream_handle() -> NativeError {
    NativeError::new(ERR_INVALID_HANDLE, "stream handle is closed or invalid")
}

pub(crate) fn register_stream(stream: Arc<ClientStream>) -> Result<i64, NativeError> {
    let mut table = streams()
        .lock()
        .map_err(|_| unavailable("stream table is unavailable"))?;
    let handle = NEXT_STREAM_HANDLE.fetch_add(1, Ordering::Relaxed);
    if handle <= 0 {
        drop(table);
        stream.close();
        return Err(unavailable("stream handle space is exhausted"));
    }
    table.insert(handle, stream);
    Ok(handle)
}

fn lookup_stream(handle: i64) -> Result<Arc<ClientStream>, NativeError> {
    if handle <= 0 {
        return Err(invalid_stream_handle());
    }
    let table = streams()
        .lock()
        .map_err(|_| unavailable("stream table is unavailable"))?;
    table.get(&handle).cloned().ok_or_else(invalid_stream_handle)
}

pub(crate) fn handle_open_stream(
    session_handle: i64,
    request_json: &str,
) -> Result<Value, NativeError> {
    let session = lookup(session_handle)?;
    let stream = session.open_stream(request_json)?;
    let handle = register_stream(stream)?;
    Ok(json!({
        "stream_handle": handle,
    }))
}

pub(crate) fn handle_poll_stream(stream_handle: i64, timeout_ms: i64) -> Result<Value, NativeError> {
    let stream = lookup_stream(stream_handle)?;
    let timeout = if timeout_ms <= 0 { 0 } else { timeout_ms as u64 };
    Ok(stream.poll(timeout))
}

pub(crate) fn handle_close_stream(stream_handle: i64) -> Result<Value, NativeError> {
    if stream_handle <= 0 {
        return Err(invalid_stream_handle());
    }
    let removed = {
        let mut table = streams()
            .lock()
            .map_err(|_| unavailable("stream table is unavailable"))?;
        table.remove(&stream_handle)
    };
    if let Some(stream) = removed {
        stream.close();
    }
    Ok(json!({ "closed": true }))
}

pub(crate) fn encode_envelope(outcome: Result<Value, NativeError>) -> String {
    match outcome {
        Ok(data) => json!({
            "ok": true,
            "data": data,
        })
        .to_string(),
        Err(error) => json!({
            "ok": false,
            "error_code": error.code,
            "message": error.message,
        })
        .to_string(),
    }
}

fn read_java_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String, NativeError> {
    env.get_string(value)
        .map(|text| text.into())
        .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid string argument"))
}

fn catch_operation<F>(operation: F) -> Result<Value, NativeError>
where
    F: FnOnce() -> Result<Value, NativeError>,
{
    match panic::catch_unwind(AssertUnwindSafe(operation)) {
        Ok(result) => result,
        Err(_) => Err(unavailable("native operation was contained after an internal panic")),
    }
}

fn respond(env: &mut JNIEnv<'_>, outcome: Result<Value, NativeError>) -> jstring {
    let rendered = encode_envelope(outcome);
    match panic::catch_unwind(AssertUnwindSafe(|| env.new_string(rendered))) {
        Ok(Ok(java_string)) => java_string.into_raw(),
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeCreate(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    state_dir: JString<'_>,
) -> jstring {
    let outcome = catch_operation(|| {
        let state_dir = read_java_string(&mut env, &state_dir)?;
        handle_create(&state_dir)
    });
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeClientNodeId(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
) -> jstring {
    let outcome = catch_operation(|| handle_client_node_id(handle));
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeConnect(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
    endpoint_json: JString<'_>,
) -> jstring {
    let outcome = catch_operation(|| {
        let endpoint_json = read_java_string(&mut env, &endpoint_json)?;
        handle_connect(handle, &endpoint_json)
    });
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativePair(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
    ticket_json: JString<'_>,
    device_label: JString<'_>,
) -> jstring {
    let outcome = catch_operation(|| {
        let ticket_json = read_java_string(&mut env, &ticket_json)?;
        let device_label = read_java_string(&mut env, &device_label)?;
        handle_pair(handle, &ticket_json, &device_label)
    });
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeCall(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
    request_json: JString<'_>,
) -> jstring {
    let outcome = catch_operation(|| {
        let request_json = read_java_string(&mut env, &request_json)?;
        handle_call(handle, &request_json)
    });
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeCancel(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
    request_id: JString<'_>,
) -> jstring {
    let outcome = catch_operation(|| {
        let request_id = read_java_string(&mut env, &request_id)?;
        handle_cancel(handle, &request_id)
    });
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeEstop(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
) -> jstring {
    let outcome = catch_operation(|| handle_estop(handle));
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeClose(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    handle: jlong,
) -> jstring {
    let outcome = catch_operation(|| handle_close(handle));
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeOpenStream(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    session_handle: jlong,
    request_json: JString<'_>,
) -> jstring {
    let outcome = catch_operation(|| {
        let request_json = read_java_string(&mut env, &request_json)?;
        handle_open_stream(session_handle, &request_json)
    });
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativePollStream(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    stream_handle: jlong,
    timeout_ms: jlong,
) -> jstring {
    let outcome = catch_operation(|| handle_poll_stream(stream_handle, timeout_ms));
    respond(&mut env, outcome)
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_remote_tunnel_AbelTunnelJniBridge_nativeCloseStream(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    stream_handle: jlong,
) -> jstring {
    let outcome = catch_operation(|| handle_close_stream(stream_handle));
    respond(&mut env, outcome)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::identity::CLIENT_IDENTITY_FILE;
    use std::fs;
    use std::path::PathBuf;
    use std::time::{SystemTime, UNIX_EPOCH};

    static COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

    fn temp_state_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = COUNTER.fetch_add(1, Ordering::Relaxed);
        std::env::temp_dir().join(format!(
            "abel-tunnel-jni-handle-{label}-{}-{nonce}-{count}",
            std::process::id()
        ))
    }

    #[test]
    fn handle_lifecycle_rejects_closed_and_invalid_handles() {
        let dir = temp_state_dir("lifecycle");
        let state_dir = dir.to_string_lossy().to_string();
        let created = handle_create(&state_dir).unwrap();
        let handle = created["handle"].as_i64().unwrap();
        assert!(handle > 0);
        let first_node_id = created["client_node_id"].as_str().unwrap().to_string();
        assert!(!first_node_id.is_empty());
        assert!(dir.join(CLIENT_IDENTITY_FILE).is_file());

        let looked_up = handle_client_node_id(handle).unwrap();
        assert_eq!(looked_up["client_node_id"].as_str(), Some(first_node_id.as_str()));

        let closed = handle_close(handle).unwrap();
        assert_eq!(closed["closed"].as_bool(), Some(true));
        assert_eq!(
            handle_close(handle).unwrap_err().code,
            ERR_TRANSPORT_UNAVAILABLE
        );
        assert_eq!(
            handle_client_node_id(handle).unwrap_err().code,
            ERR_TRANSPORT_UNAVAILABLE
        );
        assert_eq!(
            handle_call(handle, "{}").unwrap_err().code,
            ERR_TRANSPORT_UNAVAILABLE
        );
        assert_eq!(
            handle_connect(handle, "{}").unwrap_err().code,
            ERR_TRANSPORT_UNAVAILABLE
        );
        assert_eq!(handle_estop(0).unwrap_err().code, ERR_TRANSPORT_UNAVAILABLE);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn repeated_create_reuses_persisted_client_identity() {
        let dir = temp_state_dir("reuse");
        let state_dir = dir.to_string_lossy().to_string();
        let first = handle_create(&state_dir).unwrap();
        let first_handle = first["handle"].as_i64().unwrap();
        let first_id = first["client_node_id"].as_str().unwrap().to_string();
        handle_close(first_handle).unwrap();

        let second = handle_create(&state_dir).unwrap();
        let second_handle = second["handle"].as_i64().unwrap();
        assert_eq!(second["client_node_id"].as_str(), Some(first_id.as_str()));
        handle_close(second_handle).unwrap();
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn envelope_is_structured_and_redacted() {
        let ok = encode_envelope(Ok(json!({"value": 1})));
        let ok_value: Value = serde_json::from_str(&ok).unwrap();
        assert_eq!(ok_value["ok"].as_bool(), Some(true));
        assert_eq!(ok_value["data"]["value"].as_i64(), Some(1));

        let err = encode_envelope(Err(NativeError::new(
            ERR_TRANSPORT_UNAVAILABLE,
            "line one\nline two",
        )));
        let err_value: Value = serde_json::from_str(&err).unwrap();
        assert_eq!(err_value["ok"].as_bool(), Some(false));
        assert_eq!(err_value["error_code"].as_str(), Some(ERR_TRANSPORT_UNAVAILABLE));
        assert_eq!(err_value["message"].as_str(), Some("line one line two"));

        let blank = handle_create("   ").unwrap_err();
        assert_eq!(blank.code, ERR_INVALID_REQUEST);
    }
    #[test]
    fn stream_handle_helpers_manage_lifecycle_and_reject_invalid_handles() {
        let invalid_session = handle_open_stream(0, "{}").unwrap_err();
        assert_eq!(invalid_session.code, ERR_TRANSPORT_UNAVAILABLE);

        let dir = temp_state_dir("stream-open");
        let state_dir = dir.to_string_lossy().to_string();
        let session_handle = handle_create(&state_dir).unwrap()["handle"].as_i64().unwrap();
        let bad_payload = handle_open_stream(session_handle, "{not-json").unwrap_err();
        assert_eq!(bad_payload.code, ERR_INVALID_REQUEST);
        let offline_request = json!({
            "protocol_version": 1,
            "request_id": "req-open-offline",
            "effect_tier": "read_only",
            "tool_id": "job.subscribe",
            "args": {"job_id": "job-1"},
        })
        .to_string();
        let not_connected = handle_open_stream(session_handle, &offline_request).unwrap_err();
        assert_eq!(not_connected.code, ERR_TRANSPORT_UNAVAILABLE);

        let stream = ClientStream::detached_for_test("req-stream-handle");
        assert!(!stream.push_frame_for_test(json!({
            "type": "rpc_response",
            "protocol_version": 1,
            "request_id": "req-stream-handle",
            "ok": true,
            "status": "OK",
            "payload": {"event": "chunk", "next_offset": 4, "chunk": "abc\n", "eof": false},
        })));
        let stream_handle = register_stream(Arc::clone(&stream)).unwrap();
        assert!(stream_handle > 0);

        let polled = handle_poll_stream(stream_handle, 0).unwrap();
        assert_eq!(polled["status"].as_str(), Some("frame"));
        assert_eq!(polled["frame"]["payload"]["chunk"].as_str(), Some("abc\n"));
        let empty = handle_poll_stream(stream_handle, 15).unwrap();
        assert_eq!(empty["status"].as_str(), Some("timeout"));

        let closed = handle_close_stream(stream_handle).unwrap();
        assert_eq!(closed["closed"].as_bool(), Some(true));
        let closed_again = handle_close_stream(stream_handle).unwrap();
        assert_eq!(closed_again["closed"].as_bool(), Some(true));
        assert_eq!(
            handle_poll_stream(stream_handle, 0).unwrap_err().code,
            ERR_INVALID_HANDLE
        );
        assert_eq!(
            handle_poll_stream(0, 0).unwrap_err().code,
            ERR_INVALID_HANDLE
        );
        assert_eq!(
            handle_poll_stream(stream_handle + 999_999, 0).unwrap_err().code,
            ERR_INVALID_HANDLE
        );
        assert_eq!(
            handle_close_stream(-3).unwrap_err().code,
            ERR_INVALID_HANDLE
        );

        handle_close(session_handle).unwrap();
        let _ = fs::remove_dir_all(&dir);
    }
}
