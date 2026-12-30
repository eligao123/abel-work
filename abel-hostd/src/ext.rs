//! Self-evolving extension layer for abel-hostd.
//!
//! Extensions are staged as untrusted files, verified without execution,
//! promoted into a SHA-256 locked active area, and invoked in an isolated
//! process group with a scrubbed environment. Every gated lifecycle operation
//! requires a single-use preview token bound to peer, action, and arguments.

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::storage::{atomic_write, hex_encode, random_bytes};

pub const EXTENSIONS_DIR_NAME: &str = "extensions";
pub const REGISTRY_LOCK_FILE_NAME: &str = "registry.lock.json";
pub const REGISTRY_LOCK_SCHEMA: &str = "abel-hostd.extensions.lock.v1";
pub const REGISTRY_LOCK_SCHEMA_VERSION: u32 = 1;
pub const DEFAULT_TIMEOUT_MS: u64 = 10_000;
pub const MIN_TIMEOUT_MS: u64 = 1_000;
pub const MAX_TIMEOUT_MS: u64 = 60_000;
pub const PREVIEW_TTL_MS: u64 = 300_000;

const MAX_STAGE_FILES: usize = 16;
const MAX_STAGE_BYTES: usize = 128 * 1024;
const MAX_INPUT_BYTES: usize = 64 * 1024;
const MAX_STDOUT_BYTES: usize = 64 * 1024;
const MAX_STDERR_BYTES: usize = 8 * 1024;
const MAX_DESCRIPTION_CHARS: usize = 256;
const MAX_STDERR_SUMMARY_CHARS: usize = 512;
const POLL_INTERVAL_MS: u64 = 20;
const READER_DRAIN_GRACE_MS: u64 = 350;
pub const EXT_CAPABILITY_DESKTOP_READ: &str = "desktop_read";
const ALLOWED_CAPABILITIES: &[&str] = &[EXT_CAPABILITY_DESKTOP_READ];
const MAX_CAPABILITIES: usize = 4;
const DESKTOP_READ_ENV_ALLOWLIST: &[&str] = &[
    "DISPLAY",
    "WAYLAND_DISPLAY",
    "XDG_RUNTIME_DIR",
    "DBUS_SESSION_BUS_ADDRESS",
    "XAUTHORITY",
];

static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ExtError {
    NotFound(String),
    Invalid(String),
    IntegrityFailed(String),
    ExecFailed(String),
    PreviewRequired(String),
    PreviewMismatch(String),
}

impl ExtError {
    pub fn message(&self) -> &str {
        match self {
            Self::NotFound(message)
            | Self::Invalid(message)
            | Self::IntegrityFailed(message)
            | Self::ExecFailed(message)
            | Self::PreviewRequired(message)
            | Self::PreviewMismatch(message) => message,
        }
    }
}

impl std::fmt::Display for ExtError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str(self.message())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExtEffectTier {
    ReadOnly,
    Gated,
}

impl ExtEffectTier {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "read_only" => Some(Self::ReadOnly),
            "gated" => Some(Self::Gated),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::ReadOnly => "read_only",
            Self::Gated => "gated",
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(deny_unknown_fields)]
struct ManifestRaw {
    schema_version: u64,
    ext_id: String,
    version: String,
    entrypoint: String,
    #[serde(default)]
    effect_tier: Option<String>,
    #[serde(default)]
    timeout_ms: Option<u64>,
    #[serde(default)]
    description: Option<String>,
    #[serde(default)]
    pub capabilities: Vec<String>,
}

#[derive(Debug, Clone)]
struct VerifiedManifest {
    ext_id: String,
    version: String,
    entrypoint: String,
    effect_tier: ExtEffectTier,
    timeout_ms: u64,
    description: Option<String>,
    capabilities: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
struct RegistryLock {
    schema: String,
    schema_version: u32,
    extensions: BTreeMap<String, LockedExtension>,
}

impl Default for RegistryLock {
    fn default() -> Self {
        Self {
            schema: REGISTRY_LOCK_SCHEMA.to_string(),
            schema_version: REGISTRY_LOCK_SCHEMA_VERSION,
            extensions: BTreeMap::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
struct LockedExtension {
    active_version: String,
    previous_version: Option<String>,
    versions: BTreeMap<String, LockedVersionRecord>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
struct LockedVersionRecord {
    package_sha256: String,
    files: BTreeMap<String, String>,
    entrypoint: String,
    effect_tier: String,
    timeout_ms: u64,
    description: Option<String>,
    #[serde(default)]
    capabilities: Vec<String>,
    promoted_at_ms: u64,
}

#[derive(Debug, Clone)]
struct PackageDigest {
    package_sha256: String,
    files: BTreeMap<String, String>,
}

#[derive(Debug, Clone)]
struct StageFile {
    path: String,
    content: String,
    executable: bool,
}

#[derive(Debug, Clone)]
struct ExtPreviewGrant {
    peer: Option<String>,
    action: String,
    args_sha256: String,
    expires_at_ms: u64,
}

struct ActiveProcess {
    pgid: u32,
    estop: Arc<AtomicBool>,
}

#[cfg(feature = "llm-proxy")]
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LocalOnlyTaintEvent {
    pub session_id: Option<String>,
    pub ext_id: String,
    /// `(doc_hash, text)` pairs emitted by `local-rag` when `contains_local_only` is true.
    pub chunks: Vec<(String, String)>,
}

#[cfg(feature = "llm-proxy")]
pub type TaintHook = Arc<dyn Fn(&LocalOnlyTaintEvent) -> Result<(), String> + Send + Sync>;

struct ExtManagerInner {
    root_dir: PathBuf,
    registry_lock: Mutex<()>,
    previews: Mutex<HashMap<String, ExtPreviewGrant>>,
    active_processes: Mutex<HashMap<u32, ActiveProcess>>,
    #[cfg(feature = "llm-proxy")]
    taint_hook: Mutex<Option<TaintHook>>,
}

#[derive(Clone)]
pub struct ExtManager {
    inner: Arc<ExtManagerInner>,
}

struct ActiveProcessGuard {
    inner: Arc<ExtManagerInner>,
    pid: u32,
}

impl Drop for ActiveProcessGuard {
    fn drop(&mut self) {
        let mut table = lock_mutex(&self.inner.active_processes);
        table.remove(&self.pid);
    }
}

fn lock_mutex<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn unique_suffix() -> String {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    let counter = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("{}.{}.{}", std::process::id(), nanos, counter)
}

pub fn validate_ext_id(ext_id: &str) -> Result<(), ExtError> {
    let bytes = ext_id.as_bytes();
    if bytes.len() < 2 || bytes.len() > 48 {
        return Err(ExtError::Invalid(
            "ext_id must be 2..=48 characters".to_string(),
        ));
    }
    let first = bytes[0];
    if !(first.is_ascii_lowercase() || first.is_ascii_digit()) {
        return Err(ExtError::Invalid(
            "ext_id must start with a lowercase letter or digit".to_string(),
        ));
    }
    if !bytes[1..]
        .iter()
        .all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || *byte == b'_' || *byte == b'-')
    {
        return Err(ExtError::Invalid(
            "ext_id may contain only lowercase letters, digits, '_' and '-'".to_string(),
        ));
    }
    Ok(())
}

pub fn validate_version(version: &str) -> Result<(), ExtError> {
    if version.is_empty() || version.len() > 32 {
        return Err(ExtError::Invalid(
            "version must be 1..=32 characters".to_string(),
        ));
    }
    if version == "." || version == ".." {
        return Err(ExtError::Invalid(
            "version must not be '.' or '..'".to_string(),
        ));
    }
    if !version
        .bytes()
        .all(|byte| byte.is_ascii_alphanumeric() || byte == b'.' || byte == b'_' || byte == b'-')
    {
        return Err(ExtError::Invalid(
            "version may contain only ASCII letters, digits, '.', '_' and '-'".to_string(),
        ));
    }
    Ok(())
}

fn validate_relative_package_path(raw: &str) -> Result<(), ExtError> {
    if raw.is_empty()
        || raw.starts_with('/')
        || raw.contains('\\')
        || raw.contains('\0')
    {
        return Err(ExtError::Invalid(
            "package path must be a non-empty relative POSIX path without NUL".to_string(),
        ));
    }
    for component in raw.split('/') {
        if component.is_empty() || component == "." || component == ".." {
            return Err(ExtError::Invalid(
                "package path contains an empty, '.' or '..' component".to_string(),
            ));
        }
    }
    Ok(())
}

fn is_hex_sha256(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|byte| byte.is_ascii_hexdigit())
}

fn validate_capabilities(raw: &[String]) -> Result<Vec<String>, ExtError> {
    let mut unique = BTreeSet::new();
    for capability in raw {
        if !ALLOWED_CAPABILITIES.contains(&capability.as_str()) {
            return Err(ExtError::Invalid(format!(
                "unsupported capability: {capability}"
            )));
        }
        unique.insert(capability.clone());
    }
    if unique.len() > MAX_CAPABILITIES {
        return Err(ExtError::Invalid(format!(
            "too many capabilities: max {MAX_CAPABILITIES}"
        )));
    }
    Ok(unique.into_iter().collect())
}

fn required_string(args: &Value, key: &str) -> Result<String, ExtError> {
    match args.get(key) {
        Some(Value::String(value)) => Ok(value.clone()),
        _ => Err(ExtError::Invalid(format!("args.{key} must be a string"))),
    }
}

fn required_ext_id(args: &Value) -> Result<String, ExtError> {
    let ext_id = required_string(args, "ext_id")?;
    validate_ext_id(&ext_id)?;
    Ok(ext_id)
}

pub fn parse_ext_id_arg(args: &Value) -> Result<String, ExtError> {
    required_ext_id(args)
}

fn required_version(args: &Value) -> Result<String, ExtError> {
    let version = required_string(args, "version")?;
    validate_version(&version)?;
    Ok(version)
}

fn parse_stage_files(args: &Value) -> Result<Vec<StageFile>, ExtError> {
    let Some(raw_files) = args.get("files").and_then(Value::as_array) else {
        return Err(ExtError::Invalid(
            "args.files must be an array of file objects".to_string(),
        ));
    };
    if raw_files.is_empty() || raw_files.len() > MAX_STAGE_FILES {
        return Err(ExtError::Invalid(format!(
            "args.files must contain 1..={MAX_STAGE_FILES} files"
        )));
    }
    let mut total_bytes = 0usize;
    let mut seen_paths = BTreeSet::new();
    let mut files = Vec::with_capacity(raw_files.len());
    for item in raw_files {
        let Some(object) = item.as_object() else {
            return Err(ExtError::Invalid(
                "each staged file must be a JSON object".to_string(),
            ));
        };
        let Some(path) = object.get("path").and_then(Value::as_str) else {
            return Err(ExtError::Invalid(
                "staged file path must be a string".to_string(),
            ));
        };
        validate_relative_package_path(path)?;
        if !seen_paths.insert(path.to_string()) {
            return Err(ExtError::Invalid(format!(
                "duplicate staged file path: {path}"
            )));
        }
        let Some(content) = object.get("content").and_then(Value::as_str) else {
            return Err(ExtError::Invalid(
                "staged file content must be a UTF-8 string".to_string(),
            ));
        };
        let executable = match object.get("executable") {
            None | Some(Value::Null) => false,
            Some(Value::Bool(value)) => *value,
            _ => {
                return Err(ExtError::Invalid(
                    "staged file executable must be a boolean when present".to_string(),
                ));
            }
        };
        total_bytes = total_bytes
            .checked_add(content.len())
            .ok_or_else(|| ExtError::Invalid("staged content size overflow".to_string()))?;
        if total_bytes > MAX_STAGE_BYTES {
            return Err(ExtError::Invalid(format!(
                "staged content exceeds {MAX_STAGE_BYTES} bytes"
            )));
        }
        files.push(StageFile {
            path: path.to_string(),
            content: content.to_string(),
            executable,
        });
    }
    files.sort_by(|left, right| left.path.cmp(&right.path));
    Ok(files)
}

fn parse_invoke_input(args: &Value) -> Result<Value, ExtError> {
    match args.get("input") {
        None | Some(Value::Null) => Ok(json!({})),
        Some(value) => Ok(value.clone()),
    }
}

fn serialize_invoke_input(input: &Value) -> Result<Vec<u8>, ExtError> {
    let bytes = serde_json::to_vec(input)
        .map_err(|_| ExtError::Invalid("failed to serialize args.input".to_string()))?;
    if bytes.len() > MAX_INPUT_BYTES {
        return Err(ExtError::Invalid(format!(
            "args.input exceeds {MAX_INPUT_BYTES} bytes after serialization"
        )));
    }
    Ok(bytes)
}

fn is_preview_action(action: &str) -> bool {
    matches!(
        action,
        "ext.stage" | "ext.promote" | "ext.rollback" | "ext.invoke"
    )
}

fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    hex_encode(hasher.finalize().as_slice())
}

#[cfg(unix)]
fn set_mode(path: &Path, mode: u32) -> Result<(), ExtError> {
    use std::os::unix::fs::PermissionsExt;
    let metadata = fs::symlink_metadata(path)
        .map_err(|error| ExtError::Invalid(format!("failed to stat managed path: {error}")))?;
    let mut permissions = metadata.permissions();
    if permissions.mode() & 0o7777 != mode {
        permissions.set_mode(mode);
        fs::set_permissions(path, permissions)
            .map_err(|error| ExtError::Invalid(format!("failed to set managed path mode: {error}")))?;
    }
    Ok(())
}

#[cfg(not(unix))]
fn set_mode(_path: &Path, _mode: u32) -> Result<(), ExtError> {
    Ok(())
}

fn ensure_private_dir(path: &Path) -> Result<(), ExtError> {
    match fs::symlink_metadata(path) {
        Ok(metadata) => {
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(ExtError::Invalid(
                    "managed extensions path must be a real directory, not a symlink".to_string(),
                ));
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir_all(path)
                .map_err(|error| ExtError::Invalid(format!("failed to create extensions directory: {error}")))?;
            let metadata = fs::symlink_metadata(path)
                .map_err(|error| ExtError::Invalid(format!("failed to stat extensions directory: {error}")))?;
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(ExtError::Invalid(
                    "managed extensions path must be a real directory, not a symlink".to_string(),
                ));
            }
        }
        Err(error) => {
            return Err(ExtError::Invalid(format!(
                "failed to stat extensions directory: {error}"
            )));
        }
    }
    set_mode(path, 0o700)
}

fn ensure_child_private_dir(parent: &Path, name: &str) -> Result<(), ExtError> {
    ensure_private_dir(parent)?;
    let path = parent.join(name);
    match fs::symlink_metadata(&path) {
        Ok(metadata) => {
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(ExtError::Invalid(
                    "managed extension subdirectory must be a real directory, not a symlink".to_string(),
                ));
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir(&path)
                .map_err(|error| ExtError::Invalid(format!("failed to create extension subdirectory: {error}")))?;
            let metadata = fs::symlink_metadata(&path)
                .map_err(|error| ExtError::Invalid(format!("failed to stat extension subdirectory: {error}")))?;
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(ExtError::Invalid(
                    "managed extension subdirectory must be a real directory, not a symlink".to_string(),
                ));
            }
        }
        Err(error) => {
            return Err(ExtError::Invalid(format!(
                "failed to stat extension subdirectory: {error}"
            )));
        }
    }
    set_mode(&path, 0o700)
}

#[cfg(unix)]
fn create_fresh_private_dir(path: &Path) -> Result<(), ExtError> {
    use std::os::unix::fs::DirBuilderExt;
    let mut builder = fs::DirBuilder::new();
    builder.mode(0o700);
    builder
        .create(path)
        .map_err(|error| ExtError::Invalid(format!("failed to create temporary package directory: {error}")))?;
    set_mode(path, 0o700)
}

#[cfg(not(unix))]
fn create_fresh_private_dir(path: &Path) -> Result<(), ExtError> {
    fs::create_dir(path)
        .map_err(|error| ExtError::Invalid(format!("failed to create temporary package directory: {error}")))?;
    set_mode(path, 0o700)
}

fn create_nested_parents(base: &Path, components: &[&str]) -> Result<(), ExtError> {
    let mut current = base.to_path_buf();
    for component in components {
        current.push(component);
        match fs::symlink_metadata(&current) {
            Ok(metadata) => {
                if metadata.file_type().is_symlink() || !metadata.is_dir() {
                    return Err(ExtError::Invalid(
                        "package directory component is not a real directory".to_string(),
                    ));
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                fs::create_dir(&current)
                    .map_err(|error| ExtError::Invalid(format!("failed to create package directory: {error}")))?;
                set_mode(&current, 0o700)?;
            }
            Err(error) => {
                return Err(ExtError::Invalid(format!(
                    "failed to stat package directory: {error}"
                )));
            }
        }
    }
    Ok(())
}

fn remove_managed_dir_if_exists(path: &Path) -> Result<(), ExtError> {
    match fs::symlink_metadata(path) {
        Ok(metadata) => {
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(ExtError::Invalid(
                    "managed package target must be a real directory".to_string(),
                ));
            }
            fs::remove_dir_all(path)
                .map_err(|error| ExtError::Invalid(format!("failed to remove old package directory: {error}")))?;
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => {
            return Err(ExtError::Invalid(format!(
                "failed to stat package target: {error}"
            )));
        }
    }
    Ok(())
}

fn ensure_real_directory(path: &Path) -> Result<(), ExtError> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => Ok(()),
        Ok(_) => Err(ExtError::Invalid(
            "managed extension path contains a symlink or non-directory".to_string(),
        )),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Err(ExtError::NotFound(
            "managed extension directory is missing".to_string(),
        )),
        Err(error) => Err(ExtError::Invalid(format!(
            "failed to stat managed extension directory: {error}"
        ))),
    }
}

fn collect_regular_files(root: &Path) -> Result<Vec<(String, PathBuf)>, ExtError> {
    let metadata = fs::symlink_metadata(root)
        .map_err(|error| ExtError::Invalid(format!("failed to stat package directory: {error}")))?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(ExtError::Invalid(
            "package directory must be a real directory".to_string(),
        ));
    }
    let mut found = Vec::new();
    collect_dir_entries(root, "", &mut found)?;
    found.sort_by(|left, right| left.0.cmp(&right.0));
    Ok(found)
}

fn collect_dir_entries(
    directory: &Path,
    prefix: &str,
    found: &mut Vec<(String, PathBuf)>,
) -> Result<(), ExtError> {
    let entries = fs::read_dir(directory)
        .map_err(|error| ExtError::Invalid(format!("failed to read package directory: {error}")))?;
    for entry in entries {
        let entry = entry
            .map_err(|error| ExtError::Invalid(format!("failed to read package entry: {error}")))?;
        let Some(name) = entry.file_name().to_str().map(str::to_string) else {
            return Err(ExtError::Invalid(
                "package entries must have UTF-8 names".to_string(),
            ));
        };
        let relative = if prefix.is_empty() {
            name
        } else {
            format!("{prefix}/{name}")
        };
        validate_relative_package_path(&relative)?;
        let path = entry.path();
        let metadata = fs::symlink_metadata(&path)
            .map_err(|error| ExtError::Invalid(format!("failed to stat package entry: {error}")))?;
        let file_type = metadata.file_type();
        if file_type.is_symlink() {
            return Err(ExtError::Invalid(
                "symlinks are not allowed inside extension packages".to_string(),
            ));
        } else if file_type.is_dir() {
            collect_dir_entries(&path, &relative, found)?;
        } else if file_type.is_file() {
            found.push((relative, path));
        } else {
            return Err(ExtError::Invalid(
                "extension packages may contain only regular files and directories".to_string(),
            ));
        }
    }
    Ok(())
}

fn compute_package_digest(directory: &Path) -> Result<PackageDigest, ExtError> {
    let entries = collect_regular_files(directory)?;
    let mut package_hasher = Sha256::new();
    let mut files = BTreeMap::new();
    for (relative, path) in entries {
        let bytes = fs::read(&path)
            .map_err(|error| ExtError::Invalid(format!("failed to read package file: {error}")))?;
        let mut file_hasher = Sha256::new();
        file_hasher.update(&bytes);
        let file_sha = hex_encode(file_hasher.finalize().as_slice());
        package_hasher.update(relative.as_bytes());
        package_hasher.update([0u8]);
        package_hasher.update(bytes.len().to_string().as_bytes());
        package_hasher.update([0u8]);
        package_hasher.update(file_sha.as_bytes());
        package_hasher.update([b'\n']);
        files.insert(relative, file_sha);
    }
    Ok(PackageDigest {
        package_sha256: hex_encode(package_hasher.finalize().as_slice()),
        files,
    })
}

fn sanitize_description(raw: Option<String>) -> Result<Option<String>, ExtError> {
    let Some(raw) = raw else {
        return Ok(None);
    };
    let cleaned: String = raw
        .chars()
        .filter(|character| !character.is_control())
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.chars().count() > MAX_DESCRIPTION_CHARS {
        return Err(ExtError::Invalid(format!(
            "extension description exceeds {MAX_DESCRIPTION_CHARS} characters"
        )));
    }
    Ok(Some(trimmed.to_string()))
}

fn load_verified_package(
    directory: &Path,
    expected_ext_id: &str,
    expected_version: &str,
) -> Result<(PackageDigest, VerifiedManifest), ExtError> {
    match fs::symlink_metadata(directory) {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Err(ExtError::NotFound(
                "staged extension package was not found".to_string(),
            ));
        }
        Err(error) => {
            return Err(ExtError::Invalid(format!(
                "failed to stat staged extension package: {error}"
            )));
        }
        Ok(metadata) => {
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(ExtError::Invalid(
                    "staged extension package must be a real directory".to_string(),
                ));
            }
        }
    }
    let digest = compute_package_digest(directory)?;
    if !digest.files.contains_key("extension.json") {
        return Err(ExtError::Invalid(
            "extension.json is missing from the package".to_string(),
        ));
    }
    let manifest_bytes = fs::read(directory.join("extension.json"))
        .map_err(|error| ExtError::Invalid(format!("failed to read extension.json: {error}")))?;
    let raw: ManifestRaw = serde_json::from_slice(&manifest_bytes)
        .map_err(|error| ExtError::Invalid(format!("invalid extension.json: {error}")))?;
    if raw.schema_version != 1 {
        return Err(ExtError::Invalid(
            "extension.json schema_version must be 1".to_string(),
        ));
    }
    if raw.ext_id != expected_ext_id {
        return Err(ExtError::Invalid(
            "extension.json ext_id does not match the package directory".to_string(),
        ));
    }
    if raw.version != expected_version {
        return Err(ExtError::Invalid(
            "extension.json version does not match the package directory".to_string(),
        ));
    }
    validate_relative_package_path(&raw.entrypoint)?;
    if !digest.files.contains_key(&raw.entrypoint) {
        return Err(ExtError::Invalid(
            "extension.json entrypoint is missing from the package".to_string(),
        ));
    }
    let effect_tier = match raw.effect_tier.as_deref() {
        None | Some("gated") => ExtEffectTier::Gated,
        Some("read_only") => ExtEffectTier::ReadOnly,
        Some(other) => {
            return Err(ExtError::Invalid(format!(
                "unsupported extension effect_tier: {other}"
            )));
        }
    };
    let timeout_ms = raw
        .timeout_ms
        .unwrap_or(DEFAULT_TIMEOUT_MS)
        .clamp(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS);
    let description = sanitize_description(raw.description)?;
    let capabilities = validate_capabilities(&raw.capabilities)?;
    let manifest = VerifiedManifest {
        ext_id: raw.ext_id,
        version: raw.version,
        entrypoint: raw.entrypoint,
        effect_tier,
        timeout_ms,
        description,
        capabilities,
    };
    Ok((digest, manifest))
}

fn write_stage_file(base: &Path, file: &StageFile) -> Result<(), ExtError> {
    let parts: Vec<&str> = file.path.split('/').collect();
    let Some((file_name, directories)) = parts.split_last() else {
        return Err(ExtError::Invalid("empty package path".to_string()));
    };
    create_nested_parents(base, directories)?;
    let destination = base.join(&file.path);
    let mode = if file.executable { 0o700 } else { 0o600 };
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(mode);
    }
    let mut handle = options.open(&destination).map_err(|error| {
        ExtError::Invalid(format!("failed to create staged file {file_name}: {error}"))
    })?;
    handle
        .write_all(file.content.as_bytes())
        .map_err(|error| ExtError::Invalid(format!("failed to write staged file: {error}")))?;
    handle
        .flush()
        .map_err(|error| ExtError::Invalid(format!("failed to flush staged file: {error}")))?;
    drop(handle);
    set_mode(&destination, mode)
}

fn copy_stage_files_to_active(
    staging_dir: &Path,
    active_temp_dir: &Path,
    digest: &PackageDigest,
    entrypoint: &str,
) -> Result<(), ExtError> {
    for relative in digest.files.keys() {
        let parts: Vec<&str> = relative.split('/').collect();
        let Some((_, directories)) = parts.split_last() else {
            return Err(ExtError::Invalid("empty package path".to_string()));
        };
        create_nested_parents(active_temp_dir, directories)?;
        let source = staging_dir.join(relative);
        let destination = active_temp_dir.join(relative);
        let bytes = fs::read(&source)
            .map_err(|error| ExtError::Invalid(format!("failed to read staged file: {error}")))?;
        let mode = if relative == entrypoint { 0o500 } else { 0o400 };
        let mut options = OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(mode);
        }
        let mut handle = options.open(&destination).map_err(|error| {
            ExtError::Invalid(format!("failed to create active package file: {error}"))
        })?;
        handle
            .write_all(&bytes)
            .map_err(|error| ExtError::Invalid(format!("failed to write active package file: {error}")))?;
        handle
            .flush()
            .map_err(|error| ExtError::Invalid(format!("failed to flush active package file: {error}")))?;
        drop(handle);
        set_mode(&destination, mode)?;
    }
    Ok(())
}

struct BoundedCaptureState {
    bytes: Vec<u8>,
    exceeded: bool,
}

struct BoundedReader {
    state: Arc<Mutex<BoundedCaptureState>>,
    done_rx: mpsc::Receiver<()>,
    handle: Option<thread::JoinHandle<()>>,
}

fn spawn_bounded_reader<R: Read + Send + 'static>(mut reader: R, limit: usize) -> BoundedReader {
    let state = Arc::new(Mutex::new(BoundedCaptureState {
        bytes: Vec::new(),
        exceeded: false,
    }));
    let (done_tx, done_rx) = mpsc::channel();
    let reader_state = state.clone();
    let handle = thread::spawn(move || {
        let mut buffer = [0u8; 8192];
        loop {
            match reader.read(&mut buffer) {
                Ok(0) => break,
                Ok(count) => {
                    let mut capture = lock_mutex(&reader_state);
                    if capture.bytes.len() < limit {
                        let remaining = limit - capture.bytes.len();
                        let take = remaining.min(count);
                        capture.bytes.extend_from_slice(&buffer[..take]);
                        if take < count {
                            capture.exceeded = true;
                        }
                    } else {
                        capture.exceeded = true;
                    }
                }
                Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(_) => break,
            }
        }
        let _ = done_tx.send(());
    });
    BoundedReader {
        state,
        done_rx,
        handle: Some(handle),
    }
}

fn join_bounded(reader: Option<BoundedReader>, grace: Duration) -> (Vec<u8>, bool) {
    let Some(mut reader) = reader else {
        return (Vec::new(), true);
    };
    let mut joined_ok = true;
    match reader.done_rx.recv_timeout(grace) {
        Ok(()) | Err(mpsc::RecvTimeoutError::Disconnected) => {
            if let Some(handle) = reader.handle.take() {
                joined_ok = handle.join().is_ok();
            }
        }
        Err(mpsc::RecvTimeoutError::Timeout) => {
            // Detach the reader thread if an external process still holds the pipe
            // write end; return the bytes captured so far without blocking forever.
            let _ = reader.handle.take();
        }
    }
    if !joined_ok {
        return (Vec::new(), true);
    }
    let capture = lock_mutex(&reader.state);
    (capture.bytes.clone(), capture.exceeded)
}

fn utf8_safe_string(bytes: &[u8]) -> String {
    let mut end = bytes.len();
    if let Err(error) = std::str::from_utf8(bytes) {
        if error.error_len().is_none() {
            end = error.valid_up_to();
        }
    }
    String::from_utf8_lossy(&bytes[..end]).into_owned()
}

fn sanitize_stderr_summary(stderr: &str) -> String {
    let masked = crate::rpc::credential_mask(stderr);
    let cleaned: String = masked
        .chars()
        .map(|character| {
            if character.is_control() || character == '\r' || character == '\n' {
                ' '
            } else {
                character
            }
        })
        .collect();
    let trimmed = cleaned.trim();
    let mut summary = String::new();
    for character in trimmed.chars().take(MAX_STDERR_SUMMARY_CHARS) {
        summary.push(character);
    }
    summary
}

#[cfg(unix)]
const SIGKILL: i32 = 9;

#[cfg(unix)]
extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
}

#[cfg(unix)]
fn kill_process_group(pgid: u32) -> Result<(), String> {
    if pgid <= 1 || pgid > i32::MAX as u32 || pgid == std::process::id() {
        return Err(format!("refusing to signal invalid pgid={pgid}"));
    }
    // SAFETY: pgid is bounded to (1, i32::MAX], differs from this process id,
    // and the extension child was spawned with process_group(0). Therefore
    // kill(-pgid, SIGKILL) targets only the isolated extension process group.
    let result = unsafe { kill(-(pgid as i32), SIGKILL) };
    if result == 0 {
        return Ok(());
    }
    let error = std::io::Error::last_os_error();
    if error.raw_os_error() == Some(3) {
        return Ok(());
    }
    Err(format!("failed to signal extension process group: {error}"))
}

#[cfg(windows)]
fn kill_process_group(pgid: u32) -> Result<(), String> {
    if pgid == 0 || pgid == std::process::id() {
        return Err(format!("refusing to signal invalid pid={pgid}"));
    }
    let pid = pgid.to_string();
    let _ = Command::new("taskkill")
        .args(["/PID", pid.as_str(), "/T", "/F"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
    Ok(())
}

#[cfg(not(any(unix, windows)))]
fn kill_process_group(_pgid: u32) -> Result<(), String> {
    Err("process group kill is unsupported on this platform".to_string())
}

impl ExtManager {
    pub fn new(config_dir: &Path) -> Self {
        Self {
            inner: Arc::new(ExtManagerInner {
                root_dir: config_dir.join(EXTENSIONS_DIR_NAME),
                registry_lock: Mutex::new(()),
                previews: Mutex::new(HashMap::new()),
                active_processes: Mutex::new(HashMap::new()),
                #[cfg(feature = "llm-proxy")]
                taint_hook: Mutex::new(None),
            }),
        }
    }

    #[cfg(feature = "llm-proxy")]
    pub fn set_taint_hook(&self, hook: TaintHook) -> Result<(), ExtError> {
        let mut guard = self
            .inner
            .taint_hook
            .lock()
            .map_err(|_| ExtError::ExecFailed("taint hook lock poisoned".to_string()))?;
        *guard = Some(hook);
        Ok(())
    }

    fn ensure_root(&self) -> Result<(), ExtError> {
        ensure_private_dir(&self.inner.root_dir)
    }

    fn staging_root(&self) -> PathBuf {
        self.inner.root_dir.join("staging")
    }

    fn active_root(&self) -> PathBuf {
        self.inner.root_dir.join("active")
    }

    fn data_root(&self) -> PathBuf {
        self.inner.root_dir.join("data")
    }

    fn lock_path(&self) -> PathBuf {
        self.inner.root_dir.join(REGISTRY_LOCK_FILE_NAME)
    }

    fn check_no_symlink_chain(
        &self,
        area_root: &Path,
        ext_id: &str,
        version: Option<&str>,
    ) -> Result<(), ExtError> {
        ensure_real_directory(&self.inner.root_dir)?;
        ensure_real_directory(area_root)?;
        let ext_dir = area_root.join(ext_id);
        ensure_real_directory(&ext_dir)?;
        if let Some(version) = version {
            ensure_real_directory(&ext_dir.join(version))?;
        }
        Ok(())
    }

    fn load_lock(&self) -> Result<RegistryLock, ExtError> {
        let path = self.lock_path();
        match fs::symlink_metadata(&path) {
            Ok(metadata) => {
                if metadata.file_type().is_symlink() || !metadata.is_file() {
                    return Err(ExtError::Invalid(
                        "registry.lock.json must be a regular file".to_string(),
                    ));
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                return Ok(RegistryLock::default());
            }
            Err(error) => {
                return Err(ExtError::Invalid(format!(
                    "failed to stat registry.lock.json: {error}"
                )));
            }
        }
        let bytes = fs::read(&path)
            .map_err(|error| ExtError::Invalid(format!("failed to read registry.lock.json: {error}")))?;
        let lock: RegistryLock = serde_json::from_slice(&bytes)
            .map_err(|error| ExtError::Invalid(format!("invalid registry.lock.json: {error}")))?;
        if lock.schema != REGISTRY_LOCK_SCHEMA || lock.schema_version != REGISTRY_LOCK_SCHEMA_VERSION {
            return Err(ExtError::Invalid(
                "registry.lock.json schema or schema_version is unsupported".to_string(),
            ));
        }
        for (ext_id, extension) in &lock.extensions {
            validate_ext_id(ext_id)?;
            validate_version(&extension.active_version)?;
            if let Some(previous) = &extension.previous_version {
                validate_version(previous)?;
            }
            for (version, record) in &extension.versions {
                validate_version(version)?;
                if !is_hex_sha256(&record.package_sha256) {
                    return Err(ExtError::Invalid(
                        "registry.lock.json package_sha256 is invalid".to_string(),
                    ));
                }
                validate_relative_package_path(&record.entrypoint)?;
                if ExtEffectTier::parse(&record.effect_tier).is_none() {
                    return Err(ExtError::Invalid(
                        "registry.lock.json effect_tier is invalid".to_string(),
                    ));
                }
                if !(MIN_TIMEOUT_MS..=MAX_TIMEOUT_MS).contains(&record.timeout_ms) {
                    return Err(ExtError::Invalid(
                        "registry.lock.json timeout_ms is out of range".to_string(),
                    ));
                }
                let normalized_capabilities = validate_capabilities(&record.capabilities)?;
                if normalized_capabilities != record.capabilities {
                    return Err(ExtError::Invalid(
                        "registry.lock.json capabilities must be sorted and unique".to_string(),
                    ));
                }
                for (relative, file_sha) in &record.files {
                    validate_relative_package_path(relative)?;
                    if !is_hex_sha256(file_sha) {
                        return Err(ExtError::Invalid(
                            "registry.lock.json file digest is invalid".to_string(),
                        ));
                    }
                }
            }
        }
        Ok(lock)
    }

    fn write_lock(&self, lock: &RegistryLock) -> Result<(), ExtError> {
        self.ensure_root()?;
        let mut bytes = serde_json::to_vec_pretty(lock)
            .map_err(|_| ExtError::Invalid("failed to serialize registry.lock.json".to_string()))?;
        bytes.push(b'\n');
        atomic_write(&self.lock_path(), &bytes, 0o600)
            .map_err(|error| ExtError::Invalid(format!("failed to persist registry.lock.json: {error}")))
    }

    fn active_record(&self, ext_id: &str) -> Result<(String, LockedVersionRecord), ExtError> {
        let lock = self.load_lock()?;
        let extension = lock.extensions.get(ext_id).ok_or_else(|| {
            ExtError::NotFound(format!("extension is not active: {ext_id}"))
        })?;
        let record = extension
            .versions
            .get(&extension.active_version)
            .cloned()
            .ok_or_else(|| {
                ExtError::IntegrityFailed(
                    "registry.lock.json is missing the active version record".to_string(),
                )
            })?;
        Ok((extension.active_version.clone(), record))
    }

    pub fn active_effect_tier(&self, ext_id: &str) -> Result<ExtEffectTier, ExtError> {
        let (_active_version, effect_tier) = self.active_snapshot(ext_id)?;
        Ok(effect_tier)
    }

    pub fn active_snapshot(&self, ext_id: &str) -> Result<(String, ExtEffectTier), ExtError> {
        validate_ext_id(ext_id)?;
        let _registry_guard = lock_mutex(&self.inner.registry_lock);
        let (active_version, record) = self.active_record(ext_id)?;
        let effect_tier = ExtEffectTier::parse(&record.effect_tier).ok_or_else(|| {
            ExtError::IntegrityFailed(
                "registry.lock.json contains an unsupported effect_tier".to_string(),
            )
        })?;
        Ok((active_version, effect_tier))
    }

    pub fn compute_binding_sha256(&self, action: &str, args: &Value) -> Result<String, ExtError> {
        let canonical = match action {
            "ext.stage" => {
                let ext_id = required_ext_id(args)?;
                let version = required_version(args)?;
                let files = parse_stage_files(args)?;
                let file_values: Vec<Value> = files
                    .iter()
                    .map(|file| {
                        json!({
                            "path": file.path,
                            "content": file.content,
                            "executable": file.executable,
                        })
                    })
                    .collect();
                json!({
                    "ext_id": ext_id,
                    "version": version,
                    "files": file_values,
                })
            }
            "ext.promote" => {
                let ext_id = required_ext_id(args)?;
                let version = required_version(args)?;
                let expected_sha256 = required_string(args, "expected_sha256")?;
                if expected_sha256.trim().is_empty() {
                    return Err(ExtError::Invalid(
                        "args.expected_sha256 must not be empty".to_string(),
                    ));
                }
                json!({
                    "ext_id": ext_id,
                    "version": version,
                    "expected_sha256": expected_sha256,
                })
            }
            "ext.rollback" => {
                let ext_id = required_ext_id(args)?;
                json!({ "ext_id": ext_id })
            }
            "ext.invoke" => {
                let ext_id = required_ext_id(args)?;
                let input = parse_invoke_input(args)?;
                let _ = serialize_invoke_input(&input)?;
                let (active_version, _record) = self.active_record(&ext_id)?;
                json!({
                    "ext_id": ext_id,
                    "active_version": active_version,
                    "input": input,
                })
            }
            _ => {
                return Err(ExtError::Invalid(format!(
                    "unsupported preview action: {action}"
                )));
            }
        };
        let bytes = serde_json::to_vec(&canonical)
            .map_err(|_| ExtError::Invalid("failed to canonicalize preview binding".to_string()))?;
        Ok(sha256_hex(&bytes))
    }

    pub fn issue_preview(&self, peer: Option<&str>, args: &Value) -> Result<Value, ExtError> {
        let action = required_string(args, "action")?;
        if !is_preview_action(&action) {
            return Err(ExtError::Invalid(
                "args.action must be ext.stage, ext.promote, ext.rollback, or ext.invoke".to_string(),
            ));
        }
        let args_sha256 = self.compute_binding_sha256(&action, args)?;
        let token_bytes = random_bytes::<32>()
            .map_err(|error| ExtError::ExecFailed(format!("failed to allocate preview token: {error}")))?;
        let token = hex_encode(&token_bytes);
        let now_ms = crate::jobs::now_unix_ms();
        let expires_at_ms = now_ms.saturating_add(PREVIEW_TTL_MS);
        let mut previews = lock_mutex(&self.inner.previews);
        previews.retain(|_, grant| grant.expires_at_ms > now_ms);
        previews.insert(
            token.clone(),
            ExtPreviewGrant {
                peer: peer.map(str::to_string),
                action: action.clone(),
                args_sha256: args_sha256.clone(),
                expires_at_ms,
            },
        );
        Ok(json!({
            "preview_token": token,
            "action": action,
            "args_sha256": args_sha256,
            "expires_at_ms": expires_at_ms,
        }))
    }

    pub fn consume_preview(
        &self,
        peer: Option<&str>,
        action: &str,
        args_sha256: &str,
        token: &str,
    ) -> Result<(), ExtError> {
        let trimmed = token.trim();
        if trimmed.is_empty() {
            return Err(ExtError::PreviewRequired(
                "gated extension requests require a non-empty preview_token".to_string(),
            ));
        }
        let now_ms = crate::jobs::now_unix_ms();
        let mut previews = lock_mutex(&self.inner.previews);
        let Some(grant) = previews.get(trimmed) else {
            return Err(ExtError::PreviewMismatch(
                "preview_token is unknown or already consumed".to_string(),
            ));
        };
        if grant.expires_at_ms <= now_ms {
            previews.remove(trimmed);
            return Err(ExtError::PreviewMismatch(
                "preview_token has expired".to_string(),
            ));
        }
        let grant_peer = grant.peer.clone();
        let grant_action = grant.action.clone();
        let grant_args_sha256 = grant.args_sha256.clone();
        if grant_peer.as_deref() != peer {
            return Err(ExtError::PreviewMismatch(
                "preview_token is bound to a different peer".to_string(),
            ));
        }
        if grant_action != action {
            return Err(ExtError::PreviewMismatch(
                "preview_token is bound to a different action".to_string(),
            ));
        }
        if grant_args_sha256 != args_sha256 {
            return Err(ExtError::PreviewMismatch(
                "preview_token does not match the extension request".to_string(),
            ));
        }
        previews.remove(trimmed);
        Ok(())
    }

    pub fn authorize_preview(
        &self,
        peer: Option<&str>,
        action: &str,
        args: &Value,
        token: Option<&str>,
    ) -> Result<(), ExtError> {
        let trimmed = token.map(str::trim).unwrap_or("");
        if trimmed.is_empty() {
            return Err(ExtError::PreviewRequired(
                "gated extension requests require a non-empty preview_token".to_string(),
            ));
        }
        let args_sha256 = self.compute_binding_sha256(action, args)?;
        self.consume_preview(peer, action, &args_sha256, trimmed)
    }

    pub fn stage(&self, args: &Value) -> Result<Value, ExtError> {
        let ext_id = required_ext_id(args)?;
        let version = required_version(args)?;
        let files = parse_stage_files(args)?;
        self.ensure_root()?;
        let staging_root = self.staging_root();
        ensure_child_private_dir(&self.inner.root_dir, "staging")?;
        ensure_child_private_dir(&staging_root, &ext_id)?;
        let ext_dir = staging_root.join(&ext_id);
        let temp_dir = ext_dir.join(format!(".{version}.tmp.{}", unique_suffix()));
        create_fresh_private_dir(&temp_dir)?;
        for file in &files {
            if let Err(error) = write_stage_file(&temp_dir, file) {
                let _ = fs::remove_dir_all(&temp_dir);
                return Err(error);
            }
        }
        let target_dir = ext_dir.join(&version);
        if let Err(error) = remove_managed_dir_if_exists(&target_dir) {
            let _ = fs::remove_dir_all(&temp_dir);
            return Err(error);
        }
        if let Err(error) = fs::rename(&temp_dir, &target_dir) {
            let _ = fs::remove_dir_all(&temp_dir);
            return Err(ExtError::Invalid(format!(
                "failed to activate staged package directory: {error}"
            )));
        }
        set_mode(&target_dir, 0o700)?;
        Ok(json!({
            "ext_id": ext_id,
            "version": version,
            "staged_files": files.len(),
            "next_step": "ext.verify",
        }))
    }

    pub fn verify(&self, args: &Value) -> Result<Value, ExtError> {
        let ext_id = required_ext_id(args)?;
        let version = required_version(args)?;
        let staging_root = self.staging_root();
        self.check_no_symlink_chain(&staging_root, &ext_id, Some(&version))?;
        let staging_dir = staging_root.join(&ext_id).join(&version);
        let (digest, manifest) = load_verified_package(&staging_dir, &ext_id, &version)?;
        Ok(json!({
            "ext_id": manifest.ext_id,
            "version": manifest.version,
            "package_sha256": digest.package_sha256,
            "file_count": digest.files.len(),
            "files": digest.files,
            "entrypoint": manifest.entrypoint,
            "effect_tier": manifest.effect_tier.as_str(),
            "timeout_ms": manifest.timeout_ms,
            "description": manifest.description,
            "capabilities": manifest.capabilities,
        }))
    }

    pub fn promote(&self, args: &Value) -> Result<Value, ExtError> {
        let ext_id = required_ext_id(args)?;
        let version = required_version(args)?;
        let expected_sha256 = required_string(args, "expected_sha256")?;
        let staging_root = self.staging_root();
        self.check_no_symlink_chain(&staging_root, &ext_id, Some(&version))?;
        let staging_dir = staging_root.join(&ext_id).join(&version);
        let (digest, manifest) = load_verified_package(&staging_dir, &ext_id, &version)?;
        if digest.package_sha256 != expected_sha256 {
            return Err(ExtError::IntegrityFailed(
                "staged package sha256 does not match expected_sha256".to_string(),
            ));
        }
        let _registry_guard = lock_mutex(&self.inner.registry_lock);
        let mut lock = self.load_lock()?;
        self.ensure_root()?;
        let active_root = self.active_root();
        ensure_child_private_dir(&self.inner.root_dir, "active")?;
        ensure_child_private_dir(&active_root, &ext_id)?;
        let active_ext_dir = active_root.join(&ext_id);
        let temp_dir = active_ext_dir.join(format!(".{version}.tmp.{}", unique_suffix()));
        create_fresh_private_dir(&temp_dir)?;
        if let Err(error) =
            copy_stage_files_to_active(&staging_dir, &temp_dir, &digest, &manifest.entrypoint)
        {
            let _ = fs::remove_dir_all(&temp_dir);
            return Err(error);
        }
        let target_dir = active_ext_dir.join(&version);
        let backup_dir = match fs::symlink_metadata(&target_dir) {
            Ok(metadata) => {
                if metadata.file_type().is_symlink() || !metadata.is_dir() {
                    let _ = fs::remove_dir_all(&temp_dir);
                    return Err(ExtError::IntegrityFailed(
                        "active extension target is not a real directory".to_string(),
                    ));
                }
                let backup = active_ext_dir.join(format!(".{version}.bak.{}", unique_suffix()));
                if let Err(error) = fs::rename(&target_dir, &backup) {
                    let _ = fs::remove_dir_all(&temp_dir);
                    return Err(ExtError::Invalid(format!(
                        "failed to move previous active package aside: {error}"
                    )));
                }
                Some(backup)
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
            Err(error) => {
                let _ = fs::remove_dir_all(&temp_dir);
                return Err(ExtError::Invalid(format!(
                    "failed to stat active extension target: {error}"
                )));
            }
        };
        if let Err(error) = fs::rename(&temp_dir, &target_dir) {
            let _ = fs::remove_dir_all(&temp_dir);
            if let Some(backup) = backup_dir.as_ref() {
                let _ = fs::rename(backup, &target_dir);
            }
            return Err(ExtError::Invalid(format!(
                "failed to install active extension package: {error}"
            )));
        }
        if let Err(error) = set_mode(&target_dir, 0o700) {
            let _ = fs::remove_dir_all(&target_dir);
            if let Some(backup) = backup_dir.as_ref() {
                let _ = fs::rename(backup, &target_dir);
            }
            return Err(error);
        }
        let active_digest_ok = match compute_package_digest(&target_dir) {
            Ok(active_digest) => {
                active_digest.package_sha256 == expected_sha256
                    && active_digest.files == digest.files
            }
            Err(_) => false,
        };
        if !active_digest_ok {
            let _ = fs::remove_dir_all(&target_dir);
            if let Some(backup) = backup_dir.as_ref() {
                let _ = fs::rename(backup, &target_dir);
            }
            return Err(ExtError::IntegrityFailed(
                "active package sha256 verification failed after copy".to_string(),
            ));
        }
        let record = LockedVersionRecord {
            package_sha256: digest.package_sha256.clone(),
            files: digest.files.clone(),
            entrypoint: manifest.entrypoint.clone(),
            effect_tier: manifest.effect_tier.as_str().to_string(),
            timeout_ms: manifest.timeout_ms,
            description: manifest.description.clone(),
            capabilities: manifest.capabilities.clone(),
            promoted_at_ms: crate::jobs::now_unix_ms(),
        };
        {
            let extension = lock
                .extensions
                .entry(ext_id.clone())
                .or_insert_with(|| LockedExtension {
                    active_version: String::new(),
                    previous_version: None,
                    versions: BTreeMap::new(),
                });
            let previous_version = if extension.active_version.is_empty() {
                extension.previous_version.clone()
            } else if extension.active_version != version {
                Some(extension.active_version.clone())
            } else {
                extension.previous_version.clone()
            };
            extension.active_version = version.clone();
            extension.previous_version = previous_version;
            extension.versions.insert(version.clone(), record);
        }
        if let Err(error) = self.write_lock(&lock) {
            let _ = fs::remove_dir_all(&target_dir);
            if let Some(backup) = backup_dir.as_ref() {
                let _ = fs::rename(backup, &target_dir);
            }
            return Err(error);
        }
        if let Some(backup) = backup_dir {
            let _ = fs::remove_dir_all(&backup);
        }
        let previous_version = lock
            .extensions
            .get(&ext_id)
            .and_then(|extension| extension.previous_version.clone());
        Ok(json!({
            "ext_id": ext_id,
            "version": version,
            "active_version": version,
            "previous_version": previous_version,
            "package_sha256": digest.package_sha256,
            "effect_tier": manifest.effect_tier.as_str(),
            "timeout_ms": manifest.timeout_ms,
            "description": manifest.description,
            "capabilities": manifest.capabilities,
        }))
    }

    pub fn rollback(&self, args: &Value) -> Result<Value, ExtError> {
        let ext_id = required_ext_id(args)?;
        let _registry_guard = lock_mutex(&self.inner.registry_lock);
        let mut lock = self.load_lock()?;
        let extension = lock.extensions.get(&ext_id).ok_or_else(|| {
            ExtError::NotFound(format!("extension is not active: {ext_id}"))
        })?;
        let previous_version = extension.previous_version.clone().ok_or_else(|| {
            ExtError::Invalid("extension has no previous version to roll back to".to_string())
        })?;
        let record = extension.versions.get(&previous_version).cloned().ok_or_else(|| {
            ExtError::IntegrityFailed(
                "registry.lock.json is missing the previous version record".to_string(),
            )
        })?;
        let active_root = self.active_root();
        if self
            .check_no_symlink_chain(&active_root, &ext_id, Some(&previous_version))
            .is_err()
        {
            return Err(ExtError::IntegrityFailed(
                "previous active package path is missing or contains a symlink".to_string(),
            ));
        }
        let previous_dir = active_root.join(&ext_id).join(&previous_version);
        let digest = compute_package_digest(&previous_dir).map_err(|_| {
            ExtError::IntegrityFailed(
                "previous active package is missing or failed integrity scan".to_string(),
            )
        })?;
        if digest.package_sha256 != record.package_sha256 || digest.files != record.files {
            return Err(ExtError::IntegrityFailed(
                "previous active package digest does not match registry.lock.json".to_string(),
            ));
        }
        let old_active = extension.active_version.clone();
        let extension = lock
            .extensions
            .get_mut(&ext_id)
            .ok_or_else(|| ExtError::NotFound(format!("extension is not active: {ext_id}")))?;
        extension.active_version = previous_version.clone();
        extension.previous_version = Some(old_active.clone());
        self.write_lock(&lock)?;
        Ok(json!({
            "ext_id": ext_id,
            "active_version": previous_version,
            "previous_version": old_active,
            "package_sha256": digest.package_sha256,
        }))
    }

    pub fn list_entries(&self) -> Result<Vec<Value>, ExtError> {
        let lock = self.load_lock()?;
        let mut entries = Vec::new();
        for (ext_id, extension) in &lock.extensions {
            let record = extension
                .versions
                .get(&extension.active_version)
                .ok_or_else(|| {
                    ExtError::IntegrityFailed(
                        "registry.lock.json is missing an active version record".to_string(),
                    )
                })?;
            let prefix: String = record.package_sha256.chars().take(12).collect();
            entries.push(json!({
                "ext_id": ext_id,
                "active_version": extension.active_version,
                "previous_version": extension.previous_version,
                "effect_tier": record.effect_tier,
                "timeout_ms": record.timeout_ms,
                "package_sha256_prefix": prefix,
                "description": record.description,
                "capabilities": record.capabilities,
            }));
        }
        Ok(entries)
    }

    pub fn manifest_entries(&self) -> Vec<Value> {
        match self.list_entries() {
            Ok(entries) => entries,
            Err(_) => Vec::new(),
        }
    }

    pub fn invoke(&self, args: &Value) -> Result<Value, ExtError> {
        self.invoke_inner(args, None, None)
    }

    #[cfg(feature = "llm-proxy")]
    pub fn invoke_for_session(
        &self,
        args: &Value,
        session_id: Option<&str>,
    ) -> Result<Value, ExtError> {
        self.invoke_inner(args, None, session_id)
    }

    pub fn invoke_with_expected(
        &self,
        args: &Value,
        expected_active_version: &str,
        expected_effect_tier: ExtEffectTier,
    ) -> Result<Value, ExtError> {
        self.invoke_inner(
            args,
            Some((expected_active_version, expected_effect_tier)),
            None,
        )
    }

    fn invoke_inner(
        &self,
        args: &Value,
        expected: Option<(&str, ExtEffectTier)>,
        _session_id: Option<&str>,
    ) -> Result<Value, ExtError> {
        let ext_id = required_ext_id(args)?;
        let input = parse_invoke_input(args)?;
        let input_bytes = serialize_invoke_input(&input)?;
        let registry_guard = lock_mutex(&self.inner.registry_lock);
        let (active_version, record) = self.active_record(&ext_id)?;
        let actual_effect_tier = ExtEffectTier::parse(&record.effect_tier).ok_or_else(|| {
            ExtError::IntegrityFailed(
                "registry.lock.json contains an unsupported effect_tier".to_string(),
            )
        })?;
        let active_root = self.active_root();
        if self
            .check_no_symlink_chain(&active_root, &ext_id, Some(&active_version))
            .is_err()
        {
            return Err(ExtError::IntegrityFailed(
                "active extension path is missing or contains a symlink".to_string(),
            ));
        }
        let active_dir = active_root.join(&ext_id).join(&active_version);
        let digest = compute_package_digest(&active_dir).map_err(|_| {
            ExtError::IntegrityFailed(
                "active extension package is missing or failed integrity scan".to_string(),
            )
        })?;
        if digest.package_sha256 != record.package_sha256 || digest.files != record.files {
            return Err(ExtError::IntegrityFailed(
                "active extension package does not match registry.lock.json".to_string(),
            ));
        }
        let active_manifest_bytes = fs::read(active_dir.join("extension.json")).map_err(|_| {
            ExtError::IntegrityFailed("active extension.json is missing or unreadable".to_string())
        })?;
        let active_manifest: ManifestRaw = serde_json::from_slice(&active_manifest_bytes).map_err(|_| {
            ExtError::IntegrityFailed("active extension.json is invalid".to_string())
        })?;
        let active_capabilities = validate_capabilities(&active_manifest.capabilities).map_err(|_| {
            ExtError::IntegrityFailed("active extension capabilities are invalid".to_string())
        })?;
        if active_capabilities != record.capabilities {
            return Err(ExtError::IntegrityFailed(
                "active extension capabilities do not match registry.lock.json".to_string(),
            ));
        }
        validate_relative_package_path(&record.entrypoint).map_err(|_| {
            ExtError::IntegrityFailed("registry.lock.json entrypoint is invalid".to_string())
        })?;
        if !digest.files.contains_key(&record.entrypoint) {
            return Err(ExtError::IntegrityFailed(
                "locked entrypoint is missing from the active package".to_string(),
            ));
        }
        if let Some((expected_active_version, expected_effect_tier)) = expected {
            if active_version != expected_active_version
                || actual_effect_tier != expected_effect_tier
            {
                return Err(ExtError::IntegrityFailed(format!(
                    "extension {ext_id} active version or effect_tier changed after pre-check (expected {expected_active_version}/{}, found {active_version}/{})",
                    expected_effect_tier.as_str(),
                    actual_effect_tier.as_str()
                )));
            }
        }
        drop(registry_guard);
        self.ensure_root()?;
        let data_root = self.data_root();
        ensure_child_private_dir(&self.inner.root_dir, "data")?;
        ensure_child_private_dir(&data_root, &ext_id)?;
        let data_dir = data_root.join(&ext_id);
        let canonical_active = fs::canonicalize(&active_dir).map_err(|_| {
            ExtError::IntegrityFailed("failed to resolve active extension directory".to_string())
        })?;
        let abs_entrypoint = canonical_active.join(&record.entrypoint);
        match fs::symlink_metadata(&abs_entrypoint) {
            Ok(metadata) if metadata.is_file() && !metadata.file_type().is_symlink() => {}
            _ => {
                return Err(ExtError::IntegrityFailed(
                    "active entrypoint is missing or not a regular file".to_string(),
                ));
            }
        }
        let timeout_ms = record.timeout_ms.clamp(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS);
        #[cfg(windows)]
        let mut command = {
            let is_python = abs_entrypoint
                .extension()
                .and_then(|ext| ext.to_str())
                .is_some_and(|ext| ext.eq_ignore_ascii_case("py"));
            if is_python {
                let mut cmd = Command::new("python");
                cmd.arg(&abs_entrypoint);
                cmd
            } else {
                Command::new(&abs_entrypoint)
            }
        };
        #[cfg(not(windows))]
        let mut command = Command::new(&abs_entrypoint);
        command.current_dir(&data_dir);
        command.env_clear();
        #[cfg(unix)]
        {
            command.env("PATH", "/usr/bin:/bin");
            command.env("LC_ALL", "C.UTF-8");
        }
        #[cfg(windows)]
        {
            command.env("PYTHONUTF8", "1");
            command.env("PYTHONIOENCODING", "utf-8");
            for &key in &["SYSTEMROOT", "WINDIR", "TEMP", "TMP", "PATHEXT", "PATH"] {
                if let Some(value) = std::env::var_os(key) {
                    if !value.is_empty() {
                        command.env(key, value);
                    }
                }
            }
        }
        command.env("ABEL_EXT_ID", &ext_id);
        command.env("ABEL_EXT_VERSION", &active_version);
        command.env("ABEL_EXT_DATA_DIR", &data_dir);
        if record
            .capabilities
            .iter()
            .any(|capability| capability == EXT_CAPABILITY_DESKTOP_READ)
        {
            for &key in DESKTOP_READ_ENV_ALLOWLIST {
                if let Some(value) = std::env::var_os(key) {
                    if !value.is_empty() {
                        command.env(key, value);
                    }
                }
            }
        }
        command.stdin(Stdio::piped());
        command.stdout(Stdio::piped());
        command.stderr(Stdio::piped());
        #[cfg(unix)]
        {
            use std::os::unix::process::CommandExt;
            command.process_group(0);
        }
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
            command.creation_flags(CREATE_NEW_PROCESS_GROUP);
        }
        let mut active_table = lock_mutex(&self.inner.active_processes);
        let mut child = match command.spawn() {
            Ok(child) => child,
            Err(error) => {
                return Err(ExtError::ExecFailed(format!(
                    "failed to spawn extension entrypoint: {error}"
                )));
            }
        };
        let pid = child.id();
        let estop_flag = Arc::new(AtomicBool::new(false));
        active_table.insert(
            pid,
            ActiveProcess {
                pgid: pid,
                estop: estop_flag.clone(),
            },
        );
        drop(active_table);
        let active_guard = ActiveProcessGuard {
            inner: self.inner.clone(),
            pid,
        };
        let stdin_handle = child.stdin.take().map(|mut stdin| {
            let mut payload = input_bytes;
            payload.push(b'\n');
            thread::spawn(move || {
                let _ = stdin.write_all(&payload);
                let _ = stdin.flush();
            })
        });
        let stdout_reader = child
            .stdout
            .take()
            .map(|stdout| spawn_bounded_reader(stdout, MAX_STDOUT_BYTES));
        let stderr_reader = child
            .stderr
            .take()
            .map(|stderr| spawn_bounded_reader(stderr, MAX_STDERR_BYTES));
        let reader_grace = Duration::from_millis(READER_DRAIN_GRACE_MS);
        let deadline = Instant::now() + Duration::from_millis(timeout_ms);
        let mut exit_status = None;
        let mut failure_reason = None;
        loop {
            if estop_flag.load(Ordering::SeqCst) {
                failure_reason = Some("estopped");
                break;
            }
            match child.try_wait() {
                Ok(Some(status)) => {
                    exit_status = Some(status);
                    break;
                }
                Ok(None) => {}
                Err(_) => {
                    failure_reason = Some("wait_failed");
                    break;
                }
            }
            if Instant::now() >= deadline {
                failure_reason = Some("timed_out");
                break;
            }
            thread::sleep(Duration::from_millis(POLL_INTERVAL_MS));
        }
        if let Some(reason) = failure_reason {
            if kill_process_group(pid).is_err() {
                let _ = child.kill();
            }
            let _ = child.wait();
            drop(active_guard);
            if let Some(handle) = stdin_handle {
                let _ = handle.join();
            }
            let _ = join_bounded(stdout_reader, reader_grace);
            let _ = join_bounded(stderr_reader, reader_grace);
            let message = match reason {
                "timed_out" => format!("extension execution timed out after {timeout_ms}ms"),
                "estopped" => "extension execution stopped by ESTOP".to_string(),
                _ => "failed to wait for extension process".to_string(),
            };
            return Err(ExtError::ExecFailed(message));
        }
        // The main extension process has exited and been reaped. Clean up any
        // undocumented grandchildren that remained in the same process group
        // and may still hold stdout/stderr pipes open.
        let _ = kill_process_group(pid);
        drop(active_guard);
        if let Some(handle) = stdin_handle {
            let _ = handle.join();
        }
        let status = match exit_status {
            Some(status) => status,
            None => {
                let _ = join_bounded(stdout_reader, reader_grace);
                let _ = join_bounded(stderr_reader, reader_grace);
                return Err(ExtError::ExecFailed(
                    "extension exit status is unavailable".to_string(),
                ));
            }
        };
        let (stdout_bytes, stdout_exceeded) = join_bounded(stdout_reader, reader_grace);
        let (stderr_bytes, stderr_truncated) = join_bounded(stderr_reader, reader_grace);
        let stderr_text = utf8_safe_string(&stderr_bytes);
        let stderr_summary = sanitize_stderr_summary(&stderr_text);
        if stdout_exceeded {
            return Err(ExtError::ExecFailed(format!(
                "extension stdout exceeded {MAX_STDOUT_BYTES} bytes"
            )));
        }
        let exit_code = status.code().unwrap_or(-1);
        if exit_code != 0 {
            return Err(ExtError::ExecFailed(format!(
                "extension exited with code {exit_code}; stderr: {stderr_summary}"
            )));
        }
        let stdout_text = match std::str::from_utf8(&stdout_bytes) {
            Ok(text) => text,
            Err(_) => {
                return Err(ExtError::ExecFailed(format!(
                    "extension stdout is not valid UTF-8; stderr: {stderr_summary}"
                )));
            }
        };
        let output: Value = match serde_json::from_str(stdout_text) {
            Ok(value) => value,
            Err(_) => {
                return Err(ExtError::ExecFailed(format!(
                    "extension stdout is not valid JSON; stderr: {stderr_summary}"
                )));
            }
        };
        if !output.is_object() {
            return Err(ExtError::ExecFailed(format!(
                "extension stdout must be a JSON object; stderr: {stderr_summary}"
            )));
        }
        #[cfg(feature = "llm-proxy")]
        if output
            .get("contains_local_only")
            .and_then(Value::as_bool)
            == Some(true)
        {
            let chunks: Vec<(String, String)> = output
                .get("local_only_taint_chunks")
                .and_then(Value::as_array)
                .map(|items| {
                    items
                        .iter()
                        .filter_map(|item| {
                            let doc_hash = item.get("doc_hash").and_then(Value::as_str)?;
                            let text = item.get("text").and_then(Value::as_str).unwrap_or("");
                            Some((doc_hash.to_string(), text.to_string()))
                        })
                        .collect()
                })
                .unwrap_or_default();
            let hook_opt = self
                .inner
                .taint_hook
                .lock()
                .map_err(|_| {
                    ExtError::ExecFailed("taint hook lock poisoned (fail-closed)".to_string())
                })?
                .clone();
            if let Some(hook) = hook_opt {
                let event = LocalOnlyTaintEvent {
                    session_id: _session_id.map(str::to_string),
                    ext_id: ext_id.clone(),
                    chunks,
                };
                hook(&event).map_err(|err| {
                    ExtError::ExecFailed(format!("taint latch hook failed (fail-closed): {err}"))
                })?;
            }
        }
        Ok(json!({
            "ok": true,
            "ext_id": ext_id,
            "version": active_version,
            "output": output,
            "stderr_truncated": stderr_truncated,
            "exit_code": exit_code,
        }))
    }

    pub fn kill_all_for_estop(&self) -> usize {
        let targets: Vec<(u32, Arc<AtomicBool>)> = {
            let table = lock_mutex(&self.inner.active_processes);
            table
                .values()
                .map(|process| (process.pgid, process.estop.clone()))
                .collect()
        };
        if targets.is_empty() {
            return 0;
        }
        for (pgid, flag) in &targets {
            flag.store(true, Ordering::SeqCst);
            let _ = kill_process_group(*pgid);
        }
        targets.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rpc::{
        HostService, RpcRequest, RpcResponse, ERR_EXT_EXEC_FAILED, ERR_EXT_INTEGRITY_FAILED,
        ERR_EXT_INVALID, ERR_PREVIEW_MISMATCH, ERR_PREVIEW_TOKEN_REQUIRED, PROTOCOL_VERSION,
    };

    struct TempDir {
        path: PathBuf,
    }

    impl TempDir {
        fn new(tag: &str) -> Self {
            let path = std::env::temp_dir().join(format!(
                "abel-ext-test-{tag}-{}",
                unique_suffix()
            ));
            fs::create_dir_all(&path).expect("create test temp dir");
            Self { path }
        }

        fn path(&self) -> &Path {
            &self.path
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.path);
        }
    }

    fn manifest_json(
        ext_id: &str,
        version: &str,
        effect_tier: &str,
        timeout_ms: Option<u64>,
    ) -> String {
        let mut value = json!({
            "schema_version": 1,
            "ext_id": ext_id,
            "version": version,
            "entrypoint": "run.sh",
            "effect_tier": effect_tier,
        });
        if let Some(timeout_ms) = timeout_ms {
            value["timeout_ms"] = json!(timeout_ms);
        }
        value.to_string()
    }

    fn stage_files(
        ext_id: &str,
        version: &str,
        effect_tier: &str,
        timeout_ms: Option<u64>,
        script: &str,
    ) -> Value {
        json!([
            {
                "path": "extension.json",
                "content": manifest_json(ext_id, version, effect_tier, timeout_ms),
                "executable": false,
            },
            {
                "path": "run.sh",
                "content": script,
                "executable": true,
            },
        ])
    }

    fn manifest_json_with_capabilities(
        ext_id: &str,
        version: &str,
        effect_tier: &str,
        timeout_ms: Option<u64>,
        capabilities: &[&str],
    ) -> String {
        let mut value = json!({
            "schema_version": 1,
            "ext_id": ext_id,
            "version": version,
            "entrypoint": "run.sh",
            "effect_tier": effect_tier,
            "capabilities": capabilities,
        });
        if let Some(timeout_ms) = timeout_ms {
            value["timeout_ms"] = json!(timeout_ms);
        }
        value.to_string()
    }

    fn stage_files_with_capabilities(
        ext_id: &str,
        version: &str,
        effect_tier: &str,
        timeout_ms: Option<u64>,
        capabilities: &[&str],
        script: &str,
    ) -> Value {
        json!([
            {
                "path": "extension.json",
                "content": manifest_json_with_capabilities(
                    ext_id,
                    version,
                    effect_tier,
                    timeout_ms,
                    capabilities,
                ),
                "executable": false,
            },
            {
                "path": "run.sh",
                "content": script,
                "executable": true,
            },
        ])
    }

    fn stage_args(ext_id: &str, version: &str, files: Value) -> Value {
        json!({
            "ext_id": ext_id,
            "version": version,
            "files": files,
        })
    }

    async fn rpc_call(
        service: &Arc<HostService>,
        peer: Option<&str>,
        tier: &str,
        tool_id: &str,
        args: Value,
        preview_token: Option<&str>,
    ) -> RpcResponse {
        let request = RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: format!("req-{}", unique_suffix()),
            effect_tier: tier.to_string(),
            tool_id: tool_id.to_string(),
            args,
            deadline_ms: 5_000,
            preview_token: preview_token.map(str::to_string),
        };
        service.execute_rpc_for_peer(peer, &request).await
    }

    async fn preview_via_rpc(
        service: &Arc<HostService>,
        peer: Option<&str>,
        action: &str,
        mut args: Value,
    ) -> String {
        args.as_object_mut()
            .expect("preview args object")
            .insert("action".to_string(), json!(action));
        let response = rpc_call(service, peer, "dry_run", "ext.preview", args, None).await;
        assert!(
            response.ok,
            "ext.preview failed: code={:?} message={:?}",
            response.error_code, response.message
        );
        response.payload["preview_token"]
            .as_str()
            .expect("preview_token string")
            .to_string()
    }

    async fn activate_extension(
        service: &Arc<HostService>,
        ext_id: &str,
        version: &str,
        files: Value,
    ) -> String {
        let args = stage_args(ext_id, version, files);
        let token = preview_via_rpc(service, None, "ext.stage", args.clone()).await;
        let staged = rpc_call(
            service,
            None,
            "gated",
            "ext.stage",
            args,
            Some(&token),
        )
        .await;
        assert!(
            staged.ok,
            "ext.stage failed: code={:?} message={:?}",
            staged.error_code, staged.message
        );
        let verify = rpc_call(
            service,
            None,
            "read_only",
            "ext.verify",
            json!({ "ext_id": ext_id, "version": version }),
            None,
        )
        .await;
        assert!(
            verify.ok,
            "ext.verify failed: code={:?} message={:?}",
            verify.error_code, verify.message
        );
        let package_sha256 = verify.payload["package_sha256"]
            .as_str()
            .expect("package_sha256 string")
            .to_string();
        assert_eq!(package_sha256.len(), 64);
        assert!(package_sha256.bytes().all(|byte| byte.is_ascii_hexdigit()));
        let promote_args = json!({
            "ext_id": ext_id,
            "version": version,
            "expected_sha256": package_sha256,
        });
        let token = preview_via_rpc(service, None, "ext.promote", promote_args.clone()).await;
        let promoted = rpc_call(
            service,
            None,
            "gated",
            "ext.promote",
            promote_args,
            Some(&token),
        )
        .await;
        assert!(
            promoted.ok,
            "ext.promote failed: code={:?} message={:?}",
            promoted.error_code, promoted.message
        );
        package_sha256
    }

    fn read_pids(path: &Path) -> Vec<u32> {
        fs::read_to_string(path)
            .unwrap_or_default()
            .lines()
            .filter_map(|line| line.trim().parse::<u32>().ok())
            .collect()
    }

    async fn wait_for_pids_file(path: &Path, expected: usize) -> Vec<u32> {
        for _ in 0..200 {
            let pids = read_pids(path);
            if pids.len() >= expected {
                return pids;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        panic!("timed out waiting for pid file {}", path.display());
    }

    async fn wait_pids_gone(pids: &[u32]) {
        for _ in 0..200 {
            if pids
                .iter()
                .all(|pid| !Path::new(&format!("/proc/{pid}")).exists())
            {
                return;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        let remaining: Vec<u32> = pids
            .iter()
            .copied()
            .filter(|pid| Path::new(&format!("/proc/{pid}")).exists())
            .collect();
        assert!(
            remaining.is_empty(),
            "extension process group members still alive: {remaining:?}"
        );
    }

    #[test]
    fn ext_stage_verify_rejects_traversal_symlink_and_oversize() {
        let dir = TempDir::new("t1");
        let manager = ExtManager::new(dir.path());
        let script = "#!/bin/sh\nprintf '{\"ok\":true}\\n'\n";
        let ext_id = "stage-ext";
        let version = "1.0.0";
        let args = stage_args(
            ext_id,
            version,
            stage_files(ext_id, version, "read_only", None, script),
        );
        let staged = manager.stage(&args).expect("stage valid package");
        assert_eq!(staged["staged_files"], json!(2));
        let first = manager.verify(&args).expect("verify valid package");
        let second = manager.verify(&args).expect("verify valid package again");
        let package_sha256 = first["package_sha256"]
            .as_str()
            .expect("package sha256");
        assert_eq!(package_sha256.len(), 64);
        assert!(package_sha256.bytes().all(|byte| byte.is_ascii_hexdigit()));
        assert_eq!(first["package_sha256"], second["package_sha256"]);
        assert_eq!(first["effect_tier"], "read_only");
        assert_eq!(first["timeout_ms"], json!(DEFAULT_TIMEOUT_MS));
        assert_eq!(first["file_count"], json!(2));
        assert_eq!(
            first["files"]["run.sh"].as_str().map(str::len),
            Some(64)
        );

        let base_manifest = manifest_json("bad-ext", version, "read_only", None);
        for path in ["../escape", "/etc/passwd", "a/../../escape"] {
            let bad_args = json!({
                "ext_id": "bad-ext",
                "version": version,
                "files": [
                    { "path": "extension.json", "content": base_manifest },
                    { "path": path, "content": "x" },
                ],
            });
            let error = manager.stage(&bad_args).expect_err("traversal path must be rejected");
            assert!(matches!(error, ExtError::Invalid(_)), "{path}: {error:?}");
        }
        let duplicate_args = json!({
            "ext_id": "bad-ext",
            "version": version,
            "files": [
                { "path": "extension.json", "content": base_manifest },
                { "path": "run.sh", "content": "one" },
                { "path": "run.sh", "content": "two" },
            ],
        });
        assert!(matches!(
            manager.stage(&duplicate_args),
            Err(ExtError::Invalid(_))
        ));
        let oversize_content = "a".repeat(MAX_STAGE_BYTES + 1);
        let oversize_args = json!({
            "ext_id": "bad-ext",
            "version": version,
            "files": [
                { "path": "extension.json", "content": base_manifest },
                { "path": "big.txt", "content": oversize_content },
            ],
        });
        assert!(matches!(
            manager.stage(&oversize_args),
            Err(ExtError::Invalid(_))
        ));

        let missing_id = "missing-ext";
        let missing_args = stage_args(
            missing_id,
            version,
            json!([{ "path": "run.sh", "content": script }]),
        );
        assert!(manager.stage(&missing_args).is_ok());
        assert!(matches!(
            manager.verify(&missing_args),
            Err(ExtError::Invalid(_))
        ));

        let mismatch_id = "mismatch-ext";
        let mismatch_manifest = manifest_json("other-ext", version, "read_only", None);
        let mismatch_args = stage_args(
            mismatch_id,
            version,
            json!([
                { "path": "extension.json", "content": mismatch_manifest },
                { "path": "run.sh", "content": script },
            ]),
        );
        assert!(manager.stage(&mismatch_args).is_ok());
        assert!(matches!(
            manager.verify(&mismatch_args),
            Err(ExtError::Invalid(_))
        ));

        #[cfg(unix)]
        {
            let symlink_id = "symlink-ext";
            let symlink_args = stage_args(
                symlink_id,
                version,
                stage_files(symlink_id, version, "read_only", None, script),
            );
            assert!(manager.stage(&symlink_args).is_ok());
            let link_path = dir
                .path()
                .join("extensions/staging")
                .join(symlink_id)
                .join(version)
                .join("evil-link");
            std::os::unix::fs::symlink("/etc/hostname", &link_path).expect("create symlink");
            let error = manager
                .verify(&symlink_args)
                .expect_err("symlink inside staging must be rejected");
            assert!(matches!(error, ExtError::Invalid(_)), "{error:?}");
        }
    }

    #[tokio::test]
    async fn ext_promote_invoke_and_env_isolation() {
        let dir = TempDir::new("t2");
        let service = HostService::new(dir.path().to_path_buf(), "a".repeat(64));
        let script = "#!/bin/sh\ncat >/dev/null\nprintf '{\"ext_id\":\"%s\",\"version\":\"%s\",\"data_dir\":\"%s\",\"parent_secret\":\"%s\",\"path\":\"%s\",\"lc_all\":\"%s\"}\\n' \"$ABEL_EXT_ID\" \"$ABEL_EXT_VERSION\" \"$ABEL_EXT_DATA_DIR\" \"$ABEL_TEST_PARENT_SECRET\" \"$PATH\" \"$LC_ALL\"\n";
        activate_extension(
            &service,
            "ro-ext",
            "1.0.0",
            stage_files("ro-ext", "1.0.0", "read_only", None, script),
        )
        .await;

        let env_guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let previous_secret = std::env::var_os("ABEL_TEST_PARENT_SECRET");
        std::env::set_var("ABEL_TEST_PARENT_SECRET", "parent-sensitive-value");
        let invoked = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "ro-ext", "input": { "ping": 1 } }),
            None,
        )
        .await;
        match previous_secret {
            Some(value) => std::env::set_var("ABEL_TEST_PARENT_SECRET", value),
            None => std::env::remove_var("ABEL_TEST_PARENT_SECRET"),
        }
        drop(env_guard);
        assert!(
            invoked.ok,
            "read_only ext.invoke without token failed: code={:?} message={:?}",
            invoked.error_code, invoked.message
        );
        assert_eq!(invoked.payload["ok"], true);
        assert_eq!(invoked.payload["exit_code"], json!(0));
        assert_eq!(invoked.payload["stderr_truncated"], false);
        let output = &invoked.payload["output"];
        assert_eq!(output["ext_id"], "ro-ext");
        assert_eq!(output["version"], "1.0.0");
        assert_eq!(output["parent_secret"], "");
        assert_eq!(output["path"], "/usr/bin:/bin");
        assert_eq!(output["lc_all"], "C.UTF-8");
        assert_eq!(
            output["data_dir"]
                .as_str()
                .map(|value| value.ends_with("extensions/data/ro-ext")),
            Some(true),
            "{output}"
        );

        let manifest = rpc_call(
            &service,
            None,
            "read_only",
            "host.manifest",
            json!({}),
            None,
        )
        .await;
        assert!(manifest.ok, "{manifest:?}");
        assert_eq!(
            manifest.payload["security_invariants"]["extensions_sha256_locked"],
            true
        );
        assert_eq!(
            manifest.payload["security_invariants"]["two_tier_argv_policy"],
            true
        );
        assert_eq!(
            manifest.payload["security_invariants"]["fail_closed_approval"],
            true
        );
        assert_eq!(
            manifest.payload["security_invariants"]["hard_clamps_enforced"],
            true
        );
        let rpcs = manifest.payload["rpcs"]
            .as_array()
            .expect("manifest rpcs array");
        for tool in [
            "ext.preview",
            "ext.list",
            "ext.verify",
            "ext.stage",
            "ext.promote",
            "ext.rollback",
            "ext.invoke",
        ] {
            assert!(
                rpcs.iter().any(|entry| entry["tool_id"] == tool),
                "manifest missing {tool}: {manifest:?}"
            );
        }
        let extensions = manifest.payload["extensions"]
            .as_array()
            .expect("manifest extensions array");
        assert!(
            extensions.iter().any(|entry| {
                entry["ext_id"] == "ro-ext"
                    && entry["active_version"] == "1.0.0"
                    && entry["effect_tier"] == "read_only"
                    && entry["package_sha256_prefix"]
                        .as_str()
                        .map(|prefix| prefix.len() == 12)
                        .unwrap_or(false)
            }),
            "manifest missing ro-ext: {manifest:?}"
        );

        let gated_script = "#!/bin/sh\ncat >/dev/null\nprintf '{\"gated\":true}\\n'\n";
        activate_extension(
            &service,
            "gate-ext",
            "1.0.0",
            stage_files("gate-ext", "1.0.0", "gated", None, gated_script),
        )
        .await;
        let denied = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "gate-ext", "input": {} }),
            None,
        )
        .await;
        assert!(!denied.ok);
        assert_eq!(
            denied.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );
        let invoke_args = json!({ "ext_id": "gate-ext", "input": { "n": 1 } });
        let token = preview_via_rpc(&service, None, "ext.invoke", invoke_args.clone()).await;
        let allowed = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            invoke_args.clone(),
            Some(&token),
        )
        .await;
        assert!(
            allowed.ok,
            "gated ext.invoke with token failed: code={:?} message={:?}",
            allowed.error_code, allowed.message
        );
        assert_eq!(allowed.payload["output"]["gated"], true);
        let replayed = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            invoke_args,
            Some(&token),
        )
        .await;
        assert!(!replayed.ok);
        assert_eq!(replayed.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));
    }

    #[tokio::test]
    async fn ext_invoke_detects_toctou_tampering_and_refuses_exec() {
        let dir = TempDir::new("t3");
        let service = HostService::new(dir.path().to_path_buf(), "a".repeat(64));
        let script = "#!/bin/sh\ncat >/dev/null\ntouch \"$ABEL_EXT_DATA_DIR/sentinel\"\nprintf '{\"ok\":true}\\n'\n";
        activate_extension(
            &service,
            "tamper-ext",
            "1.0.0",
            stage_files("tamper-ext", "1.0.0", "read_only", None, script),
        )
        .await;
        let active_script = dir
            .path()
            .join("extensions/active/tamper-ext/1.0.0/run.sh");
        let sentinel = dir
            .path()
            .join("extensions/data/tamper-ext/sentinel");

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut permissions = fs::metadata(&active_script)
                .expect("active script metadata")
                .permissions();
            permissions.set_mode(0o700);
            fs::set_permissions(&active_script, permissions).expect("make active script writable");
        }
        let mut tampered = fs::read_to_string(&active_script).expect("read active script");
        tampered.push_str("# tampered-by-test\n");
        fs::write(&active_script, tampered).expect("tamper active script");
        let response = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "tamper-ext", "input": {} }),
            None,
        )
        .await;
        assert!(!response.ok);
        assert_eq!(
            response.error_code.as_deref(),
            Some(ERR_EXT_INTEGRITY_FAILED)
        );
        assert!(!sentinel.exists(), "tampered script must not execute");

        fs::write(&active_script, script).expect("restore active script");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut permissions = fs::metadata(&active_script)
                .expect("active script metadata")
                .permissions();
            permissions.set_mode(0o500);
            fs::set_permissions(&active_script, permissions).expect("restore entrypoint mode");
        }
        let extra_file = dir
            .path()
            .join("extensions/active/tamper-ext/1.0.0/unregistered.txt");
        fs::write(&extra_file, b"unexpected").expect("add unregistered file");
        let response_extra = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "tamper-ext", "input": {} }),
            None,
        )
        .await;
        assert!(!response_extra.ok);
        assert_eq!(
            response_extra.error_code.as_deref(),
            Some(ERR_EXT_INTEGRITY_FAILED)
        );
        assert!(!sentinel.exists(), "tampered package must not execute");
    }

    #[tokio::test]
    async fn ext_rollback_switches_version_and_verifies_hash() {
        let dir = TempDir::new("t4");
        let service = HostService::new(dir.path().to_path_buf(), "a".repeat(64));
        let script_v1 = "#!/bin/sh\ncat >/dev/null\nprintf '{\"version\":\"v1\"}\\n'\n";
        let script_v2 = "#!/bin/sh\ncat >/dev/null\nprintf '{\"version\":\"v2\"}\\n'\n";
        let sha_v1 = activate_extension(
            &service,
            "roll-ext",
            "1.0.0",
            stage_files("roll-ext", "1.0.0", "read_only", None, script_v1),
        )
        .await;
        let sha_v2 = activate_extension(
            &service,
            "roll-ext",
            "2.0.0",
            stage_files("roll-ext", "2.0.0", "read_only", None, script_v2),
        )
        .await;
        assert_ne!(sha_v1, sha_v2);

        let list = rpc_call(&service, None, "read_only", "ext.list", json!({}), None).await;
        assert!(list.ok, "{list:?}");
        let entry = list.payload["extensions"]
            .as_array()
            .expect("extensions array")
            .iter()
            .find(|entry| entry["ext_id"] == "roll-ext")
            .expect("roll-ext list entry")
            .clone();
        assert_eq!(entry["active_version"], "2.0.0");
        assert_eq!(entry["previous_version"], "1.0.0");
        assert_eq!(entry["effect_tier"], "read_only");

        let rollback_args = json!({ "ext_id": "roll-ext" });
        let missing_token = rpc_call(
            &service,
            None,
            "read_only",
            "ext.rollback",
            rollback_args.clone(),
            None,
        )
        .await;
        assert!(!missing_token.ok);
        assert_eq!(
            missing_token.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );
        let token = preview_via_rpc(&service, None, "ext.rollback", rollback_args.clone()).await;
        let rolled_back = rpc_call(
            &service,
            None,
            "read_only",
            "ext.rollback",
            rollback_args.clone(),
            Some(&token),
        )
        .await;
        assert!(
            rolled_back.ok,
            "ext.rollback failed: code={:?} message={:?}",
            rolled_back.error_code, rolled_back.message
        );
        assert_eq!(rolled_back.payload["active_version"], "1.0.0");
        assert_eq!(rolled_back.payload["previous_version"], "2.0.0");
        let v1_invoke = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "roll-ext", "input": {} }),
            None,
        )
        .await;
        assert!(v1_invoke.ok, "{v1_invoke:?}");
        assert_eq!(v1_invoke.payload["output"]["version"], "v1");

        let promote_v2 = json!({
            "ext_id": "roll-ext",
            "version": "2.0.0",
            "expected_sha256": sha_v2,
        });
        let token = preview_via_rpc(&service, None, "ext.promote", promote_v2.clone()).await;
        let promoted_v2 = rpc_call(
            &service,
            None,
            "gated",
            "ext.promote",
            promote_v2,
            Some(&token),
        )
        .await;
        assert!(promoted_v2.ok, "{promoted_v2:?}");
        let v2_invoke = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "roll-ext", "input": {} }),
            None,
        )
        .await;
        assert!(v2_invoke.ok, "{v2_invoke:?}");
        assert_eq!(v2_invoke.payload["output"]["version"], "v2");

        let old_script = dir
            .path()
            .join("extensions/active/roll-ext/1.0.0/run.sh");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut permissions = fs::metadata(&old_script)
                .expect("old script metadata")
                .permissions();
            permissions.set_mode(0o700);
            fs::set_permissions(&old_script, permissions).expect("make old script writable");
        }
        let mut tampered = fs::read_to_string(&old_script).expect("read old script");
        tampered.push_str("# old-version-tamper\n");
        fs::write(&old_script, tampered).expect("tamper old script");
        let token = preview_via_rpc(&service, None, "ext.rollback", rollback_args.clone()).await;
        let refused = rpc_call(
            &service,
            None,
            "gated",
            "ext.rollback",
            rollback_args,
            Some(&token),
        )
        .await;
        assert!(!refused.ok);
        assert_eq!(
            refused.error_code.as_deref(),
            Some(ERR_EXT_INTEGRITY_FAILED)
        );
        let list_after = rpc_call(&service, None, "read_only", "ext.list", json!({}), None).await;
        assert!(list_after.ok, "{list_after:?}");
        let entry_after = list_after.payload["extensions"]
            .as_array()
            .expect("extensions array")
            .iter()
            .find(|entry| entry["ext_id"] == "roll-ext")
            .expect("roll-ext list entry after refusal")
            .clone();
        assert_eq!(entry_after["active_version"], "2.0.0");
        assert_eq!(entry_after["previous_version"], "1.0.0");
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn ext_invoke_timeout_and_estop_kill_process_group() {
        let dir = TempDir::new("t5");
        let service = HostService::new(dir.path().to_path_buf(), "a".repeat(64));
        let script = "#!/bin/sh\ntrap '' TERM\necho $$ >> \"$ABEL_EXT_DATA_DIR/pids\"\n/bin/sleep 300 &\necho $! >> \"$ABEL_EXT_DATA_DIR/pids\"\nwait\n";

        activate_extension(
            &service,
            "timeout-ext",
            "1.0.0",
            stage_files("timeout-ext", "1.0.0", "read_only", Some(1_000), script),
        )
        .await;
        let started = Instant::now();
        let timeout_response = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "timeout-ext", "input": {} }),
            None,
        )
        .await;
        assert!(!timeout_response.ok);
        assert_eq!(
            timeout_response.error_code.as_deref(),
            Some(ERR_EXT_EXEC_FAILED)
        );
        assert!(
            started.elapsed() < Duration::from_secs(5),
            "timeout invocation took too long: {:?}",
            started.elapsed()
        );
        let timeout_pid_file = dir
            .path()
            .join("extensions/data/timeout-ext/pids");
        let timeout_pids = read_pids(&timeout_pid_file);
        assert_eq!(
            timeout_pids.len(),
            2,
            "expected shell and sleep pids: {timeout_pids:?}"
        );
        wait_pids_gone(&timeout_pids).await;

        activate_extension(
            &service,
            "estop-ext",
            "1.0.0",
            stage_files("estop-ext", "1.0.0", "read_only", Some(60_000), script),
        )
        .await;
        let task_service = service.clone();
        let invoke_task = tokio::spawn(async move {
            rpc_call(
                &task_service,
                None,
                "read_only",
                "ext.invoke",
                json!({ "ext_id": "estop-ext", "input": {} }),
                None,
            )
            .await
        });
        let estop_pid_file = dir.path().join("extensions/data/estop-ext/pids");
        let estop_pids = wait_for_pids_file(&estop_pid_file, 2).await;
        let killed = service.estop_all();
        assert!(
            killed >= 1,
            "estop_all should report the active extension process group"
        );
        let estop_response = tokio::time::timeout(Duration::from_secs(5), invoke_task)
            .await
            .expect("estop invoke task timed out")
            .expect("estop invoke task join");
        assert!(!estop_response.ok);
        assert_eq!(
            estop_response.error_code.as_deref(),
            Some(ERR_EXT_EXEC_FAILED)
        );
        wait_pids_gone(&estop_pids).await;
    }

    fn direct_stage_and_promote(
        manager: &ExtManager,
        ext_id: &str,
        version: &str,
        files: Value,
    ) -> String {
        let args = stage_args(ext_id, version, files);
        manager.stage(&args).expect("stage extension");
        let verified = manager.verify(&args).expect("verify extension");
        let package_sha256 = verified["package_sha256"]
            .as_str()
            .expect("package sha256")
            .to_string();
        manager
            .promote(&json!({
                "ext_id": ext_id,
                "version": version,
                "expected_sha256": package_sha256,
            }))
            .expect("promote extension");
        package_sha256
    }

    #[test]
    fn f2_t1_registry_lock_serializes_concurrent_promote_and_rollback() {
        let dir = TempDir::new("f2-t1");
        let manager = ExtManager::new(dir.path());
        let ext_id = "race-ext";
        let script_v1 = "#!/bin/sh\ncat >/dev/null\nprintf '{\"version\":\"v1\"}\\n'\n";
        let script_v2 = "#!/bin/sh\ncat >/dev/null\nprintf '{\"version\":\"v2\"}\\n'\n";
        let mut shas = Vec::new();
        for (version, script) in [("1.0.0", script_v1), ("2.0.0", script_v2)] {
            let args = stage_args(
                ext_id,
                version,
                stage_files(ext_id, version, "read_only", None, script),
            );
            manager.stage(&args).expect("stage concurrent package");
            let verified = manager.verify(&args).expect("verify concurrent package");
            let sha = verified["package_sha256"]
                .as_str()
                .expect("package sha256")
                .to_string();
            shas.push(sha);
        }
        let args_v1 = json!({
            "ext_id": ext_id,
            "version": "1.0.0",
            "expected_sha256": shas[0],
        });
        let args_v2 = json!({
            "ext_id": ext_id,
            "version": "2.0.0",
            "expected_sha256": shas[1],
        });
        manager.promote(&args_v1).expect("initial promote v1");
        let lock_path = manager.lock_path();
        let observer_stop = Arc::new(AtomicBool::new(false));
        let observer_flag = observer_stop.clone();
        let observer_path = lock_path.clone();
        let observer = thread::spawn(move || {
            while !observer_flag.load(Ordering::SeqCst) {
                if observer_path.exists() {
                    let bytes = fs::read(&observer_path).expect("read lock during concurrent writes");
                    let parsed: RegistryLock = serde_json::from_slice(&bytes)
                        .expect("registry.lock.json must remain valid JSON during concurrent writes");
                    assert_eq!(parsed.schema, REGISTRY_LOCK_SCHEMA);
                }
                thread::yield_now();
            }
        });
        let mut workers = Vec::new();
        for worker_index in 0..4 {
            let manager = manager.clone();
            let args_v1 = args_v1.clone();
            let args_v2 = args_v2.clone();
            workers.push(thread::spawn(move || {
                for iteration in 0..8 {
                    match (worker_index + iteration) % 3 {
                        0 => {
                            manager.promote(&args_v1).expect("concurrent promote v1");
                        }
                        1 => {
                            manager.promote(&args_v2).expect("concurrent promote v2");
                        }
                        _ => {
                            let _ = manager.rollback(&json!({ "ext_id": "race-ext" }));
                        }
                    }
                }
            }));
        }
        for worker in workers {
            worker.join().expect("concurrent lock worker panicked");
        }
        observer_stop.store(true, Ordering::SeqCst);
        observer.join().expect("lock observer panicked");

        let lock = manager.load_lock().expect("final registry.lock.json valid");
        let parsed: RegistryLock =
            serde_json::from_slice(&fs::read(&lock_path).expect("read final lock")).expect("parse final lock");
        assert_eq!(lock, parsed);
        let extension = lock.extensions.get(ext_id).expect("extension entry in lock");
        assert!(
            extension.active_version == "1.0.0" || extension.active_version == "2.0.0",
            "unexpected active version: {}",
            extension.active_version
        );
        let record = extension
            .versions
            .get(&extension.active_version)
            .expect("active version record");
        let active_dir = manager.active_root().join(ext_id).join(&extension.active_version);
        let digest = compute_package_digest(&active_dir).expect("digest final active package");
        assert_eq!(digest.package_sha256, record.package_sha256);
        assert_eq!(digest.files, record.files);
        assert!(lock_mutex(&manager.inner.active_processes).is_empty());
    }

    #[test]
    fn f2_t2_invoke_rejects_stale_version_and_effect_tier_snapshot() {
        let dir = TempDir::new("f2-t2");
        let manager = ExtManager::new(dir.path());
        let ext_id = "snapshot-ext";
        let script_v1 = "#!/bin/sh\ncat >/dev/null\ntouch \"$ABEL_EXT_DATA_DIR/v1.executed\"\nprintf '{\"version\":\"v1\",\"tier\":\"read_only\"}\\n'\n";
        let script_v2 = "#!/bin/sh\ncat >/dev/null\ntouch \"$ABEL_EXT_DATA_DIR/v2.executed\"\nprintf '{\"version\":\"v2\",\"tier\":\"read_only\"}\\n'\n";
        let script_v2_gated = "#!/bin/sh\ncat >/dev/null\ntouch \"$ABEL_EXT_DATA_DIR/v2g.executed\"\nprintf '{\"version\":\"v2\",\"tier\":\"gated\"}\\n'\n";
        direct_stage_and_promote(
            &manager,
            ext_id,
            "1.0.0",
            stage_files(ext_id, "1.0.0", "read_only", None, script_v1),
        );
        let (snapshot_version, snapshot_tier) = manager
            .active_snapshot(ext_id)
            .expect("snapshot v1");
        assert_eq!(snapshot_version, "1.0.0");
        assert_eq!(snapshot_tier, ExtEffectTier::ReadOnly);
        direct_stage_and_promote(
            &manager,
            ext_id,
            "2.0.0",
            stage_files(ext_id, "2.0.0", "read_only", None, script_v2),
        );
        let invoke_args = json!({ "ext_id": ext_id, "input": {} });
        let version_error = manager
            .invoke_with_expected(&invoke_args, &snapshot_version, snapshot_tier)
            .expect_err("stale version snapshot must fail closed");
        assert!(
            matches!(version_error, ExtError::IntegrityFailed(_)),
            "unexpected error: {version_error:?}"
        );
        let data_dir = manager.data_root().join(ext_id);
        assert!(!data_dir.exists(), "stale snapshot must not execute or create data dir");
        assert!(lock_mutex(&manager.inner.active_processes).is_empty());

        let (snapshot_version, snapshot_tier) = manager
            .active_snapshot(ext_id)
            .expect("snapshot v2 read_only");
        assert_eq!(snapshot_version, "2.0.0");
        assert_eq!(snapshot_tier, ExtEffectTier::ReadOnly);
        direct_stage_and_promote(
            &manager,
            ext_id,
            "2.0.0",
            stage_files(ext_id, "2.0.0", "gated", None, script_v2_gated),
        );
        let tier_error = manager
            .invoke_with_expected(&invoke_args, &snapshot_version, snapshot_tier)
            .expect_err("stale effect_tier snapshot must fail closed");
        assert!(
            matches!(tier_error, ExtError::IntegrityFailed(_)),
            "unexpected error: {tier_error:?}"
        );
        assert!(!data_dir.exists(), "stale tier snapshot must not execute or create data dir");
        assert!(lock_mutex(&manager.inner.active_processes).is_empty());

        let (current_version, current_tier) = manager
            .active_snapshot(ext_id)
            .expect("snapshot current");
        assert_eq!(current_version, "2.0.0");
        assert_eq!(current_tier, ExtEffectTier::Gated);
        let allowed = manager
            .invoke_with_expected(&invoke_args, &current_version, current_tier)
            .expect("matching snapshot must execute");
        assert_eq!(allowed["output"]["version"], "v2");
        assert_eq!(allowed["output"]["tier"], "gated");
        assert!(data_dir.join("v2g.executed").exists());
        assert!(lock_mutex(&manager.inner.active_processes).is_empty());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn f2_t3_grandchild_holding_stdout_pipe_returns_bounded_without_orphans() {
        let dir = TempDir::new("f2-t3");
        let manager = ExtManager::new(dir.path());
        let ext_id = "grandchild-ext";
        let script = "#!/bin/sh\ncat >/dev/null\nprintf '{\"ok\":true,\"status\":\"ok\"}\\n'\n/bin/sleep 30 &\necho $! > \"$ABEL_EXT_DATA_DIR/sleep.pid\"\nexit 0\n";
        direct_stage_and_promote(
            &manager,
            ext_id,
            "1.0.0",
            stage_files(ext_id, "1.0.0", "read_only", Some(10_000), script),
        );
        let started = Instant::now();
        let response = manager
            .invoke(&json!({ "ext_id": ext_id, "input": {} }))
            .expect("grandchild holding stdout pipe must not hang invoke");
        let elapsed = started.elapsed();
        assert!(
            elapsed < Duration::from_secs(3),
            "invoke took too long with grandchild holding pipes: {elapsed:?}"
        );
        assert_eq!(response["output"]["ok"], true);
        assert_eq!(response["output"]["status"], "ok");
        let pid_file = manager.data_root().join(ext_id).join("sleep.pid");
        let pids = read_pids(&pid_file);
        assert_eq!(pids.len(), 1, "expected grandchild pid: {pids:?}");
        wait_pids_gone(&pids).await;
        assert!(lock_mutex(&manager.inner.active_processes).is_empty());
    }

    #[tokio::test]
    async fn b1_t1_manifest_capabilities_backward_compatibility_and_validation() {
        let dir = TempDir::new("b1t1");
        let service = HostService::new(dir.path().to_path_buf(), "a".repeat(64));
        let legacy_script = "#!/bin/sh\ncat >/dev/null\nprintf '{\"legacy\":true}\\n'\n";
        activate_extension(
            &service,
            "legacy-ext",
            "1.0.0",
            stage_files("legacy-ext", "1.0.0", "read_only", None, legacy_script),
        )
        .await;

        let verify_legacy = rpc_call(
            &service,
            None,
            "read_only",
            "ext.verify",
            json!({ "ext_id": "legacy-ext", "version": "1.0.0" }),
            None,
        )
        .await;
        assert!(verify_legacy.ok, "{verify_legacy:?}");
        assert_eq!(verify_legacy.payload["capabilities"], json!([]));
        let list_legacy = rpc_call(&service, None, "read_only", "ext.list", json!({}), None).await;
        assert!(list_legacy.ok, "{list_legacy:?}");
        let legacy_entry = list_legacy.payload["extensions"]
            .as_array()
            .expect("extensions")
            .iter()
            .find(|entry| entry["ext_id"] == "legacy-ext")
            .expect("legacy extension entry");
        assert_eq!(legacy_entry["capabilities"], json!([]));
        let invoke_legacy = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "legacy-ext", "input": {} }),
            None,
        )
        .await;
        assert!(invoke_legacy.ok, "{invoke_legacy:?}");
        assert_eq!(invoke_legacy.payload["output"]["legacy"], true);

        let desktop_script = "#!/bin/sh\ncat >/dev/null\nprintf '{\"desktop\":true}\\n'\n";
        activate_extension(
            &service,
            "desk-ext",
            "1.0.0",
            stage_files_with_capabilities(
                "desk-ext",
                "1.0.0",
                "read_only",
                None,
                &["desktop_read"],
                desktop_script,
            ),
        )
        .await;
        let verify_desk = rpc_call(
            &service,
            None,
            "read_only",
            "ext.verify",
            json!({ "ext_id": "desk-ext", "version": "1.0.0" }),
            None,
        )
        .await;
        assert!(verify_desk.ok, "{verify_desk:?}");
        assert_eq!(verify_desk.payload["capabilities"], json!(["desktop_read"]));
        let list_desk = rpc_call(&service, None, "read_only", "ext.list", json!({}), None).await;
        assert!(list_desk.ok, "{list_desk:?}");
        let desk_entry = list_desk.payload["extensions"]
            .as_array()
            .expect("extensions")
            .iter()
            .find(|entry| entry["ext_id"] == "desk-ext")
            .expect("desktop extension entry");
        assert_eq!(desk_entry["capabilities"], json!(["desktop_read"]));
        let manifest = rpc_call(&service, None, "read_only", "host.manifest", json!({}), None).await;
        assert!(manifest.ok, "{manifest:?}");
        let extensions = manifest.payload["extensions"]
            .as_array()
            .expect("manifest extensions");
        assert_eq!(
            extensions
                .iter()
                .find(|entry| entry["ext_id"] == "desk-ext")
                .expect("manifest desktop entry")["capabilities"],
            json!(["desktop_read"])
        );
        let lock_text = fs::read_to_string(dir.path().join("extensions/registry.lock.json"))
            .expect("read registry lock");
        let lock_json: Value = serde_json::from_str(&lock_text).expect("parse registry lock");
        assert_eq!(
            lock_json["extensions"]["legacy-ext"]["versions"]["1.0.0"]["capabilities"],
            json!([])
        );
        assert_eq!(
            lock_json["extensions"]["desk-ext"]["versions"]["1.0.0"]["capabilities"],
            json!(["desktop_read"])
        );

        for (ext_id, capabilities) in [
            ("bad-shell-ext", &["shell_exec"][..]),
            ("bad-mixed-ext", &["desktop_read", "screen_write"][..]),
        ] {
            let script = "#!/bin/sh\ncat >/dev/null\nprintf '{\"ok\":true}\\n'\n";
            let args = stage_args(
                ext_id,
                "1.0.0",
                stage_files_with_capabilities(
                    ext_id,
                    "1.0.0",
                    "read_only",
                    None,
                    capabilities,
                    script,
                ),
            );
            let token = preview_via_rpc(&service, None, "ext.stage", args.clone()).await;
            let staged = rpc_call(
                &service,
                None,
                "gated",
                "ext.stage",
                args,
                Some(&token),
            )
            .await;
            assert!(staged.ok, "{staged:?}");
            let rejected = rpc_call(
                &service,
                None,
                "read_only",
                "ext.verify",
                json!({ "ext_id": ext_id, "version": "1.0.0" }),
                None,
            )
            .await;
            assert!(!rejected.ok, "invalid capabilities must be rejected: {rejected:?}");
            assert_eq!(rejected.error_code.as_deref(), Some(ERR_EXT_INVALID));
            let message = rejected.message.unwrap_or_default();
            assert!(
                message.contains("unsupported capability"),
                "unexpected message: {message}"
            );
        }
    }

    struct EnvVarRestore {
        saved: Vec<(&'static str, Option<std::ffi::OsString>)>,
    }

    impl Drop for EnvVarRestore {
        fn drop(&mut self) {
            for (key, value) in &self.saved {
                match value {
                    Some(value) => std::env::set_var(key, value),
                    None => std::env::remove_var(key),
                }
            }
        }
    }

    #[tokio::test]
    async fn b1_t2_desktop_read_env_allowlist_isolation() {
        let env_guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let keys = [
            "DISPLAY",
            "WAYLAND_DISPLAY",
            "XDG_RUNTIME_DIR",
            "DBUS_SESSION_BUS_ADDRESS",
            "XAUTHORITY",
            "SECRET_TOKEN",
        ];
        let restore = EnvVarRestore {
            saved: keys
                .iter()
                .map(|key| (*key, std::env::var_os(key)))
                .collect(),
        };
        std::env::set_var("DISPLAY", ":99");
        std::env::set_var("WAYLAND_DISPLAY", "wayland-test-0");
        std::env::set_var("XDG_RUNTIME_DIR", "/tmp/abel-xdg-runtime");
        std::env::set_var("DBUS_SESSION_BUS_ADDRESS", "unix:path=/tmp/abel-dbus.sock");
        std::env::set_var("XAUTHORITY", "/tmp/abel-xauth-test");
        std::env::set_var("SECRET_TOKEN", "super-secret-value");

        let dir = TempDir::new("b1t2");
        let service = HostService::new(dir.path().to_path_buf(), "a".repeat(64));
        let script = r#"#!/bin/sh
cat >/dev/null
printf '{"display":"%s","wayland":"%s","xdg":"%s","dbus":"%s","xauth":"%s","secret":"%s"}\n' "$DISPLAY" "$WAYLAND_DISPLAY" "$XDG_RUNTIME_DIR" "$DBUS_SESSION_BUS_ADDRESS" "$XAUTHORITY" "$SECRET_TOKEN"
"#;
        activate_extension(
            &service,
            "plain-env-ext",
            "1.0.0",
            stage_files("plain-env-ext", "1.0.0", "read_only", None, script),
        )
        .await;
        activate_extension(
            &service,
            "desktop-env-ext",
            "1.0.0",
            stage_files_with_capabilities(
                "desktop-env-ext",
                "1.0.0",
                "read_only",
                None,
                &["desktop_read"],
                script,
            ),
        )
        .await;
        let plain = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "plain-env-ext", "input": {} }),
            None,
        )
        .await;
        let desktop = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "desktop-env-ext", "input": {} }),
            None,
        )
        .await;
        drop(restore);
        drop(env_guard);

        assert!(plain.ok, "{plain:?}");
        let plain_output = &plain.payload["output"];
        for key in ["display", "wayland", "xdg", "dbus", "xauth", "secret"] {
            assert_eq!(
                plain_output[key],
                json!(""),
                "non-desktop extension must not receive {key}: {plain_output}"
            );
        }
        assert!(desktop.ok, "{desktop:?}");
        let desktop_output = &desktop.payload["output"];
        assert_eq!(desktop_output["display"], json!(":99"));
        assert_eq!(desktop_output["wayland"], json!("wayland-test-0"));
        assert_eq!(desktop_output["xdg"], json!("/tmp/abel-xdg-runtime"));
        assert_eq!(desktop_output["dbus"], json!("unix:path=/tmp/abel-dbus.sock"));
        assert_eq!(desktop_output["xauth"], json!("/tmp/abel-xauth-test"));
        assert_eq!(
            desktop_output["secret"],
            json!(""),
            "non-allowlisted env must stay stripped: {desktop_output}"
        );
    }

    #[tokio::test]
    async fn b1_t3_tampered_active_capabilities_or_lock_mismatch_are_rejected() {
        let dir = TempDir::new("b1t3");
        let service = HostService::new(dir.path().to_path_buf(), "a".repeat(64));

        let active_script = "#!/bin/sh\ncat >/dev/null\ntouch \"$ABEL_EXT_DATA_DIR/sentinel-active\"\nprintf '{\"ok\":true}\\n'\n";
        activate_extension(
            &service,
            "cap-tamper-active",
            "1.0.0",
            stage_files("cap-tamper-active", "1.0.0", "read_only", None, active_script),
        )
        .await;
        let active_manifest_path = dir
            .path()
            .join("extensions/active/cap-tamper-active/1.0.0/extension.json");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut permissions = fs::metadata(&active_manifest_path)
                .expect("active manifest metadata")
                .permissions();
            permissions.set_mode(0o600);
            fs::set_permissions(&active_manifest_path, permissions)
                .expect("make active manifest writable");
        }
        let original_manifest = fs::read_to_string(&active_manifest_path)
            .expect("read active manifest");
        let mut tampered_manifest: Value =
            serde_json::from_str(&original_manifest).expect("parse active manifest");
        tampered_manifest
            .as_object_mut()
            .expect("manifest object")
            .insert("capabilities".to_string(), json!(["desktop_read"]));
        fs::write(
            &active_manifest_path,
            serde_json::to_string(&tampered_manifest).expect("serialize tampered manifest"),
        )
        .expect("tamper active manifest");
        let response = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "cap-tamper-active", "input": {} }),
            None,
        )
        .await;
        assert!(!response.ok);
        assert_eq!(
            response.error_code.as_deref(),
            Some(ERR_EXT_INTEGRITY_FAILED)
        );
        assert!(
            !dir.path()
                .join("extensions/data/cap-tamper-active/sentinel-active")
                .exists(),
            "tampered active manifest must not execute"
        );

        let lock_script = "#!/bin/sh\ncat >/dev/null\ntouch \"$ABEL_EXT_DATA_DIR/sentinel-lock\"\nprintf '{\"ok\":true}\\n'\n";
        activate_extension(
            &service,
            "cap-tamper-lock",
            "1.0.0",
            stage_files("cap-tamper-lock", "1.0.0", "read_only", None, lock_script),
        )
        .await;
        let lock_path = dir.path().join("extensions/registry.lock.json");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut permissions = fs::metadata(&lock_path)
                .expect("registry lock metadata")
                .permissions();
            permissions.set_mode(0o600);
            fs::set_permissions(&lock_path, permissions).expect("make registry lock writable");
        }
        let lock_text = fs::read_to_string(&lock_path).expect("read registry lock");
        let mut lock_json: Value = serde_json::from_str(&lock_text).expect("parse registry lock");
        lock_json["extensions"]["cap-tamper-lock"]["versions"]["1.0.0"]["capabilities"] =
            json!(["desktop_read"]);
        fs::write(
            &lock_path,
            serde_json::to_vec_pretty(&lock_json).expect("serialize registry lock"),
        )
        .expect("tamper registry lock");
        let response_lock = rpc_call(
            &service,
            None,
            "read_only",
            "ext.invoke",
            json!({ "ext_id": "cap-tamper-lock", "input": {} }),
            None,
        )
        .await;
        assert!(!response_lock.ok);
        assert_eq!(
            response_lock.error_code.as_deref(),
            Some(ERR_EXT_INTEGRITY_FAILED)
        );
        assert!(
            !dir.path()
                .join("extensions/data/cap-tamper-lock/sentinel-lock")
                .exists(),
            "lock capabilities mismatch must not execute"
        );
    }
}
