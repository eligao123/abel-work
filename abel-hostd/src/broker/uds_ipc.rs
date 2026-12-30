//! Host-side UDS IPC for approval-gated tool proposals.
//!
//! Wire protocol: one JSON-encoded `ToolProposal` per line (bounded to 1 MiB),
//! one JSON-encoded `BrokerDecision` per line back. Any timeout, disconnect,
//! oversized line, malformed JSON, or gate error fails closed with `Deny`.

use super::{ApprovalGate, BrokerDecision, BrokerError, ToolProposal};
use std::future::Future;
#[cfg(unix)]
use std::io::{BufRead, Read, Write};
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;
#[cfg(unix)]
use tokio::io::{AsyncReadExt, AsyncWriteExt};
#[cfg(unix)]
use tokio::net::{UnixListener, UnixStream};

pub const MAX_IPC_LINE_BYTES: usize = 1024 * 1024;
pub const CONNECTION_READ_TIMEOUT: Duration = Duration::from_secs(5);
pub const CONNECTION_WRITE_TIMEOUT: Duration = Duration::from_secs(2);

#[cfg(unix)]
fn is_shared_parent(path: &Path) -> bool {
    if matches!(
        path.to_str(),
        Some("/") | Some("/tmp") | Some("/var/tmp") | Some("/home") | Some("/run")
    ) {
        return true;
    }
    std::env::var_os("HOME").is_some_and(|home| path == Path::new(&home))
}

#[cfg(unix)]
fn prepare_listener(socket_path: &Path) -> Result<UnixListener, BrokerError> {
    use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
    if let Some(parent) = socket_path.parent() {
        if !parent.as_os_str().is_empty() {
            if !parent.exists() {
                std::fs::DirBuilder::new()
                    .recursive(true)
                    .mode(0o700)
                    .create(parent)
                    .map_err(|_| BrokerError::Io("failed to create broker directory".to_string()))?;
            }
            if !is_shared_parent(parent) {
                let _ = std::fs::set_permissions(parent, std::fs::Permissions::from_mode(0o700));
            }
        }
    }
    match std::fs::symlink_metadata(socket_path) {
        Ok(metadata) => {
            if metadata.file_type().is_dir() {
                return Err(BrokerError::Io(
                    "broker socket path refers to a directory".to_string(),
                ));
            }
            std::fs::remove_file(socket_path)
                .map_err(|_| BrokerError::Io("failed to remove stale broker socket".to_string()))?;
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => {
            return Err(BrokerError::Io(
                "failed to inspect broker socket path".to_string(),
            ))
        }
    }
    let listener = UnixListener::bind(socket_path)
        .map_err(|_| BrokerError::Io("failed to bind broker socket".to_string()))?;
    std::fs::set_permissions(socket_path, std::fs::Permissions::from_mode(0o600))
        .map_err(|_| BrokerError::Io("failed to set broker socket mode".to_string()))?;
    Ok(listener)
}

#[cfg(unix)]
async fn read_line_limited(
    stream: &mut UnixStream,
    max_bytes: usize,
) -> Result<Option<Vec<u8>>, BrokerError> {
    let mut output = Vec::new();
    let mut buffer = [0u8; 4096];
    loop {
        let read = stream
            .read(&mut buffer)
            .await
            .map_err(|_| BrokerError::Io("broker proposal read failed".to_string()))?;
        if read == 0 {
            if output.is_empty() {
                return Ok(None);
            }
            return Ok(Some(output));
        }
        for &byte in &buffer[..read] {
            if byte == b'\n' {
                return Ok(Some(output));
            }
            if output.len() >= max_bytes {
                return Err(BrokerError::InvalidProposal(
                    "proposal line exceeds maximum size".to_string(),
                ));
            }
            output.push(byte);
        }
    }
}

#[cfg(unix)]
async fn handle_connection<G: ApprovalGate>(mut stream: UnixStream, gate: Arc<G>) {
    let decision = match tokio::time::timeout(
        CONNECTION_READ_TIMEOUT,
        read_line_limited(&mut stream, MAX_IPC_LINE_BYTES),
    )
    .await
    {
        Err(_) => BrokerDecision::deny("DENY_TIMEOUT", "proposal read timed out"),
        Ok(Err(_)) => BrokerDecision::deny("DENY_INVALID_PROPOSAL", "proposal line rejected"),
        Ok(Ok(None)) => BrokerDecision::deny("DENY_EMPTY_PROPOSAL", "empty proposal"),
        Ok(Ok(Some(bytes))) => match serde_json::from_slice::<ToolProposal>(&bytes) {
            Err(_) => BrokerDecision::deny("DENY_INVALID_PROPOSAL", "malformed proposal JSON"),
            Ok(proposal) => {
                if proposal.validate().is_err() {
                    BrokerDecision::deny("DENY_INVALID_PROPOSAL", "proposal validation failed")
                } else {
                    match gate.evaluate(&proposal) {
                        Ok(decision) => decision,
                        Err(_) => BrokerDecision::deny(
                            "DENY_GATE_ERROR",
                            "approval gate unavailable",
                        ),
                    }
                }
            }
        },
    };

    let mut payload = match serde_json::to_vec(&decision) {
        Ok(payload) => payload,
        Err(_) => br#"{"decision":"deny","code":"DENY_INTERNAL","reason":"response encoding failed"}"#.to_vec(),
    };
    payload.push(b'\n');
    let _ = tokio::time::timeout(CONNECTION_WRITE_TIMEOUT, async {
        let _ = stream.write_all(&payload).await;
        let _ = stream.flush().await;
    })
    .await;
}

/// Serve the approval gate on a host UDS socket until the future resolves.
#[cfg(unix)]
pub async fn serve_uds_gate_until<G, F>(
    socket_path: impl AsRef<Path>,
    gate: Arc<G>,
    shutdown: F,
) -> Result<(), BrokerError>
where
    G: ApprovalGate + 'static,
    F: Future<Output = ()> + Send + 'static,
{
    let listener = prepare_listener(socket_path.as_ref())?;
    let mut shutdown = Box::pin(shutdown);
    loop {
        tokio::select! {
            _ = &mut shutdown => break,
            accepted = listener.accept() => {
                match accepted {
                    Ok((stream, _peer)) => {
                        let gate = gate.clone();
                        tokio::spawn(async move {
                            handle_connection(stream, gate).await;
                        });
                    }
                    Err(_) => continue,
                }
            }
        }
    }
    Ok(())
}

/// Fail-closed stub on non-Unix hosts where Unix domain socket IPC is unavailable.
#[cfg(not(unix))]
pub async fn serve_uds_gate_until<G, F>(
    _socket_path: impl AsRef<Path>,
    _gate: Arc<G>,
    _shutdown: F,
) -> Result<(), BrokerError>
where
    G: ApprovalGate + 'static,
    F: Future<Output = ()> + Send + 'static,
{
    Err(BrokerError::Io("UDS broker IPC requires Unix".to_string()))
}

/// Serve the approval gate on a host UDS socket indefinitely.
pub async fn serve_uds_gate<G>(
    socket_path: impl AsRef<Path>,
    gate: Arc<G>,
) -> Result<(), BrokerError>
where
    G: ApprovalGate + 'static,
{
    serve_uds_gate_until(socket_path, gate, std::future::pending::<()>()).await
}

#[cfg(unix)]
fn map_client_io_error(error: std::io::Error) -> BrokerError {
    match error.kind() {
        std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock => BrokerError::Timeout,
        _ => BrokerError::Io("broker ipc failed".to_string()),
    }
}

/// Synchronous client helper for hidden CLI processes and tests.
#[cfg(unix)]
pub fn send_proposal(
    uds_path: &Path,
    proposal: &ToolProposal,
    timeout: Duration,
) -> Result<BrokerDecision, BrokerError> {
    let payload = serde_json::to_vec(proposal)
        .map_err(|_| BrokerError::Protocol("proposal serialization failed".to_string()))?;
    if payload.len() > MAX_IPC_LINE_BYTES {
        return Err(BrokerError::InvalidProposal(
            "proposal exceeds maximum line size".to_string(),
        ));
    }
    let mut stream = std::os::unix::net::UnixStream::connect(uds_path).map_err(|error| {
        if matches!(
            error.kind(),
            std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
        ) {
            BrokerError::Timeout
        } else {
            BrokerError::Io("broker connection failed".to_string())
        }
    })?;
    stream
        .set_write_timeout(Some(timeout))
        .map_err(map_client_io_error)?;
    stream
        .set_read_timeout(Some(timeout))
        .map_err(map_client_io_error)?;
    stream
        .write_all(&payload)
        .map_err(map_client_io_error)?;
    stream.write_all(b"\n").map_err(map_client_io_error)?;
    stream.flush().map_err(map_client_io_error)?;

    let limited = Read::take(stream, (MAX_IPC_LINE_BYTES as u64) + 1);
    let mut reader = std::io::BufReader::new(limited);
    let mut line = String::new();
    let read = reader.read_line(&mut line).map_err(map_client_io_error)?;
    if read == 0 {
        return Err(BrokerError::Protocol(
            "empty broker response".to_string(),
        ));
    }
    if line.len() > MAX_IPC_LINE_BYTES {
        return Err(BrokerError::Protocol(
            "broker response exceeds maximum line size".to_string(),
        ));
    }
    let decision: BrokerDecision = serde_json::from_str(line.trim())
        .map_err(|_| BrokerError::Protocol("invalid broker decision JSON".to_string()))?;
    Ok(decision)
}

/// Fail-closed stub on non-Unix hosts where Unix domain socket IPC is unavailable.
#[cfg(not(unix))]
pub fn send_proposal(
    _uds_path: &Path,
    _proposal: &ToolProposal,
    _timeout: Duration,
) -> Result<BrokerDecision, BrokerError> {
    Err(BrokerError::Io("UDS broker IPC requires Unix".to_string()))
}
