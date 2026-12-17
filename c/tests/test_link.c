/* The shared link scenarios of sdk/README.md (S1 to S15), against a fake transport and a fake clock: no test
 * sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: the socket is non
 * blocking, so a send the system cannot take returns EAGAIN at once, which is counted as unanswered. */
#define _POSIX_C_SOURCE 200809L
#if defined(__APPLE__)
#define _DARWIN_C_SOURCE
#endif

#include <errno.h>
#include <pthread.h>
#include <stdlib.h>
#include <time.h>

#include "harness.h"
#include "ssn_internal.h"

#define KEY "ssn_test_unittest0000000000000000000000000000000000"
#define MAX_TRANSPORTS 16
#define MAX_SCRIPT 8
#define MAILBOX 4

/* ------------------------------------------------------------------ the fake link */

typedef enum { B_REPLY, B_SILENT, B_REFUSE, B_OFFLINE, B_DEAD, B_OTHER, B_HOLD } behaviour_kind;

typedef struct {
    behaviour_kind kind;
    ssn_refusal refusal;
    double hold;
} behaviour;

typedef struct {
    ssn__udp_transport base;
    int port;
    uint8_t mailbox[MAILBOX][SSN_REPLY_SIZE];
    size_t mail_len[MAILBOX];
    int mail_count;
    int closes;
} fake_transport;

/* The transports made, the script of behaviours (the last one repeats), the clock and what the observer saw. */
static struct {
    pthread_mutex_t lock;
    behaviour script[MAX_SCRIPT];
    int script_len;
    fake_transport *transports[MAX_TRANSPORTS];
    int transport_count;
    int sent;
    bool open_fails;
    double open_hangs;
    double now;
    ssn_link_state states[32];
    int state_count;
    int warnings;
    int64_t tick;
} fake = {PTHREAD_MUTEX_INITIALIZER, {{B_REPLY, {0, "", false, "", ""}, 0}}, 1, {NULL}, 0, 0, false, 0, 0,
          {SSN_LINK_CONNECTING}, 0, 0, 0};

static ssn_client *client = NULL;

static void pause_seconds(double s) {
    struct timespec ts;
    ts.tv_sec = (time_t)s;
    ts.tv_nsec = (long)((s - (double)ts.tv_sec) * 1e9);
    nanosleep(&ts, NULL);
}

static size_t put_be(uint8_t *out, uint32_t v, int bytes) {
    int i;
    for (i = 0; i < bytes; i++) out[i] = (uint8_t)(v >> (8 * (bytes - 1 - i)));
    return (size_t)bytes;
}

/* One aircraft, as BinaryUdpCodec.encodeReply writes it. */
static size_t binary_reply(uint8_t *out, unsigned index, unsigned total) {
    size_t o = 0;
    const char *id = "SN0123456789";
    memcpy(out, "SSN2", 4);
    o = 4;
    out[o++] = 0x01;
    out[o++] = (uint8_t)index;
    out[o++] = (uint8_t)total;
    out[o++] = 1;
    out[o++] = (uint8_t)strlen(id);
    memcpy(out + o, id, strlen(id));
    o += strlen(id);
    o += put_be(out + o, 507000000u, 4);
    o += put_be(out + o, 44000000u, 4);
    o += put_be(out + o, 600u, 2);
    o += put_be(out + o, 1763200000u, 4);
    o += put_be(out + o, 300u, 2);
    o += put_be(out + o, 900u, 2);
    out[o++] = SSN_TYPE_GLIDER;
    out[o++] = 1;
    out[o++] = 0x04; /* distance */
    o += put_be(out + o, 1500u, 4);
    return o;
}

static size_t binary_refusal(uint8_t *out, const ssn_refusal *r) {
    size_t o = 0, n;
    memcpy(out, "SSN2", 4);
    o = 4;
    out[o++] = 0x02;
    o += put_be(out + o, (uint32_t)r->status, 2);
    n = strlen(r->reason);
    out[o++] = (uint8_t)n;
    memcpy(out + o, r->reason, n);
    o += n;
    n = r->has_field ? strlen(r->field) : 0;
    out[o++] = (uint8_t)n;
    memcpy(out + o, r->field, n);
    o += n;
    n = strlen(r->message);
    o += put_be(out + o, (uint32_t)n, 2);
    memcpy(out + o, r->message, n);
    return o + n;
}

static behaviour next_behaviour(void) {
    behaviour b;
    pthread_mutex_lock(&fake.lock);
    fake.sent++;
    b = fake.script[0];
    if (fake.script_len > 1) {
        memmove(fake.script, fake.script + 1, (size_t)(fake.script_len - 1) * sizeof fake.script[0]);
        fake.script_len--;
    }
    pthread_mutex_unlock(&fake.lock);
    return b;
}

static void deliver(fake_transport *t, const uint8_t *data, size_t len) {
    if (t->mail_count == MAILBOX) return;
    memcpy(t->mailbox[t->mail_count], data, len);
    t->mail_len[t->mail_count++] = len;
}

static int fake_open(ssn__udp_transport *base, double timeout, char *message, size_t cap) {
    bool fails;
    double hangs;
    (void)base;
    pthread_mutex_lock(&fake.lock);
    fails = fake.open_fails;
    hangs = fake.open_hangs;
    pthread_mutex_unlock(&fake.lock);
    if (fails) {
        snprintf(message, cap, "Network is unreachable");
        return ENETUNREACH;
    }
    if (hangs > 0) {
        pause_seconds(hangs < timeout ? hangs : timeout);
        if (hangs > timeout) {
            snprintf(message, cap, "no network path to the API after %.2f s", timeout);
            return ETIMEDOUT;
        }
    }
    return 0;
}

static int fake_send(ssn__udp_transport *base, const uint8_t *data, size_t len) {
    fake_transport *t = (fake_transport *)base;
    behaviour b = next_behaviour();
    uint8_t reply[SSN_REPLY_SIZE];
    (void)data;
    (void)len;
    switch (b.kind) {
    case B_REPLY:
        deliver(t, reply, binary_reply(reply, 1, 1));
        return 0;
    case B_SILENT:
        return 0;
    case B_REFUSE:
        deliver(t, reply, binary_refusal(reply, &b.refusal));
        return 0;
    case B_OFFLINE:
        return ENETUNREACH;
    case B_DEAD:
        return EBADF;
    case B_OTHER:
        return EACCES;
    case B_HOLD:
        pause_seconds(b.hold);
        return ENETUNREACH;
    }
    return 0;
}

static int fake_receive(ssn__udp_transport *base, uint8_t *buf, size_t cap, double timeout) {
    fake_transport *t = (fake_transport *)base;
    size_t len;
    (void)timeout;
    if (t->mail_count == 0) return 0;
    len = t->mail_len[0] < cap ? t->mail_len[0] : cap;
    memcpy(buf, t->mailbox[0], len);
    if (--t->mail_count > 0) {
        memmove(t->mailbox[0], t->mailbox[1], (size_t)t->mail_count * sizeof t->mailbox[0]);
        memmove(t->mail_len, t->mail_len + 1, (size_t)t->mail_count * sizeof t->mail_len[0]);
    }
    return (int)len;
}

static void fake_drain(ssn__udp_transport *base) { ((fake_transport *)base)->mail_count = 0; }

/* Counted, not freed: the tests look at the transports after the client replaced them. */
static void fake_close(ssn__udp_transport *base) { ((fake_transport *)base)->closes++; }

static ssn__udp_transport *fake_factory(const char *host, uint16_t port, void *user) {
    fake_transport *t = (fake_transport *)calloc(1, sizeof *t);
    (void)host;
    (void)port;
    (void)user;
    if (t == NULL) return NULL;
    t->base.open = fake_open;
    t->base.send = fake_send;
    t->base.receive = fake_receive;
    t->base.drain = fake_drain;
    t->base.close = fake_close;
    pthread_mutex_lock(&fake.lock);
    t->port = 40000 + fake.transport_count + 1;
    if (fake.transport_count < MAX_TRANSPORTS) fake.transports[fake.transport_count++] = t;
    pthread_mutex_unlock(&fake.lock);
    return &t->base;
}

static double fake_clock(void *user) {
    double v;
    (void)user;
    pthread_mutex_lock(&fake.lock);
    v = fake.now;
    pthread_mutex_unlock(&fake.lock);
    return v;
}

static double fake_jitter(double max_seconds, void *user) {
    (void)max_seconds;
    (void)user;
    return 0.5;
}

static void on_state(ssn_link_state state, void *user) {
    (void)user;
    pthread_mutex_lock(&fake.lock);
    if (fake.state_count < 32) fake.states[fake.state_count++] = state;
    pthread_mutex_unlock(&fake.lock);
}

static void on_warning(const char *message, void *user) {
    (void)message;
    (void)user;
    pthread_mutex_lock(&fake.lock);
    fake.warnings++;
    pthread_mutex_unlock(&fake.lock);
}

/* ------------------------------------------------------------------ the scene */

static void script1(behaviour_kind kind) {
    pthread_mutex_lock(&fake.lock);
    memset(fake.script, 0, sizeof fake.script);
    fake.script[0].kind = kind;
    fake.script_len = 1;
    pthread_mutex_unlock(&fake.lock);
}

/* A script of behaviours, in order; the last one repeats. */
static void script_set(const behaviour *list, int n) {
    pthread_mutex_lock(&fake.lock);
    memset(fake.script, 0, sizeof fake.script);
    memcpy(fake.script, list, (size_t)n * sizeof list[0]);
    fake.script_len = n;
    pthread_mutex_unlock(&fake.lock);
}

static behaviour plain(behaviour_kind kind) {
    behaviour b;
    memset(&b, 0, sizeof b);
    b.kind = kind;
    return b;
}

static behaviour refuse(int status, const char *reason, const char *field, const char *message) {
    behaviour b;
    memset(&b, 0, sizeof b);
    b.kind = B_REFUSE;
    b.refusal.status = status;
    snprintf(b.refusal.reason, sizeof b.refusal.reason, "%s", reason);
    if (field != NULL) {
        b.refusal.has_field = true;
        snprintf(b.refusal.field, sizeof b.refusal.field, "%s", field);
    }
    snprintf(b.refusal.message, sizeof b.refusal.message, "%s", message);
    return b;
}

static void set_open(bool fails, double hangs) {
    pthread_mutex_lock(&fake.lock);
    fake.open_fails = fails;
    fake.open_hangs = hangs;
    pthread_mutex_unlock(&fake.lock);
}

static void advance(double seconds) {
    pthread_mutex_lock(&fake.lock);
    fake.now += seconds;
    pthread_mutex_unlock(&fake.lock);
}

static int opens(void) {
    int n;
    pthread_mutex_lock(&fake.lock);
    n = fake.transport_count;
    pthread_mutex_unlock(&fake.lock);
    return n;
}

static int sent_count(void) {
    int n;
    pthread_mutex_lock(&fake.lock);
    n = fake.sent;
    pthread_mutex_unlock(&fake.lock);
    return n;
}

static int warning_count(void) {
    int n;
    pthread_mutex_lock(&fake.lock);
    n = fake.warnings;
    pthread_mutex_unlock(&fake.lock);
    return n;
}

static fake_transport *transport(int i) { return fake.transports[i]; }

static void scene_up(void) {
    ssn_options o;
    ssn_link_observer observer;
    pthread_mutex_lock(&fake.lock);
    fake.sent = 0;
    fake.open_fails = false;
    fake.open_hangs = 0;
    fake.now = 86400.0;
    fake.state_count = 0;
    fake.warnings = 0;
    fake.tick = 0;
    pthread_mutex_unlock(&fake.lock);
    script1(B_REPLY);
    ssn_options_init(&o);
    o.udp_host = "udp.test";
    o.udp_port = 52100;
    o.min_interval = 0;
    o.link.rebind_timeout = 0.05;
    CHECK_INT(SSN_OK, ssn_client_new(KEY, &o, &client, NULL));
    ssn__client_use_test_hooks(client, fake_clock, fake_factory, fake_jitter, NULL);
    observer.state_changed = on_state;
    observer.warning = on_warning;
    observer.user = NULL;
    ssn_client_set_link_observer(client, &observer);
}

static void scene_down(void) {
    int i;
    ssn_client_free(client);
    client = NULL;
    for (i = 0; i < fake.transport_count; i++) free(fake.transports[i]);
    fake.transport_count = 0;
}

#define LINK_TEST(name)                                                                                     \
    static void name##_body(void);                                                                          \
    static void name(void) {                                                                                \
        scene_up();                                                                                         \
        name##_body();                                                                                      \
        scene_down();                                                                                       \
    }                                                                                                       \
    static void name##_body(void)

/* A position of the same aircraft with a fix one second newer than the previous one. */
static ssn_position fix(void) {
    ssn_position p;
    ssn_position_init(&p);
    p.id = "link-1";
    p.latitude = 50.6943;
    p.longitude = 4.3907;
    p.altitude = 450;
    p.ground_speed = 42;
    p.course = 270;
    p.aircraft_type = SSN_TYPE_MOTORPLANE;
    pthread_mutex_lock(&fake.lock);
    p.last_update = 1763200000 + ++fake.tick;
    pthread_mutex_unlock(&fake.lock);
    return p;
}

/* Sends one fix, checks the call succeeded, returns the result without its traffic. */
static ssn_send_result send_ok(void) {
    ssn_position p = fix();
    ssn_send_result r;
    ssn_error err;
    CHECK_INT(SSN_OK, ssn_send_position(client, &p, NULL, &r, &err));
    ssn_send_result_free(&r);
    return r;
}

static void send_many(int n) {
    while (n-- > 0) send_ok();
}

/* n unanswered sends 2 s apart: the silence since the last reply grows 2, 4, 6 s, so the first two are degraded
 * and the third makes the link lost. The fake sends take no time, so the clock has to move here. */
static void send_quiet(int n) {
    while (n-- > 0) {
        advance(2);
        send_ok();
    }
}

static ssn_result send_failing(ssn_error *err) {
    ssn_position p = fix();
    ssn_send_result r;
    ssn_result rc = ssn_send_position(client, &p, NULL, &r, err);
    if (rc == SSN_OK) ssn_send_result_free(&r);
    return rc;
}

/* A first reply: the link is connected on its first socket. */
static void connect_first(void) {
    ssn_send_result r = send_ok();
    CHECK(r.answered && r.accepted);
    CHECK(r.has_link);
    CHECK_INT(SSN_LINK_CONNECTED, r.link.state);
    CHECK_INT(1, opens());
}

static bool states_seen(const ssn_link_state *expected, int n) {
    int i;
    bool same;
    pthread_mutex_lock(&fake.lock);
    same = fake.state_count == n;
    for (i = 0; same && i < n; i++) same = fake.states[i] == expected[i];
    pthread_mutex_unlock(&fake.lock);
    return same;
}

/* ------------------------------------------------------------------ the scenarios */

LINK_TEST(link_s1_quiet_link) {
    ssn_send_result r1, r2, r3;
    connect_first();
    script1(B_SILENT);
    advance(2);
    r1 = send_ok();
    CHECK(!r1.answered);
    CHECK_INT(SSN_LINK_DEGRADED, r1.link.state); /* 2 s of silence */
    CHECK_INT(1, r1.link.unanswered_sends);
    CHECK_INT(1, opens()); /* an unanswered send under 5 s of silence does not rebind */
    advance(2);
    r2 = send_ok();
    CHECK_INT(SSN_LINK_DEGRADED, r2.link.state); /* 4 s */
    CHECK_INT(1, opens());
    advance(2);
    r3 = send_ok();
    CHECK_INT(SSN_LINK_LOST, r3.link.state); /* 6 s: lost */
    CHECK_INT(3, r3.link.unanswered_sends);
    CHECK_INT(1, r3.link.rebinds);
    CHECK_INT(2, opens()); /* the send at 5 s of silence or more rebinds: a new transport, the host resolved again */
    CHECK(transport(0)->port != transport(1)->port);
    CHECK_INT(1, transport(0)->closes);
}

LINK_TEST(link_s2_backoff) {
    static const double intervals[5] = {5, 10, 20, 30, 30};
    int i;
    connect_first();
    script1(B_SILENT);
    send_quiet(3);
    CHECK_INT(2, opens());
    /* The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter (0.5 s
     * here). Sends in between go on through the current socket. */
    for (i = 0; i < 5; i++) {
        int expected = i + 3;
        int before = sent_count();
        advance(intervals[i] + 0.4);
        send_ok();
        CHECK_INT(expected - 1, opens());
        CHECK_INT(before + 1, sent_count());
        advance(0.1);
        send_ok();
        CHECK_INT(expected, opens());
    }
}

LINK_TEST(link_s3_reply_resets) {
    ssn_send_result back;
    connect_first();
    script1(B_SILENT);
    send_quiet(3);
    advance(5.5);
    send_ok();
    CHECK_INT(3, opens());
    script1(B_REPLY);
    back = send_ok();
    CHECK_INT(SSN_LINK_CONNECTED, back.link.state);
    CHECK_INT(0, back.link.unanswered_sends);
    CHECK_INT(0, back.link.rebinds);
    CHECK(back.link.has_last_reply);
    CHECK(back.link.since_last_reply == 0);
    /* The next outage starts again at 5 s of silence and the first interval. */
    script1(B_SILENT);
    send_quiet(3);
    CHECK_INT(4, opens());
    advance(5.4);
    send_ok();
    CHECK_INT(4, opens());
    advance(0.1);
    send_ok();
    CHECK_INT(5, opens());
}

LINK_TEST(link_s4_refusal_is_life) {
    ssn_error err;
    ssn_link_status status;
    behaviour script[3];
    connect_first();
    script[0] = plain(B_SILENT);
    script[1] = plain(B_SILENT);
    script[2] = refuse(422, "units", "altitude", "metres");
    script_set(script, 3);
    send_many(2);
    CHECK_INT(SSN_ERR_REFUSED, send_failing(&err));
    CHECK_STR("units", err.refusal.reason);
    ssn_client_link_status(client, &status);
    CHECK_INT(SSN_LINK_CONNECTED, status.state);
    CHECK_INT(0, status.unanswered_sends);
    CHECK_INT(1, opens()); /* a refusal is a reply: no rebind */
}

LINK_TEST(link_s5_platform_signal) {
    connect_first();
    /* Within the startup grace the signal changes nothing. */
    advance(2.9);
    ssn_client_notify_network_changed(client);
    send_ok();
    CHECK_INT(1, opens());
    /* After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s. */
    advance(0.1);
    script1(B_SILENT);
    send_quiet(3);
    CHECK_INT(2, opens());
    advance(1);
    ssn_client_notify_network_changed(client);
    send_ok();
    CHECK_INT(3, opens()); /* the next send rebinds first */
    advance(5.4);
    send_ok();
    CHECK_INT(3, opens());
    advance(0.1);
    send_ok();
    CHECK_INT(4, opens());
}

LINK_TEST(link_s15_repeated_platform_signal) {
    connect_first();
    /* The first report of a network is recorded, even during the grace. */
    ssn_client_notify_network_changed_to(client, "100:cellular");
    advance(3.1);
    script1(B_SILENT);
    send_quiet(3);
    CHECK_INT(2, opens());
    /* The same network reported again, after the grace, changes nothing: the backoff holds. */
    advance(1.0);
    ssn_client_notify_network_changed_to(client, "100:cellular");
    send_ok();
    CHECK_INT(2, opens()); /* a repeated signal for the same network does not rebind */
    /* Another network does. */
    ssn_client_notify_network_changed_to(client, "101:wifi");
    send_ok();
    CHECK_INT(3, opens()); /* a new network rebinds at the next send */
    /* Without an identity, every signal counts, as before. */
    advance(1.0);
    ssn_client_notify_network_changed(client);
    send_ok();
    CHECK_INT(4, opens());
}

LINK_TEST(link_s6_rebind_fails) {
    ssn_send_result held, back;
    connect_first();
    script1(B_SILENT);
    set_open(true, 0);
    send_quiet(3);
    CHECK_INT(1, transport(0)->closes); /* the old socket is closed exactly once */
    CHECK_INT(2, opens());              /* a failed open counts as an attempt */
    CHECK_INT(1, transport(1)->closes); /* the transport that refused to open is not left half open */
    /* The client stays usable: the send returns unanswered, and a rebind follows the backoff. The open hangs
     * past the rebind limit (0.05 s in these tests, so the test does not wait the 10 s of the default). */
    set_open(false, 0.2);
    advance(5.5);
    held = send_ok();
    CHECK(!held.answered);
    CHECK_INT(SSN_LINK_LOST, held.link.state);
    CHECK_INT(2, held.link.rebinds);
    CHECK_INT(1, transport(2)->closes); /* a transport that overran the limit is closed, not leaked */
    set_open(false, 0);
    script1(B_REPLY);
    advance(10.5);
    back = send_ok();
    CHECK_INT(SSN_LINK_CONNECTED, back.link.state);
}

LINK_TEST(link_s7_dead_socket) {
    ssn_send_result dead, back;
    behaviour script[2];
    connect_first();
    script[0] = plain(B_DEAD);
    script[1] = plain(B_REPLY);
    script_set(script, 2);
    dead = send_ok();
    CHECK(!dead.answered);
    CHECK_INT(SSN_LINK_DEGRADED, dead.link.state);
    CHECK_INT(0, dead.link.rebinds);
    CHECK_INT(2, opens()); /* the socket is replaced at once */
    CHECK_INT(1, transport(0)->closes);
    back = send_ok();
    CHECK_INT(SSN_LINK_CONNECTED, back.link.state);
    CHECK_INT(3, sent_count()); /* connect, the dead send, the next one */
}

LINK_TEST(link_s8_offline_errors_are_quiet) {
    ssn_link_status status;
    connect_first();
    script1(B_OFFLINE);
    send_quiet(5);
    ssn_client_link_status(client, &status);
    CHECK_INT(SSN_LINK_LOST, status.state);
    CHECK_INT(5, status.unanswered_sends);
    CHECK_INT(1, warning_count()); /* one warning in 30 s whatever the number of sends */
    advance(30);
    send_ok();
    CHECK_INT(2, warning_count());
}

LINK_TEST(link_s9_other_errors_surface) {
    ssn_error err;
    ssn_link_status status;
    connect_first();
    script1(B_OTHER);
    CHECK_INT(SSN_ERR_TRANSPORT, send_failing(&err));
    CHECK(strstr(err.message, "udp.test:52100") != NULL);
    ssn_client_link_status(client, &status);
    CHECK_INT(SSN_LINK_CONNECTED, status.state);
    CHECK_INT(0, status.unanswered_sends);
}

typedef struct {
    ssn_position p;
    ssn_send_result r;
    ssn_result rc;
} run;

static void *run_send(void *arg) {
    run *x = (run *)arg;
    x->rc = ssn_send_position(client, &x->p, NULL, &x->r, NULL);
    return NULL;
}

LINK_TEST(link_s11_replace_never_queue) {
    behaviour script[2];
    run a, b, c;
    pthread_t ta, tb, tc;
    connect_first();
    script[0] = plain(B_HOLD);
    script[0].hold = 0.3;
    script[1] = plain(B_REPLY);
    script_set(script, 2);
    a.p = fix();
    b.p = fix();
    c.p = fix();
    pthread_create(&ta, NULL, run_send, &a);
    pause_seconds(0.05);
    pthread_create(&tb, NULL, run_send, &b);
    pause_seconds(0.05);
    pthread_create(&tc, NULL, run_send, &c);
    pthread_join(ta, NULL);
    pthread_join(tb, NULL);
    pthread_join(tc, NULL);
    CHECK_INT(SSN_OK, a.rc);
    CHECK_INT(SSN_OK, b.rc);
    CHECK_INT(SSN_OK, c.rc);
    CHECK(!a.r.answered && !a.r.skipped); /* the held send returned unanswered */
    CHECK(b.r.skipped);                   /* the older waiting position was replaced */
    CHECK(c.r.answered);                  /* the newest position went */
    CHECK_INT(3, sent_count());           /* connect, the held send, the newest */
    ssn_send_result_free(&a.r);
    ssn_send_result_free(&b.r);
    ssn_send_result_free(&c.r);
}

LINK_TEST(link_s12_state_is_exposed) {
    static const ssn_link_state expected[4] = {SSN_LINK_CONNECTED, SSN_LINK_DEGRADED, SSN_LINK_LOST,
                                               SSN_LINK_CONNECTED};
    ssn_send_result back;
    connect_first();
    script1(B_SILENT);
    send_quiet(3);
    script1(B_REPLY);
    back = send_ok();
    CHECK_INT(SSN_LINK_CONNECTED, back.link.state);
    CHECK(states_seen(expected, 4));
}

LINK_TEST(link_s13_clock_jumps_are_ignored) {
    ssn_send_result later, quiet;
    connect_first();
    advance(3600);
    later = send_ok();
    CHECK_INT(SSN_LINK_CONNECTED, later.link.state);
    CHECK_INT(1, opens()); /* time alone never rebinds: only unanswered sends do */
    script1(B_SILENT);
    send_ok();
    advance(3600);
    /* The clock is the monotonic one: an hour of it without a reply is an hour of silence, and the unanswered
     * send that notices it is lost (revised 8 December 2026 with the silence threshold). */
    quiet = send_ok();
    CHECK_INT(SSN_LINK_LOST, quiet.link.state);
    CHECK_INT(1, quiet.link.rebinds);
    CHECK_INT(2, opens());
}

LINK_TEST(link_s14_key_revoked) {
    static const ssn_link_state expected[2] = {SSN_LINK_CONNECTED, SSN_LINK_KEY_REVOKED};
    ssn_error err;
    ssn_link_status status;
    ssn_send_result back;
    behaviour revoked = refuse(403, "key_revoked", NULL, "This key is revoked.");
    int i;
    connect_first();
    script_set(&revoked, 1);
    for (i = 0; i < 2; i++) {
        CHECK_INT(SSN_ERR_REFUSED, send_failing(&err));
        CHECK_STR("key_revoked", err.refusal.reason);
        CHECK_INT(403, err.refusal.status);
    }
    ssn_client_link_status(client, &status);
    CHECK_INT(SSN_LINK_KEY_REVOKED, status.state);
    CHECK_INT(1, opens()); /* the link works, the key does not: no rebind */
    CHECK(states_seen(expected, 2));
    script1(B_REPLY);
    back = send_ok();
    CHECK_INT(SSN_LINK_CONNECTED, back.link.state);
}

LINK_TEST(link_before_the_first_reply_the_state_stays_connecting_then_lost) {
    static const ssn_link_state expected[1] = {SSN_LINK_LOST};
    ssn_send_result r1, r2, r3;
    script1(B_SILENT);
    r1 = send_ok();
    CHECK_INT(SSN_LINK_CONNECTING, r1.link.state); /* the silence counts from this first send */
    advance(2.5);
    r2 = send_ok();
    CHECK_INT(SSN_LINK_CONNECTING, r2.link.state); /* 2.5 s: still connecting, never degraded */
    CHECK_INT(1, opens());
    advance(2.5);
    r3 = send_ok();
    CHECK_INT(SSN_LINK_LOST, r3.link.state); /* 5 s: lost */
    CHECK_INT(2, opens());
    CHECK(states_seen(expected, 1));
}

/* The threshold is a silence, not a count: one unanswered send after 5 s without a reply is lost directly. */
LINK_TEST(link_one_unanswered_send_after_five_seconds_of_silence_is_lost) {
    static const ssn_link_state expected[2] = {SSN_LINK_CONNECTED, SSN_LINK_LOST};
    ssn_send_result r;
    connect_first();
    advance(5);
    script1(B_SILENT);
    r = send_ok();
    CHECK(!r.answered);
    CHECK_INT(SSN_LINK_LOST, r.link.state);
    CHECK_INT(1, r.link.unanswered_sends);
    CHECK_INT(1, r.link.rebinds);
    CHECK_INT(2, opens());
    CHECK(states_seen(expected, 2)); /* never degraded on the way */
}

static void link_the_platform_errors_are_classified(void) {
    CHECK_INT(SSN__FAILURE_OFFLINE, ssn__classify_udp_errno(ENETUNREACH));
    CHECK_INT(SSN__FAILURE_OFFLINE, ssn__classify_udp_errno(EPERM));
    CHECK_INT(SSN__FAILURE_OFFLINE, ssn__classify_udp_errno(ETIMEDOUT));
    CHECK_INT(SSN__FAILURE_OFFLINE, ssn__classify_udp_errno(EAGAIN));
    CHECK_INT(SSN__FAILURE_OFFLINE, ssn__classify_udp_errno(ECONNREFUSED));
    CHECK_INT(SSN__FAILURE_DEAD_SOCKET, ssn__classify_udp_errno(EBADF));
    CHECK_INT(SSN__FAILURE_DEAD_SOCKET, ssn__classify_udp_errno(ENOTCONN));
    CHECK_INT(SSN__FAILURE_DEAD_SOCKET, ssn__classify_udp_errno(EPIPE));
    CHECK_INT(SSN__FAILURE_OTHER, ssn__classify_udp_errno(EACCES));
    CHECK_INT(SSN__FAILURE_OTHER, ssn__classify_udp_errno(EADDRINUSE));
    CHECK_INT(SSN__FAILURE_OTHER, ssn__classify_udp_errno(EINVAL));
}

void link_tests(void) {
    ssn_t_run("link: S1 quiet link", link_s1_quiet_link);
    ssn_t_run("link: S2 backoff", link_s2_backoff);
    ssn_t_run("link: S3 reply resets", link_s3_reply_resets);
    ssn_t_run("link: S4 refusal is life", link_s4_refusal_is_life);
    ssn_t_run("link: S5 platform signal", link_s5_platform_signal);
    ssn_t_run("link: S6 rebind fails", link_s6_rebind_fails);
    ssn_t_run("link: S7 dead socket", link_s7_dead_socket);
    ssn_t_run("link: S8 offline errors are quiet", link_s8_offline_errors_are_quiet);
    ssn_t_run("link: S9 other errors surface", link_s9_other_errors_surface);
    ssn_t_skip("link: S10 a send never blocks", "the socket is non blocking: a held send is EAGAIN, counted");
    ssn_t_run("link: S11 replace, never queue", link_s11_replace_never_queue);
    ssn_t_run("link: S12 state is exposed", link_s12_state_is_exposed);
    ssn_t_run("link: S13 clock jumps are ignored", link_s13_clock_jumps_are_ignored);
    ssn_t_run("link: S14 key revoked", link_s14_key_revoked);
    ssn_t_run("link: S15 repeated platform signal", link_s15_repeated_platform_signal);
    ssn_t_run("link: before the first reply the state stays connecting, then lost",
              link_before_the_first_reply_the_state_stays_connecting_then_lost);
    ssn_t_run("link: one unanswered send after five seconds of silence is lost",
              link_one_unanswered_send_after_five_seconds_of_silence_is_lost);
    ssn_t_run("link: the platform errors are classified", link_the_platform_errors_are_classified);
}
