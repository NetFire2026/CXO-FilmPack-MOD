// Shared JSON string escaping for JNI metadata payloads.
//
// A-1 (2026-12-20 audit): the previous per-TU jsonSafe()/json() helpers copied
// every byte >= 0x20 verbatim. The returned metadata then reaches
// JNIEnv::NewStringUTF, which requires Modified UTF-8; a camera or profile
// string carrying arbitrary invalid bytes (vendor-encoded Shift/JIS model
// names inside the RAW IFD, corrupted DNG profile tag) made ART abort the
// process. Sanitising here keeps every JNI string well-formed: the escaped
// output is pure ASCII, so it is valid Modified UTF-8 by construction.
#ifndef CXO_JSON_UTF8_H
#define CXO_JSON_UTF8_H

#include <string>

namespace cxo_json {

// Escapes a byte string for a JSON string literal and sanitises it for
// NewStringUTF. The result contains only printable ASCII:
//   - `"` and `\` are backslash-escaped; the short control escapes (\b \f \n
//     \r \t) and any other byte < 0x20 become \u00XX;
//   - bytes >= 0x80 must form a well-formed UTF-8 sequence (no overlongs, no
//     UTF-16 surrogates, max U+10FFFF). Well-formed sequences are re-emitted as
//     \uXXXX (surrogate pairs above U+FFFF), which a JSON parser turns back
//     into the original text; each byte of an ill-formed sequence becomes `?`.
// The input is read up to the first NUL byte; a nullptr is treated as "".
inline std::string escape(const char *input) {
    static const char kHex[] = "0123456789abcdef";
    std::string result;
    if (input == nullptr) return result;
    result.reserve(64);
    const auto *p = reinterpret_cast<const unsigned char *>(input);
    const auto appendUnit = [&result](unsigned unit) {
        result += "\\u";
        result += kHex[(unit >> 12) & 0x0F];
        result += kHex[(unit >> 8) & 0x0F];
        result += kHex[(unit >> 4) & 0x0F];
        result += kHex[unit & 0x0F];
    };
    while (*p) {
        const unsigned char c = *p;
        if (c == '"' || c == '\\') {
            result += '\\';
            result += static_cast<char>(c);
            ++p;
        } else if (c < 0x20) {
            switch (c) {
                case '\b': result += "\\b"; break;
                case '\f': result += "\\f"; break;
                case '\n': result += "\\n"; break;
                case '\r': result += "\\r"; break;
                case '\t': result += "\\t"; break;
                default:
                    result += "\\u00";
                    result += kHex[(c >> 4) & 0x0F];
                    result += kHex[c & 0x0F];
                    break;
            }
            ++p;
        } else if (c < 0x80) {
            result += static_cast<char>(c);
            ++p;
        } else {
            // Decode one UTF-8 sequence and reject overlong/surrogate/oversize.
            int length = 0;
            unsigned cp = 0;
            unsigned minimum = 0;
            if (c >= 0xC2 && c <= 0xDF) {
                length = 2; cp = c & 0x1F; minimum = 0x80;
            } else if (c >= 0xE0 && c <= 0xEF) {
                length = 3; cp = c & 0x0F; minimum = 0x800;
            } else if (c >= 0xF0 && c <= 0xF4) {
                length = 4; cp = c & 0x07; minimum = 0x10000;
            }
            bool valid = length != 0;
            for (int i = 1; valid && i < length; ++i) {
                const unsigned char next = p[i];
                if ((next & 0xC0) != 0x80) {
                    valid = false;
                    break;
                }
                cp = (cp << 6) | (next & 0x3F);
            }
            if (valid && (cp < minimum || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)))
                valid = false;
            if (valid) {
                if (cp <= 0xFFFF) {
                    appendUnit(cp);
                } else {
                    const unsigned v = cp - 0x10000;
                    appendUnit(0xD800 + (v >> 10));
                    appendUnit(0xDC00 + (v & 0x3FF));
                }
                p += length;
            } else {
                result += '?';
                ++p;
            }
        }
    }
    return result;
}

}  // namespace cxo_json

#endif  // CXO_JSON_UTF8_H
