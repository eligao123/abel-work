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
    pub allow_dirs: Vec<String>,
    pub label: Option<String>,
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
    let unit = format!(
        "[Unit]\n\
Description=Abel Work host daemon (abel-hostd)\n\
Wants=network-online.target\n\
After=network-online.target\n\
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
            allow_dirs: vec!["/home/me/My Work".to_string(), "/srv/100%".to_string()],
            label: Some("客厅 主机".to_string()),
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
            allow_dirs: Vec::new(),
            label: None,
        };
        let unit = render_systemd_unit(&plain).unwrap();
        assert!(unit.contains("ExecStart=/usr/local/bin/abel-hostd up --daemon\n"));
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
}
