#![deny(unsafe_code)]

mod bootstrap;
mod pty_unix;
mod vt_grid;

pub use bootstrap::{
    extract_bootstrap_zip, BootstrapExtractReport, MAX_ENTRY_COUNT, MAX_SINGLE_FILE_BYTES,
    MAX_TOTAL_UNCOMPRESSED_BYTES,
};
pub use pty_unix::TerminalSession;
pub use vt_grid::{
    CellStyle, ScreenLine, ScreenSpan, TerminalColor, VtGrid, DEFAULT_COLS, DEFAULT_ROWS,
    DEFAULT_SCROLLBACK_LIMIT, MAX_COLS, MAX_ROWS, MAX_SCROLLBACK_LIMIT,
};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TerminalConfig {
    pub program: String,
    pub args: Vec<String>,
    pub working_dir: Option<String>,
    pub env: Vec<(String, String)>,
    pub inherit_env: bool,
    pub cols: u16,
    pub rows: u16,
    pub scrollback_limit: usize,
}

impl TerminalConfig {
    pub fn new(program: impl Into<String>) -> Self {
        Self {
            program: program.into(),
            args: Vec::new(),
            working_dir: None,
            env: Vec::new(),
            inherit_env: true,
            cols: DEFAULT_COLS,
            rows: DEFAULT_ROWS,
            scrollback_limit: DEFAULT_SCROLLBACK_LIMIT,
        }
    }
}

impl Default for TerminalConfig {
    fn default() -> Self {
        Self::new("/bin/sh")
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ExitStatus {
    pub code: Option<i32>,
    pub signal: Option<i32>,
}

impl ExitStatus {
    pub fn success(&self) -> bool {
        self.code == Some(0) && self.signal.is_none()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum TerminalError {
    #[error("invalid terminal config: {detail}")]
    InvalidConfig { detail: String },

    #[error("pty operation failed: {detail}")]
    PtyFailed { detail: String },

    #[error("spawn failed: {detail}")]
    SpawnFailed { detail: String },

    #[error("io failed: {detail}")]
    IoFailed { detail: String },

    #[error("security violation: {detail}")]
    SecurityViolation { detail: String },

    #[error("bootstrap limit exceeded: {detail}")]
    BootstrapLimitExceeded { detail: String },

    #[error("bootstrap format error: {detail}")]
    BootstrapInvalidFormat { detail: String },
}

#[cfg(test)]
mod tests {
    use std::fs::{self, File};
    use std::io::Write;
    use std::os::unix::fs::PermissionsExt;
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{Duration, Instant};

    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    use crate::bootstrap::{extract_bootstrap_zip_with_limits, ExtractLimits};
    use crate::pty_unix::probe_process_zero;
    use crate::{
        extract_bootstrap_zip, TerminalColor, TerminalConfig, TerminalError, TerminalSession,
        VtGrid,
    };

    static TEST_DIR_SEQ: AtomicU64 = AtomicU64::new(0);

    struct TempTestDir {
        path: PathBuf,
    }

    impl TempTestDir {
        fn new(prefix: &str) -> Self {
            let seq = TEST_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
            let pid = std::process::id();
            let path = std::env::temp_dir().join(format!("mars_terminal_core_{prefix}_{pid}_{seq}"));
            let _ = fs::remove_dir_all(&path);
            fs::create_dir_all(&path).expect("create temp test dir");
            Self { path }
        }

        fn path(&self) -> &Path {
            &self.path
        }
    }

    impl Drop for TempTestDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.path);
        }
    }

    #[test]
    fn pty_basic_output_and_exit_code() {
        let mut config = TerminalConfig::new("/bin/sh");
        config.args = vec![
            "-c".to_string(),
            "printf 'hello_mars\\n'; exit 7".to_string(),
        ];

        let session = TerminalSession::spawn(config).expect("spawn sh");

        let deadline = Instant::now() + Duration::from_secs(3);
        let mut exit_status = None;
        while Instant::now() < deadline {
            if let Some(status) = session.try_wait().expect("try_wait") {
                exit_status = Some(status);
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }

        let status = exit_status.expect("shell should exit within timeout");
        assert_eq!(status.code, Some(7));
        assert_eq!(status.signal, None);

        assert!(
            session.wait_for_output_drain(Duration::from_secs(2)),
            "reader thread should drain PTY output after child exits"
        );

        let snapshot = session.plain_text_snapshot(50);
        assert_eq!(snapshot.trim(), "hello_mars");
        assert!(!snapshot.contains('\x1b'));
    }

    #[test]
    fn pty_resize_updates_grid_dimensions() {
        let mut config = TerminalConfig::new("/bin/sh");
        config.args = vec!["-c".to_string(), "sleep 5".to_string()];

        let session = TerminalSession::spawn(config).expect("spawn sh");
        assert_eq!(session.dimensions(), (80, 24));

        let before_version = session.dirty_version();
        session.resize(120, 40).expect("resize 120x40");
        assert_eq!(session.dimensions(), (120, 40));
        assert!(session.dirty_version() > before_version);
        assert_eq!(session.screen_lines().len(), 40);

        // Clean up immediately via process-group emergency stop.
        let _ = session.kill_process_group().expect("kill_process_group");
    }

    #[test]
    fn pty_kill_process_group_eliminates_grandchild_and_zombies() {
        let mut config = TerminalConfig::new("/bin/sh");
        config.args = vec![
            "-c".to_string(),
            "sleep 60 & echo $!; wait".to_string(),
        ];

        let session = TerminalSession::spawn(config).expect("spawn sh with background sleep");
        let shell_pid = session.child_pid() as i32;

        let deadline = Instant::now() + Duration::from_secs(3);
        let mut sleep_pid: Option<i32> = None;
        while Instant::now() < deadline {
            let text = session.plain_text_snapshot(20);
            if let Some(pid) = text
                .lines()
                .find_map(|line| line.trim().parse::<i32>().ok())
                .filter(|&pid| pid > 1)
            {
                sleep_pid = Some(pid);
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let sleep_pid = sleep_pid.expect("should capture background sleep PID");
        assert_eq!(
            probe_process_zero(sleep_pid),
            Ok(()),
            "background sleep process should be alive prior to kill_process_group"
        );

        let started = Instant::now();
        let status = session.kill_process_group().expect("kill_process_group");
        let elapsed = started.elapsed();

        assert!(
            elapsed < Duration::from_millis(200),
            "kill_process_group took {:?}, expected < 200ms",
            elapsed
        );
        assert_eq!(status.signal, Some(libc::SIGKILL));
        assert_eq!(
            session.try_wait().expect("try_wait after kill"),
            Some(status)
        );

        // Verify grandchild `sleep 60` is completely gone (ESRCH) with no zombie leftover.
        let check_deadline = Instant::now() + Duration::from_millis(150);
        let mut last_probe = probe_process_zero(sleep_pid);
        while last_probe != Err(libc::ESRCH) && Instant::now() < check_deadline {
            std::thread::sleep(Duration::from_millis(2));
            last_probe = probe_process_zero(sleep_pid);
        }
        assert_eq!(
            last_probe,
            Err(libc::ESRCH),
            "grandchild sleep process must return ESRCH after kill_process_group"
        );
        assert!(
            !Path::new(&format!("/proc/{sleep_pid}")).exists(),
            "grandchild /proc/{sleep_pid} must not linger as zombie"
        );
        assert_eq!(
            probe_process_zero(shell_pid),
            Err(libc::ESRCH),
            "shell session leader must be reaped (no zombie)"
        );
    }

    #[test]
    fn vt_grid_strips_ansi_and_caps_scrollback_against_oom() {
        let mut grid = VtGrid::new(80, 24, 2_000).expect("create VtGrid");

        // Feed 3000 colored lines + OSC title sequence exceeding the 2000-line scrollback cap.
        let mut stream = String::new();
        stream.push_str("\x1b]0;Mars Terminal Title\x07");
        for i in 0..3_000usize {
            stream.push_str(&format!("\x1b[31;1mline_{i:04}\x1b[0m\n"));
        }
        grid.feed(stream.as_bytes());

        assert_eq!(grid.scrollback_len(), 2_000);
        assert!(grid.dirty_version() > 0);

        // Snapshot capped by requested max_lines (2000) and strictly clean of ANSI escapes.
        let snapshot_2000 = grid.plain_text_snapshot(2_000);
        assert!(!snapshot_2000.contains('\x1b'));
        assert!(!snapshot_2000.contains("[31"));
        assert!(!snapshot_2000.contains("Mars Terminal Title"));
        let lines_2000: Vec<&str> = snapshot_2000.lines().collect();
        assert_eq!(lines_2000.len(), 2_000);
        assert_eq!(lines_2000.last().copied(), Some("line_2999"));
        assert!(!snapshot_2000.contains("line_0000"));

        // Even requesting more than scrollback + screen cannot exceed bounded history.
        let snapshot_all = grid.plain_text_snapshot(10_000);
        assert!(snapshot_all.lines().count() <= 2_000 + 24);

        // Verify styled spans retain SGR red + bold metadata for Canvas rendering.
        grid.feed(b"\x1b[2J\x1b[H\x1b[31;1mALERT\x1b[0m ok");
        let screen = grid.screen_lines();
        assert_eq!(screen[0].text, "ALERT ok");
        assert_eq!(screen[0].spans.len(), 2);
        assert_eq!(screen[0].spans[0].text, "ALERT");
        assert_eq!(screen[0].spans[0].fg, TerminalColor::Indexed(1));
        assert!(screen[0].spans[0].bold);
        assert_eq!(screen[0].spans[1].text, " ok");
        assert_eq!(screen[0].spans[1].fg, TerminalColor::Default);
        assert!(!screen[0].spans[1].bold);
    }

    #[test]
    fn bootstrap_extract_atomic_symlinks_chmod_and_zip_slip_redteam() {
        let tmp = TempTestDir::new("bootstrap");

        // 1. Valid bootstrap zip with SYMLINKS.txt (Unicode ←) and executable paths.
        let valid_zip = tmp.path().join("bootstrap-aarch64.zip");
        {
            let file = File::create(&valid_zip).expect("create valid zip");
            let mut zip = ZipWriter::new(file);
            let opts = SimpleFileOptions::default();

            zip.start_file("bin/tool", opts).expect("start bin/tool");
            zip.write_all(b"#!/bin/sh\necho ok\n").expect("write bin/tool");

            zip.start_file("libexec/helper", opts)
                .expect("start libexec/helper");
            zip.write_all(b"helper").expect("write libexec/helper");

            zip.start_file("lib/apt/methods/http", opts)
                .expect("start lib/apt/methods/http");
            zip.write_all(b"method").expect("write method");

            zip.start_file("etc/motd", opts).expect("start etc/motd");
            zip.write_all(b"welcome to mars\n").expect("write motd");

            zip.start_file("SYMLINKS.txt", opts)
                .expect("start SYMLINKS.txt");
            zip.write_all("tool\u{2190}bin/tool_link\n../bin/tool\u{2190}libexec/tool_rel\n".as_bytes())
                .expect("write SYMLINKS.txt");

            zip.finish().expect("finish valid zip");
        }

        let target_usr = tmp.path().join("usr");
        let report = extract_bootstrap_zip(&valid_zip, &target_usr).expect("extract valid zip");
        assert_eq!(report.files_extracted, 4);
        assert_eq!(report.symlinks_created, 2);
        assert_eq!(report.executables_chmodded, 3);

        // Verify 0700 permissions on bin/*, libexec/*, lib/apt/methods/* and 0600 on etc/motd.
        let tool_mode = fs::metadata(target_usr.join("bin/tool"))
            .expect("stat bin/tool")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(tool_mode, 0o700);

        let helper_mode = fs::metadata(target_usr.join("libexec/helper"))
            .expect("stat libexec/helper")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(helper_mode, 0o700);

        let apt_mode = fs::metadata(target_usr.join("lib/apt/methods/http"))
            .expect("stat lib/apt/methods/http")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(apt_mode, 0o700);

        let motd_mode = fs::metadata(target_usr.join("etc/motd"))
            .expect("stat etc/motd")
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(motd_mode, 0o600);

        // Verify symlinks exist, resolve cleanly, and SYMLINKS.txt is not left inside usr/.
        let link_target = fs::read_link(target_usr.join("bin/tool_link")).expect("read_link");
        assert_eq!(link_target, Path::new("tool"));
        assert_eq!(
            fs::read_to_string(target_usr.join("bin/tool_link")).expect("read through symlink"),
            "#!/bin/sh\necho ok\n"
        );
        assert_eq!(
            fs::read_to_string(target_usr.join("libexec/tool_rel"))
                .expect("read through relative symlink"),
            "#!/bin/sh\necho ok\n"
        );
        assert!(!target_usr.join("SYMLINKS.txt").exists());

        // 2. Malicious Zip-Slip archive with `../escape.txt`.
        let evil_zip = tmp.path().join("zip-slip.zip");
        {
            let file = File::create(&evil_zip).expect("create evil zip");
            let mut zip = ZipWriter::new(file);
            let opts = SimpleFileOptions::default();

            zip.start_file("bin/innocent", opts)
                .expect("start innocent");
            zip.write_all(b"ok").expect("write innocent");

            zip.start_file("../escape.txt", opts).expect("start escape");
            zip.write_all(b"pwned").expect("write escape");
            zip.finish().expect("finish evil zip");
        }

        let evil_target_parent = tmp.path().join("evil_case");
        let evil_target_usr = evil_target_parent.join("usr");
        let err = extract_bootstrap_zip(&evil_zip, &evil_target_usr)
            .expect_err("zip-slip archive must be rejected");
        assert!(
            matches!(err, TerminalError::SecurityViolation { .. }),
            "expected SecurityViolation, got {err:?}"
        );
        assert!(!evil_target_usr.exists());
        assert!(!evil_target_parent.join("escape.txt").exists());
        let leftovers: Vec<_> = fs::read_dir(&evil_target_parent)
            .expect("read evil parent dir")
            .flatten()
            .collect();
        assert!(
            leftovers.is_empty(),
            "zero staging directories may remain after failure, found: {leftovers:?}"
        );

        // 3. Malicious SYMLINKS.txt escaping staging jail.
        let evil_sym_zip = tmp.path().join("sym-escape.zip");
        {
            let file = File::create(&evil_sym_zip).expect("create evil sym zip");
            let mut zip = ZipWriter::new(file);
            let opts = SimpleFileOptions::default();
            zip.start_file("SYMLINKS.txt", opts)
                .expect("start SYMLINKS.txt");
            zip.write_all("../../etc/passwd\u{2190}bin/evil_link\n".as_bytes())
                .expect("write evil symlink");
            zip.finish().expect("finish evil sym zip");
        }
        let sym_err = extract_bootstrap_zip(&evil_sym_zip, &evil_target_usr)
            .expect_err("escaping symlink must be rejected");
        assert!(matches!(sym_err, TerminalError::SecurityViolation { .. }));
        assert!(fs::read_dir(&evil_target_parent)
            .expect("read evil parent dir")
            .next()
            .is_none());

        // 4. Zip-Bomb size limit enforcement with tight test limit.
        let bomb_err = extract_bootstrap_zip_with_limits(
            &valid_zip,
            &evil_target_usr,
            ExtractLimits {
                max_single_file_bytes: 8,
                max_total_bytes: 16,
                max_entries: 16,
            },
        )
        .expect_err("oversized entry must trigger BootstrapLimitExceeded");
        assert!(matches!(
            bomb_err,
            TerminalError::BootstrapLimitExceeded { .. }
        ));
        assert!(fs::read_dir(&evil_target_parent)
            .expect("read evil parent dir")
            .next()
            .is_none());
    }

    #[test]
    fn pty_write_input_working_dir_env_and_drop_cleanup() {
        let tmp = TempTestDir::new("pty_env");

        // Validate invalid working_dir and env key are rejected before fork.
        let mut bad_cwd = TerminalConfig::new("/bin/sh");
        bad_cwd.working_dir = Some(tmp.path().join("does_not_exist").display().to_string());
        assert!(matches!(
            TerminalSession::spawn(bad_cwd),
            Err(TerminalError::InvalidConfig { .. })
        ));

        let mut bad_env = TerminalConfig::new("/bin/sh");
        bad_env.env = vec![("BAD=KEY".to_string(), "val".to_string())];
        assert!(matches!(
            TerminalSession::spawn(bad_env),
            Err(TerminalError::InvalidConfig { .. })
        ));

        // Interactive write_input with custom working_dir and environment variable.
        let mut cfg = TerminalConfig::new("/bin/sh");
        cfg.working_dir = Some(tmp.path().display().to_string());
        cfg.env = vec![("MARS_CUSTOM_TOKEN".to_string(), "mars_ok_42".to_string())];
        let session = TerminalSession::spawn(cfg).expect("spawn interactive sh");

        session
            .write_input(b"pwd; printf 'TOK=%s\\n' \"$MARS_CUSTOM_TOKEN\"; exit 0\n")
            .expect("write_input");

        let deadline = Instant::now() + Duration::from_secs(3);
        let mut status = None;
        while Instant::now() < deadline {
            if let Some(s) = session.try_wait().expect("try_wait") {
                status = Some(s);
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(status.expect("interactive sh exits").code, Some(0));
        assert!(session.wait_for_output_drain(Duration::from_secs(2)));

        let snap = session.plain_text_snapshot(50);
        let expected_dir = fs::canonicalize(tmp.path()).expect("canonicalize tmp");
        assert!(
            snap.contains(&expected_dir.display().to_string()),
            "snapshot missing working dir: {snap:?}"
        );
        assert!(
            snap.contains("TOK=mars_ok_42"),
            "snapshot missing custom env token: {snap:?}"
        );

        // Verify Drop automatically terminates and reaps the process group without explicit kill.
        let mut drop_cfg = TerminalConfig::new("/bin/sh");
        drop_cfg.args = vec![
            "-c".to_string(),
            "sleep 60 & echo $!; wait".to_string(),
        ];
        let drop_session = TerminalSession::spawn(drop_cfg).expect("spawn drop session");
        let shell_pid = drop_session.child_pid() as i32;

        let pid_deadline = Instant::now() + Duration::from_secs(3);
        let mut bg_pid: Option<i32> = None;
        while Instant::now() < pid_deadline {
            let text = drop_session.plain_text_snapshot(20);
            if let Some(pid) = text
                .lines()
                .find_map(|line| line.trim().parse::<i32>().ok())
                .filter(|&pid| pid > 1)
            {
                bg_pid = Some(pid);
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let bg_pid = bg_pid.expect("capture bg pid for Drop test");
        assert_eq!(probe_process_zero(bg_pid), Ok(()));

        drop(drop_session);

        let check_deadline = Instant::now() + Duration::from_millis(150);
        while probe_process_zero(bg_pid) != Err(libc::ESRCH) && Instant::now() < check_deadline {
            std::thread::sleep(Duration::from_millis(2));
        }
        assert_eq!(probe_process_zero(bg_pid), Err(libc::ESRCH));
        assert_eq!(probe_process_zero(shell_pid), Err(libc::ESRCH));
    }

    #[test]
    fn vt_grid_cursor_movement_tabs_backspace_and_erase_sequences() {
        let mut grid = VtGrid::new(40, 10, 100).expect("create grid");
        grid.feed(b"abc\x08Z\tX\r\n");
        let lines = grid.screen_lines();
        assert_eq!(lines[0].text, "abZ     X");

        // Cursor position + erase to end of line + 256-color / RGB SGR.
        grid.feed(b"\x1b[2;1Hhello world\x1b[2;6H\x1b[K");
        assert_eq!(grid.screen_lines()[1].text, "hello");

        grid.feed(b"\x1b[3;1H\x1b[38;5;196mR\x1b[38;2;10;20;30mG\x1b[0m");
        let row2 = &grid.screen_lines()[2];
        assert_eq!(row2.text, "RG");
        assert_eq!(row2.spans[0].fg, TerminalColor::Indexed(196));
        assert_eq!(
            row2.spans[1].fg,
            TerminalColor::Rgb {
                r: 10,
                g: 20,
                b: 30
            }
        );

        // Clear display leaves empty screen.
        grid.feed(b"\x1b[2J\x1b[H");
        assert_eq!(grid.plain_text_snapshot(20), "");
    }
}
