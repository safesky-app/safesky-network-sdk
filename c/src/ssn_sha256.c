/* SHA-256 (FIPS 180-4), HMAC-SHA256 (RFC 2104) and HKDF-SHA256 (RFC 5869). Portable core: no heap, no OS. */
#include <string.h>

#include "safesky_network.h"

static const uint32_t K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
};

#define ROTR(x, n) (((x) >> (n)) | ((x) << (32 - (n))))

static void compress(uint32_t state[8], const uint8_t block[64]) {
    uint32_t w[64];
    uint32_t a, b, c, d, e, f, g, h;
    int i;
    for (i = 0; i < 16; i++) {
        w[i] = ((uint32_t)block[i * 4] << 24) | ((uint32_t)block[i * 4 + 1] << 16) |
               ((uint32_t)block[i * 4 + 2] << 8) | (uint32_t)block[i * 4 + 3];
    }
    for (i = 16; i < 64; i++) {
        uint32_t s0 = ROTR(w[i - 15], 7) ^ ROTR(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = ROTR(w[i - 2], 17) ^ ROTR(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    a = state[0]; b = state[1]; c = state[2]; d = state[3];
    e = state[4]; f = state[5]; g = state[6]; h = state[7];
    for (i = 0; i < 64; i++) {
        uint32_t s1 = ROTR(e, 6) ^ ROTR(e, 11) ^ ROTR(e, 25);
        uint32_t ch = (e & f) ^ (~e & g);
        uint32_t t1 = h + s1 + ch + K[i] + w[i];
        uint32_t s0 = ROTR(a, 2) ^ ROTR(a, 13) ^ ROTR(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = s0 + maj;
        h = g; g = f; f = e; e = d + t1;
        d = c; c = b; b = a; a = t1 + t2;
    }
    state[0] += a; state[1] += b; state[2] += c; state[3] += d;
    state[4] += e; state[5] += f; state[6] += g; state[7] += h;
}

void ssn_sha256_init(ssn_sha256_ctx *ctx) {
    static const uint32_t H0[8] = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
                                   0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};
    memcpy(ctx->state, H0, sizeof H0);
    ctx->length = 0;
    ctx->used = 0;
}

void ssn_sha256_update(ssn_sha256_ctx *ctx, const void *data, size_t len) {
    const uint8_t *p = (const uint8_t *)data;
    ctx->length += (uint64_t)len;
    while (len > 0) {
        size_t take = 64 - ctx->used;
        if (take > len) take = len;
        memcpy(ctx->block + ctx->used, p, take);
        ctx->used += take;
        p += take;
        len -= take;
        if (ctx->used == 64) {
            compress(ctx->state, ctx->block);
            ctx->used = 0;
        }
    }
}

void ssn_sha256_final(ssn_sha256_ctx *ctx, uint8_t out[32]) {
    uint64_t bits = ctx->length * 8u;
    int i;
    ctx->block[ctx->used++] = 0x80;
    if (ctx->used > 56) {
        memset(ctx->block + ctx->used, 0, 64 - ctx->used);
        compress(ctx->state, ctx->block);
        ctx->used = 0;
    }
    memset(ctx->block + ctx->used, 0, 56 - ctx->used);
    for (i = 0; i < 8; i++) ctx->block[56 + i] = (uint8_t)(bits >> (56 - 8 * i));
    compress(ctx->state, ctx->block);
    for (i = 0; i < 8; i++) {
        out[i * 4] = (uint8_t)(ctx->state[i] >> 24);
        out[i * 4 + 1] = (uint8_t)(ctx->state[i] >> 16);
        out[i * 4 + 2] = (uint8_t)(ctx->state[i] >> 8);
        out[i * 4 + 3] = (uint8_t)ctx->state[i];
    }
    memset(ctx, 0, sizeof *ctx);
}

void ssn_sha256(const void *data, size_t len, uint8_t out[32]) {
    ssn_sha256_ctx ctx;
    ssn_sha256_init(&ctx);
    ssn_sha256_update(&ctx, data, len);
    ssn_sha256_final(&ctx, out);
}

void ssn_hmac_sha256_init(ssn_hmac_ctx *ctx, const void *key, size_t key_len) {
    uint8_t block[64];
    uint8_t pad[64];
    int i;
    memset(block, 0, sizeof block);
    if (key_len > 64) {
        ssn_sha256(key, key_len, block);
    } else if (key_len > 0) {
        memcpy(block, key, key_len);
    }
    for (i = 0; i < 64; i++) pad[i] = (uint8_t)(block[i] ^ 0x36);
    ssn_sha256_init(&ctx->inner);
    ssn_sha256_update(&ctx->inner, pad, 64);
    for (i = 0; i < 64; i++) pad[i] = (uint8_t)(block[i] ^ 0x5c);
    ssn_sha256_init(&ctx->outer);
    ssn_sha256_update(&ctx->outer, pad, 64);
    memset(block, 0, sizeof block);
    memset(pad, 0, sizeof pad);
}

void ssn_hmac_sha256_update(ssn_hmac_ctx *ctx, const void *data, size_t len) {
    ssn_sha256_update(&ctx->inner, data, len);
}

void ssn_hmac_sha256_final(ssn_hmac_ctx *ctx, uint8_t out[32]) {
    uint8_t inner[32];
    ssn_sha256_final(&ctx->inner, inner);
    ssn_sha256_update(&ctx->outer, inner, 32);
    ssn_sha256_final(&ctx->outer, out);
    memset(inner, 0, sizeof inner);
}

void ssn_hmac_sha256(const void *key, size_t key_len, const void *data, size_t len, uint8_t out[32]) {
    ssn_hmac_ctx ctx;
    ssn_hmac_sha256_init(&ctx, key, key_len);
    ssn_hmac_sha256_update(&ctx, data, len);
    ssn_hmac_sha256_final(&ctx, out);
}

ssn_result ssn_hkdf_sha256(const void *ikm, size_t ikm_len, const void *salt, size_t salt_len, const void *info,
                           size_t info_len, uint8_t *out, size_t out_len) {
    uint8_t prk[32];
    uint8_t block[32];
    size_t done = 0, block_len = 0;
    uint8_t counter = 1;
    if (out_len > 255u * 32u) return SSN_ERR_INVALID;
    ssn_hmac_sha256(salt, salt_len, ikm, ikm_len, prk);
    while (done < out_len) {
        ssn_hmac_ctx ctx;
        size_t take;
        ssn_hmac_sha256_init(&ctx, prk, sizeof prk);
        ssn_hmac_sha256_update(&ctx, block, block_len);
        ssn_hmac_sha256_update(&ctx, info, info_len);
        ssn_hmac_sha256_update(&ctx, &counter, 1);
        ssn_hmac_sha256_final(&ctx, block);
        block_len = 32;
        take = out_len - done < 32 ? out_len - done : 32;
        memcpy(out + done, block, take);
        done += take;
        counter++;
    }
    memset(prk, 0, sizeof prk);
    memset(block, 0, sizeof block);
    return SSN_OK;
}
