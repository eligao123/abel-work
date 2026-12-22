#![cfg(feature = "iroh-transport")]

//! End-to-end E1 coverage for the real `extensions/desktop-eye/` package.
//! Exercises HostService RPCs only; all desktop behavior uses the mock backend.

use std::ffi::OsString;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use abel_hostd::rpc::{
    HostService, RpcRequest, RpcResponse, ERR_PREVIEW_MISMATCH, PROTOCOL_VERSION,
};
use serde_json::{json, Value};

const EXT_ID: &str = "desktop-eye";
const EXT_VERSION: &str = "0.1.0";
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
            "abel-hostd-desktop-eye-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        std::fs::create_dir_all(&path).expect("create temp dir");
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

fn next_request_id(prefix: &str) -> String {
    let count = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("{prefix}-{count}")
}

async fn call_rpc(
    service: &HostService,
    tier: &str,
    tool_id: &str,
    args: Value,
    preview_token: Option<&str>,
) -> RpcResponse {
    let request = RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: next_request_id("b2"),
        effect_tier: tier.to_string(),
        tool_id: tool_id.to_string(),
        args,
        deadline_ms: 10_000,
        preview_token: preview_token.map(str::to_string),
    };
    service.execute_rpc(&request).await
}

fn extension_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .expect("workspace root")
        .join("extensions")
        .join("desktop-eye")
}

fn package_files() -> Value {
    let dir = extension_dir();
    let manifest = std::fs::read_to_string(dir.join("extension.json"))
        .expect("read real extension.json");
    let script = std::fs::read_to_string(dir.join("desktop_eye.py"))
        .expect("read real desktop_eye.py");
    json!([
        {
            "path": "extension.json",
            "content": manifest,
            "executable": false,
        },
        {
            "path": "desktop_eye.py",
            "content": script,
            "executable": true,
        },
    ])
}

async fn preview_token(service: &HostService, action: &str, mut args: Value) -> String {
    args.as_object_mut()
        .expect("preview args must be an object")
        .insert("action".to_string(), json!(action));
    let response = call_rpc(service, "dry_run", "ext.preview", args, None).await;
    assert!(
        response.ok,
        "ext.preview failed: code={:?} message={:?} payload={}",
        response.error_code, response.message, response.payload
    );
    assert_eq!(response.payload["action"].as_str(), Some(action));
    response.payload["preview_token"]
        .as_str()
        .expect("preview_token string")
        .to_string()
}

async fn install_extension(service: &HostService) -> Value {
    let stage_args = json!({
        "ext_id": EXT_ID,
        "version": EXT_VERSION,
        "files": package_files(),
    });
    let token = preview_token(service, "ext.stage", stage_args.clone()).await;
    let staged = call_rpc(service, "gated", "ext.stage", stage_args, Some(&token)).await;
    assert!(
        staged.ok,
        "ext.stage failed: code={:?} message={:?} payload={}",
        staged.error_code, staged.message, staged.payload
    );
    assert_eq!(staged.payload["staged_files"], 2);

    let verify_args = json!({ "ext_id": EXT_ID, "version": EXT_VERSION });
    let verified = call_rpc(service, "read_only", "ext.verify", verify_args, None).await;
    assert!(
        verified.ok,
        "ext.verify failed: code={:?} message={:?} payload={}",
        verified.error_code, verified.message, verified.payload
    );
    assert_eq!(verified.payload["effect_tier"].as_str(), Some("gated"));
    assert_eq!(verified.payload["capabilities"], json!(["desktop_read"]));
    let package_sha256 = verified.payload["package_sha256"]
        .as_str()
        .expect("package_sha256 string")
        .to_string();
    assert_eq!(package_sha256.len(), 64);

    let promote_args = json!({
        "ext_id": EXT_ID,
        "version": EXT_VERSION,
        "expected_sha256": package_sha256,
    });
    let token = preview_token(service, "ext.promote", promote_args.clone()).await;
    let promoted = call_rpc(service, "gated", "ext.promote", promote_args, Some(&token)).await;
    assert!(
        promoted.ok,
        "ext.promote failed: code={:?} message={:?} payload={}",
        promoted.error_code, promoted.message, promoted.payload
    );
    assert_eq!(promoted.payload["active_version"].as_str(), Some(EXT_VERSION));
    assert_eq!(promoted.payload["capabilities"], json!(["desktop_read"]));
    verified.payload
}

fn output_of(response: &RpcResponse) -> &Value {
    assert!(
        response.ok,
        "ext.invoke failed: code={:?} message={:?}",
        response.error_code, response.message
    );
    assert_eq!(response.payload["ok"], true);
    assert_eq!(response.payload["exit_code"], 0);
    assert_eq!(response.payload["stderr_truncated"], false);
    &response.payload["output"]
}

async fn invoke_with_preview(service: &HostService, input: Value) -> RpcResponse {
    let invoke_args = json!({ "ext_id": EXT_ID, "input": input });
    let token = preview_token(service, "ext.invoke", invoke_args.clone()).await;
    call_rpc(service, "gated", "ext.invoke", invoke_args, Some(&token)).await
}

fn base64_decode(input: &str) -> Vec<u8> {
    let mut output = Vec::new();
    let mut accumulator: u32 = 0;
    let mut bits: u32 = 0;
    for byte in input.bytes() {
        let value = match byte {
            b'A'..=b'Z' => byte - b'A',
            b'a'..=b'z' => byte - b'a' + 26,
            b'0'..=b'9' => byte - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            b'=' => break,
            b'\r' | b'\n' => continue,
            other => panic!("unexpected base64 byte: {other}"),
        } as u32;
        accumulator = (accumulator << 6) | value;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            output.push(((accumulator >> bits) & 0xFF) as u8);
            accumulator &= if bits == 0 { 0 } else { (1u32 << bits) - 1 };
        }
    }
    output
}

struct EnvGuard {
    saved: Vec<(&'static str, Option<OsString>)>,
}

impl EnvGuard {
    fn new(keys: &[&'static str]) -> Self {
        Self {
            saved: keys
                .iter()
                .map(|key| (*key, std::env::var_os(key)))
                .collect(),
        }
    }

    fn set(&self, key: &str, value: &str) {
        std::env::set_var(key, value);
    }
}

impl Drop for EnvGuard {
    fn drop(&mut self) {
        for (key, old_value) in &self.saved {
            match old_value {
                Some(value) => std::env::set_var(key, value),
                None => std::env::remove_var(key),
            }
        }
    }
}

#[tokio::test]
async fn b2_t1_e1_lifecycle_and_tier1_summary() {
    let host_dir = TempDir::new("b2-t1");
    let service = HostService::new(host_dir.path().to_path_buf(), "a".repeat(64));
    let verified = install_extension(&service).await;
    assert_eq!(verified["capabilities"], json!(["desktop_read"]));
    assert_eq!(verified["effect_tier"].as_str(), Some("gated"));

    let input = json!({
        "mode": "summary",
        "backend": "mock",
        "mock_scene": "normal",
    });
    let invoke_args = json!({ "ext_id": EXT_ID, "input": input });
    let token = preview_token(&service, "ext.invoke", invoke_args.clone()).await;
    assert_eq!(token.len(), 64);
    let response = call_rpc(&service, "gated", "ext.invoke", invoke_args, Some(&token)).await;
    let output = output_of(&response);
    assert_eq!(output["status"].as_str(), Some("ok"));
    assert_eq!(output["mode"].as_str(), Some("summary"));
    assert_eq!(output["backend"].as_str(), Some("mock"));
    let window = &output["active_window"];
    assert_eq!(window["app_name"].as_str(), Some("Mozilla Firefox"));
    assert_eq!(window["app_class"].as_str(), Some("firefox"));
    assert_eq!(
        window["title"].as_str(),
        Some("Example Domain - Mozilla Firefox")
    );
    assert_eq!(window["sensitive"], false);
    assert_eq!(window["capture_allowed"], true);
    assert_eq!(window["redacted_reason"], Value::Null);
    assert_eq!(output["window_count"], 1);
    assert_eq!(output["sensitive_window_count"], 0);
}

#[tokio::test]
async fn b2_t2_preview_token_input_binding_and_replay_rejection() {
    let host_dir = TempDir::new("b2-t2");
    let service = HostService::new(host_dir.path().to_path_buf(), "a".repeat(64));
    install_extension(&service).await;

    let summary_input = json!({
        "mode": "summary",
        "backend": "mock",
        "mock_scene": "normal",
    });
    let summary_args = json!({ "ext_id": EXT_ID, "input": summary_input });
    let token = preview_token(&service, "ext.invoke", summary_args.clone()).await;

    let capture_args = json!({
        "ext_id": EXT_ID,
        "input": {
            "mode": "capture",
            "backend": "mock",
            "mock_scene": "normal",
        },
    });
    let mismatch = call_rpc(&service, "gated", "ext.invoke", capture_args, Some(&token)).await;
    assert!(!mismatch.ok, "capture with summary token must be rejected");
    assert_eq!(
        mismatch.error_code.as_deref(),
        Some(ERR_PREVIEW_MISMATCH)
    );

    let first_use = call_rpc(&service, "gated", "ext.invoke", summary_args.clone(), Some(&token)).await;
    let output = output_of(&first_use);
    assert_eq!(output["status"].as_str(), Some("ok"));

    let replay = call_rpc(&service, "gated", "ext.invoke", summary_args, Some(&token)).await;
    assert!(!replay.ok, "replayed preview token must be rejected");
    assert_eq!(replay.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));
}

#[tokio::test]
async fn b2_t3_capture_sensitive_fail_closed_and_oversize_guard() {
    let host_dir = TempDir::new("b2-t3");
    let service = HostService::new(host_dir.path().to_path_buf(), "a".repeat(64));
    install_extension(&service).await;

    let normal = invoke_with_preview(
        &service,
        json!({ "mode": "capture", "backend": "mock", "mock_scene": "normal" }),
    )
    .await;
    let normal_output = output_of(&normal);
    assert_eq!(normal_output["status"].as_str(), Some("ok"));
    assert_eq!(normal_output["mime_type"].as_str(), Some("image/png"));
    assert_eq!(normal_output["width"], 16);
    assert_eq!(normal_output["height"], 16);
    let encoded = normal_output["image_base64"]
        .as_str()
        .expect("image_base64 string");
    let decoded = base64_decode(encoded);
    assert!(decoded.starts_with(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]));
    assert!(decoded.len() <= 42 * 1024);
    assert_eq!(
        normal_output["byte_len"].as_u64().map(|value| value as usize),
        Some(decoded.len())
    );

    let sensitive = invoke_with_preview(
        &service,
        json!({
            "mode": "capture",
            "backend": "mock",
            "mock_scene": "password_manager",
        }),
    )
    .await;
    let sensitive_output = output_of(&sensitive);
    assert_eq!(sensitive_output["status"].as_str(), Some("denied"));
    assert_eq!(
        sensitive_output["error_code"].as_str(),
        Some("SENSITIVE_WINDOW_DENIED")
    );
    assert_eq!(
        sensitive_output["denied_reason"].as_str(),
        Some("password_manager")
    );
    assert_eq!(sensitive_output["capture_allowed"], false);
    assert_eq!(
        sensitive_output["window"]["title"].as_str(),
        Some("[REDACTED_SENSITIVE_WINDOW]")
    );
    assert_eq!(sensitive_output["window"]["sensitive"], true);
    assert!(sensitive_output.get("image_base64").is_none());
    assert!(!sensitive_output
        .to_string()
        .contains("Passwords - KeePassXC"));

    let oversize = invoke_with_preview(
        &service,
        json!({
            "mode": "capture",
            "backend": "mock",
            "mock_scene": "oversize",
        }),
    )
    .await;
    let oversize_output = output_of(&oversize);
    assert_eq!(oversize_output["status"].as_str(), Some("error"));
    assert_eq!(oversize_output["error_code"].as_str(), Some("CAPTURE_TOO_LARGE"));
    assert_eq!(oversize_output["max_raw_bytes"], 42 * 1024);
    assert!(
        oversize_output["actual_raw_bytes"].as_u64().unwrap_or(0) > 42 * 1024,
        "{oversize_output}"
    );
    assert!(oversize_output.get("image_base64").is_none());
}

#[tokio::test]
async fn b2_t4_desktop_read_env_allowlist_reaches_extension_without_secret_token() {
    let host_dir = TempDir::new("b2-t4");
    let env_guard = EnvGuard::new(&["DISPLAY", "SECRET_TOKEN"]);
    env_guard.set("DISPLAY", ":99");
    env_guard.set("SECRET_TOKEN", "b2-secret-token-value");
    let service = HostService::new(host_dir.path().to_path_buf(), "a".repeat(64));
    install_extension(&service).await;

    let response = invoke_with_preview(
        &service,
        json!({
            "mode": "summary",
            "backend": "mock",
            "mock_scene": "normal",
            "include_env_probe": true,
        }),
    )
    .await;
    let output = output_of(&response);
    assert_eq!(output["status"].as_str(), Some("ok"));
    let probe = &output["env_probe"];
    assert_eq!(probe["allowlisted_present"]["DISPLAY"], true);
    for key in [
        "DISPLAY",
        "WAYLAND_DISPLAY",
        "XDG_RUNTIME_DIR",
        "DBUS_SESSION_BUS_ADDRESS",
        "XAUTHORITY",
    ] {
        assert!(
            probe["allowlisted_present"][key].is_boolean(),
            "missing boolean env probe for {key}: {probe}"
        );
    }
    assert_eq!(probe["non_allowlisted_absent"]["SECRET_TOKEN"], true);
    let rendered = output.to_string();
    assert!(!rendered.contains(":99"), "DISPLAY value leaked: {rendered}");
    assert!(
        !rendered.contains("b2-secret-token-value"),
        "SECRET_TOKEN value leaked: {rendered}"
    );
    drop(env_guard);
}
