#![cfg(feature = "iroh-transport")]

//! Offline integration coverage for the V36-A host-side watcher scheduler:
//! Fail-Closed argv/cwd policy, atomic 0600 persistence, SHA-256 change-only
//! alert dedupe, credential_mask redaction, 64 KiB output truncation, estop
//! process-group termination, and the full watcher.* RPC chain over a local
//! iroh loopback endpoint (no public network required).

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use abel_hostd::identity::HostIdentity;
use abel_hostd::rpc::{
    read_json_frame, write_json_frame, ALPN, ERR_ESTOP_TRIGGERED, ERR_PEER_UNAUTHORIZED,
    ERR_WATCHER_UNAVAILABLE, HostService, RpcRequest, PROTOCOL_VERSION,
};
use abel_hostd::scheduler::{
    sha256_hex, ScheduledWatcher, WatcherError, WatcherInput, WatcherScheduler, MAX_OUTPUT_BYTES,
    MAX_SUMMARY_CHARS, MAX_WATCHERS, SCHEDULES_FILE, SCHEDULES_SCHEMA,
};
use abel_hostd::transport::{bind_endpoint, EndpointMode, HostRuntime};
use iroh::endpoint::Connection;
use iroh::{Endpoint, EndpointAddr};
use serde_json::{json, Value};
use tokio::io::AsyncWriteExt;

static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

struct TempDir(PathBuf);

impl TempDir {
    fn new(label: &str) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "abel-hostd-watcher-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        std::fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn watcher_input(id: &str, title: &str, argv: &[&str], cwd: &Path) -> WatcherInput {
    WatcherInput {
        watcher_id: id.to_string(),
        title: title.to_string(),
        interval_secs: None,
        enabled: None,
        argv: argv.iter().map(|value| (*value).to_string()).collect(),
        cwd: cwd.to_string_lossy().into_owned(),
        notify_on_change_only: None,
        timeout_secs: None,
    }
}

fn find_watcher(scheduler: &WatcherScheduler, watcher_id: &str) -> ScheduledWatcher {
    scheduler
        .list()
        .into_iter()
        .find(|watcher| watcher.watcher_id == watcher_id)
        .unwrap_or_else(|| panic!("watcher {watcher_id} missing from list()"))
}

#[test]
fn fail_closed_rejects_shell_interpreters_force_gated_hard_deny_and_cwd_escape() {
    let root = TempDir::new("failclosed");
    let state = root.path().join("state");
    let work = root.path().join("work");
    let nested = work.join("nested");
    let outside = root.path().join("outside");
    std::fs::create_dir_all(&nested).unwrap();
    std::fs::create_dir_all(&outside).unwrap();
    let scheduler = WatcherScheduler::open(&state, vec![work.clone()]).unwrap();

    // Direct shells / interpreters are always denied, even though they are
    // also on the two-tier ForceGated list.
    let shell_argv: &[&[&str]] = &[
        &["/bin/sh", "-c", "echo hi"],
        &["bash", "-c", "id"],
        &["/usr/bin/zsh", "-c", "id"],
        &["/bin/dash", "-c", "id"],
        &["fish", "-c", "id"],
        &["cmd", "/c", "dir"],
        &["powershell", "-Command", "Get-ChildItem"],
        &["pwsh", "-NoProfile", "-Command", "1"],
    ];
    for argv in shell_argv {
        let error = scheduler
            .upsert(watcher_input("shell-try", "shell", argv, &work))
            .expect_err("shell argv must be denied");
        assert!(
            matches!(error, WatcherError::Denied(_)),
            "unexpected error for {argv:?}: {error:?}"
        );
    }

    // ForceGated argv from classify_argv (network POST, git push, inline code,
    // shell metacharacters) is denied fail-closed.
    let force_gated_argv: &[&[&str]] = &[
        &["python3", "-c", "print(1)"],
        &["curl", "-X", "POST", "https://example.com"],
        &["git", "push", "origin", "main"],
        &["/bin/echo", "hi;rm"],
        &["/bin/echo", "a|b"],
    ];
    for argv in force_gated_argv {
        let error = scheduler
            .upsert(watcher_input("gated-try", "gated", argv, &work))
            .expect_err("force-gated argv must be denied");
        assert!(
            matches!(error, WatcherError::Denied(_)),
            "unexpected error for {argv:?}: {error:?}"
        );
    }

    // HardDeny argv from classify_argv.
    let hard_deny_argv: &[&[&str]] = &[
        &["sudo", "id"],
        &["rm", "-rf", "/"],
        &["mkfs.ext4", "/dev/sda"],
    ];
    for argv in hard_deny_argv {
        let error = scheduler
            .upsert(watcher_input("hard-try", "hard", argv, &work))
            .expect_err("hard-deny argv must be denied");
        assert!(
            matches!(error, WatcherError::Denied(_)),
            "unexpected error for {argv:?}: {error:?}"
        );
    }

    // cwd escapes: outside root, traversal string, symlink escape, missing dir.
    #[cfg(unix)]
    let symlink_escape = work.join("link-out");
    #[cfg(unix)]
    std::os::unix::fs::symlink(&outside, &symlink_escape).unwrap();
    let traversal = work.join("nested").join("..").join("..");
    let mut cwd_cases: Vec<PathBuf> = vec![
        outside.clone(),
        traversal,
        work.join("does-not-exist"),
    ];
    #[cfg(unix)]
    cwd_cases.push(symlink_escape);
    for cwd in &cwd_cases {
        let error = scheduler
            .upsert(watcher_input(
                "cwd-try",
                "cwd",
                &["/bin/echo", "hi"],
                cwd,
            ))
            .expect_err("cwd outside allowed roots must be denied");
        assert!(
            matches!(error, WatcherError::Denied(_)),
            "unexpected error for cwd {}: {error:?}",
            cwd.display()
        );
    }

    // Invalid ids and empty argv fail as INVALID_REQUEST, empty title too.
    let mut bad_id = watcher_input("a", "short id", &["/bin/echo", "hi"], &work);
    assert!(matches!(
        scheduler.upsert(bad_id.clone()),
        Err(WatcherError::Invalid(_))
    ));
    bad_id.watcher_id = "Bad_ID".to_string();
    assert!(matches!(
        scheduler.upsert(bad_id),
        Err(WatcherError::Invalid(_))
    ));
    let empty_argv = watcher_input("empty-argv", "empty", &[], &work);
    assert!(matches!(
        scheduler.upsert(empty_argv),
        Err(WatcherError::Invalid(_))
    ));
    let empty_title = watcher_input("empty-title", " \u{0007} ", &["/bin/echo", "hi"], &work);
    assert!(matches!(
        scheduler.upsert(empty_title),
        Err(WatcherError::Invalid(_))
    ));

    assert!(scheduler.list().is_empty());

    // An empty allowed_dirs whitelist denies everything fail-closed.
    let empty_scheduler = WatcherScheduler::open(root.path().join("state-empty"), vec![]).unwrap();
    let error = empty_scheduler
        .upsert(watcher_input(
            "no-roots",
            "no roots",
            &["/bin/echo", "hi"],
            &work,
        ))
        .expect_err("empty allowed_dirs must deny every cwd");
    assert!(matches!(error, WatcherError::Denied(_)));
}

#[test]
fn upsert_clamps_defaults_sanitizes_title_enforces_limit_and_persists_0600() {
    let root = TempDir::new("upsert");
    let state = root.path().join("state");
    let work = root.path().join("work");
    std::fs::create_dir_all(&work).unwrap();
    let before = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64;

    let (defaults, clamped_low, clamped_high, reopened) = {
        let scheduler = WatcherScheduler::open(&state, vec![work.clone()]).unwrap();

        let defaults = scheduler
            .upsert(watcher_input(
                "defaults",
                "  A\u{0007}B\u{0000}  ",
                &["/bin/echo", "hello"],
                &work,
            ))
            .unwrap();
        assert_eq!(defaults.title, "AB");
        assert_eq!(defaults.interval_secs, 900);
        assert_eq!(defaults.timeout_secs, 30);
        assert!(defaults.enabled);
        assert!(defaults.notify_on_change_only);
        assert_eq!(defaults.run_count, 0);
        assert_eq!(defaults.consecutive_failures, 0);
        assert!(defaults.last_run_ms.is_none());
        assert!(defaults.last_output_sha256.is_none());
        assert!(defaults.next_run_ms >= before + 900 * 1000);
        assert_eq!(
            defaults.cwd,
            std::fs::canonicalize(&work).unwrap().to_string_lossy()
        );

        let mut low = watcher_input("clamp-low", "low", &["/bin/echo", "lo"], &work);
        low.interval_secs = Some(1);
        low.timeout_secs = Some(1);
        low.enabled = Some(false);
        low.notify_on_change_only = Some(false);
        let clamped_low = scheduler.upsert(low).unwrap();
        assert_eq!(clamped_low.interval_secs, 60);
        assert_eq!(clamped_low.timeout_secs, 5);
        assert!(!clamped_low.enabled);
        assert!(!clamped_low.notify_on_change_only);

        let long_title = "x".repeat(120);
        let mut high = watcher_input("clamp-high", &long_title, &["/bin/echo", "hi"], &work);
        high.interval_secs = Some(9_999_999);
        high.timeout_secs = Some(9_999);
        let clamped_high = scheduler.upsert(high).unwrap();
        assert_eq!(clamped_high.interval_secs, 86_400);
        assert_eq!(clamped_high.timeout_secs, 120);
        assert_eq!(clamped_high.title.chars().count(), 80);
        assert_eq!(clamped_high.title, "x".repeat(80));

        // Persisted file is 0600 and carries the documented schema.
        let schedules_path = state.join(SCHEDULES_FILE);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&schedules_path)
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o600, "schedules.json must be mode 0600");
        }
        let persisted: Value =
            serde_json::from_slice(&std::fs::read(&schedules_path).unwrap()).unwrap();
        assert_eq!(persisted["schema"], SCHEDULES_SCHEMA);
        assert_eq!(persisted["watchers"].as_array().unwrap().len(), 3);
        drop(scheduler);

        // Reopen from disk: schedules survive and re-validate cleanly.
        let reopened = WatcherScheduler::open(&state, vec![work.clone()]).unwrap();
        let listed = reopened.list();
        assert_eq!(listed.len(), 3);
        let restored = find_watcher(&reopened, "defaults");
        assert_eq!(restored.title, "AB");
        assert_eq!(restored.interval_secs, 900);
        assert_eq!(restored.argv, vec!["/bin/echo", "hello"]);
        assert_eq!(find_watcher(&reopened, "clamp-low").interval_secs, 60);
        (defaults, clamped_low, clamped_high, reopened)
    };
    assert_eq!(find_watcher(&reopened, "defaults"), defaults);
    assert_eq!(find_watcher(&reopened, "clamp-low"), clamped_low);
    assert_eq!(find_watcher(&reopened, "clamp-high"), clamped_high);

    // MAX_WATCHERS = 32; duplicates update in place, the 33rd new id is
    // rejected with LIMIT_EXCEEDED.
    let mut next_index = 0u32;
    while reopened.list().len() < MAX_WATCHERS {
        let id = format!("fill-{next_index}");
        next_index += 1;
        reopened
            .upsert(watcher_input(&id, "fill", &["/bin/echo", "x"], &work))
            .unwrap();
    }
    assert_eq!(reopened.list().len(), MAX_WATCHERS);
    let overflow = reopened
        .upsert(watcher_input(
            "overflow",
            "overflow",
            &["/bin/echo", "x"],
            &work,
        ))
        .expect_err("33rd watcher must be rejected");
    assert!(matches!(overflow, WatcherError::LimitExceeded(_)));
    // Updating an existing id while full is still allowed.
    let mut update = watcher_input("defaults", "updated title", &["/bin/echo", "hello"], &work);
    update.interval_secs = Some(900);
    let updated = reopened.upsert(update).unwrap();
    assert_eq!(updated.title, "updated title");
    assert_eq!(reopened.list().len(), MAX_WATCHERS);

    reopened.delete("defaults").unwrap();
    assert_eq!(reopened.list().len(), MAX_WATCHERS - 1);
    assert!(matches!(
        reopened.delete("defaults"),
        Err(WatcherError::NotFound(_))
    ));
    assert!(matches!(
        reopened.delete("a"),
        Err(WatcherError::Invalid(_))
    ));
}

#[tokio::test]
async fn notify_on_change_only_dedupes_sha256_and_ring_buffer_caps_at_fifty() {
    let root = TempDir::new("dedupe");
    let state = root.path().join("state");
    let work = root.path().join("work");
    std::fs::create_dir_all(&work).unwrap();
    let watched = work.join("status.txt");
    std::fs::write(&watched, b"build ok\n").unwrap();
    let scheduler = WatcherScheduler::open(&state, vec![work.clone()]).unwrap();

    let watched_arg = watched.to_string_lossy().into_owned();
    let mut change_watch = watcher_input(
        "change-watch",
        "状态文件",
        &["/bin/cat", watched_arg.as_str()],
        &work,
    );
    change_watch.interval_secs = Some(60);
    scheduler.upsert(change_watch).unwrap();

    // First run establishes the digest baseline and raises the first alert.
    let first = scheduler.run_now("change-watch").await.unwrap();
    assert!(!first.skipped);
    assert_eq!(first.exit_code, Some(0));
    assert_eq!(first.summary, "build ok");
    assert!(first.changed);
    assert!(first.alerted);
    assert_eq!(first.alert_seq, Some(1));
    assert_eq!(
        first.output_sha256.as_deref(),
        Some(sha256_hex(b"build ok\n").as_str())
    );
    let watcher = find_watcher(&scheduler, "change-watch");
    assert_eq!(watcher.run_count, 1);
    assert_eq!(watcher.consecutive_failures, 0);
    assert_eq!(watcher.last_exit_code, Some(0));
    assert_eq!(watcher.last_summary, "build ok");
    assert!(watcher.last_run_ms.is_some());
    assert!(watcher.next_run_ms >= watcher.last_run_ms.unwrap() + 60 * 1000);

    // Identical output -> same SHA-256 -> no new alert.
    let second = scheduler.run_now("change-watch").await.unwrap();
    assert!(!second.changed);
    assert!(!second.alerted);
    assert_eq!(second.alert_seq, None);
    assert_eq!(scheduler.alerts(0, 50).len(), 1);

    // Output change -> changed=true -> new alert.
    std::fs::write(&watched, b"build failed\n").unwrap();
    let third = scheduler.run_now("change-watch").await.unwrap();
    assert!(third.changed);
    assert!(third.alerted);
    assert_eq!(third.alert_seq, Some(2));
    assert_eq!(third.summary, "build failed");
    let alerts = scheduler.alerts(0, 50);
    assert_eq!(alerts.len(), 2);
    assert_eq!(alerts[1].watcher_id, "change-watch");
    assert_eq!(alerts[1].title, "状态文件");
    assert_eq!(alerts[1].summary, "build failed");
    assert_eq!(alerts[1].changed, true);
    assert_eq!(alerts[1].exit_code, Some(0));
    assert!(alerts[1].created_ms > 0);

    // Same output again after the change -> deduped.
    let fourth = scheduler.run_now("change-watch").await.unwrap();
    assert!(!fourth.alerted);
    assert_eq!(scheduler.alerts(0, 50).len(), 2);
    assert_eq!(find_watcher(&scheduler, "change-watch").run_count, 4);

    // notify_on_change_only=false alerts on every run even when unchanged.
    let mut always = watcher_input("always-alert", "always", &["/bin/echo", "tick"], &work);
    always.notify_on_change_only = Some(false);
    scheduler.upsert(always).unwrap();
    let fifth = scheduler.run_now("always-alert").await.unwrap();
    assert!(fifth.alerted);
    assert_eq!(fifth.alert_seq, Some(3));
    let sixth = scheduler.run_now("always-alert").await.unwrap();
    assert!(sixth.alerted);
    assert!(!sixth.changed);
    assert_eq!(sixth.alert_seq, Some(4));
    assert_eq!(scheduler.alerts(2, 50).len(), 2);
    assert_eq!(scheduler.alerts(0, 2).len(), 2);
    assert_eq!(scheduler.alerts(0, 2)[0].seq, 1);

    // Ring buffer keeps at most MAX_ALERTS (50) newest alerts.
    for _ in 0..55 {
        scheduler.run_now("always-alert").await.unwrap();
    }
    let all = scheduler.alerts(0, 100);
    assert_eq!(all.len(), 50);
    assert_eq!(scheduler.latest_alert_seq(), 59);
    assert_eq!(all.first().unwrap().seq, 10);
    assert_eq!(all.last().unwrap().seq, 59);
    assert_eq!(
        scheduler.alerts(40, 100).iter().map(|a| a.seq).collect::<Vec<_>>(),
        (41..=59).collect::<Vec<_>>()
    );
}

#[tokio::test]
async fn summary_and_alerts_are_credential_masked_and_output_truncates_to_64kib() {
    let root = TempDir::new("mask");
    let state = root.path().join("state");
    let work = root.path().join("work");
    std::fs::create_dir_all(&work).unwrap();
    let secrets = work.join("secrets.txt");
    std::fs::write(
        &secrets,
        b"API_KEY=super-secret-value sk-abcdefghijklmnop token=abc123 ok\n",
    )
    .unwrap();
    let scheduler = WatcherScheduler::open(&state, vec![work.clone()]).unwrap();
    let secrets_arg = secrets.to_string_lossy().into_owned();

    scheduler
        .upsert(watcher_input(
            "secret-watch",
            "secret",
            &["/bin/cat", secrets_arg.as_str()],
            &work,
        ))
        .unwrap();
    let outcome = scheduler.run_now("secret-watch").await.unwrap();
    for raw_secret in ["super-secret-value", "sk-abcdefghijklmnop", "abc123"] {
        assert!(
            !outcome.summary.contains(raw_secret),
            "summary leaked {raw_secret}: {}",
            outcome.summary
        );
        assert!(!find_watcher(&scheduler, "secret-watch")
            .last_summary
            .contains(raw_secret));
    }
    assert!(outcome.summary.contains("API_KEY=<redacted>"), "{}", outcome.summary);
    assert!(outcome.summary.contains("sk-<redacted>"), "{}", outcome.summary);
    assert!(outcome.summary.contains("token=<redacted>"), "{}", outcome.summary);
    assert!(outcome.summary.contains(" ok"));
    assert!(outcome.summary.chars().count() <= MAX_SUMMARY_CHARS);
    let alerts = scheduler.alerts(0, 10);
    assert_eq!(alerts.len(), 1);
    assert_eq!(alerts[0].summary, outcome.summary);
    for raw_secret in ["super-secret-value", "sk-abcdefghijklmnop", "abc123"] {
        assert!(!alerts[0].summary.contains(raw_secret));
    }

    // Secret placed past the 240-char summary boundary is masked BEFORE
    // truncation, so no partial secret leaks into last_summary.
    let boundary = work.join("boundary.txt");
    let boundary_text = format!("{} API_KEY=boundary-secret-value\n", "x".repeat(230));
    std::fs::write(&boundary, boundary_text.as_bytes()).unwrap();
    let boundary_arg = boundary.to_string_lossy().into_owned();
    scheduler
        .upsert(watcher_input(
            "boundary-watch",
            "boundary",
            &["/bin/cat", boundary_arg.as_str()],
            &work,
        ))
        .unwrap();
    let outcome = scheduler.run_now("boundary-watch").await.unwrap();
    assert!(outcome.summary.chars().count() <= MAX_SUMMARY_CHARS);
    assert!(!outcome.summary.contains("boundary-secret"));
    assert!(!outcome.summary.contains("boundary-"));
    assert!(!find_watcher(&scheduler, "boundary-watch")
        .last_summary
        .contains("boundary-secret"));

    // Combined output is truncated to 64 KiB before hashing.
    let big = work.join("big.txt");
    let mut big_bytes = vec![b'A'; 70 * 1024];
    let tail = b"API_KEY=tail-secret-value";
    big_bytes.extend_from_slice(tail);
    std::fs::write(&big, &big_bytes).unwrap();
    let big_arg = big.to_string_lossy().into_owned();
    scheduler
        .upsert(watcher_input(
            "big-watch",
            "big",
            &["/bin/cat", big_arg.as_str()],
            &work,
        ))
        .unwrap();
    let outcome = scheduler.run_now("big-watch").await.unwrap();
    let expected_digest = sha256_hex(&big_bytes[..MAX_OUTPUT_BYTES]);
    assert_eq!(outcome.output_sha256.as_deref(), Some(expected_digest.as_str()));
    assert_eq!(outcome.summary.chars().count(), MAX_SUMMARY_CHARS);
    assert!(outcome.summary.chars().all(|ch| ch == 'A'));
    assert_eq!(find_watcher(&scheduler, "big-watch").run_count, 1);
}

#[tokio::test]
async fn estop_kills_running_process_group_stops_tick_and_refuses_run_now_then_reset_resumes() {
    let root = TempDir::new("estop");
    let state = root.path().join("state");
    let work = root.path().join("work");
    std::fs::create_dir_all(&work).unwrap();
    let scheduler = Arc::new(WatcherScheduler::open(&state, vec![work.clone()]).unwrap());

    let mut sleeper = watcher_input("sleeper", "sleep", &["/bin/sleep", "30"], &work);
    sleeper.enabled = Some(false);
    sleeper.timeout_secs = Some(120);
    scheduler.upsert(sleeper).unwrap();
    let mut ticker_input = watcher_input("ticker", "ticker", &["/bin/true"], &work);
    ticker_input.interval_secs = Some(60);
    let ticker = scheduler.upsert(ticker_input).unwrap();
    assert_eq!(ticker.interval_secs, 60);

    // Estop while nothing runs: tick is a no-op and run_now is refused.
    assert_eq!(scheduler.trigger_estop(), 0);
    assert!(scheduler.is_estop_triggered());
    assert!(scheduler.tick_due(u64::MAX).await.is_empty());
    assert_eq!(find_watcher(&scheduler, "ticker").run_count, 0);
    let refused = scheduler.run_now("ticker").await.expect_err("estop refuses run_now");
    assert!(matches!(refused, WatcherError::Estop(_)));
    assert_eq!(refused.code(), ERR_ESTOP_TRIGGERED);

    // Reset resumes ticks: the due enabled ticker runs through /bin/true.
    scheduler.reset_estop();
    assert!(!scheduler.is_estop_triggered());
    let outcomes = scheduler.tick_due(ticker.next_run_ms).await;
    assert_eq!(outcomes.len(), 1);
    assert_eq!(outcomes[0].watcher_id, "ticker");
    assert_eq!(outcomes[0].exit_code, Some(0));
    assert!(!outcomes[0].skipped);
    let listed = find_watcher(&scheduler, "ticker");
    assert_eq!(listed.run_count, 1);
    assert_eq!(listed.consecutive_failures, 0);
    let ticker_after_first = listed.next_run_ms;
    assert_eq!(ticker_after_first, ticker.next_run_ms + 60 * 1000);

    // Long-running child started via run_now is killed by estop via
    // kill(-pgid, SIGTERM) and the awaiting call resolves with ESTOP.
    let running_scheduler = scheduler.clone();
    let handle = tokio::spawn(async move { running_scheduler.run_now("sleeper").await });
    tokio::time::sleep(Duration::from_millis(250)).await;
    let started = Instant::now();
    let killed = scheduler.trigger_estop();
    assert_eq!(killed, 1, "one running watcher process group must be signalled");
    let result = tokio::time::timeout(Duration::from_secs(5), handle)
        .await
        .expect("estop termination does not hang")
        .unwrap();
    assert!(matches!(result, Err(WatcherError::Estop(_))), "{result:?}");
    assert!(
        started.elapsed() < Duration::from_secs(3),
        "estop should terminate promptly, took {:?}",
        started.elapsed()
    );
    let sleeper_state = find_watcher(&scheduler, "sleeper");
    assert_eq!(sleeper_state.run_count, 1);
    assert_eq!(sleeper_state.consecutive_failures, 1);
    assert!(sleeper_state.last_summary.contains("estop"));

    // While estop is active, ticks are no-ops and run_now stays refused.
    assert!(scheduler.tick_due(u64::MAX).await.is_empty());
    assert_eq!(find_watcher(&scheduler, "ticker").run_count, 1);
    assert!(matches!(
        scheduler.run_now("ticker").await,
        Err(WatcherError::Estop(_))
    ));

    // After reset, tick resumes; per-watcher concurrency limit is 1 so a
    // second run_now while running is skipped, and estop cleans it up.
    scheduler.reset_estop();
    let resumed = scheduler.tick_due(ticker_after_first).await;
    assert_eq!(resumed.len(), 1);
    assert_eq!(find_watcher(&scheduler, "ticker").run_count, 2);

    let running_scheduler = scheduler.clone();
    let first_run = tokio::spawn(async move { running_scheduler.run_now("sleeper").await });
    tokio::time::sleep(Duration::from_millis(200)).await;
    let skipped = scheduler.run_now("sleeper").await.unwrap();
    assert!(skipped.skipped);
    assert!(!skipped.alerted);
    let killed = scheduler.trigger_estop();
    assert_eq!(killed, 1);
    let first_result = tokio::time::timeout(Duration::from_secs(5), first_run)
        .await
        .unwrap()
        .unwrap();
    assert!(matches!(first_result, Err(WatcherError::Estop(_))));
    scheduler.reset_estop();
}

// --- iroh loopback harness (same shape as tests/iroh_loopback.rs) ---

async fn start_host(dir: &TempDir) -> HostRuntime {
    HostRuntime::start(dir.path().to_path_buf(), EndpointMode::Local)
        .await
        .expect("host runtime starts locally")
}

async fn new_client(label: &str) -> (TempDir, Endpoint) {
    let dir = TempDir::new(label);
    let identity = HostIdentity::load_or_create(dir.path()).expect("client identity");
    let endpoint = bind_endpoint(&identity, EndpointMode::Local)
        .await
        .expect("client endpoint binds locally");
    (dir, endpoint)
}

async fn connect(endpoint: &Endpoint, host_addr: &EndpointAddr) -> Connection {
    tokio::time::timeout(
        Duration::from_secs(10),
        endpoint.connect(host_addr.clone(), ALPN),
    )
    .await
    .expect("connect does not hang")
    .expect("connect succeeds")
}

async fn send_frame(connection: &Connection, frame: &Value) -> Value {
    let (mut send, mut recv) = connection.open_bi().await.expect("open bi stream");
    write_json_frame(&mut send, frame)
        .await
        .expect("write frame");
    let _ = send.shutdown().await;
    tokio::time::timeout(Duration::from_secs(10), read_json_frame(&mut recv))
        .await
        .expect("response frame arrives")
        .expect("response frame is valid")
        .expect("response frame is present")
}

fn pair_frame(token: &str, label: &str) -> Value {
    json!({
        "type": "pair",
        "protocol_version": PROTOCOL_VERSION,
        "pair_token": token,
        "device_label": label,
    })
}

fn rpc_frame(
    request_id: &str,
    tier: &str,
    tool_id: &str,
    args: Value,
    deadline_ms: u64,
    preview_token: Option<&str>,
) -> Value {
    json!({
        "protocol_version": PROTOCOL_VERSION,
        "request_id": request_id,
        "effect_tier": tier,
        "tool_id": tool_id,
        "args": args,
        "deadline_ms": deadline_ms,
        "preview_token": preview_token,
    })
}

fn control_frame(kind: &str, request_id: Option<&str>) -> Value {
    json!({
        "type": kind,
        "protocol_version": PROTOCOL_VERSION,
        "request_id": request_id,
    })
}

#[tokio::test]
async fn watcher_rpc_over_iroh_loopback_is_fail_closed_until_mounted_and_full_chain() {
    let host_dir = TempDir::new("rpc-host");
    let work_dir = host_dir.path().join("watch-root");
    std::fs::create_dir_all(&work_dir).unwrap();
    let note_path = work_dir.join("note.txt");
    std::fs::write(&note_path, b"hello watcher\n").unwrap();
    let note_arg = note_path.to_string_lossy().into_owned();

    let runtime = start_host(&host_dir).await;
    let host_addr = runtime.addr();
    let (_client_dir, endpoint) = new_client("rpc-client").await;
    let ticket = runtime
        .service()
        .pairing()
        .open_ticket(
            host_dir.path(),
            &runtime.node_id().to_string(),
            120,
            None,
            None,
        )
        .unwrap();
    let connection = connect(&endpoint, &host_addr).await;
    let paired = send_frame(
        &connection,
        &pair_frame(&ticket.pair_token, "loopback-phone"),
    )
    .await;
    assert_eq!(paired["ok"], true, "pairing failed: {paired}");
    drop(connection);
    let connection = connect(&endpoint, &host_addr).await;

    // Manifest advertises the watcher tools with server-enforced tiers.
    let manifest = send_frame(
        &connection,
        &rpc_frame(
            "req-manifest-0",
            "read_only",
            "host.manifest",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(manifest["ok"], true, "{manifest}");
    let rpcs = manifest["payload"]["rpcs"].as_array().unwrap();
    for (tool_id, tier) in [
        ("watcher.list", "read_only"),
        ("watcher.alerts", "read_only"),
        ("watcher.upsert", "gated"),
        ("watcher.delete", "gated"),
        ("watcher.run_now", "gated"),
    ] {
        assert!(
            rpcs.iter()
                .any(|entry| entry["tool_id"] == tool_id && entry["effect_tier"] == tier),
            "manifest missing {tool_id} with tier {tier}: {rpcs:?}"
        );
    }
    assert_eq!(manifest["payload"]["watcher_scheduler"]["mounted"], false);
    assert_eq!(
        manifest["payload"]["security_invariants"]["watcher_argv_fail_closed"],
        true
    );

    // Unmounted scheduler: every watcher tool fails closed with
    // WATCHER_UNAVAILABLE (even read_only list and gated upsert without token).
    let unmounted_list = send_frame(
        &connection,
        &rpc_frame(
            "req-list-unmounted",
            "read_only",
            "watcher.list",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(unmounted_list["ok"], false, "{unmounted_list}");
    assert_eq!(
        unmounted_list["error_code"],
        ERR_WATCHER_UNAVAILABLE,
        "{unmounted_list}"
    );
    let unmounted_upsert = send_frame(
        &connection,
        &rpc_frame(
            "req-upsert-unmounted",
            "gated",
            "watcher.upsert",
            json!({"watcher_id": "loop-watch"}),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(unmounted_upsert["error_code"], ERR_WATCHER_UNAVAILABLE);

    // Mount the scheduler on the running host.
    let scheduler = Arc::new(
        WatcherScheduler::open(host_dir.path().join("watcher-state"), vec![work_dir.clone()])
            .unwrap(),
    );
    runtime
        .service()
        .attach_watcher_scheduler(scheduler)
        .unwrap();
    let manifest = send_frame(
        &connection,
        &rpc_frame(
            "req-manifest-1",
            "read_only",
            "host.manifest",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(manifest["payload"]["watcher_scheduler"]["mounted"], true);

    // Gated watcher tools authorize via the paired-peer identity, not a dummy
    // preview_token: an authenticated paired peer succeeds WITHOUT a token
    // even when the caller lies about effect_tier=read_only (effective tier is
    // still enforced server-side).
    let tokenless_upsert = send_frame(
        &connection,
        &rpc_frame(
            "req-upsert-no-token",
            "read_only",
            "watcher.upsert",
            json!({
                "watcher_id": "loop-watch",
                "title": "回环守望",
                "argv": ["/bin/cat", note_arg],
                "cwd": work_dir,
                "interval_secs": 120,
                "timeout_secs": 10,
                "notify_on_change_only": true,
            }),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(tokenless_upsert["ok"], true, "{tokenless_upsert}");
    assert_eq!(
        tokenless_upsert["payload"]["watcher"]["watcher_id"],
        "loop-watch"
    );

    // Denied argv (direct shell) is rejected fail-closed over the wire.
    let denied = send_frame(
        &connection,
        &rpc_frame(
            "req-upsert-denied",
            "gated",
            "watcher.upsert",
            json!({
                "watcher_id": "shell-watch",
                "title": "shell",
                "argv": ["/bin/sh", "-c", "echo pwned"],
                "cwd": work_dir,
            }),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(denied["ok"], false, "{denied}");
    assert_eq!(denied["error_code"], "WATCHER_DENIED", "{denied}");

    // Invalid args -> WATCHER_INVALID_REQUEST.
    let invalid = send_frame(
        &connection,
        &rpc_frame(
            "req-upsert-invalid",
            "gated",
            "watcher.upsert",
            json!({}),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(invalid["ok"], false, "{invalid}");
    assert_eq!(invalid["error_code"], "WATCHER_INVALID_REQUEST");

    // Valid upsert (gated + preview_token).
    let upserted = send_frame(
        &connection,
        &rpc_frame(
            "req-upsert",
            "gated",
            "watcher.upsert",
            json!({
                "watcher_id": "loop-watch",
                "title": "回环守望",
                "argv": ["/bin/cat", note_arg],
                "cwd": work_dir,
                "interval_secs": 120,
                "timeout_secs": 10,
                "notify_on_change_only": true,
            }),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(upserted["ok"], true, "{upserted}");
    assert_eq!(upserted["payload"]["watcher"]["watcher_id"], "loop-watch");
    assert_eq!(upserted["payload"]["watcher"]["interval_secs"], 120);
    assert_eq!(upserted["payload"]["watcher"]["timeout_secs"], 10);
    assert_eq!(
        upserted["payload"]["watcher"]["notify_on_change_only"],
        true
    );

    let listed = send_frame(
        &connection,
        &rpc_frame(
            "req-list",
            "read_only",
            "watcher.list",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(listed["ok"], true, "{listed}");
    assert_eq!(listed["payload"]["watchers"].as_array().unwrap().len(), 1);
    assert_eq!(
        listed["payload"]["watchers"][0]["watcher_id"],
        "loop-watch"
    );
    assert_eq!(listed["payload"]["estop_triggered"], false);

    // run_now gated + preview_token -> real /bin/cat execution.
    let ran = send_frame(
        &connection,
        &rpc_frame(
            "req-run",
            "gated",
            "watcher.run_now",
            json!({"watcher_id": "loop-watch"}),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(ran["ok"], true, "{ran}");
    assert_eq!(ran["payload"]["skipped"], false);
    assert_eq!(ran["payload"]["exit_code"], 0);
    assert_eq!(ran["payload"]["changed"], true);
    assert_eq!(ran["payload"]["alerted"], true);
    assert_eq!(ran["payload"]["alert_seq"], 1);
    assert_eq!(ran["payload"]["summary"], "hello watcher");
    assert_eq!(
        ran["payload"]["output_sha256"],
        sha256_hex(b"hello watcher\n")
    );

    let alerts = send_frame(
        &connection,
        &rpc_frame(
            "req-alerts",
            "read_only",
            "watcher.alerts",
            json!({"since_seq": 0, "limit": 10}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(alerts["ok"], true, "{alerts}");
    assert_eq!(alerts["payload"]["latest_seq"], 1);
    let alerts_array = alerts["payload"]["alerts"].as_array().unwrap();
    assert_eq!(alerts_array.len(), 1);
    assert_eq!(alerts_array[0]["seq"], 1);
    assert_eq!(alerts_array[0]["watcher_id"], "loop-watch");
    assert_eq!(alerts_array[0]["title"], "回环守望");
    assert_eq!(alerts_array[0]["summary"], "hello watcher");
    assert_eq!(alerts_array[0]["changed"], true);

    // Second run with identical output is deduped over the wire too; passing
    // no preview_token confirms paired-peer watcher.run_now works tokenless.
    let rerun = send_frame(
        &connection,
        &rpc_frame(
            "req-run-2",
            "gated",
            "watcher.run_now",
            json!({"watcher_id": "loop-watch"}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(rerun["ok"], true, "{rerun}");
    assert_eq!(rerun["payload"]["alerted"], false);
    assert_eq!(rerun["payload"]["changed"], false);
    assert_eq!(rerun["payload"]["alert_seq"], Value::Null);
    let alerts = send_frame(
        &connection,
        &rpc_frame(
            "req-alerts-2",
            "read_only",
            "watcher.alerts",
            json!({"since_seq": 1}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(alerts["payload"]["alerts"].as_array().unwrap().len(), 0);
    assert_eq!(alerts["payload"]["latest_seq"], 1);

    // delete gated + preview_token; deleting again is WATCHER_NOT_FOUND.
    let deleted = send_frame(
        &connection,
        &rpc_frame(
            "req-delete",
            "gated",
            "watcher.delete",
            json!({"watcher_id": "loop-watch"}),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(deleted["ok"], true, "{deleted}");
    assert_eq!(deleted["payload"]["deleted"], true);
    let deleted_again = send_frame(
        &connection,
        &rpc_frame(
            "req-delete-2",
            "gated",
            "watcher.delete",
            json!({"watcher_id": "loop-watch"}),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(deleted_again["ok"], false, "{deleted_again}");
    assert_eq!(deleted_again["error_code"], "WATCHER_NOT_FOUND");

    // ESTOP control frame propagates to the scheduler: further run_now is
    // refused with ESTOP_TRIGGERED and list reports estop_triggered=true.
    let ticker = send_frame(
        &connection,
        &rpc_frame(
            "req-upsert-ticker",
            "gated",
            "watcher.upsert",
            json!({
                "watcher_id": "estop-watch",
                "title": "estop",
                "argv": ["/bin/true"],
                "cwd": work_dir,
            }),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(ticker["ok"], true, "{ticker}");
    let estop = send_frame(&connection, &control_frame("ESTOP", None)).await;
    assert_eq!(estop["ok"], true, "{estop}");
    assert_eq!(estop["status"], ERR_ESTOP_TRIGGERED);
    let refused = send_frame(
        &connection,
        &rpc_frame(
            "req-run-estop",
            "gated",
            "watcher.run_now",
            json!({"watcher_id": "estop-watch"}),
            5_000,
            Some("preview-watcher-1"),
        ),
    )
    .await;
    assert_eq!(refused["ok"], false, "{refused}");
    assert_eq!(refused["error_code"], ERR_ESTOP_TRIGGERED, "{refused}");
    let listed = send_frame(
        &connection,
        &rpc_frame(
            "req-list-estop",
            "read_only",
            "watcher.list",
            json!({}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(listed["payload"]["estop_triggered"], true);
    assert_eq!(listed["payload"]["watchers"][0]["run_count"], 0);

    // Schedules file lives inside the host state dir with the documented schema.
    let persisted: Value = serde_json::from_slice(
        &std::fs::read(host_dir.path().join("watcher-state").join(SCHEDULES_FILE)).unwrap(),
    )
    .unwrap();
    assert_eq!(persisted["schema"], SCHEDULES_SCHEMA);
    assert_eq!(persisted["watchers"][0]["watcher_id"], "estop-watch");

    // watcher.delete without preview_token also succeeds for a paired peer.
    let deleted_without_token = send_frame(
        &connection,
        &rpc_frame(
            "req-delete-estop-no-token",
            "gated",
            "watcher.delete",
            json!({"watcher_id": "estop-watch"}),
            5_000,
            None,
        ),
    )
    .await;
    assert_eq!(
        deleted_without_token["ok"], true,
        "{deleted_without_token}"
    );
    assert_eq!(deleted_without_token["payload"]["deleted"], true);

    drop(connection);
    let _ = &runtime;
}

#[tokio::test]
async fn watcher_mutations_fail_closed_for_unpaired_or_revoked_peers() {
    let host_dir = TempDir::new("rpc-auth");
    let work_dir = host_dir.path().join("watch-root");
    std::fs::create_dir_all(&work_dir).unwrap();
    let scheduler = Arc::new(
        WatcherScheduler::open(host_dir.path().join("watcher-state"), vec![work_dir.clone()])
            .unwrap(),
    );
    let service = HostService::new(host_dir.path().to_path_buf(), "host-auth".to_string());
    service.attach_watcher_scheduler(scheduler).unwrap();

    let upsert_args = json!({
        "watcher_id": "auth-watch",
        "title": "auth",
        "argv": ["/bin/true"],
        "cwd": work_dir,
    });
    let cases = [
        ("watcher.upsert", upsert_args.clone()),
        ("watcher.delete", json!({"watcher_id": "auth-watch"})),
        ("watcher.run_now", json!({"watcher_id": "auth-watch"})),
    ];
    let unpaired_peer = "f".repeat(64);

    // Unauthenticated (no peer identity) and unpaired peers fail closed even
    // when they present a legacy non-empty preview_token.
    for (tool_id, args) in &cases {
        for peer in [None, Some(unpaired_peer.as_str())] {
            let request = RpcRequest {
                protocol_version: PROTOCOL_VERSION,
                request_id: format!("req-unauthorized-{tool_id}"),
                effect_tier: "gated".to_string(),
                tool_id: (*tool_id).to_string(),
                args: args.clone(),
                deadline_ms: 5_000,
                preview_token: Some("legacy-preview-token".to_string()),
            };
            let response = service.execute_rpc_for_peer(peer, &request).await;
            assert!(!response.ok, "{tool_id} {peer:?}: {response:?}");
            assert_eq!(
                response.error_code.as_deref(),
                Some(ERR_PEER_UNAUTHORIZED),
                "{tool_id} {peer:?}: {response:?}"
            );
        }
    }

    // A paired (authorized) peer succeeds without a preview_token and stays
    // backward compatible when an older client still sends one.
    let paired_peer = "a".repeat(64);
    abel_hostd::peers::authorize(
        host_dir.path(),
        &paired_peer,
        "watcher-test-peer",
        "2026-12-25T00:00:00Z",
    )
    .unwrap();
    for (request_id, tool_id, args, token) in [
        ("req-paired-upsert-tokenless", "watcher.upsert", upsert_args.clone(), None),
        ("req-paired-upsert-legacy", "watcher.upsert", upsert_args.clone(), Some("legacy-preview-token")),
        ("req-paired-run-tokenless", "watcher.run_now", json!({"watcher_id": "auth-watch"}), None),
        ("req-paired-run-legacy", "watcher.run_now", json!({"watcher_id": "auth-watch"}), Some("legacy-preview-token")),
        ("req-paired-delete-tokenless", "watcher.delete", json!({"watcher_id": "auth-watch"}), None),
    ] {
        let request = RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: request_id.to_string(),
            effect_tier: "gated".to_string(),
            tool_id: tool_id.to_string(),
            args,
            deadline_ms: 5_000,
            preview_token: token.map(str::to_string),
        };
        let response = service
            .execute_rpc_for_peer(Some(&paired_peer), &request)
            .await;
        assert!(response.ok, "{request_id}: {response:?}");
    }

    // Revoking the peer immediately fails closed again.
    abel_hostd::peers::revoke(
        host_dir.path(),
        abel_hostd::peers::RevokeSelector::One(&paired_peer),
    )
    .unwrap();
    let request = RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: "req-revoked".to_string(),
        effect_tier: "gated".to_string(),
        tool_id: "watcher.upsert".to_string(),
        args: upsert_args,
        deadline_ms: 5_000,
        preview_token: None,
    };
    let response = service
        .execute_rpc_for_peer(Some(&paired_peer), &request)
        .await;
    assert!(!response.ok, "{response:?}");
    assert_eq!(
        response.error_code.as_deref(),
        Some(ERR_PEER_UNAUTHORIZED),
        "{response:?}"
    );
}