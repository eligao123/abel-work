//! job.* RPC handlers and subscribe parameter parsing.
use super::*;

impl HostService {
    pub(super) fn execute_job_preview(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let argv = parse_argv_arg(&request.args)?;
            let cwd = parse_required_string(&request.args, "cwd")?;
            let max_runtime_sec = parse_optional_u64(&request.args, "max_runtime_sec")?;
            let label = parse_optional_string(&request.args, "label")?;
            let preview = self
                .jobs
                .preview(peer, &argv, &cwd, max_runtime_sec, label.as_deref())?;
            serde_json::to_value(preview).map_err(|_| {
                JobError::Internal("failed to serialize job.preview result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    pub(super) fn execute_job_start(
        &self,
        peer: Option<&str>,
        request: &RpcRequest,
        request_id: &str,
    ) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let client_job_key = parse_required_string(&request.args, "client_job_key")?;
            let argv = parse_argv_arg(&request.args)?;
            let cwd = parse_required_string(&request.args, "cwd")?;
            let max_runtime_sec = parse_optional_u64(&request.args, "max_runtime_sec")?;
            let label = parse_optional_string(&request.args, "label")?;
            let preview_token = request.preview_token.as_deref().unwrap_or("");
            let started = self.jobs.start(
                peer,
                preview_token,
                &client_job_key,
                &argv,
                &cwd,
                max_runtime_sec,
                label.as_deref(),
            )?;
            serde_json::to_value(started).map_err(|_| {
                JobError::Internal("failed to serialize job.start result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    pub(super) fn execute_job_status(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let job_id = parse_optional_string(&request.args, "job_id")?;
            let client_job_key = parse_optional_string(&request.args, "client_job_key")?;
            let status = self.jobs.status(
                job_id.as_deref().filter(|value| !value.trim().is_empty()),
                client_job_key
                    .as_deref()
                    .filter(|value| !value.trim().is_empty()),
            )?;
            serde_json::to_value(status).map_err(|_| {
                JobError::Internal("failed to serialize job.status result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    pub(super) fn execute_job_tail(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let job_id = parse_required_string(&request.args, "job_id")?;
            let offset = parse_optional_u64(&request.args, "offset")?;
            let max_bytes = parse_optional_usize(&request.args, "max_bytes")?;
            let tail = self.jobs.tail(&job_id, offset, max_bytes)?;
            serde_json::to_value(tail).map_err(|_| {
                JobError::Internal("failed to serialize job.tail result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    pub(super) fn execute_job_cancel(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let job_id = parse_required_string(&request.args, "job_id")?;
            let reason = parse_optional_string(&request.args, "reason")?;
            let cancelled = self.jobs.cancel(&job_id, reason.as_deref())?;
            serde_json::to_value(cancelled).map_err(|_| {
                JobError::Internal("failed to serialize job.cancel result".to_string())
            })
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }

    pub(super) fn execute_job_list(&self, request: &RpcRequest, request_id: &str) -> RpcResponse {
        let outcome = (|| -> Result<Value, JobError> {
            let limit = parse_optional_usize(&request.args, "limit")?;
            let listed = self.jobs.list(limit)?;
            serde_json::to_value(listed)
                .map_err(|_| JobError::Internal("failed to serialize job.list result".to_string()))
        })();
        match outcome {
            Ok(payload) => RpcResponse::ok(request_id, payload),
            Err(error) => job_error_response(request_id, &error),
        }
    }
}

pub(crate) const JOB_SUBSCRIBE_DEFAULT_MAX_BYTES: usize = 16_384;
pub(crate) const JOB_SUBSCRIBE_MIN_MAX_BYTES: usize = 1;
pub(crate) const JOB_SUBSCRIBE_MAX_MAX_BYTES: usize = 32_768;
pub(crate) const JOB_SUBSCRIBE_DEFAULT_BATCH_MS: u64 = 100;
pub(crate) const JOB_SUBSCRIBE_MIN_BATCH_MS: u64 = 20;
pub(crate) const JOB_SUBSCRIBE_MAX_BATCH_MS: u64 = 500;

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct JobSubscribeParams {
    pub job_id: String,
    pub offset: u64,
    pub max_bytes: usize,
    pub batch_ms: u64,
}

/// Parses `job.subscribe` args for the streaming transport entry. Mirrors the
/// existing `job.tail` argument conventions and clamps soft bounds.
pub(crate) fn parse_job_subscribe_args(
    args: &Value,
) -> Result<JobSubscribeParams, JobError> {
    let job_id = parse_required_string(args, "job_id")?;
    let offset = parse_optional_u64(args, "offset")?.unwrap_or(0);
    let max_bytes = parse_optional_usize(args, "max_bytes")?
        .unwrap_or(JOB_SUBSCRIBE_DEFAULT_MAX_BYTES)
        .clamp(JOB_SUBSCRIBE_MIN_MAX_BYTES, JOB_SUBSCRIBE_MAX_MAX_BYTES);
    let batch_ms = parse_optional_u64(args, "batch_ms")?
        .unwrap_or(JOB_SUBSCRIBE_DEFAULT_BATCH_MS)
        .clamp(JOB_SUBSCRIBE_MIN_BATCH_MS, JOB_SUBSCRIBE_MAX_BATCH_MS);
    Ok(JobSubscribeParams {
        job_id,
        offset,
        max_bytes,
        batch_ms,
    })
}
