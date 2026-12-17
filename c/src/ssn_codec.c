/* The two UDP layouts (API specification 5.2), the HTTPS bodies, and the decoding of replies and answers.
 * Portable core: no heap, no OS. The reference is BinaryUdpCodec and TextUdpCodec on the server and
 * _codec.py in the Python library; the shared test vectors keep them in agreement. */
#include <string.h>

#include "ssn_internal.h"

#define FLAG_CALL_SIGN 0x01
#define FLAG_VERTICAL_RATE 0x02
#define FLAG_ACCURACY 0x04
#define FLAG_ALTITUDE_ACCURACY 0x08
#define REPLY_FLAG_DISTANCE 0x04
#define REPLY_FLAG_TRANSPONDER 0x08
#define REPLY_FLAG_ADVISORY_RADIUS 0x10
#define RF_IDS_SHIFT 4
#define REPLY_TRAFFIC 0x01
#define REPLY_REFUSAL 0x02
#define TEXT_HEADER_LEN 51 /* "SSN1 " + 22 + " " + 22 + "\n" */
#define BINARY_HEADER_LEN 36

static ssn_result check_ready(const ssn_position *p, const char **why) {
    ssn_result r = ssn_position_validate(p, why);
    if (r != SSN_OK) return r;
    if (p->last_update <= 0) {
        if (why) *why = "last_update: the UTC time of the fix in seconds (the core has no clock)";
        return SSN_ERR_INVALID;
    }
    return SSN_OK;
}

/* ------------------------------------------------------------------ text payload */

ssn_result ssn_text_payload(const ssn_position *p, char *out, size_t cap, size_t *out_len) {
    ssn__writer w;
    size_t i;
    ssn_result r = check_ready(p, NULL);
    if (r != SSN_OK) return r;
    ssn__w_init(&w, out, cap);
    ssn__w_char(&w, '[');
    ssn__w_json_string(&w, p->id);
    ssn__w_char(&w, ',');
    ssn__w_number(&w, p->latitude);
    ssn__w_char(&w, ',');
    ssn__w_number(&w, p->longitude);
    ssn__w_char(&w, ',');
    ssn__w_number(&w, p->altitude);
    ssn__w_char(&w, ',');
    ssn__w_int(&w, p->last_update);
    ssn__w_char(&w, ',');
    ssn__w_number(&w, p->ground_speed);
    ssn__w_char(&w, ',');
    ssn__w_number(&w, p->course);
    ssn__w_char(&w, ',');
    ssn__w_int(&w, (int64_t)p->aircraft_type);
    ssn__w_str(&w, p->status == SSN_GROUNDED ? ",\"G\"" : ",\"A\"");
    /* Elements 9 to 11 are optional: trailing absent ones are left out, others are null. */
    if (p->has_vertical_rate || p->call_sign != NULL || p->rf_id_count > 0) {
        ssn__w_char(&w, ',');
        if (p->has_vertical_rate) {
            ssn__w_number(&w, p->vertical_rate);
        } else {
            ssn__w_str(&w, "null");
        }
    }
    if (p->call_sign != NULL || p->rf_id_count > 0) {
        ssn__w_char(&w, ',');
        if (p->call_sign != NULL) {
            ssn__w_json_string(&w, p->call_sign);
        } else {
            ssn__w_str(&w, "null");
        }
    }
    if (p->rf_id_count > 0) {
        ssn__w_str(&w, ",[");
        for (i = 0; i < p->rf_id_count; i++) {
            if (i > 0) ssn__w_char(&w, ',');
            ssn__w_json_string(&w, p->rf_ids[i]);
        }
        ssn__w_char(&w, ']');
    }
    ssn__w_char(&w, ']');
    return ssn__w_finish(&w, out_len);
}

/* ------------------------------------------------------------------ binary payload */

typedef struct {
    uint8_t *buf;
    size_t cap;
    size_t len;
    bool overflow;
} bw;

static void put(bw *b, const void *data, size_t n) {
    if (b->overflow || n > b->cap - b->len) {
        b->overflow = true;
        return;
    }
    memcpy(b->buf + b->len, data, n);
    b->len += n;
}

static void put_u8(bw *b, unsigned v) {
    uint8_t x = (uint8_t)v;
    put(b, &x, 1);
}

static void put_u16(bw *b, uint32_t v) {
    uint8_t x[2];
    x[0] = (uint8_t)(v >> 8);
    x[1] = (uint8_t)v;
    put(b, x, 2);
}

static void put_u32(bw *b, uint32_t v) {
    uint8_t x[4];
    x[0] = (uint8_t)(v >> 24);
    x[1] = (uint8_t)(v >> 16);
    x[2] = (uint8_t)(v >> 8);
    x[3] = (uint8_t)v;
    put(b, x, 4);
}

static void put_string(bw *b, const char *s) {
    size_t n = strlen(s);
    put_u8(b, (unsigned)n);
    put(b, s, n);
}

/* Scales and rounds into [lo, hi]; false when the value does not fit the field. */
static bool scaled(double x, double factor, double lo, double hi, int64_t *out) {
    double v = x * factor;
    if (!(v + 0.5 >= lo && v + 0.5 < hi + 1)) return false;
    *out = ssn__round(v);
    return *out >= (int64_t)lo && *out <= (int64_t)hi;
}

ssn_result ssn_binary_payload(const ssn_position *p, uint8_t *out, size_t cap, size_t *out_len) {
    bw b;
    int64_t lat, lng, alt, gs, course, vr = 0, acc = 0, altacc = 0;
    unsigned flags;
    size_t i;
    ssn_result r = check_ready(p, NULL);
    if (r != SSN_OK) return r;
    if (p->call_sign != NULL && strlen(p->call_sign) > 255) return SSN_ERR_INVALID;
    for (i = 0; i < p->rf_id_count; i++) {
        if (strlen(p->rf_ids[i]) > 255) return SSN_ERR_INVALID;
    }
    if (!scaled(p->latitude, 1e7, -2147483648.0, 2147483647.0, &lat) ||
        !scaled(p->longitude, 1e7, -2147483648.0, 2147483647.0, &lng) ||
        !scaled(p->altitude, 1, -32768, 32767, &alt) || !scaled(p->ground_speed, 10, 0, 65535, &gs) ||
        !scaled(p->course, 10, 0, 65535, &course) ||
        (p->has_vertical_rate && !scaled(p->vertical_rate, 10, -32768, 32767, &vr)) ||
        (p->has_accuracy && !scaled(p->accuracy, 1, 0, 65535, &acc)) ||
        (p->has_altitude_accuracy && !scaled(p->altitude_accuracy, 1, 0, 65535, &altacc)))
        return SSN_ERR_INVALID;
    flags = (p->call_sign != NULL ? FLAG_CALL_SIGN : 0) | (p->has_vertical_rate ? FLAG_VERTICAL_RATE : 0) |
            (p->has_accuracy ? FLAG_ACCURACY : 0) | (p->has_altitude_accuracy ? FLAG_ALTITUDE_ACCURACY : 0) |
            ((unsigned)p->rf_id_count << RF_IDS_SHIFT);
    b.buf = out;
    b.cap = cap;
    b.len = 0;
    b.overflow = false;
    put_u8(&b, flags);
    put_string(&b, p->id);
    put_u32(&b, (uint32_t)lat);
    put_u32(&b, (uint32_t)lng);
    put_u16(&b, (uint32_t)(uint16_t)(int16_t)alt);
    put_u32(&b, (uint32_t)((uint64_t)p->last_update & 0xFFFFFFFFu));
    put_u16(&b, (uint32_t)gs);
    put_u16(&b, (uint32_t)course);
    put_u8(&b, (unsigned)p->aircraft_type);
    put_u8(&b, p->status == SSN_GROUNDED ? 0u : 1u);
    if (p->has_vertical_rate) put_u16(&b, (uint32_t)(uint16_t)(int16_t)vr);
    if (p->has_accuracy) put_u16(&b, (uint32_t)acc);
    if (p->has_altitude_accuracy) put_u16(&b, (uint32_t)altacc);
    if (p->call_sign != NULL) put_string(&b, p->call_sign);
    for (i = 0; i < p->rf_id_count; i++) put_string(&b, p->rf_ids[i]);
    if (b.overflow) return SSN_ERR_BUFFER;
    if (out_len) *out_len = b.len;
    return SSN_OK;
}

/* ------------------------------------------------------------------ datagrams */

ssn_result ssn_encode_datagram(const ssn_keys *keys, const ssn_position *p, ssn_udp_layout layout, uint8_t *out,
                               size_t cap, size_t *out_len) {
    uint8_t signature[SSN_UDP_SIGNATURE_BYTES];
    size_t n = 0;
    ssn_result r;
    if (keys == NULL || out == NULL) return SSN_ERR_INVALID;
    r = check_ready(p, NULL);
    if (r != SSN_OK) return r;
    if (layout == SSN_LAYOUT_TEXT) {
        char sig[SSN_KID_SIZE];
        if (cap < TEXT_HEADER_LEN) return SSN_ERR_BUFFER;
        r = ssn_text_payload(p, (char *)out + TEXT_HEADER_LEN, cap - TEXT_HEADER_LEN, &n);
        if (r != SSN_OK) return r;
        ssn_sign_udp(keys, out + TEXT_HEADER_LEN, n, signature);
        ssn_base64url(signature, sizeof signature, sig, sizeof sig, NULL);
        memcpy(out, "SSN1 ", 5);
        memcpy(out + 5, keys->kid, 22);
        out[27] = ' ';
        memcpy(out + 28, sig, 22);
        out[50] = '\n';
        if (out_len) *out_len = TEXT_HEADER_LEN + n;
        return SSN_OK;
    }
    if (layout != SSN_LAYOUT_BINARY) return SSN_ERR_INVALID;
    if (cap < BINARY_HEADER_LEN) return SSN_ERR_BUFFER;
    r = ssn_binary_payload(p, out + BINARY_HEADER_LEN, cap - BINARY_HEADER_LEN, &n);
    if (r != SSN_OK) return r;
    ssn_sign_udp(keys, out + BINARY_HEADER_LEN, n, signature);
    memcpy(out, "SSN2", 4);
    memcpy(out + 4, keys->kid_bytes, SSN_KID_BYTES);
    memcpy(out + 20, signature, SSN_UDP_SIGNATURE_BYTES);
    if (out_len) *out_len = BINARY_HEADER_LEN + n;
    return SSN_OK;
}

/* ------------------------------------------------------------------ HTTPS bodies */

static void position_object(ssn__writer *w, const ssn_position *p) {
    size_t i;
    ssn__w_str(w, "{\"id\":");
    ssn__w_json_string(w, p->id);
    ssn__w_str(w, ",\"latitude\":");
    ssn__w_number(w, p->latitude);
    ssn__w_str(w, ",\"longitude\":");
    ssn__w_number(w, p->longitude);
    ssn__w_str(w, ",\"altitude\":");
    ssn__w_number(w, p->altitude);
    ssn__w_str(w, ",\"last_update\":");
    ssn__w_int(w, p->last_update);
    ssn__w_str(w, ",\"ground_speed\":");
    ssn__w_number(w, p->ground_speed);
    ssn__w_str(w, ",\"course\":");
    ssn__w_number(w, p->course);
    ssn__w_str(w, ",\"aircraft_type\":");
    ssn__w_json_string(w, ssn_type_name((int)p->aircraft_type));
    ssn__w_str(w, p->status == SSN_GROUNDED ? ",\"status\":\"GROUNDED\"" : ",\"status\":\"AIRBORNE\"");
    if (p->has_vertical_rate) {
        ssn__w_str(w, ",\"vertical_rate\":");
        ssn__w_number(w, p->vertical_rate);
    }
    if (p->call_sign != NULL) {
        ssn__w_str(w, ",\"call_sign\":");
        ssn__w_json_string(w, p->call_sign);
    }
    if (p->rf_id_count > 0) {
        ssn__w_str(w, ",\"rf_ids\":[");
        for (i = 0; i < p->rf_id_count; i++) {
            if (i > 0) ssn__w_char(w, ',');
            ssn__w_json_string(w, p->rf_ids[i]);
        }
        ssn__w_char(w, ']');
    }
    if (p->has_accuracy) {
        ssn__w_str(w, ",\"accuracy\":");
        ssn__w_number(w, p->accuracy);
    }
    if (p->has_altitude_accuracy) {
        ssn__w_str(w, ",\"altitude_accuracy\":");
        ssn__w_number(w, p->altitude_accuracy);
    }
    ssn__w_char(w, '}');
}

ssn_result ssn_position_json(const ssn_position *p, char *out, size_t cap, size_t *out_len) {
    ssn__writer w;
    ssn_result r = check_ready(p, NULL);
    if (r != SSN_OK) return r;
    ssn__w_init(&w, out, cap);
    position_object(&w, p);
    return ssn__w_finish(&w, out_len);
}

ssn_result ssn_positions_json(const ssn_position *positions, size_t count, char *out, size_t cap, size_t *out_len) {
    ssn__writer w;
    size_t i;
    for (i = 0; i < count; i++) {
        ssn_result r = check_ready(&positions[i], NULL);
        if (r != SSN_OK) return r;
    }
    ssn__w_init(&w, out, cap);
    ssn__w_char(&w, '[');
    for (i = 0; i < count; i++) {
        if (i > 0) ssn__w_char(&w, ',');
        position_object(&w, &positions[i]);
    }
    ssn__w_char(&w, ']');
    return ssn__w_finish(&w, out_len);
}

/* ------------------------------------------------------------------ binary replies */

typedef struct {
    const uint8_t *p;
    size_t len;
    size_t o;
    bool error;
} br;

static unsigned get_u8(br *b) {
    if (b->o + 1 > b->len) {
        b->error = true;
        return 0;
    }
    return b->p[b->o++];
}

static uint32_t get_u16(br *b) {
    uint32_t v;
    if (b->o + 2 > b->len) {
        b->error = true;
        return 0;
    }
    v = ((uint32_t)b->p[b->o] << 8) | b->p[b->o + 1];
    b->o += 2;
    return v;
}

static uint32_t get_u32(br *b) {
    uint32_t v;
    if (b->o + 4 > b->len) {
        b->error = true;
        return 0;
    }
    v = ((uint32_t)b->p[b->o] << 24) | ((uint32_t)b->p[b->o + 1] << 16) | ((uint32_t)b->p[b->o + 2] << 8) |
        b->p[b->o + 3];
    b->o += 4;
    return v;
}

static void get_string(br *b, char *out, size_t cap) {
    unsigned n = get_u8(b);
    if (b->error || b->o + n > b->len) {
        b->error = true;
        if (cap > 0) out[0] = '\0';
        return;
    }
    ssn__copy(out, cap, (const char *)b->p + b->o, n);
    b->o += n;
}

static int32_t as_i32(uint32_t v) { return v >= 0x80000000u ? -(int32_t)(0xFFFFFFFFu - v) - 1 : (int32_t)v; }
static int32_t as_i16(uint32_t v) { return v >= 0x8000u ? (int32_t)v - 0x10000 : (int32_t)v; }

/* ADVISORY, whatever the case: an activity announced in an area rather than an aircraft. */
static bool is_advisory_type(const char *s) {
    static const char advisory[] = "ADVISORY";
    size_t i;
    for (i = 0; i < sizeof advisory; i++) {
        char c = s[i];
        if (c >= 'a' && c <= 'z') c = (char)(c - 'a' + 'A');
        if (c != advisory[i]) return false;
    }
    return true;
}

static ssn_aircraft_type type_of(long code) {
    return code >= 0 && code < SSN_TYPE_COUNT ? (ssn_aircraft_type)code : SSN_TYPE_UNKNOWN;
}

static ssn_result decode_binary(const uint8_t *data, size_t len, ssn_reply *reply, ssn_traffic_item *items,
                                size_t capacity) {
    br b;
    unsigned kind, count, k;
    b.p = data;
    b.len = len;
    b.o = 4;
    b.error = false;
    kind = get_u8(&b);
    if (kind == REPLY_REFUSAL) {
        uint32_t mlen;
        ssn_refusal *r = &reply->refusal;
        reply->kind = SSN_REPLY_REFUSAL;
        r->status = (int)get_u16(&b);
        get_string(&b, r->reason, sizeof r->reason);
        get_string(&b, r->field, sizeof r->field);
        r->has_field = r->field[0] != '\0';
        mlen = get_u16(&b);
        if (b.error || b.o + mlen > len) return SSN_ERR_DECODE;
        ssn__copy(r->message, sizeof r->message, (const char *)data + b.o, mlen);
        return SSN_OK;
    }
    if (kind != REPLY_TRAFFIC) return SSN_ERR_DECODE;
    reply->kind = SSN_REPLY_TRAFFIC;
    reply->index = get_u8(&b);
    reply->total = get_u8(&b);
    count = get_u8(&b);
    reply->declared = count;
    if (b.error) return SSN_ERR_DECODE;
    for (k = 0; k < count; k++) {
        ssn_traffic_item scratch;
        ssn_traffic_item *t = k < capacity ? &items[k] : &scratch;
        unsigned flags;
        memset(t, 0, sizeof *t);
        get_string(&b, t->id, sizeof t->id);
        t->latitude = as_i32(get_u32(&b)) / 1e7;
        t->longitude = as_i32(get_u32(&b)) / 1e7;
        t->has_altitude = true;
        t->altitude = as_i16(get_u16(&b));
        t->last_update = get_u32(&b);
        t->has_ground_speed = true;
        t->ground_speed = get_u16(&b) / 10.0;
        t->has_course = true;
        t->course = get_u16(&b) / 10.0;
        t->aircraft_type = type_of((long)get_u8(&b));
        t->status = get_u8(&b) == 0 ? SSN_GROUNDED : SSN_AIRBORNE;
        flags = get_u8(&b);
        if (flags & FLAG_VERTICAL_RATE) {
            t->has_vertical_rate = true;
            t->vertical_rate = as_i16(get_u16(&b)) / 10.0;
        }
        if (flags & REPLY_FLAG_DISTANCE) {
            t->has_distance = true;
            t->distance = get_u32(&b);
        }
        if (flags & FLAG_CALL_SIGN) {
            t->has_call_sign = true;
            get_string(&b, t->call_sign, sizeof t->call_sign);
        }
        if (flags & REPLY_FLAG_TRANSPONDER) {
            t->has_transponder_type = true;
            get_string(&b, t->transponder_type, sizeof t->transponder_type);
            t->is_advisory = is_advisory_type(t->transponder_type);
        }
        if (flags & REPLY_FLAG_ADVISORY_RADIUS) {
            /* An advisory's radius in metres (specification 4.9, 5.2), the last field of the item: a reader that
             * skipped it would misread every item after the advisory. */
            t->has_advisory_radius = true;
            t->advisory_radius = (long)get_u16(&b);
        }
        if (b.error) return SSN_ERR_DECODE;
    }
    reply->count = count < capacity ? count : capacity;
    return SSN_OK;
}

/* ------------------------------------------------------------------ JSON items */

/* One traffic item as a positional array (text replies): elements 0 to 10 of a position, then
 * transponder_type and distance, and for an advisory a fourteenth element, its radius in metres. Missing trailing
 * elements are absent; elements beyond the fourteenth are skipped. */
static bool row_item(ssn__json *j, ssn_traffic_item *t) {
    bool first = true, has;
    int index = 0;
    double v;
    char status[4];
    memset(t, 0, sizeof *t);
    if (!ssn__json_expect(j, '[')) return false;
    while (ssn__json_more(j, ']', &first)) {
        switch (index++) {
        case 0:
            if (!ssn__json_opt_string(j, &has, t->id, sizeof t->id)) return false;
            break;
        case 1:
            if (!ssn__json_opt_number(j, &has, &t->latitude)) return false;
            break;
        case 2:
            if (!ssn__json_opt_number(j, &has, &t->longitude)) return false;
            break;
        case 3:
            if (!ssn__json_opt_number(j, &t->has_altitude, &t->altitude)) return false;
            break;
        case 4:
            if (!ssn__json_opt_number(j, &has, &v)) return false;
            t->last_update = has ? (int64_t)v : 0;
            break;
        case 5:
            if (!ssn__json_opt_number(j, &t->has_ground_speed, &t->ground_speed)) return false;
            break;
        case 6:
            if (!ssn__json_opt_number(j, &t->has_course, &t->course)) return false;
            break;
        case 7:
            if (!ssn__json_opt_number(j, &has, &v)) return false;
            t->aircraft_type = has ? type_of((long)v) : SSN_TYPE_UNKNOWN;
            break;
        case 8:
            if (!ssn__json_opt_string(j, &has, status, sizeof status)) return false;
            t->status = has && strcmp(status, "G") == 0 ? SSN_GROUNDED : SSN_AIRBORNE;
            break;
        case 9:
            if (!ssn__json_opt_number(j, &t->has_vertical_rate, &t->vertical_rate)) return false;
            break;
        case 10:
            if (!ssn__json_opt_string(j, &t->has_call_sign, t->call_sign, sizeof t->call_sign)) return false;
            break;
        case 11:
            if (!ssn__json_opt_string(j, &t->has_transponder_type, t->transponder_type,
                                      sizeof t->transponder_type))
                return false;
            t->is_advisory = t->has_transponder_type && is_advisory_type(t->transponder_type);
            break;
        case 12:
            if (!ssn__json_opt_number(j, &t->has_distance, &v)) return false;
            t->distance = t->has_distance && v > 0 ? (uint32_t)v : 0;
            break;
        case 13:
            /* An advisory's radius in metres (specification 4.9, 5.2). */
            if (!ssn__json_opt_number(j, &t->has_advisory_radius, &v)) return false;
            t->advisory_radius = t->has_advisory_radius && v > 0 ? (long)v : 0;
            break;
        default:
            if (!ssn__json_skip(j)) return false;
        }
    }
    return !j->error;
}

/* The advisory object of an item (specification 4.9): radius and remarks are read, area (the GeoJSON outline) is
 * skipped. */
static bool advisory_object(ssn__json *j, ssn_traffic_item *t) {
    bool first = true, has;
    double v;
    char key[24];
    if (ssn__json_null(j)) return true;
    if (!ssn__json_expect(j, '{')) return false;
    while (ssn__json_more(j, '}', &first)) {
        if (!ssn__json_string(j, key, sizeof key) || !ssn__json_expect(j, ':')) return false;
        if (strcmp(key, "radius") == 0) {
            if (!ssn__json_opt_number(j, &t->has_advisory_radius, &v)) return false;
            t->advisory_radius = t->has_advisory_radius && v > 0 ? (long)v : 0;
        } else if (strcmp(key, "remarks") == 0) {
            if (!ssn__json_opt_string(j, &has, t->advisory_remarks, sizeof t->advisory_remarks)) return false;
            if (!has) t->advisory_remarks[0] = '\0';
        } else if (!ssn__json_skip(j)) {
            return false;
        }
    }
    return !j->error;
}

/* One traffic item as an object (HTTPS answers). Unknown members are ignored. */
static bool object_item(ssn__json *j, ssn_traffic_item *t) {
    bool first = true, has;
    double v;
    char key[24];
    char text[32];
    memset(t, 0, sizeof *t);
    if (!ssn__json_expect(j, '{')) return false;
    while (ssn__json_more(j, '}', &first)) {
        if (!ssn__json_string(j, key, sizeof key) || !ssn__json_expect(j, ':')) return false;
        if (strcmp(key, "id") == 0) {
            if (!ssn__json_opt_string(j, &has, t->id, sizeof t->id)) return false;
        } else if (strcmp(key, "latitude") == 0) {
            if (!ssn__json_opt_number(j, &has, &t->latitude)) return false;
        } else if (strcmp(key, "longitude") == 0) {
            if (!ssn__json_opt_number(j, &has, &t->longitude)) return false;
        } else if (strcmp(key, "altitude") == 0) {
            if (!ssn__json_opt_number(j, &t->has_altitude, &t->altitude)) return false;
        } else if (strcmp(key, "last_update") == 0) {
            if (!ssn__json_opt_number(j, &has, &v)) return false;
            t->last_update = has ? (int64_t)v : 0;
        } else if (strcmp(key, "ground_speed") == 0) {
            if (!ssn__json_opt_number(j, &t->has_ground_speed, &t->ground_speed)) return false;
        } else if (strcmp(key, "course") == 0) {
            if (!ssn__json_opt_number(j, &t->has_course, &t->course)) return false;
        } else if (strcmp(key, "aircraft_type") == 0) {
            int code;
            if (!ssn__json_opt_string(j, &has, text, sizeof text)) return false;
            code = has ? ssn_type_code(text) : -1;
            t->aircraft_type = code >= 0 ? (ssn_aircraft_type)code : SSN_TYPE_UNKNOWN;
        } else if (strcmp(key, "status") == 0) {
            if (!ssn__json_opt_string(j, &has, text, sizeof text)) return false;
            t->status = has && strcmp(text, "GROUNDED") == 0 ? SSN_GROUNDED : SSN_AIRBORNE;
        } else if (strcmp(key, "vertical_rate") == 0) {
            if (!ssn__json_opt_number(j, &t->has_vertical_rate, &t->vertical_rate)) return false;
        } else if (strcmp(key, "call_sign") == 0) {
            if (!ssn__json_opt_string(j, &t->has_call_sign, t->call_sign, sizeof t->call_sign)) return false;
        } else if (strcmp(key, "transponder_type") == 0) {
            if (!ssn__json_opt_string(j, &t->has_transponder_type, t->transponder_type, sizeof t->transponder_type))
                return false;
            t->is_advisory = t->has_transponder_type && is_advisory_type(t->transponder_type);
        } else if (strcmp(key, "advisory") == 0) {
            if (!advisory_object(j, t)) return false;
        } else if (strcmp(key, "distance") == 0) {
            if (!ssn__json_opt_number(j, &t->has_distance, &v)) return false;
            t->distance = t->has_distance && v > 0 ? (uint32_t)v : 0;
        } else if (!ssn__json_skip(j)) {
            return false;
        }
    }
    return !j->error;
}

/* A refusal object: reason, field, message and, in a text UDP refusal, an optional status. */
static bool refusal_object(ssn__json *j, ssn_refusal *r, bool *has_reason, bool *has_message) {
    bool first = true, has;
    double v;
    char key[24];
    if (!ssn__json_expect(j, '{')) return false;
    while (ssn__json_more(j, '}', &first)) {
        if (!ssn__json_string(j, key, sizeof key) || !ssn__json_expect(j, ':')) return false;
        if (strcmp(key, "reason") == 0) {
            if (!ssn__json_opt_string(j, has_reason, r->reason, sizeof r->reason)) return false;
        } else if (strcmp(key, "field") == 0) {
            if (!ssn__json_opt_string(j, &r->has_field, r->field, sizeof r->field)) return false;
        } else if (strcmp(key, "message") == 0) {
            if (!ssn__json_opt_string(j, has_message, r->message, sizeof r->message)) return false;
        } else if (strcmp(key, "status") == 0) {
            if (!ssn__json_opt_number(j, &has, &v)) return false;
            if (has) r->status = (int)v;
        } else if (!ssn__json_skip(j)) {
            return false;
        }
    }
    return !j->error;
}

/* ------------------------------------------------------------------ text replies */

static ssn_result decode_text(const uint8_t *data, size_t len, ssn_reply *reply, ssn_traffic_item *items,
                              size_t capacity) {
    const char *s = (const char *)data;
    const char *nl = memchr(s, '\n', len);
    size_t head = nl ? (size_t)(nl - s) : len;
    const char *body = nl ? nl + 1 : s + len;
    size_t body_len = (size_t)(s + len - body);
    const char *words[3];
    size_t word_len[3];
    int nwords = 0;
    size_t i = 0;
    ssn__json j;
    /* The header line, split on spaces. */
    while (i < head && nwords < 3) {
        while (i < head && (s[i] == ' ' || s[i] == '\t' || s[i] == '\r')) i++;
        if (i >= head) break;
        words[nwords] = s + i;
        while (i < head && s[i] != ' ' && s[i] != '\t' && s[i] != '\r') i++;
        word_len[nwords] = (size_t)(s + i - words[nwords]);
        nwords++;
    }
    if (nwords >= 2 && word_len[1] == 3 && memcmp(words[1], "ERR", 3) == 0) {
        bool has_reason = false, has_message = false;
        ssn_refusal *r = &reply->refusal;
        reply->kind = SSN_REPLY_REFUSAL;
        r->status = 400; /* the text layout carries no status code */
        ssn__json_init(&j, body, body_len);
        if (!refusal_object(&j, r, &has_reason, &has_message)) return SSN_ERR_DECODE;
        return SSN_OK;
    }
    if (nwords < 3 || word_len[1] != 2 || memcmp(words[1], "OK", 2) != 0) return SSN_ERR_DECODE;
    {
        unsigned index = 0, total = 0;
        size_t k = 0;
        bool slash = false;
        for (k = 0; k < word_len[2]; k++) {
            char c = words[2][k];
            if (c == '/' && !slash) {
                slash = true;
            } else if (c >= '0' && c <= '9') {
                unsigned *t = slash ? &total : &index;
                if (*t > 1000) return SSN_ERR_DECODE;
                *t = *t * 10u + (unsigned)(c - '0');
            } else {
                return SSN_ERR_DECODE;
            }
        }
        if (!slash) return SSN_ERR_DECODE;
        reply->kind = SSN_REPLY_TRAFFIC;
        reply->index = index;
        reply->total = total;
    }
    ssn__json_init(&j, body, body_len);
    if (ssn__json_peek(&j) == '\0') return SSN_OK;
    {
        bool first = true;
        size_t n = 0;
        if (!ssn__json_expect(&j, '[')) return SSN_ERR_DECODE;
        while (ssn__json_more(&j, ']', &first)) {
            ssn_traffic_item scratch;
            if (!row_item(&j, n < capacity ? &items[n] : &scratch)) return SSN_ERR_DECODE;
            n++;
        }
        if (j.error) return SSN_ERR_DECODE;
        reply->declared = n;
        reply->count = n < capacity ? n : capacity;
    }
    return SSN_OK;
}

ssn_result ssn_decode_reply(const uint8_t *data, size_t len, ssn_reply *reply, ssn_traffic_item *items,
                            size_t capacity) {
    if (data == NULL || reply == NULL || len < 5) return SSN_ERR_DECODE;
    memset(reply, 0, sizeof *reply);
    reply->index = 1;
    reply->total = 1;
    if (memcmp(data, "SSN2", 4) == 0) return decode_binary(data, len, reply, items, capacity);
    if (memcmp(data, "SSN1", 4) == 0) return decode_text(data, len, reply, items, capacity);
    return SSN_ERR_DECODE;
}

/* ------------------------------------------------------------------ HTTPS answers */

static bool limits_object(ssn__json *j, ssn_limits *l) {
    bool first = true;
    char key[24];
    if (ssn__json_null(j)) return true;
    if (!ssn__json_expect(j, '{')) return false;
    while (ssn__json_more(j, '}', &first)) {
        bool *has = NULL;
        double *value = NULL;
        if (!ssn__json_string(j, key, sizeof key) || !ssn__json_expect(j, ':')) return false;
        if (strcmp(key, "radius") == 0) {
            has = &l->has_radius;
            value = &l->radius;
        } else if (strcmp(key, "max_radius") == 0) {
            has = &l->has_max_radius;
            value = &l->max_radius;
        } else if (strcmp(key, "max_box_degrees") == 0) {
            has = &l->has_max_box_degrees;
            value = &l->max_box_degrees;
        } else if (strcmp(key, "max_aircraft") == 0) {
            has = &l->has_max_aircraft;
            value = &l->max_aircraft;
        }
        if (has != NULL && ssn__json_peek(j) != '"' && ssn__json_peek(j) != '{' && ssn__json_peek(j) != '[' &&
            ssn__json_peek(j) != 't' && ssn__json_peek(j) != 'f') {
            if (!ssn__json_opt_number(j, has, value)) return false;
        } else if (!ssn__json_skip(j)) {
            return false;
        }
    }
    return !j->error;
}

/* One item of an answer, in the aircraft pass or the advisory pass: written at items[*n] when it belongs to this
 * pass and fits, decoded into scratch otherwise. apart is true inside the advisories array, where every item is an
 * advisory whatever its type says. */
static bool answer_item(ssn__json *j, bool advisory_pass, bool apart, ssn_traffic_item *items, size_t *n,
                        size_t capacity, size_t *total) {
    ssn_traffic_item scratch;
    ssn_traffic_item *t = *n < capacity ? &items[*n] : &scratch;
    bool advisory;
    if (!object_item(j, t)) return false;
    if (apart) t->is_advisory = true;
    advisory = t->is_advisory;
    if (advisory != advisory_pass) return true; /* the other pass reads it */
    (*total)++;
    if (*n < capacity) (*n)++;
    return true;
}

/* One pass over an answer. The aircraft pass (advisory_pass false) writes the aircraft of traffic from items[0]
 * and counts both groups; the advisory pass writes the advisories, those of the advisories array and any among
 * the aircraft (an older server), from items[*n] on. */
static ssn_result answer_pass(const char *json, size_t len, ssn_answer *answer, ssn_traffic_item *items,
                              size_t *n, size_t capacity, bool advisory_pass) {
    ssn__json j;
    bool first = true;
    char key[24];
    size_t *total = advisory_pass ? &answer->advisory_total : &answer->traffic_total;
    ssn__json_init(&j, json, len);
    if (ssn__json_peek(&j) == '\0') return SSN_OK;
    if (!ssn__json_expect(&j, '{')) return SSN_ERR_DECODE;
    while (ssn__json_more(&j, '}', &first)) {
        if (!ssn__json_string(&j, key, sizeof key) || !ssn__json_expect(&j, ':')) return SSN_ERR_DECODE;
        if (strcmp(key, "accepted") == 0 && (ssn__json_peek(&j) == 't' || ssn__json_peek(&j) == 'f')) {
            if (!ssn__json_bool(&j, &answer->accepted)) return SSN_ERR_DECODE;
        } else if ((strcmp(key, "traffic") == 0 || strcmp(key, "advisories") == 0) && ssn__json_peek(&j) == '[') {
            bool f = true;
            bool apart = key[0] == 'a';
            ssn__json_expect(&j, '[');
            while (ssn__json_more(&j, ']', &f)) {
                if (!answer_item(&j, advisory_pass, apart, items, n, capacity, total)) return SSN_ERR_DECODE;
            }
        } else if (strcmp(key, "limits") == 0) {
            if (!limits_object(&j, &answer->limits)) return SSN_ERR_DECODE;
        } else if (!ssn__json_skip(&j)) {
            return SSN_ERR_DECODE;
        }
    }
    return j.error ? SSN_ERR_DECODE : SSN_OK;
}

ssn_result ssn_decode_answer(const char *json, size_t len, ssn_answer *answer, ssn_traffic_item *items,
                             size_t capacity) {
    size_t n = 0;
    ssn_result r;
    if (answer == NULL) return SSN_ERR_INVALID;
    memset(answer, 0, sizeof *answer);
    if (json == NULL) return SSN_ERR_DECODE;
    /* Two passes, so that the aircraft come first in the array whatever the order of the members, and an
     * advisory an older server left among the aircraft joins the others after them. */
    r = answer_pass(json, len, answer, items, &n, capacity, false);
    if (r != SSN_OK) return r;
    answer->count = n;
    r = answer_pass(json, len, answer, items, &n, capacity, true);
    if (r != SSN_OK) return r;
    answer->advisory_count = n - answer->count;
    return SSN_OK;
}

ssn_result ssn_decode_batch_answer(const char *json, size_t len, size_t *accepted_count, ssn_batch_refusal *refused,
                                   size_t capacity, size_t *count, size_t *refused_total) {
    ssn__json j;
    bool first = true;
    char key[24];
    size_t n = 0;
    if (accepted_count) *accepted_count = 0;
    if (json == NULL) return SSN_ERR_DECODE;
    ssn__json_init(&j, json, len);
    if (ssn__json_peek(&j) != '\0') {
        if (!ssn__json_expect(&j, '{')) return SSN_ERR_DECODE;
        while (ssn__json_more(&j, '}', &first)) {
            if (!ssn__json_string(&j, key, sizeof key) || !ssn__json_expect(&j, ':')) return SSN_ERR_DECODE;
            if (strcmp(key, "accepted_count") == 0 && ssn__json_peek(&j) != 'n') {
                double v;
                if (!ssn__json_number(&j, &v)) return SSN_ERR_DECODE;
                if (accepted_count) *accepted_count = v > 0 ? (size_t)v : 0;
            } else if (strcmp(key, "refused") == 0 && ssn__json_peek(&j) == '[') {
                bool f = true;
                ssn__json_expect(&j, '[');
                while (ssn__json_more(&j, ']', &f)) {
                    ssn_batch_refusal scratch;
                    ssn_batch_refusal *r = n < capacity ? &refused[n] : &scratch;
                    bool f2 = true, has;
                    char k2[24];
                    memset(r, 0, sizeof *r);
                    if (!ssn__json_expect(&j, '{')) return SSN_ERR_DECODE;
                    while (ssn__json_more(&j, '}', &f2)) {
                        if (!ssn__json_string(&j, k2, sizeof k2) || !ssn__json_expect(&j, ':'))
                            return SSN_ERR_DECODE;
                        if (strcmp(k2, "index") == 0) {
                            double v = 0;
                            if (!ssn__json_opt_number(&j, &has, &v)) return SSN_ERR_DECODE;
                            r->index = has && v > 0 ? (size_t)v : 0;
                        } else if (strcmp(k2, "id") == 0) {
                            if (!ssn__json_opt_string(&j, &has, r->id, sizeof r->id)) return SSN_ERR_DECODE;
                        } else if (strcmp(k2, "reason") == 0) {
                            if (!ssn__json_opt_string(&j, &has, r->refusal.reason, sizeof r->refusal.reason))
                                return SSN_ERR_DECODE;
                        } else if (strcmp(k2, "field") == 0) {
                            if (!ssn__json_opt_string(&j, &r->refusal.has_field, r->refusal.field,
                                                      sizeof r->refusal.field))
                                return SSN_ERR_DECODE;
                        } else if (strcmp(k2, "message") == 0) {
                            if (!ssn__json_opt_string(&j, &has, r->refusal.message, sizeof r->refusal.message))
                                return SSN_ERR_DECODE;
                        } else if (!ssn__json_skip(&j)) {
                            return SSN_ERR_DECODE;
                        }
                    }
                    if (j.error) return SSN_ERR_DECODE;
                    n++;
                }
            } else if (!ssn__json_skip(&j)) {
                return SSN_ERR_DECODE;
            }
        }
        if (j.error) return SSN_ERR_DECODE;
    }
    if (refused_total) *refused_total = n;
    if (count) *count = n < capacity ? n : capacity;
    return SSN_OK;
}

ssn_result ssn_decode_refusal(const char *json, size_t len, int http_status, ssn_refusal *refusal) {
    ssn__json j;
    bool has_reason = false, has_message = false;
    ssn_result result = SSN_OK;
    if (refusal == NULL) return SSN_ERR_INVALID;
    memset(refusal, 0, sizeof *refusal);
    if (json != NULL && len > 0) {
        ssn__json_init(&j, json, len);
        if (ssn__json_peek(&j) != '{' || !refusal_object(&j, refusal, &has_reason, &has_message)) {
            memset(refusal, 0, sizeof *refusal);
            has_reason = has_message = false;
            result = SSN_ERR_DECODE;
        }
    }
    refusal->status = http_status;
    if (!has_reason || refusal->reason[0] == '\0') {
        ssn__writer w;
        ssn__w_init(&w, refusal->reason, sizeof refusal->reason);
        ssn__w_str(&w, "http_");
        ssn__w_int(&w, http_status);
        ssn__w_finish(&w, NULL);
    }
    if (!has_message) refusal->message[0] = '\0';
    return result;
}
