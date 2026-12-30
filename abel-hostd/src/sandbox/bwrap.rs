//! bubblewrap command construction and fail-closed namespace probing.
//!
//! Containment contract:
//! - user/network/PID namespaces are always unshared;
//! - host credentials (`~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.git-credentials`)
//!   and the host state directory are masked with empty tmpfs mounts;
//! - the real git common directory and the worktree `.git` pointer are
//!   read-only bind mounts, so hooks/config/objects/refs cannot be modified;
//! - the worktree is writable only at `/workspace`;
//! - the environment is cleared and rebuilt from a tiny whitelist.

use std::collections::HashSet;
use std::env;
use std::ffi::OsString;
use std::fs;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

use super::SandboxError;

pub const SANDBOX_WORKSPACE: &str = "/workspace";
pub const SANDBOX_HOME: &str = "/home/abel-sandbox";
pub const SANDBOX_PROXY_SOCKET: &str = "/run/abel/proxy.sock";
pub const SANDBOX_BROKER_SOCKET: &str = "/run/abel/broker.sock";
pub const SANDBOX_BRIDGE_BINARY: &str = "/run/abel/abel-hostd";
/// Hidden subcommand that binds the in-sandbox loopback listener, validates
/// the mounted proxy UDS, and supervises the wrapped agent CLI.
pub const SANDBOX_BRIDGE_EXEC_SUBCOMMAND: &str = "__uds-http-bridge-exec";
/// Environment variables consumed by managed CLIs as the local proxy API key.
/// These are the only secret-named variables that may ever cross into the
/// sandbox, and only when their value is an ephemeral Abel session token.
pub const PROXY_SESSION_TOKEN_ENV_VARS: [&str; 2] = ["ANTHROPIC_API_KEY", "OPENAI_API_KEY"];
/// Prefixes reserved for ephemeral per-run Abel proxy session tokens.
/// `abel-sess-` is emitted by `generate_session_token`; the `abel_sess_`
/// spelling is accepted for compatibility with already-issued tokens.
pub const EPHEMERAL_SESSION_TOKEN_PREFIXES: [&str; 2] = ["abel-sess-", "abel_sess_"];
pub const BWRAP_REMEDIATION: &str = "Install bubblewrap and on Ubuntu 24.04+ run `sudo sysctl -w kernel.apparmor_restrict_unprivileged_userns=0` (persist in /etc/sysctl.d/99-abel-userns.conf) or install an AppArmor profile allowing userns for abel-hostd; unsandboxed execution is forbidden.";
const SENSITIVE_HOME_PATHS: [&str; 4] = [".ssh", ".aws", ".gnupg", ".git-credentials"];

#[derive(Debug, Clone)]
pub struct BwrapSpec {
    pub state_dir: PathBuf,
    pub host_home: Option<PathBuf>,
    pub worktree_path: PathBuf,
    pub git_common_dir: PathBuf,
    pub proxy_socket: PathBuf,
    pub broker_socket: PathBuf,
    pub command: PathBuf,
    pub args: Vec<OsString>,
    pub session_env: Vec<(String, String)>,
    pub extra_ro_binds: Vec<(PathBuf, PathBuf)>,
}

impl BwrapSpec {
    pub fn new(
        worktree_path: impl Into<PathBuf>,
        git_common_dir: impl Into<PathBuf>,
        state_dir: impl Into<PathBuf>,
        proxy_socket: impl Into<PathBuf>,
        broker_socket: impl Into<PathBuf>,
        command: impl Into<PathBuf>,
    ) -> Self {
        Self {
            state_dir: state_dir.into(),
            host_home: default_host_home(),
            worktree_path: worktree_path.into(),
            git_common_dir: git_common_dir.into(),
            proxy_socket: proxy_socket.into(),
            broker_socket: broker_socket.into(),
            command: command.into(),
            args: Vec::new(),
            session_env: Vec::new(),
            extra_ro_binds: Vec::new(),
        }
    }

    pub fn with_args(mut self, args: Vec<OsString>) -> Self {
        self.args = args;
        self
    }

    pub fn with_host_home(mut self, host_home: Option<PathBuf>) -> Self {
        self.host_home = host_home;
        self
    }

    pub fn with_session_env(mut self, session_env: Vec<(String, String)>) -> Self {
        self.session_env = session_env;
        self
    }

    pub fn with_ro_bind(mut self, source: impl Into<PathBuf>, dest: impl Into<PathBuf>) -> Self {
        self.extra_ro_binds.push((source.into(), dest.into()));
        self
    }

    pub fn into_bridge_command(
        self,
        host_binary: &Path,
        listen: &str,
    ) -> Result<Self, SandboxError> {
        validate_bridge_listen_addr(listen, false)?;
        self.with_bridge_binary(host_binary, bridge_args(listen))
    }

    /// Wraps the configured sandbox command behind the in-sandbox UDS↔HTTP
    /// bridge supervisor. The sandbox entrypoint becomes
    /// `/run/abel/abel-hostd __uds-http-bridge-exec --uds /run/abel/proxy.sock
    /// --listen 127.0.0.1:<port> -- <original command> <original args...>`,
    /// so the CLI inside `--unshare-net` reaches the host proxy over loopback
    /// while preserving the original command untouched.
    ///
    /// The listen address must name a concrete loopback port (`1` and `0` are
    /// rejected): the port is baked into the CLI environment
    /// (`*_BASE_URL`), so a placeholder or ephemeral port would silently break
    /// the bridge.
    pub fn into_bridge_wrapped_command(
        self,
        host_binary: &Path,
        listen: &str,
    ) -> Result<Self, SandboxError> {
        validate_bridge_listen_addr(listen, true)?;
        let command = self.command.clone();
        let args = self.args.clone();
        let wrapped_args = bridge_wrap_args(listen, &command, &args);
        self.with_bridge_binary(host_binary, wrapped_args)
    }

    fn with_bridge_binary(
        mut self,
        host_binary: &Path,
        args: Vec<OsString>,
    ) -> Result<Self, SandboxError> {
        let host_binary = fs::canonicalize(host_binary)?;
        if !host_binary.is_file() {
            return Err(SandboxError::InvalidInput(format!(
                "host binary is not a regular file: {}",
                host_binary.display()
            )));
        }
        self.extra_ro_binds
            .push((host_binary, PathBuf::from(SANDBOX_BRIDGE_BINARY)));
        self.command = PathBuf::from(SANDBOX_BRIDGE_BINARY);
        self.args = args;
        Ok(self)
    }
}

fn validate_bridge_listen_addr(
    listen: &str,
    require_concrete_port: bool,
) -> Result<SocketAddr, SandboxError> {
    let addr: SocketAddr = listen.parse().map_err(|_| {
        SandboxError::InvalidInput(format!("invalid bridge listen address: {listen}"))
    })?;
    if !addr.ip().is_loopback() {
        return Err(SandboxError::InvalidInput(
            "bridge listen address must be loopback".to_string(),
        ));
    }
    if addr.port() == 1 {
        return Err(SandboxError::InvalidInput(
            "bridge listen port 1 is a rejected placeholder".to_string(),
        ));
    }
    if require_concrete_port && addr.port() == 0 {
        return Err(SandboxError::InvalidInput(
            "bridge listen address must use an allocated non-zero loopback port".to_string(),
        ));
    }
    Ok(addr)
}

/// Formats and validates a concrete loopback bridge listen address for the
/// given allocated port. Ports `0` and `1` are rejected fail-closed.
pub fn loopback_bridge_listen_addr(port: u16) -> Result<String, SandboxError> {
    if port == 0 || port == 1 {
        return Err(SandboxError::InvalidInput(format!(
            "bridge port {port} is not a valid allocated loopback port"
        )));
    }
    Ok(format!("127.0.0.1:{port}"))
}

/// Argument vector for the bridge supervisor wrapper (`__uds-http-bridge-exec`).
pub fn bridge_wrap_args(listen: &str, command: &Path, args: &[OsString]) -> Vec<OsString> {
    let mut out = vec![
        OsString::from(SANDBOX_BRIDGE_EXEC_SUBCOMMAND),
        OsString::from("--uds"),
        OsString::from(SANDBOX_PROXY_SOCKET),
        OsString::from("--listen"),
        OsString::from(listen),
        OsString::from("--"),
        command.as_os_str().to_os_string(),
    ];
    out.extend(args.iter().cloned());
    out
}

pub fn default_host_home() -> Option<PathBuf> {
    env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute() && path != Path::new("/"))
}

pub fn bridge_args(listen: &str) -> Vec<OsString> {
    vec![
        OsString::from("__uds-http-bridge"),
        OsString::from("--uds"),
        OsString::from(SANDBOX_PROXY_SOCKET),
        OsString::from("--listen"),
        OsString::from(listen),
    ]
}

pub fn parse_bridge_listening_addr(line: &str) -> Option<SocketAddr> {
    let value = line.trim().strip_prefix("LISTENING=")?;
    value
        .parse::<SocketAddr>()
        .ok()
        .filter(|addr| addr.ip().is_loopback())
}

pub fn read_bridge_listening_addr<R: std::io::BufRead>(
    reader: &mut R,
) -> Result<SocketAddr, SandboxError> {
    let mut line = String::new();
    loop {
        line.clear();
        let read = reader.read_line(&mut line)?;
        if read == 0 {
            return Err(SandboxError::CommandFailed {
                program: "abel-hostd __uds-http-bridge".to_string(),
                detail: "bridge exited before printing LISTENING=<addr>".to_string(),
            });
        }
        if let Some(addr) = parse_bridge_listening_addr(&line) {
            return Ok(addr);
        }
    }
}

pub fn find_bwrap_binary() -> Option<PathBuf> {
    let fixed = PathBuf::from("/usr/bin/bwrap");
    if is_executable_file(&fixed) {
        return Some(fixed);
    }
    let path_var = env::var_os("PATH")?;
    for dir in env::split_paths(&path_var) {
        if dir.as_os_str().is_empty() {
            continue;
        }
        let candidate = dir.join("bwrap");
        if is_executable_file(&candidate) {
            return Some(candidate);
        }
    }
    None
}

fn is_executable_file(path: &Path) -> bool {
    let Ok(metadata) = fs::metadata(path) else {
        return false;
    };
    if !metadata.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        metadata.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

fn probe_command(bwrap: &Path) -> bool {
    let mut command = Command::new(bwrap);
    command
        .args([
            "--unshare-user",
            "--unshare-net",
            "--unshare-pid",
            "--ro-bind",
            "/",
            "/",
            "--",
            "/bin/true",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    let Ok(mut child) = command.spawn() else {
        return false;
    };
    let started = Instant::now();
    let timeout = Duration::from_secs(3);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => return status.success(),
            Ok(None) if started.elapsed() >= timeout => {
                let _ = child.kill();
                let _ = child.wait();
                return false;
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(25)),
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                return false;
            }
        }
    }
}

/// Probes bubblewrap and real namespace support. Any failure is fatal: callers
/// must not degrade to direct unsandboxed execution.
pub fn probe_bwrap() -> Result<PathBuf, SandboxError> {
    let bwrap = find_bwrap_binary().ok_or_else(|| {
        SandboxError::BwrapUnavailable(format!("bwrap binary not found; {BWRAP_REMEDIATION}"))
    })?;
    if !probe_command(&bwrap) {
        return Err(SandboxError::BwrapUnavailable(format!(
            "bwrap namespace probe failed ({} --unshare-user --unshare-net --unshare-pid --ro-bind / / -- /bin/true); {BWRAP_REMEDIATION}",
            bwrap.display()
        )));
    }
    Ok(bwrap)
}

fn validate_absolute_dir(path: &Path, label: &str) -> Result<PathBuf, SandboxError> {
    if !path.is_absolute() {
        return Err(SandboxError::InvalidInput(format!(
            "{label} must be an absolute path: {}",
            path.display()
        )));
    }
    if path == Path::new("/") {
        return Err(SandboxError::InvalidInput(format!(
            "{label} must not be the filesystem root"
        )));
    }
    let canonical = fs::canonicalize(path).map_err(|error| {
        SandboxError::InvalidInput(format!("{label} is not accessible: {}: {error}", path.display()))
    })?;
    if !canonical.is_dir() {
        return Err(SandboxError::InvalidInput(format!(
            "{label} is not a directory: {}",
            canonical.display()
        )));
    }
    Ok(canonical)
}

fn validate_socket(path: &Path, label: &str) -> Result<PathBuf, SandboxError> {
    let canonical = fs::canonicalize(path).map_err(|error| {
        SandboxError::InvalidInput(format!("{label} is not accessible: {}: {error}", path.display()))
    })?;
    let metadata = fs::symlink_metadata(&canonical)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::FileTypeExt;
        use std::os::unix::fs::PermissionsExt;
        if !metadata.file_type().is_socket() {
            return Err(SandboxError::InvalidInput(format!(
                "{label} is not a unix socket: {}",
                canonical.display()
            )));
        }
        fs::set_permissions(&canonical, fs::Permissions::from_mode(0o600))?;
    }
    #[cfg(not(unix))]
    {
        let _ = metadata;
        return Err(SandboxError::InvalidInput(
            "unix sockets are only supported on Unix".to_string(),
        ));
    }
    Ok(canonical)
}

pub fn build_bwrap_args(spec: &BwrapSpec) -> Result<Vec<OsString>, SandboxError> {
    let worktree = validate_absolute_dir(&spec.worktree_path, "worktree_path")?;
    let git_common = validate_absolute_dir(&spec.git_common_dir, "git_common_dir")?;
    let state_dir = validate_absolute_dir(&spec.state_dir, "state_dir")?;
    let proxy_socket = validate_socket(&spec.proxy_socket, "proxy_socket")?;
    let broker_socket = validate_socket(&spec.broker_socket, "broker_socket")?;

    let git_pointer = worktree.join(".git");
    let pointer_meta = fs::symlink_metadata(&git_pointer).map_err(|error| {
        SandboxError::InvalidInput(format!(
            "worktree .git pointer is missing ({}): {error}",
            git_pointer.display()
        ))
    })?;
    if !pointer_meta.file_type().is_file() {
        return Err(SandboxError::InvalidInput(format!(
            "worktree .git must be a pointer file: {}",
            git_pointer.display()
        )));
    }
    if !spec.command.is_absolute() {
        return Err(SandboxError::InvalidInput(format!(
            "sandbox command must be an absolute path: {}",
            spec.command.display()
        )));
    }

    let mut args: Vec<OsString> = Vec::new();
    args.push(OsString::from("--unshare-user"));
    args.push(OsString::from("--unshare-net"));
    args.push(OsString::from("--unshare-pid"));
    args.push(OsString::from("--die-with-parent"));
    args.push(OsString::from("--new-session"));
    // Bind only the base system directories read-only. This keeps host home,
    // /var, /root, and arbitrary host paths entirely outside the sandbox root
    // while still providing the dynamic loader, /bin/sh, python3, curl, and
    // git inside the isolated mount namespace.
    for system_dir in ["/usr", "/bin", "/sbin", "/lib", "/lib64", "/etc"] {
        if Path::new(system_dir).exists() {
            args.push(OsString::from("--ro-bind"));
            args.push(OsString::from(system_dir));
            args.push(OsString::from(system_dir));
        }
    }
    args.push(OsString::from("--proc"));
    args.push(OsString::from("/proc"));
    args.push(OsString::from("--dev"));
    args.push(OsString::from("/dev"));

    // Fresh empty /home: masks every host home credential directory.
    args.push(OsString::from("--tmpfs"));
    args.push(OsString::from("/home"));
    if let Some(raw_home) = &spec.host_home {
        if raw_home.is_absolute() && raw_home != Path::new("/") {
            let host_home = fs::canonicalize(raw_home).unwrap_or_else(|_| raw_home.clone());
            if host_home != Path::new("/") {
                args.push(OsString::from("--tmpfs"));
                args.push(host_home.as_os_str().to_os_string());
                for child in SENSITIVE_HOME_PATHS {
                    let sensitive = host_home.join(child);
                    args.push(OsString::from("--tmpfs"));
                    args.push(sensitive.as_os_str().to_os_string());
                }
            }
        }
    }
    args.push(OsString::from("--tmpfs"));
    args.push(OsString::from(SANDBOX_HOME));

    // Mask the entire host state directory (DB, keys, configs, runtime state).
    if git_common.starts_with(&state_dir) {
        return Err(SandboxError::InvalidInput(
            "git_common_dir must not live inside host state_dir".to_string(),
        ));
    }
    args.push(OsString::from("--tmpfs"));
    args.push(state_dir.as_os_str().to_os_string());

    args.push(OsString::from("--tmpfs"));
    args.push(OsString::from("/tmp"));
    args.push(OsString::from("--tmpfs"));
    args.push(OsString::from("/run"));
    args.push(OsString::from("--dir"));
    args.push(OsString::from("/run/abel"));
    args.push(OsString::from("--bind"));
    args.push(proxy_socket.as_os_str().to_os_string());
    args.push(OsString::from(SANDBOX_PROXY_SOCKET));
    args.push(OsString::from("--bind"));
    args.push(broker_socket.as_os_str().to_os_string());
    args.push(OsString::from(SANDBOX_BROKER_SOCKET));

    // Writable worktree at /workspace, with the .git pointer pinned read-only.
    args.push(OsString::from("--dir"));
    args.push(OsString::from(SANDBOX_WORKSPACE));
    args.push(OsString::from("--bind"));
    args.push(worktree.as_os_str().to_os_string());
    args.push(OsString::from(SANDBOX_WORKSPACE));
    args.push(OsString::from("--chdir"));
    args.push(OsString::from(SANDBOX_WORKSPACE));
    args.push(OsString::from("--ro-bind"));
    args.push(git_pointer.as_os_str().to_os_string());
    let workspace_git = Path::new(SANDBOX_WORKSPACE).join(".git");
    args.push(workspace_git.as_os_str().to_os_string());

    // Real common .git (hooks/config/objects/refs) is strictly read-only at
    // its original absolute path so worktree git pointers remain valid.
    args.push(OsString::from("--ro-bind"));
    args.push(git_common.as_os_str().to_os_string());
    args.push(git_common.as_os_str().to_os_string());

    for (source, dest) in &spec.extra_ro_binds {
        if !source.is_absolute() || !dest.is_absolute() || dest == Path::new("/") {
            return Err(SandboxError::InvalidInput(
                "extra read-only bind paths must be absolute and non-root".to_string(),
            ));
        }
        let source = fs::canonicalize(source).map_err(|error| {
            SandboxError::InvalidInput(format!(
                "extra read-only bind source is inaccessible: {}: {error}",
                source.display()
            ))
        })?;
        args.push(OsString::from("--ro-bind"));
        args.push(source.as_os_str().to_os_string());
        args.push(dest.as_os_str().to_os_string());
    }

    args.push(OsString::from("--"));
    args.push(spec.command.as_os_str().to_os_string());
    for arg in &spec.args {
        args.push(arg.clone());
    }
    Ok(args)
}

/// Returns true only for an ephemeral Abel proxy session token: a non-empty
/// suffix after one of the reserved ephemeral prefixes, restricted to safe
/// token characters. Real provider keys (`sk-ant-...`, `sk-proj-...`, ...) and
/// arbitrary bearer values are rejected.
pub fn is_ephemeral_session_token(value: &str) -> bool {
    let Some(rest) = EPHEMERAL_SESSION_TOKEN_PREFIXES
        .iter()
        .find_map(|prefix| value.strip_prefix(prefix))
    else {
        return false;
    };
    !rest.is_empty()
        && rest.len() <= 256
        && rest
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

pub fn is_proxy_session_token_env_var(key: &str) -> bool {
    PROXY_SESSION_TOKEN_ENV_VARS
        .iter()
        .any(|allowed| allowed.eq_ignore_ascii_case(key))
}

fn is_reserved_env_key(upper: &str) -> bool {
    matches!(upper, "PATH" | "HOME" | "TMPDIR" | "LANG")
}

fn is_secret_named_env_key(upper: &str) -> bool {
    const SENSITIVE_MARKERS: [&str; 9] = [
        "TOKEN",
        "SECRET",
        "PASSWORD",
        "PASSWD",
        "API_KEY",
        "APIKEY",
        "PRIVATE_KEY",
        "CREDENTIAL",
        "AUTH",
    ];
    SENSITIVE_MARKERS.iter().any(|marker| upper.contains(marker)) || upper.ends_with("_KEY")
}

/// Single source of truth shared by `filter_safe_bwrap_env` (agent_runner) and
/// `validate_session_env` (bwrap). Only regular non-secret variables and the
/// proxy session-token variables carrying an ephemeral token are allowed.
pub fn session_env_entry_allowed(key: &str, value: &str) -> bool {
    if key.is_empty() {
        return false;
    }
    let upper = key.to_ascii_uppercase();
    if is_reserved_env_key(&upper) {
        return false;
    }
    if is_proxy_session_token_env_var(&upper) {
        return is_ephemeral_session_token(value);
    }
    !is_secret_named_env_key(&upper)
}

pub fn validate_session_env(session_env: &[(String, String)]) -> Result<(), SandboxError> {
    let mut seen = HashSet::new();
    for (key, value) in session_env {
        if key.is_empty()
            || !key
                .chars()
                .all(|ch| ch.is_ascii_uppercase() || ch.is_ascii_digit() || ch == '_')
            || key.starts_with(|ch: char| ch.is_ascii_digit())
        {
            return Err(SandboxError::InvalidInput(format!(
                "invalid session environment variable name: {key}"
            )));
        }
        let upper = key.to_ascii_uppercase();
        if is_reserved_env_key(&upper) {
            return Err(SandboxError::InvalidInput(format!(
                "session environment may not override {key}"
            )));
        }
        if is_proxy_session_token_env_var(&upper) {
            if !is_ephemeral_session_token(value) {
                return Err(SandboxError::InvalidInput(format!(
                    "session environment variable {key} may only carry an ephemeral proxy session token"
                )));
            }
        } else if is_secret_named_env_key(&upper) {
            return Err(SandboxError::InvalidInput(format!(
                "session environment variable is not allowed in sandbox: {key}"
            )));
        }
        if !seen.insert(key.clone()) {
            return Err(SandboxError::InvalidInput(format!(
                "duplicate session environment variable: {key}"
            )));
        }
    }
    Ok(())
}

fn apply_sandbox_env(command: &mut Command, spec: &BwrapSpec) -> Result<(), SandboxError> {
    validate_session_env(&spec.session_env)?;
    command.env_clear();
    command
        .env("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        .env("HOME", SANDBOX_HOME)
        .env("TMPDIR", "/tmp")
        .env("LANG", "C.UTF-8");
    for (key, value) in &spec.session_env {
        command.env(key, value);
    }
    Ok(())
}

pub fn bwrap_command(spec: &BwrapSpec) -> Result<Command, SandboxError> {
    let bwrap = probe_bwrap()?;
    let args = build_bwrap_args(spec)?;
    let mut command = Command::new(bwrap);
    command.args(args);
    apply_sandbox_env(&mut command, spec)?;
    Ok(command)
}

pub fn spawn_bwrap_command(spec: &BwrapSpec) -> Result<Child, SandboxError> {
    let mut command = bwrap_command(spec)?;
    command.spawn().map_err(|error| SandboxError::CommandFailed {
        program: "bwrap".to_string(),
        detail: error.to_string(),
    })
}