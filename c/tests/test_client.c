/* The client against local stand ins that verify signatures as the API does: an HTTP server and a UDP server,
 * each on its own thread, on 127.0.0.1. */
#define _POSIX_C_SOURCE 200809L
#if defined(__APPLE__)
#define _DARWIN_C_SOURCE
#endif

#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include "harness.h"
#include "ssn_internal.h"

#if defined(SSN_TEST_ZLIB) && SSN_TEST_ZLIB
#include <zlib.h>
#endif

#define KEY "ssn_test_unittest0000000000000000000000000000000000"

static ssn_keys keys;
static volatile int stopping = 0;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static double now_mono(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec / 1e9;
}

static void pause_seconds(double s) {
    struct timespec ts;
    ts.tv_sec = (time_t)s;
    ts.tv_nsec = (long)((s - (double)ts.tv_sec) * 1e9);
    nanosleep(&ts, NULL);
}

/* ------------------------------------------------------------------ the HTTP stand in */

typedef char *(*answer_fn)(const char *json, size_t len);

typedef struct {
    int status;
    const char *retry_after;
    const char *body;
    answer_fn answer;
} step;

typedef struct {
    char method[8];
    char path[64];
    char query[256];
    bool gzip;
    bool signed_ok;
    char *json; /* the body, decompressed */
    size_t json_len;
    char host[64];
    char user_agent[64];
} seen_request;

#define MAX_SEEN 32
static step scenario[4];
static int scenario_len = 0;
static seen_request seen[MAX_SEEN];
static int seen_count = 0;
static char nonces[MAX_SEEN * 4][SSN_NONCE_SIZE];
static int nonce_count = 0;
static int http_fd = -1;
static int http_port = 0;

static void reset_http(void) {
    int i;
    pthread_mutex_lock(&lock);
    for (i = 0; i < seen_count; i++) free(seen[i].json);
    seen_count = 0;
    scenario_len = 0;
    pthread_mutex_unlock(&lock);
}

static void set_scenario(int n, const step *steps) {
    int i;
    pthread_mutex_lock(&lock);
    for (i = 0; i < n; i++) scenario[i] = steps[i];
    scenario_len = n;
    pthread_mutex_unlock(&lock);
}

static const char *header(const char *head, const char *name, char *out, size_t cap) {
    const char *p = strstr(head, "\r\n");
    size_t n = strlen(name);
    while (p != NULL && p[2] != '\r') {
        const char *line = p + 2;
        const char *end = strstr(line, "\r\n");
        size_t i;
        bool match = true;
        if (end == NULL) break;
        for (i = 0; i < n; i++) {
            char a = line[i], b = name[i];
            if (a >= 'A' && a <= 'Z') a = (char)(a - 'A' + 'a');
            if (b >= 'A' && b <= 'Z') b = (char)(b - 'A' + 'a');
            if (a != b) {
                match = false;
                break;
            }
        }
        if (match && line[n] == ':') {
            const char *v = line + n + 1;
            while (*v == ' ') v++;
            ssn__copy(out, cap, v, (size_t)(end - v));
            return out;
        }
        p = end;
    }
    if (cap > 0) out[0] = '\0';
    return NULL;
}

static char *decompress(const char *data, size_t len, size_t *out_len) {
#if defined(SSN_TEST_ZLIB) && SSN_TEST_ZLIB
    size_t cap = 8u * 1024u * 1024u; /* a batch of 500 is about 100 KB, compressed some 30 times */
    char *out = (char *)malloc(cap + 1);
    z_stream z;
    memset(&z, 0, sizeof z);
    inflateInit2(&z, 16 + MAX_WBITS);
    z.next_in = (Bytef *)(uintptr_t)data;
    z.avail_in = (uInt)len;
    z.next_out = (Bytef *)out;
    z.avail_out = (uInt)cap;
    if (inflate(&z, Z_FINISH) != Z_STREAM_END) {
        inflateEnd(&z);
        free(out);
        *out_len = 0;
        return NULL;
    }
    *out_len = z.total_out;
    out[*out_len] = '\0';
    inflateEnd(&z);
    return out;
#else
    (void)data;
    (void)len;
    *out_len = 0;
    return NULL;
#endif
}

static void handle_connection(int fd) {
    char *buf = NULL;
    size_t len = 0, cap = 0, head_len = 0, body_len = 0;
    char *head_end = NULL, value[512], auth[512], date[64], nonce[64], host[128], target[512], method[16];
    seen_request req;
    ssn_signed_headers expected;
    step s;
    char *answer_body = NULL;
    const char *body_text;
    char response[1024];
    int n, i;
    /* Read the head, then the body. */
    for (;;) {
        ssize_t r;
        if (len + 4096 > cap) {
            cap = cap ? cap * 2 : 65536;
            buf = (char *)realloc(buf, cap + 1);
        }
        r = recv(fd, buf + len, cap - len, 0);
        if (r <= 0) {
            free(buf);
            return;
        }
        len += (size_t)r;
        buf[len] = '\0';
        if (head_end == NULL) {
            head_end = strstr(buf, "\r\n\r\n");
            if (head_end != NULL) {
                head_len = (size_t)(head_end - buf) + 4;
                head_end[2] = '\0';
                body_len = header(buf, "Content-Length", value, sizeof value) ? (size_t)atol(value) : 0;
            }
        }
        if (head_end != NULL && len >= head_len + body_len) break;
    }
    memset(&req, 0, sizeof req);
    sscanf(buf, "%15s %511s", method, target);
    ssn__copy(req.method, sizeof req.method, method, strlen(method));
    {
        char *q = strchr(target, '?');
        if (q) {
            *q = '\0';
            ssn__copy(req.query, sizeof req.query, q + 1, strlen(q + 1));
        }
        ssn__copy(req.path, sizeof req.path, target, strlen(target));
    }
    header(buf, "Authorization", auth, sizeof auth);
    header(buf, "X-SS-Date", date, sizeof date);
    header(buf, "X-SS-Nonce", nonce, sizeof nonce);
    header(buf, "Host", host, sizeof host);
    header(buf, "User-Agent", req.user_agent, sizeof req.user_agent);
    ssn__copy(req.host, sizeof req.host, host, strlen(host));
    req.gzip = header(buf, "Content-Encoding", value, sizeof value) != NULL && strcmp(value, "gzip") == 0;
    /* Verify SS-HMAC like the server: the signature over the bytes as received, and a nonce used once. */
    req.signed_ok = ssn_sign_http(&keys, req.method, req.path, req.query, host, date, nonce,
                                  (const uint8_t *)buf + head_len, body_len, &expected) == SSN_OK &&
                    strcmp(expected.authorization, auth) == 0;
    pthread_mutex_lock(&lock);
    for (i = 0; i < nonce_count; i++) {
        if (strcmp(nonces[i], nonce) == 0) req.signed_ok = false;
    }
    if (nonce_count < MAX_SEEN * 4) ssn__copy(nonces[nonce_count++], SSN_NONCE_SIZE, nonce, strlen(nonce));
    if (req.gzip) {
        req.json = decompress(buf + head_len, body_len, &req.json_len);
    } else {
        req.json = (char *)malloc(body_len + 1);
        memcpy(req.json, buf + head_len, body_len);
        req.json[body_len] = '\0';
        req.json_len = body_len;
    }
    if (strcmp(req.path, "/v1/network/health") == 0) req.signed_ok = true; /* needs no signature */
    if (seen_count < MAX_SEEN) seen[seen_count++] = req;
    if (!req.signed_ok) {
        s.status = 401;
        s.retry_after = NULL;
        s.body = "{\"reason\":\"signature\",\"field\":null,\"message\":\"bad signature\"}";
        s.answer = NULL;
    } else {
        int index = seen_count - 1 < scenario_len - 1 ? seen_count - 1 : scenario_len - 1;
        s = scenario[index < 0 ? 0 : index];
    }
    pthread_mutex_unlock(&lock);
    if (s.answer != NULL) answer_body = s.answer(req.json ? req.json : "", req.json_len);
    body_text = answer_body ? answer_body : (s.body ? s.body : "{}");
    n = snprintf(response, sizeof response,
                 "HTTP/1.1 %d Stand In\r\nContent-Type: application/json\r\nContent-Length: %lu\r\n"
                 "Connection: close\r\n%s%s%s\r\n",
                 s.status, (unsigned long)strlen(body_text), s.retry_after ? "Retry-After: " : "",
                 s.retry_after ? s.retry_after : "", s.retry_after ? "\r\n" : "");
    send(fd, response, (size_t)n, 0);
    send(fd, body_text, strlen(body_text), 0);
    free(answer_body);
    free(buf);
}

static void *http_main(void *arg) {
    (void)arg;
    while (!stopping) {
        struct pollfd pfd;
        int fd;
        pfd.fd = http_fd;
        pfd.events = POLLIN;
        if (poll(&pfd, 1, 100) <= 0) continue;
        fd = accept(http_fd, NULL, NULL);
        if (fd < 0) continue;
        handle_connection(fd);
        close(fd);
    }
    return NULL;
}

/* ------------------------------------------------------------------ the UDP stand in */

/* UDP_ADVISORY: part 2 is an advisory (the text reply carries it after the aircraft); UDP_ADVISORY_RADIUS: the same
 * advisory with its radius, 450 m, as a server that puts it in the reply sends it. */
typedef enum { UDP_REPLY, UDP_SILENT, UDP_REFUSE, UDP_ADVISORY, UDP_ADVISORY_RADIUS } udp_mode;

static int udp_fd = -1;
static int udp_port = 0;
static volatile udp_mode mode = UDP_REPLY;
static uint8_t received[16][8];
static int received_count = 0;

static size_t put_be(uint8_t *out, uint32_t v, int bytes) {
    int i;
    for (i = 0; i < bytes; i++) out[i] = (uint8_t)(v >> (8 * (bytes - 1 - i)));
    return (size_t)bytes;
}

/* One item, as BinaryUdpCodec.encodeReply writes it: an aircraft, or (advisory) a drone operation announced in
 * an area, among the items with the transponder type ADVISORY and without its area, as the datagrams carry it.
 * radius (metres, negative for none) rides on flag 0x10 after the transponder type, for an advisory only, capped
 * at 65535 as the server does. */
static size_t binary_reply(uint8_t *out, unsigned index, unsigned total, bool advisory, long radius) {
    size_t o = 0;
    bool with_radius = advisory && radius >= 0;
    const char *id = advisory ? "SA7C1E2B9D40" : "SN0123456789";
    memcpy(out, "SSN2", 4);
    o = 4;
    out[o++] = 0x01;
    out[o++] = (uint8_t)index;
    out[o++] = (uint8_t)total;
    out[o++] = 1;
    out[o++] = (uint8_t)strlen(id);
    memcpy(out + o, id, strlen(id));
    o += strlen(id);
    o += put_be(out + o, advisory ? 508430000u : 507000000u, 4);
    o += put_be(out + o, advisory ? 43550000u : 44000000u, 4);
    o += put_be(out + o, advisory ? 120u : 600u, 2);
    o += put_be(out + o, 1763200000u, 4);
    o += put_be(out + o, advisory ? 0u : 300u, 2);
    o += put_be(out + o, advisory ? 0u : 900u, 2);
    out[o++] = advisory ? SSN_TYPE_UAV : SSN_TYPE_GLIDER;
    out[o++] = 1;
    /* distance, the transponder type for the advisory, its radius when given */
    out[o++] = (uint8_t)(advisory ? (with_radius ? 0x1C : 0x0C) : 0x04);
    o += put_be(out + o, advisory ? 3100u : 1500u, 4);
    if (advisory) {
        out[o++] = 8;
        memcpy(out + o, "ADVISORY", 8);
        o += 8;
    }
    if (with_radius) o += put_be(out + o, radius > 65535 ? 65535u : (uint32_t)radius, 2);
    return o;
}

static size_t binary_refusal(uint8_t *out) {
    size_t o = 0;
    memcpy(out, "SSN2", 4);
    o = 4;
    out[o++] = 0x02;
    o += put_be(out + o, 422u, 2);
    out[o++] = 5;
    memcpy(out + o, "units", 5);
    o += 5;
    out[o++] = 8;
    memcpy(out + o, "altitude", 8);
    o += 8;
    o += put_be(out + o, 6u, 2);
    memcpy(out + o, "metres", 6);
    return o + 6;
}

static void *udp_main(void *arg) {
    uint8_t data[4096], reply[512];
    (void)arg;
    while (!stopping) {
        struct pollfd pfd;
        struct sockaddr_storage from;
        socklen_t from_len = sizeof from;
        ssize_t n;
        pfd.fd = udp_fd;
        pfd.events = POLLIN;
        if (poll(&pfd, 1, 100) <= 0) continue;
        n = recvfrom(udp_fd, data, sizeof data, 0, (struct sockaddr *)&from, &from_len);
        if (n <= 0) continue;
        pthread_mutex_lock(&lock);
        if (received_count < 16) memcpy(received[received_count++], data, 8);
        pthread_mutex_unlock(&lock);
        if (mode == UDP_SILENT) continue;
        if (n > 36 && memcmp(data, "SSN2", 4) == 0) {
            uint8_t sig[16];
            ssn_sign_udp(&keys, data + 36, (size_t)n - 36, sig);
            if (memcmp(sig, data + 20, 16) != 0 || memcmp(keys.kid_bytes, data + 4, 16) != 0) continue;
            if (mode == UDP_REFUSE) {
                size_t len = binary_refusal(reply);
                sendto(udp_fd, reply, len, 0, (struct sockaddr *)&from, from_len);
                continue;
            }
            {
                unsigned i;
                for (i = 2; i >= 1; i--) { /* out of order, as the network may deliver them */
                    bool advisory = (mode == UDP_ADVISORY || mode == UDP_ADVISORY_RADIUS) && i == 2;
                    size_t len = binary_reply(reply, i, 2, advisory, mode == UDP_ADVISORY_RADIUS ? 450 : -1);
                    sendto(udp_fd, reply, len, 0, (struct sockaddr *)&from, from_len);
                }
            }
        } else if (n > 51 && memcmp(data, "SSN1 ", 5) == 0) {
            uint8_t sig[16];
            char sig64[32];
            const char *answer;
            ssn_sign_udp(&keys, data + 51, (size_t)n - 51, sig);
            ssn_base64url(sig, 16, sig64, sizeof sig64, NULL);
            if (memcmp(data + 28, sig64, 22) != 0 || memcmp(data + 5, keys.kid, 22) != 0) continue;
            /* TextUdpCodec.encodeReply: thirteen elements, fourteen for an advisory with its radius. */
            answer = mode == UDP_REFUSE
                         ? "SSN1 ERR\n{\"reason\":\"units\",\"field\":\"altitude\",\"message\":\"metres\"}"
                     : mode == UDP_ADVISORY
                         ? "SSN1 OK 1/1\n[[\"SN0123456789\",50.7,4.4,600,1763200000,30,90,1,\"A\",null,null,null,1500],"
                           "[\"SA7C1E2B9D40\",50.843,4.355,120,1763200000,0,0,5,\"A\",null,\"Bridge\",\"ADVISORY\",3100]]"
                     : mode == UDP_ADVISORY_RADIUS
                         ? "SSN1 OK 1/1\n[[\"SN0123456789\",50.7,4.4,600,1763200000,30,90,1,\"A\",null,null,null,1500],"
                           "[\"SA7C1E2B9D40\",50.843,4.355,120,1763200000,0,0,5,\"A\",null,\"Bridge\",\"ADVISORY\",3100,450]]"
                         : "SSN1 OK 1/1\n[[\"SN0123456789\",50.7,4.4,600,1763200000,30,90,1,\"A\",null,null,null,1500]]";
            sendto(udp_fd, answer, strlen(answer), 0, (struct sockaddr *)&from, from_len);
        }
    }
    return NULL;
}

static int bound_socket(int type, int *port) {
    struct sockaddr_in a;
    socklen_t len = sizeof a;
    int fd = socket(AF_INET, type, 0), one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    memset(&a, 0, sizeof a);
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    a.sin_port = 0;
    if (bind(fd, (struct sockaddr *)&a, sizeof a) != 0) return -1;
    getsockname(fd, (struct sockaddr *)&a, &len);
    *port = ntohs(a.sin_port);
    if (type == SOCK_STREAM) listen(fd, 8);
    return fd;
}

/* ------------------------------------------------------------------ fixtures */

static ssn_client *client = NULL;
static char base_url[64];

static ssn_position position(const char *id) {
    ssn_position p;
    ssn_position_init(&p);
    p.id = id;
    p.latitude = 50.6943;
    p.longitude = 4.3907;
    p.altitude = 450;
    p.ground_speed = 42;
    p.course = 270;
    p.aircraft_type = SSN_TYPE_MOTORPLANE;
    return p;
}

static ssn_client *new_client(ssn_udp_layout layout) {
    ssn_options o;
    ssn_client *c = NULL;
    ssn_options_init(&o);
    o.base_url = base_url;
    o.udp_host = "127.0.0.1";
    o.udp_port = (uint16_t)udp_port;
    o.udp_reply_timeout = 0.5;
    o.min_interval = 0.2;
    o.udp_layout = layout;
    ssn_client_new(KEY, &o, &c, NULL);
    return c;
}

static void set_up(void) {
    static const step ok = {200, NULL,
                            "{\"accepted\":true,\"traffic\":[{\"id\":\"SN0123456789\",\"latitude\":50.7,"
                            "\"longitude\":4.4,\"altitude\":600,\"last_update\":1763200000,\"ground_speed\":30,"
                            "\"course\":90,\"aircraft_type\":\"GLIDER\",\"status\":\"AIRBORNE\",\"distance\":1500}]}",
                            NULL};
    reset_http();
    set_scenario(1, &ok);
    mode = UDP_REPLY;
    pthread_mutex_lock(&lock);
    received_count = 0;
    pthread_mutex_unlock(&lock);
    client = new_client(SSN_LAYOUT_BINARY);
}

static void tear_down(void) {
    ssn_client_free(client);
    client = NULL;
}

#define CLIENT_TEST(name)                                                                                   \
    static void name##_body(void);                                                                          \
    static void name(void) {                                                                                \
        set_up();                                                                                           \
        name##_body();                                                                                      \
        tear_down();                                                                                        \
    }                                                                                                       \
    static void name##_body(void)

/* ------------------------------------------------------------------ tests: addresses and validation */

static void test_key_prefix_picks_the_addresses(void) {
    ssn_client *c = NULL;
    ssn_error err;
    CHECK_INT(SSN_OK, ssn_client_new(KEY, NULL, &c, &err));
    CHECK_STR("https://sandbox-api.safesky-network.com", ssn_client_base_url(c));
    CHECK_STR("sandbox-udp.safesky-network.com", ssn_client_udp_host(c));
    ssn_client_free(c);
    CHECK_INT(SSN_OK, ssn_client_new("ssn_live_x", NULL, &c, &err));
    CHECK_STR("udp.safesky-network.com", ssn_client_udp_host(c));
    CHECK_INT(52100, ssn_client_udp_port(c));
    CHECK_STR("https://api.safesky-network.com", ssn_client_base_url(c));
    ssn_client_free(c);
    c = NULL;
    CHECK_INT(SSN_ERR_INVALID, ssn_client_new("sk_live_enterprise", NULL, &c, &err));
    CHECK(c == NULL);
    CHECK(strstr(err.message, "ssn_test_") != NULL);
}

CLIENT_TEST(test_types_the_api_refuses_are_caught_before_sending) {
    static const ssn_aircraft_type kinds[3] = {SSN_TYPE_MILITARY, SSN_TYPE_STATIC_OBJECT, SSN_TYPE_SLACKLINE};
    int i;
    for (i = 0; i < 3; i++) {
        ssn_position p = position("unit-1");
        ssn_send_result r;
        ssn_error err;
        p.aircraft_type = kinds[i];
        CHECK_INT(SSN_ERR_INVALID, ssn_send_position(client, &p, NULL, &r, &err));
        CHECK(strncmp(err.message, "aircraft_type", 13) == 0);
    }
    pause_seconds(0.1);
    CHECK_INT(0, received_count);
}

/* ------------------------------------------------------------------ tests: UDP */

CLIENT_TEST(test_udp_binary_collects_every_reply_datagram) {
    ssn_position p = position("unit-1");
    ssn_send_result r;
    ssn_error err;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, NULL, &r, &err));
    CHECK(r.answered && r.accepted);
    CHECK(!r.skipped);
    CHECK_INT(SSN_TRANSPORT_UDP, r.transport);
    CHECK_INT(2, r.traffic_count);
    CHECK(memcmp(received[0], "SSN2", 4) == 0);
    if (r.traffic_count == 2) {
        CHECK_INT(1500, r.traffic[0].distance);
        CHECK_STR("SN0123456789", r.traffic[1].id);
        CHECK(r.traffic[0].latitude == 50.7);
    }
    ssn_send_result_free(&r);
}

/* The datagrams carry an advisory among the items, told apart by its type: the client moves it beside the traffic. */
CLIENT_TEST(test_udp_reply_with_an_advisory_is_split) {
    ssn_position p = position("unit-1");
    ssn_position quiet = position("quiet-1");
    ssn_send_result r, none;
    ssn_error err;
    mode = UDP_ADVISORY;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, NULL, &r, &err));
    CHECK(r.answered && r.accepted);
    CHECK_INT(SSN_TRANSPORT_UDP, r.transport);
    CHECK_INT(1, r.traffic_count);
    CHECK_INT(1, r.advisories_count);
    if (r.traffic_count == 1) {
        CHECK_STR("SN0123456789", r.traffic[0].id);
        CHECK(!r.traffic[0].is_advisory);
    }
    if (r.advisories_count == 1) {
        CHECK_STR("SA7C1E2B9D40", r.advisories[0].id);
        CHECK(r.advisories[0].is_advisory);
        CHECK_STR("ADVISORY", r.advisories[0].transponder_type);
        CHECK_INT(3100, r.advisories[0].distance);
        CHECK_INT(SSN_TYPE_UAV, r.advisories[0].aircraft_type);
        CHECK(!r.advisories[0].has_advisory_radius); /* this reply carries no radius */
    }
    ssn_send_result_free(&r);
    mode = UDP_SILENT;
    CHECK_INT(SSN_OK, ssn_send_position(client, &quiet, NULL, &none, &err));
    CHECK(!none.answered);
    CHECK(none.advisories == NULL && none.advisories_count == 0);
    ssn_send_result_free(&none);
}

/* A server that puts an advisory's radius in the reply (flag 0x10 in SSN2, a fourteenth element in SSN1): the
 * advisory gets has_advisory_radius and advisory_radius, the aircraft none, in both layouts. */
CLIENT_TEST(test_udp_reply_carries_an_advisory_radius) {
    ssn_client *t = new_client(SSN_LAYOUT_TEXT);
    ssn_client *both[2];
    ssn_position p = position("radius-1");
    ssn_send_result r;
    ssn_error err;
    int k;
    both[0] = client;
    both[1] = t;
    mode = UDP_ADVISORY_RADIUS;
    for (k = 0; k < 2; k++) {
        CHECK_INT(SSN_OK, ssn_send_position(both[k], &p, NULL, &r, &err));
        CHECK(r.answered && r.accepted);
        CHECK_INT(1, r.traffic_count);
        CHECK_INT(1, r.advisories_count);
        if (r.traffic_count == 1) {
            CHECK_STR("SN0123456789", r.traffic[0].id);
            CHECK(!r.traffic[0].has_advisory_radius);
        }
        if (r.advisories_count == 1) {
            CHECK_STR("SA7C1E2B9D40", r.advisories[0].id);
            CHECK(r.advisories[0].is_advisory);
            if (k == 1) CHECK_STR("Bridge", r.advisories[0].call_sign); /* the binary stand in sends none */
            CHECK_INT(3100, r.advisories[0].distance);
            CHECK(r.advisories[0].has_advisory_radius);
            CHECK_INT(450, r.advisories[0].advisory_radius);
            CHECK_STR("", r.advisories[0].advisory_remarks); /* the radius only over UDP */
        }
        ssn_send_result_free(&r);
    }
    /* The same advisory from a server that does not send the radius: no radius. */
    mode = UDP_ADVISORY;
    p.id = "radius-2";
    CHECK_INT(SSN_OK, ssn_send_position(t, &p, NULL, &r, &err));
    CHECK_INT(1, r.advisories_count);
    if (r.advisories_count == 1) CHECK(!r.advisories[0].has_advisory_radius);
    ssn_send_result_free(&r);
    ssn_client_free(t);
}

CLIENT_TEST(test_udp_text_layout) {
    ssn_client *t = new_client(SSN_LAYOUT_TEXT);
    ssn_position p = position("text-1");
    ssn_send_result r;
    ssn_error err;
    CHECK_INT(SSN_OK, ssn_send_position(t, &p, NULL, &r, &err));
    CHECK(r.answered && r.accepted);
    CHECK_INT(1, r.traffic_count);
    if (r.traffic_count == 1) {
        CHECK_INT(SSN_TYPE_GLIDER, r.traffic[0].aircraft_type);
        CHECK_INT(1500, r.traffic[0].distance);
    }
    CHECK(memcmp(received[0], "SSN1 ", 5) == 0);
    ssn_send_result_free(&r);
    mode = UDP_REFUSE;
    p.id = "text-2";
    CHECK_INT(SSN_ERR_REFUSED, ssn_send_position(t, &p, NULL, &r, &err));
    CHECK_INT(400, err.refusal.status);
    CHECK_STR("units", err.refusal.reason);
    ssn_client_free(t);
}

CLIENT_TEST(test_udp_silence_is_not_an_error) {
    ssn_position p = position("quiet-1");
    ssn_send_result r;
    ssn_error err;
    double started = now_mono();
    mode = UDP_SILENT;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, NULL, &r, &err));
    CHECK(!r.answered);
    CHECK_INT(0, r.traffic_count);
    CHECK(now_mono() - started >= 0.45);
    ssn_send_result_free(&r);
}

CLIENT_TEST(test_udp_refusal_raises) {
    ssn_position p = position("refused-1");
    ssn_send_result r;
    ssn_error err;
    mode = UDP_REFUSE;
    CHECK_INT(SSN_ERR_REFUSED, ssn_send_position(client, &p, NULL, &r, &err));
    CHECK(ssn_is_refused(err.code));
    CHECK(err.has_refusal);
    CHECK_STR("units", err.refusal.reason);
    CHECK_STR("altitude", err.refusal.field);
    CHECK_INT(422, err.refusal.status);
}

CLIENT_TEST(test_positions_faster_than_the_cadence_are_not_sent) {
    ssn_position p = position("fast-1");
    ssn_send_result first, second, third;
    ssn_error err;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, NULL, &first, &err));
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, NULL, &second, &err));
    CHECK(!first.skipped);
    CHECK(second.skipped);
    CHECK(!second.answered);
    CHECK_INT(first.traffic_count, second.traffic_count);
    if (first.traffic_count == second.traffic_count && first.traffic_count > 0)
        CHECK(memcmp(first.traffic, second.traffic, first.traffic_count * sizeof(ssn_traffic_item)) == 0);
    CHECK_INT(1, received_count);
    pause_seconds(1.05); /* last_update must move on by a second as well */
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, NULL, &third, &err));
    CHECK(!third.skipped);
    ssn_send_result_free(&first);
    ssn_send_result_free(&second);
    ssn_send_result_free(&third);
}

/* ------------------------------------------------------------------ tests: HTTPS */

static bool json_integer_member(const char *json, const char *key) {
    char pattern[64];
    const char *p;
    snprintf(pattern, sizeof pattern, "\"%s\":", key);
    p = strstr(json, pattern);
    if (p == NULL) return false;
    p += strlen(pattern);
    if (*p < '0' || *p > '9') return false;
    while (*p >= '0' && *p <= '9') p++;
    return *p == ',' || *p == '}';
}

/* An advisory as a UDP reply or an older server returns it (ADVISORY_ITEM), and as the API returns it over HTTPS,
 * with its advisory object (ADVISORY_WITH_AREA). */
#define ADVISORY_FIELDS                                                                                     \
    "{\"id\":\"SA7C1E2B9D40\",\"latitude\":50.843,\"longitude\":4.355,\"altitude\":120,"                          \
    "\"last_update\":1763200000,\"aircraft_type\":\"UAV\",\"status\":\"AIRBORNE\",\"call_sign\":\"Bridge\","       \
    "\"transponder_type\":\"ADVISORY\",\"distance\":3100"
#define ADVISORY_ITEM ADVISORY_FIELDS "}"
#define ADVISORY_WITH_AREA                                                                                  \
    ADVISORY_FIELDS ",\"advisory\":{\"radius\":450,\"remarks\":\"Inspection of the bridge, 2 drones\",\"area\":"  \
                    "{\"type\":\"Polygon\",\"coordinates\":[[[4.35,50.84],[4.36,50.84],[4.36,50.85],[4.35,50.84]]]}}}"
#define AIRCRAFT_ITEM                                                                                       \
    "{\"id\":\"SN0123456789\",\"latitude\":50.7,\"longitude\":4.4,\"altitude\":600,\"last_update\":1763200000," \
    "\"ground_speed\":30,\"course\":90,\"aircraft_type\":\"GLIDER\",\"status\":\"AIRBORNE\",\"distance\":1500}"

/* The new shape of the API: advisories in their own array, with the advisory object. */
CLIENT_TEST(test_https_advisories_come_apart_from_the_traffic) {
    static const step steps[2] = {
        {200, NULL, "{\"accepted\":true,\"traffic\":[" AIRCRAFT_ITEM "],\"advisories\":[" ADVISORY_WITH_AREA "]}", NULL},
        {200, NULL,
         "{\"traffic\":[" AIRCRAFT_ITEM "],\"advisories\":[" ADVISORY_WITH_AREA "],\"limits\":{\"radius\":20000}}",
         NULL}};
    ssn_position p = position("unit-1");
    ssn_send_options o;
    ssn_send_result r;
    ssn_traffic_result t;
    ssn_error err;
    set_scenario(2, steps);
    memset(&o, 0, sizeof o);
    o.transport = SSN_TRANSPORT_HTTPS;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, &o, &r, &err));
    CHECK(r.answered && r.accepted);
    CHECK_INT(1, r.traffic_count);
    CHECK_INT(1, r.advisories_count);
    if (r.traffic_count == 1) {
        CHECK_STR("SN0123456789", r.traffic[0].id);
        CHECK(!r.traffic[0].is_advisory && !r.traffic[0].has_advisory_radius);
    }
    if (r.advisories_count == 1) {
        CHECK_STR("SA7C1E2B9D40", r.advisories[0].id);
        CHECK(r.advisories[0].is_advisory);
        CHECK(r.advisories[0].has_altitude && r.advisories[0].altitude == 120);
        CHECK_STR("Bridge", r.advisories[0].call_sign);
        CHECK_INT(3100, r.advisories[0].distance);
        CHECK(r.advisories[0].has_advisory_radius);
        CHECK_INT(450, r.advisories[0].advisory_radius);
        CHECK_STR("Inspection of the bridge, 2 drones", r.advisories[0].advisory_remarks);
    }
    ssn_send_result_free(&r);
    CHECK(r.traffic == NULL && r.advisories == NULL && r.advisories_count == 0);
    CHECK_INT(SSN_OK, ssn_get_traffic(client, 50.69, 4.39, NULL, &t, &err));
    CHECK_INT(1, t.traffic_count);
    CHECK_INT(1, t.advisories_count);
    if (t.advisories_count == 1) CHECK_INT(450, t.advisories[0].advisory_radius);
    CHECK(t.limits.has_radius && t.limits.radius == 20000);
    ssn_traffic_result_free(&t);
    CHECK(t.advisories == NULL);
}

/* An older server mixes the advisories into the traffic: the result is the same, and a skipped position repeats
 * the last traffic and the last advisories. */
CLIENT_TEST(test_an_older_server_mixing_advisories_is_split_the_same_way) {
    static const step steps[2] = {
        {200, NULL,
         "{\"accepted\":true,\"traffic\":[" AIRCRAFT_ITEM ",{\"id\":\"SA7C1E2B9D40\",\"latitude\":50.843,"
         "\"longitude\":4.355,\"transponder_type\":\"Advisory\"}]}",
         NULL},
        {200, NULL, "{\"traffic\":[" ADVISORY_ITEM "," AIRCRAFT_ITEM "],\"limits\":{}}", NULL}};
    ssn_position p = position("unit-1");
    ssn_send_options o;
    ssn_send_result r, again;
    ssn_traffic_result t;
    ssn_error err;
    set_scenario(2, steps);
    memset(&o, 0, sizeof o);
    o.transport = SSN_TRANSPORT_HTTPS;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, &o, &r, &err));
    CHECK_INT(1, r.traffic_count);
    CHECK_INT(1, r.advisories_count);
    if (r.traffic_count == 1) CHECK_STR("SN0123456789", r.traffic[0].id);
    if (r.advisories_count == 1) {
        CHECK_STR("SA7C1E2B9D40", r.advisories[0].id);
        CHECK(r.advisories[0].is_advisory && !r.advisories[0].has_advisory_radius);
    }
    ssn_send_result_free(&r);
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, &o, &again, &err));
    CHECK(again.skipped);
    CHECK_INT(1, again.traffic_count);
    CHECK_INT(1, again.advisories_count);
    if (again.advisories_count == 1) CHECK_STR("SA7C1E2B9D40", again.advisories[0].id);
    ssn_send_result_free(&again);
    CHECK_INT(SSN_OK, ssn_get_traffic(client, 50.69, 4.39, NULL, &t, &err));
    CHECK_INT(1, t.traffic_count);
    CHECK_INT(1, t.advisories_count);
    if (t.traffic_count == 1) CHECK_STR("SN0123456789", t.traffic[0].id);
    ssn_traffic_result_free(&t);
    CHECK_INT(2, seen_count); /* the skipped position was not sent */
}

CLIENT_TEST(test_https_position_is_signed_and_returns_traffic) {
    ssn_position p = position("unit-1");
    ssn_send_options o;
    ssn_send_result r;
    ssn_error err;
    memset(&o, 0, sizeof o);
    o.transport = SSN_TRANSPORT_HTTPS;
    o.radius = 5000;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, &o, &r, &err));
    CHECK(r.answered && r.accepted);
    CHECK_INT(SSN_TRANSPORT_HTTPS, r.transport);
    CHECK_INT(1, r.traffic_count);
    if (r.traffic_count == 1) CHECK_STR("SN0123456789", r.traffic[0].id);
    CHECK_INT(1, seen_count);
    CHECK(seen[0].signed_ok);
    CHECK_STR("POST", seen[0].method);
    CHECK_STR("/v1/positions", seen[0].path);
    CHECK_STR("radius=5000", seen[0].query);
    CHECK_STR(SSN_USER_AGENT, seen[0].user_agent);
    CHECK(strstr(seen[0].json, "\"aircraft_type\":\"MOTORPLANE\"") != NULL);
    CHECK(json_integer_member(seen[0].json, "last_update"));
    CHECK(!seen[0].gzip);
    ssn_send_result_free(&r);
}

CLIENT_TEST(test_a_refusal_raises_with_its_reason_and_is_not_retried) {
    static const step refusal = {422, NULL, "{\"reason\":\"units\",\"field\":\"altitude\",\"message\":\"metres AMSL\"}",
                                 NULL};
    ssn_position p = position("unit-1");
    ssn_send_options o;
    ssn_send_result r;
    ssn_error err;
    set_scenario(1, &refusal);
    memset(&o, 0, sizeof o);
    o.transport = SSN_TRANSPORT_HTTPS;
    CHECK_INT(SSN_ERR_REFUSED, ssn_send_position(client, &p, &o, &r, &err));
    CHECK_STR("units", err.refusal.reason);
    CHECK_INT(422, err.refusal.status);
    CHECK_STR("altitude", err.refusal.field);
    CHECK_STR("metres AMSL", err.refusal.message);
    CHECK_INT(1, seen_count);
}

CLIENT_TEST(test_429_waits_as_asked_then_succeeds_with_a_new_nonce) {
    static const step steps[2] = {
        {429, "1", "{\"reason\":\"rate\",\"field\":null,\"message\":\"slow down\"}", NULL},
        {200, NULL, "{\"traffic\":[],\"limits\":{\"max_radius\":50000}}", NULL}};
    ssn_traffic_options o;
    ssn_traffic_result r;
    ssn_error err;
    double started = now_mono();
    set_scenario(2, steps);
    memset(&o, 0, sizeof o);
    o.radius = 3000;
    CHECK_INT(SSN_OK, ssn_get_traffic(client, 50.69, 4.39, &o, &r, &err));
    CHECK(now_mono() - started >= 1.0);
    CHECK_INT(2, seen_count);
    CHECK(seen[0].signed_ok && seen[1].signed_ok); /* the stand in refuses a nonce seen before */
    CHECK_STR("lat=50.69&lng=4.39&radius=3000", seen[1].query);
    CHECK(r.limits.has_max_radius && r.limits.max_radius == 50000);
    CHECK_INT(0, r.traffic_count);
    ssn_traffic_result_free(&r);
}

CLIENT_TEST(test_429_that_persists_raises_rate_limited) {
    static const step limited = {429, "0", "{\"reason\":\"rate\",\"field\":null,\"message\":\"slow down\"}", NULL};
    ssn_traffic_result r;
    ssn_error err;
    set_scenario(1, &limited);
    CHECK_INT(SSN_ERR_RATE_LIMITED, ssn_get_traffic(client, 50.69, 4.39, NULL, &r, &err));
    CHECK(ssn_is_refused(err.code));
    CHECK(err.has_retry_after);
    CHECK(err.retry_after == 0);
    CHECK_STR("rate", err.refusal.reason);
    CHECK_INT(4, seen_count); /* max_retries + 1 */
}

CLIENT_TEST(test_502_503_504_are_retried) {
    static const step steps[2] = {{503, NULL, "<html>busy</html>", NULL},
                                  {200, NULL, "{\"traffic\":[],\"limits\":{}}", NULL}};
    ssn_traffic_result r;
    ssn_error err;
    set_scenario(2, steps);
    CHECK_INT(SSN_OK, ssn_get_traffic(client, 50.69, 4.39, NULL, &r, &err));
    CHECK_INT(2, seen_count);
    ssn_traffic_result_free(&r);
}

CLIENT_TEST(test_box_query) {
    static const step ok = {200, NULL, "{\"traffic\":[],\"limits\":{}}", NULL};
    ssn_traffic_result r;
    ssn_error err;
    set_scenario(1, &ok);
    CHECK_INT(SSN_OK, ssn_get_traffic_in_box(client, 50.6, 4.3, 50.9, 4.6, NULL, &r, &err));
    CHECK_STR("bbox=4.3,50.6,4.6,50.9", seen[0].query);
    CHECK_STR("GET", seen[0].method);
    CHECK_STR("/v1/traffic", seen[0].path);
    ssn_traffic_result_free(&r);
}

CLIENT_TEST(test_own_ids_stay_out_of_a_traffic_query) {
    static const step steps[2] = {{200, NULL, "{\"traffic\":[],\"limits\":{}}", NULL},
                                  {200, NULL, "{\"traffic\":[],\"limits\":{}}", NULL}};
    ssn_traffic_options o;
    ssn_traffic_result r;
    ssn_error err;
    char many[SSN_MAX_TRAFFIC_IDS * 4 + 8];
    int i, n = 0;
    set_scenario(2, steps);
    memset(&o, 0, sizeof o);
    o.ids = "OO-ABC";
    CHECK_INT(SSN_OK, ssn_get_traffic(client, 50.69, 4.39, &o, &r, &err));
    CHECK_STR("lat=50.69&lng=4.39&id=OO-ABC", seen[0].query);
    ssn_traffic_result_free(&r);
    o.ids = "OO-ABC,OO-DEF";
    CHECK_INT(SSN_OK, ssn_get_traffic_in_box(client, 50.6, 4.3, 50.9, 4.6, &o, &r, &err));
    CHECK_STR("bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF", seen[1].query);
    ssn_traffic_result_free(&r);
    for (i = 0; i < SSN_MAX_TRAFFIC_IDS + 1; i++) n += snprintf(many + n, sizeof many - (size_t)n, "%sA%d", i ? "," : "", i);
    o.ids = many;
    CHECK_INT(SSN_ERR_INVALID, ssn_get_traffic(client, 50.69, 4.39, &o, &r, &err));
    CHECK_STR("ids: at most 50 ids in one traffic query", err.message);
    o.ids = "OO ABC";
    CHECK_INT(SSN_ERR_INVALID, ssn_get_traffic(client, 50.69, 4.39, &o, &r, &err));
    CHECK_STR("ids: each id is 1 to 20 printable ASCII characters without spaces", err.message);
    CHECK_INT(2, seen_count);
}

static char *batch_answer(const char *json, size_t len) {
    ssn__json j;
    bool first = true;
    size_t n = 0;
    char id[32] = "", *out = (char *)malloc(512);
    ssn__json_init(&j, json, len);
    ssn__json_expect(&j, '[');
    while (ssn__json_more(&j, ']', &first)) {
        if (n == 0) {
            bool f = true;
            char key[24];
            ssn__json_expect(&j, '{');
            while (ssn__json_more(&j, '}', &f)) {
                ssn__json_string(&j, key, sizeof key);
                ssn__json_expect(&j, ':');
                if (strcmp(key, "id") == 0) {
                    ssn__json_string(&j, id, sizeof id);
                } else {
                    ssn__json_skip(&j);
                }
            }
        } else {
            ssn__json_skip(&j);
        }
        n++;
    }
    snprintf(out, 512,
             "{\"accepted\":true,\"accepted_count\":%lu,\"refused\":[{\"index\":0,\"id\":\"%s\",\"reason\":\"cadence\","
             "\"field\":null,\"message\":\"\"}]}",
             (unsigned long)(n - 1), id);
    return out;
}

static size_t array_length(const char *json, size_t len) {
    ssn__json j;
    bool first = true;
    size_t n = 0;
    ssn__json_init(&j, json, len);
    if (!ssn__json_expect(&j, '[')) return 0;
    while (ssn__json_more(&j, ']', &first)) {
        if (!ssn__json_skip(&j)) return 0;
        n++;
    }
    return n;
}

CLIENT_TEST(test_large_batch_is_gzipped_and_split_by_500) {
    static char ids[620][16];
    static ssn_position positions[620];
    static const step answer = {200, NULL, NULL, batch_answer};
    ssn_batch_result r;
    ssn_error err;
    int i;
    set_scenario(1, &answer);
    for (i = 0; i < 620; i++) {
        snprintf(ids[i], sizeof ids[i], "fleet-%d", i);
        positions[i] = position(ids[i]);
    }
    CHECK_INT(SSN_OK, ssn_send_positions(client, positions, 620, &r, &err));
    CHECK_INT(2, seen_count);
    CHECK(seen[0].gzip && seen[1].gzip);
    CHECK(seen[0].signed_ok && seen[1].signed_ok); /* signed over the gzipped bytes */
#if defined(SSN_TEST_ZLIB) && SSN_TEST_ZLIB
    CHECK(seen[0].json != NULL && seen[1].json != NULL);
    if (seen[0].json && seen[1].json) {
        CHECK_INT(500, array_length(seen[0].json, seen[0].json_len));
        CHECK_INT(120, array_length(seen[1].json, seen[1].json_len));
    }
#endif
    CHECK_INT(618, r.accepted_count);
    CHECK_INT(2, r.refused_count);
    if (r.refused_count == 2) {
        CHECK_INT(0, r.refused[0].index);
        CHECK_INT(500, r.refused[1].index);
        CHECK_STR("fleet-0", r.refused[0].id);
        CHECK_STR("fleet-500", r.refused[1].id);
        CHECK_STR("cadence", r.refused[1].refusal.reason);
    }
    ssn_batch_result_free(&r);
}

CLIENT_TEST(test_health_needs_no_signature) {
    static const step ok = {200, NULL, "{\"ok\":true,\"api\":\"SafeSky Network API\",\"backend\":\"sandbox\",\"udp_port\":52100}",
                            NULL};
    ssn_health_result h;
    ssn_error err;
    set_scenario(1, &ok);
    CHECK_INT(SSN_OK, ssn_health(client, &h, &err));
    CHECK(h.ok);
    CHECK_STR("sandbox", h.backend);
    CHECK_INT(52100, h.udp_port);
    CHECK_STR("/v1/network/health", seen[0].path);
}

CLIENT_TEST(test_https_without_curl_says_so) {
    ssn_traffic_result r;
    ssn_error err;
    CHECK_INT(SSN_ERR_UNSUPPORTED, ssn_get_traffic(client, 50.69, 4.39, NULL, &r, &err));
    CHECK(strstr(err.message, "SSN_WITH_CURL=1") != NULL);
}

void client_tests(void) {
    pthread_t http_thread, udp_thread;
    ssn_keys_derive(KEY, &keys);
    http_fd = bound_socket(SOCK_STREAM, &http_port);
    udp_fd = bound_socket(SOCK_DGRAM, &udp_port);
    if (http_fd < 0 || udp_fd < 0) {
        ssn_t_skip("client", "no local socket available");
        return;
    }
    snprintf(base_url, sizeof base_url, "http://127.0.0.1:%d", http_port);
    pthread_create(&http_thread, NULL, http_main, NULL);
    pthread_create(&udp_thread, NULL, udp_main, NULL);

    ssn_t_run("client: key prefix picks the addresses", test_key_prefix_picks_the_addresses);
    ssn_t_run("client: types the API refuses are caught before sending",
              test_types_the_api_refuses_are_caught_before_sending);
    ssn_t_run("client: UDP binary collects every reply datagram", test_udp_binary_collects_every_reply_datagram);
    ssn_t_run("client: UDP reply with an advisory is split", test_udp_reply_with_an_advisory_is_split);
    ssn_t_run("client: UDP reply carries an advisory's radius in both layouts",
              test_udp_reply_carries_an_advisory_radius);
    ssn_t_run("client: UDP text layout", test_udp_text_layout);
    ssn_t_run("client: UDP silence is not an error", test_udp_silence_is_not_an_error);
    ssn_t_run("client: UDP refusal raises", test_udp_refusal_raises);
    ssn_t_run("client: positions faster than the cadence are not sent",
              test_positions_faster_than_the_cadence_are_not_sent);
    if (ssn_https_available()) {
        ssn_t_run("client: HTTPS position is signed and returns traffic",
                  test_https_position_is_signed_and_returns_traffic);
        ssn_t_run("client: HTTPS advisories come apart from the traffic",
                  test_https_advisories_come_apart_from_the_traffic);
        ssn_t_run("client: an older server mixing advisories is split the same way",
                  test_an_older_server_mixing_advisories_is_split_the_same_way);
        ssn_t_run("client: a refusal raises with its reason and is not retried",
                  test_a_refusal_raises_with_its_reason_and_is_not_retried);
        ssn_t_run("client: 429 waits as asked then succeeds with a new nonce",
                  test_429_waits_as_asked_then_succeeds_with_a_new_nonce);
        ssn_t_run("client: 429 that persists raises rate limited", test_429_that_persists_raises_rate_limited);
        ssn_t_run("client: 503 is retried", test_502_503_504_are_retried);
        ssn_t_run("client: box query", test_box_query);
        ssn_t_run("client: own ids stay out of a traffic query", test_own_ids_stay_out_of_a_traffic_query);
        ssn_t_run("client: large batch is gzipped and split by 500", test_large_batch_is_gzipped_and_split_by_500);
        ssn_t_run("client: health needs no signature", test_health_needs_no_signature);
    } else {
        ssn_t_run("client: HTTPS without libcurl says so", test_https_without_curl_says_so);
        ssn_t_skip("client: the 11 HTTPS stand in tests", "built without libcurl (make test SSN_WITH_CURL=1)");
    }

    stopping = 1;
    pthread_join(http_thread, NULL);
    pthread_join(udp_thread, NULL);
    close(http_fd);
    close(udp_fd);
    reset_http();
}
