//! MCP RPC execution helpers.
use super::*;

pub(super) fn execute_mcp_result(request_id: &str, result: Result<Value, McpError>) -> RpcResponse {
    match result {
        Ok(payload) => RpcResponse::ok(request_id, payload),
        Err(error) => RpcResponse::error(request_id, "ERROR", error.code(), error.message()),
    }
}

impl HostService {
    pub(super) async fn execute_mcp_list_tools(
        &self,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let Some(server_id) = request
            .args
            .get("server_id")
            .and_then(Value::as_str)
            .map(str::to_string)
        else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.list_tools requires args.server_id as a string",
            );
        };
        let manager = self.mcp.clone();
        match tokio::task::spawn_blocking(move || manager.list_tools(&server_id)).await {
            Ok(result) => execute_mcp_result(request_id, result),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_EXEC_FAILED,
                "MCP tool listing task failed",
            ),
        }
    }

    pub(super) async fn execute_mcp_call_tool(
        &self,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let Some(server_id) = request
            .args
            .get("server_id")
            .and_then(Value::as_str)
            .map(str::to_string)
        else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.call_tool requires args.server_id as a string",
            );
        };
        let Some(tool_name) = request
            .args
            .get("tool_name")
            .and_then(Value::as_str)
            .map(str::to_string)
        else {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.call_tool requires args.tool_name as a string",
            );
        };
        let arguments = request
            .args
            .get("arguments")
            .cloned()
            .unwrap_or_else(|| json!({}));
        if !arguments.is_object() {
            return RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_INVALID_REQUEST,
                "mcp.call_tool requires args.arguments to be a JSON object",
            );
        }
        let manager = self.mcp.clone();
        match tokio::task::spawn_blocking(move || {
            manager.call_tool(&server_id, &tool_name, &arguments)
        })
        .await
        {
            Ok(result) => execute_mcp_result(request_id, result),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                crate::mcp::ERR_MCP_EXEC_FAILED,
                "MCP call task failed",
            ),
        }
    }
}

