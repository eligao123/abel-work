//! Real iroh transport (feature `iroh-transport`): custom ALPN, fail-closed
//! peer authorization, pairing handshake, and length-prefixed JSON RPC streams.

use std::io::IsTerminal;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use iroh::endpoint::presets;
use iroh::endpoint::{Connection, RecvStream, SendStream};
use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMode, TransportAddr};
use serde_json::{json, Value};
use tokio::sync::oneshot;
use tokio::task::{JoinHandle, JoinSet};

use crate::identity::HostIdentity;
use crate::rpc::{
    job_error_response, parse_job_subscribe_args, read_json_frame, write_json_frame,
    ControlRequest, ControlResponse, HostService, PairRequest, PairResponse, RpcRequest,
    RpcResponse, ALPN, ERR_INVALID_REQUEST, ERR_JOB_INTERNAL, ERR_PEER_UNAUTHORIZED,
    ERR_PROTOCOL_MISMATCH, PROTOCOL_VERSION,
};
use crate::uninstall::Layout;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndpointMode {
    Production,
    Local,
}

pub(crate) fn parse_bind_udp_addr(raw: Option<&str>) -> Result<Option<SocketAddr>, String> {
    let Some(text) = raw.map(str::trim).filter(|value| !value.is_empty()) else {
        return Ok(None);
    };
    text.parse::<SocketAddr>()
        .map(Some)
        .map_err(|_| "invalid ABEL_BIND_UDP_ADDR".to_string())
}

fn configured_bind_udp_addr() -> Result<Option<SocketAddr>, String> {
    match std::env::var("ABEL_BIND_UDP_ADDR") {
        Ok(raw) => parse_bind_udp_addr(Some(raw.as_str())),
        Err(std::env::VarError::NotPresent) => Ok(None),
        Err(std::env::VarError::NotUnicode(_)) => Err("invalid ABEL_BIND_UDP_ADDR".to_string()),
    }
}

pub(crate) fn effective_bind_udp_addr(raw: Option<&str>) -> Result<SocketAddr, String> {
    match parse_bind_udp_addr(raw)? {
        Some(addr) => Ok(addr),
        None => "127.0.0.1:0"
            .parse::<SocketAddr>()
            .map_err(|_| "invalid default bind address".to_string()),
    }
}

/// Binds an iroh endpoint with the host identity key and the fixed ALPN.
/// Production uses n0 discovery + relays and honors `ABEL_BIND_UDP_ADDR` when
/// set; Local is pure loopback direct IP with relays and address lookup
/// disabled for deterministic offline tests and never reads process env.
pub async fn bind_endpoint(identity: &HostIdentity, mode: EndpointMode) -> Result<Endpoint, String> {
    let builder = match mode {
        EndpointMode::Production => {
            let addr = match configured_bind_udp_addr()? {
                Some(addr) => addr,
                None => effective_bind_udp_addr(None)?,
            };
            Endpoint::builder(presets::N0)
                .proxy_from_env()
                .bind_addr(addr)
                .map_err(|_| "failed to configure bind address".to_string())?
        }
        EndpointMode::Local => Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Disabled)
            .clear_address_lookup()
            .bind_addr("127.0.0.1:0")
            .map_err(|_| "failed to configure local endpoint bind address".to_string())?,
    };
    builder
        .secret_key(identity.secret_key().clone())
        .alpns(vec![ALPN.to_vec()])
        .bind()
        .await
        .map_err(|_| "failed to bind iroh endpoint".to_string())
}

pub fn direct_addr(endpoint: &Endpoint) -> EndpointAddr {
    let mut addr = EndpointAddr::new(endpoint.id());
    for socket in endpoint.bound_sockets() {
        addr = addr.with_ip_addr(socket);
    }
    addr
}

fn ordered_ticket_addr_parts(
    base: &EndpointAddr,
    direct: &[SocketAddr],
) -> Vec<TransportAddr> {
    let mut parts: Vec<TransportAddr> = Vec::new();
    for transport in &base.addrs {
        if matches!(transport, TransportAddr::Ip(_)) {
            continue;
        }
        parts.push(transport.clone());
    }
    for socket in direct {
        parts.push(TransportAddr::Ip(*socket));
    }
    parts
}

fn compose_ticket_endpoint_addr(base: &EndpointAddr, direct: &[SocketAddr]) -> EndpointAddr {
    EndpointAddr::from_parts(base.id, ordered_ticket_addr_parts(base, direct))
}

#[derive(serde::Serialize)]
struct OrderedEndpointAddr {
    id: EndpointId,
    addrs: Vec<TransportAddr>,
}

/// Serializes the standard `EndpointAddr` JSON shape while preserving the
/// priority order of direct addresses (BTreeSet would reorder them).
pub fn serialize_ticket_addr_ordered(
    base: &EndpointAddr,
    direct: &[SocketAddr],
) -> Result<String, String> {
    let payload = OrderedEndpointAddr {
        id: base.id,
        addrs: ordered_ticket_addr_parts(base, direct),
    };
    serde_json::to_string(&payload)
        .map_err(|_| "failed to serialize endpoint address".to_string())
}

/// Bounded wait for local UDP bind addresses and iroh relay discovery. Network
/// restrictions degrade to whatever addresses are available and never block
/// ticket creation beyond `wait`.
pub async fn prepare_ticket_addr_bundle(
    endpoint: &Endpoint,
    advertise: &[SocketAddr],
    wait: Duration,
) -> (EndpointAddr, Option<String>, Option<String>) {
    let _ = tokio::time::timeout(wait, endpoint.online()).await;
    let base = endpoint.addr();
    let mut candidates: Vec<SocketAddr> = base.ip_addrs().copied().collect();
    candidates.extend(endpoint.bound_sockets());
    let selected = crate::ticket::select_direct_addrs(candidates, advertise);
    let ticket_addr = compose_ticket_endpoint_addr(&base, &selected);
    let addr_json = serialize_ticket_addr_ordered(&base, &selected).ok();
    let relay_hint = ticket_addr
        .relay_urls()
        .next()
        .or_else(|| base.relay_urls().next())
        .map(|relay| relay.to_string());
    (ticket_addr, addr_json, relay_hint)
}

pub async fn prepare_ticket_addr(
    endpoint: &Endpoint,
    advertise: &[SocketAddr],
    wait: Duration,
) -> (EndpointAddr, Option<String>) {
    let (ticket_addr, _, relay_hint) =
        prepare_ticket_addr_bundle(endpoint, advertise, wait).await;
    (ticket_addr, relay_hint)
}

pub const ENDPOINT_ADDR_WAIT: Duration = Duration::from_millis(2_500);

pub struct HostRuntime {
    endpoint: Endpoint,
    service: Arc<HostService>,
    mode: EndpointMode,
    shutdown_tx: Option<oneshot::Sender<()>>,
    join: Option<JoinHandle<()>>,
}

impl HostRuntime {
    pub async fn start(config_dir: PathBuf, mode: EndpointMode) -> Result<Self, String> {
        let identity = HostIdentity::load_or_create(&config_dir)?;
        let endpoint = bind_endpoint(&identity, mode).await?;
        let job_config = crate::up::try_job_config_for_config_dir(&config_dir)?;
        let host_label = crate::up::configured_host_label(&config_dir);
        let service = HostService::new_with_job_config_and_label(
            config_dir,
            identity.node_id_string(),
            job_config,
            host_label,
        );
        let (shutdown_tx, shutdown_rx) = oneshot::channel();
        let join = tokio::spawn(accept_loop(endpoint.clone(), service.clone(), shutdown_rx));
        Ok(Self {
            endpoint,
            service,
            mode,
            shutdown_tx: Some(shutdown_tx),
            join: Some(join),
        })
    }

    pub fn endpoint(&self) -> &Endpoint {
        &self.endpoint
    }

    pub fn service(&self) -> Arc<HostService> {
        self.service.clone()
    }

    pub fn node_id(&self) -> EndpointId {
        self.endpoint.id()
    }

    pub fn addr(&self) -> EndpointAddr {
        match self.mode {
            EndpointMode::Local => direct_addr(&self.endpoint),
            EndpointMode::Production => self.endpoint.addr(),
        }
    }

    pub async fn shutdown(&mut self) {
        if let Some(shutdown_tx) = self.shutdown_tx.take() {
            let _ = shutdown_tx.send(());
        }
        if let Some(join) = self.join.take() {
            let _ = join.await;
        }
    }
}

async fn accept_loop(
    endpoint: Endpoint,
    service: Arc<HostService>,
    shutdown_rx: oneshot::Receiver<()>,
) {
    tokio::pin!(shutdown_rx);
    let mut connections: JoinSet<()> = JoinSet::new();
    loop {
        tokio::select! {
            _ = &mut shutdown_rx => break,
            accepted = endpoint.accept() => {
                match accepted {
                    Some(incoming) => {
                        let service = service.clone();
                        connections.spawn(async move {
                            if let Ok(connection) = incoming.await {
                                handle_connection(connection, service).await;
                            }
                        });
                    }
                    None => break,
                }
            }
            Some(_) = connections.join_next(), if !connections.is_empty() => {}
        }
    }
    service.estop_all();
    connections.abort_all();
    while connections.join_next().await.is_some() {}
    endpoint.close().await;
}

/// Spawns the shared accept loop for `up` and daemon callers.
pub(crate) fn spawn_accept_loop(
    endpoint: Endpoint,
    service: Arc<HostService>,
) -> (oneshot::Sender<()>, JoinHandle<()>) {
    let (shutdown_tx, shutdown_rx) = oneshot::channel();
    let join = tokio::spawn(accept_loop(endpoint, service, shutdown_rx));
    (shutdown_tx, join)
}

async fn handle_connection(connection: Connection, service: Arc<HostService>) {
    let remote_id = connection.remote_id().to_string();
    let mut streams: JoinSet<()> = JoinSet::new();
    loop {
        tokio::select! {
            accepted = connection.accept_bi() => {
                match accepted {
                    Ok((send, recv)) => {
                        let service = service.clone();
                        let remote_id = remote_id.clone();
                        let connection = connection.clone();
                        streams.spawn(async move {
                            handle_stream(connection, send, recv, service, remote_id).await;
                        });
                    }
                    Err(_) => break,
                }
            }
            Some(_) = streams.join_next(), if !streams.is_empty() => {}
        }
    }
    streams.abort_all();
    while streams.join_next().await.is_some() {}
}

async fn write_response(send: &mut SendStream, value: &Value) {
    let _ = write_json_frame(send, value).await;
    use tokio::io::AsyncWriteExt;
    let _ = send.shutdown().await;
}

fn value_or_error<T: serde::Serialize>(value: T, fallback_code: &str) -> Value {
    serde_json::to_value(value).unwrap_or_else(|_| {
        json!({
            "type": "rpc_response",
            "protocol_version": PROTOCOL_VERSION,
            "request_id": "",
            "ok": false,
            "status": "ERROR",
            "error_code": fallback_code,
            "message": "failed to serialize response",
            "payload": null
        })
    })
}

async fn handle_stream(
    connection: Connection,
    mut send: SendStream,
    mut recv: RecvStream,
    service: Arc<HostService>,
    remote_id: String,
) {
    let parsed = match read_json_frame(&mut recv).await {
        Ok(Some(value)) => value,
        Ok(None) => return,
        Err(error) => {
            let response = RpcResponse::error(
                "",
                "ERROR",
                error.code(),
                "frame rejected by protocol limits",
            );
            write_response(&mut send, &value_or_error(response, ERR_INVALID_REQUEST)).await;
            let _ = connection;
            return;
        }
    };

    let frame_type = parsed
        .get("type")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();

    if frame_type == "pair" {
        let response = match serde_json::from_value::<PairRequest>(parsed) {
            Ok(request) => service.handle_pair(&remote_id, &request),
            Err(_) => PairResponse::error(ERR_INVALID_REQUEST, "invalid pair frame"),
        };
        write_response(&mut send, &value_or_error(response, ERR_INVALID_REQUEST)).await;
        return;
    }

    if !service.is_authorized(&remote_id) {
        let response_value = if frame_type == "CANCEL" || frame_type == "ESTOP" {
            let request_id = parsed
                .get("request_id")
                .and_then(Value::as_str)
                .map(str::to_string);
            let response = ControlResponse::error(
                ERR_PEER_UNAUTHORIZED,
                "peer is not authorized or has been revoked",
                request_id,
            );
            value_or_error(response, ERR_PEER_UNAUTHORIZED)
        } else {
            let request_id = parsed
                .get("request_id")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let response = RpcResponse::error(
                &request_id,
                "ERROR",
                ERR_PEER_UNAUTHORIZED,
                "peer is not authorized or has been revoked",
            );
            value_or_error(response, ERR_PEER_UNAUTHORIZED)
        };
        write_response(&mut send, &response_value).await;
        return;
    }

    let response_value = if frame_type == "CANCEL" || frame_type == "ESTOP" {
        match serde_json::from_value::<ControlRequest>(parsed) {
            Ok(request) => {
                let response = service.handle_control(&request);
                value_or_error(response, ERR_INVALID_REQUEST)
            }
            Err(_) => value_or_error(
                ControlResponse::error(ERR_INVALID_REQUEST, "invalid control frame", None),
                ERR_INVALID_REQUEST,
            ),
        }
    } else {
        match serde_json::from_value::<RpcRequest>(parsed) {
            Ok(request) => {
                if request.tool_id == "job.subscribe" {
                    match validate_job_subscribe_request(&request) {
                        Some(response) => {
                            write_response(&mut send, &value_or_error(response, ERR_INVALID_REQUEST))
                                .await;
                        }
                        None => {
                            handle_job_subscribe_stream(&mut send, &service, &request).await;
                        }
                    }
                    return;
                }
                #[cfg(feature = "agent-sandbox")]
                if request.tool_id == crate::rpc::TOOL_APPROVAL_SUBSCRIBE {
                    match validate_job_subscribe_request(&request) {
                        Some(response) => {
                            write_response(&mut send, &value_or_error(response, ERR_INVALID_REQUEST))
                                .await;
                        }
                        None => {
                            handle_approval_subscribe_stream(
                                &connection,
                                &mut send,
                                &service,
                                &request,
                            )
                            .await;
                        }
                    }
                    return;
                }
                #[cfg(feature = "agent-sandbox")]
                if request.tool_id == crate::rpc::TOOL_PLAN_SUBSCRIBE {
                    match validate_job_subscribe_request(&request) {
                        Some(response) => {
                            write_response(&mut send, &value_or_error(response, ERR_INVALID_REQUEST))
                                .await;
                        }
                        None => {
                            handle_plan_subscribe_stream(
                                &connection,
                                &mut send,
                                &service,
                                &request,
                            )
                            .await;
                        }
                    }
                    return;
                }
                let response = service.execute_rpc_for_peer(Some(&remote_id), &request).await;
                value_or_error(response, ERR_INVALID_REQUEST)
            }
            Err(_) => value_or_error(
                RpcResponse::error("", "ERROR", ERR_INVALID_REQUEST, "invalid rpc request frame"),
                ERR_INVALID_REQUEST,
            ),
        }
    };
    write_response(&mut send, &response_value).await;
}

fn validate_job_subscribe_request(request: &RpcRequest) -> Option<RpcResponse> {
    if request.protocol_version != PROTOCOL_VERSION {
        return Some(RpcResponse::error(
            &request.request_id,
            "ERROR",
            ERR_PROTOCOL_MISMATCH,
            "unsupported protocol_version",
        ));
    }
    if request.request_id.trim().is_empty() || request.request_id.len() > 128 {
        return Some(RpcResponse::error(
            &request.request_id,
            "ERROR",
            ERR_INVALID_REQUEST,
            "request_id is missing or too long",
        ));
    }
    None
}

async fn handle_job_subscribe_stream(
    send: &mut SendStream,
    service: &Arc<HostService>,
    request: &RpcRequest,
) {
    use tokio::io::AsyncWriteExt;

    let request_id = request.request_id.as_str();
    let params = match parse_job_subscribe_args(&request.args) {
        Ok(params) => params,
        Err(error) => {
            let response = job_error_response(request_id, &error);
            write_response(send, &value_or_error(response, ERR_INVALID_REQUEST)).await;
            return;
        }
    };
    let mut receiver = match service.jobs().subscribe(&params.job_id) {
        Ok(receiver) => receiver,
        Err(error) => {
            let response = job_error_response(request_id, &error);
            write_response(send, &value_or_error(response, ERR_JOB_INTERNAL)).await;
            return;
        }
    };
    let mut cursor = params.offset;
    let mut sender_closed = false;
    loop {
        let tail = match service
            .jobs()
            .tail(&params.job_id, Some(cursor), Some(params.max_bytes))
        {
            Ok(tail) => tail,
            Err(error) => {
                let response = job_error_response(request_id, &error);
                write_response(send, &value_or_error(response, ERR_JOB_INTERNAL)).await;
                return;
            }
        };
        let read_bytes = tail.next_offset.saturating_sub(tail.offset);
        if !tail.chunk.is_empty() || tail.eof {
            let event = if tail.eof { "eof" } else { "chunk" };
            let payload = json!({
                "event": event,
                "job_id": tail.job_id,
                "state": tail.state,
                "offset": tail.offset,
                "next_offset": tail.next_offset,
                "chunk": tail.chunk,
                "eof": tail.eof,
                "log_truncated": tail.log_truncated,
            });
            let response = RpcResponse::ok(request_id, payload);
            let frame = value_or_error(response, ERR_JOB_INTERNAL);
            if write_json_frame(send, &frame).await.is_err() {
                return;
            }
            cursor = tail.next_offset;
            if tail.eof {
                let _ = send.shutdown().await;
                return;
            }
            if read_bytes >= params.max_bytes as u64 {
                continue;
            }
        }
        match receiver.as_mut() {
            Some(rx) => {
                if sender_closed {
                    let _ = send.shutdown().await;
                    return;
                }
                match tokio::time::timeout(Duration::from_millis(500), rx.changed()).await {
                    Ok(Ok(())) => {
                        tokio::time::sleep(Duration::from_millis(params.batch_ms)).await;
                    }
                    Ok(Err(_)) => {
                        sender_closed = true;
                    }
                    Err(_) => {}
                }
            }
            None => {
                if read_bytes == 0 {
                    // Terminal job with no live sender and no further progress
                    // possible (for example a torn UTF-8 tail): close cleanly.
                    let _ = send.shutdown().await;
                    return;
                }
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        }
    }
}

#[cfg(feature = "agent-sandbox")]
async fn handle_approval_subscribe_stream(
    connection: &Connection,
    send: &mut SendStream,
    service: &Arc<HostService>,
    request: &RpcRequest,
) {
    use tokio::io::AsyncWriteExt;

    let request_id = request.request_id.as_str();
    let bus = match service.approval_bus() {
        Ok(bus) => bus,
        Err(message) => {
            let response = RpcResponse::error(
                request_id,
                "ERROR",
                crate::rpc::ERR_APPROVAL_BUS_UNAVAILABLE,
                &message,
            );
            write_response(
                send,
                &value_or_error(response, crate::rpc::ERR_APPROVAL_BUS_UNAVAILABLE),
            )
            .await;
            return;
        }
    };
    let mut receiver = bus.subscribe();
    let ledger = bus.ledger().clone();
    let mut seen_pending: std::collections::HashSet<String> = std::collections::HashSet::new();
    let initial_pending = match ledger.list_pending() {
        Ok(records) => records,
        Err(_) => {
            let response = RpcResponse::error(
                request_id,
                "ERROR",
                ERR_INVALID_REQUEST,
                "failed to list pending approvals",
            );
            write_response(send, &value_or_error(response, ERR_INVALID_REQUEST)).await;
            return;
        }
    };
    for record in initial_pending {
        if seen_pending.insert(record.approval_id.clone()) {
            let response = RpcResponse::ok(
                request_id,
                crate::rpc::approval_pending_payload(&record),
            );
            if write_json_frame(send, &value_or_error(response, ERR_INVALID_REQUEST))
                .await
                .is_err()
            {
                return;
            }
        }
    }

    let mut ticker = tokio::time::interval(Duration::from_millis(150));
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut broadcast_closed = false;
    let stopped = send.stopped();
    tokio::pin!(stopped);
    let conn_closed = connection.closed();
    tokio::pin!(conn_closed);

    loop {
        tokio::select! {
            _ = &mut stopped => break,
            _ = &mut conn_closed => break,
            event = receiver.recv(), if !broadcast_closed => {
                match event {
                    Ok(event) => {
                        let payload = match event {
                            crate::rpc::ApprovalEvent::Pending { record } => {
                                if !seen_pending.insert(record.approval_id.clone()) {
                                    continue;
                                }
                                crate::rpc::approval_pending_payload(&record)
                            }
                            other => other.into_payload(),
                        };
                        let response = RpcResponse::ok(request_id, payload);
                        if write_json_frame(send, &value_or_error(response, ERR_INVALID_REQUEST))
                            .await
                            .is_err()
                        {
                            break;
                        }
                    }
                    Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {}
                    Err(tokio::sync::broadcast::error::RecvError::Closed) => {
                        broadcast_closed = true;
                    }
                }
            }
            _ = ticker.tick() => {
                if let Ok(records) = ledger.list_pending() {
                    for record in records {
                        if seen_pending.insert(record.approval_id.clone()) {
                            let response = RpcResponse::ok(
                                request_id,
                                crate::rpc::approval_pending_payload(&record),
                            );
                            if write_json_frame(
                                send,
                                &value_or_error(response, ERR_INVALID_REQUEST),
                            )
                            .await
                            .is_err()
                            {
                                let _ = send.shutdown().await;
                                return;
                            }
                        }
                    }
                }
            }
        }
    }
    let _ = send.shutdown().await;
}

#[cfg(feature = "agent-sandbox")]
async fn write_plan_event_frame(
    send: &mut SendStream,
    request_id: &str,
    event: &crate::planner::PlanStreamEvent,
) -> Result<(), ()> {
    let response = RpcResponse::ok(request_id, crate::rpc::plan_event_payload(event));
    let frame = value_or_error(response, ERR_INVALID_REQUEST);
    write_json_frame(send, &frame).await.map_err(|_| ())
}

#[cfg(feature = "agent-sandbox")]
async fn handle_plan_subscribe_stream(
    connection: &Connection,
    send: &mut SendStream,
    service: &Arc<HostService>,
    request: &RpcRequest,
) {
    use tokio::io::AsyncWriteExt;

    let request_id = request.request_id.as_str();
    let plan_id = match crate::rpc::parse_plan_subscribe_args(&request.args) {
        Ok(plan_id) => plan_id,
        Err(message) => {
            let response = RpcResponse::error(
                request_id,
                "ERROR",
                ERR_INVALID_REQUEST,
                &message,
            );
            write_response(send, &value_or_error(response, ERR_INVALID_REQUEST)).await;
            return;
        }
    };
    let bus = match service.planner_bus() {
        Ok(bus) => bus,
        Err(message) => {
            let response = RpcResponse::error(
                request_id,
                "ERROR",
                crate::rpc::ERR_PLAN_BUS_UNAVAILABLE,
                &message,
            );
            write_response(
                send,
                &value_or_error(response, crate::rpc::ERR_PLAN_BUS_UNAVAILABLE),
            )
            .await;
            return;
        }
    };
    let mut subscription = match bus.subscribe_plan(&plan_id) {
        Ok(subscription) => subscription,
        Err((code, message)) => {
            let response = RpcResponse::error(request_id, "ERROR", code, &message);
            write_response(send, &value_or_error(response, code)).await;
            return;
        }
    };

    // Replay every buffered event first (including events emitted between
    // plan.start and plan.subscribe), then stream live events.
    let buffered = subscription.take_buffered();
    let mut saw_terminal = false;
    for event in buffered {
        if write_plan_event_frame(send, request_id, &event).await.is_err() {
            let _ = send.shutdown().await;
            return;
        }
        if crate::rpc::PlanSubscription::is_terminal_event(&event) {
            saw_terminal = true;
        }
    }
    if saw_terminal || subscription.terminal {
        let _ = send.shutdown().await;
        return;
    }

    let stopped = send.stopped();
    tokio::pin!(stopped);
    let conn_closed = connection.closed();
    tokio::pin!(conn_closed);
    loop {
        tokio::select! {
            _ = &mut stopped => break,
            _ = &mut conn_closed => break,
            event = subscription.next_live_event() => {
                match event {
                    Some(event) => {
                        if write_plan_event_frame(send, request_id, &event).await.is_err() {
                            break;
                        }
                        if crate::rpc::PlanSubscription::is_terminal_event(&event) {
                            saw_terminal = true;
                            break;
                        }
                    }
                    None => break,
                }
            }
        }
    }
    let _ = saw_terminal;
    let _ = send.shutdown().await;
}

pub async fn wait_for_shutdown_signal() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        match signal(SignalKind::terminate()) {
            Ok(mut terminate) => {
                tokio::select! {
                    _ = tokio::signal::ctrl_c() => {}
                    _ = terminate.recv() => {}
                }
            }
            Err(_) => {
                let _ = tokio::signal::ctrl_c().await;
            }
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

/// Long-running daemon entry for `abel-hostd run` / `abel-hostd tunnel`.
pub async fn run_daemon() -> Result<(), String> {
    let layout = Layout::from_process_env()
        .map_err(|_| "failed to resolve user state directories".to_string())?;
    let identity = HostIdentity::load_or_create(&layout.config_dir)?;
    let endpoint = bind_endpoint(&identity, EndpointMode::Production).await?;
    let _ = tokio::time::timeout(Duration::from_secs(3), endpoint.online()).await;
    let job_config = crate::up::try_job_config_for_config_dir(&layout.config_dir)?;
    let host_label = crate::up::configured_host_label(&layout.config_dir);
    let service = HostService::new_with_job_config_and_label(
        layout.config_dir.clone(),
        identity.node_id_string(),
        job_config,
        host_label,
    );
    let (shutdown_tx, shutdown_rx) = oneshot::channel();
    let join = tokio::spawn(accept_loop(endpoint.clone(), service.clone(), shutdown_rx));

    wait_for_shutdown_signal().await;
    service.estop_all();
    let _ = shutdown_tx.send(());
    let _ = join.await;
    Ok(())
}

/// `abel-hostd --pair` interactive pairing window. Prints one ticket, listens
/// for exactly one successful handshake until the TTL expires, then shuts the
/// endpoint down cleanly.
pub async fn pair_session(
    config_dir: PathBuf,
    ttl_secs: u64,
    json_output: bool,
) -> Result<(), String> {
    let identity = HostIdentity::load_or_create(&config_dir)?;
    let endpoint = bind_endpoint(&identity, EndpointMode::Production).await?;
    let host_label = crate::up::configured_host_label(&config_dir);
    let service = HostService::new_with_job_config_and_label(
        config_dir.clone(),
        identity.node_id_string(),
        crate::jobs::JobConfig::default(),
        host_label.clone(),
    );

    let (_endpoint_addr, addr_text, relay_hint) =
        prepare_ticket_addr_bundle(&endpoint, &[], ENDPOINT_ADDR_WAIT).await;
    let ticket = service.pairing().open_ticket_with_host_label(
        &config_dir,
        &identity.node_id_string(),
        ttl_secs,
        addr_text,
        relay_hint,
        host_label,
    )?;

    {
        use std::io::Write;
        if json_output {
            let rendered = serde_json::to_string_pretty(&ticket)
                .map_err(|_| "failed to render pairing ticket".to_string())?;
            println!("{rendered}");
        } else {
            let compact_json = serde_json::to_string(&ticket)
                .map_err(|_| "failed to render pairing ticket".to_string())?;
            let link = crate::ticket::encode_ticket_link(&compact_json);
            let display = crate::up::DisplayOptions {
                daemon: false,
                no_qr: false,
                stdout_is_tty: std::io::stdout().is_terminal(),
            };
            let rendered = crate::up::format_awaiting_output(
                &link,
                &ticket.fingerprint,
                ticket.ttl_secs,
                display,
            )?;
            print!("{rendered}");
        }
        let _ = std::io::stdout().flush();
    }

    let (shutdown_tx, shutdown_rx) = oneshot::channel();
    let join = tokio::spawn(accept_loop(endpoint.clone(), service.clone(), shutdown_rx));
    let success_wait = service.pairing().wait_for_success();
    tokio::pin!(success_wait);
    let ttl_sleep = tokio::time::sleep(Duration::from_secs(ttl_secs));
    tokio::pin!(ttl_sleep);

    enum Outcome {
        Paired,
        Expired,
        Signal,
    }

    let outcome = tokio::select! {
        _ = &mut success_wait => Outcome::Paired,
        _ = &mut ttl_sleep => Outcome::Expired,
        _ = wait_for_shutdown_signal() => Outcome::Signal,
    };

    match outcome {
        Outcome::Paired => {
            // Give the handler a moment to flush the pairing response frame.
            tokio::time::sleep(Duration::from_millis(200)).await;
            service.pairing().cancel_active(&config_dir);
            let _ = shutdown_tx.send(());
            let _ = join.await;
            Ok(())
        }
        Outcome::Expired => {
            service.pairing().cancel_active(&config_dir);
            let _ = shutdown_tx.send(());
            let _ = join.await;
            Err("pairing window expired without a successful handshake".to_string())
        }
        Outcome::Signal => {
            service.pairing().cancel_active(&config_dir);
            let _ = shutdown_tx.send(());
            let _ = join.await;
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ordered_ticket_addr_json_keeps_priority_and_standard_shape() {
        let secret = iroh::SecretKey::generate();
        let base = EndpointAddr::new(secret.public())
            .with_ip_addr("203.0.113.9:4000".parse().unwrap())
            .with_relay_url("https://relay.example.test".parse().unwrap());
        let selected: Vec<SocketAddr> = vec![
            "198.51.100.7:4433".parse().unwrap(),
            "192.168.1.20:4000".parse().unwrap(),
        ];
        let json = serialize_ticket_addr_ordered(&base, &selected).unwrap();
        let value: serde_json::Value = serde_json::from_str(&json).unwrap();
        let addrs = value["addrs"].as_array().unwrap();
        let ips: Vec<String> = addrs
            .iter()
            .filter_map(|entry| entry["Ip"].as_str().map(str::to_string))
            .collect();
        assert_eq!(
            ips,
            vec!["198.51.100.7:4433".to_string(), "192.168.1.20:4000".to_string()]
        );
        assert!(addrs.iter().any(|entry| entry.get("Relay").is_some()));
        let parsed: EndpointAddr = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed.id, base.id);
        assert_eq!(parsed.ip_addrs().count(), 2);
        assert!(parsed.relay_urls().next().is_some());
    }

    #[test]
    fn bind_udp_addr_parsing_is_fail_closed_and_redacted() {
        assert_eq!(parse_bind_udp_addr(None), Ok(None));
        assert_eq!(parse_bind_udp_addr(Some("   ")), Ok(None));
        assert_eq!(
            parse_bind_udp_addr(Some(" 0.0.0.0:0 ")),
            Ok(Some("0.0.0.0:0".parse::<SocketAddr>().unwrap()))
        );
        assert_eq!(
            parse_bind_udp_addr(Some("127.0.0.1:4433")),
            Ok(Some("127.0.0.1:4433".parse::<SocketAddr>().unwrap()))
        );
        assert_eq!(
            effective_bind_udp_addr(None),
            Ok("127.0.0.1:0".parse::<SocketAddr>().unwrap())
        );
        assert_eq!(
            effective_bind_udp_addr(Some("  ")),
            Ok("127.0.0.1:0".parse::<SocketAddr>().unwrap())
        );
        assert_eq!(
            effective_bind_udp_addr(Some("0.0.0.0:41001")),
            Ok("0.0.0.0:41001".parse::<SocketAddr>().unwrap())
        );
        let sentinel = "not-a-socket-addr-secret-sentinel";
        let error = parse_bind_udp_addr(Some(sentinel)).unwrap_err();
        assert!(!error.contains(sentinel));
        assert_eq!(error, "invalid ABEL_BIND_UDP_ADDR");
    }

    #[test]
    fn bind_udp_addr_env_resolution_ignores_blank_and_rejects_invalid() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let previous = std::env::var_os("ABEL_BIND_UDP_ADDR");
        std::env::set_var("ABEL_BIND_UDP_ADDR", "   ");
        assert_eq!(configured_bind_udp_addr(), Ok(None));
        std::env::set_var("ABEL_BIND_UDP_ADDR", "0.0.0.0:0");
        assert_eq!(
            configured_bind_udp_addr(),
            Ok(Some("0.0.0.0:0".parse::<SocketAddr>().unwrap()))
        );
        let sentinel = "invalid-env-address-sentinel";
        std::env::set_var("ABEL_BIND_UDP_ADDR", sentinel);
        let error = configured_bind_udp_addr().unwrap_err();
        assert_eq!(error, "invalid ABEL_BIND_UDP_ADDR");
        assert!(!error.contains(sentinel));
        match previous {
            Some(value) => std::env::set_var("ABEL_BIND_UDP_ADDR", value),
            None => std::env::remove_var("ABEL_BIND_UDP_ADDR"),
        }
    }
}
