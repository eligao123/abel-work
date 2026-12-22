use std::{
    borrow::Cow,
    collections::BTreeSet,
    path::Path,
    sync::{Arc, Mutex},
};

use rusqlite::Connection;

use crate::{offline_database_error, open_offline_database, KbHitDto, OfflineNativeError};

const MAX_QUERY_CHARS: usize = 512;
const SNIPPET_CHARS: usize = 140;
const MATCH_SQL: &str = "SELECT d.id, d.source, d.title, d.section, d.body
    FROM docs_fts JOIN docs AS d ON d.id = docs_fts.rowid WHERE docs_fts MATCH ?1";

fn is_cjk(ch: char) -> bool {
    matches!(ch as u32, 0x3400..=0x4dbf | 0x4e00..=0x9fff | 0xf900..=0xfaff
        | 0x20000..=0x2a6df | 0x2a700..=0x2ee5f | 0x2f800..=0x2fa1f | 0x30000..=0x323af)
}

fn is_word_char(ch: char) -> bool {
    ch.is_ascii_alphanumeric() || matches!(ch, '_' | '-' | '+' | '.' | '/' | '#' | '%')
}

// Keep offsets into the original text so snippets use precisely the same boundaries.
fn for_each_token(text: &str, mut emit: impl FnMut(usize, &str)) {
    let mut chars = text.char_indices().peekable();
    while let Some((start, ch)) = chars.next() {
        if is_cjk(ch) {
            let mut first = start;
            while let Some((second, _)) = chars.next_if(|&(_, next)| is_cjk(next)) {
                let end = chars.peek().map_or(text.len(), |&(offset, _)| offset);
                emit(first, &text[first..end]);
                first = second;
            }
            if first == start {
                emit(start, &text[start..start + ch.len_utf8()]);
            }
        } else if is_word_char(ch) {
            while chars.next_if(|&(_, next)| is_word_char(next)).is_some() {}
            let end = chars.peek().map_or(text.len(), |&(offset, _)| offset);
            let word = text[start..end].trim_end_matches('.');
            if word.len() >= 2 && word.bytes().any(|b| b.is_ascii_alphanumeric()) {
                emit(start, word);
            }
        }
    }
}

/// Produce space-delimited, lowercase ASCII words and overlapping CJK bigrams.
/// A CJK run of length one produces a single token.
#[uniffi::export]
pub fn tokenize_for_kb(text: &str) -> String {
    let mut output = String::new();
    for_each_token(text, |_, token| {
        if !output.is_empty() {
            output.push(' ');
        }
        output.push_str(token);
    });
    output.make_ascii_lowercase();
    output
}

fn match_term<'a>(terms: &BTreeSet<&'a str>, token: &str) -> Option<&'a str> {
    // Most tokens are Chinese bigrams or already lowercase, so avoid allocating per token.
    let key = if token.bytes().any(|b| b.is_ascii_uppercase()) {
        Cow::Owned(token.to_ascii_lowercase())
    } else {
        Cow::Borrowed(token)
    };
    terms.get(key.as_ref()).copied()
}

fn open_index(path: String) -> Option<Mutex<Connection>> {
    let conn = open_offline_database(Path::new(&path)).ok()?;
    let count: u32 = conn.query_row(
        "SELECT count(*) FROM sqlite_schema WHERE type = 'table' AND name IN ('docs', 'docs_fts')",
        [], |row| row.get(0),
    ).ok()?;
    if count != 2 {
        return None;
    }
    // Validate the join and the FTS index even if no document matches the probe.
    conn.prepare(MATCH_SQL)
        .ok()?
        .exists(["\"mars_schema_check\""])
        .ok()?;
    Some(Mutex::new(conn))
}

#[derive(uniffi::Object)]
pub struct OfflineKbStore {
    // SQLite is opened without a connection mutex. Serialize access at the Rust boundary.
    dbs: Vec<Mutex<Connection>>,
}

#[uniffi::export]
impl OfflineKbStore {
    #[uniffi::constructor]
    pub fn open(db_paths: Vec<String>) -> Result<Arc<Self>, OfflineNativeError> {
        if db_paths.is_empty() {
            return Err(OfflineNativeError::InvalidInput {
                msg: "db_paths is empty".into(),
            });
        }
        let dbs: Vec<_> = db_paths.into_iter().filter_map(open_index).collect();
        if dbs.is_empty() {
            return Err(OfflineNativeError::Database {
                msg: "no usable knowledge database".into(),
            });
        }
        Ok(Arc::new(Self { dbs }))
    }

    pub fn loaded_db_count(&self) -> u32 {
        self.dbs.len().min(u32::MAX as usize) as u32
    }

    pub fn search(&self, query: String, limit: u32) -> Result<Vec<KbHitDto>, OfflineNativeError> {
        if query.chars().take(MAX_QUERY_CHARS + 1).count() > MAX_QUERY_CHARS {
            return Err(OfflineNativeError::InvalidInput {
                msg: "query exceeds 512 characters".into(),
            });
        }
        let normalized = tokenize_for_kb(&query);
        let terms: BTreeSet<_> = normalized.split_whitespace().collect();
        if terms.is_empty() {
            return Ok(Vec::new());
        }
        let match_expr = terms
            .iter()
            .map(|term| format!("\"{}\"", term.replace('"', "\"\"")))
            .collect::<Vec<_>>()
            .join(" OR ");
        let limit = limit.clamp(1, 20) as usize;
        let mut hits = Vec::new();
        for db in &self.dbs {
            let conn = db.lock().map_err(|_| OfflineNativeError::Database {
                msg: "knowledge database lock poisoned".into(),
            })?;
            let mut stmt = conn
                .prepare_cached(MATCH_SQL)
                .map_err(offline_database_error)?;
            let mut rows = stmt.query([&match_expr]).map_err(offline_database_error)?;
            while let Some(row) = rows.next().map_err(offline_database_error)? {
                let title: String = row.get(2).map_err(offline_database_error)?;
                let body: String = row.get(4).map_err(offline_database_error)?;
                let mut title_matches = BTreeSet::new();
                for_each_token(&title, |_, token| {
                    if let Some(term) = match_term(&terms, token) {
                        title_matches.insert(term);
                    }
                });
                let title_score = 2.0 * title_matches.len() as f64;
                let mut covered = title_matches;
                let mut first_match = None;
                for_each_token(&body, |offset, token| {
                    if let Some(term) = match_term(&terms, token) {
                        covered.insert(term);
                        first_match.get_or_insert(offset);
                    }
                });
                // The SQLite tokenizer may split symbols inside a pre-tokenized word.
                if covered.is_empty() {
                    continue;
                }
                let hit = KbHitDto {
                    id: row.get(0).map_err(offline_database_error)?,
                    source: row.get(1).map_err(offline_database_error)?,
                    title,
                    section: row
                        .get::<_, Option<String>>(3)
                        .map_err(offline_database_error)?
                        .unwrap_or_default(),
                    snippet: make_snippet(&body, first_match.unwrap_or(0)),
                    score: title_score + covered.len() as f64 / terms.len() as f64,
                };
                let index = hits.partition_point(|other: &KbHitDto| {
                    other
                        .score
                        .total_cmp(&hit.score)
                        .reverse()
                        .then_with(|| other.title.cmp(&hit.title))
                        .then_with(|| other.source.cmp(&hit.source))
                        .then_with(|| other.id.cmp(&hit.id))
                        .is_le()
                });
                if index < limit {
                    hits.insert(index, hit);
                    hits.truncate(limit);
                }
            }
        }
        Ok(hits)
    }
}

fn make_snippet(body: &str, offset: usize) -> String {
    let start = body[..offset]
        .char_indices()
        .rev()
        .take(45)
        .last()
        .map_or(offset, |(i, _)| i);
    let end = body[start..]
        .char_indices()
        .nth(SNIPPET_CHARS)
        .map_or(body.len(), |(i, _)| start + i);
    let mut snippet = String::new();
    if start > 0 {
        snippet.push('…');
    }
    snippet.push_str(body[start..end].trim());
    if end < body.len() {
        snippet.push('…');
    }
    snippet
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::TempDirGuard;
    use rusqlite::{params, DatabaseName};

    fn write_fixture(path: &Path, content: &str, docs: &[(&str, &str)]) {
        // Only fixture creation is writable. All code under test opens fixture files read-only.
        let conn = Connection::open(path).unwrap();
        conn.execute_batch(&format!(
            "CREATE TABLE docs(id INTEGER PRIMARY KEY, source TEXT, title TEXT, section TEXT, body TEXT, char_count INTEGER);
             CREATE VIRTUAL TABLE docs_fts USING fts5(title_tok, body_tok, {content});"
        )).unwrap();
        for (index, (title, body)) in docs.iter().enumerate() {
            let id = index as i64 + 1;
            conn.execute(
                "INSERT INTO docs VALUES (?1, 'fixture', ?2, 'section', ?3, ?4)",
                params![id, title, body, body.chars().count()],
            )
            .unwrap();
            conn.execute(
                "INSERT INTO docs_fts(rowid, title_tok, body_tok) VALUES (?1, ?2, ?3)",
                params![id, tokenize_for_kb(title), tokenize_for_kb(body)],
            )
            .unwrap();
        }
    }

    #[test]
    fn tokenizer_handles_cjk_ascii_and_delimiters() {
        assert_eq!(
            tokenize_for_kb("北京市，水 AED-02 C++ x 01 abc中文𠀀 井"),
            "北京 京市 水 aed-02 c++ 01 abc 中文 文𠀀 井"
        );
        assert_eq!(tokenize_for_kb(" A 🧭 +- ?\" "), "");
        assert_eq!(tokenize_for_kb("Read v1.2. Water."), "read v1.2 water");
    }

    #[test]
    fn match_operators_and_quoted_syntax_are_literals() {
        let tmp = TempDirGuard::new("kb_literal");
        let path = tmp.path().join("kb.db");
        write_fixture(
            &path,
            "content=''",
            &[("指南", "AND OR NOT NEAR C++"), ("other", "防灾用水")],
        );
        let store = OfflineKbStore::open(vec![path.to_string_lossy().into_owned()]).unwrap();
        for literal in ["AND", "OR", "NOT", "NEAR", "\"AND\" NOT (NEAR*)", "C++"] {
            assert_eq!(store.search(literal.into(), 20).unwrap()[0].title, "指南");
        }
        assert!(store.search("! ?".into(), 10).unwrap().is_empty());
        assert!(store.search("nonexistent".into(), 10).unwrap().is_empty());
        assert!(matches!(
            store.search("救".repeat(513), 1),
            Err(OfflineNativeError::InvalidInput { .. })
        ));
    }

    #[test]
    fn multiple_databases_skip_bad_files_and_rank_across_content_types() {
        let tmp = TempDirGuard::new("kb_multiple");
        let external = tmp.path().join("external.db");
        let contentless = tmp.path().join("contentless.db");
        let invalid = tmp.path().join("invalid.db");
        let missing_table = tmp.path().join("missing_table.db");
        let missing = tmp.path().join("missing.db");
        let prefix = format!("{} Bé ", "以前。".repeat(60));
        let body = format!("{prefix}北京安全。{}", "以后。".repeat(80));
        write_fixture(
            &external,
            "content='docs', content_rowid='id'",
            &[("旧指南", "北京安全知识"), ("普通", "北京知识")],
        );
        write_fixture(&contentless, "content=''", &[("北京安全", &body)]);
        std::fs::write(&invalid, "invalid database").unwrap();
        Connection::open(&missing_table)
            .unwrap()
            .execute("CREATE TABLE docs(id INTEGER PRIMARY KEY)", [])
            .unwrap();
        let store = OfflineKbStore::open(
            [&missing, &external, &invalid, &missing_table, &contentless]
                .into_iter()
                .map(|p| p.to_string_lossy().into_owned())
                .collect(),
        )
        .unwrap();
        assert_eq!(store.loaded_db_count(), 2);
        for db in &store.dbs {
            let conn = db.lock().unwrap();
            assert!(conn.is_readonly(DatabaseName::Main).unwrap());
            assert!(conn.execute("DELETE FROM docs", []).is_err());
        }
        let hits = store.search("北京安全".into(), 20).unwrap();
        assert_eq!(
            hits.iter().map(|h| h.title.as_str()).collect::<Vec<_>>(),
            ["北京安全", "旧指南", "普通"]
        );
        assert!(hits[0].snippet.starts_with('…') && hits[0].snippet.contains("北京安全"));
        assert!(hits[0].snippet.chars().count() <= SNIPPET_CHARS + 2);
        assert_eq!(store.search("北京安全".into(), 0).unwrap().len(), 1);
        assert!(!missing.exists());
        assert!(matches!(
            OfflineKbStore::open(vec![]),
            Err(OfflineNativeError::InvalidInput { .. })
        ));
        assert!(matches!(
            OfflineKbStore::open(vec![invalid.to_string_lossy().into_owned()]),
            Err(OfflineNativeError::Database { .. })
        ));
    }

    #[test]
    fn upper_limit_and_literal_token_coverage() {
        let tmp = TempDirGuard::new("kb_limit");
        let path = tmp.path().join("kb.db");
        let mut docs = vec![("普通", "safe shelter"); 30];
        docs.push(("shelter safe", "shelter"));
        docs.push(("shelter-safe", "unrelated"));
        write_fixture(&path, "content=''", &docs);
        let store = OfflineKbStore::open(vec![path.to_string_lossy().into_owned()]).unwrap();
        let hits = store.search("safe shelter safe".into(), 100).unwrap();
        assert_eq!(hits.len(), 20);
        assert_eq!(hits[0].title, "shelter safe");
        assert_eq!(hits[0].score, 5.0);
        assert_eq!(store.search("shelter-safe".into(), 100).unwrap().len(), 1);
    }
}
