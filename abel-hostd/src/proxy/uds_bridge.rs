//! Dependency-free TCP-to-UDS bridge used by the hidden `__uds-http-bridge`
//! subcommand. Prints `LISTENING=<addr>` once bound for supervised callers.
//!
//! `__uds-http-bridge-exec` is the sandbox supervisor variant: it validates
//! the mounted proxy socket, binds a concrete loopback port, then runs the
//! wrapped agent CLI as a child while relaying its HTTP traffic to the UDS.

use std::ffi::OsString;
#[cfg(unix)]
use std::io::Write;
use std::net::SocketAddr;
#[cfg(unix)]
use std::path::PathBuf;
use std::path::Path;

use crate::proxy::ProxyError;

#[cfg(unix)]
async fn serve_bridge_connections(listener: tokio::net::TcpListener, uds_path: PathBuf) {
    loop {
        let (client, _peer) = match listener.accept().await {
            Ok(pair) => pair,
            Err(_) => continue,
        };
        let uds_path = uds_path.clone();
        tokio::spawn(async move {
            let mut upstream = match tokio::net::UnixStream::connect(&uds_path).await {
                Ok(stream) => stream,
                Err(_) => return,
            };
            let mut client = client;
            let _ = tokio::io::copy_bidirectional(&mut client, &mut upstream).await;
        });
    }
}

#[cfg(unix)]
pub async fn run_uds_http_bridge(uds_path: &Path, listen: SocketAddr) -> Result<(), ProxyError> {
    if !listen.ip().is_loopback() {
        return Err(ProxyError::InvalidInput(
            "bridge listen address must be loopback".to_string(),
        ));
    }
    let listener = tokio::net::TcpListener::bind(listen).await?;
    let actual_addr = listener.local_addr()?;
    {
        let stdout = std::io::stdout();
        let mut lock = stdout.lock();
        writeln!(lock, "LISTENING={actual_addr}")?;
        lock.flush()?;
    }
    serve_bridge_connections(listener, uds_path.to_path_buf()).await;
    Ok(())
}

#[cfg(not(unix))]
pub async fn run_uds_http_bridge(_uds_path: &Path, _listen: SocketAddr) -> Result<(), ProxyError> {
    Err(ProxyError::InvalidInput(
        "unix sockets are only supported on Unix".to_string(),
    ))
}

/// Supervises the wrapped agent CLI behind the TCP→UDS bridge inside the
/// sandbox. Fails closed *before* spawning `program` when the listen address
/// is not a concrete loopback port, the mounted proxy socket is missing or not
/// a Unix socket, or the loopback listener cannot bind. Returns the child's
/// exit code (`1` when terminated by signal).
#[cfg(unix)]
pub async fn run_uds_http_bridge_exec(
    uds_path: &Path,
    listen: SocketAddr,
    program: &std::ffi::OsStr,
    args: &[OsString],
) -> Result<i32, ProxyError> {
    if !listen.ip().is_loopback() || listen.port() == 0 || listen.port() == 1 {
        return Err(ProxyError::InvalidInput(
            "bridge listen address must be a concrete loopback port (not 0 or 1)".to_string(),
        ));
    }
    let metadata = tokio::fs::symlink_metadata(uds_path).await.map_err(|error| {
        ProxyError::InvalidInput(format!(
            "proxy socket is not accessible before launching agent: {}: {error}",
            uds_path.display()
        ))
    })?;
    {
        use std::os::unix::fs::FileTypeExt;
        if !metadata.file_type().is_socket() {
            return Err(ProxyError::InvalidInput(format!(
                "proxy socket path is not a unix socket: {}",
                uds_path.display()
            )));
        }
    }

    let listener = tokio::net::TcpListener::bind(listen).await?;
    let actual_addr = listener.local_addr()?;
    {
        // stderr keeps the agent's stdout stream-json clean.
        let stderr = std::io::stderr();
        let mut lock = stderr.lock();
        writeln!(lock, "LISTENING={actual_addr}")?;
        lock.flush()?;
    }

    let serve = serve_bridge_connections(listener, uds_path.to_path_buf());
    tokio::pin!(serve);
    let mut child = tokio::process::Command::new(program)
        .args(args)
        .spawn()
        .map_err(|error| {
            ProxyError::Io(format!(
                "failed to spawn sandboxed agent command {}: {error}",
                Path::new(program).display()
            ))
        })?;
    let status = tokio::select! {
        status = child.wait() => status?,
        _ = &mut serve => {
            let _ = child.kill().await;
            return Err(ProxyError::InvalidInput(
                "UDS HTTP bridge terminated before the sandboxed agent exited".to_string(),
            ));
        }
    };
    Ok(status.code().unwrap_or(1))
}

#[cfg(not(unix))]
pub async fn run_uds_http_bridge_exec(
    _uds_path: &Path,
    _listen: SocketAddr,
    _program: &std::ffi::OsStr,
    _args: &[OsString],
) -> Result<i32, ProxyError> {
    Err(ProxyError::InvalidInput(
        "unix sockets are only supported on Unix".to_string(),
    ))
}