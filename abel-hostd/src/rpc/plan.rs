//! Planner bus, plan event stream, and plan.* RPC handlers.
use super::*;

#[cfg(feature = "agent-sandbox")]
pub(super) struct PlanStartArgs {
    goal: String,
    workspace_root: Option<String>,
    mode: String,
    session_id: Option<String>,
}

#[cfg(feature = "agent-sandbox")]
pub(super) struct PlanApproveArgs {
    plan_id: String,
    approval_id: String,
    decision: String,
    nonce: String,
    expires_at_ms: i64,
    signature_der_b64: String,
    pubkey_spki_b64: Option<String>,
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn valid_plan_text(value: &str, max_len: usize) -> bool {
    !value.trim().is_empty()
        && value.len() <= max_len
        && !value.chars().any(char::is_control)
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn parse_plan_start_args(args: &Value) -> Result<PlanStartArgs, String> {
    let Some(object) = args.as_object() else {
        return Err("args must be a JSON object".to_string());
    };
    let goal = match object.get("goal").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 16_384) => value.trim().to_string(),
        _ => {
            return Err(
                "args.goal must be a non-empty string without control characters".to_string(),
            )
        }
    };
    let workspace_root = match object.get("workspace_root") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if valid_plan_text(value, 4_096) => Some(value.clone()),
        Some(_) => {
            return Err(
                "args.workspace_root must be a non-empty path string when present".to_string(),
            )
        }
    };
    let mode = match object.get("mode") {
        None | Some(Value::Null) => "standard".to_string(),
        Some(Value::String(value)) if matches!(value.as_str(), "standard" | "deep") => {
            value.clone()
        }
        Some(_) => return Err("args.mode must be standard or deep".to_string()),
    };
    match object.get("include_local_only") {
        None | Some(Value::Null) | Some(Value::Bool(_)) => {}
        Some(_) => return Err("args.include_local_only must be a boolean when present".to_string()),
    }
    let session_id = match object.get("session_id") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if valid_plan_text(value, 128) => Some(value.clone()),
        Some(_) => {
            return Err(
                "args.session_id must be a non-empty string without control characters".to_string(),
            )
        }
    };
    Ok(PlanStartArgs {
        goal,
        workspace_root,
        mode,
        session_id,
    })
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn parse_plan_approve_args(args: &Value) -> Result<PlanApproveArgs, String> {
    let Some(object) = args.as_object() else {
        return Err("args must be a JSON object".to_string());
    };
    let plan_id = match object.get("plan_id").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 128) => value.to_string(),
        _ => return Err("args.plan_id must be a non-empty string".to_string()),
    };
    let approval_id = match object.get("approval_id").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 128) => value.to_string(),
        _ => return Err("args.approval_id must be a non-empty string".to_string()),
    };
    let decision = match object.get("decision").and_then(Value::as_str) {
        Some(value) if matches!(value, "approve" | "deny") => value.to_string(),
        _ => return Err("args.decision must be approve or deny".to_string()),
    };
    let nonce = match object.get("nonce").and_then(Value::as_str) {
        Some(value) if valid_plan_text(value, 512) => value.to_string(),
        _ => return Err("args.nonce must be a non-empty string".to_string()),
    };
    let expires_at_ms = match object.get("expires_at_ms").and_then(Value::as_i64) {
        Some(value) if value >= 0 => value,
        _ => return Err("args.expires_at_ms must be a non-negative integer".to_string()),
    };
    let signature_der_b64 = match object.get("signature_der_b64").and_then(Value::as_str) {
        Some(value) if !value.trim().is_empty() => value.to_string(),
        _ => return Err("args.signature_der_b64 must be a non-empty string".to_string()),
    };
    let pubkey_spki_b64 = match object.get("pubkey_spki_b64") {
        None | Some(Value::Null) => None,
        Some(Value::String(value)) if !value.trim().is_empty() => Some(value.clone()),
        Some(_) => {
            return Err("args.pubkey_spki_b64 must be a non-empty string when present".to_string())
        }
    };
    if let Some(flag) = object.get("is_strongbox_backed") {
        if !flag.is_null() && !flag.is_boolean() {
            return Err("args.is_strongbox_backed must be a boolean when present".to_string());
        }
    }
    Ok(PlanApproveArgs {
        plan_id,
        approval_id,
        decision,
        nonce,
        expires_at_ms,
        signature_der_b64,
        pubkey_spki_b64,
    })
}
#[cfg(feature = "agent-sandbox")]
pub(super) fn plan_error_response(
    request_id: &str,
    plan_id: &str,
    approval_id: &str,
    code: &str,
    message: &str,
    state: Option<&str>,
    ledger_seq_id: Option<i64>,
) -> RpcResponse {
    let payload = json!({
        "plan_id": plan_id,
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
pub(super) fn plan_ledger_error_response(
    request_id: &str,
    plan_id: &str,
    approval_id: &str,
    error: &SandboxError,
) -> RpcResponse {
    match error {
        SandboxError::WorkspaceRevDrift { .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_WORKSPACE_REV_DRIFT,
            "workspace revision drifted since the plan was frozen",
            None,
            None,
        ),
        SandboxError::ApprovalExpired { .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_APPROVAL_EXPIRED,
            "plan approval has expired",
            None,
            None,
        ),
        SandboxError::ApprovalReplayOrInvalidState { state, .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_APPROVAL_REPLAY,
            "plan approval has already been resolved or replayed",
            Some(state.as_str()),
            None,
        ),
        SandboxError::NotFound { .. } => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_APPROVAL_NOT_FOUND,
            "approval not found",
            None,
            None,
        ),
        other => plan_error_response(
            request_id,
            plan_id,
            approval_id,
            ERR_INVALID_REQUEST,
            &format!("plan approval state transition failed: {other}"),
            None,
            None,
        ),
    }
}

#[cfg(feature = "agent-sandbox")]
pub(super) struct PlanEntryState {
    events: Vec<PlanStreamEvent>,
    terminal: bool,
    last_sequence: u64,
}

#[cfg(feature = "agent-sandbox")]
pub(super) struct PlanEntry {
    state: Mutex<PlanEntryState>,
    events_tx: broadcast::Sender<PlanStreamEvent>,
}

#[cfg(feature = "agent-sandbox")]
pub(crate) struct PlanSubscription {
    entry: Arc<PlanEntry>,
    pub(crate) buffered: Vec<PlanStreamEvent>,
    pub(crate) terminal: bool,
    receiver: broadcast::Receiver<PlanStreamEvent>,
    cursor: u64,
}

#[cfg(feature = "agent-sandbox")]
impl PlanSubscription {
    pub(crate) fn is_terminal_event(event: &PlanStreamEvent) -> bool {
        matches!(
            event.stage.as_str(),
            STAGE_FROZEN | STAGE_BLOCKED | STAGE_FAILED
        )
    }

    pub(crate) fn take_buffered(&mut self) -> Vec<PlanStreamEvent> {
        let buffered = std::mem::take(&mut self.buffered);
        if let Some(last) = buffered.last() {
            if last.sequence > self.cursor {
                self.cursor = last.sequence;
            }
        }
        buffered
    }

    fn next_after_cursor(&self) -> Option<PlanStreamEvent> {
        match self.entry.state.lock() {
            Ok(guard) => guard
                .events
                .iter()
                .find(|event| event.sequence > self.cursor)
                .cloned(),
            Err(_) => None,
        }
    }

    /// Waits for and returns the next event strictly after the cursor. The
    /// authoritative event history lives in the plan entry buffer, so a
    /// lagged broadcast receiver never loses an event: the receiver only
    /// wakes the loop and the next sequence is read from the buffer.
    pub(crate) async fn next_live_event(&mut self) -> Option<PlanStreamEvent> {
        loop {
            if let Some(event) = self.next_after_cursor() {
                self.cursor = event.sequence;
                return Some(event);
            }
            match self.receiver.recv().await {
                Ok(_) | Err(broadcast::error::RecvError::Lagged(_)) => {}
                Err(broadcast::error::RecvError::Closed) => {
                    if let Some(event) = self.next_after_cursor() {
                        self.cursor = event.sequence;
                        return Some(event);
                    }
                    return None;
                }
            }
        }
    }
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn plan_event_payload(event: &PlanStreamEvent) -> Value {
    let mut value = serde_json::to_value(event).unwrap_or_else(|_| json!({}));
    if let Some(object) = value.as_object_mut() {
        object.insert("type".to_string(), json!(EVENT_PLAN_EVENT));
    }
    value
}

#[cfg(feature = "agent-sandbox")]
pub(crate) fn parse_plan_subscribe_args(args: &Value) -> Result<String, String> {
    let Some(object) = args.as_object() else {
        return Err("args must be a JSON object".to_string());
    };
    let plan_id = match object.get("plan_id").and_then(Value::as_str) {
        Some(value)
            if !value.trim().is_empty()
                && value.len() <= 128
                && !value.chars().any(char::is_control) =>
        {
            value.to_string()
        }
        _ => return Err("args.plan_id must be a non-empty string".to_string()),
    };
    Ok(plan_id)
}

/// Host-side planner bus: owns active/history `plan_id` event buffers
/// (subscribe replay + live broadcast without start->subscribe loss), the
/// realtime workspace revision provider and the approval ledger binding.
#[cfg(feature = "agent-sandbox")]
pub struct PlannerBus {
    ledger: Arc<ApprovalLedger>,
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
    workspace_root: PathBuf,
    allowed_roots: Vec<PathBuf>,
    seats: Vec<SeatConfig>,
    scout_endpoint: Option<LlmEndpoint>,
    converger_endpoint: Option<LlmEndpoint>,
    token_budget_limit: i64,
    session_ttl_ms: i64,
    strict_privacy_mode: bool,
    workspace_rev_provider: Option<WorkspaceRevProvider>,
    plans: Mutex<HashMap<String, Arc<PlanEntry>>>,
    id_counter: AtomicU64,
}

#[cfg(feature = "agent-sandbox")]
impl PlannerBus {
    pub fn new(
        ledger: Arc<ApprovalLedger>,
        proxy_ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
        workspace_root: PathBuf,
        seats: Vec<SeatConfig>,
        workspace_rev_provider: Option<WorkspaceRevProvider>,
    ) -> Self {
        let canonical_root = std::fs::canonicalize(&workspace_root).unwrap_or(workspace_root);
        let allowed_roots = vec![canonical_root.clone()];
        Self {
            ledger,
            proxy_ledger,
            taint,
            workspace_root: canonical_root,
            allowed_roots,
            seats,
            scout_endpoint: None,
            converger_endpoint: None,
            token_budget_limit: 1_000_000,
            session_ttl_ms: 60 * 60 * 1_000,
            strict_privacy_mode: false,
            workspace_rev_provider,
            plans: Mutex::new(HashMap::new()),
            id_counter: AtomicU64::new(0),
        }
    }

    /// Convenience constructor for the common two-seat Architect + RedTeam
    /// deployment backed by one primary endpoint (with the same endpoint also
    /// used for optional read-only scouting).
    pub fn with_primary_endpoint(
        ledger: Arc<ApprovalLedger>,
        proxy_ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
        workspace_root: PathBuf,
        primary: LlmEndpoint,
        workspace_rev_provider: Option<WorkspaceRevProvider>,
    ) -> Self {
        let seats = vec![
            SeatConfig::new("Architect", primary.clone()),
            SeatConfig::new("RedTeam", primary.clone()),
        ];
        Self::new(
            ledger,
            proxy_ledger,
            taint,
            workspace_root,
            seats,
            workspace_rev_provider,
        )
        .with_scout_endpoint(primary)
    }

    pub fn with_allowed_roots(mut self, roots: Vec<PathBuf>) -> Self {
        self.allowed_roots = roots;
        self
    }

    pub fn with_scout_endpoint(mut self, endpoint: LlmEndpoint) -> Self {
        self.scout_endpoint = Some(endpoint);
        self
    }

    pub fn with_converger_endpoint(mut self, endpoint: LlmEndpoint) -> Self {
        self.converger_endpoint = Some(endpoint);
        self
    }

    pub fn with_token_budget(mut self, token_budget_limit: i64) -> Self {
        self.token_budget_limit = token_budget_limit.max(1_000);
        self
    }

    pub fn with_session_ttl_ms(mut self, session_ttl_ms: i64) -> Self {
        self.session_ttl_ms = session_ttl_ms.max(60_000);
        self
    }

    pub fn with_strict_privacy_mode(mut self, strict_privacy_mode: bool) -> Self {
        self.strict_privacy_mode = strict_privacy_mode;
        self
    }

    pub fn ledger(&self) -> &Arc<ApprovalLedger> {
        &self.ledger
    }

    pub fn workspace_root(&self) -> &Path {
        &self.workspace_root
    }

    fn is_allowed_workspace(&self, canonical: &Path) -> bool {
        let roots: Vec<PathBuf> = if self.allowed_roots.is_empty() {
            vec![self.workspace_root.clone()]
        } else {
            self.allowed_roots.clone()
        };
        roots.into_iter().any(|root| {
            let canonical_root = std::fs::canonicalize(&root).unwrap_or(root);
            canonical == canonical_root || canonical.starts_with(&canonical_root)
        })
    }

    fn resolve_workspace_root(
        &self,
        raw: Option<&str>,
    ) -> Result<PathBuf, (&'static str, String)> {
        let candidate = match raw {
            Some(value) => PathBuf::from(value),
            None => self.workspace_root.clone(),
        };
        let canonical = std::fs::canonicalize(&candidate).map_err(|_| {
            (
                ERR_INVALID_REQUEST,
                "workspace_root does not exist or cannot be resolved".to_string(),
            )
        })?;
        if !canonical.is_dir() {
            return Err((
                ERR_INVALID_REQUEST,
                "workspace_root must be a directory".to_string(),
            ));
        }
        if !self.is_allowed_workspace(&canonical) {
            return Err((
                ERR_INVALID_REQUEST,
                "workspace_root is outside the allowed roots whitelist".to_string(),
            ));
        }
        Ok(canonical)
    }

    fn resolve_workspace_rev(&self) -> Result<String, SandboxError> {
        match &self.workspace_rev_provider {
            Some(provider) => provider(),
            None => Ok("PENDING_SNAPSHOT".to_string()),
        }
    }

    fn next_id_suffix(&self, now_ms: i64) -> String {
        let count = self.id_counter.fetch_add(1, Ordering::SeqCst);
        format!("{now_ms:x}-{count:x}")
    }

    fn ensure_proxy_session(
        &self,
        session_id: &str,
        plan_id: &str,
        now_ms: i64,
    ) -> Result<(), String> {
        match self.proxy_ledger.get_session(session_id) {
            Ok(Some(_)) => Ok(()),
            Ok(None) => {
                let raw_token = crate::planner::sha256_hex_bytes(
                    format!("planner-session|{plan_id}|{session_id}|{now_ms}").as_bytes(),
                );
                let expires_at_ms = now_ms.saturating_add(self.session_ttl_ms.max(60_000));
                self.proxy_ledger
                    .create_session(
                        session_id,
                        &raw_token,
                        "planner",
                        self.token_budget_limit.max(1_000),
                        expires_at_ms,
                        self.strict_privacy_mode,
                    )
                    .map_err(|error| format!("failed to create planner proxy session: {error}"))
            }
            Err(error) => Err(format!("failed to inspect planner proxy session: {error}")),
        }
    }

    fn build_planner_config(
        &self,
        plan_id: &str,
        session_id: &str,
        goal: &str,
        workspace_root: &Path,
        mode: &str,
    ) -> Result<PlannerConfig, String> {
        if self.seats.is_empty() {
            return Err("planner seats are not configured".to_string());
        }
        let mut config = PlannerConfig::new(plan_id, session_id, goal, workspace_root);
        config.mode = mode.to_string();
        config.seats = self.seats.clone();
        config.scout_endpoint = self.scout_endpoint.clone();
        config.converger_endpoint = self.converger_endpoint.clone();
        Ok(config)
    }

    fn register_plan(&self, plan_id: &str) -> Result<(), String> {
        let mut guard = self
            .plans
            .lock()
            .map_err(|_| "planner plan registry lock is poisoned".to_string())?;
        if guard.contains_key(plan_id) {
            return Err("plan_id is already registered".to_string());
        }
        let (events_tx, _) = broadcast::channel(512);
        guard.insert(
            plan_id.to_string(),
            Arc::new(PlanEntry {
                state: Mutex::new(PlanEntryState {
                    events: Vec::new(),
                    terminal: false,
                    last_sequence: 0,
                }),
                events_tx,
            }),
        );
        Ok(())
    }

    fn publish_event(&self, plan_id: &str, event: PlanStreamEvent) {
        let entry = match self.plans.lock() {
            Ok(guard) => guard.get(plan_id).cloned(),
            Err(_) => return,
        };
        let Some(entry) = entry else {
            return;
        };
        let mut guard = match entry.state.lock() {
            Ok(guard) => guard,
            Err(_) => return,
        };
        if event.sequence <= guard.last_sequence {
            return;
        }
        guard.last_sequence = event.sequence;
        if PlanSubscription::is_terminal_event(&event) {
            guard.terminal = true;
        }
        guard.events.push(event.clone());
        let _ = entry.events_tx.send(event);
    }

    fn fail_plan(&self, plan_id: &str, detail: &str) {
        let entry = match self.plans.lock() {
            Ok(guard) => guard.get(plan_id).cloned(),
            Err(_) => return,
        };
        let Some(entry) = entry else {
            return;
        };
        let mut guard = match entry.state.lock() {
            Ok(guard) => guard,
            Err(_) => return,
        };
        if guard.terminal {
            return;
        }
        let sequence = guard.last_sequence.saturating_add(1);
        let event = PlanStreamEvent {
            plan_id: plan_id.to_string(),
            sequence,
            stage: STAGE_FAILED.to_string(),
            hop: 0,
            privacy_mode: PrivacyMode::CloudMultiSeat,
            quorum_degraded: false,
            seats: Vec::new(),
            detail: detail.to_string(),
            pack_sha256: None,
            workspace_rev: None,
            frozen_artifact: None,
            error_code: Some("PLANNER_ERROR".to_string()),
        };
        guard.last_sequence = sequence;
        guard.terminal = true;
        guard.events.push(event.clone());
        let _ = entry.events_tx.send(event);
    }

    pub(crate) fn subscribe_plan(
        &self,
        plan_id: &str,
    ) -> Result<PlanSubscription, (&'static str, String)> {
        let entry = match self.plans.lock() {
            Ok(guard) => guard.get(plan_id).cloned(),
            Err(_) => {
                return Err((
                    ERR_PLAN_BUS_UNAVAILABLE,
                    "planner plan registry lock is poisoned".to_string(),
                ))
            }
        };
        let Some(entry) = entry else {
            return Err((
                ERR_PLAN_NOT_FOUND,
                "plan_id was not found on this host".to_string(),
            ));
        };
        // Subscribe before snapshotting so no event emitted between the
        // snapshot and the live listener can be lost.
        let receiver = entry.events_tx.subscribe();
        let (buffered, terminal) = match entry.state.lock() {
            Ok(guard) => (guard.events.clone(), guard.terminal),
            Err(_) => {
                return Err((
                    ERR_PLAN_BUS_UNAVAILABLE,
                    "planner plan state lock is poisoned".to_string(),
                ))
            }
        };
        Ok(PlanSubscription {
            entry,
            buffered,
            terminal,
            receiver,
            cursor: 0,
        })
    }

    fn live_workspace_rev(&self, fallback: &str) -> Result<String, SandboxError> {
        match &self.workspace_rev_provider {
            Some(provider) => provider(),
            None => Ok(fallback.to_string()),
        }
    }
}

impl HostService {
    #[cfg(feature = "agent-sandbox")]
    pub(super) fn execute_plan_start(
        &self,
        _peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let parsed = match parse_plan_start_args(&request.args) {
            Ok(parsed) => parsed,
            Err(message) => {
                return RpcResponse::error(request_id, "ERROR", ERR_INVALID_REQUEST, &message);
            }
        };
        let bus = match self.planner_bus() {
            Ok(bus) => bus,
            Err(message) => {
                return RpcResponse::error(request_id, "ERROR", ERR_PLAN_BUS_UNAVAILABLE, &message);
            }
        };
        let workspace_root = match bus.resolve_workspace_root(parsed.workspace_root.as_deref()) {
            Ok(root) => root,
            Err((code, message)) => {
                return RpcResponse::error(request_id, "ERROR", code, &message);
            }
        };
        let workspace_rev = match bus.resolve_workspace_rev() {
            Ok(rev) if !rev.trim().is_empty() => rev,
            Ok(_) => "PENDING_SNAPSHOT".to_string(),
            Err(SandboxError::WorkspaceRevDrift { .. }) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_WORKSPACE_REV_DRIFT,
                    "workspace revision drifted while starting the plan",
                );
            }
            Err(_) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_INVALID_REQUEST,
                    "failed to resolve live workspace revision",
                );
            }
        };
        let now_ms = crate::sandbox::approval_ledger::now_ms();
        let suffix = bus.next_id_suffix(now_ms);
        let plan_id = format!("plan-{suffix}");
        let session_id = match parsed.session_id {
            Some(session_id) => session_id,
            None => format!("plan-session-{suffix}"),
        };
        if let Err(message) = bus.ensure_proxy_session(&session_id, &plan_id, now_ms) {
            return RpcResponse::error(request_id, "ERROR", ERR_INVALID_REQUEST, &message);
        }
        let planner_config = match bus.build_planner_config(
            &plan_id,
            &session_id,
            &parsed.goal,
            &workspace_root,
            &parsed.mode,
        ) {
            Ok(config) => config,
            Err(message) => {
                return RpcResponse::error(request_id, "ERROR", ERR_INVALID_REQUEST, &message);
            }
        };
        let engine = match PlannerEngine::new(
            planner_config,
            bus.ledger.clone(),
            bus.proxy_ledger.clone(),
            bus.taint.clone(),
        ) {
            Ok(engine) => Arc::new(engine),
            Err(error) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    error.error_code(),
                    &format!("failed to initialize planner engine: {error}"),
                );
            }
        };
        if let Err(message) = bus.register_plan(&plan_id) {
            return RpcResponse::error(request_id, "ERROR", ERR_PLAN_BUS_UNAVAILABLE, &message);
        }
        let mut receiver = engine.subscribe();
        let bus_for_forward = bus.clone();
        let plan_id_for_forward = plan_id.clone();
        let runner = tokio::spawn(async move {
            let _ = engine.run().await;
        });
        tokio::spawn(async move {
            let mut saw_terminal = false;
            loop {
                match receiver.recv().await {
                    Ok(event) => {
                        let terminal = PlanSubscription::is_terminal_event(&event);
                        bus_for_forward.publish_event(&plan_id_for_forward, event);
                        if terminal {
                            saw_terminal = true;
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            let _ = runner.await;
            if !saw_terminal {
                bus_for_forward.fail_plan(
                    &plan_id_for_forward,
                    "planner task ended without a terminal event",
                );
            }
        });
        RpcResponse::ok(
            request_id,
            json!({
                "plan_id": plan_id,
                "session_id": session_id,
                "workspace_rev": workspace_rev,
                "state": STAGE_SCOUTING,
            }),
        )
    }

    #[cfg(feature = "agent-sandbox")]
    pub(super) fn execute_plan_approve(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let parsed = match parse_plan_approve_args(&request.args) {
            Ok(parsed) => parsed,
            Err(message) => {
                let plan_id = request
                    .args
                    .get("plan_id")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                let approval_id = request
                    .args
                    .get("approval_id")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                return plan_error_response(
                    request_id,
                    plan_id,
                    approval_id,
                    ERR_INVALID_REQUEST,
                    &message,
                    None,
                    None,
                );
            }
        };
        let Some(peer_id) = peer.map(str::trim).filter(|value| !value.is_empty()) else {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_PEER_UNAUTHORIZED,
                "peer authorization is required for plan.approve",
                None,
                None,
            );
        };
        let bus = match self.planner_bus() {
            Ok(bus) => bus,
            Err(message) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_PLAN_BUS_UNAVAILABLE,
                    &message,
                    None,
                    None,
                );
            }
        };
        let peers = match crate::peers::load(&self.config_dir) {
            Ok(peers) => peers,
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_PEER_UNAUTHORIZED,
                    "peer is not authorized or has been revoked",
                    None,
                    None,
                );
            }
        };
        let Some(peer_record) = peers
            .iter()
            .find(|record| record.client_node_id == peer_id && !record.revoked)
        else {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_PEER_UNAUTHORIZED,
                "peer is not authorized or has been revoked",
                None,
                None,
            );
        };
        let ledger = bus.ledger.clone();
        let plan_session = match ledger.get_plan_session(&parsed.plan_id) {
            Ok(Some(session)) => session,
            Ok(None) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_PLAN_NOT_FOUND,
                    "plan_id was not found on this host",
                    None,
                    None,
                );
            }
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_INVALID_REQUEST,
                    "plan session lookup failed",
                    None,
                    None,
                );
            }
        };
        if plan_session.privacy_mode == PRIVACY_MODE_LOCAL_BLOCKED_NO_BACKEND {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_INVALID_REQUEST,
                "plan is blocked by the local-only privacy gate and cannot be approved or denied",
                Some(plan_session.state.as_str()),
                None,
            );
        }
        if parsed.decision == "approve" && plan_session.state != STAGE_FROZEN {
            let (code, message) = if matches!(
                plan_session.state.as_str(),
                "EXECUTING" | "DENIED" | "APPROVED"
            ) {
                (
                    ERR_APPROVAL_REPLAY,
                    "plan approval has already been resolved or replayed",
                )
            } else {
                (
                    ERR_INVALID_REQUEST,
                    "plan is not frozen and cannot be approved",
                )
            };
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                code,
                message,
                Some(plan_session.state.as_str()),
                None,
            );
        }
        let Some(artifact_sha256) = plan_session
            .artifact_sha256
            .as_deref()
            .filter(|value| !value.trim().is_empty())
        else {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_INVALID_REQUEST,
                "plan has no frozen artifact to approve",
                Some(plan_session.state.as_str()),
                None,
            );
        };
        let artifact = match load_frozen_plan_artifact(&ledger, artifact_sha256) {
            Ok(artifact) => artifact,
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_INVALID_REQUEST,
                    "frozen plan artifact failed integrity verification",
                    Some(plan_session.state.as_str()),
                    None,
                );
            }
        };
        if artifact.plan_id != parsed.plan_id
            || artifact.approval_id != parsed.approval_id
            || artifact.session_id != plan_session.session_id
            || artifact.privacy_mode == PrivacyMode::LocalBlockedNoBackend
        {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &parsed.approval_id,
                ERR_INVALID_REQUEST,
                "frozen plan artifact binding does not match the plan session",
                Some(plan_session.state.as_str()),
                None,
            );
        }
        let intent_hash = compute_plan_intent_hash(
            &artifact.plan_id,
            &artifact.pack_sha256,
            &artifact.artifact_sha256,
            &artifact.workspace_rev,
        );
        let record = match ledger.get(&parsed.approval_id) {
            Ok(Some(record)) => record,
            Ok(None) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_APPROVAL_NOT_FOUND,
                    "approval not found",
                    Some(plan_session.state.as_str()),
                    None,
                );
            }
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &parsed.approval_id,
                    ERR_INVALID_REQUEST,
                    "approval ledger lookup failed",
                    Some(plan_session.state.as_str()),
                    None,
                );
            }
        };
        if record.state != PENDING_APPROVAL {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_APPROVAL_REPLAY,
                "approval has already been resolved or replayed",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        if record.intent_hash != intent_hash
            || record.workspace_base_rev != artifact.workspace_rev
            || record.data_egress_scope != artifact.data_egress_scope
            || record.nonce != artifact.nonce
            || record.expires_at_ms != artifact.expires_at_ms
            || record.seq_id != artifact.ledger_seq_id
        {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_INVALID_REQUEST,
                "frozen plan artifact does not match the approval ledger binding",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        if parsed.nonce != record.nonce || parsed.expires_at_ms != record.expires_at_ms {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_SIGNATURE_INVALID,
                "plan approval nonce or expiry does not match the frozen plan",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let registered_pubkey = peer_record.strongbox_pubkey_spki_b64.as_deref();
        let candidate_pubkey = match registered_pubkey {
            Some(bound) => {
                if let Some(provided) = parsed.pubkey_spki_b64.as_deref() {
                    if provided != bound {
                        return plan_error_response(
                            request_id,
                            &parsed.plan_id,
                            &record.approval_id,
                            ERR_SIGNATURE_INVALID,
                            "provided strongbox public key does not match the paired peer key",
                            Some(record.state.as_str()),
                            Some(record.seq_id),
                        );
                    }
                }
                bound
            }
            None => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    ERR_SIGNATURE_INVALID,
                    "paired peer has no registered strongbox public key",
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
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    ERR_SIGNATURE_INVALID,
                    "plan approval record cannot be canonicalized",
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
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_SIGNATURE_INVALID,
                "plan approval signature verification failed",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let now_ms = crate::sandbox::approval_ledger::now_ms();
        if now_ms >= record.expires_at_ms {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &record.approval_id,
                ERR_APPROVAL_EXPIRED,
                "plan approval has expired",
                Some(record.state.as_str()),
                Some(record.seq_id),
            );
        }
        let signature_bytes = match strongbox::decode_base64_strict(&parsed.signature_der_b64) {
            Ok(bytes) => bytes,
            Err(_) => {
                return plan_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    ERR_SIGNATURE_INVALID,
                    "plan approval signature decoding failed",
                    Some(record.state.as_str()),
                    Some(record.seq_id),
                );
            }
        };
        let signature_hex = hex_encode_bytes(&signature_bytes);
        let transition = if parsed.decision == "approve" {
            let live_workspace_rev = match bus.live_workspace_rev(&record.workspace_base_rev) {
                Ok(rev) => rev,
                Err(error) => {
                    return plan_ledger_error_response(
                        request_id,
                        &parsed.plan_id,
                        &record.approval_id,
                        &error,
                    );
                }
            };
            ledger.try_transition_to_executing(
                &record.approval_id,
                &live_workspace_rev,
                peer_id,
                &signature_hex,
                now_ms,
            )
        } else {
            ledger.mark_denied(&record.approval_id, peer_id, &signature_hex, now_ms)
        };
        let updated = match transition {
            Ok(updated) => updated,
            Err(error) => {
                return plan_ledger_error_response(
                    request_id,
                    &parsed.plan_id,
                    &record.approval_id,
                    &error,
                );
            }
        };
        let mut updated_plan = plan_session;
        updated_plan.state = if parsed.decision == "approve" {
            "EXECUTING".to_string()
        } else {
            "DENIED".to_string()
        };
        updated_plan.updated_ms = now_ms;
        if let Err(error) = ledger.upsert_plan_session(&updated_plan) {
            return plan_error_response(
                request_id,
                &parsed.plan_id,
                &updated.approval_id,
                ERR_INVALID_REQUEST,
                &format!("failed to persist plan approval state: {error}"),
                Some(updated.state.as_str()),
                Some(updated.seq_id),
            );
        }
        if let Ok(approval_bus) = self.approval_bus() {
            approval_bus.broadcast_resolved(&updated);
        }
        RpcResponse::ok(
            request_id,
            json!({
                "plan_id": parsed.plan_id,
                "approval_id": updated.approval_id,
                "state": updated.state,
                "ledger_seq_id": updated.seq_id,
            }),
        )
    }
}

