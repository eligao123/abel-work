//! Crash-safe SQLite approval ledger with at-most-once CAS execution and
//! hash-chained records. Shares `<state_dir>/abel_hostd.db` with the M1 proxy
//! ledger and migrates `PRAGMA user_version` 1 -> 2 in place.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use sha2::{Digest, Sha256};

use super::SandboxError;

pub const PENDING_APPROVAL: &str = "PENDING_APPROVAL";
pub const APPROVED: &str = "APPROVED";
pub const DENIED: &str = "DENIED";
pub const EXPIRED: &str = "EXPIRED";
pub const EXECUTING: &str = "EXECUTING";
pub const COMPLETED: &str = "COMPLETED";
pub const FAILED: &str = "FAILED";
pub const UNCERTAIN_NEEDS_RECONCILE: &str = "UNCERTAIN_NEEDS_RECONCILE";

const APPROVAL_COLUMNS: &str = "seq_id, approval_id, session_id, backend_kind, tool_name, \
    normalized_args_json, workspace_base_rev, data_egress_scope, intent_hash, nonce, state, \
    approver_peer_id, ticket_sig_hex, readback_evidence_sha256, prev_record_hash, record_hash, \
    expires_at_ms, created_ms, updated_ms";

const VALID_STATES_SQL: &str = "'PENDING_APPROVAL','APPROVED','DENIED','EXPIRED','EXECUTING','COMPLETED','FAILED','UNCERTAIN_NEEDS_RECONCILE'";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PendingApproval {
    pub approval_id: String,
    pub session_id: String,
    pub backend_kind: String,
    pub tool_name: String,
    pub normalized_args_json: String,
    pub workspace_base_rev: String,
    pub data_egress_scope: String,
    pub intent_hash: String,
    pub nonce: String,
    pub expires_at_ms: i64,
    pub created_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ApprovalRecord {
    pub seq_id: i64,
    pub approval_id: String,
    pub session_id: String,
    pub backend_kind: String,
    pub tool_name: String,
    pub normalized_args_json: String,
    pub workspace_base_rev: String,
    pub data_egress_scope: String,
    pub intent_hash: String,
    pub nonce: String,
    pub state: String,
    pub approver_peer_id: Option<String>,
    pub ticket_sig_hex: Option<String>,
    pub readback_evidence_sha256: Option<String>,
    pub prev_record_hash: String,
    pub record_hash: String,
    pub expires_at_ms: i64,
    pub created_ms: i64,
    pub updated_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CasBlob {
    pub sha256: String,
    pub kind: String,
    pub bytes: Vec<u8>,
    pub size_bytes: i64,
    pub created_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlanSessionRecord {
    pub plan_id: String,
    pub session_id: String,
    pub goal: String,
    pub workspace_rev: String,
    pub state: String,
    pub hop: i64,
    pub privacy_mode: String,
    pub pack_sha256: Option<String>,
    pub artifact_sha256: Option<String>,
    pub approval_id: Option<String>,
    pub error_code: Option<String>,
    pub created_ms: i64,
    pub updated_ms: i64,
}

pub struct ApprovalLedger {
    conn: Mutex<Connection>,
    path: PathBuf,
}

impl std::fmt::Debug for ApprovalLedger {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ApprovalLedger").field("path", &self.path).finish()
    }
}

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis().min(i64::MAX as u128) as i64)
        .unwrap_or(0)
}

fn sha256_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(digest.len() * 2);
    for byte in digest {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

/// `SHA256("v1|" + session_id + "|" + tool_name + "|" + canonical_args_json
/// + "|" + workspace_base_rev + "|" + data_egress_scope)`.
pub fn compute_intent_hash(
    session_id: &str,
    tool_name: &str,
    canonical_args_json: &str,
    workspace_base_rev: &str,
    data_egress_scope: &str,
) -> String {
    let material = format!(
        "v1|{}|{}|{}|{}|{}",
        session_id, tool_name, canonical_args_json, workspace_base_rev, data_egress_scope
    );
    sha256_hex(material.as_bytes())
}

fn compute_record_hash(prev_record_hash: &str, pending: &PendingApproval) -> String {
    let material = format!(
        "abel-approval-record-v1|{}|{}|{}|{}|{}|{}|{}|{}|{}",
        prev_record_hash,
        pending.approval_id,
        pending.session_id,
        pending.backend_kind,
        pending.tool_name,
        pending.intent_hash,
        pending.nonce,
        PENDING_APPROVAL,
        pending.expires_at_ms
    );
    sha256_hex(material.as_bytes())
}

impl ApprovalLedger {
    pub fn open(state_dir: impl AsRef<Path>) -> Result<Self, SandboxError> {
        let state_dir = state_dir.as_ref();
        if state_dir.as_os_str().is_empty() {
            return Err(SandboxError::InvalidInput(
                "state_dir must not be empty".to_string(),
            ));
        }
        fs::create_dir_all(state_dir)?;
        Self::open_db_path(&state_dir.join("abel_hostd.db"))
    }

    pub fn open_db_path(path: impl AsRef<Path>) -> Result<Self, SandboxError> {
        let path = path.as_ref().to_path_buf();
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent)?;
            }
        }
        let mut conn = Connection::open(&path)?;
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA busy_timeout = 5000;
             PRAGMA foreign_keys = ON;",
        )?;
        migrate_schema(&mut conn)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
        }
        let ledger = Self {
            conn: Mutex::new(conn),
            path,
        };
        let _ = ledger.reconcile_orphaned_executing()?;
        Ok(ledger)
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    fn lock_conn(&self) -> Result<std::sync::MutexGuard<'_, Connection>, SandboxError> {
        self.conn.lock().map_err(|_| SandboxError::LockPoisoned)
    }

    pub fn insert_pending(
        &self,
        pending: &PendingApproval,
    ) -> Result<ApprovalRecord, SandboxError> {
        validate_pending(pending)?;
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let prev_record_hash: Option<String> = tx
            .query_row(
                "SELECT record_hash FROM host_approval_ledger ORDER BY seq_id DESC LIMIT 1",
                [],
                |row| row.get(0),
            )
            .optional()?;
        let prev_record_hash = prev_record_hash.unwrap_or_else(|| "GENESIS".to_string());
        let record_hash = compute_record_hash(&prev_record_hash, pending);
        tx.execute(
            "INSERT INTO host_approval_ledger (
                approval_id, session_id, backend_kind, tool_name, normalized_args_json,
                workspace_base_rev, data_egress_scope, intent_hash, nonce, state,
                approver_peer_id, ticket_sig_hex, readback_evidence_sha256,
                prev_record_hash, record_hash, expires_at_ms, created_ms, updated_ms
             ) VALUES (
                ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, 'PENDING_APPROVAL',
                NULL, NULL, NULL, ?10, ?11, ?12, ?13, ?13
             )",
            params![
                pending.approval_id,
                pending.session_id,
                pending.backend_kind,
                pending.tool_name,
                pending.normalized_args_json,
                pending.workspace_base_rev,
                pending.data_egress_scope,
                pending.intent_hash,
                pending.nonce,
                prev_record_hash,
                record_hash,
                pending.expires_at_ms,
                pending.created_ms,
            ],
        )?;
        let record = select_record(&tx, &pending.approval_id)?.ok_or_else(|| {
            SandboxError::Sqlite("inserted approval row disappeared".to_string())
        })?;
        tx.commit()?;
        Ok(record)
    }

    pub fn get(&self, approval_id: &str) -> Result<Option<ApprovalRecord>, SandboxError> {
        let conn = self.lock_conn()?;
        select_record(&conn, approval_id)
    }

    /// Transaction-safe variant of [`Self::insert_pending`] that lets the caller
/// observe the exact sequence id assigned to the row before sealing its
/// content (used for self-addressed plan-artifact hashes).
    pub fn insert_pending_with_seq<T, F>(&self, build: F) -> Result<(ApprovalRecord, T), SandboxError>
    where
        F: FnOnce(i64) -> Result<(PendingApproval, T), SandboxError>,
    {
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let prev_record_hash: Option<String> = tx
            .query_row(
                "SELECT record_hash FROM host_approval_ledger ORDER BY seq_id DESC LIMIT 1",
                [],
                |row| row.get(0),
            )
            .optional()?;
        let prev_record_hash = prev_record_hash.unwrap_or_else(|| "GENESIS".to_string());
        let next_seq_id: i64 = tx.query_row(
            "SELECT COALESCE(MAX(seq_id), 0) + 1 FROM host_approval_ledger",
            [],
            |row| row.get(0),
        )?;
        let (pending, extra) = build(next_seq_id)?;
        validate_pending(&pending)?;
        let record_hash = compute_record_hash(&prev_record_hash, &pending);
        tx.execute(
            "INSERT INTO host_approval_ledger (
                seq_id, approval_id, session_id, backend_kind, tool_name, normalized_args_json,
                workspace_base_rev, data_egress_scope, intent_hash, nonce, state,
                approver_peer_id, ticket_sig_hex, readback_evidence_sha256,
                prev_record_hash, record_hash, expires_at_ms, created_ms, updated_ms
             ) VALUES (
                ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, 'PENDING_APPROVAL',
                NULL, NULL, NULL, ?11, ?12, ?13, ?14, ?14
             )",
            params![
                next_seq_id,
                pending.approval_id,
                pending.session_id,
                pending.backend_kind,
                pending.tool_name,
                pending.normalized_args_json,
                pending.workspace_base_rev,
                pending.data_egress_scope,
                pending.intent_hash,
                pending.nonce,
                prev_record_hash,
                record_hash,
                pending.expires_at_ms,
                pending.created_ms,
            ],
        )?;
        let record = select_record(&tx, &pending.approval_id)?.ok_or_else(|| {
            SandboxError::Sqlite("inserted approval row disappeared".to_string())
        })?;
        tx.commit()?;
        Ok((record, extra))
    }

    pub fn put_cas_blob(&self, kind: &str, bytes: &[u8]) -> Result<String, SandboxError> {
        if kind.trim().is_empty()
            || kind.len() > 64
            || !kind
                .chars()
                .all(|character| character.is_ascii_alphanumeric() || matches!(character, '_' | '-'))
        {
            return Err(SandboxError::InvalidInput(
                "cas blob kind must be a short ASCII identifier".to_string(),
            ));
        }
        let sha256 = sha256_hex(bytes);
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let existing: Option<(String, Vec<u8>, i64)> = tx
            .query_row(
                "SELECT kind, bytes, size_bytes FROM cas_blobs WHERE sha256 = ?1",
                params![sha256],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
            )
            .optional()?;
        if let Some((existing_kind, existing_bytes, existing_size)) = existing {
            if existing_kind != kind {
                return Err(SandboxError::InvalidInput(format!(
                    "cas blob {sha256} already exists with different kind"
                )));
            }
            if existing_bytes != bytes || existing_size != bytes.len() as i64 {
                return Err(SandboxError::InvalidInput(format!(
                    "cas blob {sha256} content does not match its digest"
                )));
            }
            tx.commit()?;
            return Ok(sha256);
        }
        tx.execute(
            "INSERT INTO cas_blobs (sha256, kind, bytes, size_bytes, created_ms)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![
                sha256,
                kind,
                bytes,
                bytes.len() as i64,
                now_ms(),
            ],
        )?;
        tx.commit()?;
        Ok(sha256)
    }

    pub fn get_cas_blob(&self, sha256: &str) -> Result<Option<CasBlob>, SandboxError> {
        if sha256.trim().is_empty() {
            return Err(SandboxError::InvalidInput(
                "cas blob sha256 must not be empty".to_string(),
            ));
        }
        let conn = self.lock_conn()?;
        let blob: Option<CasBlob> = conn
            .query_row(
                "SELECT sha256, kind, bytes, size_bytes, created_ms
                 FROM cas_blobs WHERE sha256 = ?1",
                params![sha256],
                |row| {
                    Ok(CasBlob {
                        sha256: row.get(0)?,
                        kind: row.get(1)?,
                        bytes: row.get(2)?,
                        size_bytes: row.get(3)?,
                        created_ms: row.get(4)?,
                    })
                },
            )
            .optional()?;
        if let Some(blob) = &blob {
            let actual = sha256_hex(&blob.bytes);
            if actual != blob.sha256 || blob.size_bytes != blob.bytes.len() as i64 {
                return Err(SandboxError::InvalidInput(
                    "cas blob integrity check failed: digest mismatch".to_string(),
                ));
            }
        }
        Ok(blob)
    }

    pub fn upsert_plan_session(&self, session: &PlanSessionRecord) -> Result<(), SandboxError> {
        let required = [
            ("plan_id", session.plan_id.as_str()),
            ("session_id", session.session_id.as_str()),
            ("goal", session.goal.as_str()),
            ("workspace_rev", session.workspace_rev.as_str()),
            ("state", session.state.as_str()),
            ("privacy_mode", session.privacy_mode.as_str()),
        ];
        for (label, value) in required {
            if value.trim().is_empty() {
                return Err(SandboxError::InvalidInput(format!(
                    "plan session field {label} must not be empty"
                )));
            }
        }
        if !(0..=1).contains(&session.hop) {
            return Err(SandboxError::InvalidInput(
                "plan session hop must be 0 or 1".to_string(),
            ));
        }
        if session.created_ms < 0 || session.updated_ms < 0 {
            return Err(SandboxError::InvalidInput(
                "plan session timestamps must be non-negative".to_string(),
            ));
        }
        let conn = self.lock_conn()?;
        conn.execute(
            "INSERT INTO plan_sessions (
                plan_id, session_id, goal, workspace_rev, state, hop, privacy_mode,
                pack_sha256, artifact_sha256, approval_id, error_code, created_ms, updated_ms
             ) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)
             ON CONFLICT(plan_id) DO UPDATE SET
                session_id = excluded.session_id,
                goal = excluded.goal,
                workspace_rev = excluded.workspace_rev,
                state = excluded.state,
                hop = excluded.hop,
                privacy_mode = excluded.privacy_mode,
                pack_sha256 = excluded.pack_sha256,
                artifact_sha256 = excluded.artifact_sha256,
                approval_id = excluded.approval_id,
                error_code = excluded.error_code,
                updated_ms = excluded.updated_ms",
            params![
                session.plan_id,
                session.session_id,
                session.goal,
                session.workspace_rev,
                session.state,
                session.hop,
                session.privacy_mode,
                session.pack_sha256,
                session.artifact_sha256,
                session.approval_id,
                session.error_code,
                session.created_ms,
                session.updated_ms,
            ],
        )?;
        Ok(())
    }

    pub fn get_plan_session(
        &self,
        plan_id: &str,
    ) -> Result<Option<PlanSessionRecord>, SandboxError> {
        let conn = self.lock_conn()?;
        conn.query_row(
            "SELECT plan_id, session_id, goal, workspace_rev, state, hop, privacy_mode,
                    pack_sha256, artifact_sha256, approval_id, error_code, created_ms, updated_ms
             FROM plan_sessions WHERE plan_id = ?1",
            params![plan_id],
            |row| {
                Ok(PlanSessionRecord {
                    plan_id: row.get(0)?,
                    session_id: row.get(1)?,
                    goal: row.get(2)?,
                    workspace_rev: row.get(3)?,
                    state: row.get(4)?,
                    hop: row.get(5)?,
                    privacy_mode: row.get(6)?,
                    pack_sha256: row.get(7)?,
                    artifact_sha256: row.get(8)?,
                    approval_id: row.get(9)?,
                    error_code: row.get(10)?,
                    created_ms: row.get(11)?,
                    updated_ms: row.get(12)?,
                })
            },
        )
        .optional()
        .map_err(SandboxError::from)
    }

    /// Returns every `PENDING_APPROVAL` row in deterministic ledger sequence
    /// order for subscriber replay.
    pub fn list_pending(&self) -> Result<Vec<ApprovalRecord>, SandboxError> {
        let conn = self.lock_conn()?;
        let sql = format!(
            "SELECT {APPROVAL_COLUMNS} FROM host_approval_ledger \
             WHERE state = 'PENDING_APPROVAL' ORDER BY seq_id ASC"
        );
        let mut statement = conn.prepare(&sql)?;
        let rows = statement.query_map([], map_record)?;
        let mut records = Vec::new();
        for row in rows {
            records.push(row?);
        }
        Ok(records)
    }

    /// At-most-once compare-and-swap transition from `PENDING_APPROVAL` to
    /// `EXECUTING`. Checks live workspace HEAD for TOCTOU drift before the CAS.
    pub fn try_transition_to_executing(
        &self,
        approval_id: &str,
        live_workspace_rev: &str,
        approver_peer_id: &str,
        ticket_sig_hex: &str,
        now_ms: i64,
    ) -> Result<ApprovalRecord, SandboxError> {
        if approval_id.trim().is_empty()
            || live_workspace_rev.trim().is_empty()
            || approver_peer_id.trim().is_empty()
            || ticket_sig_hex.trim().is_empty()
        {
            return Err(SandboxError::InvalidInput(
                "approval_id, live_workspace_rev, approver_peer_id and ticket_sig_hex are required"
                    .to_string(),
            ));
        }
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let row = select_record(&tx, approval_id)?.ok_or_else(|| SandboxError::NotFound {
            approval_id: approval_id.to_string(),
        })?;
        if row.workspace_base_rev != live_workspace_rev {
            return Err(SandboxError::WorkspaceRevDrift {
                expected: row.workspace_base_rev,
                actual: live_workspace_rev.to_string(),
            });
        }

        let changed = tx.execute(
            "UPDATE host_approval_ledger
             SET state = 'EXECUTING', approver_peer_id = ?2, ticket_sig_hex = ?3, updated_ms = ?4
             WHERE approval_id = ?1 AND state = 'PENDING_APPROVAL' AND expires_at_ms > ?4",
            params![approval_id, approver_peer_id, ticket_sig_hex, now_ms],
        )?;
        if changed != 1 {
            let current = select_record(&tx, approval_id)?.ok_or_else(|| {
                SandboxError::NotFound {
                    approval_id: approval_id.to_string(),
                }
            })?;
            if current.state == PENDING_APPROVAL && now_ms >= current.expires_at_ms {
                return Err(SandboxError::ApprovalExpired {
                    approval_id: approval_id.to_string(),
                    expires_at_ms: current.expires_at_ms,
                    now_ms,
                });
            }
            return Err(SandboxError::ApprovalReplayOrInvalidState {
                approval_id: approval_id.to_string(),
                state: current.state,
            });
        }
        let updated = select_record(&tx, approval_id)?.ok_or_else(|| {
            SandboxError::Sqlite("updated approval row disappeared".to_string())
        })?;
        tx.commit()?;
        Ok(updated)
    }

    pub fn mark_denied(
        &self,
        approval_id: &str,
        approver_peer_id: &str,
        ticket_sig_hex: &str,
        now_ms: i64,
    ) -> Result<ApprovalRecord, SandboxError> {
        if approval_id.trim().is_empty() {
            return Err(SandboxError::InvalidInput(
                "approval_id is required".to_string(),
            ));
        }
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let row = select_record(&tx, approval_id)?.ok_or_else(|| SandboxError::NotFound {
            approval_id: approval_id.to_string(),
        })?;
        let changed = tx.execute(
            "UPDATE host_approval_ledger
             SET state = 'DENIED', approver_peer_id = ?2, ticket_sig_hex = ?3, updated_ms = ?4
             WHERE approval_id = ?1 AND state = 'PENDING_APPROVAL'",
            params![approval_id, approver_peer_id, ticket_sig_hex, now_ms],
        )?;
        if changed != 1 {
            return Err(SandboxError::ApprovalReplayOrInvalidState {
                approval_id: approval_id.to_string(),
                state: row.state,
            });
        }
        let updated = select_record(&tx, approval_id)?.ok_or_else(|| {
            SandboxError::Sqlite("denied approval row disappeared".to_string())
        })?;
        tx.commit()?;
        Ok(updated)
    }

    pub fn seal_execution(
        &self,
        approval_id: &str,
        final_state: &str,
        readback_evidence_sha256: &str,
        now_ms: i64,
    ) -> Result<ApprovalRecord, SandboxError> {
        if !matches!(
            final_state,
            COMPLETED | FAILED | UNCERTAIN_NEEDS_RECONCILE
        ) {
            return Err(SandboxError::InvalidFinalState {
                state: final_state.to_string(),
            });
        }
        if approval_id.trim().is_empty() || readback_evidence_sha256.trim().is_empty() {
            return Err(SandboxError::InvalidInput(
                "approval_id and readback_evidence_sha256 are required".to_string(),
            ));
        }
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let row = select_record(&tx, approval_id)?.ok_or_else(|| SandboxError::NotFound {
            approval_id: approval_id.to_string(),
        })?;
        let changed = tx.execute(
            "UPDATE host_approval_ledger
             SET state = ?2, readback_evidence_sha256 = ?3, updated_ms = ?4
             WHERE approval_id = ?1 AND state = 'EXECUTING'",
            params![approval_id, final_state, readback_evidence_sha256, now_ms],
        )?;
        if changed != 1 {
            return Err(SandboxError::ApprovalReplayOrInvalidState {
                approval_id: approval_id.to_string(),
                state: row.state,
            });
        }
        let updated = select_record(&tx, approval_id)?.ok_or_else(|| {
            SandboxError::Sqlite("sealed approval row disappeared".to_string())
        })?;
        tx.commit()?;
        Ok(updated)
    }

    /// Converts any orphaned `EXECUTING` rows left by a crash into
    /// `UNCERTAIN_NEEDS_RECONCILE` atomically. Never replays execution.
    pub fn reconcile_orphaned_executing(&self) -> Result<usize, SandboxError> {
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let changed = tx.execute(
            "UPDATE host_approval_ledger
             SET state = 'UNCERTAIN_NEEDS_RECONCILE', updated_ms = ?1
             WHERE state = 'EXECUTING'",
            params![now_ms()],
        )?;
        tx.commit()?;
        Ok(changed)
    }
}

fn validate_pending(pending: &PendingApproval) -> Result<(), SandboxError> {
    let required = [
        ("approval_id", pending.approval_id.as_str()),
        ("session_id", pending.session_id.as_str()),
        ("backend_kind", pending.backend_kind.as_str()),
        ("tool_name", pending.tool_name.as_str()),
        ("normalized_args_json", pending.normalized_args_json.as_str()),
        ("workspace_base_rev", pending.workspace_base_rev.as_str()),
        ("data_egress_scope", pending.data_egress_scope.as_str()),
        ("intent_hash", pending.intent_hash.as_str()),
        ("nonce", pending.nonce.as_str()),
    ];
    for (label, value) in required {
        if value.trim().is_empty() {
            return Err(SandboxError::InvalidInput(format!(
                "pending approval field {label} must not be empty"
            )));
        }
    }
    if pending.expires_at_ms < 0 || pending.created_ms < 0 {
        return Err(SandboxError::InvalidInput(
            "pending approval timestamps must be non-negative".to_string(),
        ));
    }
    Ok(())
}

fn migrate_schema(conn: &mut Connection) -> Result<(), SandboxError> {
    let version: i64 = conn.query_row("PRAGMA user_version", [], |row| row.get(0))?;
    if version > 3 {
        return Err(SandboxError::UnsupportedSchema(version));
    }
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    tx.execute_batch(&format!(
        "CREATE TABLE IF NOT EXISTS host_approval_ledger (
            seq_id INTEGER PRIMARY KEY AUTOINCREMENT,
            approval_id TEXT UNIQUE NOT NULL,
            session_id TEXT NOT NULL,
            backend_kind TEXT NOT NULL,
            tool_name TEXT NOT NULL,
            normalized_args_json TEXT NOT NULL,
            workspace_base_rev TEXT NOT NULL,
            data_egress_scope TEXT NOT NULL,
            intent_hash TEXT NOT NULL,
            nonce TEXT UNIQUE NOT NULL,
            state TEXT NOT NULL CHECK(state IN ({VALID_STATES_SQL})),
            approver_peer_id TEXT,
            ticket_sig_hex TEXT,
            readback_evidence_sha256 TEXT,
            prev_record_hash TEXT NOT NULL,
            record_hash TEXT NOT NULL,
            expires_at_ms INTEGER NOT NULL,
            created_ms INTEGER NOT NULL,
            updated_ms INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_host_approval_ledger_state
            ON host_approval_ledger(state);
        CREATE INDEX IF NOT EXISTS idx_host_approval_ledger_session
            ON host_approval_ledger(session_id);
        CREATE INDEX IF NOT EXISTS idx_host_approval_ledger_expires
            ON host_approval_ledger(expires_at_ms);
        CREATE TABLE IF NOT EXISTS cas_blobs (
            sha256 TEXT PRIMARY KEY,
            kind TEXT NOT NULL,
            bytes BLOB NOT NULL,
            size_bytes INTEGER NOT NULL,
            created_ms INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_cas_blobs_kind ON cas_blobs(kind);
        CREATE TABLE IF NOT EXISTS plan_sessions (
            plan_id TEXT PRIMARY KEY,
            session_id TEXT NOT NULL,
            goal TEXT NOT NULL,
            workspace_rev TEXT NOT NULL,
            state TEXT NOT NULL,
            hop INTEGER NOT NULL DEFAULT 0,
            privacy_mode TEXT NOT NULL,
            pack_sha256 TEXT,
            artifact_sha256 TEXT,
            approval_id TEXT,
            error_code TEXT,
            created_ms INTEGER NOT NULL,
            updated_ms INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_plan_sessions_session
            ON plan_sessions(session_id);"
    ))?;
    // Keep the legacy single-step v0/v1 -> v2 contract intact for existing
    // M1/M2 callers; an already-v2 database advances to v3 on open, and v3
    // stays idempotent on every subsequent open.
    match version {
        0 | 1 => {
            tx.execute_batch("PRAGMA user_version = 2;")?;
        }
        2 => {
            tx.execute_batch("PRAGMA user_version = 3;")?;
        }
        _ => {}
    }
    tx.commit()?;
    Ok(())
}

fn map_record(row: &rusqlite::Row<'_>) -> rusqlite::Result<ApprovalRecord> {
    Ok(ApprovalRecord {
        seq_id: row.get(0)?,
        approval_id: row.get(1)?,
        session_id: row.get(2)?,
        backend_kind: row.get(3)?,
        tool_name: row.get(4)?,
        normalized_args_json: row.get(5)?,
        workspace_base_rev: row.get(6)?,
        data_egress_scope: row.get(7)?,
        intent_hash: row.get(8)?,
        nonce: row.get(9)?,
        state: row.get(10)?,
        approver_peer_id: row.get(11)?,
        ticket_sig_hex: row.get(12)?,
        readback_evidence_sha256: row.get(13)?,
        prev_record_hash: row.get(14)?,
        record_hash: row.get(15)?,
        expires_at_ms: row.get(16)?,
        created_ms: row.get(17)?,
        updated_ms: row.get(18)?,
    })
}

fn select_record(
    conn: &Connection,
    approval_id: &str,
) -> Result<Option<ApprovalRecord>, SandboxError> {
    let sql = format!(
        "SELECT {APPROVAL_COLUMNS} FROM host_approval_ledger WHERE approval_id = ?1"
    );
    conn.query_row(&sql, params![approval_id], map_record)
        .optional()
        .map_err(SandboxError::from)
}

