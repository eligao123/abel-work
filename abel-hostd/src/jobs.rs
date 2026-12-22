//! Host-side asynchronous job manager for `abel-hostd`.
//!
//! Jobs are persisted under `<state_dir>/jobs/<job_id>/` with a private
//! `meta.json` (atomic temp-file + fsync + rename, mode 0600) and a merged
//! stdout/stderr `output.log` (mode 0600, hard capped at 10 MiB). Commands are
//! always executed from an explicit argv array (never through an implicit
//! shell), inherit only a sanitized environment, and run in their own process
//! group so cancellation, timeout, and emergency stop can tear down the whole
//! process tree without extra crate dependencies.

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::mpsc::{self, RecvTimeoutError};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::watch;

use crate::rpc::{
    ERR_INVALID_REQUEST, ERR_JOB_CWD_DENIED, ERR_JOB_DUPLICATE_CLIENT_KEY, ERR_JOB_INTERNAL,
    ERR_JOB_LIMIT_EXCEEDED, ERR_JOB_NOT_FOUND, ERR_JOB_SPAWN_FAILED, ERR_PREVIEW_MISMATCH,
};
use crate::storage::{hex_encode, random_bytes};

pub const JOBS_DIR_NAME: &str = "jobs";
pub const META_FILE: &str = "meta.json";
pub const META_TMP_FILE: &str = "meta.json.tmp";
pub const LOG_FILE: &str = "output.log";
pub const JOB_SCHEMA: &str = "abel-hostd.job.v1";

pub const DEFAULT_MAX_RUNTIME_SEC: u64 = 1_800;
pub const MIN_RUNTIME_SEC: u64 = 1;
pub const MAX_RUNTIME_SEC_LIMIT: u64 = 7_200;
pub const MAX_ACTIVE_JOBS: usize = 4;
pub const DEFAULT_PREVIEW_TTL_MS: u64 = 120_000;
pub const MAX_LOG_BYTES: u64 = 10 * 1024 * 1024;
pub const DEFAULT_TAIL_BYTES: usize = 16_384;
pub const MIN_TAIL_BYTES: usize = 1;
pub const MAX_TAIL_BYTES: usize = 32_768;
pub const DEFAULT_LIST_LIMIT: usize = 20;
pub const MIN_LIST_LIMIT: usize = 1;
pub const MAX_LIST_LIMIT: usize = 100;
pub const JOB_GC_MAX_AGE_MS: u64 = 7 * 24 * 60 * 60 * 1_000;
pub const JOB_GC_MAX_TOTAL_BYTES: u64 = 200 * 1024 * 1024;
pub const MIN_DEFAULT_MAX_RUNTIME_SEC: u64 = 10;
pub const MAX_DEFAULT_MAX_RUNTIME_SEC: u64 = 7_200;
pub const MIN_MAX_ACTIVE_JOBS: usize = 1;
pub const MAX_MAX_ACTIVE_JOBS: usize = 8;
pub const MIN_MAX_LOG_BYTES: u64 = 1024 * 1024;
pub const MAX_MAX_LOG_BYTES: u64 = 64 * 1024 * 1024;
pub const MIN_DEFAULT_TAIL_BYTES: usize = 1024;
pub const MAX_DEFAULT_TAIL_BYTES: usize = 32_768;
pub const MIN_JOB_GC_MAX_AGE_MS: u64 = 24 * 60 * 60 * 1_000;
pub const MAX_JOB_GC_MAX_AGE_MS: u64 = 30 * 24 * 60 * 60 * 1_000;
pub const MIN_JOB_GC_MAX_TOTAL_BYTES: u64 = 50 * 1024 * 1024;
pub const MAX_JOB_GC_MAX_TOTAL_BYTES: u64 = 1024 * 1024 * 1024;
const TERM_GRACE: Duration = Duration::from_secs(5);
const READER_DRAIN_TIMEOUT: Duration = Duration::from_secs(2);
const WAITER_POLL_INTERVAL: Duration = Duration::from_millis(20);
const MAX_LABEL_CHARS: usize = 128;
const MAX_REASON_CHARS: usize = 256;
const MAX_CLIENT_JOB_KEY_BYTES: usize = 128;
const MAX_JOB_ID_BYTES: usize = 128;

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

#[cfg(unix)]
extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
}

#[cfg(unix)]
const SIGTERM: i32 = 15;
#[cfg(unix)]
const SIGKILL: i32 = 9;

/// Sends `sig` to the isolated process group `pgid` with the native POSIX
/// `kill(2)` syscall. spawn_child creates each child with process_group(0), so
/// `pgid == child.id()`. ESRCH (3) means the group already exited and is
/// treated as idempotent success.
#[cfg(unix)]
fn signal_group(pgid: u32, sig: i32) -> std::io::Result<()> {
    if pgid <= 1 || pgid > i32::MAX as u32 || pgid == std::process::id() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("refusing to signal unsafe pgid={pgid}"),
        ));
    }
    // SAFETY: pgid was validated to be in (1, i32::MAX] and distinct from this
    // process id; spawn_child uses process_group(0) so kill(-pgid, sig) only
    // targets the target child's isolated process group.
    let rc = unsafe { kill(-(pgid as i32), sig) };
    if rc == 0 {
        return Ok(());
    }
    let err = std::io::Error::last_os_error();
    if err.raw_os_error() == Some(3) {
        Ok(())
    } else {
        Err(err)
    }
}

pub fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum JobError {
    NotFound,
    LimitExceeded,
    CwdDenied(String),
    PreviewMismatch(String),
    DuplicateClientKey { existing_job_id: String },
    InvalidRequest(String),
    SpawnFailed(String),
    Internal(String),
}

impl JobError {
    pub fn code(&self) -> &'static str {
        match self {
            JobError::NotFound => ERR_JOB_NOT_FOUND,
            JobError::LimitExceeded => ERR_JOB_LIMIT_EXCEEDED,
            JobError::CwdDenied(_) => ERR_JOB_CWD_DENIED,
            JobError::PreviewMismatch(_) => ERR_PREVIEW_MISMATCH,
            JobError::DuplicateClientKey { .. } => ERR_JOB_DUPLICATE_CLIENT_KEY,
            JobError::InvalidRequest(_) => ERR_INVALID_REQUEST,
            JobError::SpawnFailed(_) => ERR_JOB_SPAWN_FAILED,
            JobError::Internal(_) => ERR_JOB_INTERNAL,
        }
    }

    pub fn message(&self) -> String {
        match self {
            JobError::NotFound => "job was not found".to_string(),
            JobError::LimitExceeded => "active job concurrency limit reached".to_string(),
            JobError::CwdDenied(reason) => reason.clone(),
            JobError::PreviewMismatch(reason) => reason.clone(),
            JobError::DuplicateClientKey { existing_job_id } => format!(
                "client_job_key already exists as {existing_job_id}; use job.status with client_job_key to reconcile"
            ),
            JobError::InvalidRequest(reason) => reason.clone(),
            JobError::SpawnFailed(reason) => reason.clone(),
            JobError::Internal(reason) => reason.clone(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum JobState {
    Starting,
    Running,
    Canceling,
    Succeeded,
    Failed,
    Canceled,
    TimedOut,
    KilledByEstop,
    HostdRestarted,
}

impl JobState {
    pub fn is_terminal(self) -> bool {
        matches!(
            self,
            JobState::Succeeded
                | JobState::Failed
                | JobState::Canceled
                | JobState::TimedOut
                | JobState::KilledByEstop
                | JobState::HostdRestarted
        )
    }

    pub fn as_str(self) -> &'static str {
        match self {
            JobState::Starting => "STARTING",
            JobState::Running => "RUNNING",
            JobState::Canceling => "CANCELING",
            JobState::Succeeded => "SUCCEEDED",
            JobState::Failed => "FAILED",
            JobState::Canceled => "CANCELED",
            JobState::TimedOut => "TIMED_OUT",
            JobState::KilledByEstop => "KILLED_BY_ESTOP",
            JobState::HostdRestarted => "HOSTD_RESTARTED",
        }
    }
}

fn default_schema() -> String {
    JOB_SCHEMA.to_string()
}

fn default_max_runtime_sec() -> u64 {
    DEFAULT_MAX_RUNTIME_SEC
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct JobMeta {
    #[serde(default = "default_schema")]
    pub schema: String,
    #[serde(default)]
    pub job_id: String,
    #[serde(default)]
    pub client_job_key: String,
    pub state: JobState,
    #[serde(default)]
    pub label: Option<String>,
    #[serde(default)]
    pub cwd: String,
    #[serde(default = "default_max_runtime_sec")]
    pub max_runtime_sec: u64,
    #[serde(default)]
    pub started_at_ms: u64,
    #[serde(default)]
    pub updated_at_ms: u64,
    #[serde(default)]
    pub ended_at_ms: Option<u64>,
    #[serde(default)]
    pub exit_code: Option<i32>,
    #[serde(default)]
    pub termination_reason: Option<String>,
    #[serde(default)]
    pub log_bytes: u64,
    #[serde(default)]
    pub log_truncated: bool,
}

#[derive(Debug, Clone)]
pub struct JobConfig {
    /// Explicit allowed cwd roots. When `None`, `ABEL_HOSTD_ALLOWED_ROOTS`
    /// (if non-empty) overrides the default of user HOME + state_dir.
    pub allowed_roots: Option<Vec<PathBuf>>,
    pub preview_ttl_ms: u64,
    pub max_active_jobs: usize,
    pub default_max_runtime_sec: u64,
    pub max_log_bytes: u64,
    pub default_tail_bytes: usize,
    pub job_gc_max_age_ms: u64,
    pub job_gc_max_total_bytes: u64,
}

impl Default for JobConfig {
    fn default() -> Self {
        Self {
            allowed_roots: None,
            preview_ttl_ms: DEFAULT_PREVIEW_TTL_MS,
            max_active_jobs: MAX_ACTIVE_JOBS,
            default_max_runtime_sec: DEFAULT_MAX_RUNTIME_SEC,
            max_log_bytes: MAX_LOG_BYTES,
            default_tail_bytes: DEFAULT_TAIL_BYTES,
            job_gc_max_age_ms: JOB_GC_MAX_AGE_MS,
            job_gc_max_total_bytes: JOB_GC_MAX_TOTAL_BYTES,
        }
    }
}

impl JobConfig {
    pub(crate) fn clamped(mut self) -> Self {
        self.max_active_jobs = self
            .max_active_jobs
            .clamp(MIN_MAX_ACTIVE_JOBS, MAX_MAX_ACTIVE_JOBS);
        self.default_max_runtime_sec = self
            .default_max_runtime_sec
            .clamp(MIN_DEFAULT_MAX_RUNTIME_SEC, MAX_DEFAULT_MAX_RUNTIME_SEC);
        self.max_log_bytes = self
            .max_log_bytes
            .clamp(MIN_MAX_LOG_BYTES, MAX_MAX_LOG_BYTES);
        self.default_tail_bytes = self
            .default_tail_bytes
            .clamp(MIN_DEFAULT_TAIL_BYTES, MAX_DEFAULT_TAIL_BYTES);
        self.job_gc_max_age_ms = self
            .job_gc_max_age_ms
            .clamp(MIN_JOB_GC_MAX_AGE_MS, MAX_JOB_GC_MAX_AGE_MS);
        self.job_gc_max_total_bytes = self
            .job_gc_max_total_bytes
            .clamp(MIN_JOB_GC_MAX_TOTAL_BYTES, MAX_JOB_GC_MAX_TOTAL_BYTES);
        self
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct PreviewResult {
    pub preview_token: String,
    pub args_sha256: String,
    pub cwd: String,
    pub max_runtime_sec: u64,
    pub expires_at_ms: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct StartResult {
    pub job_id: String,
    pub client_job_key: String,
    pub state: String,
    pub started_at_ms: u64,
    pub max_runtime_sec: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct StatusView {
    pub job_id: String,
    pub client_job_key: String,
    pub state: String,
    pub started_at_ms: u64,
    pub updated_at_ms: u64,
    pub ended_at_ms: Option<u64>,
    pub exit_code: Option<i32>,
    pub termination_reason: Option<String>,
    pub log_bytes: u64,
    pub log_truncated: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct TailResult {
    pub job_id: String,
    pub state: String,
    pub offset: u64,
    pub next_offset: u64,
    pub chunk: String,
    pub eof: bool,
    pub log_truncated: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct CancelResult {
    pub job_id: String,
    pub state: String,
    pub already_terminal: bool,
    pub ended_at_ms: Option<u64>,
}

#[derive(Debug, Clone, Serialize)]
pub struct JobListEntry {
    pub job_id: String,
    pub client_job_key: String,
    pub state: String,
    pub label: Option<String>,
    pub started_at_ms: u64,
    pub updated_at_ms: u64,
    pub ended_at_ms: Option<u64>,
    pub exit_code: Option<i32>,
    pub termination_reason: Option<String>,
    pub max_runtime_sec: u64,
    pub log_bytes: u64,
    pub log_truncated: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct ListResult {
    pub jobs: Vec<JobListEntry>,
}

#[derive(Clone)]
struct JobRecord {
    meta: JobMeta,
    dir: PathBuf,
    log_path: PathBuf,
}

struct PreviewGrant {
    peer: Option<String>,
    args_sha256: String,
    expires_at_ms: u64,
}

struct LogSink {
    file: File,
    bytes: u64,
    truncated: bool,
    max_bytes: u64,
    /// Monotonic version bumped whenever new bytes are written or the job
    /// reaches a terminal state; drives `JobManager::subscribe` wakeups.
    version_tx: watch::Sender<u64>,
}

impl LogSink {
    fn append(&mut self, data: &[u8]) {
        if self.bytes >= self.max_bytes {
            self.truncated = true;
            return;
        }
        let remaining = (self.max_bytes - self.bytes) as usize;
        let overflow = data.len() > remaining;
        let chunk = if overflow { &data[..remaining] } else { data };
        if !chunk.is_empty() && self.file.write_all(chunk).is_ok() {
            self.bytes += chunk.len() as u64;
            self.bump_version();
        }
        if overflow {
            self.truncated = true;
        }
    }

    fn bump_version(&self) {
        // `send_modify` never blocks and never fails when receivers drop.
        self.version_tx.send_modify(|version| {
            *version = version.wrapping_add(1);
        });
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum StopKind {
    Canceled,
    TimedOut,
    Estop,
}

impl StopKind {
    fn terminal_state(self) -> JobState {
        match self {
            StopKind::Canceled => JobState::Canceled,
            StopKind::TimedOut => JobState::TimedOut,
            StopKind::Estop => JobState::KilledByEstop,
        }
    }
}

#[derive(Debug, Clone)]
struct RequestedStop {
    kind: StopKind,
    reason: String,
}

struct JobRuntime {
    #[cfg(unix)]
    pgid: i32,
    #[cfg(not(unix))]
    pid: u32,
    child: Mutex<Child>,
    requested: Mutex<Option<RequestedStop>>,
    escalation_started: Mutex<bool>,
    finished: Mutex<bool>,
    finished_cv: Condvar,
    log: Arc<Mutex<LogSink>>,
}

impl JobRuntime {
    fn request_kind(&self) -> Option<StopKind> {
        lock(&self.requested).as_ref().map(|stop| stop.kind)
    }

    fn wait_finished(&self, timeout: Duration) -> bool {
        let guard = lock(&self.finished);
        if *guard {
            return true;
        }
        let (guard, _) = self
            .finished_cv
            .wait_timeout(guard, timeout)
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *guard
    }

    fn mark_finished(&self) {
        let mut guard = lock(&self.finished);
        *guard = true;
        self.finished_cv.notify_all();
    }
}

#[derive(Default)]
struct State {
    jobs: HashMap<String, JobRecord>,
    by_client_key: HashMap<String, String>,
    runtimes: HashMap<String, Arc<JobRuntime>>,
    previews: HashMap<String, PreviewGrant>,
}

impl State {
    /// I2: every non-terminal job in `jobs` has a runtime entry, and every
    /// runtime entry has a matching non-terminal job in `jobs`.
    fn debug_assert_invariants(&self) {
        for (job_id, record) in &self.jobs {
            if !record.meta.state.is_terminal() {
                debug_assert!(
                    self.runtimes.contains_key(job_id),
                    "I2 violated: non-terminal job {job_id} ({}) has no runtime",
                    record.meta.state.as_str()
                );
            }
        }
        for job_id in self.runtimes.keys() {
            let matched = matches!(
                self.jobs.get(job_id),
                Some(record) if !record.meta.state.is_terminal()
            );
            debug_assert!(
                matched,
                "I2 violated: runtime {job_id} has no matching non-terminal job"
            );
        }
    }
}

/// Removes both halves of a failed start while the state lock is held. The
/// caller must drop the state lock before signaling/reaping the child.
fn rollback_started_job_locked(state: &mut State, job_id: &str, client_key: &str) {
    state.runtimes.remove(job_id);
    state.jobs.remove(job_id);
    if state.by_client_key.get(client_key).map(String::as_str) == Some(job_id) {
        state.by_client_key.remove(client_key);
    }
    state.debug_assert_invariants();
}

/// I3: runs only after the state lock is released. SIGKILLs the whole process
/// group and reaps the direct child so no dirty state or zombie remains.
fn kill_unregistered_child_outside_state(runtime: &JobRuntime) {
    send_group_kill(runtime);
    let mut child = lock(&runtime.child);
    let _ = child.wait();
}

struct Inner {
    state_dir: PathBuf,
    jobs_dir: PathBuf,
    config: JobConfig,
    state: Mutex<State>,
}

#[derive(Clone)]
pub struct JobManager {
    inner: Arc<Inner>,
    /// Test-only deterministic seam executed while `Inner::state` is held,
    /// after spawn_child succeeds and before the job/runtime entries are
    /// inserted. Concurrent tests each own a separate JobManager instance.
    #[cfg(test)]
    spawn_hook: Option<Arc<dyn Fn(&Child) + Send + Sync>>,
}

/// Lock ordering (must stay one-way for hostd job lifecycle):
/// `Inner::state` is acquired first and released before any blocking process
/// operation (`signal_group`, `child.kill`, `wait_finished`, or locking
/// `JobRuntime::child`). The state lock never spans process kill/wait.
/// Leaf runtime mutexes (`requested`, `escalation_started`, `log`) may be
/// acquired while holding `Inner::state`; never acquire `Inner::state` while
/// holding a runtime mutex.
#[cfg(test)]
impl JobManager {
    pub(crate) fn set_spawn_hook(&mut self, hook: Arc<dyn Fn(&Child) + Send + Sync>) {
        self.spawn_hook = Some(hook);
    }

    pub(crate) fn runtime_invariant_snapshot(&self) -> (Vec<String>, Vec<String>) {
        let state = lock(&self.inner.state);
        let mut nonterminal: Vec<String> = state
            .jobs
            .values()
            .filter(|record| !record.meta.state.is_terminal())
            .map(|record| record.meta.job_id.clone())
            .collect();
        let mut runtimes: Vec<String> = state.runtimes.keys().cloned().collect();
        nonterminal.sort();
        runtimes.sort();
        (nonterminal, runtimes)
    }
}

struct ValidatedRequest {
    argv: Vec<String>,
    cwd: String,
    max_runtime_sec: u64,
    label: Option<String>,
    args_sha256: String,
}

enum StopOutcome {
    AlreadyTerminal,
    Signaled,
}

fn ensure_private_dir(path: &Path) -> Result<(), String> {
    fs::create_dir_all(path).map_err(|_| "failed to create jobs directory".to_string())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))
            .map_err(|_| "failed to set jobs directory permissions".to_string())?;
    }
    Ok(())
}

fn create_private_file(path: &Path) -> Result<File, String> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let file = options
        .open(path)
        .map_err(|_| "failed to create job file".to_string())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o600))
            .map_err(|_| "failed to set job file permissions".to_string())?;
    }
    Ok(file)
}

fn write_meta_atomic(dir: &Path, meta: &JobMeta) -> Result<(), String> {
    let mut encoded =
        serde_json::to_vec_pretty(meta).map_err(|_| "failed to serialize meta.json".to_string())?;
    encoded.push(b'\n');
    let tmp_path = dir.join(META_TMP_FILE);
    let mut options = OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options
        .open(&tmp_path)
        .map_err(|_| "failed to open meta.json.tmp".to_string())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600))
            .map_err(|_| "failed to set meta.json.tmp permissions".to_string())?;
    }
    file.write_all(&encoded)
        .map_err(|_| "failed to write meta.json.tmp".to_string())?;
    file.sync_all()
        .map_err(|_| "failed to sync meta.json.tmp".to_string())?;
    drop(file);
    fs::rename(&tmp_path, dir.join(META_FILE))
        .map_err(|_| "failed to atomically replace meta.json".to_string())?;
    #[cfg(unix)]
    if let Ok(dir_file) = File::open(dir) {
        let _ = dir_file.sync_all();
    }
    Ok(())
}

fn is_valid_job_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= MAX_JOB_ID_BYTES
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
}

fn sanitize_label(label: &str) -> Option<String> {
    let cleaned: String = label.chars().filter(|ch| !ch.is_control()).collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        return None;
    }
    let limited: String = trimmed.chars().take(MAX_LABEL_CHARS).collect();
    Some(limited)
}

fn sanitize_reason(reason: &str) -> String {
    let cleaned: String = reason.chars().filter(|ch| !ch.is_control()).collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        "canceled".to_string()
    } else {
        trimmed.chars().take(MAX_REASON_CHARS).collect()
    }
}

fn validate_client_job_key(key: &str) -> Result<String, JobError> {
    let trimmed = key.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_CLIENT_JOB_KEY_BYTES
        || trimmed.chars().any(char::is_control)
    {
        return Err(JobError::InvalidRequest(
            "client_job_key must be 1..=128 non-control bytes".to_string(),
        ));
    }
    Ok(trimmed.to_string())
}

pub fn is_sensitive_env_key(key: &str) -> bool {
    let upper = key.to_ascii_uppercase();
    const NEEDLES: [&str; 6] = [
        "KEY",
        "TOKEN",
        "SECRET",
        "PASSWORD",
        "PASSWD",
        "CREDENTIAL",
    ];
    if NEEDLES.iter().any(|needle| upper.contains(needle)) {
        return true;
    }
    const PREFIXES: [&str; 10] = [
        "AWS_",
        "GITHUB_TOKEN",
        "OPENAI_",
        "ANTHROPIC_",
        "GEMINI_",
        "AZURE_",
        "GOOGLE_API",
        "DEEPSEEK_",
        "MOONSHOT_",
        "DASHSCOPE_",
    ];
    PREFIXES.iter().any(|prefix| upper.starts_with(prefix)) || upper.contains("PRIVATE")
}

fn spawn_child(argv: &[String], cwd: &str) -> Result<Child, String> {
    let mut command = Command::new(&argv[0]);
    command.args(&argv[1..]);
    command.current_dir(cwd);
    command.stdin(Stdio::null());
    command.stdout(Stdio::piped());
    command.stderr(Stdio::piped());
    command.env_clear();
    for (key, value) in std::env::vars_os() {
        let key_text = key.to_string_lossy();
        if !is_sensitive_env_key(&key_text) {
            command.env(key, value);
        }
    }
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
    command
        .spawn()
        .map_err(|error| format!("failed to spawn process: {error}"))
}

fn spawn_log_reader<R: Read + Send + 'static>(
    mut reader: R,
    log: Arc<Mutex<LogSink>>,
    done: mpsc::Sender<()>,
) {
    std::thread::spawn(move || {
        let mut buffer = [0u8; 8192];
        loop {
            match reader.read(&mut buffer) {
                Ok(0) => break,
                Ok(count) => {
                    let mut sink = lock(&log);
                    sink.append(&buffer[..count]);
                }
                Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(_) => break,
            }
        }
        let _ = done.send(());
    });
}

#[cfg(unix)]
fn send_group_term(runtime: &JobRuntime) {
    if signal_group(runtime.pgid as u32, SIGTERM).is_err() {
        let mut child = lock(&runtime.child);
        let _ = child.kill();
    }
}

#[cfg(unix)]
fn send_group_kill(runtime: &JobRuntime) {
    if signal_group(runtime.pgid as u32, SIGKILL).is_err() {
        let mut child = lock(&runtime.child);
        let _ = child.kill();
    }
}

#[cfg(windows)]
fn send_group_term(runtime: &JobRuntime) {
    let pid = runtime.pid.to_string();
    let _ = Command::new("taskkill")
        .args(["/PID", pid.as_str(), "/T"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
}

#[cfg(windows)]
fn send_group_kill(runtime: &JobRuntime) {
    let pid = runtime.pid.to_string();
    let _ = Command::new("taskkill")
        .args(["/PID", pid.as_str(), "/T", "/F"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
    let mut child = lock(&runtime.child);
    let _ = child.kill();
}

#[cfg(not(any(unix, windows)))]
fn send_group_term(runtime: &JobRuntime) {
    let mut child = lock(&runtime.child);
    let _ = child.kill();
}

#[cfg(not(any(unix, windows)))]
fn send_group_kill(runtime: &JobRuntime) {
    let mut child = lock(&runtime.child);
    let _ = child.kill();
}

fn trim_incomplete_utf8_tail(buffer: &[u8]) -> usize {
    match std::str::from_utf8(buffer) {
        Ok(_) => buffer.len(),
        Err(error) => {
            if error.error_len().is_none() {
                error.valid_up_to()
            } else {
                buffer.len()
            }
        }
    }
}

fn dir_size(path: &Path) -> u64 {
    let Ok(metadata) = fs::symlink_metadata(path) else {
        return 0;
    };
    if metadata.is_file() {
        return metadata.len();
    }
    if !metadata.is_dir() {
        return 0;
    }
    let mut total = 0u64;
    if let Ok(entries) = fs::read_dir(path) {
        for entry in entries.flatten() {
            total = total.saturating_add(dir_size(&entry.path()));
        }
    }
    total
}

fn delete_record(state: &mut State, job_id: &str) -> bool {
    let Some(record) = state.jobs.remove(job_id) else {
        return false;
    };
    debug_assert!(
        !state.runtimes.contains_key(job_id),
        "I2 violated: GC saw a runtime for terminal job {job_id}"
    );
    state.runtimes.remove(job_id);
    if state.by_client_key.get(&record.meta.client_job_key) == Some(&record.meta.job_id) {
        state.by_client_key.remove(&record.meta.client_job_key);
    }
    let _ = fs::remove_dir_all(&record.dir);
    true
}

fn load_record_from_dir(dir: &Path, dir_name: &str) -> Option<JobRecord> {
    let meta_path = dir.join(META_FILE);
    let raw = fs::read_to_string(&meta_path).ok()?;
    let mut meta: JobMeta = serde_json::from_str(&raw).ok()?;
    meta.job_id = dir_name.to_string();
    Some(JobRecord {
        log_path: dir.join(LOG_FILE),
        dir: dir.to_path_buf(),
        meta,
    })
}

fn read_job_dirs(jobs_dir: &Path) -> Result<Vec<(String, PathBuf)>, String> {
    let mut dirs = Vec::new();
    let entries = fs::read_dir(jobs_dir).map_err(|_| "failed to read jobs directory".to_string())?;
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_dir() {
            continue;
        }
        let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
            continue;
        };
        if !is_valid_job_id(name) {
            continue;
        }
        if path.join(META_FILE).is_file() {
            dirs.push((name.to_string(), path));
        }
    }
    Ok(dirs)
}

/// Scans persisted jobs and atomically rewrites any job left in an active state
/// from a previous daemon instance into the terminal `HOSTD_RESTARTED` state.
pub fn reconcile_on_boot(state_dir: &Path) -> Result<usize, String> {
    let jobs_dir = state_dir.join(JOBS_DIR_NAME);
    if !jobs_dir.is_dir() {
        return Ok(0);
    }
    let mut reconciled = 0usize;
    for (dir_name, path) in read_job_dirs(&jobs_dir)? {
        let Some(record) = load_record_from_dir(&path, &dir_name) else {
            continue;
        };
        if record.meta.state.is_terminal() {
            continue;
        }
        let mut meta = record.meta;
        let now = now_unix_ms();
        meta.state = JobState::HostdRestarted;
        meta.updated_at_ms = now;
        meta.ended_at_ms = Some(now);
        meta.termination_reason = Some("hostd_restarted".to_string());
        meta.exit_code = None;
        write_meta_atomic(&path, &meta)?;
        reconciled += 1;
    }
    Ok(reconciled)
}

impl JobManager {
    pub fn new(state_dir: PathBuf) -> Result<Self, String> {
        Self::with_config(state_dir, JobConfig::default())
    }

    pub fn with_allowed_roots(state_dir: PathBuf, allowed_roots: Vec<PathBuf>) -> Result<Self, String> {
        Self::with_config(
            state_dir,
            JobConfig {
                allowed_roots: Some(allowed_roots),
                ..JobConfig::default()
            },
        )
    }

    pub fn with_config(state_dir: PathBuf, config: JobConfig) -> Result<Self, String> {
        let config = config.clamped();
        let jobs_dir = state_dir.join(JOBS_DIR_NAME);
        ensure_private_dir(&jobs_dir)?;
        reconcile_on_boot(&state_dir)?;
        let inner = Arc::new(Inner {
            state_dir,
            jobs_dir,
            config,
            state: Mutex::new(State::default()),
        });
        {
            let mut state = lock(&inner.state);
            for (dir_name, path) in read_job_dirs(&inner.jobs_dir)? {
                if let Some(record) = load_record_from_dir(&path, &dir_name) {
                    if !record.meta.client_job_key.is_empty() {
                        state
                            .by_client_key
                            .insert(record.meta.client_job_key.clone(), record.meta.job_id.clone());
                    }
                    state.jobs.insert(record.meta.job_id.clone(), record);
                }
            }
            inner.gc_locked(&mut state);
        }
        Ok(Self {
            inner,
            #[cfg(test)]
            spawn_hook: None,
        })
    }

    pub(crate) fn degraded(state_dir: PathBuf) -> Self {
        let jobs_dir = state_dir.join(JOBS_DIR_NAME);
        Self {
            inner: Arc::new(Inner {
                state_dir,
                jobs_dir,
                config: JobConfig::default(),
                state: Mutex::new(State::default()),
            }),
            #[cfg(test)]
            spawn_hook: None,
        }
    }

    pub fn state_dir(&self) -> &Path {
        &self.inner.state_dir
    }

    fn effective_allowed_roots(&self) -> Vec<PathBuf> {
        if let Some(roots) = &self.inner.config.allowed_roots {
            return roots
                .iter()
                .filter_map(|root| fs::canonicalize(root).ok())
                .collect();
        }
        if let Some(raw) = std::env::var_os("ABEL_HOSTD_ALLOWED_ROOTS") {
            if !raw.is_empty() {
                let configured: Vec<PathBuf> = std::env::split_paths(&raw)
                    .filter(|path| !path.as_os_str().is_empty())
                    .collect();
                if !configured.is_empty() {
                    return configured
                        .iter()
                        .filter_map(|root| fs::canonicalize(root).ok())
                        .collect();
                }
            }
        }
        let mut roots = Vec::new();
        if let Some(home) = std::env::var_os("HOME").or_else(|| std::env::var_os("USERPROFILE")) {
            if !home.is_empty() {
                if let Ok(canonical) = fs::canonicalize(PathBuf::from(home)) {
                    roots.push(canonical);
                }
            }
        }
        if let Ok(canonical) = fs::canonicalize(&self.inner.state_dir) {
            roots.push(canonical);
        }
        roots
    }

    fn validate_request(
        &self,
        argv: &[String],
        cwd: &str,
        max_runtime_sec: Option<u64>,
        label: Option<&str>,
        enforce_allowed_roots: bool,
    ) -> Result<ValidatedRequest, JobError> {
        if argv.is_empty() {
            return Err(JobError::InvalidRequest(
                "argv must be a non-empty array of strings".to_string(),
            ));
        }
        if argv[0].trim().is_empty() {
            return Err(JobError::InvalidRequest(
                "argv[0] must be a non-empty executable path".to_string(),
            ));
        }
        if argv.iter().any(|arg| arg.contains('\0')) {
            return Err(JobError::InvalidRequest(
                "argv must not contain NUL bytes".to_string(),
            ));
        }
        let trimmed_cwd = cwd.trim();
        if trimmed_cwd.is_empty() {
            return Err(JobError::CwdDenied("cwd must not be empty".to_string()));
        }
        let canonical = fs::canonicalize(trimmed_cwd)
            .map_err(|_| JobError::CwdDenied("cwd does not exist or cannot be resolved".to_string()))?;
        if !canonical.is_dir() {
            return Err(JobError::CwdDenied(
                "cwd does not resolve to a directory".to_string(),
            ));
        }
        let canonical_text = canonical
            .to_str()
            .ok_or_else(|| JobError::CwdDenied("cwd is not valid UTF-8".to_string()))?
            .to_string();
        if enforce_allowed_roots && !self.cwd_is_allowed(&canonical) {
            return Err(JobError::CwdDenied(
                "cwd is outside the allowed root whitelist".to_string(),
            ));
        }
        let default_runtime = self
            .inner
            .config
            .default_max_runtime_sec
            .clamp(MIN_DEFAULT_MAX_RUNTIME_SEC, MAX_DEFAULT_MAX_RUNTIME_SEC);
        let effective_runtime = max_runtime_sec
            .unwrap_or(default_runtime)
            .clamp(MIN_RUNTIME_SEC, MAX_RUNTIME_SEC_LIMIT);
        let sanitized_label = label.and_then(sanitize_label);
        let args_sha256 = compute_args_sha256(argv, &canonical_text, effective_runtime)?;
        Ok(ValidatedRequest {
            argv: argv.to_vec(),
            cwd: canonical_text,
            max_runtime_sec: effective_runtime,
            label: sanitized_label,
            args_sha256,
        })
    }

    fn cwd_is_allowed(&self, canonical: &Path) -> bool {
        let roots = self.effective_allowed_roots();
        roots
            .iter()
            .any(|root| canonical == root || canonical.starts_with(root))
    }

    pub fn preview(
        &self,
        peer: Option<&str>,
        argv: &[String],
        cwd: &str,
        max_runtime_sec: Option<u64>,
        label: Option<&str>,
    ) -> Result<PreviewResult, JobError> {
        let validated = self.validate_request(argv, cwd, max_runtime_sec, label, true)?;
        let token_bytes = random_bytes::<32>().map_err(JobError::Internal)?;
        let token = hex_encode(&token_bytes);
        let now = now_unix_ms();
        let expires_at_ms = now.saturating_add(self.inner.config.preview_ttl_ms);
        let mut state = lock(&self.inner.state);
        state.previews.retain(|_, grant| grant.expires_at_ms > now);
        state.previews.insert(
            token.clone(),
            PreviewGrant {
                peer: peer.map(str::to_string),
                args_sha256: validated.args_sha256.clone(),
                expires_at_ms,
            },
        );
        Ok(PreviewResult {
            preview_token: token,
            args_sha256: validated.args_sha256,
            cwd: validated.cwd,
            max_runtime_sec: validated.max_runtime_sec,
            expires_at_ms,
        })
    }

    pub fn start(
        &self,
        peer: Option<&str>,
        preview_token: &str,
        client_job_key: &str,
        argv: &[String],
        cwd: &str,
        max_runtime_sec: Option<u64>,
        label: Option<&str>,
    ) -> Result<StartResult, JobError> {
        let key = validate_client_job_key(client_job_key)?;
        // Validate argv/cwd canonicalization first, but decide the preview
        // token binding before enforcing the root whitelist so tampered cwd
        // values surface as PREVIEW_MISMATCH.
        let validated = self.validate_request(argv, cwd, max_runtime_sec, label, false)?;
        let mut state = lock(&self.inner.state);
        let now = now_unix_ms();
        let token = preview_token.trim();
        if token.is_empty() {
            return Err(JobError::PreviewMismatch(
                "preview_token is missing".to_string(),
            ));
        }
        let Some(grant) = state.previews.get(token) else {
            return Err(JobError::PreviewMismatch(
                "preview_token is unknown or already consumed".to_string(),
            ));
        };
        if grant.expires_at_ms <= now {
            state.previews.remove(token);
            return Err(JobError::PreviewMismatch(
                "preview_token has expired".to_string(),
            ));
        }
        if grant.peer.as_deref() != peer {
            return Err(JobError::PreviewMismatch(
                "preview_token is bound to a different peer".to_string(),
            ));
        }
        if grant.args_sha256 != validated.args_sha256 {
            return Err(JobError::PreviewMismatch(
                "preview_token does not match argv, cwd, or max_runtime_sec".to_string(),
            ));
        }
        // Single use: consume atomically as soon as verification passes.
        state.previews.remove(token);

        if !self.cwd_is_allowed(&PathBuf::from(&validated.cwd)) {
            return Err(JobError::CwdDenied(
                "cwd is outside the allowed root whitelist".to_string(),
            ));
        }

        if let Some(existing_job_id) = state.by_client_key.get(&key) {
            return Err(JobError::DuplicateClientKey {
                existing_job_id: existing_job_id.clone(),
            });
        }
        let active_count = state
            .jobs
            .values()
            .filter(|record| !record.meta.state.is_terminal())
            .count();
        if active_count >= self.inner.config.max_active_jobs {
            return Err(JobError::LimitExceeded);
        }

        self.inner.gc_locked(&mut state);

        let job_id = self.inner.generate_job_id(&state)?;
        let dir = self.inner.jobs_dir.join(&job_id);
        ensure_private_dir(&dir).map_err(JobError::Internal)?;
        let log_path = dir.join(LOG_FILE);
        let log_file = create_private_file(&log_path).map_err(JobError::Internal)?;
        let (version_tx, _) = watch::channel(0u64);
        let log = Arc::new(Mutex::new(LogSink {
            file: log_file,
            bytes: 0,
            truncated: false,
            max_bytes: self.inner.config.max_log_bytes,
            version_tx,
        }));
        let started_at_ms = now_unix_ms();
        let mut meta = JobMeta {
            schema: JOB_SCHEMA.to_string(),
            job_id: job_id.clone(),
            client_job_key: key.clone(),
            state: JobState::Starting,
            label: validated.label.clone(),
            cwd: validated.cwd.clone(),
            max_runtime_sec: validated.max_runtime_sec,
            started_at_ms,
            updated_at_ms: started_at_ms,
            ended_at_ms: None,
            exit_code: None,
            termination_reason: None,
            log_bytes: 0,
            log_truncated: false,
        };

        let mut child = match spawn_child(&validated.argv, &validated.cwd) {
            Ok(child) => child,
            Err(error) => {
                {
                    let mut sink = lock(&log);
                    sink.append(format!("spawn failed: {error}\n").as_bytes());
                }
                let (log_bytes, log_truncated) = {
                    let sink = lock(&log);
                    (sink.bytes, sink.truncated)
                };
                let ended = now_unix_ms();
                meta.state = JobState::Failed;
                meta.updated_at_ms = ended;
                meta.ended_at_ms = Some(ended);
                meta.termination_reason = Some("spawn_failed".to_string());
                meta.log_bytes = log_bytes;
                meta.log_truncated = log_truncated;
                let _ = write_meta_atomic(&dir, &meta);
                state.by_client_key.insert(key, job_id.clone());
                state.jobs.insert(
                    job_id,
                    JobRecord {
                        meta,
                        dir,
                        log_path,
                    },
                );
                state.debug_assert_invariants();
                return Err(JobError::SpawnFailed(error));
            }
        };

        #[cfg(test)]
        if let Some(hook) = self.spawn_hook.as_ref() {
            hook(&child);
        }

        let pid = child.id();
        let stdout = child.stdout.take();
        let stderr = child.stderr.take();
        let runtime = Arc::new(JobRuntime {
            #[cfg(unix)]
            pgid: pid as i32,
            #[cfg(not(unix))]
            pid,
            child: Mutex::new(child),
            requested: Mutex::new(None),
            escalation_started: Mutex::new(false),
            finished: Mutex::new(false),
            finished_cv: Condvar::new(),
            log: log.clone(),
        });

        // I1: publish jobs + runtimes + client-key index in the same state-lock
        // critical section; concurrent observers see all entries or none.
        state.by_client_key.insert(key.clone(), job_id.clone());
        state.jobs.insert(
            job_id.clone(),
            JobRecord {
                meta: meta.clone(),
                dir: dir.clone(),
                log_path: log_path.clone(),
            },
        );
        state.runtimes.insert(job_id.clone(), runtime.clone());
        state.debug_assert_invariants();

        // Scheme A: both Starting and Running meta writes stay inside the
        // state lock (local atomic rename only, no process blocking). This
        // prevents a late STARTING write from overwriting a concurrent
        // CANCELED / KILLED_BY_ESTOP terminal meta after lock release.
        if let Err(error) = write_meta_atomic(&dir, &meta) {
            rollback_started_job_locked(&mut *state, &job_id, &key);
            drop(state);
            kill_unregistered_child_outside_state(&runtime);
            let _ = fs::remove_dir_all(&dir);
            return Err(JobError::Internal(error));
        }
        let updated = now_unix_ms();
        meta.state = JobState::Running;
        meta.updated_at_ms = updated;
        if let Err(error) = write_meta_atomic(&dir, &meta) {
            rollback_started_job_locked(&mut *state, &job_id, &key);
            drop(state);
            kill_unregistered_child_outside_state(&runtime);
            let _ = fs::remove_dir_all(&dir);
            return Err(JobError::Internal(error));
        }
        if let Some(record) = state.jobs.get_mut(&job_id) {
            record.meta = meta.clone();
        }
        state.debug_assert_invariants();
        drop(state);

        let (done_tx, done_rx) = mpsc::channel::<()>();
        if let Some(reader) = stdout {
            spawn_log_reader(reader, log.clone(), done_tx.clone());
        } else {
            let _ = done_tx.send(());
        }
        if let Some(reader) = stderr {
            spawn_log_reader(reader, log.clone(), done_tx);
        }

        let waiter_manager = self.clone();
        // I4: the waiter owns an independent Arc clone of JobRuntime, so
        // removing the state.runtimes entry in finalize_job / force_finalize /
        // GC can never drop the Child handle before this waiter reaps it.
        let waiter_runtime = runtime.clone();
        let waiter_job_id = job_id.clone();
        let deadline_ms = started_at_ms
            .saturating_add(validated.max_runtime_sec.saturating_mul(1_000));
        let watchdog_manager = self.clone();
        let watchdog_runtime = runtime.clone();
        let watchdog_job_id = job_id.clone();
        std::thread::spawn(move || {
            let mut guard = lock(&watchdog_runtime.finished);
            while !*guard {
                let now = now_unix_ms();
                if now >= deadline_ms {
                    drop(guard);
                    if watchdog_runtime.request_kind().is_none() {
                        let _ = watchdog_manager.request_stop(
                            &watchdog_job_id,
                            StopKind::TimedOut,
                            "max_runtime_exceeded",
                        );
                    }
                    return;
                }
                let wait_ms = (deadline_ms - now).min(1_000).max(1);
                let (next, _) = watchdog_runtime
                    .finished_cv
                    .wait_timeout(guard, Duration::from_millis(wait_ms))
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                guard = next;
            }
        });
        std::thread::spawn(move || {
            let status = loop {
                {
                    let mut child = lock(&waiter_runtime.child);
                    match child.try_wait() {
                        Ok(Some(status)) => break Some(status),
                        Ok(None) => {}
                        Err(_) => break None,
                    }
                }
                std::thread::sleep(WAITER_POLL_INTERVAL);
            };
            let drain_deadline = Instant::now() + READER_DRAIN_TIMEOUT;
            for _ in 0..2 {
                let now = Instant::now();
                if now >= drain_deadline {
                    break;
                }
                match done_rx.recv_timeout(drain_deadline - now) {
                    Ok(()) => continue,
                    Err(RecvTimeoutError::Timeout) | Err(RecvTimeoutError::Disconnected) => break,
                }
            }
            let (log_bytes, log_truncated) = {
                let sink = lock(&waiter_runtime.log);
                (sink.bytes, sink.truncated)
            };
            let exit_code = status.and_then(|status| status.code());
            waiter_manager.finalize_job(&waiter_job_id, exit_code, log_bytes, log_truncated);
            waiter_runtime.mark_finished();
        });

        Ok(StartResult {
            job_id,
            client_job_key: key,
            state: JobState::Running.as_str().to_string(),
            started_at_ms,
            max_runtime_sec: validated.max_runtime_sec,
        })
    }

    pub fn status(
        &self,
        job_id: Option<&str>,
        client_job_key: Option<&str>,
    ) -> Result<StatusView, JobError> {
        let state = lock(&self.inner.state);
        let record = match (job_id, client_job_key) {
            (Some(job_id), None) => {
                if !is_valid_job_id(job_id) {
                    return Err(JobError::NotFound);
                }
                state.jobs.get(job_id).ok_or(JobError::NotFound)?
            }
            (None, Some(key)) => {
                let key = key.trim();
                if key.is_empty() {
                    return Err(JobError::InvalidRequest(
                        "client_job_key must not be empty".to_string(),
                    ));
                }
                let id = state.by_client_key.get(key).ok_or(JobError::NotFound)?;
                state.jobs.get(id).ok_or(JobError::NotFound)?
            }
            _ => {
                return Err(JobError::InvalidRequest(
                    "exactly one of job_id or client_job_key is required".to_string(),
                ));
            }
        };
        Ok(self.status_view_locked(&state, record))
    }

    fn status_view_locked(&self, state: &State, record: &JobRecord) -> StatusView {
        let meta = &record.meta;
        let (log_bytes, log_truncated) = match state.runtimes.get(&meta.job_id) {
            Some(runtime) => {
                let sink = lock(&runtime.log);
                (sink.bytes, sink.truncated)
            }
            None => (meta.log_bytes, meta.log_truncated),
        };
        StatusView {
            job_id: meta.job_id.clone(),
            client_job_key: meta.client_job_key.clone(),
            state: meta.state.as_str().to_string(),
            started_at_ms: meta.started_at_ms,
            updated_at_ms: meta.updated_at_ms,
            ended_at_ms: meta.ended_at_ms,
            exit_code: meta.exit_code,
            termination_reason: meta.termination_reason.clone(),
            log_bytes,
            log_truncated,
        }
    }

    /// Subscribes to log/state change notifications for `job_id`.
    ///
    /// Returns `Ok(Some(rx))` while the job is active, `Ok(None)` when the job
    /// is already terminal (callers should drain with `tail()` until `eof`),
    /// and `Err(JobError::NotFound)` when the job does not exist.
    pub fn subscribe(
        &self,
        job_id: &str,
    ) -> Result<Option<watch::Receiver<u64>>, JobError> {
        if !is_valid_job_id(job_id) {
            return Err(JobError::NotFound);
        }
        let state = lock(&self.inner.state);
        let Some(record) = state.jobs.get(job_id) else {
            return Err(JobError::NotFound);
        };
        if record.meta.state.is_terminal() {
            return Ok(None);
        }
        let Some(runtime) = state.runtimes.get(job_id) else {
            return Ok(None);
        };
        let receiver = lock(&runtime.log).version_tx.subscribe();
        Ok(Some(receiver))
    }

    pub fn tail(
        &self,
        job_id: &str,
        offset: Option<u64>,
        max_bytes: Option<usize>,
    ) -> Result<TailResult, JobError> {
        if !is_valid_job_id(job_id) {
            return Err(JobError::NotFound);
        }
        let default_tail_bytes = self
            .inner
            .config
            .default_tail_bytes
            .clamp(MIN_DEFAULT_TAIL_BYTES, MAX_DEFAULT_TAIL_BYTES);
        let max_bytes = max_bytes
            .unwrap_or(default_tail_bytes)
            .clamp(MIN_TAIL_BYTES, MAX_TAIL_BYTES.max(default_tail_bytes));
        let offset = offset.unwrap_or(0);
        let (state_name, log_truncated, log_path) = {
            let state = lock(&self.inner.state);
            let record = state.jobs.get(job_id).ok_or(JobError::NotFound)?;
            let log_truncated = match state.runtimes.get(job_id) {
                Some(runtime) => lock(&runtime.log).truncated,
                None => record.meta.log_truncated,
            };
            (
                record.meta.state,
                log_truncated,
                record.log_path.clone(),
            )
        };
        let file_len = fs::metadata(&log_path).map(|meta| meta.len()).unwrap_or(0);
        let start = offset.min(file_len);
        let to_read = (file_len - start).min(max_bytes as u64) as usize;
        let mut buffer = Vec::with_capacity(to_read);
        if to_read > 0 {
            let mut file = File::open(&log_path).map_err(|_| JobError::Internal(
                "failed to open output.log".to_string(),
            ))?;
            file.seek(SeekFrom::Start(start))
                .map_err(|_| JobError::Internal("failed to seek output.log".to_string()))?;
            file.take(to_read as u64)
                .read_to_end(&mut buffer)
                .map_err(|_| JobError::Internal("failed to read output.log".to_string()))?;
        }
        let safe_len = trim_incomplete_utf8_tail(&buffer);
        let chunk = match std::str::from_utf8(&buffer[..safe_len]) {
            Ok(text) => text.to_string(),
            Err(_) => String::from_utf8_lossy(&buffer[..safe_len]).into_owned(),
        };
        let next_offset = start + safe_len as u64;
        let eof = state_name.is_terminal() && next_offset >= file_len;
        Ok(TailResult {
            job_id: job_id.to_string(),
            state: state_name.as_str().to_string(),
            offset: start,
            next_offset,
            chunk,
            eof,
            log_truncated,
        })
    }

    pub fn cancel(&self, job_id: &str, reason: Option<&str>) -> Result<CancelResult, JobError> {
        if !is_valid_job_id(job_id) {
            return Err(JobError::NotFound);
        }
        let reason_text = reason.map(sanitize_reason).unwrap_or_else(|| "canceled".to_string());
        {
            let state = lock(&self.inner.state);
            let record = state.jobs.get(job_id).ok_or(JobError::NotFound)?;
            if record.meta.state.is_terminal() {
                return Ok(CancelResult {
                    job_id: job_id.to_string(),
                    state: record.meta.state.as_str().to_string(),
                    already_terminal: true,
                    ended_at_ms: record.meta.ended_at_ms,
                });
            }
        }
        self.request_stop(job_id, StopKind::Canceled, &reason_text)?;
        let runtime = {
            let state = lock(&self.inner.state);
            state.runtimes.get(job_id).cloned()
        };
        if let Some(runtime) = runtime {
            if !runtime.wait_finished(TERM_GRACE + Duration::from_secs(1)) {
                self.force_finalize(job_id, JobState::Canceled, Some(reason_text));
            }
        } else {
            self.force_finalize(job_id, JobState::Canceled, Some(reason_text));
        }
        let state = lock(&self.inner.state);
        let record = state.jobs.get(job_id).ok_or(JobError::NotFound)?;
        Ok(CancelResult {
            job_id: job_id.to_string(),
            state: record.meta.state.as_str().to_string(),
            already_terminal: false,
            ended_at_ms: record.meta.ended_at_ms,
        })
    }

    pub fn list(&self, limit: Option<usize>) -> Result<ListResult, JobError> {
        let limit = limit
            .unwrap_or(DEFAULT_LIST_LIMIT)
            .clamp(MIN_LIST_LIMIT, MAX_LIST_LIMIT);
        let state = lock(&self.inner.state);
        let mut records: Vec<&JobRecord> = state.jobs.values().collect();
        records.sort_by(|left, right| {
            right
                .meta
                .started_at_ms
                .cmp(&left.meta.started_at_ms)
                .then_with(|| left.meta.job_id.cmp(&right.meta.job_id))
        });
        let mut jobs = Vec::new();
        for record in records.into_iter().take(limit) {
            let meta = &record.meta;
            let (log_bytes, log_truncated) = match state.runtimes.get(&meta.job_id) {
                Some(runtime) => {
                    let sink = lock(&runtime.log);
                    (sink.bytes, sink.truncated)
                }
                None => (meta.log_bytes, meta.log_truncated),
            };
            jobs.push(JobListEntry {
                job_id: meta.job_id.clone(),
                client_job_key: meta.client_job_key.clone(),
                state: meta.state.as_str().to_string(),
                label: meta.label.clone(),
                started_at_ms: meta.started_at_ms,
                updated_at_ms: meta.updated_at_ms,
                ended_at_ms: meta.ended_at_ms,
                exit_code: meta.exit_code,
                termination_reason: meta.termination_reason.clone(),
                max_runtime_sec: meta.max_runtime_sec,
                log_bytes,
                log_truncated,
            });
        }
        Ok(ListResult { jobs })
    }

    /// Emergency stop: immediately hard-kills every active job process group
    /// and atomically records `KILLED_BY_ESTOP` in each job's meta.json.
    pub fn kill_all_for_estop(&self) -> usize {
        let active_ids: Vec<String> = {
            let state = lock(&self.inner.state);
            state
                .jobs
                .values()
                .filter(|record| !record.meta.state.is_terminal())
                .map(|record| record.meta.job_id.clone())
                .collect()
        };
        if active_ids.is_empty() {
            return 0;
        }
        for job_id in &active_ids {
            let _ = self.request_stop(job_id, StopKind::Estop, "estop");
        }
        let runtimes: Vec<(String, Arc<JobRuntime>)> = {
            let state = lock(&self.inner.state);
            active_ids
                .iter()
                .filter_map(|job_id| {
                    state
                        .runtimes
                        .get(job_id)
                        .map(|runtime| (job_id.clone(), runtime.clone()))
                })
                .collect()
        };
        for (job_id, runtime) in &runtimes {
            if !runtime.wait_finished(Duration::from_secs(2)) {
                self.force_finalize(job_id, JobState::KilledByEstop, Some("estop".to_string()));
            }
        }
        let leftover: Vec<String> = {
            let state = lock(&self.inner.state);
            active_ids
                .iter()
                .filter(|job_id| {
                    state
                        .jobs
                        .get(*job_id)
                        .map(|record| !record.meta.state.is_terminal())
                        .unwrap_or(false)
                })
                .cloned()
                .collect()
        };
        for job_id in leftover {
            self.force_finalize(&job_id, JobState::KilledByEstop, Some("estop".to_string()));
        }
        active_ids.len()
    }

    fn request_stop(
        &self,
        job_id: &str,
        kind: StopKind,
        reason: &str,
    ) -> Result<StopOutcome, JobError> {
        let mut state = lock(&self.inner.state);
        let Some(record) = state.jobs.get(job_id) else {
            return Err(JobError::NotFound);
        };
        if record.meta.state.is_terminal() {
            return Ok(StopOutcome::AlreadyTerminal);
        }
        let Some(runtime) = state.runtimes.get(job_id).cloned() else {
            let missing_state = record.meta.state;
            drop(state);
            // I2 defense: after terminal early-return above this should only be
            // reachable for a corrupted legacy/recovery record. Never leave a
            // non-terminal job without a runtime silently.
            if !missing_state.is_terminal() {
                eprintln!(
                    "warning: job {job_id} is non-terminal ({}) but has no runtime; force finalizing",
                    missing_state.as_str()
                );
                self.force_finalize(job_id, kind.terminal_state(), Some(reason.to_string()));
            }
            return Ok(StopOutcome::Signaled);
        };

        let mut send_term = false;
        let mut send_kill = false;
        {
            let mut requested = lock(&runtime.requested);
            match requested.as_ref().map(|stop| stop.kind) {
                None => {
                    *requested = Some(RequestedStop {
                        kind,
                        reason: reason.to_string(),
                    });
                    if kind == StopKind::Estop {
                        send_kill = true;
                    } else {
                        send_term = true;
                    }
                }
                Some(existing) => {
                    if kind == StopKind::Estop && existing != StopKind::Estop {
                        *requested = Some(RequestedStop {
                            kind: StopKind::Estop,
                            reason: reason.to_string(),
                        });
                        send_kill = true;
                    } else if kind == StopKind::Estop {
                        send_kill = true;
                    }
                }
            }
        }
        if kind == StopKind::Canceled {
            if let Some(record) = state.jobs.get_mut(job_id) {
                if matches!(record.meta.state, JobState::Starting | JobState::Running) {
                    record.meta.state = JobState::Canceling;
                    record.meta.updated_at_ms = now_unix_ms();
                    let _ = write_meta_atomic(&record.dir, &record.meta);
                }
            }
        }
        let spawn_escalation = if kind != StopKind::Estop && send_term {
            let mut started = lock(&runtime.escalation_started);
            if !*started {
                *started = true;
                true
            } else {
                false
            }
        } else {
            false
        };
        state.debug_assert_invariants();
        // Lock ordering: release state before any signal, child lock, or wait.
        drop(state);

        if send_term {
            send_group_term(&runtime);
        }
        if send_kill {
            send_group_kill(&runtime);
        }
        if spawn_escalation {
            let runtime_clone = runtime.clone();
            std::thread::spawn(move || {
                if runtime_clone.wait_finished(TERM_GRACE) {
                    return;
                }
                send_group_kill(&runtime_clone);
                let _ = runtime_clone.wait_finished(TERM_GRACE);
            });
        }
        Ok(StopOutcome::Signaled)
    }

    fn finalize_job(
        &self,
        job_id: &str,
        exit_code: Option<i32>,
        log_bytes: u64,
        log_truncated: bool,
    ) {
        let mut state = lock(&self.inner.state);
        let requested = state
            .runtimes
            .get(job_id)
            .and_then(|runtime| lock(&runtime.requested).clone());
        if let Some(record) = state.jobs.get_mut(job_id) {
            if !record.meta.state.is_terminal() {
                let now = now_unix_ms();
                let (final_state, reason) = match requested {
                    Some(stop) => (stop.kind.terminal_state(), Some(stop.reason)),
                    None => {
                        if exit_code == Some(0) {
                            (JobState::Succeeded, None)
                        } else if exit_code.is_some() {
                            (JobState::Failed, Some("nonzero_exit".to_string()))
                        } else {
                            (JobState::Failed, Some("terminated_by_signal".to_string()))
                        }
                    }
                };
                record.meta.state = final_state;
                record.meta.updated_at_ms = now;
                record.meta.ended_at_ms = Some(now);
                record.meta.exit_code = exit_code;
                record.meta.termination_reason = reason;
                record.meta.log_bytes = log_bytes;
                record.meta.log_truncated = log_truncated;
                let _ = write_meta_atomic(&record.dir, &record.meta);
            }
        }
        if let Some(runtime) = state.runtimes.remove(job_id) {
            lock(&runtime.log).bump_version();
        }
        state.debug_assert_invariants();
    }

    fn force_finalize(&self, job_id: &str, final_state: JobState, reason: Option<String>) {
        debug_assert!(
            final_state.is_terminal(),
            "force_finalize requires a terminal state"
        );
        let runtime = {
            let mut state = lock(&self.inner.state);
            // I4: waiter/escalation threads hold their own Arc clones; removing
            // the map entry keeps the Child alive until the lock is released.
            let runtime = state.runtimes.remove(job_id);
            if let Some(record) = state.jobs.get_mut(job_id) {
                if !record.meta.state.is_terminal() {
                    let now = now_unix_ms();
                    let (log_bytes, log_truncated) = match runtime.as_ref() {
                        Some(runtime) => {
                            let sink = lock(&runtime.log);
                            (sink.bytes, sink.truncated)
                        }
                        None => (record.meta.log_bytes, record.meta.log_truncated),
                    };
                    record.meta.state = final_state;
                    record.meta.updated_at_ms = now;
                    record.meta.ended_at_ms = Some(now);
                    record.meta.termination_reason = reason;
                    record.meta.log_bytes = log_bytes;
                    record.meta.log_truncated = log_truncated;
                    let _ = write_meta_atomic(&record.dir, &record.meta);
                }
            }
            state.debug_assert_invariants();
            runtime
        };
        if let Some(runtime) = runtime {
            lock(&runtime.log).bump_version();
            runtime.mark_finished();
        }
    }
}

impl Inner {
    fn generate_job_id(&self, state: &State) -> Result<String, JobError> {
        for _ in 0..8 {
            let suffix = hex_encode(&random_bytes::<8>().map_err(JobError::Internal)?);
            let candidate = format!("job-{}-{}", now_unix_ms(), suffix);
            if !state.jobs.contains_key(&candidate) && !self.jobs_dir.join(&candidate).exists() {
                return Ok(candidate);
            }
        }
        Err(JobError::Internal(
            "failed to allocate a unique job_id".to_string(),
        ))
    }

    fn gc_locked(&self, state: &mut State) {
        let now = now_unix_ms();
        let expired: Vec<String> = state
            .jobs
            .values()
            .filter(|record| {
                record.meta.state.is_terminal()
                    && now.saturating_sub(
                        record
                            .meta
                            .ended_at_ms
                            .unwrap_or(record.meta.updated_at_ms),
                    )
                        > self.config.job_gc_max_age_ms
            })
            .map(|record| record.meta.job_id.clone())
            .collect();
        for job_id in expired {
            delete_record(state, &job_id);
        }

        let mut total: u64 = state
            .jobs
            .values()
            .map(|record| dir_size(&record.dir))
            .sum();
        if total > self.config.job_gc_max_total_bytes {
            let mut terminal: Vec<(u64, String)> = state
                .jobs
                .values()
                .filter(|record| record.meta.state.is_terminal())
                .map(|record| (record.meta.started_at_ms, record.meta.job_id.clone()))
                .collect();
            terminal.sort_by(|left, right| left.0.cmp(&right.0).then_with(|| left.1.cmp(&right.1)));
            for (_, job_id) in terminal {
                if total <= self.config.job_gc_max_total_bytes {
                    break;
                }
                let size = state
                    .jobs
                    .get(&job_id)
                    .map(|record| dir_size(&record.dir))
                    .unwrap_or(0);
                if delete_record(state, &job_id) {
                    total = total.saturating_sub(size);
                }
            }
        }
        state.debug_assert_invariants();
    }
}

fn compute_args_sha256(argv: &[String], cwd: &str, max_runtime_sec: u64) -> Result<String, JobError> {
    #[derive(Serialize)]
    struct CanonicalArgs<'a> {
        argv: &'a [String],
        cwd: &'a str,
        max_runtime_sec: u64,
    }
    let bytes = serde_json::to_vec(&CanonicalArgs {
        argv,
        cwd,
        max_runtime_sec,
    })
    .map_err(|_| JobError::Internal("failed to canonicalize job arguments".to_string()))?;
    let mut hasher = Sha256::new();
    hasher.update(&bytes);
    Ok(hex_encode(&hasher.finalize()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "abel-hostd-jobs-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn manager_with_root(root: &Path) -> JobManager {
        let state_dir = root.join("state");
        fs::create_dir_all(&state_dir).unwrap();
        JobManager::with_allowed_roots(state_dir, vec![root.to_path_buf()]).unwrap()
    }

    fn preview_and_start(
        manager: &JobManager,
        key: &str,
        argv: &[&str],
        cwd: &str,
        max_runtime_sec: Option<u64>,
    ) -> (PreviewResult, StartResult) {
        let argv: Vec<String> = argv.iter().map(|part| part.to_string()).collect();
        let preview = manager
            .preview(None, &argv, cwd, max_runtime_sec, None)
            .unwrap();
        let started = manager
            .start(
                None,
                &preview.preview_token,
                key,
                &argv,
                cwd,
                max_runtime_sec,
                None,
            )
            .unwrap();
        (preview, started)
    }

    fn wait_for_state<F: Fn(&StatusView) -> bool>(
        manager: &JobManager,
        job_id: &str,
        timeout: Duration,
        predicate: F,
    ) -> StatusView {
        let deadline = Instant::now() + timeout;
        loop {
            let status = manager.status(Some(job_id), None).unwrap();
            if predicate(&status) {
                return status;
            }
            assert!(
                Instant::now() < deadline,
                "timed out waiting for job state; last={:?}",
                status
            );
            std::thread::sleep(Duration::from_millis(25));
        }
    }

    fn collect_tail(manager: &JobManager, job_id: &str, max_bytes: usize) -> String {
        let mut offset = 0u64;
        let mut collected = String::new();
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            let tail = manager.tail(job_id, Some(offset), Some(max_bytes)).unwrap();
            assert!(
                tail.chunk.chars().all(|ch| ch != '\u{FFFD}'),
                "tail produced replacement character: {:?}",
                tail.chunk
            );
            assert!(tail.chunk.len() <= max_bytes);
            collected.push_str(&tail.chunk);
            if tail.next_offset > offset {
                offset = tail.next_offset;
            } else if !tail.eof {
                assert!(Instant::now() < deadline, "tail made no progress");
                std::thread::sleep(Duration::from_millis(20));
                assert!(tail.eof, "tail stalled with eof=false");
            }
            if tail.eof {
                break;
            }
            assert!(Instant::now() < deadline, "tail did not reach eof");
            std::thread::sleep(Duration::from_millis(20));
        }
        collected
    }

    #[cfg(target_os = "linux")]
    fn pid_is_alive(pid: i32) -> bool {
        let Ok(stat) = fs::read_to_string(format!("/proc/{pid}/stat")) else {
            return false;
        };
        let Some(close) = stat.rfind(')') else {
            return false;
        };
        let state = stat[close + 1..].trim_start().chars().next();
        !matches!(state, Some('Z') | Some('X') | None)
    }

    #[cfg(unix)]
    fn wait_for_file(path: &Path, timeout: Duration) -> String {
        let deadline = Instant::now() + timeout;
        loop {
            if let Ok(text) = fs::read_to_string(path) {
                let trimmed = text.trim().to_string();
                if !trimmed.is_empty() {
                    return trimmed;
                }
            }
            assert!(Instant::now() < deadline, "timed out waiting for {}", path.display());
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    #[cfg(target_os = "linux")]
    struct SpawnGateState {
        ready: bool,
        released: bool,
        job_id: Option<String>,
        child_pid: Option<u32>,
    }

    #[cfg(target_os = "linux")]
    #[derive(Clone)]
    struct SpawnGate {
        inner: Arc<(Mutex<SpawnGateState>, Condvar)>,
    }

    #[cfg(target_os = "linux")]
    impl SpawnGate {
        fn new() -> Self {
            Self {
                inner: Arc::new((
                    Mutex::new(SpawnGateState {
                        ready: false,
                        released: false,
                        job_id: None,
                        child_pid: None,
                    }),
                    Condvar::new(),
                )),
            }
        }

        fn install(&self, manager: &mut JobManager, root: &Path, pid_file: &Path) {
            let gate = self.clone();
            let root = root.to_path_buf();
            let pid_file = pid_file.to_path_buf();
            manager.set_spawn_hook(Arc::new(move |child: &Child| {
                let _ = wait_for_file(&pid_file, Duration::from_secs(5));
                let job_id = fs::read_dir(root.join("state").join(JOBS_DIR_NAME))
                    .expect("read jobs dir in spawn hook")
                    .flatten()
                    .map(|entry| entry.path())
                    .find(|path| path.is_dir())
                    .and_then(|path| {
                        path.file_name()
                            .and_then(|name| name.to_str())
                            .map(str::to_string)
                    })
                    .expect("job directory exists before registration");
                let (mutex, cv) = &*gate.inner;
                let mut guard = mutex.lock().unwrap();
                guard.ready = true;
                guard.job_id = Some(job_id);
                guard.child_pid = Some(child.id());
                cv.notify_all();
                while !guard.released {
                    guard = cv.wait(guard).unwrap();
                }
            }));
        }

        fn wait_ready(&self) -> (String, u32) {
            let (mutex, cv) = &*self.inner;
            let mut guard = mutex.lock().unwrap();
            let deadline = Instant::now() + Duration::from_secs(5);
            while !guard.ready {
                let remaining = deadline.saturating_duration_since(Instant::now());
                assert!(!remaining.is_zero(), "spawn hook did not become ready");
                let (next, _) = cv.wait_timeout(guard, remaining).unwrap();
                guard = next;
            }
            (
                guard.job_id.clone().expect("job id captured in hook"),
                guard.child_pid.expect("child pid captured in hook"),
            )
        }

        fn release(&self) {
            let (mutex, cv) = &*self.inner;
            let mut guard = mutex.lock().unwrap();
            guard.released = true;
            cv.notify_all();
        }
    }

    #[cfg(target_os = "linux")]
    fn wait_pids_gone(pids: &[i32], timeout: Duration) {
        let deadline = Instant::now() + timeout;
        loop {
            let alive: Vec<i32> = pids
                .iter()
                .copied()
                .filter(|pid| pid_is_alive(*pid))
                .collect();
            if alive.is_empty() {
                return;
            }
            assert!(
                Instant::now() < deadline,
                "process group members still alive: {alive:?}"
            );
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    #[cfg(target_os = "linux")]
    fn assert_runtime_invariant(manager: &JobManager) {
        let (jobs, runtimes) = manager.runtime_invariant_snapshot();
        assert_eq!(
            jobs, runtimes,
            "I2 violated: non-terminal jobs must match runtime keys"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn cancel_arrives_during_spawn_window_reaps_child_group() {
        let root = temp_dir("t1-spawn-cancel");
        let mut manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let pid_file = root.join("t1-group.pid");
        let script = format!(
            "trap '' TERM; /bin/sleep 300 & echo $! > '{}'; wait",
            pid_file.display()
        );
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), script];
        let gate = SpawnGate::new();
        gate.install(&mut manager, &root, &pid_file);
        let preview = manager.preview(None, &argv, &cwd, None, None).unwrap();

        let start_manager = manager.clone();
        let start_token = preview.preview_token.clone();
        let start_argv = argv.clone();
        let start_cwd = cwd.clone();
        let start_handle = std::thread::spawn(move || {
            start_manager.start(
                None,
                &start_token,
                "t1-key",
                &start_argv,
                &start_cwd,
                None,
                None,
            )
        });
        let (job_id, parent_pid) = gate.wait_ready();
        let grandchild_pid: i32 = wait_for_file(&pid_file, Duration::from_secs(5))
            .parse()
            .unwrap();
        assert!(pid_is_alive(parent_pid as i32));
        assert!(pid_is_alive(grandchild_pid));

        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let cancel_manager = manager.clone();
        let cancel_job_id = job_id.clone();
        let cancel_handle = std::thread::spawn(move || {
            let _ = entered_tx.send(());
            cancel_manager.cancel(&cancel_job_id, Some("test cancel"))
        });
        entered_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        std::thread::sleep(Duration::from_millis(150));
        gate.release();

        let started = start_handle
            .join()
            .unwrap()
            .expect("start succeeds after spawn window closes");
        assert_eq!(started.job_id, job_id);
        let cancelled = cancel_handle.join().unwrap().expect("cancel succeeds");
        assert_eq!(cancelled.state, "CANCELED");
        assert!(!cancelled.already_terminal);
        let status = manager.status(Some(&job_id), None).unwrap();
        assert_eq!(status.state, "CANCELED");
        assert_eq!(status.termination_reason.as_deref(), Some("test cancel"));
        let disk_meta_raw = fs::read_to_string(
            root.join("state")
                .join(JOBS_DIR_NAME)
                .join(&job_id)
                .join(META_FILE),
        )
        .unwrap();
        let disk_meta: JobMeta = serde_json::from_str(&disk_meta_raw).unwrap();
        assert_eq!(disk_meta.state, JobState::Canceled);
        assert_eq!(disk_meta.termination_reason.as_deref(), Some("test cancel"));
        wait_pids_gone(&[parent_pid as i32, grandchild_pid], Duration::from_secs(8));
        assert_runtime_invariant(&manager);
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn estop_arrives_during_spawn_window_kills_group() {
        let root = temp_dir("t2-spawn-estop");
        let mut manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let pid_file = root.join("t2-group.pid");
        let script = format!(
            "trap '' TERM; /bin/sleep 300 & echo $! > '{}'; wait",
            pid_file.display()
        );
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), script];
        let gate = SpawnGate::new();
        gate.install(&mut manager, &root, &pid_file);
        let preview = manager.preview(None, &argv, &cwd, None, None).unwrap();

        let start_manager = manager.clone();
        let start_token = preview.preview_token.clone();
        let start_argv = argv.clone();
        let start_cwd = cwd.clone();
        let start_handle = std::thread::spawn(move || {
            start_manager.start(
                None,
                &start_token,
                "t2-key",
                &start_argv,
                &start_cwd,
                None,
                None,
            )
        });
        let (job_id, parent_pid) = gate.wait_ready();
        let grandchild_pid: i32 = wait_for_file(&pid_file, Duration::from_secs(5))
            .parse()
            .unwrap();
        assert!(pid_is_alive(parent_pid as i32));
        assert!(pid_is_alive(grandchild_pid));

        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let estop_manager = manager.clone();
        let estop_handle = std::thread::spawn(move || {
            let _ = entered_tx.send(());
            estop_manager.kill_all_for_estop()
        });
        entered_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        std::thread::sleep(Duration::from_millis(150));
        gate.release();

        let started = start_handle
            .join()
            .unwrap()
            .expect("start succeeds after spawn window closes");
        assert_eq!(started.job_id, job_id);
        let killed = estop_handle.join().unwrap();
        assert!(killed >= 1, "estop should kill the newly registered job");
        let status = manager.status(Some(&job_id), None).unwrap();
        assert_eq!(status.state, "KILLED_BY_ESTOP");
        assert_eq!(status.termination_reason.as_deref(), Some("estop"));
        let disk_meta_raw = fs::read_to_string(
            root.join("state")
                .join(JOBS_DIR_NAME)
                .join(&job_id)
                .join(META_FILE),
        )
        .unwrap();
        let disk_meta: JobMeta = serde_json::from_str(&disk_meta_raw).unwrap();
        assert_eq!(disk_meta.state, JobState::KilledByEstop);
        wait_pids_gone(&[parent_pid as i32, grandchild_pid], Duration::from_secs(8));
        assert_runtime_invariant(&manager);
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn invariant_nonterminal_has_runtime() {
        let root = temp_dir("t3-invariant");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let (_preview_ok, started_ok) = preview_and_start(
            &manager,
            "t3-ok",
            &["/bin/sh", "-c", "printf 'ok'"],
            &cwd,
            None,
        );
        wait_for_state(
            &manager,
            &started_ok.job_id,
            Duration::from_secs(5),
            |status| status.state == "SUCCEEDED",
        );
        assert_runtime_invariant(&manager);

        let child_pid_file = root.join("t3-child.pid");
        let script = format!(
            "/bin/sleep 30 & echo $! > '{}'; wait",
            child_pid_file.display()
        );
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), script];
        let (_preview_run, started_run) = preview_and_start(
            &manager,
            "t3-run",
            &argv.iter().map(String::as_str).collect::<Vec<_>>(),
            &cwd,
            None,
        );
        let _ = wait_for_file(&child_pid_file, Duration::from_secs(5));
        assert_runtime_invariant(&manager);
        let (nonterminal, runtimes) = manager.runtime_invariant_snapshot();
        assert_eq!(nonterminal, vec![started_run.job_id.clone()]);
        assert_eq!(runtimes, vec![started_run.job_id.clone()]);
        let cancelled = manager.cancel(&started_run.job_id, None).unwrap();
        assert_eq!(cancelled.state, "CANCELED");
        assert_runtime_invariant(&manager);
        let (nonterminal_after, runtimes_after) = manager.runtime_invariant_snapshot();
        assert!(nonterminal_after.is_empty());
        assert!(runtimes_after.is_empty());
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn signal_group_killpg_without_external_kill() {
        for unsafe_pgid in [0u32, 1u32, std::process::id()] {
            let error = signal_group(unsafe_pgid, SIGKILL)
                .expect_err("unsafe pgid must be rejected");
            assert_eq!(error.kind(), std::io::ErrorKind::InvalidInput);
        }

        let root = temp_dir("t4-signal-group");
        let cwd = root.to_string_lossy().to_string();
        let pid_file = root.join("t4-grandchild.pid");
        let script = format!(
            "/bin/sleep 300 & echo $! > '{}'; wait",
            pid_file.display()
        );
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), script];
        let mut child = spawn_child(&argv, &cwd).expect("spawn isolated process group");
        let parent_pid = child.id() as i32;
        let pgid = child.id();
        let grandchild_pid: i32 = wait_for_file(&pid_file, Duration::from_secs(5))
            .parse()
            .unwrap();
        assert!(pid_is_alive(parent_pid));
        assert!(pid_is_alive(grandchild_pid));

        signal_group(pgid, SIGKILL).expect("native killpg succeeds");
        let status = child.wait().expect("reap direct child");
        assert!(!status.success());
        wait_pids_gone(&[parent_pid, grandchild_pid], Duration::from_secs(2));
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn preview_start_status_tail_success_and_failed() {
        let root = temp_dir("flow");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let (preview, started) = preview_and_start(
            &manager,
            "key-success",
            &["/bin/sh", "-c", "printf 'hello-out\\n'; printf 'hello-err\\n' >&2"],
            &cwd,
            None,
        );
        assert_eq!(preview.args_sha256.len(), 64);
        assert_eq!(preview.max_runtime_sec, DEFAULT_MAX_RUNTIME_SEC);
        assert_eq!(started.state, "RUNNING");
        let status = wait_for_state(&manager, &started.job_id, Duration::from_secs(5), |status| {
            status.state == "SUCCEEDED"
        });
        assert_eq!(status.exit_code, Some(0));
        assert!(status.log_bytes > 0);
        let tail = manager.tail(&started.job_id, Some(0), Some(MAX_TAIL_BYTES)).unwrap();
        assert!(tail.eof);
        assert!(tail.chunk.contains("hello-out"));
        assert!(tail.chunk.contains("hello-err"));
        assert_eq!(tail.next_offset, status.log_bytes);

        let (_preview_fail, started_fail) = preview_and_start(
            &manager,
            "key-failed",
            &["/bin/sh", "-c", "printf 'boom\\n'; exit 7"],
            &cwd,
            None,
        );
        let failed = wait_for_state(
            &manager,
            &started_fail.job_id,
            Duration::from_secs(5),
            |status| status.state == "FAILED",
        );
        assert_eq!(failed.exit_code, Some(7));
        assert_eq!(failed.termination_reason.as_deref(), Some("nonzero_exit"));
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn preview_mismatch_rejects_tampering_expiry_peer_and_replay() {
        let root = temp_dir("mismatch");
        let manager = manager_with_root(&root);
        let other = root.join("other");
        fs::create_dir_all(&other).unwrap();
        let cwd = root.to_string_lossy().to_string();
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), "sleep 30".to_string()];
        let preview = manager.preview(Some("peer-a"), &argv, &cwd, None, None).unwrap();

        // Tampered argv.
        let tampered_argv = vec!["/bin/sh".to_string(), "-c".to_string(), "sleep 31".to_string()];
        let error = manager
            .start(Some("peer-a"), &preview.preview_token, "k1", &tampered_argv, &cwd, None, None)
            .unwrap_err();
        assert_eq!(error.code(), ERR_PREVIEW_MISMATCH);
        // Tampered cwd.
        let error = manager
            .start(
                Some("peer-a"),
                &preview.preview_token,
                "k1",
                &argv,
                &other.to_string_lossy(),
                None,
                None,
            )
            .unwrap_err();
        assert_eq!(error.code(), ERR_PREVIEW_MISMATCH);
        // Wrong peer.
        let error = manager
            .start(Some("peer-b"), &preview.preview_token, "k1", &argv, &cwd, None, None)
            .unwrap_err();
        assert_eq!(error.code(), ERR_PREVIEW_MISMATCH);
        assert!(manager.list(None).unwrap().jobs.is_empty());

        // Valid single use succeeds, replay is rejected.
        let started = manager
            .start(Some("peer-a"), &preview.preview_token, "k1", &argv, &cwd, None, None)
            .unwrap();
        let replay = manager
            .start(Some("peer-a"), &preview.preview_token, "k2", &argv, &cwd, None, None)
            .unwrap_err();
        assert_eq!(replay.code(), ERR_PREVIEW_MISMATCH);
        assert_eq!(manager.list(None).unwrap().jobs.len(), 1);
        let cancelled = manager.cancel(&started.job_id, None).unwrap();
        assert_eq!(cancelled.state, "CANCELED");

        // Expired token.
        let short_state = root.join("short-state");
        fs::create_dir_all(&short_state).unwrap();
        let short_manager = JobManager::with_config(
            short_state,
            JobConfig {
                allowed_roots: Some(vec![root.clone()]),
                preview_ttl_ms: 40,
                max_active_jobs: 4,
                ..JobConfig::default()
            },
        )
        .unwrap();
        let expired = short_manager.preview(None, &argv, &cwd, None, None).unwrap();
        std::thread::sleep(Duration::from_millis(90));
        let error = short_manager
            .start(None, &expired.preview_token, "k-exp", &argv, &cwd, None, None)
            .unwrap_err();
        assert_eq!(error.code(), ERR_PREVIEW_MISMATCH);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn cwd_denied_and_concurrency_limit_exceeded() {
        let root = temp_dir("limits");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), "sleep 30".to_string()];

        let missing = root.join("does-not-exist");
        let error = manager
            .preview(None, &argv, &missing.to_string_lossy(), None, None)
            .unwrap_err();
        assert_eq!(error.code(), ERR_JOB_CWD_DENIED);
        let outside = temp_dir("outside");
        let error = manager
            .preview(None, &argv, &outside.to_string_lossy(), None, None)
            .unwrap_err();
        assert_eq!(error.code(), ERR_JOB_CWD_DENIED);
        let _ = fs::remove_dir_all(&outside);

        let mut started_ids = Vec::new();
        for index in 0..MAX_ACTIVE_JOBS {
            let preview = manager.preview(None, &argv, &cwd, None, None).unwrap();
            let started = manager
                .start(
                    None,
                    &preview.preview_token,
                    &format!("limit-{index}"),
                    &argv,
                    &cwd,
                    None,
                    None,
                )
                .unwrap();
            started_ids.push(started.job_id);
        }
        let fifth_preview = manager.preview(None, &argv, &cwd, None, None).unwrap();
        let error = manager
            .start(None, &fifth_preview.preview_token, "limit-5", &argv, &cwd, None, None)
            .unwrap_err();
        assert_eq!(error.code(), ERR_JOB_LIMIT_EXCEEDED);
        assert_eq!(manager.list(None).unwrap().jobs.len(), MAX_ACTIVE_JOBS);
        for job_id in started_ids {
            let result = manager.cancel(&job_id, Some("cleanup")).unwrap();
            assert_eq!(result.state, "CANCELED");
        }
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn tail_utf8_multibyte_boundaries_never_split_characters() {
        let root = temp_dir("utf8");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let expected = "中文测试，你好世界！🚀🎉混合ASCII-123-结束。";
        let script = format!("printf '%s' '{expected}'");
        let (_preview, started) = preview_and_start(
            &manager,
            "key-utf8",
            &["/bin/sh", "-c", &script],
            &cwd,
            None,
        );
        wait_for_state(&manager, &started.job_id, Duration::from_secs(5), |status| {
            status.state == "SUCCEEDED"
        });
        for max_bytes in [4usize, 5, 7, 8, 13] {
            let collected = collect_tail(&manager, &started.job_id, max_bytes);
            assert_eq!(collected.as_bytes(), expected.as_bytes());
            assert!(!collected.contains('\u{FFFD}'));
        }
        // Clamping works in both directions without breaking UTF-8.
        let clamped = manager.tail(&started.job_id, Some(0), Some(9_999_999)).unwrap();
        assert!(clamped.chunk.len() <= MAX_TAIL_BYTES);
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn cancel_kills_process_group_grandchildren_and_is_idempotent() {
        let root = temp_dir("cancel");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let script = "sleep 60 & echo $! > child1.pid; sleep 60 & echo $! > child2.pid; wait";
        let (_preview, started) =
            preview_and_start(&manager, "key-cancel", &["/bin/sh", "-c", script], &cwd, None);
        let child1: i32 = wait_for_file(&root.join("child1.pid"), Duration::from_secs(5))
            .parse()
            .unwrap();
        let child2: i32 = wait_for_file(&root.join("child2.pid"), Duration::from_secs(5))
            .parse()
            .unwrap();
        assert!(pid_is_alive(child1));
        assert!(pid_is_alive(child2));
        let status = manager.status(Some(&started.job_id), None).unwrap();
        assert_eq!(status.state, "RUNNING");

        let cancelled = manager.cancel(&started.job_id, Some("test cancel")).unwrap();
        assert_eq!(cancelled.state, "CANCELED");
        assert!(!cancelled.already_terminal);
        assert!(cancelled.ended_at_ms.is_some());
        let deadline = Instant::now() + Duration::from_secs(3);
        while (pid_is_alive(child1) || pid_is_alive(child2)) && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(20));
        }
        assert!(!pid_is_alive(child1), "grandchild 1 survived cancel");
        assert!(!pid_is_alive(child2), "grandchild 2 survived cancel");
        let status = manager.status(Some(&started.job_id), None).unwrap();
        assert_eq!(status.state, "CANCELED");
        assert_eq!(status.termination_reason.as_deref(), Some("test cancel"));

        let again = manager.cancel(&started.job_id, Some("second")).unwrap();
        assert!(again.already_terminal);
        assert_eq!(again.state, "CANCELED");
        assert_eq!(again.ended_at_ms, cancelled.ended_at_ms);
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn max_runtime_timeout_transitions_to_timed_out_and_cleans_group() {
        let root = temp_dir("timeout");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let script = "sleep 60 & echo $! > timeout-child.pid; wait";
        let (_preview, started) = preview_and_start(
            &manager,
            "key-timeout",
            &["/bin/sh", "-c", script],
            &cwd,
            Some(1),
        );
        assert_eq!(started.max_runtime_sec, 1);
        let child: i32 = wait_for_file(&root.join("timeout-child.pid"), Duration::from_secs(5))
            .parse()
            .unwrap();
        let status = wait_for_state(&manager, &started.job_id, Duration::from_secs(6), |status| {
            status.state == "TIMED_OUT"
        });
        assert_eq!(status.termination_reason.as_deref(), Some("max_runtime_exceeded"));
        let deadline = Instant::now() + Duration::from_secs(3);
        while pid_is_alive(child) && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(20));
        }
        assert!(!pid_is_alive(child), "timeout left grandchild alive");
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn estop_kills_all_active_jobs_as_killed_by_estop() {
        let root = temp_dir("estop");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let mut ids = Vec::new();
        for index in 0..2 {
            let script = format!("sleep 60 & echo $! > estop-{index}.pid; wait");
            let (_preview, started) = preview_and_start(
                &manager,
                &format!("key-estop-{index}"),
                &["/bin/sh", "-c", &script],
                &cwd,
                None,
            );
            ids.push(started.job_id.clone());
            let _ = wait_for_file(
                &root.join(format!("estop-{index}.pid")),
                Duration::from_secs(5),
            );
        }
        let killed = manager.kill_all_for_estop();
        assert_eq!(killed, 2);
        for (index, job_id) in ids.iter().enumerate() {
            let status = manager.status(Some(job_id), None).unwrap();
            assert_eq!(status.state, "KILLED_BY_ESTOP");
            assert_eq!(status.termination_reason.as_deref(), Some("estop"));
            let child_pid: i32 = fs::read_to_string(root.join(format!("estop-{index}.pid")))
                .unwrap()
                .trim()
                .parse()
                .unwrap();
            let deadline = Instant::now() + Duration::from_secs(3);
            while pid_is_alive(child_pid) && Instant::now() < deadline {
                std::thread::sleep(Duration::from_millis(20));
            }
            assert!(!pid_is_alive(child_pid));
            let meta_raw =
                fs::read_to_string(root.join("state").join("jobs").join(job_id).join(META_FILE))
                    .unwrap();
            let meta: JobMeta = serde_json::from_str(&meta_raw).unwrap();
            assert_eq!(meta.state, JobState::KilledByEstop);
        }
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn reconcile_on_boot_rewrites_active_meta_to_hostd_restarted() {
        let root = temp_dir("reconcile");
        let state_dir = root.join("state");
        let jobs_dir = state_dir.join(JOBS_DIR_NAME);
        let recent = now_unix_ms();
        for (job_id, state) in [
            ("job-running", "RUNNING"),
            ("job-starting", "STARTING"),
            ("job-canceling", "CANCELING"),
            ("job-finished", "SUCCEEDED"),
        ] {
            let dir = jobs_dir.join(job_id);
            fs::create_dir_all(&dir).unwrap();
            let timestamp = if state == "SUCCEEDED" { recent } else { 1_000 };
            let meta = serde_json::json!({
                "schema": JOB_SCHEMA,
                "job_id": job_id,
                "client_job_key": format!("key-{job_id}"),
                "state": state,
                "cwd": root.to_string_lossy(),
                "max_runtime_sec": 1800,
                "started_at_ms": timestamp,
                "updated_at_ms": timestamp,
                "ended_at_ms": if state == "SUCCEEDED" { serde_json::json!(recent) } else { serde_json::Value::Null },
                "exit_code": null,
                "termination_reason": null,
                "log_bytes": 0,
                "log_truncated": false
            });
            fs::write(dir.join(META_FILE), serde_json::to_vec(&meta).unwrap()).unwrap();
        }
        let manager = JobManager::with_allowed_roots(state_dir.clone(), vec![root.clone()]).unwrap();
        for job_id in ["job-running", "job-starting", "job-canceling"] {
            let status = manager.status(Some(job_id), None).unwrap();
            assert_eq!(status.state, "HOSTD_RESTARTED");
            assert!(status.ended_at_ms.is_some());
            assert_eq!(status.termination_reason.as_deref(), Some("hostd_restarted"));
            let raw = fs::read_to_string(jobs_dir.join(job_id).join(META_FILE)).unwrap();
            let meta: JobMeta = serde_json::from_str(&raw).unwrap();
            assert_eq!(meta.state, JobState::HostdRestarted);
            assert_eq!(meta.termination_reason.as_deref(), Some("hostd_restarted"));
            assert!(meta.updated_at_ms > 1_000);
            assert!(meta.ended_at_ms.is_some());
        }
        let finished = manager.status(Some("job-finished"), None).unwrap();
        assert_eq!(finished.state, "SUCCEEDED");
        assert_eq!(reconcile_on_boot(&state_dir).unwrap(), 0);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn client_job_key_reconcile_lookup_and_duplicate_rejection() {
        let root = temp_dir("clientkey");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), "sleep 30".to_string()];
        let preview = manager.preview(None, &argv, &cwd, None, None).unwrap();
        let started = manager
            .start(None, &preview.preview_token, "steady-key", &argv, &cwd, None, None)
            .unwrap();
        let by_key = manager.status(None, Some("steady-key")).unwrap();
        assert_eq!(by_key.job_id, started.job_id);
        assert_eq!(by_key.state, "RUNNING");
        let by_id = manager.status(Some(&started.job_id), None).unwrap();
        assert_eq!(by_id.client_job_key, "steady-key");

        let preview2 = manager.preview(None, &argv, &cwd, None, None).unwrap();
        let duplicate = manager
            .start(None, &preview2.preview_token, "steady-key", &argv, &cwd, None, None)
            .unwrap_err();
        assert_eq!(duplicate.code(), ERR_JOB_DUPLICATE_CLIENT_KEY);
        assert_eq!(manager.list(None).unwrap().jobs.len(), 1);
        let cancelled = manager.cancel(&started.job_id, None).unwrap();
        assert_eq!(cancelled.state, "CANCELED");
        assert_eq!(
            manager.status(Some("missing-job"), None).unwrap_err().code(),
            ERR_JOB_NOT_FOUND
        );
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn meta_and_logs_never_contain_preview_token_plaintext() {
        let root = temp_dir("secret");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let (preview, started) = preview_and_start(
            &manager,
            "key-secret",
            &["/bin/sh", "-c", "printf 'visible output\\n'"],
            &cwd,
            None,
        );
        assert!(!preview.preview_token.is_empty());
        wait_for_state(&manager, &started.job_id, Duration::from_secs(5), |status| {
            status.state == "SUCCEEDED"
        });
        let job_dir = root.join("state").join(JOBS_DIR_NAME).join(&started.job_id);
        for file_name in [META_FILE, LOG_FILE] {
            let content = fs::read(job_dir.join(file_name)).unwrap();
            let text = String::from_utf8_lossy(&content);
            assert!(
                !text.contains(&preview.preview_token),
                "preview_token leaked into {file_name}"
            );
        }
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn output_log_cap_truncates_but_keeps_draining_child_pipes() {
        let root = temp_dir("logcap");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let script = "head -c 11000000 /dev/zero | tr '\\0' 'x'";
        let (_preview, started) =
            preview_and_start(&manager, "key-logcap", &["/bin/sh", "-c", script], &cwd, None);
        let status = wait_for_state(&manager, &started.job_id, Duration::from_secs(15), |status| {
            status.state == "SUCCEEDED"
        });
        assert_eq!(status.exit_code, Some(0));
        assert!(status.log_truncated);
        assert_eq!(status.log_bytes, MAX_LOG_BYTES);
        let log_path = root
            .join("state")
            .join(JOBS_DIR_NAME)
            .join(&started.job_id)
            .join(LOG_FILE);
        assert_eq!(fs::metadata(log_path).unwrap().len(), MAX_LOG_BYTES);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let jobs_mode = fs::metadata(root.join("state").join(JOBS_DIR_NAME))
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(jobs_mode, 0o700);
            let meta_mode = fs::metadata(
                root.join("state")
                    .join(JOBS_DIR_NAME)
                    .join(&started.job_id)
                    .join(META_FILE),
            )
            .unwrap()
            .permissions()
            .mode()
                & 0o777;
            assert_eq!(meta_mode, 0o600);
        }
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn gc_removes_old_terminal_jobs_but_keeps_recent_ones() {
        let root = temp_dir("gc");
        let state_dir = root.join("state");
        let jobs_dir = state_dir.join(JOBS_DIR_NAME);
        let now = now_unix_ms();
        for (job_id, ended_at_ms) in [
            ("job-old", now.saturating_sub(JOB_GC_MAX_AGE_MS + 60_000)),
            ("job-new", now.saturating_sub(1_000)),
        ] {
            let dir = jobs_dir.join(job_id);
            fs::create_dir_all(&dir).unwrap();
            let meta = serde_json::json!({
                "schema": JOB_SCHEMA,
                "job_id": job_id,
                "client_job_key": format!("key-{job_id}"),
                "state": "SUCCEEDED",
                "started_at_ms": ended_at_ms,
                "updated_at_ms": ended_at_ms,
                "ended_at_ms": ended_at_ms,
                "exit_code": 0,
                "termination_reason": null,
                "log_bytes": 0,
                "log_truncated": false
            });
            fs::write(dir.join(META_FILE), serde_json::to_vec(&meta).unwrap()).unwrap();
            fs::write(dir.join(LOG_FILE), b"").unwrap();
        }
        let manager = JobManager::with_allowed_roots(state_dir, vec![root.clone()]).unwrap();
        assert!(!jobs_dir.join("job-old").exists());
        assert!(jobs_dir.join("job-new").exists());
        assert_eq!(manager.list(None).unwrap().jobs.len(), 1);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn sensitive_env_keys_are_stripped_by_whitelist_filter() {
        for key in [
            "AWS_ACCESS_KEY_ID",
            "GITHUB_TOKEN",
            "OPENAI_API_KEY",
            "ANTHROPIC_API_KEY",
            "GEMINI_API_KEY",
            "MY_SECRET",
            "DB_PASSWORD",
            "SSH_CREDENTIAL",
            "GOOGLE_APPLICATION_CREDENTIALS",
        ] {
            assert!(is_sensitive_env_key(key), "{key} should be stripped");
        }
        for key in ["PATH", "HOME", "LANG", "TMPDIR", "USER", "TERM"] {
            assert!(!is_sensitive_env_key(key), "{key} should be inherited");
        }
    }

    #[test]
    fn job_config_defaults_match_documented_soft_params() {
        let defaults = JobConfig::default();
        assert_eq!(defaults.preview_ttl_ms, DEFAULT_PREVIEW_TTL_MS);
        assert_eq!(defaults.max_active_jobs, MAX_ACTIVE_JOBS);
        assert_eq!(defaults.default_max_runtime_sec, DEFAULT_MAX_RUNTIME_SEC);
        assert_eq!(defaults.max_log_bytes, MAX_LOG_BYTES);
        assert_eq!(defaults.default_tail_bytes, DEFAULT_TAIL_BYTES);
        assert_eq!(defaults.job_gc_max_age_ms, JOB_GC_MAX_AGE_MS);
        assert_eq!(defaults.job_gc_max_total_bytes, JOB_GC_MAX_TOTAL_BYTES);
    }

    #[test]
    fn job_config_clamps_all_soft_params_and_applies_runtime_tail_and_concurrency() {
        let root = temp_dir("soft-params");
        let state_dir = root.join("state");
        fs::create_dir_all(&state_dir).unwrap();
        let manager = JobManager::with_config(
            state_dir,
            JobConfig {
                allowed_roots: Some(vec![root.clone()]),
                max_active_jobs: 0,
                default_max_runtime_sec: 0,
                max_log_bytes: 0,
                default_tail_bytes: 0,
                job_gc_max_age_ms: 0,
                job_gc_max_total_bytes: 0,
                ..JobConfig::default()
            },
        )
        .unwrap();
        let clamped = manager.inner.config.clone();
        assert_eq!(clamped.max_active_jobs, MIN_MAX_ACTIVE_JOBS);
        assert_eq!(clamped.default_max_runtime_sec, MIN_DEFAULT_MAX_RUNTIME_SEC);
        assert_eq!(clamped.max_log_bytes, MIN_MAX_LOG_BYTES);
        assert_eq!(clamped.default_tail_bytes, MIN_DEFAULT_TAIL_BYTES);
        assert_eq!(clamped.job_gc_max_age_ms, MIN_JOB_GC_MAX_AGE_MS);
        assert_eq!(clamped.job_gc_max_total_bytes, MIN_JOB_GC_MAX_TOTAL_BYTES);
        assert_eq!(MIN_DEFAULT_TAIL_BYTES, 1024);
        assert_eq!(MAX_DEFAULT_TAIL_BYTES, 32_768);
        assert_eq!(MIN_JOB_GC_MAX_AGE_MS, 24 * 60 * 60 * 1_000);
        assert_eq!(MIN_JOB_GC_MAX_TOTAL_BYTES, 50 * 1024 * 1024);
        let cwd = root.to_string_lossy().to_string();
        let argv = vec!["/bin/sh".to_string(), "-c".to_string(), "sleep 5".to_string()];
        let preview = manager.preview(None, &argv, &cwd, None, None).unwrap();
        assert_eq!(preview.max_runtime_sec, MIN_DEFAULT_MAX_RUNTIME_SEC);
        let first = manager
            .start(None, &preview.preview_token, "soft-1", &argv, &cwd, None, None)
            .unwrap();
        let second_preview = manager.preview(None, &argv, &cwd, None, None).unwrap();
        let error = manager
            .start(
                None,
                &second_preview.preview_token,
                "soft-2",
                &argv,
                &cwd,
                None,
                None,
            )
            .unwrap_err();
        assert_eq!(error.code(), ERR_JOB_LIMIT_EXCEEDED);
        let _ = manager.cancel(&first.job_id, Some("cleanup")).unwrap();

        let tuned_root = temp_dir("soft-runtime-tail");
        let tuned_state = tuned_root.join("state");
        fs::create_dir_all(&tuned_state).unwrap();
        let tuned = JobManager::with_config(
            tuned_state,
            JobConfig {
                allowed_roots: Some(vec![tuned_root.clone()]),
                default_max_runtime_sec: 45,
                default_tail_bytes: 2048,
                max_active_jobs: 2,
                ..JobConfig::default()
            },
        )
        .unwrap();
        let tuned_cwd = tuned_root.to_string_lossy().to_string();
        let output_argv = vec![
            "/bin/sh".to_string(),
            "-c".to_string(),
            "yes x | head -c 5000".to_string(),
        ];
        let preview = tuned
            .preview(None, &output_argv, &tuned_cwd, None, None)
            .unwrap();
        assert_eq!(preview.max_runtime_sec, 45);
        let started = tuned
            .start(
                None,
                &preview.preview_token,
                "soft-output",
                &output_argv,
                &tuned_cwd,
                None,
                None,
            )
            .unwrap();
        assert_eq!(started.max_runtime_sec, 45);
        wait_for_state(&tuned, &started.job_id, Duration::from_secs(5), |status| {
            status.state == "SUCCEEDED"
        });
        let default_tail = tuned.tail(&started.job_id, Some(0), None).unwrap();
        assert_eq!(default_tail.chunk.len(), 2048);
        let huge_tail = tuned
            .tail(&started.job_id, Some(0), Some(9_999_999))
            .unwrap();
        assert!(huge_tail.chunk.len() <= MAX_TAIL_BYTES.max(2048));
        assert_eq!(huge_tail.chunk.len(), 5000);
        let _ = fs::remove_dir_all(&root);
        let _ = fs::remove_dir_all(&tuned_root);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn configured_max_log_bytes_truncates_log_sink() {
        let root = temp_dir("soft-logcap");
        let state_dir = root.join("state");
        fs::create_dir_all(&state_dir).unwrap();
        let manager = JobManager::with_config(
            state_dir,
            JobConfig {
                allowed_roots: Some(vec![root.clone()]),
                max_log_bytes: 1,
                ..JobConfig::default()
            },
        )
        .unwrap();
        let cwd = root.to_string_lossy().to_string();
        let script = "yes x | head -c 1100000".to_string();
        let (_preview, started) = preview_and_start(
            &manager,
            "soft-logcap",
            &["/bin/sh", "-c", &script],
            &cwd,
            None,
        );
        let status = wait_for_state(&manager, &started.job_id, Duration::from_secs(15), |status| {
            status.state == "SUCCEEDED"
        });
        assert!(status.log_truncated);
        assert_eq!(status.log_bytes, MIN_MAX_LOG_BYTES);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn configured_gc_age_and_total_bytes_apply_to_recovery() {
        let root = temp_dir("soft-gc");
        let state_dir = root.join("state");
        let jobs_dir = state_dir.join(JOBS_DIR_NAME);
        let now = now_unix_ms();
        let make_job = |job_id: &str, ended_at_ms: u64, log_len: u64| {
            let dir = jobs_dir.join(job_id);
            fs::create_dir_all(&dir).unwrap();
            let meta = serde_json::json!({
                "schema": JOB_SCHEMA,
                "job_id": job_id,
                "client_job_key": format!("key-{job_id}"),
                "state": "SUCCEEDED",
                "started_at_ms": ended_at_ms,
                "updated_at_ms": ended_at_ms,
                "ended_at_ms": ended_at_ms,
                "exit_code": 0,
                "termination_reason": null,
                "log_bytes": log_len,
                "log_truncated": false
            });
            fs::write(dir.join(META_FILE), serde_json::to_vec(&meta).unwrap()).unwrap();
            let log = fs::File::create(dir.join(LOG_FILE)).unwrap();
            log.set_len(log_len).unwrap();
        };
        make_job("job-age-old", now.saturating_sub(MIN_JOB_GC_MAX_AGE_MS + 60_000), 0);
        make_job("job-total-older", now.saturating_sub(3_000), 18 * 1024 * 1024);
        make_job("job-total-mid", now.saturating_sub(2_000), 18 * 1024 * 1024);
        make_job("job-total-new", now.saturating_sub(1_000), 18 * 1024 * 1024);
        let manager = JobManager::with_config(
            state_dir,
            JobConfig {
                allowed_roots: Some(vec![root.clone()]),
                job_gc_max_age_ms: 1,
                job_gc_max_total_bytes: 1,
                ..JobConfig::default()
            },
        )
        .unwrap();
        assert_eq!(manager.inner.config.job_gc_max_age_ms, MIN_JOB_GC_MAX_AGE_MS);
        assert_eq!(
            manager.inner.config.job_gc_max_total_bytes,
            MIN_JOB_GC_MAX_TOTAL_BYTES
        );
        assert!(!jobs_dir.join("job-age-old").exists());
        assert!(jobs_dir.join("job-total-new").exists());
        let remaining: u64 = ["job-total-older", "job-total-mid", "job-total-new"]
            .iter()
            .filter(|id| jobs_dir.join(id).exists())
            .map(|_| 18 * 1024 * 1024)
            .sum();
        assert!(remaining <= MIN_JOB_GC_MAX_TOTAL_BYTES);
        assert!(remaining < 54 * 1024 * 1024);
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn subscribe_tracks_active_terminal_and_missing_jobs() {
        let root = temp_dir("subscribe");
        let manager = manager_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let (_preview, started) = preview_and_start(
            &manager,
            "key-subscribe",
            &["/bin/sh", "-c", "printf 'first\\n'; sleep 0.4; printf 'second\\n'"],
            &cwd,
            None,
        );
        assert_eq!(manager.subscribe("missing-job").unwrap_err(), JobError::NotFound);
        assert_eq!(manager.subscribe("bad/job").unwrap_err(), JobError::NotFound);

        let rx = manager
            .subscribe(&started.job_id)
            .unwrap()
            .expect("active job returns a watch receiver");
        let initial = *rx.borrow();
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if *rx.borrow() > initial {
                break;
            }
            assert!(Instant::now() < deadline, "watch version never advanced");
            std::thread::sleep(Duration::from_millis(10));
        }
        manager.cancel(&started.job_id, Some("test")).unwrap();
        let status = wait_for_state(&manager, &started.job_id, Duration::from_secs(5), |status| {
            status.state == "CANCELED" || status.state == "SUCCEEDED"
        });
        assert!(matches!(status.state.as_str(), "CANCELED" | "SUCCEEDED"));
        assert!(manager.subscribe(&started.job_id).unwrap().is_none());
        let terminal_tail = manager
            .tail(&started.job_id, Some(0), Some(MAX_TAIL_BYTES))
            .unwrap();
        assert!(terminal_tail.eof);
        let _ = fs::remove_dir_all(&root);
    }

}
