//! Authorized peer whitelist backed by `authorized_peers.json` in the
//! user-scoped config directory. Writes are atomic (temp file + rename).

use std::fs;
use std::path::Path;

use serde::{Deserialize, Serialize};

use crate::storage::atomic_write;

pub const PEERS_FILE: &str = "authorized_peers.json";
pub const PEERS_SCHEMA: &str = "abel-hostd.peers.v1";
pub const SHORT_ID_LEN: usize = 12;
const MAX_DEVICE_LABEL_CHARS: usize = 64;
const MIN_PREFIX_LEN: usize = 8;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PeerRecord {
    pub client_node_id: String,
    pub device_label: String,
    pub paired_at: String,
    pub revoked: bool,
    /// Optional StrongBox P-256 approval verification key (base64 X.509 SPKI).
    /// Missing in legacy `authorized_peers.json` files and treated as `None`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub strongbox_pubkey_spki_b64: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PeersFile {
    #[serde(default = "default_schema")]
    schema: String,
    #[serde(default)]
    peers: Vec<PeerRecord>,
}

fn default_schema() -> String {
    PEERS_SCHEMA.to_string()
}

impl Default for PeersFile {
    fn default() -> Self {
        Self {
            schema: default_schema(),
            peers: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PeerView {
    pub short_id: String,
    pub client_node_id: String,
    pub device_label: String,
    pub paired_at: String,
    pub status: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RevokeSelector<'a> {
    One(&'a str),
    All,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RevokeOutcome {
    pub all: bool,
    pub matched: Vec<String>,
    pub changed: usize,
}

pub fn short_id(node_id: &str) -> String {
    node_id.chars().take(SHORT_ID_LEN).collect()
}

pub fn load(config_dir: &Path) -> Result<Vec<PeerRecord>, String> {
    let path = config_dir.join(PEERS_FILE);
    if !path.exists() {
        return Ok(Vec::new());
    }
    let raw = fs::read_to_string(&path)
        .map_err(|_| "failed to read authorized_peers.json".to_string())?;
    let parsed: PeersFile = serde_json::from_str(&raw)
        .map_err(|_| "authorized_peers.json is not valid JSON".to_string())?;
    if parsed.schema != PEERS_SCHEMA {
        return Err("authorized_peers.json has an unsupported schema".to_string());
    }
    for peer in &parsed.peers {
        if peer.client_node_id.trim().is_empty() {
            return Err("authorized_peers.json contains an empty client_node_id".to_string());
        }
    }
    Ok(parsed.peers)
}

pub fn save(config_dir: &Path, peers: &[PeerRecord]) -> Result<(), String> {
    let document = PeersFile {
        schema: default_schema(),
        peers: peers.to_vec(),
    };
    let mut encoded = serde_json::to_string_pretty(&document)
        .map_err(|_| "failed to serialize authorized_peers.json".to_string())?;
    encoded.push('\n');
    atomic_write(&config_dir.join(PEERS_FILE), encoded.as_bytes(), 0o600)
}

pub fn sanitize_device_label(label: &str) -> String {
    let cleaned: String = label
        .chars()
        .filter(|character| !character.is_control())
        .collect();
    let trimmed = cleaned.trim();
    let limited: String = trimmed.chars().take(MAX_DEVICE_LABEL_CHARS).collect();
    if limited.is_empty() {
        "paired-device".to_string()
    } else {
        limited
    }
}

pub fn authorize(
    config_dir: &Path,
    client_node_id: &str,
    device_label: &str,
    paired_at: &str,
) -> Result<PeerRecord, String> {
    authorize_with_strongbox_pubkey(config_dir, client_node_id, device_label, paired_at, None)
}

pub fn authorize_with_strongbox_pubkey(
    config_dir: &Path,
    client_node_id: &str,
    device_label: &str,
    paired_at: &str,
    strongbox_pubkey_spki_b64: Option<&str>,
) -> Result<PeerRecord, String> {
    let node_id = client_node_id.trim();
    if node_id.is_empty() || node_id.len() > 128 || node_id.chars().any(char::is_control) {
        return Err("client_node_id is invalid".to_string());
    }
    let validated_key = match strongbox_pubkey_spki_b64 {
        Some(raw) => Some(validate_strongbox_pubkey(raw)?),
        None => None,
    };
    let mut peers = load(config_dir)?;
    let record = if let Some(index) = peers
        .iter()
        .position(|peer| peer.client_node_id == node_id)
    {
        let existing = &mut peers[index];
        let was_revoked = existing.revoked;
        // An explicit revoke resets the pin: re-pairing a revoked peer starts a
        // fresh binding and may replace the previously pinned StrongBox key.
        let merged_key = if was_revoked {
            validated_key.clone()
        } else {
            match (
                existing.strongbox_pubkey_spki_b64.clone(),
                validated_key.clone(),
            ) {
                (Some(bound), Some(new_key)) if bound != new_key => {
                    return Err(
                        "strongbox public key is already bound to a different value".to_string(),
                    );
                }
                (Some(bound), _) => Some(bound),
                (None, Some(new_key)) => Some(new_key),
                (None, None) => None,
            }
        };
        existing.device_label = sanitize_device_label(device_label);
        existing.paired_at = paired_at.to_string();
        existing.revoked = false;
        existing.strongbox_pubkey_spki_b64 = merged_key;
        existing.clone()
    } else {
        let record = PeerRecord {
            client_node_id: node_id.to_string(),
            device_label: sanitize_device_label(device_label),
            paired_at: paired_at.to_string(),
            revoked: false,
            strongbox_pubkey_spki_b64: validated_key,
        };
        peers.push(record.clone());
        record
    };
    save(config_dir, &peers)?;
    Ok(record)
}

#[cfg(feature = "agent-sandbox")]
fn validate_strongbox_pubkey(raw: &str) -> Result<String, String> {
    let point = crate::sandbox::strongbox::validate_p256_spki_b64(raw)
        .map_err(|error| format!("invalid strongbox public key: {error}"))?;
    crate::sandbox::strongbox::build_p256_spki_b64_from_uncompressed_point(&point)
        .map_err(|error| format!("invalid strongbox public key: {error}"))
}

#[cfg(not(feature = "agent-sandbox"))]
fn validate_strongbox_pubkey(_raw: &str) -> Result<String, String> {
    Err("strongbox public key validation requires the agent-sandbox feature".to_string())
}

/// Registers (or idempotently confirms) a StrongBox P-256 SPKI public key for
/// an already-authorized peer. Invalid keys and attempts to overwrite a
/// different bound key are rejected without modifying `authorized_peers.json`.
#[cfg(feature = "agent-sandbox")]
pub fn register_peer_strongbox_pubkey(
    config_dir: &Path,
    peer_id: &str,
    pubkey_spki_b64: &str,
) -> Result<PeerRecord, String> {
    let node_id = peer_id.trim();
    if node_id.is_empty() || node_id.chars().any(char::is_control) {
        return Err("client_node_id is invalid".to_string());
    }
    let validated_key = validate_strongbox_pubkey(pubkey_spki_b64)?;
    let mut peers = load(config_dir)?;
    let peer_index = peers
        .iter()
        .position(|peer| peer.client_node_id == node_id)
        .ok_or_else(|| "peer is not paired".to_string())?;
    if peers[peer_index].revoked {
        return Err("peer has been revoked".to_string());
    }
    match peers[peer_index].strongbox_pubkey_spki_b64.as_deref() {
        Some(existing) if existing == validated_key => return Ok(peers[peer_index].clone()),
        Some(_) => {
            return Err(
                "strongbox public key is already bound to a different value".to_string(),
            );
        }
        None => {
            peers[peer_index].strongbox_pubkey_spki_b64 = Some(validated_key);
        }
    }
    save(config_dir, &peers)?;
    Ok(peers[peer_index].clone())
}

/// Always reloads from disk so an out-of-process `--revoke` takes effect
/// immediately. Any read/parse failure is fail-closed (`false`).
pub fn is_authorized(config_dir: &Path, client_node_id: &str) -> bool {
    match load(config_dir) {
        Ok(peers) => peers
            .iter()
            .any(|peer| !peer.revoked && peer.client_node_id == client_node_id),
        Err(_) => false,
    }
}

pub fn authorized_count(peers: &[PeerRecord]) -> usize {
    peers.iter().filter(|peer| !peer.revoked).count()
}

pub fn active_authorized_count(config_dir: &Path) -> usize {
    load(config_dir)
        .map(|peers| authorized_count(&peers))
        .unwrap_or(0)
}

pub fn views(peers: &[PeerRecord]) -> Vec<PeerView> {
    peers
        .iter()
        .map(|peer| PeerView {
            short_id: short_id(&peer.client_node_id),
            client_node_id: peer.client_node_id.clone(),
            device_label: peer.device_label.clone(),
            paired_at: peer.paired_at.clone(),
            status: if peer.revoked {
                "revoked".to_string()
            } else {
                "authorized".to_string()
            },
        })
        .collect()
}

pub fn revoke(config_dir: &Path, selector: RevokeSelector<'_>) -> Result<RevokeOutcome, String> {
    let mut peers = load(config_dir)?;
    let mut matched = Vec::new();
    let mut changed = 0usize;
    let mut all = false;

    match selector {
        RevokeSelector::All => {
            all = true;
            for peer in peers.iter_mut() {
                if !peer.revoked {
                    peer.revoked = true;
                    changed += 1;
                    matched.push(peer.client_node_id.clone());
                }
            }
        }
        RevokeSelector::One(target) => {
            let target = target.trim();
            if target.is_empty() {
                return Err("peer id is empty".to_string());
            }
            let index = if let Some(index) = peers
                .iter()
                .position(|peer| peer.client_node_id == target)
            {
                Some(index)
            } else if target.len() >= MIN_PREFIX_LEN {
                let candidates: Vec<usize> = peers
                    .iter()
                    .enumerate()
                    .filter(|(_, peer)| peer.client_node_id.starts_with(target))
                    .map(|(index, _)| index)
                    .collect();
                match candidates.len() {
                    0 => None,
                    1 => Some(candidates[0]),
                    _ => return Err("peer id prefix is ambiguous".to_string()),
                }
            } else {
                None
            };
            if let Some(index) = index {
                if !peers[index].revoked {
                    peers[index].revoked = true;
                    changed = 1;
                    matched.push(peers[index].client_node_id.clone());
                }
            }
        }
    }

    if changed > 0 {
        save(config_dir, &peers)?;
    }
    Ok(RevokeOutcome {
        all,
        matched,
        changed,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};

    static COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "abel-hostd-peers-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn authorize_and_authorized_count_are_persistent() {
        let dir = temp_dir("authorize");
        let node = "a".repeat(64);
        assert!(!is_authorized(&dir, &node));
        let record = authorize(&dir, &node, "  Pixel\n9  ", "2026-12-19T00:00:00Z").unwrap();
        assert_eq!(record.device_label, "Pixel9");
        assert!(is_authorized(&dir, &node));
        assert_eq!(active_authorized_count(&dir), 1);
        let peers = load(&dir).unwrap();
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].paired_at, "2026-12-19T00:00:00Z");
        assert_eq!(peers[0].revoked, false);
        let raw = fs::read_to_string(dir.join(PEERS_FILE)).unwrap();
        let value: serde_json::Value = serde_json::from_str(&raw).unwrap();
        assert_eq!(value["schema"], PEERS_SCHEMA);
        assert!(raw.ends_with('\n'));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn revoke_single_prefix_and_all_are_idempotent() {
        let dir = temp_dir("revoke");
        let first = format!("{}1", "a".repeat(63));
        let second = format!("{}2", "b".repeat(63));
        authorize(&dir, &first, "phone", "t1").unwrap();
        authorize(&dir, &second, "tablet", "t2").unwrap();

        let outcome = revoke(&dir, RevokeSelector::One(&first[..8])).unwrap();
        assert_eq!(outcome.changed, 1);
        assert_eq!(outcome.matched, vec![first.clone()]);
        assert!(!is_authorized(&dir, &first));
        assert!(is_authorized(&dir, &second));

        let again = revoke(&dir, RevokeSelector::One(&first)).unwrap();
        assert_eq!(again.changed, 0);

        let all = revoke(&dir, RevokeSelector::All).unwrap();
        assert_eq!(all.changed, 1);
        assert!(all.all);
        assert!(!is_authorized(&dir, &second));
        assert_eq!(active_authorized_count(&dir), 0);

        let all_again = revoke(&dir, RevokeSelector::All).unwrap();
        assert_eq!(all_again.changed, 0);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn corrupt_whitelist_fails_closed() {
        let dir = temp_dir("corrupt");
        fs::write(dir.join(PEERS_FILE), b"{not-json").unwrap();
        assert!(!is_authorized(&dir, &"a".repeat(64)));
        assert!(load(&dir).is_err());
        assert_eq!(active_authorized_count(&dir), 0);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn views_expose_status_and_short_id_only() {
        let peers = vec![PeerRecord {
            client_node_id: "0123456789abcdef".to_string() + &"0".repeat(48),
            device_label: "laptop".to_string(),
            paired_at: "2026-12-19T00:00:00Z".to_string(),
            revoked: false,
            strongbox_pubkey_spki_b64: None,
        }];
        let rendered = views(&peers);
        assert_eq!(rendered[0].short_id, "0123456789ab");
        assert_eq!(rendered[0].status, "authorized");
    }
}
