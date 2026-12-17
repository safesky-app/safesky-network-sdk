/* Keys, signing, validation, encodings and the cadence rule. Portable core: no heap, no OS. */
#include <string.h>

#include "ssn_internal.h"

static const char SALT[] = "safesky-hmac-salt-v1";
static const char INFO_HTTP[] = "auth-v1";
static const char INFO_UDP[] = "udp-v1";

/* ------------------------------------------------------------------ results and types */

const char *ssn_result_name(ssn_result result) {
    switch (result) {
    case SSN_OK: return "SSN_OK";
    case SSN_ERR_INVALID: return "SSN_ERR_INVALID";
    case SSN_ERR_BUFFER: return "SSN_ERR_BUFFER";
    case SSN_ERR_DECODE: return "SSN_ERR_DECODE";
    case SSN_ERR_REFUSED: return "SSN_ERR_REFUSED";
    case SSN_ERR_RATE_LIMITED: return "SSN_ERR_RATE_LIMITED";
    case SSN_ERR_TRANSPORT: return "SSN_ERR_TRANSPORT";
    case SSN_ERR_NO_MEMORY: return "SSN_ERR_NO_MEMORY";
    case SSN_ERR_UNSUPPORTED: return "SSN_ERR_UNSUPPORTED";
    }
    return "SSN_ERR_UNKNOWN";
}

bool ssn_is_refused(ssn_result result) { return result == SSN_ERR_REFUSED || result == SSN_ERR_RATE_LIMITED; }

static const char *const TYPE_NAMES[SSN_TYPE_COUNT] = {
    "UNKNOWN",  "GLIDER",     "PARA_GLIDER",      "HAND_GLIDER", "HELICOPTER",
    "UAV",      "PARACHUTE",  "MOTORPLANE",       "JET",         "AIRSHIP",
    "BALLOON",  "GYROCOPTER", "FLEX_WING_TRIKES", "PARA_MOTOR",  "THREE_AXES_LIGHT_PLANE",
    "PAV",      "MILITARY",   "STATIC_OBJECT",    "SLACKLINE",
};

const char *ssn_type_name(int code) { return code >= 0 && code < SSN_TYPE_COUNT ? TYPE_NAMES[code] : "UNKNOWN"; }

int ssn_type_code(const char *name) {
    int i;
    if (name == NULL) return -1;
    for (i = 0; i < SSN_TYPE_COUNT; i++) {
        if (strcmp(name, TYPE_NAMES[i]) == 0) return i;
    }
    return -1;
}

bool ssn_type_is_sendable(int code) {
    return code >= 0 && code < SSN_TYPE_COUNT && code != SSN_TYPE_MILITARY && code != SSN_TYPE_STATIC_OBJECT &&
           code != SSN_TYPE_SLACKLINE;
}

/* ------------------------------------------------------------------ positions */

void ssn_position_init(ssn_position *position) {
    memset(position, 0, sizeof *position);
    position->aircraft_type = SSN_TYPE_UNKNOWN;
    position->status = SSN_AIRBORNE;
}

static bool finite_number(double x) { return x == x && x < 1e15 && x > -1e15; }

static bool ascii(const char *s) {
    for (; *s; s++) {
        if ((unsigned char)*s >= 0x80) return false;
    }
    return true;
}

static ssn_result invalid(const char **why, const char *message) {
    if (why) *why = message;
    return SSN_ERR_INVALID;
}

ssn_result ssn_position_validate(const ssn_position *p, const char **why) {
    size_t i, n;
    if (why) *why = NULL;
    if (p == NULL) return invalid(why, "position: missing");
    n = p->id ? strlen(p->id) : 0;
    if (n == 0 || n > SSN_ID_MAX) return invalid(why, "id: 1 to 20 printable ASCII characters without spaces");
    for (i = 0; i < n; i++) {
        unsigned char c = (unsigned char)p->id[i];
        if (c <= 0x20 || c >= 0x7F) return invalid(why, "id: 1 to 20 printable ASCII characters without spaces");
    }
    if (!(p->latitude >= -90 && p->latitude <= 90) || !(p->longitude >= -180 && p->longitude <= 180))
        return invalid(why, "latitude or longitude out of range");
    if (!ssn_type_is_sendable((int)p->aircraft_type))
        return invalid(why, "aircraft_type: one of UNKNOWN, GLIDER, PARA_GLIDER, HAND_GLIDER, HELICOPTER, PARACHUTE, "
                            "MOTORPLANE, JET, AIRSHIP, BALLOON, GYROCOPTER, FLEX_WING_TRIKES, PARA_MOTOR, "
                            "THREE_AXES_LIGHT_PLANE, PAV");
    if (p->status != SSN_AIRBORNE && p->status != SSN_GROUNDED) return invalid(why, "status: AIRBORNE or GROUNDED");
    if (p->rf_id_count > SSN_RF_IDS_MAX) return invalid(why, "rf_ids: at most 3");
    for (i = 0; i < p->rf_id_count; i++) {
        if (p->rf_ids[i] == NULL || !ascii(p->rf_ids[i])) return invalid(why, "rf_ids: ASCII characters only");
    }
    if (p->call_sign != NULL && !ascii(p->call_sign)) return invalid(why, "call_sign: ASCII characters only");
    if (!finite_number(p->altitude) || !finite_number(p->ground_speed) || !finite_number(p->course) ||
        (p->has_vertical_rate && !finite_number(p->vertical_rate)) ||
        (p->has_accuracy && !finite_number(p->accuracy)) ||
        (p->has_altitude_accuracy && !finite_number(p->altitude_accuracy)))
        return invalid(why, "altitude, ground_speed, course, vertical_rate and the accuracies: finite numbers");
    return SSN_OK;
}

/* ------------------------------------------------------------------ encodings */

static ssn_result base64_any(const void *data, size_t len, char *out, size_t cap, size_t *out_len,
                             const char *alphabet, bool pad) {
    const uint8_t *p = (const uint8_t *)data;
    size_t i, n = 0, need = (len / 3) * 4 + (len % 3 == 0 ? 0 : (pad ? 4 : len % 3 + 1));
    if (cap < need + 1) return SSN_ERR_BUFFER;
    for (i = 0; i + 2 < len; i += 3) {
        uint32_t v = ((uint32_t)p[i] << 16) | ((uint32_t)p[i + 1] << 8) | p[i + 2];
        out[n++] = alphabet[(v >> 18) & 63];
        out[n++] = alphabet[(v >> 12) & 63];
        out[n++] = alphabet[(v >> 6) & 63];
        out[n++] = alphabet[v & 63];
    }
    if (len - i == 1) {
        uint32_t v = (uint32_t)p[i] << 16;
        out[n++] = alphabet[(v >> 18) & 63];
        out[n++] = alphabet[(v >> 12) & 63];
        if (pad) {
            out[n++] = '=';
            out[n++] = '=';
        }
    } else if (len - i == 2) {
        uint32_t v = ((uint32_t)p[i] << 16) | ((uint32_t)p[i + 1] << 8);
        out[n++] = alphabet[(v >> 18) & 63];
        out[n++] = alphabet[(v >> 12) & 63];
        out[n++] = alphabet[(v >> 6) & 63];
        if (pad) out[n++] = '=';
    }
    out[n] = '\0';
    if (out_len) *out_len = n;
    return SSN_OK;
}

ssn_result ssn_base64(const void *data, size_t len, char *out, size_t cap, size_t *out_len) {
    return base64_any(data, len, out, cap, out_len,
                      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/", true);
}

ssn_result ssn_base64url(const void *data, size_t len, char *out, size_t cap, size_t *out_len) {
    return base64_any(data, len, out, cap, out_len,
                      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_", false);
}

ssn_result ssn_hex(const void *data, size_t len, char *out, size_t cap) {
    static const char digits[] = "0123456789abcdef";
    const uint8_t *p = (const uint8_t *)data;
    size_t i;
    if (cap < len * 2 + 1) return SSN_ERR_BUFFER;
    for (i = 0; i < len; i++) {
        out[i * 2] = digits[p[i] >> 4];
        out[i * 2 + 1] = digits[p[i] & 15];
    }
    out[len * 2] = '\0';
    return SSN_OK;
}

/* ------------------------------------------------------------------ keys */

ssn_result ssn_keys_derive(const char *api_key, ssn_keys *keys) {
    ssn_sha256_ctx ctx;
    uint8_t digest[32];
    size_t n;
    if (api_key == NULL || keys == NULL) return SSN_ERR_INVALID;
    if (strncmp(api_key, "ssn_test_", 9) != 0 && strncmp(api_key, "ssn_live_", 9) != 0) return SSN_ERR_INVALID;
    n = strlen(api_key);
    memset(keys, 0, sizeof *keys);
    keys->sandbox = strncmp(api_key, "ssn_test_", 9) == 0;
    ssn_sha256_init(&ctx);
    ssn_sha256_update(&ctx, "kid:", 4);
    ssn_sha256_update(&ctx, api_key, n);
    ssn_sha256_final(&ctx, digest);
    memcpy(keys->kid_bytes, digest, SSN_KID_BYTES);
    ssn_base64url(keys->kid_bytes, SSN_KID_BYTES, keys->kid, sizeof keys->kid, NULL);
    ssn_hkdf_sha256(api_key, n, SALT, sizeof SALT - 1, INFO_HTTP, sizeof INFO_HTTP - 1, keys->http_key, 32);
    ssn_hkdf_sha256(api_key, n, SALT, sizeof SALT - 1, INFO_UDP, sizeof INFO_UDP - 1, keys->udp_key, 32);
    return SSN_OK;
}

void ssn_sign_udp(const ssn_keys *keys, const uint8_t *payload, size_t len, uint8_t out[SSN_UDP_SIGNATURE_BYTES]) {
    uint8_t mac[32];
    ssn_hmac_sha256(keys->udp_key, SSN_KEY_BYTES, payload, len, mac);
    memcpy(out, mac, SSN_UDP_SIGNATURE_BYTES);
}

/* ------------------------------------------------------------------ canonical request */

typedef struct {
    size_t start;
    size_t len;
} span;

static int span_cmp(const char *s, span a, span b) {
    size_t n = a.len < b.len ? a.len : b.len;
    int c = memcmp(s + a.start, s + b.start, n);
    if (c != 0) return c;
    return a.len < b.len ? -1 : (a.len > b.len ? 1 : 0);
}

/* Splits the query on '&' and sorts the parts as raw strings. Returns the number of parts, or -1. */
static int sorted_parts(const char *query, span parts[SSN_QUERY_PARTS_MAX]) {
    size_t i = 0, start = 0, n;
    int count = 0, a, b;
    if (query == NULL || query[0] == '\0') return 0;
    n = strlen(query);
    for (i = 0; i <= n; i++) {
        if (i == n || query[i] == '&') {
            if (count == SSN_QUERY_PARTS_MAX) return -1;
            parts[count].start = start;
            parts[count].len = i - start;
            count++;
            start = i + 1;
        }
    }
    for (a = 1; a < count; a++) {
        span key = parts[a];
        b = a - 1;
        while (b >= 0 && span_cmp(query, parts[b], key) > 0) {
            parts[b + 1] = parts[b];
            b--;
        }
        parts[b + 1] = key;
    }
    return count;
}

typedef struct {
    ssn__writer *w;
    ssn_hmac_ctx *mac;
} sink;

static void emit(sink *s, const void *data, size_t len) {
    if (s->w) ssn__w_bytes(s->w, data, len);
    if (s->mac) ssn_hmac_sha256_update(s->mac, data, len);
}

static void emit_str(sink *s, const char *str) { emit(s, str, strlen(str)); }

static ssn_result canonical(sink *s, const char *method, const char *path, const char *query, const char *host,
                            const char *date, const char *nonce, const uint8_t *body, size_t body_len) {
    span parts[SSN_QUERY_PARTS_MAX];
    int count = sorted_parts(query, parts), i;
    uint8_t digest[32];
    char hex[65];
    if (count < 0) return SSN_ERR_INVALID;
    if (method == NULL || path == NULL || host == NULL || date == NULL || nonce == NULL) return SSN_ERR_INVALID;
    for (; *method; method++) {
        char c = *method;
        if (c >= 'a' && c <= 'z') c = (char)(c - 'a' + 'A');
        emit(s, &c, 1);
    }
    emit_str(s, "\n");
    emit_str(s, path);
    emit_str(s, "\n");
    for (i = 0; i < count; i++) {
        if (i > 0) emit_str(s, "&");
        emit(s, query + parts[i].start, parts[i].len);
    }
    emit_str(s, "\nhost:");
    emit_str(s, host);
    emit_str(s, "\nx-ss-date:");
    emit_str(s, date);
    emit_str(s, "\nx-ss-nonce:");
    emit_str(s, nonce);
    emit_str(s, "\n\n");
    ssn_sha256(body_len > 0 ? (const void *)body : "", body_len, digest);
    ssn_hex(digest, 32, hex, sizeof hex);
    emit(s, hex, 64);
    return SSN_OK;
}

ssn_result ssn_canonical_query(const char *query, char *out, size_t cap, size_t *out_len) {
    span parts[SSN_QUERY_PARTS_MAX];
    int count = sorted_parts(query, parts), i;
    ssn__writer w;
    if (count < 0) return SSN_ERR_INVALID;
    ssn__w_init(&w, out, cap);
    for (i = 0; i < count; i++) {
        if (i > 0) ssn__w_char(&w, '&');
        ssn__w_bytes(&w, query + parts[i].start, parts[i].len);
    }
    if (w.len >= cap) return SSN_ERR_BUFFER;
    return ssn__w_finish(&w, out_len);
}

ssn_result ssn_canonical_request(const char *method, const char *path, const char *query, const char *host,
                                 const char *date, const char *nonce, const uint8_t *body, size_t body_len,
                                 char *out, size_t cap, size_t *out_len) {
    ssn__writer w;
    sink s;
    ssn_result r;
    ssn__w_init(&w, out, cap);
    s.w = &w;
    s.mac = NULL;
    r = canonical(&s, method, path, query, host, date, nonce, body, body_len);
    if (r != SSN_OK) return r;
    if (w.len >= cap) return SSN_ERR_BUFFER;
    return ssn__w_finish(&w, out_len);
}

ssn_result ssn_sign_http(const ssn_keys *keys, const char *method, const char *path, const char *query,
                         const char *host, const char *date, const char *nonce, const uint8_t *body,
                         size_t body_len, ssn_signed_headers *out) {
    ssn_hmac_ctx mac;
    sink s;
    uint8_t digest[32];
    char signature[48];
    ssn__writer w;
    ssn_result r;
    if (keys == NULL || out == NULL || date == NULL || nonce == NULL) return SSN_ERR_INVALID;
    if (strlen(date) >= SSN_DATE_SIZE || strlen(nonce) >= SSN_NONCE_SIZE) return SSN_ERR_INVALID;
    ssn_hmac_sha256_init(&mac, keys->http_key, SSN_KEY_BYTES);
    s.w = NULL;
    s.mac = &mac;
    r = canonical(&s, method, path, query, host, date, nonce, body, body_len);
    if (r != SSN_OK) return r;
    ssn_hmac_sha256_final(&mac, digest);
    ssn_base64(digest, 32, signature, sizeof signature, NULL);
    ssn__w_init(&w, out->authorization, sizeof out->authorization);
    ssn__w_str(&w, "SS-HMAC Credential=");
    ssn__w_str(&w, keys->kid);
    ssn__w_str(&w, "/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=");
    ssn__w_str(&w, signature);
    if (w.len >= w.cap || ssn__w_finish(&w, NULL) != SSN_OK) return SSN_ERR_BUFFER;
    strcpy(out->date, date);
    strcpy(out->nonce, nonce);
    return SSN_OK;
}

/* ------------------------------------------------------------------ date and nonce */

ssn_result ssn_format_date(int64_t unix_seconds, int milliseconds, char out[SSN_DATE_SIZE]) {
    int64_t days = unix_seconds >= 0 ? unix_seconds / 86400 : -((-unix_seconds + 86399) / 86400);
    int64_t secs = unix_seconds - days * 86400;
    int64_t z = days + 719468;
    int64_t era = (z >= 0 ? z : z - 146096) / 146097;
    int64_t doe = z - era * 146097;
    int64_t yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    int64_t y = yoe + era * 400;
    int64_t doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    int64_t mp = (5 * doy + 2) / 153;
    int64_t d = doy - (153 * mp + 2) / 5 + 1;
    int64_t m = mp < 10 ? mp + 3 : mp - 9;
    int fields[7];
    int i;
    char *p = out;
    if (m <= 2) y++;
    if (y < 0 || y > 9999 || milliseconds < 0 || milliseconds > 999) return SSN_ERR_INVALID;
    fields[0] = (int)y;
    fields[1] = (int)m;
    fields[2] = (int)d;
    fields[3] = (int)(secs / 3600);
    fields[4] = (int)(secs / 60 % 60);
    fields[5] = (int)(secs % 60);
    fields[6] = milliseconds;
    for (i = 0; i < 7; i++) {
        static const char after[7] = {'-', '-', 'T', ':', ':', '.', 'Z'};
        int width = i == 0 ? 4 : (i == 6 ? 3 : 2), k;
        for (k = width - 1; k >= 0; k--) {
            int v = fields[i], q = k;
            while (q-- > 0) v /= 10;
            *p++ = (char)('0' + v % 10);
        }
        *p++ = after[i];
    }
    *p = '\0';
    return SSN_OK;
}

void ssn_format_uuid4(const uint8_t random[16], char out[SSN_NONCE_SIZE]) {
    static const char digits[] = "0123456789abcdef";
    uint8_t b[16];
    int i, n = 0;
    memcpy(b, random, 16);
    b[6] = (uint8_t)((b[6] & 0x0F) | 0x40);
    b[8] = (uint8_t)((b[8] & 0x3F) | 0x80);
    for (i = 0; i < 16; i++) {
        if (i == 4 || i == 6 || i == 8 || i == 10) out[n++] = '-';
        out[n++] = digits[b[i] >> 4];
        out[n++] = digits[b[i] & 15];
    }
    out[n] = '\0';
}

/* ------------------------------------------------------------------ cadence */

bool ssn_cadence_allows(bool sent_before, double last_sent_at, int64_t last_sent_update, double now,
                        int64_t last_update, double min_interval) {
    if (!sent_before) return true;
    return !(now - last_sent_at < min_interval || last_update <= last_sent_update);
}

static const ssn_cadence_slot *find_slot(const ssn_cadence_slot *slots, size_t count, const char *id) {
    size_t i;
    for (i = 0; i < count; i++) {
        if (slots[i].id[0] != '\0' && strncmp(slots[i].id, id, SSN_ID_MAX) == 0) return &slots[i];
    }
    return NULL;
}

bool ssn_cadence_check(const ssn_cadence_slot *slots, size_t count, const char *id, double now,
                       int64_t last_update, double min_interval) {
    const ssn_cadence_slot *s = find_slot(slots, count, id);
    if (s == NULL) return true;
    return ssn_cadence_allows(true, s->sent_at, s->last_update, now, last_update, min_interval);
}

void ssn_cadence_record(ssn_cadence_slot *slots, size_t count, const char *id, double now, int64_t last_update) {
    ssn_cadence_slot *s = (ssn_cadence_slot *)find_slot(slots, count, id);
    size_t i;
    if (count == 0) return;
    if (s == NULL) {
        for (i = 0; i < count && s == NULL; i++) {
            if (slots[i].id[0] == '\0') s = &slots[i];
        }
    }
    if (s == NULL) {
        s = &slots[0];
        for (i = 1; i < count; i++) {
            if (slots[i].sent_at < s->sent_at) s = &slots[i];
        }
    }
    ssn__copy(s->id, sizeof s->id, id, strlen(id));
    s->sent_at = now;
    s->last_update = last_update;
}

/* ------------------------------------------------------------------ units */

#define SSN_METRES_PER_FOOT 0.3048
#define SSN_METRES_PER_SECOND_PER_KNOT (1852.0 / 3600.0)
#define SSN_METRES_PER_SECOND_PER_FOOT_PER_MINUTE (0.3048 / 60.0)
#define SSN_KILOMETRES_PER_NAUTICAL_MILE 1.852

double ssn_feet_to_metres(double feet) { return feet * SSN_METRES_PER_FOOT; }
double ssn_metres_to_feet(double metres) { return metres / SSN_METRES_PER_FOOT; }
double ssn_knots_to_metres_per_second(double knots) { return knots * SSN_METRES_PER_SECOND_PER_KNOT; }
double ssn_metres_per_second_to_knots(double metres_per_second) {
    return metres_per_second / SSN_METRES_PER_SECOND_PER_KNOT;
}
double ssn_feet_per_minute_to_metres_per_second(double feet_per_minute) {
    return feet_per_minute * SSN_METRES_PER_SECOND_PER_FOOT_PER_MINUTE;
}
double ssn_metres_per_second_to_feet_per_minute(double metres_per_second) {
    return metres_per_second / SSN_METRES_PER_SECOND_PER_FOOT_PER_MINUTE;
}
double ssn_kilometres_to_nautical_miles(double kilometres) { return kilometres / SSN_KILOMETRES_PER_NAUTICAL_MILE; }
double ssn_nautical_miles_to_kilometres(double nautical_miles) {
    return nautical_miles * SSN_KILOMETRES_PER_NAUTICAL_MILE;
}
