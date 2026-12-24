//! Read-only in-process workspace evidence collection, redaction, sentinel
//! detection, and deterministic P0/P1/P2 token-budget trimming.

use std::collections::BTreeSet;
use std::fs;
use std::path::{Component, Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::proxy::sse::estimate_tokens_for_bytes;
use crate::sandbox::approval_ledger::ApprovalLedger;
use crate::sandbox::readback::{capture_readback_evidence, ReadBackEvidence};
use crate::sandbox::worktree::head_rev;

use super::{
    planner_now_ms, sha256_hex_bytes, MissingEvidenceRequest, PlannerError,
};

pub const DEFAULT_EVIDENCE_BUDGET_TOKENS: usize = 20_000;
pub const P0_BUDGET_PERCENT: usize = 50;
pub const P1_BUDGET_PERCENT: usize = 35;
pub const P2_BUDGET_PERCENT: usize = 15;
pub const SCOUT_HYPOTHESIS_MAX_TOKENS: usize = 800;
pub const PRIVACY_SCOPE_LOCAL_ONLY: &str = "local_only";
pub const PRIVACY_SCOPE_CLOUD_OK: &str = "cloud_ok";
pub const LOCAL_ONLY_SENTINEL: &str = ".abel-local-only";

const MAX_READ_SLICE_BYTES: u64 = 2 * 1024 * 1024;
const MAX_READ_LINES: usize = 400;
const MAX_RG_FILE_BYTES: u64 = 1024 * 1024;
const MAX_RG_LINE_CHARS: usize = 400;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EvidenceTreeEntry {
    pub path: String,
    pub depth: usize,
    pub kind: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EvidenceSlice {
    pub slice_id: String,
    pub kind: String,
    pub path: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start_line: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub end_line: Option<u64>,
    pub content: String,
    pub priority: u8,
    pub tokens: usize,
    pub privacy_scope: String,
    pub redacted: bool,
    #[serde(default)]
    pub truncated: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct EvidencePack {
    pub schema_version: u32,
    pub workspace_rev: String,
    pub generated_ms: i64,
    pub slices: Vec<EvidenceSlice>,
    pub contains_local_only: bool,
    pub scout_hypothesis: Option<String>,
    pub scout_hypothesis_is_authoritative: bool,
    pub scout_hypothesis_tokens: usize,
    pub total_tokens: usize,
    pub used_p0_tokens: usize,
    pub used_p1_tokens: usize,
    pub used_p2_tokens: usize,
    pub refill_rounds: u32,
    pub truncated: bool,
}

impl EvidencePack {
    pub fn new(workspace_rev: impl Into<String>, slices: Vec<EvidenceSlice>) -> Self {
        let mut pack = Self {
            schema_version: 1,
            workspace_rev: workspace_rev.into(),
            generated_ms: planner_now_ms(),
            slices,
            contains_local_only: false,
            scout_hypothesis: None,
            scout_hypothesis_is_authoritative: false,
            scout_hypothesis_tokens: 0,
            total_tokens: 0,
            used_p0_tokens: 0,
            used_p1_tokens: 0,
            used_p2_tokens: 0,
            refill_rounds: 0,
            truncated: false,
        };
        pack.recompute_local_only();
        pack
    }

    pub fn recompute_local_only(&mut self) {
        if self
            .slices
            .iter()
            .any(|slice| slice.privacy_scope == PRIVACY_SCOPE_LOCAL_ONLY)
        {
            self.contains_local_only = true;
        }
    }

    pub fn set_scout_hypothesis(&mut self, hypothesis: &str) {
        let (redacted, _) = redact_secrets(hypothesis);
        let max_bytes = SCOUT_HYPOTHESIS_MAX_TOKENS * 4;
        let bounded = truncate_utf8(&redacted, max_bytes);
        if bounded.trim().is_empty() {
            self.scout_hypothesis = None;
            self.scout_hypothesis_tokens = 0;
        } else {
            self.scout_hypothesis_tokens = estimate_tokens_for_bytes(bounded.len()).max(0) as usize;
            self.scout_hypothesis = Some(bounded.to_string());
        }
        self.scout_hypothesis_is_authoritative = false;
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WorkspaceSnapshot {
    pub root: PathBuf,
    pub head_rev: String,
    pub readback: ReadBackEvidence,
    pub workspace_rev: String,
}

impl WorkspaceSnapshot {
    /// Captures a deterministic workspace revision by combining `git rev-parse
    /// HEAD` with the host read-back evidence digest (so uncommitted edits
    /// also change the revision and trigger drift protection).
    pub fn capture(root: impl AsRef<Path>) -> Result<Self, PlannerError> {
        let canonical_root = fs::canonicalize(root.as_ref())?;
        if !canonical_root.is_dir() {
            return Err(PlannerError::InvalidInput(format!(
                "workspace root is not a directory: {}",
                canonical_root.display()
            )));
        }
        let readback = capture_readback_evidence(&canonical_root)?;
        let head = head_rev(&canonical_root)?;
        let material = format!(
            "abel-workspace-rev-v1|{}|{}",
            head, readback.evidence_sha256
        );
        let workspace_rev = sha256_hex_bytes(material.as_bytes());
        Ok(Self {
            root: canonical_root,
            head_rev: head,
            readback,
            workspace_rev,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReadSliceResult {
    pub path: String,
    pub start_line: u64,
    pub end_line: u64,
    pub content: String,
    pub privacy_scope: String,
    pub redacted: bool,
    pub total_lines: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SearchHit {
    pub path: String,
    pub line_number: u64,
    pub line: String,
    pub privacy_scope: String,
    pub redacted: bool,
}

fn canonical_root(root: &Path) -> Result<PathBuf, PlannerError> {
    let canonical = fs::canonicalize(root)?;
    if !canonical.is_dir() {
        return Err(PlannerError::InvalidInput(format!(
            "workspace root is not a directory: {}",
            canonical.display()
        )));
    }
    Ok(canonical)
}

fn is_sensitive_relative(relative: &Path) -> bool {
    for component in relative.components() {
        let Component::Normal(part) = component else {
            continue;
        };
        let Some(text) = part.to_str() else {
            return true;
        };
        let lower = text.to_ascii_lowercase();
        if lower == ".git" {
            return true;
        }
        let is_sensitive = lower.starts_with(".env")
            || lower.ends_with(".pem")
            || lower.ends_with(".key")
            || lower.ends_with(".p12")
            || lower.ends_with(".pfx")
            || lower.ends_with(".jks")
            || lower.ends_with(".keystore")
            || lower.contains("credentials")
            || lower.contains("secret")
            || lower == "id_rsa"
            || lower == "id_ed25519";
        if is_sensitive {
            return true;
        }
    }
    false
}

fn validate_relative_components(relative: &Path) -> Result<(), PlannerError> {
    if relative.as_os_str().is_empty() || relative.is_absolute() {
        return Err(PlannerError::InvalidInput(
            "path must be a non-empty workspace-relative path".to_string(),
        ));
    }
    for component in relative.components() {
        match component {
            Component::Normal(_) | Component::CurDir => {}
            _ => {
                return Err(PlannerError::InvalidInput(format!(
                    "path escapes workspace root: {}",
                    relative.display()
                )))
            }
        }
    }
    Ok(())
}

/// Resolves a workspace-relative path, rejecting `..`, absolute paths, any
/// symlink component, sensitive filenames, and post-canonicalize escapes.
fn resolve_inside_root(root: &Path, relative: &str) -> Result<PathBuf, PlannerError> {
    let canonical = canonical_root(root)?;
    let rel = Path::new(relative);
    validate_relative_components(rel)?;
    if is_sensitive_relative(rel) {
        return Err(PlannerError::InvalidInput(format!(
            "path denied by sensitive-file policy: {relative}"
        )));
    }
    let mut current = canonical.clone();
    for component in rel.components() {
        let Component::Normal(part) = component else {
            continue;
        };
        current.push(part);
        let metadata = fs::symlink_metadata(&current)?;
        if metadata.file_type().is_symlink() {
            return Err(PlannerError::InvalidInput(format!(
                "symlink rejected in workspace path: {relative}"
            )));
        }
    }
    let resolved = fs::canonicalize(&current)?;
    if !resolved.starts_with(&canonical) {
        return Err(PlannerError::InvalidInput(format!(
            "resolved path escapes workspace root: {relative}"
        )));
    }
    Ok(resolved)
}

/// Upward sentinel probe: any file inside a directory (or descendant) that
/// contains `.abel-local-only` is marked `local_only`.
pub fn is_local_only_path(root: &Path, absolute: &Path) -> Result<bool, PlannerError> {
    let canonical = canonical_root(root)?;
    if absolute
        .file_name()
        .and_then(|name| name.to_str())
        .map(|name| name == LOCAL_ONLY_SENTINEL)
        .unwrap_or(false)
    {
        return Ok(true);
    }
    let metadata = fs::symlink_metadata(absolute)?;
    let mut cursor = if metadata.is_dir() {
        absolute.to_path_buf()
    } else {
        absolute
            .parent()
            .map(Path::to_path_buf)
            .unwrap_or_else(|| canonical.clone())
    };
    loop {
        if cursor.join(LOCAL_ONLY_SENTINEL).symlink_metadata().is_ok() {
            return Ok(true);
        }
        if cursor == canonical {
            break;
        }
        match cursor.parent() {
            Some(parent) if parent.starts_with(&canonical) => cursor = parent.to_path_buf(),
            _ => break,
        }
    }
    Ok(false)
}

pub fn has_root_local_only_sentinel(root: &Path) -> Result<bool, PlannerError> {
    let canonical = canonical_root(root)?;
    Ok(canonical.join(LOCAL_ONLY_SENTINEL).symlink_metadata().is_ok())
}

fn truncate_utf8(text: &str, max_bytes: usize) -> &str {
    if text.len() <= max_bytes {
        return text;
    }
    let mut end = max_bytes;
    while end > 0 && !text.is_char_boundary(end) {
        end -= 1;
    }
    &text[..end]
}

/// Deterministic read-only directory listing, sorted by path, never following
/// symlinks and omitting sensitive filenames and `.abel-local-only` markers.
pub fn list_tree(
    root: impl AsRef<Path>,
    max_depth: usize,
    max_entries: usize,
) -> Result<Vec<EvidenceTreeEntry>, PlannerError> {
    let canonical = canonical_root(root.as_ref())?;
    let max_entries = max_entries.max(1);
    let max_depth = max_depth.min(16);
    let mut entries = Vec::new();
    collect_tree(
        &canonical,
        &canonical,
        0,
        max_depth,
        max_entries,
        &mut entries,
    )?;
    entries.sort_by(|left, right| left.path.cmp(&right.path));
    Ok(entries)
}

fn collect_tree(
    root: &Path,
    dir: &Path,
    depth: usize,
    max_depth: usize,
    max_entries: usize,
    entries: &mut Vec<EvidenceTreeEntry>,
) -> Result<(), PlannerError> {
    if depth >= max_depth || entries.len() >= max_entries {
        return Ok(());
    }
    let mut children: Vec<_> = fs::read_dir(dir)?
        .filter_map(Result::ok)
        .collect();
    children.sort_by_key(|entry| entry.file_name());
    for child in children {
        if entries.len() >= max_entries {
            break;
        }
        let path = child.path();
        let Ok(metadata) = fs::symlink_metadata(&path) else {
            continue;
        };
        if metadata.file_type().is_symlink() {
            continue;
        }
        let Ok(relative) = path.strip_prefix(root) else {
            continue;
        };
        let Some(relative_str) = relative.to_str() else {
            continue;
        };
        if relative_str == LOCAL_ONLY_SENTINEL || is_sensitive_relative(relative) {
            continue;
        }
        let kind = if metadata.is_dir() { "dir" } else { "file" };
        entries.push(EvidenceTreeEntry {
            path: format!("{relative_str}{}", if metadata.is_dir() { "/" } else { "" }),
            depth: depth + 1,
            kind: kind.to_string(),
        });
        if metadata.is_dir() {
            collect_tree(
                root,
                &path,
                depth + 1,
                max_depth,
                max_entries,
                entries,
            )?;
        }
    }
    Ok(())
}

pub fn read_slice(
    root: impl AsRef<Path>,
    relative_path: &str,
    start_line: Option<u64>,
    end_line: Option<u64>,
) -> Result<ReadSliceResult, PlannerError> {
    let canonical = canonical_root(root.as_ref())?;
    let resolved = resolve_inside_root(&canonical, relative_path)?;
    let metadata = fs::symlink_metadata(&resolved)?;
    if metadata.is_dir() {
        return Err(PlannerError::InvalidInput(format!(
            "cannot read directory as a file: {relative_path}"
        )));
    }
    if metadata.len() > MAX_READ_SLICE_BYTES {
        return Err(PlannerError::InvalidInput(format!(
            "file exceeds read-slice size limit: {relative_path}"
        )));
    }
    let bytes = fs::read(&resolved)?;
    let text = String::from_utf8_lossy(&bytes).into_owned();
    let lines: Vec<&str> = text.lines().collect();
    let total_lines = lines.len();
    let start = start_line.unwrap_or(1).max(1) as usize;
    let requested_end = end_line
        .map(|value| value.max(start as u64) as usize)
        .unwrap_or_else(|| start.saturating_add(199));
    let end = requested_end
        .min(start.saturating_add(MAX_READ_LINES - 1))
        .min(total_lines.max(start));
    let selected = if start <= total_lines {
        lines[start - 1..end.min(total_lines)].join("\n")
    } else {
        String::new()
    };
    let (content, redacted) = redact_secrets(&selected);
    let privacy_scope = if is_local_only_path(&canonical, &resolved)? {
        PRIVACY_SCOPE_LOCAL_ONLY.to_string()
    } else {
        PRIVACY_SCOPE_CLOUD_OK.to_string()
    };
    Ok(ReadSliceResult {
        path: relative_path.to_string(),
        start_line: start as u64,
        end_line: end.max(start) as u64,
        content,
        privacy_scope,
        redacted,
        total_lines,
    })
}

fn line_matches(line: &str, query: &str) -> bool {
    line.contains(query)
}

pub fn rg_search(
    root: impl AsRef<Path>,
    query: &str,
    max_hits: Option<usize>,
) -> Result<Vec<SearchHit>, PlannerError> {
    let canonical = canonical_root(root.as_ref())?;
    let query = query.trim();
    if query.is_empty() || query.len() > 256 {
        return Err(PlannerError::InvalidInput(
            "rg_search query must be 1..=256 bytes".to_string(),
        ));
    }
    let max_hits = max_hits.unwrap_or(20).clamp(1, 100);
    let mut hits = Vec::new();
    search_dir(&canonical, &canonical, query, max_hits, &mut hits)?;
    Ok(hits)
}

fn search_dir(
    root: &Path,
    dir: &Path,
    query: &str,
    max_hits: usize,
    hits: &mut Vec<SearchHit>,
) -> Result<(), PlannerError> {
    if hits.len() >= max_hits {
        return Ok(());
    }
    let mut children: Vec<_> = fs::read_dir(dir)?.filter_map(Result::ok).collect();
    children.sort_by_key(|entry| entry.file_name());
    for child in children {
        if hits.len() >= max_hits {
            break;
        }
        let path = child.path();
        let Ok(metadata) = fs::symlink_metadata(&path) else {
            continue;
        };
        if metadata.file_type().is_symlink() {
            continue;
        }
        let Ok(relative) = path.strip_prefix(root) else {
            continue;
        };
        let Some(relative_str) = relative.to_str() else {
            continue;
        };
        if relative_str == LOCAL_ONLY_SENTINEL || is_sensitive_relative(relative) {
            continue;
        }
        if metadata.is_dir() {
            search_dir(root, &path, query, max_hits, hits)?;
            continue;
        }
        if metadata.len() > MAX_RG_FILE_BYTES {
            continue;
        }
        let Ok(bytes) = fs::read(&path) else {
            continue;
        };
        if bytes.contains(&0) {
            continue;
        }
        let text = String::from_utf8_lossy(&bytes);
        let privacy_scope = if is_local_only_path(root, &path)? {
            PRIVACY_SCOPE_LOCAL_ONLY.to_string()
        } else {
            PRIVACY_SCOPE_CLOUD_OK.to_string()
        };
        for (index, line) in text.lines().enumerate() {
            if hits.len() >= max_hits {
                break;
            }
            if !line_matches(line, query) {
                continue;
            }
            let bounded = truncate_utf8(line, MAX_RG_LINE_CHARS);
            let (redacted_line, redacted) = redact_secrets(bounded);
            hits.push(SearchHit {
                path: relative_str.to_string(),
                line_number: (index + 1) as u64,
                line: redacted_line,
                privacy_scope: privacy_scope.clone(),
                redacted,
            });
        }
    }
    Ok(())
}

pub fn git_status(root: impl AsRef<Path>) -> Result<String, PlannerError> {
    let canonical = canonical_root(root.as_ref())?;
    let evidence = capture_readback_evidence(&canonical)?;
    Ok(evidence.status_porcelain)
}

fn replace_prefixed_tokens(input: &str) -> (String, bool) {
    const PREFIXES: [&str; 6] = ["sk-", "ghp_", "github_pat_", "AKIA", "xoxb-", "AIza"];
    let mut out = String::with_capacity(input.len());
    let mut cursor = 0usize;
    let mut redacted = false;
    loop {
        let next = PREFIXES
            .iter()
            .filter_map(|prefix| input[cursor..].find(prefix).map(|index| (cursor + index, *prefix)))
            .min_by_key(|(index, _)| *index);
        let Some((start, prefix)) = next else {
            out.push_str(&input[cursor..]);
            break;
        };
        out.push_str(&input[cursor..start]);
        let token_start = start + prefix.len();
        let mut end = token_start;
        for (offset, character) in input[token_start..].char_indices() {
            if character.is_ascii_alphanumeric() || matches!(character, '_' | '-' | '.') {
                end = token_start + offset + character.len_utf8();
            } else {
                break;
            }
        }
        if end > token_start {
            out.push_str("[REDACTED]");
            redacted = true;
            cursor = end;
        } else {
            // Isolated prefix with no credential body; drop it to guarantee
            // forward progress without prompting repeated replacement.
            out.push_str("[REDACTED_PREFIX]");
            redacted = true;
            cursor = token_start;
        }
    }
    (out, redacted)
}

fn replace_bearer_tokens(input: &str) -> (String, bool) {
    let lower = input.to_ascii_lowercase();
    let Some(index) = lower.find("bearer ") else {
        return (input.to_string(), false);
    };
    let value_start = index + "bearer ".len();
    let mut value_end = value_start;
    for (offset, character) in input[value_start..].char_indices() {
        if character.is_whitespace() || matches!(character, '"' | '\'' | ',' | '}') {
            break;
        }
        value_end = value_start + offset + character.len_utf8();
    }
    if value_end <= value_start {
        return (input.to_string(), false);
    }
    let mut out = input[..value_start].to_string();
    out.push_str("[REDACTED]");
    out.push_str(&input[value_end..]);
    (out, true)
}

fn replace_key_value_secrets(input: &str) -> (String, bool) {
    let lower = input.to_ascii_lowercase();
    const KEYS: [&str; 7] = [
        "password",
        "passwd",
        "api_key",
        "apikey",
        "secret",
        "token",
        "authorization",
    ];
    let mut ranges: Vec<(usize, usize)> = Vec::new();
    for key in KEYS {
        let mut search_from = 0usize;
        while let Some(relative) = lower[search_from..].find(key) {
            let key_start = search_from + relative;
            let key_end = key_start + key.len();
            let rest = &lower[key_end..];
            let trimmed = rest.trim_start();
            let skipped = rest.len() - trimmed.len();
            let Some(separator) = trimmed.chars().next() else {
                break;
            };
            if !matches!(separator, '=' | ':') {
                search_from = key_end;
                continue;
            }
            let mut value_start = key_end + skipped + separator.len_utf8();
            while value_start < input.len()
                && matches!(input.as_bytes()[value_start], b' ' | b'"' | b'\'')
            {
                value_start += 1;
            }
            let mut value_end = value_start;
            for (offset, character) in input[value_start..].char_indices() {
                if character.is_whitespace() || matches!(character, '"' | '\'' | ',' | '}' | '\n') {
                    break;
                }
                value_end = value_start + offset + character.len_utf8();
            }
            if value_end > value_start {
                ranges.push((value_start, value_end));
            }
            search_from = value_end.max(key_end);
        }
    }
    if ranges.is_empty() {
        return (input.to_string(), false);
    }
    ranges.sort();
    let mut out = String::with_capacity(input.len());
    let mut cursor = 0usize;
    for (start, end) in ranges {
        if start < cursor {
            continue;
        }
        out.push_str(&input[cursor..start]);
        out.push_str("[REDACTED]");
        cursor = end;
    }
    out.push_str(&input[cursor..]);
    (out, true)
}

/// Basic deterministic secret redaction (PEM blocks, prefixed API keys,
/// Bearer tokens, and `password=`/`token:` style key-value pairs).
pub fn redact_secrets(input: &str) -> (String, bool) {
    let (without_pem, pem_redacted) = if input.contains("-----BEGIN")
        && input.contains("PRIVATE KEY-----")
    {
        ("[REDACTED_PRIVATE_KEY]\n".to_string(), true)
    } else {
        (input.to_string(), false)
    };
    let (step1, redacted1) = replace_prefixed_tokens(&without_pem);
    let (step2, redacted2) = replace_bearer_tokens(&step1);
    let (step3, redacted3) = replace_key_value_secrets(&step2);
    (
        step3,
        pem_redacted || redacted1 || redacted2 || redacted3,
    )
}

/// Deterministic P0/P1/P2 token trimming: 50% / 35% / 15% of the total budget.
pub fn apply_budget(pack: &mut EvidencePack, budget_tokens: usize) {
    let budget_tokens = budget_tokens.max(1);
    let caps = [
        budget_tokens.saturating_mul(P0_BUDGET_PERCENT) / 100,
        budget_tokens.saturating_mul(P1_BUDGET_PERCENT) / 100,
        budget_tokens.saturating_mul(P2_BUDGET_PERCENT) / 100,
    ];
    let mut used = [0usize; 3];
    let mut kept = Vec::new();
    let mut any_truncated = false;
    for slice in pack.slices.drain(..) {
        let priority = slice.priority.min(2) as usize;
        let cap = caps[priority];
        let remaining = cap.saturating_sub(used[priority]);
        if remaining == 0 {
            continue;
        }
        let mut next = slice;
        let tokens = estimate_tokens_for_bytes(next.content.len()).max(0) as usize;
        if tokens > remaining {
            let max_bytes = remaining.saturating_mul(4);
            let bounded = truncate_utf8(&next.content, max_bytes).to_string();
            let new_tokens = estimate_tokens_for_bytes(bounded.len()) as usize;
            if new_tokens == 0 {
                continue;
            }
            next.content = bounded;
            next.tokens = new_tokens;
            next.truncated = true;
            any_truncated = true;
            used[priority] = used[priority].saturating_add(new_tokens);
        } else {
            next.tokens = tokens;
            used[priority] = used[priority].saturating_add(tokens);
        }
        kept.push(next);
    }
    if let Some(hypothesis) = pack.scout_hypothesis.clone() {
        pack.set_scout_hypothesis(&hypothesis);
    }
    pack.slices = kept;
    pack.used_p0_tokens = used[0];
    pack.used_p1_tokens = used[1];
    pack.used_p2_tokens = used[2];
    pack.total_tokens = used[0].saturating_add(used[1]).saturating_add(used[2]);
    pack.truncated |= any_truncated;
    pack.recompute_local_only();
}

fn slice_from_read(result: ReadSliceResult) -> EvidenceSlice {
    let tokens = estimate_tokens_for_bytes(result.content.len()) as usize;
    let id_material = format!(
        "ReadSlice|{}|{}|{}|{}",
        result.path, result.start_line, result.end_line, result.content
    );
    EvidenceSlice {
        slice_id: sha256_hex_bytes(id_material.as_bytes()),
        kind: "ReadSlice".to_string(),
        path: result.path,
        start_line: Some(result.start_line),
        end_line: Some(result.end_line),
        content: result.content,
        priority: 0,
        tokens,
        privacy_scope: result.privacy_scope,
        redacted: result.redacted,
        truncated: false,
    }
}

/// Executes one structured Hop-1 evidence request deterministically in-process
/// (no LLM round-trip).
pub fn execute_missing_request(
    root: &Path,
    request: &MissingEvidenceRequest,
) -> Result<Vec<EvidenceSlice>, PlannerError> {
    match request {
        MissingEvidenceRequest::ReadSlice {
            path,
            start_line,
            end_line,
        } => {
            let result = read_slice(root, path, *start_line, *end_line)?;
            Ok(vec![slice_from_read(result)])
        }
        MissingEvidenceRequest::RgSearch { query, max_hits } => {
            let hits = rg_search(root, query, *max_hits)?;
            let mut slices = Vec::with_capacity(hits.len());
            for hit in hits {
                let tokens = estimate_tokens_for_bytes(hit.line.len()) as usize;
                let id_material = format!(
                    "RgSearch|{}|{}|{}",
                    hit.path, hit.line_number, hit.line
                );
                slices.push(EvidenceSlice {
                    slice_id: sha256_hex_bytes(id_material.as_bytes()),
                    kind: "RgSearch".to_string(),
                    path: hit.path,
                    start_line: Some(hit.line_number),
                    end_line: Some(hit.line_number),
                    content: hit.line,
                    priority: 0,
                    tokens,
                    privacy_scope: hit.privacy_scope,
                    redacted: hit.redacted,
                    truncated: false,
                });
            }
            Ok(slices)
        }
    }
}

pub fn persist_evidence_pack(
    ledger: &ApprovalLedger,
    pack: &EvidencePack,
) -> Result<String, PlannerError> {
    let bytes = serde_json::to_vec(pack)?;
    let sha = ledger.put_cas_blob("evidence_pack", &bytes)?;
    Ok(sha)
}

pub fn load_evidence_pack(
    ledger: &ApprovalLedger,
    sha256: &str,
) -> Result<EvidencePack, PlannerError> {
    let blob = ledger
        .get_cas_blob(sha256)?
        .ok_or_else(|| PlannerError::ArtifactIntegrity(format!("evidence pack not found: {sha256}")))?;
    if blob.kind != "evidence_pack" {
        return Err(PlannerError::ArtifactIntegrity(format!(
            "cas blob kind mismatch: expected evidence_pack, got {}",
            blob.kind
        )));
    }
    let pack: EvidencePack = serde_json::from_slice(&blob.bytes)?;
    Ok(pack)
}

/// Collects unique request descriptions and canonical dedup keys for caveats.
pub fn deduplicate_missing_requests(
    requests: &[MissingEvidenceRequest],
) -> Vec<MissingEvidenceRequest> {
    let mut seen = BTreeSet::new();
    let mut unique = Vec::new();
    for request in requests {
        if seen.insert(request.dedup_key()) {
            unique.push(request.clone());
        }
    }
    unique
}