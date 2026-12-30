//! Host-side independent read-back evidence capture.
//!
//! Evidence is derived exclusively from host git state and filesystem bytes;
//! sandboxed tool stdout is never trusted or hashed for approval sealing.

use std::ffi::OsString;
use std::fs;
#[cfg(unix)]
use std::os::unix::ffi::OsStringExt;
use std::path::{Component, Path, PathBuf};
use std::process::Command;

use sha2::{Digest, Sha256};

use super::SandboxError;

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct ReadBackChangedFile {
    pub path: String,
    pub status: String,
    pub sha256: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub struct ReadBackEvidence {
    pub status_porcelain: String,
    pub changed_files: Vec<ReadBackChangedFile>,
    pub evidence_sha256: String,
}

#[derive(Debug)]
struct StatusEntry {
    status: String,
    path: OsString,
}

pub fn capture_readback_evidence(
    worktree_path: impl AsRef<Path>,
) -> Result<ReadBackEvidence, SandboxError> {
    capture_readback(worktree_path).map(|(evidence, _)| evidence)
}

pub(crate) fn capture_readback(
    worktree_path: impl AsRef<Path>,
) -> Result<(ReadBackEvidence, Vec<u8>), SandboxError> {
    let worktree = fs::canonicalize(worktree_path.as_ref()).map_err(|error| {
        SandboxError::InvalidInput(format!(
            "cannot resolve worktree path {}: {error}",
            worktree_path.as_ref().display()
        ))
    })?;
    if !worktree.is_dir() {
        return Err(SandboxError::InvalidInput(format!(
            "worktree path is not a directory: {}",
            worktree.display()
        )));
    }

    let status_bytes = run_git(&worktree, &["status", "--porcelain=v1", "-z"])?;
    let diff_bytes = run_git(&worktree, &["diff", "--no-ext-diff", "--no-textconv", "--binary", "HEAD"])?;
    let entries = parse_status_entries(&status_bytes)?;
    let mut changed_files: Vec<ReadBackChangedFile> = Vec::new();
    for entry in entries {
        let rel = PathBuf::from(&entry.path);
        validate_relative_path(&rel)?;
        let full = worktree.join(&rel);
        collect_path_evidence(&worktree, &rel, &full, &entry.status, &mut changed_files)?;
    }
    changed_files.sort_by(|left, right| {
        left.path
            .cmp(&right.path)
            .then_with(|| left.status.cmp(&right.status))
            .then_with(|| left.sha256.cmp(&right.sha256))
    });
    changed_files.dedup();

    let evidence_sha256 = compute_evidence_hash(&status_bytes, &diff_bytes, &changed_files);
    let evidence = ReadBackEvidence {
        status_porcelain: String::from_utf8_lossy(&status_bytes).into_owned(),
        changed_files,
        evidence_sha256,
    };
    Ok((evidence, diff_bytes))
}

fn run_git(worktree: &Path, args: &[&str]) -> Result<Vec<u8>, SandboxError> {
    let output = Command::new("git")
        .arg("-C")
        .arg(worktree)
        .args(args)
        .output()
        .map_err(|error| SandboxError::CommandFailed {
            program: "git".to_string(),
            detail: error.to_string(),
        })?;
    if !output.status.success() {
        return Err(SandboxError::CommandFailed {
            program: "git".to_string(),
            detail: format!(
                "{} failed: {}",
                args.join(" "),
                String::from_utf8_lossy(&output.stderr).trim()
            ),
        });
    }
    Ok(output.stdout)
}

fn parse_status_entries(bytes: &[u8]) -> Result<Vec<StatusEntry>, SandboxError> {
    let mut entries = Vec::new();
    let mut index = 0usize;
    while index < bytes.len() {
        if bytes[index] == 0 {
            index += 1;
            continue;
        }
        let end = bytes[index..]
            .iter()
            .position(|byte| *byte == 0)
            .map(|offset| index + offset)
            .ok_or_else(|| {
                SandboxError::InvalidReadbackPath(
                    "unterminated git status -z entry".to_string(),
                )
            })?;
        let record = &bytes[index..end];
        index = end + 1;
        if record.len() < 4 || record[2] != b' ' {
            return Err(SandboxError::InvalidReadbackPath(
                "malformed git status -z record".to_string(),
            ));
        }
        let status = String::from_utf8_lossy(&record[0..2]).into_owned();
        #[cfg(unix)]
        let path = OsString::from_vec(record[3..].to_vec());
        #[cfg(not(unix))]
        let path = {
            let text = std::str::from_utf8(&record[3..]).map_err(|_| {
                SandboxError::InvalidReadbackPath(
                    "non-UTF-8 path in git status -z output".to_string(),
                )
            })?;
            OsString::from(text)
        };
        if (record[0] == b'R' || record[1] == b'R' || record[0] == b'C' || record[1] == b'C')
            && index < bytes.len()
        {
            // Rename/copy entries carry the source path as a second NUL field.
            let second_end = bytes[index..]
                .iter()
                .position(|byte| *byte == 0)
                .map(|offset| index + offset)
                .unwrap_or(bytes.len());
            index = (second_end + 1).min(bytes.len());
        }
        entries.push(StatusEntry { status, path });
    }
    Ok(entries)
}

fn validate_relative_path(path: &Path) -> Result<(), SandboxError> {
    if path.as_os_str().is_empty() || path.is_absolute() {
        return Err(SandboxError::InvalidReadbackPath(
            "git returned an empty or absolute path".to_string(),
        ));
    }
    for component in path.components() {
        match component {
            Component::Normal(_) | Component::CurDir => {}
            _ => {
                return Err(SandboxError::InvalidReadbackPath(format!(
                    "path traversal rejected: {}",
                    path.display()
                )))
            }
        }
    }
    Ok(())
}

fn collect_path_evidence(
    worktree: &Path,
    rel: &Path,
    full: &Path,
    status: &str,
    out: &mut Vec<ReadBackChangedFile>,
) -> Result<(), SandboxError> {
    let metadata = match fs::symlink_metadata(full) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            out.push(ReadBackChangedFile {
                path: rel.to_string_lossy().into_owned(),
                status: status.to_string(),
                sha256: None,
            });
            return Ok(());
        }
        Err(error) => return Err(error.into()),
    };
    let file_type = metadata.file_type();
    if file_type.is_symlink() {
        return Err(SandboxError::ReadbackSymlinkRejected {
            path: full.to_string_lossy().into_owned(),
        });
    }
    if file_type.is_dir() {
        let mut children: Vec<PathBuf> = fs::read_dir(full)?
            .map(|entry| entry.map(|item| item.path()))
            .collect::<Result<Vec<_>, _>>()?;
        children.sort();
        for child in children {
            let child_rel = child.strip_prefix(worktree).map_err(|_| {
                SandboxError::InvalidReadbackPath(format!(
                    "directory entry escaped worktree: {}",
                    child.display()
                ))
            })?;
            collect_path_evidence(worktree, child_rel, &child, status, out)?;
        }
        return Ok(());
    }
    if file_type.is_file() {
        let bytes = fs::read(full)?;
        out.push(ReadBackChangedFile {
            path: rel.to_string_lossy().into_owned(),
            status: status.to_string(),
            sha256: Some(sha256_hex(&bytes)),
        });
    }
    Ok(())
}

fn sha256_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(digest.len() * 2);
    for byte in digest {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

fn compute_evidence_hash(
    status_bytes: &[u8],
    diff_bytes: &[u8],
    files: &[ReadBackChangedFile],
) -> String {
    let mut hasher = Sha256::new();
    hasher.update(b"abel-readback-evidence-v1\0");
    hasher.update((status_bytes.len() as u64).to_be_bytes());
    hasher.update(status_bytes);
    hasher.update((diff_bytes.len() as u64).to_be_bytes());
    hasher.update(diff_bytes);
    hasher.update((files.len() as u64).to_be_bytes());
    for file in files {
        hasher.update((file.path.len() as u64).to_be_bytes());
        hasher.update(file.path.as_bytes());
        hasher.update((file.status.len() as u64).to_be_bytes());
        hasher.update(file.status.as_bytes());
        match &file.sha256 {
            Some(hash) => {
                hasher.update([1u8]);
                hasher.update((hash.len() as u64).to_be_bytes());
                hasher.update(hash.as_bytes());
            }
            None => hasher.update([0u8]),
        }
    }
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let digest = hasher.finalize();
    let mut out = String::with_capacity(digest.len() * 2);
    for byte in digest {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}
