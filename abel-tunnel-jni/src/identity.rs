//! Persistent client Ed25519 identity. The private key is stored only in
//! `client_identity.key` under the caller-provided state directory with Unix
//! mode 0600, and is never logged or formatted.

use std::fmt;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use iroh::SecretKey;

pub const CLIENT_IDENTITY_FILE: &str = "client_identity.key";
pub const NODE_ID_PREFIX_LEN: usize = 8;

pub struct ClientIdentity {
    secret_key: SecretKey,
    node_id: String,
}

impl fmt::Debug for ClientIdentity {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("ClientIdentity")
            .field("node_id_prefix", &self.node_id_prefix())
            .field("secret_key", &"<redacted>")
            .finish()
    }
}

impl ClientIdentity {
    pub fn load_or_create(state_dir: &Path) -> Result<Self, String> {
        fs::create_dir_all(state_dir)
            .map_err(|_| "failed to create client state directory".to_string())?;
        let key_path = state_dir.join(CLIENT_IDENTITY_FILE);
        let secret_key = if key_path.is_file() {
            load_existing(&key_path)?
        } else {
            let generated = SecretKey::generate();
            persist_new(&key_path, &generated)?;
            generated
        };
        enforce_permissions(&key_path)?;
        let node_id = secret_key.public().to_string();
        Ok(Self {
            secret_key,
            node_id,
        })
    }

    pub fn secret_key(&self) -> SecretKey {
        self.secret_key.clone()
    }

    pub fn node_id(&self) -> &str {
        &self.node_id
    }

    pub fn node_id_prefix(&self) -> String {
        self.node_id.chars().take(NODE_ID_PREFIX_LEN).collect()
    }
}

fn load_existing(path: &Path) -> Result<SecretKey, String> {
    let raw = fs::read_to_string(path)
        .map_err(|_| "failed to read client identity".to_string())?;
    let decoded = hex_decode(raw.trim())
        .ok_or_else(|| "client identity contains invalid encoding".to_string())?;
    let key_bytes: [u8; 32] = decoded
        .try_into()
        .map_err(|_| "client identity has an invalid length".to_string())?;
    Ok(SecretKey::from_bytes(&key_bytes))
}

fn persist_new(path: &Path, secret_key: &SecretKey) -> Result<(), String> {
    let encoded = format!("{}\n", hex_encode(&secret_key.to_bytes()));
    let parent = path
        .parent()
        .ok_or_else(|| "client identity path has no parent directory".to_string())?;
    let nonce = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    let temp_path: PathBuf = parent.join(format!(
        ".{CLIENT_IDENTITY_FILE}.{}.{}.tmp",
        std::process::id(),
        nonce
    ));
    let write_result = (|| -> Result<(), String> {
        let mut options = OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options
            .open(&temp_path)
            .map_err(|_| "failed to create client identity temp file".to_string())?;
        file.write_all(encoded.as_bytes())
            .map_err(|_| "failed to write client identity".to_string())?;
        file.sync_all()
            .map_err(|_| "failed to flush client identity".to_string())?;
        fs::rename(&temp_path, path)
            .map_err(|_| "failed to persist client identity".to_string())?;
        Ok(())
    })();
    if write_result.is_err() {
        let _ = fs::remove_file(&temp_path);
    }
    write_result
}

fn enforce_permissions(path: &Path) -> Result<(), String> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o600))
            .map_err(|_| "failed to enforce client identity permissions".to_string())?;
    }
    #[cfg(not(unix))]
    let _ = path;
    Ok(())
}

fn hex_encode(bytes: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut output = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        output.push(DIGITS[(byte >> 4) as usize] as char);
        output.push(DIGITS[(byte & 0x0f) as usize] as char);
    }
    output
}

fn hex_decode(text: &str) -> Option<Vec<u8>> {
    let bytes = text.as_bytes();
    if bytes.len() % 2 != 0 {
        return None;
    }
    let mut output = Vec::with_capacity(bytes.len() / 2);
    for pair in bytes.chunks_exact(2) {
        let high = nibble(pair[0])?;
        let low = nibble(pair[1])?;
        output.push((high << 4) | low);
    }
    Some(output)
}

fn nibble(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = COUNTER.fetch_add(1, Ordering::Relaxed);
        std::env::temp_dir().join(format!(
            "abel-tunnel-jni-identity-{label}-{}-{nonce}-{count}",
            std::process::id()
        ))
    }

    #[test]
    fn persists_private_key_with_0600_and_reloads_same_node_id() {
        let dir = temp_dir("persist");
        let first = ClientIdentity::load_or_create(&dir).unwrap();
        let key_path = dir.join(CLIENT_IDENTITY_FILE);
        assert!(key_path.is_file());
        let second = ClientIdentity::load_or_create(&dir).unwrap();
        assert_eq!(first.node_id(), second.node_id());
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(&key_path).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
            assert_eq!(mode & 0o077, 0);
        }
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn debug_and_errors_never_reveal_private_key() {
        let dir = temp_dir("redact");
        let identity = ClientIdentity::load_or_create(&dir).unwrap();
        let private_hex = hex_encode(&identity.secret_key().to_bytes());
        let rendered = format!("{identity:?}");
        assert!(!rendered.contains(&private_hex));
        assert!(rendered.contains("<redacted>"));
        assert!(rendered.contains(&identity.node_id_prefix()));
        assert!(!identity.node_id().starts_with(&private_hex));

        fs::write(dir.join(CLIENT_IDENTITY_FILE), "not-a-valid-key\n").unwrap();
        let error = ClientIdentity::load_or_create(&dir).unwrap_err();
        assert!(!error.contains("not-a-valid-key"));
        let _ = fs::remove_dir_all(&dir);
    }
}
