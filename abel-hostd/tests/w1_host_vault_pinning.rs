#![cfg(all(unix, feature = "iroh-transport", feature = "agent-sandbox"))]

//! S1/W1-HOST coverage: provider vault security gates, strict loopback
//! enforcement for `local_only` endpoints, secret-free doctor output,
//! StrongBox P-256 SPKI pinning across pairing/revoke/re-pair, and `up.rs`
//! approval + planner mount wiring.

use std::ffi::OsString;
use std::fs;
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use abel_hostd::pairing;
use abel_hostd::peers::{self, register_peer_strongbox_pubkey, RevokeSelector, PEERS_FILE};
use abel_hostd::provider_vault::{
    diagnose_provider_vault, ProviderVault, VaultError, VaultLoadOutcome,
};
use abel_hostd::rpc::{
    HostService, PairRequest, RpcRequest, ERR_INVALID_REQUEST, ERR_PAIR_PERSIST_FAILED,
    ERR_PEER_UNAUTHORIZED, ERR_PLAN_BUS_UNAVAILABLE, PROTOCOL_VERSION, TOOL_APPROVAL_DECIDE,
    TOOL_PLAN_APPROVE,
};
use abel_hostd::sandbox::strongbox::build_p256_spki_b64_from_uncompressed_point;
use abel_hostd::up::mount_agent_sandbox_runtime;
use ring::rand::SystemRandom;
use ring::signature::{EcdsaKeyPair, KeyPair, ECDSA_P256_SHA256_ASN1_SIGNING};
use serde_json::{json, Value};

static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);
static ENV_LOCK: Mutex<()> = Mutex::new(());

struct TempDir {
    path: PathBuf,
}

impl TempDir {
    fn new(label: &str) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = std::env::temp_dir().join(format!(
            "abel-hostd-w1-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        fs::create_dir_all(&path).expect("create temp root");
        Self { path }
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

struct VaultEnvGuard {
    previous: Option<OsString>,
}

impl VaultEnvGuard {
    fn set(path: &Path) -> Self {
        let previous = std::env::var_os("ABEL_PROVIDERS_CONFIG");
        std::env::set_var("ABEL_PROVIDERS_CONFIG", path);
        Self { previous }
    }
}

impl Drop for VaultEnvGuard {
    fn drop(&mut self) {
        match self.previous.take() {
            Some(previous) => std::env::set_var("ABEL_PROVIDERS_CONFIG", previous),
            None => std::env::remove_var("ABEL_PROVIDERS_CONFIG"),
        }
    }
}

fn write_private_file(path: &Path, content: &str, mode: u32) {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).expect("create vault parent");
    }
    fs::write(path, content).expect("write private file");
    fs::set_permissions(path, fs::Permissions::from_mode(mode)).expect("chmod private file");
}

fn cloud_config(secret: &str) -> Value {
    json!({
        "version": 1,
        "seats": [{
            "role": "Architect",
            "provider_id": "cloud-architect",
            "base_url": "https://api.example.com/v1",
            "api_key": secret,
            "model": "example-model",
            "protocol": "openai_chat",
            "target_scope": "cloud_byok",
            "timeout_ms": 30000
        }]
    })
}

fn local_seat_config(base_url: &str) -> Value {
    json!({
        "version": 1,
        "seats": [{
            "role": "Architect",
            "provider_id": "local-architect",
            "base_url": base_url,
            "model": "local-model",
            "protocol": "openai_chat",
            "target_scope": "local_only"
        }]
    })
}

fn generate_pubkey_b64() -> String {
    let rng = SystemRandom::new();
    let pkcs8 = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, &rng)
        .expect("generate P-256 PKCS8");
    let key_pair =
        EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, pkcs8.as_ref(), &rng)
            .expect("load P-256 key pair");
    build_p256_spki_b64_from_uncompressed_point(key_pair.public_key().as_ref())
        .expect("encode SPKI")
}

fn pair_with_key(
    service: &HostService,
    config_dir: &Path,
    host_node_id: &str,
    client_node_id: &str,
    key: Option<&str>,
) -> abel_hostd::rpc::PairResponse {
    let ticket = service
        .pairing()
        .open_ticket(config_dir, host_node_id, 120, None, None)
        .expect("open pairing ticket");
    let request = PairRequest {
        kind: "pair".to_string(),
        protocol_version: PROTOCOL_VERSION,
        pair_token: ticket.pair_token,
        device_label: "w1-tester".to_string(),
        strongbox_pubkey_spki_b64: key.map(str::to_string),
    };
    service.handle_pair(client_node_id, &request)
}

fn find_peer<'a>(config_dir: &Path, client_node_id: &str) -> peers::PeerRecord {
    peers::load(config_dir)
        .expect("load authorized peers")
        .into_iter()
        .find(|peer| peer.client_node_id == client_node_id)
        .expect("peer present")
}

fn rpc_request(request_id: &str, tool_id: &str, effect_tier: &str, args: Value) -> RpcRequest {
    RpcRequest {
        protocol_version: PROTOCOL_VERSION,
        request_id: request_id.to_string(),
        effect_tier: effect_tier.to_string(),
        tool_id: tool_id.to_string(),
        args,
        deadline_ms: 5_000,
        preview_token: None,
    }
}

#[test]
fn provider_vault_rejects_insecure_symlink_and_repo_locations() {
    let root = TempDir::new("vault-paths");
    let outside = root.path.join("outside");
    fs::create_dir_all(&outside).expect("create outside dir");
    let secret = "sk-w1-vault-secret-0001";

    for mode in [0o644u32, 0o640, 0o660] {
        let path = outside.join(format!("providers-{mode:o}.json"));
        write_private_file(&path, &cloud_config(secret).to_string(), mode);
        let error = ProviderVault::load_from_path(&path, None, &[])
            .expect_err("permissive mode must be rejected");
        assert!(matches!(error, VaultError::InsecurePermissions));
        assert!(!error.to_string().contains(secret));
    }

    let good_path = outside.join("providers-0600.json");
    write_private_file(&good_path, &cloud_config(secret).to_string(), 0o600);
    let VaultLoadOutcome::Loaded(vault) =
        ProviderVault::load_from_path(&good_path, None, &[]).expect("0600 vault loads")
    else {
        panic!("expected loaded vault");
    };
    assert_eq!(vault.seats().len(), 1);
    let vault_debug = format!("{:?}", vault);
    let endpoint_debug = format!("{:?}", vault.seats()[0].endpoint);
    assert!(!vault_debug.contains(secret), "vault Debug leaked key");
    assert!(!endpoint_debug.contains(secret), "endpoint Debug leaked key");
    assert!(vault_debug.contains("<redacted>"));
    assert!(endpoint_debug.contains("<redacted>"));

    let readonly_path = outside.join("providers-0400.json");
    write_private_file(&readonly_path, &cloud_config(secret).to_string(), 0o400);
    assert!(ProviderVault::load_from_path(&readonly_path, None, &[])
        .expect("0400 vault loads")
        .is_missing()
        == false);

    let symlink_path = outside.join("providers-link.json");
    symlink(&good_path, &symlink_path).expect("create symlink");
    let symlink_error = ProviderVault::load_from_path(&symlink_path, None, &[])
        .expect_err("symlink must be rejected");
    assert!(matches!(symlink_error, VaultError::SymlinkNotAllowed));

    let repo = root.path.join("repo");
    fs::create_dir_all(repo.join(".git")).expect("create .git marker");
    let repo_vault = repo.join("nested").join("providers.json");
    write_private_file(&repo_vault, &cloud_config(secret).to_string(), 0o600);
    let repo_error = ProviderVault::load_from_path(&repo_vault, Some(&repo), &[])
        .expect_err("vault inside git repo must be rejected");
    assert!(matches!(repo_error, VaultError::InsideRepositoryOrWorkspace));
    let ancestor_error = ProviderVault::load_from_path(&repo_vault, None, &[])
        .expect_err("ancestor .git must reject vault");
    assert!(matches!(
        ancestor_error,
        VaultError::InsideRepositoryOrWorkspace
    ));

    let workspace = root.path.join("workspace");
    let workspace_vault = workspace.join("providers.json");
    write_private_file(&workspace_vault, &cloud_config(secret).to_string(), 0o600);
    let workspace_error = ProviderVault::load_from_path(&workspace_vault, Some(&workspace), &[])
        .expect_err("vault inside workspace must be rejected");
    assert!(matches!(
        workspace_error,
        VaultError::InsideRepositoryOrWorkspace
    ));
    let allow_error =
        ProviderVault::load_from_path(&workspace_vault, None, &[workspace.clone()])
            .expect_err("vault inside allow_dirs must be rejected");
    assert!(matches!(
        allow_error,
        VaultError::InsideRepositoryOrWorkspace
    ));

    let _guard = ENV_LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let env_name = format!("ABEL_W1_VAULT_KEY_{}", std::process::id());
    let env_secret = "sk-w1-env-secret-0002";
    let file_secret = "sk-w1-file-secret-0003";
    std::env::set_var(&env_name, env_secret);
    let priority_path = outside.join("providers-priority.json");
    let priority = json!({
        "version": 1,
        "seats": [{
            "role": "Architect",
            "provider_id": "priority-provider",
            "base_url": "https://api.example.com/v1",
            "api_key_env": env_name,
            "api_key": file_secret,
            "model": "example-model",
            "protocol": "openai_responses",
            "target_scope": "cloud_byok"
        }]
    });
    write_private_file(&priority_path, &priority.to_string(), 0o600);
    let VaultLoadOutcome::Loaded(priority_vault) =
        ProviderVault::load_from_path(&priority_path, None, &[]).expect("priority vault loads")
    else {
        panic!("expected loaded priority vault");
    };
    std::env::remove_var(&env_name);
    assert_eq!(priority_vault.seats()[0].endpoint.api_key, env_secret);
    assert!(!format!("{:?}", priority_vault).contains(env_secret));
    assert!(!format!("{:?}", priority_vault).contains(file_secret));
}

#[test]
fn local_only_endpoints_require_strict_loopback_hosts() {
    let root = TempDir::new("vault-loopback");
    let path = root.path.join("vault").join("providers.json");
    let secret = "sk-w1-local-secret-0004";

    let rejected = [
        "https://api.openai.com/v1",
        "http://192.168.1.10:11434/v1",
        "http://user@127.0.0.1:11434/v1",
        "http://127.0.0.1.evil.example/v1",
        "http://localhost.evil.example/v1",
        "ftp://127.0.0.1/v1",
        "http://127.0.0.1/../v1",
        "http://127.0.0.1:11434/v1\n",
    ];
    for base_url in rejected {
        let mut config = local_seat_config(base_url);
        config["seats"][0]["api_key"] = json!(secret);
        write_private_file(&path, &config.to_string(), 0o600);
        let error = ProviderVault::load_from_path(&path, None, &[])
            .expect_err("non-loopback local_only seat must reject the whole config");
        assert!(!error.to_string().contains(secret));
    }

    let allowed = [
        "http://127.0.0.1:11434/v1",
        "http://[::1]:11434/v1",
        "http://::1:11434/v1",
        "http://localhost:11434/v1",
    ];
    for base_url in allowed {
        write_private_file(&path, &local_seat_config(base_url).to_string(), 0o600);
        let VaultLoadOutcome::Loaded(vault) =
            ProviderVault::load_from_path(&path, None, &[]).expect("loopback seat loads")
        else {
            panic!("expected loaded loopback vault for {base_url}");
        };
        assert_eq!(vault.seats().len(), 1);
        assert_eq!(vault.local_only_seat_count(), 1);
        assert_eq!(vault.seats()[0].endpoint.api_key, "");
    }

    let scout_bad = json!({
        "version": 1,
        "seats": [{
            "role": "Architect",
            "provider_id": "local-architect",
            "base_url": "http://127.0.0.1:11434/v1",
            "model": "local-model",
            "protocol": "openai_chat",
            "target_scope": "local_only"
        }],
        "scout": {
            "provider_id": "local-scout",
            "base_url": "https://api.example.com/v1",
            "model": "scout-model",
            "protocol": "openai_chat",
            "target_scope": "local_only"
        }
    });
    write_private_file(&path, &scout_bad.to_string(), 0o600);
    assert!(ProviderVault::load_from_path(&path, None, &[]).is_err());

    let converger_bad = json!({
        "version": 1,
        "seats": [{
            "role": "Architect",
            "provider_id": "local-architect",
            "base_url": "http://127.0.0.1:11434/v1",
            "model": "local-model",
            "protocol": "openai_chat",
            "target_scope": "local_only"
        }],
        "converger": {
            "provider_id": "local-converger",
            "base_url": "http://10.0.0.5:11434/v1",
            "model": "converger-model",
            "protocol": "openai_chat",
            "target_scope": "local_only"
        }
    });
    write_private_file(&path, &converger_bad.to_string(), 0o600);
    assert!(ProviderVault::load_from_path(&path, None, &[]).is_err());
}

#[test]
fn missing_vault_and_doctor_status_are_secret_free() {
    let root = TempDir::new("vault-missing");
    let missing = root.path.join("missing").join("providers.json");
    assert!(ProviderVault::load_from_path(&missing, None, &[])
        .expect("missing path is not an error")
        .is_missing());

    let _guard = ENV_LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let _env = VaultEnvGuard::set(&missing);
    assert!(ProviderVault::load(None, &[])
        .expect("env path missing is not an error")
        .is_missing());
    let status = diagnose_provider_vault(None, &[]);
    assert!(!status.configured);
    assert_eq!(status.path_source, "env");
    assert!(!status.mode_ok);
    assert_eq!(status.seat_count, 0);
    assert_eq!(status.local_only_seat_count, 0);
    assert_eq!(status.error, None);

    let workspace = root.path.join("workspace");
    fs::create_dir_all(&workspace).expect("create workspace");
    let run_doctor = |override_path: &Path| -> (String, String, Value) {
        let output = Command::new(env!("CARGO_BIN_EXE_abel-hostd"))
            .arg("--doctor")
            .arg("--json")
            .env("HOME", root.path.join("home"))
            .env("XDG_CONFIG_HOME", root.path.join("xdg-config"))
            .env("XDG_DATA_HOME", root.path.join("xdg-data"))
            .env("XDG_CACHE_HOME", root.path.join("xdg-cache"))
            .env("ABEL_WORKSPACE_DIR", &workspace)
            .env("ABEL_PROVIDERS_CONFIG", override_path)
            .env_remove("ABEL_HOSTD_CONFIG")
            .env_remove("ABEL_HOSTD_CONFIG_PATH")
            .output()
            .expect("spawn abel-hostd --doctor --json");
        let stdout = String::from_utf8(output.stdout).expect("doctor stdout utf8");
        let stderr = String::from_utf8(output.stderr).expect("doctor stderr utf8");
        assert!(
            output.status.success(),
            "doctor exited with {:?}; stderr={stderr}",
            output.status.code()
        );
        let parsed: Value = serde_json::from_str(&stdout).expect("doctor stdout JSON");
        (stdout, stderr, parsed)
    };

    let (stdout, stderr, parsed) = run_doctor(&missing);
    assert_eq!(parsed["schema"], "abel-hostd.doctor.v1");
    assert_eq!(parsed["provider_vault"]["configured"], false);
    assert_eq!(parsed["provider_vault"]["path_source"], "env");
    assert_eq!(parsed["provider_vault"]["mode_ok"], false);
    assert_eq!(parsed["provider_vault"]["seat_count"], 0);
    assert_eq!(parsed["provider_vault"]["local_only_seat_count"], 0);
    assert!(parsed["provider_vault"]["error"].is_null());
    assert!(!stdout.contains("sk-w1-doctor-secret"));
    assert!(!stderr.contains("sk-w1-doctor-secret"));

    let secret = "sk-w1-doctor-secret-0005";
    let configured_path = root.path.join("vault").join("providers.json");
    let configured = json!({
        "version": 1,
        "seats": [
            {
                "role": "Architect",
                "provider_id": "local-architect",
                "base_url": "http://127.0.0.1:11434/v1",
                "model": "local-model",
                "protocol": "openai_chat",
                "target_scope": "local_only"
            },
            {
                "role": "RedTeam",
                "provider_id": "cloud-redteam",
                "base_url": "https://api.example.com/v1",
                "api_key": secret,
                "model": "cloud-model",
                "protocol": "openai_responses",
                "target_scope": "cloud_byok"
            }
        ]
    });
    write_private_file(&configured_path, &configured.to_string(), 0o600);
    let _configured_env = VaultEnvGuard::set(&configured_path);
    let (stdout, stderr, parsed) = run_doctor(&configured_path);
    assert_eq!(parsed["provider_vault"]["configured"], true);
    assert_eq!(parsed["provider_vault"]["path_source"], "env");
    assert_eq!(parsed["provider_vault"]["mode_ok"], true);
    assert_eq!(parsed["provider_vault"]["seat_count"], 2);
    assert_eq!(parsed["provider_vault"]["local_only_seat_count"], 1);
    assert!(parsed["provider_vault"]["error"].is_null());
    assert!(!stdout.contains(secret), "doctor stdout leaked API key");
    assert!(!stderr.contains(secret), "doctor stderr leaked API key");
}

#[test]
fn strongbox_pubkey_pinning_is_persistent_idempotent_and_rebindable_after_revoke() {
    let root = TempDir::new("strongbox-pin");
    let config_dir = root.path.join("host");
    fs::create_dir_all(&config_dir).expect("create host config dir");
    let host_node_id = "a".repeat(64);
    let client_node_id = "b".repeat(64);
    let service = HostService::new(config_dir.clone(), host_node_id.clone());
    let key_one = generate_pubkey_b64();
    let key_two = generate_pubkey_b64();
    assert_ne!(key_one, key_two);

    let first = pair_with_key(
        &service,
        &config_dir,
        &host_node_id,
        &client_node_id,
        Some(&key_one),
    );
    assert!(first.ok, "initial pair failed: {:?}", first.error_code);
    let stored = find_peer(&config_dir, &client_node_id);
    assert_eq!(stored.strongbox_pubkey_spki_b64.as_deref(), Some(key_one.as_str()));
    assert!(!stored.revoked);
    assert!(config_dir.join(PEERS_FILE).exists());

    let same_registration =
        register_peer_strongbox_pubkey(&config_dir, &client_node_id, &key_one)
            .expect("same key registration is idempotent");
    assert_eq!(
        same_registration.strongbox_pubkey_spki_b64.as_deref(),
        Some(key_one.as_str())
    );
    let same_pair = pair_with_key(
        &service,
        &config_dir,
        &host_node_id,
        &client_node_id,
        Some(&key_one),
    );
    assert!(same_pair.ok, "same-key re-pair must be idempotent");
    assert_eq!(
        find_peer(&config_dir, &client_node_id)
            .strongbox_pubkey_spki_b64
            .as_deref(),
        Some(key_one.as_str())
    );

    assert!(register_peer_strongbox_pubkey(&config_dir, &client_node_id, &key_two).is_err());
    let conflicting_pair = pair_with_key(
        &service,
        &config_dir,
        &host_node_id,
        &client_node_id,
        Some(&key_two),
    );
    assert!(!conflicting_pair.ok);
    assert_eq!(
        conflicting_pair.error_code.as_deref(),
        Some(ERR_PAIR_PERSIST_FAILED)
    );
    assert_eq!(
        find_peer(&config_dir, &client_node_id)
            .strongbox_pubkey_spki_b64
            .as_deref(),
        Some(key_one.as_str()),
        "different key must never overwrite the pinned key"
    );
    assert!(!pairing::active_session(&config_dir));

    let revoked = peers::revoke(&config_dir, RevokeSelector::One(&client_node_id))
        .expect("revoke paired peer");
    assert_eq!(revoked.changed, 1);
    assert!(find_peer(&config_dir, &client_node_id).revoked);

    let rebound = pair_with_key(
        &service,
        &config_dir,
        &host_node_id,
        &client_node_id,
        Some(&key_two),
    );
    assert!(rebound.ok, "re-pair after revoke must accept the new key");
    let rebound_peer = find_peer(&config_dir, &client_node_id);
    assert!(!rebound_peer.revoked);
    assert_eq!(
        rebound_peer.strongbox_pubkey_spki_b64.as_deref(),
        Some(key_two.as_str())
    );

    let retained = pair_with_key(&service, &config_dir, &host_node_id, &client_node_id, None);
    assert!(retained.ok);
    assert_eq!(
        find_peer(&config_dir, &client_node_id)
            .strongbox_pubkey_spki_b64
            .as_deref(),
        Some(key_two.as_str()),
        "re-pairing without a key must not clear the pinned key"
    );

    let invalid_ticket = service
        .pairing()
        .open_ticket(&config_dir, &host_node_id, 120, None, None)
        .expect("open invalid-key ticket");
    let invalid_request = PairRequest {
        kind: "pair".to_string(),
        protocol_version: PROTOCOL_VERSION,
        pair_token: invalid_ticket.pair_token,
        device_label: "w1-tester".to_string(),
        strongbox_pubkey_spki_b64: Some("not-a-valid-p256-spki".to_string()),
    };
    let invalid_response = service.handle_pair(&client_node_id, &invalid_request);
    assert!(!invalid_response.ok);
    assert_eq!(
        invalid_response.error_code.as_deref(),
        Some(ERR_INVALID_REQUEST)
    );
    assert_eq!(
        find_peer(&config_dir, &client_node_id)
            .strongbox_pubkey_spki_b64
            .as_deref(),
        Some(key_two.as_str())
    );
    service.pairing().cancel_active(&config_dir);
}

#[tokio::test]
async fn up_mount_wires_approval_and_planner_into_manifest() {
    let root = TempDir::new("up-mount");
    let state_dir = root.path.join("state");
    let workspace_dir = root.path.join("workspace");
    fs::create_dir_all(&state_dir).expect("create state dir");
    fs::create_dir_all(&workspace_dir).expect("create workspace dir");
    let vault_path = root.path.join("vault").join("providers.json");
    let config = json!({
        "version": 1,
        "scout": {
            "provider_id": "local-scout",
            "base_url": "http://127.0.0.1:11434/v1",
            "model": "scout-model",
            "protocol": "openai_chat",
            "target_scope": "local_only"
        },
        "converger": {
            "provider_id": "local-converger",
            "base_url": "http://[::1]:11434/v1",
            "model": "converger-model",
            "protocol": "anthropic",
            "target_scope": "local_only"
        },
        "seats": [
            {
                "role": "Architect",
                "provider_id": "local-architect",
                "base_url": "http://127.0.0.1:11434/v1",
                "model": "architect-model",
                "protocol": "openai_chat",
                "target_scope": "local_only"
            },
            {
                "role": "RedTeam",
                "provider_id": "local-redteam",
                "base_url": "http://localhost:11434/v1",
                "model": "redteam-model",
                "protocol": "anthropic",
                "target_scope": "local_only"
            }
        ],
        "token_budget_limit": 5000
    });
    write_private_file(&vault_path, &config.to_string(), 0o600);

    let _guard = ENV_LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let _env = VaultEnvGuard::set(&vault_path);
    let host_node_id = "c".repeat(64);
    let service = HostService::new(state_dir.clone(), host_node_id.clone());
    let mounted = mount_agent_sandbox_runtime(&service, &state_dir, &workspace_dir, &[])
        .expect("mount runtime");
    assert!(mounted.is_some(), "valid vault must attach planner");
    assert!(state_dir.join("abel_hostd.db").exists());

    let manifest = service
        .execute_rpc(&rpc_request("w1-manifest", "host.manifest", "read_only", json!({})))
        .await;
    assert!(manifest.ok, "host.manifest failed: {:?}", manifest.error_code);
    let rpcs = manifest.payload["rpcs"].as_array().expect("manifest rpcs array");
    for tool in [
        TOOL_APPROVAL_DECIDE,
        "approval.subscribe",
        "plan.start",
        "plan.subscribe",
        TOOL_PLAN_APPROVE,
    ] {
        assert!(
            rpcs.iter().any(|entry| entry["tool_id"] == tool),
            "manifest missing {tool}: {rpcs:?}"
        );
    }

    let unpaired_peer = "9".repeat(64);
    let approval_response = service
        .execute_rpc_for_peer(
            Some(&unpaired_peer),
            &rpc_request(
                "w1-approval-attached",
                TOOL_APPROVAL_DECIDE,
                "gated",
                json!({
                    "approval_id": "appr-missing",
                    "decision": "approve",
                    "nonce": "nonce-w1",
                    "expires_at_ms": 1_800_000_120_000i64,
                    "signature_der_b64": "AA=="
                }),
            ),
        )
        .await;
    assert_eq!(
        approval_response.error_code.as_deref(),
        Some(ERR_PEER_UNAUTHORIZED),
        "approval bus must be attached (not APPROVAL_BUS_UNAVAILABLE)"
    );
    let plan_response = service
        .execute_rpc_for_peer(
            Some(&unpaired_peer),
            &rpc_request(
                "w1-plan-attached",
                TOOL_PLAN_APPROVE,
                "gated",
                json!({
                    "plan_id": "plan-missing",
                    "approval_id": "appr-missing",
                    "decision": "approve",
                    "nonce": "nonce-w1",
                    "expires_at_ms": 1_800_000_120_000i64,
                    "signature_der_b64": "AA=="
                }),
            ),
        )
        .await;
    assert_eq!(
        plan_response.error_code.as_deref(),
        Some(ERR_PEER_UNAUTHORIZED),
        "planner bus must be attached (not PLAN_BUS_UNAVAILABLE)"
    );
    drop(_env);

    // Missing vault: approval stays mounted, planner remains fail-closed.
    let missing_root = TempDir::new("up-missing");
    let missing_state = missing_root.path.join("state");
    let missing_workspace = missing_root.path.join("workspace");
    fs::create_dir_all(&missing_state).expect("create missing state");
    fs::create_dir_all(&missing_workspace).expect("create missing workspace");
    let missing_vault = missing_root.path.join("vault").join("providers.json");
    let _missing_env = VaultEnvGuard::set(&missing_vault);
    let missing_service = HostService::new(missing_state.clone(), "d".repeat(64));
    let missing_mounted = mount_agent_sandbox_runtime(
        &missing_service,
        &missing_state,
        &missing_workspace,
        &[],
    )
    .expect("missing vault still mounts approval bus");
    assert!(missing_mounted.is_none());
    let missing_plan = missing_service
        .execute_rpc_for_peer(
            Some(&unpaired_peer),
            &rpc_request(
                "w1-plan-unattached",
                TOOL_PLAN_APPROVE,
                "gated",
                json!({
                    "plan_id": "plan-missing",
                    "approval_id": "appr-missing",
                    "decision": "approve",
                    "nonce": "nonce-w1",
                    "expires_at_ms": 1_800_000_120_000i64,
                    "signature_der_b64": "AA=="
                }),
            ),
        )
        .await;
    assert_eq!(
        missing_plan.error_code.as_deref(),
        Some(ERR_PLAN_BUS_UNAVAILABLE),
        "planner must stay fail-closed when providers.json is missing"
    );

    // Invalid vault: mount fails closed without leaking the API key.
    let invalid_root = TempDir::new("up-invalid");
    let invalid_state = invalid_root.path.join("state");
    let invalid_workspace = invalid_root.path.join("workspace");
    fs::create_dir_all(&invalid_state).expect("create invalid state");
    fs::create_dir_all(&invalid_workspace).expect("create invalid workspace");
    let invalid_vault = invalid_root.path.join("vault").join("providers.json");
    let secret = "sk-w1-invalid-secret-0006";
    write_private_file(&invalid_vault, &cloud_config(secret).to_string(), 0o644);
    let _invalid_env = VaultEnvGuard::set(&invalid_vault);
    let invalid_service = HostService::new(invalid_state.clone(), "e".repeat(64));
    let error = mount_agent_sandbox_runtime(
        &invalid_service,
        &invalid_state,
        &invalid_workspace,
        &[],
    )
    .expect_err("permissive vault must fail startup");
    assert!(!error.contains(secret), "startup error leaked API key");
}

#[test]
fn doctor_reports_mode_ok_false_for_missing_0644_and_unreadable_vault() {
    use std::os::unix::fs::PermissionsExt;

    let _guard = ENV_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let root = TempDir::new("doctor-mode-ok");
    let vault_dir = root.path.join("vault");
    fs::create_dir_all(&vault_dir).expect("create vault dir");

    // Missing vault
    let missing_path = vault_dir.join("missing.json");
    let _missing_env = VaultEnvGuard::set(&missing_path);
    let missing = abel_hostd::provider_vault::diagnose_provider_vault(None, &[]);
    assert!(!missing.configured);
    assert!(!missing.mode_ok);
    drop(_missing_env);

    // 0644 permissive vault
    let perm_path = vault_dir.join("perm.json");
    write_private_file(&perm_path, &cloud_config("sk-w1-mode-0644").to_string(), 0o644);
    let _perm_env = VaultEnvGuard::set(&perm_path);
    let perm = abel_hostd::provider_vault::diagnose_provider_vault(None, &[]);
    assert!(!perm.configured);
    assert!(!perm.mode_ok);
    assert!(perm.error.as_deref().unwrap_or("").contains("permissions"));
    drop(_perm_env);

    // Unreadable 0000 vault (skipped if running as root)
    let unread_path = vault_dir.join("unreadable.json");
    write_private_file(&unread_path, &cloud_config("sk-w1-mode-0000").to_string(), 0o000);
    let _unread_env = VaultEnvGuard::set(&unread_path);
    let unread = abel_hostd::provider_vault::diagnose_provider_vault(None, &[]);
    assert!(!unread.configured);
    assert!(!unread.mode_ok);
    let _ = fs::set_permissions(&unread_path, fs::Permissions::from_mode(0o600));
}

#[test]
fn provider_vault_normalizes_base_url_and_accepts_case_insensitive_roles() {
    let root = TempDir::new("normalize-roles");
    let vault_path = root.path.join("providers.json");

    // Mixed-case & snake_case roles + trailing slashes / `/v1` + `/v1beta` preservation
    let config = json!({
        "version": 1,
        "seats": [
            {
                "role": "architect",
                "provider_id": "arch",
                "base_url": "  https://api.example.com/v1/  ",
                "api_key": "sk-w1-norm-arch",
                "model": "m1",
                "protocol": "openai_chat",
                "target_scope": "cloud_byok"
            },
            {
                "role": "red_team",
                "provider_id": "rt",
                "base_url": "https://api.example.com/v1beta/",
                "api_key": "sk-w1-norm-rt",
                "model": "m2",
                "protocol": "openai_chat",
                "target_scope": "cloud_byok"
            },
            {
                "role": "REALITY_CHECK",
                "provider_id": "rc",
                "base_url": "http://127.0.0.1:18080/v1///",
                "api_key": "local-only-stub",
                "model": "m3",
                "protocol": "openai_chat",
                "target_scope": "local_only"
            }
        ]
    });
    write_private_file(&vault_path, &config.to_string(), 0o600);
    let loaded = match ProviderVault::load_from_path(&vault_path, None, &[]).expect("load vault") {
        VaultLoadOutcome::Loaded(vault) => vault,
        VaultLoadOutcome::Missing => panic!("expected loaded vault"),
    };
    let seats = loaded.seats();
    assert_eq!(seats.len(), 3);
    assert_eq!(seats[0].role, "Architect");
    assert_eq!(seats[0].endpoint.base_url, "https://api.example.com");
    assert_eq!(seats[1].role, "RedTeam");
    assert_eq!(seats[1].endpoint.base_url, "https://api.example.com/v1beta");
    assert_eq!(seats[2].role, "RealityCheck");
    assert_eq!(seats[2].endpoint.base_url, "http://127.0.0.1:18080");

    // Duplicate normalized roles rejected
    let dup_config = json!({
        "version": 1,
        "seats": [
            {
                "role": "architect",
                "provider_id": "a1",
                "base_url": "https://api.example.com",
                "api_key": "sk-dup-1",
                "model": "m1",
                "protocol": "openai_chat",
                "target_scope": "cloud_byok"
            },
            {
                "role": "Architect",
                "provider_id": "a2",
                "base_url": "https://api.example.com",
                "api_key": "sk-dup-2",
                "model": "m2",
                "protocol": "openai_chat",
                "target_scope": "cloud_byok"
            }
        ]
    });
    let dup_path = root.path.join("dup.json");
    write_private_file(&dup_path, &dup_config.to_string(), 0o600);
    assert!(ProviderVault::load_from_path(&dup_path, None, &[]).is_err());

    // Unknown role rejected fail-closed
    let bad_role = json!({
        "version": 1,
        "seats": [
            {
                "role": "auditor",
                "provider_id": "a1",
                "base_url": "https://api.example.com",
                "api_key": "sk-bad-role",
                "model": "m1",
                "protocol": "openai_chat",
                "target_scope": "cloud_byok"
            }
        ]
    });
    let bad_role_path = root.path.join("bad_role.json");
    write_private_file(&bad_role_path, &bad_role.to_string(), 0o600);
    assert!(ProviderVault::load_from_path(&bad_role_path, None, &[]).is_err());

    // local_only non-loopback with /v1/ suffix still rejected fail-closed
    let bad_local = json!({
        "version": 1,
        "seats": [
            {
                "role": "realitycheck",
                "provider_id": "bad_local",
                "base_url": "https://example.com/v1/",
                "api_key": "local-only",
                "model": "m1",
                "protocol": "openai_chat",
                "target_scope": "local_only"
            }
        ]
    });
    let bad_local_path = root.path.join("bad_local.json");
    write_private_file(&bad_local_path, &bad_local.to_string(), 0o600);
    assert!(ProviderVault::load_from_path(&bad_local_path, None, &[]).is_err());
}
