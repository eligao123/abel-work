#pragma once

// Minimal llama.cpp declarations used only when the offline unit-test build has
// no real llama.h include directory on its compiler search path.

#include <cstddef>
#include <cstdint>
#include <cstdio>

#define LLAMA_DEFAULT_SEED 0xFFFFFFFFu

typedef int32_t llama_pos;
typedef int32_t llama_token;
typedef int32_t llama_seq_id;
typedef void* llama_memory_t;

enum ggml_log_level {
    GGML_LOG_LEVEL_NONE = 0,
};
typedef void (*ggml_log_callback)(enum ggml_log_level level, const char* text, void* user_data);

enum llama_load_mode {
    LLAMA_LOAD_MODE_MMAP = 1,
};

struct llama_model {
    int dummy;
};
struct llama_context {
    int dummy;
};
struct llama_vocab {
    int dummy;
};
struct llama_sampler {
    int dummy;
};

struct llama_model_params {
    int32_t n_gpu_layers = 0;
    enum llama_load_mode load_mode = LLAMA_LOAD_MODE_MMAP;
};

struct llama_context_params {
    uint32_t n_ctx = 0;
    uint32_t n_batch = 0;
    uint32_t n_ubatch = 0;
    int32_t n_threads = 0;
    int32_t n_threads_batch = 0;
    bool no_perf = false;
};

struct llama_batch {
    int32_t n_tokens = 0;
    llama_token* token = nullptr;
    float* embd = nullptr;
    llama_pos* pos = nullptr;
    int32_t* n_seq_id = nullptr;
    llama_seq_id** seq_id = nullptr;
    int8_t* logits = nullptr;
};

struct llama_sampler_chain_params {
    bool no_perf = false;
};

inline llama_model_params llama_model_default_params() { return {}; }
inline llama_context_params llama_context_default_params() { return {}; }
inline llama_sampler_chain_params llama_sampler_chain_default_params() { return {}; }

inline void llama_log_set(ggml_log_callback, void*) {}
inline void llama_backend_init() {}

inline llama_model* llama_model_load_from_file(const char* path, llama_model_params) {
    if (path == nullptr) {
        return nullptr;
    }
    FILE* file = std::fopen(path, "rb");
    if (file == nullptr) {
        return nullptr;
    }
    char header[8] = {};
    const std::size_t read = std::fread(header, 1, sizeof(header), file);
    std::fseek(file, 0, SEEK_END);
    const long size = std::ftell(file);
    std::fclose(file);
    if (read != sizeof(header) || size < 32) {
        return nullptr;
    }
    if (header[0] != 'G' || header[1] != 'G' || header[2] != 'U' || header[3] != 'F') {
        return nullptr;
    }
    static llama_model model{0};
    return &model;
}

inline const llama_vocab* llama_model_get_vocab(const llama_model* model) {
    if (model == nullptr) {
        return nullptr;
    }
    static llama_vocab vocab{0};
    return &vocab;
}

inline void llama_model_free(llama_model*) {}

inline llama_context* llama_init_from_model(llama_model* model, llama_context_params) {
    if (model == nullptr) {
        return nullptr;
    }
    static llama_context context{0};
    return &context;
}

inline void llama_free(llama_context*) {}
inline llama_memory_t llama_get_memory(const llama_context*) { return nullptr; }
inline void llama_memory_clear(llama_memory_t, bool) {}

inline llama_batch llama_batch_init(int32_t, int32_t, int32_t) { return {}; }
inline void llama_batch_free(llama_batch) {}
inline int32_t llama_decode(llama_context*, llama_batch) { return 0; }

inline bool llama_vocab_is_eog(const llama_vocab*, llama_token) { return true; }

inline int32_t llama_tokenize(
    const llama_vocab*, const char*, int32_t, llama_token*, int32_t, bool, bool) {
    return 0;
}

inline int32_t llama_token_to_piece(
    const llama_vocab*, llama_token, char*, int32_t, int32_t, bool) {
    return 0;
}

inline llama_sampler* llama_sampler_chain_init(llama_sampler_chain_params) {
    static llama_sampler sampler{0};
    return &sampler;
}

inline void llama_sampler_chain_add(llama_sampler*, llama_sampler*) {}
inline llama_sampler* llama_sampler_init_greedy() { return nullptr; }
inline llama_sampler* llama_sampler_init_top_k(int32_t) { return nullptr; }
inline llama_sampler* llama_sampler_init_top_p(float, std::size_t) { return nullptr; }
inline llama_sampler* llama_sampler_init_temp(float) { return nullptr; }
inline llama_sampler* llama_sampler_init_dist(uint32_t) { return nullptr; }
inline llama_token llama_sampler_sample(llama_sampler*, llama_context*, int32_t) { return 0; }
inline void llama_sampler_free(llama_sampler*) {}