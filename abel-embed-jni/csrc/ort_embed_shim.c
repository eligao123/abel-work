#define _GNU_SOURCE

#include <dlfcn.h>
#include <math.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "onnxruntime_c_api.h"

#define ORT_SHIM_OK 0
#define ORT_SHIM_ERR_INVALID_ARG 1
#define ORT_SHIM_ERR_BUFFER_TOO_SMALL 2
#define ORT_SHIM_ERR_RUNTIME_UNAVAILABLE 3
#define ORT_SHIM_ERR_ORT 4
#define ORT_SHIM_ERR_OUT_OF_MEMORY 5
#define ORT_SHIM_ERR_INVALID_VECTOR 6
#define ORT_SHIM_ERR_MODEL 7

#define ORT_SHIM_MAX_INPUTS 3
#define ORT_SHIM_NAME_CAP 128
#define ORT_SHIM_MAX_SEQ_LEN 512
#define ORT_SHIM_MAX_THREADS 4
#define ORT_SHIM_DEFAULT_THREADS 2
#define ORT_SHIM_MAX_DIM 8192
#define ORT_SHIM_MAX_OUTPUT_TOKENS 4096
#define ORT_SHIM_SESSION_MAGIC 0x4142454Du

#if ORT_API_VERSION < 17
#define ORT_SHIM_REQUESTED_API_VERSION ((uint32_t)ORT_API_VERSION)
#else
#define ORT_SHIM_REQUESTED_API_VERSION 17u
#endif

typedef struct OrtEmbedSession {
    uint32_t magic;
    const OrtApi *api;
    OrtSession *session;
    OrtMemoryInfo *cpu_mem_info;
    char input_names[ORT_SHIM_MAX_INPUTS][ORT_SHIM_NAME_CAP];
    int input_count;
    int has_token_type_ids;
    char output_name[ORT_SHIM_NAME_CAP];
    int output_rank;
    size_t output_dim;
} OrtEmbedSession;

static pthread_once_t g_runtime_once = PTHREAD_ONCE_INIT;
static const OrtApi *g_api = NULL;
static OrtEnv *g_env = NULL;
static char g_version[64] = "unknown";
static int g_init_status = ORT_SHIM_ERR_RUNTIME_UNAVAILABLE;
static char g_init_error[512] = "ONNX Runtime runtime is not initialized";
static void *g_ort_handle = NULL;

static void clear_err(char *err_buf, size_t err_cap) {
    if (err_buf != NULL && err_cap > 0) {
        err_buf[0] = '\0';
    }
}

static void set_err(char *err_buf, size_t err_cap, const char *fmt, ...) {
    if (err_buf == NULL || err_cap == 0) {
        return;
    }
    va_list args;
    va_start(args, fmt);
    vsnprintf(err_buf, err_cap, fmt, args);
    va_end(args);
    err_buf[err_cap - 1] = '\0';
}

static int consume_status_error(
    const OrtApi *api,
    OrtStatus *status,
    char *err_buf,
    size_t err_cap,
    const char *context
) {
    const char *message = NULL;
    if (status != NULL) {
        if (api != NULL && api->GetErrorMessage != NULL) {
            message = api->GetErrorMessage(status);
        }
        if (message == NULL || message[0] == '\0') {
            message = "unknown ONNX Runtime error";
        }
        set_err(err_buf, err_cap, "[E_ORT] %s: %s", context, message);
        if (api != NULL && api->ReleaseStatus != NULL) {
            api->ReleaseStatus(status);
        }
    } else {
        set_err(err_buf, err_cap, "[E_ORT] %s: null status", context);
    }
    return ORT_SHIM_ERR_ORT;
}

static void init_runtime_once(void) {
    char primary_err[160];
    char fallback_err[160];
    primary_err[0] = '\0';
    fallback_err[0] = '\0';

    g_init_status = ORT_SHIM_ERR_RUNTIME_UNAVAILABLE;
    set_err(g_init_error, sizeof(g_init_error), "libonnxruntime.so is not available");

    dlerror();
    void *handle = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_NOLOAD);
    if (handle == NULL) {
        (void)dlerror();
        handle = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (handle == NULL) {
        const char *dl_err = dlerror();
        set_err(
            g_init_error,
            sizeof(g_init_error),
            "[E_RUNTIME] dlopen(libonnxruntime.so) failed: %s",
            dl_err != NULL ? dl_err : "unknown error"
        );
        return;
    }

    dlerror();
    void *symbol = dlsym(handle, "OrtGetApiBase");
    if (symbol == NULL) {
        const char *err = dlerror();
        snprintf(primary_err, sizeof(primary_err), "%s", err != NULL ? err : "symbol not found");
        dlerror();
        symbol = dlsym(RTLD_DEFAULT, "OrtGetApiBase");
        if (symbol == NULL) {
            const char *err_fallback = dlerror();
            snprintf(fallback_err, sizeof(fallback_err), "%s", err_fallback != NULL ? err_fallback : "symbol not found");
            set_err(
                g_init_error,
                sizeof(g_init_error),
                "[E_RUNTIME] dlsym(OrtGetApiBase) failed: %s; RTLD_DEFAULT fallback: %s",
                primary_err,
                fallback_err
            );
            return;
        }
    }

    union {
        void *ptr;
        const OrtApiBase *(*fn)(void);
    } get_base;
    get_base.ptr = symbol;
    const OrtApiBase *base = get_base.fn();
    if (base == NULL) {
        set_err(g_init_error, sizeof(g_init_error), "[E_RUNTIME] OrtGetApiBase returned NULL");
        return;
    }

    if (base->GetVersionString != NULL) {
        const char *version = base->GetVersionString();
        if (version != NULL && version[0] != '\0') {
            snprintf(g_version, sizeof(g_version), "%s", version);
        }
    }
    if (base->GetApi == NULL) {
        set_err(g_init_error, sizeof(g_init_error), "[E_RUNTIME] OrtApiBase::GetApi is NULL");
        return;
    }

    const OrtApi *api = base->GetApi(ORT_SHIM_REQUESTED_API_VERSION);
    if (api == NULL) {
        set_err(
            g_init_error,
            sizeof(g_init_error),
            "[E_RUNTIME] ONNX Runtime %s does not support requested C API version %u",
            g_version,
            (unsigned int)ORT_SHIM_REQUESTED_API_VERSION
        );
        return;
    }

#define REQUIRE_API(fn_name)                                                                  \
    do {                                                                                      \
        if (api->fn_name == NULL) {                                                           \
            set_err(g_init_error, sizeof(g_init_error), "[E_RUNTIME] missing OrtApi::%s", #fn_name); \
            return;                                                                           \
        }                                                                                     \
    } while (0)

    REQUIRE_API(CreateEnv);
    REQUIRE_API(CreateSessionOptions);
    REQUIRE_API(SetIntraOpNumThreads);
    REQUIRE_API(SetSessionGraphOptimizationLevel);
    REQUIRE_API(CreateSession);
    REQUIRE_API(ReleaseSession);
    REQUIRE_API(ReleaseSessionOptions);
    REQUIRE_API(SessionGetInputCount);
    REQUIRE_API(SessionGetOutputCount);
    REQUIRE_API(SessionGetInputName);
    REQUIRE_API(SessionGetOutputName);
    REQUIRE_API(SessionGetInputTypeInfo);
    REQUIRE_API(SessionGetOutputTypeInfo);
    REQUIRE_API(CastTypeInfoToTensorInfo);
    REQUIRE_API(GetTensorElementType);
    REQUIRE_API(GetDimensionsCount);
    REQUIRE_API(GetDimensions);
    REQUIRE_API(GetTensorShapeElementCount);
    REQUIRE_API(CreateCpuMemoryInfo);
    REQUIRE_API(ReleaseMemoryInfo);
    REQUIRE_API(CreateTensorWithDataAsOrtValue);
    REQUIRE_API(Run);
    REQUIRE_API(GetTensorMutableData);
    REQUIRE_API(GetTensorTypeAndShape);
    REQUIRE_API(ReleaseTensorTypeAndShapeInfo);
    REQUIRE_API(ReleaseValue);
    REQUIRE_API(ReleaseTypeInfo);
    REQUIRE_API(GetAllocatorWithDefaultOptions);
    REQUIRE_API(AllocatorFree);
    REQUIRE_API(ReleaseStatus);
    REQUIRE_API(GetErrorMessage);

#undef REQUIRE_API

    OrtEnv *env = NULL;
    OrtStatus *status = api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "abel-embed-jni", &env);
    if (status != NULL) {
        (void)consume_status_error(
            api,
            status,
            g_init_error,
            sizeof(g_init_error),
            "CreateEnv(ORT_LOGGING_LEVEL_WARNING)"
        );
        return;
    }
    if (env == NULL) {
        set_err(g_init_error, sizeof(g_init_error), "[E_RUNTIME] CreateEnv returned NULL");
        return;
    }

    g_api = api;
    g_env = env;
    g_ort_handle = handle;
    g_init_status = ORT_SHIM_OK;
    g_init_error[0] = '\0';
}

static int ensure_runtime(char *err_buf, size_t err_cap) {
    if (pthread_once(&g_runtime_once, init_runtime_once) != 0) {
        set_err(err_buf, err_cap, "[E_RUNTIME] pthread_once failed");
        return ORT_SHIM_ERR_RUNTIME_UNAVAILABLE;
    }
    if (g_init_status != ORT_SHIM_OK || g_api == NULL || g_env == NULL) {
        set_err(
            err_buf,
            err_cap,
            "%s",
            g_init_error[0] != '\0' ? g_init_error : "[E_RUNTIME] runtime unavailable"
        );
        return g_init_status != ORT_SHIM_OK ? g_init_status : ORT_SHIM_ERR_RUNTIME_UNAVAILABLE;
    }
    return ORT_SHIM_OK;
}

int ort_embed_probe_runtime(
    char *ver_buf,
    size_t ver_cap,
    char *err_buf,
    size_t err_cap
) {
    clear_err(err_buf, err_cap);
    if (ver_buf == NULL || ver_cap == 0) {
        set_err(err_buf, err_cap, "[E_INVALID_ARG] version buffer is null or empty");
        return ORT_SHIM_ERR_INVALID_ARG;
    }
    ver_buf[0] = '\0';
    int status = ensure_runtime(err_buf, err_cap);
    if (status != ORT_SHIM_OK) {
        return status;
    }
    snprintf(ver_buf, ver_cap, "%s", g_version);
    return ORT_SHIM_OK;
}

static int copy_io_name(
    const OrtApi *api,
    const OrtSession *session,
    int is_output,
    size_t index,
    char *dst,
    size_t dst_cap,
    char *err_buf,
    size_t err_cap
) {
    OrtAllocator *allocator = NULL;
    OrtStatus *status = api->GetAllocatorWithDefaultOptions(&allocator);
    if (status != NULL) {
        return consume_status_error(
            api,
            status,
            err_buf,
            err_cap,
            "GetAllocatorWithDefaultOptions"
        );
    }
    if (allocator == NULL) {
        set_err(err_buf, err_cap, "[E_MODEL] default allocator is NULL");
        return ORT_SHIM_ERR_MODEL;
    }

    char *name = NULL;
    if (is_output) {
        status = api->SessionGetOutputName(session, index, allocator, &name);
    } else {
        status = api->SessionGetInputName(session, index, allocator, &name);
    }
    if (status != NULL) {
        return consume_status_error(
            api,
            status,
            err_buf,
            err_cap,
            is_output ? "SessionGetOutputName" : "SessionGetInputName"
        );
    }
    if (name == NULL) {
        set_err(err_buf, err_cap, "[E_MODEL] session I/O name is NULL");
        return ORT_SHIM_ERR_MODEL;
    }

    size_t len = strlen(name);
    if (len == 0 || len >= dst_cap || dst_cap == 0 || dst == NULL) {
        set_err(err_buf, err_cap, "[E_MODEL] session I/O name is empty or too long");
        OrtStatus *free_status = api->AllocatorFree(allocator, name);
        if (free_status != NULL) {
            consume_status_error(api, free_status, NULL, 0, "AllocatorFree");
        }
        return ORT_SHIM_ERR_MODEL;
    }
    memcpy(dst, name, len + 1);

    OrtStatus *free_status = api->AllocatorFree(allocator, name);
    if (free_status != NULL) {
        return consume_status_error(api, free_status, err_buf, err_cap, "AllocatorFree");
    }
    return ORT_SHIM_OK;
}

static int require_int64_input(
    const OrtApi *api,
    const OrtSession *session,
    size_t index,
    const char *name,
    char *err_buf,
    size_t err_cap
) {
    OrtTypeInfo *type_info = NULL;
    OrtStatus *status = api->SessionGetInputTypeInfo(session, index, &type_info);
    if (status != NULL) {
        return consume_status_error(api, status, err_buf, err_cap, "SessionGetInputTypeInfo");
    }
    if (type_info == NULL) {
        set_err(err_buf, err_cap, "[E_MODEL] input '%s' has NULL type info", name);
        return ORT_SHIM_ERR_MODEL;
    }

    const OrtTensorTypeAndShapeInfo *tensor_info = NULL;
    status = api->CastTypeInfoToTensorInfo(type_info, &tensor_info);
    if (status != NULL) {
        int rc = consume_status_error(api, status, err_buf, err_cap, "CastTypeInfoToTensorInfo");
        api->ReleaseTypeInfo(type_info);
        return rc;
    }
    if (tensor_info == NULL) {
        api->ReleaseTypeInfo(type_info);
        set_err(err_buf, err_cap, "[E_MODEL] input '%s' is not a tensor", name);
        return ORT_SHIM_ERR_MODEL;
    }

    ONNXTensorElementDataType element_type = ONNX_TENSOR_ELEMENT_DATA_TYPE_UNDEFINED;
    status = api->GetTensorElementType(tensor_info, &element_type);
    api->ReleaseTypeInfo(type_info);
    if (status != NULL) {
        return consume_status_error(api, status, err_buf, err_cap, "GetTensorElementType");
    }
    if (element_type != ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64) {
        set_err(err_buf, err_cap, "[E_MODEL] input '%s' must be INT64", name);
        return ORT_SHIM_ERR_MODEL;
    }
    return ORT_SHIM_OK;
}

static int probe_inputs(OrtEmbedSession *session_state, char *err_buf, size_t err_cap) {
    const OrtApi *api = session_state->api;
    size_t input_count = 0;
    OrtStatus *status = api->SessionGetInputCount(session_state->session, &input_count);
    if (status != NULL) {
        return consume_status_error(api, status, err_buf, err_cap, "SessionGetInputCount");
    }
    if (input_count != 2 && input_count != 3) {
        set_err(
            err_buf,
            err_cap,
            "[E_MODEL] expected 2 or 3 inputs, got %zu",
            input_count
        );
        return ORT_SHIM_ERR_MODEL;
    }

    int seen_ids = 0;
    int seen_mask = 0;
    int seen_token_types = 0;
    for (size_t i = 0; i < input_count; ++i) {
        char name[ORT_SHIM_NAME_CAP];
        int rc = copy_io_name(
            api,
            session_state->session,
            0,
            i,
            name,
            sizeof(name),
            err_buf,
            err_cap
        );
        if (rc != ORT_SHIM_OK) {
            return rc;
        }
        rc = require_int64_input(api, session_state->session, i, name, err_buf, err_cap);
        if (rc != ORT_SHIM_OK) {
            return rc;
        }

        if (strcmp(name, "input_ids") == 0) {
            if (seen_ids) {
                set_err(err_buf, err_cap, "[E_MODEL] duplicate input_ids input");
                return ORT_SHIM_ERR_MODEL;
            }
            seen_ids = 1;
            memcpy(session_state->input_names[0], name, strlen(name) + 1);
        } else if (strcmp(name, "attention_mask") == 0) {
            if (seen_mask) {
                set_err(err_buf, err_cap, "[E_MODEL] duplicate attention_mask input");
                return ORT_SHIM_ERR_MODEL;
            }
            seen_mask = 1;
            memcpy(session_state->input_names[1], name, strlen(name) + 1);
        } else if (strcmp(name, "token_type_ids") == 0) {
            if (seen_token_types) {
                set_err(err_buf, err_cap, "[E_MODEL] duplicate token_type_ids input");
                return ORT_SHIM_ERR_MODEL;
            }
            seen_token_types = 1;
            memcpy(session_state->input_names[2], name, strlen(name) + 1);
        } else {
            set_err(
                err_buf,
                err_cap,
                "[E_MODEL] unsupported input name '%s' (expected input_ids, attention_mask, token_type_ids)",
                name
            );
            return ORT_SHIM_ERR_MODEL;
        }
    }

    if (input_count == 2) {
        if (!seen_ids || !seen_mask || seen_token_types) {
            set_err(
                err_buf,
                err_cap,
                "[E_MODEL] 2-input model must expose input_ids and attention_mask only"
            );
            return ORT_SHIM_ERR_MODEL;
        }
        session_state->has_token_type_ids = 0;
    } else {
        if (!seen_ids || !seen_mask || !seen_token_types) {
            set_err(
                err_buf,
                err_cap,
                "[E_MODEL] 3-input model must expose input_ids, attention_mask and token_type_ids"
            );
            return ORT_SHIM_ERR_MODEL;
        }
        session_state->has_token_type_ids = 1;
    }
    session_state->input_count = (int)input_count;
    return ORT_SHIM_OK;
}

static int probe_outputs(OrtEmbedSession *session_state, char *err_buf, size_t err_cap) {
    const OrtApi *api = session_state->api;
    size_t output_count = 0;
    OrtStatus *status = api->SessionGetOutputCount(session_state->session, &output_count);
    if (status != NULL) {
        return consume_status_error(api, status, err_buf, err_cap, "SessionGetOutputCount");
    }
    if (output_count == 0) {
        set_err(err_buf, err_cap, "[E_MODEL] model has no outputs");
        return ORT_SHIM_ERR_MODEL;
    }

    for (size_t i = 0; i < output_count; ++i) {
        char name[ORT_SHIM_NAME_CAP];
        int rc = copy_io_name(
            api,
            session_state->session,
            1,
            i,
            name,
            sizeof(name),
            err_buf,
            err_cap
        );
        if (rc != ORT_SHIM_OK) {
            return rc;
        }

        OrtTypeInfo *type_info = NULL;
        status = api->SessionGetOutputTypeInfo(session_state->session, i, &type_info);
        if (status != NULL) {
            return consume_status_error(api, status, err_buf, err_cap, "SessionGetOutputTypeInfo");
        }
        if (type_info == NULL) {
            set_err(err_buf, err_cap, "[E_MODEL] output '%s' has NULL type info", name);
            return ORT_SHIM_ERR_MODEL;
        }

        const OrtTensorTypeAndShapeInfo *tensor_info = NULL;
        status = api->CastTypeInfoToTensorInfo(type_info, &tensor_info);
        if (status != NULL) {
            int rc2 = consume_status_error(api, status, err_buf, err_cap, "CastTypeInfoToTensorInfo");
            api->ReleaseTypeInfo(type_info);
            return rc2;
        }
        if (tensor_info == NULL) {
            api->ReleaseTypeInfo(type_info);
            continue;
        }

        ONNXTensorElementDataType element_type = ONNX_TENSOR_ELEMENT_DATA_TYPE_UNDEFINED;
        status = api->GetTensorElementType(tensor_info, &element_type);
        if (status != NULL) {
            int rc2 = consume_status_error(api, status, err_buf, err_cap, "GetTensorElementType");
            api->ReleaseTypeInfo(type_info);
            return rc2;
        }
        if (element_type != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
            api->ReleaseTypeInfo(type_info);
            continue;
        }

        size_t rank = 0;
        status = api->GetDimensionsCount(tensor_info, &rank);
        if (status != NULL) {
            int rc2 = consume_status_error(api, status, err_buf, err_cap, "GetDimensionsCount");
            api->ReleaseTypeInfo(type_info);
            return rc2;
        }
        if (rank != 2 && rank != 3) {
            api->ReleaseTypeInfo(type_info);
            continue;
        }

        int64_t dims[3] = {0, 0, 0};
        status = api->GetDimensions(tensor_info, dims, rank);
        if (status != NULL) {
            int rc2 = consume_status_error(api, status, err_buf, err_cap, "GetDimensions");
            api->ReleaseTypeInfo(type_info);
            return rc2;
        }
        api->ReleaseTypeInfo(type_info);

        int64_t hidden_dim = (rank == 3) ? dims[2] : dims[1];
        if (hidden_dim > (int64_t)ORT_SHIM_MAX_DIM) {
            set_err(
                err_buf,
                err_cap,
                "[E_MODEL] output '%s' hidden dimension %lld exceeds supported limit %d",
                name,
                (long long)hidden_dim,
                ORT_SHIM_MAX_DIM
            );
            return ORT_SHIM_ERR_MODEL;
        }
        size_t stored_dim = hidden_dim > 0 ? (size_t)hidden_dim : 0;
        memcpy(session_state->output_name, name, strlen(name) + 1);
        session_state->output_rank = (int)rank;
        session_state->output_dim = stored_dim;
        return ORT_SHIM_OK;
    }

    set_err(err_buf, err_cap, "[E_MODEL] no float 2D/3D output tensor found");
    return ORT_SHIM_ERR_MODEL;
}

static void destroy_session_fields(OrtEmbedSession *session_state) {
    if (session_state == NULL) {
        return;
    }
    const OrtApi *api = session_state->api;
    if (api != NULL) {
        if (session_state->session != NULL && api->ReleaseSession != NULL) {
            api->ReleaseSession(session_state->session);
            session_state->session = NULL;
        }
        if (session_state->cpu_mem_info != NULL && api->ReleaseMemoryInfo != NULL) {
            api->ReleaseMemoryInfo(session_state->cpu_mem_info);
            session_state->cpu_mem_info = NULL;
        }
    }
    session_state->magic = 0;
    free(session_state);
}

void *ort_embed_create_session(
    const char *model_path,
    int intra_threads,
    char *err_buf,
    size_t err_cap
) {
    clear_err(err_buf, err_cap);
    if (model_path == NULL || model_path[0] == '\0') {
        set_err(err_buf, err_cap, "[E_INVALID_ARG] model_path is null or empty");
        return NULL;
    }

    int runtime_status = ensure_runtime(err_buf, err_cap);
    if (runtime_status != ORT_SHIM_OK) {
        return NULL;
    }

    if (intra_threads <= 0) {
        intra_threads = ORT_SHIM_DEFAULT_THREADS;
    }
    if (intra_threads > ORT_SHIM_MAX_THREADS) {
        intra_threads = ORT_SHIM_MAX_THREADS;
    }

    const OrtApi *api = g_api;
    OrtSessionOptions *options = NULL;
    OrtStatus *status = api->CreateSessionOptions(&options);
    if (status != NULL) {
        (void)consume_status_error(api, status, err_buf, err_cap, "CreateSessionOptions");
        return NULL;
    }
    if (options == NULL) {
        set_err(err_buf, err_cap, "[E_ORT] CreateSessionOptions returned NULL");
        return NULL;
    }

    status = api->SetSessionGraphOptimizationLevel(options, ORT_ENABLE_ALL);
    if (status != NULL) {
        (void)consume_status_error(api, status, err_buf, err_cap, "SetSessionGraphOptimizationLevel");
        api->ReleaseSessionOptions(options);
        return NULL;
    }
    status = api->SetIntraOpNumThreads(options, intra_threads);
    if (status != NULL) {
        (void)consume_status_error(api, status, err_buf, err_cap, "SetIntraOpNumThreads");
        api->ReleaseSessionOptions(options);
        return NULL;
    }

    OrtSession *ort_session = NULL;
    status = api->CreateSession(g_env, model_path, options, &ort_session);
    api->ReleaseSessionOptions(options);
    if (status != NULL) {
        (void)consume_status_error(api, status, err_buf, err_cap, "CreateSession");
        return NULL;
    }
    if (ort_session == NULL) {
        set_err(err_buf, err_cap, "[E_ORT] CreateSession returned NULL session");
        return NULL;
    }

    OrtEmbedSession *session_state = (OrtEmbedSession *)calloc(1, sizeof(*session_state));
    if (session_state == NULL) {
        api->ReleaseSession(ort_session);
        set_err(err_buf, err_cap, "[E_OOM] failed to allocate session state");
        return NULL;
    }
    session_state->magic = ORT_SHIM_SESSION_MAGIC;
    session_state->api = api;
    session_state->session = ort_session;

    status = api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &session_state->cpu_mem_info);
    if (status != NULL) {
        (void)consume_status_error(api, status, err_buf, err_cap, "CreateCpuMemoryInfo");
        destroy_session_fields(session_state);
        return NULL;
    }

    int probe_status = probe_inputs(session_state, err_buf, err_cap);
    if (probe_status == ORT_SHIM_OK) {
        probe_status = probe_outputs(session_state, err_buf, err_cap);
    }
    if (probe_status != ORT_SHIM_OK) {
        destroy_session_fields(session_state);
        return NULL;
    }
    return session_state;
}

void ort_embed_destroy_session(void *handle) {
    if (handle == NULL) {
        return;
    }
    OrtEmbedSession *session_state = (OrtEmbedSession *)handle;
    if (session_state->magic != ORT_SHIM_SESSION_MAGIC) {
        return;
    }
    destroy_session_fields(session_state);
}

int ort_embed_run(
    void *handle,
    const int64_t *input_ids,
    const int64_t *attention_mask,
    const int64_t *token_type_ids,
    size_t seq_len,
    int pooling_mode,
    float *out_vec,
    size_t out_cap,
    size_t *out_dim,
    char *err_buf,
    size_t err_cap
) {
    clear_err(err_buf, err_cap);
    if (out_dim != NULL) {
        *out_dim = 0;
    }
    if (handle == NULL) {
        set_err(err_buf, err_cap, "[E_INVALID_ARG] session handle is null");
        return ORT_SHIM_ERR_INVALID_ARG;
    }
    OrtEmbedSession *session_state = (OrtEmbedSession *)handle;
    if (session_state->magic != ORT_SHIM_SESSION_MAGIC || session_state->api == NULL ||
        session_state->session == NULL || session_state->cpu_mem_info == NULL) {
        set_err(err_buf, err_cap, "[E_INVALID_ARG] session handle is invalid");
        return ORT_SHIM_ERR_INVALID_ARG;
    }
    if (input_ids == NULL || attention_mask == NULL || out_vec == NULL || out_dim == NULL) {
        set_err(err_buf, err_cap, "[E_INVALID_ARG] input/output pointer is null");
        return ORT_SHIM_ERR_INVALID_ARG;
    }
    if (pooling_mode != 0 && pooling_mode != 1) {
        set_err(err_buf, err_cap, "[E_INVALID_ARG] pooling_mode must be 0 (CLS) or 1 (MEAN)");
        return ORT_SHIM_ERR_INVALID_ARG;
    }
    if (seq_len < 1) {
        seq_len = 1;
    }
    if (seq_len > ORT_SHIM_MAX_SEQ_LEN) {
        seq_len = ORT_SHIM_MAX_SEQ_LEN;
    }

    const OrtApi *api = session_state->api;
    OrtValue *inputs_owned[ORT_SHIM_MAX_INPUTS] = {NULL, NULL, NULL};
    OrtValue *output = NULL;
    OrtTensorTypeAndShapeInfo *shape_info = NULL;
    int64_t *zero_token_types = NULL;
    int result = ORT_SHIM_ERR_ORT;

    const int64_t shape[2] = {1, (int64_t)seq_len};
    const size_t data_len = seq_len * sizeof(int64_t);

    OrtStatus *status = api->CreateTensorWithDataAsOrtValue(
        session_state->cpu_mem_info,
        (void *)input_ids,
        data_len,
        shape,
        2,
        ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64,
        &inputs_owned[0]
    );
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "CreateTensor(input_ids)");
        goto cleanup;
    }

    status = api->CreateTensorWithDataAsOrtValue(
        session_state->cpu_mem_info,
        (void *)attention_mask,
        data_len,
        shape,
        2,
        ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64,
        &inputs_owned[1]
    );
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "CreateTensor(attention_mask)");
        goto cleanup;
    }

    if (session_state->has_token_type_ids) {
        const int64_t *token_values = token_type_ids;
        if (token_values == NULL) {
            zero_token_types = (int64_t *)calloc(seq_len, sizeof(int64_t));
            if (zero_token_types == NULL) {
                set_err(err_buf, err_cap, "[E_OOM] failed to allocate zero token_type_ids");
                result = ORT_SHIM_ERR_OUT_OF_MEMORY;
                goto cleanup;
            }
            token_values = zero_token_types;
        }
        status = api->CreateTensorWithDataAsOrtValue(
            session_state->cpu_mem_info,
            (void *)token_values,
            data_len,
            shape,
            2,
            ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64,
            &inputs_owned[2]
        );
        if (status != NULL) {
            result = consume_status_error(api, status, err_buf, err_cap, "CreateTensor(token_type_ids)");
            goto cleanup;
        }
    }

    const char *input_names[ORT_SHIM_MAX_INPUTS];
    const OrtValue *input_values[ORT_SHIM_MAX_INPUTS];
    for (int i = 0; i < session_state->input_count; ++i) {
        input_names[i] = session_state->input_names[i];
        input_values[i] = inputs_owned[i];
    }
    const char *output_names[1] = {session_state->output_name};
    OrtValue *outputs[1] = {NULL};

    status = api->Run(
        session_state->session,
        NULL,
        input_names,
        input_values,
        (size_t)session_state->input_count,
        output_names,
        1,
        outputs
    );
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "Run");
        goto cleanup;
    }
    output = outputs[0];
    if (output == NULL) {
        set_err(err_buf, err_cap, "[E_ORT] Run returned NULL output");
        goto cleanup;
    }

    status = api->GetTensorTypeAndShape(output, &shape_info);
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "GetTensorTypeAndShape");
        goto cleanup;
    }

    ONNXTensorElementDataType element_type = ONNX_TENSOR_ELEMENT_DATA_TYPE_UNDEFINED;
    status = api->GetTensorElementType(shape_info, &element_type);
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "GetTensorElementType");
        goto cleanup;
    }
    if (element_type != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
        set_err(err_buf, err_cap, "[E_INVALID_VECTOR] output tensor is not float32");
        result = ORT_SHIM_ERR_INVALID_VECTOR;
        goto cleanup;
    }

    size_t rank = 0;
    status = api->GetDimensionsCount(shape_info, &rank);
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "GetDimensionsCount");
        goto cleanup;
    }
    if (rank != 2 && rank != 3) {
        set_err(err_buf, err_cap, "[E_INVALID_VECTOR] output rank must be 2 or 3, got %zu", rank);
        result = ORT_SHIM_ERR_INVALID_VECTOR;
        goto cleanup;
    }

    int64_t dims[3] = {0, 0, 0};
    status = api->GetDimensions(shape_info, dims, rank);
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "GetDimensions");
        goto cleanup;
    }

    size_t token_count = 1;
    size_t hidden = 0;
    if (rank == 3) {
        if (dims[0] != 1) {
            set_err(err_buf, err_cap, "[E_INVALID_VECTOR] expected batch size 1, got %lld", (long long)dims[0]);
            result = ORT_SHIM_ERR_INVALID_VECTOR;
            goto cleanup;
        }
        if (dims[1] <= 0 || dims[2] <= 0 || (uint64_t)dims[1] < (uint64_t)seq_len) {
            set_err(
                err_buf,
                err_cap,
                "[E_INVALID_VECTOR] invalid 3D output shape [%lld, %lld, %lld] for seq_len %zu",
                (long long)dims[0],
                (long long)dims[1],
                (long long)dims[2],
                seq_len
            );
            result = ORT_SHIM_ERR_INVALID_VECTOR;
            goto cleanup;
        }
        token_count = (size_t)dims[1];
        hidden = (size_t)dims[2];
    } else {
        if (dims[0] != 1 || dims[1] <= 0) {
            set_err(
                err_buf,
                err_cap,
                "[E_INVALID_VECTOR] invalid 2D output shape [%lld, %lld]",
                (long long)dims[0],
                (long long)dims[1]
            );
            result = ORT_SHIM_ERR_INVALID_VECTOR;
            goto cleanup;
        }
        hidden = (size_t)dims[1];
    }

    if (hidden == 0 || hidden > ORT_SHIM_MAX_DIM) {
        set_err(err_buf, err_cap, "[E_INVALID_VECTOR] hidden dimension %zu is out of range", hidden);
        result = ORT_SHIM_ERR_INVALID_VECTOR;
        goto cleanup;
    }
    if (token_count == 0 || token_count > ORT_SHIM_MAX_OUTPUT_TOKENS) {
        set_err(err_buf, err_cap, "[E_INVALID_VECTOR] token count %zu is out of range", token_count);
        result = ORT_SHIM_ERR_INVALID_VECTOR;
        goto cleanup;
    }
    if (token_count > SIZE_MAX / hidden) {
        set_err(err_buf, err_cap, "[E_INVALID_VECTOR] output tensor size overflow");
        result = ORT_SHIM_ERR_INVALID_VECTOR;
        goto cleanup;
    }
    *out_dim = hidden;
    if (out_cap < hidden) {
        set_err(
            err_buf,
            err_cap,
            "[E_BUFFER_TOO_SMALL] output dimension %zu exceeds buffer capacity %zu",
            hidden,
            out_cap
        );
        result = ORT_SHIM_ERR_BUFFER_TOO_SMALL;
        goto cleanup;
    }

    size_t element_count = 0;
    status = api->GetTensorShapeElementCount(shape_info, &element_count);
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "GetTensorShapeElementCount");
        goto cleanup;
    }
    if (element_count < token_count * hidden) {
        set_err(err_buf, err_cap, "[E_INVALID_VECTOR] output tensor element count is too small");
        result = ORT_SHIM_ERR_INVALID_VECTOR;
        goto cleanup;
    }

    void *raw_data = NULL;
    status = api->GetTensorMutableData(output, &raw_data);
    if (status != NULL) {
        result = consume_status_error(api, status, err_buf, err_cap, "GetTensorMutableData");
        goto cleanup;
    }
    if (raw_data == NULL) {
        set_err(err_buf, err_cap, "[E_INVALID_VECTOR] output tensor data is NULL");
        result = ORT_SHIM_ERR_INVALID_VECTOR;
        goto cleanup;
    }
    const float *source = (const float *)raw_data;

    if (pooling_mode == 0 || rank == 2) {
        for (size_t d = 0; d < hidden; ++d) {
            float value = source[d];
            if (!isfinite(value)) {
                set_err(err_buf, err_cap, "[E_INVALID_VECTOR] output contains non-finite value");
                result = ORT_SHIM_ERR_INVALID_VECTOR;
                goto cleanup;
            }
            out_vec[d] = value;
        }
    } else {
        double total_weight = 0.0;
        for (size_t i = 0; i < seq_len; ++i) {
            if (attention_mask[i] < 0) {
                set_err(err_buf, err_cap, "[E_INVALID_ARG] attention_mask contains negative value");
                result = ORT_SHIM_ERR_INVALID_ARG;
                goto cleanup;
            }
            total_weight += (double)attention_mask[i];
        }
        if (!(total_weight > 0.0) || !isfinite(total_weight)) {
            set_err(err_buf, err_cap, "[E_INVALID_ARG] attention_mask has zero or non-finite weight");
            result = ORT_SHIM_ERR_INVALID_ARG;
            goto cleanup;
        }
        for (size_t d = 0; d < hidden; ++d) {
            double sum = 0.0;
            for (size_t i = 0; i < seq_len; ++i) {
                double weight = (double)attention_mask[i];
                if (weight == 0.0) {
                    continue;
                }
                float value = source[i * hidden + d];
                if (!isfinite(value)) {
                    set_err(err_buf, err_cap, "[E_INVALID_VECTOR] output contains non-finite value");
                    result = ORT_SHIM_ERR_INVALID_VECTOR;
                    goto cleanup;
                }
                sum += (double)value * weight;
            }
            double mean = sum / total_weight;
            if (!isfinite(mean)) {
                set_err(err_buf, err_cap, "[E_INVALID_VECTOR] pooled value is non-finite");
                result = ORT_SHIM_ERR_INVALID_VECTOR;
                goto cleanup;
            }
            out_vec[d] = (float)mean;
        }
    }
    result = ORT_SHIM_OK;

cleanup:
    if (shape_info != NULL && api->ReleaseTensorTypeAndShapeInfo != NULL) {
        api->ReleaseTensorTypeAndShapeInfo(shape_info);
    }
    if (output != NULL && api->ReleaseValue != NULL) {
        api->ReleaseValue(output);
    }
    for (int i = 0; i < ORT_SHIM_MAX_INPUTS; ++i) {
        if (inputs_owned[i] != NULL && api->ReleaseValue != NULL) {
            api->ReleaseValue(inputs_owned[i]);
        }
    }
    free(zero_token_types);
    return result;
}
