#include "abel_llm_core.hpp"
#include "utf8_stream.hpp"

#if __has_include("llama.h")
#include "llama.h"
#else
#include "llama_stub.hpp"
#endif

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdio>
#include <ctime>
#include <fstream>
#include <thread>
#include <vector>

namespace abel_llm {
namespace {

void quiet_log_callback(ggml_log_level /*level*/, const char* /*text*/, void* /*user_data*/) {
    // Suppress noisy upstream stdout/stderr logs in production Android runtime.
}

void ensure_backend_initialized() {
    static std::once_flag init_flag;
    std::call_once(init_flag, []() {
        llama_log_set(quiet_log_callback, nullptr);
        llama_backend_init();
    });
}

int32_t clamp_int(int32_t val, int32_t lo, int32_t hi) {
    return std::max(lo, std::min(val, hi));
}

int64_t monotonic_nanos() {
    struct timespec ts {};
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

int64_t monotonic_millis() {
    return monotonic_nanos() / 1000000LL;
}

struct LastUsedGuard {
    int64_t& last_used_ms;
    ~LastUsedGuard() {
        last_used_ms = monotonic_millis();
    }
};

int32_t choose_threads(bool for_batch) {
    const unsigned hw = std::thread::hardware_concurrency();
    const int32_t cores = hw == 0 ? 4 : static_cast<int32_t>(hw);
    if (for_batch) {
        return clamp_int(cores, 2, 6);
    }
    return clamp_int(cores / 2, 2, 4);
}

std::vector<llama_token> tokenize_prompt(
    const llama_vocab* vocab,
    const std::string& prompt_utf8,
    int32_t max_prompt_tokens) {
    if (vocab == nullptr || prompt_utf8.empty() || max_prompt_tokens <= 0) {
        return {};
    }
    const int32_t approx = static_cast<int32_t>(prompt_utf8.size()) + 16;
    std::vector<llama_token> tokens(static_cast<std::size_t>(std::max(approx, 64)));
    int32_t n = llama_tokenize(
        vocab,
        prompt_utf8.c_str(),
        static_cast<int32_t>(prompt_utf8.size()),
        tokens.data(),
        static_cast<int32_t>(tokens.size()),
        true,
        true);
    if (n < 0) {
        const int32_t needed = -n;
        tokens.resize(static_cast<std::size_t>(needed));
        n = llama_tokenize(
            vocab,
            prompt_utf8.c_str(),
            static_cast<int32_t>(prompt_utf8.size()),
            tokens.data(),
            static_cast<int32_t>(tokens.size()),
            true,
            true);
    }
    if (n <= 0) {
        return {};
    }
    tokens.resize(static_cast<std::size_t>(n));
    if (static_cast<int32_t>(tokens.size()) > max_prompt_tokens) {
        // Keep the tail of the prompt so user question & assistant cue remain intact.
        const std::size_t drop = tokens.size() - static_cast<std::size_t>(max_prompt_tokens);
        tokens.erase(tokens.begin(), tokens.begin() + static_cast<std::ptrdiff_t>(drop));
    }
    return tokens;
}

} // namespace

AbelLlmCore::~AbelLlmCore() {
    unload();
}

bool AbelLlmCore::backend_available() {
    ensure_backend_initialized();
    return true;
}

bool AbelLlmCore::has_valid_gguf_header(const std::string& model_path) {
    if (model_path.empty()) {
        return false;
    }
    std::ifstream ifs(model_path, std::ios::binary);
    if (!ifs.is_open()) {
        return false;
    }
    std::array<char, 8> header {};
    ifs.read(header.data(), static_cast<std::streamsize>(header.size()));
    if (ifs.gcount() < static_cast<std::streamsize>(header.size())) {
        return false;
    }
    return header[0] == 'G' && header[1] == 'G' && header[2] == 'U' && header[3] == 'F';
}

bool AbelLlmCore::past_deadline(int64_t deadline_nanos) {
    if (deadline_nanos <= 0) {
        return false;
    }
    return monotonic_nanos() > deadline_nanos;
}

bool AbelLlmCore::load(const std::string& model_path, int32_t context_tokens) {
    ensure_backend_initialized();
    std::lock_guard<std::mutex> guard(mutex_);
    unload_locked();

    if (!has_valid_gguf_header(model_path)) {
        return false;
    }

    const int32_t clamped_ctx = clamp_int(context_tokens, kMinContextTokens, kMaxContextTokens);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP;

    llama_model* loaded_model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (loaded_model == nullptr) {
        return false;
    }

    const llama_vocab* loaded_vocab = llama_model_get_vocab(loaded_model);
    if (loaded_vocab == nullptr) {
        llama_model_free(loaded_model);
        return false;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(clamped_ctx);
    cparams.n_batch = static_cast<uint32_t>(std::min(kBatchSize, clamped_ctx));
    cparams.n_ubatch = static_cast<uint32_t>(std::min(kUBatchSize, clamped_ctx));
    cparams.n_threads = choose_threads(false);
    cparams.n_threads_batch = choose_threads(true);
    cparams.no_perf = true;

    llama_context* loaded_ctx = llama_init_from_model(loaded_model, cparams);
    if (loaded_ctx == nullptr) {
        llama_model_free(loaded_model);
        return false;
    }

    model_ = loaded_model;
    ctx_ = loaded_ctx;
    vocab_ = loaded_vocab;
    n_ctx_ = clamped_ctx;
    last_used_ms_ = monotonic_millis();
    return true;
}

void AbelLlmCore::unload() {
    std::lock_guard<std::mutex> guard(mutex_);
    unload_locked();
}

void AbelLlmCore::unload_locked() {
    if (ctx_ != nullptr) {
        llama_free(ctx_);
        ctx_ = nullptr;
    }
    if (model_ != nullptr) {
        llama_model_free(model_);
        model_ = nullptr;
    }
    vocab_ = nullptr;
    n_ctx_ = 0;
    last_used_ms_ = 0;
}

bool AbelLlmCore::is_loaded() const {
    std::lock_guard<std::mutex> guard(mutex_);
    return model_ != nullptr && ctx_ != nullptr && vocab_ != nullptr;
}

int64_t AbelLlmCore::last_used_ms() const {
    std::lock_guard<std::mutex> guard(mutex_);
    if (model_ == nullptr || ctx_ == nullptr || vocab_ == nullptr) {
        return 0;
    }
    return last_used_ms_;
}

int64_t AbelLlmCore::idle_duration_ms(int64_t now_ms) const {
    std::lock_guard<std::mutex> guard(mutex_);
    if (model_ == nullptr || ctx_ == nullptr || vocab_ == nullptr ||
        now_ms <= last_used_ms_) {
        return 0;
    }
    return now_ms - last_used_ms_;
}

bool AbelLlmCore::evict_if_idle(int64_t now_ms, int64_t max_idle_ms) {
    std::lock_guard<std::mutex> guard(mutex_);
    if (model_ == nullptr || ctx_ == nullptr || vocab_ == nullptr ||
        max_idle_ms < 0 || now_ms < last_used_ms_) {
        return false;
    }
    const uint64_t idle_ms = static_cast<uint64_t>(now_ms - last_used_ms_);
    if (idle_ms < static_cast<uint64_t>(max_idle_ms)) {
        return false;
    }
    unload_locked();
    return true;
}

bool AbelLlmCore::trim_memory() {
    std::lock_guard<std::mutex> guard(mutex_);
    const bool had_resources =
        model_ != nullptr || ctx_ != nullptr || vocab_ != nullptr;
    unload_locked();
    return had_resources;
}

std::u16string AbelLlmCore::generate_streaming(
    const std::string& prompt_utf8,
    int32_t max_tokens,
    float temperature,
    int64_t deadline_nanos,
    const ChunkCallback& on_chunk) {
    std::lock_guard<std::mutex> guard(mutex_);
    if (model_ == nullptr || ctx_ == nullptr || vocab_ == nullptr) {
        return {};
    }
    last_used_ms_ = monotonic_millis();
    LastUsedGuard touch_on_exit{last_used_ms_};
    if (past_deadline(deadline_nanos)) {
        return {};
    }

    const int32_t safe_max_tokens = clamp_int(max_tokens, 1, std::max(1, n_ctx_ - 16));
    const int32_t max_prompt_tokens = std::max(16, n_ctx_ - 16);
    std::vector<llama_token> prompt_tokens = tokenize_prompt(vocab_, prompt_utf8, max_prompt_tokens);
    if (prompt_tokens.empty()) {
        return {};
    }

    // Clear KV cache / memory before every independent generation call.
    llama_memory_clear(llama_get_memory(ctx_), true);

    const int32_t batch_cap = static_cast<int32_t>(std::min(kBatchSize, n_ctx_));
    llama_batch batch = llama_batch_init(batch_cap, 0, 1);

    // Chunked prefill so long RAG prompts never overflow n_batch.
    std::size_t pos = 0;
    while (pos < prompt_tokens.size()) {
        if (past_deadline(deadline_nanos)) {
            llama_batch_free(batch);
            return {};
        }
        const std::size_t chunk = std::min(static_cast<std::size_t>(batch_cap), prompt_tokens.size() - pos);
        batch.n_tokens = static_cast<int32_t>(chunk);
        for (std::size_t i = 0; i < chunk; ++i) {
            batch.token[i] = prompt_tokens[pos + i];
            batch.pos[i] = static_cast<llama_pos>(pos + i);
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = 0;
            batch.logits[i] = (pos + i + 1 == prompt_tokens.size()) ? 1 : 0;
        }
        if (llama_decode(ctx_, batch) != 0) {
            llama_batch_free(batch);
            return {};
        }
        pos += chunk;
    }

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    Utf8StreamDecoder decoder;
    std::u16string accumulated;
    std::array<char, 256> piece_buf {};
    int32_t n_cur = static_cast<int32_t>(prompt_tokens.size());

    for (int32_t step = 0; step < safe_max_tokens; ++step) {
        if (past_deadline(deadline_nanos) || n_cur >= n_ctx_) {
            break;
        }
        const llama_token next_tok = llama_sampler_sample(smpl, ctx_, -1);
        if (llama_vocab_is_eog(vocab_, next_tok)) {
            break;
        }

        int32_t piece_len = llama_token_to_piece(
            vocab_, next_tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, true);
        if (piece_len > 0) {
            std::u16string chunk = decoder.feed(piece_buf.data(), static_cast<std::size_t>(piece_len));
            if (!chunk.empty()) {
                accumulated.append(chunk);
                if (on_chunk && !on_chunk(chunk)) {
                    break;
                }
            }
        } else if (piece_len < 0) {
            std::vector<char> large_buf(static_cast<std::size_t>(-piece_len));
            piece_len = llama_token_to_piece(
                vocab_, next_tok, large_buf.data(), static_cast<int32_t>(large_buf.size()), 0, true);
            if (piece_len > 0) {
                std::u16string chunk = decoder.feed(large_buf.data(), static_cast<std::size_t>(piece_len));
                if (!chunk.empty()) {
                    accumulated.append(chunk);
                    if (on_chunk && !on_chunk(chunk)) {
                        break;
                    }
                }
            }
        }

        batch.n_tokens = 1;
        batch.token[0] = next_tok;
        batch.pos[0] = n_cur;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = 1;
        if (llama_decode(ctx_, batch) != 0) {
            break;
        }
        ++n_cur;
    }

    std::u16string tail = decoder.flush();
    if (!tail.empty()) {
        accumulated.append(tail);
        if (on_chunk) {
            on_chunk(tail);
        }
    }

    llama_sampler_free(smpl);
    llama_batch_free(batch);
    return accumulated;
}

} // namespace abel_llm
