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
    let node_id = client_node_id.trim();
    if node_id.is_empty() || node_id.len() > 128 || node_id.chars().any(char::is_control) {
        return Err("client_node_id is invalid".to_string());
    }
    let record = PeerRecord {
        client_node_id: node_id.to_string(),
        device_label: sanitize_device_label(device_label),
        paired_at: paired_at.to_string(),
        revoked: false,
    };
    let mut peers = load(config_dir)?;
    if let Some(existing) = peers
        .iter_mut()
        .find(|peer| peer.client_node_id == record.client_node_id)
    {
        *existing = record.clone();
    } else {
        peers.push(record.clone());
    }
    save(config_dir, &peers)?;
    Ok(record)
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
        }];
        let rendered = views(&peers);
        assert_eq!(rendered[0].short_id, "0123456789ab");
        assert_eq!(rendered[0].status, "authorized");
    }
}
