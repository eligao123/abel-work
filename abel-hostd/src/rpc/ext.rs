//! Extension RPC execution and preview/gated/invoke helpers.
use super::*;

pub(super) fn execute_ext_result(
    request_id: &str,
    result: Result<Value, ExtError>,
) -> RpcResponse {
    match result {
        Ok(payload) => RpcResponse::ok(request_id, payload),
        Err(error) => ext_error_response(request_id, &error),
    }
}
pub(super) fn ext_error_response(request_id: &str, error: &ExtError) -> RpcResponse {
    let code = match error {
        ExtError::NotFound(_) => ERR_EXT_NOT_FOUND,
        ExtError::Invalid(_) => ERR_EXT_INVALID,
        ExtError::IntegrityFailed(_) => ERR_EXT_INTEGRITY_FAILED,
        ExtError::ExecFailed(_) => ERR_EXT_EXEC_FAILED,
        ExtError::PreviewRequired(_) => ERR_PREVIEW_TOKEN_REQUIRED,
        ExtError::PreviewMismatch(_) => ERR_PREVIEW_MISMATCH,
    };
    RpcResponse::error(request_id, "ERROR", code, error.message())
}

impl HostService {
    pub(super) fn execute_ext_preview(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        execute_ext_result(request_id, self.ext.issue_preview(peer, &request.args))
    }

    pub(super) fn execute_ext_gated<F>(
        &self,
        request_id: &str,
        peer: Option<&str>,
        action: &str,
        request: &RpcRequest,
        handler: F,
    ) -> RpcResponse
    where
        F: FnOnce(&Value) -> Result<Value, ExtError>,
    {
        let token = request.preview_token.as_deref().map(str::trim).unwrap_or("");
        if token.is_empty() {
            return ext_error_response(
                request_id,
                &ExtError::PreviewRequired(
                    "gated extension requests require a non-empty preview_token".to_string(),
                ),
            );
        }
        if let Err(error) = self
            .ext
            .authorize_preview(peer, action, &request.args, Some(token))
        {
            return ext_error_response(request_id, &error);
        }
        execute_ext_result(request_id, handler(&request.args))
    }

    pub(super) async fn execute_ext_invoke(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let ext_id = match parse_ext_id_arg(&request.args) {
            Ok(ext_id) => ext_id,
            Err(error) => return ext_error_response(request_id, &error),
        };
        let (expected_active_version, effect_tier) = match self.ext.active_snapshot(&ext_id) {
            Ok(snapshot) => snapshot,
            Err(error) => return ext_error_response(request_id, &error),
        };
        if effect_tier == ExtEffectTier::Gated {
            let token = request.preview_token.as_deref().map(str::trim).unwrap_or("");
            if token.is_empty() {
                return ext_error_response(
                    request_id,
                    &ExtError::PreviewRequired(
                        "gated extension requests require a non-empty preview_token".to_string(),
                    ),
                );
            }
            if let Err(error) = self
                .ext
                .authorize_preview(peer, "ext.invoke", &request.args, Some(token))
            {
                return ext_error_response(request_id, &error);
            }
        }
        let manager = self.ext.clone();
        let args = request.args.clone();
        match tokio::task::spawn_blocking(move || {
            manager.invoke_with_expected(&args, &expected_active_version, effect_tier)
        })
        .await
        {
            Ok(Ok(payload)) => RpcResponse::ok(request_id, payload),
            Ok(Err(error)) => ext_error_response(request_id, &error),
            Err(_) => RpcResponse::error(
                request_id,
                "ERROR",
                ERR_EXT_EXEC_FAILED,
                "extension execution task failed",
            ),
        }
    }
}

