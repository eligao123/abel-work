#pragma once

#include <cstdint>
#include <functional>
#include <mutex>
#include <string>

struct llama_model;
struct llama_context;
struct llama_vocab;

namespace abel_llm {

/**
 * Single-resident, mutex-guarded CPU llama.cpp session.
 * All public methods fail closed and never throw across the JNI boundary.
 */
class AbelLlmCore {
public:
    static constexpr int32_t kMinContextTokens = 512;
    static constexpr int32_t kMaxContextTokens = 4096;
    static constexpr int32_t kBatchSize = 512;
    static constexpr int32_t kUBatchSize = 256;

    using ChunkCallback = std::function<bool(const std::u16string& utf16_chunk)>;

    AbelLlmCore() = default;
    ~AbelLlmCore();

    AbelLlmCore(const AbelLlmCore&) = delete;
    AbelLlmCore& operator=(const AbelLlmCore&) = delete;

    static bool backend_available();
    static bool has_valid_gguf_header(const std::string& model_path);

    bool load(const std::string& model_path, int32_t context_tokens);
    void unload();
    bool is_loaded() const;
    int64_t last_used_ms() const;
    int64_t idle_duration_ms(int64_t now_ms) const;
    bool evict_if_idle(int64_t now_ms, int64_t max_idle_ms);
    bool trim_memory();

    std::u16string generate_streaming(
        const std::string& prompt_utf8,
        int32_t max_tokens,
        float temperature,
        int64_t deadline_nanos,
        const ChunkCallback& on_chunk);

private:
    void unload_locked();
    static bool past_deadline(int64_t deadline_nanos);

    mutable std::mutex mutex_;
    llama_model* model_ = nullptr;
    llama_context* ctx_ = nullptr;
    const llama_vocab* vocab_ = nullptr;
    int32_t n_ctx_ = 0;
    int64_t last_used_ms_ = 0;
};

} // namespace abel_llm
