//! Host-side read-only scheduled watchers with a Fail-Closed argv/cwd policy.
//!
//! A watcher runs an explicit `argv` program (never a shell) inside one of the
//! canonicalized `allowed_dirs` roots. Every upsert and every execution
//! re-validates the two-tier argv policy from [`crate::rpc::classify_argv`] and
//! refuses anything that is not `ArgvDecision::Allow` (plus direct shell or
//! interpreter invocations). Schedules persist atomically with mode `0600` to
//! `<state_dir>/schedules.json`; alerts live in a bounded in-memory ring of
//! [`MAX_ALERTS`] entries.

use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::Command;
use tokio::sync::watch;

use crate::rpc::{classify_argv, credential_mask, ArgvDecision};

pub const SCHEDULES_FILE: &str = "schedules.json";
pub const SCHEDULES_SCHEMA: &str = "abel-hostd.watcher-schedules.v1";
pub const MAX_WATCHERS: usize = 32;
pub const MAX_ALERTS: usize = 50;
pub const DEFAULT_INTERVAL_SECS: u64 = 900;
pub const MIN_INTERVAL_SECS: u64 = 60;
pub const MAX_INTERVAL_SECS: u64 = 86_400;
pub const DEFAULT_TIMEOUT_SECS: u64 = 30;
pub const MIN_TIMEOUT_SECS: u64 = 5;
pub const MAX_TIMEOUT_SECS: u64 = 120;
pub const MAX_OUTPUT_BYTES: usize = 64 * 1024;
pub const MAX_SUMMARY_CHARS: usize = 240;
pub const MAX_TITLE_CHARS: usize = 80;

const MIN_WATCHER_ID_BYTES: usize = 2;
const MAX_WATCHER_ID_BYTES: usize = 48;
const OUTPUT_DRAIN_TIMEOUT: Duration = Duration::from_secs(2);
const KILL_GRACE: Duration = Duration::from_millis(500);
const KILL_GIVE_UP: Duration = Duration::from_secs(2);

const SIGTERM: i32 = 15;
const SIGKILL: i32 = 9;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum WatcherError {
    Invalid(String),
    Denied(String),
    NotFound(String),
    LimitExceeded(String),
    Busy(String),
    Estop(String),
    Internal(String),
}

impl WatcherError {
    pub fn code(&self) -> &'static str {
        match self {
            WatcherError::Invalid(_) => "WATCHER_INVALID_REQUEST",
            WatcherError::Denied(_) => "WATCHER_DENIED",
            WatcherError::NotFound(_) => "WATCHER_NOT_FOUND",
            WatcherError::LimitExceeded(_) => "WATCHER_LIMIT_EXCEEDED",
            WatcherError::Busy(_) => "WATCHER_BUSY",
            WatcherError::Estop(_) => "ESTOP_TRIGGERED",
            WatcherError::Internal(_) => "WATCHER_INTERNAL_ERROR",
        }
    }

    pub fn message(&self) -> String {
        match self {
            WatcherError::Invalid(message)
            | WatcherError::Denied(message)
            | WatcherError::NotFound(message)
            | WatcherError::LimitExceeded(message)
            | WatcherError::Busy(message)
            | WatcherError::Estop(message)
            | WatcherError::Internal(message) => message.clone(),
        }
    }
}

impl std::fmt::Display for WatcherError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str(&self.message())
    }
}

/// Client-supplied watcher upsert payload. Missing optional fields fall back
/// to the documented defaults; every value is clamped or rejected fail-closed.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct WatcherInput {
    pub watcher_id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub interval_secs: Option<u64>,
    #[serde(default)]
    pub enabled: Option<bool>,
    #[serde(default)]
    pub argv: Vec<String>,
    #[serde(default)]
    pub cwd: String,
    #[serde(default)]
    pub notify_on_change_only: Option<bool>,
    #[serde(default)]
    pub timeout_secs: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ScheduledWatcher {
    pub watcher_id: String,
    pub title: String,
    pub interval_secs: u64,
    pub enabled: bool,
    pub argv: Vec<String>,
    pub cwd: String,
    pub notify_on_change_only: bool,
    pub timeout_secs: u64,
    pub last_run_ms: Option<u64>,
    pub next_run_ms: u64,
    pub last_output_sha256: Option<String>,
    pub last_summary: String,
    pub last_exit_code: Option<i32>,
    pub run_count: u64,
    pub consecutive_failures: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct WatcherAlertEvent {
    pub seq: u64,
    pub watcher_id: String,
    pub title: String,
    pub summary: String,
    pub output_sha256: String,
    pub exit_code: Option<i32>,
    pub changed: bool,
    pub created_ms: u64,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct WatcherRunOutcome {
    pub watcher_id: String,
    pub skipped: bool,
    pub changed: bool,
    pub alerted: bool,
    pub alert_seq: Option<u64>,
    pub exit_code: Option<i32>,
    pub output_sha256: Option<String>,
    pub summary: String,
    pub timed_out: bool,
    pub estop_interrupted: bool,
    pub consecutive_failures: u32,
    pub run_count: u64,
    pub next_run_ms: u64,
}

impl WatcherRunOutcome {
    fn skipped(watcher: &ScheduledWatcher) -> Self {
        Self {
            watcher_id: watcher.watcher_id.clone(),
            skipped: true,
            changed: false,
            alerted: false,
            alert_seq: None,
            exit_code: watcher.last_exit_code,
            output_sha256: watcher.last_output_sha256.clone(),
            summary: watcher.last_summary.clone(),
            timed_out: false,
            estop_interrupted: false,
            consecutive_failures: watcher.consecutive_failures,
            run_count: watcher.run_count,
            next_run_ms: watcher.next_run_ms,
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct PersistedSchedules {
    #[serde(default)]
    schema: String,
    #[serde(default)]
    watchers: Vec<ScheduledWatcher>,
}

struct SchedulerState {
    watchers: Vec<ScheduledWatcher>,
    alerts: VecDeque<WatcherAlertEvent>,
    next_seq: u64,
}

struct RunningGuard<'a> {
    scheduler: &'a WatcherScheduler,
    watcher_id: String,
}

impl Drop for RunningGuard<'_> {
    fn drop(&mut self) {
        lock(&self.scheduler.running).remove(&self.watcher_id);
        lock(&self.scheduler.running_pgids).remove(&self.watcher_id);
    }
}

pub struct WatcherScheduler {
    state_dir: PathBuf,
    allowed_dirs: Vec<PathBuf>,
    state: Mutex<SchedulerState>,
    running: Mutex<HashSet<String>>,
    running_pgids: Mutex<HashMap<String, u32>>,
    estop: AtomicBool,
    estop_tx: watch::Sender<bool>,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

impl WatcherScheduler {
    /// Opens (or creates) the schedule ledger in `state_dir`. `allowed_dirs`
    /// roots are canonicalized once; an empty list denies every cwd fail-closed.
    pub fn open(
        state_dir: impl AsRef<Path>,
        allowed_dirs: Vec<PathBuf>,
    ) -> Result<Self, WatcherError> {
        let state_dir = state_dir.as_ref().to_path_buf();
        fs::create_dir_all(&state_dir).map_err(|_| {
            WatcherError::Internal("failed to create watcher state directory".to_string())
        })?;
        let allowed_dirs: Vec<PathBuf> = allowed_dirs
            .into_iter()
            .filter_map(|dir| fs::canonicalize(dir).ok())
            .filter(|dir| dir.is_dir())
            .collect();
        let path = state_dir.join(SCHEDULES_FILE);
        let mut state = SchedulerState {
            watchers: Vec::new(),
            alerts: VecDeque::new(),
            next_seq: 0,
        };
        if path.exists() {
            let raw = fs::read(&path).map_err(|_| {
                WatcherError::Internal("failed to read schedules.json".to_string())
            })?;
            let persisted: PersistedSchedules = serde_json::from_slice(&raw)
                .map_err(|_| WatcherError::Internal("schedules.json is corrupt".to_string()))?;
            if persisted.schema != SCHEDULES_SCHEMA
                && !(persisted.schema.is_empty() && persisted.watchers.is_empty())
            {
                return Err(WatcherError::Internal(
                    "schedules.json uses an unsupported schema".to_string(),
                ));
            }
            let now = now_unix_ms();
            for watcher in persisted.watchers {
                if state.watchers.len() >= MAX_WATCHERS {
                    break;
                }
                if state
                    .watchers
                    .iter()
                    .any(|existing| existing.watcher_id == watcher.watcher_id)
                {
                    continue;
                }
                let Ok(canonical_cwd) = validate_watcher_config(&watcher, &allowed_dirs) else {
                    // Fail-closed: drop persisted entries that no longer pass
                    // the argv/cwd policy instead of executing them.
                    continue;
                };
                let mut watcher = watcher;
                watcher.title = sanitize_title(&watcher.title);
                watcher.last_summary = sanitize_summary(&watcher.last_summary);
                watcher.cwd = canonical_cwd;
                if watcher.interval_secs < MIN_INTERVAL_SECS
                    || watcher.interval_secs > MAX_INTERVAL_SECS
                {
                    watcher.interval_secs = watcher
                        .interval_secs
                        .clamp(MIN_INTERVAL_SECS, MAX_INTERVAL_SECS);
                }
                if watcher.timeout_secs < MIN_TIMEOUT_SECS
                    || watcher.timeout_secs > MAX_TIMEOUT_SECS
                {
                    watcher.timeout_secs = watcher
                        .timeout_secs
                        .clamp(MIN_TIMEOUT_SECS, MAX_TIMEOUT_SECS);
                }
                if watcher.next_run_ms == 0 {
                    watcher.next_run_ms = now;
                }
                state.watchers.push(watcher);
            }
        }
        let (estop_tx, _) = watch::channel(false);
        Ok(Self {
            state_dir,
            allowed_dirs,
            state: Mutex::new(state),
            running: Mutex::new(HashSet::new()),
            running_pgids: Mutex::new(HashMap::new()),
            estop: AtomicBool::new(false),
            estop_tx,
        })
    }

    fn schedules_path(&self) -> PathBuf {
        self.state_dir.join(SCHEDULES_FILE)
    }

    fn persist_locked(&self, state: &SchedulerState) -> Result<(), WatcherError> {
        let persisted = PersistedSchedules {
            schema: SCHEDULES_SCHEMA.to_string(),
            watchers: state.watchers.clone(),
        };
        let bytes = serde_json::to_vec_pretty(&persisted).map_err(|_| {
            WatcherError::Internal("failed to serialize schedules.json".to_string())
        })?;
        crate::storage::atomic_write(&self.schedules_path(), &bytes, 0o600).map_err(|_| {
            WatcherError::Internal("failed to persist schedules.json".to_string())
        })
    }

    pub fn list(&self) -> Vec<ScheduledWatcher> {
        lock(&self.state).watchers.clone()
    }

    pub fn get(&self, watcher_id: &str) -> Option<ScheduledWatcher> {
        let watcher_id = watcher_id.trim();
        lock(&self.state)
            .watchers
            .iter()
            .find(|watcher| watcher.watcher_id == watcher_id)
            .cloned()
    }

    /// Returns alerts with `seq > since_seq`, oldest first. `limit` is clamped
    /// to `1..=MAX_ALERTS`.
    pub fn alerts(&self, since_seq: u64, limit: usize) -> Vec<WatcherAlertEvent> {
        let limit = limit.clamp(1, MAX_ALERTS);
        let state = lock(&self.state);
        state
            .alerts
            .iter()
            .filter(|alert| alert.seq > since_seq)
            .take(limit)
            .cloned()
            .collect()
    }

    pub fn latest_alert_seq(&self) -> u64 {
        lock(&self.state).next_seq
    }

    pub fn is_estop_triggered(&self) -> bool {
        self.estop.load(Ordering::SeqCst)
    }

    pub fn subscribe_estop(&self) -> watch::Receiver<bool> {
        self.estop_tx.subscribe()
    }

    pub fn upsert(&self, input: WatcherInput) -> Result<ScheduledWatcher, WatcherError> {
        let watcher_id = input.watcher_id.trim().to_string();
        validate_watcher_id(&watcher_id)?;
        let title = sanitize_title(&input.title);
        if title.is_empty() {
            return Err(WatcherError::Invalid(
                "title must be a non-empty string of at most 80 characters".to_string(),
            ));
        }
        let interval_secs = input
            .interval_secs
            .unwrap_or(DEFAULT_INTERVAL_SECS)
            .clamp(MIN_INTERVAL_SECS, MAX_INTERVAL_SECS);
        let timeout_secs = input
            .timeout_secs
            .unwrap_or(DEFAULT_TIMEOUT_SECS)
            .clamp(MIN_TIMEOUT_SECS, MAX_TIMEOUT_SECS);
        let enabled = input.enabled.unwrap_or(true);
        let notify_on_change_only = input.notify_on_change_only.unwrap_or(true);
        validate_argv_policy(&input.argv)?;
        let cwd = canonicalize_allowed_cwd(&input.cwd, &self.allowed_dirs)?;
        let now = now_unix_ms();
        let mut state = lock(&self.state);
        if let Some(index) = state
            .watchers
            .iter()
            .position(|watcher| watcher.watcher_id == watcher_id)
        {
            let existing = state.watchers[index].clone();
            let next_run_ms = if existing.interval_secs == interval_secs
                && existing.enabled == enabled
            {
                existing.next_run_ms
            } else {
                now.saturating_add(interval_secs.saturating_mul(1000))
            };
            let updated = ScheduledWatcher {
                watcher_id,
                title,
                interval_secs,
                enabled,
                argv: input.argv,
                cwd,
                notify_on_change_only,
                timeout_secs,
                last_run_ms: existing.last_run_ms,
                next_run_ms,
                last_output_sha256: existing.last_output_sha256,
                last_summary: existing.last_summary,
                last_exit_code: existing.last_exit_code,
                run_count: existing.run_count,
                consecutive_failures: existing.consecutive_failures,
            };
            state.watchers[index] = updated.clone();
            self.persist_locked(&state)?;
            Ok(updated)
        } else {
            if state.watchers.len() >= MAX_WATCHERS {
                return Err(WatcherError::LimitExceeded(format!(
                    "at most {MAX_WATCHERS} watchers are allowed"
                )));
            }
            let watcher = ScheduledWatcher {
                watcher_id,
                title,
                interval_secs,
                enabled,
                argv: input.argv,
                cwd,
                notify_on_change_only,
                timeout_secs,
                last_run_ms: None,
                next_run_ms: now.saturating_add(interval_secs.saturating_mul(1000)),
                last_output_sha256: None,
                last_summary: String::new(),
                last_exit_code: None,
                run_count: 0,
                consecutive_failures: 0,
            };
            state.watchers.push(watcher.clone());
            self.persist_locked(&state)?;
            Ok(watcher)
        }
    }

    pub fn delete(&self, watcher_id: &str) -> Result<(), WatcherError> {
        let watcher_id = watcher_id.trim();
        validate_watcher_id(watcher_id)?;
        let mut state = lock(&self.state);
        let Some(index) = state
            .watchers
            .iter()
            .position(|watcher| watcher.watcher_id == watcher_id)
        else {
            return Err(WatcherError::NotFound(format!(
                "watcher {watcher_id} was not found"
            )));
        };
        state.watchers.remove(index);
        self.persist_locked(&state)
    }

    /// Immediately terminates every running watcher process group and stops
    /// all further tick execution until [`Self::reset_estop`] is called.
    /// Returns the number of running watcher process groups signalled.
    pub fn trigger_estop(&self) -> usize {
        self.estop.store(true, Ordering::SeqCst);
        // send_replace updates the stored watch value even when no receiver is
        // currently subscribed (unlike send, which fails without receivers).
        self.estop_tx.send_replace(true);
        let pgids: Vec<u32> = lock(&self.running_pgids).values().copied().collect();
        let count = pgids.len();
        for pgid in pgids {
            let _ = signal_group(pgid, SIGTERM);
        }
        count
    }

    pub fn reset_estop(&self) {
        self.estop.store(false, Ordering::SeqCst);
        self.estop_tx.send_replace(false);
    }

    pub async fn run_now(&self, watcher_id: &str) -> Result<WatcherRunOutcome, WatcherError> {
        let watcher_id = watcher_id.trim();
        if watcher_id.is_empty() {
            return Err(WatcherError::Invalid(
                "watcher_id must be a non-empty string".to_string(),
            ));
        }
        if self.is_estop_triggered() {
            return Err(WatcherError::Estop(
                "emergency stop is active; watcher.run_now is refused".to_string(),
            ));
        }
        let now_ms = now_unix_ms();
        self.run_watcher(watcher_id, now_ms).await
    }

    /// Runs every enabled watcher whose `next_run_ms <= now_ms`. Watchers that
    /// are already running are skipped (per-watcher concurrency limit is 1).
    /// Estop makes this a no-op returning an empty list.
    pub async fn tick_due(&self, now_ms: u64) -> Vec<WatcherRunOutcome> {
        if self.is_estop_triggered() {
            return Vec::new();
        }
        let due: Vec<String> = {
            let state = lock(&self.state);
            state
                .watchers
                .iter()
                .filter(|watcher| watcher.enabled && watcher.next_run_ms <= now_ms)
                .map(|watcher| watcher.watcher_id.clone())
                .collect()
        };
        let mut outcomes = Vec::new();
        for watcher_id in due {
            if self.is_estop_triggered() {
                break;
            }
            match self.run_watcher(&watcher_id, now_ms).await {
                Ok(outcome) => outcomes.push(outcome),
                Err(error) => {
                    eprintln!(
                        "abel-hostd watcher event=tick_error watcher_id={watcher_id} code={}",
                        error.code()
                    );
                }
            }
        }
        outcomes
    }

    async fn run_watcher(
        &self,
        watcher_id: &str,
        now_ms: u64,
    ) -> Result<WatcherRunOutcome, WatcherError> {
        if self.is_estop_triggered() {
            return Err(WatcherError::Estop(
                "emergency stop is active; watcher execution is refused".to_string(),
            ));
        }
        let watcher = {
            let state = lock(&self.state);
            state
                .watchers
                .iter()
                .find(|watcher| watcher.watcher_id == watcher_id)
                .cloned()
        };
        let Some(watcher) = watcher else {
            return Err(WatcherError::NotFound(format!(
                "watcher {watcher_id} was not found"
            )));
        };
        {
            let mut running = lock(&self.running);
            if !running.insert(watcher_id.to_string()) {
                return Ok(WatcherRunOutcome::skipped(&watcher));
            }
        }
        let _guard = RunningGuard {
            scheduler: self,
            watcher_id: watcher_id.to_string(),
        };
        self.execute_watcher(&watcher, now_ms).await
    }

    async fn execute_watcher(
        &self,
        watcher: &ScheduledWatcher,
        now_ms: u64,
    ) -> Result<WatcherRunOutcome, WatcherError> {
        // Fail-closed: re-validate argv policy and cwd containment before every
        // single execution, not only at upsert time.
        if let Err(error) = validate_watcher_config(watcher, &self.allowed_dirs) {
            let summary = sanitize_summary(&format!(
                "blocked by fail-closed policy: {}",
                error.message()
            ));
            let digest = sha256_hex(summary.as_bytes());
            let _ = self.complete_run(
                watcher, now_ms, &digest, &summary, None, false, false, false,
            )?;
            return Err(error);
        }
        let mut command = Command::new(&watcher.argv[0]);
        command.args(&watcher.argv[1..]);
        command.current_dir(&watcher.cwd);
        command.stdin(Stdio::null());
        command.stdout(Stdio::piped());
        command.stderr(Stdio::piped());
        command.env_clear();
        for (key, value) in std::env::vars_os() {
            let key_text = key.to_string_lossy();
            if !crate::jobs::is_sensitive_env_key(&key_text) {
                command.env(key, value);
            }
        }
        #[cfg(unix)]
        {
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
            Err(error) => {
                let summary = sanitize_summary(&format!(
                    "failed to spawn watcher process: {error}"
                ));
                let digest = sha256_hex(summary.as_bytes());
                return self.complete_run(
                    watcher, now_ms, &digest, &summary, None, false, false, false,
                );
            }
        };
        let pgid = child.id().unwrap_or(0);
        if pgid > 0 {
            lock(&self.running_pgids).insert(watcher.watcher_id.clone(), pgid);
        }
        let mut stdout_task =
            tokio::spawn(read_child_stream(child.stdout.take(), MAX_OUTPUT_BYTES));
        let mut stderr_task =
            tokio::spawn(read_child_stream(child.stderr.take(), MAX_OUTPUT_BYTES));

        let mut estop_rx = self.estop_tx.subscribe();
        let mut estop_interrupted = *estop_rx.borrow();
        let mut timed_out = false;
        let mut kill_deadline: Option<tokio::time::Instant> = None;
        let mut give_up_deadline: Option<tokio::time::Instant> = None;
        let mut kill_sent = false;
        if estop_interrupted {
            let _ = signal_group(pgid, SIGTERM);
            kill_deadline = Some(tokio::time::Instant::now() + KILL_GRACE);
        }
        let timeout_sleep = tokio::time::sleep(Duration::from_secs(watcher.timeout_secs));
        tokio::pin!(timeout_sleep);
        let status: Option<std::process::ExitStatus> = loop {
            let kill_at = kill_deadline
                .unwrap_or_else(|| tokio::time::Instant::now() + Duration::from_secs(86_400));
            let give_up_at = give_up_deadline
                .unwrap_or_else(|| tokio::time::Instant::now() + Duration::from_secs(86_400));
            tokio::select! {
                result = child.wait() => break result.ok(),
                _ = &mut timeout_sleep, if !timed_out && !estop_interrupted => {
                    timed_out = true;
                    let _ = signal_group(pgid, SIGTERM);
                    kill_deadline = Some(tokio::time::Instant::now() + KILL_GRACE);
                }
                changed = estop_rx.changed(), if !estop_interrupted && !timed_out => {
                    if changed.is_err() || *estop_rx.borrow() {
                        estop_interrupted = true;
                        let _ = signal_group(pgid, SIGTERM);
                        kill_deadline = Some(tokio::time::Instant::now() + KILL_GRACE);
                    }
                }
                _ = tokio::time::sleep_until(kill_at), if kill_deadline.is_some() && !kill_sent => {
                    kill_sent = true;
                    let _ = signal_group(pgid, SIGKILL);
                    give_up_deadline = Some(tokio::time::Instant::now() + KILL_GIVE_UP);
                }
                _ = tokio::time::sleep_until(give_up_at), if give_up_deadline.is_some() => {
                    break None;
                }
            }
        };
        if give_up_deadline.is_some() && status.is_none() {
            let _ = child.start_kill();
            let _ = tokio::time::timeout(Duration::from_secs(1), child.wait()).await;
        }
        let stdout_bytes = drain_reader(&mut stdout_task).await;
        let stderr_bytes = drain_reader(&mut stderr_task).await;

        let mut combined = stdout_bytes;
        if !stderr_bytes.is_empty() {
            if !combined.is_empty() {
                combined.push(b'\n');
            }
            combined.extend_from_slice(&stderr_bytes);
        }
        if combined.len() > MAX_OUTPUT_BYTES {
            combined.truncate(MAX_OUTPUT_BYTES);
        }
        let digest = sha256_hex(&combined);
        let exit_code = status.and_then(|status| status.code());
        let success = exit_code == Some(0) && !timed_out && !estop_interrupted;
        let mut summary = summarize_output(&combined);
        if timed_out {
            summary = sanitize_summary(&format!(
                "timed out after {}s: {summary}",
                watcher.timeout_secs
            ));
        }
        if estop_interrupted {
            summary = sanitize_summary(&format!("terminated by estop: {summary}"));
        }
        if summary.is_empty() {
            summary = "(no output)".to_string();
        }
        let outcome = self.complete_run(
            watcher,
            now_ms,
            &digest,
            &summary,
            exit_code,
            success,
            timed_out,
            estop_interrupted,
        )?;
        if estop_interrupted {
            return Err(WatcherError::Estop(
                "watcher run was terminated by emergency stop".to_string(),
            ));
        }
        Ok(outcome)
    }

    #[allow(clippy::too_many_arguments)]
    fn complete_run(
        &self,
        watcher: &ScheduledWatcher,
        now_ms: u64,
        digest: &str,
        summary: &str,
        exit_code: Option<i32>,
        success: bool,
        timed_out: bool,
        estop_interrupted: bool,
    ) -> Result<WatcherRunOutcome, WatcherError> {
        let summary = sanitize_summary(summary);
        let mut state = lock(&self.state);
        let Some(index) = state
            .watchers
            .iter()
            .position(|candidate| candidate.watcher_id == watcher.watcher_id)
        else {
            return Err(WatcherError::NotFound(format!(
                "watcher {} was not found",
                watcher.watcher_id
            )));
        };
        let changed = state.watchers[index].last_output_sha256.as_deref() != Some(digest);
        let notify_on_change_only = state.watchers[index].notify_on_change_only;
        let should_alert = if notify_on_change_only { changed } else { true };
        let watcher_id = state.watchers[index].watcher_id.clone();
        let title = state.watchers[index].title.clone();
        let interval_secs = state.watchers[index].interval_secs;
        let mut alert_seq = None;
        if should_alert {
            state.next_seq = state.next_seq.saturating_add(1);
            let seq = state.next_seq;
            state.alerts.push_back(WatcherAlertEvent {
                seq,
                watcher_id: watcher_id.clone(),
                title,
                summary: summary.clone(),
                output_sha256: digest.to_string(),
                exit_code,
                changed,
                created_ms: now_ms,
            });
            while state.alerts.len() > MAX_ALERTS {
                state.alerts.pop_front();
            }
            alert_seq = Some(seq);
        }
        let (consecutive_failures, run_count, next_run_ms) = {
            let entry = &mut state.watchers[index];
            entry.last_run_ms = Some(now_ms);
            entry.next_run_ms = now_ms.saturating_add(interval_secs.saturating_mul(1000));
            entry.last_output_sha256 = Some(digest.to_string());
            entry.last_summary = summary.clone();
            entry.last_exit_code = exit_code;
            entry.run_count = entry.run_count.saturating_add(1);
            entry.consecutive_failures = if success {
                0
            } else {
                entry.consecutive_failures.saturating_add(1)
            };
            (
                entry.consecutive_failures,
                entry.run_count,
                entry.next_run_ms,
            )
        };
        self.persist_locked(&state)?;
        Ok(WatcherRunOutcome {
            watcher_id,
            skipped: false,
            changed,
            alerted: alert_seq.is_some(),
            alert_seq,
            exit_code,
            output_sha256: Some(digest.to_string()),
            summary,
            timed_out,
            estop_interrupted,
            consecutive_failures,
            run_count,
            next_run_ms,
        })
    }
}

async fn drain_reader(handle: &mut tokio::task::JoinHandle<Vec<u8>>) -> Vec<u8> {
    match tokio::time::timeout(OUTPUT_DRAIN_TIMEOUT, &mut *handle).await {
        Ok(Ok(bytes)) => bytes,
        _ => {
            handle.abort();
            Vec::new()
        }
    }
}

async fn read_child_stream<R: AsyncRead + Unpin>(reader: Option<R>, limit: usize) -> Vec<u8> {
    let Some(mut reader) = reader else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut buffer = [0u8; 8192];
    loop {
        match reader.read(&mut buffer).await {
            Ok(0) => break,
            Ok(count) => {
                if out.len() < limit {
                    let take = (limit - out.len()).min(count);
                    out.extend_from_slice(&buffer[..take]);
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => break,
        }
    }
    out
}

fn validate_watcher_id(watcher_id: &str) -> Result<(), WatcherError> {
    let bytes = watcher_id.as_bytes();
    let valid_chars = bytes.iter().all(|byte| {
        byte.is_ascii_lowercase() || byte.is_ascii_digit() || *byte == b'_' || *byte == b'-'
    });
    if bytes.len() < MIN_WATCHER_ID_BYTES
        || bytes.len() > MAX_WATCHER_ID_BYTES
        || !valid_chars
    {
        return Err(WatcherError::Invalid(
            "watcher_id must match ^[a-z0-9_-]{2,48}$".to_string(),
        ));
    }
    Ok(())
}

fn program_basename(raw: &str) -> String {
    let trimmed = raw.trim().trim_matches(|ch| ch == '"' || ch == '\'');
    let base = trimmed
        .rsplit(|ch: char| ch == '/' || ch == '\\')
        .next()
        .unwrap_or(trimmed);
    let lower = base.to_ascii_lowercase();
    lower.strip_suffix(".exe").unwrap_or(&lower).to_string()
}

fn is_direct_shell_program(name: &str) -> bool {
    matches!(
        name,
        "sh" | "bash" | "zsh" | "dash" | "fish" | "cmd" | "powershell" | "pwsh"
    )
}

fn validate_argv_policy(argv: &[String]) -> Result<(), WatcherError> {
    if argv.is_empty() {
        return Err(WatcherError::Invalid(
            "argv must be a non-empty array of strings".to_string(),
        ));
    }
    if argv.iter().any(|arg| arg.contains('\0')) {
        return Err(WatcherError::Invalid(
            "argv must not contain NUL bytes".to_string(),
        ));
    }
    if argv[0].trim().is_empty() {
        return Err(WatcherError::Invalid(
            "argv[0] must be a non-empty executable path".to_string(),
        ));
    }
    let program = program_basename(&argv[0]);
    if program.is_empty() {
        return Err(WatcherError::Invalid(
            "argv[0] must be a non-empty executable path".to_string(),
        ));
    }
    if is_direct_shell_program(&program) {
        return Err(WatcherError::Denied(format!(
            "shell or interpreter execution is forbidden for watchers: {program}"
        )));
    }
    match classify_argv(argv) {
        ArgvDecision::Allow => Ok(()),
        ArgvDecision::ForceGated(reason) => Err(WatcherError::Denied(format!(
            "watcher argv is denied by fail-closed policy: {reason}"
        ))),
        ArgvDecision::HardDeny(reason) => Err(WatcherError::Denied(format!(
            "watcher argv is denied by fail-closed policy: {reason}"
        ))),
    }
}

fn canonicalize_allowed_cwd(cwd: &str, allowed_dirs: &[PathBuf]) -> Result<String, WatcherError> {
    let trimmed = cwd.trim();
    if trimmed.is_empty() || trimmed.contains('\0') {
        return Err(WatcherError::Denied(
            "cwd must be a non-empty directory path".to_string(),
        ));
    }
    let canonical = fs::canonicalize(trimmed).map_err(|_| {
        WatcherError::Denied("cwd does not exist or cannot be resolved".to_string())
    })?;
    if !canonical.is_dir() {
        return Err(WatcherError::Denied(
            "cwd does not resolve to a directory".to_string(),
        ));
    }
    let allowed = allowed_dirs
        .iter()
        .any(|root| canonical == *root || canonical.starts_with(root));
    if !allowed {
        return Err(WatcherError::Denied(
            "cwd is outside the allowed root whitelist".to_string(),
        ));
    }
    canonical
        .to_str()
        .map(str::to_string)
        .ok_or_else(|| WatcherError::Denied("cwd is not valid UTF-8".to_string()))
}

fn validate_watcher_config(
    watcher: &ScheduledWatcher,
    allowed_dirs: &[PathBuf],
) -> Result<String, WatcherError> {
    validate_watcher_id(&watcher.watcher_id)?;
    validate_argv_policy(&watcher.argv)?;
    canonicalize_allowed_cwd(&watcher.cwd, allowed_dirs)
}

fn sanitize_title(raw: &str) -> String {
    let cleaned: String = raw.chars().filter(|ch| !ch.is_control()).collect();
    cleaned
        .trim()
        .chars()
        .take(MAX_TITLE_CHARS)
        .collect::<String>()
        .trim()
        .to_string()
}

/// Collapses whitespace, masks credentials through [`credential_mask`] BEFORE
/// truncating (so a secret cut at the boundary is still redacted), and bounds
/// the result to [`MAX_SUMMARY_CHARS`] characters.
pub fn sanitize_summary(raw: &str) -> String {
    let cleaned: String = raw
        .chars()
        .map(|ch| if ch.is_control() { ' ' } else { ch })
        .collect();
    let collapsed = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    let masked = credential_mask(&collapsed);
    masked
        .chars()
        .take(MAX_SUMMARY_CHARS)
        .collect::<String>()
        .trim()
        .to_string()
}

fn summarize_output(bytes: &[u8]) -> String {
    if bytes.is_empty() {
        return String::new();
    }
    let text = String::from_utf8_lossy(bytes);
    sanitize_summary(&text)
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    let digest = hasher.finalize();
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(64);
    for byte in digest {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(unix)]
extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
}

/// Sends `sig` to the isolated process group `pgid` with the native POSIX
/// `kill(2)` syscall. Every watcher child is spawned with `process_group(0)`,
/// so `pgid == child.id()`. ESRCH (3) means the group already exited and is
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
    // process id; spawn uses process_group(0) so kill(-pgid, sig) only targets
    // the watcher child's isolated process group.
    let rc = unsafe { kill(-(pgid as i32), sig) };
    if rc == 0 {
        return Ok(());
    }
    let error = std::io::Error::last_os_error();
    if error.raw_os_error() == Some(3) {
        Ok(())
    } else {
        Err(error)
    }
}

#[cfg(windows)]
fn signal_group(pgid: u32, sig: i32) -> std::io::Result<()> {
    let pid = pgid.to_string();
    let mut args = vec!["/PID", pid.as_str(), "/T"];
    if sig == SIGKILL {
        args.push("/F");
    }
    let _ = std::process::Command::new("taskkill")
        .args(&args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
    Ok(())
}

#[cfg(not(any(unix, windows)))]
fn signal_group(_pgid: u32, _sig: i32) -> std::io::Result<()> {
    Ok(())
}