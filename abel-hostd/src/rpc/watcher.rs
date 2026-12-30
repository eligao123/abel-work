//! watcher.* RPC handlers and response helpers.
use super::*;

impl HostService {
    /// Defense-in-depth authorization guard for watcher mutations.
    ///
    /// `watcher.{upsert,delete,run_now}` are paired-peer mutations. They
    /// authorize via the authenticated peer identity instead of a dummy
    /// preview_token; older clients that still send a preview_token remain
    /// accepted, while unpaired/unauthorized callers fail closed.
    pub(super) fn authorize_watcher_mutation(
        &self,
        peer: Option<&str>,
        request_id: &str,
        tool_id: &str,
    ) -> Result<(), RpcResponse> {
        let Some(peer_id) = peer.map(str::trim).filter(|value| !value.is_empty()) else {
            return Err(RpcResponse::error(
                request_id,
                "ERROR",
                ERR_PEER_UNAUTHORIZED,
                format!("paired-peer authorization is required for {tool_id}").as_str(),
            ));
        };
        if !self.is_authorized(peer_id) {
            return Err(RpcResponse::error(
                request_id,
                "ERROR",
                ERR_PEER_UNAUTHORIZED,
                format!("peer is not authorized or has been revoked for {tool_id}").as_str(),
            ));
        }
        Ok(())
    }

    pub(super) fn execute_watcher_list(&self, request_id: &str) -> RpcResponse {
        let Some(scheduler) = self.watcher_scheduler() else {
            return watcher_unavailable_response(request_id);
        };
        RpcResponse::ok(
            request_id,
            json!({
                "watchers": scheduler.list(),
                "estop_triggered": scheduler.is_estop_triggered(),
            }),
        )
    }

    pub(super) fn execute_watcher_alerts(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let Some(scheduler) = self.watcher_scheduler() else {
            return watcher_unavailable_response(request_id);
        };
        let since_seq = match parse_optional_u64(&request.args, "since_seq") {
            Ok(value) => value.unwrap_or(0),
            Err(error) => return job_error_response(request_id, &error),
        };
        let limit = match parse_optional_usize(&request.args, "limit") {
            Ok(value) => value.unwrap_or(50),
            Err(error) => return job_error_response(request_id, &error),
        };
        RpcResponse::ok(
            request_id,
            json!({
                "alerts": scheduler.alerts(since_seq, limit),
                "latest_seq": scheduler.latest_alert_seq(),
                "estop_triggered": scheduler.is_estop_triggered(),
            }),
        )
    }

    pub(super) fn execute_watcher_upsert(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        if let Err(response) = self.authorize_watcher_mutation(peer, request_id, "watcher.upsert") {
            return response;
        }
        let Some(scheduler) = self.watcher_scheduler() else {
            return watcher_unavailable_response(request_id);
        };
        let input: WatcherInput = match serde_json::from_value(request.args.clone()) {
            Ok(input) => input,
            Err(_) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_WATCHER_INVALID,
                    "invalid watcher.upsert args: expected watcher_id, title, argv, cwd and optional interval_secs, timeout_secs, enabled, notify_on_change_only",
                )
            }
        };
        match scheduler.upsert(input) {
            Ok(watcher) => RpcResponse::ok(request_id, json!({ "watcher": watcher })),
            Err(error) => watcher_error_response(request_id, &error),
        }
    }

    pub(super) fn execute_watcher_delete(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        if let Err(response) = self.authorize_watcher_mutation(peer, request_id, "watcher.delete") {
            return response;
        }
        let Some(scheduler) = self.watcher_scheduler() else {
            return watcher_unavailable_response(request_id);
        };
        let watcher_id = match parse_required_string(&request.args, "watcher_id") {
            Ok(value) => value,
            Err(error) => return job_error_response(request_id, &error),
        };
        match scheduler.delete(&watcher_id) {
            Ok(()) => RpcResponse::ok(
                request_id,
                json!({ "watcher_id": watcher_id.trim(), "deleted": true }),
            ),
            Err(error) => watcher_error_response(request_id, &error),
        }
    }

    pub(super) async fn execute_watcher_run_now(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        if let Err(response) = self.authorize_watcher_mutation(peer, request_id, "watcher.run_now") {
            return response;
        }
        let Some(scheduler) = self.watcher_scheduler() else {
            return watcher_unavailable_response(request_id);
        };
        let watcher_id = match parse_required_string(&request.args, "watcher_id") {
            Ok(value) => value,
            Err(error) => return job_error_response(request_id, &error),
        };
        match scheduler.run_now(&watcher_id).await {
            Ok(outcome) => match serde_json::to_value(outcome) {
                Ok(payload) => RpcResponse::ok(request_id, payload),
                Err(_) => RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_WATCHER_INTERNAL,
                    "failed to serialize watcher.run_now result",
                ),
            },
            Err(error) => watcher_error_response(request_id, &error),
        }
    }
}

pub(super) fn watcher_unavailable_response(request_id: &str) -> RpcResponse {
    RpcResponse::error(
        request_id,
        "ERROR",
        ERR_WATCHER_UNAVAILABLE,
        "watcher scheduler is not mounted on this host",
    )
}

pub(super) fn watcher_error_response(request_id: &str, error: &WatcherError) -> RpcResponse {
    RpcResponse::error(request_id, "ERROR", error.code(), &error.message())
}

