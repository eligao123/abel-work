//! Real iroh client session behind the JNI handle table.

use std::collections::VecDeque;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, Weak};
use std::time::{Duration, Instant};

use iroh::endpoint::{presets, Connection, RecvStream};
use iroh::{Endpoint, EndpointAddr, EndpointId};
use serde_json::{json, Value};
use tokio::io::AsyncWriteExt;
use tokio::time::timeout;

use crate::identity::ClientIdentity;
use crate::protocol::{
    apply_relay_hint, control_cancel_frame, control_estop_frame, interpret_control_response,
    interpret_pair_response, interpret_rpc_response, normalize_device_label, pair_request_frame,
    parse_endpoint_addr_text, parse_endpoint_id, parse_endpoint_json, parse_pair_context,
    parse_request_id_arg, read_json_frame, validate_rpc_request, write_json_frame, FrameError,
    NativeError, PairContext, ALPN, ERR_CONNECT_TIMEOUT, ERR_DEADLINE_EXCEEDED,
    ERR_INVALID_REQUEST, ERR_STALE_CONNECTION, ERR_STREAM_RESET, ERR_TRANSPORT_UNAVAILABLE,
};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const PREFERRED_DIRECT_TIMEOUT: Duration = Duration::from_secs(4);
const FALLBACK_BACKOFF: Duration = Duration::from_millis(50);
const PAIR_TIMEOUT: Duration = Duration::from_secs(15);
const CONTROL_TIMEOUT: Duration = Duration::from_secs(10);
const BIND_TIMEOUT: Duration = Duration::from_secs(15);
const RESPONSE_GRACE_MS: u64 = 5_000;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConnectionDiagnostics {
    pub connection_generation: u64,
    pub active_streams: usize,
    pub last_replace_reason: String,
}

#[derive(Debug, Clone)]
struct VersionedConnection {
    conn: Connection,
    generation: u64,
}

struct ActiveStreamGuard<'a> {
    active_streams: &'a AtomicUsize,
}

impl<'a> ActiveStreamGuard<'a> {
    fn new(active_streams: &'a AtomicUsize) -> Self {
        active_streams.fetch_add(1, Ordering::AcqRel);
        Self { active_streams }
    }
}

impl Drop for ActiveStreamGuard<'_> {
    fn drop(&mut self) {
        self.active_streams.fetch_sub(1, Ordering::AcqRel);
    }
}

/// Maximum number of frames buffered per stream handle. When a slow consumer
/// lets the queue overflow, the oldest frame is dropped and a `lagged` marker
/// is raised so the caller can resume from the latest `next_offset`.
pub const STREAM_QUEUE_CAPACITY: usize = 64;

/// Upper bound for `ClientStream::poll` timeout requests from the JNI layer.
pub const STREAM_POLL_MAX_TIMEOUT_MS: u64 = 5_000;

struct StreamState {
    queue: VecDeque<Value>,
    lagged: bool,
    last_next_offset: Option<u64>,
    closed: bool,
    terminal_error: Option<(String, String)>,
    cancelled: bool,
}

/// Pull-based handle for a multi-frame host stream (for example
/// `job.subscribe`). A background task owned by the session runtime drains the
/// QUIC receive stream into a bounded queue; JNI callers pull with `poll()`
/// and never receive reverse callbacks into the JVM.
pub struct ClientStream {
    request_id: String,
    connection_generation: u64,
    state: Mutex<StreamState>,
    wake: Condvar,
    task: Mutex<Option<tokio::task::JoinHandle<()>>>,
}

impl ClientStream {
    fn new(request_id: String, connection_generation: u64) -> Self {
        Self {
            request_id,
            connection_generation,
            state: Mutex::new(StreamState {
                queue: VecDeque::new(),
                lagged: false,
                last_next_offset: None,
                closed: false,
                terminal_error: None,
                cancelled: false,
            }),
            wake: Condvar::new(),
            task: Mutex::new(None),
        }
    }

    pub fn request_id(&self) -> &str {
        &self.request_id
    }

    /// Generation of the connection this stream was opened on.
    pub fn connection_generation(&self) -> u64 {
        self.connection_generation
    }

    fn attach_task(&self, handle: tokio::task::JoinHandle<()>) {
        if let Ok(mut guard) = self.task.lock() {
            *guard = Some(handle);
        }
    }

    fn is_cancelled(&self) -> bool {
        self.state.lock().map(|guard| guard.cancelled).unwrap_or(true)
    }

    /// Enqueues one incoming frame, applies bounded-queue backpressure and
    /// returns `true` when the stream reached a terminal condition.
    fn push_frame(&self, frame: Value) -> bool {
        let mut state = match self.state.lock() {
            Ok(guard) => guard,
            Err(_) => return true,
        };
        if state.cancelled {
            return true;
        }
        let payload = frame.get("payload");
        if let Some(next_offset) = payload
            .and_then(|value| value.get("next_offset"))
            .and_then(Value::as_u64)
        {
            state.last_next_offset = Some(next_offset);
        }
        let is_error = frame.get("ok").and_then(Value::as_bool) == Some(false);
        if is_error {
            let code = frame
                .get("error_code")
                .and_then(Value::as_str)
                .unwrap_or(ERR_INVALID_REQUEST)
                .to_string();
            let message = frame
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("host rejected the stream request")
                .to_string();
            state.terminal_error = Some((code, message));
        }
        let eof = payload
            .and_then(|value| value.get("eof"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        while state.queue.len() >= STREAM_QUEUE_CAPACITY {
            state.queue.pop_front();
            state.lagged = true;
        }
        state.queue.push_back(frame);
        let terminal = eof || is_error;
        if terminal {
            state.closed = true;
        }
        drop(state);
        self.wake.notify_all();
        terminal
    }

    fn mark_closed(&self, error: Option<(String, String)>) {
        let mut state = match self.state.lock() {
            Ok(guard) => guard,
            Err(_) => return,
        };
        if let Some((code, message)) = error {
            if state.terminal_error.is_none() {
                state.terminal_error = Some((code, message));
            }
        }
        state.closed = true;
        drop(state);
        self.wake.notify_all();
    }

    async fn run_reader(self: Arc<Self>, mut recv: RecvStream) {
        loop {
            if self.is_cancelled() {
                return;
            }
            match read_json_frame(&mut recv).await {
                Ok(Some(frame)) => {
                    if self.push_frame(frame) {
                        return;
                    }
                }
                Ok(None) => {
                    self.mark_closed(None);
                    return;
                }
                Err(error) => {
                    self.mark_closed(Some((
                        error.code().to_string(),
                        error.message().to_string(),
                    )));
                    return;
                }
            }
        }
    }

    /// Waits up to `timeout_ms` (clamped to `0..=STREAM_POLL_MAX_TIMEOUT_MS`)
    /// for a lag marker, a queued frame, or stream closure.
    pub fn poll(&self, timeout_ms: u64) -> Value {
        let timeout = Duration::from_millis(timeout_ms.min(STREAM_POLL_MAX_TIMEOUT_MS));
        let deadline = Instant::now() + timeout;
        let mut state = match self.state.lock() {
            Ok(guard) => guard,
            Err(_) => {
                return json!({
                    "status": "error",
                    "error_code": ERR_TRANSPORT_UNAVAILABLE,
                    "message": "stream state lock poisoned",
                })
            }
        };
        loop {
            if state.lagged {
                state.lagged = false;
                state.queue.clear();
                let next_offset = state.last_next_offset;
                return json!({
                    "status": "lagged",
                    "next_offset": next_offset,
                });
            }
            if let Some(frame) = state.queue.pop_front() {
                return json!({
                    "status": "frame",
                    "frame": frame,
                });
            }
            if state.closed {
                return match &state.terminal_error {
                    Some((code, message)) => json!({
                        "status": "error",
                        "error_code": code,
                        "message": message,
                    }),
                    None => json!({ "status": "closed" }),
                };
            }
            let now = Instant::now();
            if now >= deadline {
                return json!({ "status": "timeout" });
            }
            let remaining = deadline.saturating_duration_since(now);
            match self.wake.wait_timeout(state, remaining) {
                Ok((guard, _)) => state = guard,
                Err(_) => {
                    return json!({
                        "status": "error",
                        "error_code": ERR_TRANSPORT_UNAVAILABLE,
                        "message": "stream state lock poisoned",
                    })
                }
            }
        }
    }

    /// Idempotently closes the stream, aborts the background reader and wakes
    /// any thread blocked in `poll()`.
    pub fn close(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.cancelled = true;
            state.closed = true;
        }
        if let Ok(mut task) = self.task.lock() {
            if let Some(handle) = task.take() {
                handle.abort();
            }
        }
        self.wake.notify_all();
    }

    #[cfg(test)]
    pub(crate) fn detached_for_test(request_id: &str) -> Arc<ClientStream> {
        Arc::new(ClientStream::new(request_id.to_string(), 0))
    }

    #[cfg(test)]
    pub(crate) fn push_frame_for_test(&self, frame: Value) -> bool {
        self.push_frame(frame)
    }
}

pub struct ClientSession {
    identity: ClientIdentity,
    runtime: tokio::runtime::Runtime,
    endpoint: Mutex<Option<Endpoint>>,
    connection: Mutex<Option<VersionedConnection>>,
    last_target: Mutex<Option<EndpointAddr>>,
    next_generation: AtomicU64,
    active_streams: AtomicUsize,
    last_replace_reason: Mutex<String>,
    streams: Mutex<Vec<Weak<ClientStream>>>,
}

impl ClientSession {
    pub fn new(state_dir: &str) -> Result<Self, NativeError> {
        if state_dir.trim().is_empty() {
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "state_dir is required",
            ));
        }
        let identity = ClientIdentity::load_or_create(std::path::Path::new(state_dir))
            .map_err(|_| {
                NativeError::new(
                    ERR_TRANSPORT_UNAVAILABLE,
                    "failed to initialize client identity",
                )
            })?;
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("abel-tunnel-jni")
            .build()
            .map_err(|_| {
                NativeError::new(
                    ERR_TRANSPORT_UNAVAILABLE,
                    "failed to initialize client runtime",
                )
            })?;
        Ok(Self {
            identity,
            runtime,
            endpoint: Mutex::new(None),
            connection: Mutex::new(None),
            last_target: Mutex::new(None),
            next_generation: AtomicU64::new(0),
            active_streams: AtomicUsize::new(0),
            last_replace_reason: Mutex::new(String::new()),
            streams: Mutex::new(Vec::new()),
        })
    }

    pub fn client_node_id(&self) -> &str {
        self.identity.node_id()
    }

    pub fn connect(&self, endpoint_json: &str) -> Result<Value, NativeError> {
        let parsed = parse_endpoint_json(endpoint_json)?;
        let targets = self.resolve_connect_targets(
            parsed.endpoint_id,
            parsed.addr,
            parsed.relay_hint.as_deref(),
        )?;
        let host_node_id = parsed.endpoint_id.to_string();
        self.runtime.block_on(self.connect_targets(targets))?;
        Ok(json!({
            "connected": true,
            "host_node_id": host_node_id,
        }))
    }

    pub fn pair(&self, ticket_json: &str, device_label: &str) -> Result<Value, NativeError> {
        let context = parse_pair_context(ticket_json)?;
        let token_for_redaction = context.pair_token.clone();
        let label = normalize_device_label(device_label, None);
        let result = self.runtime.block_on(self.pair_async(context, label));
        result.map_err(|error| error.redact(&token_for_redaction))
    }

    pub fn call(&self, request_json: &str) -> Result<Value, NativeError> {
        let value: Value = serde_json::from_str(request_json)
            .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid rpc request payload"))?;
        let meta = validate_rpc_request(&value)?;
        let connection = self.current_connection()?;
        let wait = Duration::from_millis(meta.deadline_ms.saturating_add(RESPONSE_GRACE_MS));
        let response = self
            .runtime
            .block_on(self.exchange_guarded(&connection, &value, wait))?;
        interpret_rpc_response(response, &meta.request_id)
    }

    /// Opens a pull-based streaming RPC. Validates the first request frame,
    /// writes it, half-closes the QUIC send side, and spawns a background task
    /// that drains all response frames into a bounded queue.
    pub fn open_stream(&self, request_json: &str) -> Result<Arc<ClientStream>, NativeError> {
        let value: Value = serde_json::from_str(request_json)
            .map_err(|_| NativeError::new(ERR_INVALID_REQUEST, "invalid rpc request payload"))?;
        let meta = validate_rpc_request(&value)?;
        let connection = self.current_connection()?;
        let recv = self.runtime.block_on(async {
            let (mut send, recv) = connection
                .conn
                .open_bi()
                .await
                .map_err(|_| NativeError::new(ERR_STREAM_RESET, "failed to open stream"))?;
            write_json_frame(&mut send, &value)
                .await
                .map_err(FrameError::into_native)?;
            let _ = send.shutdown().await;
            Ok::<RecvStream, NativeError>(recv)
        })?;
        let stream = Arc::new(ClientStream::new(
            meta.request_id.clone(),
            connection.generation,
        ));
        {
            let mut registry = self.streams.lock().map_err(|_| {
                NativeError::new(
                    ERR_TRANSPORT_UNAVAILABLE,
                    "session stream registry is unavailable",
                )
            })?;
            registry.retain(|weak| weak.strong_count() > 0);
            registry.push(Arc::downgrade(&stream));
        }
        let reader_stream = Arc::clone(&stream);
        let handle = self.runtime.spawn(async move {
            reader_stream.run_reader(recv).await;
        });
        stream.attach_task(handle);
        Ok(stream)
    }

    pub fn cancel(&self, request_id: &str) -> Result<Value, NativeError> {
        let id = parse_request_id_arg(request_id)?;
        let connection = self.current_connection()?;
        let frame = control_cancel_frame(&id);
        let response = self
            .runtime
            .block_on(self.exchange_guarded(&connection, &frame, CONTROL_TIMEOUT))?;
        interpret_control_response(response, Some(&id))
    }

    pub fn estop(&self) -> Result<Value, NativeError> {
        let connection = self.current_connection()?;
        let frame = control_estop_frame();
        let response = self
            .runtime
            .block_on(self.exchange_guarded(&connection, &frame, CONTROL_TIMEOUT))?;
        interpret_control_response(response, None)
    }

    pub fn diagnostics_snapshot(&self) -> ConnectionDiagnostics {
        let generation = match self.connection.lock() {
            Ok(guard) => match guard.as_ref() {
                Some(versioned) => versioned.generation,
                None => self.next_generation.load(Ordering::Acquire),
            },
            Err(_) => self.next_generation.load(Ordering::Acquire),
        };
        let last_replace_reason = self
            .last_replace_reason
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_default();
        ConnectionDiagnostics {
            connection_generation: generation,
            active_streams: self.active_streams.load(Ordering::Acquire),
            last_replace_reason,
        }
    }

    pub fn shutdown(&self) {
        let active_streams: Vec<Arc<ClientStream>> = match self.streams.lock() {
            Ok(mut registry) => registry
                .drain(..)
                .filter_map(|weak| weak.upgrade())
                .collect(),
            Err(_) => Vec::new(),
        };
        for stream in active_streams {
            stream.close();
        }
        let connection = match self.connection.lock() {
            Ok(mut guard) => {
                if guard.is_some() {
                    let _ = self.next_generation.fetch_add(1, Ordering::AcqRel);
                    self.set_replace_reason("shutdown");
                }
                guard.take()
            }
            Err(_) => None,
        };
        let endpoint = self.endpoint.lock().ok().and_then(|mut guard| guard.take());
        let _ = self.runtime.block_on(async {
            if let Some(connection) = connection {
                connection.conn.close(0u32.into(), b"close");
            }
            if let Some(endpoint) = endpoint {
                endpoint.close().await;
            }
        });
    }

    async fn pair_async(&self, context: PairContext, label: String) -> Result<Value, NativeError> {
        let connection = match self.current_connection() {
            Ok(connection) => connection,
            Err(_) => {
                let host_node_id = context.host_node_id.as_deref().ok_or_else(|| {
                    NativeError::new(ERR_TRANSPORT_UNAVAILABLE, "not connected to host")
                })?;
                let endpoint_id = parse_endpoint_id(host_node_id)?;
                let explicit_addr = match context.addr.as_deref() {
                    Some(addr) => Some(parse_endpoint_addr_text(endpoint_id, addr)?),
                    None => None,
                };
                let targets = self.resolve_connect_targets(
                    endpoint_id,
                    explicit_addr,
                    context.relay_hint.as_deref(),
                )?;
                self.connect_targets(targets).await?;
                self.current_connection()?
            }
        };
        if let Some(host_node_id) = context.host_node_id.as_deref() {
            if connection.conn.remote_id().to_string() != host_node_id {
                return Err(NativeError::new(
                    ERR_INVALID_REQUEST,
                    "connected host does not match pairing ticket",
                ));
            }
        }
        let frame = pair_request_frame(
            &context.pair_token,
            &label,
            context.strongbox_pubkey_spki_b64.as_deref(),
        );
        let response = self
            .exchange_guarded(&connection, &frame, PAIR_TIMEOUT)
            .await?;
        let result = interpret_pair_response(response);
        if result.is_ok() {
            self.release_pair_connection();
        }
        result
    }

    fn discovery_fallback_target(
        &self,
        endpoint_id: EndpointId,
        relay_hint: Option<&str>,
    ) -> Result<EndpointAddr, NativeError> {
        let mut discovery = EndpointAddr::new(endpoint_id);
        if let Some(hint) = relay_hint {
            discovery = apply_relay_hint(discovery, Some(hint))?;
        } else if let Some(cached) = self.cached_target(endpoint_id) {
            for relay in cached.relay_urls() {
                discovery = discovery.with_relay_url(relay.clone());
            }
        }
        Ok(discovery)
    }

    fn resolve_connect_targets(
        &self,
        endpoint_id: EndpointId,
        explicit_addr: Option<EndpointAddr>,
        relay_hint: Option<&str>,
    ) -> Result<Vec<EndpointAddr>, NativeError> {
        let discovery = self.discovery_fallback_target(endpoint_id, relay_hint)?;
        let pure = EndpointAddr::new(endpoint_id);
        if let Some(addr) = explicit_addr {
            let mut targets = vec![apply_relay_hint(addr, relay_hint)?];
            if discovery.relay_urls().next().is_some() && !targets.contains(&discovery) {
                targets.push(discovery);
            }
            if !targets.contains(&pure) {
                targets.push(pure);
            }
            return Ok(targets);
        }
        if discovery.relay_urls().next().is_some() {
            Ok(vec![discovery, pure])
        } else {
            Ok(vec![pure])
        }
    }

    fn release_pair_connection(&self) {
        let connection = match self.connection.lock() {
            Ok(mut guard) => {
                if guard.is_some() {
                    let _ = self.next_generation.fetch_add(1, Ordering::AcqRel);
                    self.set_replace_reason("pair_release");
                }
                guard.take()
            }
            Err(_) => None,
        };
        if let Some(connection) = connection {
            connection.conn.close(0u32.into(), b"pair complete");
        }
        if let Ok(mut cached) = self.last_target.lock() {
            if let Some(previous) = cached.take() {
                let mut relay_only = EndpointAddr::new(previous.id);
                for relay in previous.relay_urls() {
                    relay_only = relay_only.with_relay_url(relay.clone());
                }
                *cached = Some(relay_only);
            }
        }
    }

    async fn connect_targets(&self, targets: Vec<EndpointAddr>) -> Result<(), NativeError> {
        let deadline = tokio::time::Instant::now() + CONNECT_TIMEOUT;
        let total = targets.len();
        let mut last_error: Option<NativeError> = None;
        for (index, target) in targets.into_iter().enumerate() {
            let now = tokio::time::Instant::now();
            if now >= deadline {
                break;
            }
            let remaining = deadline.saturating_duration_since(now);
            let remaining_targets = total - index;
            let preferred_direct = index == 0 && target.ip_addrs().next().is_some();
            let limit = bounded_attempt_timeout(remaining, remaining_targets, preferred_direct);
            match self.connect_target_with_limit(target, limit).await {
                Ok(()) => return Ok(()),
                Err(error) if error.code == ERR_INVALID_REQUEST => return Err(error),
                Err(error) => {
                    last_error = Some(error);
                    if index + 1 >= total {
                        break;
                    }
                    // Let the cancelled attempt settle before reusing the same endpoint id.
                    tokio::time::sleep(FALLBACK_BACKOFF).await;
                }
            }
        }
        Err(last_error.unwrap_or_else(|| {
            NativeError::new(ERR_CONNECT_TIMEOUT, "connection to host timed out")
        }))
    }

    async fn connect_target_with_limit(
        &self,
        target: EndpointAddr,
        limit: Duration,
    ) -> Result<(), NativeError> {
        let endpoint = self.ensure_endpoint().await?;
        let connection = match timeout(limit, endpoint.connect(target.clone(), ALPN)).await {
            Ok(Ok(connection)) => connection,
            Ok(Err(_)) => {
                return Err(NativeError::new(
                    ERR_TRANSPORT_UNAVAILABLE,
                    "failed to connect to host",
                ))
            }
            Err(_) => {
                return Err(NativeError::new(
                    ERR_CONNECT_TIMEOUT,
                    "connection to host timed out",
                ))
            }
        };
        if connection.remote_id() != target.id {
            connection.close(0u32.into(), b"identity mismatch");
            return Err(NativeError::new(
                ERR_INVALID_REQUEST,
                "host identity mismatch",
            ));
        }
        let previous = {
            let mut guard = self.connection.lock().map_err(|_| {
                NativeError::new(ERR_TRANSPORT_UNAVAILABLE, "session connection lock poisoned")
            })?;
            let generation = self.next_generation.fetch_add(1, Ordering::AcqRel) + 1;
            let reason = if guard.is_some() { "reconnect" } else { "connect" };
            self.set_replace_reason(reason);
            guard.replace(VersionedConnection {
                conn: connection,
                generation,
            })
        };
        if let Some(previous) = previous {
            previous.conn.close(0u32.into(), b"replaced");
        }
        let mut cached = self.last_target.lock().map_err(|_| {
            NativeError::new(ERR_TRANSPORT_UNAVAILABLE, "session target lock poisoned")
        })?;
        *cached = Some(target);
        Ok(())
    }

    async fn ensure_endpoint(&self) -> Result<Endpoint, NativeError> {
        {
            let guard = self.endpoint.lock().map_err(|_| {
                NativeError::new(ERR_TRANSPORT_UNAVAILABLE, "session endpoint lock poisoned")
            })?;
            if let Some(endpoint) = guard.as_ref() {
                return Ok(endpoint.clone());
            }
        }
        let bind_result = timeout(
            BIND_TIMEOUT,
            Endpoint::builder(presets::N0)
                .proxy_from_env()
                .secret_key(self.identity.secret_key())
                .alpns(vec![ALPN.to_vec()])
                .bind(),
        )
        .await
        .map_err(|_| {
            NativeError::new(
                ERR_TRANSPORT_UNAVAILABLE,
                "client endpoint bind timed out",
            )
        })?;
        let new_endpoint = bind_result.map_err(|_| {
            NativeError::new(
                ERR_TRANSPORT_UNAVAILABLE,
                "failed to bind client endpoint",
            )
        })?;
        let mut guard = self.endpoint.lock().map_err(|_| {
            NativeError::new(ERR_TRANSPORT_UNAVAILABLE, "session endpoint lock poisoned")
        })?;
        if let Some(existing) = guard.as_ref().cloned() {
            drop(guard);
            new_endpoint.close().await;
            return Ok(existing);
        }
        *guard = Some(new_endpoint.clone());
        Ok(new_endpoint)
    }

    fn cached_target(&self, endpoint_id: EndpointId) -> Option<EndpointAddr> {
        self.last_target
            .lock()
            .ok()
            .and_then(|guard| guard.as_ref().filter(|target| target.id == endpoint_id).cloned())
    }

    fn set_replace_reason(&self, reason: &str) {
        if let Ok(mut guard) = self.last_replace_reason.lock() {
            *guard = reason.to_string();
        }
    }

    fn current_connection(&self) -> Result<VersionedConnection, NativeError> {
        let mut guard = self.connection.lock().map_err(|_| {
            NativeError::new(ERR_TRANSPORT_UNAVAILABLE, "session connection lock poisoned")
        })?;
        let connection = guard.as_ref().cloned().ok_or_else(|| {
            NativeError::new(ERR_TRANSPORT_UNAVAILABLE, "not connected to host")
        })?;
        if connection.conn.close_reason().is_some() {
            let _ = guard.take();
            return Err(NativeError::new(ERR_STREAM_RESET, "connection is closed"));
        }
        Ok(connection)
    }

    async fn exchange_guarded(
        &self,
        connection: &VersionedConnection,
        frame: &Value,
        limit: Duration,
    ) -> Result<Value, NativeError> {
        let _active = ActiveStreamGuard::new(&self.active_streams);
        let result = self.exchange_on(&connection.conn, frame, limit).await;
        result.map_err(|error| self.normalize_stream_error(error, connection.generation))
    }

    fn normalize_stream_error(&self, error: NativeError, stream_generation: u64) -> NativeError {
        if error.code == ERR_STREAM_RESET
            && self.next_generation.load(Ordering::Acquire) > stream_generation
        {
            return NativeError::new(
                ERR_STALE_CONNECTION,
                "connection was replaced while request was in flight",
            );
        }
        error
    }

    async fn exchange_on(
        &self,
        connection: &Connection,
        frame: &Value,
        limit: Duration,
    ) -> Result<Value, NativeError> {
        let exchange = async {
            let (mut send, mut recv) = connection
                .open_bi()
                .await
                .map_err(|_| NativeError::new(ERR_STREAM_RESET, "failed to open stream"))?;
            write_json_frame(&mut send, frame)
                .await
                .map_err(FrameError::into_native)?;
            let _ = send.shutdown().await;
            match read_json_frame(&mut recv)
                .await
                .map_err(FrameError::into_native)?
            {
                Some(value) => Ok(value),
                None => Err(NativeError::new(
                    ERR_STREAM_RESET,
                    "stream closed before response",
                )),
            }
        };
        match timeout(limit, exchange).await {
            Ok(result) => result,
            Err(_) => Err(NativeError::new(
                ERR_DEADLINE_EXCEEDED,
                "operation timed out",
            )),
        }
    }
}

fn bounded_attempt_timeout(
    remaining: Duration,
    remaining_targets: usize,
    preferred_direct: bool,
) -> Duration {
    if remaining_targets <= 1 {
        return remaining;
    }
    if preferred_direct {
        return remaining.min(PREFERRED_DIRECT_TIMEOUT);
    }
    let divisor = u32::try_from(remaining_targets).unwrap_or(u32::MAX).max(1);
    remaining / divisor
}

#[cfg(test)]
mod tests {
    use super::*;
    use iroh::{RelayMode, RelayUrl, SecretKey, TransportAddr};
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
    use std::sync::Arc;
    use std::time::{SystemTime, UNIX_EPOCH};

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_state_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "abel-tunnel-jni-client-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn minimal_server_endpoint(session: &ClientSession, secret: SecretKey) -> Endpoint {
        session.runtime.block_on(async {
            Endpoint::builder(presets::Minimal)
                .relay_mode(RelayMode::Disabled)
                .clear_address_lookup()
                .bind_addr("127.0.0.1:0")
                .unwrap()
                .secret_key(secret)
                .alpns(vec![ALPN.to_vec()])
                .bind()
                .await
                .unwrap()
        })
    }

    fn occupied_loopback_socket() -> (std::net::SocketAddr, std::net::UdpSocket) {
        let socket = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let addr = socket.local_addr().unwrap();
        (addr, socket)
    }

    #[test]
    fn rejects_blank_state_dir() {
        let error = match ClientSession::new("   ") {
            Ok(_) => panic!("blank state dir must fail"),
            Err(error) => error,
        };
        assert_eq!(error.code, ERR_INVALID_REQUEST);
    }

    #[test]
    fn protocol_version_constant_is_one() {
        assert_eq!(crate::protocol::PROTOCOL_VERSION, 1);
    }

    #[test]
    fn closed_connection_is_taken_and_reported_as_stream_reset() {
        let dir = temp_state_dir("dead-connection");
        let session = ClientSession::new(&dir.to_string_lossy()).unwrap();
        let server = session.runtime.block_on(async {
            Endpoint::builder(presets::Minimal)
                .relay_mode(RelayMode::Disabled)
                .clear_address_lookup()
                .bind_addr("127.0.0.1:0")
                .unwrap()
                .secret_key(SecretKey::generate())
                .alpns(vec![ALPN.to_vec()])
                .bind()
                .await
                .unwrap()
        });
        let socket = server.bound_sockets()[0];
        let host_node_id = server.id().to_string();
        let accept = session.runtime.spawn(async move {
            let incoming = server.accept().await.expect("incoming connection");
            let connection = incoming.await.expect("accepted connection");
            tokio::time::sleep(Duration::from_secs(5)).await;
            let _ = connection;
            server.close().await;
        });
        let endpoint_json = json!({
            "host_node_id": host_node_id,
            "addr": socket.to_string(),
        })
        .to_string();
        session.connect(&endpoint_json).unwrap();
        let connection = session
            .connection
            .lock()
            .unwrap()
            .as_ref()
            .map(|versioned| versioned.conn.clone())
            .expect("connection cached");
        connection.close(0u32.into(), b"test close");
        session.runtime.block_on(async {
            let deadline = tokio::time::Instant::now() + Duration::from_secs(2);
            while connection.close_reason().is_none() && tokio::time::Instant::now() < deadline {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        });
        assert!(
            connection.close_reason().is_some(),
            "connection should be observed closed"
        );
        let error = session
            .current_connection()
            .expect_err("closed connection must fail");
        assert_eq!(error.code, ERR_STREAM_RESET);
        assert!(
            session.connection.lock().unwrap().is_none(),
            "dead connection must be removed from the session"
        );
        accept.abort();
        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn connect_without_addr_ignores_cached_direct_socket_and_keeps_relay_fallback() {
        let dir = temp_state_dir("target-resolution");
        let session = ClientSession::new(&dir.to_string_lossy()).unwrap();
        let host_id: EndpointId = SecretKey::generate()
            .public()
            .to_string()
            .parse()
            .unwrap();
        let stale_socket: std::net::SocketAddr = "127.0.0.1:41001".parse().unwrap();
        let relay: RelayUrl = "https://relay.example.invalid".parse().unwrap();

        {
            let mut cached = session.last_target.lock().unwrap();
            *cached = Some(EndpointAddr::new(host_id).with_ip_addr(stale_socket));
        }
        let direct_only = session
            .resolve_connect_targets(host_id, None, None)
            .unwrap();
        assert_eq!(direct_only.len(), 1);
        assert_eq!(direct_only[0].id, host_id);
        assert!(
            direct_only[0].addrs.is_empty(),
            "cached direct socket must not be reused for a no-addr reconnect"
        );

        {
            let mut cached = session.last_target.lock().unwrap();
            *cached = Some(
                EndpointAddr::new(host_id)
                    .with_ip_addr(stale_socket)
                    .with_relay_url(relay.clone()),
            );
        }
        let relay_only = session
            .resolve_connect_targets(host_id, None, None)
            .unwrap();
        assert_eq!(relay_only.len(), 2);
        assert!(
            relay_only[0]
                .addrs
                .iter()
                .all(|addr| !matches!(addr, TransportAddr::Ip(_))),
            "cached relay hint must not carry the stale direct socket"
        );
        assert!(relay_only[0].relay_urls().any(|candidate| candidate == &relay));
        assert_eq!(relay_only[1].id, host_id);
        assert!(relay_only[1].addrs.is_empty());

        let relay_text = relay.to_string();
        let hinted = session
            .resolve_connect_targets(host_id, None, Some(&relay_text))
            .unwrap();
        assert_eq!(hinted.len(), 2);
        assert!(hinted[0].addrs.iter().all(|addr| !matches!(addr, TransportAddr::Ip(_))));
        assert!(hinted[0].relay_urls().any(|candidate| candidate == &relay));
        assert!(hinted[1].addrs.is_empty());

        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn explicit_addr_is_preferred_and_connects_without_fallback() {
        let dir = temp_state_dir("explicit-preferred");
        let session = ClientSession::new(&dir.to_string_lossy()).unwrap();
        let server = minimal_server_endpoint(&session, SecretKey::generate());
        let socket = server.bound_sockets()[0];
        let host_id = server.id();
        let accept = session.runtime.spawn(async move {
            let incoming = server.accept().await.expect("incoming connection");
            let connection = incoming.await.expect("accepted connection");
            tokio::time::sleep(Duration::from_millis(200)).await;
            drop(connection);
            server.close().await;
        });
        let relay: RelayUrl = "https://relay.example.invalid".parse().unwrap();
        let explicit = EndpointAddr::new(host_id).with_ip_addr(socket);
        let targets = session
            .resolve_connect_targets(host_id, Some(explicit.clone()), Some(&relay.to_string()))
            .unwrap();
        assert_eq!(targets.len(), 3);
        assert_eq!(targets[0], explicit.clone().with_relay_url(relay.clone()));
        assert!(targets[1].ip_addrs().next().is_none());
        assert!(targets[1].relay_urls().any(|candidate| candidate == &relay));
        assert_eq!(targets[2], EndpointAddr::new(host_id));

        let endpoint_json = json!({
            "host_node_id": host_id.to_string(),
            "addr": socket.to_string(),
        })
        .to_string();
        session.connect(&endpoint_json).unwrap();
        let cached = session
            .last_target
            .lock()
            .unwrap()
            .clone()
            .expect("cached target");
        assert_eq!(cached.id, host_id);
        assert!(cached.ip_addrs().any(|candidate| *candidate == socket));

        accept.abort();
        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn stale_explicit_addr_appends_discovery_and_pure_node_id_fallbacks() {
        let dir = temp_state_dir("stale-explicit-plan");
        let session = ClientSession::new(&dir.to_string_lossy()).unwrap();
        let host_id: EndpointId = SecretKey::generate()
            .public()
            .to_string()
            .parse()
            .unwrap();
        let (stale_socket, _stale_socket_guard) = occupied_loopback_socket();
        let stale = EndpointAddr::new(host_id).with_ip_addr(stale_socket);
        let relay: RelayUrl = "https://relay.example.invalid".parse().unwrap();

        let targets = session
            .resolve_connect_targets(host_id, Some(stale.clone()), Some(&relay.to_string()))
            .unwrap();
        assert_eq!(targets.len(), 3);
        assert_eq!(targets[0], stale.clone().with_relay_url(relay.clone()));
        assert!(targets[1].ip_addrs().next().is_none());
        assert!(targets[1].relay_urls().any(|candidate| candidate == &relay));
        assert_eq!(targets[2], EndpointAddr::new(host_id));

        let without_relay = session
            .resolve_connect_targets(host_id, Some(stale.clone()), None)
            .unwrap();
        assert_eq!(without_relay, vec![stale, EndpointAddr::new(host_id)]);

        {
            let mut cached = session.last_target.lock().unwrap();
            *cached = Some(EndpointAddr::new(host_id).with_relay_url(relay.clone()));
        }
        let with_cached_relay = session
            .resolve_connect_targets(
                host_id,
                Some(EndpointAddr::new(host_id).with_ip_addr(stale_socket)),
                None,
            )
            .unwrap();
        assert_eq!(with_cached_relay.len(), 3);
        assert!(with_cached_relay[0]
            .ip_addrs()
            .any(|candidate| *candidate == stale_socket));
        assert!(with_cached_relay[1].ip_addrs().next().is_none());
        assert!(with_cached_relay[1]
            .relay_urls()
            .any(|candidate| candidate == &relay));
        assert_eq!(with_cached_relay[2], EndpointAddr::new(host_id));

        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn stale_preferred_target_falls_back_to_next_target_within_bounded_timeout() {
        let dir = temp_state_dir("stale-explicit-fallback");
        let session = ClientSession::new(&dir.to_string_lossy()).unwrap();
        let server = minimal_server_endpoint(&session, SecretKey::generate());
        let valid_socket = server.bound_sockets()[0];
        let host_id = server.id();
        let (stale_socket, _stale_socket_guard) = occupied_loopback_socket();
        let stale = EndpointAddr::new(host_id).with_ip_addr(stale_socket);
        let valid = EndpointAddr::new(host_id).with_ip_addr(valid_socket);
        let accept = session.runtime.spawn(async move {
            let incoming = server.accept().await.expect("incoming connection");
            let connection = incoming.await.expect("accepted connection");
            tokio::time::sleep(Duration::from_millis(200)).await;
            drop(connection);
            server.close().await;
        });
        let started = tokio::time::Instant::now();
        session
            .runtime
            .block_on(session.connect_targets(vec![stale, valid]))
            .expect("stale preferred target must fall back to a reachable target");
        let elapsed = started.elapsed();
        assert!(
            elapsed <= CONNECT_TIMEOUT + Duration::from_secs(1),
            "fallback must stay bounded, took {elapsed:?}"
        );
        let cached = session
            .last_target
            .lock()
            .unwrap()
            .clone()
            .expect("cached fallback target");
        assert_eq!(cached.id, host_id);
        assert!(cached.ip_addrs().any(|candidate| *candidate == valid_socket));

        accept.abort();
        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn no_explicit_addr_uses_default_discovery_path() {
        let dir = temp_state_dir("default-discovery");
        let session = ClientSession::new(&dir.to_string_lossy()).unwrap();
        let host_id: EndpointId = SecretKey::generate()
            .public()
            .to_string()
            .parse()
            .unwrap();
        let relay: RelayUrl = "https://relay.example.invalid".parse().unwrap();

        let pure_only = session
            .resolve_connect_targets(host_id, None, None)
            .unwrap();
        assert_eq!(pure_only, vec![EndpointAddr::new(host_id)]);

        let relay_then_pure = session
            .resolve_connect_targets(host_id, None, Some(&relay.to_string()))
            .unwrap();
        assert_eq!(relay_then_pure.len(), 2);
        assert!(relay_then_pure[0].ip_addrs().next().is_none());
        assert!(relay_then_pure[0]
            .relay_urls()
            .any(|candidate| candidate == &relay));
        assert_eq!(relay_then_pure[1], EndpointAddr::new(host_id));

        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn bounded_attempt_timeout_reserves_budget_for_fallback_targets() {
        let first = bounded_attempt_timeout(CONNECT_TIMEOUT, 3, true);
        assert_eq!(first, PREFERRED_DIRECT_TIMEOUT);
        let after_first = CONNECT_TIMEOUT - first;
        let second = bounded_attempt_timeout(after_first, 2, false);
        assert_eq!(second, after_first / 2);
        let after_second = after_first - second;
        let third = bounded_attempt_timeout(after_second, 1, false);
        assert_eq!(third, after_second);
        assert_eq!(first + second + third, CONNECT_TIMEOUT);
        assert!(second >= Duration::from_secs(3));
        assert!(third >= Duration::from_secs(3));

        assert_eq!(bounded_attempt_timeout(CONNECT_TIMEOUT, 1, true), CONNECT_TIMEOUT);
        assert_eq!(
            bounded_attempt_timeout(CONNECT_TIMEOUT, 2, false),
            Duration::from_secs(5)
        );
        let small = Duration::from_millis(300);
        assert_eq!(bounded_attempt_timeout(small, 3, true), small);
    }

    fn session_call_request(request_id: &str) -> String {
        json!({
            "protocol_version": 1,
            "request_id": request_id,
            "effect_tier": "read_only",
            "tool_id": "host.ping",
            "args": {},
            "deadline_ms": 2_000,
        })
        .to_string()
    }

    #[test]
    fn stale_connection_replacement_maps_in_flight_stream_to_stale_connection() {
        let dir = temp_state_dir("stale-generation");
        let session = Arc::new(ClientSession::new(&dir.to_string_lossy()).unwrap());
        let server = minimal_server_endpoint(&session, SecretKey::generate());
        let socket = server.bound_sockets()[0];
        let host_id = server.id();
        let (first_stream_tx, first_stream_rx) = std::sync::mpsc::channel();
        let server_task = session.runtime.spawn(async move {
            let incoming1 = server.accept().await.expect("first incoming connection");
            let conn1 = incoming1.await.expect("first connection");
            let (_send1, mut recv1) = conn1.accept_bi().await.expect("first bi stream");
            let _ = read_json_frame(&mut recv1)
                .await
                .expect("first request frame")
                .expect("first request present");
            let _ = first_stream_tx.send(());
            let incoming2 = server.accept().await.expect("second incoming connection");
            let conn2 = incoming2.await.expect("second connection");
            conn1.close(0u32.into(), b"old replaced");
            tokio::time::sleep(Duration::from_secs(5)).await;
            drop(conn2);
            server.close().await;
        });
        let endpoint_json = json!({
            "host_node_id": host_id.to_string(),
            "addr": socket.to_string(),
        })
        .to_string();
        session.connect(&endpoint_json).unwrap();
        let initial = session.diagnostics_snapshot();
        assert_eq!(initial.connection_generation, 1);
        assert_eq!(initial.active_streams, 0);
        assert_eq!(initial.last_replace_reason, "connect");

        let call_session = Arc::clone(&session);
        let call_thread = std::thread::spawn(move || {
            call_session.call(&session_call_request("req-stale"))
        });
        first_stream_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("first stream must reach server");
        let in_flight = session.diagnostics_snapshot();
        assert_eq!(in_flight.connection_generation, 1);
        assert_eq!(in_flight.active_streams, 1);

        session.connect(&endpoint_json).unwrap();
        let replaced = session.diagnostics_snapshot();
        assert_eq!(replaced.connection_generation, 2);
        assert_eq!(replaced.last_replace_reason, "reconnect");

        let result = call_thread.join().expect("stale call thread panicked");
        let error = result.expect_err("in-flight call on replaced connection must fail");
        assert_eq!(error.code, ERR_STALE_CONNECTION);
        let settled = session.diagnostics_snapshot();
        assert_eq!(settled.connection_generation, 2);
        assert_eq!(settled.active_streams, 0);
        assert_eq!(settled.last_replace_reason, "reconnect");

        server_task.abort();
        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn same_connection_stream_reset_is_not_reclassified_as_stale() {
        let dir = temp_state_dir("same-generation-reset");
        let session = Arc::new(ClientSession::new(&dir.to_string_lossy()).unwrap());
        let server = minimal_server_endpoint(&session, SecretKey::generate());
        let socket = server.bound_sockets()[0];
        let host_id = server.id();
        let (first_stream_tx, first_stream_rx) = std::sync::mpsc::channel();
        let server_task = session.runtime.spawn(async move {
            let incoming = server.accept().await.expect("incoming connection");
            let conn = incoming.await.expect("connection");
            let (_send, mut recv) = conn.accept_bi().await.expect("bi stream");
            let _ = read_json_frame(&mut recv)
                .await
                .expect("request frame")
                .expect("request present");
            let _ = first_stream_tx.send(());
            conn.close(0u32.into(), b"server reset");
            tokio::time::sleep(Duration::from_secs(1)).await;
            server.close().await;
        });
        let endpoint_json = json!({
            "host_node_id": host_id.to_string(),
            "addr": socket.to_string(),
        })
        .to_string();
        session.connect(&endpoint_json).unwrap();
        let initial = session.diagnostics_snapshot();
        assert_eq!(initial.connection_generation, 1);
        assert_eq!(initial.last_replace_reason, "connect");

        let call_session = Arc::clone(&session);
        let call_thread = std::thread::spawn(move || {
            call_session.call(&session_call_request("req-reset"))
        });
        first_stream_rx
            .recv_timeout(Duration::from_secs(5))
            .expect("stream must reach server");
        let result = call_thread.join().expect("reset call thread panicked");
        let error = result.expect_err("server-closed stream must fail");
        assert_eq!(error.code, ERR_STREAM_RESET);
        let settled = session.diagnostics_snapshot();
        assert_eq!(settled.connection_generation, 1);
        assert_eq!(settled.active_streams, 0);
        assert_eq!(settled.last_replace_reason, "connect");

        server_task.abort();
        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn concurrent_calls_on_same_generation_share_connection_without_serializing() {
        let dir = temp_state_dir("parallel-streams");
        let session = Arc::new(ClientSession::new(&dir.to_string_lossy()).unwrap());
        let server = minimal_server_endpoint(&session, SecretKey::generate());
        let socket = server.bound_sockets()[0];
        let host_id = server.id();
        let (request_tx, request_rx) = std::sync::mpsc::channel::<String>();
        let release = Arc::new(AtomicBool::new(false));
        let release_server = Arc::clone(&release);
        let server_task = session.runtime.spawn(async move {
            let incoming = server.accept().await.expect("incoming connection");
            let conn = incoming.await.expect("connection");
            for _ in 0..2 {
                let (mut send, mut recv) = conn.accept_bi().await.expect("bi stream");
                let request_tx = request_tx.clone();
                let release = Arc::clone(&release_server);
                tokio::spawn(async move {
                    let request = read_json_frame(&mut recv)
                        .await
                        .expect("request frame")
                        .expect("request present");
                    let request_id = request
                        .get("request_id")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .to_string();
                    let _ = request_tx.send(request_id.clone());
                    while !release.load(Ordering::Acquire) {
                        tokio::time::sleep(Duration::from_millis(10)).await;
                    }
                    let response = json!({
                        "type": "rpc_response",
                        "protocol_version": 1,
                        "request_id": request_id,
                        "ok": true,
                        "status": "OK",
                        "payload": { "pong": true },
                    });
                    let _ = write_json_frame(&mut send, &response).await;
                    let _ = send.shutdown().await;
                    tokio::time::sleep(Duration::from_millis(100)).await;
                });
            }
            tokio::time::sleep(Duration::from_secs(5)).await;
            server.close().await;
        });
        let endpoint_json = json!({
            "host_node_id": host_id.to_string(),
            "addr": socket.to_string(),
        })
        .to_string();
        session.connect(&endpoint_json).unwrap();
        let initial = session.diagnostics_snapshot();
        assert_eq!(initial.connection_generation, 1);
        assert_eq!(initial.active_streams, 0);

        let call_a = Arc::clone(&session);
        let call_b = Arc::clone(&session);
        let thread_a = std::thread::spawn(move || call_a.call(&session_call_request("req-a")));
        let thread_b = std::thread::spawn(move || call_b.call(&session_call_request("req-b")));
        let mut seen = vec![
            request_rx
                .recv_timeout(Duration::from_secs(5))
                .expect("first request must reach server"),
            request_rx
                .recv_timeout(Duration::from_secs(5))
                .expect("second request must reach server"),
        ];
        seen.sort();
        assert_eq!(seen, vec!["req-a".to_string(), "req-b".to_string()]);
        let in_flight = session.diagnostics_snapshot();
        assert_eq!(in_flight.connection_generation, 1);
        assert_eq!(in_flight.active_streams, 2);
        assert_eq!(in_flight.last_replace_reason, "connect");

        release.store(true, Ordering::Release);
        let result_a = thread_a.join().expect("call A panicked");
        let result_b = thread_b.join().expect("call B panicked");
        assert_eq!(result_a.expect("call A")["payload"]["pong"], true);
        assert_eq!(result_b.expect("call B")["payload"]["pong"], true);
        let settled = session.diagnostics_snapshot();
        assert_eq!(settled.connection_generation, 1);
        assert_eq!(settled.active_streams, 0);
        assert_eq!(settled.last_replace_reason, "connect");

        server_task.abort();
        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }
    #[test]
    fn client_stream_poll_preserves_fifo_order_then_times_out_and_closes() {
        let stream = ClientStream::detached_for_test("req-stream-fifo");
        for (index, chunk) in ["one\n", "two\n", "three\n"].iter().enumerate() {
            let terminal = stream.push_frame(json!({
                "type": "rpc_response",
                "protocol_version": 1,
                "request_id": "req-stream-fifo",
                "ok": true,
                "status": "OK",
                "payload": {
                    "event": "chunk",
                    "next_offset": (index as u64 + 1) * 4,
                    "chunk": chunk,
                    "eof": false,
                },
            }));
            assert!(!terminal);
        }
        for (index, chunk) in ["one\n", "two\n", "three\n"].iter().enumerate() {
            let polled = stream.poll(0);
            assert_eq!(polled["status"].as_str(), Some("frame"));
            assert_eq!(polled["frame"]["payload"]["chunk"].as_str(), Some(*chunk));
            assert_eq!(
                polled["frame"]["payload"]["next_offset"].as_u64(),
                Some((index as u64 + 1) * 4)
            );
        }

        let started = Instant::now();
        let timed = stream.poll(30);
        assert_eq!(timed["status"].as_str(), Some("timeout"));
        assert!(
            started.elapsed() >= Duration::from_millis(20),
            "poll returned early: {:?}",
            started.elapsed()
        );

        stream.close();
        let closed = stream.poll(0);
        assert_eq!(closed["status"].as_str(), Some("closed"));
    }

    #[test]
    fn client_stream_bounded_queue_marks_lagged_and_reports_latest_offset() {
        let stream = ClientStream::detached_for_test("req-stream-lag");
        let total = STREAM_QUEUE_CAPACITY + 10;
        for index in 0..total {
            let terminal = stream.push_frame(json!({
                "type": "rpc_response",
                "protocol_version": 1,
                "request_id": "req-stream-lag",
                "ok": true,
                "status": "OK",
                "payload": {
                    "event": "chunk",
                    "next_offset": index as u64 + 1,
                    "chunk": format!("c{index}"),
                    "eof": false,
                },
            }));
            assert!(!terminal);
        }
        {
            let state = stream.state.lock().unwrap();
            assert_eq!(state.queue.len(), STREAM_QUEUE_CAPACITY);
            assert!(state.lagged);
            assert_eq!(state.last_next_offset, Some(total as u64));
        }
        let lagged = stream.poll(100);
        assert_eq!(lagged["status"].as_str(), Some("lagged"));
        assert_eq!(lagged["next_offset"].as_u64(), Some(total as u64));
        let after = stream.poll(0);
        assert_eq!(after["status"].as_str(), Some("timeout"));
        stream.close();
    }

    #[test]
    fn client_stream_close_is_idempotent_and_wakes_blocked_poll() {
        let stream = ClientStream::detached_for_test("req-stream-close");
        let blocked = Arc::clone(&stream);
        let waiter = std::thread::spawn(move || {
            let started = Instant::now();
            let outcome = blocked.poll(5_000);
            (outcome, started.elapsed())
        });
        std::thread::sleep(Duration::from_millis(50));
        let close_started = Instant::now();
        stream.close();
        let (outcome, waited) = waiter.join().expect("poll thread panicked");
        assert_eq!(outcome["status"].as_str(), Some("closed"));
        assert!(
            waited < Duration::from_millis(500),
            "blocked poll took too long to wake: {waited:?}"
        );
        assert!(close_started.elapsed() < Duration::from_millis(500));
        stream.close();
        stream.close();
        assert_eq!(stream.poll(0)["status"].as_str(), Some("closed"));
    }

    #[test]
    fn open_stream_receives_multiple_frames_then_closes_on_peer_eof() {
        let dir = temp_state_dir("stream-eof");
        let session = Arc::new(ClientSession::new(&dir.to_string_lossy()).unwrap());
        let server = minimal_server_endpoint(&session, SecretKey::generate());
        let socket = server.bound_sockets()[0];
        let host_id = server.id();
        let server_task = session.runtime.spawn(async move {
            let incoming = server.accept().await.expect("incoming connection");
            let connection = incoming.await.expect("accepted connection");
            let (mut send, mut recv) = connection.accept_bi().await.expect("bi stream");
            let request = read_json_frame(&mut recv)
                .await
                .expect("request frame")
                .expect("request present");
            assert_eq!(request["tool_id"], "job.subscribe");
            let frame_one = json!({
                "type": "rpc_response",
                "protocol_version": 1,
                "request_id": "req-stream-e2e",
                "ok": true,
                "status": "OK",
                "payload": {"event": "chunk", "next_offset": 4, "chunk": "one\n", "eof": false},
            });
            let frame_two = json!({
                "type": "rpc_response",
                "protocol_version": 1,
                "request_id": "req-stream-e2e",
                "ok": true,
                "status": "OK",
                "payload": {"event": "eof", "next_offset": 8, "chunk": "two\n", "eof": true, "state": "SUCCEEDED"},
            });
            write_json_frame(&mut send, &frame_one).await.unwrap();
            write_json_frame(&mut send, &frame_two).await.unwrap();
            let _ = send.shutdown().await;
            tokio::time::sleep(Duration::from_millis(300)).await;
            drop(connection);
            server.close().await;
        });
        let endpoint_json = json!({
            "host_node_id": host_id.to_string(),
            "addr": socket.to_string(),
        })
        .to_string();
        session.connect(&endpoint_json).unwrap();
        let request = json!({
            "protocol_version": 1,
            "request_id": "req-stream-e2e",
            "effect_tier": "read_only",
            "tool_id": "job.subscribe",
            "args": {"job_id": "job-1"},
            "deadline_ms": 0,
        })
        .to_string();
        let stream = session.open_stream(&request).unwrap();
        let first = stream.poll(2_000);
        assert_eq!(first["status"].as_str(), Some("frame"));
        assert_eq!(first["frame"]["payload"]["chunk"].as_str(), Some("one\n"));
        let second = stream.poll(2_000);
        assert_eq!(second["status"].as_str(), Some("frame"));
        assert_eq!(second["frame"]["payload"]["event"].as_str(), Some("eof"));
        assert_eq!(second["frame"]["payload"]["eof"].as_bool(), Some(true));
        let third = stream.poll(2_000);
        assert_eq!(third["status"].as_str(), Some("closed"));
        stream.close();
        server_task.abort();
        session.shutdown();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn session_shutdown_closes_active_streams_and_wakes_blocked_poll() {
        let dir = temp_state_dir("stream-shutdown");
        let session = Arc::new(ClientSession::new(&dir.to_string_lossy()).unwrap());
        let server = minimal_server_endpoint(&session, SecretKey::generate());
        let socket = server.bound_sockets()[0];
        let host_id = server.id();
        let server_task = session.runtime.spawn(async move {
            let incoming = server.accept().await.expect("incoming connection");
            let connection = incoming.await.expect("accepted connection");
            let (mut send, mut recv) = connection.accept_bi().await.expect("bi stream");
            let _ = read_json_frame(&mut recv).await.expect("request frame");
            let frame = json!({
                "type": "rpc_response",
                "protocol_version": 1,
                "request_id": "req-stream-shutdown",
                "ok": true,
                "status": "OK",
                "payload": {"event": "chunk", "next_offset": 3, "chunk": "hi\n", "eof": false},
            });
            write_json_frame(&mut send, &frame).await.unwrap();
            tokio::time::sleep(Duration::from_secs(5)).await;
            drop(connection);
            server.close().await;
        });
        let endpoint_json = json!({
            "host_node_id": host_id.to_string(),
            "addr": socket.to_string(),
        })
        .to_string();
        session.connect(&endpoint_json).unwrap();
        let request = json!({
            "protocol_version": 1,
            "request_id": "req-stream-shutdown",
            "effect_tier": "read_only",
            "tool_id": "job.subscribe",
            "args": {"job_id": "job-1"},
            "deadline_ms": 0,
        })
        .to_string();
        let stream = session.open_stream(&request).unwrap();
        let first = stream.poll(2_000);
        assert_eq!(first["status"].as_str(), Some("frame"));
        assert_eq!(first["frame"]["payload"]["chunk"].as_str(), Some("hi\n"));
        let blocked = Arc::clone(&stream);
        let waiter = std::thread::spawn(move || {
            let started = Instant::now();
            let outcome = blocked.poll(5_000);
            (outcome, started.elapsed())
        });
        std::thread::sleep(Duration::from_millis(50));
        session.shutdown();
        let (outcome, waited) = waiter.join().expect("poll thread panicked");
        assert_eq!(outcome["status"].as_str(), Some("closed"));
        assert!(
            waited < Duration::from_millis(500),
            "session shutdown did not wake blocked poll promptly: {waited:?}"
        );
        server_task.abort();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
