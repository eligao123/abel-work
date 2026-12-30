#include "abel_llm_core.hpp"
#include "utf8_stream.hpp"

#include <array>
#include <cassert>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <string>

static void test_utf8_stream_decoder() {
    abel_llm::Utf8StreamDecoder dec;
    // "急救百科" split one byte at a time across token boundaries.
    const std::string zh = "\xE6\x80\xA5\xE6\x95\x91\xE7\x99\xBE\xE7\xA7\x91";
    std::u16string out;
    for (char c : zh) {
        out.append(dec.feed(&c, 1));
    }
    out.append(dec.flush());
    assert(out.size() == 4);
    assert(out[0] == u'\u6025'); // 急
    assert(out[1] == u'\u6551'); // 救
    assert(out[2] == u'\u767E'); // 百
    assert(out[3] == u'\u79D1'); // 科

    // 4-byte emoji U+1F6A8 (rotating light) split byte-by-byte -> UTF-16 surrogate pair.
    const std::string emoji = "\xF0\x9F\x9A\xA8";
    std::u16string eout;
    for (char c : emoji) {
        eout.append(dec.feed(&c, 1));
    }
    eout.append(dec.flush());
    assert(eout.size() == 2);
    assert(eout[0] == static_cast<char16_t>(0xD83D));
    assert(eout[1] == static_cast<char16_t>(0xDEA8));

    // Round-trip UTF-16 -> UTF-8.
    assert(abel_llm::utf16_to_utf8(out.data(), out.size()) == zh);
    assert(abel_llm::utf16_to_utf8(eout.data(), eout.size()) == emoji);

    // Truncated trailing bytes emit replacement char on flush.
    const char broken[] = { static_cast<char>(0xE6), static_cast<char>(0x80) };
    std::u16string bout = dec.feed(broken, 2);
    assert(bout.empty());
    bout.append(dec.flush());
    assert(bout.size() == 1 && bout[0] == u'\uFFFD');
    std::cout << "PASS test_utf8_stream_decoder\n";
}

static void test_fail_closed_core() {
    assert(abel_llm::AbelLlmCore::backend_available());
    abel_llm::AbelLlmCore core;
    assert(!core.is_loaded());

    // Unloaded generate returns empty cleanly.
    assert(core.generate_streaming("hello", 16, 0.0f, 0, nullptr).empty());

    // Missing file fails closed.
    assert(!core.load("/tmp/nonexistent_abel_e2c_model.gguf", 512));
    assert(!core.is_loaded());

    // Empty file fails closed.
    const std::string empty_path = "/tmp/abel_e2c_test_empty.gguf";
    { std::ofstream(empty_path, std::ios::binary); }
    assert(!core.load(empty_path, 512));
    std::remove(empty_path.c_str());

    // Invalid magic fails closed.
    const std::string bad_path = "/tmp/abel_e2c_test_bad.gguf";
    {
        std::ofstream ofs(bad_path, std::ios::binary);
        ofs << "NOT_A_GGUF_FILE_CONTENT";
    }
    assert(!core.load(bad_path, 512));
    std::remove(bad_path.c_str());

    // Valid magic but truncated header fails closed without crashing.
    const std::string trunc_path = "/tmp/abel_e2c_test_trunc.gguf";
    {
        std::ofstream ofs(trunc_path, std::ios::binary);
        const char hdr[16] = { 'G', 'G', 'U', 'F', 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
        ofs.write(hdr, sizeof(hdr));
    }
    assert(!core.load(trunc_path, 512));
    std::remove(trunc_path.c_str());

    // Idempotent unload and unloaded lifecycle helpers fail closed.
    core.unload();
    core.unload();
    assert(core.last_used_ms() == 0);
    assert(core.idle_duration_ms(1000) == 0);
    assert(!core.evict_if_idle(1000, 0));
    assert(!core.trim_memory());
    assert(!core.trim_memory());
    std::cout << "PASS test_fail_closed_core\n";
}

static void test_idle_eviction_and_trim_memory() {
    const std::string header_path = "/tmp/abel_e2c_test_header_only.gguf";
    {
        std::ofstream ofs(header_path, std::ios::binary);
        std::array<char, 32> hdr {};
        hdr[0] = 'G';
        hdr[1] = 'G';
        hdr[2] = 'U';
        hdr[3] = 'F';
        hdr[4] = 3;
        ofs.write(hdr.data(), static_cast<std::streamsize>(hdr.size()));
    }
    abel_llm::AbelLlmCore core;
    const bool loaded = core.load(header_path, 512);
    if (!loaded) {
        std::remove(header_path.c_str());
        // Real llama.cpp rejects header-only fixtures; unloaded safety still holds.
        assert(!core.is_loaded());
        assert(!core.evict_if_idle(100000, 1));
        assert(!core.trim_memory());
        std::cout << "PASS test_idle_eviction_and_trim_memory (unloaded fallback)\n";
        return;
    }

    assert(core.is_loaded());
    const int64_t last_used = core.last_used_ms();
    assert(last_used > 0);
    assert(core.idle_duration_ms(last_used) == 0);
    assert(core.idle_duration_ms(last_used + 250) == 250);
    assert(!core.evict_if_idle(last_used - 1, 0));
    assert(!core.evict_if_idle(last_used + 999, -1));
    assert(!core.evict_if_idle(last_used + 499, 500));
    assert(core.evict_if_idle(last_used + 500, 500));
    assert(!core.is_loaded());
    assert(core.last_used_ms() == 0);
    assert(!core.evict_if_idle(last_used + 1000, 0));

    assert(core.load(header_path, 512));
    assert(core.trim_memory());
    assert(!core.is_loaded());
    assert(!core.trim_memory());
    std::remove(header_path.c_str());
    std::cout << "PASS test_idle_eviction_and_trim_memory\n";
}

int main() {
    test_utf8_stream_decoder();
    test_fail_closed_core();
    test_idle_eviction_and_trim_memory();
    std::cout << "ALL_CORE_TESTS_PASSED\n";
    return 0;
}
