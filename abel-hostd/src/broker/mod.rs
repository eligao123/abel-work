//! Pluggable approval gate broker for external CLI tool proposals.
//!
//! The broker is split into:
//! - `ToolProposal` / `BrokerDecision` wire types
//! - `ApprovalGate` trait (M2 integration will plug the SQLite CAS ledger)
//! - `PreviewTokenApprovalGate` standalone one-time-token implementation
//! - `uds_ipc` host UDS IPC server and client helper
//! - `mcp_broker` hidden CLI hook-gate and JSON-RPC stdio MCP broker

#[cfg(feature = "iroh-transport")]
mod imp {
    use serde::{Deserialize, Serialize};
    use serde_json::Value;
    use sha2::{Digest, Sha256};
    use std::collections::HashMap;
    use std::fmt;
    use std::io;
    use std::sync::Mutex;
    use std::time::{SystemTime, UNIX_EPOCH};

    use crate::storage::hex_encode;

    fn default_args() -> Value {
        Value::Object(serde_json::Map::new())
    }

    #[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
    pub struct ToolProposal {
        #[serde(default)]
        pub proposal_id: String,
        #[serde(default)]
        pub session_id: String,
        #[serde(default)]
        pub backend_kind: String,
        #[serde(default)]
        pub tool_name: String,
        #[serde(default = "default_args")]
        pub args: Value,
        #[serde(default)]
        pub workspace_base_rev: String,
        #[serde(default)]
        pub data_egress_scope: String,
    }

    impl ToolProposal {
        pub fn new(
            proposal_id: impl Into<String>,
            session_id: impl Into<String>,
            backend_kind: impl Into<String>,
            tool_name: impl Into<String>,
            args: Value,
        ) -> Self {
            Self {
                proposal_id: proposal_id.into(),
                session_id: session_id.into(),
                backend_kind: backend_kind.into(),
                tool_name: tool_name.into(),
                args,
                workspace_base_rev: String::new(),
                data_egress_scope: String::new(),
            }
        }

        pub fn validate(&self) -> Result<(), BrokerError> {
            if self.proposal_id.trim().is_empty() {
                return Err(BrokerError::InvalidProposal(
                    "proposal_id is required".to_string(),
                ));
            }
            if self.tool_name.trim().is_empty() {
                return Err(BrokerError::InvalidProposal(
                    "tool_name is required".to_string(),
                ));
            }
            Ok(())
        }
    }

    #[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
    #[serde(tag = "decision", rename_all = "snake_case")]
    pub enum BrokerDecision {
        Allow {
            approval_id: String,
            result_json: Value,
        },
        Deny {
            code: String,
            reason: String,
        },
    }

    impl BrokerDecision {
        pub fn allow(approval_id: impl Into<String>, result_json: Value) -> Self {
            Self::Allow {
                approval_id: approval_id.into(),
                result_json,
            }
        }

        pub fn deny(code: impl Into<String>, reason: impl Into<String>) -> Self {
            Self::Deny {
                code: code.into(),
                reason: reason.into(),
            }
        }
    }

    #[derive(Debug, Clone, PartialEq, Eq)]
    pub enum BrokerError {
        LockPoisoned,
        InvalidProposal(String),
        Timeout,
        Protocol(String),
        Io(String),
        DuplicateGrant,
        InvalidGrant(String),
    }

    impl fmt::Display for BrokerError {
        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            match self {
                Self::LockPoisoned => write!(f, "broker lock poisoned"),
                Self::InvalidProposal(message) => write!(f, "invalid proposal: {message}"),
                Self::Timeout => write!(f, "broker ipc timeout"),
                Self::Protocol(message) => write!(f, "broker protocol error: {message}"),
                Self::Io(message) => write!(f, "broker io error: {message}"),
                Self::DuplicateGrant => write!(f, "duplicate preview token grant"),
                Self::InvalidGrant(message) => write!(f, "invalid preview token grant: {message}"),
            }
        }
    }

    impl std::error::Error for BrokerError {}

    impl From<io::Error> for BrokerError {
        fn from(error: io::Error) -> Self {
            Self::Io(error.to_string())
        }
    }

    pub trait ApprovalGate: Send + Sync {
        fn evaluate(&self, proposal: &ToolProposal) -> Result<BrokerDecision, BrokerError>;
    }

    fn sha256_hex(bytes: &[u8]) -> String {
        hex_encode(&Sha256::digest(bytes))
    }

    pub fn now_unix_ms() -> i64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_millis().min(i64::MAX as u128) as i64)
            .unwrap_or(0)
    }

    /// Deterministic JSON serialization used for argument binding hashes.
    pub fn canonical_json(value: &Value) -> String {
        match value {
            Value::Object(map) => {
                let mut keys: Vec<&String> = map.keys().collect();
                keys.sort();
                let mut parts = Vec::with_capacity(keys.len());
                for key in keys {
                    let key_json =
                        serde_json::to_string(key).unwrap_or_else(|_| "\"\"".to_string());
                    if let Some(entry) = map.get(key) {
                        parts.push(format!("{}:{}", key_json, canonical_json(entry)));
                    }
                }
                format!("{{{}}}", parts.join(","))
            }
            Value::Array(items) => {
                let parts: Vec<String> = items.iter().map(canonical_json).collect();
                format!("[{}]", parts.join(","))
            }
            other => serde_json::to_string(other).unwrap_or_else(|_| "null".to_string()),
        }
    }

    pub fn args_sha256(args: &Value) -> String {
        sha256_hex(canonical_json(args).as_bytes())
    }

    pub fn sanitize_broker_text(input: &str, max_chars: usize) -> String {
        let mut out = String::new();
        let mut count = 0usize;
        for ch in input.chars() {
            if count >= max_chars {
                break;
            }
            if ch.is_control() {
                out.push(' ');
            } else {
                out.push(ch);
            }
            count += 1;
        }
        out.trim().to_string()
    }

    #[derive(Clone, PartialEq)]
    pub struct PreviewGrant {
        pub preview_token: String,
        pub approval_id: String,
        pub tool_name: String,
        pub args_sha256: String,
        pub expires_at_ms: i64,
        pub result_json: Value,
        pub session_id: Option<String>,
        pub backend_kind: Option<String>,
        pub workspace_base_rev: Option<String>,
        pub data_egress_scope: Option<String>,
    }

    impl fmt::Debug for PreviewGrant {
        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.debug_struct("PreviewGrant")
                .field("preview_token", &"<redacted>")
                .field("approval_id", &self.approval_id)
                .field("tool_name", &self.tool_name)
                .field("args_sha256", &self.args_sha256)
                .field("expires_at_ms", &self.expires_at_ms)
                .field("session_id", &self.session_id)
                .field("backend_kind", &self.backend_kind)
                .field("workspace_base_rev", &self.workspace_base_rev)
                .field("data_egress_scope", &self.data_egress_scope)
                .finish()
        }
    }

    impl PreviewGrant {
        pub fn new(
            preview_token: impl Into<String>,
            approval_id: impl Into<String>,
            tool_name: impl Into<String>,
            args: &Value,
            expires_at_ms: i64,
            result_json: Value,
        ) -> Self {
            Self {
                preview_token: preview_token.into(),
                approval_id: approval_id.into(),
                tool_name: tool_name.into(),
                args_sha256: args_sha256(args),
                expires_at_ms,
                result_json,
                session_id: None,
                backend_kind: None,
                workspace_base_rev: None,
                data_egress_scope: None,
            }
        }

        pub fn with_session_binding(mut self, session_id: impl Into<String>) -> Self {
            self.session_id = Some(session_id.into());
            self
        }

        pub fn with_backend_binding(mut self, backend_kind: impl Into<String>) -> Self {
            self.backend_kind = Some(backend_kind.into());
            self
        }
    }

    struct StoredGrant {
        approval_id: String,
        tool_name: String,
        args_sha256: String,
        expires_at_ms: i64,
        result_json: Value,
        session_id: Option<String>,
        backend_kind: Option<String>,
        workspace_base_rev: Option<String>,
        data_egress_scope: Option<String>,
        consumed: bool,
    }

    /// Standalone approval gate backed by an in-memory one-time preview token table.
    #[derive(Default)]
    pub struct PreviewTokenApprovalGate {
        grants: Mutex<HashMap<String, StoredGrant>>,
    }

    impl PreviewTokenApprovalGate {
        pub fn new() -> Self {
            Self {
                grants: Mutex::new(HashMap::new()),
            }
        }

        pub fn register_grant(&self, grant: PreviewGrant) -> Result<(), BrokerError> {
            if grant.preview_token.trim().is_empty() {
                return Err(BrokerError::InvalidGrant(
                    "preview_token is required".to_string(),
                ));
            }
            if grant.approval_id.trim().is_empty() {
                return Err(BrokerError::InvalidGrant(
                    "approval_id is required".to_string(),
                ));
            }
            if grant.tool_name.trim().is_empty() {
                return Err(BrokerError::InvalidGrant(
                    "tool_name is required".to_string(),
                ));
            }
            if grant.args_sha256.trim().is_empty() {
                return Err(BrokerError::InvalidGrant(
                    "args_sha256 is required".to_string(),
                ));
            }
            let key = sha256_hex(grant.preview_token.as_bytes());
            let mut guard = self.grants.lock().map_err(|_| BrokerError::LockPoisoned)?;
            if guard.contains_key(&key) {
                return Err(BrokerError::DuplicateGrant);
            }
            guard.insert(
                key,
                StoredGrant {
                    approval_id: grant.approval_id,
                    tool_name: grant.tool_name,
                    args_sha256: grant.args_sha256,
                    expires_at_ms: grant.expires_at_ms,
                    result_json: grant.result_json,
                    session_id: grant.session_id,
                    backend_kind: grant.backend_kind,
                    workspace_base_rev: grant.workspace_base_rev,
                    data_egress_scope: grant.data_egress_scope,
                    consumed: false,
                },
            );
            Ok(())
        }

        pub fn authorize_call(
            &self,
            preview_token: &str,
            approval_id: &str,
            tool_name: &str,
            args: &Value,
            expires_at_ms: i64,
            result_json: Value,
        ) -> Result<(), BrokerError> {
            self.register_grant(PreviewGrant::new(
                preview_token,
                approval_id,
                tool_name,
                args,
                expires_at_ms,
                result_json,
            ))
        }

        pub fn authorize_proposal(
            &self,
            preview_token: &str,
            approval_id: &str,
            proposal: &ToolProposal,
            expires_at_ms: i64,
            result_json: Value,
        ) -> Result<(), BrokerError> {
            self.authorize_call(
                preview_token,
                approval_id,
                &proposal.tool_name,
                &proposal.args,
                expires_at_ms,
                result_json,
            )
        }
    }

    fn preview_token_candidates(proposal: &ToolProposal) -> Vec<String> {
        let mut candidates = Vec::new();
        let mut explicit = false;
        if let Some(object) = proposal.args.as_object() {
            for key in [
                "preview_token",
                "previewToken",
                "abel_preview_token",
                "_abel_preview_token",
                "approval_token",
            ] {
                if let Some(token) = object.get(key).and_then(Value::as_str) {
                    if !token.is_empty() {
                        explicit = true;
                        candidates.push(token.to_string());
                    }
                }
            }
            if let Some(token) = object
                .get("approval")
                .and_then(Value::as_object)
                .and_then(|approval| approval.get("preview_token"))
                .and_then(Value::as_str)
            {
                if !token.is_empty() {
                    explicit = true;
                    candidates.push(token.to_string());
                }
            }
        }
        if !explicit && !proposal.proposal_id.is_empty() {
            candidates.push(proposal.proposal_id.clone());
        }
        candidates
    }

    impl ApprovalGate for PreviewTokenApprovalGate {
        fn evaluate(&self, proposal: &ToolProposal) -> Result<BrokerDecision, BrokerError> {
            if proposal.tool_name.trim().is_empty() {
                return Ok(BrokerDecision::deny(
                    "DENY_INVALID_PROPOSAL",
                    "tool_name is required",
                ));
            }
            let candidates = preview_token_candidates(proposal);
            if candidates.is_empty() {
                return Ok(BrokerDecision::deny(
                    "PREVIEW_TOKEN_UNKNOWN",
                    "no matching preview token grant",
                ));
            }

            let mut guard = self.grants.lock().map_err(|_| BrokerError::LockPoisoned)?;
            let now = now_unix_ms();
            let mut matched_key: Option<String> = None;
            for candidate in &candidates {
                let key = sha256_hex(candidate.as_bytes());
                if guard.contains_key(&key) {
                    matched_key = Some(key);
                    break;
                }
            }
            let Some(key) = matched_key else {
                return Ok(BrokerDecision::deny(
                    "PREVIEW_TOKEN_UNKNOWN",
                    "no matching preview token grant",
                ));
            };
            let Some(stored) = guard.get_mut(&key) else {
                return Ok(BrokerDecision::deny(
                    "PREVIEW_TOKEN_UNKNOWN",
                    "no matching preview token grant",
                ));
            };

            if stored.consumed {
                return Ok(BrokerDecision::deny(
                    "PREVIEW_TOKEN_REPLAYED",
                    "preview token was already consumed",
                ));
            }
            if stored.expires_at_ms <= now {
                return Ok(BrokerDecision::deny(
                    "PREVIEW_TOKEN_EXPIRED",
                    "preview token grant expired",
                ));
            }
            if stored.tool_name != proposal.tool_name {
                return Ok(BrokerDecision::deny(
                    "TOOL_BINDING_MISMATCH",
                    "tool name does not match approval grant",
                ));
            }
            if stored.args_sha256 != args_sha256(&proposal.args) {
                return Ok(BrokerDecision::deny(
                    "ARGS_BINDING_MISMATCH",
                    "arguments do not match approval grant",
                ));
            }
            if let Some(session_id) = &stored.session_id {
                if !session_id.is_empty() && session_id != &proposal.session_id {
                    return Ok(BrokerDecision::deny(
                        "SESSION_BINDING_MISMATCH",
                        "session does not match approval grant",
                    ));
                }
            }
            if let Some(backend_kind) = &stored.backend_kind {
                if !backend_kind.is_empty() && backend_kind != &proposal.backend_kind {
                    return Ok(BrokerDecision::deny(
                        "BACKEND_BINDING_MISMATCH",
                        "backend does not match approval grant",
                    ));
                }
            }
            if let Some(workspace_base_rev) = &stored.workspace_base_rev {
                if !workspace_base_rev.is_empty()
                    && workspace_base_rev != &proposal.workspace_base_rev
                {
                    return Ok(BrokerDecision::deny(
                        "WORKSPACE_BINDING_MISMATCH",
                        "workspace revision does not match approval grant",
                    ));
                }
            }
            if let Some(data_egress_scope) = &stored.data_egress_scope {
                if !data_egress_scope.is_empty()
                    && data_egress_scope != &proposal.data_egress_scope
                {
                    return Ok(BrokerDecision::deny(
                        "EGRESS_BINDING_MISMATCH",
                        "data egress scope does not match approval grant",
                    ));
                }
            }

            stored.consumed = true;
            Ok(BrokerDecision::Allow {
                approval_id: stored.approval_id.clone(),
                result_json: stored.result_json.clone(),
            })
        }
    }
}

#[cfg(feature = "iroh-transport")]
pub use imp::*;

#[cfg(feature = "iroh-transport")]
pub mod mcp_broker;
#[cfg(feature = "iroh-transport")]
pub mod uds_ipc;
