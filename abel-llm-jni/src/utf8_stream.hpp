#pragma once

#include <cstdint>
#include <string>

namespace abel_llm {

/**
 * Incremental UTF-8 to UTF-16 streaming decoder.
 * Buffers incomplete multi-byte UTF-8 sequences across token boundaries and
 * emits valid UTF-16 code units (including surrogate pairs for code points
 * above U+FFFF) so JNI callers never pass partial or 4-byte UTF-8 to NewStringUTF.
 */
class Utf8StreamDecoder {
public:
    std::u16string feed(const char* data, std::size_t len) {
        std::u16string out;
        out.reserve(len);
        for (std::size_t i = 0; i < len; ++i) {
            const uint8_t b = static_cast<uint8_t>(data[i]);
            if (expected_ == 0) {
                if (b < 0x80) {
                    out.push_back(static_cast<char16_t>(b));
                } else if ((b & 0xE0) == 0xC0) {
                    codepoint_ = b & 0x1F;
                    expected_ = 1;
                    min_cp_ = 0x80;
                } else if ((b & 0xF0) == 0xE0) {
                    codepoint_ = b & 0x0F;
                    expected_ = 2;
                    min_cp_ = 0x800;
                } else if ((b & 0xF8) == 0xF0) {
                    codepoint_ = b & 0x07;
                    expected_ = 3;
                    min_cp_ = 0x10000;
                } else {
                    out.push_back(u'\uFFFD');
                }
            } else if ((b & 0xC0) == 0x80) {
                codepoint_ = (codepoint_ << 6) | (b & 0x3F);
                --expected_;
                if (expected_ == 0) {
                    append_codepoint(out, codepoint_, min_cp_);
                    codepoint_ = 0;
                    min_cp_ = 0;
                }
            } else {
                // Broken continuation sequence: emit replacement char and re-process byte.
                out.push_back(u'\uFFFD');
                codepoint_ = 0;
                expected_ = 0;
                min_cp_ = 0;
                --i;
            }
        }
        return out;
    }

    std::u16string flush() {
        std::u16string out;
        if (expected_ > 0) {
            out.push_back(u'\uFFFD');
            codepoint_ = 0;
            expected_ = 0;
            min_cp_ = 0;
        }
        return out;
    }

private:
    static void append_codepoint(std::u16string& out, uint32_t cp, uint32_t min_cp) {
        if (cp < min_cp || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            out.push_back(u'\uFFFD');
            return;
        }
        if (cp <= 0xFFFF) {
            out.push_back(static_cast<char16_t>(cp));
        } else {
            const uint32_t v = cp - 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 | (v >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 | (v & 0x3FF)));
        }
    }

    uint32_t codepoint_ = 0;
    uint32_t min_cp_ = 0;
    int expected_ = 0;
};

/** Encodes valid UTF-16 code units (including surrogate pairs) into standard UTF-8. */
inline std::string utf16_to_utf8(const char16_t* data, std::size_t len) {
    std::string out;
    out.reserve(len * 2);
    for (std::size_t i = 0; i < len; ++i) {
        uint32_t cp = data[i];
        if (cp >= 0xD800 && cp <= 0xDBFF) {
            if (i + 1 < len) {
                const uint32_t low = data[i + 1];
                if (low >= 0xDC00 && low <= 0xDFFF) {
                    cp = 0x10000 + (((cp - 0xD800) << 10) | (low - 0xDC00));
                    ++i;
                } else {
                    cp = 0xFFFD;
                }
            } else {
                cp = 0xFFFD;
            }
        } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
            cp = 0xFFFD;
        }

        if (cp <= 0x7F) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FF) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    return out;
}

} // namespace abel_llm
