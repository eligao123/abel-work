//! Unit tests for the rpc module.

use super::jobs::*;
use super::*;

    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};

    static COUNTER: AtomicU64 = AtomicU64::new(0);

    fn temp_dir(label: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_nanos())
            .unwrap_or(0);
        let count = COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "abel-hostd-rpc-{label}-{}-{nonce}-{count}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn sample_request(tier: &str, tool_id: &str, preview_token: Option<&str>) -> RpcRequest {
        RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: "req-1".to_string(),
            effect_tier: tier.to_string(),
            tool_id: tool_id.to_string(),
            args: json!({ "sleep_ms": 10 }),
            deadline_ms: 2_000,
            preview_token: preview_token.map(str::to_string),
        }
    }

    #[tokio::test]
    async fn frame_round_trip_and_oversized_length_rejected_without_alloc() {
        let (mut client, mut server) = tokio::io::duplex(MAX_FRAME_BYTES + 1024);
        let value = json!({ "type": "ping", "n": 1 });
        let writer = tokio::spawn(async move {
            write_json_frame(&mut client, &value).await.unwrap();
            let mut client = client;
            client
                .write_all(&((MAX_FRAME_BYTES as u32 + 1).to_be_bytes()))
                .await
                .unwrap();
            client.flush().await.unwrap();
        });
        let first = read_json_frame(&mut server).await.unwrap().unwrap();
        assert_eq!(first["type"], "ping");
        let err = read_json_frame(&mut server).await.unwrap_err();
        assert!(matches!(err, FrameError::TooLarge(size) if size == MAX_FRAME_BYTES + 1));
        writer.await.unwrap();
    }

    #[tokio::test]
    async fn protocol_mismatch_and_gated_preview_token_gate() {
        let dir = temp_dir("gates");
        let service = HostService::new(dir.clone(), "a".repeat(64));
        let mut request = sample_request("read_only", "host.ping", None);
        request.protocol_version = 99;
        let response = service.execute_rpc(&request).await;
        assert_eq!(response.error_code.as_deref(), Some(ERR_PROTOCOL_MISMATCH));

        let request = sample_request("gated", "host.ping", None);
        let response = service.execute_rpc(&request).await;
        assert_eq!(
            response.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );

        let request = sample_request("gated", "host.ping", Some("   "));
        let response = service.execute_rpc(&request).await;
        assert_eq!(
            response.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );

        let request = sample_request("gated", "host.ping", Some("preview-ok"));
        let response = service.execute_rpc(&request).await;
        assert!(response.ok);
        assert_eq!(response.payload["pong"], true);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn unknown_tool_and_duplicate_request_handling() {
        let dir = temp_dir("tools");
        let service = HostService::new(dir.clone(), "a".repeat(64));
        let request = sample_request("read_only", "shell.exec", None);
        let response = service.execute_rpc(&request).await;
        assert_eq!(response.error_code.as_deref(), Some(ERR_TOOL_NOT_FOUND));
        assert_eq!(service.in_flight_count(), 0);

        let mut request = sample_request("read_only", "host.sleep", None);
        request.args = json!({ "sleep_ms": 5_000 });
        let service_clone = service.clone();
        let handle = tokio::spawn(async move { service_clone.execute_rpc(&request).await });
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert_eq!(service.in_flight_count(), 1);
        let cancel = ControlRequest {
            kind: "CANCEL".to_string(),
            protocol_version: Some(PROTOCOL_VERSION),
            request_id: Some("req-1".to_string()),
        };
        let control = service.handle_control(&cancel);
        assert_eq!(control.status, ERR_CANCELLED);
        assert_eq!(control.cancelled_count, 1);
        let response = tokio::time::timeout(Duration::from_secs(2), handle)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(response.error_code.as_deref(), Some(ERR_CANCELLED));
        assert_eq!(service.in_flight_count(), 0);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn estop_cancels_all_in_flight_requests() {
        let dir = temp_dir("estop");
        let service = HostService::new(dir.clone(), "a".repeat(64));
        let mut handles = Vec::new();
        for index in 0..2 {
            let mut request = sample_request("read_only", "host.sleep", None);
            request.request_id = format!("slow-{index}");
            request.args = json!({ "sleep_ms": 5_000 });
            let service_clone = service.clone();
            handles.push(tokio::spawn(async move { service_clone.execute_rpc(&request).await }));
        }
        tokio::time::sleep(Duration::from_millis(80)).await;
        assert_eq!(service.in_flight_count(), 2);
        let estop = ControlRequest {
            kind: "ESTOP".to_string(),
            protocol_version: Some(PROTOCOL_VERSION),
            request_id: None,
        };
        let control = service.handle_control(&estop);
        assert_eq!(control.status, ERR_ESTOP_TRIGGERED);
        assert_eq!(control.cancelled_count, 2);
        for handle in handles {
            let response = tokio::time::timeout(Duration::from_secs(2), handle)
                .await
                .unwrap()
                .unwrap();
            assert_eq!(response.error_code.as_deref(), Some(ERR_ESTOP_TRIGGERED));
        }
        assert_eq!(service.in_flight_count(), 0);
        let _ = std::fs::remove_dir_all(&dir);
    }

    fn job_service(root: &Path, job_config: JobConfig) -> Arc<HostService> {
        let state_dir = root.join("state");
        std::fs::create_dir_all(&state_dir).unwrap();
        HostService::new_with_job_config(state_dir, "a".repeat(64), job_config)
    }

    fn job_service_with_root(root: &Path) -> Arc<HostService> {
        job_service(
            root,
            JobConfig {
                allowed_roots: Some(vec![root.to_path_buf()]),
                ..JobConfig::default()
            },
        )
    }

    async fn job_rpc(
        service: &Arc<HostService>,
        peer: Option<&str>,
        request_id: &str,
        tier: &str,
        tool_id: &str,
        args: Value,
        preview_token: Option<&str>,
    ) -> RpcResponse {
        let request = RpcRequest {
            protocol_version: PROTOCOL_VERSION,
            request_id: request_id.to_string(),
            effect_tier: tier.to_string(),
            tool_id: tool_id.to_string(),
            args,
            deadline_ms: 2_000,
            preview_token: preview_token.map(str::to_string),
        };
        service.execute_rpc_for_peer(peer, &request).await
    }

    async fn wait_job_payload<F: Fn(&Value) -> bool>(
        service: &Arc<HostService>,
        job_id: &str,
        timeout: Duration,
        predicate: F,
    ) -> Value {
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            let response = job_rpc(
                service,
                None,
                "req-status-poll",
                "read_only",
                "job.status",
                json!({ "job_id": job_id }),
                None,
            )
            .await;
            assert!(response.ok, "status failed: {:?}", response.error_code);
            if predicate(&response.payload) {
                return response.payload;
            }
            assert!(
                tokio::time::Instant::now() < deadline,
                "timed out polling job status; last={}",
                response.payload
            );
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    }

    #[tokio::test]
    async fn job_rpc_preview_start_status_tail_and_failure() {
        let root = temp_dir("job-flow");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let script = "printf 'rpc-out-中文\\n'; printf 'rpc-err\\n' >&2";
        let args = json!({
            "argv": ["/bin/sh", "-c", script],
            "cwd": cwd,
        });
        let preview = job_rpc(&service, None, "req-preview", "dry_run", "job.preview", args.clone(), None).await;
        assert!(preview.ok, "{:?}", preview.error_code);
        assert_eq!(preview.payload["max_runtime_sec"], 1_800);
        assert_eq!(preview.payload["args_sha256"].as_str().unwrap().len(), 64);
        let token = preview.payload["preview_token"].as_str().unwrap().to_string();

        let start = job_rpc(
            &service,
            None,
            "req-start",
            "gated",
            "job.start",
            json!({
                "client_job_key": "rpc-flow-1",
                "argv": ["/bin/sh", "-c", script],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert!(start.ok, "{:?}", start.error_code);
        assert_eq!(start.payload["state"], "RUNNING");
        let job_id = start.payload["job_id"].as_str().unwrap().to_string();

        let status = wait_job_payload(&service, &job_id, Duration::from_secs(5), |payload| {
            payload["state"] == "SUCCEEDED"
        })
        .await;
        assert_eq!(status["exit_code"], 0);
        let mut offset = 0u64;
        let mut collected = String::new();
        for _ in 0..200 {
            let tail = job_rpc(
                &service,
                None,
                "req-tail",
                "read_only",
                "job.tail",
                json!({ "job_id": job_id, "offset": offset, "max_bytes": 7 }),
                None,
            )
            .await;
            assert!(tail.ok, "{:?}", tail.error_code);
            let chunk = tail.payload["chunk"].as_str().unwrap();
            assert!(!chunk.contains('\u{FFFD}'));
            collected.push_str(chunk);
            offset = tail.payload["next_offset"].as_u64().unwrap();
            if tail.payload["eof"] == true {
                break;
            }
        }
        assert!(collected.contains("rpc-out-中文"), "collected={collected:?}");
        assert!(collected.contains("rpc-err"), "collected={collected:?}");
        assert!(job_rpc(
            &service,
            None,
            "req-tail-eof",
            "read_only",
            "job.tail",
            json!({ "job_id": job_id, "offset": offset }),
            None
        )
        .await
        .payload["eof"]
            == true);

        let fail_script = "printf 'failed\\n'; exit 9";
        let fail_preview = job_rpc(
            &service,
            None,
            "req-preview-fail",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", fail_script], "cwd": cwd }),
            None,
        )
        .await;
        let fail_token = fail_preview.payload["preview_token"].as_str().unwrap().to_string();
        let fail_start = job_rpc(
            &service,
            None,
            "req-start-fail",
            "gated",
            "job.start",
            json!({
                "client_job_key": "rpc-flow-fail",
                "argv": ["/bin/sh", "-c", fail_script],
                "cwd": cwd,
            }),
            Some(&fail_token),
        )
        .await;
        assert!(fail_start.ok);
        let fail_job_id = fail_start.payload["job_id"].as_str().unwrap().to_string();
        let failed = wait_job_payload(&service, &fail_job_id, Duration::from_secs(5), |payload| {
            payload["state"] == "FAILED"
        })
        .await;
        assert_eq!(failed["exit_code"], 9);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_rpc_preview_mismatch_replay_and_peer_binding() {
        let root = temp_dir("job-mismatch");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let script = "sleep 30";
        let preview = job_rpc(
            &service,
            Some("peer-a"),
            "req-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", script], "cwd": cwd }),
            None,
        )
        .await;
        assert!(preview.ok);
        let token = preview.payload["preview_token"].as_str().unwrap().to_string();

        let tampered = job_rpc(
            &service,
            Some("peer-a"),
            "req-tampered",
            "gated",
            "job.start",
            json!({
                "client_job_key": "mismatch-1",
                "argv": ["/bin/sh", "-c", "sleep 31"],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert_eq!(tampered.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));

        let wrong_peer = job_rpc(
            &service,
            Some("peer-b"),
            "req-peer",
            "gated",
            "job.start",
            json!({
                "client_job_key": "mismatch-1",
                "argv": ["/bin/sh", "-c", script],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert_eq!(wrong_peer.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));

        let start_args = json!({
            "client_job_key": "mismatch-1",
            "argv": ["/bin/sh", "-c", script],
            "cwd": cwd,
        });
        let started = job_rpc(
            &service,
            Some("peer-a"),
            "req-start",
            "gated",
            "job.start",
            start_args.clone(),
            Some(&token),
        )
        .await;
        assert!(started.ok, "{:?}", started.error_code);
        let replay = job_rpc(
            &service,
            Some("peer-a"),
            "req-replay",
            "gated",
            "job.start",
            json!({
                "client_job_key": "mismatch-2",
                "argv": ["/bin/sh", "-c", script],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert_eq!(replay.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));
        let listed = job_rpc(&service, None, "req-list", "read_only", "job.list", json!({}), None).await;
        assert_eq!(listed.payload["jobs"].as_array().unwrap().len(), 1);

        let job_id = started.payload["job_id"].as_str().unwrap().to_string();
        let cancel = job_rpc(
            &service,
            None,
            "req-cancel",
            "dry_run",
            "job.cancel",
            json!({ "job_id": job_id }),
            None,
        )
        .await;
        assert_eq!(cancel.payload["state"], "CANCELED");
        assert_eq!(cancel.payload["already_terminal"], false);
        let cancel_again = job_rpc(
            &service,
            None,
            "req-cancel-again",
            "dry_run",
            "job.cancel",
            json!({ "job_id": job_id }),
            None,
        )
        .await;
        assert_eq!(cancel_again.payload["already_terminal"], true);

        let short_root = temp_dir("job-expire");
        let short_service = job_service(
            &short_root,
            JobConfig {
                allowed_roots: Some(vec![short_root.clone()]),
                preview_ttl_ms: 30,
                max_active_jobs: 4,
                ..JobConfig::default()
            },
        );
        let short_cwd = short_root.to_string_lossy().to_string();
        let expired = job_rpc(
            &short_service,
            None,
            "req-preview-exp",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "sleep 1"], "cwd": short_cwd }),
            None,
        )
        .await;
        let expired_token = expired.payload["preview_token"].as_str().unwrap().to_string();
        tokio::time::sleep(Duration::from_millis(70)).await;
        let expired_start = job_rpc(
            &short_service,
            None,
            "req-start-exp",
            "gated",
            "job.start",
            json!({
                "client_job_key": "expired-1",
                "argv": ["/bin/sh", "-c", "sleep 1"],
                "cwd": short_cwd,
            }),
            Some(&expired_token),
        )
        .await;
        assert_eq!(expired_start.error_code.as_deref(), Some(ERR_PREVIEW_MISMATCH));
        let _ = std::fs::remove_dir_all(&short_root);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_rpc_cwd_denied_limit_duplicate_and_not_found() {
        let root = temp_dir("job-limits");
        let service = job_service(
            &root,
            JobConfig {
                allowed_roots: Some(vec![root.clone()]),
                preview_ttl_ms: 120_000,
                max_active_jobs: 2,
                ..JobConfig::default()
            },
        );
        let cwd = root.to_string_lossy().to_string();
        let missing = root.join("missing-dir");
        let denied_missing = job_rpc(
            &service,
            None,
            "req-cwd-missing",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "true"], "cwd": missing.to_string_lossy() }),
            None,
        )
        .await;
        assert_eq!(denied_missing.error_code.as_deref(), Some(ERR_JOB_CWD_DENIED));
        let denied_outside = job_rpc(
            &service,
            None,
            "req-cwd-outside",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "true"], "cwd": "/" }),
            None,
        )
        .await;
        assert_eq!(denied_outside.error_code.as_deref(), Some(ERR_JOB_CWD_DENIED));

        let mut job_ids = Vec::new();
        for index in 0..2 {
            let preview = job_rpc(
                &service,
                None,
                &format!("req-prev-{index}"),
                "dry_run",
                "job.preview",
                json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
                None,
            )
            .await;
            let token = preview.payload["preview_token"].as_str().unwrap().to_string();
            let started = job_rpc(
                &service,
                None,
                &format!("req-start-{index}"),
                "gated",
                "job.start",
                json!({
                    "client_job_key": format!("limit-key-{index}"),
                    "argv": ["/bin/sh", "-c", "sleep 30"],
                    "cwd": cwd,
                }),
                Some(&token),
            )
            .await;
            assert!(started.ok, "{:?}", started.error_code);
            job_ids.push(started.payload["job_id"].as_str().unwrap().to_string());
        }
        let duplicate_preview = job_rpc(
            &service,
            None,
            "req-prev-dup",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
            None,
        )
        .await;
        let duplicate_token = duplicate_preview.payload["preview_token"].as_str().unwrap().to_string();
        let duplicate = job_rpc(
            &service,
            None,
            "req-dup",
            "gated",
            "job.start",
            json!({
                "client_job_key": "limit-key-0",
                "argv": ["/bin/sh", "-c", "sleep 30"],
                "cwd": cwd,
            }),
            Some(&duplicate_token),
        )
        .await;
        assert_eq!(duplicate.error_code.as_deref(), Some(ERR_JOB_DUPLICATE_CLIENT_KEY));

        let third_preview = job_rpc(
            &service,
            None,
            "req-prev-third",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
            None,
        )
        .await;
        let third_token = third_preview.payload["preview_token"].as_str().unwrap().to_string();
        let third = job_rpc(
            &service,
            None,
            "req-third",
            "gated",
            "job.start",
            json!({
                "client_job_key": "limit-key-3",
                "argv": ["/bin/sh", "-c", "sleep 30"],
                "cwd": cwd,
            }),
            Some(&third_token),
        )
        .await;
        assert_eq!(third.error_code.as_deref(), Some(ERR_JOB_LIMIT_EXCEEDED));

        let by_key = job_rpc(
            &service,
            None,
            "req-by-key",
            "read_only",
            "job.status",
            json!({ "client_job_key": "limit-key-0" }),
            None,
        )
        .await;
        assert_eq!(by_key.payload["job_id"], job_ids[0]);

        for job_id in &job_ids {
            let cancel = job_rpc(
                &service,
                None,
                "req-cleanup-cancel",
                "dry_run",
                "job.cancel",
                json!({ "job_id": job_id }),
                None,
            )
            .await;
            assert_eq!(cancel.payload["state"], "CANCELED");
        }
        let listed = job_rpc(
            &service,
            None,
            "req-list-one",
            "read_only",
            "job.list",
            json!({ "limit": 1 }),
            None,
        )
        .await;
        assert_eq!(listed.payload["jobs"].as_array().unwrap().len(), 1);

        let not_found_status = job_rpc(
            &service,
            None,
            "req-nf-status",
            "read_only",
            "job.status",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert_eq!(not_found_status.error_code.as_deref(), Some(ERR_JOB_NOT_FOUND));
        let not_found_tail = job_rpc(
            &service,
            None,
            "req-nf-tail",
            "read_only",
            "job.tail",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert_eq!(not_found_tail.error_code.as_deref(), Some(ERR_JOB_NOT_FOUND));
        let not_found_cancel = job_rpc(
            &service,
            None,
            "req-nf-cancel",
            "dry_run",
            "job.cancel",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert_eq!(not_found_cancel.error_code.as_deref(), Some(ERR_JOB_NOT_FOUND));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_rpc_estop_control_kills_active_jobs() {
        let root = temp_dir("job-estop");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let mut job_ids = Vec::new();
        for index in 0..2 {
            let preview = job_rpc(
                &service,
                None,
                "req-prev-estop",
                "dry_run",
                "job.preview",
                json!({ "argv": ["/bin/sh", "-c", "sleep 30"], "cwd": cwd }),
                None,
            )
            .await;
            let token = preview.payload["preview_token"].as_str().unwrap().to_string();
            let started = job_rpc(
                &service,
                None,
                "req-start-estop",
                "gated",
                "job.start",
                json!({
                    "client_job_key": format!("estop-key-{index}"),
                    "argv": ["/bin/sh", "-c", "sleep 30"],
                    "cwd": cwd,
                }),
                Some(&token),
            )
            .await;
            assert!(started.ok, "{:?}", started.error_code);
            job_ids.push(started.payload["job_id"].as_str().unwrap().to_string());
        }
        let estop = ControlRequest {
            kind: "ESTOP".to_string(),
            protocol_version: Some(PROTOCOL_VERSION),
            request_id: None,
        };
        let control = service.handle_control(&estop);
        assert_eq!(control.status, ERR_ESTOP_TRIGGERED);
        assert_eq!(control.cancelled_count, 2);
        for job_id in &job_ids {
            let status = job_rpc(
                &service,
                None,
                "req-estop-status",
                "read_only",
                "job.status",
                json!({ "job_id": job_id }),
                None,
            )
            .await;
            assert_eq!(status.payload["state"], "KILLED_BY_ESTOP");
        }
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn pair_response_carries_optional_host_label_and_error_omits_it() {
        let dir = temp_dir("pair-host-label");
        let host_id = "a".repeat(64);
        let service = HostService::new_with_job_config_and_label(
            dir.clone(),
            host_id.clone(),
            JobConfig::default(),
            Some(" 批次4A直连主机\n ".to_string()),
        );
        assert_eq!(service.host_label(), Some("批次4A直连主机"));
        let ticket = service
            .pairing()
            .open_ticket_with_host_label(
                &dir,
                &host_id,
                120,
                None,
                None,
                Some("批次4A直连主机".to_string()),
            )
            .unwrap();
        let bad = PairRequest {
            kind: "pair".to_string(),
            protocol_version: PROTOCOL_VERSION,
            pair_token: "wrong-token".to_string(),
            device_label: "sdk_gphone64_x86_64".to_string(),
            strongbox_pubkey_spki_b64: None,
        };
        let error = service.handle_pair(&"c".repeat(64), &bad);
        assert!(!error.ok);
        assert_eq!(error.host_label, None);
        let error_json = serde_json::to_value(&error).unwrap();
        assert!(error_json.get("host_label").is_none());

        let good = PairRequest {
            kind: "pair".to_string(),
            protocol_version: PROTOCOL_VERSION,
            pair_token: ticket.pair_token.clone(),
            device_label: "sdk_gphone64_x86_64".to_string(),
            strongbox_pubkey_spki_b64: None,
        };
        let response = service.handle_pair(&"b".repeat(64), &good);
        assert!(response.ok);
        assert_eq!(response.host_label.as_deref(), Some("批次4A直连主机"));
        let response_json = serde_json::to_value(&response).unwrap();
        assert_eq!(response_json["host_label"], "批次4A直连主机");
        let _ = std::fs::remove_dir_all(&dir);
    }

    fn argv(items: &[&str]) -> Vec<String> {
        items.iter().map(|item| (*item).to_string()).collect()
    }

    #[test]
    fn classify_argv_hard_deny_matrix() {
        let cases: Vec<Vec<&str>> = vec![
            vec!["sudo", "id"],
            vec!["/usr/bin/sudo", "id"],
            vec!["doas", "id"],
            vec!["su", "-c", "id"],
            vec!["pkexec", "id"],
            vec!["runas", "/user:admin", "cmd"],
            vec!["rm", "-rf", "/"],
            vec!["/bin/rm", "-fr", "/"],
            vec!["rm", "-r", "-f", "/etc"],
            vec!["rm", "--recursive", "--force", "/boot"],
            vec!["rm", "-rf", "/*"],
            vec!["rm", "-rf", "~"],
            vec!["rm", "-rf", "$HOME"],
            vec!["rm", "-rf", "/usr"],
            vec!["rm", "-rf", "/dev"],
            vec!["chmod", "777", "/"],
            vec!["chmod", "0777", "/etc"],
            vec!["chmod", "a+rwx", "/sys"],
            vec!["tee", "/etc/passwd"],
            vec!["cp", "payload", "/etc/passwd"],
            vec!["mv", "payload", "~/.ssh/authorized_keys"],
            vec!["sh", "-c", "echo key >> ~/.ssh/authorized_keys"],
            vec!["sh", "-c", "echo pwn > /etc/passwd"],
            vec!["sh", "-c", "sudo id"],
            vec!["sh", "-c", "rm -rf /"],
            vec!["cat", "identity.key"],
            vec!["cat", "/home/user/.abel/identity.key"],
            vec!["cat", "registry.lock.json"],
            vec!["dd", "if=/dev/zero", "of=/dev/null"],
            vec!["shutdown", "-h", "now"],
            vec!["reboot"],
            vec!["env", "sudo", "id"],
            vec!["env", "VAR=1", "sudo", "id"],
            vec!["command", "sudo", "id"],
            vec!["xargs", "sudo", "id"],
            vec!["/usr/bin/env", "-i", "rm", "-rf", "/"],
            vec!["timeout", "5", "sudo", "id"],
        ];
        for case in cases {
            let decision = classify_argv(&argv(&case));
            assert!(
                matches!(decision, ArgvDecision::HardDeny(_)),
                "expected HardDeny for {case:?}, got {decision:?}"
            );
        }
    }

    #[test]
    fn classify_argv_force_gated_matrix() {
        let cases: Vec<Vec<&str>> = vec![
            vec!["python3", "-c", "print(1)"],
            vec!["python", "-c", "print(1)"],
            vec!["node", "-e", "1+1"],
            vec!["perl", "-e", "print 1"],
            vec!["ruby", "-e", "puts 1"],
            vec!["php", "-r", "echo 1;"],
            vec!["sh", "-c", "echo hi"],
            vec!["bash", "-lc", "echo hi"],
            vec!["cmd", "/c", "dir"],
            vec!["powershell", "-Command", "Get-ChildItem"],
            vec!["zsh", "-c", "echo hi"],
            vec!["awk", "BEGIN{system(\"id\")}"],
            vec!["gawk", "BEGIN { system(\"id\") }"],
            vec!["sed", "-i", "s/a/b/", "file.txt"],
            vec!["echo", "hi", "|", "cat"],
            vec!["echo", "hi", "&&", "id"],
            vec!["echo", "hi", ";", "id"],
            vec!["echo", "hi", ">", "out.txt"],
            vec!["echo", "hi", ">>", "out.txt"],
            vec!["echo", "$(id)"],
            vec!["echo", "`id`"],
            vec!["curl", "https://example.invalid"],
            vec!["wget", "https://example.invalid"],
            vec!["ssh", "host"],
            vec!["scp", "a", "host:/tmp"],
            vec!["rsync", "a", "host:/tmp"],
            vec!["nc", "host", "80"],
            vec!["ncat", "host", "80"],
            vec!["git", "push", "origin", "main"],
            vec!["git", "-C", "repo", "push", "origin", "main"],
            vec!["docker", "ps"],
            vec!["systemctl", "status"],
            vec!["/usr/bin/python3", "-c", "print(1)"],
            vec!["env", "python3", "-c", "print(1)"],
        ];
        for case in cases {
            let decision = classify_argv(&argv(&case));
            assert!(
                matches!(decision, ArgvDecision::ForceGated(_)),
                "expected ForceGated for {case:?}, got {decision:?}"
            );
        }
    }

    #[test]
    fn classify_argv_allow_matrix() {
        let cases: Vec<Vec<&str>> = vec![
            vec!["git", "status"],
            vec!["git", "diff", "--stat"],
            vec!["ls", "-la"],
            vec!["grep", "-rnE", "foo", "src/"],
            vec!["cargo", "test", "--offline"],
            vec!["cargo", "build", "--release"],
            vec!["git", "log", "--oneline", "-5"],
        ];
        for case in cases {
            let decision = classify_argv(&argv(&case));
            assert!(
                matches!(decision, ArgvDecision::Allow),
                "expected Allow for {case:?}, got {decision:?}"
            );
        }
    }

    #[test]
    fn credential_mask_redacts_sensitive_assignments_and_preserves_normal_args() {
        let masked = credential_mask(
            "token=abc123 Authorization: Bearer xyz password=12345 sk-1234567890abcdef echo ok",
        );
        assert!(!masked.contains("abc123"));
        assert!(!masked.contains("xyz"));
        assert!(!masked.contains("12345"));
        assert!(!masked.contains("1234567890abcdef"));
        assert!(masked.contains("token=<redacted>"));
        assert!(masked.contains("Authorization: <redacted>"));
        assert!(masked.contains("password=<redacted>"));
        assert!(masked.contains("sk-<redacted>"));
        assert!(masked.ends_with("echo ok"));

        let normal = "echo tokenized monkey=banana task-12345678 sk-short 中文 参数";
        assert_eq!(credential_mask(normal), normal);

        let utf8 = credential_mask("Secret: 中文秘密值 echo 完成");
        assert!(utf8.contains("Secret: <redacted>"));
        assert!(utf8.contains("echo 完成"));
        assert!(!utf8.contains("中文秘密值"));
    }

    #[test]
    fn argv_deny_sample_is_bounded_on_utf8_boundary() {
        let long = "中文".repeat(40);
        let sample = argv_deny_sample(&argv(&["sudo", &long]));
        assert!(sample.len() <= MAX_ARGV_DENY_SAMPLE_BYTES);
        assert!(sample.starts_with("sudo 中文"));
        assert!(std::str::from_utf8(sample.as_bytes()).is_ok());
    }

    #[tokio::test]
    async fn host_doctor_sample_masks_credentials_and_respects_utf8_byte_bound() {
        let root = temp_dir("argv-masked-doctor");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();
        let long_chinese = "中文参数".repeat(20);

        let denied = job_rpc(
            &service,
            None,
            "req-argv-masked-doctor",
            "read_only",
            "job.preview",
            json!({
                "argv": [
                    "sudo",
                    "sk-1234567890abcdef",
                    "token=mysecret123",
                    "Authorization: Bearer supersecret123",
                    long_chinese,
                ],
                "cwd": cwd,
            }),
            None,
        )
        .await;
        assert_eq!(denied.error_code.as_deref(), Some(ERR_ARGV_DENIED));
        assert_eq!(service.argv_deny_hits(), 1);

        let doctor = job_rpc(
            &service,
            None,
            "req-argv-masked-doctor-read",
            "read_only",
            "host.doctor",
            json!({}),
            None,
        )
        .await;
        assert!(doctor.ok, "{:?}", doctor.error_code);
        let sample = doctor.payload["last_argv_deny_sample"]
            .as_str()
            .expect("doctor exposes deny sample");
        assert!(!sample.contains("supersecret123"));
        assert!(!sample.contains("mysecret123"));
        assert!(!sample.contains("1234567890abcdef"));
        assert!(sample.contains("<redacted>"));
        assert!(sample.len() <= MAX_ARGV_DENY_SAMPLE_BYTES);
        assert!(std::str::from_utf8(sample.as_bytes()).is_ok());
        assert_eq!(sample, masked_argv_deny_sample(&argv(&[
            "sudo",
            "sk-1234567890abcdef",
            "token=mysecret123",
            "Authorization: Bearer supersecret123",
            &long_chinese,
        ])));

        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_argv_policy_enforces_preview_and_start_with_diagnostics() {
        let root = temp_dir("argv-policy");
        let service = job_service_with_root(&root);
        let cwd = root.to_string_lossy().to_string();

        let hard_preview = job_rpc(
            &service,
            None,
            "req-argv-hard-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": ["sudo", "id"], "cwd": cwd }),
            None,
        )
        .await;
        assert_eq!(hard_preview.error_code.as_deref(), Some(ERR_ARGV_DENIED));
        assert!(hard_preview.payload.get("preview_token").is_none());

        let hard_start = job_rpc(
            &service,
            None,
            "req-argv-hard-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "argv-hard-key",
                "argv": ["/bin/sh", "-c", "echo pwn > /etc/passwd"],
                "cwd": cwd,
            }),
            Some("arbitrary-token"),
        )
        .await;
        assert_eq!(hard_start.error_code.as_deref(), Some(ERR_ARGV_DENIED));
        assert_eq!(service.argv_deny_hits(), 2);
        let sample = service.last_argv_deny_sample().expect("deny sample");
        assert!(!sample.is_empty());
        assert!(sample.len() <= 64, "sample bytes too long: {}", sample.len());
        assert!(sample.chars().count() <= 64);

        let doctor = job_rpc(
            &service,
            None,
            "req-argv-doctor",
            "read_only",
            "host.doctor",
            json!({}),
            None,
        )
        .await;
        assert!(doctor.ok, "{:?}", doctor.error_code);
        assert_eq!(doctor.payload["argv_deny_hits"].as_u64(), Some(2));
        assert_eq!(
            doctor.payload["last_argv_deny_sample"].as_str(),
            Some(sample.as_str())
        );

        let masked_start = job_rpc(
            &service,
            None,
            "req-argv-masked-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "argv-py-key",
                "argv": ["python3", "-c", "print(1)"],
                "cwd": cwd,
            }),
            None,
        )
        .await;
        assert_eq!(
            masked_start.error_code.as_deref(),
            Some(ERR_PREVIEW_TOKEN_REQUIRED)
        );

        let preview = job_rpc(
            &service,
            None,
            "req-argv-py-preview",
            "read_only",
            "job.preview",
            json!({ "argv": ["python3", "-c", "print(1)"], "cwd": cwd }),
            None,
        )
        .await;
        assert!(preview.ok, "{:?}", preview.error_code);
        let token = preview.payload["preview_token"]
            .as_str()
            .expect("preview token issued")
            .to_string();
        assert!(!token.is_empty());

        let started = job_rpc(
            &service,
            None,
            "req-argv-py-start",
            "read_only",
            "job.start",
            json!({
                "client_job_key": "argv-py-key",
                "argv": ["python3", "-c", "print(1)"],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert!(started.ok, "{:?}", started.error_code);
        let job_id = started.payload["job_id"]
            .as_str()
            .expect("job_id present")
            .to_string();
        let status = wait_job_payload(&service, &job_id, Duration::from_secs(5), |payload| {
            payload["state"] == "SUCCEEDED"
        })
        .await;
        assert_eq!(status["exit_code"], 0);
        assert_eq!(service.argv_deny_hits(), 2);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn host_manifest_is_read_only_and_does_not_consume_preview_token() {
        let root = temp_dir("manifest-rpc");
        let service = job_service_with_root(&root);
        let manifest = job_rpc(
            &service,
            None,
            "req-manifest",
            "read_only",
            "host.manifest",
            json!({}),
            None,
        )
        .await;
        assert!(manifest.ok, "{:?}", manifest.error_code);
        let payload = &manifest.payload;
        assert_eq!(payload["schema_version"], 1);
        assert_eq!(payload["hostd_version"], crate::version());
        assert!(payload["tools"].as_object().map(|map| map.len() >= 10).unwrap_or(false));
        assert!(payload["rpcs"].as_array().map(|items| !items.is_empty()).unwrap_or(false));
        assert_eq!(payload["security_invariants"]["two_tier_argv_policy"], true);
        assert_eq!(payload["security_invariants"]["fail_closed_approval"], true);
        assert_eq!(payload["security_invariants"]["hard_clamps_enforced"], true);
        assert_eq!(payload["soft_params"]["max_active_jobs"]["effective"], 4);
        assert_eq!(payload["soft_params"]["max_active_jobs"]["clamped"], false);
        assert!(payload["resolved_paths"]["state_dir"].as_str().is_some());
        assert_eq!(payload["resolved_paths"]["bind_addr"], "127.0.0.1:0");

        let cwd = root.to_string_lossy().to_string();
        let preview = job_rpc(
            &service,
            None,
            "req-manifest-preview",
            "dry_run",
            "job.preview",
            json!({ "argv": ["/bin/echo", "ok"], "cwd": cwd }),
            None,
        )
        .await;
        assert!(preview.ok, "{:?}", preview.error_code);
        let token = preview.payload["preview_token"].as_str().unwrap().to_string();
        let manifest_again = job_rpc(
            &service,
            None,
            "req-manifest-2",
            "read_only",
            "host.manifest",
            json!({}),
            None,
        )
        .await;
        assert!(manifest_again.ok, "{:?}", manifest_again.error_code);
        let started = job_rpc(
            &service,
            None,
            "req-manifest-start",
            "gated",
            "job.start",
            json!({
                "client_job_key": "manifest-key",
                "argv": ["/bin/echo", "ok"],
                "cwd": cwd,
            }),
            Some(&token),
        )
        .await;
        assert!(started.ok, "{:?}", started.error_code);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn job_subscribe_manifest_registration_and_direct_call_error() {
        let root = temp_dir("job-subscribe");
        let service = job_service_with_root(&root);
        let manifest = job_rpc(
            &service,
            None,
            "req-manifest-sub",
            "read_only",
            "host.manifest",
            json!({}),
            None,
        )
        .await;
        assert!(manifest.ok, "{:?}", manifest.error_code);
        let rpcs = manifest.payload["rpcs"].as_array().expect("rpcs array");
        let entry = rpcs
            .iter()
            .find(|entry| entry["tool_id"] == "job.subscribe")
            .unwrap_or_else(|| panic!("job.subscribe missing from manifest: {rpcs:?}"));
        assert_eq!(entry["effect_tier"], "read_only");

        let direct = job_rpc(
            &service,
            None,
            "req-subscribe-direct",
            "read_only",
            "job.subscribe",
            json!({ "job_id": "job-missing" }),
            None,
        )
        .await;
        assert!(!direct.ok);
        assert_eq!(direct.error_code.as_deref(), Some(ERR_INVALID_REQUEST));
        assert!(direct
            .message
            .as_deref()
            .map(|message| message.contains("stream"))
            .unwrap_or(false));

        let params = parse_job_subscribe_args(&json!({ "job_id": "job-1" })).unwrap();
        assert_eq!(params.job_id, "job-1");
        assert_eq!(params.offset, 0);
        assert_eq!(params.max_bytes, JOB_SUBSCRIBE_DEFAULT_MAX_BYTES);
        assert_eq!(params.batch_ms, JOB_SUBSCRIBE_DEFAULT_BATCH_MS);
        let clamped = parse_job_subscribe_args(&json!({
            "job_id": "job-1",
            "offset": 7,
            "max_bytes": 999_999,
            "batch_ms": 1,
        }))
        .unwrap();
        assert_eq!(clamped.offset, 7);
        assert_eq!(clamped.max_bytes, JOB_SUBSCRIBE_MAX_MAX_BYTES);
        assert_eq!(clamped.batch_ms, JOB_SUBSCRIBE_MIN_BATCH_MS);
        let missing = parse_job_subscribe_args(&json!({})).unwrap_err();
        assert_eq!(missing.code(), ERR_INVALID_REQUEST);
        let _ = std::fs::remove_dir_all(&root);
    }

