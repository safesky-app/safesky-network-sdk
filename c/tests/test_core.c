/* The portable core: the shared test vectors (every value), the primitives and the decoders. */
#include <stdlib.h>

#include "harness.h"
#include "ssn_internal.h"

#if defined(SSN_TEST_ZLIB) && SSN_TEST_ZLIB
#include <zlib.h>
#endif

static char *hex_of(const void *data, size_t len, char *buf, size_t cap) {
    ssn_hex(data, len, buf, cap);
    return buf;
}

static ssn_keys vector_keys(void) {
    ssn_keys k;
    char key[128];
    ssn_keys_derive(jstr(jget(vectors(), "key"), key, sizeof key), &k);
    return k;
}

/* ------------------------------------------------------------------ positions from the vectors */

typedef struct {
    ssn_position p;
    char id[32];
    char call_sign[64];
    char rf[3][32];
} vpos;

static void load_position(jv o, vpos *v) {
    char text[32];
    jv x;
    size_t i;
    ssn_position_init(&v->p);
    v->p.id = jstr(jget(o, "id"), v->id, sizeof v->id);
    v->p.latitude = jnum(jget(o, "latitude"));
    v->p.longitude = jnum(jget(o, "longitude"));
    v->p.altitude = jnum(jget(o, "altitude"));
    v->p.ground_speed = jnum(jget(o, "ground_speed"));
    v->p.course = jnum(jget(o, "course"));
    v->p.aircraft_type = (ssn_aircraft_type)ssn_type_code(jstr(jget(o, "aircraft_type"), text, sizeof text));
    x = jget(o, "status");
    v->p.status = !jnull(x) && strcmp(jstr(x, text, sizeof text), "GROUNDED") == 0 ? SSN_GROUNDED : SSN_AIRBORNE;
    v->p.last_update = (int64_t)jnum(jget(o, "last_update"));
    x = jget(o, "vertical_rate");
    if (!jnull(x)) {
        v->p.has_vertical_rate = true;
        v->p.vertical_rate = jnum(x);
    }
    x = jget(o, "call_sign");
    if (!jnull(x)) v->p.call_sign = jstr(x, v->call_sign, sizeof v->call_sign);
    x = jget(o, "rf_ids");
    if (!jnull(x)) {
        v->p.rf_id_count = jlen(x);
        for (i = 0; i < v->p.rf_id_count && i < 3; i++) v->p.rf_ids[i] = jstr(jindex(x, i), v->rf[i], 32);
    }
    x = jget(o, "accuracy");
    if (!jnull(x)) {
        v->p.has_accuracy = true;
        v->p.accuracy = jnum(x);
    }
    x = jget(o, "altitude_accuracy");
    if (!jnull(x)) {
        v->p.has_altitude_accuracy = true;
        v->p.altitude_accuracy = jnum(x);
    }
}

static void check_item(jv e, const ssn_traffic_item *t) {
    char text[64];
    jv x;
    CHECK_STR(jstr(jget(e, "id"), text, sizeof text), t->id);
    CHECK(jnum(jget(e, "latitude")) == t->latitude);
    CHECK(jnum(jget(e, "longitude")) == t->longitude);
    x = jget(e, "altitude");
    CHECK(t->has_altitude == !jnull(x));
    if (!jnull(x)) CHECK(jnum(x) == t->altitude);
    CHECK_INT((long long)jnum(jget(e, "last_update")), t->last_update);
    x = jget(e, "ground_speed");
    CHECK(t->has_ground_speed == !jnull(x));
    if (!jnull(x)) CHECK(jnum(x) == t->ground_speed);
    x = jget(e, "course");
    CHECK(t->has_course == !jnull(x));
    if (!jnull(x)) CHECK(jnum(x) == t->course);
    CHECK_STR(jstr(jget(e, "aircraft_type"), text, sizeof text), ssn_type_name((int)t->aircraft_type));
    CHECK_STR(jstr(jget(e, "status"), text, sizeof text), t->status == SSN_GROUNDED ? "GROUNDED" : "AIRBORNE");
    x = jget(e, "vertical_rate");
    CHECK(t->has_vertical_rate == !jnull(x));
    if (!jnull(x)) CHECK(jnum(x) == t->vertical_rate);
    x = jget(e, "call_sign");
    CHECK(t->has_call_sign == !jnull(x));
    if (!jnull(x)) CHECK_STR(jstr(x, text, sizeof text), t->call_sign);
    x = jget(e, "transponder_type");
    CHECK(t->has_transponder_type == !jnull(x));
    if (!jnull(x)) CHECK_STR(jstr(x, text, sizeof text), t->transponder_type);
    x = jget(e, "distance");
    CHECK(t->has_distance == !jnull(x));
    if (!jnull(x)) CHECK_INT((long long)jnum(x), t->distance);
    x = jget(e, "advisory");
    CHECK(t->has_advisory_radius == !jnull(x));
    if (!jnull(x)) CHECK_INT((long long)jnum(jget(x, "radius")), t->advisory_radius);
    CHECK_STR("", t->advisory_remarks);
}

static size_t unhex(const char *hex, uint8_t *out, size_t cap) {
    size_t n = strlen(hex) / 2, i;
    for (i = 0; i < n && i < cap; i++) {
        unsigned v;
        sscanf(hex + 2 * i, "%2x", &v);
        out[i] = (uint8_t)v;
    }
    return n;
}

/* ------------------------------------------------------------------ vectors: signing */

static void test_kid_and_keys(void) {
    jv v = vectors();
    ssn_keys k = vector_keys();
    char text[128], hex[80];
    CHECK_STR(jstr(jget(v, "kid"), text, sizeof text), k.kid);
    CHECK_STR(jstr(jget(v, "http_key_hex"), text, sizeof text), hex_of(k.http_key, 32, hex, sizeof hex));
    CHECK_STR(jstr(jget(v, "udp_key_hex"), text, sizeof text), hex_of(k.udp_key, 32, hex, sizeof hex));
    CHECK(k.sandbox);
}

static void test_canonical_request_and_http_signature(void) {
    jv v = vectors();
    ssn_keys k = vector_keys();
    char method[16], path[64], query[64], host[64], date[64], nonce[64], body[1024], expected[1024], got[1024];
    char auth[256];
    size_t len = 0;
    ssn_signed_headers h;
    ssn_result r;
    jstr(jget(v, "method"), method, sizeof method);
    jstr(jget(v, "path"), path, sizeof path);
    jstr(jget(v, "query"), query, sizeof query);
    jstr(jget(v, "host"), host, sizeof host);
    jstr(jget(v, "date"), date, sizeof date);
    jstr(jget(v, "nonce"), nonce, sizeof nonce);
    jstr(jget(v, "body"), body, sizeof body);
    r = ssn_canonical_request(method, path, query, host, date, nonce, (const uint8_t *)body, strlen(body), got,
                              sizeof got, &len);
    CHECK_INT(SSN_OK, r);
    CHECK_STR(jstr(jget(v, "canonical_request"), expected, sizeof expected), got);
    CHECK_INT(strlen(got), len);
    r = ssn_sign_http(&k, method, path, query, host, date, nonce, (const uint8_t *)body, strlen(body), &h);
    CHECK_INT(SSN_OK, r);
    snprintf(auth, sizeof auth, "SS-HMAC Credential=%s/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=%s",
             k.kid, jstr(jget(v, "http_signature"), expected, sizeof expected));
    CHECK_STR(auth, h.authorization);
    CHECK_STR(date, h.date);
    CHECK_STR(nonce, h.nonce);
    /* Lowercase methods are signed in uppercase, as the server does. */
    r = ssn_sign_http(&k, "post", path, query, host, date, nonce, (const uint8_t *)body, strlen(body), &h);
    CHECK_STR(auth, h.authorization);
    /* Too small a buffer for the canonical request. */
    CHECK_INT(SSN_ERR_BUFFER, ssn_canonical_request(method, path, query, host, date, nonce, (const uint8_t *)body,
                                                    strlen(body), got, 40, &len));
}

static void test_udp_signature(void) {
    jv v = vectors();
    ssn_keys k = vector_keys();
    char body[1024], expected[64], got[64];
    uint8_t sig[16];
    jstr(jget(v, "body"), body, sizeof body);
    ssn_sign_udp(&k, (const uint8_t *)body, strlen(body), sig);
    ssn_base64url(sig, 16, got, sizeof got, NULL);
    CHECK_STR(jstr(jget(v, "udp_signature"), expected, sizeof expected), got);
}

static void test_query_is_sorted_as_raw_strings(void) {
    char out[64];
    CHECK_INT(SSN_OK, ssn_canonical_query("lat=50&b=1&a=2", out, sizeof out, NULL));
    CHECK_STR("a=2&b=1&lat=50", out);
    CHECK_INT(SSN_OK, ssn_canonical_query("", out, sizeof out, NULL));
    CHECK_STR("", out);
    CHECK_INT(SSN_OK, ssn_canonical_query(NULL, out, sizeof out, NULL));
    CHECK_STR("", out);
    CHECK_INT(SSN_OK, ssn_canonical_query("radius=5000&altitude_delta=600&a&a=1", out, sizeof out, NULL));
    CHECK_STR("a&a=1&altitude_delta=600&radius=5000", out);
    CHECK_INT(SSN_OK, ssn_canonical_query("bbox=4.3,50.6,4.6,50.9", out, sizeof out, NULL));
    CHECK_STR("bbox=4.3,50.6,4.6,50.9", out);
}

/* ------------------------------------------------------------------ vectors: datagrams and replies */

static void test_text_and_binary_datagrams(void) {
    jv v = vectors();
    jv list = jget(v, "udp_datagrams");
    ssn_keys k = vector_keys();
    size_t i, n = jlen(list);
    CHECK_INT(2, n);
    for (i = 0; i < n; i++) {
        jv d = jindex(list, i);
        vpos p;
        char expected[1024], got[1024], hex[1024];
        uint8_t buf[SSN_DATAGRAM_SIZE], sig[16];
        size_t len = 0, payload_len = 0;
        load_position(jget(d, "position"), &p);
        CHECK_INT(SSN_OK, ssn_text_payload(&p.p, got, sizeof got, &len));
        CHECK_STR(jstr(jget(d, "text_payload"), expected, sizeof expected), got);
        CHECK_INT(strlen(got), len);
        ssn_sign_udp(&k, (const uint8_t *)got, len, sig);
        ssn_base64url(sig, 16, hex, sizeof hex, NULL);
        CHECK_STR(jstr(jget(d, "text_signature"), expected, sizeof expected), hex);
        CHECK_INT(SSN_OK, ssn_encode_datagram(&k, &p.p, SSN_LAYOUT_TEXT, buf, sizeof buf, &len));
        memcpy(got, buf, len);
        got[len] = '\0';
        CHECK_STR(jstr(jget(d, "text_datagram"), expected, sizeof expected), got);
        CHECK_INT(SSN_OK, ssn_binary_payload(&p.p, buf, sizeof buf, &payload_len));
        CHECK_STR(jstr(jget(d, "binary_payload_hex"), expected, sizeof expected),
                  hex_of(buf, payload_len, hex, sizeof hex));
        ssn_sign_udp(&k, buf, payload_len, sig);
        CHECK_STR(jstr(jget(d, "binary_signature_hex"), expected, sizeof expected), hex_of(sig, 16, hex, sizeof hex));
        CHECK_INT(SSN_OK, ssn_encode_datagram(&k, &p.p, SSN_LAYOUT_BINARY, buf, sizeof buf, &len));
        CHECK_STR(jstr(jget(d, "binary_datagram_hex"), expected, sizeof expected), hex_of(buf, len, hex, sizeof hex));
        /* A buffer one byte short is refused, never overrun. */
        CHECK_INT(SSN_ERR_BUFFER, ssn_encode_datagram(&k, &p.p, SSN_LAYOUT_BINARY, buf, len - 1, &len));
    }
}

static void test_binary_reply_decodes(void) {
    jv r = jget(vectors(), "binary_reply");
    char hex[2048];
    uint8_t data[1024];
    size_t len = unhex(jstr(jget(r, "hex"), hex, sizeof hex), data, sizeof data), i;
    ssn_traffic_item items[SSN_REPLY_ITEMS_MAX];
    ssn_reply reply;
    jv expected = jget(r, "items");
    CHECK_INT(SSN_OK, ssn_decode_reply(data, len, &reply, items, SSN_REPLY_ITEMS_MAX));
    CHECK_INT(SSN_REPLY_TRAFFIC, reply.kind);
    CHECK_INT((long long)jnum(jget(r, "index")), reply.index);
    CHECK_INT((long long)jnum(jget(r, "total")), reply.total);
    CHECK_INT(jlen(expected), reply.count);
    for (i = 0; i < reply.count; i++) check_item(jindex(expected, i), &items[i]);
    /* A smaller array keeps the nearest aircraft and says how many there were. */
    CHECK_INT(SSN_OK, ssn_decode_reply(data, len, &reply, items, 1));
    CHECK_INT(1, reply.count);
    CHECK_INT(2, reply.declared);
    /* Truncated datagrams are not replies. */
    CHECK_INT(SSN_ERR_DECODE, ssn_decode_reply(data, len - 3, &reply, items, SSN_REPLY_ITEMS_MAX));
}

static void test_binary_refusal_decodes(void) {
    jv r = jget(vectors(), "binary_refusal");
    char hex[2048], text[512];
    uint8_t data[1024];
    size_t len = unhex(jstr(jget(r, "hex"), hex, sizeof hex), data, sizeof data);
    ssn_reply reply;
    CHECK_INT(SSN_OK, ssn_decode_reply(data, len, &reply, NULL, 0));
    CHECK_INT(SSN_REPLY_REFUSAL, reply.kind);
    CHECK_INT((long long)jnum(jget(r, "status")), reply.refusal.status);
    CHECK_STR(jstr(jget(r, "reason"), text, sizeof text), reply.refusal.reason);
    CHECK(reply.refusal.has_field);
    CHECK_STR(jstr(jget(r, "field"), text, sizeof text), reply.refusal.field);
    CHECK_STR(jstr(jget(r, "message"), text, sizeof text), reply.refusal.message);
}

static void test_text_reply_and_refusal_decode(void) {
    jv v = vectors();
    jv tr = jget(v, "text_reply");
    char datagram[2048];
    ssn_traffic_item items[SSN_REPLY_ITEMS_MAX];
    ssn_reply reply;
    size_t i;
    jstr(jget(tr, "datagram"), datagram, sizeof datagram);
    CHECK_INT(SSN_OK, ssn_decode_reply((const uint8_t *)datagram, strlen(datagram), &reply, items,
                                       SSN_REPLY_ITEMS_MAX));
    CHECK_INT(SSN_REPLY_TRAFFIC, reply.kind);
    CHECK_INT(1, reply.index);
    CHECK_INT(2, reply.total);
    CHECK_INT(jlen(jget(tr, "items")), reply.count);
    for (i = 0; i < reply.count; i++) check_item(jindex(jget(tr, "items"), i), &items[i]);
    jstr(jget(jget(v, "text_refusal"), "datagram"), datagram, sizeof datagram);
    CHECK_INT(SSN_OK, ssn_decode_reply((const uint8_t *)datagram, strlen(datagram), &reply, items,
                                       SSN_REPLY_ITEMS_MAX));
    CHECK_INT(SSN_REPLY_REFUSAL, reply.kind);
    CHECK_STR("units", reply.refusal.reason);
    CHECK_STR("altitude", reply.refusal.field);
    CHECK_INT(400, reply.refusal.status); /* the text layout carries no status code */
    CHECK_INT(SSN_ERR_DECODE, ssn_decode_reply((const uint8_t *)"HELLO there", 11, &reply, items, 1));
    CHECK_INT(SSN_ERR_DECODE, ssn_decode_reply((const uint8_t *)"SSN1 OK x\n[]", 12, &reply, items, 1));
}

/* An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1): the
 * advisory gets it, and the aircraft after it is read whole. */
static void test_advisory_radius_decodes_in_both_layouts(void) {
    jv v = vectors();
    jv b = jget(v, "binary_advisory_reply");
    jv tr = jget(v, "text_advisory_reply");
    char hex[2048], datagram[2048];
    uint8_t data[1024];
    size_t len = unhex(jstr(jget(b, "hex"), hex, sizeof hex), data, sizeof data), i;
    int layout;
    ssn_traffic_item items[SSN_REPLY_ITEMS_MAX];
    ssn_reply reply;
    jstr(jget(tr, "datagram"), datagram, sizeof datagram);
    for (layout = 0; layout < 2; layout++) {
        jv expected = jget(layout == 0 ? b : tr, "items");
        if (layout == 0) {
            CHECK_INT(SSN_OK, ssn_decode_reply(data, len, &reply, items, SSN_REPLY_ITEMS_MAX));
            CHECK_INT((long long)jnum(jget(b, "index")), reply.index);
            CHECK_INT((long long)jnum(jget(b, "total")), reply.total);
        } else {
            CHECK_INT(SSN_OK, ssn_decode_reply((const uint8_t *)datagram, strlen(datagram), &reply, items,
                                               SSN_REPLY_ITEMS_MAX));
        }
        CHECK_INT(SSN_REPLY_TRAFFIC, reply.kind);
        CHECK_INT(3, jlen(expected));
        CHECK_INT(jlen(expected), reply.count);
        for (i = 0; i < reply.count; i++) check_item(jindex(expected, i), &items[i]);
        if (reply.count == 3) {
            CHECK(!items[0].has_advisory_radius);
            CHECK(items[1].is_advisory);
            CHECK(items[1].has_advisory_radius);
            CHECK_INT(450, items[1].advisory_radius);
            CHECK(!items[2].is_advisory);
            CHECK(!items[2].has_advisory_radius);
            CHECK_STR("OO-XYZ", items[2].call_sign);
            CHECK_STR("ADSB", items[2].transponder_type);
            CHECK_INT(700, items[2].distance);
        }
    }
    /* The radius is the last field of the advisory: a datagram cut inside it is not a reply. */
    {
        size_t advisory_end = 0;
        const char *at = strstr(hex, "41445649534f5259"); /* ADVISORY */
        if (at != NULL) advisory_end = (size_t)(at - hex) / 2 + 8 + 2;
        CHECK(advisory_end > 0);
        CHECK_INT(SSN_ERR_DECODE, ssn_decode_reply(data, advisory_end - 1, &reply, items, SSN_REPLY_ITEMS_MAX));
    }
}

static void test_type_codes_are_frozen(void) {
    CHECK_INT(7, ssn_type_code("MOTORPLANE"));
    CHECK_INT(14, ssn_type_code("THREE_AXES_LIGHT_PLANE"));
    CHECK_INT(18, ssn_type_code("SLACKLINE"));
    CHECK_INT(-1, ssn_type_code("ZEPPELIN"));
    CHECK_STR("UNKNOWN", ssn_type_name(200));
    CHECK_STR("UNKNOWN", ssn_type_name(-1));
    CHECK_STR("PAV", ssn_type_name(15));
    CHECK(ssn_type_is_sendable(SSN_TYPE_PAV));
    CHECK(ssn_type_is_sendable(SSN_TYPE_UAV));
    CHECK(!ssn_type_is_sendable(SSN_TYPE_MILITARY));
    CHECK(!ssn_type_is_sendable(SSN_TYPE_STATIC_OBJECT));
    CHECK(!ssn_type_is_sendable(SSN_TYPE_SLACKLINE));
}

/* ------------------------------------------------------------------ primitives */

static void test_sha256_hmac_hkdf(void) {
    uint8_t out[42], key[131], ikm[22], salt[13], info[10];
    char hex[200];
    size_t i;
    ssn_sha256("abc", 3, out);
    CHECK_STR("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex_of(out, 32, hex, sizeof hex));
    ssn_sha256("", 0, out);
    CHECK_STR("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", hex_of(out, 32, hex, sizeof hex));
    ssn_sha256("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq", 56, out);
    CHECK_STR("248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1", hex_of(out, 32, hex, sizeof hex));
    ssn_hmac_sha256("Jefe", 4, "what do ya want for nothing?", 28, out);
    CHECK_STR("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", hex_of(out, 32, hex, sizeof hex));
    memset(key, 0xaa, sizeof key);
    ssn_hmac_sha256(key, sizeof key, "Test Using Larger Than Block-Size Key - Hash Key First", 54, out);
    CHECK_STR("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54", hex_of(out, 32, hex, sizeof hex));
    memset(ikm, 0x0b, sizeof ikm);
    for (i = 0; i < sizeof salt; i++) salt[i] = (uint8_t)i;
    for (i = 0; i < sizeof info; i++) info[i] = (uint8_t)(0xf0 + i);
    CHECK_INT(SSN_OK, ssn_hkdf_sha256(ikm, sizeof ikm, salt, sizeof salt, info, sizeof info, out, 42));
    CHECK_STR("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
              hex_of(out, 42, hex, sizeof hex));
}

static void test_base64(void) {
    char out[32];
    const uint8_t bytes[2] = {0xfb, 0xff};
    ssn_base64("", 0, out, sizeof out, NULL);
    CHECK_STR("", out);
    ssn_base64("f", 1, out, sizeof out, NULL);
    CHECK_STR("Zg==", out);
    ssn_base64("fo", 2, out, sizeof out, NULL);
    CHECK_STR("Zm8=", out);
    ssn_base64("foo", 3, out, sizeof out, NULL);
    CHECK_STR("Zm9v", out);
    ssn_base64("foob", 4, out, sizeof out, NULL);
    CHECK_STR("Zm9vYg==", out);
    ssn_base64url("foob", 4, out, sizeof out, NULL);
    CHECK_STR("Zm9vYg", out);
    ssn_base64(bytes, 2, out, sizeof out, NULL);
    CHECK_STR("+/8=", out);
    ssn_base64url(bytes, 2, out, sizeof out, NULL);
    CHECK_STR("-_8", out);
    CHECK_INT(SSN_ERR_BUFFER, ssn_base64("foob", 4, out, 8, NULL));
}

static void test_date_nonce_rounding(void) {
    char date[SSN_DATE_SIZE], nonce[SSN_NONCE_SIZE];
    uint8_t rnd[16];
    CHECK_INT(SSN_OK, ssn_format_date(1794744000, 0, date));
    CHECK_STR("2026-11-15T12:00:00.000Z", date);
    ssn_format_date(951868799, 7, date);
    CHECK_STR("2000-02-29T23:59:59.007Z", date);
    ssn_format_date(0, 999, date);
    CHECK_STR("1970-01-01T00:00:00.999Z", date);
    ssn_format_date(-1, 0, date);
    CHECK_STR("1969-12-31T23:59:59.000Z", date);
    memset(rnd, 0xff, sizeof rnd);
    ssn_format_uuid4(rnd, nonce);
    CHECK_STR("ffffffff-ffff-4fff-bfff-ffffffffffff", nonce);
    memset(rnd, 0, sizeof rnd);
    ssn_format_uuid4(rnd, nonce);
    CHECK_STR("00000000-0000-4000-8000-000000000000", nonce);
    CHECK_INT(3, ssn__round(2.5));
    CHECK_INT(-2, ssn__round(-2.5));
    CHECK_INT(-1, ssn__round(-1.5));
    CHECK_INT(1, ssn__round(1.4999));
    CHECK_INT(-15, ssn__round(-1.5 * 10));
}

static const char *number(double x, char *buf, size_t cap) {
    ssn__writer w;
    ssn__w_init(&w, buf, cap);
    ssn__w_number(&w, x);
    ssn__w_finish(&w, NULL);
    return buf;
}

static void test_numbers_written_and_read(void) {
    char buf[64];
    const char *samples[] = {"50.6812345", "4.3501234", "-1.5", "1e3", "2.5E-3", "0", "-0.0", "151.2093", "0.1",
                             "123.456", "-33.8688", "1763200000", "0.30000000000000004", "4.4"};
    size_t i;
    double d;
    CHECK_STR("50.6943", number(50.6943, buf, sizeof buf));
    CHECK_STR("-12.4", number(-12.4, buf, sizeof buf));
    CHECK_STR("450", number(450.0, buf, sizeof buf));
    CHECK_STR("0", number(-0.0, buf, sizeof buf));
    CHECK_STR("0.1", number(0.1, buf, sizeof buf));
    CHECK_STR("0.3333333333333333", number(1.0 / 3.0, buf, sizeof buf));
    CHECK_STR("123.456", number(123.456, buf, sizeof buf));
    CHECK_STR("1763200000", number(1763200000.0, buf, sizeof buf));
    CHECK_STR("-0.5", number(-0.5, buf, sizeof buf));
    CHECK_STR("50.88", number(50.88, buf, sizeof buf));
    CHECK_STR("50.881", number(50.88 + 1 / 1000.0, buf, sizeof buf));
    for (i = 0; i < sizeof samples / sizeof samples[0]; i++) {
        CHECK(ssn__parse_number(samples[i], strlen(samples[i]), &d));
        CHECK(d == strtod(samples[i], NULL));
    }
    CHECK(!ssn__parse_number("1.", 1, &d) || d == 1.0);
    CHECK(!ssn__parse_number("abc", 3, &d));
    CHECK(!ssn__parse_number("1e", 2, &d));
}

static void test_validation(void) {
    ssn_position p;
    const char *why = NULL;
    const char *rf[4] = {"A", "B", "C", "D"};
    static const ssn_aircraft_type refused_types[3] = {SSN_TYPE_MILITARY, SSN_TYPE_STATIC_OBJECT, SSN_TYPE_SLACKLINE};
    int i;
    ssn_position_init(&p);
    p.id = "unit-1";
    p.latitude = 50.69;
    p.longitude = 4.39;
    p.altitude = 450;
    p.ground_speed = 42;
    p.course = 270;
    p.aircraft_type = SSN_TYPE_MOTORPLANE;
    p.last_update = 1763200000;
    CHECK_INT(SSN_OK, ssn_position_validate(&p, &why));
    p.aircraft_type = SSN_TYPE_UAV; /* a drone sends its position like any other aircraft */
    CHECK_INT(SSN_OK, ssn_position_validate(&p, &why));
    for (i = 0; i < 3; i++) {
        p.aircraft_type = refused_types[i];
        CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, &why));
        CHECK(why != NULL && strncmp(why, "aircraft_type", 13) == 0);
    }
    p.aircraft_type = SSN_TYPE_MOTORPLANE;
    p.id = "with space";
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.id = "abcdefghijklmnopqrstu"; /* 21 */
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.id = "";
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.id = "abcdefghijklmnopqrst"; /* 20 */
    CHECK_INT(SSN_OK, ssn_position_validate(&p, NULL));
    p.latitude = 90.5;
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.latitude = 50;
    p.longitude = -180.1;
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.longitude = 4;
    p.status = (ssn_aircraft_status)7;
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.status = SSN_GROUNDED;
    memcpy((void *)p.rf_ids, rf, sizeof p.rf_ids);
    p.rf_id_count = 4;
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.rf_id_count = 3;
    CHECK_INT(SSN_OK, ssn_position_validate(&p, NULL));
    p.call_sign = "\xc3\xa9t\xc3\xa9";
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.call_sign = NULL;
    p.altitude = strtod("nan", NULL);
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
    p.altitude = 1e300;
    CHECK_INT(SSN_ERR_INVALID, ssn_position_validate(&p, NULL));
}

static void test_payload_edges(void) {
    ssn_position p;
    char text[256];
    uint8_t buf[256];
    size_t len;
    ssn_keys k = vector_keys();
    ssn_position_init(&p);
    p.id = "edge-1";
    p.latitude = 50.5;
    p.longitude = 4.25;
    p.altitude = 300;
    p.ground_speed = 12.25;
    p.course = 359.96;
    p.aircraft_type = SSN_TYPE_GLIDER;
    p.last_update = 1763200000;
    p.call_sign = "A\"B\\C";
    CHECK_INT(SSN_OK, ssn_text_payload(&p, text, sizeof text, &len));
    /* A call sign without vertical rate: element 9 is null, element 11 left out. */
    CHECK_STR("[\"edge-1\",50.5,4.25,300,1763200000,12.25,359.96,1,\"A\",null,\"A\\\"B\\\\C\"]", text);
    CHECK_INT(SSN_OK, ssn_position_json(&p, text, sizeof text, &len));
    CHECK_STR("{\"id\":\"edge-1\",\"latitude\":50.5,\"longitude\":4.25,\"altitude\":300,\"last_update\":1763200000,"
              "\"ground_speed\":12.25,\"course\":359.96,\"aircraft_type\":\"GLIDER\",\"status\":\"AIRBORNE\","
              "\"call_sign\":\"A\\\"B\\\\C\"}",
              text);
    /* The binary layout has limits the JSON does not: altitude on 16 bits. */
    p.altitude = 40000;
    CHECK_INT(SSN_ERR_INVALID, ssn_binary_payload(&p, buf, sizeof buf, &len));
    CHECK_INT(SSN_OK, ssn_text_payload(&p, text, sizeof text, &len));
    p.altitude = 20000; /* fits: the API refuses it with units, which the live check expects */
    CHECK_INT(SSN_OK, ssn_binary_payload(&p, buf, sizeof buf, &len));
    /* The core has no clock: last_update must be set. */
    p.last_update = 0;
    CHECK_INT(SSN_ERR_INVALID, ssn_encode_datagram(&k, &p, SSN_LAYOUT_BINARY, buf, sizeof buf, &len));
}

static void test_https_answers_decode(void) {
    const char *answer =
        "{\"accepted\":true,\"traffic\":[{\"id\":\"SN0123456789\",\"latitude\":50.7,\"longitude\":4.4,"
        "\"altitude\":600,\"last_update\":1763200000,\"ground_speed\":30,\"course\":90,\"aircraft_type\":\"GLIDER\","
        "\"status\":\"AIRBORNE\",\"vertical_rate\":null,\"call_sign\":\"D-1234\",\"transponder_type\":\"FLARM\","
        "\"distance\":1500,\"future\":{\"x\":[1,2]}},{\"id\":\"X\",\"latitude\":1,\"longitude\":2,"
        "\"aircraft_type\":\"HOVERCRAFT\",\"status\":\"GROUNDED\"}],"
        "\"limits\":{\"radius\":20000,\"max_radius\":50000,\"max_box_degrees\":1.0,\"max_aircraft\":300}}";
    const char *batch = "{\"accepted\":true,\"accepted_count\":2,\"refused\":[{\"index\":2,\"id\":\"fleet-7\","
                        "\"reason\":\"units\",\"field\":\"altitude\",\"message\":\"metres\"}]}";
    ssn_answer a;
    ssn_traffic_item items[4];
    ssn_batch_refusal refused[2];
    ssn_refusal r;
    size_t accepted = 0, count = 0, total = 0;
    CHECK_INT(SSN_OK, ssn_decode_answer(answer, strlen(answer), &a, NULL, 0));
    CHECK_INT(2, a.traffic_total);
    CHECK_INT(0, a.count);
    CHECK_INT(SSN_OK, ssn_decode_answer(answer, strlen(answer), &a, items, 4));
    CHECK(a.accepted);
    CHECK_INT(2, a.count);
    CHECK_STR("SN0123456789", items[0].id);
    CHECK(items[0].latitude == 50.7);
    CHECK(!items[0].has_vertical_rate);
    CHECK_STR("FLARM", items[0].transponder_type);
    CHECK_INT(1500, items[0].distance);
    CHECK_INT(SSN_TYPE_GLIDER, items[0].aircraft_type);
    CHECK_INT(SSN_TYPE_UNKNOWN, items[1].aircraft_type);
    CHECK_INT(SSN_GROUNDED, items[1].status);
    CHECK(!items[1].has_altitude && !items[1].has_distance);
    CHECK(a.limits.has_max_radius && a.limits.max_radius == 50000);
    CHECK(a.limits.has_max_box_degrees && a.limits.max_box_degrees == 1.0);
    CHECK_INT(SSN_OK, ssn_decode_batch_answer(batch, strlen(batch), &accepted, refused, 2, &count, &total));
    CHECK_INT(2, accepted);
    CHECK_INT(1, count);
    CHECK_INT(2, refused[0].index);
    CHECK_STR("fleet-7", refused[0].id);
    CHECK_STR("units", refused[0].refusal.reason);
    CHECK_STR("altitude", refused[0].refusal.field);
    CHECK_INT(SSN_OK, ssn_decode_refusal("{\"reason\":\"units\",\"field\":null,\"message\":\"m\"}", 45, 422, &r));
    CHECK_INT(422, r.status);
    CHECK_STR("units", r.reason);
    CHECK(!r.has_field);
    CHECK_INT(SSN_ERR_DECODE, ssn_decode_refusal("<html>", 6, 503, &r));
    CHECK_STR("http_503", r.reason);
    CHECK_INT(SSN_ERR_DECODE, ssn_decode_answer("{\"traffic\":[", 12, &a, items, 4));
}

/* Advisories (specification 4.9): apart over HTTPS, among the aircraft on an older server, one shape either way. */
static void test_advisories_decode(void) {
    const char *aircraft = "{\"id\":\"SN0123456789\",\"latitude\":50.7,\"longitude\":4.4,\"altitude\":600,"
                           "\"last_update\":1763200000,\"ground_speed\":30,\"course\":90,\"aircraft_type\":\"GLIDER\","
                           "\"status\":\"AIRBORNE\",\"transponder_type\":\"FLARM\",\"distance\":1500}";
    const char *advisory_fields = "\"id\":\"SA7C1E2B9D40\",\"latitude\":50.843,\"longitude\":4.355,\"altitude\":120,"
                                  "\"last_update\":1763200000,\"aircraft_type\":\"UAV\",\"status\":\"AIRBORNE\","
                                  "\"call_sign\":\"Bridge inspection\",\"transponder_type\":\"ADVISORY\",\"distance\":3100";
    const char *advisory_object = ",\"advisory\":{\"radius\":450,\"remarks\":\"Inspection of the bridge, 2 drones\","
                                  "\"area\":{\"type\":\"Polygon\",\"coordinates\":[[[4.35,50.84],[4.36,50.84],"
                                  "[4.36,50.85],[4.35,50.84]]]}}";
    char json[1024];
    ssn_answer a;
    ssn_traffic_item items[4];
    /* The new shape: advisories in their own array, with the advisory object. */
    snprintf(json, sizeof json, "{\"accepted\":true,\"traffic\":[%s],\"advisories\":[{%s%s}]}", aircraft,
             advisory_fields, advisory_object);
    CHECK_INT(SSN_OK, ssn_decode_answer(json, strlen(json), &a, NULL, 0));
    CHECK_INT(1, a.traffic_total);
    CHECK_INT(1, a.advisory_total);
    CHECK_INT(0, a.count);
    CHECK_INT(0, a.advisory_count);
    CHECK_INT(SSN_OK, ssn_decode_answer(json, strlen(json), &a, items, 4));
    CHECK(a.accepted);
    CHECK_INT(1, a.count);
    CHECK_INT(1, a.advisory_count);
    CHECK_STR("SN0123456789", items[0].id);
    CHECK(!items[0].is_advisory && !items[0].has_advisory_radius);
    CHECK_STR("SA7C1E2B9D40", items[1].id);
    CHECK(items[1].is_advisory);
    CHECK_STR("ADVISORY", items[1].transponder_type);
    CHECK(items[1].has_altitude && items[1].altitude == 120);
    CHECK_STR("Bridge inspection", items[1].call_sign);
    CHECK_INT(3100, items[1].distance);
    CHECK(items[1].has_advisory_radius);
    CHECK_INT(450, items[1].advisory_radius);
    CHECK_STR("Inspection of the bridge, 2 drones", items[1].advisory_remarks);
    /* The order of the members does not matter: the aircraft still come first. */
    snprintf(json, sizeof json, "{\"advisories\":[{%s%s}],\"traffic\":[%s],\"limits\":{\"radius\":20000}}",
             advisory_fields, advisory_object, aircraft);
    CHECK_INT(SSN_OK, ssn_decode_answer(json, strlen(json), &a, items, 4));
    CHECK_INT(1, a.count);
    CHECK_INT(1, a.advisory_count);
    CHECK_STR("SN0123456789", items[0].id);
    CHECK(items[1].is_advisory && items[1].advisory_radius == 450);
    CHECK(a.limits.has_radius && a.limits.radius == 20000);
    /* An array that is too small keeps the aircraft, then as many advisories as fit. */
    CHECK_INT(SSN_OK, ssn_decode_answer(json, strlen(json), &a, items, 1));
    CHECK_INT(1, a.count);
    CHECK_INT(0, a.advisory_count);
    CHECK_INT(1, a.advisory_total);
    CHECK_STR("SN0123456789", items[0].id);
    /* The old shape: an advisory among the aircraft, told apart by its type whatever the case, no advisory object. */
    snprintf(json, sizeof json, "{\"accepted\":true,\"traffic\":[{\"id\":\"SA7C1E2B9D40\",\"latitude\":50.843,"
                                "\"longitude\":4.355,\"transponder_type\":\"Advisory\"},%s]}",
             aircraft);
    CHECK_INT(SSN_OK, ssn_decode_answer(json, strlen(json), &a, NULL, 0));
    CHECK_INT(1, a.traffic_total);
    CHECK_INT(1, a.advisory_total);
    CHECK_INT(SSN_OK, ssn_decode_answer(json, strlen(json), &a, items, 4));
    CHECK_INT(1, a.count);
    CHECK_INT(1, a.advisory_count);
    CHECK_STR("SN0123456789", items[0].id);
    CHECK(!items[0].is_advisory);
    CHECK_STR("SA7C1E2B9D40", items[1].id);
    CHECK(items[1].is_advisory);
    CHECK(!items[1].has_advisory_radius);
    CHECK_STR("", items[1].advisory_remarks);
    /* Remarks are truncated like call signs; a null radius or remarks is absent. */
    snprintf(json, sizeof json, "{\"traffic\":[],\"advisories\":[{%s,\"advisory\":{\"radius\":null,\"remarks\":"
                                "\"%s\"}}]}",
             advisory_fields,
             "0123456789012345678901234567890123456789012345678901234567890123456789");
    CHECK_INT(SSN_OK, ssn_decode_answer(json, strlen(json), &a, items, 4));
    CHECK_INT(0, a.count);
    CHECK_INT(1, a.advisory_count);
    CHECK(items[0].is_advisory && !items[0].has_advisory_radius);
    CHECK_INT(SSN_TEXT_REMARKS_SIZE - 1, strlen(items[0].advisory_remarks));
    /* A text reply row with the ADVISORY type is flagged too. */
    {
        const char *datagram = "SSN1 OK 1/1\n[[\"SA7C1E2B9D40\",50.843,4.355,120,1763200000,0,0,8,\"A\",null,"
                               "\"Bridge\",\"ADVISORY\",3100]]";
        ssn_reply reply;
        CHECK_INT(SSN_OK, ssn_decode_reply((const uint8_t *)datagram, strlen(datagram), &reply, items, 4));
        CHECK_INT(1, reply.count);
        CHECK(items[0].is_advisory);
        CHECK(!items[0].has_advisory_radius);
    }
}

static void test_cadence_rule(void) {
    ssn_cadence_slot slots[2];
    CHECK(ssn_cadence_allows(false, 0, 0, 10, 100, 1.0));
    CHECK(!ssn_cadence_allows(true, 10, 100, 10.5, 101, 1.0)); /* too soon */
    CHECK(!ssn_cadence_allows(true, 10, 100, 12, 100, 1.0));   /* not newer */
    CHECK(ssn_cadence_allows(true, 10, 100, 11, 101, 1.0));
    memset(slots, 0, sizeof slots);
    CHECK(ssn_cadence_check(slots, 2, "a", 0, 1, 1.0));
    ssn_cadence_record(slots, 2, "a", 0, 1);
    CHECK(!ssn_cadence_check(slots, 2, "a", 0.5, 2, 1.0));
    CHECK(ssn_cadence_check(slots, 2, "b", 0.5, 2, 1.0));
    ssn_cadence_record(slots, 2, "b", 0.5, 2);
    ssn_cadence_record(slots, 2, "c", 0.6, 3); /* takes the slot of a, sent longest ago */
    CHECK(ssn_cadence_check(slots, 2, "a", 0.7, 1, 1.0));
    CHECK(!ssn_cadence_check(slots, 2, "c", 0.7, 3, 1.0));
}

#if defined(SSN_TEST_ZLIB) && SSN_TEST_ZLIB
static bool gunzip(const uint8_t *in, size_t len, uint8_t *out, size_t cap, size_t *out_len) {
    z_stream z;
    int rc;
    memset(&z, 0, sizeof z);
    if (inflateInit2(&z, 16 + MAX_WBITS) != Z_OK) return false;
    z.next_in = (Bytef *)(uintptr_t)in;
    z.avail_in = (uInt)len;
    z.next_out = out;
    z.avail_out = (uInt)cap;
    rc = inflate(&z, Z_FINISH);
    *out_len = z.total_out;
    inflateEnd(&z);
    return rc == Z_STREAM_END;
}

static void test_gzip_round_trip(void) {
    static uint8_t input[200000], output[200000];
    size_t sizes[5] = {0, 1, 300, 5000, 200000}, i, k;
    uint32_t seed = 12345;
    for (i = 0; i < 5; i++) {
        uint8_t *gz = NULL;
        size_t gz_len = 0, out_len = 0;
        for (k = 0; k < sizes[i]; k++) {
            if (i == 4) {
                seed = seed * 1103515245u + 12345u;
                input[k] = (uint8_t)(seed >> 16); /* incompressible */
            } else {
                input[k] = (uint8_t)("{\"id\":\"fleet-1\",\"latitude\":50.69,\"altitude\":450},"[k % 49]);
            }
        }
        CHECK_INT(SSN_OK, ssn__gzip(input, sizes[i], &gz, &gz_len));
        CHECK(gunzip(gz, gz_len, output, sizeof output, &out_len));
        CHECK_INT(sizes[i], out_len);
        CHECK(memcmp(input, output, sizes[i]) == 0);
        if (i == 3) CHECK(gz_len < sizes[i] / 5); /* JSON compresses well */
        free(gz);
    }
}
#endif

/* The unit conversions: the reference values every library checks, and the round trips. */
static bool near_value(double expected, double actual, double tolerance) {
    double d = expected - actual;
    return (d < 0 ? -d : d) <= tolerance;
}

static void test_units(void) {
    static const double values[] = {0, 1, 2500, -3.5};
    size_t i;
    CHECK(near_value(304.8, ssn_feet_to_metres(1000), 1e-9));
    CHECK(near_value(1000, ssn_metres_to_feet(304.8), 1e-9));
    CHECK(near_value(51.444444444, ssn_knots_to_metres_per_second(100), 1e-6));
    CHECK(near_value(100, ssn_metres_per_second_to_knots(51.444444444), 1e-6));
    CHECK(near_value(2.54, ssn_feet_per_minute_to_metres_per_second(500), 1e-9));
    CHECK(near_value(500, ssn_metres_per_second_to_feet_per_minute(2.54), 1e-9));
    CHECK(near_value(1, ssn_kilometres_to_nautical_miles(1.852), 1e-9));
    CHECK(near_value(18.52, ssn_nautical_miles_to_kilometres(10), 1e-9));
    for (i = 0; i < sizeof values / sizeof values[0]; i++) {
        double v = values[i];
        CHECK(near_value(v, ssn_metres_to_feet(ssn_feet_to_metres(v)), 1e-9));
        CHECK(near_value(v, ssn_metres_per_second_to_knots(ssn_knots_to_metres_per_second(v)), 1e-9));
        CHECK(near_value(v, ssn_metres_per_second_to_feet_per_minute(ssn_feet_per_minute_to_metres_per_second(v)),
                         1e-9));
        CHECK(near_value(v, ssn_nautical_miles_to_kilometres(ssn_kilometres_to_nautical_miles(v)), 1e-9));
    }
}

void core_tests(void) {
    ssn_t_run("vectors: kid and keys", test_kid_and_keys);
    ssn_t_run("vectors: canonical request and HTTPS signature", test_canonical_request_and_http_signature);
    ssn_t_run("vectors: UDP signature", test_udp_signature);
    ssn_t_run("vectors: query is sorted as raw strings", test_query_is_sorted_as_raw_strings);
    ssn_t_run("vectors: text and binary datagrams", test_text_and_binary_datagrams);
    ssn_t_run("vectors: binary reply decodes", test_binary_reply_decodes);
    ssn_t_run("vectors: binary refusal decodes", test_binary_refusal_decodes);
    ssn_t_run("vectors: text reply and refusal decode", test_text_reply_and_refusal_decode);
    ssn_t_run("vectors: an advisory's radius decodes in both layouts", test_advisory_radius_decodes_in_both_layouts);
    ssn_t_run("type codes are frozen", test_type_codes_are_frozen);
    ssn_t_run("SHA-256, HMAC-SHA256 and HKDF known answers", test_sha256_hmac_hkdf);
    ssn_t_run("base64 and base64url", test_base64);
    ssn_t_run("date, nonce and rounding half up", test_date_nonce_rounding);
    ssn_t_run("numbers written and read", test_numbers_written_and_read);
    ssn_t_run("validation before sending", test_validation);
    ssn_t_run("payload edges", test_payload_edges);
    ssn_t_run("HTTPS answers decode", test_https_answers_decode);
    ssn_t_run("advisories decode apart from the aircraft", test_advisories_decode);
    ssn_t_run("cadence rule", test_cadence_rule);
    ssn_t_run("unit conversions", test_units);
#if defined(SSN_TEST_ZLIB) && SSN_TEST_ZLIB
    ssn_t_run("gzip round trip through zlib", test_gzip_round_trip);
#else
    ssn_t_skip("gzip round trip through zlib", "built with SSN_TEST_ZLIB=0");
#endif
}
