//! Isolated git worktree lifecycle for sandboxed sessions.

use std::ffi::OsString;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

use super::SandboxError;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionWorktree {
    pub session_id: String,
    pub repo_root: PathBuf,
    pub worktree_path: PathBuf,
    pub git_common_dir: PathBuf,
    pub workspace_base_rev: String,
}

impl SessionWorktree {
    /// Creates a detached worktree at `HEAD` and records the real common
    /// `.git` directory plus the base revision used by approval hashes.
    pub fn create(
        repo_root: impl AsRef<Path>,
        worktree_path: impl AsRef<Path>,
        session_id: &str,
    ) -> Result<Self, SandboxError> {
        validate_session_id(session_id)?;
        let repo_root = fs::canonicalize(repo_root.as_ref()).map_err(|error| {
            SandboxError::InvalidInput(format!(
                "cannot resolve repo_root {}: {error}",
                repo_root.as_ref().display()
            ))
        })?;
        if !repo_root.is_dir() {
            return Err(SandboxError::InvalidInput(format!(
                "repo_root is not a directory: {}",
                repo_root.display()
            )));
        }
        let worktree_input = worktree_path.as_ref();
        let worktree_abs = if worktree_input.is_absolute() {
            worktree_input.to_path_buf()
        } else {
            std::env::current_dir()?.join(worktree_input)
        };
        if worktree_abs.exists() {
            return Err(SandboxError::InvalidInput(format!(
                "worktree path already exists: {}",
                worktree_abs.display()
            )));
        }
        if let Some(parent) = worktree_abs.parent() {
            fs::create_dir_all(parent)?;
        }

        let add_args: Vec<OsString> = vec![
            OsString::from("-C"),
            repo_root.as_os_str().to_os_string(),
            OsString::from("worktree"),
            OsString::from("add"),
            OsString::from("--detach"),
            worktree_abs.as_os_str().to_os_string(),
            OsString::from("HEAD"),
        ];
        run_git(&add_args)?;

        let worktree_path = fs::canonicalize(&worktree_abs)?;
        let raw_common = run_git_text(&[
            OsString::from("-C"),
            worktree_path.as_os_str().to_os_string(),
            OsString::from("rev-parse"),
            OsString::from("--git-common-dir"),
        ])?;
        let common_candidate = if Path::new(&raw_common).is_absolute() {
            PathBuf::from(&raw_common)
        } else {
            worktree_path.join(&raw_common)
        };
        let git_common_dir = fs::canonicalize(&common_candidate).map_err(|error| {
            SandboxError::InvalidInput(format!(
                "cannot resolve git common dir {}: {error}",
                common_candidate.display()
            ))
        })?;
        let workspace_base_rev = head_rev(&worktree_path)?;
        Ok(Self {
            session_id: session_id.to_string(),
            repo_root,
            worktree_path,
            git_common_dir,
            workspace_base_rev,
        })
    }

    pub fn verify(&self) -> Result<(), SandboxError> {
        verify_workspace_rev(&self.worktree_path, &self.workspace_base_rev)
    }

    pub fn remove_self(&self) -> Result<(), SandboxError> {
        Self::remove(&self.repo_root, &self.worktree_path)
    }

    /// Force-removes an isolated worktree through git so administrative
    /// metadata under the common `.git` directory is also cleaned up.
    pub fn remove(
        repo_root: impl AsRef<Path>,
        worktree_path: impl AsRef<Path>,
    ) -> Result<(), SandboxError> {
        let repo_root = fs::canonicalize(repo_root.as_ref())?;
        let worktree_input = worktree_path.as_ref();
        let worktree_abs = if worktree_input.is_absolute() {
            worktree_input.to_path_buf()
        } else {
            std::env::current_dir()?.join(worktree_input)
        };
        let worktree_candidate = fs::canonicalize(&worktree_abs).unwrap_or(worktree_abs);
        if worktree_candidate == repo_root || worktree_candidate == Path::new("/") {
            return Err(SandboxError::InvalidInput(
                "refusing to remove repository root as a session worktree".to_string(),
            ));
        }
        if !worktree_candidate.join(".git").exists() {
            return Err(SandboxError::InvalidInput(format!(
                "path is not a git worktree: {}",
                worktree_candidate.display()
            )));
        }
        let args: Vec<OsString> = vec![
            OsString::from("-C"),
            repo_root.as_os_str().to_os_string(),
            OsString::from("worktree"),
            OsString::from("remove"),
            OsString::from("--force"),
            worktree_candidate.as_os_str().to_os_string(),
        ];
        run_git(&args)?;
        let _ = run_git(&[
            OsString::from("-C"),
            repo_root.as_os_str().to_os_string(),
            OsString::from("worktree"),
            OsString::from("prune"),
        ]);
        Ok(())
    }
}

pub fn head_rev(worktree_path: impl AsRef<Path>) -> Result<String, SandboxError> {
    run_git_text(&[
        OsString::from("-C"),
        worktree_path.as_ref().as_os_str().to_os_string(),
        OsString::from("rev-parse"),
        OsString::from("HEAD"),
    ])
}

pub fn verify_workspace_rev(
    worktree_path: impl AsRef<Path>,
    expected_rev: &str,
) -> Result<(), SandboxError> {
    if expected_rev.trim().is_empty() {
        return Err(SandboxError::InvalidInput(
            "expected workspace revision must not be empty".to_string(),
        ));
    }
    let actual = head_rev(worktree_path)?;
    if actual != expected_rev {
        return Err(SandboxError::WorkspaceRevDrift {
            expected: expected_rev.to_string(),
            actual,
        });
    }
    Ok(())
}

fn validate_session_id(session_id: &str) -> Result<(), SandboxError> {
    if session_id.is_empty() || session_id.len() > 128 {
        return Err(SandboxError::InvalidInput(
            "session_id must be 1..=128 bytes".to_string(),
        ));
    }
    if !session_id
        .chars()
        .all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, '-' | '_' | '.'))
    {
        return Err(SandboxError::InvalidInput(
            "session_id contains unsupported characters".to_string(),
        ));
    }
    if session_id == "." || session_id == ".." {
        return Err(SandboxError::InvalidInput(
            "session_id must not be a path traversal component".to_string(),
        ));
    }
    Ok(())
}

fn run_git(args: &[OsString]) -> Result<Vec<u8>, SandboxError> {
    let output = Command::new("git").args(args).output().map_err(|error| {
        SandboxError::CommandFailed {
            program: "git".to_string(),
            detail: error.to_string(),
        }
    })?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(SandboxError::CommandFailed {
            program: "git".to_string(),
            detail: format!(
                "exit={} {}",
                output
                    .status
                    .code()
                    .map(|code| code.to_string())
                    .unwrap_or_else(|| "signal".to_string()),
                stderr
            ),
        });
    }
    Ok(output.stdout)
}

fn run_git_text(args: &[OsString]) -> Result<String, SandboxError> {
    let stdout = run_git(args)?;
    let text = String::from_utf8(stdout).map_err(|_| {
        SandboxError::CommandFailed {
            program: "git".to_string(),
            detail: "non-UTF-8 git output".to_string(),
        }
    })?;
    Ok(text.trim().to_string())
}