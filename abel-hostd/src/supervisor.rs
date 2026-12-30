//! Immutable A/B slot supervisor for abel-hostd.
//!
//! Binaries are staged into fixed, symlink-free slot paths, locked by SHA-256
//! in `supervisor.lock.json`, promoted as trials, and rolled back on integrity
//! failure or crash loops without allowing A<->B ping-pong in one run.

use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, ExitStatus};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::storage::{atomic_write, hex_encode};

pub const SUPERVISOR_DIR_NAME: &str = "supervisor";
pub const LOCK_FILE_NAME: &str = "supervisor.lock.json";
pub const LOCK_SCHEMA: &str = "abel-hostd.supervisor.lock.v1";
pub const LOCK_SCHEMA_VERSION: u32 = 1;

pub const DEFAULT_HEALTH_WINDOW_MS: u64 = 5_000;
pub const MIN_HEALTH_WINDOW_MS: u64 = 100;
pub const MAX_HEALTH_WINDOW_MS: u64 = 60_000;
pub const DEFAULT_MAX_CRASHES: u32 = 3;
pub const MIN_MAX_CRASHES: u32 = 1;
pub const MAX_MAX_CRASHES: u32 = 10;
pub const DEFAULT_RESTART_BACKOFF_MS: u64 = 200;
pub const MIN_RESTART_BACKOFF_MS: u64 = 10;
pub const MAX_RESTART_BACKOFF_MS: u64 = 10_000;
pub const DEFAULT_TERM_GRACE_MS: u64 = 1_500;
pub const MIN_TERM_GRACE_MS: u64 = 100;
pub const MAX_TERM_GRACE_MS: u64 = 10_000;

const SLOTS_DIR_NAME: &str = "slots";
const BINARY_FILE_NAME: &str = "abel-hostd";
const MAX_VERSION_CHARS: usize = 32;
const MAX_REASON_CHARS: usize = 256;
const MAX_LOCK_BYTES: u64 = 1024 * 1024;
const POLL_INTERVAL_MS: u64 = 20;

static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SupervisorError {
    InvalidInput(String),
    NotFound(String),
    IntegrityFailed(String),
    RuntimeFailed(String),
}

impl SupervisorError {
    pub fn message(&self) -> &str {
        match self {
            Self::InvalidInput(message)
            | Self::NotFound(message)
            | Self::IntegrityFailed(message)
            | Self::RuntimeFailed(message) => message,
        }
    }

    fn kind(&self) -> &'static str {
        match self {
            Self::InvalidInput(_) => "InvalidInput",
            Self::NotFound(_) => "NotFound",
            Self::IntegrityFailed(_) => "IntegrityFailed",
            Self::RuntimeFailed(_) => "RuntimeFailed",
        }
    }
}

impl std::fmt::Display for SupervisorError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(formatter, "{}: {}", self.kind(), self.message())
    }
}

impl std::error::Error for SupervisorError {}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Slot {
    A,
    B,
}

impl Slot {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::A => "a",
            Self::B => "b",
        }
    }

    }

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SlotRecord {
    pub version: String,
    pub binary_rel_path: String,
    pub sha256: String,
    pub staged_at_ms: u64,
    pub promoted_at_ms: Option<u64>,
    pub last_healthy_at_ms: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SlotTable {
    pub a: Option<SlotRecord>,
    pub b: Option<SlotRecord>,
}

impl SlotTable {
    fn get(&self, slot: Slot) -> Option<&SlotRecord> {
        match slot {
            Slot::A => self.a.as_ref(),
            Slot::B => self.b.as_ref(),
        }
    }

    fn get_mut(&mut self, slot: Slot) -> Option<&mut SlotRecord> {
        match slot {
            Slot::A => self.a.as_mut(),
            Slot::B => self.b.as_mut(),
        }
    }

    fn set(&mut self, slot: Slot, record: Option<SlotRecord>) {
        match slot {
            Slot::A => self.a = record,
            Slot::B => self.b = record,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SupervisorLock {
    pub schema: String,
    pub schema_version: u32,
    pub active_slot: Option<Slot>,
    pub standby_slot: Option<Slot>,
    pub pending_trial: bool,
    pub consecutive_failures: u32,
    pub last_rollback_reason: Option<String>,
    pub slots: SlotTable,
}

impl Default for SupervisorLock {
    fn default() -> Self {
        Self {
            schema: LOCK_SCHEMA.to_string(),
            schema_version: LOCK_SCHEMA_VERSION,
            active_slot: None,
            standby_slot: None,
            pending_trial: false,
            consecutive_failures: 0,
            last_rollback_reason: None,
            slots: SlotTable { a: None, b: None },
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct StageResult {
    pub slot: Slot,
    pub version: String,
    pub sha256: String,
    pub active_slot: Option<Slot>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SlotStatus {
    pub version: String,
    pub sha256: String,
    pub sha256_prefix: String,
    pub integrity_ok: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SlotStatuses {
    pub a: Option<SlotStatus>,
    pub b: Option<SlotStatus>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SupervisorStatus {
    pub active_slot: Option<Slot>,
    pub standby_slot: Option<Slot>,
    pub pending_trial: bool,
    pub consecutive_failures: u32,
    pub last_rollback_reason: Option<String>,
    pub integrity_ok: bool,
    pub slots: SlotStatuses,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RunConfig {
    pub health_window_ms: u64,
    pub max_crashes: u32,
    pub restart_backoff_ms: u64,
    pub term_grace_ms: u64,
    pub child_args: Vec<String>,
}

impl Default for RunConfig {
    fn default() -> Self {
        Self {
            health_window_ms: DEFAULT_HEALTH_WINDOW_MS,
            max_crashes: DEFAULT_MAX_CRASHES,
            restart_backoff_ms: DEFAULT_RESTART_BACKOFF_MS,
            term_grace_ms: DEFAULT_TERM_GRACE_MS,
            child_args: Vec::new(),
        }
    }
}

impl RunConfig {
    pub fn clamped(&self) -> Self {
        Self {
            health_window_ms: self
                .health_window_ms
                .clamp(MIN_HEALTH_WINDOW_MS, MAX_HEALTH_WINDOW_MS),
            max_crashes: self
                .max_crashes
                .clamp(MIN_MAX_CRASHES, MAX_MAX_CRASHES),
            restart_backoff_ms: self
                .restart_backoff_ms
                .clamp(MIN_RESTART_BACKOFF_MS, MAX_RESTART_BACKOFF_MS),
            term_grace_ms: self
                .term_grace_ms
                .clamp(MIN_TERM_GRACE_MS, MAX_TERM_GRACE_MS),
            child_args: self.child_args.clone(),
        }
    }
}

enum CrashAction {
    Retry,
    RolledBack,
}

/// Resolves the base state directory with the same priority as `up`:
/// explicit path > `ABEL_DATA_DIR` / platform config directory.
pub fn resolve_state_dir(
    explicit_state_dir: Option<&Path>,
) -> Result<PathBuf, SupervisorError> {
    let raw = match explicit_state_dir {
        Some(path) if !path.as_os_str().is_empty() => path.to_path_buf(),
        _ => crate::uninstall::Layout::from_process_env()
            .map(|layout| layout.config_dir)
            .map_err(|_| {
                SupervisorError::RuntimeFailed(
                    "failed to resolve user config directory".to_string(),
                )
            })?,
    };
    fs::create_dir_all(&raw).map_err(|_| {
        SupervisorError::RuntimeFailed("failed to create state directory".to_string())
    })?;
    let canonical = fs::canonicalize(&raw).map_err(|_| {
        SupervisorError::RuntimeFailed("failed to resolve state directory".to_string())
    })?;
    if !canonical.is_dir() {
        return Err(SupervisorError::InvalidInput(
            "state directory is not a directory".to_string(),
        ));
    }
    Ok(canonical)
}

fn supervisor_root_for_state(state_dir: &Path) -> Result<PathBuf, SupervisorError> {
    let base = resolve_state_dir(Some(state_dir))?;
    Ok(base.join(SUPERVISOR_DIR_NAME))
}

fn supervisor_root_for_read(state_dir: &Path) -> Result<PathBuf, SupervisorError> {
    let base = match fs::canonicalize(state_dir) {
        Ok(path) => path,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Ok(state_dir.to_path_buf().join(SUPERVISOR_DIR_NAME));
        }
        Err(_) => {
            return Err(SupervisorError::RuntimeFailed(
                "failed to resolve state directory".to_string(),
            ));
        }
    };
    if !base.is_dir() {
        return Err(SupervisorError::InvalidInput(
            "state directory is not a directory".to_string(),
        ));
    }
    Ok(base.join(SUPERVISOR_DIR_NAME))
}

fn ensure_real_dir_or_create(path: &Path, label: &str) -> Result<(), SupervisorError> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => Ok(()),
        Ok(_) => Err(SupervisorError::IntegrityFailed(format!(
            "{label} is a symlink or not a directory"
        ))),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            match fs::create_dir(path) {
                Ok(()) => {}
                Err(create_error) if create_error.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(_) => {
                    return Err(SupervisorError::RuntimeFailed(format!(
                        "failed to create {label}"
                    )));
                }
            }
            match fs::symlink_metadata(path) {
                Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => Ok(()),
                _ => Err(SupervisorError::IntegrityFailed(format!(
                    "{label} is a symlink or not a directory"
                ))),
            }
        }
        Err(_) => Err(SupervisorError::RuntimeFailed(format!(
            "failed to inspect {label}"
        ))),
    }
}

fn require_real_dir_strict(path: &Path, label: &str) -> Result<(), SupervisorError> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => Ok(()),
        Ok(_) => Err(SupervisorError::IntegrityFailed(format!(
            "{label} is a symlink or not a directory"
        ))),
        Err(_) => Err(SupervisorError::IntegrityFailed(format!(
            "{label} is missing or unreadable"
        ))),
    }
}

fn slot_dir_path(root: &Path, slot: Slot) -> PathBuf {
    root.join(SLOTS_DIR_NAME).join(slot.as_str())
}

fn slot_binary_path(root: &Path, slot: Slot) -> PathBuf {
    slot_dir_path(root, slot).join(BINARY_FILE_NAME)
}

fn expected_binary_rel_path(slot: Slot) -> String {
    format!("{SLOTS_DIR_NAME}/{}/{BINARY_FILE_NAME}", slot.as_str())
}

fn validate_version(version: &str) -> Result<(), SupervisorError> {
    if version.is_empty() || version == "." || version == ".." {
        return Err(SupervisorError::InvalidInput(
            "version must match ^[A-Za-z0-9._-]{1,32}$".to_string(),
        ));
    }
    if version.len() > MAX_VERSION_CHARS
        || !version
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-'))
    {
        return Err(SupervisorError::InvalidInput(
            "version must match ^[A-Za-z0-9._-]{1,32}$".to_string(),
        ));
    }
    Ok(())
}

fn is_valid_sha256(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|byte| byte.is_ascii_hexdigit())
}

fn normalize_sha256(value: &str) -> Result<String, SupervisorError> {
    if !is_valid_sha256(value) {
        return Err(SupervisorError::InvalidInput(
            "sha256 must be 64 hexadecimal characters".to_string(),
        ));
    }
    Ok(value.to_ascii_lowercase())
}

fn validate_lock(lock: &SupervisorLock) -> Result<(), SupervisorError> {
    if lock.schema != LOCK_SCHEMA || lock.schema_version != LOCK_SCHEMA_VERSION {
        return Err(SupervisorError::IntegrityFailed(
            "supervisor.lock.json has an unsupported schema".to_string(),
        ));
    }
    if lock.active_slot.is_some() && lock.active_slot == lock.standby_slot {
        return Err(SupervisorError::IntegrityFailed(
            "supervisor.lock.json active_slot and standby_slot must differ".to_string(),
        ));
    }
    for slot in [Slot::A, Slot::B] {
        if let Some(record) = lock.slots.get(slot) {
            validate_version(&record.version).map_err(|_| {
                SupervisorError::IntegrityFailed(format!(
                    "slot {} record has an invalid version",
                    slot.as_str()
                ))
            })?;
            if record.binary_rel_path != expected_binary_rel_path(slot) {
                return Err(SupervisorError::IntegrityFailed(format!(
                    "slot {} record has an invalid binary_rel_path",
                    slot.as_str()
                )));
            }
            if !is_valid_sha256(&record.sha256) {
                return Err(SupervisorError::IntegrityFailed(format!(
                    "slot {} record has an invalid sha256",
                    slot.as_str()
                )));
            }
        }
    }
    if let Some(active) = lock.active_slot {
        if lock.slots.get(active).is_none() {
            return Err(SupervisorError::IntegrityFailed(
                "active_slot has no SlotRecord".to_string(),
            ));
        }
    }
    if let Some(standby) = lock.standby_slot {
        if lock.slots.get(standby).is_none() {
            return Err(SupervisorError::IntegrityFailed(
                "standby_slot has no SlotRecord".to_string(),
            ));
        }
    }
    if let Some(reason) = lock.last_rollback_reason.as_deref() {
        if reason.chars().any(char::is_control) || reason.chars().count() > MAX_REASON_CHARS {
            return Err(SupervisorError::IntegrityFailed(
                "last_rollback_reason is invalid".to_string(),
            ));
        }
    }
    Ok(())
}

fn load_lock_if_present(root: &Path) -> Result<Option<SupervisorLock>, SupervisorError> {
    let lock_path = root.join(LOCK_FILE_NAME);
    let metadata = match fs::symlink_metadata(&lock_path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(_) => {
            return Err(SupervisorError::RuntimeFailed(
                "failed to inspect supervisor.lock.json".to_string(),
            ));
        }
    };
    if metadata.file_type().is_symlink() || !metadata.is_file() {
        return Err(SupervisorError::IntegrityFailed(
            "supervisor.lock.json is a symlink or not a regular file".to_string(),
        ));
    }
    if metadata.len() > MAX_LOCK_BYTES {
        return Err(SupervisorError::IntegrityFailed(
            "supervisor.lock.json exceeds the size limit".to_string(),
        ));
    }
    let bytes = fs::read(&lock_path).map_err(|_| {
        SupervisorError::RuntimeFailed("failed to read supervisor.lock.json".to_string())
    })?;
    let lock: SupervisorLock = serde_json::from_slice(&bytes).map_err(|_| {
        SupervisorError::IntegrityFailed(
            "supervisor.lock.json failed JSON or schema validation".to_string(),
        )
    })?;
    validate_lock(&lock)?;
    Ok(Some(lock))
}

fn write_lock(root: &Path, lock: &SupervisorLock) -> Result<(), SupervisorError> {
    validate_lock(lock)?;
    match fs::symlink_metadata(root) {
        Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => {}
        Ok(_) => {
            return Err(SupervisorError::IntegrityFailed(
                "supervisor root is a symlink or not a directory".to_string(),
            ));
        }
        Err(_) => {
            return Err(SupervisorError::RuntimeFailed(
                "supervisor root is unavailable".to_string(),
            ));
        }
    }
    let lock_path = root.join(LOCK_FILE_NAME);
    match fs::symlink_metadata(&lock_path) {
        Ok(metadata) if metadata.file_type().is_symlink() || !metadata.is_file() => {
            return Err(SupervisorError::IntegrityFailed(
                "supervisor.lock.json is a symlink or not a regular file".to_string(),
            ));
        }
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => {
            return Err(SupervisorError::RuntimeFailed(
                "failed to inspect supervisor.lock.json".to_string(),
            ));
        }
    }
    let mut bytes = serde_json::to_vec_pretty(lock).map_err(|_| {
        SupervisorError::RuntimeFailed("failed to serialize supervisor.lock.json".to_string())
    })?;
    bytes.push(b'\n');
    atomic_write(&lock_path, &bytes, 0o600).map_err(|_| {
        SupervisorError::RuntimeFailed("failed to write supervisor.lock.json".to_string())
    })
}

fn stream_sha256_file(path: &Path) -> Result<String, String> {
    let mut file = File::open(path).map_err(|error| format!("open failed: {error}"))?;
    let mut hasher = Sha256::new();
    let mut buffer = [0u8; 64 * 1024];
    loop {
        let read = file
            .read(&mut buffer)
            .map_err(|error| format!("read failed: {error}"))?;
        if read == 0 {
            break;
        }
        hasher.update(&buffer[..read]);
    }
    Ok(hex_encode(hasher.finalize().as_slice()))
}

/// Verifies a slot record against the live filesystem. Every path component is
/// checked with `symlink_metadata`, and the binary is hashed in a streaming
/// pass immediately before use.
pub fn verify_slot_binary(
    root: &Path,
    slot: Slot,
    record: &SlotRecord,
) -> Result<(), SupervisorError> {
    if !is_valid_sha256(&record.sha256) {
        return Err(SupervisorError::IntegrityFailed(format!(
            "slot {} record sha256 is invalid",
            slot.as_str()
        )));
    }
    let expected_rel = expected_binary_rel_path(slot);
    if record.binary_rel_path != expected_rel {
        return Err(SupervisorError::IntegrityFailed(format!(
            "slot {} binary_rel_path must be {expected_rel}",
            slot.as_str()
        )));
    }
    require_real_dir_strict(root, "supervisor root")?;
    let slots_dir = root.join(SLOTS_DIR_NAME);
    require_real_dir_strict(&slots_dir, "slots directory")?;
    let slot_dir = slots_dir.join(slot.as_str());
    require_real_dir_strict(&slot_dir, "slot directory")?;
    let binary_path = slot_dir.join(BINARY_FILE_NAME);
    let metadata = fs::symlink_metadata(&binary_path).map_err(|_| {
        SupervisorError::IntegrityFailed(format!(
            "slot {} binary is missing or unreadable",
            slot.as_str()
        ))
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_file() {
        return Err(SupervisorError::IntegrityFailed(format!(
            "slot {} binary is a symlink or not a regular file",
            slot.as_str()
        )));
    }
    if metadata.len() == 0 {
        return Err(SupervisorError::IntegrityFailed(format!(
            "slot {} binary is empty",
            slot.as_str()
        )));
    }
    let computed = stream_sha256_file(&binary_path).map_err(|_| {
        SupervisorError::IntegrityFailed(format!(
            "failed to hash slot {} binary",
            slot.as_str()
        ))
    })?;
    if !computed.eq_ignore_ascii_case(&record.sha256) {
        return Err(SupervisorError::IntegrityFailed(format!(
            "slot {} binary sha256 mismatch: expected {}, computed {}",
            slot.as_str(),
            record.sha256,
            computed
        )));
    }
    Ok(())
}

fn validate_source_binary(source_binary: &Path) -> Result<(), SupervisorError> {
    let metadata = fs::symlink_metadata(source_binary).map_err(|_| {
        SupervisorError::InvalidInput("source binary is missing or unreadable".to_string())
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_file() {
        return Err(SupervisorError::InvalidInput(
            "source binary must be a regular file and not a symlink".to_string(),
        ));
    }
    if metadata.len() == 0 {
        return Err(SupervisorError::InvalidInput(
            "source binary is empty".to_string(),
        ));
    }
    Ok(())
}

fn copy_source_to_temp(
    source_binary: &Path,
    temp_path: &Path,
) -> Result<(String, u64), SupervisorError> {
    let mut source = File::open(source_binary).map_err(|_| {
        SupervisorError::InvalidInput("failed to open source binary".to_string())
    })?;
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    let mut temp = options.open(temp_path).map_err(|_| {
        SupervisorError::RuntimeFailed("failed to create temporary staged binary".to_string())
    })?;
    let result = (|| -> Result<(String, u64), SupervisorError> {
        let mut hasher = Sha256::new();
        let mut buffer = [0u8; 64 * 1024];
        let mut total = 0u64;
        loop {
            let read = source.read(&mut buffer).map_err(|_| {
                SupervisorError::InvalidInput("failed to read source binary".to_string())
            })?;
            if read == 0 {
                break;
            }
            hasher.update(&buffer[..read]);
            temp.write_all(&buffer[..read]).map_err(|_| {
                SupervisorError::RuntimeFailed(
                    "failed to write temporary staged binary".to_string(),
                )
            })?;
            total = total.saturating_add(read as u64);
        }
        temp.sync_all().map_err(|_| {
            SupervisorError::RuntimeFailed("failed to sync temporary staged binary".to_string())
        })?;
        Ok((hex_encode(hasher.finalize().as_slice()), total))
    })();
    drop(temp);
    if result.is_err() {
        let _ = fs::remove_file(temp_path);
    }
    result
}

fn set_slot_file_mode(path: &Path, mode: u32) -> Result<(), SupervisorError> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(mode)).map_err(|_| {
            SupervisorError::RuntimeFailed("failed to set slot binary permissions".to_string())
        })
    }
    #[cfg(not(unix))]
    {
        let _ = (path, mode);
        Ok(())
    }
}

pub fn stage(
    state_dir: &Path,
    source_binary: &Path,
    version: &str,
    explicit_slot: Option<Slot>,
) -> Result<StageResult, SupervisorError> {
    validate_version(version)?;
    validate_source_binary(source_binary)?;
    let base = resolve_state_dir(Some(state_dir))?;
    let root = base.join(SUPERVISOR_DIR_NAME);
    ensure_real_dir_or_create(&root, "supervisor root")?;
    let slots_dir = root.join(SLOTS_DIR_NAME);
    ensure_real_dir_or_create(&slots_dir, "slots directory")?;
    let mut lock = load_lock_if_present(&root)?.unwrap_or_default();
    let chosen_slot = match explicit_slot {
        Some(slot) => {
            if lock.active_slot == Some(slot) {
                return Err(SupervisorError::InvalidInput(format!(
                    "refusing to overwrite active slot {} while it is active",
                    slot.as_str()
                )));
            }
            slot
        }
        None => match lock.active_slot {
            Some(Slot::A) => Slot::B,
            Some(Slot::B) => Slot::A,
            None => Slot::A,
        },
    };
    if lock.active_slot == Some(chosen_slot) {
        return Err(SupervisorError::InvalidInput(format!(
            "refusing to overwrite active slot {}",
            chosen_slot.as_str()
        )));
    }
    let slot_dir = slot_dir_path(&root, chosen_slot);
    ensure_real_dir_or_create(&slot_dir, "slot directory")?;
    let target_binary = slot_binary_path(&root, chosen_slot);
    match fs::symlink_metadata(&target_binary) {
        Ok(metadata) if metadata.file_type().is_symlink() || !metadata.is_file() => {
            return Err(SupervisorError::IntegrityFailed(format!(
                "slot {} binary path is a symlink or not a regular file",
                chosen_slot.as_str()
            )));
        }
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => {
            return Err(SupervisorError::RuntimeFailed(
                "failed to inspect slot binary path".to_string(),
            ));
        }
    }
    let now_ms = crate::jobs::now_unix_ms();
    let counter = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let temp_path = slot_dir.join(format!(
        ".{BINARY_FILE_NAME}.stage.{}.{}.{}",
        std::process::id(),
        now_ms,
        counter
    ));
    let (copied_sha256, total_bytes) = copy_source_to_temp(source_binary, &temp_path)?;
    if total_bytes == 0 {
        let _ = fs::remove_file(&temp_path);
        return Err(SupervisorError::InvalidInput(
            "source binary is empty".to_string(),
        ));
    }
    if let Err(error) = set_slot_file_mode(&temp_path, 0o700) {
        let _ = fs::remove_file(&temp_path);
        return Err(error);
    }
    let verified_temp_sha256 = match stream_sha256_file(&temp_path) {
        Ok(value) => value,
        Err(_) => {
            let _ = fs::remove_file(&temp_path);
            return Err(SupervisorError::RuntimeFailed(
                "failed to verify temporary staged binary".to_string(),
            ));
        }
    };
    if verified_temp_sha256 != copied_sha256 {
        let _ = fs::remove_file(&temp_path);
        return Err(SupervisorError::IntegrityFailed(
            "staged temporary binary sha256 changed during copy".to_string(),
        ));
    }
    if fs::rename(&temp_path, &target_binary).is_err() {
        let _ = fs::remove_file(&temp_path);
        return Err(SupervisorError::RuntimeFailed(
            "failed to atomically install staged binary".to_string(),
        ));
    }
    let record = SlotRecord {
        version: version.to_string(),
        binary_rel_path: expected_binary_rel_path(chosen_slot),
        sha256: verified_temp_sha256,
        staged_at_ms: now_ms,
        promoted_at_ms: None,
        last_healthy_at_ms: None,
    };
    if let Err(error) = verify_slot_binary(&root, chosen_slot, &record) {
        let _ = fs::remove_file(&target_binary);
        return Err(error);
    }
    lock.slots.set(chosen_slot, Some(record));
    write_lock(&root, &lock)?;
    let sha256 = lock
        .slots
        .get(chosen_slot)
        .map(|record| record.sha256.clone())
        .unwrap_or_default();
    Ok(StageResult {
        slot: chosen_slot,
        version: version.to_string(),
        sha256,
        active_slot: lock.active_slot,
    })
}

pub fn promote(
    state_dir: &Path,
    target_slot: Slot,
    expected_sha256: &str,
) -> Result<SupervisorStatus, SupervisorError> {
    let expected = normalize_sha256(expected_sha256)?;
    let root = supervisor_root_for_state(state_dir)?;
    require_real_dir_strict(&root, "supervisor root")?;
    let mut lock = load_lock_if_present(&root)?.ok_or_else(|| {
        SupervisorError::NotFound("supervisor.lock.json does not exist; stage first".to_string())
    })?;
    let record = lock.slots.get(target_slot).cloned().ok_or_else(|| {
        SupervisorError::NotFound(format!(
            "slot {} has not been staged",
            target_slot.as_str()
        ))
    })?;
    verify_slot_binary(&root, target_slot, &record)?;
    if !record.sha256.eq_ignore_ascii_case(&expected) {
        return Err(SupervisorError::IntegrityFailed(format!(
            "staged slot {} sha256 does not match expected_sha256",
            target_slot.as_str()
        )));
    }
    let now_ms = crate::jobs::now_unix_ms();
    let previous_active = lock.active_slot;
    if let Some(previous) = previous_active {
        if previous != target_slot {
            lock.standby_slot = Some(previous);
        }
    }
    if lock.standby_slot == Some(target_slot) {
        lock.standby_slot = None;
    }
    lock.active_slot = Some(target_slot);
    lock.pending_trial = true;
    lock.consecutive_failures = 0;
    let target = lock.slots.get_mut(target_slot).ok_or_else(|| {
        SupervisorError::IntegrityFailed("target slot record disappeared".to_string())
    })?;
    target.promoted_at_ms = Some(now_ms);
    target.last_healthy_at_ms = None;
    write_lock(&root, &lock)?;
    Ok(build_status(&root, &lock))
}

fn record_reason(reason: Option<&str>) -> Result<String, SupervisorError> {
    match reason.map(str::trim).filter(|value| !value.is_empty()) {
        Some(raw) => {
            if raw.chars().any(char::is_control) || raw.chars().count() > MAX_REASON_CHARS {
                return Err(SupervisorError::InvalidInput(
                    "rollback reason contains control characters or is too long".to_string(),
                ));
            }
            Ok(raw.to_string())
        }
        None => Ok("manual_rollback".to_string()),
    }
}

pub fn rollback(
    state_dir: &Path,
    reason: Option<&str>,
) -> Result<SupervisorStatus, SupervisorError> {
    let root = supervisor_root_for_state(state_dir)?;
    require_real_dir_strict(&root, "supervisor root")?;
    let mut lock = load_lock_if_present(&root)?.ok_or_else(|| {
        SupervisorError::NotFound("supervisor.lock.json does not exist".to_string())
    })?;
    let standby = lock.standby_slot.ok_or_else(|| {
        SupervisorError::InvalidInput("no standby_slot is available for rollback".to_string())
    })?;
    let record = lock.slots.get(standby).cloned().ok_or_else(|| {
        SupervisorError::IntegrityFailed("standby_slot has no SlotRecord".to_string())
    })?;
    verify_slot_binary(&root, standby, &record).map_err(|error| {
        SupervisorError::IntegrityFailed(format!(
            "standby slot {} failed integrity verification: {}",
            standby.as_str(),
            error.message()
        ))
    })?;
    let old_active = lock.active_slot;
    lock.active_slot = Some(standby);
    lock.standby_slot = old_active;
    lock.pending_trial = false;
    lock.consecutive_failures = 0;
    lock.last_rollback_reason = Some(record_reason(reason)?);
    write_lock(&root, &lock)?;
    Ok(build_status(&root, &lock))
}

fn slot_status_for(
    root: &Path,
    slot: Slot,
    record: Option<&SlotRecord>,
) -> Option<SlotStatus> {
    record.map(|record| {
        let integrity_ok = verify_slot_binary(root, slot, record).is_ok();
        let sha256_prefix = record.sha256.chars().take(12).collect::<String>();
        SlotStatus {
            version: record.version.clone(),
            sha256: sha256_prefix.clone(),
            sha256_prefix,
            integrity_ok,
        }
    })
}

fn build_status(root: &Path, lock: &SupervisorLock) -> SupervisorStatus {
    let a = slot_status_for(root, Slot::A, lock.slots.a.as_ref());
    let b = slot_status_for(root, Slot::B, lock.slots.b.as_ref());
    let a_ok = a.as_ref().map(|slot| slot.integrity_ok).unwrap_or(true);
    let b_ok = b.as_ref().map(|slot| slot.integrity_ok).unwrap_or(true);
    SupervisorStatus {
        active_slot: lock.active_slot,
        standby_slot: lock.standby_slot,
        pending_trial: lock.pending_trial,
        consecutive_failures: lock.consecutive_failures,
        last_rollback_reason: lock.last_rollback_reason.clone(),
        integrity_ok: a_ok && b_ok,
        slots: SlotStatuses { a, b },
    }
}

pub fn status(state_dir: &Path) -> Result<SupervisorStatus, SupervisorError> {
    let root = supervisor_root_for_read(state_dir)?;
    match fs::symlink_metadata(&root) {
        Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => {}
        Ok(_) => {
            return Err(SupervisorError::IntegrityFailed(
                "supervisor root is a symlink or not a directory".to_string(),
            ));
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Ok(build_status(&root, &SupervisorLock::default()));
        }
        Err(_) => {
            return Err(SupervisorError::RuntimeFailed(
                "failed to inspect supervisor root".to_string(),
            ));
        }
    }
    let lock = load_lock_if_present(&root)?.unwrap_or_default();
    Ok(build_status(&root, &lock))
}

fn perform_auto_rollback(
    root: &Path,
    reason: &str,
    failed_slots: &HashSet<Slot>,
) -> Result<Slot, SupervisorError> {
    let mut lock = load_lock_if_present(root)?.ok_or_else(|| {
        SupervisorError::RuntimeFailed("supervisor.lock.json is missing".to_string())
    })?;
    let current_active = lock.active_slot.ok_or_else(|| {
        SupervisorError::RuntimeFailed("supervisor has no active slot".to_string())
    })?;
    let standby = lock.standby_slot.ok_or_else(|| {
        SupervisorError::RuntimeFailed("supervisor has no standby slot".to_string())
    })?;
    if standby == current_active || failed_slots.contains(&standby) {
        return Err(SupervisorError::RuntimeFailed(
            "standby slot is unavailable or already failed".to_string(),
        ));
    }
    let record = lock.slots.get(standby).cloned().ok_or_else(|| {
        SupervisorError::RuntimeFailed("standby slot has no SlotRecord".to_string())
    })?;
    verify_slot_binary(root, standby, &record).map_err(|error| {
        SupervisorError::IntegrityFailed(format!(
            "standby slot {} failed integrity verification: {}",
            standby.as_str(),
            error.message()
        ))
    })?;
    lock.active_slot = Some(standby);
    lock.standby_slot = Some(current_active);
    lock.pending_trial = false;
    lock.consecutive_failures = 0;
    lock.last_rollback_reason = Some(reason.to_string());
    write_lock(root, &lock)?;
    Ok(standby)
}

fn commit_health(root: &Path, active_slot: Slot) -> Result<(), SupervisorError> {
    let mut lock = load_lock_if_present(root)?.ok_or_else(|| {
        SupervisorError::RuntimeFailed("supervisor.lock.json is missing".to_string())
    })?;
    if lock.active_slot != Some(active_slot) {
        return Err(SupervisorError::IntegrityFailed(
            "active slot changed while committing health".to_string(),
        ));
    }
    lock.pending_trial = false;
    lock.consecutive_failures = 0;
    let now_ms = crate::jobs::now_unix_ms();
    let record = lock.slots.get_mut(active_slot).ok_or_else(|| {
        SupervisorError::IntegrityFailed("active slot has no SlotRecord".to_string())
    })?;
    record.last_healthy_at_ms = Some(now_ms);
    write_lock(root, &lock)
}

fn record_crash_and_decide(
    root: &Path,
    active_slot: Slot,
    max_crashes: u32,
    rolled_back_in_run: bool,
    failed_slots: &mut HashSet<Slot>,
) -> Result<CrashAction, SupervisorError> {
    let mut lock = load_lock_if_present(root)?.ok_or_else(|| {
        SupervisorError::RuntimeFailed("supervisor.lock.json is missing".to_string())
    })?;
    if lock.active_slot != Some(active_slot) {
        return Err(SupervisorError::IntegrityFailed(
            "active slot changed during child lifecycle".to_string(),
        ));
    }
    lock.consecutive_failures = lock.consecutive_failures.saturating_add(1);
    write_lock(root, &lock)?;
    if lock.consecutive_failures < max_crashes {
        return Ok(CrashAction::Retry);
    }
    failed_slots.insert(active_slot);
    if rolled_back_in_run {
        return Err(SupervisorError::RuntimeFailed(format!(
            "supervisor fail-closed: slot {} exhausted its crash budget after an automatic rollback; refusing ping-pong",
            active_slot.as_str()
        )));
    }
    let reason = if lock.pending_trial {
        "trial_crash_loop"
    } else {
        "crash_loop_rollback"
    };
    match perform_auto_rollback(root, reason, failed_slots) {
        Ok(_) => Ok(CrashAction::RolledBack),
        Err(error) => Err(SupervisorError::RuntimeFailed(format!(
            "supervisor fail-closed: {}",
            error.message()
        ))),
    }
}

fn sleep_with_stop(duration: Duration, stop_flag: &AtomicBool) -> bool {
    let deadline = Instant::now() + duration;
    loop {
        if stop_flag.load(Ordering::SeqCst) {
            return true;
        }
        let now = Instant::now();
        if now >= deadline {
            return false;
        }
        let remaining = deadline.saturating_duration_since(now);
        thread::sleep(remaining.min(Duration::from_millis(POLL_INTERVAL_MS)));
    }
}

fn kill_process_group(pgid: u32, signal: i32) -> Result<(), String> {
    #[cfg(unix)]
    {
        if pgid <= 1 || pgid > i32::MAX as u32 || pgid == std::process::id() {
            return Err(format!("refusing to signal invalid pgid={pgid}"));
        }
        if signal != SIGTERM && signal != SIGKILL {
            return Err("refusing to send an unsupported signal".to_string());
        }
        // SAFETY: pgid is bounded to (1, i32::MAX], differs from this process
        // id, and the supervised child was spawned with process_group(0).
        // Therefore kill(-pgid, signal) targets only the isolated child group.
        let result = unsafe { kill(-(pgid as i32), signal) };
        if result == 0 {
            return Ok(());
        }
        let error = std::io::Error::last_os_error();
        if error.raw_os_error() == Some(3) {
            return Ok(());
        }
        Err(format!("failed to signal supervised process group: {error}"))
    }
    #[cfg(windows)]
    {
        if pgid == 0 || pgid == std::process::id() {
            return Err(format!("refusing to signal invalid pid={pgid}"));
        }
        let pid = pgid.to_string();
        let mut command = Command::new("taskkill");
        command.args(["/PID", pid.as_str(), "/T"]);
        if signal == SIGKILL {
            command.arg("/F");
        }
        let _ = command
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status();
        Ok(())
    }
    #[cfg(not(any(unix, windows)))]
    {
        let _ = (pgid, signal);
        Err("process-group signaling is unsupported on this platform".to_string())
    }
}

const SIGTERM: i32 = 15;
const SIGKILL: i32 = 9;

#[cfg(unix)]
extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
}

fn terminate_child(
    child: &mut Child,
    pgid: u32,
    grace: Duration,
) -> Result<(), SupervisorError> {
    let _ = kill_process_group(pgid, SIGTERM);
    let deadline = Instant::now() + grace;
    let mut exited = match child.try_wait() {
        Ok(Some(_)) => true,
        Ok(None) => false,
        Err(_) => false,
    };
    while !exited && Instant::now() < deadline {
        match child.try_wait() {
            Ok(Some(_)) => {
                exited = true;
                break;
            }
            Ok(None) => {
                thread::sleep(Duration::from_millis(POLL_INTERVAL_MS));
            }
            Err(_) => break,
        }
    }
    if !exited {
        let _ = kill_process_group(pgid, SIGKILL);
        let _ = child.kill();
    }
    let wait_result = child.wait();
    let _ = kill_process_group(pgid, SIGKILL);
    match wait_result {
        Ok(_) => Ok(()),
        Err(_) => Err(SupervisorError::RuntimeFailed(
            "failed to reap supervised child".to_string(),
        )),
    }
}

pub fn run(state_dir: &Path, config: RunConfig) -> Result<(), SupervisorError> {
    run_with_stop_flag(state_dir, config, Arc::new(AtomicBool::new(false)))
}

pub fn run_with_stop_flag(
    state_dir: &Path,
    config: RunConfig,
    stop_flag: Arc<AtomicBool>,
) -> Result<(), SupervisorError> {
    let config = config.clamped();
    let root = supervisor_root_for_state(state_dir)?;
    require_real_dir_strict(&root, "supervisor root")?;
    let mut rolled_back_in_run = false;
    let mut failed_slots: HashSet<Slot> = HashSet::new();

    loop {
        if stop_flag.load(Ordering::SeqCst) {
            return Ok(());
        }
        let lock = load_lock_if_present(&root)?.ok_or_else(|| {
            SupervisorError::NotFound("supervisor.lock.json does not exist".to_string())
        })?;
        let active = lock.active_slot.ok_or_else(|| {
            SupervisorError::NotFound("supervisor has no active slot".to_string())
        })?;
        if failed_slots.contains(&active) {
            return Err(SupervisorError::RuntimeFailed(format!(
                "supervisor fail-closed: slot {} already failed in this run",
                active.as_str()
            )));
        }
        let record = lock.slots.get(active).cloned();
        let integrity_result = match record.as_ref() {
            Some(record) => verify_slot_binary(&root, active, record),
            None => Err(SupervisorError::IntegrityFailed(format!(
                "active slot {} has no SlotRecord",
                active.as_str()
            ))),
        };
        if let Err(error) = integrity_result {
            failed_slots.insert(active);
            if rolled_back_in_run {
                return Err(SupervisorError::IntegrityFailed(format!(
                    "supervisor fail-closed: active slot {} failed integrity after an automatic rollback: {}",
                    active.as_str(),
                    error.message()
                )));
            }
            if let Err(rollback_error) =
                perform_auto_rollback(&root, "active_slot_integrity_failed", &failed_slots)
            {
                return Err(SupervisorError::IntegrityFailed(format!(
                    "supervisor fail-closed: active slot {} failed integrity and no healthy standby is available: {}",
                    active.as_str(),
                    rollback_error.message()
                )));
            }
            rolled_back_in_run = true;
            continue;
        }

        let binary_path = slot_binary_path(&root, active);
        let mut command = Command::new(&binary_path);
        command.args(&config.child_args);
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
        let mut child = match command.spawn() {
            Ok(child) => child,
            Err(_) => {
                match record_crash_and_decide(
                    &root,
                    active,
                    config.max_crashes,
                    rolled_back_in_run,
                    &mut failed_slots,
                )? {
                    CrashAction::Retry => {
                        if sleep_with_stop(
                            Duration::from_millis(config.restart_backoff_ms),
                            &stop_flag,
                        ) {
                            return Ok(());
                        }
                        continue;
                    }
                    CrashAction::RolledBack => {
                        rolled_back_in_run = true;
                        continue;
                    }
                }
            }
        };
        let pgid = child.id();
        let started_at = Instant::now();
        let mut health_committed = false;
        let exit_status: ExitStatus = loop {
            if stop_flag.load(Ordering::SeqCst) {
                terminate_child(
                    &mut child,
                    pgid,
                    Duration::from_millis(config.term_grace_ms),
                )?;
                return Ok(());
            }
            match child.try_wait() {
                Ok(Some(status)) => break status,
                Ok(None) => {}
                Err(_) => {
                    let _ = terminate_child(
                        &mut child,
                        pgid,
                        Duration::from_millis(config.term_grace_ms),
                    );
                    return Err(SupervisorError::RuntimeFailed(
                        "failed to poll supervised child".to_string(),
                    ));
                }
            }
            if !health_committed
                && started_at.elapsed() >= Duration::from_millis(config.health_window_ms)
            {
                commit_health(&root, active)?;
                health_committed = true;
            }
            thread::sleep(Duration::from_millis(POLL_INTERVAL_MS));
        };
        if exit_status.success() {
            return Ok(());
        }
        match record_crash_and_decide(
            &root,
            active,
            config.max_crashes,
            rolled_back_in_run,
            &mut failed_slots,
        )? {
            CrashAction::Retry => {
                if sleep_with_stop(
                    Duration::from_millis(config.restart_backoff_ms),
                    &stop_flag,
                ) {
                    return Ok(());
                }
                continue;
            }
            CrashAction::RolledBack => {
                rolled_back_in_run = true;
                continue;
            }
        }
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn test_base(name: &str) -> PathBuf {
        let path = std::env::temp_dir().join(format!(
            "abel-hostd-supervisor-{}-{}-{}-{}",
            name,
            std::process::id(),
            crate::jobs::now_unix_ms(),
            TEST_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir_all(&path).unwrap();
        path
    }

    fn write_script(path: &Path, content: &str) {
        fs::write(path, content).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).unwrap();
    }

    fn load_lock(root: &Path) -> SupervisorLock {
        load_lock_if_present(root).unwrap().unwrap()
    }

    fn wait_until<F>(timeout: Duration, mut check: F) -> bool
    where
        F: FnMut() -> bool,
    {
        let deadline = Instant::now() + timeout;
        loop {
            if check() {
                return true;
            }
            if Instant::now() >= deadline {
                return false;
            }
            thread::sleep(Duration::from_millis(20));
        }
    }

    #[test]
    fn stage_promote_and_toctou_tamper_auto_rollback() {
        let base = test_base("e2t1");
        let root = base.join(SUPERVISOR_DIR_NAME);
        let a_marker = base.join("a_ran");
        let sentinel = base.join("tampered_sentinel");
        let src_a = base.join("slot-a.sh");
        let src_b = base.join("slot-b.sh");
        write_script(
            &src_a,
            &format!("#!/bin/sh\necho a > '{}'\nexit 0\n", a_marker.display()),
        );
        write_script(
            &src_b,
            &format!(
                "#!/bin/sh\necho tampered > '{}'\n# PADMARK\nexit 0\n",
                sentinel.display()
            ),
        );

        let staged_a = stage(&base, &src_a, "a-1", None).unwrap();
        assert_eq!(staged_a.slot, Slot::A);
        assert_eq!(staged_a.active_slot, None);
        let active_a = promote(&base, Slot::A, &staged_a.sha256).unwrap();
        assert_eq!(active_a.active_slot, Some(Slot::A));
        assert!(active_a.pending_trial);

        let staged_b = stage(&base, &src_b, "b-1", None).unwrap();
        assert_eq!(staged_b.slot, Slot::B);
        assert_eq!(staged_b.active_slot, Some(Slot::A));
        let active_b = promote(&base, Slot::B, &staged_b.sha256).unwrap();
        assert_eq!(active_b.active_slot, Some(Slot::B));
        assert_eq!(active_b.standby_slot, Some(Slot::A));

        let binary_b = slot_binary_path(&root, Slot::B);
        let mut bytes = fs::read(&binary_b).unwrap();
        let pad_index = bytes.iter().position(|byte| *byte == b'P').unwrap();
        bytes[pad_index] = b'Q';
        fs::write(&binary_b, &bytes).unwrap();

        let lock = load_lock(&root);
        let record_b = lock.slots.b.clone().unwrap();
        let verify_error = verify_slot_binary(&root, Slot::B, &record_b).unwrap_err();
        assert!(matches!(
            verify_error,
            SupervisorError::IntegrityFailed(_)
        ));

        let config = RunConfig {
            health_window_ms: 100,
            max_crashes: 2,
            restart_backoff_ms: 10,
            term_grace_ms: 100,
            child_args: Vec::new(),
        };
        let result = run_with_stop_flag(&base, config, Arc::new(AtomicBool::new(false)));
        assert!(result.is_ok(), "run failed: {result:?}");

        let after = load_lock(&root);
        assert_eq!(after.active_slot, Some(Slot::A));
        assert_eq!(after.standby_slot, Some(Slot::B));
        assert!(!after.pending_trial);
        assert_eq!(after.consecutive_failures, 0);
        assert_eq!(
            after.last_rollback_reason.as_deref(),
            Some("active_slot_integrity_failed")
        );
        assert!(a_marker.exists());
        assert!(!sentinel.exists());
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn trial_crash_loop_auto_rolls_back_to_healthy_standby() {
        let base = test_base("e2t2");
        let root = base.join(SUPERVISOR_DIR_NAME);
        let alive = base.join("a_alive");
        let crashes = base.join("b_crashes");
        let src_a = base.join("healthy-a.sh");
        let src_b = base.join("crash-b.sh");
        write_script(
            &src_a,
            &format!(
                "#!/bin/sh\necho alive > '{}'\nsleep 300\n",
                alive.display()
            ),
        );
        write_script(
            &src_b,
            &format!("#!/bin/sh\necho crash >> '{}'\nexit 1\n", crashes.display()),
        );

        let staged_a = stage(&base, &src_a, "a-healthy", None).unwrap();
        assert_eq!(staged_a.slot, Slot::A);
        promote(&base, Slot::A, &staged_a.sha256).unwrap();
        let staged_b = stage(&base, &src_b, "b-crash", None).unwrap();
        assert_eq!(staged_b.slot, Slot::B);
        let promoted_b = promote(&base, Slot::B, &staged_b.sha256).unwrap();
        assert_eq!(promoted_b.active_slot, Some(Slot::B));
        assert_eq!(promoted_b.standby_slot, Some(Slot::A));
        assert!(promoted_b.pending_trial);

        let stop_flag = Arc::new(AtomicBool::new(false));
        let run_flag = stop_flag.clone();
        let run_base = base.clone();
        let handle = thread::spawn(move || {
            let config = RunConfig {
                health_window_ms: 250,
                max_crashes: 2,
                restart_backoff_ms: 20,
                term_grace_ms: 200,
                child_args: Vec::new(),
            };
            run_with_stop_flag(&run_base, config, run_flag)
        });

        let ready = wait_until(Duration::from_secs(6), || {
            load_lock_if_present(&root)
                .ok()
                .flatten()
                .map(|lock| {
                    lock.active_slot == Some(Slot::A)
                        && !lock.pending_trial
                        && lock.consecutive_failures == 0
                        && lock.last_rollback_reason.as_deref() == Some("trial_crash_loop")
                        && lock
                            .slots
                            .a
                            .as_ref()
                            .and_then(|record| record.last_healthy_at_ms)
                            .is_some()
                        && alive.exists()
                })
                .unwrap_or(false)
        });
        assert!(ready, "healthy standby did not commit within timeout");
        stop_flag.store(true, Ordering::SeqCst);
        let result = handle.join().unwrap();
        assert!(result.is_ok(), "supervisor run failed: {result:?}");

        let after = load_lock(&root);
        assert_eq!(after.active_slot, Some(Slot::A));
        assert_eq!(after.standby_slot, Some(Slot::B));
        assert!(!after.pending_trial);
        assert_eq!(after.consecutive_failures, 0);
        assert_eq!(
            after.last_rollback_reason.as_deref(),
            Some("trial_crash_loop")
        );
        let last_healthy = after
            .slots
            .a
            .as_ref()
            .and_then(|record| record.last_healthy_at_ms);
        assert!(last_healthy.is_some());
        let crash_lines = fs::read_to_string(&crashes).unwrap();
        assert_eq!(crash_lines.lines().count(), 2);
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn healthy_trial_commits_new_slot_and_clears_pending_trial() {
        let base = test_base("e2t3");
        let root = base.join(SUPERVISOR_DIR_NAME);
        let alive = base.join("b_alive");
        let src_b = base.join("healthy-b.sh");
        write_script(
            &src_b,
            &format!(
                "#!/bin/sh\necho alive > '{}'\nsleep 300\n",
                alive.display()
            ),
        );
        let staged_b = stage(&base, &src_b, "b-healthy", Some(Slot::B)).unwrap();
        assert_eq!(staged_b.slot, Slot::B);
        let promoted = promote(&base, Slot::B, &staged_b.sha256).unwrap();
        assert_eq!(promoted.active_slot, Some(Slot::B));
        assert!(promoted.pending_trial);

        let stop_flag = Arc::new(AtomicBool::new(false));
        let run_flag = stop_flag.clone();
        let run_base = base.clone();
        let handle = thread::spawn(move || {
            let config = RunConfig {
                health_window_ms: 200,
                max_crashes: 3,
                restart_backoff_ms: 20,
                term_grace_ms: 200,
                child_args: Vec::new(),
            };
            run_with_stop_flag(&run_base, config, run_flag)
        });

        let ready = wait_until(Duration::from_secs(5), || {
            load_lock_if_present(&root)
                .ok()
                .flatten()
                .map(|lock| {
                    lock.active_slot == Some(Slot::B)
                        && !lock.pending_trial
                        && lock.consecutive_failures == 0
                        && lock
                            .slots
                            .b
                            .as_ref()
                            .and_then(|record| record.last_healthy_at_ms)
                            .is_some()
                })
                .unwrap_or(false)
        });
        assert!(ready, "healthy trial did not commit within timeout");
        stop_flag.store(true, Ordering::SeqCst);
        let result = handle.join().unwrap();
        assert!(result.is_ok(), "supervisor run failed: {result:?}");

        let after = load_lock(&root);
        assert_eq!(after.active_slot, Some(Slot::B));
        assert!(!after.pending_trial);
        assert_eq!(after.consecutive_failures, 0);
        assert!(after
            .slots
            .b
            .as_ref()
            .and_then(|record| record.last_healthy_at_ms)
            .is_some());
        assert!(alive.exists());
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn both_slots_broken_fails_closed_without_pingpong() {
        let base = test_base("e2t4");
        let root = base.join(SUPERVISOR_DIR_NAME);
        let crashes_a = base.join("a_crashes");
        let crashes_b = base.join("b_crashes");
        let src_a = base.join("crash-a.sh");
        let src_b = base.join("crash-b.sh");
        write_script(
            &src_a,
            &format!("#!/bin/sh\necho crash >> '{}'\nexit 1\n", crashes_a.display()),
        );
        write_script(
            &src_b,
            &format!("#!/bin/sh\necho crash >> '{}'\nexit 1\n", crashes_b.display()),
        );
        let staged_a = stage(&base, &src_a, "a-crash", None).unwrap();
        assert_eq!(staged_a.slot, Slot::A);
        promote(&base, Slot::A, &staged_a.sha256).unwrap();
        let staged_b = stage(&base, &src_b, "b-crash", None).unwrap();
        assert_eq!(staged_b.slot, Slot::B);
        promote(&base, Slot::B, &staged_b.sha256).unwrap();

        let config = RunConfig {
            health_window_ms: 200,
            max_crashes: 2,
            restart_backoff_ms: 10,
            term_grace_ms: 100,
            child_args: Vec::new(),
        };
        let error = run_with_stop_flag(&base, config, Arc::new(AtomicBool::new(false)))
            .expect_err("both broken slots must fail closed");
        assert!(matches!(error, SupervisorError::RuntimeFailed(_)));
        assert!(error.to_string().contains("fail-closed"));

        let after = load_lock(&root);
        assert_eq!(after.active_slot, Some(Slot::A));
        assert_eq!(after.standby_slot, Some(Slot::B));
        assert_eq!(after.consecutive_failures, 2);
        assert_eq!(
            after.last_rollback_reason.as_deref(),
            Some("trial_crash_loop")
        );
        assert_eq!(
            fs::read_to_string(&crashes_b).unwrap().lines().count(),
            2
        );
        assert_eq!(
            fs::read_to_string(&crashes_a).unwrap().lines().count(),
            2
        );
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn shutdown_reaps_child_process_group_without_orphans() {
        let base = test_base("e2t5");
        let pidfile = base.join("pids");
        let src = base.join("stubborn.sh");
        write_script(
            &src,
            &format!(
                "#!/bin/sh\ntrap '' TERM\necho $$ > '{}'\n/bin/sleep 300 &\necho $! >> '{}'\nwait\n",
                pidfile.display(),
                pidfile.display()
            ),
        );
        let staged = stage(&base, &src, "stubborn-1", None).unwrap();
        assert_eq!(staged.slot, Slot::A);
        promote(&base, Slot::A, &staged.sha256).unwrap();

        let stop_flag = Arc::new(AtomicBool::new(false));
        let run_flag = stop_flag.clone();
        let run_base = base.clone();
        let handle = thread::spawn(move || {
            let config = RunConfig {
                health_window_ms: 5_000,
                max_crashes: 3,
                restart_backoff_ms: 20,
                term_grace_ms: 200,
                child_args: Vec::new(),
            };
            run_with_stop_flag(&run_base, config, run_flag)
        });

        let pids_ready = wait_until(Duration::from_secs(5), || {
            fs::read_to_string(&pidfile)
                .map(|text| text.lines().count() >= 2)
                .unwrap_or(false)
        });
        assert!(pids_ready, "child pidfile was not written");
        let pids_text = fs::read_to_string(&pidfile).unwrap();
        let pids: Vec<u32> = pids_text
            .lines()
            .filter_map(|line| line.trim().parse::<u32>().ok())
            .collect();
        assert_eq!(pids.len(), 2);
        let parent_pid = pids[0];
        let grandchild_pid = pids[1];

        stop_flag.store(true, Ordering::SeqCst);
        let result = handle.join().unwrap();
        assert!(result.is_ok(), "supervisor shutdown failed: {result:?}");

        let gone = wait_until(Duration::from_secs(2), || {
            !Path::new("/proc").join(parent_pid.to_string()).exists()
                && !Path::new("/proc").join(grandchild_pid.to_string()).exists()
        });
        assert!(
            gone,
            "orphaned processes remain: parent={} grandchild={}",
            parent_pid, grandchild_pid
        );
        let _ = fs::remove_dir_all(&base);
    }
}
