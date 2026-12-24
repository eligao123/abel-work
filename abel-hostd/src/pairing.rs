//! One-time end-to-end pairing tickets with constant-time token comparison,
//! three-strike lockout, TTL expiry, and atomic whitelist persistence.

use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{Duration, SystemTime};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::sync::Notify;

use crate::peers::{self, PeerRecord};
use crate::storage::{atomic_write, format_rfc3339, hex_encode, now_unix_secs, random_bytes};

pub const PAIRING_TICKET_SCHEMA: &str = "abel-hostd.pairing.v1";
pub const PAIRING_SESSION_FILE: &str = "pairing_session.json";
pub const MAX_TTL_SECS: u64 = 3_600;
pub const DEFAULT_TTL_SECS: u64 = 120;
pub const MAX_FAILED_ATTEMPTS: u32 = 3;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct HostCapabilities {
    pub version: String,
    pub os: String,
    pub arch: String,
    pub supported_tiers: Vec<String>,
}

impl HostCapabilities {
    pub fn current() -> Self {
        Self {
            version: crate::version().to_string(),
            os: std::env::consts::OS.to_string(),
            arch: std::env::consts::ARCH.to_string(),
            supported_tiers: vec![
                "read_only".to_string(),
                "dry_run".to_string(),
                "gated".to_string(),
            ],
        }
    }
}

/// Ticket returned to an operator for one pairing window. The `pair_token`
/// is intentionally serialized only when the CLI explicitly prints the
/// ticket; `Debug` always redacts it.
#[derive(Clone, Serialize, Deserialize)]
pub struct PairingTicket {
    pub schema: String,
    pub host_node_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub addr: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub relay_hint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub host_label: Option<String>,
    pub pair_token: String,
    pub fingerprint: String,
    pub expires_at: String,
    pub ttl_secs: u64,
}

impl fmt::Debug for PairingTicket {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("PairingTicket")
            .field("schema", &self.schema)
            .field("host_node_id_prefix", &crate::identity::short_node_id(&self.host_node_id))
            .field("pair_token", &"<redacted>")
            .field("fingerprint", &self.fingerprint)
            .field("host_label", &self.host_label)
            .field("expires_at", &self.expires_at)
            .field("ttl_secs", &self.ttl_secs)
            .finish()
    }
}

const MAX_HOST_LABEL_CHARS: usize = 64;

/// Cleans an optional host display name without inventing a value when it is
/// blank. Control characters are removed and the result is bounded so the
/// optional ticket field never grows the QR payload without limit.
pub(crate) fn sanitize_optional_host_label(raw: &str) -> Option<String> {
    let cleaned: String = raw.chars().filter(|c| !c.is_control()).collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.chars().take(MAX_HOST_LABEL_CHARS).collect())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PairError {
    Invalid,
    Expired,
    PersistFailed,
}

impl PairError {
    pub fn code(self) -> &'static str {
        match self {
            PairError::Invalid => "PAIR_CODE_INVALID",
            PairError::Expired => "PAIR_CODE_EXPIRED",
            PairError::PersistFailed => "PAIR_PERSIST_FAILED",
        }
    }

    pub fn message(self) -> &'static str {
        match self {
            PairError::Invalid => "pairing code is invalid or has already been consumed",
            PairError::Expired => "pairing code has expired",
            PairError::PersistFailed => "failed to persist authorized peer",
        }
    }
}

#[derive(Debug, Clone)]
pub struct PairSuccess {
    pub client_node_id: String,
    pub paired_at: String,
    pub peer: PeerRecord,
    pub host_capabilities: HostCapabilities,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PairingSessionMeta {
    schema: String,
    fingerprint: String,
    expires_at: String,
    expires_unix_secs: u64,
}

struct TicketState {
    token: String,
    expires_at: SystemTime,
    failed_attempts: u32,
    config_dir: PathBuf,
}

pub struct PairingManager {
    inner: Mutex<Option<TicketState>>,
    success_notify: Notify,
}

impl Default for PairingManager {
    fn default() -> Self {
        Self::new()
    }
}

impl PairingManager {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(None),
            success_notify: Notify::new(),
        }
    }

    pub fn open_ticket(
        &self,
        config_dir: &Path,
        host_node_id: &str,
        ttl_secs: u64,
        addr: Option<String>,
        relay_hint: Option<String>,
    ) -> Result<PairingTicket, String> {
        self.open_ticket_with_host_label(
            config_dir,
            host_node_id,
            ttl_secs,
            addr,
            relay_hint,
            None,
        )
    }

    pub fn open_ticket_with_host_label(
        &self,
        config_dir: &Path,
        host_node_id: &str,
        ttl_secs: u64,
        addr: Option<String>,
        relay_hint: Option<String>,
        host_label: Option<String>,
    ) -> Result<PairingTicket, String> {
        if ttl_secs == 0 || ttl_secs > MAX_TTL_SECS {
            return Err(format!(
                "ttl must be between 1 and {MAX_TTL_SECS} seconds"
            ));
        }
        self.open_ticket_for_duration_with_host_label(
            config_dir,
            host_node_id,
            Duration::from_secs(ttl_secs),
            addr,
            relay_hint,
            host_label,
        )
    }

    pub fn open_ticket_for_duration(
        &self,
        config_dir: &Path,
        host_node_id: &str,
        ttl: Duration,
        addr: Option<String>,
        relay_hint: Option<String>,
    ) -> Result<PairingTicket, String> {
        self.open_ticket_for_duration_with_host_label(
            config_dir,
            host_node_id,
            ttl,
            addr,
            relay_hint,
            None,
        )
    }

    pub fn open_ticket_for_duration_with_host_label(
        &self,
        config_dir: &Path,
        host_node_id: &str,
        ttl: Duration,
        addr: Option<String>,
        relay_hint: Option<String>,
        host_label: Option<String>,
    ) -> Result<PairingTicket, String> {
        if ttl.is_zero() || ttl > Duration::from_secs(MAX_TTL_SECS) {
            return Err(format!(
                "ttl must be greater than zero and at most {MAX_TTL_SECS} seconds"
            ));
        }
        let token_bytes = random_bytes::<32>()?;
        let pair_token = hex_encode(&token_bytes);
        let fingerprint = pairing_fingerprint(host_node_id, &pair_token);
        let now = SystemTime::now();
        let expires_at = now
            .checked_add(ttl)
            .ok_or_else(|| "failed to compute pairing expiry".to_string())?;
        let expires_at_text = format_rfc3339(expires_at);
        let expires_unix_secs = expires_at
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_secs())
            .unwrap_or(0);
        let ttl_secs = ttl.as_secs().max(1);

        let meta = PairingSessionMeta {
            schema: PAIRING_TICKET_SCHEMA.to_string(),
            fingerprint: fingerprint.clone(),
            expires_at: expires_at_text.clone(),
            expires_unix_secs,
        };
        let mut meta_json = serde_json::to_string_pretty(&meta)
            .map_err(|_| "failed to serialize pairing session metadata".to_string())?;
        meta_json.push('\n');
        // The session file never contains the pair token or the private key.
        atomic_write(
            &config_dir.join(PAIRING_SESSION_FILE),
            meta_json.as_bytes(),
            0o644,
        )?;

        let state = TicketState {
            token: pair_token.clone(),
            expires_at,
            failed_attempts: 0,
            config_dir: config_dir.to_path_buf(),
        };
        let mut guard = self
            .inner
            .lock()
            .map_err(|_| "pairing state lock is poisoned".to_string())?;
        *guard = Some(state);
        drop(guard);

        let host_label = host_label
            .as_deref()
            .and_then(sanitize_optional_host_label);
        Ok(PairingTicket {
            schema: PAIRING_TICKET_SCHEMA.to_string(),
            host_node_id: host_node_id.to_string(),
            addr,
            relay_hint,
            host_label,
            pair_token,
            fingerprint,
            expires_at: expires_at_text,
            ttl_secs,
        })
    }

    /// Attempts to consume the current ticket. The ticket is taken out of the
    /// state before persisting the peer, so a successful token can only ever
    /// be used once even when multiple requests race.
    pub fn try_pair(
        &self,
        remote_node_id: &str,
        provided_token: &str,
        device_label: &str,
    ) -> Result<PairSuccess, PairError> {
        self.try_pair_with_strongbox_pubkey(remote_node_id, provided_token, device_label, None)
    }

    /// Same as [`Self::try_pair`], optionally binding a StrongBox P-256 SPKI
    /// public key to the paired peer during the atomic pairing handshake.
    pub fn try_pair_with_strongbox_pubkey(
        &self,
        remote_node_id: &str,
        provided_token: &str,
        device_label: &str,
        strongbox_pubkey_spki_b64: Option<&str>,
    ) -> Result<PairSuccess, PairError> {
        let now = SystemTime::now();
        let mut guard = match self.inner.lock() {
            Ok(guard) => guard,
            Err(_) => return Err(PairError::Invalid),
        };

        let is_expired = match guard.as_ref() {
            Some(state) => now >= state.expires_at,
            None => return Err(PairError::Invalid),
        };
        if is_expired {
            if let Some(state) = guard.take() {
                let _ = fs::remove_file(state.config_dir.join(PAIRING_SESSION_FILE));
            }
            return Err(PairError::Expired);
        }

        let matched = {
            let state = guard.as_ref().expect("checked above");
            let expected = state.token.as_bytes();
            let provided = provided_token.as_bytes();
            bool::from(expected.ct_eq(provided))
        };

        if !matched {
            let mut consumed = false;
            if let Some(state) = guard.as_mut() {
                state.failed_attempts = state.failed_attempts.saturating_add(1);
                if state.failed_attempts >= MAX_FAILED_ATTEMPTS {
                    consumed = true;
                }
            }
            if consumed {
                if let Some(state) = guard.take() {
                    let _ = fs::remove_file(state.config_dir.join(PAIRING_SESSION_FILE));
                }
            }
            return Err(PairError::Invalid);
        }

        let state = match guard.take() {
            Some(state) => state,
            None => return Err(PairError::Invalid),
        };
        drop(guard);

        let paired_at = format_rfc3339(now);
        let peer = match peers::authorize_with_strongbox_pubkey(
            &state.config_dir,
            remote_node_id,
            device_label,
            &paired_at,
            strongbox_pubkey_spki_b64,
        ) {
            Ok(peer) => peer,
            Err(_) => {
                let _ = fs::remove_file(state.config_dir.join(PAIRING_SESSION_FILE));
                return Err(PairError::PersistFailed);
            }
        };
        let _ = fs::remove_file(state.config_dir.join(PAIRING_SESSION_FILE));
        self.success_notify.notify_one();

        Ok(PairSuccess {
            client_node_id: peer.client_node_id.clone(),
            paired_at,
            peer,
            host_capabilities: HostCapabilities::current(),
        })
    }

    pub fn has_active_ticket(&self) -> bool {
        let now = SystemTime::now();
        match self.inner.lock() {
            Ok(guard) => guard
                .as_ref()
                .map(|state| now < state.expires_at)
                .unwrap_or(false),
            Err(_) => false,
        }
    }

    pub async fn wait_for_success(&self) {
        self.success_notify.notified().await;
    }

    /// Drops any active ticket and removes the non-sensitive session marker.
    pub fn cancel_active(&self, config_dir: &Path) {
        let _ = fs::remove_file(config_dir.join(PAIRING_SESSION_FILE));
        match self.inner.lock() {
            Ok(mut guard) => {
                if let Some(state) = guard.take() {
                    let _ = fs::remove_file(state.config_dir.join(PAIRING_SESSION_FILE));
                }
            }
            Err(_) => {}
        }
    }
}

pub fn pairing_fingerprint(host_node_id: &str, pair_token: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(b"abel-hostd-pair-v1:");
    hasher.update(host_node_id.as_bytes());
    hasher.update(b":");
    hasher.update(pair_token.as_bytes());
    let digest = hasher.finalize();
    hex_encode(&digest[..4])
}

/// Returns true only when a non-expired pairing session marker exists. The
/// marker contains a redacted fingerprint and expiry, never the token.
pub fn active_session(config_dir: &Path) -> bool {
    let path = config_dir.join(PAIRING_SESSION_FILE);
    let raw = match fs::read_to_string(&path) {
        Ok(raw) => raw,
        Err(_) => return false,
    };
    let meta: PairingSessionMeta = match serde_json::from_str(&raw) {
        Ok(meta) => meta,
        Err(_) => return false,
    };
    meta.schema == PAIRING_TICKET_SCHEMA && meta.expires_unix_secs > now_unix_secs()
}

pub fn session_expiry_unix_secs(config_dir: &Path) -> Option<u64> {
    let raw = fs::read_to_string(config_dir.join(PAIRING_SESSION_FILE)).ok()?;
    let meta: PairingSessionMeta = serde_json::from_str(&raw).ok()?;
    Some(meta.expires_unix_secs)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::UNIX_EPOCH;

    static COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "abel-hostd-pairing-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn ticket_tokens_are_high_entropy_and_redacted_in_debug() {
        let dir = temp_dir("ticket");
        let manager = PairingManager::new();
        let ticket = manager
            .open_ticket(&dir, &"a".repeat(64), 120, None, None)
            .unwrap();
        assert_eq!(ticket.pair_token.len(), 64);
        assert!(ticket.pair_token.chars().all(|c| c.is_ascii_hexdigit()));
        assert_eq!(ticket.fingerprint.len(), 8);
        assert_eq!(ticket.schema, PAIRING_TICKET_SCHEMA);
        let debug = format!("{ticket:?}");
        assert!(!debug.contains(&ticket.pair_token));
        assert!(debug.contains("<redacted>"));
        let meta = fs::read_to_string(dir.join(PAIRING_SESSION_FILE)).unwrap();
        assert!(!meta.contains(&ticket.pair_token));
        assert!(active_session(&dir));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn single_use_pair_success_persists_peer_and_destroys_ticket() {
        let dir = temp_dir("single");
        let manager = PairingManager::new();
        let host = "b".repeat(64);
        let ticket = manager.open_ticket(&dir, &host, 120, None, None).unwrap();
        let remote = "c".repeat(64);
        let success = manager
            .try_pair(&remote, &ticket.pair_token, "handset")
            .unwrap();
        assert_eq!(success.client_node_id, remote);
        assert!(peers::is_authorized(&dir, &remote));
        assert!(!manager.has_active_ticket());
        assert!(!active_session(&dir));
        assert_eq!(
            manager
                .try_pair(&remote, &ticket.pair_token, "handset")
                .unwrap_err(),
            PairError::Invalid
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn three_wrong_attempts_burn_ticket_even_for_later_correct_token() {
        let dir = temp_dir("lockout");
        let manager = PairingManager::new();
        let ticket = manager
            .open_ticket(&dir, &"d".repeat(64), 120, None, None)
            .unwrap();
        let remote = "e".repeat(64);
        for attempt in 0..3 {
            let err = manager
                .try_pair(&remote, "wrong-token", "handset")
                .unwrap_err();
            assert_eq!(err.code(), "PAIR_CODE_INVALID");
            assert_eq!(attempt < 2, manager.has_active_ticket());
        }
        assert!(!manager.has_active_ticket());
        assert_eq!(
            manager
                .try_pair(&remote, &ticket.pair_token, "handset")
                .unwrap_err(),
            PairError::Invalid
        );
        assert!(!peers::is_authorized(&dir, &remote));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn expired_ticket_returns_pair_code_expired() {
        let dir = temp_dir("expired");
        let manager = PairingManager::new();
        let ticket = manager
            .open_ticket_for_duration(
                &dir,
                &"f".repeat(64),
                Duration::from_millis(60),
                None,
                None,
            )
            .unwrap();
        std::thread::sleep(Duration::from_millis(120));
        let err = manager
            .try_pair(&"9".repeat(64), &ticket.pair_token, "handset")
            .unwrap_err();
        assert_eq!(err.code(), "PAIR_CODE_EXPIRED");
        assert!(!manager.has_active_ticket());
        assert!(!active_session(&dir));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn ticket_host_label_round_trips_through_short_link_and_is_omitted_when_blank() {
        let dir = temp_dir("host-label");
        let manager = PairingManager::new();
        let host = "a".repeat(64);
        let ticket = manager
            .open_ticket_with_host_label(
                &dir,
                &host,
                120,
                Some("192.168.1.20:4000".to_string()),
                None,
                Some("  批次4A直连主机\n\t ".to_string()),
            )
            .unwrap();
        assert_eq!(ticket.host_label.as_deref(), Some("批次4A直连主机"));
        let compact = serde_json::to_string(&ticket).unwrap();
        assert!(compact.contains("\"host_label\":\"批次4A直连主机\""));
        let link = crate::ticket::encode_ticket_link(&compact);
        assert!(link.starts_with("abel://p1/"));
        assert!(!link.contains('\n'));
        let decoded = crate::ticket::decode_ticket_link(&link).unwrap();
        assert_eq!(decoded, compact);
        let value: serde_json::Value = serde_json::from_str(&decoded).unwrap();
        assert_eq!(value["schema"], PAIRING_TICKET_SCHEMA);
        assert_eq!(value["host_label"], "批次4A直连主机");

        let blank_dir = temp_dir("host-label-blank");
        let blank_ticket = manager
            .open_ticket_with_host_label(
                &blank_dir,
                &host,
                120,
                None,
                None,
                Some(" \n\t\u{7} ".to_string()),
            )
            .unwrap();
        assert_eq!(blank_ticket.host_label, None);
        let blank_json = serde_json::to_string(&blank_ticket).unwrap();
        assert!(!blank_json.contains("host_label"));
        let blank_link = crate::ticket::encode_ticket_link(&blank_json);
        let blank_round_trip: serde_json::Value =
            serde_json::from_str(&crate::ticket::decode_ticket_link(&blank_link).unwrap()).unwrap();
        assert!(blank_round_trip.get("host_label").is_none());
        let _ = fs::remove_dir_all(&dir);
        let _ = fs::remove_dir_all(&blank_dir);
    }

    #[test]
    fn legacy_ticket_without_host_label_deserializes_and_long_labels_are_bounded() {
        let legacy = r#"{"schema":"abel-hostd.pairing.v1","host_node_id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","addr":"127.0.0.1:4000","pair_token":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","fingerprint":"1a2b3c4d","expires_at":"2027-01-01T00:00:00Z","ttl_secs":120}"#;
        let parsed: PairingTicket = serde_json::from_str(legacy).unwrap();
        assert_eq!(parsed.host_label, None);
        assert_eq!(parsed.schema, PAIRING_TICKET_SCHEMA);

        let long = "主".repeat(80);
        let cleaned = sanitize_optional_host_label(&long).unwrap();
        assert_eq!(cleaned.chars().count(), MAX_HOST_LABEL_CHARS);
        assert_eq!(sanitize_optional_host_label(" \n\t\u{7} "), None);
        assert_eq!(
            sanitize_optional_host_label(" 客厅\u{0}主机\n ").as_deref(),
            Some("客厅主机")
        );
    }
}
