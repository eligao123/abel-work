//! Immutable `FrozenPlanArtifact` persistence in `cas_blobs(kind =
//! "frozen_plan")`, approval-ledger binding via `plan-v1` intent hash, and
//! deterministic seat-output merging.

use std::collections::BTreeSet;

use serde::{Deserialize, Serialize};

use crate::sandbox::approval_ledger::{
    ApprovalLedger, ApprovalRecord, PendingApproval,
};
use crate::sandbox::SandboxError;

use super::broadcast::SeatOutput;
use super::{
    sha256_hex_bytes, PlanStep, PlannerError, PrivacyMode, RiskAndObjection,
};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FrozenPlanArtifact {
    pub plan_id: String,
    pub session_id: String,
    pub goal: String,
    pub workspace_rev: String,
    pub pack_sha256: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub artifact_sha256: String,
    pub approval_id: String,
    pub nonce: String,
    pub expires_at_ms: i64,
    pub ledger_seq_id: i64,
    pub privacy_mode: PrivacyMode,
    pub data_egress_scope: String,
    pub quorum_degraded: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub degradation_reason: Option<String>,
    pub active_seats: Vec<String>,
    pub excluded_cloud_seats: Vec<String>,
    pub plan_steps: Vec<PlanStep>,
    pub touched_files: Vec<String>,
    pub risks_and_objections: Vec<RiskAndObjection>,
    pub preserved_dissent: Vec<String>,
    pub unresolved_caveats: Vec<String>,
    pub created_ms: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlanArtifactBundle {
    pub artifact: FrozenPlanArtifact,
    pub approval: ApprovalRecord,
}

/// `SHA256("plan-v1|" + plan_id + "|" + pack_sha256 + "|" + artifact_sha256 +
/// "|" + workspace_rev)`.
pub fn compute_plan_intent_hash(
    plan_id: &str,
    pack_sha256: &str,
    artifact_sha256: &str,
    workspace_rev: &str,
) -> String {
    let material = format!(
        "plan-v1|{}|{}|{}|{}",
        plan_id, pack_sha256, artifact_sha256, workspace_rev
    );
    sha256_hex_bytes(material.as_bytes())
}

/// Persists the artifact's canonical bytes (with `artifact_sha256` omitted
/// from its own preimage) into `cas_blobs` keyed by the SHA-256 digest, and
/// creates the linked `PENDING_APPROVAL` row in one ledger transaction so the
/// sequence id inside the artifact is exact.
pub fn persist_frozen_plan(
    ledger: &ApprovalLedger,
    artifact: FrozenPlanArtifact,
) -> Result<PlanArtifactBundle, PlannerError> {
    for (label, value) in [
        ("plan_id", artifact.plan_id.as_str()),
        ("session_id", artifact.session_id.as_str()),
        ("goal", artifact.goal.as_str()),
        ("workspace_rev", artifact.workspace_rev.as_str()),
        ("pack_sha256", artifact.pack_sha256.as_str()),
        ("approval_id", artifact.approval_id.as_str()),
        ("nonce", artifact.nonce.as_str()),
        ("data_egress_scope", artifact.data_egress_scope.as_str()),
    ] {
        if value.trim().is_empty() {
            return Err(PlannerError::InvalidInput(format!(
                "frozen plan artifact field {label} must not be empty"
            )));
        }
    }
    if artifact.expires_at_ms <= artifact.created_ms {
        return Err(PlannerError::InvalidInput(
            "frozen plan artifact expires_at_ms must be after created_ms".to_string(),
        ));
    }
    let source = artifact;
    let (record, (final_artifact, canonical_bytes)) = ledger
        .insert_pending_with_seq(|seq_id| {
            let mut sealed = source.clone();
            sealed.ledger_seq_id = seq_id;
            sealed.artifact_sha256.clear();
            let bytes = serde_json::to_vec(&sealed)
                .map_err(|error| SandboxError::InvalidInput(format!("artifact json: {error}")))?;
            let artifact_sha256 = sha256_hex_bytes(&bytes);
            sealed.artifact_sha256 = artifact_sha256.clone();
            let intent_hash = compute_plan_intent_hash(
                &sealed.plan_id,
                &sealed.pack_sha256,
                &artifact_sha256,
                &sealed.workspace_rev,
            );
            let normalized_args_json = serde_json::to_string(&serde_json::json!({
                "plan_id": sealed.plan_id,
                "pack_sha256": sealed.pack_sha256,
                "artifact_sha256": artifact_sha256,
                "workspace_rev": sealed.workspace_rev,
            }))
            .map_err(|error| SandboxError::InvalidInput(format!("approval args json: {error}")))?;
            let pending = PendingApproval {
                approval_id: sealed.approval_id.clone(),
                session_id: sealed.session_id.clone(),
                backend_kind: "planner".to_string(),
                tool_name: "plan.freeze".to_string(),
                normalized_args_json,
                workspace_base_rev: sealed.workspace_rev.clone(),
                data_egress_scope: sealed.data_egress_scope.clone(),
                intent_hash,
                nonce: sealed.nonce.clone(),
                expires_at_ms: sealed.expires_at_ms,
                created_ms: sealed.created_ms,
            };
            Ok((pending, (sealed, bytes)))
        })?;
    let stored_sha = ledger.put_cas_blob("frozen_plan", &canonical_bytes)?;
    if stored_sha != final_artifact.artifact_sha256 {
        return Err(PlannerError::ArtifactIntegrity(format!(
            "frozen plan CAS digest mismatch: expected {}, stored {}",
            final_artifact.artifact_sha256, stored_sha
        )));
    }
    Ok(PlanArtifactBundle {
        artifact: final_artifact,
        approval: record,
    })
}

/// Reads the `frozen_plan` CAS blob (re-verifying its SHA-256 in SQLite),
/// deserializes it, and restores the self-addressed `artifact_sha256` field
/// from the verified CAS key.
pub fn load_frozen_plan_artifact(
    ledger: &ApprovalLedger,
    artifact_sha256: &str,
) -> Result<FrozenPlanArtifact, PlannerError> {
    let blob = ledger
        .get_cas_blob(artifact_sha256)?
        .ok_or_else(|| {
            PlannerError::ArtifactIntegrity(format!(
                "frozen plan artifact not found in CAS: {artifact_sha256}"
            ))
        })?;
    if blob.kind != "frozen_plan" {
        return Err(PlannerError::ArtifactIntegrity(format!(
            "CAS blob kind mismatch: expected frozen_plan, got {}",
            blob.kind
        )));
    }
    let mut artifact: FrozenPlanArtifact = serde_json::from_slice(&blob.bytes)?;
    artifact.artifact_sha256 = artifact_sha256.to_string();
    Ok(artifact)
}

fn canonical_steps(output: &SeatOutput) -> Vec<(String, String, String, Vec<String>)> {
    output
        .plan_steps
        .iter()
        .map(|step| {
            (
                step.step_id.clone(),
                step.title.clone(),
                step.rationale.clone(),
                step.touched_files.clone(),
            )
        })
        .collect()
}

fn canonical_risks(output: &SeatOutput) -> Vec<(String, String)> {
    output
        .risks
        .iter()
        .map(|risk| (risk.severity.clone(), risk.summary.clone()))
        .collect()
}

/// Deterministic conflict detector: any explicit conflict/dissent signal, or
/// materially divergent plan steps / risk assessments across successful seats.
pub fn has_substantive_conflict(outputs: &[SeatOutput]) -> bool {
    if outputs.len() < 2 {
        if outputs
            .iter()
            .any(|output| output.conflict || output.dissent.as_deref().map(|d| !d.trim().is_empty()).unwrap_or(false))
        {
            return true;
        }
        return false;
    }
    if outputs.iter().any(|output| {
        output.conflict
            || output
                .dissent
                .as_deref()
                .map(|dissent| !dissent.trim().is_empty())
                .unwrap_or(false)
    }) {
        return true;
    }
    let baseline_steps = canonical_steps(&outputs[0]);
    let baseline_risks = canonical_risks(&outputs[0]);
    for output in &outputs[1..] {
        if canonical_steps(output) != baseline_steps || canonical_risks(output) != baseline_risks {
            return true;
        }
    }
    false
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MergedPlanOutput {
    pub plan_steps: Vec<PlanStep>,
    pub touched_files: Vec<String>,
    pub risks_and_objections: Vec<RiskAndObjection>,
    pub preserved_dissent: Vec<String>,
}

fn truncate_chars(text: &str, max_chars: usize) -> String {
    text.chars().take(max_chars).collect()
}

/// Deterministic no-LLM merge used whenever seats agree (and as fail-safe
/// fallback if an optional converger fails). Always preserves dissent and
/// every risk/objection attribution.
pub fn merge_plan_outputs(
    done: &[(String, SeatOutput)],
    converger: Option<&SeatOutput>,
    conflict: bool,
) -> MergedPlanOutput {
    let mut steps = Vec::new();
    let mut step_keys = BTreeSet::new();
    let sources: Vec<&SeatOutput> = if let Some(converged) = converger {
        if !converged.plan_steps.is_empty() {
            vec![converged]
        } else {
            done.iter().map(|(_, output)| output).collect()
        }
    } else {
        done.iter().map(|(_, output)| output).collect()
    };
    for output in sources {
        for step in &output.plan_steps {
            let key = format!(
                "{}|{}|{}",
                step.step_id, step.title, step.rationale
            );
            if step_keys.insert(key) {
                steps.push(step.clone());
            }
            if steps.len() >= 50 {
                break;
            }
        }
        if steps.len() >= 50 {
            break;
        }
    }
    if steps.is_empty() {
        steps.push(PlanStep {
            step_id: "1".to_string(),
            title: "Execute the approved plan goal".to_string(),
            rationale: "Seats returned no structured steps; synthesized deterministically from the gathered evidence.".to_string(),
            touched_files: Vec::new(),
        });
    }
    let mut touched_files = BTreeSet::new();
    for (_role, output) in done {
        for file in &output.touched_files {
            if !file.trim().is_empty() {
                touched_files.insert(file.clone());
            }
        }
        for step in &output.plan_steps {
            for file in &step.touched_files {
                if !file.trim().is_empty() {
                    touched_files.insert(file.clone());
                }
            }
        }
    }
    if let Some(converged) = converger {
        for file in &converged.touched_files {
            if !file.trim().is_empty() {
                touched_files.insert(file.clone());
            }
        }
        for step in &converged.plan_steps {
            for file in &step.touched_files {
                if !file.trim().is_empty() {
                    touched_files.insert(file.clone());
                }
            }
        }
    }
    for step in &steps {
        for file in &step.touched_files {
            if !file.trim().is_empty() {
                touched_files.insert(file.clone());
            }
        }
    }
    let mut risks = Vec::new();
    for (role, output) in done {
        for risk in &output.risks {
            risks.push(RiskAndObjection {
                seat: role.clone(),
                severity: risk.severity.clone(),
                summary: risk.summary.clone(),
            });
        }
    }
    if let Some(converged) = converger {
        for risk in &converged.risks {
            risks.push(RiskAndObjection {
                seat: "Converger".to_string(),
                severity: risk.severity.clone(),
                summary: risk.summary.clone(),
            });
        }
    }
    let mut preserved_dissent = Vec::new();
    if conflict {
        for (role, output) in done {
            if let Some(dissent) = output.dissent.as_deref() {
                if !dissent.trim().is_empty() {
                    preserved_dissent.push(format!(
                        "{}: {}",
                        role,
                        truncate_chars(dissent.trim(), 600)
                    ));
                }
            }
            let summary = output.summary.trim();
            if !summary.is_empty() {
                preserved_dissent.push(format!(
                    "{}: {}",
                    role,
                    truncate_chars(summary, 600)
                ));
            }
        }
    } else {
        for (role, output) in done {
            if let Some(dissent) = output.dissent.as_deref() {
                if !dissent.trim().is_empty() {
                    preserved_dissent.push(format!(
                        "{}: {}",
                        role,
                        truncate_chars(dissent.trim(), 600)
                    ));
                }
            }
        }
    }
    if let Some(converged) = converger {
        if let Some(dissent) = converged.dissent.as_deref() {
            if !dissent.trim().is_empty() {
                preserved_dissent.push(format!(
                    "Converger: {}",
                    truncate_chars(dissent.trim(), 600)
                ));
            }
        }
    }
    let mut seen = BTreeSet::new();
    preserved_dissent.retain(|item| seen.insert(item.clone()));
    MergedPlanOutput {
        plan_steps: steps,
        touched_files: touched_files.into_iter().collect(),
        risks_and_objections: risks,
        preserved_dissent,
    }
}