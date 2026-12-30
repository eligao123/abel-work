//! Linux systemd unit rendering for `abel-hostd service systemd`.
//!
//! The generated unit starts `<absolute binary> up --daemon ...`, keeps the
//! process attached to journald, and never embeds pairing tickets, tokens, or
//! private key material. Deployment is intentionally manual: this module only
//! renders text and never writes to the host's real systemd directories.

use std::path::Path;

pub const SERVICE_NAME: &str = "abel-hostd.service";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SystemdScope {
    User,
    System,
}

impl SystemdScope {
    pub fn wanted_by(self) -> &'static str {
        match self {
            SystemdScope::User => "default.target",
            SystemdScope::System => "multi-user.target",
        }
    }

    pub fn unit_path(self) -> &'static str {
        match self {
            SystemdScope::User => "~/.config/systemd/user/abel-hostd.service",
            SystemdScope::System => "/etc/systemd/system/abel-hostd.service",
        }
    }

    pub fn systemctl_flag(self) -> &'static str {
        match self {
            SystemdScope::User => "--user ",
            SystemdScope::System => "",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SystemdUnitSpec {
    pub scope: SystemdScope,
    pub binary: String,
    pub state_dir: Option<String>,
    pub workspace_dir: Option<String>,
    pub allow_dirs: Vec<String>,
    pub label: Option<String>,
    pub wants_mars_ops: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DeployProfile {
    Minimal,
    Standard,
    Full,
}

impl DeployProfile {
    pub fn as_str(self) -> &'static str {
        match self {
            DeployProfile::Minimal => "minimal",
            DeployProfile::Standard => "standard",
            DeployProfile::Full => "full",
        }
    }

    pub fn parse(raw: &str) -> Result<Self, &'static str> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "minimal" => Ok(DeployProfile::Minimal),
            "standard" => Ok(DeployProfile::Standard),
            "full" => Ok(DeployProfile::Full),
            _ => Err("invalid --profile value (expected minimal, standard, or full)"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeployPlanSpec {
    pub profile: DeployProfile,
    pub with_rag: bool,
    pub with_ops: bool,
    pub ops_port: u16,
    pub scope: SystemdScope,
    pub workspace_dir: Option<String>,
    pub label: Option<String>,
}

impl Default for DeployPlanSpec {
    fn default() -> Self {
        Self {
            profile: DeployProfile::Minimal,
            with_rag: false,
            with_ops: false,
            ops_port: 9100,
            scope: SystemdScope::User,
            workspace_dir: None,
            label: None,
        }
    }
}

pub fn resolve_modules(spec: &DeployPlanSpec) -> Result<Vec<&'static str>, String> {
    if spec.ops_port < 1024 {
        return Err("ops-port must be in 1024..=65535".to_string());
    }
    let mut modules = vec!["core"];
    if matches!(spec.profile, DeployProfile::Standard | DeployProfile::Full) || spec.with_rag {
        modules.push("rag");
    }
    if matches!(spec.profile, DeployProfile::Full) || spec.with_ops {
        modules.push("ops");
    }
    Ok(modules)
}

fn json_escape(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len() + 2);
    out.push('"');
    for ch in raw.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if c.is_control() => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// Renders a read-only selective backend deployment plan (never emits tokens, keys, or tickets).
pub fn render_deploy_plan(spec: &DeployPlanSpec, as_json: bool) -> Result<String, String> {
    if let Some(ws) = &spec.workspace_dir {
        reject_control(ws, "workspace-dir")?;
        if !Path::new(ws).is_absolute() {
            return Err("workspace-dir must be absolute".to_string());
        }
    }
    if let Some(label) = &spec.label {
        reject_control(label, "label")?;
    }
    let modules = resolve_modules(spec)?;
    let with_ops = modules.contains(&"ops");
    let modules_csv = modules.join(",");
    let scope_flag = match spec.scope {
        SystemdScope::User => "--user",
        SystemdScope::System => "--system",
    };
    let mut script_cmd = format!(
        "./scripts/deploy_abel_backend.sh --modules {modules_csv} --ops-port {} --pair",
        spec.ops_port
    );
    let mut service_cmd = format!("abel-hostd service systemd {scope_flag}");
    if let Some(ws) = &spec.workspace_dir {
        script_cmd.push_str(&format!(" --workspace-dir {}", escape_systemd_arg(ws)));
        service_cmd.push_str(&format!(" --workspace-dir {}", escape_systemd_arg(ws)));
    }
    if let Some(label) = &spec.label {
        service_cmd.push_str(&format!(" --label {}", escape_systemd_arg(label)));
    }
    if with_ops {
        service_cmd.push_str(" --with-ops");
    }
    let mut commands = vec![service_cmd, script_cmd];
    if with_ops {
        commands.push(format!(
            "curl -sf http://127.0.0.1:{}/api/v1/health",
            spec.ops_port
        ));
    }
    let mut verify = vec!["abel-hostd --doctor".to_string()];
    if with_ops {
        verify.push("systemctl --user status mars-ops.service --no-pager".to_string());
    }
    if as_json {
        let modules_json = modules
            .iter()
            .map(|m| json_escape(m))
            .collect::<Vec<_>>()
            .join(", ");
        let commands_json = commands
            .iter()
            .map(|c| json_escape(c))
            .collect::<Vec<_>>()
            .join(", ");
        let verify_json = verify
            .iter()
            .map(|v| json_escape(v))
            .collect::<Vec<_>>()
            .join(", ");
        return Ok(format!(
            "{{\n  \"profile\": {},\n  \"scope\": {},\n  \"modules\": [{}],\n  \"ops_port\": {},\n  \"wants_mars_ops\": {},\n  \"commands\": [{}],\n  \"verify\": [{}]\n}}\n",
            json_escape(spec.profile.as_str()),
            json_escape(match spec.scope {
                SystemdScope::User => "user",
                SystemdScope::System => "system",
            }),
            modules_json,
            spec.ops_port,
            with_ops,
            commands_json,
            verify_json
        ));
    }
    let mut out = String::new();
    out.push_str(&format!(
        "部署方案：{}（模块：{}，作用域：{}）\n",
        spec.profile.as_str(),
        modules_csv,
        match spec.scope {
            SystemdScope::User => "user",
            SystemdScope::System => "system",
        }
    ));
    out.push_str("建议步骤：\n");
    for (idx, cmd) in commands.iter().enumerate() {
        out.push_str(&format!("  {}. {}\n", idx + 1, cmd));
    }
    out.push_str("健康检查：\n");
    for cmd in &verify {
        out.push_str(&format!("  - {}\n", cmd));
    }
    Ok(out)
}

fn reject_control(value: &str, field: &str) -> Result<(), String> {
    if value.is_empty() || value.chars().any(|c| c.is_control()) {
        return Err(format!("{field} must be a non-empty single-line value"));
    }
    Ok(())
}

fn escape_systemd_arg(raw: &str) -> String {
    let expanded = raw.replace('%', "%%").replace('$', "$$");
    let safe = expanded.chars().all(|c| {
        c.is_ascii_alphanumeric() || matches!(c, '_' | '@' | '+' | ':' | ',' | '.' | '/' | '=' | '-' | '%')
    });
    if safe {
        return expanded;
    }
    let mut quoted = String::with_capacity(expanded.len() + 2);
    quoted.push('"');
    for c in expanded.chars() {
        match c {
            '\\' => quoted.push_str("\\\\"),
            '"' => quoted.push_str("\\\""),
            _ => quoted.push(c),
        }
    }
    quoted.push('"');
    quoted
}

/// Renders a systemd unit for either user or system scope. Paths and labels
/// are validated and escaped per ExecStart argument syntax.
pub fn render_systemd_unit(spec: &SystemdUnitSpec) -> Result<String, String> {
    reject_control(&spec.binary, "binary")?;
    if !Path::new(&spec.binary).is_absolute() {
        return Err("binary path must be absolute".to_string());
    }
    let mut args = vec![
        spec.binary.clone(),
        "up".to_string(),
        "--daemon".to_string(),
    ];
    if let Some(state_dir) = &spec.state_dir {
        reject_control(state_dir, "state-dir")?;
        if !Path::new(state_dir).is_absolute() {
            return Err("state-dir must be absolute".to_string());
        }
        args.push("--state-dir".to_string());
        args.push(state_dir.clone());
    }
    if let Some(workspace_dir) = &spec.workspace_dir {
        reject_control(workspace_dir, "workspace-dir")?;
        if !Path::new(workspace_dir).is_absolute() {
            return Err("workspace-dir must be absolute".to_string());
        }
        args.push("--workspace-dir".to_string());
        args.push(workspace_dir.clone());
    }
    for dir in &spec.allow_dirs {
        reject_control(dir, "allow-dir")?;
        if !Path::new(dir).is_absolute() {
            return Err("allow-dir must be absolute".to_string());
        }
        args.push("--allow-dir".to_string());
        args.push(dir.clone());
    }
    if let Some(label) = &spec.label {
        reject_control(label, "label")?;
        args.push("--label".to_string());
        args.push(label.clone());
    }
    let exec_start = args
        .iter()
        .map(|arg| escape_systemd_arg(arg))
        .collect::<Vec<_>>()
        .join(" ");
    let (wants_line, after_line) = if spec.wants_mars_ops {
        (
            "Wants=network-online.target mars-ops.service",
            "After=network-online.target mars-ops.service",
        )
    } else {
        (
            "Wants=network-online.target",
            "After=network-online.target",
        )
    };
    let unit = format!(
        "[Unit]\n\
Description=Abel Work host daemon (abel-hostd)\n\
{wants_line}\n\
{after_line}\n\
StartLimitIntervalSec=60\n\
StartLimitBurst=5\n\
\n\
[Service]\n\
Type=simple\n\
ExecStart={exec_start}\n\
Restart=on-failure\n\
RestartSec=3\n\
TimeoutStopSec=15\n\
KillMode=mixed\n\
StandardOutput=journal\n\
StandardError=journal\n\
\n\
[Install]\n\
WantedBy={wanted_by}\n",
        wants_line = wants_line,
        after_line = after_line,
        exec_start = exec_start,
        wanted_by = spec.scope.wanted_by(),
    );
    Ok(unit)
}

/// Four manual deployment commands for stderr guidance. Nothing here is
/// executed by abel-hostd.
pub fn deployment_guidance(scope: SystemdScope, rendered_path: Option<&str>) -> String {
    let unit_path = scope.unit_path();
    let source = rendered_path.unwrap_or("abel-hostd.service");
    let flag = scope.systemctl_flag();
    format!(
        "请手动执行以下 4 步启用服务（abel-hostd 不会自动写入系统目录）：\n\
  1. mkdir -p \"$(dirname {unit_path})\" && cp \"{source}\" {unit_path}\n\
  2. systemctl {flag}daemon-reload\n\
  3. systemctl {flag}enable --now {SERVICE_NAME}\n\
  4. loginctl enable-linger \"$USER\"\n",
        unit_path = unit_path,
        source = source,
        flag = flag,
        SERVICE_NAME = SERVICE_NAME,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn spec(scope: SystemdScope) -> SystemdUnitSpec {
        SystemdUnitSpec {
            scope,
            binary: "/opt/Abel Work/abel-hostd".to_string(),
            state_dir: Some("/var/lib/Abel Host".to_string()),
            workspace_dir: None,
            allow_dirs: vec!["/home/me/My Work".to_string(), "/srv/100%".to_string()],
            label: Some("客厅 主机".to_string()),
            wants_mars_ops: false,
        }
    }

    #[test]
    fn renders_user_and_system_units_with_expected_differences() {
        let user = render_systemd_unit(&spec(SystemdScope::User)).unwrap();
        let system = render_systemd_unit(&spec(SystemdScope::System)).unwrap();
        assert!(user.contains("WantedBy=default.target\n"));
        assert!(!user.contains("WantedBy=multi-user.target"));
        assert!(system.contains("WantedBy=multi-user.target\n"));
        assert!(!system.contains("WantedBy=default.target"));
        for unit in [&user, &system] {
            assert!(unit.contains("Restart=on-failure\n"));
            assert!(unit.contains("RestartSec=3\n"));
            assert!(unit.contains("StartLimitIntervalSec=60\n"));
            assert!(unit.contains("StartLimitBurst=5\n"));
            assert!(unit.contains("TimeoutStopSec=15\n"));
            assert!(unit.contains("KillMode=mixed\n"));
            assert!(unit.contains("StandardOutput=journal\n"));
            assert!(unit.contains("StandardError=journal\n"));
            assert!(unit.contains("--daemon"));
            assert!(unit.ends_with('\n'));
            assert!(!unit.contains("\r"));
        }
    }

    #[test]
    fn escapes_paths_labels_and_specifiers_in_exec_start() {
        let unit = render_systemd_unit(&spec(SystemdScope::User)).unwrap();
        assert!(unit.contains(
            "ExecStart=\"/opt/Abel Work/abel-hostd\" up --daemon --state-dir \"/var/lib/Abel Host\" --allow-dir \"/home/me/My Work\" --allow-dir /srv/100%% --label \"客厅 主机\""
        ));
        let plain = SystemdUnitSpec {
            scope: SystemdScope::System,
            binary: "/usr/local/bin/abel-hostd".to_string(),
            state_dir: None,
            workspace_dir: None,
            allow_dirs: Vec::new(),
            label: None,
            wants_mars_ops: false,
        };
        let unit = render_systemd_unit(&plain).unwrap();
        assert!(unit.contains("ExecStart=/usr/local/bin/abel-hostd up --daemon\n"));
        assert!(!unit.contains("--workspace-dir"));
    }

    #[test]
    fn emits_and_escapes_workspace_dir_when_set() {
        let mut with_ws = spec(SystemdScope::User);
        with_ws.workspace_dir = Some("/srv/My Repo 100%".to_string());
        let unit = render_systemd_unit(&with_ws).unwrap();
        assert!(unit.contains(
            "--state-dir \"/var/lib/Abel Host\" --workspace-dir \"/srv/My Repo 100%%\" --allow-dir"
        ));

        let mut bad_rel = spec(SystemdScope::User);
        bad_rel.workspace_dir = Some("relative/repo".to_string());
        assert!(render_systemd_unit(&bad_rel).is_err());

        let mut bad_ctrl = spec(SystemdScope::User);
        bad_ctrl.workspace_dir = Some("/srv/bad\nrepo".to_string());
        assert!(render_systemd_unit(&bad_ctrl).is_err());
    }

    #[test]
    fn rejects_relative_paths_and_embeds_no_sensitive_fields() {
        let mut bad = spec(SystemdScope::User);
        bad.binary = "abel-hostd".to_string();
        assert!(render_systemd_unit(&bad).is_err());
        bad = spec(SystemdScope::User);
        bad.allow_dirs = vec!["relative/work".to_string()];
        assert!(render_systemd_unit(&bad).is_err());
        bad = spec(SystemdScope::User);
        bad.label = Some("bad\nlabel".to_string());
        assert!(render_systemd_unit(&bad).is_err());

        let unit = render_systemd_unit(&spec(SystemdScope::User)).unwrap();
        for secret in [
            "pair_token",
            "abel://p1/",
            "PRIVATE KEY",
            "secret_key",
            "pairing_session",
        ] {
            assert!(!unit.contains(secret), "unit leaked {secret}");
        }
        assert!(!unit.contains('\u{1b}'));
    }

    #[test]
    fn guidance_lists_four_manual_deployment_steps() {
        let guidance = deployment_guidance(SystemdScope::User, Some("/tmp/unit/abel-hostd.service"));
        assert!(guidance.contains("~/.config/systemd/user/abel-hostd.service"));
        assert!(guidance.contains("systemctl --user daemon-reload"));
        assert!(guidance.contains("systemctl --user enable --now abel-hostd.service"));
        assert!(guidance.contains("loginctl enable-linger \"$USER\""));
        assert_eq!(guidance.lines().filter(|line| line.contains("systemctl") || line.contains("loginctl") || line.contains("cp ")).count(), 4);
        let system = deployment_guidance(SystemdScope::System, None);
        assert!(system.contains("/etc/systemd/system/abel-hostd.service"));
        assert!(system.contains("systemctl daemon-reload"));
        assert!(!system.contains("systemctl --user"));
    }

    #[test]
    fn renders_mars_ops_unit_dependency_only_when_enabled() {
        let base = render_systemd_unit(&spec(SystemdScope::User)).unwrap();
        assert!(!base.contains("mars-ops.service"));
        let mut with_ops = spec(SystemdScope::User);
        with_ops.wants_mars_ops = true;
        let rendered = render_systemd_unit(&with_ops).unwrap();
        assert!(rendered.contains("Wants=network-online.target mars-ops.service\n"));
        assert!(rendered.contains("After=network-online.target mars-ops.service\n"));
    }

    #[test]
    fn deploy_plan_resolves_profiles_flags_and_validates_port() {
        let minimal = DeployPlanSpec {
            profile: DeployProfile::Minimal,
            ..DeployPlanSpec::default()
        };
        assert_eq!(resolve_modules(&minimal).unwrap(), vec!["core"]);

        let standard = DeployPlanSpec {
            profile: DeployProfile::Standard,
            ..DeployPlanSpec::default()
        };
        assert_eq!(resolve_modules(&standard).unwrap(), vec!["core", "rag"]);

        let full = DeployPlanSpec {
            profile: DeployProfile::Full,
            ..DeployPlanSpec::default()
        };
        assert_eq!(resolve_modules(&full).unwrap(), vec!["core", "rag", "ops"]);

        let custom = DeployPlanSpec {
            profile: DeployProfile::Minimal,
            with_rag: false,
            with_ops: true,
            ops_port: 9200,
            workspace_dir: Some("/srv/My Repo".to_string()),
            label: Some("workstation".to_string()),
            scope: SystemdScope::User,
        };
        assert_eq!(resolve_modules(&custom).unwrap(), vec!["core", "ops"]);
        let json = render_deploy_plan(&custom, true).unwrap();
        assert!(json.contains("\"modules\": [\"core\", \"ops\"]"));
        assert!(json.contains("\"ops_port\": 9200"));
        assert!(json.contains("\"wants_mars_ops\": true"));
        assert!(json.contains("--with-ops"));
        assert!(!json.contains("token"));
        assert!(!json.contains("pair_"));

        let text = render_deploy_plan(&custom, false).unwrap();
        assert!(text.contains("--modules core,ops"));
        assert!(text.contains("http://127.0.0.1:9200/api/v1/health"));

        let bad_port = DeployPlanSpec {
            ops_port: 80,
            ..DeployPlanSpec::default()
        };
        assert!(resolve_modules(&bad_port).is_err());
        assert!(render_deploy_plan(&bad_port, true).is_err());
    }
}
