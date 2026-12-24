//! Redacted environment diagnostics for `abel-hostd --doctor`.
//!
//! Security contract: this module never stores or renders environment values.
//! Proxy variables, config-path variables, and likely-sensitive credential
//! variables are reduced to booleans or counts before rendering.

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::uninstall::{Layout, Platform};

pub(crate) const DOCTOR_SCHEMA: &str = "abel-hostd.doctor.v1";

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct EnvSnapshot {
    pub http_proxy_present: bool,
    pub https_proxy_present: bool,
    pub all_proxy_present: bool,
    pub no_proxy_present: bool,
    pub config_env_present: bool,
    pub sensitive_env_count: usize,
}

impl EnvSnapshot {
    pub(crate) fn from_process_env() -> Self {
        let pairs = env::vars_os().map(|(key, value)| {
            (
                key.to_string_lossy().into_owned(),
                value.to_string_lossy().into_owned(),
            )
        });
        Self::from_pairs(pairs)
    }

    pub(crate) fn from_pairs<I>(pairs: I) -> Self
    where
        I: IntoIterator<Item = (String, String)>,
    {
        let mut snapshot = Self {
            http_proxy_present: false,
            https_proxy_present: false,
            all_proxy_present: false,
            no_proxy_present: false,
            config_env_present: false,
            sensitive_env_count: 0,
        };

        for (name, _value) in pairs {
            let upper = name.to_ascii_uppercase();
            match upper.as_str() {
                "HTTP_PROXY" => snapshot.http_proxy_present = true,
                "HTTPS_PROXY" => snapshot.https_proxy_present = true,
                "ALL_PROXY" => snapshot.all_proxy_present = true,
                "NO_PROXY" => snapshot.no_proxy_present = true,
                "ABEL_HOSTD_CONFIG" | "ABEL_HOSTD_CONFIG_PATH" => {
                    snapshot.config_env_present = true;
                }
                _ => {}
            }
            if is_sensitive_env_name(&upper) {
                snapshot.sensitive_env_count += 1;
            }
        }
        snapshot
    }
}

fn is_sensitive_env_name(upper_name: &str) -> bool {
    const MARKERS: [&str; 8] = [
        "TOKEN",
        "SECRET",
        "PASSWORD",
        "PASSWD",
        "API_KEY",
        "APIKEY",
        "PRIVATE_KEY",
        "CREDENTIAL",
    ];
    MARKERS.iter().any(|marker| upper_name.contains(marker)) || upper_name.ends_with("_KEY")
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct CheckResult {
    pub id: &'static str,
    pub ok: bool,
    pub severity: &'static str,
    pub message: &'static str,
}

impl CheckResult {
    fn is_blocking_failure(&self) -> bool {
        !self.ok && self.severity == "error"
    }
}

pub(crate) const SOFT_DEFAULT_MAX_RUNTIME_SEC: u64 = 1_800;
pub(crate) const SOFT_MIN_DEFAULT_RUNTIME_SEC: u64 = 10;
pub(crate) const SOFT_MAX_DEFAULT_RUNTIME_SEC: u64 = 7_200;
pub(crate) const SOFT_DEFAULT_MAX_ACTIVE_JOBS: usize = 4;
pub(crate) const SOFT_MIN_ACTIVE_JOBS: usize = 1;
pub(crate) const SOFT_MAX_ACTIVE_JOBS: usize = 8;
pub(crate) const SOFT_DEFAULT_MAX_LOG_BYTES: u64 = 10 * 1024 * 1024;
pub(crate) const SOFT_MIN_LOG_BYTES: u64 = 1024 * 1024;
pub(crate) const SOFT_MAX_LOG_BYTES: u64 = 64 * 1024 * 1024;
pub(crate) const SOFT_DEFAULT_TAIL_BYTES: usize = 16_384;
pub(crate) const SOFT_MIN_TAIL_BYTES: usize = 1024;
pub(crate) const SOFT_MAX_TAIL_BYTES: usize = 32_768;
pub(crate) const SOFT_DEFAULT_JOB_GC_MAX_AGE_MS: u64 = 7 * 24 * 60 * 60 * 1_000;
pub(crate) const SOFT_MIN_JOB_GC_MAX_AGE_MS: u64 = 24 * 60 * 60 * 1_000;
pub(crate) const SOFT_MAX_JOB_GC_MAX_AGE_MS: u64 = 30 * 24 * 60 * 60 * 1_000;
pub(crate) const SOFT_DEFAULT_JOB_GC_MAX_TOTAL_BYTES: u64 = 200 * 1024 * 1024;
pub(crate) const SOFT_MIN_JOB_GC_MAX_TOTAL_BYTES: u64 = 50 * 1024 * 1024;
pub(crate) const SOFT_MAX_JOB_GC_MAX_TOTAL_BYTES: u64 = 1024 * 1024 * 1024;

pub(crate) const HOSTD_CONFIG_FILE: &str = "hostd_config.json";
pub(crate) const DEFAULT_BIND_UDP_ADDR: &str = "127.0.0.1:0";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "iroh-transport", derive(serde::Serialize, serde::Deserialize))]
#[cfg_attr(feature = "iroh-transport", serde(default, deny_unknown_fields))]
pub(crate) struct SoftParams {
    pub default_max_runtime_sec: u64,
    pub max_active_jobs: usize,
    pub max_log_bytes: u64,
    pub default_tail_bytes: usize,
    pub job_gc_max_age_ms: u64,
    pub job_gc_max_total_bytes: u64,
}

impl Default for SoftParams {
    fn default() -> Self {
        Self {
            default_max_runtime_sec: SOFT_DEFAULT_MAX_RUNTIME_SEC,
            max_active_jobs: SOFT_DEFAULT_MAX_ACTIVE_JOBS,
            max_log_bytes: SOFT_DEFAULT_MAX_LOG_BYTES,
            default_tail_bytes: SOFT_DEFAULT_TAIL_BYTES,
            job_gc_max_age_ms: SOFT_DEFAULT_JOB_GC_MAX_AGE_MS,
            job_gc_max_total_bytes: SOFT_DEFAULT_JOB_GC_MAX_TOTAL_BYTES,
        }
    }
}

impl SoftParams {
    pub(crate) fn clamped(self) -> Self {
        Self {
            default_max_runtime_sec: self
                .default_max_runtime_sec
                .clamp(SOFT_MIN_DEFAULT_RUNTIME_SEC, SOFT_MAX_DEFAULT_RUNTIME_SEC),
            max_active_jobs: self
                .max_active_jobs
                .clamp(SOFT_MIN_ACTIVE_JOBS, SOFT_MAX_ACTIVE_JOBS),
            max_log_bytes: self
                .max_log_bytes
                .clamp(SOFT_MIN_LOG_BYTES, SOFT_MAX_LOG_BYTES),
            default_tail_bytes: self
                .default_tail_bytes
                .clamp(SOFT_MIN_TAIL_BYTES, SOFT_MAX_TAIL_BYTES),
            job_gc_max_age_ms: self
                .job_gc_max_age_ms
                .clamp(SOFT_MIN_JOB_GC_MAX_AGE_MS, SOFT_MAX_JOB_GC_MAX_AGE_MS),
            job_gc_max_total_bytes: self
                .job_gc_max_total_bytes
                .clamp(SOFT_MIN_JOB_GC_MAX_TOTAL_BYTES, SOFT_MAX_JOB_GC_MAX_TOTAL_BYTES),
        }
    }

    #[allow(dead_code)]
    pub(crate) fn was_clamped(&self) -> bool {
        *self != self.clamped()
    }

    /// Strictly parses `soft_params` from a hostd_config.json payload.
    /// Missing field -> default; unknown keys and non-unsigned-integer values
    /// are rejected fail-closed.
    pub(crate) fn from_config_json(raw: &str) -> Result<Self, String> {
        let value = find_top_level_json_field(raw, "soft_params")?;
        match value {
            None => Ok(Self::default()),
            Some(text) => parse_soft_params_object(text),
        }
    }

    pub(crate) fn to_json_object(&self) -> String {
        let effective = self.clamped();
        let entries = [
            soft_param_entry_json(
                "default_max_runtime_sec",
                effective.default_max_runtime_sec as u64,
                SOFT_DEFAULT_MAX_RUNTIME_SEC,
                SOFT_MIN_DEFAULT_RUNTIME_SEC,
                SOFT_MAX_DEFAULT_RUNTIME_SEC,
                self.default_max_runtime_sec,
            ),
            soft_param_entry_json(
                "max_active_jobs",
                effective.max_active_jobs as u64,
                SOFT_DEFAULT_MAX_ACTIVE_JOBS as u64,
                SOFT_MIN_ACTIVE_JOBS as u64,
                SOFT_MAX_ACTIVE_JOBS as u64,
                self.max_active_jobs as u64,
            ),
            soft_param_entry_json(
                "max_log_bytes",
                effective.max_log_bytes,
                SOFT_DEFAULT_MAX_LOG_BYTES,
                SOFT_MIN_LOG_BYTES,
                SOFT_MAX_LOG_BYTES,
                self.max_log_bytes,
            ),
            soft_param_entry_json(
                "default_tail_bytes",
                effective.default_tail_bytes as u64,
                SOFT_DEFAULT_TAIL_BYTES as u64,
                SOFT_MIN_TAIL_BYTES as u64,
                SOFT_MAX_TAIL_BYTES as u64,
                self.default_tail_bytes as u64,
            ),
            soft_param_entry_json(
                "job_gc_max_age_ms",
                effective.job_gc_max_age_ms,
                SOFT_DEFAULT_JOB_GC_MAX_AGE_MS,
                SOFT_MIN_JOB_GC_MAX_AGE_MS,
                SOFT_MAX_JOB_GC_MAX_AGE_MS,
                self.job_gc_max_age_ms,
            ),
            soft_param_entry_json(
                "job_gc_max_total_bytes",
                effective.job_gc_max_total_bytes,
                SOFT_DEFAULT_JOB_GC_MAX_TOTAL_BYTES,
                SOFT_MIN_JOB_GC_MAX_TOTAL_BYTES,
                SOFT_MAX_JOB_GC_MAX_TOTAL_BYTES,
                self.job_gc_max_total_bytes,
            ),
        ];
        format!("{{{}}}", entries.join(","))
    }
}

fn soft_param_entry_json(
    name: &str,
    effective: u64,
    default: u64,
    min: u64,
    max: u64,
    raw_effective: u64,
) -> String {
    let clamped = raw_effective != effective;
    let unit = if name == "job_gc_max_age_ms" {
        ",\"unit\":\"ms\""
    } else {
        ""
    };
    format!(
        "\"{}\":{{\"effective\":{},\"default\":{},\"min\":{},\"max\":{},\"clamped\":{}{}}}",
        json_escape(name),
        effective,
        default,
        min,
        max,
        clamped,
        unit
    )
}

fn skip_json_ws(bytes: &[u8], index: &mut usize) {
    while matches!(bytes.get(*index), Some(b' ' | b'\n' | b'\r' | b'\t')) {
        *index += 1;
    }
}

fn parse_json_string(raw: &str, index: &mut usize) -> Result<String, String> {
    let bytes = raw.as_bytes();
    if bytes.get(*index) != Some(&b'"') {
        return Err("expected JSON string".to_string());
    }
    *index += 1;
    let mut out = String::new();
    while *index < bytes.len() {
        let byte = bytes[*index];
        if byte == b'"' {
            *index += 1;
            return Ok(out);
        }
        if byte == b'\\' {
            *index += 1;
            let escaped = *bytes.get(*index).ok_or_else(|| "unterminated escape".to_string())?;
            *index += 1;
            match escaped {
                b'"' => out.push('"'),
                b'\\' => out.push('\\'),
                b'/' => out.push('/'),
                b'b' => out.push('\u{0008}'),
                b'f' => out.push('\u{000c}'),
                b'n' => out.push('\n'),
                b'r' => out.push('\r'),
                b't' => out.push('\t'),
                b'u' => {
                    let code = parse_json_u16(raw, index)?;
                    if (0xD800..=0xDBFF).contains(&code) {
                        if bytes.get(*index) == Some(&b'\\')
                            && bytes.get(*index + 1) == Some(&b'u')
                        {
                            *index += 2;
                            let low = parse_json_u16(raw, index)?;
                            if (0xDC00..=0xDFFF).contains(&low) {
                                let combined =
                                    0x10000 + (((code as u32 - 0xD800) << 10) | (low as u32 - 0xDC00));
                                if let Some(ch) = char::from_u32(combined) {
                                    out.push(ch);
                                }
                            }
                        }
                    } else if let Some(ch) = char::from_u32(code as u32) {
                        out.push(ch);
                    }
                }
                _ => return Err("invalid JSON escape".to_string()),
            }
            continue;
        }
        let ch = raw[*index..]
            .chars()
            .next()
            .ok_or_else(|| "invalid UTF-8 in JSON string".to_string())?;
        out.push(ch);
        *index += ch.len_utf8();
    }
    Err("unterminated JSON string".to_string())
}

fn parse_json_u16(raw: &str, index: &mut usize) -> Result<u16, String> {
    let hex = raw
        .get(*index..*index + 4)
        .ok_or_else(|| "invalid unicode escape".to_string())?;
    let value = u16::from_str_radix(hex, 16)
        .map_err(|_| "invalid unicode escape".to_string())?;
    *index += 4;
    Ok(value)
}

fn skip_json_number(bytes: &[u8], index: &mut usize) -> Result<(), String> {
    if bytes.get(*index) == Some(&b'-') {
        *index += 1;
    }
    let digits_start = *index;
    while matches!(bytes.get(*index), Some(b'0'..=b'9')) {
        *index += 1;
    }
    if *index == digits_start {
        return Err("invalid JSON number".to_string());
    }
    if bytes.get(*index) == Some(&b'.') {
        *index += 1;
        let frac_start = *index;
        while matches!(bytes.get(*index), Some(b'0'..=b'9')) {
            *index += 1;
        }
        if *index == frac_start {
            return Err("invalid JSON number".to_string());
        }
    }
    if matches!(bytes.get(*index), Some(b'e' | b'E')) {
        *index += 1;
        if matches!(bytes.get(*index), Some(b'+' | b'-')) {
            *index += 1;
        }
        let exp_start = *index;
        while matches!(bytes.get(*index), Some(b'0'..=b'9')) {
            *index += 1;
        }
        if *index == exp_start {
            return Err("invalid JSON number".to_string());
        }
    }
    Ok(())
}

fn skip_json_value(bytes: &[u8], raw: &str, index: &mut usize) -> Result<(), String> {
    skip_json_ws(bytes, index);
    match bytes.get(*index) {
        Some(b'"') => {
            parse_json_string(raw, index)?;
            Ok(())
        }
        Some(b'{') => {
            *index += 1;
            skip_json_ws(bytes, index);
            if bytes.get(*index) == Some(&b'}') {
                *index += 1;
                return Ok(());
            }
            loop {
                skip_json_ws(bytes, index);
                parse_json_string(raw, index)?;
                skip_json_ws(bytes, index);
                if bytes.get(*index) != Some(&b':') {
                    return Err("invalid JSON object".to_string());
                }
                *index += 1;
                skip_json_value(bytes, raw, index)?;
                skip_json_ws(bytes, index);
                match bytes.get(*index) {
                    Some(b',') => *index += 1,
                    Some(b'}') => {
                        *index += 1;
                        return Ok(());
                    }
                    _ => return Err("invalid JSON object".to_string()),
                }
            }
        }
        Some(b'[') => {
            *index += 1;
            skip_json_ws(bytes, index);
            if bytes.get(*index) == Some(&b']') {
                *index += 1;
                return Ok(());
            }
            loop {
                skip_json_value(bytes, raw, index)?;
                skip_json_ws(bytes, index);
                match bytes.get(*index) {
                    Some(b',') => *index += 1,
                    Some(b']') => {
                        *index += 1;
                        return Ok(());
                    }
                    _ => return Err("invalid JSON array".to_string()),
                }
            }
        }
        Some(b't') => expect_json_literal(bytes, index, b"true"),
        Some(b'f') => expect_json_literal(bytes, index, b"false"),
        Some(b'n') => expect_json_literal(bytes, index, b"null"),
        Some(b'-' | b'0'..=b'9') => skip_json_number(bytes, index),
        _ => Err("invalid JSON value".to_string()),
    }
}

fn expect_json_literal(bytes: &[u8], index: &mut usize, literal: &[u8]) -> Result<(), String> {
    if bytes.get(*index..*index + literal.len()) != Some(literal) {
        return Err("invalid JSON literal".to_string());
    }
    *index += literal.len();
    Ok(())
}

fn find_top_level_json_field<'a>(raw: &'a str, target: &str) -> Result<Option<&'a str>, String> {
    let bytes = raw.as_bytes();
    let mut index = 0usize;
    skip_json_ws(bytes, &mut index);
    if bytes.get(index) != Some(&b'{') {
        return Err("hostd_config.json must be a JSON object".to_string());
    }
    index += 1;
    let mut found: Option<&'a str> = None;
    loop {
        skip_json_ws(bytes, &mut index);
        match bytes.get(index) {
            Some(b'}') => {
                index += 1;
                break;
            }
            Some(b'"') => {}
            _ => return Err("invalid hostd_config.json object".to_string()),
        }
        let key = parse_json_string(raw, &mut index)?;
        skip_json_ws(bytes, &mut index);
        if bytes.get(index) != Some(&b':') {
            return Err("invalid hostd_config.json object".to_string());
        }
        index += 1;
        skip_json_ws(bytes, &mut index);
        let start = index;
        skip_json_value(bytes, raw, &mut index)?;
        let end = index;
        if key == target {
            if found.is_some() {
                return Err(format!("duplicate {target} field"));
            }
            found = Some(&raw[start..end]);
        }
        skip_json_ws(bytes, &mut index);
        match bytes.get(index) {
            Some(b',') => index += 1,
            Some(b'}') => {
                index += 1;
                break;
            }
            _ => return Err("invalid hostd_config.json object".to_string()),
        }
    }
    skip_json_ws(bytes, &mut index);
    if index != bytes.len() {
        return Err("trailing data after hostd_config.json".to_string());
    }
    Ok(found)
}

fn parse_soft_params_object(raw: &str) -> Result<SoftParams, String> {
    let bytes = raw.as_bytes();
    let mut index = 0usize;
    skip_json_ws(bytes, &mut index);
    if bytes.get(index) != Some(&b'{') {
        return Err("soft_params must be an object".to_string());
    }
    index += 1;
    let mut params = SoftParams::default();
    let mut seen = [false; 6];
    loop {
        skip_json_ws(bytes, &mut index);
        match bytes.get(index) {
            Some(b'}') => {
                index += 1;
                break;
            }
            Some(b'"') => {}
            _ => return Err("invalid soft_params object".to_string()),
        }
        let key = parse_json_string(raw, &mut index)?;
        skip_json_ws(bytes, &mut index);
        if bytes.get(index) != Some(&b':') {
            return Err("invalid soft_params object".to_string());
        }
        index += 1;
        skip_json_ws(bytes, &mut index);
        let start = index;
        while matches!(bytes.get(index), Some(b'0'..=b'9')) {
            index += 1;
        }
        if index == start {
            return Err(format!("soft_params.{key} must be an unsigned integer"));
        }
        let digits = &raw[start..index];
        let value = digits
            .parse::<u64>()
            .map_err(|_| format!("soft_params.{key} is out of range"))?;
        let slot = match key.as_str() {
            "default_max_runtime_sec" => 0,
            "max_active_jobs" => 1,
            "max_log_bytes" => 2,
            "default_tail_bytes" => 3,
            "job_gc_max_age_ms" => 4,
            "job_gc_max_total_bytes" => 5,
            _ => return Err(format!("unknown soft_params key: {key}")),
        };
        if seen[slot] {
            return Err(format!("duplicate soft_params key: {key}"));
        }
        seen[slot] = true;
        match slot {
            0 => params.default_max_runtime_sec = value,
            1 => {
                params.max_active_jobs = usize::try_from(value)
                    .map_err(|_| "soft_params.max_active_jobs is out of range".to_string())?;
            }
            2 => params.max_log_bytes = value,
            3 => {
                params.default_tail_bytes = usize::try_from(value)
                    .map_err(|_| "soft_params.default_tail_bytes is out of range".to_string())?;
            }
            4 => params.job_gc_max_age_ms = value,
            _ => params.job_gc_max_total_bytes = value,
        }
        skip_json_ws(bytes, &mut index);
        match bytes.get(index) {
            Some(b',') => index += 1,
            Some(b'}') => {
                index += 1;
                break;
            }
            _ => return Err("invalid soft_params value type".to_string()),
        }
    }
    skip_json_ws(bytes, &mut index);
    if index != bytes.len() {
        return Err("trailing data after soft_params".to_string());
    }
    Ok(params)
}

fn json_string_field(raw: &str, field: &str) -> Option<String> {
    let needle = format!("\"{field}\"");
    let index = raw.find(&needle)?;
    let rest = raw[index + needle.len()..].trim_start();
    let after_colon = rest.strip_prefix(':')?.trim_start();
    let mut chars = after_colon.chars();
    if chars.next()? != '"' {
        return None;
    }
    let mut out = String::new();
    while let Some(ch) = chars.next() {
        match ch {
            '"' => {
                let trimmed = out.trim();
                return if trimmed.is_empty() {
                    None
                } else {
                    Some(out)
                };
            }
            '\\' => match chars.next()? {
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                '/' => out.push('/'),
                'b' => out.push('\u{0008}'),
                'f' => out.push('\u{000c}'),
                'n' => out.push('\n'),
                'r' => out.push('\r'),
                't' => out.push('\t'),
                'u' => {
                    let mut hex = String::new();
                    for _ in 0..4 {
                        hex.push(chars.next()?);
                    }
                    if let Ok(code) = u32::from_str_radix(&hex, 16) {
                        if let Some(decoded) = char::from_u32(code) {
                            out.push(decoded);
                        }
                    }
                }
                _ => {}
            },
            other => out.push(other),
        }
    }
    None
}

fn json_string_array_field(raw: &str, field: &str) -> Option<Vec<String>> {
    let needle = format!("\"{field}\"");
    let index = raw.find(&needle)?;
    let rest = raw[index + needle.len()..].trim_start();
    let after_colon = rest.strip_prefix(':')?.trim_start();
    if !after_colon.starts_with('[') {
        return None;
    }
    let mut cursor = 1usize;
    let mut out = Vec::new();
    let bytes = after_colon.as_bytes();
    loop {
        skip_json_ws(bytes, &mut cursor);
        match bytes.get(cursor) {
            Some(b']') => return Some(out),
            Some(b'"') => match parse_json_string(after_colon, &mut cursor) {
                Ok(value) => out.push(value),
                Err(_) => return None,
            },
            _ => return None,
        }
        skip_json_ws(bytes, &mut cursor);
        match bytes.get(cursor) {
            Some(b',') => cursor += 1,
            Some(b']') => return Some(out),
            _ => return None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ResolvedPaths {
    pub state_dir: String,
    pub data_dir: String,
    pub config_dir: String,
    pub workspace_dir: String,
    pub doctor_cache_dir: String,
    pub allowed_roots: Vec<String>,
    pub bind_addr: String,
}

impl ResolvedPaths {
    fn unresolved(config_dir: Option<&Path>) -> Self {
        let config = config_dir
            .map(|dir| dir.to_string_lossy().into_owned())
            .unwrap_or_else(|| "<unresolved>".to_string());
        let workspace = config_dir
            .map(workspace_dir_for_config_dir)
            .unwrap_or_else(|| "<unresolved>".to_string());
        Self {
            state_dir: config.clone(),
            data_dir: "<unresolved>".to_string(),
            config_dir: config,
            workspace_dir: workspace,
            doctor_cache_dir: "<unresolved>".to_string(),
            allowed_roots: Vec::new(),
            bind_addr: resolved_bind_addr_summary(),
        }
    }

    pub(crate) fn to_json_object(&self) -> String {
        format!(
            "{{\"state_dir\":\"{}\",\"data_dir\":\"{}\",\"config_dir\":\"{}\",\"workspace_dir\":\"{}\",\"doctor_cache_dir\":\"{}\",\"allowed_roots\":{},\"allowed_roots_count\":{},\"bind_addr\":\"{}\"}}",
            json_escape(&self.state_dir),
            json_escape(&self.data_dir),
            json_escape(&self.config_dir),
            json_escape(&self.workspace_dir),
            json_escape(&self.doctor_cache_dir),
            self.allowed_roots.len(),
            self.allowed_roots.len(),
            json_escape(&self.bind_addr)
        )
    }
}

pub(crate) fn try_soft_params_for_config_dir(config_dir: &Path) -> Result<SoftParams, String> {
    let path = config_dir.join(HOSTD_CONFIG_FILE);
    match fs::read_to_string(path) {
        Ok(raw) => SoftParams::from_config_json(&raw),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(SoftParams::default()),
        Err(_) => Err("failed to read hostd_config.json".to_string()),
    }
}

pub(crate) fn soft_params_for_config_dir(config_dir: &Path) -> SoftParams {
    try_soft_params_for_config_dir(config_dir).unwrap_or_default()
}

pub(crate) fn resolved_bind_addr_summary() -> String {
    match std::env::var("ABEL_BIND_UDP_ADDR") {
        Err(std::env::VarError::NotPresent) => DEFAULT_BIND_UDP_ADDR.to_string(),
        Err(std::env::VarError::NotUnicode(_)) => "invalid".to_string(),
        Ok(raw) => {
            let trimmed = raw.trim();
            if trimmed.is_empty() {
                DEFAULT_BIND_UDP_ADDR.to_string()
            } else {
                match trimmed.parse::<std::net::SocketAddr>() {
                    Ok(addr) => addr.to_string(),
                    Err(_) => "invalid".to_string(),
                }
            }
        }
    }
}

fn resolve_report_root(raw: &str) -> String {
    let path = PathBuf::from(raw);
    let path = fs::canonicalize(&path).unwrap_or(path);
    path.to_string_lossy().into_owned()
}

fn effective_allowed_roots_for_config_dir(config_dir: &Path) -> Vec<String> {
    if let Some(value) = crate::uninstall::env_trimmed("ABEL_WORKSPACE_DIR") {
        let roots: Vec<String> = env::split_paths(&value)
            .filter(|path| !path.as_os_str().is_empty())
            .map(|path| resolve_report_root(&path.to_string_lossy()))
            .collect();
        if !roots.is_empty() {
            return roots;
        }
    }
    if let Ok(raw) = fs::read_to_string(config_dir.join(HOSTD_CONFIG_FILE)) {
        if let Some(values) = json_string_array_field(&raw, "allowed_dirs") {
            let roots: Vec<String> = values
                .iter()
                .map(|value| value.trim())
                .filter(|value| !value.is_empty())
                .map(resolve_report_root)
                .collect();
            if !roots.is_empty() {
                return roots;
            }
        }
    }
    if let Some(value) = crate::uninstall::env_trimmed("ABEL_HOSTD_ALLOWED_ROOTS") {
        let roots: Vec<String> = env::split_paths(&value)
            .filter(|path| !path.as_os_str().is_empty())
            .map(|path| resolve_report_root(&path.to_string_lossy()))
            .collect();
        if !roots.is_empty() {
            return roots;
        }
    }
    if let Ok(cwd) = env::current_dir() {
        return vec![resolve_report_root(&cwd.to_string_lossy())];
    }
    Vec::new()
}

pub(crate) fn workspace_dir_for_config_dir(config_dir: &Path) -> String {
    let configured = fs::read_to_string(config_dir.join(HOSTD_CONFIG_FILE))
        .ok()
        .and_then(|raw| json_string_field(&raw, "workspace_dir"));
    if let Some(raw) = configured {
        let path = PathBuf::from(raw.trim());
        if !path.as_os_str().is_empty() {
            let resolved = fs::canonicalize(&path).unwrap_or(path);
            return resolved.to_string_lossy().into_owned();
        }
    }
    if let Some(value) = crate::uninstall::env_trimmed("ABEL_WORKSPACE_DIR") {
        let path = env::split_paths(&value)
            .find(|path| !path.as_os_str().is_empty());
        if let Some(path) = path {
            let resolved = fs::canonicalize(&path).unwrap_or(path);
            return resolved.to_string_lossy().into_owned();
        }
    }
    if let Ok(cwd) = env::current_dir() {
        let resolved = fs::canonicalize(&cwd).unwrap_or(cwd);
        return resolved.to_string_lossy().into_owned();
    }
    config_dir.to_string_lossy().into_owned()
}

pub(crate) fn resolved_paths_for_layout(
    layout: Option<&Layout>,
    fallback_config_dir: Option<&Path>,
) -> ResolvedPaths {
    match layout {
        Some(active) => ResolvedPaths {
            state_dir: active.config_dir.to_string_lossy().into_owned(),
            data_dir: active.data_dir.to_string_lossy().into_owned(),
            config_dir: active.config_dir.to_string_lossy().into_owned(),
            workspace_dir: workspace_dir_for_config_dir(&active.config_dir),
            doctor_cache_dir: active.cache_dir.to_string_lossy().into_owned(),
            allowed_roots: effective_allowed_roots_for_config_dir(&active.config_dir),
            bind_addr: resolved_bind_addr_summary(),
        },
        None => ResolvedPaths::unresolved(fallback_config_dir),
    }
}

#[cfg_attr(not(feature = "iroh-transport"), allow(dead_code))]
pub(crate) fn resolved_paths_for_config_dir(config_dir: &Path) -> ResolvedPaths {
    let mut layout = Layout::from_process_env().ok();
    if let Some(active) = layout.as_mut() {
        active.config_dir = config_dir.to_path_buf();
    }
    resolved_paths_for_layout(layout.as_ref(), Some(config_dir))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct SandboxDoctorStatus {
    pub bwrap_available: bool,
    pub bwrap_path: Option<String>,
    pub userns_ok: bool,
    pub remediation: Option<String>,
}

pub(crate) const BWRAP_REMEDIATION: &str = "bubblewrap sandbox is unavailable or unprivileged user/network/pid namespaces are restricted; abel-hostd will refuse to run agent commands unsandboxed. Install bubblewrap and on Ubuntu 24.04+ run `sudo sysctl -w kernel.apparmor_restrict_unprivileged_userns=0` (persist in /etc/sysctl.d/99-abel-userns.conf) or install an AppArmor profile allowing userns for abel-hostd.";

impl SandboxDoctorStatus {
    pub(crate) fn diagnose() -> Self {
        let path = find_bwrap_binary();
        let Some(path) = path else {
            return Self {
                bwrap_available: false,
                bwrap_path: None,
                userns_ok: false,
                remediation: Some(BWRAP_REMEDIATION.to_string()),
            };
        };
        let userns_ok = probe_bwrap_namespaces(&path);
        Self {
            bwrap_available: true,
            bwrap_path: Some(path.to_string_lossy().into_owned()),
            userns_ok,
            remediation: if userns_ok {
                None
            } else {
                Some(BWRAP_REMEDIATION.to_string())
            },
        }
    }

    fn to_json_object(&self) -> String {
        let path_json = match &self.bwrap_path {
            Some(path) => format!("\"{}\"", json_escape(path)),
            None => "null".to_string(),
        };
        let remediation_json = match &self.remediation {
            Some(text) => format!("\"{}\"", json_escape(text)),
            None => "null".to_string(),
        };
        format!(
            "{{\"bwrap_available\":{},\"bwrap_path\":{},\"userns_ok\":{},\"remediation\":{}}}",
            self.bwrap_available, path_json, self.userns_ok, remediation_json
        )
    }
}

fn is_executable_file(path: &Path) -> bool {
    let Ok(metadata) = fs::metadata(path) else {
        return false;
    };
    if !metadata.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        metadata.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

fn find_bwrap_binary() -> Option<PathBuf> {
    let fixed = PathBuf::from("/usr/bin/bwrap");
    if is_executable_file(&fixed) {
        return Some(fixed);
    }
    let path_var = env::var_os("PATH")?;
    for dir in env::split_paths(&path_var) {
        if dir.as_os_str().is_empty() {
            continue;
        }
        let candidate = dir.join("bwrap");
        if is_executable_file(&candidate) {
            return Some(candidate);
        }
    }
    None
}

fn probe_bwrap_namespaces(bwrap_path: &Path) -> bool {
    let mut command = Command::new(bwrap_path);
    command
        .args([
            "--unshare-user",
            "--unshare-net",
            "--unshare-pid",
            "--ro-bind",
            "/",
            "/",
            "--",
            "/bin/true",
        ])
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    let Ok(mut child) = command.spawn() else {
        return false;
    };
    let started = Instant::now();
    let timeout = Duration::from_secs(3);
    loop {
        match child.try_wait() {
            Ok(Some(status)) => return status.success(),
            Ok(None) if started.elapsed() >= timeout => {
                let _ = child.kill();
                let _ = child.wait();
                return false;
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(25)),
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                return false;
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ProviderVaultDoctorStatus {
    pub configured: bool,
    pub path_source: String,
    pub mode_ok: bool,
    pub seat_count: usize,
    pub local_only_seat_count: usize,
    pub error: Option<String>,
}

impl ProviderVaultDoctorStatus {
    fn to_json_object(&self) -> String {
        let source_json = format!("\"{}\"", json_escape(&self.path_source));
        let error_json = match &self.error {
            Some(error) => format!("\"{}\"", json_escape(error)),
            None => "null".to_string(),
        };
        format!(
            "{{\"configured\":{},\"path_source\":{},\"mode_ok\":{},\"seat_count\":{},\"local_only_seat_count\":{},\"error\":{}}}",
            self.configured,
            source_json,
            self.mode_ok,
            self.seat_count,
            self.local_only_seat_count,
            error_json
        )
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct DoctorReport {
    pub schema: &'static str,
    pub product: &'static str,
    pub version: String,
    pub os: String,
    pub arch: String,
    pub binary_path: String,
    pub binary_exists: bool,
    pub elevated: bool,
    pub data_dir: String,
    pub data_dir_writable: bool,
    pub cache_dir: String,
    pub cache_dir_writable: bool,
    pub config_dir: String,
    pub config_dir_writable: bool,
    pub resolved_paths: ResolvedPaths,
    pub soft_params: SoftParams,
    pub environment: EnvSnapshot,
    pub iroh_transport: bool,
    pub sandbox: SandboxDoctorStatus,
    pub provider_vault: ProviderVaultDoctorStatus,
    pub identity_present: bool,
    pub node_id_prefix: Option<String>,
    pub authorized_peer_count: usize,
    pub active_pairing_ticket: bool,
    pub checks: Vec<CheckResult>,
    pub ok: bool,
}

pub(crate) fn json_escape(value: &str) -> String {
    let mut escaped = String::with_capacity(value.len() + 2);
    for ch in value.chars() {
        match ch {
            '"' => escaped.push_str("\\\""),
            '\\' => escaped.push_str("\\\\"),
            '\n' => escaped.push_str("\\n"),
            '\r' => escaped.push_str("\\r"),
            '\t' => escaped.push_str("\\t"),
            control if (control as u32) < 0x20 => {
                escaped.push_str(&format!("\\u{:04x}", control as u32));
            }
            other => escaped.push(other),
        }
    }
    escaped
}

impl DoctorReport {
    pub(crate) fn to_json(&self) -> String {
        let node_id_prefix_json = match &self.node_id_prefix {
            Some(value) => format!("\"{}\"", json_escape(value)),
            None => "null".to_string(),
        };
        let resolved_paths_json = self.resolved_paths.to_json_object();
        let soft_params_json = self.soft_params.to_json_object();
        let sandbox_json = self.sandbox.to_json_object();
        let provider_vault_json = self.provider_vault.to_json_object();
        let checks = self
            .checks
            .iter()
            .map(|check| {
                format!(
                    "{{\"id\":\"{}\",\"ok\":{},\"severity\":\"{}\",\"message\":\"{}\"}}",
                    json_escape(check.id),
                    check.ok,
                    json_escape(check.severity),
                    json_escape(check.message)
                )
            })
            .collect::<Vec<_>>()
            .join(",");

        format!(
            concat!(
                "{{",
                "\"schema\":\"{}\",",
                "\"product\":\"{}\",",
                "\"version\":\"{}\",",
                "\"os\":\"{}\",",
                "\"arch\":\"{}\",",
                "\"binary_path\":\"{}\",",
                "\"binary_exists\":{},",
                "\"elevated\":{},",
                "\"paths\":{{",
                "\"data_dir\":\"{}\",",
                "\"data_dir_writable\":{},",
                "\"cache_dir\":\"{}\",",
                "\"cache_dir_writable\":{},",
                "\"config_dir\":\"{}\",",
                "\"config_dir_writable\":{}",
                "}},",
                "\"resolved_paths\":{},",
                "\"soft_params\":{},",
                "\"environment\":{{",
                "\"http_proxy_present\":{},",
                "\"https_proxy_present\":{},",
                "\"all_proxy_present\":{},",
                "\"no_proxy_present\":{},",
                "\"config_env_present\":{},",
                "\"sensitive_env_count\":{}",
                "}},",
                "\"features\":{{\"iroh_transport\":{}}},",
                "\"sandbox\":{},",
                "\"provider_vault\":{},",
                "\"identity_present\":{},",
                "\"node_id_prefix\":{},",
                "\"authorized_peer_count\":{},",
                "\"active_pairing_ticket\":{},",
                "\"checks\":[{}],",
                "\"ok\":{}",
                "}}"
            ),
            json_escape(self.schema),
            json_escape(self.product),
            json_escape(&self.version),
            json_escape(&self.os),
            json_escape(&self.arch),
            json_escape(&self.binary_path),
            self.binary_exists,
            self.elevated,
            json_escape(&self.data_dir),
            self.data_dir_writable,
            json_escape(&self.cache_dir),
            self.cache_dir_writable,
            json_escape(&self.config_dir),
            self.config_dir_writable,
            resolved_paths_json,
            soft_params_json,
            self.environment.http_proxy_present,
            self.environment.https_proxy_present,
            self.environment.all_proxy_present,
            self.environment.no_proxy_present,
            self.environment.config_env_present,
            self.environment.sensitive_env_count,
            self.iroh_transport,
            sandbox_json,
            provider_vault_json,
            self.identity_present,
            node_id_prefix_json,
            self.authorized_peer_count,
            self.active_pairing_ticket,
            checks,
            self.ok
        )
    }

    pub(crate) fn to_text(&self) -> String {
        let mut out = String::new();
        let soft = self.soft_params.clamped();
        let result = if self.ok { "OK" } else { "FAILED" };
        out.push_str(&format!("abel-hostd doctor ({})\n", self.schema));
        out.push_str(&format!("version: {}\n", self.version));
        out.push_str(&format!("os/arch: {}/{}\n", self.os, self.arch));
        out.push_str(&format!(
            "binary: {} (exists: {})\n",
            self.binary_path, self.binary_exists
        ));
        out.push_str(&format!("elevated: {}\n", self.elevated));
        out.push_str(&format!(
            "data_dir: {} (writable: {})\n",
            self.data_dir, self.data_dir_writable
        ));
        out.push_str(&format!(
            "cache_dir: {} (writable: {})\n",
            self.cache_dir, self.cache_dir_writable
        ));
        out.push_str(&format!(
            "config_dir: {} (writable: {})\n",
            self.config_dir, self.config_dir_writable
        ));
        out.push_str(&format!(
            "resolved_paths: state_dir={} data_dir={} config_dir={} workspace_dir={} doctor_cache_dir={} allowed_roots={} bind_addr={}\n",
            self.resolved_paths.state_dir,
            self.resolved_paths.data_dir,
            self.resolved_paths.config_dir,
            self.resolved_paths.workspace_dir,
            self.resolved_paths.doctor_cache_dir,
            self.resolved_paths.allowed_roots.len(),
            self.resolved_paths.bind_addr
        ));
        out.push_str(&format!(
            "soft_params: default_max_runtime_sec={} max_active_jobs={} max_log_bytes={} default_tail_bytes={} job_gc_max_age_ms={} job_gc_max_total_bytes={}\n",
            soft.default_max_runtime_sec,
            soft.max_active_jobs,
            soft.max_log_bytes,
            soft.default_tail_bytes,
            soft.job_gc_max_age_ms,
            soft.job_gc_max_total_bytes
        ));
        out.push_str(&format!(
            "proxy_env: http={} https={} all={} no={}\n",
            self.environment.http_proxy_present,
            self.environment.https_proxy_present,
            self.environment.all_proxy_present,
            self.environment.no_proxy_present
        ));
        out.push_str(&format!(
            "config_env_present: {}\n",
            self.environment.config_env_present
        ));
        out.push_str(&format!(
            "sensitive_env_count: {}\n",
            self.environment.sensitive_env_count
        ));
        out.push_str(&format!(
            "iroh_transport: {}\n",
            self.iroh_transport
        ));
        out.push_str(&format!(
            "sandbox: bwrap_available={} userns_ok={} bwrap_path={}\n",
            self.sandbox.bwrap_available,
            self.sandbox.userns_ok,
            self.sandbox.bwrap_path.as_deref().unwrap_or("none")
        ));
        if let Some(remediation) = &self.sandbox.remediation {
            out.push_str(&format!("sandbox_remediation: {}\n", remediation));
        }
        out.push_str(&format!(
            "provider_vault: configured={} path_source={} mode_ok={} seat_count={} local_only_seat_count={} error={}\n",
            self.provider_vault.configured,
            self.provider_vault.path_source,
            self.provider_vault.mode_ok,
            self.provider_vault.seat_count,
            self.provider_vault.local_only_seat_count,
            self.provider_vault.error.as_deref().unwrap_or("none")
        ));
        out.push_str(&format!("identity_present: {}\n", self.identity_present));
        out.push_str(&format!(
            "node_id_prefix: {}\n",
            self.node_id_prefix.as_deref().unwrap_or("none")
        ));
        out.push_str(&format!(
            "authorized_peer_count: {}\n",
            self.authorized_peer_count
        ));
        out.push_str(&format!(
            "active_pairing_ticket: {}\n",
            self.active_pairing_ticket
        ));
        out.push_str("checks:\n");
        for check in &self.checks {
            out.push_str(&format!(
                "  - {}: {} [{}] {}\n",
                check.id,
                if check.ok { "ok" } else { "fail" },
                check.severity,
                check.message
            ));
        }
        out.push_str(&format!("result: {}\n", result));
        out
    }
}

#[derive(Debug, Clone, Default)]
struct HostStateSummary {
    identity_present: bool,
    node_id_prefix: Option<String>,
    authorized_peer_count: usize,
    active_pairing_ticket: bool,
}

fn summarize_host_state(config_dir: &Path) -> HostStateSummary {
    #[cfg(feature = "iroh-transport")]
    {
        let identity = crate::identity::summary(config_dir);
        HostStateSummary {
            identity_present: identity.present,
            node_id_prefix: identity.node_id_prefix,
            authorized_peer_count: crate::peers::active_authorized_count(config_dir),
            active_pairing_ticket: crate::pairing::active_session(config_dir),
        }
    }
    #[cfg(not(feature = "iroh-transport"))]
    {
        summarize_host_state_stdlib(config_dir)
    }
}

#[cfg(not(feature = "iroh-transport"))]
fn summarize_host_state_stdlib(config_dir: &Path) -> HostStateSummary {
    let identity_present = config_dir.join("identity.key").is_file();
    let node_id_prefix = if identity_present {
        fs::read_to_string(config_dir.join("identity.pub"))
            .ok()
            .map(|text| text.trim().chars().take(8).collect::<String>())
            .filter(|prefix| !prefix.is_empty() && prefix.chars().all(|c| c.is_ascii_hexdigit()))
    } else {
        None
    };

    let authorized_peer_count = fs::read_to_string(config_dir.join("authorized_peers.json"))
        .map(|raw| count_revoked_false(&raw))
        .unwrap_or(0);

    let active_pairing_ticket = fs::read_to_string(config_dir.join("pairing_session.json"))
        .ok()
        .and_then(|raw| extract_json_u64(&raw, "expires_unix_secs"))
        .map(|expires| {
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|duration| duration.as_secs())
                .unwrap_or(0);
            expires > now
        })
        .unwrap_or(false);

    HostStateSummary {
        identity_present,
        node_id_prefix,
        authorized_peer_count,
        active_pairing_ticket,
    }
}

#[cfg(not(feature = "iroh-transport"))]
fn count_revoked_false(raw: &str) -> usize {
    let mut count = 0usize;
    let mut rest = raw;
    while let Some(index) = rest.find("\"revoked\"") {
        rest = &rest[index + "\"revoked\"".len()..];
        let trimmed = rest.trim_start();
        if let Some(after_colon) = trimmed.strip_prefix(':') {
            if after_colon.trim_start().starts_with("false") {
                count += 1;
            }
        }
    }
    count
}

#[cfg(not(feature = "iroh-transport"))]
fn extract_json_u64(raw: &str, field: &str) -> Option<u64> {
    let needle = format!("\"{field}\"");
    let index = raw.find(&needle)?;
    let rest = raw[index + needle.len()..].trim_start();
    let after_colon = rest.strip_prefix(':')?.trim_start();
    let digits: String = after_colon.chars().take_while(|c| c.is_ascii_digit()).collect();
    if digits.is_empty() {
        None
    } else {
        digits.parse::<u64>().ok()
    }
}

#[cfg(feature = "iroh-transport")]
pub(crate) fn collect_for_config_dir(config_dir: &Path) -> DoctorReport {
    let platform = Platform::current();
    let mut layout = Layout::from_process_env().ok();
    if let Some(active_layout) = layout.as_mut() {
        active_layout.config_dir = config_dir.to_path_buf();
    }
    let binary = env::current_exe().ok();
    let environment = EnvSnapshot::from_process_env();
    let elevated = is_elevated();
    collect_from(platform, layout, binary, elevated, environment)
}

pub(crate) fn collect() -> DoctorReport {
    let platform = Platform::current();
    let layout = Layout::from_process_env().ok();
    let binary = env::current_exe().ok();
    let environment = EnvSnapshot::from_process_env();
    let elevated = is_elevated();
    collect_from(platform, layout, binary, elevated, environment)
}

#[cfg(feature = "agent-sandbox")]
fn collect_provider_vault_status(resolved_paths: &ResolvedPaths) -> ProviderVaultDoctorStatus {
    let workspace = if resolved_paths.workspace_dir.starts_with('<') {
        None
    } else {
        Some(Path::new(&resolved_paths.workspace_dir))
    };
    let allowed: Vec<PathBuf> = resolved_paths
        .allowed_roots
        .iter()
        .map(PathBuf::from)
        .collect();
    let status = crate::provider_vault::diagnose_provider_vault(workspace, &allowed);
    ProviderVaultDoctorStatus {
        configured: status.configured,
        path_source: status.path_source.to_string(),
        mode_ok: status.mode_ok,
        seat_count: status.seat_count,
        local_only_seat_count: status.local_only_seat_count,
        error: status.error,
    }
}

#[cfg(not(feature = "agent-sandbox"))]
fn collect_provider_vault_status(resolved_paths: &ResolvedPaths) -> ProviderVaultDoctorStatus {
    let env_value = |name: &str| -> Option<String> {
        env::var(name)
            .ok()
            .map(|value| value.trim().to_string())
            .filter(|value| !value.is_empty())
    };
    let resolved = if let Some(path) = env_value("ABEL_PROVIDERS_CONFIG") {
        Some((PathBuf::from(path), "env"))
    } else if let Some(xdg) = env_value("XDG_CONFIG_HOME") {
        Some((
            PathBuf::from(xdg)
                .join("abel-hostd")
                .join("providers.json"),
            "default",
        ))
    } else if let Some(home) = env_value("HOME") {
        Some((
            PathBuf::from(home)
                .join(".config")
                .join("abel-hostd")
                .join("providers.json"),
            "default",
        ))
    } else {
        None
    };
    let Some((path, source)) = resolved else {
        return ProviderVaultDoctorStatus {
            configured: false,
            path_source: "none".to_string(),
            mode_ok: false,
            seat_count: 0,
            local_only_seat_count: 0,
            error: None,
        };
    };
    let metadata = match fs::symlink_metadata(&path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            return ProviderVaultDoctorStatus {
                configured: false,
                path_source: source.to_string(),
                mode_ok: false,
                seat_count: 0,
                local_only_seat_count: 0,
                error: None,
            };
        }
        Err(_) => {
            return ProviderVaultDoctorStatus {
                configured: false,
                path_source: source.to_string(),
                mode_ok: false,
                seat_count: 0,
                local_only_seat_count: 0,
                error: Some("failed to inspect providers.json metadata".to_string()),
            };
        }
    };
    let reject = |mode_ok: bool, message: String| ProviderVaultDoctorStatus {
        configured: false,
        path_source: source.to_string(),
        mode_ok,
        seat_count: 0,
        local_only_seat_count: 0,
        error: Some(message),
    };
    if metadata.file_type().is_symlink() {
        return reject(false, "providers.json must not be a symbolic link".to_string());
    }
    if !metadata.file_type().is_file() {
        return reject(false, "providers.json must be a regular file".to_string());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if metadata.permissions().mode() & 0o077 != 0 {
            return reject(
                false,
                "providers.json permissions are too permissive (group/other access is forbidden; use 0600 or 0400)".to_string(),
            );
        }
    }
    if metadata.len() > 256 * 1024 {
        return reject(
            true,
            "providers.json exceeds the 262144 byte limit".to_string(),
        );
    }
    let canonical = match fs::canonicalize(&path) {
        Ok(path) => path,
        Err(_) => return reject(false, "failed to resolve providers.json path".to_string()),
    };
    let mut cursor = canonical.parent();
    while let Some(dir) = cursor {
        if fs::symlink_metadata(dir.join(".git")).is_ok() {
            return reject(
                true,
                "providers.json must be stored outside repositories and workspace directories"
                    .to_string(),
            );
        }
        match dir.parent() {
            Some(parent) if parent != dir => cursor = Some(parent),
            _ => break,
        }
    }
    let mut roots: Vec<&str> = resolved_paths.allowed_roots.iter().map(String::as_str).collect();
    if !resolved_paths.workspace_dir.starts_with('<') {
        roots.push(resolved_paths.workspace_dir.as_str());
    }
    for root in roots {
        let root_path = Path::new(root);
        let resolved_root = fs::canonicalize(root_path).unwrap_or_else(|_| root_path.to_path_buf());
        if canonical.starts_with(&resolved_root) {
            return reject(
                true,
                "providers.json must be stored outside repositories and workspace directories"
                    .to_string(),
            );
        }
    }
    let raw = match fs::read_to_string(&canonical) {
        Ok(raw) => raw,
        Err(_) => return reject(false, "failed to read providers.json".to_string()),
    };
    match stdlib_vault_counts(&raw) {
        Ok((seat_count, local_only_seat_count)) => ProviderVaultDoctorStatus {
            configured: true,
            path_source: source.to_string(),
            mode_ok: true,
            seat_count,
            local_only_seat_count,
            error: None,
        },
        Err(message) => reject(true, message),
    }
}

#[cfg(not(feature = "agent-sandbox"))]
fn stdlib_vault_counts(raw: &str) -> Result<(usize, usize), String> {
    let bytes = raw.as_bytes();
    let mut index = 0usize;
    skip_json_ws(bytes, &mut index);
    if bytes.get(index) != Some(&b'{') {
        return Err("providers.json is not valid JSON".to_string());
    }
    index += 1;
    let mut seat_count = 0usize;
    let mut local_only_seat_count = 0usize;
    let mut saw_seats = false;
    loop {
        skip_json_ws(bytes, &mut index);
        match bytes.get(index) {
            Some(b'}') => break,
            Some(b',') => {
                index += 1;
                continue;
            }
            Some(b'"') => {}
            _ => return Err("providers.json is not valid JSON".to_string()),
        }
        let key = parse_json_string(raw, &mut index)?;
        skip_json_ws(bytes, &mut index);
        if bytes.get(index) != Some(&b':') {
            return Err("providers.json is not valid JSON".to_string());
        }
        index += 1;
        skip_json_ws(bytes, &mut index);
        if key == "seats" {
            if bytes.get(index) != Some(&b'[') {
                return Err("providers.json seats must be an array".to_string());
            }
            saw_seats = true;
            index += 1;
            loop {
                skip_json_ws(bytes, &mut index);
                match bytes.get(index) {
                    Some(b']') => {
                        index += 1;
                        break;
                    }
                    Some(b',') => {
                        index += 1;
                        continue;
                    }
                    Some(b'{') => {}
                    _ => return Err("providers.json is not valid JSON".to_string()),
                }
                let start = index;
                skip_json_value(bytes, raw, &mut index)?;
                let seat_slice = raw
                    .get(start..index)
                    .ok_or_else(|| "providers.json is not valid JSON".to_string())?;
                seat_count += 1;
                if json_string_field(seat_slice, "target_scope").as_deref() == Some("local_only") {
                    local_only_seat_count += 1;
                }
            }
        } else {
            skip_json_value(bytes, raw, &mut index)?;
        }
    }
    if !saw_seats {
        return Err("providers.json seats must be an array".to_string());
    }
    Ok((seat_count, local_only_seat_count))
}

pub(crate) fn collect_from(
    platform: Platform,
    layout: Option<Layout>,
    binary: Option<PathBuf>,
    elevated: bool,
    environment: EnvSnapshot,
) -> DoctorReport {
    let (binary_path, binary_exists) = match binary {
        Some(path) => {
            let resolved = fs::canonicalize(&path).unwrap_or(path);
            let exists = resolved.is_file();
            (resolved, exists)
        }
        None => (PathBuf::from("<unavailable>"), false),
    };

    let host_state = layout
        .as_ref()
        .map(|active_layout| summarize_host_state(&active_layout.config_dir))
        .unwrap_or_default();
    let resolved_paths = resolved_paths_for_layout(layout.as_ref(), None);
    let soft_params = layout
        .as_ref()
        .map(|active_layout| soft_params_for_config_dir(&active_layout.config_dir))
        .unwrap_or_default();
    let (data_dir, cache_dir, config_dir, data_writable, cache_writable, config_writable) =
        match layout {
            Some(layout) => {
                let data_writable = check_writable(&layout.data_dir);
                let cache_writable = check_writable(&layout.cache_dir);
                let config_writable = check_writable(&layout.config_dir);
                (
                    layout.data_dir,
                    layout.cache_dir,
                    layout.config_dir,
                    data_writable,
                    cache_writable,
                    config_writable,
                )
            }
            None => (
                PathBuf::from("<unresolved>"),
                PathBuf::from("<unresolved>"),
                PathBuf::from("<unresolved>"),
                false,
                false,
                false,
            ),
        };

    let iroh_transport = cfg!(feature = "iroh-transport");
    let sandbox = SandboxDoctorStatus::diagnose();
    let provider_vault = collect_provider_vault_status(&resolved_paths);
    let sandbox_ready = sandbox.bwrap_available && sandbox.userns_ok;
    let checks = vec![
        CheckResult {
            id: "os_supported",
            ok: matches!(
                platform,
                Platform::Linux | Platform::Macos | Platform::Windows
            ),
            severity: "error",
            message: "operating system is supported",
        },
        CheckResult {
            id: "binary_present",
            ok: binary_exists,
            severity: "error",
            message: "binary path exists",
        },
        CheckResult {
            id: "data_dir_writable",
            ok: data_writable,
            severity: "error",
            message: "user data directory is writable",
        },
        CheckResult {
            id: "cache_dir_writable",
            ok: cache_writable,
            severity: "error",
            message: "user cache directory is writable",
        },
        CheckResult {
            id: "config_dir_writable",
            ok: config_writable,
            severity: "error",
            message: "user config directory is writable",
        },
        CheckResult {
            id: "not_elevated",
            ok: !elevated,
            severity: "warn",
            message: "running without elevated privileges",
        },
        CheckResult {
            id: "iroh_transport",
            ok: iroh_transport,
            severity: "info",
            message: "iroh-transport feature compile state",
        },
        CheckResult {
            id: "sandbox_bwrap",
            ok: sandbox_ready,
            severity: "warn",
            message: if sandbox_ready {
                "bubblewrap sandbox supports user/network/pid namespaces"
            } else {
                "bubblewrap sandbox unavailable or namespaces restricted; unsandboxed fallback is forbidden"
            },
        },
    ];
    let ok = !checks.iter().any(CheckResult::is_blocking_failure);

    DoctorReport {
        schema: DOCTOR_SCHEMA,
        product: "abel-hostd",
        version: crate::version().to_string(),
        os: env::consts::OS.to_string(),
        arch: env::consts::ARCH.to_string(),
        binary_path: binary_path.to_string_lossy().into_owned(),
        binary_exists,
        elevated,
        data_dir: data_dir.to_string_lossy().into_owned(),
        data_dir_writable: data_writable,
        cache_dir: cache_dir.to_string_lossy().into_owned(),
        cache_dir_writable: cache_writable,
        config_dir: config_dir.to_string_lossy().into_owned(),
        config_dir_writable: config_writable,
        resolved_paths,
        soft_params,
        environment,
        iroh_transport,
        sandbox,
        provider_vault,
        identity_present: host_state.identity_present,
        node_id_prefix: host_state.node_id_prefix,
        authorized_peer_count: host_state.authorized_peer_count,
        active_pairing_ticket: host_state.active_pairing_ticket,
        checks,
        ok,
    }
}

fn check_writable(dir: &Path) -> bool {
    if fs::create_dir_all(dir).is_err() {
        return false;
    }
    let nonce = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    let probe = dir.join(format!(
        ".abel-hostd-doctor-{}-{}.tmp",
        std::process::id(),
        nonce
    ));
    match fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&probe)
    {
        Ok(file) => {
            drop(file);
            let _ = fs::remove_file(&probe);
            true
        }
        Err(_) => false,
    }
}

#[cfg(unix)]
fn is_elevated() -> bool {
    Command::new("id")
        .arg("-u")
        .output()
        .ok()
        .and_then(|output| String::from_utf8(output.stdout).ok())
        .map(|uid| uid.trim() == "0")
        .unwrap_or(false)
}

#[cfg(windows)]
fn is_elevated() -> bool {
    Command::new("whoami")
        .arg("/groups")
        .output()
        .ok()
        .and_then(|output| String::from_utf8(output.stdout).ok())
        .map(|text| text.contains("S-1-16-12288") || text.contains("S-1-16-16384"))
        .unwrap_or(false)
}

#[cfg(not(any(unix, windows)))]
fn is_elevated() -> bool {
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::uninstall::LayoutInputs;

    struct TempTree(PathBuf);

    impl TempTree {
        fn new(tag: &str) -> Self {
            let nonce = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|duration| duration.as_nanos())
                .unwrap_or(0);
            let path = env::temp_dir().join(format!(
                "abel-hostd-doctor-{}-{}-{}.tmp",
                tag,
                std::process::id(),
                nonce
            ));
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for TempTree {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn layout_under(root: &Path) -> Layout {
        let inputs = LayoutInputs {
            home: root.join("home"),
            xdg_data_home: Some(root.join("xdg-data")),
            xdg_cache_home: Some(root.join("xdg-cache")),
            xdg_config_home: Some(root.join("xdg-config")),
            local_app_data: Some(root.join("local-app")),
            app_data: Some(root.join("app-data")),
        };
        Layout::resolve(Platform::Linux, &inputs)
    }

    #[test]
    fn json_escape_handles_control_and_quote_characters() {
        assert_eq!(json_escape("a\"b\\c\nd\te"), "a\\\"b\\\\c\\nd\\te");
        assert_eq!(json_escape("\u{0001}"), "\\u0001");
    }

    #[test]
    fn sensitive_env_names_are_counted_without_values() {
        let pairs = vec![
            ("HTTP_PROXY".to_string(), "http://user:pass@proxy:8080".to_string()),
            ("HTTPS_PROXY".to_string(), "http://user:pass@proxy:8443".to_string()),
            ("ALL_PROXY".to_string(), "socks5://proxy:1080".to_string()),
            ("NO_PROXY".to_string(), "localhost".to_string()),
            ("ABEL_HOSTD_CONFIG".to_string(), "/private/config.toml".to_string()),
            ("ABEL_HOSTD_API_TOKEN".to_string(), "sk-live-sentinel-token-123".to_string()),
            ("AWS_SECRET_ACCESS_KEY".to_string(), "sentinel-secret-key-456".to_string()),
            ("SIGNING_PRIVATE_KEY".to_string(), "sentinel-private-789".to_string()),
            ("UNRELATED".to_string(), "plain".to_string()),
        ];
        let snapshot = EnvSnapshot::from_pairs(pairs);
        assert!(snapshot.http_proxy_present);
        assert!(snapshot.https_proxy_present);
        assert!(snapshot.all_proxy_present);
        assert!(snapshot.no_proxy_present);
        assert!(snapshot.config_env_present);
        assert!(snapshot.sensitive_env_count >= 3);
    }

    #[test]
    fn doctor_report_is_redacted_and_has_stable_json_fields() {
        let tree = TempTree::new("redact");
        let layout = layout_under(&tree.0);
        fs::create_dir_all(&layout.bin_dir).unwrap();
        let binary = layout.bin_dir.join("abel-hostd");
        fs::write(&binary, b"test-binary").unwrap();

        let snapshot = EnvSnapshot::from_pairs(vec![
            (
                "HTTP_PROXY".to_string(),
                "http://alice:proxy-sentinel-pass@proxy.local:8080".to_string(),
            ),
            (
                "ABEL_HOSTD_CONFIG".to_string(),
                "/home/alice/secret-config.toml".to_string(),
            ),
            (
                "ABEL_HOSTD_API_TOKEN".to_string(),
                "sk-live-sentinel-token-123".to_string(),
            ),
            (
                "AWS_SECRET_ACCESS_KEY".to_string(),
                "sentinel-secret-key-456".to_string(),
            ),
            (
                "SIGNING_PRIVATE_KEY".to_string(),
                "sentinel-private-789".to_string(),
            ),
        ]);

        let report = collect_from(
            Platform::Linux,
            Some(layout),
            Some(binary),
            false,
            snapshot,
        );
        assert!(report.ok);
        assert!(report.binary_exists);
        assert!(report.data_dir_writable);
        assert!(report.cache_dir_writable);
        assert!(report.config_dir_writable);

        let json = report.to_json();
        let text = report.to_text();
        assert!(json.starts_with('{'));
        assert!(json.ends_with('}'));
        assert!(json.contains("\"schema\":\"abel-hostd.doctor.v1\""));
        assert!(json.contains("\"product\":\"abel-hostd\""));
        assert!(json.contains("\"features\":{\"iroh_transport\":"));
        assert!(json.contains("\"http_proxy_present\":true"));
        assert!(json.contains("\"checks\":["));
        assert!(json.contains("\"ok\":true"));
        assert!(text.contains("result: OK"));
        assert!(text.contains("http=true"));

        for sentinel in [
            "proxy-sentinel-pass",
            "sk-live-sentinel-token-123",
            "sentinel-secret-key-456",
            "sentinel-private-789",
            "secret-config.toml",
            "alice",
        ] {
            assert!(!json.contains(sentinel), "json leaked {sentinel}");
            assert!(!text.contains(sentinel), "text leaked {sentinel}");
        }
    }

    #[test]
    fn failing_writable_check_marks_report_not_ok() {
        let tree = TempTree::new("failure");
        let blocked = tree.0.join("blocked");
        fs::write(&blocked, b"a file blocks directory creation").unwrap();

        let mut inputs = LayoutInputs {
            home: tree.0.join("home"),
            xdg_data_home: None,
            xdg_cache_home: Some(tree.0.join("xdg-cache")),
            xdg_config_home: Some(tree.0.join("xdg-config")),
            local_app_data: None,
            app_data: None,
        };
        inputs.xdg_data_home = Some(blocked);
        let layout = Layout::resolve(Platform::Linux, &inputs);
        let bin_dir = tree.0.join("bin");
        fs::create_dir_all(&bin_dir).unwrap();
        let binary = bin_dir.join("abel-hostd");
        fs::write(&binary, b"binary").unwrap();

        let report = collect_from(
            Platform::Linux,
            Some(layout),
            Some(binary),
            true,
            EnvSnapshot::from_pairs(Vec::new()),
        );
        assert!(!report.ok);
        assert!(!report.data_dir_writable);
        assert!(report.cache_dir_writable);
        assert!(!report.checks.iter().find(|c| c.id == "data_dir_writable").unwrap().ok);
        // Elevated privilege is a warning only and must not flip `ok` by itself.
        assert!(!report.checks.iter().find(|c| c.id == "not_elevated").unwrap().ok);
    }

    #[cfg(not(feature = "iroh-transport"))]
    #[test]
    fn host_state_summary_is_redacted_without_feature() {
        let tree = TempTree::new("hoststate-stdlib");
        let layout = layout_under(&tree.0);
        fs::create_dir_all(&layout.config_dir).unwrap();
        fs::create_dir_all(&layout.bin_dir).unwrap();
        let binary = layout.bin_dir.join("abel-hostd");
        fs::write(&binary, b"test-binary").unwrap();

        let private_sentinel = "1111111111111111111111111111111111111111111111111111111111111111";
        fs::write(layout.config_dir.join("identity.key"), private_sentinel).unwrap();
        fs::write(
            layout.config_dir.join("identity.pub"),
            "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789\n",
        )
        .unwrap();
        let expires = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs()
            + 120;
        fs::write(
            layout.config_dir.join("authorized_peers.json"),
            format!(
                "{{\"schema\":\"abel-hostd.peers.v1\",\"peers\":[{{\"client_node_id\":\"aa\",\"device_label\":\"phone\",\"paired_at\":\"t\",\"revoked\":false}},{{\"client_node_id\":\"bb\",\"device_label\":\"old\",\"paired_at\":\"t\",\"revoked\": true}}]}}"
            ),
        )
        .unwrap();
        let pair_token_sentinel = "pair-token-sentinel-do-not-print";
        fs::write(
            layout.config_dir.join("pairing_session.json"),
            format!(
                "{{\"schema\":\"abel-hostd.pairing.v1\",\"fingerprint\":\"abcd1234\",\"expires_at\":\"2026-12-19T00:00:00Z\",\"expires_unix_secs\":{expires},\"note\":\"{pair_token_sentinel}\"}}"
            ),
        )
        .unwrap();

        let report = collect_from(
            Platform::Linux,
            Some(layout),
            Some(binary),
            false,
            EnvSnapshot::from_pairs(Vec::new()),
        );
        assert!(report.identity_present);
        assert_eq!(report.node_id_prefix.as_deref(), Some("abcdef01"));
        assert_eq!(report.authorized_peer_count, 1);
        assert!(report.active_pairing_ticket);
        let json = report.to_json();
        let text = report.to_text();
        assert!(json.contains("\"identity_present\":true"));
        assert!(json.contains("\"node_id_prefix\":\"abcdef01\""));
        assert!(json.contains("\"authorized_peer_count\":1"));
        assert!(json.contains("\"active_pairing_ticket\":true"));
        assert!(text.contains("identity_present: true"));
        assert!(!json.contains(private_sentinel));
        assert!(!text.contains(private_sentinel));
        assert!(!json.contains(pair_token_sentinel));
        assert!(!text.contains(pair_token_sentinel));
    }

    #[cfg(feature = "iroh-transport")]
    #[test]
    fn doctor_never_leaks_identity_key_or_pair_token() {
        let tree = TempTree::new("hoststate-feature");
        let layout = layout_under(&tree.0);
        fs::create_dir_all(&layout.config_dir).unwrap();
        fs::create_dir_all(&layout.bin_dir).unwrap();
        let binary = layout.bin_dir.join("abel-hostd");
        fs::write(&binary, b"test-binary").unwrap();

        let identity = crate::identity::HostIdentity::load_or_create(&layout.config_dir).unwrap();
        let private_hex = crate::storage::hex_encode(&identity.secret_key().to_bytes());
        crate::peers::authorize(
            &layout.config_dir,
            &"ab".repeat(32),
            "phone",
            "2026-12-19T00:00:00Z",
        )
        .unwrap();
        let manager = crate::pairing::PairingManager::new();
        let ticket = manager
            .open_ticket(&layout.config_dir, &identity.node_id_string(), 120, None, None)
            .unwrap();

        let report = collect_from(
            Platform::Linux,
            Some(layout),
            Some(binary),
            false,
            EnvSnapshot::from_pairs(Vec::new()),
        );
        assert!(report.identity_present);
        assert_eq!(report.node_id_prefix.as_deref().map(str::len), Some(8));
        assert_eq!(report.authorized_peer_count, 1);
        assert!(report.active_pairing_ticket);
        let json = report.to_json();
        let text = report.to_text();
        let parsed: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed["schema"], "abel-hostd.doctor.v1");
        assert_eq!(parsed["identity_present"], true);
        assert_eq!(parsed["authorized_peer_count"], 1);
        assert_eq!(parsed["active_pairing_ticket"], true);
        assert_eq!(parsed["node_id_prefix"].as_str().unwrap().len(), 8);
        assert!(!json.contains(&private_hex));
        assert!(!text.contains(&private_hex));
        assert!(!json.contains(&ticket.pair_token));
        assert!(!text.contains(&ticket.pair_token));
    }

    #[test]
    fn soft_params_defaults_and_clamp_boundaries() {
        let defaults = SoftParams::default();
        assert_eq!(defaults.default_max_runtime_sec, 1_800);
        assert_eq!(defaults.max_active_jobs, 4);
        assert_eq!(defaults.max_log_bytes, 10 * 1024 * 1024);
        assert_eq!(defaults.default_tail_bytes, 16_384);
        assert_eq!(defaults.job_gc_max_age_ms, 7 * 24 * 60 * 60 * 1_000);
        assert_eq!(defaults.job_gc_max_total_bytes, 200 * 1024 * 1024);
        assert!(!defaults.was_clamped());

        let low = SoftParams {
            default_max_runtime_sec: 0,
            max_active_jobs: 0,
            max_log_bytes: 0,
            default_tail_bytes: 0,
            job_gc_max_age_ms: 0,
            job_gc_max_total_bytes: 0,
        };
        assert!(low.was_clamped());
        let low = low.clamped();
        assert_eq!(low.default_max_runtime_sec, 10);
        assert_eq!(low.max_active_jobs, 1);
        assert_eq!(low.max_log_bytes, 1024 * 1024);
        assert_eq!(low.default_tail_bytes, 1024);
        assert_eq!(low.job_gc_max_age_ms, 24 * 60 * 60 * 1_000);
        assert_eq!(low.job_gc_max_total_bytes, 50 * 1024 * 1024);

        let high = SoftParams {
            default_max_runtime_sec: u64::MAX,
            max_active_jobs: usize::MAX,
            max_log_bytes: u64::MAX,
            default_tail_bytes: usize::MAX,
            job_gc_max_age_ms: u64::MAX,
            job_gc_max_total_bytes: u64::MAX,
        };
        assert!(high.was_clamped());
        let high = high.clamped();
        assert_eq!(high.default_max_runtime_sec, 7_200);
        assert_eq!(high.max_active_jobs, 8);
        assert_eq!(high.max_log_bytes, 64 * 1024 * 1024);
        assert_eq!(high.default_tail_bytes, 32_768);
        assert_eq!(high.job_gc_max_age_ms, 30 * 24 * 60 * 60 * 1_000);
        assert_eq!(high.job_gc_max_total_bytes, 1024 * 1024 * 1024);
    }

    #[test]
    fn soft_params_config_json_is_backward_compatible_and_strictly_clamped() {
        let legacy = r#"{"schema":"abel-hostd.config.v1","label":"old","allowed_dirs":["/tmp/a"],"advertise_addrs":[]}"#;
        assert_eq!(SoftParams::from_config_json(legacy), Ok(SoftParams::default()));

        let partial = r#"{"workspace_dir":"/tmp/ws","soft_params":{"default_max_runtime_sec":45}}"#;
        let parsed = SoftParams::from_config_json(partial).unwrap();
        assert_eq!(parsed.default_max_runtime_sec, 45);
        assert_eq!(parsed.max_active_jobs, 4);
        assert_eq!(parsed.default_tail_bytes, 16_384);

        let extreme = r#"{"soft_params":{"default_max_runtime_sec":1,"max_active_jobs":99,"max_log_bytes":5,"default_tail_bytes":9999999,"job_gc_max_age_ms":1,"job_gc_max_total_bytes":1}}"#;
        let raw = SoftParams::from_config_json(extreme).unwrap();
        assert_eq!(raw.default_max_runtime_sec, 1);
        assert_eq!(raw.max_active_jobs, 99);
        assert!(raw.was_clamped());
        let clamped = raw.clamped();
        assert_eq!(clamped.default_max_runtime_sec, 10);
        assert_eq!(clamped.max_active_jobs, 8);
        assert_eq!(clamped.max_log_bytes, 1024 * 1024);
        assert_eq!(clamped.default_tail_bytes, 32_768);
        assert_eq!(clamped.job_gc_max_age_ms, 24 * 60 * 60 * 1_000);
        assert_eq!(clamped.job_gc_max_total_bytes, 50 * 1024 * 1024);
        let entries = raw.to_json_object();
        assert!(entries.contains("\"max_active_jobs\":{\"effective\":8,\"default\":4,\"min\":1,\"max\":8,\"clamped\":true}"));
        assert!(entries.contains("\"default_tail_bytes\":{\"effective\":32768,\"default\":16384,\"min\":1024,\"max\":32768,\"clamped\":true}"));

        assert!(SoftParams::from_config_json(r#"{"soft_params":{"unknown_key":1}}"#).is_err());
        assert!(SoftParams::from_config_json(r#"{"soft_params":{"max_active_jobs":"4"}}"#).is_err());
        assert!(SoftParams::from_config_json(r#"{"soft_params":{"max_active_jobs":-1}}"#).is_err());
        assert!(SoftParams::from_config_json(r#"{"soft_params":{"max_active_jobs":4.5}}"#).is_err());
        assert!(SoftParams::from_config_json(r#"{"soft_params":{"max_active_jobs":true}}"#).is_err());
        assert!(SoftParams::from_config_json(r#"{"soft_params":{"max_active_jobs":4,"max_active_jobs":5}}"#).is_err());
        assert!(SoftParams::from_config_json(r#"{"soft_params":[]}"#).is_err());
    }

    #[test]
    fn doctor_json_reports_resolved_paths_and_persisted_soft_params() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let previous_ws = env::var_os("ABEL_WORKSPACE_DIR");
        let previous_bind = env::var_os("ABEL_BIND_UDP_ADDR");
        env::remove_var("ABEL_WORKSPACE_DIR");
        env::remove_var("ABEL_BIND_UDP_ADDR");
        let tree = TempTree::new("manifest-paths");
        let layout = layout_under(&tree.0);
        fs::create_dir_all(&layout.config_dir).unwrap();
        let workspace = tree.0.join("configured-workspace");
        fs::create_dir_all(&workspace).unwrap();
        let config = format!(
            "{{\"schema\":\"abel-hostd.config.v1\",\"label\":\"node\",\"allowed_dirs\":[\"{}\"],\"advertise_addrs\":[],\"workspace_dir\":\"{}\",\"soft_params\":{{\"default_max_runtime_sec\":90,\"max_active_jobs\":2,\"max_log_bytes\":2097152,\"default_tail_bytes\":8192,\"job_gc_max_age_ms\":172800000,\"job_gc_max_total_bytes\":67108864}}}}",
            workspace.to_string_lossy().replace('\\', "\\\\"),
            workspace.to_string_lossy().replace('\\', "\\\\")
        );
        fs::write(layout.config_dir.join(HOSTD_CONFIG_FILE), config).unwrap();
        let canonical_workspace = fs::canonicalize(&workspace).unwrap();
        let report = collect_from(
            Platform::Linux,
            Some(layout.clone()),
            None,
            false,
            EnvSnapshot::from_pairs(Vec::new()),
        );
        let json = report.to_json();
        let text = report.to_text();
        assert_eq!(report.soft_params.default_max_runtime_sec, 90);
        assert_eq!(report.soft_params.max_active_jobs, 2);
        assert_eq!(report.resolved_paths.workspace_dir, canonical_workspace.to_string_lossy());
        assert_eq!(report.resolved_paths.config_dir, layout.config_dir.to_string_lossy());
        assert_eq!(report.resolved_paths.state_dir, layout.config_dir.to_string_lossy());
        assert_eq!(report.resolved_paths.data_dir, layout.data_dir.to_string_lossy());
        assert_eq!(report.resolved_paths.doctor_cache_dir, layout.cache_dir.to_string_lossy());
        assert_eq!(report.resolved_paths.allowed_roots.len(), 1);
        assert_eq!(report.resolved_paths.allowed_roots[0], canonical_workspace.to_string_lossy());
        assert_eq!(report.resolved_paths.bind_addr, "127.0.0.1:0");
        assert!(json.contains("\"resolved_paths\":{"));
        assert!(json.contains(&format!("\"workspace_dir\":\"{}\"", canonical_workspace.to_string_lossy())));
        assert!(json.contains("\"allowed_roots_count\":1"));
        assert!(json.contains("\"bind_addr\":\"127.0.0.1:0\""));
        assert!(json.contains("\"soft_params\":{"));
        assert!(json.contains("\"default_max_runtime_sec\":{\"effective\":90,\"default\":1800,\"min\":10,\"max\":7200,\"clamped\":false}"));
        assert!(json.contains("\"max_active_jobs\":{\"effective\":2,\"default\":4,\"min\":1,\"max\":8,\"clamped\":false}"));
        assert!(text.contains("resolved_paths: "));
        assert!(text.contains("soft_params: default_max_runtime_sec=90 max_active_jobs=2"));
        let direct = resolved_paths_for_config_dir(&layout.config_dir);
        assert_eq!(direct.config_dir, layout.config_dir.to_string_lossy());
        assert_eq!(direct.workspace_dir, canonical_workspace.to_string_lossy());
        match previous_ws {
            Some(value) => env::set_var("ABEL_WORKSPACE_DIR", value),
            None => env::remove_var("ABEL_WORKSPACE_DIR"),
        }
        match previous_bind {
            Some(value) => env::set_var("ABEL_BIND_UDP_ADDR", value),
            None => env::remove_var("ABEL_BIND_UDP_ADDR"),
        }
    }

    #[test]
    fn workspace_dir_falls_back_to_env_only_when_config_missing() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let tree = TempTree::new("workspace-env");
        let layout = layout_under(&tree.0);
        fs::create_dir_all(&layout.config_dir).unwrap();
        let workspace = tree.0.join("env-workspace");
        fs::create_dir_all(&workspace).unwrap();
        let previous = env::var_os("ABEL_WORKSPACE_DIR");
        env::set_var("ABEL_WORKSPACE_DIR", &workspace);
        let canonical = fs::canonicalize(&workspace).unwrap();
        assert_eq!(
            workspace_dir_for_config_dir(&layout.config_dir),
            canonical.to_string_lossy()
        );
        let roots = effective_allowed_roots_for_config_dir(&layout.config_dir);
        assert_eq!(roots, vec![canonical.to_string_lossy().into_owned()]);
        let configured = tree.0.join("configured-workspace");
        fs::create_dir_all(&configured).unwrap();
        let raw = format!(
            "{{\"workspace_dir\":\"{}\"}}",
            configured.to_string_lossy().replace('\\', "\\\\")
        );
        fs::write(layout.config_dir.join(HOSTD_CONFIG_FILE), raw).unwrap();
        assert_eq!(
            workspace_dir_for_config_dir(&layout.config_dir),
            fs::canonicalize(&configured).unwrap().to_string_lossy()
        );
        match previous {
            Some(value) => env::set_var("ABEL_WORKSPACE_DIR", value),
            None => env::remove_var("ABEL_WORKSPACE_DIR"),
        }
    }

    #[test]
    fn resolved_paths_reports_bind_addr_env_and_default_127_loopback() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let previous = env::var_os("ABEL_BIND_UDP_ADDR");
        env::remove_var("ABEL_BIND_UDP_ADDR");
        assert_eq!(resolved_bind_addr_summary(), "127.0.0.1:0");
        env::set_var("ABEL_BIND_UDP_ADDR", " 127.0.0.1:41001 ");
        assert_eq!(resolved_bind_addr_summary(), "127.0.0.1:41001");
        env::set_var("ABEL_BIND_UDP_ADDR", "bad-secret-sentinel");
        assert_eq!(resolved_bind_addr_summary(), "invalid");
        match previous {
            Some(value) => env::set_var("ABEL_BIND_UDP_ADDR", value),
            None => env::remove_var("ABEL_BIND_UDP_ADDR"),
        }
    }

    #[cfg(unix)]
    #[test]
    fn doctor_provider_vault_mode_ok_is_false_for_missing_permissive_and_unreadable() {
        use std::os::unix::fs::PermissionsExt;

        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let previous = env::var_os("ABEL_PROVIDERS_CONFIG");
        let root = env::temp_dir().join(format!(
            "abel-doctor-vault-mode-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos()
        ));
        let vault_dir = root.join("vault");
        fs::create_dir_all(&vault_dir).unwrap();
        let resolved = ResolvedPaths {
            state_dir: root.join("state").display().to_string(),
            data_dir: root.join("data").display().to_string(),
            config_dir: root.join("config").display().to_string(),
            workspace_dir: root.join("workspace").display().to_string(),
            doctor_cache_dir: root.join("cache").display().to_string(),
            allowed_roots: Vec::new(),
            bind_addr: "127.0.0.1:0".to_string(),
        };

        // Missing file -> configured=false, mode_ok=false
        let missing = vault_dir.join("missing.json");
        env::set_var("ABEL_PROVIDERS_CONFIG", &missing);
        let status_missing = collect_provider_vault_status(&resolved);
        assert!(!status_missing.configured);
        assert!(!status_missing.mode_ok);

        // Permissive 0644 -> configured=false, mode_ok=false
        let permissive = vault_dir.join("permissive.json");
        fs::write(&permissive, "{}").unwrap();
        fs::set_permissions(&permissive, fs::Permissions::from_mode(0o644)).unwrap();
        env::set_var("ABEL_PROVIDERS_CONFIG", &permissive);
        let status_0644 = collect_provider_vault_status(&resolved);
        assert!(!status_0644.configured);
        assert!(!status_0644.mode_ok);

        // Unreadable 0000 (when not running as root) -> configured=false, mode_ok=false
        if !is_elevated() {
            let unreadable = vault_dir.join("unreadable.json");
            fs::write(&unreadable, "{}").unwrap();
            fs::set_permissions(&unreadable, fs::Permissions::from_mode(0o000)).unwrap();
            env::set_var("ABEL_PROVIDERS_CONFIG", &unreadable);
            let status_unreadable = collect_provider_vault_status(&resolved);
            assert!(!status_unreadable.configured);
            assert!(!status_unreadable.mode_ok);
            fs::set_permissions(&unreadable, fs::Permissions::from_mode(0o600)).unwrap();
        }

        match previous {
            Some(value) => env::set_var("ABEL_PROVIDERS_CONFIG", value),
            None => env::remove_var("ABEL_PROVIDERS_CONFIG"),
        }
        let _ = fs::remove_dir_all(&root);
    }

}
