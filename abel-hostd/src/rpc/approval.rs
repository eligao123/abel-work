//! Approval bus and approval.* RPC handlers.
use super::*;

#[cfg(feature = "agent-sandbox")]
#[derive(Clone)]
pub(crate) enum ApprovalEvent {
    Pending {
        record: ApprovalRecord,
    },
    Resolved {
        approval_id: String,
        state: String,
        readback_evidence_sha256: Option<String>,
        updated_ms: i64,
    },
}

#[cfg(feature = "agent-sandbox")]
impl ApprovalEvent {
    pub(crate) fn into_payload(self) -> Value {
        match self {
            ApprovalEvent::Pending { record } => approval_pending_payload(&record),
            ApprovalEvent::Resolved {
                approval_id,
                state,
                readback_evidence_sha256,
                updated_ms,
            } => approval_resolved_payload(
                &approval_id,
                &state,
                readback_evidence_sha256.as_deref(),
                updated_ms,
            ),
        }
    }
}

#[cfg(feature = "agent-sandbox")]
pub(crate) struct ApprovalBus {
    ledger: Arc<ApprovalLedger>,
    events_tx: broadcast::Sender<ApprovalEvent>,
    workspace_rev_provider: Option<WorkspaceRevProvider>,
}

#[cfg(feature = "agent-sandbox")]
impl ApprovalBus {
    pub(crate) fn new(
        ledger: Arc<ApprovalLedger>,
        workspace_rev_provider: Option<WorkspaceRevProvider>,
    ) -> Self {
        let (events_tx, _) = broadcast::channel(256);
        Self {
            ledger,
            events_tx,
            workspace_rev_provider,
        }
    }

    pub(crate) fn ledger(&self) -> &Arc<ApprovalLedger> {
        &self.ledger
    }

    pub(crate) fn subscribe(&self) -> broadcast::Receiver<ApprovalEvent> {
        self.events_tx.subscribe()
    }

    pub(crate) fn broadcast_pending(&self, record: &ApprovalRecord) {
        let _ = self.events_tx.send(ApprovalEvent::Pending {
            record: record.clone(),
        });
    }

    pub(crate) fn broadcast_resolved(&self, record: &ApprovalRecord) {
        let _ = self.events_tx.send(ApprovalEvent::Resolved {
            approval_id: record.approval_id.clone(),
            state: record.state.clone(),
            readback_evidence_sha256: record.readback_evidence_sha256.clone(),
            updated_ms: record.updated_ms,
        });
    }
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn approval_summary(record: &ApprovalRecord) -> String {
    let args = record.normalized_args_json.trim();
    let raw = if args.is_empty() {
        record.tool_name.clone()
    } else {
        format!("{} {}", record.tool_name, args)
    };
    let cleaned: String = raw.chars().filter(|character| !character.is_control()).collect();
    cleaned.chars().take(200).collect()
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn approval_pending_payload(record: &ApprovalRecord) -> Value {
    json!({
        "event": "approval.pending",
        "approval_id": record.approval_id,
        "session_id": record.session_id,
        "backend_kind": record.backend_kind,
        "tool_name": record.tool_name,
        "summary": approval_summary(record),
        "intent_hash": record.intent_hash,
        "workspace_base_rev": record.workspace_base_rev,
        "data_egress_scope": record.data_egress_scope,
        "nonce": record.nonce,
        "expires_at_ms": record.expires_at_ms,
        "ledger_seq_id": record.seq_id,
    })
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn approval_resolved_payload(
    approval_id: &str,
    state: &str,
    readback_evidence_sha256: Option<&str>,
    updated_ms: i64,
) -> Value {
    let mut payload = serde_json::Map::new();
    payload.insert("event".to_string(), json!("approval.resolved"));
    payload.insert("approval_id".to_string(), json!(approval_id));
    payload.insert("state".to_string(), json!(state));
    if let Some(hash) = readback_evidence_sha256 {
        payload.insert(
            "readback_evidence_sha256".to_string(),
            json!(hash),
        );
    }
    payload.insert("updated_ms".to_string(), json!(updated_ms));
    Value::Object(payload)
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn approval_error_response(
    request_id: &str,
    code: &str,
    message: &str,
    approval_id: &str,
    state: Option<&str>,
    ledger_seq_id: Option<i64>,
) -> RpcResponse {
    let payload = json!({
        "approval_id": approval_id,
        "state": state,
        "ledger_seq_id": ledger_seq_id,
        "error_code": code,
    });
    RpcResponse {
        kind: "rpc_response".to_string(),
        protocol_version: PROTOCOL_VERSION,
        request_id: request_id.to_string(),
        ok: false,
        status: "ERROR".to_string(),
        error_code: Some(code.to_string()),
        message: Some(message.to_string()),
        payload,
    }
}

#[cfg(feature = "agent-sandbox")]
pub(super) struct ApprovalDecideArgs {
    approval_id: String,
    decision: String,
    nonce: String,
    expires_at_ms: i64,
    signature_der_b64: String,
    pubkey_spki_b64: Option<String>,
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn parse_approval_decide_args(args: &Value) -> Result<ApprovalDecideArgs, String> {
    let approval_id = match args.get("approval_id").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() && !value.chars().any(char::is_control) => {
            value.to_string()
        }
        _ => return Err("args.approval_id must be a non-empty string".to_string()),
    };
    let decision = match args.get("decision").and_then(Value::as_str) {
        Some(value) if matches!(value, "approve" | "deny") => value.to_string(),
        _ => return Err("args.decision must be approve or deny".to_string()),
    };
    let nonce = match args.get("nonce").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() && !value.chars().any(char::is_control) => {
            value.to_string()
        }
        _ => return Err("args.nonce must be a non-empty string".to_string()),
    };
    let expires_at_ms = match args.get("expires_at_ms").and_then(Value::as_i64) {
        Some(value) if value >= 0 => value,
        _ => return Err("args.expires_at_ms must be a non-negative integer".to_string()),
    };
    let signature_der_b64 = match args.get("signature_der_b64").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() => value.to_string(),
        _ => return Err("args.signature_der_b64 must be a non-empty string".to_string()),
    };
    let pubkey_spki_b64 = match args.get("pubkey_spki_b64") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if !value.trim().is_empty() => Some(value.clone()),
        Some(_) => {
            return Err("args.pubkey_spki_b64 must be a non-empty string when present".to_string())
        }
    };
    if let Some(flag) = args.get("is_strongbox_backed") {
        if !flag.is_null() && !flag.is_boolean() {
            return Err("args.is_strongbox_backed must be a boolean when present".to_string());
        }
    }
    Ok(ApprovalDecideArgs {
        approval_id,
        decision,
        nonce,
        expires_at_ms,
        signature_der_b64,
        pubkey_spki_b64,
    })
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn approval_ledger_error_response(
    request_id: &str,
    approval_id: &str,
    error: &SandboxError,
) -> RpcResponse {
    match error {
        SandboxError::WorkspaceRevDrift { .. } => approval_error_response(
            request_id,
            ERR_WORKSPACE_REV_DRIFT,
            "workspace revision drifted since the approval was proposed",
            approval_id,
            None,
            None,
        ),
        SandboxError::ApprovalExpired { .. } => approval_error_response(
            request_id,
            ERR_APPROVAL_EXPIRED,
            "approval has expired",
            approval_id,
            None,
            None,
        ),
        SandboxError::ApprovalReplayOrInvalidState { state, .. } => approval_error_response(
            request_id,
            ERR_APPROVAL_REPLAY,
            "approval has already been resolved or replayed",
            approval_id,
            Some(state.as_str()),
            None,
        ),
        SandboxError::NotFound { .. } => approval_error_response(
            request_id,
            ERR_APPROVAL_NOT_FOUND,
            "approval not found",
            approval_id,
            None,
            None,
        ),
        other => approval_error_response(
            request_id,
            ERR_INVALID_REQUEST,
            &format!("approval state transition failed: {other}"),
            approval_id,
            None,
            None,
        ),
    }
}

impl HostService {
    #[cfg(feature = "agent-sandbox")]
    pub(super) fn execute_approval_decide(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let parsed = match parse_approval_decide_args(&request.args) {
            Ok(parsed) => parsed,
            Err(message) => {
                let approval_id = request
                    .args
                    .get("approval_id")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                return approval_error_response(
                    request_id,
                    ERR_INVALID_REQUEST,
                    &message,
                    approval_id,
                    None,
                    None,
                );
            }
        };
        let Some(peer_id) = peer.map(str::trim).filter(|value| !value.is_empty()) else {
            return approval_error_response(
                request_id,
                ERR_PEER_UNAUTHORIZED,
                "peer authorization is required for approval.decide",
                &parsed.approval_id,
                None,
                None,
            );
        };
        let bus = match self.approval_bus() {
            Ok(bus) => bus,
            Err(message) => {
                return approval_error_response(
                    request_id,
                    ERR_APPROVAL_BUS_UNAVAILABLE,
                    &message,
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
        };
        let peers = match crate::peers::load(&self.config_dir) {
            Ok(peers) => peers,
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_PEER_UNAUTHORIZED,
                    "peer is not authorized or has been revoked",
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
        };
        let Some(peer_record) = peers
            .iter()
            .find(|record| record.client_node_id == peer_id && !record.revoked)
        else {
            return approval_error_response(
                request_id,
                ERR_PEER_UNAUTHORIZED,
                "peer is not authorized or has been revoked",
                &parsed.approval_id,
                None,
                None,
            );
        };
        let ledger = bus.ledger().clone();
        let record = match ledger.get(&parsed.approval_id) {
            Ok(Some(record)) => record,
            Ok(None) => {
                return approval_error_response(
                    request_id,
                    ERR_APPROVAL_NOT_FOUND,
                    "approval not found",
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_INVALID_REQUEST,
                    "approval ledger lookup failed",
                    &parsed.approval_id,
                    None,
                    None,
                );
            }
        };
        if record.state != PENDING_APPROVAL {
            return approval_error_response(
                request_id,
                ERR_APPROVAL_REPLAY,
                "approval has already been resolved or replayed",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        if parsed.nonce != record.nonce || parsed.expires_at_ms != record.expires_at_ms {
            return approval_error_response(
                request_id,
                ERR_SIGNATURE_INVALID,
                "approval nonce or expiry does not match the pending record",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let registered_pubkey = peer_record.strongbox_pubkey_spki_b64.as_deref();
        let candidate_pubkey = match registered_pubkey {
            Some(bound) => {
                if let Some(provided) = parsed.pubkey_spki_b64.as_deref() {
                    if provided != bound {
                        return approval_error_response(
                            request_id,
                            ERR_SIGNATURE_INVALID,
                            "provided strongbox public key does not match the paired peer key",
                            &record.approval_id,
                            Some(record.state.as_str()),
                            Some(record.seq_id),
                        );
                    }
                }
                bound
            }
            None => {
                return approval_error_response(
                    request_id,
                    ERR_SIGNATURE_INVALID,
                    "paired peer has no registered strongbox public key",
                    &record.approval_id,
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        let canonical = match strongbox::build_canonical_approval_payload(
            &record.approval_id,
            &record.intent_hash,
            &record.workspace_base_rev,
            &record.data_egress_scope,
            &record.nonce,
            record.expires_at_ms,
            record.seq_id,
            &parsed.decision,
        ) {
            Ok(canonical) => canonical,
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_SIGNATURE_INVALID,
                    "approval record cannot be canonicalized",
                    &record.approval_id,
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        if strongbox::verify_approval_signature(
            candidate_pubkey,
            &canonical,
            &parsed.signature_der_b64,
        )
        .is_err()
        {
            return approval_error_response(
                request_id,
                ERR_SIGNATURE_INVALID,
                "approval signature verification failed",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let now_ms = crate::sandbox::approval_ledger::now_ms();
        if now_ms >= record.expires_at_ms {
            return approval_error_response(
                request_id,
                ERR_APPROVAL_EXPIRED,
                "approval has expired",
                &record.approval_id,
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let signature_bytes = match strongbox::decode_base64_strict(&parsed.signature_der_b64) {
            Ok(bytes) => bytes,
            Err(_) => {
                return approval_error_response(
                    request_id,
                    ERR_SIGNATURE_INVALID,
                    "approval signature decoding failed",
                    &record.approval_id,
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        let signature_hex = hex_encode_bytes(&signature_bytes);
        let transition = if parsed.decision == "approve" {
            let live_workspace_rev = match &bus.workspace_rev_provider {
                Some(provider) => match provider() {
                    Ok(rev) => rev,
                    Err(error) => {
                        if matches!(error, SandboxError::WorkspaceRevDrift { .. }) {
                            return approval_error_response(
                                request_id,
                                ERR_WORKSPACE_REV_DRIFT,
                                "workspace revision drifted since the approval was proposed",
                                &record.approval_id,
                                Some(record.state.as_str()),
                                Some(record.seq_id),
                            );
                        }
                        return approval_error_response(
                            request_id,
                            ERR_INVALID_REQUEST,
                            "failed to resolve live workspace revision",
                            &record.approval_id,
                            Some(record.state.as_str()),
                            Some(record.seq_id),
                        );
                    }
                },
                None => record.workspace_base_rev.clone(),
            };
            ledger.try_transition_to_executing(
                &record.approval_id,
                &live_workspace_rev,
                peer_id,
                &signature_hex,
                now_ms,
            )
        } else {
            ledger.mark_denied(
                &record.approval_id,
                peer_id,
                &signature_hex,
                now_ms,
            )
        };
        let updated = match transition {
            Ok(updated) => updated,
            Err(error) => {
                return approval_ledger_error_response(request_id, &record.approval_id, &error);
            }
        };
        bus.broadcast_resolved(&updated);
        RpcResponse::ok(
            request_id,
            json!({
                "approval_id": updated.approval_id,
                "state": updated.state,
                "ledger_seq_id": updated.seq_id,
            }),
        )
    }
}

