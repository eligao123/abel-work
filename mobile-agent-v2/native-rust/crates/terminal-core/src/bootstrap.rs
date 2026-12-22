use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use zip::ZipArchive;

use crate::TerminalError;

pub const MAX_SINGLE_FILE_BYTES: u64 = 512 * 1024 * 1024;
pub const MAX_TOTAL_UNCOMPRESSED_BYTES: u64 = 512 * 1024 * 1024;
pub const MAX_ENTRY_COUNT: usize = 65_536;

const MAX_SYMLINKS_FILE_BYTES: u64 = 16 * 1024 * 1024;
const STREAM_BUFFER_BYTES: usize = 64 * 1024;
const SYMLINK_SEPARATOR: char = '\u{2190}';

static STAGING_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BootstrapExtractReport {
    pub files_extracted: u64,
    pub symlinks_created: u64,
    pub executables_chmodded: u64,
    pub total_bytes: u64,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct ExtractLimits {
    pub max_single_file_bytes: u64,
    pub max_total_bytes: u64,
    pub max_entries: usize,
}

impl Default for ExtractLimits {
    fn default() -> Self {
        Self {
            max_single_file_bytes: MAX_SINGLE_FILE_BYTES,
            max_total_bytes: MAX_TOTAL_UNCOMPRESSED_BYTES,
            max_entries: MAX_ENTRY_COUNT,
        }
    }
}

struct StagingDirGuard {
    path: PathBuf,
    committed: bool,
}

impl StagingDirGuard {
    fn create_sibling(target_usr_dir: &Path) -> Result<Self, TerminalError> {
        let parent = target_usr_dir.parent().ok_or_else(|| TerminalError::InvalidConfig {
            detail: "target_usr_dir must have a parent directory".to_string(),
        })?;
        let target_name = target_usr_dir
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|n| !n.is_empty() && !n.contains('\0'))
            .ok_or_else(|| TerminalError::InvalidConfig {
                detail: "target_usr_dir must have a valid UTF-8 directory name".to_string(),
            })?;

        fs::create_dir_all(parent).map_err(|err| TerminalError::IoFailed {
            detail: format!("failed to create parent directory: {err}"),
        })?;

        let pid = std::process::id();
        for _ in 0..64 {
            let seq = STAGING_SEQ.fetch_add(1, Ordering::Relaxed);
            let candidate = parent.join(format!(".{target_name}.staging.{pid}.{seq}.tmp"));
            match fs::create_dir(&candidate) {
                Ok(()) => {
                    fs::set_permissions(&candidate, fs::Permissions::from_mode(0o700)).map_err(
                        |err| {
                            let _ = fs::remove_dir_all(&candidate);
                            TerminalError::IoFailed {
                                detail: format!("failed to chmod staging directory: {err}"),
                            }
                        },
                    )?;
                    return Ok(Self {
                        path: candidate,
                        committed: false,
                    });
                }
                Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(err) => {
                    return Err(TerminalError::IoFailed {
                        detail: format!("failed to create staging directory: {err}"),
                    });
                }
            }
        }

        Err(TerminalError::IoFailed {
            detail: "failed to allocate unique staging directory".to_string(),
        })
    }

    fn path(&self) -> &Path {
        &self.path
    }

    fn mark_committed(&mut self) {
        self.committed = true;
    }
}

impl Drop for StagingDirGuard {
    fn drop(&mut self) {
        if !self.committed {
            let _ = fs::remove_dir_all(&self.path);
        }
    }
}

/// Atomically extracts a Termux-style `bootstrap-aarch64.zip` archive into
/// `target_usr_dir` via a sibling staging directory, enforcing strict Zip-Slip,
/// Zip-Bomb, `SYMLINKS.txt` jail, and `0700` executable permission rules.
pub fn extract_bootstrap_zip(
    zip_path: &Path,
    target_usr_dir: &Path,
) -> Result<BootstrapExtractReport, TerminalError> {
    extract_bootstrap_zip_with_limits(zip_path, target_usr_dir, ExtractLimits::default())
}

pub(crate) fn extract_bootstrap_zip_with_limits(
    zip_path: &Path,
    target_usr_dir: &Path,
    limits: ExtractLimits,
) -> Result<BootstrapExtractReport, TerminalError> {
    let zip_file = File::open(zip_path).map_err(|err| TerminalError::IoFailed {
        detail: format!("failed to open bootstrap zip: {err}"),
    })?;

    let mut archive = ZipArchive::new(zip_file).map_err(|err| TerminalError::BootstrapInvalidFormat {
        detail: format!("invalid zip archive: {err}"),
    })?;

    if archive.len() > limits.max_entries {
        return Err(TerminalError::BootstrapLimitExceeded {
            detail: format!(
                "zip entry count {} exceeds hard limit {}",
                archive.len(),
                limits.max_entries
            ),
        });
    }

    let mut staging = StagingDirGuard::create_sibling(target_usr_dir)?;
    let mut symlinks_raw: Option<String> = None;
    let mut report = BootstrapExtractReport {
        files_extracted: 0,
        symlinks_created: 0,
        executables_chmodded: 0,
        total_bytes: 0,
    };
    let mut buf = vec![0u8; STREAM_BUFFER_BYTES];

    for idx in 0..archive.len() {
        let mut entry = archive.by_index(idx).map_err(|err| {
            TerminalError::BootstrapInvalidFormat {
                detail: format!("failed to read zip entry #{idx}: {err}"),
            }
        })?;

        let raw_name = entry.name().to_string();
        let rel_path = validate_relative_path(&raw_name, true)?;
        if rel_path.as_os_str().is_empty() {
            continue;
        }

        if let Some(mode) = entry.unix_mode() {
            if (mode & 0o170000) == 0o120000 {
                return Err(TerminalError::SecurityViolation {
                    detail: format!(
                        "native zip symlink entry rejected (must use SYMLINKS.txt): {}",
                        raw_name
                    ),
                });
            }
        }

        if entry.size() > limits.max_single_file_bytes {
            return Err(TerminalError::BootstrapLimitExceeded {
                detail: format!(
                    "entry '{}' declared size {} exceeds single-file limit {}",
                    raw_name, entry.size(), limits.max_single_file_bytes
                ),
            });
        }

        if entry.is_dir() || raw_name.ends_with('/') {
            create_jailed_dir(staging.path(), &rel_path)?;
            continue;
        }

        if rel_path == Path::new("SYMLINKS.txt") {
            if symlinks_raw.is_some() {
                return Err(TerminalError::BootstrapInvalidFormat {
                    detail: "duplicate SYMLINKS.txt entry".to_string(),
                });
            }
            let cap = MAX_SYMLINKS_FILE_BYTES.min(limits.max_single_file_bytes);
            let mut raw_bytes = Vec::new();
            let mut read_total: u64 = 0;
            loop {
                let n = entry.read(&mut buf).map_err(|err| TerminalError::IoFailed {
                    detail: format!("failed to read SYMLINKS.txt: {err}"),
                })?;
                if n == 0 {
                    break;
                }
                read_total = read_total.saturating_add(n as u64);
                report.total_bytes = report.total_bytes.saturating_add(n as u64);
                if read_total > cap || report.total_bytes > limits.max_total_bytes {
                    return Err(TerminalError::BootstrapLimitExceeded {
                        detail: "SYMLINKS.txt exceeds size limit".to_string(),
                    });
                }
                raw_bytes.extend_from_slice(&buf[..n]);
            }
            let text = String::from_utf8(raw_bytes).map_err(|err| {
                TerminalError::BootstrapInvalidFormat {
                    detail: format!("SYMLINKS.txt is not valid UTF-8: {err}"),
                }
            })?;
            symlinks_raw = Some(text);
            continue;
        }

        if let Some(parent_rel) = rel_path.parent() {
            if !parent_rel.as_os_str().is_empty() {
                create_jailed_dir(staging.path(), parent_rel)?;
            }
        }

        let dest_path = staging.path().join(&rel_path);
        ensure_no_symlink_components(staging.path(), &rel_path)?;

        let mut out_file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&dest_path)
            .map_err(|err| TerminalError::IoFailed {
                detail: format!("failed to create extracted file '{}': {err}", raw_name),
            })?;

        let mut file_bytes: u64 = 0;
        loop {
            let n = entry.read(&mut buf).map_err(|err| TerminalError::IoFailed {
                detail: format!("failed to decompress '{}': {err}", raw_name),
            })?;
            if n == 0 {
                break;
            }
            file_bytes = file_bytes.saturating_add(n as u64);
            report.total_bytes = report.total_bytes.saturating_add(n as u64);
            if file_bytes > limits.max_single_file_bytes {
                return Err(TerminalError::BootstrapLimitExceeded {
                    detail: format!(
                        "decompressed size of '{}' exceeds single-file limit {}",
                        raw_name, limits.max_single_file_bytes
                    ),
                });
            }
            if report.total_bytes > limits.max_total_bytes {
                return Err(TerminalError::BootstrapLimitExceeded {
                    detail: format!(
                        "total decompressed bootstrap size exceeds hard limit {}",
                        limits.max_total_bytes
                    ),
                });
            }
            out_file
                .write_all(&buf[..n])
                .map_err(|err| TerminalError::IoFailed {
                    detail: format!("failed to write '{}': {err}", raw_name),
                })?;
        }

        out_file.flush().map_err(|err| TerminalError::IoFailed {
            detail: format!("failed to flush '{}': {err}", raw_name),
        })?;
        out_file.sync_data().map_err(|err| TerminalError::IoFailed {
            detail: format!("failed to sync '{}': {err}", raw_name),
        })?;
        drop(out_file);

        if should_mark_executable(&rel_path) {
            fs::set_permissions(&dest_path, fs::Permissions::from_mode(0o700)).map_err(|err| {
                TerminalError::IoFailed {
                    detail: format!("failed to chmod 0700 '{}': {err}", raw_name),
                }
            })?;
            report.executables_chmodded += 1;
        } else {
            fs::set_permissions(&dest_path, fs::Permissions::from_mode(0o600)).map_err(|err| {
                TerminalError::IoFailed {
                    detail: format!("failed to chmod 0600 '{}': {err}", raw_name),
                }
            })?;
        }

        report.files_extracted += 1;
    }

    if let Some(symlinks_text) = symlinks_raw.as_deref() {
        report.symlinks_created = apply_symlinks_manifest(staging.path(), symlinks_text)?;
    }

    if let Ok(staging_dir_file) = File::open(staging.path()) {
        let _ = staging_dir_file.sync_all();
    }

    atomic_commit_directory(&mut staging, target_usr_dir)?;

    if let Some(parent) = target_usr_dir.parent() {
        if let Ok(parent_dir) = File::open(parent) {
            let _ = parent_dir.sync_all();
        }
    }

    Ok(report)
}

fn atomic_commit_directory(
    staging: &mut StagingDirGuard,
    target_usr_dir: &Path,
) -> Result<(), TerminalError> {
    if !target_usr_dir.exists() {
        fs::rename(staging.path(), target_usr_dir).map_err(|err| TerminalError::IoFailed {
            detail: format!("atomic rename to target usr directory failed: {err}"),
        })?;
        staging.mark_committed();
        return Ok(());
    }

    let parent = target_usr_dir.parent().ok_or_else(|| TerminalError::InvalidConfig {
        detail: "target_usr_dir must have a parent directory".to_string(),
    })?;
    let target_name = target_usr_dir
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("usr");
    let pid = std::process::id();
    let seq = STAGING_SEQ.fetch_add(1, Ordering::Relaxed);
    let backup_path = parent.join(format!(".{target_name}.backup.{pid}.{seq}.tmp"));

    fs::rename(target_usr_dir, &backup_path).map_err(|err| TerminalError::IoFailed {
        detail: format!("failed to move existing target usr directory to backup: {err}"),
    })?;

    if let Err(err) = fs::rename(staging.path(), target_usr_dir) {
        let _ = fs::rename(&backup_path, target_usr_dir);
        return Err(TerminalError::IoFailed {
            detail: format!("atomic rename to target usr directory failed: {err}"),
        });
    }

    staging.mark_committed();
    let _ = fs::remove_dir_all(&backup_path);
    Ok(())
}

fn apply_symlinks_manifest(staging_root: &Path, content: &str) -> Result<u64, TerminalError> {
    let mut created: u64 = 0;

    for (line_idx, raw_line) in content.lines().enumerate() {
        let line = raw_line.trim_end_matches('\r');
        if line.is_empty() {
            continue;
        }

        let (target_raw, link_raw) = line.split_once(SYMLINK_SEPARATOR).ok_or_else(|| {
            TerminalError::BootstrapInvalidFormat {
                detail: format!(
                    "SYMLINKS.txt line {} missing Unicode left-arrow separator",
                    line_idx + 1
                ),
            }
        })?;

        let link_rel = validate_relative_path(link_raw, false)?;
        if link_rel.as_os_str().is_empty() {
            return Err(TerminalError::BootstrapInvalidFormat {
                detail: format!("SYMLINKS.txt line {} has empty link path", line_idx + 1),
            });
        }

        validate_jailed_symlink_target(target_raw, &link_rel)?;

        if let Some(parent_rel) = link_rel.parent() {
            if !parent_rel.as_os_str().is_empty() {
                create_jailed_dir(staging_root, parent_rel)?;
            }
        }

        ensure_no_symlink_components(staging_root, &link_rel)?;
        let full_link_path = staging_root.join(&link_rel);
        if fs::symlink_metadata(&full_link_path).is_ok() {
            return Err(TerminalError::BootstrapInvalidFormat {
                detail: format!(
                    "SYMLINKS.txt line {} conflicts with existing path '{}'",
                    line_idx + 1,
                    link_raw
                ),
            });
        }

        symlink(target_raw, &full_link_path).map_err(|err| TerminalError::IoFailed {
            detail: format!(
                "failed to create symlink '{}' -> '{}': {err}",
                link_raw, target_raw
            ),
        })?;
        created += 1;
    }

    Ok(created)
}

fn validate_relative_path(raw: &str, allow_empty_curdir: bool) -> Result<PathBuf, TerminalError> {
    if raw.is_empty() {
        return Err(TerminalError::SecurityViolation {
            detail: "empty archive path rejected".to_string(),
        });
    }
    if raw.contains('\0') {
        return Err(TerminalError::SecurityViolation {
            detail: "path containing NUL byte rejected".to_string(),
        });
    }
    if raw.starts_with('/') || raw.starts_with('\\') || raw.contains('\\') {
        return Err(TerminalError::SecurityViolation {
            detail: format!("absolute or backslash path rejected: {raw}"),
        });
    }

    for segment in raw.split('/') {
        if segment == ".." {
            return Err(TerminalError::SecurityViolation {
                detail: format!("zip-slip parent traversal rejected: {raw}"),
            });
        }
    }

    let mut clean = PathBuf::new();
    for component in Path::new(raw).components() {
        match component {
            Component::Normal(part) => clean.push(part),
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(TerminalError::SecurityViolation {
                    detail: format!("disallowed path component rejected: {raw}"),
                });
            }
        }
    }

    if clean.as_os_str().is_empty() && !allow_empty_curdir {
        return Err(TerminalError::SecurityViolation {
            detail: format!("path resolves to staging root: {raw}"),
        });
    }

    Ok(clean)
}

fn validate_jailed_symlink_target(target: &str, link_rel: &Path) -> Result<(), TerminalError> {
    if target.is_empty() || target.contains('\0') || target.contains('\\') {
        return Err(TerminalError::SecurityViolation {
            detail: format!("invalid symlink target rejected: {target}"),
        });
    }
    if target.starts_with('/') {
        return Err(TerminalError::SecurityViolation {
            detail: format!("absolute symlink target rejected: {target}"),
        });
    }

    let mut resolved_stack: Vec<String> = Vec::new();
    if let Some(parent) = link_rel.parent() {
        for comp in parent.components() {
            if let Component::Normal(part) = comp {
                resolved_stack.push(part.to_string_lossy().into_owned());
            }
        }
    }

    for component in Path::new(target).components() {
        match component {
            Component::Normal(part) => {
                resolved_stack.push(part.to_string_lossy().into_owned());
            }
            Component::CurDir => {}
            Component::ParentDir => {
                if resolved_stack.pop().is_none() {
                    return Err(TerminalError::SecurityViolation {
                        detail: format!(
                            "symlink target '{}' escapes staging jail from '{}'",
                            target,
                            link_rel.display()
                        ),
                    });
                }
            }
            Component::RootDir | Component::Prefix(_) => {
                return Err(TerminalError::SecurityViolation {
                    detail: format!("absolute symlink target rejected: {target}"),
                });
            }
        }
    }

    if resolved_stack.is_empty() {
        return Err(TerminalError::SecurityViolation {
            detail: format!("symlink target '{}' resolves to staging root", target),
        });
    }

    Ok(())
}

fn create_jailed_dir(staging_root: &Path, rel_dir: &Path) -> Result<(), TerminalError> {
    let mut current = staging_root.to_path_buf();
    for comp in rel_dir.components() {
        if let Component::Normal(part) = comp {
            current.push(part);
            match fs::symlink_metadata(&current) {
                Ok(meta) => {
                    if meta.file_type().is_symlink() {
                        return Err(TerminalError::SecurityViolation {
                            detail: format!(
                                "refusing to traverse symlink directory '{}'",
                                rel_dir.display()
                            ),
                        });
                    }
                    if !meta.is_dir() {
                        return Err(TerminalError::BootstrapInvalidFormat {
                            detail: format!(
                                "path component '{}' is not a directory",
                                rel_dir.display()
                            ),
                        });
                    }
                }
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                    fs::create_dir(&current).map_err(|mkdir_err| TerminalError::IoFailed {
                        detail: format!("failed to create directory: {mkdir_err}"),
                    })?;
                    fs::set_permissions(&current, fs::Permissions::from_mode(0o700)).map_err(
                        |perm_err| TerminalError::IoFailed {
                            detail: format!("failed to chmod directory: {perm_err}"),
                        },
                    )?;
                }
                Err(err) => {
                    return Err(TerminalError::IoFailed {
                        detail: format!("failed to inspect directory: {err}"),
                    });
                }
            }
        }
    }
    Ok(())
}

fn ensure_no_symlink_components(staging_root: &Path, rel_path: &Path) -> Result<(), TerminalError> {
    let mut current = staging_root.to_path_buf();
    for comp in rel_path.components() {
        if let Component::Normal(part) = comp {
            current.push(part);
            if let Ok(meta) = fs::symlink_metadata(&current) {
                if meta.file_type().is_symlink() {
                    return Err(TerminalError::SecurityViolation {
                        detail: format!(
                            "refusing to write through symlink '{}'",
                            rel_path.display()
                        ),
                    });
                }
            }
        }
    }
    Ok(())
}

fn should_mark_executable(rel_path: &Path) -> bool {
    rel_path.starts_with("bin")
        || rel_path.starts_with("libexec")
        || rel_path.starts_with("lib/apt/methods")
}
