//! Persistent Ed25519 host identity. The private key lives only in the
//! user-scoped config directory with Unix mode 0600 and is never logged.

use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};

use iroh::{EndpointId, SecretKey};

use crate::storage::{atomic_write, hex_decode, hex_encode};

pub const IDENTITY_KEY_FILE: &str = "identity.key";
pub const IDENTITY_PUB_FILE: &str = "identity.pub";
pub const NODE_ID_PREFIX_LEN: usize = 8;

/// Host identity loaded from disk. `Debug` is hand-written so accidental
/// formatting can never reveal private key material.
pub struct HostIdentity {
    secret_key: SecretKey,
    node_id: EndpointId,
}

impl fmt::Debug for HostIdentity {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("HostIdentity")
            .field("node_id_prefix", &self.node_id_prefix())
            .field("secret_key", &"<redacted>")
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IdentitySummary {
    pub present: bool,
    pub node_id_prefix: Option<String>,
}

impl HostIdentity {
    pub fn load_or_create(config_dir: &Path) -> Result<Self, String> {
        fs::create_dir_all(config_dir)
            .map_err(|_| "failed to create config directory".to_string())?;
        let key_path = config_dir.join(IDENTITY_KEY_FILE);
        if key_path.is_file() {
            let identity = Self::load_existing(config_dir)?;
            identity.ensure_public_file(config_dir)?;
            return Ok(identity);
        }

        let secret_key = SecretKey::generate();
        let encoded = format!("{}\n", hex_encode(&secret_key.to_bytes()));
        atomic_write(&key_path, encoded.as_bytes(), 0o600)?;
        let identity = Self {
            node_id: secret_key.public(),
            secret_key,
        };
        identity.ensure_public_file(config_dir)?;
        Ok(identity)
    }

    pub fn load_existing(config_dir: &Path) -> Result<Self, String> {
        let key_path = config_dir.join(IDENTITY_KEY_FILE);
        let raw = fs::read_to_string(&key_path)
            .map_err(|_| "failed to read identity.key".to_string())?;
        let decoded = hex_decode(&raw)
            .ok_or_else(|| "identity.key contains invalid encoding".to_string())?;
        let key_bytes: [u8; 32] = decoded
            .try_into()
            .map_err(|_| "identity.key has an invalid length".to_string())?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&key_path, fs::Permissions::from_mode(0o600))
                .map_err(|_| "failed to enforce identity.key permissions".to_string())?;
        }
        let secret_key = SecretKey::from_bytes(&key_bytes);
        let node_id = secret_key.public();
        Ok(Self {
            secret_key,
            node_id,
        })
    }

    fn ensure_public_file(&self, config_dir: &Path) -> Result<(), String> {
        let pub_path = config_dir.join(IDENTITY_PUB_FILE);
        let expected = format!("{}\n", self.node_id);
        let matches = fs::read_to_string(&pub_path)
            .map(|existing| existing.trim() == self.node_id.to_string())
            .unwrap_or(false);
        if !matches {
            atomic_write(&pub_path, expected.as_bytes(), 0o644)?;
        }
        Ok(())
    }

    pub fn secret_key(&self) -> &SecretKey {
        &self.secret_key
    }

    pub fn node_id(&self) -> EndpointId {
        self.node_id
    }

    pub fn node_id_string(&self) -> String {
        self.node_id.to_string()
    }

    pub fn node_id_prefix(&self) -> String {
        short_node_id(&self.node_id_string())
    }
}

pub fn short_node_id(node_id: &str) -> String {
    node_id.chars().take(NODE_ID_PREFIX_LEN).collect()
}

/// Reads only the public prefix and presence flag, without creating or
/// modifying files. Missing or corrupt identity state yields `present` when
/// the private key file exists, with no prefix.
pub fn summary(config_dir: &Path) -> IdentitySummary {
    let key_path = config_dir.join(IDENTITY_KEY_FILE);
    let present = key_path.is_file();
    if !present {
        return IdentitySummary {
            present: false,
            node_id_prefix: None,
        };
    }
    let prefix = HostIdentity::load_existing(config_dir)
        .ok()
        .map(|identity| identity.node_id_prefix())
        .filter(|value| !value.is_empty());
    IdentitySummary {
        present: true,
        node_id_prefix: prefix,
    }
}

pub fn config_dir() -> Result<PathBuf, String> {
    crate::uninstall::Layout::from_process_env()
        .map(|layout| layout.config_dir)
        .map_err(|_| "failed to resolve the user config directory".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_config_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        std::env::temp_dir().join(format!(
            "abel-hostd-identity-{label}-{}-{nonce}",
            std::process::id()
        ))
    }

    #[test]
    fn creates_persists_and_reloads_same_node_id() {
        let dir = temp_config_dir("persist");
        let first = HostIdentity::load_or_create(&dir).unwrap();
        let second = HostIdentity::load_or_create(&dir).unwrap();
        assert_eq!(first.node_id(), second.node_id());
        assert!(dir.join(IDENTITY_KEY_FILE).is_file());
        assert!(dir.join(IDENTITY_PUB_FILE).is_file());

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(dir.join(IDENTITY_KEY_FILE))
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o600);
        }
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn debug_output_and_summary_never_contain_private_key() {
        let dir = temp_config_dir("redact");
        let identity = HostIdentity::load_or_create(&dir).unwrap();
        let private_hex = hex_encode(&identity.secret_key().to_bytes());
        let rendered = format!("{identity:?}");
        assert!(!rendered.contains(&private_hex));
        assert!(rendered.contains("<redacted>"));
        assert!(rendered.contains(&identity.node_id_prefix()));

        let summary = summary(&dir);
        assert!(summary.present);
        let prefix = summary.node_id_prefix.unwrap();
        assert_eq!(prefix.len(), NODE_ID_PREFIX_LEN);
        assert!(!identity.node_id_string().starts_with(&private_hex));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn missing_identity_summary_is_safe() {
        let dir = temp_config_dir("missing");
        let summary = summary(&dir);
        assert!(!summary.present);
        assert!(summary.node_id_prefix.is_none());
    }

    #[test]
    fn abel_data_dir_override_is_shared_by_identity_doctor_and_uninstall() {
        let _guard = crate::uninstall::ENV_LOCK
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let base = temp_config_dir("data-dir-shared");
        fs::create_dir_all(&base).unwrap();
        let previous = std::env::var_os("ABEL_DATA_DIR");
        std::env::set_var("ABEL_DATA_DIR", &base);

        let layout = crate::uninstall::Layout::from_process_env().unwrap();
        assert_eq!(layout.data_dir, base);
        assert_eq!(layout.config_dir, base);
        assert_eq!(config_dir().unwrap(), base);

        let identity = HostIdentity::load_or_create(&config_dir().unwrap()).unwrap();
        assert_eq!(identity.node_id(), identity.node_id());
        assert!(base.join(IDENTITY_KEY_FILE).is_file());
        assert!(base.join(IDENTITY_PUB_FILE).is_file());

        let platform = crate::uninstall::Platform::current();
        let doctor = crate::doctor::collect_from(
            platform,
            Some(crate::uninstall::Layout::from_process_env().unwrap()),
            None,
            false,
            crate::doctor::EnvSnapshot::from_pairs(Vec::<(String, String)>::new()),
        );
        assert_eq!(doctor.data_dir, base.to_string_lossy());
        assert_eq!(doctor.config_dir, base.to_string_lossy());
        assert!(doctor.identity_present);
        assert_eq!(doctor.resolved_paths.data_dir, base.to_string_lossy());
        assert_eq!(doctor.resolved_paths.config_dir, base.to_string_lossy());

        #[cfg(feature = "iroh-transport")]
        {
            let feature_doctor = crate::doctor::collect_for_config_dir(&base);
            assert_eq!(feature_doctor.data_dir, base.to_string_lossy());
            assert_eq!(feature_doctor.config_dir, base.to_string_lossy());
            assert!(feature_doctor.identity_present);
        }

        let report = crate::uninstall::run(true, true).unwrap();
        let data_action = report
            .actions
            .iter()
            .find(|action| action.id == "data_dir")
            .unwrap();
        let config_action = report
            .actions
            .iter()
            .find(|action| action.id == "config_dir")
            .unwrap();
        assert_eq!(data_action.path, base.to_string_lossy());
        assert_eq!(config_action.path, base.to_string_lossy());

        match previous {
            Some(value) => std::env::set_var("ABEL_DATA_DIR", value),
            None => std::env::remove_var("ABEL_DATA_DIR"),
        }
        let _ = fs::remove_dir_all(&base);
    }
}
