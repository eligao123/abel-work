//! Idempotent, platform-aware uninstall logic for `abel-hostd --uninstall`.
//!
//! Targets that do not exist are reported as structured `skipped` actions and
//! never cause a non-zero exit. Running the uninstall twice is always safe.

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::doctor::json_escape;

pub(crate) const UNINSTALL_SCHEMA: &str = "abel-hostd.uninstall.v1";
const MACOS_LAUNCHD_LABEL: &str = "io.abel.hostd";
const LINUX_UNIT_NAME: &str = "abel-hostd.service";
const WINDOWS_TASK_NAME: &str = "AbelHostd";
const WINDOWS_STARTUP_SHORTCUT: &str = "AbelHostd.lnk";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Platform {
    Linux,
    Macos,
    Windows,
}

impl Platform {
    pub(crate) fn current() -> Self {
        if cfg!(target_os = "macos") {
            Self::Macos
        } else if cfg!(target_os = "windows") {
            Self::Windows
        } else {
            Self::Linux
        }
    }

    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::Linux => "linux",
            Self::Macos => "macos",
            Self::Windows => "windows",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct LayoutInputs {
    pub home: PathBuf,
    pub xdg_data_home: Option<PathBuf>,
    pub xdg_cache_home: Option<PathBuf>,
    pub xdg_config_home: Option<PathBuf>,
    pub local_app_data: Option<PathBuf>,
    pub app_data: Option<PathBuf>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Layout {
    pub platform: Platform,
    pub bin_dir: PathBuf,
    pub bin_file: PathBuf,
    pub data_dir: PathBuf,
    pub cache_dir: PathBuf,
    pub config_dir: PathBuf,
    pub service_file: Option<PathBuf>,
    pub startup_file: Option<PathBuf>,
    pub scheduled_task: Option<String>,
}

/// Returns a trimmed, non-empty UTF-8 environment value. Empty, whitespace-only,
/// and non-UTF-8 values are treated as unset.
pub(crate) fn env_trimmed(key: &str) -> Option<String> {
    std::env::var(key).ok().and_then(|value| {
        let trimmed = value.trim();
        if trimmed.is_empty() {
            None
        } else {
            Some(trimmed.to_string())
        }
    })
}

#[cfg(test)]
pub(crate) static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

impl Layout {
    pub(crate) fn resolve(platform: Platform, inputs: &LayoutInputs) -> Self {
        match platform {
            Platform::Linux => {
                let bin_dir = inputs.home.join(".local").join("bin");
                let data_root = inputs
                    .xdg_data_home
                    .clone()
                    .unwrap_or_else(|| inputs.home.join(".local").join("share"));
                let cache_root = inputs
                    .xdg_cache_home
                    .clone()
                    .unwrap_or_else(|| inputs.home.join(".cache"));
                let config_root = inputs
                    .xdg_config_home
                    .clone()
                    .unwrap_or_else(|| inputs.home.join(".config"));
                Self {
                    platform,
                    bin_file: bin_dir.join("abel-hostd"),
                    bin_dir,
                    data_dir: data_root.join("abel-hostd"),
                    cache_dir: cache_root.join("abel-hostd"),
                    config_dir: config_root.join("abel-hostd"),
                    service_file: Some(
                        config_root
                            .join("systemd")
                            .join("user")
                            .join(LINUX_UNIT_NAME),
                    ),
                    startup_file: None,
                    scheduled_task: None,
                }
            }
            Platform::Macos => {
                let bin_dir = inputs.home.join(".local").join("bin");
                let support_dir = inputs
                    .home
                    .join("Library")
                    .join("Application Support")
                    .join("abel-hostd");
                Self {
                    platform,
                    bin_file: bin_dir.join("abel-hostd"),
                    bin_dir,
                    data_dir: support_dir.join("data"),
                    cache_dir: inputs.home.join("Library").join("Caches").join("abel-hostd"),
                    config_dir: support_dir.join("config"),
                    service_file: Some(
                        inputs
                            .home
                            .join("Library")
                            .join("LaunchAgents")
                            .join(format!("{MACOS_LAUNCHD_LABEL}.plist")),
                    ),
                    startup_file: None,
                    scheduled_task: None,
                }
            }
            Platform::Windows => {
                let local_root = inputs
                    .local_app_data
                    .clone()
                    .unwrap_or_else(|| inputs.home.join("AppData").join("Local"));
                let roaming_root = inputs
                    .app_data
                    .clone()
                    .unwrap_or_else(|| inputs.home.join("AppData").join("Roaming"));
                let bin_dir = local_root.join("Programs").join("abel-hostd");
                Self {
                    platform,
                    bin_file: bin_dir.join("abel-hostd.exe"),
                    bin_dir,
                    data_dir: local_root.join("abel-hostd").join("data"),
                    cache_dir: local_root.join("abel-hostd").join("cache"),
                    config_dir: roaming_root.join("abel-hostd"),
                    service_file: None,
                    startup_file: Some(
                        roaming_root
                            .join("Microsoft")
                            .join("Windows")
                            .join("Start Menu")
                            .join("Programs")
                            .join("Startup")
                            .join(WINDOWS_STARTUP_SHORTCUT),
                    ),
                    scheduled_task: Some(WINDOWS_TASK_NAME.to_string()),
                }
            }
        }
    }

    /// Applies the single shared `ABEL_DATA_DIR` override to both the data and
    /// config/state roots. Cache stays on its normal platform layout.
    pub(crate) fn with_data_dir_override(mut self, override_dir: Option<PathBuf>) -> Self {
        if let Some(dir) = override_dir {
            self.data_dir = dir.clone();
            self.config_dir = dir;
        }
        self
    }

    pub(crate) fn from_process_env() -> Result<Self, String> {
        let platform = Platform::current();
        let home = env::var_os("HOME")
            .filter(|value| !value.is_empty())
            .or_else(|| env::var_os("USERPROFILE").filter(|value| !value.is_empty()))
            .map(PathBuf::from)
            .ok_or_else(|| "unable to resolve user home directory".to_string())?;
        let optional_path = |key: &str| {
            env::var_os(key)
                .filter(|value| !value.is_empty())
                .map(PathBuf::from)
        };
        let layout = Self::resolve(
            platform,
            &LayoutInputs {
                home,
                xdg_data_home: optional_path("XDG_DATA_HOME"),
                xdg_cache_home: optional_path("XDG_CACHE_HOME"),
                xdg_config_home: optional_path("XDG_CONFIG_HOME"),
                local_app_data: optional_path("LOCALAPPDATA"),
                app_data: optional_path("APPDATA"),
            },
        );
        Ok(layout.with_data_dir_override(env_trimmed("ABEL_DATA_DIR").map(PathBuf::from)))
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ActionStatus {
    Removed,
    Skipped,
    WouldRemove,
}

impl ActionStatus {
    fn as_str(self) -> &'static str {
        match self {
            Self::Removed => "removed",
            Self::Skipped => "skipped",
            Self::WouldRemove => "would_remove",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct UninstallAction {
    pub id: &'static str,
    pub kind: &'static str,
    pub path: String,
    pub status: ActionStatus,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct UninstallReport {
    pub schema: &'static str,
    pub platform: Platform,
    pub dry_run: bool,
    pub purge_config: bool,
    pub actions: Vec<UninstallAction>,
    pub skipped: Vec<&'static str>,
    pub ok: bool,
}

impl UninstallReport {
    pub(crate) fn to_json(&self) -> String {
        let actions = self
            .actions
            .iter()
            .map(|action| {
                format!(
                    "{{\"id\":\"{}\",\"kind\":\"{}\",\"path\":\"{}\",\"status\":\"{}\"}}",
                    json_escape(action.id),
                    json_escape(action.kind),
                    json_escape(&action.path),
                    action.status.as_str()
                )
            })
            .collect::<Vec<_>>()
            .join(",");
        let skipped = self
            .skipped
            .iter()
            .map(|id| format!("\"{}\"", json_escape(id)))
            .collect::<Vec<_>>()
            .join(",");
        format!(
            "{{\"schema\":\"{}\",\"ok\":{},\"platform\":\"{}\",\"dry_run\":{},\"purge_config\":{},\"actions\":[{}],\"skipped\":[{}]}}",
            json_escape(self.schema),
            self.ok,
            self.platform.as_str(),
            self.dry_run,
            self.purge_config,
            actions,
            skipped
        )
    }
}

pub(crate) trait UninstallHooks {
    fn before_remove_service(&mut self, _platform: Platform, _path: &Path) {}
    fn after_remove_service(&mut self, _platform: Platform, _path: &Path) {}
    fn windows_task_exists(&mut self, _name: &str) -> bool {
        false
    }
    fn windows_delete_task(&mut self, _name: &str) -> bool {
        false
    }
}

struct RealHooks;

impl UninstallHooks for RealHooks {
    fn before_remove_service(&mut self, platform: Platform, path: &Path) {
        match platform {
            Platform::Linux => {
                let _ = Command::new("systemctl")
                    .args(["--user", "disable", "--now", LINUX_UNIT_NAME])
                    .output();
            }
            Platform::Macos => {
                if let Ok(output) = Command::new("id").arg("-u").output() {
                    if let Ok(uid) = String::from_utf8(output.stdout) {
                        let uid = uid.trim();
                        if !uid.is_empty() {
                            let domain = format!("gui/{uid}");
                            let _ = Command::new("launchctl")
                                .arg("bootout")
                                .arg(domain)
                                .arg(path)
                                .output();
                        }
                    }
                }
            }
            Platform::Windows => {}
        }
    }

    fn after_remove_service(&mut self, platform: Platform, _path: &Path) {
        if platform == Platform::Linux {
            let _ = Command::new("systemctl")
                .args(["--user", "daemon-reload"])
                .output();
        }
    }

    fn windows_task_exists(&mut self, name: &str) -> bool {
        Command::new("schtasks.exe")
            .args(["/Query", "/TN", name])
            .output()
            .map(|output| output.status.success())
            .unwrap_or(false)
    }

    fn windows_delete_task(&mut self, name: &str) -> bool {
        Command::new("schtasks.exe")
            .args(["/Delete", "/TN", name, "/F"])
            .output()
            .map(|output| output.status.success())
            .unwrap_or(false)
    }
}

pub(crate) fn run(dry_run: bool, purge_config: bool) -> Result<UninstallReport, String> {
    let layout = Layout::from_process_env()?;
    let mut hooks = RealHooks;
    uninstall_with(&layout, dry_run, purge_config, &mut hooks)
}

pub(crate) fn uninstall_with(
    layout: &Layout,
    dry_run: bool,
    purge_config: bool,
    hooks: &mut dyn UninstallHooks,
) -> Result<UninstallReport, String> {
    let mut actions: Vec<UninstallAction> = Vec::new();

    if let Some(service_file) = &layout.service_file {
        let (id, kind) = match layout.platform {
            Platform::Linux => ("systemd_user_unit", "service"),
            Platform::Macos => ("launch_agents_plist", "service"),
            Platform::Windows => ("service_entry", "service"),
        };
        let status = if entry_exists(service_file) {
            if dry_run {
                ActionStatus::WouldRemove
            } else {
                hooks.before_remove_service(layout.platform, service_file);
                remove_file_path(service_file, id)?;
                hooks.after_remove_service(layout.platform, service_file);
                ActionStatus::Removed
            }
        } else {
            ActionStatus::Skipped
        };
        actions.push(UninstallAction {
            id,
            kind,
            path: path_string(service_file),
            status,
        });
    }

    if let Some(startup_file) = &layout.startup_file {
        let status = remove_file_if_present(startup_file, "windows_startup_entry", dry_run)?;
        actions.push(UninstallAction {
            id: "windows_startup_entry",
            kind: "startup_entry",
            path: path_string(startup_file),
            status,
        });
    }

    if let Some(task_name) = &layout.scheduled_task {
        let exists = hooks.windows_task_exists(task_name);
        let status = if !exists {
            ActionStatus::Skipped
        } else if dry_run {
            ActionStatus::WouldRemove
        } else if hooks.windows_delete_task(task_name) {
            ActionStatus::Removed
        } else {
            return Err(format!("failed to delete scheduled task {}", task_name));
        };
        actions.push(UninstallAction {
            id: "windows_scheduled_task",
            kind: "scheduled_task",
            path: format!("task:{}", task_name),
            status,
        });
    }

    let bin_status = remove_file_if_present(&layout.bin_file, "binary", dry_run)?;
    actions.push(UninstallAction {
        id: "binary",
        kind: "file",
        path: path_string(&layout.bin_file),
        status: bin_status,
    });

    let bin_dir_status = if layout.platform == Platform::Windows {
        remove_dir_tree_if_present(&layout.bin_dir, "binary_dir", dry_run)?
    } else {
        remove_shared_bin_dir(&layout.bin_dir, &layout.bin_file, dry_run)?
    };
    actions.push(UninstallAction {
        id: "binary_dir",
        kind: "directory",
        path: path_string(&layout.bin_dir),
        status: bin_dir_status,
    });

    let data_status = remove_dir_tree_if_present(&layout.data_dir, "data_dir", dry_run)?;
    actions.push(UninstallAction {
        id: "data_dir",
        kind: "directory",
        path: path_string(&layout.data_dir),
        status: data_status,
    });

    let cache_status = remove_dir_tree_if_present(&layout.cache_dir, "cache_dir", dry_run)?;
    actions.push(UninstallAction {
        id: "cache_dir",
        kind: "directory",
        path: path_string(&layout.cache_dir),
        status: cache_status,
    });

    if purge_config {
        let config_status = remove_dir_tree_if_present(&layout.config_dir, "config_dir", dry_run)?;
        actions.push(UninstallAction {
            id: "config_dir",
            kind: "directory",
            path: path_string(&layout.config_dir),
            status: config_status,
        });
    }

    let skipped = actions
        .iter()
        .filter(|action| action.status == ActionStatus::Skipped)
        .map(|action| action.id)
        .collect::<Vec<_>>();

    Ok(UninstallReport {
        schema: UNINSTALL_SCHEMA,
        platform: layout.platform,
        dry_run,
        purge_config,
        actions,
        skipped,
        ok: true,
    })
}

fn path_string(path: &Path) -> String {
    path.to_string_lossy().into_owned()
}

fn entry_exists(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok()
}

fn remove_file_path(path: &Path, id: &str) -> Result<(), String> {
    fs::remove_file(path).map_err(|error| format!("failed to remove {}: {}", id, error))
}

fn remove_file_if_present(
    path: &Path,
    id: &str,
    dry_run: bool,
) -> Result<ActionStatus, String> {
    if !entry_exists(path) {
        return Ok(ActionStatus::Skipped);
    }
    if dry_run {
        return Ok(ActionStatus::WouldRemove);
    }
    remove_file_path(path, id)?;
    Ok(ActionStatus::Removed)
}

fn remove_dir_tree_if_present(
    path: &Path,
    id: &str,
    dry_run: bool,
) -> Result<ActionStatus, String> {
    let metadata = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Ok(ActionStatus::Skipped);
        }
        Err(error) => return Err(format!("failed to inspect {}: {}", id, error)),
    };
    if dry_run {
        return Ok(ActionStatus::WouldRemove);
    }
    if metadata.is_dir() {
        fs::remove_dir_all(path).map_err(|error| format!("failed to remove {}: {}", id, error))?;
    } else {
        fs::remove_file(path).map_err(|error| format!("failed to remove {}: {}", id, error))?;
    }
    Ok(ActionStatus::Removed)
}

fn remove_shared_bin_dir(
    bin_dir: &Path,
    bin_file: &Path,
    dry_run: bool,
) -> Result<ActionStatus, String> {
    let metadata = match fs::symlink_metadata(bin_dir) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return Ok(ActionStatus::Skipped);
        }
        Err(error) => return Err(format!("failed to inspect binary_dir: {}", error)),
    };
    if !metadata.is_dir() {
        return remove_file_if_present(bin_dir, "binary_dir", dry_run);
    }

    let bin_name = bin_file.file_name();
    let has_other_entries = fs::read_dir(bin_dir)
        .map_err(|error| format!("failed to inspect binary_dir: {}", error))?
        .filter_map(|entry| entry.ok())
        .any(|entry| Some(entry.file_name().as_os_str()) != bin_name);

    if has_other_entries {
        return Ok(ActionStatus::Skipped);
    }
    if dry_run {
        return Ok(ActionStatus::WouldRemove);
    }
    fs::remove_dir(bin_dir).map_err(|error| format!("failed to remove binary_dir: {}", error))?;
    Ok(ActionStatus::Removed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    struct TempTree(PathBuf);

    impl TempTree {
        fn new(tag: &str) -> Self {
            let nonce = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|duration| duration.as_nanos())
                .unwrap_or(0);
            let path = env::temp_dir().join(format!(
                "abel-hostd-uninstall-{}-{}-{}.tmp",
                tag,
                std::process::id(),
                nonce
            ));
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempTree {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn layout_inputs(root: &Path) -> LayoutInputs {
        LayoutInputs {
            home: root.join("home"),
            xdg_data_home: Some(root.join("xdg-data")),
            xdg_cache_home: Some(root.join("xdg-cache")),
            xdg_config_home: Some(root.join("xdg-config")),
            local_app_data: Some(root.join("local-app")),
            app_data: Some(root.join("app-data")),
        }
    }

    fn write_file(path: &Path) {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).unwrap();
        }
        fs::write(path, b"test-state").unwrap();
    }

    fn write_dir_state(dir: &Path) {
        fs::create_dir_all(dir).unwrap();
        fs::write(dir.join("state.bin"), b"test-state").unwrap();
    }

    fn populate(layout: &Layout) {
        if let Some(service_file) = &layout.service_file {
            write_file(service_file);
        }
        if let Some(startup_file) = &layout.startup_file {
            write_file(startup_file);
        }
        write_file(&layout.bin_file);
        write_dir_state(&layout.data_dir);
        write_dir_state(&layout.cache_dir);
        write_dir_state(&layout.config_dir);
    }

    fn status_for(report: &UninstallReport, id: &str) -> ActionStatus {
        report
            .actions
            .iter()
            .find(|action| action.id == id)
            .unwrap_or_else(|| panic!("missing action {}", id))
            .status
    }

    #[derive(Default)]
    struct FakeHooks {
        task_exists: bool,
        service_before: Vec<String>,
        service_after: Vec<String>,
        task_delete_calls: usize,
    }

    impl UninstallHooks for FakeHooks {
        fn before_remove_service(&mut self, platform: Platform, path: &Path) {
            self.service_before
                .push(format!("{}:{}", platform.as_str(), path.display()));
        }

        fn after_remove_service(&mut self, platform: Platform, path: &Path) {
            self.service_after
                .push(format!("{}:{}", platform.as_str(), path.display()));
        }

        fn windows_task_exists(&mut self, _name: &str) -> bool {
            self.task_exists
        }

        fn windows_delete_task(&mut self, _name: &str) -> bool {
            self.task_delete_calls += 1;
            if self.task_exists {
                self.task_exists = false;
                true
            } else {
                false
            }
        }
    }

    #[test]
    fn linux_uninstall_is_idempotent_and_keeps_config_by_default() {
        let tree = TempTree::new("linux");
        let layout = Layout::resolve(Platform::Linux, &layout_inputs(tree.path()));
        populate(&layout);

        let mut hooks = FakeHooks::default();
        let first = uninstall_with(&layout, false, false, &mut hooks).unwrap();
        assert!(first.ok);
        assert_eq!(status_for(&first, "systemd_user_unit"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "binary"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "binary_dir"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "data_dir"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "cache_dir"), ActionStatus::Removed);
        assert!(first.actions.iter().all(|action| action.id != "config_dir"));
        assert!(first.skipped.is_empty());
        assert_eq!(hooks.service_before.len(), 1);
        assert_eq!(hooks.service_after.len(), 1);
        assert!(!layout.bin_file.exists());
        assert!(!layout.bin_dir.exists());
        assert!(!layout.data_dir.exists());
        assert!(!layout.cache_dir.exists());
        assert!(layout.config_dir.exists());

        let second = uninstall_with(&layout, false, false, &mut hooks).unwrap();
        assert!(second.ok);
        assert!(second
            .actions
            .iter()
            .all(|action| action.status == ActionStatus::Skipped));
        assert_eq!(
            second
                .actions
                .iter()
                .map(|action| action.id)
                .collect::<Vec<_>>(),
            first
                .actions
                .iter()
                .map(|action| action.id)
                .collect::<Vec<_>>()
        );
        assert!(second.skipped.contains(&"systemd_user_unit"));
        assert!(second.skipped.contains(&"binary"));
        assert!(second.skipped.contains(&"binary_dir"));
        assert!(second.skipped.contains(&"data_dir"));
        assert!(second.skipped.contains(&"cache_dir"));
        assert_eq!(hooks.service_before.len(), 1);
        assert_eq!(hooks.service_after.len(), 1);
        assert!(layout.config_dir.exists());
    }

    #[test]
    fn dry_run_is_stable_and_changes_nothing() {
        let tree = TempTree::new("dry-run");
        let layout = Layout::resolve(Platform::Macos, &layout_inputs(tree.path()));
        populate(&layout);

        let mut hooks = FakeHooks::default();
        let first = uninstall_with(&layout, true, false, &mut hooks).unwrap();
        let second = uninstall_with(&layout, true, false, &mut hooks).unwrap();
        assert_eq!(first, second);
        assert!(first
            .actions
            .iter()
            .all(|action| action.status == ActionStatus::WouldRemove));
        assert!(hooks.service_before.is_empty());
        assert!(hooks.service_after.is_empty());
        assert!(layout.bin_file.exists());
        assert!(layout.data_dir.exists());
        assert!(layout.cache_dir.exists());
        assert!(layout.config_dir.exists());
    }

    #[test]
    fn purge_config_removes_config_on_first_run_only() {
        let tree = TempTree::new("purge");
        let layout = Layout::resolve(Platform::Linux, &layout_inputs(tree.path()));
        populate(&layout);

        let mut hooks = FakeHooks::default();
        let first = uninstall_with(&layout, false, true, &mut hooks).unwrap();
        assert_eq!(status_for(&first, "config_dir"), ActionStatus::Removed);
        assert!(!layout.config_dir.exists());

        let second = uninstall_with(&layout, false, true, &mut hooks).unwrap();
        assert!(second.ok);
        assert_eq!(status_for(&second, "config_dir"), ActionStatus::Skipped);
        assert!(second.skipped.contains(&"config_dir"));
    }

    #[test]
    fn macos_layout_and_uninstall_cleanup_launch_agent() {
        let tree = TempTree::new("macos");
        let layout = Layout::resolve(Platform::Macos, &layout_inputs(tree.path()));
        let service_file = layout.service_file.as_ref().unwrap();
        assert!(service_file.ends_with("Library/LaunchAgents/io.abel.hostd.plist"));
        assert!(layout
            .data_dir
            .ends_with("Library/Application Support/abel-hostd/data"));
        assert!(layout.cache_dir.ends_with("Library/Caches/abel-hostd"));
        assert!(layout
            .config_dir
            .ends_with("Library/Application Support/abel-hostd/config"));
        populate(&layout);

        let mut hooks = FakeHooks::default();
        let first = uninstall_with(&layout, false, true, &mut hooks).unwrap();
        assert_eq!(status_for(&first, "launch_agents_plist"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "binary"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "data_dir"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "cache_dir"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "config_dir"), ActionStatus::Removed);
        assert!(hooks.service_before[0].starts_with("macos:"));
        assert!(service_file.exists() == false);

        let second = uninstall_with(&layout, false, true, &mut hooks).unwrap();
        assert!(second.ok);
        assert!(second
            .actions
            .iter()
            .all(|action| action.status == ActionStatus::Skipped));
        assert_eq!(hooks.service_before.len(), 1);
        assert_eq!(hooks.service_after.len(), 1);
    }

    #[test]
    fn windows_layout_uninstall_cleans_task_startup_and_install_dir() {
        let tree = TempTree::new("windows");
        let layout = Layout::resolve(Platform::Windows, &layout_inputs(tree.path()));
        assert!(layout
            .bin_file
            .ends_with("Programs/abel-hostd/abel-hostd.exe"));
        assert!(layout
            .startup_file
            .as_ref()
            .unwrap()
            .ends_with("Startup/AbelHostd.lnk"));
        assert_eq!(layout.scheduled_task.as_deref(), Some("AbelHostd"));
        populate(&layout);

        let mut hooks = FakeHooks {
            task_exists: true,
            ..FakeHooks::default()
        };
        let first = uninstall_with(&layout, false, false, &mut hooks).unwrap();
        assert_eq!(status_for(&first, "windows_startup_entry"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "windows_scheduled_task"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "binary"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "binary_dir"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "data_dir"), ActionStatus::Removed);
        assert_eq!(status_for(&first, "cache_dir"), ActionStatus::Removed);
        assert_eq!(hooks.task_delete_calls, 1);
        assert!(!hooks.task_exists);
        assert!(!layout.bin_dir.exists());
        assert!(layout.config_dir.exists());

        let second = uninstall_with(&layout, false, false, &mut hooks).unwrap();
        assert!(second.ok);
        assert!(second
            .actions
            .iter()
            .all(|action| action.status == ActionStatus::Skipped));
        assert!(second.skipped.contains(&"windows_scheduled_task"));
        assert!(second.skipped.contains(&"windows_startup_entry"));
        assert_eq!(hooks.task_delete_calls, 1);
    }

    #[test]
    fn missing_targets_return_structured_skipped_list_without_error() {
        let tree = TempTree::new("missing");
        let layout = Layout::resolve(Platform::Linux, &layout_inputs(tree.path()));
        let mut hooks = FakeHooks::default();
        let report = uninstall_with(&layout, false, false, &mut hooks).unwrap();
        assert!(report.ok);
        assert!(report.actions.iter().all(|action| action.status == ActionStatus::Skipped));
        assert_eq!(report.skipped.len(), report.actions.len());
        let json = report.to_json();
        assert!(json.contains("\"schema\":\"abel-hostd.uninstall.v1\""));
        assert!(json.contains("\"ok\":true"));
        assert!(json.contains("\"status\":\"skipped\""));
        assert!(json.contains("\"skipped\":[\"systemd_user_unit\",\"binary\",\"binary_dir\",\"data_dir\",\"cache_dir\"]"));
    }

    #[test]
    fn data_dir_override_redirects_data_and_config_only_when_present() {
        let tree = TempTree::new("data-dir-override");
        let base = Layout::resolve(Platform::Linux, &layout_inputs(tree.path()));
        let custom = tree.path().join("custom-abel-data");
        let resolved = base.clone().with_data_dir_override(Some(custom.clone()));
        assert_eq!(resolved.data_dir, custom);
        assert_eq!(resolved.config_dir, custom);
        assert_eq!(resolved.cache_dir, base.cache_dir);
        assert_eq!(resolved.bin_dir, base.bin_dir);
        let unchanged = base.clone().with_data_dir_override(None);
        assert_eq!(unchanged.data_dir, base.data_dir);
        assert_eq!(unchanged.config_dir, base.config_dir);
    }

    #[test]
    fn env_trimmed_ignores_empty_blank_and_non_utf8_values() {
        let _guard = ENV_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let key = "ABEL_HOSTD_ENV_TEST_VALUE";
        let previous = env::var_os(key);
        env::set_var(key, "   \t ");
        assert_eq!(env_trimmed(key), None);
        env::set_var(key, "  /tmp/trimmed-value  ");
        assert_eq!(env_trimmed(key).as_deref(), Some("/tmp/trimmed-value"));
        #[cfg(unix)]
        {
            use std::ffi::OsString;
            use std::os::unix::ffi::OsStringExt;
            env::set_var(key, OsString::from_vec(vec![0xff, 0xfe]));
            assert_eq!(env_trimmed(key), None);
        }
        match previous {
            Some(value) => env::set_var(key, value),
            None => env::remove_var(key),
        }
    }
}
