//! abel-hostd CLI parsing, dispatch, and exit-code contract.
//!
//! Exit code contract:
//!   0 = success (also --help, --version, and idempotent --uninstall)
//!   2 = ERR_CLI_USAGE
//!   3 = ERR_DOCTOR_FAILED
//!   4 = ERR_UNINSTALL_FAILED
//!   5 = ERR_NOT_IMPLEMENTED (feature-gated commands without iroh-transport)
//!   6 = ERR_PAIRING_FAILED
//!   7 = ERR_PEERS_FAILED
//!   8 = ERR_TRANSPORT_FAILED
//!  10 = ERR_SUPERVISOR_FAILED
//!
//! Error output contract (stderr, one line):
//!   ERR_CODE: sanitized human-readable message
//! Commands never echo raw unknown arguments, environment values, proxy URLs,
//! tokens, keys, passwords, or private key material.

use std::env;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
#[cfg(feature = "iroh-transport")]
use std::sync::atomic::{AtomicBool, Ordering};
#[cfg(feature = "iroh-transport")]
use std::sync::Arc;

use crate::doctor;
use crate::service::{
    deployment_guidance, render_deploy_plan, render_systemd_unit, DeployPlanSpec, DeployProfile,
    SystemdScope, SystemdUnitSpec,
};
use crate::uninstall;

pub const EXIT_OK: u8 = 0;
pub const EXIT_CLI_USAGE: u8 = 2;
pub const EXIT_DOCTOR_FAILED: u8 = 3;
pub const EXIT_UNINSTALL_FAILED: u8 = 4;
pub const EXIT_NOT_IMPLEMENTED: u8 = 5;
pub const EXIT_PAIRING_FAILED: u8 = 6;
pub const EXIT_PEERS_FAILED: u8 = 7;
pub const EXIT_TRANSPORT_FAILED: u8 = 8;
pub const EXIT_SERVICE_FAILED: u8 = 9;
pub const EXIT_SUPERVISOR_FAILED: u8 = 10;

pub const ERR_CLI_USAGE: &str = "ERR_CLI_USAGE";
pub const ERR_DOCTOR_FAILED: &str = "ERR_DOCTOR_FAILED";
pub const ERR_UNINSTALL_FAILED: &str = "ERR_UNINSTALL_FAILED";
pub const ERR_NOT_IMPLEMENTED: &str = "ERR_NOT_IMPLEMENTED";
pub const ERR_PAIRING_FAILED: &str = "ERR_PAIRING_FAILED";
pub const ERR_PEERS_FAILED: &str = "ERR_PEERS_FAILED";
pub const ERR_TRANSPORT_FAILED: &str = "ERR_TRANSPORT_FAILED";
pub const ERR_SERVICE_FAILED: &str = "ERR_SERVICE_FAILED";
pub const ERR_SUPERVISOR_FAILED: &str = "ERR_SUPERVISOR_FAILED";

pub const DEFAULT_PAIR_TTL_SECS: u64 = 120;
pub const MAX_PAIR_TTL_SECS: u64 = 3_600;

#[derive(Debug, PartialEq, Eq)]
pub enum RevokeTarget {
    All,
    PeerId(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UpArgs {
    pub state_dir: Option<PathBuf>,
    pub workspace_dir: Option<PathBuf>,
    pub allow_dirs: Vec<PathBuf>,
    pub label: Option<String>,
    pub pair: bool,
    pub no_qr: bool,
    pub daemon: bool,
    pub advertise_addrs: Vec<SocketAddr>,
    pub ttl_secs: u64,
}

impl Default for UpArgs {
    fn default() -> Self {
        Self {
            state_dir: None,
            workspace_dir: None,
            allow_dirs: Vec::new(),
            label: None,
            pair: false,
            no_qr: false,
            daemon: false,
            advertise_addrs: Vec::new(),
            ttl_secs: DEFAULT_PAIR_TTL_SECS,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ServiceArgs {
    pub scope: SystemdScope,
    pub state_dir: Option<PathBuf>,
    pub workspace_dir: Option<PathBuf>,
    pub allow_dirs: Vec<PathBuf>,
    pub label: Option<String>,
    pub binary: Option<PathBuf>,
    pub output: Option<PathBuf>,
    pub with_ops: bool,
}

impl Default for ServiceArgs {
    fn default() -> Self {
        Self {
            scope: SystemdScope::User,
            state_dir: None,
            workspace_dir: None,
            allow_dirs: Vec::new(),
            label: None,
            binary: None,
            output: None,
            with_ops: false,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DeployArgs {
    pub profile: DeployProfile,
    pub with_rag: bool,
    pub with_ops: bool,
    pub ops_port: u16,
    pub scope: SystemdScope,
    pub workspace_dir: Option<PathBuf>,
    pub label: Option<String>,
    pub json: bool,
}

impl Default for DeployArgs {
    fn default() -> Self {
        Self {
            profile: DeployProfile::Minimal,
            with_rag: false,
            with_ops: false,
            ops_port: 9100,
            scope: SystemdScope::User,
            workspace_dir: None,
            label: None,
            json: false,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SupervisorSlot {
    A,
    B,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SupervisorCommand {
    Status {
        state_dir: Option<PathBuf>,
        json: bool,
    },
    Stage {
        bin: PathBuf,
        version: String,
        slot: Option<SupervisorSlot>,
        state_dir: Option<PathBuf>,
        json: bool,
    },
    Promote {
        slot: SupervisorSlot,
        sha256: String,
        state_dir: Option<PathBuf>,
        json: bool,
    },
    Rollback {
        reason: Option<String>,
        state_dir: Option<PathBuf>,
        json: bool,
    },
    Run {
        state_dir: Option<PathBuf>,
        health_window_ms: Option<u64>,
        max_crashes: Option<u32>,
        restart_backoff_ms: Option<u64>,
        child_args: Vec<String>,
    },
}

#[derive(Debug, PartialEq, Eq)]
pub enum Command {
    Help,
    Version,
    Doctor {
        json: bool,
    },
    Uninstall {
        dry_run: bool,
        purge_config: bool,
    },
    Pair {
        ttl: u64,
        json: bool,
    },
    Peers {
        json: bool,
    },
    Revoke {
        target: RevokeTarget,
        json: bool,
    },
    Up {
        options: UpArgs,
    },
    Service {
        args: ServiceArgs,
    },
    Deploy {
        args: DeployArgs,
    },
    Supervisor {
        command: SupervisorCommand,
    },
    Run,
    Tunnel,
    UdsHttpBridge {
        uds: PathBuf,
        listen: SocketAddr,
    },
    UdsHttpBridgeExec {
        uds: PathBuf,
        listen: SocketAddr,
        program: String,
        args: Vec<String>,
    },
    #[cfg(feature = "agent-sandbox")]
    AbelAgent { prompt: String },
    #[cfg(feature = "llm-proxy")]
    HookGate {
        broker: PathBuf,
    },
    #[cfg(feature = "llm-proxy")]
    McpBrokerStdio {
        broker: PathBuf,
    },
}

fn help_text() -> String {
    format!(
        "abel-hostd {version} - Abel Work user-space host daemon\n\
\n\
USAGE:\n\
  abel-hostd --version\n\
  abel-hostd --doctor [--json]\n\
  abel-hostd --pair [--ttl 120] [--json]\n\
  abel-hostd --peers [--json]\n\
  abel-hostd --revoke <peer_id|--all> [--json]\n\
  abel-hostd --uninstall [--dry-run] [--purge-config]\n\
  abel-hostd up [--state-dir DIR] [--workspace-dir DIR] [--allow-dir DIR]... [--label NAME] [--pair] [--no-qr] [--daemon] [--advertise-addr IP:PORT]...\n\
  abel-hostd service systemd [--user|--system] [--state-dir DIR] [--workspace-dir DIR] [--allow-dir DIR]... [--label NAME] [--binary PATH] [--output PATH] [--with-ops]\n\
  abel-hostd deploy plan [--profile minimal|standard|full] [--with-rag] [--with-ops] [--ops-port PORT] [--user|--system] [--workspace-dir DIR] [--label NAME] [--json]\n\
  abel-hostd supervisor status [--state-dir DIR] [--json]\n\
  abel-hostd supervisor stage --bin PATH --version VER [--slot a|b] [--state-dir DIR] [--json]\n\
  abel-hostd supervisor promote --slot a|b --sha256 HEX [--state-dir DIR] [--json]\n\
  abel-hostd supervisor rollback [--reason TEXT] [--state-dir DIR] [--json]\n\
  abel-hostd supervisor run [--state-dir DIR] [--health-window-ms MS] [--max-crashes N] [--restart-backoff-ms MS] [-- CHILD_ARGS...]\n\
  abel-hostd run\n\
  abel-hostd tunnel\n\
\n\
COMMANDS:\n\
  --version              Print version and exit\n\
  --doctor               Run redacted environment diagnostics\n\
  --json                 Emit machine-readable JSON (where supported)\n\
  --pair                 Create a one-time pairing ticket and listen for one handshake\n\
  --ttl <seconds>        Pairing window TTL (1..=3600, default 120)\n\
  --peers                List authorized devices (short id, node id, label, status)\n\
  --revoke <peer_id>     Idempotently revoke one peer (full id or >=8 char prefix)\n\
  --all                  With --revoke, revoke every authorized device\n\
  --uninstall            Idempotently remove service, binary, data and cache\n\
  --dry-run              Report uninstall actions without changing files\n\
  --purge-config         Also remove user config during uninstall\n\
  up                     Start single-process boot/pair/run host state machine\n\
  service systemd        Render a Linux systemd unit (default --user scope)\n\
  deploy plan            Render a read-only selective backend deployment plan\n\
  --with-ops             Include Mars Ops service dependency (service systemd / deploy plan)\n\
  --with-rag             Include optional local RAG module (deploy plan)\n\
  --profile <name>       Preset deploy profile: minimal, standard, or full\n\
  --ops-port <PORT>      Mars Ops health check port (1024..=65535, default 9100)\n\\
  --state-dir <DIR>      State and identity directory for up/service\n\
  --workspace-dir <DIR>  Default workspace root for up/service (overrides ABEL_WORKSPACE_DIR)\n\
  --allow-dir <DIR>      Allowed workspace root (repeatable)\n\
  --label <NAME>         Host display label (default hostname)\n\
  --no-qr                Print only the single-line pairing link\n\
  --daemon               Headless mode for systemd; never prints pairing tickets\n\
  --advertise-addr <IP:PORT>  Explicit direct address (repeatable)\n\
  --binary <PATH>        Absolute abel-hostd binary path for service systemd\n\
  --output <PATH>        Write rendered systemd unit to PATH\n\
  supervisor             Manage immutable A/B host slots (status/stage/promote/rollback/run)\n\
  --health-window-ms <MS>  Supervisor trial health window (clamped 100..60000)\n\
  --max-crashes <N>      Supervisor crash budget before rollback (clamped 1..10)\n\
  --restart-backoff-ms <MS>  Supervisor restart backoff (clamped 10..10000)\n\
  run                    Run the host daemon (requires iroh-transport feature)\n\
  tunnel                 Run the host tunnel listener (requires iroh-transport feature)\n\
  -h, --help             Show this help\n\
\n\
EXIT CODES:\n\
  0  success\n\
  2  {cli_usage}\n\
  3  {doctor_failed}\n\
  4  {uninstall_failed}\n\
  5  {not_implemented}\n\
  6  {pairing_failed}\n\
  7  {peers_failed}\n\
  8  {transport_failed}\n\
  9  {service_failed}\n\
  10 {supervisor_failed}\n",
        version = crate::version(),
        cli_usage = ERR_CLI_USAGE,
        doctor_failed = ERR_DOCTOR_FAILED,
        uninstall_failed = ERR_UNINSTALL_FAILED,
        not_implemented = ERR_NOT_IMPLEMENTED,
        pairing_failed = ERR_PAIRING_FAILED,
        peers_failed = ERR_PEERS_FAILED,
        transport_failed = ERR_TRANSPORT_FAILED,
        service_failed = ERR_SERVICE_FAILED,
        supervisor_failed = ERR_SUPERVISOR_FAILED,
    )
}

fn valid_revoke_target(value: &str) -> bool {
    let length = value.len();
    (8..=128).contains(&length) && value.chars().all(|c| c.is_ascii_hexdigit())
}

fn parse_ttl(raw: &str) -> Result<u64, &'static str> {
    let parsed: u64 = raw.parse().map_err(|_| "invalid --ttl value")?;
    if parsed == 0 || parsed > MAX_PAIR_TTL_SECS {
        return Err("--ttl must be between 1 and 3600 seconds");
    }
    Ok(parsed)
}

fn take_option_value(
    args: &[String],
    index: &mut usize,
    arg: &str,
    flag: &str,
) -> Result<Option<String>, &'static str> {
    if arg == flag {
        if *index + 1 >= args.len() {
            return Err("missing option value");
        }
        let value = args[*index + 1].as_str();
        if value.starts_with("--") || value.is_empty() {
            return Err("missing option value");
        }
        *index += 2;
        return Ok(Some(value.to_string()));
    }
    if let Some(rest) = arg.strip_prefix(flag).and_then(|tail| tail.strip_prefix('=')) {
        if rest.is_empty() {
            return Err("missing option value");
        }
        *index += 1;
        return Ok(Some(rest.to_string()));
    }
    Ok(None)
}

fn parse_advertise_addr(raw: &str) -> Result<SocketAddr, &'static str> {
    let addr: SocketAddr = raw.parse().map_err(|_| "invalid --advertise-addr value")?;
    if addr.port() == 0 {
        return Err("invalid --advertise-addr value");
    }
    Ok(addr)
}

fn parse_up_args(args: &[String]) -> Result<Command, &'static str> {
    let mut options = UpArgs::default();
    let mut ttl_set = false;
    let mut index = 0usize;
    while index < args.len() {
        let arg = args[index].as_str();
        if let Some(value) = take_option_value(args, &mut index, arg, "--state-dir")? {
            if options.state_dir.is_some() {
                return Err("duplicate --state-dir");
            }
            options.state_dir = Some(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--workspace-dir")? {
            if options.workspace_dir.is_some() {
                return Err("duplicate --workspace-dir");
            }
            options.workspace_dir = Some(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--allow-dir")? {
            options.allow_dirs.push(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--label")? {
            if options.label.is_some() {
                return Err("duplicate --label");
            }
            if value.chars().any(char::is_control) || value.trim().is_empty() {
                return Err("invalid --label value");
            }
            options.label = Some(value);
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--advertise-addr")? {
            options.advertise_addrs.push(parse_advertise_addr(&value)?);
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--ttl")? {
            if ttl_set {
                return Err("duplicate --ttl");
            }
            ttl_set = true;
            options.ttl_secs = parse_ttl(&value)?;
            continue;
        }
        match arg {
            "--pair" => {
                options.pair = true;
                index += 1;
            }
            "--no-qr" => {
                options.no_qr = true;
                index += 1;
            }
            "--daemon" => {
                options.daemon = true;
                index += 1;
            }
            _ => return Err("unrecognized argument"),
        }
    }
    Ok(Command::Up { options })
}

fn parse_service_args(args: &[String]) -> Result<Command, &'static str> {
    if args.is_empty() {
        return Err("service requires a backend (systemd)");
    }
    if args[0] != "systemd" {
        return Err("unsupported service backend");
    }
    let mut service = ServiceArgs::default();
    let mut saw_user = false;
    let mut saw_system = false;
    let mut index = 1usize;
    while index < args.len() {
        let arg = args[index].as_str();
        if let Some(value) = take_option_value(args, &mut index, arg, "--state-dir")? {
            if service.state_dir.is_some() {
                return Err("duplicate --state-dir");
            }
            service.state_dir = Some(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--workspace-dir")? {
            if service.workspace_dir.is_some() {
                return Err("duplicate --workspace-dir");
            }
            service.workspace_dir = Some(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--allow-dir")? {
            service.allow_dirs.push(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--label")? {
            if service.label.is_some() {
                return Err("duplicate --label");
            }
            if value.chars().any(char::is_control) || value.trim().is_empty() {
                return Err("invalid --label value");
            }
            service.label = Some(value);
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--binary")? {
            if service.binary.is_some() {
                return Err("duplicate --binary");
            }
            service.binary = Some(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--output")? {
            if service.output.is_some() {
                return Err("duplicate --output");
            }
            service.output = Some(PathBuf::from(value));
            continue;
        }
        match arg {
            "--user" => {
                if saw_system {
                    return Err("conflicting --user and --system");
                }
                saw_user = true;
                service.scope = SystemdScope::User;
                index += 1;
            }
            "--system" => {
                if saw_user {
                    return Err("conflicting --user and --system");
                }
                saw_system = true;
                service.scope = SystemdScope::System;
                index += 1;
            }
            "--with-ops" => {
                service.with_ops = true;
                index += 1;
            }
            _ => return Err("unrecognized argument"),
        }
    }
    Ok(Command::Service { args: service })
}

fn parse_ops_port(raw: &str) -> Result<u16, &'static str> {
    let port: u16 = raw.parse().map_err(|_| "invalid --ops-port value")?;
    if port < 1024 {
        return Err("--ops-port must be between 1024 and 65535");
    }
    Ok(port)
}

fn parse_deploy_args(args: &[String]) -> Result<Command, &'static str> {
    if args.is_empty() || args[0] != "plan" {
        return Err("deploy requires subcommand 'plan'");
    }
    let mut deploy = DeployArgs::default();
    let mut saw_user = false;
    let mut saw_system = false;
    let mut index = 1usize;
    while index < args.len() {
        let arg = args[index].as_str();
        if let Some(value) = take_option_value(args, &mut index, arg, "--profile")? {
            deploy.profile = DeployProfile::parse(&value)?;
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--ops-port")? {
            deploy.ops_port = parse_ops_port(&value)?;
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--workspace-dir")? {
            if deploy.workspace_dir.is_some() {
                return Err("duplicate --workspace-dir");
            }
            deploy.workspace_dir = Some(PathBuf::from(value));
            continue;
        }
        if let Some(value) = take_option_value(args, &mut index, arg, "--label")? {
            if deploy.label.is_some() {
                return Err("duplicate --label");
            }
            if value.chars().any(char::is_control) || value.trim().is_empty() {
                return Err("invalid --label value");
            }
            deploy.label = Some(value);
            continue;
        }
        match arg {
            "--with-rag" => {
                deploy.with_rag = true;
                index += 1;
            }
            "--with-ops" => {
                deploy.with_ops = true;
                index += 1;
            }
            "--json" => {
                deploy.json = true;
                index += 1;
            }
            "--user" => {
                if saw_system {
                    return Err("conflicting --user and --system");
                }
                saw_user = true;
                deploy.scope = SystemdScope::User;
                index += 1;
            }
            "--system" => {
                if saw_user {
                    return Err("conflicting --user and --system");
                }
                saw_system = true;
                deploy.scope = SystemdScope::System;
                index += 1;
            }
            _ => return Err("unrecognized argument"),
        }
    }
    Ok(Command::Deploy { args: deploy })
}

fn parse_supervisor_slot(value: &str) -> Result<SupervisorSlot, &'static str> {
    match value {
        "a" => Ok(SupervisorSlot::A),
        "b" => Ok(SupervisorSlot::B),
        _ => Err("invalid --slot value (expected a or b)"),
    }
}

fn valid_supervisor_version(value: &str) -> bool {
    !value.is_empty()
        && value != "."
        && value != ".."
        && value.len() <= 32
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-'))
}

fn valid_supervisor_sha256(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|byte| byte.is_ascii_hexdigit())
}

fn parse_supervisor_u64(value: &str) -> Result<u64, &'static str> {
    value
        .parse::<u64>()
        .map_err(|_| "invalid numeric option value")
}

fn parse_supervisor_u32(value: &str) -> Result<u32, &'static str> {
    value
        .parse::<u32>()
        .map_err(|_| "invalid numeric option value")
}

fn parse_supervisor_args(args: &[String]) -> Result<Command, &'static str> {
    if args.is_empty() {
        return Err("supervisor requires a subcommand");
    }
    let subcommand = args[0].as_str();
    let rest = &args[1..];

    if subcommand == "status" {
        let mut state_dir: Option<PathBuf> = None;
        let mut json = false;
        let mut index = 0usize;
        while index < rest.len() {
            let arg = rest[index].as_str();
            if let Some(value) = take_option_value(rest, &mut index, arg, "--state-dir")? {
                if state_dir.is_some() {
                    return Err("duplicate --state-dir");
                }
                state_dir = Some(PathBuf::from(value));
                continue;
            }
            match arg {
                "--json" => {
                    json = true;
                    index += 1;
                }
                _ => return Err("unrecognized argument"),
            }
        }
        return Ok(Command::Supervisor {
            command: SupervisorCommand::Status { state_dir, json },
        });
    }

    if subcommand == "stage" {
        let mut bin: Option<PathBuf> = None;
        let mut version: Option<String> = None;
        let mut slot: Option<SupervisorSlot> = None;
        let mut state_dir: Option<PathBuf> = None;
        let mut json = false;
        let mut index = 0usize;
        while index < rest.len() {
            let arg = rest[index].as_str();
            if let Some(value) = take_option_value(rest, &mut index, arg, "--bin")? {
                if bin.is_some() {
                    return Err("duplicate --bin");
                }
                bin = Some(PathBuf::from(value));
                continue;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--version")? {
                if version.is_some() {
                    return Err("duplicate --version");
                }
                if !valid_supervisor_version(&value) {
                    return Err("invalid --version value");
                }
                version = Some(value);
                continue;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--slot")? {
                if slot.is_some() {
                    return Err("duplicate --slot");
                }
                slot = Some(parse_supervisor_slot(&value)?);
                continue;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--state-dir")? {
                if state_dir.is_some() {
                    return Err("duplicate --state-dir");
                }
                state_dir = Some(PathBuf::from(value));
                continue;
            }
            match arg {
                "--json" => {
                    json = true;
                    index += 1;
                }
                _ => return Err("unrecognized argument"),
            }
        }
        let bin = bin.ok_or("supervisor stage requires --bin")?;
        let version = version.ok_or("supervisor stage requires --version")?;
        return Ok(Command::Supervisor {
            command: SupervisorCommand::Stage {
                bin,
                version,
                slot,
                state_dir,
                json,
            },
        });
    }

    if subcommand == "promote" {
        let mut slot: Option<SupervisorSlot> = None;
        let mut sha256: Option<String> = None;
        let mut state_dir: Option<PathBuf> = None;
        let mut json = false;
        let mut index = 0usize;
        while index < rest.len() {
            let arg = rest[index].as_str();
            if let Some(value) = take_option_value(rest, &mut index, arg, "--slot")? {
                if slot.is_some() {
                    return Err("duplicate --slot");
                }
                slot = Some(parse_supervisor_slot(&value)?);
                continue;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--sha256")? {
                if sha256.is_some() {
                    return Err("duplicate --sha256");
                }
                if !valid_supervisor_sha256(&value) {
                    return Err("invalid --sha256 value");
                }
                sha256 = Some(value);
                continue;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--state-dir")? {
                if state_dir.is_some() {
                    return Err("duplicate --state-dir");
                }
                state_dir = Some(PathBuf::from(value));
                continue;
            }
            match arg {
                "--json" => {
                    json = true;
                    index += 1;
                }
                _ => return Err("unrecognized argument"),
            }
        }
        let slot = slot.ok_or("supervisor promote requires --slot")?;
        let sha256 = sha256.ok_or("supervisor promote requires --sha256")?;
        return Ok(Command::Supervisor {
            command: SupervisorCommand::Promote {
                slot,
                sha256,
                state_dir,
                json,
            },
        });
    }

    if subcommand == "rollback" {
        let mut reason: Option<String> = None;
        let mut state_dir: Option<PathBuf> = None;
        let mut json = false;
        let mut index = 0usize;
        while index < rest.len() {
            let arg = rest[index].as_str();
            if let Some(value) = take_option_value(rest, &mut index, arg, "--reason")? {
                if reason.is_some() {
                    return Err("duplicate --reason");
                }
                let trimmed = value.trim();
                if trimmed.is_empty()
                    || trimmed.chars().any(char::is_control)
                    || trimmed.chars().count() > 256
                {
                    return Err("invalid --reason value");
                }
                reason = Some(trimmed.to_string());
                continue;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--state-dir")? {
                if state_dir.is_some() {
                    return Err("duplicate --state-dir");
                }
                state_dir = Some(PathBuf::from(value));
                continue;
            }
            match arg {
                "--json" => {
                    json = true;
                    index += 1;
                }
                _ => return Err("unrecognized argument"),
            }
        }
        return Ok(Command::Supervisor {
            command: SupervisorCommand::Rollback {
                reason,
                state_dir,
                json,
            },
        });
    }

    if subcommand == "run" {
        let mut state_dir: Option<PathBuf> = None;
        let mut health_window_ms: Option<u64> = None;
        let mut max_crashes: Option<u32> = None;
        let mut restart_backoff_ms: Option<u64> = None;
        let mut child_args: Vec<String> = Vec::new();
        let mut index = 0usize;
        while index < rest.len() {
            let arg = rest[index].as_str();
            if arg == "--" {
                child_args.extend(rest[index + 1..].iter().cloned());
                break;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--state-dir")? {
                if state_dir.is_some() {
                    return Err("duplicate --state-dir");
                }
                state_dir = Some(PathBuf::from(value));
                continue;
            }
            if let Some(value) =
                take_option_value(rest, &mut index, arg, "--health-window-ms")?
            {
                if health_window_ms.is_some() {
                    return Err("duplicate --health-window-ms");
                }
                health_window_ms = Some(parse_supervisor_u64(&value)?);
                continue;
            }
            if let Some(value) = take_option_value(rest, &mut index, arg, "--max-crashes")? {
                if max_crashes.is_some() {
                    return Err("duplicate --max-crashes");
                }
                max_crashes = Some(parse_supervisor_u32(&value)?);
                continue;
            }
            if let Some(value) =
                take_option_value(rest, &mut index, arg, "--restart-backoff-ms")?
            {
                if restart_backoff_ms.is_some() {
                    return Err("duplicate --restart-backoff-ms");
                }
                restart_backoff_ms = Some(parse_supervisor_u64(&value)?);
                continue;
            }
            return Err("unrecognized argument");
        }
        return Ok(Command::Supervisor {
            command: SupervisorCommand::Run {
                state_dir,
                health_window_ms,
                max_crashes,
                restart_backoff_ms,
                child_args,
            },
        });
    }

    Err("unsupported supervisor subcommand")
}

fn parse_uds_bridge_args(args: &[String]) -> Result<Command, &'static str> {
    let mut uds: Option<PathBuf> = None;
    let mut listen: Option<SocketAddr> = None;
    let mut index = 0usize;
    while index < args.len() {
        match args[index].as_str() {
            "--uds" => {
                if uds.is_some() {
                    return Err("duplicate --uds");
                }
                if index + 1 >= args.len() {
                    return Err("--uds requires a path");
                }
                let value = &args[index + 1];
                if value.is_empty()
                    || value.starts_with("--")
                    || value.chars().any(|ch| ch.is_control())
                {
                    return Err("invalid --uds value");
                }
                uds = Some(PathBuf::from(value));
                index += 2;
            }
            "--listen" => {
                if listen.is_some() {
                    return Err("duplicate --listen");
                }
                if index + 1 >= args.len() {
                    return Err("--listen requires an address");
                }
                let value = &args[index + 1];
                let parsed = value
                    .parse::<SocketAddr>()
                    .map_err(|_| "invalid --listen address")?;
                if !parsed.ip().is_loopback() {
                    return Err("--listen address must be loopback");
                }
                listen = Some(parsed);
                index += 2;
            }
            _ => return Err("unrecognized __uds-http-bridge argument"),
        }
    }
    let uds = uds.ok_or("__uds-http-bridge requires --uds")?;
    let listen = listen.ok_or("__uds-http-bridge requires --listen")?;
    Ok(Command::UdsHttpBridge { uds, listen })
}

fn parse_uds_bridge_exec_args(args: &[String]) -> Result<Command, &'static str> {
    let mut uds: Option<PathBuf> = None;
    let mut listen: Option<SocketAddr> = None;
    let mut index = 0usize;
    while index < args.len() {
        match args[index].as_str() {
            "--uds" => {
                if uds.is_some() {
                    return Err("duplicate --uds");
                }
                if index + 1 >= args.len() {
                    return Err("--uds requires a path");
                }
                let value = &args[index + 1];
                if value.is_empty()
                    || value.starts_with("--")
                    || value.chars().any(|ch| ch.is_control())
                {
                    return Err("invalid --uds value");
                }
                uds = Some(PathBuf::from(value));
                index += 2;
            }
            "--listen" => {
                if listen.is_some() {
                    return Err("duplicate --listen");
                }
                if index + 1 >= args.len() {
                    return Err("--listen requires an address");
                }
                let value = &args[index + 1];
                let parsed = value
                    .parse::<SocketAddr>()
                    .map_err(|_| "invalid --listen address")?;
                if !parsed.ip().is_loopback() {
                    return Err("--listen address must be loopback");
                }
                if parsed.port() == 0 || parsed.port() == 1 {
                    return Err("--listen port must be an allocated loopback port (not 0 or 1)");
                }
                listen = Some(parsed);
                index += 2;
            }
            "--" => {
                let rest = &args[index + 1..];
                let Some(program) = rest.first() else {
                    return Err("__uds-http-bridge-exec requires a program after --");
                };
                if program.is_empty() || program.chars().any(|ch| ch.is_control()) {
                    return Err("invalid bridge exec program");
                }
                let uds = uds.ok_or("__uds-http-bridge-exec requires --uds")?;
                let listen = listen.ok_or("__uds-http-bridge-exec requires --listen")?;
                return Ok(Command::UdsHttpBridgeExec {
                    uds,
                    listen,
                    program: program.clone(),
                    args: rest[1..].to_vec(),
                });
            }
            _ => return Err("unrecognized __uds-http-bridge-exec argument"),
        }
    }
    Err("__uds-http-bridge-exec requires -- <program> [args...]")
}

#[cfg(feature = "llm-proxy")]
fn parse_hidden_broker_args(args: &[String]) -> Result<PathBuf, &'static str> {
    let mut broker: Option<PathBuf> = None;
    let mut index = 0usize;
    while index < args.len() {
        match args[index].as_str() {
            "--broker" => {
                if broker.is_some() {
                    return Err("duplicate --broker");
                }
                if index + 1 >= args.len() {
                    return Err("--broker requires a path");
                }
                let value = &args[index + 1];
                if value.is_empty()
                    || value.starts_with("--")
                    || value.chars().any(|ch| ch.is_control())
                {
                    return Err("invalid --broker value");
                }
                broker = Some(PathBuf::from(value));
                index += 2;
            }
            _ => return Err("unrecognized hidden broker argument"),
        }
    }
    broker.ok_or("--broker requires a path")
}

fn parse_args(args: &[String]) -> Result<Command, &'static str> {
    if args.is_empty() {
        return Ok(Command::Help);
    }
    if args[0] == "__uds-http-bridge" {
        return parse_uds_bridge_args(&args[1..]);
    }
    if args[0] == "__uds-http-bridge-exec" {
        return parse_uds_bridge_exec_args(&args[1..]);
    }
    #[cfg(feature = "agent-sandbox")]
    if args[0] == "__abel-agent" {
        return match args {
            [_, prompt] => Ok(Command::AbelAgent { prompt: prompt.clone() }),
            _ => Err("__abel-agent requires a prompt"),
        };
    }
    #[cfg(feature = "llm-proxy")]
    {
        if args[0] == "__hook-gate" {
            return Ok(Command::HookGate {
                broker: parse_hidden_broker_args(&args[1..])?,
            });
        }
        if args[0] == "__mcp-broker-stdio" {
            return Ok(Command::McpBrokerStdio {
                broker: parse_hidden_broker_args(&args[1..])?,
            });
        }
    }
    if args[0] == "supervisor" {
        if args[1..]
            .iter()
            .take_while(|arg| arg.as_str() != "--")
            .any(|arg| arg == "-h" || arg == "--help")
        {
            return Ok(Command::Help);
        }
        return parse_supervisor_args(&args[1..]);
    }
    if args.iter().any(|arg| arg == "-h" || arg == "--help") {
        return Ok(Command::Help);
    }
    if args[0] == "up" {
        return parse_up_args(&args[1..]);
    }
    if args[0] == "service" {
        return parse_service_args(&args[1..]);
    }
    if args[0] == "deploy" {
        return parse_deploy_args(&args[1..]);
    }

    let mut version = false;
    let mut doctor = false;
    let mut json = false;
    let mut uninstall = false;
    let mut dry_run = false;
    let mut purge_config = false;
    let mut pair = false;
    let mut peers = false;
    let mut revoke = false;
    let mut revoke_all = false;
    let mut revoke_peer: Option<String> = None;
    let mut ttl: Option<u64> = None;
    let mut reserved: Option<&'static str> = None;

    let mut index = 0usize;
    while index < args.len() {
        let arg = args[index].as_str();
        match arg {
            "--version" | "-V" => version = true,
            "--doctor" => doctor = true,
            "--json" => json = true,
            "--uninstall" => uninstall = true,
            "--dry-run" => dry_run = true,
            "--purge-config" => purge_config = true,
            "--pair" => pair = true,
            "--peers" => peers = true,
            "--all" => revoke_all = true,
            "run" => {
                if reserved.is_some() {
                    return Err("multiple reserved commands");
                }
                reserved = Some("run");
            }
            "tunnel" => {
                if reserved.is_some() {
                    return Err("multiple reserved commands");
                }
                reserved = Some("tunnel");
            }
            "--revoke" => {
                if revoke {
                    return Err("duplicate --revoke");
                }
                revoke = true;
                if index + 1 >= args.len() {
                    return Err("--revoke requires a peer id or --all");
                }
                let next = args[index + 1].as_str();
                if next == "--all" {
                    revoke_all = true;
                    index += 2;
                    continue;
                }
                if next.starts_with("--") || !valid_revoke_target(next) {
                    return Err("invalid --revoke value");
                }
                revoke_peer = Some(next.to_string());
                index += 2;
                continue;
            }
            other if other.starts_with("--revoke=") => {
                if revoke {
                    return Err("duplicate --revoke");
                }
                revoke = true;
                let value = &other["--revoke=".len()..];
                if value == "--all" {
                    revoke_all = true;
                } else if valid_revoke_target(value) {
                    revoke_peer = Some(value.to_string());
                } else {
                    return Err("invalid --revoke value");
                }
            }
            "--ttl" => {
                if ttl.is_some() {
                    return Err("duplicate --ttl");
                }
                if index + 1 >= args.len() {
                    return Err("--ttl requires a value");
                }
                let next = args[index + 1].as_str();
                if next.starts_with("--") {
                    return Err("--ttl requires a value");
                }
                ttl = Some(parse_ttl(next)?);
                index += 2;
                continue;
            }
            other if other.starts_with("--ttl=") => {
                if ttl.is_some() {
                    return Err("duplicate --ttl");
                }
                ttl = Some(parse_ttl(&other["--ttl=".len()..])?);
            }
            // Never echo the raw argument: it may contain a mistyped token/key.
            _ => return Err("unrecognized argument"),
        }
        index += 1;
    }

    if (revoke_all || revoke_peer.is_some()) && !revoke {
        return Err("invalid option for command");
    }
    if revoke_all && revoke_peer.is_some() {
        return Err("conflicting --revoke targets");
    }
    if ttl.is_some() && !pair {
        return Err("--ttl is only supported with --pair");
    }

    let mut selected = 0usize;
    for chosen in [
        version,
        doctor,
        uninstall,
        pair,
        peers,
        revoke,
        reserved.is_some(),
    ] {
        if chosen {
            selected += 1;
        }
    }
    if selected != 1 {
        return Err("exactly one command must be selected");
    }

    if version {
        if json || dry_run || purge_config {
            return Err("invalid option for --version");
        }
        return Ok(Command::Version);
    }
    if doctor {
        if dry_run || purge_config {
            return Err("invalid option for --doctor");
        }
        return Ok(Command::Doctor { json });
    }
    if uninstall {
        if json {
            return Err("--json is not supported with --uninstall");
        }
        return Ok(Command::Uninstall {
            dry_run,
            purge_config,
        });
    }
    if pair {
        if dry_run || purge_config {
            return Err("invalid option for --pair");
        }
        return Ok(Command::Pair {
            ttl: ttl.unwrap_or(DEFAULT_PAIR_TTL_SECS),
            json,
        });
    }
    if peers {
        if dry_run || purge_config {
            return Err("invalid option for --peers");
        }
        return Ok(Command::Peers { json });
    }
    if revoke {
        if dry_run || purge_config {
            return Err("invalid option for --revoke");
        }
        let target = if revoke_all {
            RevokeTarget::All
        } else {
            match revoke_peer {
                Some(peer_id) => RevokeTarget::PeerId(peer_id),
                None => return Err("--revoke requires a peer id or --all"),
            }
        };
        return Ok(Command::Revoke { target, json });
    }
    if json || dry_run || purge_config {
        return Err("invalid option for reserved command");
    }
    match reserved {
        Some("run") => Ok(Command::Run),
        Some("tunnel") => Ok(Command::Tunnel),
        _ => Err("exactly one command must be selected"),
    }
}

fn doctor_exit_code(ok: bool) -> u8 {
    if ok {
        EXIT_OK
    } else {
        EXIT_DOCTOR_FAILED
    }
}

#[cfg(feature = "iroh-transport")]
fn current_config_dir() -> Result<std::path::PathBuf, String> {
    uninstall::Layout::from_process_env()
        .map(|layout| layout.config_dir)
        .map_err(|_| "failed to resolve user config directory".to_string())
}

#[cfg(feature = "iroh-transport")]
fn block_on<F>(future: F) -> Result<(), String>
where
    F: std::future::Future<Output = Result<(), String>>,
{
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(|_| "failed to start async runtime".to_string())?;
    runtime.block_on(future)
}

#[cfg(feature = "iroh-transport")]
fn execute_pair(ttl: u64, json: bool) -> u8 {
    let config_dir = match current_config_dir() {
        Ok(dir) => dir,
        Err(message) => {
            eprintln!("{}: {}", ERR_PAIRING_FAILED, message);
            return EXIT_PAIRING_FAILED;
        }
    };
    match block_on(crate::transport::pair_session(config_dir, ttl, json)) {
        Ok(()) => EXIT_OK,
        Err(message) => {
            eprintln!("{}: {}", ERR_PAIRING_FAILED, message);
            EXIT_PAIRING_FAILED
        }
    }
}

#[cfg(not(feature = "iroh-transport"))]
fn execute_pair(_ttl: u64, _json: bool) -> u8 {
    eprintln!(
        "{}: pairing requires a build with the iroh-transport feature",
        ERR_NOT_IMPLEMENTED
    );
    EXIT_NOT_IMPLEMENTED
}

#[cfg(feature = "iroh-transport")]
fn execute_peers(json: bool) -> u8 {
    let config_dir = match current_config_dir() {
        Ok(dir) => dir,
        Err(message) => {
            eprintln!("{}: {}", ERR_PEERS_FAILED, message);
            return EXIT_PEERS_FAILED;
        }
    };
    let peers = match crate::peers::load(&config_dir) {
        Ok(peers) => peers,
        Err(message) => {
            eprintln!("{}: {}", ERR_PEERS_FAILED, message);
            return EXIT_PEERS_FAILED;
        }
    };
    let views = crate::peers::views(&peers);
    if json {
        match serde_json::to_string_pretty(&views) {
            Ok(rendered) => println!("{rendered}"),
            Err(_) => {
                eprintln!("{}: failed to render peer list", ERR_PEERS_FAILED);
                return EXIT_PEERS_FAILED;
            }
        }
    } else if views.is_empty() {
        println!("no authorized peers");
    } else {
        for view in views {
            println!(
                "short_id: {}  node_id: {}  label: {}  paired_at: {}  status: {}",
                view.short_id,
                view.client_node_id,
                view.device_label,
                view.paired_at,
                view.status
            );
        }
    }
    EXIT_OK
}

#[cfg(not(feature = "iroh-transport"))]
fn execute_peers(_json: bool) -> u8 {
    eprintln!(
        "{}: peer listing requires a build with the iroh-transport feature",
        ERR_NOT_IMPLEMENTED
    );
    EXIT_NOT_IMPLEMENTED
}

#[cfg(feature = "iroh-transport")]
fn execute_revoke(target: RevokeTarget, json: bool) -> u8 {
    let config_dir = match current_config_dir() {
        Ok(dir) => dir,
        Err(message) => {
            eprintln!("{}: {}", ERR_PEERS_FAILED, message);
            return EXIT_PEERS_FAILED;
        }
    };
    let selector = match &target {
        RevokeTarget::All => crate::peers::RevokeSelector::All,
        RevokeTarget::PeerId(peer_id) => crate::peers::RevokeSelector::One(peer_id),
    };
    match crate::peers::revoke(&config_dir, selector) {
        Ok(outcome) => {
            if json {
                let value = serde_json::json!({
                    "revoked_all": outcome.all,
                    "changed": outcome.changed,
                    "matched": outcome.matched,
                });
                match serde_json::to_string_pretty(&value) {
                    Ok(rendered) => println!("{rendered}"),
                    Err(_) => {
                        eprintln!("{}: failed to render revoke result", ERR_PEERS_FAILED);
                        return EXIT_PEERS_FAILED;
                    }
                }
            } else if outcome.all {
                println!("revoke --all: changed={}", outcome.changed);
            } else {
                println!(
                    "revoke: changed={} matched={}",
                    outcome.changed,
                    outcome.matched.join(",")
                );
            }
            EXIT_OK
        }
        Err(message) => {
            eprintln!("{}: {}", ERR_PEERS_FAILED, message);
            EXIT_PEERS_FAILED
        }
    }
}

#[cfg(not(feature = "iroh-transport"))]
fn execute_revoke(_target: RevokeTarget, _json: bool) -> u8 {
    eprintln!(
        "{}: peer revocation requires a build with the iroh-transport feature",
        ERR_NOT_IMPLEMENTED
    );
    EXIT_NOT_IMPLEMENTED
}

#[cfg(feature = "iroh-transport")]
fn execute_up(options: UpArgs) -> u8 {
    let up_options = crate::up::UpOptions {
        state_dir: options.state_dir,
        workspace_dir: options.workspace_dir,
        allow_dirs: options.allow_dirs,
        label: options.label,
        pair: options.pair,
        no_qr: options.no_qr,
        daemon: options.daemon,
        advertise_addrs: options.advertise_addrs,
        ttl_secs: options.ttl_secs,
    };
    match block_on(crate::up::run_up(up_options)) {
        Ok(()) => EXIT_OK,
        Err(message) => {
            eprintln!("{}: {}", ERR_TRANSPORT_FAILED, message);
            EXIT_TRANSPORT_FAILED
        }
    }
}

#[cfg(not(feature = "iroh-transport"))]
fn execute_up(_options: UpArgs) -> u8 {
    eprintln!(
        "{}: up requires a build with the iroh-transport feature",
        ERR_NOT_IMPLEMENTED
    );
    EXIT_NOT_IMPLEMENTED
}

fn absolute_service_path(path: &Path) -> Result<PathBuf, String> {
    if path.is_absolute() {
        Ok(path.to_path_buf())
    } else {
        let cwd = env::current_dir().map_err(|_| "failed to resolve current directory".to_string())?;
        Ok(cwd.join(path))
    }
}

fn execute_service(args: ServiceArgs) -> u8 {
    let binary = match args.binary {
        Some(path) => match absolute_service_path(&path) {
            Ok(path) => path,
            Err(message) => {
                eprintln!("{}: {}", ERR_SERVICE_FAILED, message);
                return EXIT_SERVICE_FAILED;
            }
        },
        None => match env::current_exe() {
            Ok(path) => path,
            Err(_) => {
                eprintln!("{}: failed to resolve current executable path", ERR_SERVICE_FAILED);
                return EXIT_SERVICE_FAILED;
            }
        },
    };
    let state_dir = match args.state_dir {
        Some(path) => match absolute_service_path(&path) {
            Ok(path) => Some(path.to_string_lossy().into_owned()),
            Err(message) => {
                eprintln!("{}: {}", ERR_SERVICE_FAILED, message);
                return EXIT_SERVICE_FAILED;
            }
        },
        None => None,
    };
    let workspace_dir = match args.workspace_dir {
        Some(path) => match absolute_service_path(&path) {
            Ok(path) => Some(path.to_string_lossy().into_owned()),
            Err(message) => {
                eprintln!("{}: {}", ERR_SERVICE_FAILED, message);
                return EXIT_SERVICE_FAILED;
            }
        },
        None => None,
    };
    let mut allow_dirs = Vec::new();
    for dir in args.allow_dirs {
        match absolute_service_path(&dir) {
            Ok(path) => allow_dirs.push(path.to_string_lossy().into_owned()),
            Err(message) => {
                eprintln!("{}: {}", ERR_SERVICE_FAILED, message);
                return EXIT_SERVICE_FAILED;
            }
        }
    }
    let spec = SystemdUnitSpec {
        scope: args.scope,
        binary: binary.to_string_lossy().into_owned(),
        state_dir,
        workspace_dir,
        allow_dirs,
        label: args.label,
        wants_mars_ops: args.with_ops,
    };
    let unit = match render_systemd_unit(&spec) {
        Ok(unit) => unit,
        Err(message) => {
            eprintln!("{}: {}", ERR_SERVICE_FAILED, message);
            return EXIT_SERVICE_FAILED;
        }
    };
    let rendered_path = match args.output {
        Some(output) => {
            let output = match absolute_service_path(&output) {
                Ok(path) => path,
                Err(message) => {
                    eprintln!("{}: {}", ERR_SERVICE_FAILED, message);
                    return EXIT_SERVICE_FAILED;
                }
            };
            if let Some(parent) = output.parent() {
                if !parent.as_os_str().is_empty() {
                    if let Err(_) = std::fs::create_dir_all(parent) {
                        eprintln!("{}: failed to create output directory", ERR_SERVICE_FAILED);
                        return EXIT_SERVICE_FAILED;
                    }
                }
            }
            if std::fs::write(&output, unit.as_bytes()).is_err() {
                eprintln!("{}: failed to write systemd unit", ERR_SERVICE_FAILED);
                return EXIT_SERVICE_FAILED;
            }
            println!("已生成 systemd unit：{}", output.display());
            Some(output.to_string_lossy().into_owned())
        }
        None => {
            print!("{unit}");
            None
        }
    };
    eprint!("{}", deployment_guidance(args.scope, rendered_path.as_deref()));
    EXIT_OK
}

#[cfg(feature = "iroh-transport")]
fn execute_daemon(tunnel: bool) -> u8 {
    let _ = tunnel;
    match block_on(crate::transport::run_daemon()) {
        Ok(()) => EXIT_OK,
        Err(message) => {
            eprintln!("{}: {}", ERR_TRANSPORT_FAILED, message);
            EXIT_TRANSPORT_FAILED
        }
    }
}

#[cfg(not(feature = "iroh-transport"))]
fn execute_daemon(tunnel: bool) -> u8 {
    if tunnel {
        eprintln!(
            "{}: tunnel entry is reserved for the iroh-transport milestone",
            ERR_NOT_IMPLEMENTED
        );
    } else {
        eprintln!(
            "{}: run entry is reserved for the iroh-transport milestone",
            ERR_NOT_IMPLEMENTED
        );
    }
    EXIT_NOT_IMPLEMENTED
}

#[cfg(all(feature = "llm-proxy", unix))]
fn execute_uds_http_bridge(uds: PathBuf, listen: SocketAddr) -> u8 {
    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime,
        Err(_) => {
            eprintln!(
                "{}: failed to start UDS bridge runtime",
                ERR_TRANSPORT_FAILED
            );
            return EXIT_TRANSPORT_FAILED;
        }
    };
    let result = runtime.block_on(async move {
        tokio::select! {
            outcome = crate::proxy::uds_bridge::run_uds_http_bridge(&uds, listen) => outcome,
            _ = tokio::signal::ctrl_c() => Ok(()),
        }
    });
    match result {
        Ok(()) => EXIT_OK,
        Err(_) => {
            eprintln!(
                "{}: UDS HTTP bridge failed",
                ERR_TRANSPORT_FAILED
            );
            EXIT_TRANSPORT_FAILED
        }
    }
}

#[cfg(not(all(feature = "llm-proxy", unix)))]
fn execute_uds_http_bridge(_uds: PathBuf, _listen: SocketAddr) -> u8 {
    eprintln!(
        "{}: __uds-http-bridge requires a build with llm-proxy",
        ERR_NOT_IMPLEMENTED
    );
    EXIT_NOT_IMPLEMENTED
}

#[cfg(all(feature = "llm-proxy", unix))]
fn execute_uds_http_bridge_exec(
    uds: PathBuf,
    listen: SocketAddr,
    program: String,
    args: Vec<String>,
) -> u8 {
    let runtime = match tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime,
        Err(_) => {
            eprintln!(
                "{}: failed to start UDS bridge runtime",
                ERR_TRANSPORT_FAILED
            );
            return EXIT_TRANSPORT_FAILED;
        }
    };
    let program = std::ffi::OsString::from(program);
    let child_args: Vec<std::ffi::OsString> = args.into_iter().map(std::ffi::OsString::from).collect();
    let result = runtime.block_on(async move {
        tokio::select! {
            outcome = crate::proxy::uds_bridge::run_uds_http_bridge_exec(
                &uds,
                listen,
                &program,
                &child_args,
            ) => outcome,
            _ = tokio::signal::ctrl_c() => Ok(130),
        }
    });
    match result {
        Ok(code) => u8::try_from(code).unwrap_or(EXIT_TRANSPORT_FAILED),
        Err(error) => {
            eprintln!(
                "{}: UDS HTTP bridge exec failed: {error}",
                ERR_TRANSPORT_FAILED
            );
            EXIT_TRANSPORT_FAILED
        }
    }
}

#[cfg(not(all(feature = "llm-proxy", unix)))]
fn execute_uds_http_bridge_exec(
    _uds: PathBuf,
    _listen: SocketAddr,
    _program: String,
    _args: Vec<String>,
) -> u8 {
    eprintln!(
        "{}: __uds-http-bridge-exec requires a build with llm-proxy",
        ERR_NOT_IMPLEMENTED
    );
    EXIT_NOT_IMPLEMENTED
}

#[cfg(feature = "iroh-transport")]
fn supervisor_base_dir(state_dir: Option<&Path>) -> Result<PathBuf, String> {
    match state_dir {
        Some(path) => Ok(path.to_path_buf()),
        None => crate::supervisor::resolve_state_dir(None).map_err(|error| error.to_string()),
    }
}

#[cfg(feature = "iroh-transport")]
fn supervisor_read_base_dir(state_dir: Option<&Path>) -> Result<PathBuf, String> {
    match state_dir {
        Some(path) => Ok(path.to_path_buf()),
        None => crate::uninstall::Layout::from_process_env()
            .map(|layout| layout.config_dir)
            .map_err(|_| "failed to resolve user config directory".to_string()),
    }
}

#[cfg(feature = "iroh-transport")]
fn convert_supervisor_slot(slot: SupervisorSlot) -> crate::supervisor::Slot {
    match slot {
        SupervisorSlot::A => crate::supervisor::Slot::A,
        SupervisorSlot::B => crate::supervisor::Slot::B,
    }
}

#[cfg(feature = "iroh-transport")]
fn supervisor_slot_label(slot: Option<crate::supervisor::Slot>) -> &'static str {
    match slot {
        Some(slot) => slot.as_str(),
        None => "none",
    }
}

#[cfg(feature = "iroh-transport")]
fn print_supervisor_status(
    status: &crate::supervisor::SupervisorStatus,
    json: bool,
) -> Result<(), String> {
    if json {
        let rendered = serde_json::to_string_pretty(status)
            .map_err(|_| "failed to render supervisor status".to_string())?;
        println!("{rendered}");
        return Ok(());
    }
    println!(
        "active_slot: {}",
        supervisor_slot_label(status.active_slot)
    );
    println!(
        "standby_slot: {}",
        supervisor_slot_label(status.standby_slot)
    );
    println!("pending_trial: {}", status.pending_trial);
    println!("consecutive_failures: {}", status.consecutive_failures);
    println!(
        "last_rollback_reason: {}",
        status.last_rollback_reason.as_deref().unwrap_or("-")
    );
    println!("integrity_ok: {}", status.integrity_ok);
    for (label, slot_status) in [
        ("a", status.slots.a.as_ref()),
        ("b", status.slots.b.as_ref()),
    ] {
        match slot_status {
            Some(slot_status) => println!(
                "slot {label}: version={} sha256={} integrity_ok={}",
                slot_status.version, slot_status.sha256_prefix, slot_status.integrity_ok
            ),
            None => println!("slot {label}: none"),
        }
    }
    Ok(())
}

#[cfg(feature = "iroh-transport")]
type SupervisorSignalFuture = std::pin::Pin<Box<dyn std::future::Future<Output = ()> + Send>>;

#[cfg(all(feature = "iroh-transport", unix))]
fn register_supervisor_sigterm(
    result: std::io::Result<tokio::signal::unix::Signal>,
) -> Option<tokio::signal::unix::Signal> {
    result.ok()
}

#[cfg(all(feature = "iroh-transport", unix))]
async fn wait_optional_sigterm(sigterm: &mut Option<tokio::signal::unix::Signal>) {
    match sigterm {
        Some(signal) => {
            let _ = signal.recv().await;
        }
        None => std::future::pending::<()>().await,
    }
}

#[cfg(all(feature = "iroh-transport", unix))]
async fn wait_for_supervisor_stop_unix<C>(
    stop_flag: &AtomicBool,
    done_flag: &AtomicBool,
    mut sigterm: Option<tokio::signal::unix::Signal>,
    mut ctrl_c: C,
) where
    C: FnMut() -> SupervisorSignalFuture,
{
    loop {
        tokio::select! {
            _ = ctrl_c() => {
                stop_flag.store(true, Ordering::SeqCst);
                return;
            }
            _ = wait_optional_sigterm(&mut sigterm) => {
                stop_flag.store(true, Ordering::SeqCst);
                return;
            }
            _ = tokio::time::sleep(std::time::Duration::from_millis(100)) => {
                if done_flag.load(Ordering::SeqCst) {
                    return;
                }
            }
        }
    }
}

#[cfg(feature = "iroh-transport")]
fn spawn_supervisor_signal_thread(
    stop_flag: Arc<AtomicBool>,
    done_flag: Arc<AtomicBool>,
) {
    let _ = std::thread::Builder::new()
        .name("abel-supervisor-signals".to_string())
        .spawn(move || {
            let runtime = match tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
            {
                Ok(runtime) => runtime,
                Err(_) => return,
            };
            runtime.block_on(async move {
                #[cfg(unix)]
                {
                    use tokio::signal::unix::{signal, SignalKind};
                    let sigterm = register_supervisor_sigterm(signal(SignalKind::terminate()));
                    wait_for_supervisor_stop_unix(
                        &stop_flag,
                        &done_flag,
                        sigterm,
                        || {
                            Box::pin(async {
                                let _ = tokio::signal::ctrl_c().await;
                            })
                        },
                    )
                    .await;
                }
                #[cfg(not(unix))]
                {
                    loop {
                        tokio::select! {
                            _ = tokio::signal::ctrl_c() => {
                                stop_flag.store(true, Ordering::SeqCst);
                                return;
                            }
                            _ = tokio::time::sleep(std::time::Duration::from_millis(100)) => {
                                if done_flag.load(Ordering::SeqCst) {
                                    return;
                                }
                            }
                        }
                    }
                }
            });
        });
}

#[cfg(feature = "iroh-transport")]
fn execute_supervisor_inner(command: SupervisorCommand) -> Result<(), String> {
    match command {
        SupervisorCommand::Status { state_dir, json } => {
            let base = supervisor_read_base_dir(state_dir.as_deref())?;
            let status = crate::supervisor::status(&base).map_err(|error| error.to_string())?;
            print_supervisor_status(&status, json)
        }
        SupervisorCommand::Stage {
            bin,
            version,
            slot,
            state_dir,
            json,
        } => {
            let base = supervisor_base_dir(state_dir.as_deref())?;
            let slot = slot.map(convert_supervisor_slot);
            let result = crate::supervisor::stage(&base, &bin, &version, slot)
                .map_err(|error| error.to_string())?;
            if json {
                let rendered = serde_json::to_string_pretty(&result)
                    .map_err(|_| "failed to render stage result".to_string())?;
                println!("{rendered}");
            } else {
                println!(
                    "staged slot={} version={} sha256={} active_slot={}",
                    result.slot.as_str(),
                    result.version,
                    result.sha256,
                    supervisor_slot_label(result.active_slot)
                );
            }
            Ok(())
        }
        SupervisorCommand::Promote {
            slot,
            sha256,
            state_dir,
            json,
        } => {
            let base = supervisor_base_dir(state_dir.as_deref())?;
            let status = crate::supervisor::promote(&base, convert_supervisor_slot(slot), &sha256)
                .map_err(|error| error.to_string())?;
            print_supervisor_status(&status, json)
        }
        SupervisorCommand::Rollback {
            reason,
            state_dir,
            json,
        } => {
            let base = supervisor_base_dir(state_dir.as_deref())?;
            let status = crate::supervisor::rollback(&base, reason.as_deref())
                .map_err(|error| error.to_string())?;
            print_supervisor_status(&status, json)
        }
        SupervisorCommand::Run {
            state_dir,
            health_window_ms,
            max_crashes,
            restart_backoff_ms,
            child_args,
        } => {
            let base = supervisor_base_dir(state_dir.as_deref())?;
            let defaults = crate::supervisor::RunConfig::default();
            let config = crate::supervisor::RunConfig {
                health_window_ms: health_window_ms.unwrap_or(defaults.health_window_ms),
                max_crashes: max_crashes.unwrap_or(defaults.max_crashes),
                restart_backoff_ms: restart_backoff_ms.unwrap_or(defaults.restart_backoff_ms),
                term_grace_ms: defaults.term_grace_ms,
                child_args,
            };
            let stop_flag = Arc::new(AtomicBool::new(false));
            let done_flag = Arc::new(AtomicBool::new(false));
            spawn_supervisor_signal_thread(stop_flag.clone(), done_flag.clone());
            let result = crate::supervisor::run_with_stop_flag(&base, config, stop_flag);
            done_flag.store(true, Ordering::SeqCst);
            result.map_err(|error| error.to_string())
        }
    }
}

#[cfg(feature = "iroh-transport")]
fn execute_supervisor(command: SupervisorCommand) -> u8 {
    match execute_supervisor_inner(command) {
        Ok(()) => EXIT_OK,
        Err(message) => {
            eprintln!("{}: {}", ERR_SUPERVISOR_FAILED, message);
            EXIT_SUPERVISOR_FAILED
        }
    }
}

#[cfg(not(feature = "iroh-transport"))]
fn execute_supervisor(_command: SupervisorCommand) -> u8 {
    eprintln!(
        "{}: supervisor requires a build with the iroh-transport feature",
        ERR_NOT_IMPLEMENTED
    );
    EXIT_NOT_IMPLEMENTED
}

fn execute_deploy(args: DeployArgs) -> u8 {
    let workspace_dir = match args.workspace_dir {
        Some(path) => match absolute_service_path(&path) {
            Ok(abs) => Some(abs.to_string_lossy().into_owned()),
            Err(message) => {
                eprintln!("{}: {}", ERR_CLI_USAGE, message);
                return EXIT_CLI_USAGE;
            }
        },
        None => None,
    };
    let spec = DeployPlanSpec {
        profile: args.profile,
        with_rag: args.with_rag,
        with_ops: args.with_ops,
        ops_port: args.ops_port,
        scope: args.scope,
        workspace_dir,
        label: args.label,
    };
    match render_deploy_plan(&spec, args.json) {
        Ok(rendered) => {
            print!("{rendered}");
            EXIT_OK
        }
        Err(message) => {
            eprintln!("{}: {}", ERR_CLI_USAGE, message);
            EXIT_CLI_USAGE
        }
    }
}

pub(crate) fn execute(command: Command) -> u8 {
    match command {
        Command::Help => {
            print!("{}", help_text());
            EXIT_OK
        }
        Command::Version => {
            let transport = if cfg!(feature = "iroh-transport") {
                "enabled"
            } else {
                "disabled"
            };
            println!(
                "abel-hostd {} (iroh-transport: {}; {}/{})",
                crate::version(),
                transport,
                env::consts::OS,
                env::consts::ARCH
            );
            EXIT_OK
        }
        Command::Doctor { json } => {
            let report = doctor::collect();
            if json {
                println!("{}", report.to_json());
            } else {
                print!("{}", report.to_text());
            }
            let exit_code = doctor_exit_code(report.ok);
            if exit_code != EXIT_OK {
                eprintln!(
                    "{}: one or more required doctor checks failed",
                    ERR_DOCTOR_FAILED
                );
            }
            exit_code
        }
        Command::Uninstall {
            dry_run,
            purge_config,
        } => match uninstall::run(dry_run, purge_config) {
            Ok(report) => {
                println!("{}", report.to_json());
                EXIT_OK
            }
            Err(message) => {
                eprintln!("{}: {}", ERR_UNINSTALL_FAILED, message);
                EXIT_UNINSTALL_FAILED
            }
        },
        Command::Pair { ttl, json } => execute_pair(ttl, json),
        Command::Peers { json } => execute_peers(json),
        Command::Revoke { target, json } => execute_revoke(target, json),
        Command::Up { options } => execute_up(options),
        Command::Service { args } => execute_service(args),
        Command::Deploy { args } => execute_deploy(args),
        Command::Supervisor { command } => execute_supervisor(command),
        Command::Run => execute_daemon(false),
        Command::Tunnel => execute_daemon(true),
        Command::UdsHttpBridge { uds, listen } => execute_uds_http_bridge(uds, listen),
        Command::UdsHttpBridgeExec {
            uds,
            listen,
            program,
            args,
        } => execute_uds_http_bridge_exec(uds, listen, program, args),
        #[cfg(feature = "agent-sandbox")]
        Command::AbelAgent { prompt } => crate::native_agent::run(&prompt),
        #[cfg(feature = "llm-proxy")]
        Command::HookGate { broker } => crate::broker::mcp_broker::run_hook_gate(&broker),
        #[cfg(feature = "llm-proxy")]
        Command::McpBrokerStdio { broker } => {
            crate::broker::mcp_broker::run_mcp_broker_stdio(&broker)
        }
    }
}

pub fn main_entry() -> ExitCode {
    let args: Vec<String> = env::args_os()
        .skip(1)
        .map(|arg| arg.to_string_lossy().into_owned())
        .collect();
    let command = match parse_args(&args) {
        Ok(command) => command,
        Err(message) => {
            eprintln!("{}: {}", ERR_CLI_USAGE, message);
            return ExitCode::from(EXIT_CLI_USAGE);
        }
    };
    ExitCode::from(execute(command))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(values: &[&str]) -> Vec<String> {
        values.iter().map(|value| value.to_string()).collect()
    }

    #[test]
    fn parses_supported_commands() {
        assert_eq!(parse_args(&[]), Ok(Command::Help));
        assert_eq!(parse_args(&args(&["--help"])), Ok(Command::Help));
        assert_eq!(parse_args(&args(&["--version"])), Ok(Command::Version));
        assert_eq!(
            parse_args(&args(&["--doctor"])),
            Ok(Command::Doctor { json: false })
        );
        assert_eq!(
            parse_args(&args(&["--doctor", "--json"])),
            Ok(Command::Doctor { json: true })
        );
        assert_eq!(
            parse_args(&args(&["--json", "--doctor"])),
            Ok(Command::Doctor { json: true })
        );
        assert_eq!(
            parse_args(&args(&["--uninstall"])),
            Ok(Command::Uninstall {
                dry_run: false,
                purge_config: false
            })
        );
        assert_eq!(
            parse_args(&args(&["--uninstall", "--dry-run", "--purge-config"])),
            Ok(Command::Uninstall {
                dry_run: true,
                purge_config: true
            })
        );
        assert_eq!(
            parse_args(&args(&["--pair"])),
            Ok(Command::Pair {
                ttl: DEFAULT_PAIR_TTL_SECS,
                json: false
            })
        );
        assert_eq!(
            parse_args(&args(&["--pair", "--ttl", "45", "--json"])),
            Ok(Command::Pair {
                ttl: 45,
                json: true
            })
        );
        assert_eq!(
            parse_args(&args(&["--pair", "--ttl=300"])),
            Ok(Command::Pair {
                ttl: 300,
                json: false
            })
        );
        assert_eq!(
            parse_args(&args(&["--peers"])),
            Ok(Command::Peers { json: false })
        );
        assert_eq!(
            parse_args(&args(&["--peers", "--json"])),
            Ok(Command::Peers { json: true })
        );
        let peer_id = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        assert_eq!(
            parse_args(&args(&["--revoke", peer_id, "--json"])),
            Ok(Command::Revoke {
                target: RevokeTarget::PeerId(peer_id.to_string()),
                json: true
            })
        );
        assert_eq!(
            parse_args(&args(&["--revoke", "--all"])),
            Ok(Command::Revoke {
                target: RevokeTarget::All,
                json: false
            })
        );
        assert_eq!(
            parse_args(&args(&["--revoke=01234567"])),
            Ok(Command::Revoke {
                target: RevokeTarget::PeerId("01234567".to_string()),
                json: false
            })
        );
        assert_eq!(parse_args(&args(&["run"])), Ok(Command::Run));
        assert_eq!(parse_args(&args(&["tunnel"])), Ok(Command::Tunnel));
    }

    #[test]
    fn rejects_conflicting_options() {
        assert!(parse_args(&args(&["--doctor", "--uninstall"])).is_err());
        assert!(parse_args(&args(&["--version", "--json"])).is_err());
        assert!(parse_args(&args(&["--doctor", "--dry-run"])).is_err());
        assert!(parse_args(&args(&["--uninstall", "--json"])).is_err());
        assert!(parse_args(&args(&["run", "--json"])).is_err());
        assert!(parse_args(&args(&["run", "tunnel"])).is_err());
        assert!(parse_args(&args(&["--pair", "--uninstall"])).is_err());
        assert!(parse_args(&args(&["--peers", "--ttl", "10"])).is_err());
        assert!(parse_args(&args(&["--ttl", "10", "--doctor"])).is_err());
        assert!(parse_args(&args(&["--revoke", "--json"])).is_err());
        assert!(parse_args(&args(&["--revoke"])).is_err());
        assert!(parse_args(&args(&["--all"])).is_err());
        assert!(parse_args(&args(&["--revoke", "--all", "--pair"])).is_err());
        assert!(parse_args(&args(&["--pair", "--ttl", "0"])).is_err());
        assert!(parse_args(&args(&["--pair", "--ttl", "3601"])).is_err());
        assert!(parse_args(&args(&["--pair", "--ttl", "abc"])).is_err());
        assert!(parse_args(&args(&["--revoke", "short"])).is_err());
    }

    #[test]
    fn unknown_argument_is_not_echoed() {
        let secret = "--token=super-secret-sentinel-123";
        let error = parse_args(&args(&["--doctor", secret])).unwrap_err();
        assert_eq!(error, "unrecognized argument");
        assert!(!error.contains("super-secret-sentinel-123"));
        let bad_ttl = parse_args(&args(&["--pair", "--ttl", "sentinel-ttl"])).unwrap_err();
        assert!(!bad_ttl.contains("sentinel-ttl"));
        let bad_revoke =
            parse_args(&args(&["--revoke", "sentinel-peer"])).unwrap_err();
        assert!(!bad_revoke.contains("sentinel-peer"));
    }

    #[test]
    fn exit_code_contract_matches_documented_values() {
        assert_eq!(EXIT_OK, 0);
        assert_eq!(EXIT_CLI_USAGE, 2);
        assert_eq!(EXIT_DOCTOR_FAILED, 3);
        assert_eq!(EXIT_UNINSTALL_FAILED, 4);
        assert_eq!(EXIT_NOT_IMPLEMENTED, 5);
        assert_eq!(EXIT_PAIRING_FAILED, 6);
        assert_eq!(EXIT_PEERS_FAILED, 7);
        assert_eq!(EXIT_TRANSPORT_FAILED, 8);
        assert_eq!(EXIT_SERVICE_FAILED, 9);
        assert_eq!(EXIT_SUPERVISOR_FAILED, 10);
        assert_eq!(doctor_exit_code(true), EXIT_OK);
        assert_eq!(doctor_exit_code(false), EXIT_DOCTOR_FAILED);
    }

    #[test]
    fn reserved_and_basic_commands_follow_exit_codes() {
        assert_eq!(execute(Command::Help), EXIT_OK);
        assert_eq!(execute(Command::Version), EXIT_OK);
        #[cfg(not(feature = "iroh-transport"))]
        {
            assert_eq!(execute(Command::Run), EXIT_NOT_IMPLEMENTED);
            assert_eq!(execute(Command::Tunnel), EXIT_NOT_IMPLEMENTED);
            assert_eq!(
                execute(Command::Pair {
                    ttl: 120,
                    json: false
                }),
                EXIT_NOT_IMPLEMENTED
            );
            assert_eq!(
                execute(Command::Peers { json: true }),
                EXIT_NOT_IMPLEMENTED
            );
            assert_eq!(
                execute(Command::Revoke {
                    target: RevokeTarget::All,
                    json: false
                }),
                EXIT_NOT_IMPLEMENTED
            );
            assert_eq!(
                execute(Command::Up {
                    options: UpArgs::default()
                }),
                EXIT_NOT_IMPLEMENTED
            );
        }
    }

    #[test]
    fn parses_up_options() {
        assert_eq!(
            parse_args(&args(&["up"])),
            Ok(Command::Up {
                options: UpArgs::default()
            })
        );
        let parsed = parse_args(&args(&[
            "up",
            "--state-dir",
            "/tmp/abel-state",
            "--workspace-dir",
            "/srv/workspace",
            "--allow-dir",
            "/srv/work",
            "--allow-dir=/srv/project",
            "--label",
            "客厅主机",
            "--pair",
            "--no-qr",
            "--daemon",
            "--advertise-addr",
            "192.168.1.10:4433",
            "--advertise-addr=[fd00::10]:4433",
            "--ttl",
            "300",
        ]))
        .unwrap();
        match parsed {
            Command::Up { options } => {
                assert_eq!(options.state_dir.as_deref(), Some(Path::new("/tmp/abel-state")));
                assert_eq!(
                    options.workspace_dir.as_deref(),
                    Some(Path::new("/srv/workspace"))
                );
                assert_eq!(
                    options.allow_dirs,
                    vec![PathBuf::from("/srv/work"), PathBuf::from("/srv/project")]
                );
                assert_eq!(options.label.as_deref(), Some("客厅主机"));
                assert!(options.pair);
                assert!(options.no_qr);
                assert!(options.daemon);
                assert_eq!(options.advertise_addrs.len(), 2);
                assert_eq!(options.advertise_addrs[0].port(), 4433);
                assert!(options.advertise_addrs[1].is_ipv6());
                assert_eq!(options.ttl_secs, 300);
            }
            other => panic!("unexpected command: {other:?}"),
        }
    }

    #[test]
    fn rejects_invalid_up_and_service_options() {
        assert!(parse_args(&args(&["up", "--state-dir"])).is_err());
        assert!(parse_args(&args(&["up", "--state-dir", "a", "--state-dir", "b"])).is_err());
        assert!(parse_args(&args(&["up", "--workspace-dir", "a", "--workspace-dir", "b"])).is_err());
        assert!(parse_args(&args(&["up", "--workspace-dir"])).is_err());
        assert!(parse_args(&args(&["up", "--advertise-addr", "not-an-address"])).is_err());
        assert!(parse_args(&args(&["up", "--advertise-addr", "192.168.1.10:0"])).is_err());
        assert!(parse_args(&args(&["up", "--label", " "])).is_err());
        assert!(parse_args(&args(&["up", "--ttl", "0"])).is_err());
        assert!(parse_args(&args(&["up", "--json"])).is_err());
        assert!(parse_args(&args(&["service"])).is_err());
        assert!(parse_args(&args(&["service", "launchd"])).is_err());
        assert!(parse_args(&args(&["service", "systemd", "--user", "--system"])).is_err());
        assert!(parse_args(&args(&["service", "systemd", "--binary"])).is_err());
        assert!(parse_args(&args(&["service", "systemd", "--output", "a", "--output", "b"])).is_err());
        let secret = "up --unknown sentinel-label-value";
        let error = parse_args(&args(&secret.split(' ').collect::<Vec<_>>())).unwrap_err();
        assert_eq!(error, "unrecognized argument");
        assert!(!error.contains("sentinel-label-value"));
    }

    #[test]
    fn parses_service_systemd_options() {
        assert_eq!(
            parse_args(&args(&["service", "systemd"])),
            Ok(Command::Service {
                args: ServiceArgs::default()
            })
        );
        let parsed = parse_args(&args(&[
            "service",
            "systemd",
            "--system",
            "--state-dir",
            "/var/lib/abel",
            "--allow-dir",
            "/srv/a",
            "--allow-dir",
            "/srv/b",
            "--label",
            "云主机",
            "--binary",
            "/usr/local/bin/abel-hostd",
            "--output",
            "/tmp/abel.service",
        ]))
        .unwrap();
        match parsed {
            Command::Service { args: service } => {
                assert_eq!(service.scope, SystemdScope::System);
                assert_eq!(service.state_dir.as_deref(), Some(Path::new("/var/lib/abel")));
                assert_eq!(service.allow_dirs.len(), 2);
                assert_eq!(service.label.as_deref(), Some("云主机"));
                assert_eq!(service.binary.as_deref(), Some(Path::new("/usr/local/bin/abel-hostd")));
                assert_eq!(service.output.as_deref(), Some(Path::new("/tmp/abel.service")));
            }
            other => panic!("unexpected command: {other:?}"),
        }
    }

    #[test]
    fn help_documents_up_and_service_commands() {
        let help = help_text();
        assert!(help.contains("abel-hostd up"));
        assert!(help.contains("service systemd"));
        assert!(help.contains("--advertise-addr"));
        assert!(help.contains("--workspace-dir"));
        assert!(help.contains("--output"));
        assert!(help.contains("supervisor status"));
        assert!(help.contains("supervisor run"));
        assert!(help.contains("--health-window-ms"));
    }

    #[test]
    fn cli_parses_supervisor_subcommands() {
        assert_eq!(
            parse_args(&args(&["supervisor", "status"])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Status {
                    state_dir: None,
                    json: false,
                },
            })
        );
        assert_eq!(
            parse_args(&args(&[
                "supervisor",
                "status",
                "--state-dir",
                "/tmp/abel-sup",
                "--json",
            ])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Status {
                    state_dir: Some(PathBuf::from("/tmp/abel-sup")),
                    json: true,
                },
            })
        );
        assert_eq!(
            parse_args(&args(&[
                "supervisor",
                "stage",
                "--bin",
                "/tmp/abel-hostd-new",
                "--version",
                "v1.2.3",
                "--slot",
                "b",
                "--state-dir=/tmp/abel-sup",
                "--json",
            ])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Stage {
                    bin: PathBuf::from("/tmp/abel-hostd-new"),
                    version: "v1.2.3".to_string(),
                    slot: Some(SupervisorSlot::B),
                    state_dir: Some(PathBuf::from("/tmp/abel-sup")),
                    json: true,
                },
            })
        );
        let digest = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        assert_eq!(
            parse_args(&args(&[
                "supervisor",
                "promote",
                "--slot",
                "a",
                "--sha256",
                digest,
            ])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Promote {
                    slot: SupervisorSlot::A,
                    sha256: digest.to_string(),
                    state_dir: None,
                    json: false,
                },
            })
        );
        assert_eq!(
            parse_args(&args(&[
                "supervisor",
                "rollback",
                "--reason",
                "manual check",
                "--json",
            ])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Rollback {
                    reason: Some("manual check".to_string()),
                    state_dir: None,
                    json: true,
                },
            })
        );
        assert_eq!(
            parse_args(&args(&[
                "supervisor",
                "run",
                "--state-dir",
                "/tmp/abel-sup",
                "--health-window-ms",
                "250",
                "--max-crashes",
                "2",
                "--restart-backoff-ms",
                "20",
                "--",
                "--child-flag",
                "value",
            ])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Run {
                    state_dir: Some(PathBuf::from("/tmp/abel-sup")),
                    health_window_ms: Some(250),
                    max_crashes: Some(2),
                    restart_backoff_ms: Some(20),
                    child_args: vec![
                        "--child-flag".to_string(),
                        "value".to_string(),
                    ],
                },
            })
        );
        assert_eq!(
            parse_args(&args(&["supervisor", "run", "--", "--help", "value"])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Run {
                    state_dir: None,
                    health_window_ms: None,
                    max_crashes: None,
                    restart_backoff_ms: None,
                    child_args: vec!["--help".to_string(), "value".to_string()],
                },
            })
        );
        assert_eq!(
            parse_args(&args(&["supervisor", "--help"])),
            Ok(Command::Help)
        );
        assert_eq!(
            parse_args(&args(&["supervisor", "run"])),
            Ok(Command::Supervisor {
                command: SupervisorCommand::Run {
                    state_dir: None,
                    health_window_ms: None,
                    max_crashes: None,
                    restart_backoff_ms: None,
                    child_args: Vec::new(),
                },
            })
        );

        assert!(parse_args(&args(&["supervisor"])).is_err());
        assert!(parse_args(&args(&["supervisor", "unknown"])).is_err());
        assert!(parse_args(&args(&["supervisor", "status", "--state-dir"])).is_err());
        assert!(parse_args(&args(&[
            "supervisor",
            "status",
            "--state-dir",
            "/tmp/a",
            "--state-dir",
            "/tmp/b",
        ]))
        .is_err());
        assert!(parse_args(&args(&["supervisor", "stage", "--bin", "/tmp/x"])).is_err());
        assert!(parse_args(&args(&[
            "supervisor",
            "stage",
            "--bin",
            "/tmp/x",
            "--version",
            "bad/version",
        ]))
        .is_err());
        assert!(parse_args(&args(&[
            "supervisor",
            "stage",
            "--bin",
            "/tmp/x",
            "--version",
            "v1",
            "--slot",
            "c",
        ]))
        .is_err());
        assert!(parse_args(&args(&["supervisor", "promote", "--slot", "a"])).is_err());
        assert!(parse_args(&args(&[
            "supervisor",
            "promote",
            "--slot",
            "a",
            "--sha256",
            "short",
        ]))
        .is_err());
        assert!(parse_args(&args(&["supervisor", "rollback", "--reason"])).is_err());
        assert!(parse_args(&args(&["supervisor", "run", "--max-crashes", "nope"])).is_err());
        assert!(parse_args(&args(&["supervisor", "run", "--unknown", "secret"])).is_err());
        #[cfg(not(feature = "iroh-transport"))]
        {
            assert_eq!(
                execute(Command::Supervisor {
                    command: SupervisorCommand::Status {
                        state_dir: None,
                        json: false,
                    },
                }),
                EXIT_NOT_IMPLEMENTED
            );
        }
    }

    #[cfg(all(feature = "iroh-transport", unix))]
    #[tokio::test(flavor = "current_thread")]
    async fn supervisor_signal_wait_degrades_to_ctrl_c_when_sigterm_registration_fails() {
        let stop_flag = Arc::new(AtomicBool::new(false));
        let done_flag = Arc::new(AtomicBool::new(false));
        let injected = std::io::Result::Err(std::io::Error::new(
            std::io::ErrorKind::Other,
            "injected SIGTERM registration failure",
        ));
        let sigterm = register_supervisor_sigterm(injected);
        assert!(sigterm.is_none());
        let notify = Arc::new(tokio::sync::Notify::new());
        let ctrl_c_notify = notify.clone();
        let task_stop = stop_flag.clone();
        let task_done = done_flag.clone();
        let handle = tokio::spawn(async move {
            wait_for_supervisor_stop_unix(
                &task_stop,
                &task_done,
                sigterm,
                move || {
                    let notify = ctrl_c_notify.clone();
                    Box::pin(async move { notify.notified().await })
                },
            )
            .await;
        });
        tokio::time::sleep(std::time::Duration::from_millis(250)).await;
        assert!(!handle.is_finished());
        assert!(!stop_flag.load(Ordering::SeqCst));
        notify.notify_one();
        tokio::time::timeout(std::time::Duration::from_secs(2), handle)
            .await
            .expect("wait loop did not exit after ctrl_c branch")
            .expect("wait loop task panicked");
        assert!(stop_flag.load(Ordering::SeqCst));
        assert!(!done_flag.load(Ordering::SeqCst));
    }
}

#[cfg(test)]
mod deploy_cli_tests {
    use super::*;

    fn s(items: &[&str]) -> Vec<String> {
        items.iter().map(|i| i.to_string()).collect()
    }

    #[test]
    fn parses_service_with_ops_flag() {
        let cmd = parse_args(&s(&["service", "systemd", "--user", "--with-ops"])).unwrap();
        match cmd {
            Command::Service { args } => {
                assert_eq!(args.scope, SystemdScope::User);
                assert!(args.with_ops);
            }
            other => panic!("unexpected command: {other:?}"),
        }
    }

    #[test]
    fn parses_deploy_plan_and_rejects_invalid_inputs() {
        let cmd = parse_args(&s(&[
            "deploy",
            "plan",
            "--profile",
            "standard",
            "--with-ops",
            "--ops-port",
            "9200",
            "--json",
        ]))
        .unwrap();
        match cmd {
            Command::Deploy { args } => {
                assert_eq!(args.profile, DeployProfile::Standard);
                assert!(args.with_ops);
                assert!(!args.with_rag);
                assert_eq!(args.ops_port, 9200);
                assert!(args.json);
            }
            other => panic!("unexpected command: {other:?}"),
        }
        assert!(parse_args(&s(&["deploy", "apply"])).is_err());
        assert!(parse_args(&s(&["deploy", "plan", "--profile", "bogus"])).is_err());
        assert!(parse_args(&s(&["deploy", "plan", "--ops-port", "80"])).is_err());
    }
}
