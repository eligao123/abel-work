//! Phase-0 deterministic pre-injection, bounded Flash read-only scouting loop
//! (max 3 rounds, max 8 concurrent read-only calls per round), and the strict
//! single Hop-1 deterministic refill.

use std::collections::BTreeSet;
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use serde_json::{json, Value};
use tokio::task::JoinSet;
use tokio::time::timeout;

use crate::proxy::ledger::Ledger;
use crate::proxy::taint::TaintScanner;

use super::broadcast::call_llm_completion;
use super::evidence::{
    self, apply_budget, deduplicate_missing_requests, execute_missing_request, persist_evidence_pack,
    EvidencePack, EvidenceSlice, PRIVACY_SCOPE_CLOUD_OK, PRIVACY_SCOPE_LOCAL_ONLY,
};
use super::{
    extract_json_value, parse_missing_evidence_request, planner_now_ms, sha256_hex_bytes,
    LlmEndpoint, MissingEvidenceRequest, PlannerError, WorkspaceSnapshot,
};

fn make_slice(
    kind: &str,
    path: &str,
    start_line: Option<u64>,
    end_line: Option<u64>,
    content: String,
    priority: u8,
    privacy_scope: &str,
    redacted: bool,
) -> EvidenceSlice {
    let tokens = ((content.len().saturating_add(3)) / 4).max(if content.is_empty() { 0 } else { 1 });
    let id_material = format!(
        "{kind}|{path}|{}|{}|{content}",
        start_line.map(|v| v.to_string()).unwrap_or_default(),
        end_line.map(|v| v.to_string()).unwrap_or_default()
    );
    EvidenceSlice {
        slice_id: sha256_hex_bytes(id_material.as_bytes()),
        kind: kind.to_string(),
        path: path.to_string(),
        start_line,
        end_line,
        content,
        priority,
        tokens,
        privacy_scope: privacy_scope.to_string(),
        redacted,
        truncated: false,
    }
}

/// Phase 0 deterministic pre-injection: zero LLM round-trips, 2-level tree +
/// root manifests (`AGENTS.md`, `Cargo.toml`, `settings.gradle.kts`) + git
/// status.
pub fn phase0_evidence_pack(
    workspace_root: &Path,
    snapshot: &WorkspaceSnapshot,
    budget_tokens: usize,
) -> Result<EvidencePack, PlannerError> {
    let root = &snapshot.root;
    let _ = workspace_root;
    let tree = evidence::list_tree(root, 2, 200)?;
    let tree_content: String = tree
        .iter()
        .map(|entry| format!("{} {}\n", entry.kind, entry.path))
        .collect();
    let mut slices = vec![make_slice(
        "tree",
        ".",
        None,
        None,
        tree_content,
        0,
        PRIVACY_SCOPE_CLOUD_OK,
        false,
    )];
    if evidence::has_root_local_only_sentinel(root)? {
        slices.push(make_slice(
            "local_only_sentinel",
            ".abel-local-only",
            None,
            None,
            "[ABEL_LOCAL_ONLY_SENTINEL]\nabel:scope=local_only\n".to_string(),
            0,
            PRIVACY_SCOPE_LOCAL_ONLY,
            false,
        ));
    }
    for manifest in ["AGENTS.md", "Cargo.toml", "settings.gradle.kts"] {
        let exists = root.join(manifest).symlink_metadata().is_ok();
        if !exists {
            continue;
        }
        if let Ok(result) = evidence::read_slice(root, manifest, Some(1), Some(80)) {
            slices.push(make_slice(
                "manifest",
                manifest,
                Some(result.start_line),
                Some(result.end_line),
                result.content,
                0,
                &result.privacy_scope,
                result.redacted,
            ));
        }
    }
    match evidence::git_status(root) {
        Ok(status) => {
            let bounded: String = status.chars().take(64 * 1024).collect();
            slices.push(make_slice(
                "git_status",
                ".",
                None,
                None,
                bounded,
                1,
                PRIVACY_SCOPE_CLOUD_OK,
                false,
            ));
        }
        Err(_) => {}
    }
    let mut pack = EvidencePack::new(snapshot.workspace_rev.clone(), slices);
    pack.schema_version = 1;
    pack.refill_rounds = 0;
    apply_budget(&mut pack, budget_tokens);
    pack.recompute_local_only();
    Ok(pack)
}

fn scout_prompt(plan_id: &str, goal: &str, pack: &EvidencePack, round: usize, max_rounds: usize) -> String {
    let slices: Vec<Value> = pack
        .slices
        .iter()
        .take(24)
        .map(|slice| {
            let preview: String = slice.content.chars().take(400).collect();
            json!({
                "path": slice.path,
                "kind": slice.kind,
                "priority": slice.priority,
                "privacy_scope": slice.privacy_scope,
                "tokens": slice.tokens,
                "preview": preview,
            })
        })
        .collect();
    serde_json::to_string(&json!({
        "task": "plan.scout.flash_read_only",
        "plan_id": plan_id,
        "goal": goal,
        "round": round,
        "max_rounds": max_rounds,
        "workspace_rev": pack.workspace_rev,
        "contains_local_only": pack.contains_local_only,
        "slices": slices,
        "response_schema": {
            "reads": [
                {"kind": "ReadSlice", "path": "relative/path", "start_line": 1, "end_line": 80},
                {"kind": "RgSearch", "query": "literal substring", "max_hits": 10}
            ],
            "hypothesis": "optional non-authoritative hypothesis (<=800 tokens)"
        },
        "constraints": "Return at most 8 read requests; never request .git or sensitive files; return {\"reads\": []} when enough evidence exists.",
    }))
    .unwrap_or_else(|_| "{}".to_string())
}

/// Runs the bounded Flash read-only scout loop. Every LLM call goes through the
/// proxy ledger preflight/settle path and taint scanner. Cloud endpoints are
/// never called once local-only evidence or a taint latch is present.
#[allow(clippy::too_many_arguments)]
pub async fn run_flash_scouting(
    proxy_ledger: Arc<Ledger>,
    taint: Arc<TaintScanner>,
    session_id: &str,
    endpoint: &LlmEndpoint,
    plan_id: &str,
    goal: &str,
    workspace_root: &Path,
    pack: &mut EvidencePack,
    budget_tokens: usize,
    max_rounds: usize,
    max_output_tokens: i64,
) -> Result<(), PlannerError> {
    let rounds = max_rounds.clamp(1, 3);
    let system_prompt = "You are Flash, a read-only evidence scout. Do not call tools; emit only bounded structured read requests as JSON.";
    for round in 0..rounds {
        if endpoint.target_scope == crate::proxy::server::TargetScope::CloudByok {
            if pack.contains_local_only {
                break;
            }
            let latched = proxy_ledger
                .get_session(session_id)?
                .map(|session| session.taint_state == "LOCAL_ONLY_LATCHED")
                .unwrap_or(true);
            if latched {
                break;
            }
        }
        let prompt = scout_prompt(plan_id, goal, pack, round + 1, rounds);
        let call = call_llm_completion(
            proxy_ledger.clone(),
            taint.clone(),
            session_id,
            endpoint,
            system_prompt,
            &prompt,
            max_output_tokens,
        );
        let outcome = timeout(
            Duration::from_millis(endpoint.timeout_ms.max(1)),
            call,
        )
        .await;
        let content = match outcome {
            Ok(Ok(content)) => content,
            Ok(Err(PlannerError::BudgetExceeded { .. })) => {
                return Err(PlannerError::BudgetExceeded {
                    detail: "scout LLM call exceeded session budget".to_string(),
                })
            }
            Ok(Err(PlannerError::TaintBlocked(detail))) => {
                let _ = taint;
                let _ = detail;
                break;
            }
            Ok(Err(_)) | Err(_) => break,
        };
        let Some(value) = extract_json_value(&content) else {
            break;
        };
        if let Some(hypothesis) = value.get("hypothesis").and_then(Value::as_str) {
            pack.set_scout_hypothesis(hypothesis);
        }
        let reads_value = value
            .get("reads")
            .or_else(|| value.get("read_operations"))
            .or_else(|| value.get("missing_evidence"))
            .and_then(Value::as_array);
        let mut requests = Vec::new();
        if let Some(reads) = reads_value {
            for read in reads.iter().take(8) {
                if let Some(parsed) = parse_missing_evidence_request(read) {
                    requests.push(parsed);
                }
            }
        }
        if requests.is_empty() {
            break;
        }
        let root = workspace_root.to_path_buf();
        let mut tasks = JoinSet::new();
        for (index, request) in requests.into_iter().enumerate() {
            let root = root.clone();
            tasks.spawn(async move {
                let result = execute_missing_request(&root, &request);
                (index, result)
            });
        }
        let mut collected: Vec<(usize, Vec<EvidenceSlice>)> = Vec::new();
        while let Some(joined) = tasks.join_next().await {
            if let Ok((index, Ok(slices))) = joined {
                collected.push((index, slices));
            }
        }
        collected.sort_by_key(|(index, _)| *index);
        let mut new_slices = Vec::new();
        for (_, slices) in collected {
            new_slices.extend(slices);
        }
        if new_slices.is_empty() {
            apply_budget(pack, budget_tokens);
            continue;
        }
        new_slices.extend(pack.slices.clone());
        pack.slices = new_slices;
        apply_budget(pack, budget_tokens);
        pack.recompute_local_only();
    }
    apply_budget(pack, budget_tokens);
    pack.recompute_local_only();
    Ok(())
}

/// Hop-1 deterministic structured evidence refill. Re-captures the workspace
/// snapshot and fails closed with `ERR_WORKSPACE_REV_DRIFT` if any file or
/// HEAD changed since Hop 0. No second LLM planning round is dispatched here.
pub fn refill_evidence_pack(
    workspace_root: &Path,
    expected_workspace_rev: &str,
    pack: &EvidencePack,
    requests: &[MissingEvidenceRequest],
    ledger: &crate::sandbox::approval_ledger::ApprovalLedger,
    budget_tokens: usize,
) -> Result<(EvidencePack, String), PlannerError> {
    let snapshot = WorkspaceSnapshot::capture(workspace_root)?;
    if snapshot.workspace_rev != expected_workspace_rev {
        return Err(PlannerError::WorkspaceRevDrift {
            expected: expected_workspace_rev.to_string(),
            actual: snapshot.workspace_rev,
        });
    }
    let unique_requests = deduplicate_missing_requests(requests);
    let existing_ids: BTreeSet<String> = pack
        .slices
        .iter()
        .map(|slice| slice.slice_id.clone())
        .collect();
    let mut seen_new_ids = BTreeSet::new();
    let mut new_slices = Vec::new();
    for request in unique_requests {
        match execute_missing_request(&snapshot.root, &request) {
            Ok(slices) => {
                for slice in slices {
                    if existing_ids.contains(&slice.slice_id)
                        || !seen_new_ids.insert(slice.slice_id.clone())
                    {
                        continue;
                    }
                    new_slices.push(slice);
                }
            }
            Err(PlannerError::WorkspaceRevDrift { expected, actual }) => {
                return Err(PlannerError::WorkspaceRevDrift { expected, actual });
            }
            Err(_) => {
                // Denied/sensitive/symlink/out-of-bounds requests are skipped
                // fail-closed: no bytes enter the pack.
            }
        }
    }
    let mut merged = pack.clone();
    merged.schema_version = 2;
    merged.generated_ms = planner_now_ms();
    merged.refill_rounds = pack.refill_rounds.saturating_add(1);
    new_slices.extend(pack.slices.clone());
    merged.slices = new_slices;
    merged.contains_local_only = pack.contains_local_only;
    apply_budget(&mut merged, budget_tokens);
    merged.recompute_local_only();
    let pack_sha256 = persist_evidence_pack(ledger, &merged)?;
    Ok((merged, pack_sha256))
}