#!/usr/bin/env python3
"""Host-local incremental file index and hybrid RAG extension for Abel Work (E1).

Standard-library only. The extension reads a single JSON object from stdin,
writes a single JSON object to stdout, and keeps its SQLite index strictly under
ABEL_EXT_DATA_DIR/local_rag.db. It never follows symlinks, never indexes
sensitive files, and only contacts explicitly validated loopback embedding
endpoints.
"""

import hashlib
import json
import math
import os
import re
import sqlite3
import stat
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

EXT_ID = "local-rag"
VERSION = "0.1.0"
MODE_TIERS = {
    "status": "read_only",
    "search": "read_only",
    "index": "gated",
    "clear": "gated",
}
MAX_RESPONSE_BYTES = 48 * 1024
MAX_STDOUT_BYTES = 64 * 1024
MAX_INPUT_BYTES = 64 * 1024
MAX_EMBED_RESPONSE_BYTES = 4 * 1024 * 1024
MAX_TOP_K = 10
DEFAULT_TOP_K = 5
DEFAULT_MAX_FILES = 50
DEFAULT_MAX_SECONDS = 15.0
DEFAULT_MAX_FILE_BYTES = 524288
MAX_FILE_BYTES_LIMIT = 2 * 1024 * 1024
CHUNK_CHARS = 1000
CHUNK_OVERLAP = 120
SNIPPET_CHARS = 420
MAX_QUERY_TOKENS = 32
MAX_TOKENIZE_TOKENS = 256
RRF_K = 60
EMBEDDING_TIMEOUT_DEFAULT_MS = 2000
EMBEDDING_TIMEOUT_MIN_MS = 200
EMBEDDING_TIMEOUT_MAX_MS = 5000
DB_FILE_NAME = "local_rag.db"
INDEX_CACHE_FILE_NAME = "local_rag_index_cache.json"
INDEX_CACHE_VERSION = 1
INDEX_CACHE_MAX_ENTRIES = 2048
INDEX_CACHE_MAX_BYTES = 1024 * 1024
_INDEX_CACHE_MEMORY = {}
PRIVACY_SCOPE_STANDARD = "standard"
PRIVACY_SCOPE_LOCAL_ONLY = "local_only"
PRIVACY_SCOPES = (PRIVACY_SCOPE_STANDARD, PRIVACY_SCOPE_LOCAL_ONLY)
LOCAL_ONLY_SENTINEL = ".abel-local-only"
LOCAL_ONLY_SCOPE_MARKER = "abel:scope=local_only"

DENY_DIR_NAMES = {
    ".git",
    ".hg",
    ".svn",
    "node_modules",
    "target",
    "build",
    "dist",
    "out",
    ".gradle",
    ".venv",
    "venv",
    "__pycache__",
    ".ssh",
    ".gnupg",
    ".aws",
    ".kube",
}
DENY_FILE_SUFFIXES = (
    ".pem",
    ".key",
    ".p12",
    ".pfx",
    ".jks",
    ".keystore",
    ".kdbx",
)
DENY_FILE_CONTAINS = ("credentials", "secret")
TEXT_SUFFIXES = {
    ".md",
    ".markdown",
    ".txt",
    ".text",
    ".rst",
    ".adoc",
    ".tex",
    ".bib",
    ".py",
    ".pyi",
    ".kt",
    ".kts",
    ".java",
    ".scala",
    ".groovy",
    ".gradle",
    ".c",
    ".h",
    ".cc",
    ".cpp",
    ".hpp",
    ".cxx",
    ".m",
    ".mm",
    ".rs",
    ".go",
    ".js",
    ".jsx",
    ".mjs",
    ".cjs",
    ".ts",
    ".tsx",
    ".json",
    ".jsonc",
    ".yaml",
    ".yml",
    ".toml",
    ".ini",
    ".cfg",
    ".conf",
    ".config",
    ".properties",
    ".sql",
    ".sh",
    ".bash",
    ".zsh",
    ".fish",
    ".ps1",
    ".bat",
    ".cmd",
    ".xml",
    ".html",
    ".htm",
    ".css",
    ".scss",
    ".less",
    ".vue",
    ".svelte",
    ".rb",
    ".php",
    ".pl",
    ".lua",
    ".r",
    ".swift",
    ".dart",
    ".ex",
    ".exs",
    ".erl",
    ".hs",
    ".ml",
    ".clj",
    ".proto",
    ".graphql",
    ".gql",
    ".cmake",
    ".mk",
    ".lock",
    ".csv",
    ".tsv",
    ".log",
    ".patch",
    ".diff",
    ".tf",
    ".hcl",
    ".nix",
    ".dockerfile",
}
TEXT_BASENAMES = {
    "Dockerfile",
    "Makefile",
    "GNUmakefile",
    "README",
    "LICENSE",
    "NOTICE",
    "AUTHORS",
    "CHANGELOG",
    "CONTRIBUTING",
    "Gemfile",
    "Rakefile",
    "Vagrantfile",
    ".gitignore",
    ".gitattributes",
    ".dockerignore",
    ".editorconfig",
    ".npmrc",
}

_REDACT_PATTERNS = (
    (
        re.compile(
            r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----",
            re.DOTALL,
        ),
        "[REDACTED_PRIVATE_KEY]",
    ),
    (
        re.compile(r"(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}"),
        "Bearer [REDACTED]",
    ),
    (
        re.compile(r"\b" + "s" + "k" + r"-[A-Za-z0-9_-]{8,}"),
        "[REDACTED_API_KEY]",
    ),
    (
        re.compile(r"\b" + "abel" + "_p1_" + r"[A-Za-z0-9_-]{8,}"),
        "[REDACTED_PAIRING_TOKEN]",
    ),
    (
        re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{16,}"),
        "[REDACTED_TOKEN]",
    ),
    (
        re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}"),
        "[REDACTED_TOKEN]",
    ),
    (
        re.compile(r"\bxox[baprs]-[A-Za-z0-9-]{10,}"),
        "[REDACTED_TOKEN]",
    ),
    (
        re.compile(r"\bAIza[0-9A-Za-z_-]{20,}"),
        "[REDACTED_TOKEN]",
    ),
    (
        re.compile(r"\bAKIA[0-9A-Z]{16}\b"),
        "[REDACTED_ACCESS_KEY]",
    ),
    (
        re.compile(
            r"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"
        ),
        "[REDACTED_JWT]",
    ),
    (
        re.compile(
            r"(?i)\b(?:[a-z0-9]+[_-])?"
            r"(api[_-]?key|access[_-]?token|auth[_-]?token|secret|password|passwd|token)"
            r"\s*[:=]\s*['\"]?[A-Za-z0-9._~+/=-]{8,}['\"]?"
        ),
        r"\1=[REDACTED]",
    ),
)

_WHITESPACE_RE = re.compile(r"\s+")


class RequestError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code
        self.message = message


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(
            req.full_url, code, "redirects are not allowed", headers, fp
        )


def _error_response(code, message, mode=None):
    payload = {"status": "error", "error_code": code, "message": message}
    if mode is not None:
        payload["mode"] = mode
    return payload


def _now_ms():
    return int(time.time() * 1000)


def _sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def _sha256_text(text):
    return _sha256_bytes(text.encode("utf-8"))


def _clamp_int(raw, default, low, high):
    if isinstance(raw, bool) or raw is None:
        value = default
    else:
        try:
            value = int(raw)
        except (TypeError, ValueError):
            value = default
    return max(low, min(high, value))


def _clamp_float(raw, default, low, high):
    if isinstance(raw, bool) or raw is None:
        value = default
    else:
        try:
            value = float(raw)
        except (TypeError, ValueError):
            value = default
    if not math.isfinite(value):
        value = default
    return max(low, min(high, value))


def _is_cjk(codepoint):
    return (
        0x4E00 <= codepoint <= 0x9FFF
        or 0x3400 <= codepoint <= 0x4DBF
        or 0xF900 <= codepoint <= 0xFAFF
        or 0x20000 <= codepoint <= 0x2A6DF
        or 0x2A700 <= codepoint <= 0x2B73F
        or 0x2B740 <= codepoint <= 0x2B81F
        or 0x2B820 <= codepoint <= 0x2CEAF
        or 0x2CEB0 <= codepoint <= 0x2EBEF
        or 0x30000 <= codepoint <= 0x3134F
    )


def tokenize(text, max_tokens=MAX_TOKENIZE_TOKENS):
    """CJK shadow tokenizer: ASCII words plus CJK unigrams and bigrams."""
    if not text or max_tokens <= 0:
        return []
    output = []
    seen = set()
    latin = []

    def emit(token):
        if token and len(output) < max_tokens and token not in seen:
            seen.add(token)
            output.append(token)

    def flush_latin():
        if latin:
            emit("".join(latin))
            latin.clear()

    index = 0
    length = len(text)
    while index < length:
        character = text[index]
        codepoint = ord(character)
        if _is_cjk(codepoint):
            flush_latin()
            run = []
            cursor = index
            while cursor < length and _is_cjk(ord(text[cursor])):
                run.append(text[cursor])
                cursor += 1
            for item in run:
                if len(output) >= max_tokens:
                    break
                emit(item)
            for offset in range(len(run) - 1):
                if len(output) >= max_tokens:
                    break
                emit(run[offset] + run[offset + 1])
            index = cursor
            continue
        if ("a" <= character <= "z") or ("A" <= character <= "Z") or ("0" <= character <= "9"):
            latin.append(character.lower())
        else:
            flush_latin()
        index += 1
    flush_latin()
    return output


def redact_text(text):
    """Redact common tokens and private-key blocks before indexing or output."""
    if not text:
        return ""
    cleaned = text
    for pattern, replacement in _REDACT_PATTERNS:
        cleaned = pattern.sub(replacement, cleaned)
    return cleaned


def _normalize_whitespace(text):
    return _WHITESPACE_RE.sub(" ", text or "").strip()


def _is_sensitive_filename(name):
    lowered = name.lower()
    if lowered == ".env" or lowered.startswith(".env."):
        return True
    if lowered.startswith("id_rsa") or lowered.startswith("id_ed25519"):
        return True
    if any(lowered.endswith(suffix) for suffix in DENY_FILE_SUFFIXES):
        return True
    if any(part in lowered for part in DENY_FILE_CONTAINS):
        return True
    return False


def _is_text_filename(name):
    if name in TEXT_BASENAMES:
        return True
    lowered = name.lower()
    for suffix in sorted(TEXT_SUFFIXES, key=len, reverse=True):
        if lowered.endswith(suffix):
            return True
    return False


def _dir_denied(parts):
    if any(part in DENY_DIR_NAMES for part in parts):
        return True
    for index in range(len(parts) - 1):
        if parts[index] == ".config" and parts[index + 1] == "gcloud":
            return True
    return False


def _is_within_root(root_real, candidate_real):
    try:
        return os.path.commonpath([root_real, candidate_real]) == root_real
    except ValueError:
        return False


def _normalize_roots(raw_roots, require_exists=True):
    if not isinstance(raw_roots, list) or not raw_roots:
        raise RequestError("INVALID_ARGUMENT", "roots must be a non-empty list of directory strings")
    normalized = []
    seen = set()
    for item in raw_roots:
        if not isinstance(item, str) or not item.strip() or "\x00" in item:
            raise RequestError("INVALID_ARGUMENT", "each root must be a non-empty path string")
        root_real = os.path.realpath(item)
        if require_exists and not os.path.isdir(root_real):
            raise RequestError("INVALID_ROOT", "root is not an existing directory")
        basename = os.path.basename(root_real.rstrip(os.sep))
        if basename in DENY_DIR_NAMES:
            raise RequestError("ROOT_DENIED", "root directory name is denied")
        if root_real not in seen:
            seen.add(root_real)
            normalized.append(root_real)
    normalized.sort()
    return normalized


def _escaped_like(value):
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


def _normalize_prefix(raw_prefix):
    if raw_prefix is None:
        return None
    if not isinstance(raw_prefix, str) or "\x00" in raw_prefix or "\\" in raw_prefix:
        raise RequestError("INVALID_ARGUMENT", "path_prefix must be a POSIX path string")
    prefix = raw_prefix.strip()
    while prefix.startswith("./"):
        prefix = prefix[2:]
    prefix = prefix.strip("/")
    if not prefix:
        return None
    parts = prefix.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise RequestError("INVALID_ARGUMENT", "path_prefix contains an invalid segment")
    return prefix + "/"


def _open_db(data_dir, readonly=False):
    resolved = os.path.realpath(data_dir)
    db_path = os.path.join(resolved, DB_FILE_NAME)
    if readonly:
        if os.path.exists(db_path):
            uri = "file:" + urllib.parse.quote(db_path) + "?mode=ro"
            conn = sqlite3.connect(uri, uri=True, timeout=5.0)
        else:
            conn = sqlite3.connect(":memory:", timeout=5.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA busy_timeout = 5000")
        return conn, db_path, resolved, False
    os.makedirs(resolved, mode=0o700, exist_ok=True)
    conn = sqlite3.connect(db_path, timeout=5.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA busy_timeout = 5000")
    return conn, db_path, resolved, True


def _probe_fts5(conn, allow_fts5):
    if not allow_fts5:
        return False
    try:
        conn.execute("CREATE VIRTUAL TABLE IF NOT EXISTS temp.__local_rag_fts_probe USING fts5(x)")
        conn.execute("DROP TABLE IF EXISTS temp.__local_rag_fts_probe")
        return True
    except sqlite3.Error:
        return False


def _fts_table_exists(conn):
    row = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'rag_chunks_fts'"
    ).fetchone()
    return row is not None


def _table_has_column(conn, table_name, column_name):
    rows = conn.execute("PRAGMA table_info(%s)" % table_name).fetchall()
    return any(row[1] == column_name for row in rows)


def _ensure_privacy_scope_columns(conn):
    for table_name in ("rag_files", "rag_chunks"):
        if not _table_has_column(conn, table_name, "privacy_scope"):
            conn.execute(
                "ALTER TABLE %s ADD COLUMN privacy_scope TEXT NOT NULL DEFAULT 'standard'"
                % table_name
            )


def _has_local_only_sentinel(root_path, rel_path):
    parts = rel_path.split("/")[:-1]
    current = os.path.join(root_path, *parts) if parts else root_path
    root_norm = os.path.normpath(root_path)
    while True:
        current_norm = os.path.normpath(current)
        try:
            if os.path.commonpath([root_norm, current_norm]) != root_norm:
                return False
        except ValueError:
            return False
        sentinel = os.path.join(current_norm, LOCAL_ONLY_SENTINEL)
        try:
            sentinel_meta = os.lstat(sentinel)
            if stat.S_ISREG(sentinel_meta.st_mode):
                return True
        except OSError:
            pass
        if current_norm == root_norm:
            return False
        parent = os.path.dirname(current_norm)
        if parent == current_norm:
            return False
        current = parent


def _init_schema(conn, allow_fts5):
    conn.executescript(
        """
        CREATE TABLE IF NOT EXISTS rag_files (
            root_path TEXT NOT NULL,
            rel_path TEXT NOT NULL,
            mtime_ns INTEGER NOT NULL,
            size_bytes INTEGER NOT NULL,
            content_sha256 TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            privacy_scope TEXT NOT NULL DEFAULT 'standard',
            PRIMARY KEY (root_path, rel_path)
        );
        CREATE TABLE IF NOT EXISTS rag_chunks (
            chunk_key TEXT PRIMARY KEY,
            root_path TEXT NOT NULL,
            rel_path TEXT NOT NULL,
            chunk_index INTEGER NOT NULL,
            title_or_path TEXT NOT NULL,
            start_line INTEGER NOT NULL,
            end_line INTEGER NOT NULL,
            redacted_text TEXT NOT NULL,
            cjk_tokens TEXT NOT NULL,
            content_hash TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            privacy_scope TEXT NOT NULL DEFAULT 'standard'
        );
        CREATE TABLE IF NOT EXISTS rag_embeddings (
            chunk_key TEXT NOT NULL,
            model_id TEXT NOT NULL,
            dim INTEGER NOT NULL,
            vec_blob BLOB NOT NULL,
            content_hash TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (chunk_key, model_id, dim)
        );
        """
    )
    _ensure_privacy_scope_columns(conn)
    conn.execute(
        "CREATE INDEX IF NOT EXISTS idx_local_rag_chunks_file "
        "ON rag_chunks(root_path, rel_path)"
    )
    conn.execute(
        "CREATE INDEX IF NOT EXISTS idx_local_rag_chunks_privacy "
        "ON rag_chunks(privacy_scope)"
    )
    fts_available = _probe_fts5(conn, allow_fts5)
    if fts_available:
        try:
            conn.execute(
                "CREATE VIRTUAL TABLE IF NOT EXISTS rag_chunks_fts USING fts5("
                "chunk_key UNINDEXED, title_or_path, cjk_tokens)"
            )
        except sqlite3.Error:
            fts_available = False
    if fts_available:
        chunk_count = conn.execute("SELECT COUNT(*) FROM rag_chunks").fetchone()[0]
        fts_count = conn.execute("SELECT COUNT(*) FROM rag_chunks_fts").fetchone()[0]
        if chunk_count != fts_count:
            conn.execute("DELETE FROM rag_chunks_fts")
            rows = conn.execute(
                "SELECT chunk_key, title_or_path, cjk_tokens FROM rag_chunks"
            ).fetchall()
            conn.executemany(
                "INSERT INTO rag_chunks_fts(chunk_key, title_or_path, cjk_tokens) "
                "VALUES (?, ?, ?)",
                [(row["chunk_key"], row["title_or_path"], row["cjk_tokens"]) for row in rows],
            )
    conn.commit()
    return fts_available


def chunk_text(text):
    """Split text into ~1000-char line-window chunks with modest overlap."""
    if not text:
        return []
    raw_lines = text.splitlines()
    if not raw_lines:
        return []
    pieces = []
    for line_number, line in enumerate(raw_lines, 1):
        if len(line) <= CHUNK_CHARS:
            pieces.append((line_number, line))
            continue
        step = max(1, CHUNK_CHARS - CHUNK_OVERLAP)
        start = 0
        while start < len(line):
            piece = line[start : start + CHUNK_CHARS]
            if piece:
                pieces.append((line_number, piece))
            if start + CHUNK_CHARS >= len(line):
                break
            start += step
    chunks = []
    current = []
    current_chars = 0

    def current_text():
        return "\n".join(part for _, part in current)

    for line_number, piece in pieces:
        projected = current_chars + (1 if current else 0) + len(piece)
        if current and projected > CHUNK_CHARS:
            body = current_text()
            chunks.append((current[0][0], current[-1][0], body))
            overlap = []
            overlap_chars = 0
            for old_line, old_text in reversed(current):
                extra = len(old_text) + (1 if overlap else 0)
                if overlap_chars + extra > CHUNK_OVERLAP:
                    break
                overlap.insert(0, (old_line, old_text))
                overlap_chars += extra
            if overlap and (overlap_chars + 1 + len(piece) <= CHUNK_CHARS):
                current = overlap
                current_chars = overlap_chars
            else:
                current = []
                current_chars = 0
        current.append((line_number, piece))
        current_chars += len(piece) + (1 if len(current) > 1 else 0)
    if current:
        chunks.append((current[0][0], current[-1][0], current_text()))
    return chunks


def _list_events(roots):
    events = []
    for root_real in roots:
        for dirpath, dirnames, filenames in os.walk(root_real, topdown=True, followlinks=False):
            rel_dir = os.path.relpath(dirpath, root_real)
            parts = [] if rel_dir == "." else rel_dir.split(os.sep)
            kept_dirs = []
            for name in sorted(dirnames):
                child_parts = parts + [name]
                child_rel = "/".join(child_parts)
                full_path = os.path.join(dirpath, name)
                if os.path.islink(full_path):
                    events.append(("denied_dir", root_real, child_rel + "/"))
                    continue
                if _dir_denied(child_parts):
                    events.append(("denied_dir", root_real, child_rel + "/"))
                    continue
                kept_dirs.append(name)
            dirnames[:] = kept_dirs
            for name in sorted(filenames):
                rel_path = "/".join(parts + [name])
                events.append(("file", root_real, rel_path))
    events.sort(key=lambda item: (item[1], item[2]))
    return events


def _encode_cursor(root_path, rel_path):
    raw = json.dumps({"root": root_path, "path": rel_path}, separators=(",", ":")).encode("utf-8")
    import base64

    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def _decode_cursor(raw_cursor):
    if raw_cursor is None:
        return None
    if not isinstance(raw_cursor, str) or not raw_cursor.strip():
        raise RequestError("INVALID_CURSOR", "cursor must be a non-empty opaque string")
    import base64

    token = raw_cursor.strip()
    padding = "=" * (-len(token) % 4)
    try:
        decoded = base64.urlsafe_b64decode((token + padding).encode("ascii"))
        data = json.loads(decoded.decode("utf-8"))
    except (ValueError, UnicodeDecodeError, TypeError):
        raise RequestError("INVALID_CURSOR", "cursor is malformed")
    if (
        not isinstance(data, dict)
        or not isinstance(data.get("root"), str)
        or not isinstance(data.get("path"), str)
    ):
        raise RequestError("INVALID_CURSOR", "cursor is malformed")
    return (data["root"], data["path"])


def _filter_sql(
    roots_filter, path_prefix, alias="c", include_local_only=False, privacy_filter_supported=True
):
    clauses = []
    args = []
    if roots_filter:
        placeholders = ",".join("?" for _ in roots_filter)
        clauses.append("%s.root_path IN (%s)" % (alias, placeholders))
        args.extend(roots_filter)
    if path_prefix:
        clauses.append("%s.rel_path LIKE ? ESCAPE '\\'" % alias)
        args.append(_escaped_like(path_prefix) + "%")
    if not include_local_only and privacy_filter_supported:
        clauses.append("%s.privacy_scope = 'standard'" % alias)
    if clauses:
        return " AND " + " AND ".join(clauses), args
    return "", args


def _delete_chunk_keys(conn, chunk_keys, fts_available):
    if not chunk_keys:
        return
    for key in chunk_keys:
        conn.execute("DELETE FROM rag_embeddings WHERE chunk_key = ?", (key,))
        if fts_available and _fts_table_exists(conn):
            try:
                conn.execute("DELETE FROM rag_chunks_fts WHERE chunk_key = ?", (key,))
            except sqlite3.Error:
                pass


def _delete_file_rows(conn, root_path, rel_path, fts_available):
    old_keys = [
        row["chunk_key"]
        for row in conn.execute(
            "SELECT chunk_key FROM rag_chunks WHERE root_path = ? AND rel_path = ?",
            (root_path, rel_path),
        ).fetchall()
    ]
    _delete_chunk_keys(conn, old_keys, fts_available)
    conn.execute(
        "DELETE FROM rag_chunks WHERE root_path = ? AND rel_path = ?",
        (root_path, rel_path),
    )
    conn.execute(
        "DELETE FROM rag_files WHERE root_path = ? AND rel_path = ?",
        (root_path, rel_path),
    )
    return len(old_keys)


def _is_loopback_base_url(url):
    if not isinstance(url, str):
        return False
    trimmed = url.strip()
    if not trimmed or any(char.isspace() or ord(char) < 32 for char in trimmed):
        return False
    try:
        parts = urllib.parse.urlsplit(trimmed)
        if parts.scheme.lower() != "http":
            return False
        if parts.username is not None or parts.password is not None or "@" in parts.netloc:
            return False
        if parts.query or parts.fragment:
            return False
        host = (parts.hostname or "").lower()
        if host not in ("127.0.0.1", "localhost", "::1"):
            return False
        if parts.port is not None and not (1 <= parts.port <= 65535):
            return False
    except ValueError:
        return False
    return True


def _embedding_config(raw):
    if raw is None:
        return None, None
    if not isinstance(raw, dict):
        return None, "invalid_embedding_config"
    base_url = raw.get("base_url")
    model = raw.get("model")
    if not _is_loopback_base_url(base_url):
        return None, "non_loopback_embedding_rejected"
    if not isinstance(model, str) or not model.strip():
        return None, "embedding_model_missing"
    timeout_ms = _clamp_int(
        raw.get("timeout_ms"),
        EMBEDDING_TIMEOUT_DEFAULT_MS,
        EMBEDDING_TIMEOUT_MIN_MS,
        EMBEDDING_TIMEOUT_MAX_MS,
    )
    parts = urllib.parse.urlsplit(base_url.strip())
    endpoint_path = parts.path.rstrip("/")
    if not endpoint_path:
        endpoint_path = "/v1/embeddings"
    elif not endpoint_path.endswith("/embeddings"):
        endpoint_path = endpoint_path + "/embeddings"
    endpoint = urllib.parse.urlunsplit(("http", parts.netloc, endpoint_path, "", ""))
    return {
        "base_url": base_url.strip(),
        "endpoint": endpoint,
        "model": model.strip(),
        "timeout_ms": timeout_ms,
    }, None


def _l2_normalize(vector):
    if not vector:
        return None
    total = 0.0
    for value in vector:
        if not isinstance(value, (int, float)) or isinstance(value, bool):
            return None
        as_float = float(value)
        if not math.isfinite(as_float):
            return None
        total += as_float * as_float
    norm = math.sqrt(total)
    if not math.isfinite(norm) or norm <= 0.0:
        return None
    return [float(value) / norm for value in vector]


def _request_embeddings(config, inputs):
    if not _is_loopback_base_url(config.get("base_url")):
        return None, "non_loopback_embedding_rejected"
    body = json.dumps(
        {"model": config["model"], "input": inputs},
        ensure_ascii=False,
        separators=(",", ":"),
    ).encode("utf-8")
    request = urllib.request.Request(
        config["endpoint"],
        data=body,
        headers={"Content-Type": "application/json", "Accept": "application/json"},
        method="POST",
    )
    opener = urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        _NoRedirectHandler(),
    )
    timeout_seconds = config["timeout_ms"] / 1000.0
    try:
        with opener.open(request, timeout=timeout_seconds) as response:
            status = getattr(response, "status", response.getcode())
            if status != 200:
                return None, "embedding_http_error"
            raw = response.read(MAX_EMBED_RESPONSE_BYTES + 1)
    except urllib.error.HTTPError:
        return None, "embedding_http_error"
    except (TimeoutError, OSError) as error:
        reason = getattr(error, "reason", error)
        text = str(reason).lower()
        if isinstance(reason, TimeoutError) or "timed out" in text or "timeout" in text:
            return None, "embedding_timeout"
        return None, "embedding_unreachable"
    except Exception:
        return None, "embedding_unreachable"
    if len(raw) > MAX_EMBED_RESPONSE_BYTES:
        return None, "embedding_invalid_response"
    try:
        payload = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return None, "embedding_invalid_response"
    if not isinstance(payload, dict) or not isinstance(payload.get("data"), list):
        return None, "embedding_invalid_response"
    data = payload["data"]
    if len(data) != len(inputs):
        return None, "embedding_invalid_response"
    vectors = [None] * len(inputs)
    for item in data:
        if not isinstance(item, dict):
            return None, "embedding_invalid_response"
        index = item.get("index")
        if (
            not isinstance(index, int)
            or isinstance(index, bool)
            or index < 0
            or index >= len(inputs)
            or vectors[index] is not None
        ):
            return None, "embedding_invalid_response"
        embedding = item.get("embedding")
        if not isinstance(embedding, list) or not embedding:
            return None, "embedding_invalid_response"
        normalized = _l2_normalize(embedding)
        if normalized is None:
            return None, "embedding_invalid_response"
        vectors[index] = normalized
    if any(vector is None for vector in vectors):
        return None, "embedding_invalid_response"
    dims = {len(vector) for vector in vectors}
    if len(dims) != 1:
        return None, "embedding_invalid_response"
    return vectors, None


def _pack_vector(vector):
    return struct.pack("<%df" % len(vector), *vector)


def _unpack_vector(blob, dim):
    if not isinstance(blob, (bytes, bytearray)) or dim <= 0 or len(blob) != dim * 4:
        return None
    values = struct.unpack("<%df" % dim, blob)
    for value in values:
        if not math.isfinite(value):
            return None
    return list(values)


def _dot_product(left, right):
    return sum(a * b for a, b in zip(left, right))


def _lexical_search(
    conn, query, top_k, roots_filter, path_prefix, fts_available, include_local_only=False
):
    tokens = tokenize(query, MAX_QUERY_TOKENS)
    lexical_engine = "FTS5" if fts_available else "FALLBACK_LIKE"
    if not tokens:
        return [], lexical_engine
    candidate_limit = max(20, min(200, top_k * 6))
    if not (fts_available and _fts_table_exists(conn)):
        lexical_engine = "FALLBACK_LIKE"
    has_privacy = _table_has_column(conn, "rag_chunks", "privacy_scope")
    privacy_select = "c.privacy_scope" if has_privacy else "'standard'"
    if fts_available and _fts_table_exists(conn):
        match_expression = " OR ".join(
            '"' + token.replace('"', '""') + '"' for token in tokens
        )
        filter_sql, filter_args = _filter_sql(
            roots_filter,
            path_prefix,
            "c",
            include_local_only=include_local_only,
            privacy_filter_supported=has_privacy,
        )
        sql = (
            "SELECT c.chunk_key, c.root_path, c.rel_path, c.chunk_index, "
            "c.title_or_path, c.start_line, c.end_line, c.redacted_text, "
            "c.content_hash, c.cjk_tokens, " + privacy_select + " AS privacy_scope, "
            "bm25(rag_chunks_fts) AS lexical_bm25 "
            "FROM rag_chunks_fts JOIN rag_chunks c ON c.chunk_key = rag_chunks_fts.chunk_key "
            "WHERE rag_chunks_fts MATCH ?" + filter_sql + " "
            "ORDER BY lexical_bm25 ASC, c.chunk_key ASC LIMIT ?"
        )
        try:
            rows = conn.execute(
                sql, [match_expression] + filter_args + [candidate_limit]
            ).fetchall()
            hits = []
            for row in rows:
                bm25 = float(row["lexical_bm25"] or 0.0)
                base_score = max(0.0, -bm25)
                rel_lower = row["rel_path"].lower()
                path_bonus = sum(3.0 for token in tokens if token in rel_lower)
                hits.append(
                    {
                        "chunk_key": row["chunk_key"],
                        "root_path": row["root_path"],
                        "rel_path": row["rel_path"],
                        "chunk_index": int(row["chunk_index"]),
                        "start_line": int(row["start_line"]),
                        "end_line": int(row["end_line"]),
                        "redacted_text": row["redacted_text"],
                        "content_hash": row["content_hash"],
                        "privacy_scope": row["privacy_scope"] or PRIVACY_SCOPE_STANDARD,
                        "score": base_score + path_bonus,
                        "engine": "FTS5",
                    }
                )
            hits.sort(key=lambda item: (-item["score"], item["chunk_key"]))
            return hits[:candidate_limit], "FTS5"
        except sqlite3.Error:
            lexical_engine = "FALLBACK_LIKE"
    filter_sql, filter_args = _filter_sql(
        roots_filter,
        path_prefix,
        "c",
        include_local_only=include_local_only,
        privacy_filter_supported=has_privacy,
    )
    sql = (
        "SELECT c.chunk_key, c.root_path, c.rel_path, c.chunk_index, "
        "c.title_or_path, c.start_line, c.end_line, c.redacted_text, "
        "c.content_hash, c.cjk_tokens, " + privacy_select + " AS privacy_scope "
        "FROM rag_chunks c WHERE 1 = 1" + filter_sql
    )
    rows = conn.execute(sql, filter_args).fetchall()
    hits = []
    for row in rows:
        rel_lower = row["rel_path"].lower()
        text_lower = row["redacted_text"].lower()
        score = 0.0
        matched = False
        for token in tokens:
            if token in rel_lower:
                score += 3.0
                matched = True
            if token in text_lower:
                score += 1.0
                matched = True
        if not matched:
            continue
        hits.append(
            {
                "chunk_key": row["chunk_key"],
                "root_path": row["root_path"],
                "rel_path": row["rel_path"],
                "chunk_index": int(row["chunk_index"]),
                "start_line": int(row["start_line"]),
                "end_line": int(row["end_line"]),
                "redacted_text": row["redacted_text"],
                "content_hash": row["content_hash"],
                "privacy_scope": row["privacy_scope"] or PRIVACY_SCOPE_STANDARD,
                "score": score,
                "engine": "FALLBACK_LIKE",
            }
        )
    hits.sort(key=lambda item: (-item["score"], item["chunk_key"]))
    return hits[:candidate_limit], "FALLBACK_LIKE"


def _vector_search(
    conn,
    model_id,
    dim,
    query_vector,
    top_k,
    roots_filter,
    path_prefix,
    include_local_only=False,
):
    has_privacy = _table_has_column(conn, "rag_chunks", "privacy_scope")
    privacy_select = "c.privacy_scope" if has_privacy else "'standard'"
    filter_sql, filter_args = _filter_sql(
        roots_filter,
        path_prefix,
        "c",
        include_local_only=include_local_only,
        privacy_filter_supported=has_privacy,
    )
    sql = (
        "SELECT c.chunk_key, c.root_path, c.rel_path, c.chunk_index, "
        "c.title_or_path, c.start_line, c.end_line, c.redacted_text, "
        "c.content_hash, c.cjk_tokens, " + privacy_select + " AS privacy_scope, "
        "e.vec_blob, e.dim "
        "FROM rag_embeddings e JOIN rag_chunks c ON c.chunk_key = e.chunk_key "
        "WHERE e.model_id = ? AND e.dim = ?" + filter_sql
    )
    rows = conn.execute(sql, [model_id, dim] + filter_args).fetchall()
    hits = []
    for row in rows:
        if int(row["dim"]) != dim:
            continue
        vector = _unpack_vector(row["vec_blob"], dim)
        if vector is None:
            continue
        score = _dot_product(query_vector, vector)
        if not math.isfinite(score) or score <= 0.0:
            continue
        hits.append(
            {
                "chunk_key": row["chunk_key"],
                "root_path": row["root_path"],
                "rel_path": row["rel_path"],
                "chunk_index": int(row["chunk_index"]),
                "start_line": int(row["start_line"]),
                "end_line": int(row["end_line"]),
                "redacted_text": row["redacted_text"],
                "content_hash": row["content_hash"],
                "privacy_scope": row["privacy_scope"] or PRIVACY_SCOPE_STANDARD,
                "score": score,
                "engine": "HYBRID",
            }
        )
    hits.sort(key=lambda item: (-item["score"], item["chunk_key"]))
    return hits[: max(20, min(200, top_k * 6))]


def _snippet_of(text):
    collapsed = _normalize_whitespace(redact_text(text))
    if len(collapsed) <= SNIPPET_CHARS:
        return collapsed
    return collapsed[:SNIPPET_CHARS].rstrip() + "..."


def _to_public_hit(hit):
    line_start = int(hit["start_line"])
    line_end = int(hit["end_line"])
    privacy_scope = hit.get("privacy_scope") or PRIVACY_SCOPE_STANDARD
    public_hit = {
        "source": "host_local_rag",
        "source_type": "HOST_FILE",
        "doc_id": hit["rel_path"],
        "title_or_path": "%s:%d-%d" % (hit["rel_path"], line_start, line_end),
        "snippet": _snippet_of(hit["redacted_text"]),
        "score": round(float(hit["score"]), 8),
        "engine": hit["engine"],
        "privacy_scope": privacy_scope,
    }
    if privacy_scope == PRIVACY_SCOPE_LOCAL_ONLY:
        public_hit["scope_marker"] = LOCAL_ONLY_SCOPE_MARKER
    return public_hit


def _build_search_payload(
    status,
    mode,
    effect_tier,
    engine,
    degraded_reason,
    hits,
):
    public_hits = [_to_public_hit(hit) for hit in hits]
    taint_chunks = []
    for hit in hits:
        if (hit.get("privacy_scope") or PRIVACY_SCOPE_STANDARD) != PRIVACY_SCOPE_LOCAL_ONLY:
            continue
        taint_chunks.append(
            {
                "doc_hash": hit.get("content_hash") or "",
                "rel_path": hit.get("rel_path") or "",
                "text": _snippet_of(hit.get("redacted_text") or ""),
            }
        )
    return {
        "status": status,
        "mode": mode,
        "effect_tier": effect_tier,
        "engine": engine,
        "degraded_reason": degraded_reason,
        "truncated": False,
        "hit_count": len(public_hits),
        "hits": public_hits,
        "contains_local_only": bool(taint_chunks),
        "local_only_taint_chunks": taint_chunks,
    }


def _rrf_fuse(lexical_hits, vector_hits, top_k):
    merged = {}
    lexical_sorted = sorted(lexical_hits, key=lambda item: (-item["score"], item["chunk_key"]))
    vector_sorted = sorted(vector_hits, key=lambda item: (-item["score"], item["chunk_key"]))
    for rank, hit in enumerate(lexical_sorted, 1):
        key = hit["chunk_key"]
        entry = merged.setdefault(key, dict(hit, score=0.0, engine="HYBRID"))
        entry["score"] += 1.0 / (RRF_K + rank)
    for rank, hit in enumerate(vector_sorted, 1):
        key = hit["chunk_key"]
        entry = merged.setdefault(key, dict(hit, score=0.0, engine="HYBRID"))
        entry["score"] += 1.0 / (RRF_K + rank)
    for entry in merged.values():
        entry["engine"] = "HYBRID"
    ordered = sorted(merged.values(), key=lambda item: (-item["score"], item["chunk_key"]))
    return ordered[:top_k]


def _resolve_data_dir(data_dir):
    candidate = data_dir if data_dir is not None else os.environ.get("ABEL_EXT_DATA_DIR")
    if not isinstance(candidate, str) or not candidate.strip():
        raise RequestError("DATA_DIR_UNAVAILABLE", "ABEL_EXT_DATA_DIR is required")
    return os.path.realpath(candidate)


def _index_cache_path(db_path):
    return os.path.join(os.path.dirname(db_path), INDEX_CACHE_FILE_NAME)


def _index_cache_entry(
    root_path, rel_path, mtime_ns, size_bytes, content_sha256, privacy_scope, now_ms
):
    return {
        "root_path": root_path,
        "rel_path": rel_path,
        "mtime_ns": int(mtime_ns),
        "size_bytes": int(size_bytes),
        "content_sha256": content_sha256,
        "privacy_scope": privacy_scope,
        "updated_at": int(now_ms),
    }


def _valid_index_cache_entry(entry):
    if not isinstance(entry, dict):
        return False
    root, rel = entry.get("root_path"), entry.get("rel_path")
    digest, scope = entry.get("content_sha256"), entry.get("privacy_scope")
    mtime, size, updated = entry.get("mtime_ns"), entry.get("size_bytes"), entry.get("updated_at")
    return (
        isinstance(root, str) and 0 < len(root) <= 4096 and os.path.isabs(root)
        and isinstance(rel, str) and 0 < len(rel) <= 4096
        and not rel.startswith("/") and ".." not in rel.split("/")
        and isinstance(digest, str) and len(digest) == 64
        and all(c in "0123456789abcdef" for c in digest)
        and all(isinstance(v, int) and not isinstance(v, bool) and v >= 0 for v in (mtime, size))
        and scope in PRIVACY_SCOPES
        and isinstance(updated, int) and not isinstance(updated, bool)
    )


def _load_index_cache(path):
    entries = {}
    read_failed = False
    try:
        with open(path, "rb") as handle:
            raw = handle.read(INDEX_CACHE_MAX_BYTES + 1)
        if len(raw) <= INDEX_CACHE_MAX_BYTES:
            payload = json.loads(raw.decode("utf-8"))
            if (
                isinstance(payload, dict)
                and payload.get("version") == INDEX_CACHE_VERSION
                and isinstance(payload.get("entries"), list)
            ):
                for entry in payload["entries"][:INDEX_CACHE_MAX_ENTRIES]:
                    if _valid_index_cache_entry(entry):
                        entries[(entry["root_path"], entry["rel_path"])] = dict(entry)
    except OSError:
        read_failed = True
    except (ValueError, UnicodeDecodeError, TypeError):
        entries = {}
    if not entries and read_failed and path in _INDEX_CACHE_MEMORY:
        entries = {key: dict(value) for key, value in _INDEX_CACHE_MEMORY[path].items()}
    if entries:
        _INDEX_CACHE_MEMORY[path] = {key: dict(value) for key, value in entries.items()}
    return entries


def _save_index_cache(path, entries):
    ordered = sorted(entries.values(), key=lambda entry: entry["updated_at"], reverse=True)
    ordered = [dict(entry) for entry in ordered[:INDEX_CACHE_MAX_ENTRIES]]
    while ordered and len(
        _serialize({"version": INDEX_CACHE_VERSION, "entries": ordered})
    ) > INDEX_CACHE_MAX_BYTES:
        ordered.pop()
    _INDEX_CACHE_MEMORY[path] = {
        (entry["root_path"], entry["rel_path"]): dict(entry) for entry in ordered
    }
    encoded = _serialize({"version": INDEX_CACHE_VERSION, "entries": ordered})
    temp_path = "%s.%d.%d.tmp" % (path, os.getpid(), time.monotonic_ns())
    try:
        fd = os.open(
            temp_path,
            os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0),
            0o600,
        )
        with os.fdopen(fd, "wb") as handle:
            handle.write(encoded)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_path, path)
    except OSError:
        try:
            os.unlink(temp_path)
        except OSError:
            pass


def _invalidate_index_cache(db_path, root_path=None):
    path = _index_cache_path(db_path)
    entries = _load_index_cache(path)
    if root_path is None:
        entries = {}
    else:
        entries = {
            key: value for key, value in entries.items() if key[0] != root_path
        }
    _save_index_cache(path, entries)


def _read_file_bounded(real_path, max_file_bytes):
    with open(real_path, "rb") as handle:
        return handle.read(max_file_bytes + 1)


def _handle_index(conn, db_path, data, allow_fts5):
    requested_scope = data.get("privacy_scope")
    if requested_scope is None:
        requested_scope = PRIVACY_SCOPE_STANDARD
    if (
        not isinstance(requested_scope, str)
        or requested_scope not in PRIVACY_SCOPES
    ):
        raise RequestError(
            "INVALID_ARGUMENT",
            "privacy_scope must be one of standard, local_only",
        )
    if not isinstance(data.get("roots"), list):
        raise RequestError("INVALID_ARGUMENT", "roots must be a non-empty list of directory strings")
    roots = _normalize_roots(data.get("roots"))
    cursor_key = _decode_cursor(data.get("cursor"))
    max_files = _clamp_int(data.get("max_files"), DEFAULT_MAX_FILES, 1, 500)
    max_seconds = _clamp_float(data.get("max_seconds"), DEFAULT_MAX_SECONDS, 1.0, 45.0)
    max_file_bytes = _clamp_int(
        data.get("max_file_bytes"), DEFAULT_MAX_FILE_BYTES, 1, MAX_FILE_BYTES_LIMIT
    )
    prune_missing = data.get("prune_missing") is True
    embed_config, degraded_reason = _embedding_config(data.get("embedding"))
    fts_available = _probe_fts5(conn, allow_fts5)
    started = time.monotonic()
    deadline = started + max_seconds
    events = _list_events(roots)
    if cursor_key is not None:
        events = [event for event in events if (event[1], event[2]) > cursor_key]
    cache_path = _index_cache_path(db_path)
    index_cache = _load_index_cache(cache_path)
    cache_dirty = False
    processed_files = 0
    skipped_files = 0
    denied_files = 0
    indexed_chunks = 0
    local_only_files = 0
    pending_embeddings = []
    last_key = cursor_key
    examined = 0
    has_more = False
    for event in events:
        if examined >= max_files:
            has_more = True
            break
        if examined > 0 and time.monotonic() >= deadline:
            has_more = True
            break
        kind, root_path, rel_path = event
        last_key = (root_path, rel_path)
        examined += 1
        if kind == "denied_dir":
            denied_files += 1
            continue
        full_path = os.path.join(root_path, *rel_path.split("/"))
        try:
            metadata = os.lstat(full_path)
        except OSError:
            skipped_files += 1
            continue
        if stat.S_ISLNK(metadata.st_mode) or not stat.S_ISREG(metadata.st_mode):
            denied_files += 1
            continue
        basename = rel_path.rsplit("/", 1)[-1]
        if _is_sensitive_filename(basename):
            denied_files += 1
            continue
        real_path = os.path.realpath(full_path)
        if not _is_within_root(root_path, real_path):
            denied_files += 1
            continue
        if not _is_text_filename(basename):
            skipped_files += 1
            continue
        if metadata.st_size > max_file_bytes:
            if index_cache.pop((root_path, rel_path), None) is not None:
                cache_dirty = True
            skipped_files += 1
            continue
        mtime_ns = int(metadata.st_mtime_ns)
        stat_size = int(metadata.st_size)
        effective_scope = requested_scope
        if _has_local_only_sentinel(root_path, rel_path):
            effective_scope = PRIVACY_SCOPE_LOCAL_ONLY
        if effective_scope == PRIVACY_SCOPE_LOCAL_ONLY:
            local_only_files += 1
        existing = conn.execute(
            "SELECT mtime_ns, size_bytes, content_sha256, privacy_scope FROM rag_files "
            "WHERE root_path = ? AND rel_path = ?",
            (root_path, rel_path),
        ).fetchone()
        cache_key = (root_path, rel_path)
        cached = index_cache.get(cache_key)
        if (
            existing is not None
            and cached is not None
            and cached["rel_path"] == rel_path
            and cached["mtime_ns"] == mtime_ns
            and cached["size_bytes"] == stat_size
            and cached["content_sha256"] == existing["content_sha256"]
            and cached["privacy_scope"] == effective_scope
            and int(existing["mtime_ns"]) == mtime_ns
            and int(existing["size_bytes"]) == stat_size
            and (existing["privacy_scope"] or PRIVACY_SCOPE_STANDARD) == effective_scope
        ):
            skipped_files += 1
            continue
        try:
            raw_bytes = _read_file_bounded(real_path, max_file_bytes)
        except OSError:
            if index_cache.pop(cache_key, None) is not None:
                cache_dirty = True
            skipped_files += 1
            continue
        if len(raw_bytes) > max_file_bytes or b"\x00" in raw_bytes:
            if index_cache.pop(cache_key, None) is not None:
                cache_dirty = True
            skipped_files += 1
            continue
        try:
            text = raw_bytes.decode("utf-8-sig")
        except UnicodeDecodeError:
            if index_cache.pop(cache_key, None) is not None:
                cache_dirty = True
            skipped_files += 1
            continue
        size_bytes = len(raw_bytes)
        now_ms = _now_ms()
        if (
            existing is not None
            and int(existing["mtime_ns"]) == mtime_ns
            and int(existing["size_bytes"]) == size_bytes
            and (existing["privacy_scope"] or PRIVACY_SCOPE_STANDARD) == effective_scope
        ):
            index_cache[cache_key] = _index_cache_entry(
                root_path, rel_path, mtime_ns, size_bytes,
                existing["content_sha256"], effective_scope, now_ms,
            )
            cache_dirty = True
            skipped_files += 1
            continue
        file_hash = _sha256_bytes(raw_bytes)
        if existing is not None and existing["content_sha256"] == file_hash:
            conn.execute(
                "UPDATE rag_files SET mtime_ns = ?, size_bytes = ?, privacy_scope = ?, "
                "updated_at = ? WHERE root_path = ? AND rel_path = ?",
                (mtime_ns, size_bytes, effective_scope, now_ms, root_path, rel_path),
            )
            conn.execute(
                "UPDATE rag_chunks SET privacy_scope = ?, updated_at = ? "
                "WHERE root_path = ? AND rel_path = ?",
                (effective_scope, now_ms, root_path, rel_path),
            )
            conn.commit()
            index_cache[cache_key] = _index_cache_entry(
                root_path, rel_path, mtime_ns, size_bytes,
                file_hash, effective_scope, now_ms,
            )
            cache_dirty = True
            if (existing["privacy_scope"] or PRIVACY_SCOPE_STANDARD) != effective_scope:
                processed_files += 1
            else:
                skipped_files += 1
            continue
        old_keys = [
            row["chunk_key"]
            for row in conn.execute(
                "SELECT chunk_key FROM rag_chunks WHERE root_path = ? AND rel_path = ?",
                (root_path, rel_path),
            ).fetchall()
        ]
        _delete_chunk_keys(conn, old_keys, fts_available)
        conn.execute(
            "DELETE FROM rag_chunks WHERE root_path = ? AND rel_path = ?",
            (root_path, rel_path),
        )
        new_chunks = []
        chunk_index = 0
        for start_line, end_line, body in chunk_text(text):
            clean = redact_text(body)
            if not clean.strip():
                continue
            content_hash = _sha256_text(clean)
            chunk_key = _sha256_text(
                "%s\0%s\0%d\0%s" % (root_path, rel_path, chunk_index, content_hash)
            )
            tokens = " ".join(tokenize(rel_path + "\n" + clean))
            new_chunks.append(
                (
                    chunk_key,
                    root_path,
                    rel_path,
                    chunk_index,
                    rel_path,
                    start_line,
                    end_line,
                    clean,
                    tokens,
                    content_hash,
                    now_ms,
                    effective_scope,
                )
            )
            pending_embeddings.append((chunk_key, content_hash, clean))
            chunk_index += 1
        conn.executemany(
            "INSERT INTO rag_chunks(chunk_key, root_path, rel_path, chunk_index, "
            "title_or_path, start_line, end_line, redacted_text, cjk_tokens, "
            "content_hash, updated_at, privacy_scope) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            new_chunks,
        )
        if fts_available and _fts_table_exists(conn):
            conn.executemany(
                "INSERT INTO rag_chunks_fts(chunk_key, title_or_path, cjk_tokens) "
                "VALUES (?, ?, ?)",
                [(item[0], item[4], item[8]) for item in new_chunks],
            )
        conn.execute(
            "INSERT INTO rag_files(root_path, rel_path, mtime_ns, size_bytes, "
            "content_sha256, updated_at, privacy_scope) VALUES (?, ?, ?, ?, ?, ?, ?) "
            "ON CONFLICT(root_path, rel_path) DO UPDATE SET "
            "mtime_ns = excluded.mtime_ns, size_bytes = excluded.size_bytes, "
            "content_sha256 = excluded.content_sha256, updated_at = excluded.updated_at, "
            "privacy_scope = excluded.privacy_scope",
            (
                root_path,
                rel_path,
                mtime_ns,
                size_bytes,
                file_hash,
                now_ms,
                effective_scope,
            ),
        )
        conn.commit()
        index_cache[cache_key] = _index_cache_entry(
            root_path, rel_path, mtime_ns, size_bytes,
            file_hash, effective_scope, now_ms,
        )
        cache_dirty = True
        processed_files += 1
        indexed_chunks += len(new_chunks)
        if time.monotonic() >= deadline and len(events) > examined:
            has_more = True
            break
    embedded_chunks = 0
    if pending_embeddings and embed_config is not None and degraded_reason is None:
        texts = [redact_text(item[2]) for item in pending_embeddings]
        vectors, embed_error = _request_embeddings(embed_config, texts)
        if embed_error is not None:
            degraded_reason = embed_error
        else:
            now_ms = _now_ms()
            rows = []
            for (chunk_key, content_hash, _), vector in zip(pending_embeddings, vectors):
                dim = len(vector)
                rows.append(
                    (
                        chunk_key,
                        embed_config["model"],
                        dim,
                        _pack_vector(vector),
                        content_hash,
                        now_ms,
                    )
                )
            conn.executemany(
                "INSERT INTO rag_embeddings(chunk_key, model_id, dim, vec_blob, "
                "content_hash, updated_at) VALUES (?, ?, ?, ?, ?, ?) "
                "ON CONFLICT(chunk_key, model_id, dim) DO UPDATE SET "
                "vec_blob = excluded.vec_blob, content_hash = excluded.content_hash, "
                "updated_at = excluded.updated_at",
                rows,
            )
            conn.commit()
            embedded_chunks = len(rows)
    root_set = set(roots)
    for cache_key in list(index_cache):
        if cache_key[0] not in root_set:
            continue
        full_path = os.path.join(cache_key[0], *cache_key[1].split("/"))
        if os.path.islink(full_path) or not os.path.isfile(full_path):
            index_cache.pop(cache_key, None)
            cache_dirty = True
    pruned_files = 0
    if prune_missing:
        for root_path in roots:
            rows = conn.execute(
                "SELECT rel_path FROM rag_files WHERE root_path = ?", (root_path,)
            ).fetchall()
            for row in rows:
                rel_path = row["rel_path"]
                full_path = os.path.join(root_path, *rel_path.split("/"))
                if os.path.islink(full_path) or not os.path.isfile(full_path):
                    _delete_file_rows(conn, root_path, rel_path, fts_available)
                    if index_cache.pop((root_path, rel_path), None) is not None:
                        cache_dirty = True
                    pruned_files += 1
        conn.commit()
    if cache_dirty:
        _save_index_cache(cache_path, index_cache)
    remaining = len(events) - examined
    has_more = bool(has_more or remaining > 0)
    next_cursor = _encode_cursor(last_key[0], last_key[1]) if has_more and last_key else None
    elapsed_ms = int((time.monotonic() - started) * 1000)
    return {
        "status": "ok",
        "mode": "index",
        "effect_tier": MODE_TIERS["index"],
        "next_cursor": next_cursor,
        "has_more": has_more,
        "processed_files": processed_files,
        "skipped_files": skipped_files,
        "denied_files": denied_files,
        "indexed_chunks": indexed_chunks,
        "local_only_files": local_only_files,
        "embedded_chunks": embedded_chunks,
        "pruned_files": pruned_files,
        "elapsed_ms": elapsed_ms,
        "fts5_available": bool(fts_available),
        "degraded_reason": degraded_reason,
    }


def _handle_search(conn, data, allow_fts5):
    raw_include = data.get("include_local_only", False)
    if raw_include is None:
        include_local_only = False
    elif isinstance(raw_include, bool):
        include_local_only = raw_include
    else:
        raise RequestError("INVALID_ARGUMENT", "include_local_only must be a boolean")
    query = data.get("query")
    if not isinstance(query, str) or not query.strip():
        raise RequestError("INVALID_ARGUMENT", "query must be a non-empty string")
    query = query.strip()
    top_k = _clamp_int(data.get("top_k"), DEFAULT_TOP_K, 1, MAX_TOP_K)
    roots_filter = None
    if data.get("roots") is not None:
        raw_roots = data.get("roots")
        if not isinstance(raw_roots, list):
            raise RequestError("INVALID_ARGUMENT", "roots must be a list of directory strings")
        if raw_roots:
            roots_filter = _normalize_roots(raw_roots, require_exists=False)
    path_prefix = _normalize_prefix(data.get("path_prefix"))
    fts_available = _probe_fts5(conn, allow_fts5)
    lexical_hits, lexical_engine = _lexical_search(
        conn,
        query,
        top_k,
        roots_filter,
        path_prefix,
        fts_available,
        include_local_only=include_local_only,
    )
    embed_config, degraded_reason = _embedding_config(data.get("embedding"))
    if embed_config is None:
        return _build_search_payload(
            "ok",
            "search",
            MODE_TIERS["search"],
            lexical_engine,
            degraded_reason,
            lexical_hits[:top_k],
        )
    vectors, embed_error = _request_embeddings(
        embed_config, [redact_text(query)]
    )
    if embed_error is not None:
        return _build_search_payload(
            "ok",
            "search",
            MODE_TIERS["search"],
            lexical_engine,
            embed_error,
            lexical_hits[:top_k],
        )
    query_vector = vectors[0]
    vector_hits = _vector_search(
        conn,
        embed_config["model"],
        len(query_vector),
        query_vector,
        top_k,
        roots_filter,
        path_prefix,
        include_local_only=include_local_only,
    )
    if not vector_hits:
        return _build_search_payload(
            "ok",
            "search",
            MODE_TIERS["search"],
            lexical_engine,
            "no_vector_candidates",
            lexical_hits[:top_k],
        )
    fused = _rrf_fuse(lexical_hits, vector_hits, top_k)
    return _build_search_payload(
        "ok",
        "search",
        MODE_TIERS["search"],
        "HYBRID",
        None,
        fused,
    )


def _handle_status(conn, db_path, allow_fts5):
    fts_available = _probe_fts5(conn, allow_fts5)
    indexed_roots = [
        row["root_path"]
        for row in conn.execute(
            "SELECT DISTINCT root_path FROM rag_files ORDER BY root_path"
        ).fetchall()
    ]
    file_count = conn.execute("SELECT COUNT(*) FROM rag_files").fetchone()[0]
    chunk_count = conn.execute("SELECT COUNT(*) FROM rag_chunks").fetchone()[0]
    if _table_has_column(conn, "rag_files", "privacy_scope"):
        local_only_file_count = conn.execute(
            "SELECT COUNT(*) FROM rag_files WHERE privacy_scope = ?",
            (PRIVACY_SCOPE_LOCAL_ONLY,),
        ).fetchone()[0]
    else:
        local_only_file_count = 0
    if _table_has_column(conn, "rag_chunks", "privacy_scope"):
        local_only_chunk_count = conn.execute(
            "SELECT COUNT(*) FROM rag_chunks WHERE privacy_scope = ?",
            (PRIVACY_SCOPE_LOCAL_ONLY,),
        ).fetchone()[0]
    else:
        local_only_chunk_count = 0
    embedding_rows = conn.execute(
        "SELECT model_id, dim, COUNT(*) AS count FROM rag_embeddings "
        "GROUP BY model_id, dim ORDER BY model_id, dim"
    ).fetchall()
    embedding_models = [
        {
            "model_id": row["model_id"],
            "dim": int(row["dim"]),
            "count": int(row["count"]),
        }
        for row in embedding_rows
    ]
    db_bytes = os.path.getsize(db_path) if os.path.exists(db_path) else 0
    return {
        "status": "ok",
        "mode": "status",
        "effect_tier": MODE_TIERS["status"],
        "db_path": db_path,
        "db_bytes": int(db_bytes),
        "fts5_available": bool(fts_available),
        "indexed_roots": indexed_roots,
        "file_count": int(file_count),
        "chunk_count": int(chunk_count),
        "local_only_file_count": int(local_only_file_count),
        "local_only_chunk_count": int(local_only_chunk_count),
        "embedding_models": embedding_models,
    }


def _handle_clear(conn, db_path, data, allow_fts5):
    raw_root = data.get("root")
    fts_available = _probe_fts5(conn, allow_fts5)
    if raw_root is not None:
        if not isinstance(raw_root, str) or not raw_root.strip():
            raise RequestError("INVALID_ARGUMENT", "root must be a non-empty path string")
        target_root = os.path.realpath(raw_root)
        chunk_keys = [
            row["chunk_key"]
            for row in conn.execute(
                "SELECT chunk_key FROM rag_chunks WHERE root_path = ?", (target_root,)
            ).fetchall()
        ]
        cleared_embeddings = 0
        for key in chunk_keys:
            cleared_embeddings += conn.execute(
                "SELECT COUNT(*) FROM rag_embeddings WHERE chunk_key = ?", (key,)
            ).fetchone()[0]
            conn.execute("DELETE FROM rag_embeddings WHERE chunk_key = ?", (key,))
            if fts_available and _fts_table_exists(conn):
                try:
                    conn.execute(
                        "DELETE FROM rag_chunks_fts WHERE chunk_key = ?", (key,)
                    )
                except sqlite3.Error:
                    pass
        cleared_chunks = conn.execute(
            "DELETE FROM rag_chunks WHERE root_path = ?", (target_root,)
        ).rowcount
        cleared_files = conn.execute(
            "DELETE FROM rag_files WHERE root_path = ?", (target_root,)
        ).rowcount
    else:
        target_root = None
        cleared_embeddings = conn.execute(
            "SELECT COUNT(*) FROM rag_embeddings"
        ).fetchone()[0]
        conn.execute("DELETE FROM rag_embeddings")
        if fts_available and _fts_table_exists(conn):
            try:
                conn.execute("DELETE FROM rag_chunks_fts")
            except sqlite3.Error:
                pass
        cleared_chunks = conn.execute("DELETE FROM rag_chunks").rowcount
        cleared_files = conn.execute("DELETE FROM rag_files").rowcount
    try:
        conn.execute("PRAGMA optimize")
    except sqlite3.Error:
        pass
    conn.commit()
    remaining_files = conn.execute("SELECT COUNT(*) FROM rag_files").fetchone()[0]
    remaining_chunks = conn.execute("SELECT COUNT(*) FROM rag_chunks").fetchone()[0]
    _invalidate_index_cache(db_path, target_root)
    db_bytes = os.path.getsize(db_path) if os.path.exists(db_path) else 0
    return {
        "status": "ok",
        "mode": "clear",
        "effect_tier": MODE_TIERS["clear"],
        "root": target_root,
        "cleared_files": int(cleared_files),
        "cleared_chunks": int(cleared_chunks),
        "cleared_embeddings": int(cleared_embeddings),
        "remaining_files": int(remaining_files),
        "remaining_chunks": int(remaining_chunks),
        "db_bytes": int(db_bytes),
    }


def handle_request(data, data_dir=None, allow_fts5=True):
    if not isinstance(data, dict):
        return _error_response("INVALID_INPUT", "request must be a JSON object")
    mode = data.get("mode", data.get("action", "status"))
    if not isinstance(mode, str):
        return _error_response("INVALID_MODE", "mode must be a string")
    if mode not in MODE_TIERS:
        return _error_response(
            "INVALID_MODE", "mode must be one of status, search, index, clear", mode
        )
    if data.get("disable_fts5") is True:
        allow_fts5 = False
    if os.environ.get("ABEL_LOCAL_RAG_DISABLE_FTS5") == "1":
        allow_fts5 = False
    try:
        resolved_dir = _resolve_data_dir(data_dir)
        readonly = mode in ("status", "search")
        db_existed = os.path.exists(os.path.join(resolved_dir, DB_FILE_NAME))
        conn, db_path, _, writable = _open_db(resolved_dir, readonly=readonly)
    except RequestError as error:
        return _error_response(error.code, error.message, mode)
    except (OSError, sqlite3.Error):
        return _error_response(
            "DATA_DIR_UNAVAILABLE", "unable to open local-rag data directory", mode
        )
    try:
        if writable or not db_existed:
            _init_schema(conn, allow_fts5)
        if mode == "index":
            result = _handle_index(conn, db_path, data, allow_fts5)
        elif mode == "search":
            result = _handle_search(conn, data, allow_fts5)
        elif mode == "status":
            result = _handle_status(conn, db_path, allow_fts5)
        else:
            result = _handle_clear(conn, db_path, data, allow_fts5)
        return _fit_response_to_budget(result)
    except RequestError as error:
        return _error_response(error.code, error.message, mode)
    except sqlite3.Error:
        return _error_response("DATABASE_ERROR", "local-rag database operation failed", mode)
    except Exception:
        return _error_response("INTERNAL_ERROR", "unexpected local-rag extension failure", mode)
    finally:
        conn.close()


def _serialize(payload):
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def _fit_response_to_budget(payload):
    if len(_serialize(payload)) < MAX_RESPONSE_BYTES:
        return payload
    trimmed = dict(payload)
    trimmed["truncated"] = True
    taint = trimmed.get("local_only_taint_chunks")
    if isinstance(taint, list):
        trimmed_taint = [dict(item) for item in taint if isinstance(item, dict)]
        trimmed["local_only_taint_chunks"] = trimmed_taint
        for limit in (240, 120, 64, 32, 16, 8, 4, 0):
            for item in trimmed_taint:
                if isinstance(item.get("text"), str):
                    item["text"] = item["text"][:limit]
            if len(_serialize(trimmed)) < MAX_RESPONSE_BYTES:
                return trimmed
    hits = trimmed.get("hits")
    if isinstance(hits, list):
        trimmed_hits = [dict(hit) for hit in hits if isinstance(hit, dict)]
        trimmed["hits"] = trimmed_hits
        for limit in (240, 120, 64, 32, 0):
            for hit in trimmed_hits:
                if isinstance(hit.get("snippet"), str):
                    hit["snippet"] = hit["snippet"][:limit]
            while len(_serialize(trimmed)) >= MAX_RESPONSE_BYTES and trimmed_hits:
                trimmed_hits.pop()
                trimmed["hit_count"] = len(trimmed_hits)
            if len(_serialize(trimmed)) < MAX_RESPONSE_BYTES:
                return trimmed
        trimmed["hit_count"] = len(trimmed_hits)
    trimmed_taint = trimmed.get("local_only_taint_chunks")
    if isinstance(trimmed_taint, list):
        while (
            len(_serialize(trimmed)) >= MAX_RESPONSE_BYTES
            and len(trimmed_taint) > 1
        ):
            trimmed_taint.pop()
    if len(_serialize(trimmed)) >= MAX_RESPONSE_BYTES:
        return {
            "status": trimmed.get("status", "ok"),
            "mode": trimmed.get("mode", ""),
            "truncated": True,
            "error_code": "OUTPUT_BUDGET_EXCEEDED",
            "message": "response truncated to fit E1 stdout budget",
        }
    return trimmed


def _parse_argv(argv):
    data_dir = None
    disable_fts5 = False
    index = 0
    while index < len(argv):
        arg = argv[index]
        if arg == "--data-dir" and index + 1 < len(argv):
            data_dir = argv[index + 1]
            index += 2
            continue
        if arg.startswith("--data-dir="):
            data_dir = arg.split("=", 1)[1]
            index += 1
            continue
        if arg == "--disable-fts5":
            disable_fts5 = True
            index += 1
            continue
        index += 1
    return data_dir, disable_fts5


def main(argv=None):
    data_dir, disable_fts5 = _parse_argv(list(sys.argv[1:] if argv is None else argv))
    raw = sys.stdin.buffer.read(MAX_INPUT_BYTES + 1)
    response = None
    if len(raw) > MAX_INPUT_BYTES:
        response = _error_response("INVALID_INPUT", "stdin exceeds 64 KiB limit")
    elif not raw.strip():
        data = {}
        response = handle_request(data, data_dir=data_dir, allow_fts5=not disable_fts5)
    else:
        try:
            data = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            data = None
        if not isinstance(data, dict):
            response = _error_response(
                "INVALID_INPUT", "stdin must contain a single valid JSON object"
            )
        else:
            response = handle_request(data, data_dir=data_dir, allow_fts5=not disable_fts5)
    if not isinstance(response, dict):
        response = _error_response("INTERNAL_ERROR", "unexpected local-rag extension failure")
    response = _fit_response_to_budget(response)
    encoded = _serialize(response)
    if len(encoded) >= MAX_RESPONSE_BYTES:
        encoded = _serialize(
            {
                "status": "error",
                "error_code": "OUTPUT_BUDGET_EXCEEDED",
                "message": "response truncated to fit E1 stdout budget",
            }
        )
    try:
        sys.stdout.buffer.write(encoded)
        sys.stdout.buffer.flush()
    except BrokenPipeError:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
