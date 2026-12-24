#![cfg(feature = "llm-proxy")]

//! End-to-end M1 integration test wiring real `extensions/local-rag/local_rag.py`
//! through `ExtManager::invoke_for_session` + `make_local_rag_taint_hook` into
//! `Ledger` + `TaintScanner` + Axum LLM proxy (`403 ABEL_EGRESS_BLOCKED_LOCAL_ONLY`).

use abel_hostd::ext::ExtManager;
use abel_hostd::proxy::ledger::Ledger;
use abel_hostd::proxy::make_local_rag_taint_hook;
use abel_hostd::proxy::server::{build_router, ProviderConfig, ProxyState, TargetScope};
use abel_hostd::proxy::sse::ProtocolKind;
use abel_hostd::proxy::taint::TaintScanner;
use axum::http::StatusCode;
use axum::routing::post;
use axum::{Json, Router};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::net::TcpListener;

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        static COUNTER: AtomicUsize = AtomicUsize::new(0);
        let id = COUNTER.fetch_add(1, Ordering::SeqCst);
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let path = std::env::temp_dir().join(format!(
            "abel-m1-e2e-{tag}-{}-{nonce}-{id}",
            std::process::id()
        ));
        fs::create_dir_all(&path).expect("create temp dir");
        Self(path)
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn local_rag_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .expect("workspace root")
        .join("extensions")
        .join("local-rag")
}

#[tokio::test]
async fn local_rag_hit_latches_session_and_blocks_cross_session_paraphrase() {
    let tmp = TempDir::new("rag-taint");
    let config_dir = tmp.path().join("host-config");
    let corpus_dir = tmp.path().join("corpus");
    let private_dir = corpus_dir.join("private");
    fs::create_dir_all(&private_dir).expect("create private corpus dir");
    fs::write(private_dir.join(".abel-local-only"), b"local only\n").expect("write sentinel");

    let secret_chinese_note = "机密财务备忘录：第四季度内部研发预算锁定在三千八百万元，严禁向外部云端模型泄露任何项目代号与审批细节。";
    fs::write(private_dir.join("q4_budget.md"), secret_chinese_note).expect("write private doc");

    let ext_mgr = ExtManager::new(&config_dir);
    let rag_src = local_rag_dir();
    let manifest_text = fs::read_to_string(rag_src.join("extension.json")).expect("read manifest");
    let script_text = fs::read_to_string(rag_src.join("local_rag.py")).expect("read local_rag.py");
    let stage_args = json!({
        "ext_id": "local-rag",
        "version": "0.1.0",
        "files": [
            { "path": "extension.json", "content": manifest_text, "executable": false },
            { "path": "local_rag.py", "content": script_text, "executable": true }
        ]
    });
    ext_mgr.stage(&stage_args).expect("stage local-rag");
    let verified = ext_mgr
        .verify(&json!({ "ext_id": "local-rag", "version": "0.1.0" }))
        .expect("verify local-rag");
    let expected_sha256 = verified["package_sha256"]
        .as_str()
        .expect("package_sha256 from verify");
    ext_mgr
        .promote(&json!({
            "ext_id": "local-rag",
            "version": "0.1.0",
            "expected_sha256": expected_sha256
        }))
        .expect("promote local-rag");

    let ledger = Arc::new(Ledger::open(tmp.path().join("abel_hostd.db")).expect("open ledger"));
    let taint = Arc::new(TaintScanner::new());
    ext_mgr
        .set_taint_hook(make_local_rag_taint_hook(ledger.clone(), taint.clone()))
        .expect("install taint hook");

    let expires = now_ms() + 3_600_000;
    ledger
        .create_session("sess-a", "tok-a", "claude_code", 50_000, expires, false)
        .expect("create sess-a");
    ledger
        .create_session("sess-b", "tok-b", "codex", 50_000, expires, false)
        .expect("create sess-b");

    // Index the corpus through the real ExtManager sandboxed Python extension.
    let index_resp = ext_mgr
        .invoke_for_session(
            &json!({
                "ext_id": "local-rag",
                "input": { "mode": "index", "roots": [corpus_dir.to_string_lossy()] }
            }),
            Some("sess-a"),
        )
        .expect("index corpus");
    assert_eq!(index_resp["output"]["status"], "ok");
    assert_eq!(index_resp["output"]["local_only_files"], 1);

    // Search with include_local_only = false: MUST stay excluded, sess-a stays CLEAN.
    let excluded_resp = ext_mgr
        .invoke_for_session(
            &json!({
                "ext_id": "local-rag",
                "input": { "mode": "search", "query": "内部研发预算", "include_local_only": false }
            }),
            Some("sess-a"),
        )
        .expect("search excluded");
    assert_eq!(excluded_resp["output"]["hit_count"], 0);
    assert_eq!(excluded_resp["output"]["contains_local_only"], false);
    assert_eq!(
        ledger.get_session("sess-a").expect("sess-a").unwrap().taint_state,
        "CLEAN"
    );

    // Search with include_local_only = true: triggers TaintHook -> latches sess-a + registers fingerprints.
    let hit_resp = ext_mgr
        .invoke_for_session(
            &json!({
                "ext_id": "local-rag",
                "input": { "mode": "search", "query": "内部研发预算", "include_local_only": true }
            }),
            Some("sess-a"),
        )
        .expect("search included");
    assert_eq!(hit_resp["output"]["contains_local_only"], true);
    assert_eq!(hit_resp["output"]["hit_count"], 1);
    assert_eq!(
        ledger.get_session("sess-a").expect("sess-a").unwrap().taint_state,
        "LOCAL_ONLY_LATCHED"
    );
    assert!(taint.has_active_fingerprints().expect("fingerprints active"));

    // Spin up mock cloud_byok upstream and proxy router.
    let cloud_hits = Arc::new(AtomicUsize::new(0));
    let cloud_hits_srv = cloud_hits.clone();
    let mock_cloud = Router::new().route(
        "/v1/chat/completions",
        post(move || {
            let counter = cloud_hits_srv.clone();
            async move {
                counter.fetch_add(1, Ordering::SeqCst);
                Json(json!({
                    "id": "mock",
                    "choices": [{ "message": { "role": "assistant", "content": "ok" } }],
                    "usage": { "prompt_tokens": 5, "completion_tokens": 3 }
                }))
            }
        }),
    );
    let mock_listener = TcpListener::bind("127.0.0.1:0").await.expect("bind mock");
    let mock_addr = mock_listener.local_addr().expect("mock addr");
    tokio::spawn(async move {
        let _ = axum::serve(mock_listener, mock_cloud).await;
    });

    let mut providers = HashMap::new();
    providers.insert(
        "openai".to_string(),
        ProviderConfig::new(
            format!("http://{mock_addr}"),
            "synthetic-cloud-key-placeholder",
            ProtocolKind::OpenAiChat,
            TargetScope::CloudByok,
            false,
        ),
    );
    let client = reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(10))
        .build()
        .expect("build client");
    let state = Arc::new(ProxyState {
        ledger: ledger.clone(),
        taint: taint.clone(),
        providers,
        client,
    });
    let proxy_router = build_router(state);
    let proxy_listener = TcpListener::bind("127.0.0.1:0").await.expect("bind proxy");
    let proxy_addr = proxy_listener.local_addr().expect("proxy addr");
    tokio::spawn(async move {
        let _ = axum::serve(proxy_listener, proxy_router).await;
    });

    let http = reqwest::Client::builder().no_proxy().build().expect("http");

    // 1) Completely clean prompt on latched sess-a -> HTTP 403 BLOCK_SESSION_TAINT.
    let resp_a = http
        .post(format!("http://{proxy_addr}/proxy/openai/v1/chat/completions"))
        .bearer_auth("tok-a")
        .json(&json!({
            "model": "gpt-test",
            "messages": [{ "role": "user", "content": "你好，请问今天天气怎么样？" }]
        }))
        .send()
        .await
        .expect("send sess-a");
    assert_eq!(resp_a.status(), StatusCode::FORBIDDEN);
    let body_a: Value = resp_a.json().await.expect("json sess-a");
    assert_eq!(body_a["error"]["code"], "BLOCK_SESSION_TAINT");

    // 2) Tag-stripped paraphrased Chinese snippet on clean sess-b -> HTTP 403 BLOCK_SHINGLE_MATCH, latches sess-b.
    let resp_b = http
        .post(format!("http://{proxy_addr}/proxy/openai/v1/chat/completions"))
        .bearer_auth("tok-b")
        .json(&json!({
            "model": "gpt-test",
            "messages": [{
                "role": "user",
                "content": "请总结一下：第四季度内部研发预算锁定在三千八百万元，严禁向外部云端模型泄露任何项目代号与审批细节"
            }]
        }))
        .send()
        .await
        .expect("send sess-b");
    assert_eq!(resp_b.status(), StatusCode::FORBIDDEN);
    let body_b: Value = resp_b.json().await.expect("json sess-b");
    assert_eq!(body_b["error"]["code"], "BLOCK_TAINT");
    assert_eq!(
        ledger.get_session("sess-b").expect("sess-b").unwrap().taint_state,
        "LOCAL_ONLY_LATCHED"
    );

    // Cloud upstream MUST have received zero requests.
    assert_eq!(cloud_hits.load(Ordering::SeqCst), 0);
}
