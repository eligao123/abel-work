import json
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest

from .export_world_triplets import GENESIS, HASH_COLUMNS, INTEGER_COLUMNS, TABLE, content_hash


ENTRY_ID = "ca08741f-8849-4d22-ae5c-f893c38f43ec"
FIXTURE = {
    "seq": 1,
    "entry_id": ENTRY_ID,
    "prev_entry_hash": GENESIS,
    "session_id": "session-example",
    "task_id": "task-example",
    "step_index": 1,
    "recorded_at_ms": 1764000000000,
    "monotonic_nanos": 4096,
    "plan_goal_summary": "浏览列表🧭",
    "completed_steps": 0,
    "total_steps": 2,
    "recovery_count": 0,
    "before_package": "org.example",
    "before_node_count": 2,
    "before_raw_bytes": 10,
    "before_dehydrated_bytes": 48,
    "before_ui_summary": "",
    "action_kind": "TAP",
    "gate1_status": "PASS",
    "gate2_status": "PASS",
    "prompt_tokens": 2,
    "completion_tokens": 1,
    "after_package": "org.example",
    "after_node_count": 3,
    "after_ui_summary": "button [1,2,3,4]",
    "outcome_code": "SUCCESS",
    "surface_changed": 0,
    "package_changed": 0,
    "transition_delta_summary": "nodes:2->3",
    "tainted": 0,
}
EXPECTED_KOTLIN_HASH = "81274c2db09f1d69de9ad6a145cd99d18fbe1778b3cf740da9389c6f61c43715"


class ExportWorldTripletsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.db = self.root / "kernel #offline.db"
        self.out = self.root / "export.jsonl"
        self.database = sqlite3.connect(self.db)
        self.addCleanup(self.database.close)
        definitions = ["seq INTEGER PRIMARY KEY AUTOINCREMENT"]
        definitions += [
            f"{column} {'INTEGER' if column in INTEGER_COLUMNS else 'TEXT'}"
            for column in HASH_COLUMNS[1:]
        ]
        self.database.execute(f"CREATE TABLE {TABLE} ({', '.join(definitions)}, content_hash TEXT)")
        self.sequence = 0
        self.previous = GENESIS

    def append(self, **overrides):
        self.sequence += 1
        payload = dict.fromkeys(HASH_COLUMNS)
        payload.update(FIXTURE)
        payload.update(seq=self.sequence, prev_entry_hash=self.previous, **overrides)
        self.previous = content_hash(payload)
        columns = ", ".join((*HASH_COLUMNS, "content_hash"))
        placeholders = ", ".join("?" for _ in range(len(HASH_COLUMNS) + 1))
        self.database.execute(
            f"INSERT INTO {TABLE} ({columns}) VALUES ({placeholders})",
            (*payload.values(), self.previous),
        )
        self.database.commit()
        return self.previous

    def run_export(self, *args):
        return subprocess.run(
            [sys.executable, str(Path(__file__).with_name("export_world_triplets.py")),
             "--db", str(self.db), "--out", str(self.out), *args],
            capture_output=True, text=True, check=False,
        )

    def test_matches_kotlin_hash_for_unicode_null_and_empty_values(self):
        self.assertEqual(EXPECTED_KOTLIN_HASH, self.append())
        result = self.run_export("--include-meta")
        self.assertEqual(0, result.returncode, result.stderr)
        record = json.loads(self.out.read_text(encoding="utf-8"))
        self.assertEqual(EXPECTED_KOTLIN_HASH, record["meta"]["content_hash"])
        self.assertEqual("", record["S_t"]["ui_summary"])
        self.assertIsNone(record["S_t"]["surface_fingerprint"])
        self.assertEqual("浏览列表🧭", record["task_plan"]["plan_goal_summary"])

    def test_tampered_excluded_row_fails_closed_and_preserves_output(self):
        self.append()
        self.append(entry_id="different-row", gate1_status="BLOCKED", tainted=1)
        self.database.execute(f"UPDATE {TABLE} SET outcome_code = 'CHANGED' WHERE seq = 2")
        self.database.commit()
        self.out.write_text("earlier export\n", encoding="utf-8")
        result = self.run_export()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("content hash mismatch at seq=2", result.stderr)
        self.assertEqual("earlier export\n", self.out.read_text(encoding="utf-8"))

    def test_deleting_the_tip_fails_the_watermark_check(self):
        self.append()
        self.append(entry_id="second-row")
        self.database.execute(f"DELETE FROM {TABLE} WHERE seq = 2")
        self.database.commit()
        result = self.run_export()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("sequence watermark mismatch at seq=2", result.stderr)
        self.assertFalse(self.out.exists())

    def test_pii_refuses_valid_hash_rows_without_echoing_sensitive_value(self):
        self.append()
        examples = (
            ("before_ui_summary", "联系电话 13900001234"),
            ("after_ui_summary", "phone +1 (202) 555-0142"),
            ("plan_goal_summary", "编号 11010119900101001X"),
            ("before_ui_summary", "卡 4111  1111  1111  1111"),
            ("after_ui_summary", "验证码：１２３４５６"),
            ("active_step_title", "Bearer abc.sample.token"),
            ("action_target_summary", "sk-demo_fixtureKey012345"),
            ("before_ui_summary", "AIzaDemonstrationFixture012345"),
            ("after_ui_summary", "-----BEGIN PRIVATE KEY-----"),
            ("task_id", "api_key='fixture-value'"),
            ("active_step_title", "password is fixture-value"),
            ("after_ui_summary", "<SURFACE_DATA_fixture>"),
        )
        for case, (column, value) in enumerate(examples):
            with self.subTest(column=column, case=case):
                self.append(entry_id="pii-row", **{column: value})
                result = self.run_export()
                self.assertNotEqual(0, result.returncode)
                self.assertIn(f"PII check failed in field {column} at seq=2", result.stderr)
                self.assertNotIn(value, result.stderr)
                self.assertFalse(self.out.exists())
                self.database.execute(f"DELETE FROM {TABLE} WHERE seq = 2")
                self.database.commit()
                self.sequence = 1
                self.previous = EXPECTED_KOTLIN_HASH

    def test_filters_tainted_and_nonpass_records_with_statistics(self):
        self.append()
        self.append(entry_id="tainted", tainted=1, after_ui_summary="13900001234")
        self.append(entry_id="blocked", gate1_status="BLOCKED")
        self.append(entry_id="ask", after_package="org.second", outcome_code="ASK_USER")
        result = self.run_export("--min-clean-only")
        self.assertEqual(0, result.returncode, result.stderr)
        records = [json.loads(line) for line in self.out.read_text(encoding="utf-8").splitlines()]
        self.assertEqual(["SUCCESS", "ASK_USER"], [row["outcome_code"] for row in records])
        self.assertTrue(all("meta" not in record for record in records))
        self.assertIn("Total records: 4 | Clean triplets: 2 | Apps: 2", result.stdout)
        self.assertIn('Outcome distribution: {"ASK_USER": 1, "SUCCESS": 1}', result.stdout)
        self.assertIn("Top 10 transitions:", result.stdout)

    def test_unmarked_auth_page_is_not_exported(self):
        self.append(outcome_code="AUTH_REQUIRED", before_ui_summary="private account details")
        result = self.run_export()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("protected surface check failed in field before_ui_summary", result.stderr)
        self.assertFalse(self.out.exists())

    def test_type_text_summary_must_use_length_and_role(self):
        self.append(action_kind="TYPE_TEXT", action_target_summary="plaintext input")
        result = self.run_export()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("TYPE_TEXT check failed in field action_target_summary", result.stderr)
        self.assertFalse(self.out.exists())
