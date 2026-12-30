//! Thin JNI bridge for the batched offline Embedding runtime.
//!
//! This crate intentionally does not link against ONNX Runtime. The C shim in
//! `csrc/ort_embed_shim.c` resolves `OrtGetApiBase` at runtime from the
//! `libonnxruntime.so` already packaged by `sherpa-onnx-2.0.3.aar`, while this
//! crate only exposes four JNI entry points.

use jni::objects::{JFloatArray, JLongArray, JObject, JString};
use jni::sys::{jint, jlong, jsize};
use jni::JNIEnv;
use std::collections::BTreeMap;
use std::ffi::{c_char, c_int, c_void, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use std::sync::{Mutex, MutexGuard, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

const ORT_SHIM_OK: c_int = 0;
const ORT_SHIM_ERR_INVALID_ARG: c_int = 1;
const ORT_SHIM_ERR_BUFFER_TOO_SMALL: c_int = 2;

pub const MAX_SEQ_LEN: usize = 512;
pub const MAX_HIDDEN_DIM: usize = 8192;
pub const MAX_INTRA_THREADS: i32 = 4;
pub const DEFAULT_INTRA_THREADS: i32 = 2;
pub const INITIAL_OUTPUT_CAPACITY: usize = 4096;
const ERROR_BUFFER_LEN: usize = 1024;
const VERSION_BUFFER_LEN: usize = 64;
const POOLING_CLS: i32 = 0;
const POOLING_MEAN: i32 = 1;

extern "C" {
    fn ort_embed_probe_runtime(
        ver_buf: *mut c_char,
        ver_cap: usize,
        err_buf: *mut c_char,
        err_cap: usize,
    ) -> c_int;

    fn ort_embed_create_session(
        model_path: *const c_char,
        intra_threads: c_int,
        err_buf: *mut c_char,
        err_cap: usize,
    ) -> *mut c_void;

    fn ort_embed_run(
        handle: *mut c_void,
        input_ids: *const i64,
        attention_mask: *const i64,
        token_type_ids: *const i64,
        seq_len: usize,
        pooling_mode: c_int,
        out_vec: *mut f32,
        out_cap: usize,
        out_dim: *mut usize,
        err_buf: *mut c_char,
        err_cap: usize,
    ) -> c_int;

    fn ort_embed_destroy_session(handle: *mut c_void);
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EmbedArgError {
    InvalidHandle,
    InvalidArgument(String),
}

impl EmbedArgError {
    pub fn is_invalid_handle(&self) -> bool {
        matches!(self, EmbedArgError::InvalidHandle)
    }
}

pub fn validate_embed_args(
    handle: i64,
    input_ids: &[i64],
    attention_mask: &[i64],
    token_type_ids: Option<&[i64]>,
    pooling_mode: i32,
) -> Result<(), EmbedArgError> {
    if handle <= 0 {
        return Err(EmbedArgError::InvalidHandle);
    }
    if input_ids.is_empty() {
        return Err(EmbedArgError::InvalidArgument(
            "input_ids must not be empty".to_string(),
        ));
    }
    if input_ids.len() > MAX_SEQ_LEN {
        return Err(EmbedArgError::InvalidArgument(format!(
            "sequence length {} exceeds maximum {}",
            input_ids.len(),
            MAX_SEQ_LEN
        )));
    }
    if attention_mask.len() != input_ids.len() {
        return Err(EmbedArgError::InvalidArgument(format!(
            "attention_mask length {} does not match input_ids length {}",
            attention_mask.len(),
            input_ids.len()
        )));
    }
    if let Some(token_types) = token_type_ids {
        if token_types.len() != input_ids.len() {
            return Err(EmbedArgError::InvalidArgument(format!(
                "token_type_ids length {} does not match input_ids length {}",
                token_types.len(),
                input_ids.len()
            )));
        }
    }
    if pooling_mode != POOLING_CLS && pooling_mode != POOLING_MEAN {
        return Err(EmbedArgError::InvalidArgument(format!(
            "pooling_mode must be 0 (CLS) or 1 (MEAN), got {}",
            pooling_mode
        )));
    }
    Ok(())
}

pub fn clamp_intra_threads(intra_threads: i32) -> i32 {
    if intra_threads <= 0 {
        DEFAULT_INTRA_THREADS
    } else if intra_threads > MAX_INTRA_THREADS {
        MAX_INTRA_THREADS
    } else {
        intra_threads
    }
}

pub fn normalize_l2_in_place(values: &mut [f32]) -> Result<(), String> {
    if values.is_empty() {
        return Err("embedding vector is empty".to_string());
    }
    let mut sum_squares = 0.0_f64;
    for &value in values.iter() {
        if !value.is_finite() {
            return Err("embedding vector contains NaN or Inf".to_string());
        }
        let widened = value as f64;
        sum_squares += widened * widened;
    }
    if !sum_squares.is_finite() {
        return Err("embedding vector norm is non-finite".to_string());
    }
    let norm = sum_squares.sqrt();
    if !(norm > 0.0) || !norm.is_finite() {
        return Err("embedding vector has zero norm".to_string());
    }
    let scale = 1.0_f64 / norm;
    for value in values.iter_mut() {
        let scaled = (*value as f64) * scale;
        if !scaled.is_finite() {
            return Err("normalized embedding value is non-finite".to_string());
        }
        *value = scaled as f32;
    }
    for &value in values.iter() {
        if !value.is_finite() {
            return Err("normalized embedding contains NaN or Inf".to_string());
        }
    }
    Ok(())
}

#[derive(Debug, Default)]
pub struct HandleTable {
    last_used_ms: BTreeMap<usize, i64>,
}

impl HandleTable {
    pub fn new() -> Self {
        Self {
            last_used_ms: BTreeMap::new(),
        }
    }

    pub fn register(&mut self, handle: usize) -> bool {
        self.register_at(handle, 0)
    }

    pub fn register_at(&mut self, handle: usize, now_ms: i64) -> bool {
        if handle == 0 {
            return false;
        }
        self.last_used_ms.insert(handle, now_ms).is_none()
    }

    pub fn remove(&mut self, handle: usize) -> bool {
        if handle == 0 {
            return false;
        }
        self.last_used_ms.remove(&handle).is_some()
    }

    pub fn contains(&self, handle: usize) -> bool {
        handle != 0 && self.last_used_ms.contains_key(&handle)
    }

    pub fn len(&self) -> usize {
        self.last_used_ms.len()
    }

    pub fn is_empty(&self) -> bool {
        self.last_used_ms.is_empty()
    }

    pub fn record_handle_use(&mut self, handle: usize, now_ms: i64) -> bool {
        match self.last_used_ms.get_mut(&handle) {
            Some(last_used) => {
                *last_used = now_ms;
                true
            }
            None => false,
        }
    }

    pub fn last_used_ms(&self, handle: usize) -> Option<i64> {
        self.last_used_ms.get(&handle).copied()
    }

    pub fn collect_idle_handles(&self, now_ms: i64, max_idle_ms: i64) -> Vec<usize> {
        if max_idle_ms < 0 {
            return Vec::new();
        }
        self.last_used_ms
            .iter()
            .filter_map(|(&handle, &last_used)| {
                if now_ms >= last_used && now_ms.saturating_sub(last_used) >= max_idle_ms {
                    Some(handle)
                } else {
                    None
                }
            })
            .collect()
    }

    pub fn trim_idle_handles(&mut self, now_ms: i64, max_idle_ms: i64) -> Vec<usize> {
        let idle = self.collect_idle_handles(now_ms, max_idle_ms);
        for handle in &idle {
            self.last_used_ms.remove(handle);
        }
        idle
    }
}

fn current_time_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or(0)
}

fn handle_table() -> &'static Mutex<HandleTable> {
    static TABLE: OnceLock<Mutex<HandleTable>> = OnceLock::new();
    TABLE.get_or_init(|| Mutex::new(HandleTable::new()))
}

fn lock_handle_table() -> MutexGuard<'static, HandleTable> {
    match handle_table().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    }
}

pub fn record_handle_use(handle: usize, now_ms: i64) -> bool {
    lock_handle_table().record_handle_use(handle, now_ms)
}

pub fn collect_idle_handles(now_ms: i64, max_idle_ms: i64) -> Vec<usize> {
    lock_handle_table().collect_idle_handles(now_ms, max_idle_ms)
}

pub fn trim_idle_handles(now_ms: i64, max_idle_ms: i64) -> Vec<usize> {
    let idle = lock_handle_table().trim_idle_handles(now_ms, max_idle_ms);
    for handle in &idle {
        unsafe {
            ort_embed_destroy_session(*handle as *mut c_void);
        }
    }
    idle
}

fn buffer_to_string(buffer: &[u8]) -> String {
    let end = buffer.iter().position(|&byte| byte == 0).unwrap_or(buffer.len());
    String::from_utf8_lossy(&buffer[..end]).into_owned()
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum JniFailure {
    InvalidArgument(String),
    IllegalState(String),
}

impl JniFailure {
    fn from_embed_arg(error: EmbedArgError) -> Self {
        match error {
            EmbedArgError::InvalidHandle => {
                JniFailure::IllegalState("session handle is closed or invalid".to_string())
            }
            EmbedArgError::InvalidArgument(message) => JniFailure::InvalidArgument(message),
        }
    }
}

fn throw_failure(env: &mut JNIEnv<'_>, failure: &JniFailure) {
    let (class, message) = match failure {
        JniFailure::InvalidArgument(message) => ("java/lang/IllegalArgumentException", message.as_str()),
        JniFailure::IllegalState(message) => ("java/lang/IllegalStateException", message.as_str()),
    };
    let _ = env.throw_new(class, message);
}

fn c_status_to_failure(status: c_int, error_text: &str) -> JniFailure {
    let message = if error_text.is_empty() {
        format!("native embed runtime failed with status {}", status)
    } else {
        error_text.to_string()
    };
    match status {
        ORT_SHIM_ERR_INVALID_ARG => JniFailure::InvalidArgument(message),
        _ => JniFailure::IllegalState(message),
    }
}

fn is_null_jlong_array(array: &JLongArray<'_>) -> bool {
    array.as_raw().is_null()
}

fn read_jlong_array(
    env: &mut JNIEnv<'_>,
    array: &JLongArray<'_>,
    expected_len: jsize,
    label: &str,
) -> Result<Vec<i64>, JniFailure> {
    let actual_len = env
        .get_array_length(array)
        .map_err(|_| JniFailure::IllegalState(format!("failed to query {} length", label)))?;
    if actual_len != expected_len {
        return Err(JniFailure::InvalidArgument(format!(
            "{} length {} does not match input_ids length {}",
            label, actual_len, expected_len
        )));
    }
    let mut values = vec![0_i64; actual_len as usize];
    env.get_long_array_region(array, 0, &mut values)
        .map_err(|_| JniFailure::IllegalState(format!("failed to read {} elements", label)))?;
    Ok(values)
}

fn probe_runtime_result() -> String {
    let mut version_buffer = [0_u8; VERSION_BUFFER_LEN];
    let mut error_buffer = [0_u8; ERROR_BUFFER_LEN];
    let status = unsafe {
        ort_embed_probe_runtime(
            version_buffer.as_mut_ptr() as *mut c_char,
            version_buffer.len(),
            error_buffer.as_mut_ptr() as *mut c_char,
            error_buffer.len(),
        )
    };
    if status == ORT_SHIM_OK {
        let version = buffer_to_string(&version_buffer);
        if version.is_empty() {
            "ERR: [E_RUNTIME] ONNX Runtime returned an empty version string".to_string()
        } else {
            version
        }
    } else {
        let error = buffer_to_string(&error_buffer);
        if error.is_empty() {
            format!("ERR: [E_RUNTIME] runtime probe failed with status {}", status)
        } else {
            format!("ERR: {}", error)
        }
    }
}

fn create_session_result(model_path: &str, intra_threads: i32) -> Result<i64, JniFailure> {
    let path_c = CString::new(model_path)
        .map_err(|_| JniFailure::InvalidArgument("modelPath contains an interior NUL byte".to_string()))?;
    if path_c.as_bytes().is_empty() {
        return Err(JniFailure::InvalidArgument("modelPath must not be empty".to_string()));
    }
    let clamped_threads = clamp_intra_threads(intra_threads);
    let mut error_buffer = [0_u8; ERROR_BUFFER_LEN];
    let handle = unsafe {
        ort_embed_create_session(
            path_c.as_ptr(),
            clamped_threads,
            error_buffer.as_mut_ptr() as *mut c_char,
            error_buffer.len(),
        )
    };
    if handle.is_null() {
        let error = buffer_to_string(&error_buffer);
        let message = if error.is_empty() {
            "failed to create ONNX Runtime embedding session".to_string()
        } else {
            error
        };
        return Err(JniFailure::IllegalState(message));
    }

    let raw_handle = handle as usize;
    let mut table = lock_handle_table();
    if !table.register_at(raw_handle, current_time_ms()) {
        drop(table);
        unsafe {
            ort_embed_destroy_session(handle);
        }
        return Err(JniFailure::IllegalState(
            "failed to register native session handle".to_string(),
        ));
    }
    drop(table);

    let signed_handle = raw_handle as i64;
    if signed_handle <= 0 {
        let mut table = lock_handle_table();
        table.remove(raw_handle);
        drop(table);
        unsafe {
            ort_embed_destroy_session(handle);
        }
        return Err(JniFailure::IllegalState(
            "native session handle is outside the supported positive range".to_string(),
        ));
    }
    Ok(signed_handle)
}

fn close_session_result(handle: i64) {
    if handle <= 0 {
        return;
    }
    let raw_handle = handle as usize;
    let mut table = lock_handle_table();
    if table.remove(raw_handle) {
        unsafe {
            ort_embed_destroy_session(raw_handle as *mut c_void);
        }
    }
    drop(table);
}

fn run_native_embed(
    handle: i64,
    input_ids: &[i64],
    attention_mask: &[i64],
    token_type_ids: Option<&[i64]>,
    pooling_mode: i32,
) -> Result<Vec<f32>, JniFailure> {
    validate_embed_args(
        handle,
        input_ids,
        attention_mask,
        token_type_ids,
        pooling_mode,
    )
    .map_err(JniFailure::from_embed_arg)?;

    let raw_handle = handle as usize;
    let token_ptr = match token_type_ids {
        Some(values) => values.as_ptr(),
        None => ptr::null(),
    };
    let mut output = vec![0.0_f32; INITIAL_OUTPUT_CAPACITY];
    let mut error_buffer = [0_u8; ERROR_BUFFER_LEN];

    let mut table = lock_handle_table();
    if !table.contains(raw_handle) {
        drop(table);
        return Err(JniFailure::IllegalState(
            "session handle is closed or invalid".to_string(),
        ));
    }
    table.record_handle_use(raw_handle, current_time_ms());

    let mut out_dim: usize = 0;
    let mut status = unsafe {
        ort_embed_run(
            raw_handle as *mut c_void,
            input_ids.as_ptr(),
            attention_mask.as_ptr(),
            token_ptr,
            input_ids.len(),
            pooling_mode,
            output.as_mut_ptr(),
            output.len(),
            &mut out_dim,
            error_buffer.as_mut_ptr() as *mut c_char,
            error_buffer.len(),
        )
    };

    if status == ORT_SHIM_ERR_BUFFER_TOO_SMALL {
        if out_dim == 0 || out_dim > MAX_HIDDEN_DIM {
            table.record_handle_use(raw_handle, current_time_ms());
            drop(table);
            return Err(JniFailure::IllegalState(format!(
                "reported embedding dimension {} is out of range",
                out_dim
            )));
        }
        output.resize(out_dim, 0.0_f32);
        error_buffer.fill(0);
        out_dim = 0;
        status = unsafe {
            ort_embed_run(
                raw_handle as *mut c_void,
                input_ids.as_ptr(),
                attention_mask.as_ptr(),
                token_ptr,
                input_ids.len(),
                pooling_mode,
                output.as_mut_ptr(),
                output.len(),
                &mut out_dim,
                error_buffer.as_mut_ptr() as *mut c_char,
                error_buffer.len(),
            )
        };
    }
    table.record_handle_use(raw_handle, current_time_ms());
    drop(table);

    if status != ORT_SHIM_OK {
        let error = buffer_to_string(&error_buffer);
        return Err(c_status_to_failure(status, &error));
    }
    if out_dim == 0 || out_dim > output.len() || out_dim > MAX_HIDDEN_DIM {
        return Err(JniFailure::IllegalState(format!(
            "native embed returned invalid dimension {} for buffer capacity {}",
            out_dim,
            output.len()
        )));
    }
    output.truncate(out_dim);
    normalize_l2_in_place(&mut output)
        .map_err(|message| JniFailure::IllegalState(format!("invalid embedding vector: {}", message)))?;
    Ok(output)
}

fn embed_jni_impl<'local>(
    env: &mut JNIEnv<'local>,
    handle: jlong,
    input_ids: &JLongArray<'local>,
    attention_mask: &JLongArray<'local>,
    token_type_ids: &JLongArray<'local>,
    pooling_mode: jint,
) -> Result<JFloatArray<'local>, JniFailure> {
    if handle <= 0 {
        return Err(JniFailure::IllegalState(
            "session handle is closed or invalid".to_string(),
        ));
    }
    if is_null_jlong_array(input_ids) {
        return Err(JniFailure::InvalidArgument("inputIds must not be null".to_string()));
    }
    if is_null_jlong_array(attention_mask) {
        return Err(JniFailure::InvalidArgument(
            "attentionMask must not be null".to_string(),
        ));
    }
    if handling_pooling_invalid(pooling_mode) {
        return Err(JniFailure::InvalidArgument(format!(
            "poolingMode must be 0 (CLS) or 1 (MEAN), got {}",
            pooling_mode
        )));
    }

    let input_len = env
        .get_array_length(input_ids)
        .map_err(|_| JniFailure::IllegalState("failed to query inputIds length".to_string()))?;
    if input_len <= 0 {
        return Err(JniFailure::InvalidArgument(
            "inputIds must not be empty".to_string(),
        ));
    }
    if input_len as usize > MAX_SEQ_LEN {
        return Err(JniFailure::InvalidArgument(format!(
            "sequence length {} exceeds maximum {}",
            input_len, MAX_SEQ_LEN
        )));
    }

    let mut ids = vec![0_i64; input_len as usize];
    env.get_long_array_region(input_ids, 0, &mut ids)
        .map_err(|_| JniFailure::IllegalState("failed to read inputIds elements".to_string()))?;
    let mask = read_jlong_array(env, attention_mask, input_len, "attentionMask")?;
    let token_types = if is_null_jlong_array(token_type_ids) {
        None
    } else {
        Some(read_jlong_array(env, token_type_ids, input_len, "tokenTypeIds")?)
    };

    validate_embed_args(handle, &ids, &mask, token_types.as_deref(), pooling_mode)
        .map_err(JniFailure::from_embed_arg)?;

    let embedding = run_native_embed(
        handle,
        &ids,
        &mask,
        token_types.as_deref(),
        pooling_mode,
    )?;

    let dim = embedding.len();
    if dim == 0 || dim > MAX_HIDDEN_DIM {
        return Err(JniFailure::IllegalState(format!(
            "embedding dimension {} is out of range",
            dim
        )));
    }
    let java_array = env
        .new_float_array(dim as jsize)
        .map_err(|_| JniFailure::IllegalState("failed to allocate result float array".to_string()))?;
    env.set_float_array_region(&java_array, 0, &embedding)
        .map_err(|_| JniFailure::IllegalState("failed to write result float array".to_string()))?;
    Ok(java_array)
}

fn handling_pooling_invalid(pooling_mode: i32) -> bool {
    pooling_mode != POOLING_CLS && pooling_mode != POOLING_MEAN
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeProbeOrtRuntime<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    let outcome = catch_unwind(AssertUnwindSafe(|| probe_runtime_result()));
    let message = match outcome {
        Ok(message) => message,
        Err(_) => "ERR: [E_PANIC] native runtime probe panicked".to_string(),
    };
    let jstr = env.new_string(&message);
    match jstr {
        Ok(value) => value,
        Err(_) => {
            let _ = env.throw_new(
                "java/lang/IllegalStateException",
                "failed to allocate native runtime probe result",
            );
            JString::default()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeCreateSession<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    model_path: JString<'local>,
    intra_threads: jint,
) -> jlong {
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<jlong, JniFailure> {
        if model_path.as_raw().is_null() {
            return Err(JniFailure::InvalidArgument("modelPath must not be null".to_string()));
        }
        let path_java = env.get_string(&model_path).map_err(|_| {
            JniFailure::InvalidArgument("modelPath is not a valid Java string".to_string())
        })?;
        let path: String = path_java.into();
        create_session_result(&path, intra_threads)
    }));

    match outcome {
        Ok(Ok(handle)) => handle,
        Ok(Err(failure)) => {
            throw_failure(&mut env, &failure);
            0
        }
        Err(_) => {
            let _ = env.throw_new(
                "java/lang/IllegalStateException",
                "native panic while creating embedding session",
            );
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeEmbed<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    input_ids: JLongArray<'local>,
    attention_mask: JLongArray<'local>,
    token_type_ids: JLongArray<'local>,
    pooling_mode: jint,
) -> JFloatArray<'local> {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        embed_jni_impl(
            &mut env,
            handle,
            &input_ids,
            &attention_mask,
            &token_type_ids,
            pooling_mode,
        )
    }));

    match outcome {
        Ok(Ok(array)) => array,
        Ok(Err(failure)) => {
            throw_failure(&mut env, &failure);
            JFloatArray::default()
        }
        Err(_) => {
            let _ = env.throw_new(
                "java/lang/IllegalStateException",
                "native panic while running embedding session",
            );
            JFloatArray::default()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_mobileagent_v2_app_rag_JniOrtEmbedderNativeApi_nativeCloseSession<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let outcome = catch_unwind(AssertUnwindSafe(|| close_session_result(handle)));
    if outcome.is_err() {
        let _ = env.throw_new(
            "java/lang/IllegalStateException",
            "native panic while closing embedding session",
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn assert_close(actual: f32, expected: f32, tolerance: f32) {
        assert!(
            (actual - expected).abs() <= tolerance,
            "expected {} within {}, got {}",
            expected,
            tolerance,
            actual
        );
    }

    fn reference_pool_cls(tokens: &[f32], token_count: usize, hidden: usize) -> Result<Vec<f32>, ()> {
        if token_count == 0 || hidden == 0 || tokens.len() < token_count.saturating_mul(hidden) {
            return Err(());
        }
        let mut output = Vec::with_capacity(hidden);
        for index in 0..hidden {
            let value = tokens[index];
            if !value.is_finite() {
                return Err(());
            }
            output.push(value);
        }
        Ok(output)
    }

    fn reference_pool_mean(
        tokens: &[f32],
        hidden: usize,
        token_count: usize,
        weights: &[i64],
    ) -> Result<Vec<f32>, ()> {
        if token_count == 0 || hidden == 0 || weights.len() != token_count {
            return Err(());
        }
        if tokens.len() < token_count.saturating_mul(hidden) {
            return Err(());
        }
        let mut total_weight = 0.0_f64;
        for &weight in weights {
            if weight < 0 {
                return Err(());
            }
            total_weight += weight as f64;
        }
        if !(total_weight > 0.0) || !total_weight.is_finite() {
            return Err(());
        }
        let mut output = Vec::with_capacity(hidden);
        for dim in 0..hidden {
            let mut sum = 0.0_f64;
            for token in 0..token_count {
                let weight = weights[token] as f64;
                if weight == 0.0 {
                    continue;
                }
                let value = tokens[token * hidden + dim];
                if !value.is_finite() {
                    return Err(());
                }
                sum += value as f64 * weight;
            }
            let mean = sum / total_weight;
            if !mean.is_finite() {
                return Err(());
            }
            output.push(mean as f32);
        }
        Ok(output)
    }

    #[test]
    fn normalize_l2_produces_unit_vector() {
        let mut vector = [3.0_f32, 4.0_f32];
        normalize_l2_in_place(&mut vector).expect("normalization succeeds");
        assert_close(vector[0], 0.6, 1e-6);
        assert_close(vector[1], 0.8, 1e-6);
        let norm = ((vector[0] as f64).powi(2) + (vector[1] as f64).powi(2)).sqrt();
        assert_close(norm as f32, 1.0, 1e-6);
    }

    #[test]
    fn normalize_l2_handles_negative_components() {
        let mut vector = [-1.0_f32, 0.0_f32, 1.0_f32];
        normalize_l2_in_place(&mut vector).expect("normalization succeeds");
        let expected = 1.0_f32 / (2.0_f32).sqrt();
        assert_close(vector[0], -expected, 1e-6);
        assert_close(vector[1], 0.0, 1e-6);
        assert_close(vector[2], expected, 1e-6);
    }

    #[test]
    fn normalize_l2_rejects_empty_zero_and_non_finite() {
        let mut empty: [f32; 0] = [];
        assert!(normalize_l2_in_place(&mut empty).is_err());

        let mut zero = [0.0_f32, 0.0_f32];
        assert!(normalize_l2_in_place(&mut zero).is_err());

        let mut has_nan = [1.0_f32, f32::NAN];
        assert!(normalize_l2_in_place(&mut has_nan).is_err());

        let mut has_inf = [1.0_f32, f32::INFINITY];
        assert!(normalize_l2_in_place(&mut has_inf).is_err());

        let mut has_neg_inf = [f32::NEG_INFINITY, 1.0_f32];
        assert!(normalize_l2_in_place(&mut has_neg_inf).is_err());
    }

    #[test]
    fn validate_embed_args_accepts_valid_two_and_three_inputs() {
        let ids = [1_i64, 2, 3];
        let mask = [1_i64, 1, 0];
        let token_types = [0_i64, 0, 0];
        assert_eq!(validate_embed_args(7, &ids, &mask, None, POOLING_CLS), Ok(()));
        assert_eq!(
            validate_embed_args(7, &ids, &mask, Some(&token_types), POOLING_MEAN),
            Ok(())
        );
    }

    #[test]
    fn validate_embed_args_rejects_invalid_handle() {
        let ids = [1_i64];
        let mask = [1_i64];
        assert_eq!(
            validate_embed_args(0, &ids, &mask, None, POOLING_CLS),
            Err(EmbedArgError::InvalidHandle)
        );
        assert_eq!(
            validate_embed_args(-5, &ids, &mask, None, POOLING_CLS),
            Err(EmbedArgError::InvalidHandle)
        );
        assert!(validate_embed_args(0, &ids, &mask, None, POOLING_CLS)
            .unwrap_err()
            .is_invalid_handle());
    }

    #[test]
    fn validate_embed_args_rejects_bad_lengths_and_pooling() {
        let ids = [1_i64, 2];
        assert!(matches!(
            validate_embed_args(1, &[], &[], None, POOLING_CLS),
            Err(EmbedArgError::InvalidArgument(_))
        ));
        assert!(matches!(
            validate_embed_args(1, &ids, &[1], None, POOLING_CLS),
            Err(EmbedArgError::InvalidArgument(_))
        ));
        assert!(matches!(
            validate_embed_args(1, &ids, &[1, 1], Some(&[0]), POOLING_CLS),
            Err(EmbedArgError::InvalidArgument(_))
        ));
        assert!(matches!(
            validate_embed_args(1, &ids, &[1, 1], None, 2),
            Err(EmbedArgError::InvalidArgument(_))
        ));
        assert!(matches!(
            validate_embed_args(1, &ids, &[1, 1], None, -1),
            Err(EmbedArgError::InvalidArgument(_))
        ));
    }

    #[test]
    fn validate_embed_args_enforces_max_sequence_length() {
        let ids = vec![1_i64; MAX_SEQ_LEN];
        let mask = vec![1_i64; MAX_SEQ_LEN];
        assert_eq!(
            validate_embed_args(1, &ids, &mask, None, POOLING_CLS),
            Ok(())
        );

        let too_long = vec![1_i64; MAX_SEQ_LEN + 1];
        let too_long_mask = vec![1_i64; MAX_SEQ_LEN + 1];
        assert!(matches!(
            validate_embed_args(1, &too_long, &too_long_mask, None, POOLING_CLS),
            Err(EmbedArgError::InvalidArgument(_))
        ));
    }

    #[test]
    fn clamp_intra_threads_matches_native_policy() {
        assert_eq!(clamp_intra_threads(-10), DEFAULT_INTRA_THREADS);
        assert_eq!(clamp_intra_threads(0), DEFAULT_INTRA_THREADS);
        assert_eq!(clamp_intra_threads(1), 1);
        assert_eq!(clamp_intra_threads(2), 2);
        assert_eq!(clamp_intra_threads(4), 4);
        assert_eq!(clamp_intra_threads(5), MAX_INTRA_THREADS);
        assert_eq!(clamp_intra_threads(64), MAX_INTRA_THREADS);
    }

    #[test]
    fn handle_table_tracks_registration_and_idempotent_removal() {
        let mut table = HandleTable::new();
        assert!(table.is_empty());
        assert!(!table.register(0));
        assert!(table.register(0x1000));
        assert!(table.register(0x2000));
        assert!(table.contains(0x1000));
        assert!(table.contains(0x2000));
        assert_eq!(table.len(), 2);
        assert!(!table.register(0x1000));

        assert!(table.remove(0x1000));
        assert!(!table.remove(0x1000));
        assert!(!table.contains(0x1000));
        assert!(table.contains(0x2000));
        assert_eq!(table.len(), 1);
        assert!(!table.remove(0));
        assert!(table.remove(0x2000));
        assert!(table.is_empty());
    }

    #[test]
    fn handle_table_tracks_use_timestamps_and_idle_trim() {
        let mut table = HandleTable::new();
        assert!(table.register_at(0x10, 100));
        assert!(table.register_at(0x20, 200));
        assert!(!table.register_at(0, 1));
        assert_eq!(table.last_used_ms(0x10), Some(100));
        assert!(table.record_handle_use(0x10, 900));
        assert!(!table.record_handle_use(0x99, 900));
        assert!(table.collect_idle_handles(1000, 801).is_empty());
        assert_eq!(table.collect_idle_handles(1000, 800), vec![0x20]);
        assert_eq!(table.collect_idle_handles(1000, 101), vec![0x20]);
        assert!(table.collect_idle_handles(1000, -1).is_empty());
        assert!(table.collect_idle_handles(50, 0).is_empty());
        assert_eq!(table.trim_idle_handles(1000, 101), vec![0x20]);
        assert!(table.contains(0x10));
        assert!(!table.contains(0x20));
        assert!(table.register_at(0x30, 500));
        assert_eq!(table.trim_idle_handles(500, 0), vec![0x30]);
        assert_eq!(table.len(), 1);
        assert!(!record_handle_use(usize::MAX, 100));
        assert!(collect_idle_handles(100, 10).is_empty());
        assert!(trim_idle_handles(100, 10).is_empty());
    }

    #[test]
    fn reference_cls_pooling_selects_first_token_only() {
        let tokens = [1.0_f32, 2.0_f32, 10.0_f32, 20.0_f32];
        let pooled = reference_pool_cls(&tokens, 2, 2).expect("CLS pooling succeeds");
        assert_eq!(pooled, vec![1.0_f32, 2.0_f32]);
    }

    #[test]
    fn reference_cls_pooling_rejects_non_finite_and_short_buffers() {
        let tokens = [f32::NAN, 2.0_f32];
        assert!(reference_pool_cls(&tokens, 1, 2).is_err());
        assert!(reference_pool_cls(&[1.0_f32], 1, 2).is_err());
        assert!(reference_pool_cls(&[], 0, 2).is_err());
    }

    #[test]
    fn reference_mean_pooling_uses_attention_mask_weights() {
        let tokens = [1.0_f32, 2.0_f32, 3.0_f32, 4.0_f32, 100.0_f32, 100.0_f32];
        let pooled = reference_pool_mean(&tokens, 2, 3, &[1, 3, 0]).expect("MEAN pooling succeeds");
        assert_eq!(pooled.len(), 2);
        assert_close(pooled[0], 2.5, 1e-5);
        assert_close(pooled[1], 3.5, 1e-5);
    }

    #[test]
    fn reference_mean_pooling_rejects_zero_or_negative_weights() {
        let tokens = [1.0_f32, 2.0_f32, 3.0_f32, 4.0_f32];
        assert!(reference_pool_mean(&tokens, 2, 2, &[0, 0]).is_err());
        assert!(reference_pool_mean(&tokens, 2, 2, &[1, -1]).is_err());
        assert!(reference_pool_mean(&tokens, 2, 2, &[1]).is_err());
    }

    #[test]
    fn reference_mean_pooling_skips_zero_weight_tokens_and_checks_active_values() {
        let tokens = [1.0_f32, 2.0_f32, f32::NAN, f32::NAN, 5.0_f32, 7.0_f32];
        let pooled = reference_pool_mean(&tokens, 2, 3, &[1, 0, 1]).expect("zero-weight token ignored");
        assert_close(pooled[0], 3.0, 1e-5);
        assert_close(pooled[1], 4.5, 1e-5);

        let active_non_finite = [1.0_f32, f32::INFINITY];
        assert!(reference_pool_mean(&active_non_finite, 2, 1, &[1]).is_err());
    }
}
