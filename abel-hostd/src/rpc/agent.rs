//! agent.* RPC handlers and response helpers.
use super::*;

impl HostService {
    #[cfg(feature = "agent-sandbox")]
    pub(super) fn execute_agent_run(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let Some(runner) = self.agent_runner() else {
            return agent_unavailable_response(request_id);
        };
        let input: AgentRunRequest = match serde_json::from_value(request.args.clone()) {
            Ok(input) => input,
            Err(_) => {
                return RpcResponse::error(
                    request_id,
                    "ERROR",
                    ERR_AGENT_INVALID,
                    "invalid agent.run args: expected backend, prompt and optional workspace_dir, timeout_secs, token_budget_limit, run_id",
                )
            }
        };
        match runner.start(input) {
            Ok(snapshot) => serialize_agent_snapshot(request_id, snapshot),
            Err(error) => agent_error_response(request_id, &error),
        }
    }

    #[cfg(feature = "agent-sandbox")]
    pub(super) fn execute_agent_status(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let Some(runner) = self.agent_runner() else {
            return agent_unavailable_response(request_id);
        };
        let run_id = match parse_required_string(&request.args, "run_id") {
            Ok(value) => value,
            Err(error) => return job_error_response(request_id, &error),
        };
        match runner.status(&run_id) {
            Ok(snapshot) => serialize_agent_snapshot(request_id, snapshot),
            Err(error) => agent_error_response(request_id, &error),
        }
    }

    #[cfg(feature = "agent-sandbox")]
    pub(super) fn execute_agent_list(&self, request_id: &str) -> RpcResponse {
        let Some(runner) = self.agent_runner() else {
            return agent_unavailable_response(request_id);
        };
        let mut runs = runner.list();
        for run in runs.iter_mut().filter(|run| run.backend == "abel") {
            run.diff_preview = None;
            run.events.drain(..run.events.len().saturating_sub(4));
            for event in &mut run.events {
                if let crate::adapter::AdapterEvent::ToolCallResult { result, .. } = event {
                    if let Some(fields) = result.as_object_mut() {
                        fields.remove("output");
                    }
                }
            }
        }
        match serde_json::to_value(runs) {
            Ok(payload) => RpcResponse::ok(request_id, json!({ "runs": payload })),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_AGENT_INTERNAL,
                "failed to serialize agent.list result",
            ),
        }
    }

    #[cfg(feature = "agent-sandbox")]
    pub(super) fn execute_agent_cancel(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let Some(runner) = self.agent_runner() else {
            return agent_unavailable_response(request_id);
        };
        let run_id = match parse_required_string(&request.args, "run_id") {
            Ok(value) => value,
            Err(error) => return job_error_response(request_id, &error),
        };
        match runner.cancel(&run_id) {
            Ok(snapshot) => serialize_agent_snapshot(request_id, snapshot),
            Err(error) => agent_error_response(request_id, &error),
        }
    }
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn agent_unavailable_response(request_id: &str) -> RpcResponse {
    RpcResponse::error(
        request_id,
        "ERROR",
        ERR_AGENT_UNAVAILABLE,
        "agent runner is not mounted on this host",
    )
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn agent_error_response(request_id: &str, error: &AgentRunnerError) -> RpcResponse {
    RpcResponse::error(request_id, "ERROR", error.code(), &error.message())
}

#[cfg(feature = "agent-sandbox")]
pub(super) fn serialize_agent_snapshot(
    request_id: &str,
    snapshot: crate::agent_runner::AgentRunSnapshot,
) -> RpcResponse {
    match serde_json::to_value(snapshot) {
        Ok(payload) => RpcResponse::ok(request_id, payload),
        Err(_) => RpcResponse::error(
            request_id,
            "ERROR",
            ERR_AGENT_INTERNAL,
            "failed to serialize agent run snapshot",
        ),
    }
}

