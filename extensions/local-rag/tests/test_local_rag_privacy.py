import contextlib
import hashlib
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.dont_write_bytecode = True
EXT_DIR = Path(__file__).resolve().parents[1]
SCRIPT = EXT_DIR / "local_rag.py"
sys.path.insert(0, str(EXT_DIR))
import local_rag  # noqa: E402

STDOUT_BUDGET = 48 * 1024


def run_script(payload, data_dir):
    env = {
        "PATH": "/usr/bin:/bin",
        "LC_ALL": "C.UTF-8",
        "ABEL_EXT_DATA_DIR": str(data_dir),
    }
    proc = subprocess.run(
        [sys.executable, str(SCRIPT)],
        input=json.dumps(payload, ensure_ascii=False),
        text=True,
        capture_output=True,
        env=env,
        timeout=25,
        check=False,
    )
    if proc.returncode != 0 or proc.stderr != "":
        raise AssertionError("script failed: rc=%s stderr=%r" % (proc.returncode, proc.stderr))
    raw = proc.stdout.encode("utf-8")
    if len(raw) >= STDOUT_BUDGET:
        raise AssertionError("stdout exceeded 48 KiB budget: %d" % len(raw))
    data = json.loads(proc.stdout)
    if not isinstance(data, dict):
        raise AssertionError("stdout must be one JSON object")
    data["_raw_bytes"] = len(raw)
    return data


def write_file(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8", newline="\n")


class _FixedEmbeddingHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        return

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        payload = json.loads(self.rfile.read(length).decode("utf-8"))
        data = [
            {"index": index, "embedding": [1.0, 0.0, 0.0, 0.0]}
            for index, _ in enumerate(payload.get("input", []))
        ]
        body = json.dumps({"data": data}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


@contextlib.contextmanager
def embedding_server():
    server = ThreadingHTTPServer(("127.0.0.1", 0), _FixedEmbeddingHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server.server_address[1]
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def _db_scopes(db_path, rel_path):
    conn = sqlite3.connect(str(db_path))
    conn.row_factory = sqlite3.Row
    try:
        file_row = conn.execute(
            "SELECT content_sha256, privacy_scope FROM rag_files WHERE rel_path = ?",
            (rel_path,),
        ).fetchone()
        chunk_rows = conn.execute(
            "SELECT content_hash, redacted_text, privacy_scope FROM rag_chunks "
            "WHERE rel_path = ? ORDER BY chunk_index",
            (rel_path,),
        ).fetchall()
        return file_row, chunk_rows
    finally:
        conn.close()


class LegacySchemaMigrationTests(unittest.TestCase):
    def test_legacy_db_readonly_status_and_idempotent_migration(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            data = base / "data"
            data.mkdir()
            root = base / "root"
            write_file(root / "new.md", "NEWTOKEN migrated index content\n")
            db_path = data / "local_rag.db"
            conn = sqlite3.connect(str(db_path))
            conn.executescript(
                """
                CREATE TABLE rag_files (
                    root_path TEXT NOT NULL, rel_path TEXT NOT NULL,
                    mtime_ns INTEGER NOT NULL, size_bytes INTEGER NOT NULL,
                    content_sha256 TEXT NOT NULL, updated_at INTEGER NOT NULL,
                    PRIMARY KEY (root_path, rel_path));
                CREATE TABLE rag_chunks (
                    chunk_key TEXT PRIMARY KEY, root_path TEXT NOT NULL,
                    rel_path TEXT NOT NULL, chunk_index INTEGER NOT NULL,
                    title_or_path TEXT NOT NULL, start_line INTEGER NOT NULL,
                    end_line INTEGER NOT NULL, redacted_text TEXT NOT NULL,
                    cjk_tokens TEXT NOT NULL, content_hash TEXT NOT NULL,
                    updated_at INTEGER NOT NULL);
                CREATE TABLE rag_embeddings (
                    chunk_key TEXT NOT NULL, model_id TEXT NOT NULL,
                    dim INTEGER NOT NULL, vec_blob BLOB NOT NULL,
                    content_hash TEXT NOT NULL, updated_at INTEGER NOT NULL,
                    PRIMARY KEY (chunk_key, model_id, dim));
                INSERT INTO rag_files VALUES ('/legacy/root', 'old.md', 1, 20, 'legacyhash', 1);
                INSERT INTO rag_chunks VALUES (
                    'legacy-key', '/legacy/root', 'old.md', 0, 'old.md', 1, 1,
                    'old legacy content', 'old legacy content', 'legacyhash', 1);
                """
            )
            conn.commit()
            conn.close()

            status = run_script({"mode": "status"}, data)
            self.assertEqual(status["status"], "ok")
            self.assertEqual(status["file_count"], 1)
            self.assertEqual(status["chunk_count"], 1)
            self.assertEqual(status["local_only_file_count"], 0)
            self.assertEqual(status["local_only_chunk_count"], 0)

            indexed = run_script({"mode": "index", "roots": [str(root)]}, data)
            self.assertEqual(indexed["status"], "ok")
            self.assertEqual(indexed["processed_files"], 1)

            conn = sqlite3.connect(str(db_path))
            conn.row_factory = sqlite3.Row
            try:
                file_cols = {row[1] for row in conn.execute("PRAGMA table_info(rag_files)")}
                chunk_cols = {row[1] for row in conn.execute("PRAGMA table_info(rag_chunks)")}
                self.assertIn("privacy_scope", file_cols)
                self.assertIn("privacy_scope", chunk_cols)
                index_row = conn.execute(
                    "SELECT 1 FROM sqlite_master WHERE type='index' "
                    "AND name='idx_local_rag_chunks_privacy'"
                ).fetchone()
                self.assertIsNotNone(index_row)
                old_file = conn.execute(
                    "SELECT content_sha256, privacy_scope FROM rag_files WHERE rel_path='old.md'"
                ).fetchone()
                self.assertEqual(old_file["content_sha256"], "legacyhash")
                self.assertEqual(old_file["privacy_scope"], "standard")
                old_chunk = conn.execute(
                    "SELECT content_hash, privacy_scope FROM rag_chunks WHERE chunk_key='legacy-key'"
                ).fetchone()
                self.assertEqual(old_chunk["content_hash"], "legacyhash")
                self.assertEqual(old_chunk["privacy_scope"], "standard")
                local_rag._init_schema(conn, True)
                local_rag._init_schema(conn, True)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM rag_files").fetchone()[0], 2)
                self.assertEqual(conn.execute("SELECT COUNT(*) FROM rag_chunks").fetchone()[0], 2)
            finally:
                conn.close()


class PrivacyScopeIndexAndSearchTests(unittest.TestCase):
    def test_privacy_scope_validation_and_explicit_local_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "root"
            data = base / "data"
            write_file(root / "note.md", "EXPLICITTOKEN explicit local content\n")
            for bad in ("secret", "LOCAL_ONLY", 7, True, ["standard"]):
                rejected = run_script(
                    {"mode": "index", "roots": [str(root)], "privacy_scope": bad}, data
                )
                self.assertEqual(rejected["error_code"], "INVALID_ARGUMENT")

            indexed = run_script(
                {
                    "mode": "index",
                    "roots": [str(root)],
                    "privacy_scope": "local_only",
                },
                data,
            )
            self.assertEqual(indexed["status"], "ok")
            self.assertEqual(indexed["local_only_files"], 1)
            status = run_script({"mode": "status"}, data)
            self.assertEqual(status["local_only_file_count"], 1)
            self.assertEqual(status["local_only_chunk_count"], 1)

            hidden = run_script({"mode": "search", "query": "EXPLICITTOKEN"}, data)
            self.assertEqual(hidden["hit_count"], 0)
            self.assertFalse(hidden["contains_local_only"])
            self.assertEqual(hidden["local_only_taint_chunks"], [])

            shown = run_script(
                {"mode": "search", "query": "EXPLICITTOKEN", "include_local_only": True},
                data,
            )
            self.assertTrue(shown["contains_local_only"])
            hit = shown["hits"][0]
            self.assertEqual(hit["privacy_scope"], "local_only")
            self.assertEqual(hit["scope_marker"], "abel:scope=local_only")
            taint = shown["local_only_taint_chunks"]
            self.assertEqual(len(taint), 1)
            self.assertEqual(taint[0]["rel_path"], "note.md")
            _, chunk_rows = _db_scopes(data / "local_rag.db", "note.md")
            self.assertEqual(taint[0]["doc_hash"], chunk_rows[0]["content_hash"])
            self.assertTrue(taint[0]["text"])

            for bad in ("true", 1, [], {}):
                rejected = run_script(
                    {
                        "mode": "search",
                        "query": "EXPLICITTOKEN",
                        "include_local_only": bad,
                    },
                    data,
                )
                self.assertEqual(rejected["error_code"], "INVALID_ARGUMENT")

    def test_sentinel_upgrade_same_content_not_skipped_and_symlink_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "root"
            data = base / "data"
            write_file(base / ".abel-local-only", "")
            write_file(base / "outside-marker", "")
            write_file(root / "plain.md", "PLAINTOKEN plain content\n")
            write_file(root / "docs" / "note.md", "SAMESCOPE same content\n")
            write_file(root / "sub" / "nested.md", "NESTEDTOKEN nested content\n")
            write_file(root / "sub" / ".abel-local-only", "")
            os.symlink(base / "outside-marker", root / ".abel-local-only")

            indexed = run_script(
                {"mode": "index", "roots": [str(root)], "privacy_scope": "standard"},
                data,
            )
            self.assertEqual(indexed["status"], "ok")
            self.assertEqual(indexed["local_only_files"], 1)
            file_row, chunk_rows = _db_scopes(data / "local_rag.db", "plain.md")
            self.assertEqual(file_row["privacy_scope"], "standard")
            file_row, _ = _db_scopes(data / "local_rag.db", "sub/nested.md")
            self.assertEqual(file_row["privacy_scope"], "local_only")
            file_row, chunk_rows = _db_scopes(data / "local_rag.db", "docs/note.md")
            self.assertEqual(file_row["privacy_scope"], "standard")
            original_hash = file_row["content_sha256"]

            write_file(root / "docs" / ".abel-local-only", "")
            upgraded = run_script(
                {"mode": "index", "roots": [str(root)], "privacy_scope": "standard"},
                data,
            )
            self.assertEqual(upgraded["status"], "ok")
            self.assertEqual(upgraded["processed_files"], 1)
            self.assertEqual(upgraded["local_only_files"], 2)
            file_row, chunk_rows = _db_scopes(data / "local_rag.db", "docs/note.md")
            self.assertEqual(file_row["content_sha256"], original_hash)
            self.assertEqual(file_row["privacy_scope"], "local_only")
            self.assertEqual(len(chunk_rows), 1)
            self.assertEqual(chunk_rows[0]["privacy_scope"], "local_only")
            conn = sqlite3.connect(str(data / "local_rag.db"))
            try:
                indexed_sentinels = conn.execute(
                    "SELECT COUNT(*) FROM rag_files WHERE rel_path LIKE '%abel-local-only%'"
                ).fetchone()[0]
                self.assertEqual(indexed_sentinels, 0)
            finally:
                conn.close()

            hidden = run_script({"mode": "search", "query": "SAMESCOPE"}, data)
            self.assertEqual(hidden["hit_count"], 0)
            self.assertFalse(hidden["contains_local_only"])
            shown = run_script(
                {"mode": "search", "query": "SAMESCOPE", "include_local_only": True},
                data,
            )
            self.assertTrue(shown["contains_local_only"])
            self.assertEqual(shown["hits"][0]["scope_marker"], "abel:scope=local_only")
            self.assertEqual(len(shown["local_only_taint_chunks"]), 1)

            (root / "docs" / ".abel-local-only").unlink()
            downgraded = run_script(
                {"mode": "index", "roots": [str(root)], "privacy_scope": "standard"},
                data,
            )
            self.assertEqual(downgraded["processed_files"], 1)
            file_row, chunk_rows = _db_scopes(data / "local_rag.db", "docs/note.md")
            self.assertEqual(file_row["privacy_scope"], "standard")
            self.assertEqual(chunk_rows[0]["privacy_scope"], "standard")

    def test_default_isolation_fts5_like_vector_and_loopback_constraint(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "root"
            data = base / "data"
            write_file(root / "public.md", "VECTORTOKEN public alpha content\n")
            write_file(root / "private" / ".abel-local-only", "")
            write_file(root / "private" / "local.md", "VECTORTOKEN private alpha content\n")
            with embedding_server() as port:
                config = {
                    "base_url": "http://127.0.0.1:%d/v1" % port,
                    "model": "model-4",
                    "timeout_ms": 1000,
                }
                indexed = run_script(
                    {"mode": "index", "roots": [str(root)], "embedding": config},
                    data,
                )
                self.assertEqual(indexed["status"], "ok")
                self.assertEqual(indexed["local_only_files"], 1)
                self.assertGreaterEqual(indexed["embedded_chunks"], 2)
                self.assertIsNone(indexed["degraded_reason"])

                fts = run_script(
                    {"mode": "search", "query": "VECTORTOKEN", "top_k": 10}, data
                )
                self.assertEqual(fts["engine"], "FTS5")
                self.assertEqual([h["doc_id"] for h in fts["hits"]], ["public.md"])
                self.assertFalse(fts["contains_local_only"])
                self.assertEqual(fts["local_only_taint_chunks"], [])

                like = run_script(
                    {
                        "mode": "search",
                        "query": "VECTORTOKEN",
                        "top_k": 10,
                        "disable_fts5": True,
                    },
                    data,
                )
                self.assertEqual(like["engine"], "FALLBACK_LIKE")
                self.assertEqual([h["doc_id"] for h in like["hits"]], ["public.md"])
                self.assertFalse(like["contains_local_only"])

                hybrid = run_script(
                    {
                        "mode": "search",
                        "query": "VECTORTOKEN",
                        "top_k": 10,
                        "embedding": config,
                    },
                    data,
                )
                self.assertEqual(hybrid["engine"], "HYBRID")
                self.assertEqual([h["doc_id"] for h in hybrid["hits"]], ["public.md"])
                self.assertFalse(hybrid["contains_local_only"])
                self.assertEqual(hybrid["local_only_taint_chunks"], [])

                conn = sqlite3.connect(str(data / "local_rag.db"))
                conn.row_factory = sqlite3.Row
                try:
                    vector_default = local_rag._vector_search(
                        conn, "model-4", 4, [1.0, 0.0, 0.0, 0.0], 10, None, None
                    )
                    self.assertTrue(vector_default)
                    self.assertTrue(
                        all(hit["rel_path"] != "private/local.md" for hit in vector_default)
                    )
                    vector_all = local_rag._vector_search(
                        conn,
                        "model-4",
                        4,
                        [1.0, 0.0, 0.0, 0.0],
                        10,
                        None,
                        None,
                        include_local_only=True,
                    )
                    self.assertTrue(
                        any(hit["rel_path"] == "private/local.md" for hit in vector_all)
                    )
                finally:
                    conn.close()

                mixed = run_script(
                    {
                        "mode": "search",
                        "query": "VECTORTOKEN",
                        "top_k": 10,
                        "embedding": config,
                        "include_local_only": True,
                    },
                    data,
                )
                self.assertTrue(mixed["contains_local_only"])
                by_doc = {hit["doc_id"]: hit for hit in mixed["hits"]}
                self.assertEqual(by_doc["public.md"]["privacy_scope"], "standard")
                self.assertNotIn("scope_marker", by_doc["public.md"])
                self.assertEqual(
                    by_doc["private/local.md"]["scope_marker"], "abel:scope=local_only"
                )
                taint = mixed["local_only_taint_chunks"]
                self.assertEqual(len(taint), 1)
                self.assertEqual(taint[0]["rel_path"], "private/local.md")
                _, chunk_rows = _db_scopes(data / "local_rag.db", "private/local.md")
                self.assertEqual(taint[0]["doc_hash"], chunk_rows[0]["content_hash"])

            rejected = run_script(
                {
                    "mode": "search",
                    "query": "VECTORTOKEN",
                    "embedding": {
                        "base_url": "http://example.com:%d/v1" % port,
                        "model": "model-4",
                        "timeout_ms": 500,
                    },
                },
                data,
            )
            self.assertEqual(rejected["degraded_reason"], "non_loopback_embedding_rejected")
            self.assertEqual([h["doc_id"] for h in rejected["hits"]], ["public.md"])
            self.assertFalse(rejected["contains_local_only"])

            self.assertTrue(local_rag._is_loopback_base_url("http://127.0.0.1:%d/v1" % port))
            self.assertTrue(local_rag._is_loopback_base_url("http://localhost/v1"))
            self.assertTrue(local_rag._is_loopback_base_url("http://[::1]:11434/v1"))
            for bad_url in (
                "https://127.0.0.1:%d/v1" % port,
                "http://example.com/v1",
                "http://127.0.0.1@example.com/v1",
                "http://0.0.0.0:8080/v1",
                "http://127.0.0.1/v1?token=x",
            ):
                self.assertFalse(local_rag._is_loopback_base_url(bad_url))
            config_result, reason = local_rag._embedding_config(
                {"base_url": "http://example.com/v1", "model": "m"}
            )
            self.assertIsNone(config_result)
            self.assertEqual(reason, "non_loopback_embedding_rejected")


class PrivacyBudgetTests(unittest.TestCase):
    def test_taint_budget_guard_truncates_text_keeps_all_hashes_valid_json(self):
        hashes = [
            hashlib.sha256(("chunk-%d" % index).encode("utf-8")).hexdigest()
            for index in range(10)
        ]
        payload = {
            "status": "ok",
            "mode": "search",
            "truncated": False,
            "hit_count": 10,
            "hits": [
                {
                    "source": "host_local_rag",
                    "source_type": "HOST_FILE",
                    "doc_id": "doc-%d.md" % index,
                    "title_or_path": "doc-%d.md:1-1" % index,
                    "snippet": "长文本" * 500,
                    "score": 1.0,
                    "engine": "HYBRID",
                    "privacy_scope": "local_only",
                    "scope_marker": "abel:scope=local_only",
                }
                for index in range(10)
            ],
            "contains_local_only": True,
            "local_only_taint_chunks": [
                {
                    "doc_hash": doc_hash,
                    "rel_path": "private-%d.md" % index,
                    "text": "私密数据" * 30000,
                }
                for index, doc_hash in enumerate(hashes)
            ],
        }
        self.assertGreaterEqual(len(local_rag._serialize(payload)), STDOUT_BUDGET)
        fitted = local_rag._fit_response_to_budget(payload)
        encoded = local_rag._serialize(fitted)
        self.assertLess(len(encoded), STDOUT_BUDGET)
        parsed = json.loads(encoded.decode("utf-8"))
        self.assertTrue(parsed["truncated"])
        self.assertEqual(
            [item["doc_hash"] for item in parsed["local_only_taint_chunks"]], hashes
        )
        self.assertTrue(
            all(isinstance(item["text"], str) for item in parsed["local_only_taint_chunks"])
        )
        self.assertEqual(parsed["hit_count"], len(parsed["hits"]))

    def test_end_to_end_long_local_only_search_stays_within_budget(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "root"
            data = base / "data"
            write_file(root / "private" / ".abel-local-only", "")
            long_text = "LONGTOKEN\n" + "\n".join(
                ("长文本私密内容" * 120) for _ in range(18)
            )
            write_file(root / "private" / "long.md", long_text + "\n")
            indexed = run_script({"mode": "index", "roots": [str(root)]}, data)
            self.assertEqual(indexed["status"], "ok")
            self.assertEqual(indexed["local_only_files"], 1)
            result = run_script(
                {
                    "mode": "search",
                    "query": "LONGTOKEN",
                    "top_k": 10,
                    "include_local_only": True,
                },
                data,
            )
            self.assertEqual(result["status"], "ok")
            self.assertLess(result["_raw_bytes"], STDOUT_BUDGET)
            self.assertTrue(result["contains_local_only"])
            self.assertGreaterEqual(result["hit_count"], 1)
            self.assertGreaterEqual(len(result["local_only_taint_chunks"]), 1)
            _, chunk_rows = _db_scopes(data / "local_rag.db", "private/long.md")
            expected_hashes = {row["content_hash"] for row in chunk_rows}
            for taint in result["local_only_taint_chunks"]:
                self.assertIn(taint["doc_hash"], expected_hashes)
                self.assertEqual(taint["rel_path"], "private/long.md")
            status = run_script({"mode": "status"}, data)
            self.assertEqual(status["local_only_file_count"], 1)
            self.assertEqual(status["local_only_chunk_count"], len(chunk_rows))


if __name__ == "__main__":
    unittest.main()