#include "abel_llm_core.hpp"
#include "utf8_stream.hpp"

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

    // Idempotent unload.
    core.unload();
    core.unload();
    std::cout << "PASS test_fail_closed_core\n";
}

int main() {
    test_utf8_stream_decoder();
    test_fail_closed_core();
    std::cout << "ALL_CORE_TESTS_PASSED\n";
    return 0;
}
