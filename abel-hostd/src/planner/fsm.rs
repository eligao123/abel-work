//! Five-stage planning FSM:
//! `Init -> Scouting(hop=0) -> PreBroadcastGate -> Broadcasting ->
//! [RefillPending -> Refilling(hop=1) -> PreBroadcastGate -> Broadcasting] ->
//! Converging -> Frozen | Blocked | Failed`.

use std::collections::BTreeSet;
use std::fs;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::sync::broadcast as tokio_broadcast;
use tokio::time::timeout;

use crate::proxy::ledger::Ledger;
use crate::proxy::server::TargetScope;
use crate::proxy::taint::TaintScanner;
use crate::sandbox::approval_ledger::{ApprovalLedger, PlanSessionRecord};

use super::artifact::{self, FrozenPlanArtifact};
use super::broadcast::{self, PreBroadcastGateOutcome, SeatOutput};
use super::evidence::{self, persist_evidence_pack};
use super::scout;
use super::{
    planner_now_ms, sha256_hex_bytes, MissingEvidenceRequest, PlanStreamEvent, PlannerConfig,
    PlannerError, PrivacyMode, SeatConfig, SeatProgress, WorkspaceSnapshot,
    ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE, SEAT_STATUS_DONE,
    SEAT_STATUS_PRUNED, STAGE_BLOCKED, STAGE_BROADCASTING, STAGE_CONVERGING, STAGE_FAILED,
    STAGE_FROZEN, STAGE_PRIVACY_GATE, STAGE_REFILLING, STAGE_SCOUTING,
};

#[derive(Debug, Clone)]
pub struct PlanOutcome {
    pub plan_id: String,
    pub final_state: String,
    pub privacy_mode: PrivacyMode,
    pub quorum_degraded: bool,
    pub degradation_reason: Option<String>,
    pub pack_sha256: Option<String>,
    pub workspace_rev: Option<String>,
    pub frozen_artifact: Option<FrozenPlanArtifact>,
    pub approval_id: Option<String>,
    pub error_code: Option<String>,
    pub refill_hop: u8,
    pub converger_used: bool,
    pub events: Vec<PlanStreamEvent>,
}

pub struct PlannerEngine {
    config: PlannerConfig,
    ledger: Arc<ApprovalLedger>,
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
    events_tx: tokio_broadcast::Sender<PlanStreamEvent>,
    sequence: AtomicU64,
    history: Mutex<Vec<PlanStreamEvent>>,
    created_ms: i64,
}

impl PlannerEngine {
    pub fn new(
        mut config: PlannerConfig,
        ledger: Arc<ApprovalLedger>,
        proxy_ledger: Arc<Ledger>,
        taint: Arc<TaintScanner>,
    ) -> Result<Self, PlannerError> {
        if config.plan_id.trim().is_empty() {
            return Err(PlannerError::InvalidInput(
                "plan_id must not be empty".to_string(),
            ));
        }
        if config.session_id.trim().is_empty() {
            return Err(PlannerError::InvalidInput(
                "session_id must not be empty".to_string(),
            ));
        }
        if config.goal.trim().is_empty() {
            return Err(PlannerError::InvalidInput(
                "goal must not be empty".to_string(),
            ));
        }
        if config.seats.is_empty() {
            return Err(PlannerError::InvalidInput(
                "planner requires at least one seat".to_string(),
            ));
        }
        let canonical = fs::canonicalize(&config.workspace_root)?;
        if !canonical.is_dir() {
            return Err(PlannerError::InvalidInput(format!(
                "workspace root is not a directory: {}",
                canonical.display()
            )));
        }
        config.workspace_root = canonical;
        if config.evidence_budget_tokens == 0 {
            config.evidence_budget_tokens = evidence::DEFAULT_EVIDENCE_BUDGET_TOKENS;
        }
        if config.max_output_tokens <= 0 {
            config.max_output_tokens = 512;
        }
        if config.approval_ttl_ms <= 0 {
            config.approval_ttl_ms = 15 * 60 * 1_000;
        }
        if proxy_ledger.get_session(&config.session_id)?.is_none() {
            return Err(PlannerError::InvalidInput(format!(
                "proxy session not found: {}",
                config.session_id
            )));
        }
        let (events_tx, _) = tokio_broadcast::channel(512);
        Ok(Self {
            config,
            ledger,
            proxy_ledger,
            taint,
            events_tx,
            sequence: AtomicU64::new(0),
            history: Mutex::new(Vec::new()),
            created_ms: planner_now_ms(),
        })
    }

    pub fn subscribe(&self) -> tokio_broadcast::Receiver<PlanStreamEvent> {
        self.events_tx.subscribe()
    }

    pub fn events(&self) -> Vec<PlanStreamEvent> {
        self.history
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_default()
    }

    pub fn config(&self) -> &PlannerConfig {
        &self.config
    }

    fn effective_seats(&self) -> Result<Vec<SeatConfig>, PlannerError> {
        let mut seats = self.config.seats.clone();
        if seats.is_empty() {
            return Err(PlannerError::InvalidInput(
                "planner requires at least one seat".to_string(),
            ));
        }
        if self.config.mode.eq_ignore_ascii_case("deep")
            && !seats
                .iter()
                .any(|seat| seat.role.eq_ignore_ascii_case("RealityCheck"))
        {
            let mut extra = seats[0].clone();
            extra.role = "RealityCheck".to_string();
            seats.push(extra);
        }
        Ok(seats)
    }

    #[allow(clippy::too_many_arguments)]
    fn emit_event(
        &self,
        stage: &str,
        hop: u8,
        privacy_mode: PrivacyMode,
        quorum_degraded: bool,
        seats: &[SeatProgress],
        detail: String,
        pack_sha256: Option<String>,
        workspace_rev: Option<String>,
        frozen_artifact: Option<FrozenPlanArtifact>,
        error_code: Option<String>,
    ) -> PlanStreamEvent {
        let sequence = self.sequence.fetch_add(1, Ordering::SeqCst).saturating_add(1);
        let event = PlanStreamEvent {
            plan_id: self.config.plan_id.clone(),
            sequence,
            stage: stage.to_string(),
            hop,
            privacy_mode,
            quorum_degraded,
            seats: seats.to_vec(),
            detail,
            pack_sha256,
            workspace_rev,
            frozen_artifact,
            error_code,
        };
        let _ = self.events_tx.send(event.clone());
        if let Ok(mut history) = self.history.lock() {
            history.push(event.clone());
        }
        event
    }

    #[allow(clippy::too_many_arguments)]
    fn upsert_session_with_rev(
        &self,
        workspace_rev: &str,
        hop: u8,
        state: &str,
        privacy_mode: &str,
        pack_sha256: Option<String>,
        artifact_sha256: Option<String>,
        approval_id: Option<String>,
        error_code: Option<String>,
    ) -> Result<(), PlannerError> {
        let record = PlanSessionRecord {
            plan_id: self.config.plan_id.clone(),
            session_id: self.config.session_id.clone(),
            goal: self.config.goal.clone(),
            workspace_rev: if workspace_rev.trim().is_empty() {
                "PENDING_SNAPSHOT".to_string()
            } else {
                workspace_rev.to_string()
            },
            state: state.to_string(),
            hop: hop.min(1) as i64,
            privacy_mode: privacy_mode.to_string(),
            pack_sha256,
            artifact_sha256,
            approval_id,
            error_code,
            created_ms: self.created_ms,
            updated_ms: planner_now_ms(),
        };
        self.ledger.upsert_plan_session(&record)?;
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    fn finish_blocked(
        &self,
        workspace_rev: Option<&str>,
        hop: u8,
        privacy_mode: PrivacyMode,
        quorum_degraded: bool,
        seats: &[SeatProgress],
        pack_sha256: Option<String>,
        workspace_rev_owned: Option<String>,
        error_code: &str,
        detail: String,
    ) -> Result<PlanOutcome, PlannerError> {
        let rev = workspace_rev
            .map(ToOwned::to_owned)
            .or_else(|| workspace_rev_owned.clone())
            .unwrap_or_default();
        self.upsert_session_with_rev(
            &rev,
            hop,
            "BLOCKED",
            privacy_mode.as_str(),
            pack_sha256.clone(),
            None,
            None,
            Some(error_code.to_string()),
        )?;
        self.emit_event(
            STAGE_BLOCKED,
            hop,
            privacy_mode,
            quorum_degraded,
            seats,
            detail,
            pack_sha256.clone(),
            workspace_rev_owned,
            None,
            Some(error_code.to_string()),
        );
        Ok(PlanOutcome {
            plan_id: self.config.plan_id.clone(),
            final_state: STAGE_BLOCKED.to_string(),
            privacy_mode,
            quorum_degraded,
            degradation_reason: None,
            pack_sha256,
            workspace_rev: Some(rev).filter(|value| !value.trim().is_empty()),
            frozen_artifact: None,
            approval_id: None,
            error_code: Some(error_code.to_string()),
            refill_hop: hop,
            converger_used: false,
            events: self.events(),
        })
    }

    #[allow(clippy::too_many_arguments)]
    fn finish_failed(
        &self,
        workspace_rev: Option<&str>,
        hop: u8,
        privacy_mode: PrivacyMode,
        quorum_degraded: bool,
        seats: &[SeatProgress],
        pack_sha256: Option<String>,
        workspace_rev_owned: Option<String>,
        error: &PlannerError,
        detail: &str,
    ) -> Result<PlanOutcome, PlannerError> {
        let error_code = error.error_code().to_string();
        let rev = workspace_rev
            .map(ToOwned::to_owned)
            .or_else(|| workspace_rev_owned.clone())
            .unwrap_or_default();
        self.upsert_session_with_rev(
            &rev,
            hop,
            "FAILED",
            privacy_mode.as_str(),
            pack_sha256.clone(),
            None,
            None,
            Some(error_code.clone()),
        )?;
        self.emit_event(
            STAGE_FAILED,
            hop,
            privacy_mode,
            quorum_degraded,
            seats,
            format!("{detail}: {error}"),
            pack_sha256.clone(),
            workspace_rev_owned,
            None,
            Some(error_code.clone()),
        );
        Ok(PlanOutcome {
            plan_id: self.config.plan_id.clone(),
            final_state: STAGE_FAILED.to_string(),
            privacy_mode,
            quorum_degraded,
            degradation_reason: None,
            pack_sha256,
            workspace_rev: Some(rev).filter(|value| !value.trim().is_empty()),
            frozen_artifact: None,
            approval_id: None,
            error_code: Some(error_code),
            refill_hop: hop,
            converger_used: false,
            events: self.events(),
        })
    }

    pub async fn run(&self) -> PlanOutcome {
        match self.run_inner().await {
            Ok(outcome) => outcome,
            Err(error) => {
                let error_code = error.error_code().to_string();
                let seats: Vec<SeatProgress> = self
                    .config
                    .seats
                    .iter()
                    .map(SeatProgress::pending)
                    .collect();
                self.emit_event(
                    STAGE_FAILED,
                    0,
                    PrivacyMode::CloudMultiSeat,
                    false,
                    &seats,
                    format!("planner failed: {error}"),
                    None,
                    None,
                    None,
                    Some(error_code.clone()),
                );
                PlanOutcome {
                    plan_id: self.config.plan_id.clone(),
                    final_state: STAGE_FAILED.to_string(),
                    privacy_mode: PrivacyMode::CloudMultiSeat,
                    quorum_degraded: false,
                    degradation_reason: None,
                    pack_sha256: None,
                    workspace_rev: None,
                    frozen_artifact: None,
                    approval_id: None,
                    error_code: Some(error_code),
                    refill_hop: 0,
                    converger_used: false,
                    events: self.events(),
                }
            }
        }
    }

    fn progress_from_gate(seats: &[SeatConfig], gate: &PreBroadcastGateOutcome) -> Vec<SeatProgress> {
        seats
            .iter()
            .map(|seat| SeatProgress {
                role: seat.role.clone(),
                model_id: seat.endpoint.model_id.clone(),
                status: if gate.excluded_cloud_seats.contains(&seat.role) {
                    SEAT_STATUS_PRUNED.to_string()
                } else {
                    super::SEAT_STATUS_PENDING.to_string()
                },
                elapsed_ms: 0,
            })
            .collect()
    }

    fn progress_all_pruned(seats: &[SeatConfig]) -> Vec<SeatProgress> {
        seats
            .iter()
            .map(|seat| SeatProgress {
                role: seat.role.clone(),
                model_id: seat.endpoint.model_id.clone(),
                status: SEAT_STATUS_PRUNED.to_string(),
                elapsed_ms: 0,
            })
            .collect()
    }

    fn append_round_caveats(caveats: &mut Vec<String>, round: &broadcast::BroadcastRound) {
        for result in &round.results {
            if result.status == SEAT_STATUS_DONE {
                continue;
            }
            match result.status.as_str() {
                "TIMED_OUT" => caveats.push(format!(
                    "Seat {} timed out after {}ms (SEAT_TIMEOUT)",
                    result.role, result.elapsed_ms
                )),
                _ => {
                    let code = result
                        .error_code
                        .as_deref()
                        .unwrap_or("SEAT_FAILED");
                    if code == super::ERROR_CODE_BLOCK_BUDGET {
                        caveats.push(format!(
                            "Seat {} pruned by atomic token budget cap (BLOCK_BUDGET)",
                            result.role
                        ));
                    } else if result.local_unavailable {
                        caveats.push(format!(
                            "Seat {} local backend unavailable ({})",
                            result.role, code
                        ));
                    } else {
                        caveats.push(format!("Seat {} failed ({})", result.role, code));
                    }
                }
            }
        }
    }

    fn describe_missing(requests: &[MissingEvidenceRequest]) -> String {
        if requests.is_empty() {
            return ": (no structured request returned)".to_string();
        }
        let descriptions: Vec<String> = requests
            .iter()
            .take(5)
            .map(MissingEvidenceRequest::describe)
            .collect();
        format!(": {}", descriptions.join(", "))
    }

    fn build_converger_prompt(goal: &str, done: &[(String, SeatOutput)]) -> String {
        let seats: Vec<serde_json::Value> = done
            .iter()
            .map(|(role, output)| {
                serde_json::json!({
                    "role": role,
                    "summary": output.summary,
                    "plan_steps": output.plan_steps,
                    "touched_files": output.touched_files,
                    "risks": output.risks,
                    "dissent": output.dissent,
                })
            })
            .collect();
        serde_json::to_string(&serde_json::json!({
            "task": "plan.converge",
            "goal": goal,
            "seat_outputs": seats,
            "instruction": "Seats substantively disagree. Return one JSON object using the same seat schema (summary, plan_steps, risks, dissent). Preserve dissent explicitly in the dissent field; do not invent evidence.",
        }))
        .unwrap_or_else(|_| "{}".to_string())
    }

    async fn run_inner(&self) -> Result<PlanOutcome, PlannerError> {
        let cfg = &self.config;
        let seats = self.effective_seats()?;
        let pending_progress: Vec<SeatProgress> =
            seats.iter().map(SeatProgress::pending).collect();
        self.emit_event(
            STAGE_SCOUTING,
            0,
            PrivacyMode::CloudMultiSeat,
            false,
            &pending_progress,
            "deterministic phase-0 scout starting".to_string(),
            None,
            None,
            None,
            None,
        );

        let snapshot = match WorkspaceSnapshot::capture(&cfg.workspace_root) {
            Ok(snapshot) => snapshot,
            Err(error) => {
                return self.finish_failed(
                    None,
                    0,
                    PrivacyMode::CloudMultiSeat,
                    false,
                    &pending_progress,
                    None,
                    None,
                    &error,
                    "workspace snapshot capture failed",
                )
            }
        };
        let workspace_rev = snapshot.workspace_rev.clone();
        self.upsert_session_with_rev(
            &workspace_rev,
            0,
            STAGE_SCOUTING,
            PrivacyMode::CloudMultiSeat.as_str(),
            None,
            None,
            None,
            None,
        )?;

        let mut pack = match scout::phase0_evidence_pack(
            &cfg.workspace_root,
            &snapshot,
            cfg.evidence_budget_tokens,
        ) {
            Ok(pack) => pack,
            Err(error) => {
                return self.finish_failed(
                    None,
                    0,
                    PrivacyMode::CloudMultiSeat,
                    false,
                    &pending_progress,
                    None,
                    Some(workspace_rev),
                    &error,
                    "phase-0 evidence collection failed",
                )
            }
        };
        let mut pack_sha = match persist_evidence_pack(&self.ledger, &pack) {
            Ok(sha) => sha,
            Err(error) => {
                return self.finish_failed(
                    None,
                    0,
                    PrivacyMode::CloudMultiSeat,
                    false,
                    &pending_progress,
                    None,
                    Some(workspace_rev),
                    &error,
                    "evidence pack CAS persistence failed",
                )
            }
        };

        if let Some(scout_endpoint) = cfg.scout_endpoint.clone() {
            let skip_cloud_scout = scout_endpoint.target_scope == TargetScope::CloudByok
                && pack.contains_local_only;
            if !skip_cloud_scout {
                match scout::run_flash_scouting(
                    self.proxy_ledger.clone(),
                    self.taint.clone(),
                    &cfg.session_id,
                    &scout_endpoint,
                    &cfg.plan_id,
                    &cfg.goal,
                    &cfg.workspace_root,
                    &mut pack,
                    cfg.evidence_budget_tokens,
                    cfg.scout_max_rounds,
                    cfg.max_output_tokens,
                )
                .await
                {
                    Ok(()) => {
                        pack_sha = persist_evidence_pack(&self.ledger, &pack)?;
                    }
                    Err(error @ PlannerError::BudgetExceeded { .. }) => {
                        return self.finish_failed(
                            None,
                            0,
                            PrivacyMode::CloudMultiSeat,
                            false,
                            &pending_progress,
                            Some(pack_sha),
                            Some(workspace_rev),
                            &error,
                            "scout LLM call exceeded token budget",
                        )
                    }
                    Err(error @ PlannerError::WorkspaceRevDrift { .. }) => {
                        return self.finish_failed(
                            None,
                            0,
                            PrivacyMode::CloudMultiSeat,
                            false,
                            &pending_progress,
                            Some(pack_sha),
                            Some(workspace_rev),
                            &error,
                            "workspace drifted during scout",
                        )
                    }
                    Err(PlannerError::TaintBlocked(_)) => {
                        // Taint scanner already latched the session; the
                        // pre-broadcast gate below will prune all cloud seats.
                    }
                    Err(_) => {
                        // Keep deterministic phase-0 evidence; taint/privacy
                        // decisions are still made by the explicit gate.
                    }
                }
            }
        }
        self.upsert_session_with_rev(
            &workspace_rev,
            0,
            STAGE_SCOUTING,
            PrivacyMode::CloudMultiSeat.as_str(),
            Some(pack_sha.clone()),
            None,
            None,
            None,
        )?;
        self.emit_event(
            STAGE_SCOUTING,
            0,
            PrivacyMode::CloudMultiSeat,
            false,
            &pending_progress,
            format!(
                "scout sealed evidence pack v{} ({} slices, {} tokens, local_only={})",
                pack.schema_version,
                pack.slices.len(),
                pack.total_tokens,
                pack.contains_local_only
            ),
            Some(pack_sha.clone()),
            Some(workspace_rev.clone()),
            None,
            None,
        );

        // Hop-0 pre-broadcast gate.
        let gate = match broadcast::evaluate_pre_broadcast_gate(
            &self.proxy_ledger,
            &self.taint,
            &cfg.session_id,
            &pack,
            &seats,
        ) {
            Ok(gate) => gate,
            Err(PlannerError::LocalBackendUnavailable) => {
                return self.finish_blocked(
                    None,
                    0,
                    PrivacyMode::LocalBlockedNoBackend,
                    true,
                    &Self::progress_all_pruned(&seats),
                    Some(pack_sha),
                    Some(workspace_rev),
                    ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE,
                    "local-only evidence latched and no local-only seat is configured".to_string(),
                )
            }
            Err(error) => return Err(error),
        };
        self.emit_event(
            STAGE_PRIVACY_GATE,
            0,
            gate.privacy_mode,
            gate.quorum_degraded,
            &Self::progress_from_gate(&seats, &gate),
            format!(
                "pre-broadcast gate: active={} excluded_cloud={} tainted={} latch_reason={}",
                gate.active_seats.join(","),
                gate.excluded_cloud_seats.join(","),
                gate.tainted,
                gate.latch_reason.as_deref().unwrap_or("none")
            ),
            Some(pack_sha.clone()),
            Some(workspace_rev.clone()),
            None,
            None,
        );
        self.upsert_session_with_rev(
            &workspace_rev,
            0,
            STAGE_PRIVACY_GATE,
            gate.privacy_mode.as_str(),
            Some(pack_sha.clone()),
            None,
            None,
            None,
        )?;

        let mut final_gate = gate.clone();
        let round = match broadcast::broadcast_seats(
            self.proxy_ledger.clone(),
            self.taint.clone(),
            cfg,
            &cfg.session_id,
            &cfg.goal,
            0,
            &pack,
            &seats,
            &final_gate,
        )
        .await
        {
            Ok(round) => round,
            Err(error) => {
                return self.finish_failed(
                    None,
                    0,
                    final_gate.privacy_mode,
                    final_gate.quorum_degraded,
                    &Self::progress_from_gate(&seats, &final_gate),
                    Some(pack_sha),
                    Some(workspace_rev),
                    &error,
                    "hop-0 broadcast failed",
                )
            }
        };
        let mut final_results = round.results.clone();
        let mut final_progress = round.progress.clone();
        let mut final_quorum_degraded = round.quorum_degraded;
        let mut final_degradation_reason = round.degradation_reason.clone();
        let mut current_hop = 0u8;
        let mut caveats: Vec<String> = Vec::new();
        let done_count = |results: &[broadcast::SeatRunResult]| {
            results
                .iter()
                .filter(|result| result.status == SEAT_STATUS_DONE)
                .count()
        };
        self.emit_event(
            STAGE_BROADCASTING,
            0,
            final_gate.privacy_mode,
            final_quorum_degraded,
            &final_progress,
            format!(
                "hop 0 broadcast complete: done={} active={}",
                done_count(&final_results),
                final_gate.active_seat_indices.len()
            ),
            Some(pack_sha.clone()),
            Some(workspace_rev.clone()),
            None,
            None,
        );
        if done_count(&final_results) == 0 {
            if round.local_unavailable_count > 0
                && final_gate.privacy_mode == PrivacyMode::LocalDegradedSingle
            {
                return self.finish_blocked(
                    None,
                    0,
                    PrivacyMode::LocalBlockedNoBackend,
                    true,
                    &final_progress,
                    Some(pack_sha),
                    Some(workspace_rev),
                    ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE,
                    "local-only seats were pruned of cloud peers and the local backend is unreachable"
                        .to_string(),
                );
            }
            let code = broadcast::provisional_error_code(&round);
            let error = PlannerError::InvalidInput(format!(
                "no planning seat completed at hop 0 ({code})"
            ));
            return self.finish_failed(
                None,
                0,
                final_gate.privacy_mode,
                final_quorum_degraded,
                &final_progress,
                Some(pack_sha),
                Some(workspace_rev),
                &error,
                "hop-0 broadcast produced zero completed seats",
            );
        }
        Self::append_round_caveats(&mut caveats, &round);

        let needs_refill = final_results.iter().any(|result| {
            result.status == SEAT_STATUS_DONE
                && result
                    .output
                    .as_ref()
                    .map(|output| output.needs_more_evidence || !output.missing_evidence.is_empty())
                    .unwrap_or(false)
        });

        if needs_refill {
            let requests: Vec<MissingEvidenceRequest> = final_results
                .iter()
                .filter(|result| result.status == SEAT_STATUS_DONE)
                .filter_map(|result| result.output.as_ref())
                .flat_map(|output| output.missing_evidence.clone())
                .collect();
            self.emit_event(
                STAGE_REFILLING,
                1,
                final_gate.privacy_mode,
                final_quorum_degraded,
                &final_progress,
                format!(
                    "hop 0 requested {} structured evidence item(s); deterministic refill starting",
                    requests.len()
                ),
                Some(pack_sha.clone()),
                Some(workspace_rev.clone()),
                None,
                None,
            );
            self.upsert_session_with_rev(
                &workspace_rev,
                1,
                STAGE_REFILLING,
                final_gate.privacy_mode.as_str(),
                Some(pack_sha.clone()),
                None,
                None,
                None,
            )?;
            let refill = scout::refill_evidence_pack(
                &cfg.workspace_root,
                &workspace_rev,
                &pack,
                &requests,
                &self.ledger,
                cfg.evidence_budget_tokens,
            );
            match refill {
                Ok((new_pack, new_sha)) => {
                    pack = new_pack;
                    pack_sha = new_sha;
                }
                Err(error @ PlannerError::WorkspaceRevDrift { .. }) => {
                    return self.finish_failed(
                        None,
                        1,
                        final_gate.privacy_mode,
                        final_quorum_degraded,
                        &final_progress,
                        Some(pack_sha),
                        Some(workspace_rev),
                        &error,
                        "workspace drifted between hop 0 and hop 1 (TOCTOU)",
                    )
                }
                Err(error) => {
                    return self.finish_failed(
                        None,
                        1,
                        final_gate.privacy_mode,
                        final_quorum_degraded,
                        &final_progress,
                        Some(pack_sha),
                        Some(workspace_rev),
                        &error,
                        "hop-1 deterministic refill failed",
                    )
                }
            }
            self.emit_event(
                STAGE_REFILLING,
                1,
                final_gate.privacy_mode,
                final_quorum_degraded,
                &final_progress,
                format!(
                    "hop 1 deterministic refill sealed EvidencePack v{} ({} slices, local_only={})",
                    pack.schema_version,
                    pack.slices.len(),
                    pack.contains_local_only
                ),
                Some(pack_sha.clone()),
                Some(workspace_rev.clone()),
                None,
                None,
            );
            // Hop-1 tamper-proof second gate (irreversible taint latch).
            final_gate = match broadcast::evaluate_pre_broadcast_gate(
                &self.proxy_ledger,
                &self.taint,
                &cfg.session_id,
                &pack,
                &seats,
            ) {
                Ok(gate) => gate,
                Err(PlannerError::LocalBackendUnavailable) => {
                    return self.finish_blocked(
                        None,
                        1,
                        PrivacyMode::LocalBlockedNoBackend,
                        true,
                        &Self::progress_all_pruned(&seats),
                        Some(pack_sha),
                        Some(workspace_rev),
                        ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE,
                        "hop 1 local-only evidence latched and no local-only seat exists"
                            .to_string(),
                    )
                }
                Err(error) => return Err(error),
            };
            self.emit_event(
                STAGE_PRIVACY_GATE,
                1,
                final_gate.privacy_mode,
                final_gate.quorum_degraded,
                &Self::progress_from_gate(&seats, &final_gate),
                format!(
                    "hop 1 pre-broadcast gate: active={} excluded_cloud={} tainted={} latch_reason={}",
                    final_gate.active_seats.join(","),
                    final_gate.excluded_cloud_seats.join(","),
                    final_gate.tainted,
                    final_gate.latch_reason.as_deref().unwrap_or("none")
                ),
                Some(pack_sha.clone()),
                Some(workspace_rev.clone()),
                None,
                None,
            );
            self.upsert_session_with_rev(
                &workspace_rev,
                1,
                STAGE_PRIVACY_GATE,
                final_gate.privacy_mode.as_str(),
                Some(pack_sha.clone()),
                None,
                None,
                None,
            )?;
            let round1 = broadcast::broadcast_seats(
                self.proxy_ledger.clone(),
                self.taint.clone(),
                cfg,
                &cfg.session_id,
                &cfg.goal,
                1,
                &pack,
                &seats,
                &final_gate,
            )
            .await;
            let round1 = match round1 {
                Ok(round) => round,
                Err(error) => {
                    return self.finish_failed(
                        None,
                        1,
                        final_gate.privacy_mode,
                        final_gate.quorum_degraded,
                        &Self::progress_from_gate(&seats, &final_gate),
                        Some(pack_sha),
                        Some(workspace_rev),
                        &error,
                        "hop-1 broadcast failed",
                    )
                }
            };
            final_results = round1.results.clone();
            final_progress = round1.progress.clone();
            final_quorum_degraded = round1.quorum_degraded;
            final_degradation_reason = round1.degradation_reason.clone();
            current_hop = 1;
            self.emit_event(
                STAGE_BROADCASTING,
                1,
                final_gate.privacy_mode,
                final_quorum_degraded,
                &final_progress,
                format!(
                    "hop 1 broadcast complete: done={} active={}",
                    done_count(&final_results),
                    final_gate.active_seat_indices.len()
                ),
                Some(pack_sha.clone()),
                Some(workspace_rev.clone()),
                None,
                None,
            );
            if done_count(&final_results) == 0 {
                if round1.local_unavailable_count > 0
                    && final_gate.privacy_mode == PrivacyMode::LocalDegradedSingle
                {
                    return self.finish_blocked(
                        None,
                        1,
                        PrivacyMode::LocalBlockedNoBackend,
                        true,
                        &final_progress,
                        Some(pack_sha),
                        Some(workspace_rev),
                        ERROR_CODE_LOCAL_BACKEND_UNAVAILABLE,
                        "hop 1 local-only seats failed: local backend unreachable".to_string(),
                    );
                }
                let code = broadcast::provisional_error_code(&round1);
                let error = PlannerError::InvalidInput(format!(
                    "no planning seat completed at hop 1 ({code})"
                ));
                return self.finish_failed(
                    None,
                    1,
                    final_gate.privacy_mode,
                    final_quorum_degraded,
                    &final_progress,
                    Some(pack_sha),
                    Some(workspace_rev),
                    &error,
                    "hop-1 broadcast produced zero completed seats",
                );
            }
            Self::append_round_caveats(&mut caveats, &round1);
            // Strict one-hop limit: any remaining gaps become caveats.
            for result in &final_results {
                if result.status != SEAT_STATUS_DONE {
                    continue;
                }
                if let Some(output) = &result.output {
                    if output.needs_more_evidence || !output.missing_evidence.is_empty() {
                        caveats.push(format!(
                            "Seat {} still requested more evidence after the single allowed refill hop{}",
                            result.role,
                            Self::describe_missing(&output.missing_evidence)
                        ));
                    }
                }
            }
        }

        // Converging.
        let done: Vec<(String, SeatOutput)> = final_results
            .iter()
            .filter(|result| result.status == SEAT_STATUS_DONE)
            .filter_map(|result| {
                result
                    .output
                    .clone()
                    .map(|output| (result.role.clone(), output))
            })
            .collect();
        let done_outputs: Vec<SeatOutput> = done.iter().map(|(_, output)| output.clone()).collect();
        let conflict = artifact::has_substantive_conflict(&done_outputs);
        self.emit_event(
            STAGE_CONVERGING,
            current_hop,
            final_gate.privacy_mode,
            final_quorum_degraded,
            &final_progress,
            format!(
                "converging {} completed seat(s); conflict={} converger_configured={}",
                done.len(),
                conflict,
                cfg.converger_endpoint.is_some()
            ),
            Some(pack_sha.clone()),
            Some(workspace_rev.clone()),
            None,
            None,
        );
        self.upsert_session_with_rev(
            &workspace_rev,
            current_hop,
            STAGE_CONVERGING,
            final_gate.privacy_mode.as_str(),
            Some(pack_sha.clone()),
            None,
            None,
            None,
        )?;
        let mut converger_output: Option<SeatOutput> = None;
        let mut converger_used = false;
        if conflict {
            if let Some(converger_endpoint) = cfg.converger_endpoint.clone() {
                if final_gate.tainted
                    && converger_endpoint.target_scope == TargetScope::CloudByok
                {
                    caveats.push(
                        "Converger skipped: cloud endpoint pruned by local-only privacy gate"
                            .to_string(),
                    );
                } else {
                    let prompt = Self::build_converger_prompt(&cfg.goal, &done);
                    let call = broadcast::call_llm_completion(
                        self.proxy_ledger.clone(),
                        self.taint.clone(),
                        &cfg.session_id,
                        &converger_endpoint,
                        "You are an optional planning converger. Respond with one JSON object using the seat schema; never invent evidence.",
                        &prompt,
                        cfg.max_output_tokens,
                    );
                    let timeout_ms = cfg
                        .converger_timeout_ms
                        .max(1)
                        .min(converger_endpoint.timeout_ms.max(1));
                    match timeout(Duration::from_millis(timeout_ms), call).await {
                        Ok(Ok(content)) => {
                            converger_used = true;
                            converger_output = Some(broadcast::parse_seat_output("Converger", &content));
                        }
                        Ok(Err(error)) => caveats.push(format!(
                            "Converger failed ({}): {}",
                            error.error_code(),
                            error
                        )),
                        Err(_) => caveats.push(format!(
                            "Converger timed out after {}ms",
                            timeout_ms
                        )),
                    }
                }
            }
        }
        let merged = artifact::merge_plan_outputs(&done, converger_output.as_ref(), conflict);

        let mut unique_caveats = Vec::new();
        let mut seen = BTreeSet::new();
        for item in caveats {
            if seen.insert(item.clone()) {
                unique_caveats.push(item);
            }
        }
        let created_ms = planner_now_ms();
        let approval_id = format!(
            "appr-plan-{}",
            &sha256_hex_bytes(
                format!(
                    "plan-approval|{}|{}|{}|{}",
                    cfg.plan_id, workspace_rev, pack_sha, created_ms
                )
                .as_bytes()
            )[..24]
        );
        let nonce = sha256_hex_bytes(
            format!("plan-nonce|{}|{}|{}", cfg.plan_id, pack_sha, created_ms).as_bytes(),
        );
        let expires_at_ms = created_ms.saturating_add(cfg.approval_ttl_ms.max(60_000));
        let data_egress_scope = match final_gate.privacy_mode {
            PrivacyMode::CloudMultiSeat => "cloud_byok",
            PrivacyMode::LocalDegradedSingle => "local_only",
            PrivacyMode::LocalBlockedNoBackend => "none",
        }
        .to_string();
        let artifact = FrozenPlanArtifact {
            plan_id: cfg.plan_id.clone(),
            session_id: cfg.session_id.clone(),
            goal: cfg.goal.clone(),
            workspace_rev: workspace_rev.clone(),
            pack_sha256: pack_sha.clone(),
            artifact_sha256: String::new(),
            approval_id,
            nonce,
            expires_at_ms,
            ledger_seq_id: 0,
            privacy_mode: final_gate.privacy_mode,
            data_egress_scope,
            quorum_degraded: final_quorum_degraded,
            degradation_reason: final_degradation_reason.clone(),
            active_seats: final_gate.active_seats.clone(),
            excluded_cloud_seats: final_gate.excluded_cloud_seats.clone(),
            plan_steps: merged.plan_steps,
            touched_files: merged.touched_files,
            risks_and_objections: merged.risks_and_objections,
            preserved_dissent: merged.preserved_dissent,
            unresolved_caveats: unique_caveats,
            created_ms,
        };
        let bundle = match artifact::persist_frozen_plan(&self.ledger, artifact) {
            Ok(bundle) => bundle,
            Err(error) => {
                return self.finish_failed(
                    None,
                    current_hop,
                    final_gate.privacy_mode,
                    final_quorum_degraded,
                    &final_progress,
                    Some(pack_sha),
                    Some(workspace_rev),
                    &error,
                    "frozen plan artifact persistence/approval binding failed",
                )
            }
        };
        let artifact = bundle.artifact;
        let approval_id = artifact.approval_id.clone();
        self.upsert_session_with_rev(
            &workspace_rev,
            current_hop,
            STAGE_FROZEN,
            final_gate.privacy_mode.as_str(),
            Some(pack_sha.clone()),
            Some(artifact.artifact_sha256.clone()),
            Some(approval_id.clone()),
            None,
        )?;
        self.emit_event(
            STAGE_FROZEN,
            current_hop,
            final_gate.privacy_mode,
            final_quorum_degraded,
            &final_progress,
            format!(
                "frozen plan artifact {} bound to PENDING_APPROVAL {} (ledger seq {})",
                artifact.artifact_sha256, artifact.approval_id, artifact.ledger_seq_id
            ),
            Some(pack_sha.clone()),
            Some(workspace_rev.clone()),
            Some(artifact.clone()),
            None,
        );
        Ok(PlanOutcome {
            plan_id: cfg.plan_id.clone(),
            final_state: STAGE_FROZEN.to_string(),
            privacy_mode: final_gate.privacy_mode,
            quorum_degraded: final_quorum_degraded,
            degradation_reason: final_degradation_reason,
            pack_sha256: Some(pack_sha),
            workspace_rev: Some(workspace_rev),
            frozen_artifact: Some(artifact),
            approval_id: Some(approval_id),
            error_code: None,
            refill_hop: current_hop,
            converger_used,
            events: self.events(),
        })
    }
}

pub async fn run_plan(
    config: PlannerConfig,
    ledger: Arc<ApprovalLedger>,
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
) -> Result<PlanOutcome, PlannerError> {
    let engine = PlannerEngine::new(config, ledger, proxy_ledger, taint)?;
    Ok(engine.run().await)
}