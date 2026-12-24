//! Sandboxed agent execution primitives for abel-hostd.
//!
//! The sandbox feature composes bubblewrap namespace isolation, isolated git
//! worktrees, a crash-safe SQLite approval CAS ledger, and independent host
//! read-back evidence capture. Every failure path is fail-closed: callers must
//! never silently fall back to executing unsandboxed.

pub mod approval_ledger;
pub mod bwrap;
pub mod readback;
pub mod strongbox;
pub mod worktree;

use std::env;
use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};


#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SandboxError {
    WorkspaceRevDrift {
        expected: String,
        actual: String,
    },
    NotFound {
        approval_id: String,
    },
    ApprovalExpired {
        approval_id: String,
        expires_at_ms: i64,
        now_ms: i64,
    },
    ApprovalReplayOrInvalidState {
        approval_id: String,
        state: String,
    },
    InvalidFinalState {
        state: String,
    },
    InvalidInput(String),
    LockPoisoned,
    Io(String),
    Sqlite(String),
    CommandFailed {
        program: String,
        detail: String,
    },
    BwrapUnavailable(String),
    ReadbackSymlinkRejected {
        path: String,
    },
    InvalidReadbackPath(String),
    UnsupportedSchema(i64),
}

impl fmt::Display for SandboxError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::WorkspaceRevDrift { expected, actual } => write!(
                f,
                "workspace HEAD drifted: expected {expected}, actual {actual}"
            ),
            Self::NotFound { approval_id } => {
                write!(f, "approval not found: {approval_id}")
            }
            Self::ApprovalExpired {
                approval_id,
                expires_at_ms,
                now_ms,
            } => write!(
                f,
                "approval expired: {approval_id} (expires_at_ms={expires_at_ms}, now_ms={now_ms})"
            ),
            Self::ApprovalReplayOrInvalidState { approval_id, state } => write!(
                f,
                "approval replay or invalid state: {approval_id} is {state}"
            ),
            Self::InvalidFinalState { state } => {
                write!(f, "invalid approval final state: {state}")
            }
            Self::InvalidInput(detail) => write!(f, "invalid input: {detail}"),
            Self::LockPoisoned => write!(f, "internal lock poisoned"),
            Self::Io(detail) => write!(f, "io error: {detail}"),
            Self::Sqlite(detail) => write!(f, "sqlite error: {detail}"),
            Self::CommandFailed { program, detail } => {
                write!(f, "command failed: {program}: {detail}")
            }
            Self::BwrapUnavailable(detail) => {
                write!(f, "bubblewrap sandbox unavailable: {detail}")
            }
            Self::ReadbackSymlinkRejected { path } => {
                write!(f, "readback refused to follow symlink: {path}")
            }
            Self::InvalidReadbackPath(path) => {
                write!(f, "invalid readback path: {path}")
            }
            Self::UnsupportedSchema(version) => {
                write!(f, "unsupported approval ledger schema version: {version}")
            }
        }
    }
}

impl std::error::Error for SandboxError {}

impl From<std::io::Error> for SandboxError {
    fn from(error: std::io::Error) -> Self {
        Self::Io(error.to_string())
    }
}

impl From<rusqlite::Error> for SandboxError {
    fn from(error: rusqlite::Error) -> Self {
        Self::Sqlite(error.to_string())
    }
}

/// Runtime directory layout for per-session UDS endpoints.
///
/// Prefers `$XDG_RUNTIME_DIR/abel-hostd/` and falls back to
/// `<state_dir>/run/`. The parent directory is always `0700` on Unix; bound
/// socket files are `0600`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SandboxRuntimePaths {
    pub root: PathBuf,
    pub proxy_socket: PathBuf,
    pub broker_socket: PathBuf,
}

impl SandboxRuntimePaths {
    pub fn resolve(state_dir: &Path) -> Result<Self, SandboxError> {
        if state_dir.as_os_str().is_empty() {
            return Err(SandboxError::InvalidInput(
                "state_dir must not be empty".to_string(),
            ));
        }
        let state_dir = if state_dir.is_absolute() {
            state_dir.to_path_buf()
        } else {
            env::current_dir()?.join(state_dir)
        };

        let mut chosen: Option<PathBuf> = None;
        if let Some(xdg) = env::var_os("XDG_RUNTIME_DIR") {
            let xdg_path = PathBuf::from(xdg);
            if xdg_path.is_absolute() && xdg_path.is_dir() {
                let candidate = xdg_path.join("abel-hostd");
                if prepare_dir_0700(&candidate).is_ok() {
                    chosen = Some(candidate);
                }
            }
        }
        let root = match chosen {
            Some(path) => path,
            None => {
                fs::create_dir_all(&state_dir)?;
                let fallback = state_dir.join("run");
                prepare_dir_0700(&fallback)?;
                fallback
            }
        };
        let proxy_socket = root.join("proxy.sock");
        let broker_socket = root.join("broker.sock");
        #[cfg(unix)]
        for socket in [&proxy_socket, &broker_socket] {
            use std::os::unix::fs::FileTypeExt;
            use std::os::unix::fs::PermissionsExt;
            if let Ok(metadata) = fs::symlink_metadata(socket) {
                if metadata.file_type().is_socket() {
                    fs::set_permissions(socket, fs::Permissions::from_mode(0o600))?;
                }
            }
        }
        Ok(Self {
            root,
            proxy_socket,
            broker_socket,
        })
    }

    /// Applies the `0600` mode to an already-bound UDS path.
    pub fn seal_socket(&self, socket_path: &Path) -> Result<(), SandboxError> {
        let metadata = fs::symlink_metadata(socket_path)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::FileTypeExt;
            use std::os::unix::fs::PermissionsExt;
            if !metadata.file_type().is_socket() {
                return Err(SandboxError::InvalidInput(format!(
                    "runtime path is not a unix socket: {}",
                    socket_path.display()
                )));
            }
            fs::set_permissions(socket_path, fs::Permissions::from_mode(0o600))?;
            Ok(())
        }
        #[cfg(not(unix))]
        {
            let _ = metadata;
            Err(SandboxError::InvalidInput(
                "unix sockets are only supported on Unix".to_string(),
            ))
        }
    }
}

fn prepare_dir_0700(path: &Path) -> Result<(), SandboxError> {
    match fs::symlink_metadata(path) {
        Ok(metadata) => {
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(SandboxError::InvalidInput(format!(
                    "runtime directory is not a real directory: {}",
                    path.display()
                )));
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir_all(path)?;
        }
        Err(error) => return Err(error.into()),
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}