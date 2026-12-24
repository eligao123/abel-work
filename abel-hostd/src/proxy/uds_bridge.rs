//! Dependency-free TCP-to-UDS bridge used by the hidden `__uds-http-bridge`
//! subcommand. Prints `LISTENING=<addr>` once bound for supervised callers.

use std::io::Write;
use std::net::SocketAddr;
use std::path::Path;

use crate::proxy::ProxyError;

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
    loop {
        let (client, _peer) = match listener.accept().await {
            Ok(pair) => pair,
            Err(_) => continue,
        };
        let uds_path = uds_path.to_path_buf();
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
