use std::collections::BTreeMap;
use std::ffi::{CStr, CString};
use std::fs;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use crate::vt_grid::{validate_dimensions, ScreenLine, VtGrid};
use crate::{ExitStatus, TerminalConfig, TerminalError};

const READ_CHUNK_BYTES: usize = 4096;
const BACKPRESSURE_BURST_BYTES: usize = 64 * 1024;
const WRITE_POLL_TIMEOUT_MS: libc::c_int = 2_000;
const MIN_CLOSE_FD_LIMIT: libc::c_int = 1024;
const MAX_CLOSE_FD_LIMIT: libc::c_int = 65_536;
const GROUP_CLEAR_WAIT_MS: u64 = 50;

struct ChildLifecycle {
    pid: libc::pid_t,
    reaped_status: Option<ExitStatus>,
}

struct DrainSignal {
    drained: Mutex<bool>,
    cvar: Condvar,
}

impl DrainSignal {
    fn new() -> Self {
        Self {
            drained: Mutex::new(false),
            cvar: Condvar::new(),
        }
    }

    fn mark_drained(&self) {
        if let Ok(mut guard) = self.drained.lock() {
            *guard = true;
            self.cvar.notify_all();
        }
    }

    fn is_drained(&self) -> bool {
        self.drained.lock().map(|g| *g).unwrap_or(true)
    }

    fn wait_timeout(&self, timeout: Duration) -> bool {
        let Ok(mut guard) = self.drained.lock() else {
            return true;
        };
        if *guard {
            return true;
        }
        let deadline = Instant::now() + timeout;
        while !*guard {
            let now = Instant::now();
            if now >= deadline {
                return false;
            }
            let wait_res = self.cvar.wait_timeout(guard, deadline - now);
            match wait_res {
                Ok((next_guard, _)) => guard = next_guard,
                Err(_) => return true,
            }
        }
        true
    }
}

pub struct TerminalSession {
    master_fd: Arc<OwnedFd>,
    wake_write_fd: OwnedFd,
    stop_flag: Arc<AtomicBool>,
    child: Mutex<ChildLifecycle>,
    grid: Arc<Mutex<VtGrid>>,
    drain_signal: Arc<DrainSignal>,
    reader_thread: Option<JoinHandle<()>>,
    child_pid: u32,
}

impl TerminalSession {
    pub fn spawn(config: TerminalConfig) -> Result<Self, TerminalError> {
        validate_dimensions(config.cols, config.rows)?;

        let prepared = PreparedSpawn::prepare(&config)?;
        let grid = VtGrid::new(config.cols, config.rows, config.scrollback_limit)?;

        let (master_fd, slave_path_cstr) = open_pty_master(config.cols, config.rows)?;
        let (wake_read_fd, wake_write_fd) = create_nonblocking_cloexec_pipe()?;
        let (exec_read_fd, exec_write_fd) = create_cloexec_pipe()?;

        let close_limit = compute_close_fd_limit();
        let child_pid = fork_and_exec_child(
            &prepared,
            master_fd.as_raw_fd(),
            &slave_path_cstr,
            exec_read_fd.as_raw_fd(),
            exec_write_fd.as_raw_fd(),
            close_limit,
        )?;

        // Close write end in parent so EOF is observed immediately upon successful execve.
        drop(exec_write_fd);

        let exec_errno = read_exec_pipe_errno(exec_read_fd.as_raw_fd());
        drop(exec_read_fd);

        if let Some(errno) = exec_errno {
            let _ = waitpid_blocking(child_pid);
            return Err(TerminalError::SpawnFailed {
                detail: format!(
                    "child exec failed (errno={errno}): {}",
                    io::Error::from_raw_os_error(errno)
                ),
            });
        }

        let master_arc = Arc::new(master_fd);
        let grid_arc = Arc::new(Mutex::new(grid));
        let stop_flag = Arc::new(AtomicBool::new(false));
        let drain_signal = Arc::new(DrainSignal::new());

        let reader_master = Arc::clone(&master_arc);
        let reader_grid = Arc::clone(&grid_arc);
        let reader_stop = Arc::clone(&stop_flag);
        let reader_drain = Arc::clone(&drain_signal);

        let reader_thread = thread::Builder::new()
            .name(format!("mars-pty-reader-{child_pid}"))
            .spawn(move || {
                pty_reader_loop(
                    reader_master,
                    wake_read_fd,
                    reader_grid,
                    reader_stop,
                    reader_drain,
                );
            })
            .map_err(|err| {
                let _ = terminate_and_reap_group(child_pid);
                TerminalError::SpawnFailed {
                    detail: format!("failed to spawn PTY reader thread: {err}"),
                }
            })?;

        Ok(Self {
            master_fd: master_arc,
            wake_write_fd,
            stop_flag,
            child: Mutex::new(ChildLifecycle {
                pid: child_pid,
                reaped_status: None,
            }),
            grid: grid_arc,
            drain_signal,
            reader_thread: Some(reader_thread),
            child_pid: child_pid as u32,
        })
    }

    pub fn child_pid(&self) -> u32 {
        self.child_pid
    }

    pub fn write_input(&self, data: &[u8]) -> Result<usize, TerminalError> {
        if data.is_empty() {
            return Ok(0);
        }
        write_all_nonblocking(self.master_fd.as_raw_fd(), data)
    }

    pub fn resize(&self, cols: u16, rows: u16) -> Result<(), TerminalError> {
        validate_dimensions(cols, rows)?;
        set_winsize(self.master_fd.as_raw_fd(), cols, rows)?;
        let mut guard = self.grid.lock().map_err(|_| TerminalError::PtyFailed {
            detail: "terminal grid lock poisoned".to_string(),
        })?;
        guard.resize(cols, rows)
    }

    pub fn try_wait(&self) -> Result<Option<ExitStatus>, TerminalError> {
        let mut guard = self.child.lock().map_err(|_| TerminalError::PtyFailed {
            detail: "child lifecycle lock poisoned".to_string(),
        })?;
        if let Some(status) = guard.reaped_status {
            return Ok(Some(status));
        }
        if let Some(status) = waitpid_nonblocking(guard.pid)? {
            guard.reaped_status = Some(status);
            return Ok(Some(status));
        }
        Ok(None)
    }

    /// Hard emergency stop for the entire PTY session process group (`-pgid`):
    /// delivers `SIGKILL` to the process group and synchronously reaps the child
    /// via `waitpid`, eliminating zombies and orphan grandchildren.
    pub fn kill_process_group(&self) -> Result<ExitStatus, TerminalError> {
        let mut guard = self.child.lock().map_err(|_| TerminalError::PtyFailed {
            detail: "child lifecycle lock poisoned".to_string(),
        })?;
        if let Some(status) = guard.reaped_status {
            return Ok(status);
        }
        let status = terminate_and_reap_group(guard.pid)?;
        guard.reaped_status = Some(status);
        Ok(status)
    }

    pub fn plain_text_snapshot(&self, max_lines: usize) -> String {
        match self.grid.lock() {
            Ok(guard) => guard.plain_text_snapshot(max_lines),
            Err(poisoned) => poisoned.into_inner().plain_text_snapshot(max_lines),
        }
    }

    pub fn screen_lines(&self) -> Vec<ScreenLine> {
        match self.grid.lock() {
            Ok(guard) => guard.screen_lines(),
            Err(poisoned) => poisoned.into_inner().screen_lines(),
        }
    }

    pub fn dirty_version(&self) -> u64 {
        match self.grid.lock() {
            Ok(guard) => guard.dirty_version(),
            Err(poisoned) => poisoned.into_inner().dirty_version(),
        }
    }

    pub fn dimensions(&self) -> (u16, u16) {
        match self.grid.lock() {
            Ok(guard) => guard.dimensions(),
            Err(poisoned) => poisoned.into_inner().dimensions(),
        }
    }

    pub fn is_output_drained(&self) -> bool {
        self.drain_signal.is_drained()
    }

    pub fn wait_for_output_drain(&self, timeout: Duration) -> bool {
        self.drain_signal.wait_timeout(timeout)
    }
}

impl Drop for TerminalSession {
    fn drop(&mut self) {
        let _ = self.kill_process_group();
        self.stop_flag.store(true, Ordering::Release);
        signal_wakeup_pipe(self.wake_write_fd.as_raw_fd());
        if let Some(handle) = self.reader_thread.take() {
            let _ = handle.join();
        }
    }
}

struct PreparedSpawn {
    program: CString,
    _argv_storage: Vec<CString>,
    argv_ptrs: Vec<*const libc::c_char>,
    _env_storage: Vec<CString>,
    envp_ptrs: Vec<*const libc::c_char>,
    working_dir: Option<CString>,
}

impl PreparedSpawn {
    fn prepare(config: &TerminalConfig) -> Result<Self, TerminalError> {
        if config.program.is_empty() {
            return Err(TerminalError::InvalidConfig {
                detail: "program path cannot be empty".to_string(),
            });
        }
        let program_path = Path::new(&config.program);
        if !program_path.is_file() {
            return Err(TerminalError::InvalidConfig {
                detail: format!("program does not exist or is not a file: {}", config.program),
            });
        }
        let program = CString::new(config.program.as_str()).map_err(|_| {
            TerminalError::InvalidConfig {
                detail: "program path contains interior NUL byte".to_string(),
            }
        })?;

        let working_dir = match config.working_dir.as_deref() {
            Some(dir) => {
                if dir.is_empty() {
                    return Err(TerminalError::InvalidConfig {
                        detail: "working_dir cannot be empty".to_string(),
                    });
                }
                let meta = fs::metadata(dir).map_err(|err| TerminalError::InvalidConfig {
                    detail: format!("working_dir '{}' is inaccessible: {err}", dir),
                })?;
                if !meta.is_dir() {
                    return Err(TerminalError::InvalidConfig {
                        detail: format!("working_dir '{}' is not a directory", dir),
                    });
                }
                Some(CString::new(dir).map_err(|_| TerminalError::InvalidConfig {
                    detail: "working_dir contains interior NUL byte".to_string(),
                })?)
            }
            None => None,
        };

        let mut argv_storage = Vec::with_capacity(config.args.len() + 1);
        argv_storage.push(program.clone());
        for arg in &config.args {
            let cstr = CString::new(arg.as_str()).map_err(|_| TerminalError::InvalidConfig {
                detail: "command argument contains interior NUL byte".to_string(),
            })?;
            argv_storage.push(cstr);
        }
        let mut argv_ptrs: Vec<*const libc::c_char> =
            argv_storage.iter().map(|s| s.as_ptr()).collect();
        argv_ptrs.push(std::ptr::null());

        let mut env_map: BTreeMap<String, String> = BTreeMap::new();
        if config.inherit_env {
            for (k, v) in std::env::vars() {
                if !k.is_empty() && !k.contains('=') && !k.contains('\0') && !v.contains('\0') {
                    env_map.insert(k, v);
                }
            }
        }
        env_map
            .entry("TERM".to_string())
            .or_insert_with(|| "xterm-256color".to_string());

        for (key, value) in &config.env {
            if key.is_empty() || key.contains('=') || key.contains('\0') {
                return Err(TerminalError::InvalidConfig {
                    detail: format!("invalid environment variable key: '{key}'"),
                });
            }
            if value.contains('\0') {
                return Err(TerminalError::InvalidConfig {
                    detail: format!("environment variable '{key}' value contains NUL byte"),
                });
            }
            env_map.insert(key.clone(), value.clone());
        }

        let mut env_storage = Vec::with_capacity(env_map.len());
        for (key, value) in env_map {
            let entry = format!("{key}={value}");
            let cstr = CString::new(entry).map_err(|_| TerminalError::InvalidConfig {
                detail: format!("environment variable '{key}' could not be encoded"),
            })?;
            env_storage.push(cstr);
        }
        let mut envp_ptrs: Vec<*const libc::c_char> =
            env_storage.iter().map(|s| s.as_ptr()).collect();
        envp_ptrs.push(std::ptr::null());

        Ok(Self {
            program,
            _argv_storage: argv_storage,
            argv_ptrs,
            _env_storage: env_storage,
            envp_ptrs,
            working_dir,
        })
    }
}

fn pty_reader_loop(
    master_fd: Arc<OwnedFd>,
    wake_read_fd: OwnedFd,
    grid: Arc<Mutex<VtGrid>>,
    stop_flag: Arc<AtomicBool>,
    drain_signal: Arc<DrainSignal>,
) {
    let mut buf = [0u8; READ_CHUNK_BYTES];
    let mut burst_bytes: usize = 0;

    loop {
        if stop_flag.load(Ordering::Acquire) {
            break;
        }

        let revents = match poll_master_and_wakeup(master_fd.as_raw_fd(), wake_read_fd.as_raw_fd()) {
            Ok(ev) => ev,
            Err(_) => break,
        };

        if (revents.wake & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0
            && stop_flag.load(Ordering::Acquire)
        {
            break;
        }

        if (revents.master & libc::POLLIN) != 0 {
            match read_nonblocking(master_fd.as_raw_fd(), &mut buf) {
                ReadOutcome::Data(n) => {
                    match grid.lock() {
                        Ok(mut guard) => guard.feed(&buf[..n]),
                        Err(poisoned) => poisoned.into_inner().feed(&buf[..n]),
                    }
                    burst_bytes = burst_bytes.saturating_add(n);
                    if burst_bytes >= BACKPRESSURE_BURST_BYTES {
                        burst_bytes = 0;
                        thread::yield_now();
                    }
                }
                ReadOutcome::WouldBlock => {
                    burst_bytes = 0;
                }
                ReadOutcome::Eof => break,
                ReadOutcome::Error => break,
            }
            continue;
        }

        if (revents.master & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL)) != 0 {
            break;
        }
    }

    drain_signal.mark_drained();
}

fn compute_close_fd_limit() -> libc::c_int {
    let mut highest_open: libc::c_int = 0;
    if let Ok(entries) = fs::read_dir("/proc/self/fd") {
        for entry in entries.flatten() {
            if let Ok(fd) = entry.file_name().to_string_lossy().parse::<libc::c_int>() {
                if fd > highest_open {
                    highest_open = fd;
                }
            }
        }
    }
    highest_open
        .saturating_add(64)
        .clamp(MIN_CLOSE_FD_LIMIT, MAX_CLOSE_FD_LIMIT)
}

#[allow(unsafe_code)]
fn open_pty_master(cols: u16, rows: u16) -> Result<(OwnedFd, CString), TerminalError> {
    // SAFETY: `posix_openpt` is a standard POSIX syscall taking bitflags and returning
    // either a new file descriptor or -1 with errno set.
    let raw_master = unsafe { libc::posix_openpt(libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC) };
    if raw_master < 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("posix_openpt failed: {}", io::Error::last_os_error()),
        });
    }

    // SAFETY: `raw_master >= 0` is a freshly opened, uniquely owned file descriptor.
    let master_fd = unsafe { OwnedFd::from_raw_fd(raw_master) };

    // SAFETY: `master_fd` is a valid open PTY master descriptor.
    if unsafe { libc::grantpt(master_fd.as_raw_fd()) } != 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("grantpt failed: {}", io::Error::last_os_error()),
        });
    }

    // SAFETY: `master_fd` is a valid open PTY master descriptor.
    if unsafe { libc::unlockpt(master_fd.as_raw_fd()) } != 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("unlockpt failed: {}", io::Error::last_os_error()),
        });
    }

    let mut name_buf = [0 as libc::c_char; 256];
    // SAFETY: `master_fd` is valid and `name_buf` is a writable stack buffer of length 256.
    let rc = unsafe { libc::ptsname_r(master_fd.as_raw_fd(), name_buf.as_mut_ptr(), name_buf.len()) };
    if rc != 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("ptsname_r failed: {}", io::Error::from_raw_os_error(rc)),
        });
    }

    // SAFETY: `ptsname_r` succeeded and wrote a NUL-terminated path into `name_buf`.
    let slave_path = unsafe { CStr::from_ptr(name_buf.as_ptr()) }.to_owned();

    set_winsize(master_fd.as_raw_fd(), cols, rows)?;
    set_fd_nonblocking(master_fd.as_raw_fd())?;

    Ok((master_fd, slave_path))
}

#[allow(unsafe_code)]
fn set_fd_nonblocking(fd: libc::c_int) -> Result<(), TerminalError> {
    // SAFETY: `fd` is a valid open descriptor owned by the caller.
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("fcntl(F_GETFL) failed: {}", io::Error::last_os_error()),
        });
    }
    // SAFETY: `fd` is valid and `flags | O_NONBLOCK` is a valid file status bitmask.
    if unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("fcntl(F_SETFL, O_NONBLOCK) failed: {}", io::Error::last_os_error()),
        });
    }
    Ok(())
}

#[allow(unsafe_code)]
fn set_winsize(fd: libc::c_int, cols: u16, rows: u16) -> Result<(), TerminalError> {
    let ws = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    // SAFETY: `fd` is an open PTY master descriptor and `&ws` points to a valid `libc::winsize`.
    if unsafe { libc::ioctl(fd, libc::TIOCSWINSZ, &ws) } < 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("ioctl(TIOCSWINSZ) failed: {}", io::Error::last_os_error()),
        });
    }
    Ok(())
}

#[allow(unsafe_code)]
fn create_cloexec_pipe() -> Result<(OwnedFd, OwnedFd), TerminalError> {
    let mut fds = [0 as libc::c_int; 2];
    // SAFETY: `fds` is a valid 2-element output array for `pipe2`.
    if unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("pipe2(O_CLOEXEC) failed: {}", io::Error::last_os_error()),
        });
    }
    // SAFETY: `pipe2` succeeded and returned two freshly opened unique file descriptors.
    let read_fd = unsafe { OwnedFd::from_raw_fd(fds[0]) };
    // SAFETY: `fds[1]` is the write end of the newly created pipe.
    let write_fd = unsafe { OwnedFd::from_raw_fd(fds[1]) };
    Ok((read_fd, write_fd))
}

#[allow(unsafe_code)]
fn create_nonblocking_cloexec_pipe() -> Result<(OwnedFd, OwnedFd), TerminalError> {
    let mut fds = [0 as libc::c_int; 2];
    // SAFETY: `fds` is a valid 2-element output array for `pipe2`.
    if unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
        return Err(TerminalError::PtyFailed {
            detail: format!("pipe2(O_CLOEXEC|O_NONBLOCK) failed: {}", io::Error::last_os_error()),
        });
    }
    // SAFETY: `pipe2` succeeded and returned two freshly opened unique file descriptors.
    let read_fd = unsafe { OwnedFd::from_raw_fd(fds[0]) };
    // SAFETY: `fds[1]` is the write end of the newly created pipe.
    let write_fd = unsafe { OwnedFd::from_raw_fd(fds[1]) };
    Ok((read_fd, write_fd))
}

#[allow(unsafe_code)]
fn fork_and_exec_child(
    prepared: &PreparedSpawn,
    master_fd: libc::c_int,
    slave_path: &CStr,
    exec_read_fd: libc::c_int,
    exec_write_fd: libc::c_int,
    close_limit: libc::c_int,
) -> Result<libc::pid_t, TerminalError> {
    let program_ptr = prepared.program.as_ptr();
    let argv_ptr = prepared.argv_ptrs.as_ptr();
    let envp_ptr = prepared.envp_ptrs.as_ptr();
    let slave_path_ptr = slave_path.as_ptr();
    let cwd_ptr = prepared
        .working_dir
        .as_ref()
        .map(|s| s.as_ptr())
        .unwrap_or(std::ptr::null());

    // SAFETY: All CStrings and pointer arrays were pre-allocated above before `fork()`.
    // Between `fork()` and `execve()`/`_exit(127)`, the child calls ONLY async-signal-safe
    // libc syscalls with zero heap allocation, zero locks, and zero logging.
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return Err(TerminalError::SpawnFailed {
            detail: format!("fork failed: {}", io::Error::last_os_error()),
        });
    }

    if pid == 0 {
        // SAFETY: Child branch immediately after `fork()`. Only async-signal-safe libc calls
        // are invoked; every error reports errno over `exec_write_fd` and calls `_exit(127)`.
        unsafe {
            child_exec_async_signal_safe(
                master_fd,
                slave_path_ptr,
                exec_read_fd,
                exec_write_fd,
                close_limit,
                cwd_ptr,
                program_ptr,
                argv_ptr,
                envp_ptr,
            );
        }
    }

    Ok(pid)
}

#[allow(unsafe_code)]
#[allow(clippy::too_many_arguments)]
unsafe fn child_exec_async_signal_safe(
    master_fd: libc::c_int,
    slave_path_ptr: *const libc::c_char,
    exec_read_fd: libc::c_int,
    exec_write_fd: libc::c_int,
    close_limit: libc::c_int,
    cwd_ptr: *const libc::c_char,
    program_ptr: *const libc::c_char,
    argv_ptr: *const *const libc::c_char,
    envp_ptr: *const *const libc::c_char,
) -> ! {
    // SAFETY: Helper called strictly inside the forked child process; writes a raw 4-byte
    // errno to `exec_write_fd` using async-signal-safe `libc::write` and exits via `_exit(127)`.
    unsafe fn fail_child(exec_write_fd: libc::c_int) -> ! {
        let err = current_errno();
        let bytes = err.to_ne_bytes();
        let _ = libc::write(
            exec_write_fd,
            bytes.as_ptr().cast(),
            bytes.len(),
        );
        libc::_exit(127);
    }

    if libc::setsid() < 0 {
        fail_child(exec_write_fd);
    }

    if master_fd > libc::STDERR_FILENO {
        libc::close(master_fd);
    }
    if exec_read_fd > libc::STDERR_FILENO {
        libc::close(exec_read_fd);
    }

    let slave_fd = libc::open(slave_path_ptr, libc::O_RDWR | libc::O_NOCTTY);
    if slave_fd < 0 {
        fail_child(exec_write_fd);
    }

    if libc::ioctl(slave_fd, libc::TIOCSCTTY, 0 as libc::c_int) < 0 {
        fail_child(exec_write_fd);
    }

    if libc::dup2(slave_fd, libc::STDIN_FILENO) < 0
        || libc::dup2(slave_fd, libc::STDOUT_FILENO) < 0
        || libc::dup2(slave_fd, libc::STDERR_FILENO) < 0
    {
        fail_child(exec_write_fd);
    }

    if slave_fd > libc::STDERR_FILENO {
        libc::close(slave_fd);
    }

    let mut fd: libc::c_int = 3;
    while fd < close_limit {
        if fd != exec_write_fd {
            libc::close(fd);
        }
        fd += 1;
    }

    if !cwd_ptr.is_null() && libc::chdir(cwd_ptr) < 0 {
        fail_child(exec_write_fd);
    }

    libc::signal(libc::SIGPIPE, libc::SIG_DFL);
    libc::execve(program_ptr, argv_ptr, envp_ptr);
    fail_child(exec_write_fd);
}

#[allow(unsafe_code)]
unsafe fn current_errno() -> libc::c_int {
    #[cfg(target_os = "android")]
    {
        // SAFETY: `__errno` returns the thread-local errno pointer on Android Bionic.
        *libc::__errno()
    }
    #[cfg(all(target_os = "linux", not(target_os = "android")))]
    {
        // SAFETY: `__errno_location` returns the thread-local errno pointer on Linux glibc/musl.
        *libc::__errno_location()
    }
}

#[allow(unsafe_code)]
fn read_exec_pipe_errno(exec_read_fd: libc::c_int) -> Option<libc::c_int> {
    let mut buf = [0u8; std::mem::size_of::<libc::c_int>()];
    let mut offset = 0usize;
    while offset < buf.len() {
        // SAFETY: `exec_read_fd` is open and `&mut buf[offset..]` is a valid writable slice.
        let n = unsafe {
            libc::read(
                exec_read_fd,
                buf[offset..].as_mut_ptr().cast(),
                buf.len() - offset,
            )
        };
        if n == 0 {
            break;
        }
        if n < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            break;
        }
        offset += n as usize;
    }
    if offset == buf.len() {
        Some(libc::c_int::from_ne_bytes(buf))
    } else {
        None
    }
}

struct PollRevents {
    master: libc::c_short,
    wake: libc::c_short,
}

#[allow(unsafe_code)]
fn poll_master_and_wakeup(
    master_fd: libc::c_int,
    wake_read_fd: libc::c_int,
) -> Result<PollRevents, io::Error> {
    loop {
        let mut fds = [
            libc::pollfd {
                fd: master_fd,
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: wake_read_fd,
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        // SAFETY: `fds` is a valid 2-element array of `libc::pollfd` backed by live OwnedFds.
        let rc = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, -1) };
        if rc < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(err);
        }
        return Ok(PollRevents {
            master: fds[0].revents,
            wake: fds[1].revents,
        });
    }
}

enum ReadOutcome {
    Data(usize),
    WouldBlock,
    Eof,
    Error,
}

#[allow(unsafe_code)]
fn read_nonblocking(fd: libc::c_int, buf: &mut [u8]) -> ReadOutcome {
    loop {
        // SAFETY: `fd` is a live OwnedFd and `buf` is a valid writable stack buffer.
        let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        if n > 0 {
            return ReadOutcome::Data(n as usize);
        }
        if n == 0 {
            return ReadOutcome::Eof;
        }
        let err = io::Error::last_os_error();
        match err.raw_os_error() {
            Some(libc::EINTR) => continue,
            Some(libc::EAGAIN) => return ReadOutcome::WouldBlock,
            Some(libc::EIO) => return ReadOutcome::Eof,
            _ => return ReadOutcome::Error,
        }
    }
}

#[allow(unsafe_code)]
fn write_all_nonblocking(fd: libc::c_int, data: &[u8]) -> Result<usize, TerminalError> {
    let mut written = 0usize;
    while written < data.len() {
        let chunk = &data[written..];
        // SAFETY: `fd` is a live PTY master OwnedFd and `chunk` is a valid readable slice.
        let n = unsafe { libc::write(fd, chunk.as_ptr().cast(), chunk.len()) };
        if n > 0 {
            written += n as usize;
            continue;
        }
        let err = io::Error::last_os_error();
        match err.raw_os_error() {
            Some(libc::EINTR) => continue,
            Some(libc::EAGAIN) => {
                let mut pfd = libc::pollfd {
                    fd,
                    events: libc::POLLOUT,
                    revents: 0,
                };
                // SAFETY: `&mut pfd` points to a single valid `libc::pollfd`.
                let rc = unsafe { libc::poll(&mut pfd, 1, WRITE_POLL_TIMEOUT_MS) };
                if rc <= 0 {
                    return Err(TerminalError::IoFailed {
                        detail: "timed out waiting for PTY write readiness".to_string(),
                    });
                }
            }
            _ => {
                return Err(TerminalError::IoFailed {
                    detail: format!("PTY write failed: {err}"),
                });
            }
        }
    }
    Ok(written)
}

#[allow(unsafe_code)]
fn signal_wakeup_pipe(wake_write_fd: libc::c_int) {
    let byte = [1u8; 1];
    // SAFETY: `wake_write_fd` is a live non-blocking pipe OwnedFd; `byte` is valid for 1 byte.
    let _ = unsafe { libc::write(wake_write_fd, byte.as_ptr().cast(), byte.len()) };
}

fn decode_wait_status(raw_status: libc::c_int) -> ExitStatus {
    if libc::WIFEXITED(raw_status) {
        ExitStatus {
            code: Some(libc::WEXITSTATUS(raw_status)),
            signal: None,
        }
    } else if libc::WIFSIGNALED(raw_status) {
        ExitStatus {
            code: None,
            signal: Some(libc::WTERMSIG(raw_status)),
        }
    } else {
        ExitStatus {
            code: None,
            signal: None,
        }
    }
}

#[allow(unsafe_code)]
fn waitpid_nonblocking(pid: libc::pid_t) -> Result<Option<ExitStatus>, TerminalError> {
    let mut raw_status: libc::c_int = 0;
    loop {
        // SAFETY: `pid` is our un-reaped direct child PID and `&mut raw_status` is valid.
        let rc = unsafe { libc::waitpid(pid, &mut raw_status, libc::WNOHANG) };
        if rc == 0 {
            return Ok(None);
        }
        if rc == pid {
            return Ok(Some(decode_wait_status(raw_status)));
        }
        let err = io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::EINTR) {
            continue;
        }
        return Err(TerminalError::PtyFailed {
            detail: format!("waitpid(WNOHANG) failed: {err}"),
        });
    }
}

#[allow(unsafe_code)]
fn waitpid_blocking(pid: libc::pid_t) -> Result<ExitStatus, TerminalError> {
    let mut raw_status: libc::c_int = 0;
    loop {
        // SAFETY: `pid` is our un-reaped direct child PID and `&mut raw_status` is valid.
        let rc = unsafe { libc::waitpid(pid, &mut raw_status, 0) };
        if rc == pid {
            return Ok(decode_wait_status(raw_status));
        }
        let err = io::Error::last_os_error();
        if err.raw_os_error() == Some(libc::EINTR) {
            continue;
        }
        return Err(TerminalError::PtyFailed {
            detail: format!("waitpid failed: {err}"),
        });
    }
}

#[allow(unsafe_code)]
fn terminate_and_reap_group(pid: libc::pid_t) -> Result<ExitStatus, TerminalError> {
    // SAFETY: `pid` is our un-reaped child session leader (`pgid == pid`). Sending SIGKILL
    // to `-pid` terminates every member of the session's process group before reaping `pid`.
    let _ = unsafe { libc::kill(-pid, libc::SIGKILL) };
    // SAFETY: Belt-and-suspenders SIGKILL directly to `pid` (still un-reaped so PID cannot be reused).
    let _ = unsafe { libc::kill(pid, libc::SIGKILL) };

    let status = waitpid_blocking(pid)?;

    // Wait briefly (bounded) for init/subreaper to finish clearing any grandchildren in `-pid`
    // that already received SIGKILL above. Signal 0 only probes existence and never signals.
    let deadline = Instant::now() + Duration::from_millis(GROUP_CLEAR_WAIT_MS);
    while Instant::now() < deadline {
        // SAFETY: Signal 0 is a non-destructive existence probe on process group `-pid`.
        let rc = unsafe { libc::kill(-pid, 0) };
        if rc < 0 && io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH) {
            break;
        }
        thread::sleep(Duration::from_millis(1));
    }

    Ok(status)
}

#[cfg(test)]
#[allow(unsafe_code)]
pub(crate) fn probe_process_zero(pid: i32) -> Result<(), i32> {
    // SAFETY: Signal 0 is a non-destructive POSIX existence probe.
    let rc = unsafe { libc::kill(pid as libc::pid_t, 0) };
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error().raw_os_error().unwrap_or(-1))
    }
}
