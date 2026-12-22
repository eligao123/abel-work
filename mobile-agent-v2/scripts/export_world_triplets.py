#!/usr/bin/env python3
"""Verify an offline world transition ledger and export clean training triplets."""

import argparse
from collections import Counter
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import struct
import sys
import tempfile
import unicodedata


TABLE = "v2_world_transitions"
GENESIS = "GENESIS"
HASH_VERSION = "v2-world-transition/1"
# Same order as WorldTransitionCasStore.hashFields in Kotlin.
HASH_COLUMNS = (
    "seq", "entry_id", "prev_entry_hash", "session_id", "task_id", "step_index",
    "recorded_at_ms", "monotonic_nanos",
    "plan_goal_summary", "active_step_index", "active_step_title", "active_step_status",
    "active_target_app", "completed_steps", "total_steps", "recovery_count", "last_recovery_reason",
    "before_package", "before_surface_fingerprint", "before_node_count", "before_raw_bytes",
    "before_dehydrated_bytes", "before_ui_summary",
    "action_id", "action_kind", "action_target_summary", "gate1_status", "gate2_status",
    "risk_level", "prompt_tokens", "completion_tokens",
    "after_package", "after_surface_fingerprint", "after_node_count", "after_ui_summary",
    "outcome_code", "surface_changed", "package_changed", "transition_delta_summary", "tainted",
)
INTEGER_COLUMNS = frozenset((
    "seq", "step_index", "recorded_at_ms", "monotonic_nanos", "active_step_index",
    "completed_steps", "total_steps", "recovery_count", "before_node_count", "before_raw_bytes",
    "before_dehydrated_bytes", "prompt_tokens", "completion_tokens", "after_node_count",
    "surface_changed", "package_changed", "tainted",
))
BOOLEAN_COLUMNS = ("surface_changed", "package_changed", "tainted")
NON_NULL_COLUMNS = (
    "seq", "entry_id", "prev_entry_hash", "session_id", "task_id", "step_index",
    "recorded_at_ms", "monotonic_nanos", "completed_steps", "total_steps", "recovery_count",
    "gate1_status", "outcome_code", "surface_changed", "package_changed", "transition_delta_summary", "tainted",
)
WIDE_INTEGERS = ("seq", "recorded_at_ms", "monotonic_nanos", "prompt_tokens", "completion_tokens")

PII_PATTERNS = tuple(re.compile(pattern, re.IGNORECASE) for pattern in (
    r"(?<!\d)(?:\d{17}[\dX]|\d{15})(?!\d)",
    r"(?<!\d)(?:\d[ .()-]*){13,19}(?!\d)",
    r"(?<![A-Za-z0-9])(?:\+?\d[ .()-]*)?(?:\(\d{2,4}\)[ .-]*|\d{2,4}[ .-]*)\d{3,4}[ .-]*\d{3,5}(?!\d)",
    r"(?:(?<![a-z0-9])(?:otp|code|verification\s*code|one[- ]time\s*(?:code|password|pin))"
    r"|(?:短信)?验证码(?:是|为)?)\s*[:=]?\s*(?:\d[ -]?){4,8}(?!\d)",
    r"\bbearer\s+[A-Za-z0-9._~+/=-]{3,}",
    r"(?<![a-z0-9_])(?:sk-[a-z0-9_-]+|AIza[a-z0-9_-]{8,}|(?:gh[pousr]_|github_pat_|glpat-)[a-z0-9_-]+)",
    r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----",
    r"""(?:\b(?:password|passcode|pin|secret|token|cvv|ssn|api[_ -]?key|access[_ -]?token)\b"""
    r"""|(?:密码|密钥|安全码|口令))["']?\s*(?:[:=]|[是为]\s*[:=]?|\bis\b\s*[:=]?)\s*(?!\[(?:REDACTED[^\]]*)\])\S""",
    r"(?:<|&lt;)\s*/?\s*SURFACE_DATA_",
))
UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
FINGERPRINT = re.compile(r"[0-9a-f]{32,128}")
OPAQUE_ID_COLUMNS = ("entry_id", "session_id", "task_id", "action_id")
FINGERPRINT_COLUMNS = ("before_surface_fingerprint", "after_surface_fingerprint")
PROTECTED_SURFACE = "[PROTECTED_AUTH_SURFACE]"
TYPE_TARGET = re.compile(
    r"TEXT\(len=(?:0|[1-9][0-9]{0,9})\) role="
    r"(?:button|checkbox|edit_text|editable|input|link|list|list_item|menu|"
    r"radio_button|scrollable|search|search_input|switch|tab|text|text_field|toggle|toolbar)",
)


class ExportError(Exception):
    pass


def content_hash(row):
    digest = hashlib.sha256()
    for value in (HASH_VERSION, *(row[column] for column in HASH_COLUMNS)):
        if value is None:
            digest.update(struct.pack(">i", -1))
            continue
        encoded = str(value).encode("utf-8")
        digest.update(struct.pack(">i", len(encoded)))
        digest.update(encoded)
    return digest.hexdigest()


def checked_rows(database):
    previous_hash = GENESIS
    expected_seq = 1
    selected_columns = ", ".join((*HASH_COLUMNS, "content_hash"))
    for row in database.execute(f"SELECT {selected_columns} FROM {TABLE} ORDER BY seq"):
        if row["seq"] != expected_seq:
            raise ExportError(f"chain missing seq={expected_seq}")
        for column in HASH_COLUMNS:
            value = row[column]
            expected_type = int if column in INTEGER_COLUMNS else str
            if value is None and column not in NON_NULL_COLUMNS:
                continue
            if type(value) is not expected_type:
                raise ExportError(f"chain invalid field {column} at seq={expected_seq}")
            if column in BOOLEAN_COLUMNS and value not in (0, 1):
                raise ExportError(f"chain invalid field {column} at seq={expected_seq}")
            if column in INTEGER_COLUMNS and column not in WIDE_INTEGERS and not -(2**31) <= value < 2**31:
                raise ExportError(f"chain invalid field {column} at seq={expected_seq}")
        if row["prev_entry_hash"] != previous_hash:
            raise ExportError(f"chain previous hash mismatch at seq={expected_seq}")
        if row["content_hash"] != content_hash(row):
            raise ExportError(f"chain content hash mismatch at seq={expected_seq}")
        previous_hash = row["content_hash"]
        expected_seq += 1
        yield row
    watermarks = database.execute("SELECT seq FROM sqlite_sequence WHERE name = ?", (TABLE,)).fetchall()
    watermark = watermarks[0]["seq"] if watermarks else 0
    if len(watermarks) > 1 or type(watermark) is not int or watermark != expected_seq - 1:
        raise ExportError(f"chain sequence watermark mismatch at seq={expected_seq}")


def check_pii(row):
    # SQL column names in errors stay fixed even if the row contains arbitrary strings.
    for column in HASH_COLUMNS:
        value = row[column]
        if not isinstance(value, str) or column == "prev_entry_hash":
            continue
        if column in OPAQUE_ID_COLUMNS and UUID.fullmatch(value):
            continue
        if column in FINGERPRINT_COLUMNS and FINGERPRINT.fullmatch(value):
            continue
        normalized = "".join(
            char for char in unicodedata.normalize("NFKC", value)
            if unicodedata.category(char) != "Cf"
        )
        if any(pattern.search(normalized) for pattern in PII_PATTERNS):
            raise ExportError(f"PII check failed in field {column} at seq={row['seq']}")
    if row["outcome_code"] == "AUTH_REQUIRED":
        for column in ("before_ui_summary", "after_ui_summary"):
            if row[column] != PROTECTED_SURFACE:
                raise ExportError(f"protected surface check failed in field {column} at seq={row['seq']}")
    if row["action_kind"] == "TYPE_TEXT":
        target = row["action_target_summary"]
        if target is not None and TYPE_TARGET.fullmatch(target) is None:
            raise ExportError(f"TYPE_TEXT check failed in field action_target_summary at seq={row['seq']}")


def triplet(row, include_meta):
    record = {
        "S_t": {
            "package": row["before_package"],
            "surface_fingerprint": row["before_surface_fingerprint"],
            "node_count": row["before_node_count"],
            "raw_bytes": row["before_raw_bytes"],
            "dehydrated_bytes": row["before_dehydrated_bytes"],
            "ui_summary": row["before_ui_summary"],
        },
        "A_t": {
            "kind": row["action_kind"],
            "target_summary": row["action_target_summary"],
            "gate1_status": row["gate1_status"],
            "gate2_status": row["gate2_status"],
            "risk_level": row["risk_level"],
            "prompt_tokens": row["prompt_tokens"],
            "completion_tokens": row["completion_tokens"],
        },
        "S_t_plus_1": {
            "package": row["after_package"],
            "surface_fingerprint": row["after_surface_fingerprint"],
            "node_count": row["after_node_count"],
            "ui_summary": row["after_ui_summary"],
        },
        "task_plan": {column: row[column] for column in HASH_COLUMNS[8:17]},
        "outcome_code": row["outcome_code"],
        "surface_changed": bool(row["surface_changed"]),
        "package_changed": bool(row["package_changed"]),
        "transition_delta_summary": row["transition_delta_summary"],
    }
    if include_meta:
        metadata_columns = (*HASH_COLUMNS[:8], "action_id", "content_hash")
        record["meta"] = {column: row[column] for column in metadata_columns}
    return record


def export(db_path, out_path, include_meta):
    db_path = db_path.resolve(strict=True)
    out_path = out_path.resolve()
    input_paths = [db_path, *(Path(f"{db_path}{suffix}") for suffix in ("-wal", "-shm", "-journal"))]
    for input_path in input_paths:
        if out_path == input_path or (out_path.exists() and input_path.exists() and out_path.samefile(input_path)):
            raise ExportError("output path overlaps with the SQLite input")
    total = clean = 0
    apps = set()
    outcomes = Counter()
    transitions = Counter()
    staged = None
    try:
        with closing(sqlite3.connect(f"{db_path.as_uri()}?mode=ro", uri=True)) as database:
            database.row_factory = sqlite3.Row
            database.execute("BEGIN")
            with tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", newline="\n", dir=out_path.parent, delete=False,
            ) as output:
                staged = Path(output.name)
                for row in checked_rows(database):
                    total += 1
                    if row["tainted"] or row["gate1_status"] != "PASS":
                        continue
                    check_pii(row)
                    output.write(json.dumps(triplet(row, include_meta), ensure_ascii=False) + "\n")
                    clean += 1
                    packages = (row["before_package"], row["after_package"])
                    apps.update(package for package in packages if package)
                    outcomes[row["outcome_code"]] += 1
                    transitions[(*packages, row["action_kind"], row["outcome_code"])] += 1
        os.replace(staged, out_path)
    finally:
        if staged is not None:
            staged.unlink(missing_ok=True)
    print(f"Total records: {total} | Clean triplets: {clean} | Apps: {len(apps)}")
    print(f"Outcome distribution: {json.dumps(dict(sorted(outcomes.items())), ensure_ascii=False)}")
    print("Top 10 transitions:")
    for (before, after, action, outcome), count in transitions.most_common(10):
        # JSON escaping keeps terminal control characters out of the preview.
        print(f"  {count}  {json.dumps([before, action, after, outcome], ensure_ascii=True)}")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--include-meta", action="store_true", help="include chain identifiers and timestamps")
    parser.add_argument("--min-clean-only", action="store_true", default=True, help="export only clean rows (default)")
    args = parser.parse_args(argv)
    try:
        export(args.db, args.out, args.include_meta)
    except ExportError as error:
        print(f"Export refused: {error}", file=sys.stderr)
        return 1
    except (OSError, sqlite3.Error, UnicodeError):
        print("Export refused: could not read the database or write the dataset", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
