/* A small gzip compressor (RFC 1951 and 1952): LZ77 with hash chains and the fixed Huffman codes, one block.
 * JSON batches compress well with it. Used by the POSIX client for HTTPS bodies over 1024 bytes. */
#include <stdlib.h>
#include <string.h>

#include "ssn_internal.h"

#define WINDOW 32768
#define HASH_BITS 15
#define HASH_SIZE (1 << HASH_BITS)
#define MAX_CHAIN 64
#define MIN_MATCH 3
#define MAX_MATCH 258

typedef struct {
    uint8_t *buf;
    size_t cap;
    size_t len;
    uint32_t bits;
    int nbits;
    bool overflow;
} bitw;

static void bits_put(bitw *w, uint32_t value, int n) {
    w->bits |= value << w->nbits;
    w->nbits += n;
    while (w->nbits >= 8) {
        if (w->len < w->cap) {
            w->buf[w->len++] = (uint8_t)w->bits;
        } else {
            w->overflow = true;
        }
        w->bits >>= 8;
        w->nbits -= 8;
    }
}

/* Huffman codes are sent most significant bit first. */
static void code_put(bitw *w, uint32_t code, int n) {
    uint32_t rev = 0;
    int i;
    for (i = 0; i < n; i++) rev |= ((code >> i) & 1u) << (n - 1 - i);
    bits_put(w, rev, n);
}

static void literal(bitw *w, unsigned c) {
    if (c < 144) {
        code_put(w, 0x30 + c, 8);
    } else if (c < 256) {
        code_put(w, 0x190 + (c - 144), 9);
    } else if (c < 280) {
        code_put(w, c - 256, 7);
    } else {
        code_put(w, 0xC0 + (c - 280), 8);
    }
}

static const uint16_t LEN_BASE[29] = {3,  4,  5,  6,  7,  8,  9,  10, 11,  13,  15,  17,  19,  23, 27,
                                      31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258};
static const uint8_t LEN_EXTRA[29] = {0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0};
static const uint16_t DIST_BASE[30] = {1,   2,   3,   4,   5,   7,    9,    13,   17,   25,   33,   49,   65,    97,    129,
                                       193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577};
static const uint8_t DIST_EXTRA[30] = {0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13};

static void match(bitw *w, unsigned length, unsigned distance) {
    int i = 28, d = 29;
    while (LEN_BASE[i] > length) i--;
    literal(w, 257u + (unsigned)i);
    if (LEN_EXTRA[i]) bits_put(w, length - LEN_BASE[i], LEN_EXTRA[i]);
    while (DIST_BASE[d] > distance) d--;
    code_put(w, (uint32_t)d, 5);
    if (DIST_EXTRA[d]) bits_put(w, distance - DIST_BASE[d], DIST_EXTRA[d]);
}

static uint32_t crc32(const uint8_t *p, size_t n) {
    uint32_t crc = 0xFFFFFFFFu;
    size_t i;
    int k;
    for (i = 0; i < n; i++) {
        crc ^= p[i];
        for (k = 0; k < 8; k++) crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
    }
    return ~crc;
}

static unsigned hash3(const uint8_t *p) {
    return (((unsigned)p[0] << 10) ^ ((unsigned)p[1] << 5) ^ p[2]) & (HASH_SIZE - 1);
}

ssn_result ssn__gzip(const uint8_t *data, size_t len, uint8_t **out, size_t *out_len) {
    int32_t *head = NULL, *prev = NULL;
    bitw w;
    size_t i = 0;
    uint32_t crc;
    int k;
    *out = NULL;
    *out_len = 0;
    if (len > 0x7FFFFFFF) return SSN_ERR_INVALID;
    w.cap = len + len / 8 + 64; /* fixed codes expand incompressible data by at most 9/8 */
    w.buf = (uint8_t *)malloc(w.cap);
    head = (int32_t *)malloc(sizeof(int32_t) * HASH_SIZE);
    prev = (int32_t *)malloc(sizeof(int32_t) * WINDOW);
    if (w.buf == NULL || head == NULL || prev == NULL) {
        free(w.buf);
        free(head);
        free(prev);
        return SSN_ERR_NO_MEMORY;
    }
    for (k = 0; k < HASH_SIZE; k++) head[k] = -1;
    w.len = 0;
    w.bits = 0;
    w.nbits = 0;
    w.overflow = false;
    {
        static const uint8_t header[10] = {0x1f, 0x8b, 8, 0, 0, 0, 0, 0, 0, 255};
        memcpy(w.buf, header, sizeof header);
        w.len = sizeof header;
    }
    bits_put(&w, 1, 1); /* last block */
    bits_put(&w, 1, 2); /* fixed Huffman codes */
    while (i < len) {
        unsigned best_len = 0, best_dist = 0;
        if (i + MIN_MATCH <= len) {
            unsigned h = hash3(data + i);
            int32_t cand = head[h];
            int chain = MAX_CHAIN;
            size_t max = len - i < MAX_MATCH ? len - i : MAX_MATCH;
            while (cand >= 0 && chain-- > 0 && i - (size_t)cand <= WINDOW) {
                const uint8_t *a = data + cand, *b = data + i;
                size_t n = 0;
                while (n < max && a[n] == b[n]) n++;
                if (n > best_len) {
                    best_len = (unsigned)n;
                    best_dist = (unsigned)(i - (size_t)cand);
                    if (n == max) break;
                }
                cand = prev[cand % WINDOW];
            }
        }
        if (best_len >= MIN_MATCH) {
            size_t end = i + best_len;
            match(&w, best_len, best_dist);
            for (; i < end; i++) {
                if (i + MIN_MATCH <= len) {
                    unsigned h = hash3(data + i);
                    prev[i % WINDOW] = head[h];
                    head[h] = (int32_t)i;
                }
            }
        } else {
            literal(&w, data[i]);
            if (i + MIN_MATCH <= len) {
                unsigned h = hash3(data + i);
                prev[i % WINDOW] = head[h];
                head[h] = (int32_t)i;
            }
            i++;
        }
    }
    literal(&w, 256); /* end of block */
    if (w.nbits > 0) bits_put(&w, 0, 8 - w.nbits);
    crc = crc32(data, len);
    for (k = 0; k < 4; k++) bits_put(&w, (crc >> (8 * k)) & 0xFF, 8);
    for (k = 0; k < 4; k++) bits_put(&w, ((uint32_t)len >> (8 * k)) & 0xFF, 8);
    free(head);
    free(prev);
    if (w.overflow) {
        free(w.buf);
        return SSN_ERR_BUFFER;
    }
    *out = w.buf;
    *out_len = w.len;
    return SSN_OK;
}
