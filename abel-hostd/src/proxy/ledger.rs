//! SQLite session ledger with atomic budget reservation, two-phase hash chain,
//! taint latching, and crash reconciliation.

use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use crate::proxy::{now_ms, sha256_hex, ProxyError};

const SESSION_COLUMNS: &str = "session_id, token_hash, backend_kind, taint_state, taint_reason, \
    taint_latched_ms, strict_privacy_mode, token_budget_limit, tokens_consumed, tokens_reserved, \
    expires_at_ms, revoked_ms, created_ms";
const LEDGER_COLUMNS: &str = "seq_id, session_id, provider_id, model_name, target_scope, gate_decision, \
    matched_doc_hashes_json, request_blob_sha256, reserved_tokens, input_tokens, output_tokens, \
    cache_read_tokens, cache_write_tokens, reasoning_tokens, usage_source, response_blob_sha256, \
    ttfb_ms, total_ms, state, prev_record_hash, record_hash, settle_hash, created_ms, settled_ms";
const FINAL_STATES: [&str; 5] = [
    "COMPLETED",
    "BLOCKED",
    "CLIENT_ABORTED",
    "UPSTREAM_ERROR",
    "UNCERTAIN_NEEDS_RECONCILE",
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionRecord {
    pub session_id: String,
    pub token_hash: String,
    pub backend_kind: String,
    pub taint_state: String,
    pub taint_reason: Option<String>,
    pub taint_latched_ms: Option<i64>,
    pub strict_privacy_mode: bool,
    pub token_budget_limit: i64,
    pub tokens_consumed: i64,
    pub tokens_reserved: i64,
    pub expires_at_ms: i64,
    pub revoked_ms: Option<i64>,
    pub created_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LedgerRecord {
    pub seq_id: i64,
    pub session_id: String,
    pub provider_id: String,
    pub model_name: String,
    pub target_scope: String,
    pub gate_decision: String,
    pub matched_doc_hashes_json: String,
    pub request_blob_sha256: String,
    pub reserved_tokens: i64,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub cache_read_tokens: i64,
    pub cache_write_tokens: i64,
    pub reasoning_tokens: i64,
    pub usage_source: String,
    pub response_blob_sha256: Option<String>,
    pub ttfb_ms: Option<i64>,
    pub total_ms: Option<i64>,
    pub state: String,
    pub prev_record_hash: String,
    pub record_hash: String,
    pub settle_hash: Option<String>,
    pub created_ms: i64,
    pub settled_ms: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PreflightRequest {
    pub session_id: String,
    pub provider_id: String,
    pub model_name: String,
    pub target_scope: String,
    pub gate_decision: String,
    pub matched_doc_hashes: Vec<String>,
    pub request_blob_sha256: String,
    pub reserved_tokens: i64,
    pub now_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PreflightReceipt {
    pub seq_id: i64,
    pub record_hash: String,
    pub reserved_tokens: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BlockedRequest {
    pub session_id: String,
    pub provider_id: String,
    pub model_name: String,
    pub target_scope: String,
    pub gate_decision: String,
    pub matched_doc_hashes: Vec<String>,
    pub request_blob_sha256: String,
    pub now_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SettleRequest {
    pub seq_id: i64,
    pub session_id: String,
    pub final_state: String,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub cache_read_tokens: i64,
    pub cache_write_tokens: i64,
    pub reasoning_tokens: i64,
    pub usage_source: String,
    pub response_blob_sha256: Option<String>,
    pub ttfb_ms: Option<i64>,
    pub total_ms: Option<i64>,
    pub now_ms: i64,
}

pub struct Ledger {
    conn: Mutex<Connection>,
    path: PathBuf,
}

impl std::fmt::Debug for Ledger {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Ledger").field("path", &self.path).finish()
    }
}

impl Ledger {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, ProxyError> {
        let path = path.as_ref().to_path_buf();
        let is_memory = path == Path::new(":memory:");
        if !is_memory {
            if let Some(parent) = path.parent() {
                if !parent.as_os_str().is_empty() {
                    std::fs::create_dir_all(parent)?;
                }
            }
        }
        let mut conn = Connection::open(&path)?;
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA busy_timeout = 5000;
             PRAGMA foreign_keys = ON;",
        )?;
        let current_version: i64 =
            conn.query_row("PRAGMA user_version;", [], |row| row.get(0))?;
        if current_version < 1 {
            conn.execute_batch("PRAGMA user_version = 1;")?;
        }
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS llm_proxy_sessions (
                session_id TEXT PRIMARY KEY,
                token_hash TEXT NOT NULL UNIQUE,
                backend_kind TEXT NOT NULL,
                taint_state TEXT NOT NULL CHECK (taint_state IN ('CLEAN','LOCAL_ONLY_LATCHED')),
                taint_reason TEXT,
                taint_latched_ms INTEGER,
                strict_privacy_mode INTEGER NOT NULL DEFAULT 0,
                token_budget_limit INTEGER NOT NULL,
                tokens_consumed INTEGER NOT NULL DEFAULT 0,
                tokens_reserved INTEGER NOT NULL DEFAULT 0,
                expires_at_ms INTEGER NOT NULL,
                revoked_ms INTEGER,
                created_ms INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS llm_proxy_ledger (
                seq_id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL REFERENCES llm_proxy_sessions(session_id),
                provider_id TEXT NOT NULL,
                model_name TEXT NOT NULL,
                target_scope TEXT NOT NULL,
                gate_decision TEXT NOT NULL,
                matched_doc_hashes_json TEXT NOT NULL DEFAULT '[]',
                request_blob_sha256 TEXT NOT NULL,
                reserved_tokens INTEGER NOT NULL DEFAULT 0,
                input_tokens INTEGER NOT NULL DEFAULT 0,
                output_tokens INTEGER NOT NULL DEFAULT 0,
                cache_read_tokens INTEGER NOT NULL DEFAULT 0,
                cache_write_tokens INTEGER NOT NULL DEFAULT 0,
                reasoning_tokens INTEGER NOT NULL DEFAULT 0,
                usage_source TEXT NOT NULL DEFAULT 'NONE',
                response_blob_sha256 TEXT,
                ttfb_ms INTEGER,
                total_ms INTEGER,
                state TEXT NOT NULL CHECK (state IN ('IN_FLIGHT','COMPLETED','BLOCKED','CLIENT_ABORTED','UPSTREAM_ERROR','UNCERTAIN_NEEDS_RECONCILE')),
                prev_record_hash TEXT NOT NULL,
                record_hash TEXT NOT NULL,
                settle_hash TEXT,
                created_ms INTEGER NOT NULL,
                settled_ms INTEGER
            );
            CREATE INDEX IF NOT EXISTS idx_llm_proxy_ledger_session ON llm_proxy_ledger(session_id);
            CREATE INDEX IF NOT EXISTS idx_llm_proxy_ledger_state ON llm_proxy_ledger(state);",
        )?;
        #[cfg(unix)]
        if !is_memory {
            use std::os::unix::fs::PermissionsExt;
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600))?;
        }
        let _ = reconcile_orphans_with_conn(&mut conn)?;
        Ok(Self {
            conn: Mutex::new(conn),
            path,
        })
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    fn lock_conn(&self) -> Result<std::sync::MutexGuard<'_, Connection>, ProxyError> {
        self.conn.lock().map_err(|_| ProxyError::LockPoisoned)
    }

    pub fn create_session(
        &self,
        session_id: &str,
        raw_token: &str,
        backend_kind: &str,
        token_budget_limit: i64,
        expires_at_ms: i64,
        strict_privacy_mode: bool,
    ) -> Result<(), ProxyError> {
        self.create_session_at(
            session_id,
            raw_token,
            backend_kind,
            token_budget_limit,
            expires_at_ms,
            strict_privacy_mode,
            now_ms(),
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn create_session_at(
        &self,
        session_id: &str,
        raw_token: &str,
        backend_kind: &str,
        token_budget_limit: i64,
        expires_at_ms: i64,
        strict_privacy_mode: bool,
        created_ms: i64,
    ) -> Result<(), ProxyError> {
        let token_hash = sha256_hex(raw_token.as_bytes());
        let conn = self.lock_conn()?;
        conn.execute(
            "INSERT INTO llm_proxy_sessions
             (session_id, token_hash, backend_kind, taint_state, strict_privacy_mode,
              token_budget_limit, tokens_consumed, tokens_reserved, expires_at_ms, created_ms)
             VALUES (?1, ?2, ?3, 'CLEAN', ?4, ?5, 0, 0, ?6, ?7)",
            params![
                session_id,
                token_hash,
                backend_kind,
                if strict_privacy_mode { 1 } else { 0 },
                token_budget_limit,
                expires_at_ms,
                created_ms
            ],
        )?;
        Ok(())
    }

    pub fn get_session(&self, session_id: &str) -> Result<Option<SessionRecord>, ProxyError> {
        let conn = self.lock_conn()?;
        load_session_by_id(&conn, session_id)
    }

    pub fn get_session_by_token(&self, raw_token: &str) -> Result<Option<SessionRecord>, ProxyError> {
        let token_hash = sha256_hex(raw_token.as_bytes());
        let conn = self.lock_conn()?;
        let sql = format!("SELECT {SESSION_COLUMNS} FROM llm_proxy_sessions WHERE token_hash = ?1");
        conn.query_row(&sql, params![token_hash], map_session_row)
            .optional()
            .map_err(ProxyError::from)
    }

    pub fn authenticate_token(
        &self,
        raw_token: &str,
        now_ms: i64,
    ) -> Result<SessionRecord, ProxyError> {
        let session = self
            .get_session_by_token(raw_token)?
            .ok_or(ProxyError::Unauthorized)?;
        if session.revoked_ms.is_some() {
            return Err(ProxyError::SessionRevoked);
        }
        if session.expires_at_ms > 0 && now_ms >= session.expires_at_ms {
            return Err(ProxyError::SessionExpired);
        }
        Ok(session)
    }

    /// Irreversibly revokes a proxy session token at `now_ms`.
    pub fn revoke_session(&self, session_id: &str, now_ms: i64) -> Result<bool, ProxyError> {
        let conn = self.lock_conn()?;
        let changed = conn.execute(
            "UPDATE llm_proxy_sessions
             SET revoked_ms = ?2
             WHERE session_id = ?1 AND revoked_ms IS NULL",
            params![session_id, now_ms],
        )?;
        Ok(changed > 0)
    }

    /// Irreversibly latches a clean session to `LOCAL_ONLY_LATCHED`.
    pub fn latch_session_taint(
        &self,
        session_id: &str,
        reason: &str,
        now_ms: i64,
    ) -> Result<bool, ProxyError> {
        let conn = self.lock_conn()?;
        let changed = conn.execute(
            "UPDATE llm_proxy_sessions
             SET taint_state = 'LOCAL_ONLY_LATCHED', taint_reason = ?2, taint_latched_ms = ?3
             WHERE session_id = ?1 AND taint_state = 'CLEAN'",
            params![session_id, reason, now_ms],
        )?;
        Ok(changed > 0)
    }

    /// Atomically enforces the hard budget cap and reserves estimated tokens.
    /// On cap violation, writes a BLOCK_BUDGET/BLOCKED row and returns
    /// `ProxyError::BudgetExceeded(seq_id)`.
    pub fn record_preflight(
        &self,
        request: &PreflightRequest,
    ) -> Result<PreflightReceipt, ProxyError> {
        let reserved_tokens = request.reserved_tokens.max(0);
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let budget = tx
            .query_row(
                "SELECT tokens_consumed, tokens_reserved, token_budget_limit
                 FROM llm_proxy_sessions WHERE session_id = ?1",
                params![request.session_id],
                |row| {
                    Ok((
                        row.get::<_, i64>(0)?,
                        row.get::<_, i64>(1)?,
                        row.get::<_, i64>(2)?,
                    ))
                },
            )
            .optional()?
            .ok_or(ProxyError::SessionNotFound)?;
        let consumed = budget.0.max(0);
        let already_reserved = budget.1.max(0);
        let limit = budget.2;
        let would_use = consumed
            .saturating_add(already_reserved)
            .saturating_add(reserved_tokens);
        if would_use > limit {
            let seq_id = insert_ledger_row(
                &tx,
                LedgerInsert {
                    session_id: &request.session_id,
                    provider_id: &request.provider_id,
                    model_name: &request.model_name,
                    target_scope: &request.target_scope,
                    gate_decision: "BLOCK_BUDGET",
                    matched_doc_hashes_json: &serialize_doc_hashes(&request.matched_doc_hashes)?,
                    request_blob_sha256: &request.request_blob_sha256,
                    reserved_tokens: 0,
                    state: "BLOCKED",
                    now_ms: request.now_ms,
                    settle_initial: true,
                },
            )?;
            tx.commit()?;
            return Err(ProxyError::BudgetExceeded(seq_id));
        }
        let seq_id = insert_ledger_row(
            &tx,
            LedgerInsert {
                session_id: &request.session_id,
                provider_id: &request.provider_id,
                model_name: &request.model_name,
                target_scope: &request.target_scope,
                gate_decision: &request.gate_decision,
                matched_doc_hashes_json: &serialize_doc_hashes(&request.matched_doc_hashes)?,
                request_blob_sha256: &request.request_blob_sha256,
                reserved_tokens,
                state: "IN_FLIGHT",
                now_ms: request.now_ms,
                settle_initial: false,
            },
        )?;
        let updated = tx.execute(
            "UPDATE llm_proxy_sessions
             SET tokens_reserved = tokens_reserved + ?2
             WHERE session_id = ?1",
            params![request.session_id, reserved_tokens],
        )?;
        if updated != 1 {
            return Err(ProxyError::SessionNotFound);
        }
        let record_hash: String = tx.query_row(
            "SELECT record_hash FROM llm_proxy_ledger WHERE seq_id = ?1",
            params![seq_id],
            |row| row.get(0),
        )?;
        tx.commit()?;
        Ok(PreflightReceipt {
            seq_id,
            record_hash,
            reserved_tokens,
        })
    }

    /// Records a blocked request with no reservation against the session.
    pub fn record_blocked(&self, request: &BlockedRequest) -> Result<i64, ProxyError> {
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let seq_id = insert_ledger_row(
            &tx,
            LedgerInsert {
                session_id: &request.session_id,
                provider_id: &request.provider_id,
                model_name: &request.model_name,
                target_scope: &request.target_scope,
                gate_decision: &request.gate_decision,
                matched_doc_hashes_json: &serialize_doc_hashes(&request.matched_doc_hashes)?,
                request_blob_sha256: &request.request_blob_sha256,
                reserved_tokens: 0,
                state: "BLOCKED",
                now_ms: request.now_ms,
                settle_initial: true,
            },
        )?;
        tx.commit()?;
        Ok(seq_id)
    }

    /// Settles an IN_FLIGHT record atomically: writes settle_hash, releases
    /// reserved tokens, and adds billable usage to tokens_consumed.
    pub fn settle_record(&self, request: &SettleRequest) -> Result<(), ProxyError> {
        if !FINAL_STATES.contains(&request.final_state.as_str()) {
            return Err(ProxyError::InvalidInput("invalid final state".to_string()));
        }
        let input = request.input_tokens.max(0);
        let output = request.output_tokens.max(0);
        let cache_read = request.cache_read_tokens.max(0);
        let cache_write = request.cache_write_tokens.max(0);
        let reasoning = request.reasoning_tokens.max(0);
        let mut conn = self.lock_conn()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let current = tx
            .query_row(
                "SELECT state, reserved_tokens, record_hash FROM llm_proxy_ledger WHERE seq_id = ?1",
                params![request.seq_id],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, i64>(1)?,
                        row.get::<_, String>(2)?,
                    ))
                },
            )
            .optional()?
            .ok_or(ProxyError::RecordNotFound)?;
        if current.0 != "IN_FLIGHT" {
            return Ok(());
        }
        let reserved = current.1.max(0);
        let record_hash = current.2;
        let response_sha = request.response_blob_sha256.as_deref().unwrap_or("");
        let settle_hash = compute_settle_hash(
            &record_hash,
            &request.final_state,
            input,
            output,
            cache_read,
            cache_write,
            reasoning,
            response_sha,
        );
        let changed = tx.execute(
            "UPDATE llm_proxy_ledger SET
                state = ?2,
                input_tokens = ?3,
                output_tokens = ?4,
                cache_read_tokens = ?5,
                cache_write_tokens = ?6,
                reasoning_tokens = ?7,
                usage_source = ?8,
                response_blob_sha256 = ?9,
                ttfb_ms = ?10,
                total_ms = ?11,
                settle_hash = ?12,
                settled_ms = ?13
             WHERE seq_id = ?1 AND state = 'IN_FLIGHT'",
            params![
                request.seq_id,
                request.final_state,
                input,
                output,
                cache_read,
                cache_write,
                reasoning,
                request.usage_source,
                request.response_blob_sha256,
                request.ttfb_ms,
                request.total_ms,
                settle_hash,
                request.now_ms
            ],
        )?;
        if changed == 0 {
            return Ok(());
        }
        let billable = input
            .saturating_add(output)
            .saturating_add(cache_read)
            .saturating_add(cache_write)
            .saturating_add(reasoning);
        tx.execute(
            "UPDATE llm_proxy_sessions SET
                tokens_reserved = MAX(0, tokens_reserved - ?2),
                tokens_consumed = tokens_consumed + ?3
             WHERE session_id = ?1",
            params![request.session_id, reserved, billable],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// Converts any persisted IN_FLIGHT rows into UNCERTAIN_NEEDS_RECONCILE,
    /// releases their reservations, and fills settle_hash.
    pub fn reconcile_orphaned_inflight(&self) -> Result<usize, ProxyError> {
        let mut conn = self.lock_conn()?;
        let count = reconcile_orphans_with_conn(&mut conn)?;
        Ok(count)
    }

    pub fn get_ledger_record(&self, seq_id: i64) -> Result<Option<LedgerRecord>, ProxyError> {
        let conn = self.lock_conn()?;
        let sql = format!("SELECT {LEDGER_COLUMNS} FROM llm_proxy_ledger WHERE seq_id = ?1");
        conn.query_row(&sql, params![seq_id], map_ledger_row)
            .optional()
            .map_err(ProxyError::from)
    }

    pub fn list_records_for_session(&self, session_id: &str) -> Result<Vec<LedgerRecord>, ProxyError> {
        let conn = self.lock_conn()?;
        let sql = format!(
            "SELECT {LEDGER_COLUMNS} FROM llm_proxy_ledger WHERE session_id = ?1 ORDER BY seq_id ASC"
        );
        let mut statement = conn.prepare(&sql)?;
        let rows = statement.query_map(params![session_id], map_ledger_row)?;
        let mut records = Vec::new();
        for row in rows {
            records.push(row?);
        }
        Ok(records)
    }
}

struct LedgerInsert<'a> {
    session_id: &'a str,
    provider_id: &'a str,
    model_name: &'a str,
    target_scope: &'a str,
    gate_decision: &'a str,
    matched_doc_hashes_json: &'a str,
    request_blob_sha256: &'a str,
    reserved_tokens: i64,
    state: &'a str,
    now_ms: i64,
    settle_initial: bool,
}

fn insert_ledger_row(conn: &Connection, insert: LedgerInsert<'_>) -> Result<i64, ProxyError> {
    let prev: Option<String> = conn
        .query_row(
            "SELECT record_hash FROM llm_proxy_ledger ORDER BY seq_id DESC LIMIT 1",
            [],
            |row| row.get(0),
        )
        .optional()?;
    let prev_hash = prev.unwrap_or_else(|| "0".repeat(64));
    let record_hash = compute_record_hash(&prev_hash, &insert);
    let (settle_hash, settled_ms) = if insert.settle_initial {
        (
            Some(compute_settle_hash(
                &record_hash,
                insert.state,
                0,
                0,
                0,
                0,
                0,
                "",
            )),
            Some(insert.now_ms),
        )
    } else {
        (None, None)
    };
    conn.execute(
        "INSERT INTO llm_proxy_ledger
         (session_id, provider_id, model_name, target_scope, gate_decision,
          matched_doc_hashes_json, request_blob_sha256, reserved_tokens, usage_source,
          state, prev_record_hash, record_hash, settle_hash, created_ms, settled_ms)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 'NONE', ?9, ?10, ?11, ?12, ?13, ?14)",
        params![
            insert.session_id,
            insert.provider_id,
            insert.model_name,
            insert.target_scope,
            insert.gate_decision,
            insert.matched_doc_hashes_json,
            insert.request_blob_sha256,
            insert.reserved_tokens,
            insert.state,
            prev_hash,
            record_hash,
            settle_hash,
            insert.now_ms,
            settled_ms
        ],
    )?;
    Ok(conn.last_insert_rowid())
}

fn reconcile_orphans_with_conn(conn: &mut Connection) -> Result<usize, ProxyError> {
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let rows: Vec<(i64, String, i64, String)> = {
        let mut statement = tx.prepare(
            "SELECT seq_id, session_id, reserved_tokens, record_hash
             FROM llm_proxy_ledger WHERE state = 'IN_FLIGHT' ORDER BY seq_id ASC",
        )?;
        let mapped = statement.query_map([], |row| {
            Ok((
                row.get::<_, i64>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, i64>(2)?,
                row.get::<_, String>(3)?,
            ))
        })?;
        let mut collected = Vec::new();
        for row in mapped {
            collected.push(row?);
        }
        collected
    };
    let now = now_ms();
    let count = rows.len();
    for (seq_id, session_id, reserved, record_hash) in rows {
        let state = "UNCERTAIN_NEEDS_RECONCILE";
        let settle_hash = compute_settle_hash(&record_hash, state, 0, 0, 0, 0, 0, "");
        tx.execute(
            "UPDATE llm_proxy_ledger SET state = ?2, settle_hash = ?3, settled_ms = ?4
             WHERE seq_id = ?1 AND state = 'IN_FLIGHT'",
            params![seq_id, state, settle_hash, now],
        )?;
        tx.execute(
            "UPDATE llm_proxy_sessions SET tokens_reserved = MAX(0, tokens_reserved - ?2)
             WHERE session_id = ?1",
            params![session_id, reserved.max(0)],
        )?;
    }
    tx.commit()?;
    Ok(count)
}

fn compute_record_hash(prev_hash: &str, insert: &LedgerInsert<'_>) -> String {
    let material = format!(
        "{}|{}|{}|{}|{}|{}|{}|{}|{}|{}",
        prev_hash,
        insert.session_id,
        insert.provider_id,
        insert.model_name,
        insert.target_scope,
        insert.gate_decision,
        insert.matched_doc_hashes_json,
        insert.request_blob_sha256,
        insert.reserved_tokens,
        insert.now_ms
    );
    sha256_hex(material.as_bytes())
}

/// `SHA256(record_hash|final_state|input|output|cache_read|cache_write|reasoning|response_sha256)`.
pub fn compute_settle_hash(
    record_hash: &str,
    final_state: &str,
    input: i64,
    output: i64,
    cache_read: i64,
    cache_write: i64,
    reasoning: i64,
    response_sha256: &str,
) -> String {
    let material = format!(
        "{record_hash}|{final_state}|{input}|{output}|{cache_read}|{cache_write}|{reasoning}|{response_sha256}"
    );
    sha256_hex(material.as_bytes())
}

fn serialize_doc_hashes(hashes: &[String]) -> Result<String, ProxyError> {
    serde_json::to_string(hashes).map_err(|error| ProxyError::InvalidInput(error.to_string()))
}

fn load_session_by_id(conn: &Connection, session_id: &str) -> Result<Option<SessionRecord>, ProxyError> {
    let sql = format!("SELECT {SESSION_COLUMNS} FROM llm_proxy_sessions WHERE session_id = ?1");
    conn.query_row(&sql, params![session_id], map_session_row)
        .optional()
        .map_err(ProxyError::from)
}

fn map_session_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<SessionRecord> {
    Ok(SessionRecord {
        session_id: row.get(0)?,
        token_hash: row.get(1)?,
        backend_kind: row.get(2)?,
        taint_state: row.get(3)?,
        taint_reason: row.get(4)?,
        taint_latched_ms: row.get(5)?,
        strict_privacy_mode: row.get::<_, i64>(6)? != 0,
        token_budget_limit: row.get(7)?,
        tokens_consumed: row.get(8)?,
        tokens_reserved: row.get(9)?,
        expires_at_ms: row.get(10)?,
        revoked_ms: row.get(11)?,
        created_ms: row.get(12)?,
    })
}

fn map_ledger_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<LedgerRecord> {
    Ok(LedgerRecord {
        seq_id: row.get(0)?,
        session_id: row.get(1)?,
        provider_id: row.get(2)?,
        model_name: row.get(3)?,
        target_scope: row.get(4)?,
        gate_decision: row.get(5)?,
        matched_doc_hashes_json: row.get(6)?,
        request_blob_sha256: row.get(7)?,
        reserved_tokens: row.get(8)?,
        input_tokens: row.get(9)?,
        output_tokens: row.get(10)?,
        cache_read_tokens: row.get(11)?,
        cache_write_tokens: row.get(12)?,
        reasoning_tokens: row.get(13)?,
        usage_source: row.get(14)?,
        response_blob_sha256: row.get(15)?,
        ttfb_ms: row.get(16)?,
        total_ms: row.get(17)?,
        state: row.get(18)?,
        prev_record_hash: row.get(19)?,
        record_hash: row.get(20)?,
        settle_hash: row.get(21)?,
        created_ms: row.get(22)?,
        settled_ms: row.get(23)?,
    })
}
