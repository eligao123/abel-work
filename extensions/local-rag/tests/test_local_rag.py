import contextlib
import hashlib
import json
import os
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.dont_write_bytecode = True
EXT_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = EXT_DIR.parents[1]
SCRIPT = EXT_DIR / "local_rag.py"
MANIFEST = EXT_DIR / "extension.json"
sys.path.insert(0, str(EXT_DIR))
import local_rag  # noqa: E402

STDOUT_BUDGET = 48 * 1024


def run_script(payload, data_dir=None, extra_args=None, env_extra=None):
    if isinstance(payload, str):
        stdin = payload
    else:
        stdin = json.dumps(payload, ensure_ascii=False)
    env = {"PATH": "/usr/bin:/bin", "LC_ALL": "C.UTF-8"}
    if data_dir is not None:
        env["ABEL_EXT_DATA_DIR"] = str(data_dir)
    if env_extra:
        env.update(env_extra)
    proc = subprocess.run(
        [sys.executable, str(SCRIPT)] + list(extra_args or []),
        input=stdin,
        text=True,
        capture_output=True,
        env=env,
        timeout=25,
        check=False,
    )
    if proc.returncode != 0:
        raise AssertionError("script exited non-zero: %s" % proc.stderr)
    if proc.stderr != "":
        raise AssertionError("script polluted stderr: %r" % proc.stderr)
    raw = proc.stdout.encode("utf-8")
    if len(raw) >= STDOUT_BUDGET:
        raise AssertionError("stdout exceeded 48 KiB hard budget: %d" % len(raw))
    try:
        data = json.loads(proc.stdout)
    except ValueError as error:
        raise AssertionError("stdout is not one JSON object: %r (%s)" % (proc.stdout, error))
    if not isinstance(data, dict):
        raise AssertionError("stdout JSON is not an object: %r" % data)
    data["_raw_bytes"] = len(raw)
    return data


def write_file(path, content, binary=False):
    path.parent.mkdir(parents=True, exist_ok=True)
    if binary:
        path.write_bytes(content)
    else:
        path.write_text(content, encoding="utf-8", newline="\n")


class _EmbeddingHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        return

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        self.server.requests.append((self.path, raw))
        if self.path.startswith("/slow/"):
            time.sleep(0.45)
        try:
            payload = json.loads(raw.decode("utf-8"))
        except ValueError:
            self.send_response(400)
            self.end_headers()
            return
        model = str(payload.get("model", "model-4"))
        inputs = payload.get("input", [])
        dim = 2 if model == "model-2" else 4

        def vector_for(text):
            lowered = str(text).lower()
            if dim == 2:
                if "beta" in lowered:
                    return [0.0, 1.0]
                return [1.0, 0.0]
            if "alpha" in lowered:
                base = [1.0, 0.0, 0.0, 0.0]
            elif "beta" in lowered:
                base = [0.0, 1.0, 0.0, 0.0]
            elif "gamma" in lowered:
                base = [0.0, 0.0, 1.0, 0.0]
            else:
                base = [0.0, 0.0, 0.0, 1.0]
            return base[:dim]

        data = [
            {"index": index, "embedding": vector_for(text)}
            for index, text in reversed(list(enumerate(inputs)))
        ]
        body = json.dumps({"data": data}, separators=(",", ":")).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except BrokenPipeError:
            pass


@contextlib.contextmanager
def embedding_server():
    server = ThreadingHTTPServer(("127.0.0.1", 0), _EmbeddingHandler)
    server.requests = []
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server, server.server_address[1]
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


class ManifestAndProtocolTests(unittest.TestCase):
    def test_manifest_matches_ext_rs_contract_and_package_limits(self):
        manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
        allowed_keys = {
            "schema_version",
            "ext_id",
            "version",
            "entrypoint",
            "effect_tier",
            "timeout_ms",
            "description",
            "capabilities",
        }
        self.assertEqual(set(manifest.keys()), allowed_keys)
        self.assertEqual(manifest["schema_version"], 1)
        self.assertEqual(manifest["ext_id"], "local-rag")
        self.assertEqual(manifest["version"], "0.1.0")
        self.assertEqual(manifest["entrypoint"], "local_rag.py")
        self.assertIn(manifest["effect_tier"], ("read_only", "gated"))
        self.assertEqual(manifest["effect_tier"], "gated")
        self.assertGreaterEqual(manifest["timeout_ms"], 1000)
        self.assertLessEqual(manifest["timeout_ms"], 60000)
        self.assertGreater(manifest["timeout_ms"], 45000)
        self.assertLessEqual(len(manifest["description"]), 256)
        self.assertNotIn("\n", manifest["description"])
        self.assertIsInstance(manifest["capabilities"], list)
        self.assertTrue(set(manifest["capabilities"]).issubset({"desktop_read"}))
        self.assertEqual(manifest["capabilities"], [])
        self.assertTrue((EXT_DIR / manifest["entrypoint"]).is_file())

        ext_rs = (REPO_ROOT / "abel-hostd" / "src" / "ext.rs").read_text(encoding="utf-8")
        self.assertIn("const MAX_STAGE_FILES: usize = 16;", ext_rs)
        self.assertIn("const MAX_STAGE_BYTES: usize = 128 * 1024;", ext_rs)
        package_files = []
        for path in sorted(EXT_DIR.rglob("*")):
            if not path.is_file():
                continue
            if "__pycache__" in path.parts or path.suffix == ".pyc":
                continue
            package_files.append(path)
            self.assertFalse(path.is_symlink())
        total_bytes = sum(path.stat().st_size for path in package_files)
        self.assertLessEqual(len(package_files), 16)
        self.assertLess(total_bytes, 128 * 1024)
        self.assertGreaterEqual(len(package_files), 3)
        self.assertEqual(
            local_rag.MODE_TIERS,
            {
                "status": "read_only",
                "search": "read_only",
                "index": "gated",
                "clear": "gated",
            },
        )

    def test_protocol_errors_and_env_data_dir_isolation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "root"
            data = Path(tmp) / "data"
            write_file(root / "a.md", "hello protocol")
            status = run_script({"mode": "status"}, data_dir=data)
            self.assertEqual(status["status"], "ok")
            self.assertEqual(status["mode"], "status")
            self.assertEqual(status["effect_tier"], "read_only")
            self.assertEqual(status["db_path"], str(data / "local_rag.db"))
            self.assertFalse((data / "local_rag.db").exists())
            self.assertFalse(str(data).startswith(str(root)))

            self.assertEqual(run_script("{bad-json", data_dir=data)["error_code"], "INVALID_INPUT")
            self.assertEqual(run_script("[]", data_dir=data)["error_code"], "INVALID_INPUT")
            self.assertEqual(
                run_script({"mode": "no_such_mode"}, data_dir=data)["error_code"],
                "INVALID_MODE",
            )
            self.assertEqual(
                run_script({"mode": "search"}, data_dir=data)["error_code"],
                "INVALID_ARGUMENT",
            )
            self.assertEqual(
                run_script({"mode": "status"})["error_code"], "DATA_DIR_UNAVAILABLE"
            )
            oversized = json.dumps({"mode": "status", "pad": "x" * (64 * 1024 + 10)})
            self.assertEqual(
                run_script(oversized, data_dir=data)["error_code"], "INVALID_INPUT"
            )
            self.assertEqual(
                run_script(
                    {"mode": "index", "roots": [str(root)], "cursor": "not-a-cursor"},
                    data_dir=data,
                )["error_code"],
                "INVALID_CURSOR",
            )


class IncrementalIndexTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / "root"
        self.data = Path(self.tmp.name) / "data"
        self.files = {
            "docs/混合检索.md": "# 混合检索\n中文 bigram 与英文 hybrid 索引测试。\n",
            "src/app.py": "def alpha():\n    return 'hybrid-search'\n",
            "src/Main.kt": ("class Main {\n" + "    // token line\n" * 240 + "}\n"),
            "notes/guide.md": "Guide markdown alpha beta gamma\n",
            "config/settings.yaml": "feature: local-rag\nmode: hybrid\n",
            "README.md": "Readme local rag extension\n",
        }
        for rel, content in self.files.items():
            write_file(self.root / rel, content)

    def test_incremental_cursor_batches_idempotency_update_and_prune(self):
        cursor = None
        batches = []
        for _ in range(5):
            payload = {
                "mode": "index",
                "roots": [str(self.root)],
                "max_files": 2,
                "max_seconds": 10,
                "cursor": cursor,
            }
            result = run_script(payload, data_dir=self.data)
            self.assertEqual(result["status"], "ok")
            self.assertEqual(result["effect_tier"], "gated")
            batches.append(result)
            cursor = result["next_cursor"]
            if not result["has_more"]:
                break
        self.assertEqual(len(batches), 3)
        self.assertEqual([item["processed_files"] for item in batches], [2, 2, 2])
        self.assertEqual([item["has_more"] for item in batches], [True, True, False])
        self.assertIsNone(batches[-1]["next_cursor"])
        self.assertEqual(sum(item["skipped_files"] for item in batches), 0)
        self.assertEqual(sum(item["denied_files"] for item in batches), 0)
        self.assertGreater(sum(item["indexed_chunks"] for item in batches), 6)

        status = run_script({"mode": "status"}, data_dir=self.data)
        self.assertEqual(status["file_count"], 6)
        self.assertEqual(status["indexed_roots"], [str(self.root)])
        self.assertTrue(status["fts5_available"])
        self.assertGreater(status["db_bytes"], 0)

        second = run_script(
            {"mode": "index", "roots": [str(self.root)], "max_files": 50},
            data_dir=self.data,
        )
        self.assertEqual(second["processed_files"], 0)
        self.assertEqual(second["skipped_files"], 6)
        self.assertEqual(second["has_more"], False)

        old_main_chunks = self._chunk_rows("src/Main.kt")
        self.assertGreaterEqual(len(old_main_chunks), 2)
        old_keys = {row[0] for row in old_main_chunks}
        time.sleep(0.01)
        write_file(self.root / "src/Main.kt", "class Main { val NEW_TOKEN_ONLY = 1 }\n")
        updated = run_script(
            {"mode": "index", "roots": [str(self.root)], "max_files": 50},
            data_dir=self.data,
        )
        self.assertEqual(updated["processed_files"], 1)
        self.assertEqual(updated["skipped_files"], 5)
        new_main_chunks = self._chunk_rows("src/Main.kt")
        self.assertEqual(len(new_main_chunks), 1)
        self.assertIn("NEW_TOKEN_ONLY", new_main_chunks[0][1])
        self.assertNotIn("token line", new_main_chunks[0][1])
        current_keys = {row[0] for row in new_main_chunks}
        self.assertTrue(old_keys - current_keys)

        (self.root / "config/settings.yaml").unlink()
        stale = run_script(
            {"mode": "index", "roots": [str(self.root)], "prune_missing": False},
            data_dir=self.data,
        )
        self.assertEqual(stale["processed_files"], 0)
        self.assertEqual(stale["pruned_files"], 0)
        self.assertEqual(run_script({"mode": "status"}, data_dir=self.data)["file_count"], 6)
        pruned = run_script(
            {"mode": "index", "roots": [str(self.root)], "prune_missing": True},
            data_dir=self.data,
        )
        self.assertEqual(pruned["pruned_files"], 1)
        status_after = run_script({"mode": "status"}, data_dir=self.data)
        self.assertEqual(status_after["file_count"], 5)
        self.assertEqual(len(self._file_chunks("config/settings.yaml")), 0)

    def _chunk_rows(self, rel_path):
        conn = sqlite3.connect(str(self.data / "local_rag.db"))
        try:
            rows = conn.execute(
                "SELECT chunk_key, redacted_text FROM rag_chunks "
                "WHERE rel_path = ? ORDER BY chunk_index",
                (rel_path,),
            ).fetchall()
            return rows
        finally:
            conn.close()

    def _file_chunks(self, rel_path):
        return self._chunk_rows(rel_path)


class WorkspaceIndexCacheTests(unittest.TestCase):
    def test_repeated_index_reuses_cache_and_edit_or_delete_invalidates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, data = Path(tmp) / "root", Path(tmp) / "data"
            write_file(root / "a.md", "alpha cache body\n")
            write_file(root / "b.md", "beta cache body\n")
            payload = {"mode": "index", "roots": [str(root)]}
            first = local_rag.handle_request(payload, data_dir=str(data))
            self.assertEqual((first["processed_files"], first["skipped_files"]), (2, 0))
            cache_path = data / local_rag.INDEX_CACHE_FILE_NAME
            cached = json.loads(cache_path.read_text(encoding="utf-8"))["entries"]
            self.assertEqual(len(cached), 2)
            for key in ("rel_path", "mtime_ns", "size_bytes", "content_sha256"):
                self.assertIn(key, cached[0])
            with mock.patch.object(
                local_rag, "_read_file_bounded", side_effect=AssertionError("re-read")
            ):
                second = local_rag.handle_request(payload, data_dir=str(data))
            self.assertEqual((second["processed_files"], second["skipped_files"]), (0, 2))
            time.sleep(0.01)
            write_file(root / "a.md", "alpha changed body\n")
            edited = local_rag.handle_request(payload, data_dir=str(data))
            self.assertEqual((edited["processed_files"], edited["skipped_files"]), (1, 1))
            (root / "b.md").unlink()
            local_rag.handle_request(payload, data_dir=str(data))
            rels = {
                entry["rel_path"]
                for entry in json.loads(cache_path.read_text(encoding="utf-8"))["entries"]
            }
            self.assertEqual(rels, {"a.md"})

    def test_corrupt_cache_fails_open_preserving_privacy_filtering(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, data = Path(tmp) / "root", Path(tmp) / "data"
            data.mkdir()
            write_file(root / "note.md", "SAFE_CACHE_TOKEN\n")
            write_file(root / ".env", "TOKEN=denied\n")
            cache_path = data / local_rag.INDEX_CACHE_FILE_NAME
            cache_path.write_text("{corrupt", encoding="utf-8")
            result = run_script(
                {"mode": "index", "roots": [str(root)]}, data_dir=data
            )
            self.assertEqual(result["status"], "ok")
            self.assertEqual(result["processed_files"], 1)
            self.assertEqual(result["denied_files"], 1)
            repaired = json.loads(cache_path.read_text(encoding="utf-8"))
            self.assertEqual(
                [entry["rel_path"] for entry in repaired["entries"]], ["note.md"]
            )


class SecurityAndRedactionTests(unittest.TestCase):
    def test_denied_filters_symlink_escape_binary_oversize_and_redaction(self):
        fake_key = "s" + "k-" + "A" * 24
        fake_pair = "abel" + "_p1_" + "x" * 24
        fake_bearer = "A" * 24
        fake_private = (
            "-----BEGIN "
            + "RSA PRIVATE KEY-----\n"
            + "MIIBOgIBAAJBAKfakeprivatebody\n"
            + "-----END "
            + "RSA PRIVATE KEY-----"
        )
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "root"
            outside = base / "outside"
            data = base / "data"
            write_file(root / ".git/config", "gitdir: denied\n")
            write_file(root / ".env", "TOKEN=denied\n")
            write_file(root / "id_rsa", "denied private key\n")
            write_file(root / "cert.pem", "denied cert\n")
            write_file(outside / "outside.md", "outside content\n")
            (root / "escape.md").symlink_to(outside / "outside.md")
            write_file(root / "binary.md", b"hello\x00world", binary=True)
            write_file(root / "big.txt", "X" * 2048)
            write_file(
                root / "notes.md",
                "Keep header\n"
                + "Authorization: Bearer "
                + fake_bearer
                + "\n"
                + "api_key="
                + fake_key
                + "\n"
                + "pairing="
                + fake_pair
                + "\n"
                + fake_private
                + "\nKEEP_UNIQUE_TEXT\n",
            )
            result = run_script(
                {
                    "mode": "index",
                    "roots": [str(root)],
                    "max_file_bytes": 1024,
                },
                data_dir=data,
            )
            self.assertEqual(result["status"], "ok")
            self.assertEqual(result["processed_files"], 1)
            self.assertEqual(result["denied_files"], 5)
            self.assertEqual(result["skipped_files"], 2)
            self.assertGreaterEqual(result["indexed_chunks"], 1)
            conn = sqlite3.connect(str(data / "local_rag.db"))
            try:
                files = [row[0] for row in conn.execute("SELECT rel_path FROM rag_files")]
                self.assertEqual(files, ["notes.md"])
                chunks = conn.execute(
                    "SELECT redacted_text FROM rag_chunks"
                ).fetchall()
                self.assertEqual(len(chunks), result["indexed_chunks"])
                stored = "\n".join(row[0] for row in chunks)
                self.assertIn("KEEP_UNIQUE_TEXT", stored)
                self.assertIn("[REDACTED", stored)
                for secret in (fake_key, fake_pair, fake_bearer, fake_private):
                    self.assertNotIn(secret, stored)
            finally:
                conn.close()
            found = run_script(
                {"mode": "search", "query": "KEEP_UNIQUE_TEXT"}, data_dir=data
            )
            self.assertEqual(found["status"], "ok")
            self.assertGreaterEqual(found["hit_count"], 1)
            rendered = json.dumps(found, ensure_ascii=False)
            for secret in (fake_key, fake_pair, fake_private):
                self.assertNotIn(secret, rendered)
            self.assertEqual(
                run_script({"mode": "status"}, data_dir=data)["file_count"], 1
            )

    def test_redact_text_patterns_and_security_filters_unit(self):
        fake = "s" + "k-" + "B" * 20
        cleaned = local_rag.redact_text(
            "Bearer " + "C" * 20 + " api_key=" + fake + " body"
        )
        self.assertNotIn(fake, cleaned)
        self.assertIn("Bearer [REDACTED]", cleaned)
        self.assertTrue(local_rag._is_sensitive_filename(".ENV.local"))
        self.assertTrue(local_rag._is_sensitive_filename("id_ed25519.pub"))
        self.assertTrue(local_rag._is_sensitive_filename("MySecretFile.md"))
        self.assertTrue(local_rag._is_sensitive_filename("team.credentials.json"))
        self.assertFalse(local_rag._is_sensitive_filename("normal.md"))
        self.assertTrue(local_rag._dir_denied(["a", ".config", "gcloud", "x"]))
        self.assertTrue(local_rag._dir_denied(["node_modules", "pkg"]))
        self.assertFalse(local_rag._dir_denied(["src", "docs"]))


class SearchQualityAndFallbackTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / "root"
        self.data = Path(self.tmp.name) / "data"
        body = "cache lookup shared body token\n"
        write_file(self.root / "src/cache/guide.md", body)
        write_file(self.root / "docs/other.md", body)
        write_file(self.root / "docs/zh.md", "这是混合检索与向量召回测试文档\n")
        write_file(self.root / "src/foo.py", "foo bar baz 123\n")
        result = run_script(
            {"mode": "index", "roots": [str(self.root)]}, data_dir=self.data
        )
        self.assertEqual(result["status"], "ok")
        self.assertEqual(result["processed_files"], 4)

    def test_mixed_cjk_special_chars_path_weight_and_hit_schema(self):
        cache = run_script(
            {"mode": "search", "query": "cache lookup", "top_k": 5},
            data_dir=self.data,
        )
        self.assertEqual(cache["status"], "ok")
        self.assertEqual(cache["engine"], "FTS5")
        self.assertGreaterEqual(cache["hit_count"], 2)
        self.assertEqual(cache["hits"][0]["doc_id"], "src/cache/guide.md")
        scores = {hit["doc_id"]: hit["score"] for hit in cache["hits"]}
        self.assertGreater(scores["src/cache/guide.md"], scores["docs/other.md"])
        hit = cache["hits"][0]
        self.assertEqual(hit["source"], "host_local_rag")
        self.assertEqual(hit["source_type"], "HOST_FILE")
        self.assertEqual(hit["engine"], "FTS5")
        self.assertRegex(hit["title_or_path"], r"^src/cache/guide\.md:\d+-\d+$")
        self.assertIn("cache lookup", hit["snippet"])
        self.assertGreater(hit["score"], 0)

        chinese = run_script(
            {"mode": "search", "query": "混合检索"}, data_dir=self.data
        )
        self.assertEqual(chinese["engine"], "FTS5")
        self.assertGreaterEqual(chinese["hit_count"], 1)
        self.assertEqual(chinese["hits"][0]["doc_id"], "docs/zh.md")

        special = run_script(
            {"mode": "search", "query": '"foo" OR (bar*) -baz:1'},
            data_dir=self.data,
        )
        self.assertEqual(special["status"], "ok")
        self.assertEqual(special["engine"], "FTS5")
        self.assertGreaterEqual(special["hit_count"], 1)
        self.assertEqual(special["hits"][0]["doc_id"], "src/foo.py")

        prefix = run_script(
            {"mode": "search", "query": "cache lookup", "path_prefix": "docs/"},
            data_dir=self.data,
        )
        self.assertEqual(prefix["status"], "ok")
        self.assertTrue(all(hit["doc_id"].startswith("docs/") for hit in prefix["hits"]))
        roots = run_script(
            {
                "mode": "search",
                "query": "cache lookup",
                "roots": [str(self.root)],
            },
            data_dir=self.data,
        )
        self.assertGreaterEqual(roots["hit_count"], 2)

    def test_fallback_like_when_fts5_forced_off(self):
        result = local_rag.handle_request(
            {"mode": "search", "query": "cache lookup"},
            data_dir=str(self.data),
            allow_fts5=False,
        )
        self.assertEqual(result["status"], "ok")
        self.assertEqual(result["engine"], "FALLBACK_LIKE")
        self.assertGreaterEqual(result["hit_count"], 2)
        self.assertEqual(result["hits"][0]["engine"], "FALLBACK_LIKE")
        self.assertEqual(result["hits"][0]["doc_id"], "src/cache/guide.md")

        with tempfile.TemporaryDirectory() as tmp:
            root2 = Path(tmp) / "root"
            data2 = Path(tmp) / "data"
            write_file(root2 / "fallback.md", "中文 fallback keyword\n")
            indexed = run_script(
                {"mode": "index", "roots": [str(root2)], "disable_fts5": True},
                data_dir=data2,
            )
            self.assertEqual(indexed["status"], "ok")
            self.assertFalse(indexed["fts5_available"])
            status = local_rag.handle_request(
                {"mode": "status"}, data_dir=str(data2), allow_fts5=False
            )
            self.assertFalse(status["fts5_available"])
            found = run_script(
                {
                    "mode": "search",
                    "query": "fallback",
                    "disable_fts5": True,
                },
                data_dir=data2,
            )
            self.assertEqual(found["engine"], "FALLBACK_LIKE")
            self.assertGreaterEqual(found["hit_count"], 1)


class LoopbackEmbeddingTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name) / "root"
        self.data = Path(self.tmp.name) / "data"
        write_file(self.root / "alpha.md", "alpha recall document\n")
        write_file(self.root / "beta.md", "beta secondary\n")

    def test_loopback_url_validation(self):
        self.assertTrue(local_rag._is_loopback_base_url("http://127.0.0.1:8080/v1"))
        self.assertTrue(local_rag._is_loopback_base_url("http://localhost/v1"))
        self.assertTrue(local_rag._is_loopback_base_url("http://[::1]:11434/v1"))
        rejected = (
            "https://127.0.0.1:8080/v1",
            "http://example.com/v1",
            "http://127.0.0.1.evil.test/v1",
            "http://127.0.0.1@example.com/v1",
            "http://0.0.0.0:8080/v1",
            "http://127.0.0.1:8080/v1?token=x",
            "ftp://127.0.0.1/v1",
        )
        for value in rejected:
            with self.subTest(url=value):
                self.assertFalse(local_rag._is_loopback_base_url(value))

    def test_hybrid_rrf_out_of_order_index_and_cross_dim_isolation(self):
        with embedding_server() as (server, port):
            config4 = {
                "base_url": "http://127.0.0.1:%d/v1" % port,
                "model": "model-4",
                "timeout_ms": 1000,
            }
            config2 = {
                "base_url": "http://127.0.0.1:%d/v1" % port,
                "model": "model-2",
                "timeout_ms": 1000,
            }
            indexed = run_script(
                {
                    "mode": "index",
                    "roots": [str(self.root)],
                    "embedding": config4,
                },
                data_dir=self.data,
            )
            self.assertEqual(indexed["status"], "ok")
            self.assertEqual(indexed["processed_files"], 2)
            self.assertGreaterEqual(indexed["embedded_chunks"], 2)
            self.assertIsNone(indexed["degraded_reason"])
            self.assertGreaterEqual(len(server.requests), 1)

            conn = sqlite3.connect(str(self.data / "local_rag.db"))
            try:
                rows = conn.execute(
                    "SELECT c.rel_path, e.dim, e.vec_blob FROM rag_embeddings e "
                    "JOIN rag_chunks c ON c.chunk_key = e.chunk_key "
                    "WHERE e.model_id = 'model-4' ORDER BY c.rel_path"
                ).fetchall()
                self.assertEqual(len(rows), 2)
                by_path = {}
                for rel_path, dim, blob in rows:
                    self.assertEqual(dim, 4)
                    by_path[rel_path] = list(struct.unpack("<4f", blob))
                self.assertGreater(by_path["alpha.md"][0], 0.9)
                self.assertLess(abs(by_path["alpha.md"][1]), 0.1)
                self.assertGreater(by_path["beta.md"][1], 0.9)
            finally:
                conn.close()

            status = run_script({"mode": "status"}, data_dir=self.data)
            self.assertTrue(status["fts5_available"])
            self.assertEqual(
                status["embedding_models"],
                [{"model_id": "model-4", "dim": 4, "count": 2}],
            )

            hybrid = run_script(
                {
                    "mode": "search",
                    "query": "alpha",
                    "top_k": 5,
                    "embedding": config4,
                },
                data_dir=self.data,
            )
            self.assertEqual(hybrid["status"], "ok")
            self.assertEqual(hybrid["engine"], "HYBRID")
            self.assertIsNone(hybrid["degraded_reason"])
            self.assertGreaterEqual(hybrid["hit_count"], 1)
            self.assertEqual(hybrid["hits"][0]["doc_id"], "alpha.md")
            self.assertEqual(hybrid["hits"][0]["engine"], "HYBRID")
            self.assertGreater(hybrid["hits"][0]["score"], 0)

            other_root = Path(self.tmp.name) / "root2"
            write_file(other_root / "gamma.md", "gamma document\n")
            indexed2 = run_script(
                {
                    "mode": "index",
                    "roots": [str(other_root)],
                    "embedding": config2,
                },
                data_dir=self.data,
            )
            self.assertEqual(indexed2["embedded_chunks"], 1)
            conn = sqlite3.connect(str(self.data / "local_rag.db"))
            try:
                dims = {
                    (row[0], row[1])
                    for row in conn.execute(
                        "SELECT model_id, dim FROM rag_embeddings GROUP BY model_id, dim"
                    ).fetchall()
                }
                self.assertEqual(dims, {("model-4", 4), ("model-2", 2)})
                count_before = len(server.requests)
                probe = local_rag.handle_request(
                    {
                        "mode": "search",
                        "query": "gamma",
                        "embedding": config4,
                    },
                    data_dir=str(self.data),
                )
                self.assertEqual(probe["engine"], "FTS5")
                self.assertEqual(probe["degraded_reason"], "no_vector_candidates")
                self.assertTrue(
                    all(hit["doc_id"] != "gamma.md" or hit["engine"] == "FTS5" for hit in probe["hits"])
                )
                self.assertGreater(len(server.requests), count_before)
            finally:
                conn.close()

    def test_non_loopback_rejected_zero_connections_and_failure_degrade(self):
        indexed = run_script(
            {"mode": "index", "roots": [str(self.root)]}, data_dir=self.data
        )
        self.assertEqual(indexed["status"], "ok")
        with embedding_server() as (server, port):
            before = len(server.requests)
            rejected = run_script(
                {
                    "mode": "search",
                    "query": "alpha",
                    "embedding": {
                        "base_url": "http://example.com:%d/v1" % port,
                        "model": "model-4",
                        "timeout_ms": 500,
                    },
                },
                data_dir=self.data,
            )
            self.assertEqual(rejected["engine"], "FTS5")
            self.assertEqual(
                rejected["degraded_reason"], "non_loopback_embedding_rejected"
            )
            self.assertEqual(len(server.requests), before)

            sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            sock.bind(("127.0.0.1", 0))
            unused_port = sock.getsockname()[1]
            sock.close()
            unreachable = run_script(
                {
                    "mode": "search",
                    "query": "alpha",
                    "embedding": {
                        "base_url": "http://127.0.0.1:%d/v1" % unused_port,
                        "model": "model-4",
                        "timeout_ms": 200,
                    },
                },
                data_dir=self.data,
            )
            self.assertEqual(unreachable["status"], "ok")
            self.assertEqual(unreachable["engine"], "FTS5")
            self.assertTrue(unreachable["degraded_reason"])
            self.assertGreaterEqual(unreachable["hit_count"], 1)

            slow = run_script(
                {
                    "mode": "search",
                    "query": "alpha",
                    "embedding": {
                        "base_url": "http://127.0.0.1:%d/slow/v1" % port,
                        "model": "model-4",
                        "timeout_ms": 200,
                    },
                },
                data_dir=self.data,
            )
            self.assertEqual(slow["engine"], "FTS5")
            self.assertEqual(slow["degraded_reason"], "embedding_timeout")
            self.assertGreaterEqual(slow["hit_count"], 1)


class BudgetStatusClearTests(unittest.TestCase):
    def test_output_budget_helper_and_end_to_end_large_results(self):
        synthetic = {
            "status": "ok",
            "mode": "search",
            "truncated": False,
            "hit_count": 40,
            "hits": [
                {
                    "source": "host_local_rag",
                    "source_type": "HOST_FILE",
                    "doc_id": "doc-%d.md" % index,
                    "title_or_path": "doc-%d.md:1-1" % index,
                    "snippet": "长文本" * 4000,
                    "score": 1.0,
                    "engine": "FTS5",
                }
                for index in range(40)
            ],
        }
        self.assertGreaterEqual(len(local_rag._serialize(synthetic)), STDOUT_BUDGET)
        fitted = local_rag._fit_response_to_budget(synthetic)
        encoded = local_rag._serialize(fitted)
        self.assertLess(len(encoded), STDOUT_BUDGET)
        self.assertTrue(fitted["truncated"])
        self.assertEqual(fitted["hit_count"], len(fitted["hits"]))

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "root"
            data = Path(tmp) / "data"
            for index in range(12):
                write_file(
                    root / ("doc_%02d.md" % index),
                    "BUDGETTOKEN\n" + ("长文本 mixed budget line\n" * 800),
                )
            indexed = run_script(
                {"mode": "index", "roots": [str(root)]}, data_dir=data
            )
            self.assertEqual(indexed["status"], "ok")
            result = run_script(
                {"mode": "search", "query": "BUDGETTOKEN", "top_k": 10},
                data_dir=data,
            )
            self.assertEqual(result["status"], "ok")
            self.assertLess(result["_raw_bytes"], STDOUT_BUDGET)
            self.assertLessEqual(len(result["hits"]), 10)
            self.assertIn("truncated", result)

    def test_status_counts_and_clear_by_root_and_all(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root1 = base / "root1"
            root2 = base / "root2"
            data = base / "data"
            write_file(root1 / "one.md", "root one alpha\n")
            write_file(root1 / "two.py", "print('root one beta')\n")
            write_file(root2 / "three.kt", "val rootTwo = 'gamma'\n")
            indexed = run_script(
                {"mode": "index", "roots": [str(root1), str(root2)]},
                data_dir=data,
            )
            self.assertEqual(indexed["processed_files"], 3)
            status = run_script({"mode": "status"}, data_dir=data)
            self.assertEqual(status["file_count"], 3)
            self.assertGreaterEqual(status["chunk_count"], 3)
            self.assertEqual(status["indexed_roots"], sorted([str(root1), str(root2)]))
            self.assertEqual(status["db_path"], str(data / "local_rag.db"))
            self.assertFalse(status["db_path"].startswith(str(root1)))
            self.assertFalse(status["db_path"].startswith(str(root2)))
            self.assertEqual(status["embedding_models"], [])

            cleared_one = run_script(
                {"mode": "clear", "root": str(root1)}, data_dir=data
            )
            self.assertEqual(cleared_one["status"], "ok")
            self.assertEqual(cleared_one["effect_tier"], "gated")
            self.assertEqual(cleared_one["cleared_files"], 2)
            self.assertGreaterEqual(cleared_one["cleared_chunks"], 2)
            self.assertEqual(cleared_one["remaining_files"], 1)
            status_mid = run_script({"mode": "status"}, data_dir=data)
            self.assertEqual(status_mid["file_count"], 1)
            self.assertEqual(status_mid["indexed_roots"], [str(root2)])

            cleared_all = run_script({"mode": "clear"}, data_dir=data)
            self.assertEqual(cleared_all["cleared_files"], 1)
            self.assertEqual(cleared_all["remaining_files"], 0)
            self.assertEqual(cleared_all["remaining_chunks"], 0)
            status_end = run_script({"mode": "status"}, data_dir=data)
            self.assertEqual(status_end["file_count"], 0)
            self.assertEqual(status_end["chunk_count"], 0)
            self.assertEqual(status_end["embedding_models"], [])


def tearDownModule():
    for cache_dir in (EXT_DIR / "__pycache__", EXT_DIR / "tests" / "__pycache__"):
        if cache_dir.exists():
            shutil.rmtree(cache_dir, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
