/* A writer into a caller buffer and a small JSON reader. Portable core: no heap, no OS, no libc number
 * formatting (so no printf with floating point support is needed on a microcontroller). */
#include <string.h>

#include "ssn_internal.h"

static const double POW10[23] = {1e0,  1e1,  1e2,  1e3,  1e4,  1e5,  1e6,  1e7,  1e8,  1e9,  1e10, 1e11,
                                 1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22};
static const uint64_t UPOW10[18] = {1u,
                                    10u,
                                    100u,
                                    1000u,
                                    10000u,
                                    100000u,
                                    1000000u,
                                    10000000u,
                                    100000000u,
                                    1000000000u,
                                    10000000000u,
                                    100000000000u,
                                    1000000000000u,
                                    10000000000000u,
                                    100000000000000u,
                                    1000000000000000u,
                                    10000000000000000u,
                                    100000000000000000u};
#define TWO53 9007199254740992.0

/* ------------------------------------------------------------------ writer */

void ssn__w_init(ssn__writer *w, char *buf, size_t cap) {
    w->buf = buf;
    w->cap = cap;
    w->len = 0;
    w->overflow = false;
}

void ssn__w_bytes(ssn__writer *w, const void *data, size_t len) {
    if (w->overflow) return;
    if (len > w->cap || w->len > w->cap - len) {
        w->overflow = true;
        return;
    }
    if (len > 0) memcpy(w->buf + w->len, data, len);
    w->len += len;
}

void ssn__w_char(ssn__writer *w, char c) { ssn__w_bytes(w, &c, 1); }

void ssn__w_str(ssn__writer *w, const char *s) { ssn__w_bytes(w, s, strlen(s)); }

static void w_uint(ssn__writer *w, uint64_t v) {
    char tmp[24];
    size_t n = 0;
    do {
        tmp[sizeof tmp - 1 - n] = (char)('0' + (int)(v % 10u));
        v /= 10u;
        n++;
    } while (v > 0);
    ssn__w_bytes(w, tmp + sizeof tmp - n, n);
}

void ssn__w_int(ssn__writer *w, int64_t value) {
    if (value < 0) {
        ssn__w_char(w, '-');
        w_uint(w, (uint64_t)(-(value + 1)) + 1u);
    } else {
        w_uint(w, (uint64_t)value);
    }
}

int64_t ssn__round(double x) {
    double y = x + 0.5;
    int64_t i = (int64_t)y;
    if ((double)i > y) i -= 1;
    return i;
}

void ssn__w_number(ssn__writer *w, double x) {
    double a;
    int d, best_d = -1;
    uint64_t best = 0;
    bool found = false;
    if (x != x || x > 1.7976931348623157e308 || x < -1.7976931348623157e308) {
        ssn__w_str(w, "null");
        return;
    }
    if (x == 0) {
        ssn__w_char(w, '0');
        return;
    }
    a = x < 0 ? -x : x;
    if (a >= TWO53 || a == (double)(uint64_t)a) {
        if (x < 0) ssn__w_char(w, '-');
        if (a < 1.8e19) {
            w_uint(w, (uint64_t)a);
        } else {
            ssn__w_str(w, "1e308"); /* out of every range of the API, refused by validation before this */
        }
        return;
    }
    for (d = 1; d <= 17 && !found; d++) {
        double scaled = a * POW10[d];
        uint64_t s;
        int k;
        if (scaled >= TWO53) break;
        s = (uint64_t)(scaled + 0.5);
        best_d = d;
        best = s;
        for (k = 0; k < 3 && !found; k++) {
            uint64_t c = k == 0 ? s : (k == 1 ? s - 1u : s + 1u);
            if (k == 1 && s == 0) continue;
            if ((double)c / POW10[d] == a) {
                best = c;
                found = true;
            }
        }
    }
    if (x < 0) ssn__w_char(w, '-');
    if (best_d < 0) {
        w_uint(w, (uint64_t)(a + 0.5));
        return;
    }
    {
        uint64_t whole = best / UPOW10[best_d];
        uint64_t frac = best % UPOW10[best_d];
        char digits[20];
        int n = best_d;
        int i;
        for (i = n - 1; i >= 0; i--) {
            digits[i] = (char)('0' + (int)(frac % 10u));
            frac /= 10u;
        }
        while (n > 0 && digits[n - 1] == '0') n--;
        w_uint(w, whole);
        if (n > 0) {
            ssn__w_char(w, '.');
            ssn__w_bytes(w, digits, (size_t)n);
        }
    }
}

static void w_u_escape(ssn__writer *w, unsigned code) {
    static const char hex[] = "0123456789abcdef";
    char tmp[6];
    tmp[0] = '\\';
    tmp[1] = 'u';
    tmp[2] = hex[(code >> 12) & 15];
    tmp[3] = hex[(code >> 8) & 15];
    tmp[4] = hex[(code >> 4) & 15];
    tmp[5] = hex[code & 15];
    ssn__w_bytes(w, tmp, 6);
}

void ssn__w_json_string(ssn__writer *w, const char *s) {
    const unsigned char *p = (const unsigned char *)s;
    ssn__w_char(w, '"');
    while (*p) {
        unsigned c = *p;
        if (c < 0x80) {
            p++;
            switch (c) {
            case '"': ssn__w_str(w, "\\\""); break;
            case '\\': ssn__w_str(w, "\\\\"); break;
            case '\n': ssn__w_str(w, "\\n"); break;
            case '\r': ssn__w_str(w, "\\r"); break;
            case '\t': ssn__w_str(w, "\\t"); break;
            case '\b': ssn__w_str(w, "\\b"); break;
            case '\f': ssn__w_str(w, "\\f"); break;
            default:
                if (c < 0x20 || c == 0x7F) {
                    w_u_escape(w, c);
                } else {
                    ssn__w_char(w, (char)c);
                }
            }
            continue;
        }
        {
            /* UTF-8 to \uXXXX, as ensure_ascii does; a malformed sequence becomes U+FFFD. */
            unsigned code = 0xFFFD;
            int extra = c >= 0xF0 && c < 0xF5 ? 3 : (c >= 0xE0 ? 2 : (c >= 0xC2 && c < 0xE0 ? 1 : -1));
            int i;
            if (c >= 0xF5) extra = -1;
            if (extra > 0) {
                unsigned v = c & (0x3Fu >> extra);
                for (i = 1; i <= extra; i++) {
                    if ((p[i] & 0xC0) != 0x80) break;
                    v = (v << 6) | (p[i] & 0x3Fu);
                }
                if (i > extra) {
                    code = v;
                    p += extra + 1;
                } else {
                    p += 1;
                }
            } else {
                p += 1;
            }
            if (code >= 0x10000) {
                code -= 0x10000;
                w_u_escape(w, 0xD800 + (code >> 10));
                w_u_escape(w, 0xDC00 + (code & 0x3FF));
            } else {
                w_u_escape(w, code);
            }
        }
    }
    ssn__w_char(w, '"');
}

ssn_result ssn__w_finish(ssn__writer *w, size_t *out_len) {
    if (w->overflow) return SSN_ERR_BUFFER;
    if (w->len < w->cap) w->buf[w->len] = '\0';
    if (out_len) *out_len = w->len;
    return SSN_OK;
}

void ssn__copy(char *dst, size_t cap, const char *src, size_t len) {
    if (cap == 0) return;
    if (len > cap - 1) {
        len = cap - 1;
        /* Do not cut a UTF-8 sequence in two. */
        while (len > 0 && ((unsigned char)src[len] & 0xC0) == 0x80) len--;
    }
    memcpy(dst, src, len);
    dst[len] = '\0';
}

/* ------------------------------------------------------------------ reader */

void ssn__json_init(ssn__json *j, const char *text, size_t len) {
    j->p = text;
    j->end = text + len;
    j->error = false;
    j->depth = 0;
}

char ssn__json_peek(ssn__json *j) {
    while (j->p < j->end && (*j->p == ' ' || *j->p == '\t' || *j->p == '\n' || *j->p == '\r')) j->p++;
    return j->p < j->end ? *j->p : '\0';
}

bool ssn__json_expect(ssn__json *j, char c) {
    if (j->error) return false;
    if (ssn__json_peek(j) != c) {
        j->error = true;
        return false;
    }
    j->p++;
    return true;
}

bool ssn__json_more(ssn__json *j, char close, bool *first) {
    char c;
    if (j->error) return false;
    c = ssn__json_peek(j);
    if (c == close) {
        j->p++;
        return false;
    }
    if (!*first) {
        if (c != ',') {
            j->error = true;
            return false;
        }
        j->p++;
        if (ssn__json_peek(j) == close) {
            j->error = true;
            return false;
        }
    }
    if (j->p >= j->end) {
        j->error = true;
        return false;
    }
    *first = false;
    return true;
}

static bool literal(ssn__json *j, const char *word) {
    size_t n = strlen(word);
    if ((size_t)(j->end - j->p) >= n && memcmp(j->p, word, n) == 0) {
        j->p += n;
        return true;
    }
    return false;
}

bool ssn__json_null(ssn__json *j) {
    if (j->error) return false;
    if (ssn__json_peek(j) == 'n') return literal(j, "null");
    return false;
}

static int hex_value(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static bool read_u4(ssn__json *j, unsigned *out) {
    unsigned v = 0;
    int i;
    if (j->end - j->p < 4) return false;
    for (i = 0; i < 4; i++) {
        int h = hex_value(j->p[i]);
        if (h < 0) return false;
        v = (v << 4) | (unsigned)h;
    }
    j->p += 4;
    *out = v;
    return true;
}

bool ssn__json_string(ssn__json *j, char *out, size_t cap) {
    size_t n = 0;
    bool full = false;
    if (!ssn__json_expect(j, '"')) return false;
    while (j->p < j->end && *j->p != '"') {
        char buf[4];
        size_t len = 0;
        unsigned char c = (unsigned char)*j->p++;
        if (c == '\\') {
            char e;
            if (j->p >= j->end) break;
            e = *j->p++;
            switch (e) {
            case '"': buf[0] = '"'; len = 1; break;
            case '\\': buf[0] = '\\'; len = 1; break;
            case '/': buf[0] = '/'; len = 1; break;
            case 'b': buf[0] = '\b'; len = 1; break;
            case 'f': buf[0] = '\f'; len = 1; break;
            case 'n': buf[0] = '\n'; len = 1; break;
            case 'r': buf[0] = '\r'; len = 1; break;
            case 't': buf[0] = '\t'; len = 1; break;
            case 'u': {
                unsigned code;
                if (!read_u4(j, &code)) {
                    j->error = true;
                    return false;
                }
                if (code >= 0xD800 && code < 0xDC00 && j->end - j->p >= 6 && j->p[0] == '\\' && j->p[1] == 'u') {
                    unsigned low;
                    const char *save = j->p;
                    j->p += 2;
                    if (read_u4(j, &low) && low >= 0xDC00 && low < 0xE000) {
                        code = 0x10000 + ((code - 0xD800) << 10) + (low - 0xDC00);
                    } else {
                        j->p = save;
                        code = 0xFFFD;
                    }
                } else if (code >= 0xD800 && code < 0xE000) {
                    code = 0xFFFD;
                }
                if (code < 0x80) {
                    buf[0] = (char)code;
                    len = 1;
                } else if (code < 0x800) {
                    buf[0] = (char)(0xC0 | (code >> 6));
                    buf[1] = (char)(0x80 | (code & 0x3F));
                    len = 2;
                } else if (code < 0x10000) {
                    buf[0] = (char)(0xE0 | (code >> 12));
                    buf[1] = (char)(0x80 | ((code >> 6) & 0x3F));
                    buf[2] = (char)(0x80 | (code & 0x3F));
                    len = 3;
                } else {
                    buf[0] = (char)(0xF0 | (code >> 18));
                    buf[1] = (char)(0x80 | ((code >> 12) & 0x3F));
                    buf[2] = (char)(0x80 | ((code >> 6) & 0x3F));
                    buf[3] = (char)(0x80 | (code & 0x3F));
                    len = 4;
                }
                break;
            }
            default:
                j->error = true;
                return false;
            }
        } else {
            buf[0] = (char)c;
            len = 1;
        }
        if (out != NULL && !full) {
            if (cap > 0 && n + len <= cap - 1) {
                memcpy(out + n, buf, len);
                n += len;
            } else {
                full = true; /* truncated, never in the middle of a character */
            }
        }
    }
    if (j->p >= j->end) {
        j->error = true;
        return false;
    }
    j->p++;
    if (out != NULL && cap > 0) out[n] = '\0';
    return true;
}

bool ssn__parse_number(const char *s, size_t len, double *out) {
    size_t i = 0;
    bool neg = false, any = false;
    uint64_t mant = 0;
    int digits = 0;
    long exp10 = 0, e = 0;
    double v;
    if (i < len && (s[i] == '-' || s[i] == '+')) neg = s[i++] == '-';
    while (i < len && s[i] >= '0' && s[i] <= '9') {
        int dgt = s[i++] - '0';
        any = true;
        if (digits < 19) {
            mant = mant * 10u + (uint64_t)dgt;
            if (mant > 0) digits++;
        } else {
            exp10++;
        }
    }
    if (i < len && s[i] == '.') {
        i++;
        while (i < len && s[i] >= '0' && s[i] <= '9') {
            int dgt = s[i++] - '0';
            any = true;
            if (digits < 19) {
                mant = mant * 10u + (uint64_t)dgt;
                if (mant > 0) digits++;
                exp10--;
            }
        }
    }
    if (!any) return false;
    if (i < len && (s[i] == 'e' || s[i] == 'E')) {
        bool eneg = false, edig = false;
        i++;
        if (i < len && (s[i] == '-' || s[i] == '+')) eneg = s[i++] == '-';
        while (i < len && s[i] >= '0' && s[i] <= '9') {
            if (e < 100000) e = e * 10 + (s[i] - '0');
            i++;
            edig = true;
        }
        if (!edig) return false;
        if (eneg) e = -e;
    }
    if (i != len) return false;
    exp10 += e;
    if (mant == 0) {
        v = 0.0;
    } else if ((double)mant < TWO53 && exp10 >= -22 && exp10 <= 22) {
        /* One correctly rounded operation on exact operands: the nearest double, as strtod gives. */
        v = exp10 >= 0 ? (double)mant * POW10[exp10] : (double)mant / POW10[-exp10];
    } else {
        v = (double)mant;
        while (exp10 > 22) {
            v *= 1e22;
            exp10 -= 22;
            if (v > 1.7976931348623157e308) break;
        }
        while (exp10 < -22) {
            v /= 1e22;
            exp10 += 22;
            if (v == 0) break;
        }
        if (exp10 > 0 && exp10 <= 22) v *= POW10[exp10];
        if (exp10 < 0 && exp10 >= -22) v /= POW10[-exp10];
    }
    *out = neg ? -v : v;
    return true;
}

bool ssn__json_number(ssn__json *j, double *out) {
    const char *start;
    if (j->error) return false;
    ssn__json_peek(j);
    start = j->p;
    while (j->p < j->end && ((*j->p >= '0' && *j->p <= '9') || *j->p == '-' || *j->p == '+' || *j->p == '.' ||
                             *j->p == 'e' || *j->p == 'E'))
        j->p++;
    if (j->p == start || !ssn__parse_number(start, (size_t)(j->p - start), out)) {
        j->error = true;
        return false;
    }
    return true;
}

bool ssn__json_bool(ssn__json *j, bool *out) {
    if (j->error) return false;
    ssn__json_peek(j);
    if (literal(j, "true")) {
        *out = true;
        return true;
    }
    if (literal(j, "false")) {
        *out = false;
        return true;
    }
    j->error = true;
    return false;
}

bool ssn__json_skip(ssn__json *j) {
    char c;
    if (j->error) return false;
    c = ssn__json_peek(j);
    if (c == '"') return ssn__json_string(j, NULL, 0);
    if (c == '[' || c == '{') {
        char close = c == '[' ? ']' : '}';
        bool first = true;
        if (++j->depth > 32) {
            j->error = true;
            return false;
        }
        j->p++;
        while (ssn__json_more(j, close, &first)) {
            if (close == '}') {
                if (!ssn__json_string(j, NULL, 0) || !ssn__json_expect(j, ':')) return false;
            }
            if (!ssn__json_skip(j)) return false;
        }
        j->depth--;
        return !j->error;
    }
    if (c == 't' || c == 'f') {
        bool b;
        return ssn__json_bool(j, &b);
    }
    if (c == 'n') {
        if (ssn__json_null(j)) return true;
        j->error = true;
        return false;
    }
    {
        double d;
        return ssn__json_number(j, &d);
    }
}

bool ssn__json_opt_number(ssn__json *j, bool *has, double *out) {
    if (ssn__json_null(j)) {
        *has = false;
        return true;
    }
    *has = ssn__json_number(j, out);
    return *has;
}

bool ssn__json_opt_string(ssn__json *j, bool *has, char *out, size_t cap) {
    if (ssn__json_null(j)) {
        *has = false;
        if (cap > 0) out[0] = '\0';
        return true;
    }
    *has = ssn__json_string(j, out, cap);
    return *has;
}
