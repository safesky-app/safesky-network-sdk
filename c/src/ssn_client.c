/* The POSIX client (Linux and macOS): UDP with reply reassembly and timeouts, and HTTPS through libcurl when
 * built with SSN_WITH_CURL=1, with retries and backoff (API specification 4.7). */
#if !defined(_POSIX_C_SOURCE)
#define _POSIX_C_SOURCE 200809L
#endif
#if defined(__APPLE__) && !defined(_DARWIN_C_SOURCE)
#define _DARWIN_C_SOURCE
#endif

#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#if defined(SSN_WITH_CURL) && SSN_WITH_CURL
#include <curl/curl.h>
#define HAVE_CURL 1
#else
#define HAVE_CURL 0
#endif

#include "ssn_internal.h"

#define PARTS 256
#define SCRATCH_ITEMS 255

typedef struct {
    char id[SSN_ID_MAX + 1];
    double sent_at;
    int64_t last_update;
    ssn_traffic_item *traffic;
    size_t count;
    ssn_traffic_item *advisories;
    size_t advisory_count;
} cadence_entry;

/* A position of an aircraft waiting for the UDP flow: the newest ticket wins, the older one is skipped. */
typedef struct {
    char id[SSN_ID_MAX + 1];
    unsigned long ticket;
} waiting_entry;

/* The state machine of link supervision (specification 4.8). Times are the client's monotonic clock, in seconds.
 * Guarded by link_lock. */
typedef struct {
    ssn_link_supervision options;
    ssn_link_state state;
    int unanswered;
    int rebinds;
    bool has_last_reply;
    double last_reply_at;
    bool has_next_rebind;
    double next_rebind_at;
    bool has_first_send;
    double first_send_at;
    bool rebind_requested;
    bool has_last_network; /* the identity of the previous network signal that carried one */
    char last_network[SSN_NETWORK_ID_SIZE];
    bool has_last_warning;
    double last_warning_at;
} link_supervisor;

struct ssn_client {
    ssn_keys keys;
    char *base_url;
    char *host;
    char *udp_host;
    uint16_t udp_port;
    ssn_transport transport;
    ssn_udp_layout layout;
    double timeout;
    double udp_reply_timeout;
    int max_retries;
    double min_interval;
    char *ca_file;
    ssn__udp_transport *udp;        /* the current UDP flow, NULL until the first send and after a failed rebind */
    pthread_mutex_t udp_lock;       /* one send at a time on the flow */
    pthread_mutex_t link_lock;
    link_supervisor link;
    ssn_link_observer observer;
    ssn__clock_fn clock;
    ssn__transport_factory factory;
    ssn__jitter_fn jitter;
    void *hooks_user;
    pthread_mutex_t wait_lock;
    waiting_entry *waiting;
    size_t waiting_count;
    size_t waiting_cap;
    unsigned long tickets;
    pthread_mutex_t state_lock;
    pthread_mutex_t http_lock;
    cadence_entry *entries;
    size_t entry_count;
    size_t entry_cap;
    ssn_traffic_item *scratch;
#if HAVE_CURL
    CURL *curl;
#endif
};

/* ------------------------------------------------------------------ helpers */

static ssn_result fail(ssn_error *err, ssn_result code, const char *fmt, ...) {
    if (err != NULL) {
        va_list ap;
        memset(err, 0, sizeof *err);
        err->code = code;
        va_start(ap, fmt);
        vsnprintf(err->message, sizeof err->message, fmt, ap);
        va_end(ap);
    }
    return code;
}

static ssn_result refused(ssn_error *err, ssn_result code, const ssn_refusal *r) {
    if (err != NULL) {
        memset(err, 0, sizeof *err);
        err->code = code;
        err->has_refusal = true;
        err->refusal = *r;
        /* A one line summary, cut when the API's message is long: the whole refusal is in err->refusal. Using the
         * result tells GCC (-Wformat-truncation) the cut is meant. */
        if (snprintf(err->message, sizeof err->message, "%d %s: %s", r->status, r->reason, r->message)
            >= (int)sizeof err->message) {
            err->message[sizeof err->message - 1] = '\0';
        }
    }
    return code;
}

static char *dup_string(const char *s) {
    size_t n = strlen(s) + 1;
    char *d = (char *)malloc(n);
    if (d) memcpy(d, s, n);
    return d;
}

static double monotonic_now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec / 1e9;
}

static double default_clock(void *user) {
    (void)user;
    return monotonic_now();
}

/* The client's monotonic clock: the system's, or the fake one of the link scenarios. */
static double clock_now(ssn_client *c) { return c->clock(c->hooks_user); }

static ssn__udp_transport *posix_transport_new(const char *host, uint16_t port, void *user);
static double default_jitter(double max_seconds, void *user);

#if HAVE_CURL
static void sleep_seconds(double seconds) {
    struct timespec ts;
    if (seconds <= 0) return;
    ts.tv_sec = (time_t)seconds;
    ts.tv_nsec = (long)((seconds - (double)ts.tv_sec) * 1e9);
    while (nanosleep(&ts, &ts) != 0 && errno == EINTR) {
    }
}
#endif /* HAVE_CURL */

static void random_bytes(uint8_t *out, size_t n) {
    static unsigned long counter = 0;
    size_t got = 0;
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) {
        while (got < n) {
            ssize_t r = read(fd, out + got, n - got);
            if (r <= 0) {
                if (r < 0 && errno == EINTR) continue;
                break;
            }
            got += (size_t)r;
        }
        close(fd);
    }
    while (got < n) {
        /* No /dev/urandom: the clock and a counter through SHA-256 still give unique nonces. */
        struct timespec ts;
        uint8_t seed[32], digest[32];
        size_t take;
        clock_gettime(CLOCK_REALTIME, &ts);
        counter++;
        memset(seed, 0, sizeof seed);
        memcpy(seed, &ts, sizeof ts < 24 ? sizeof ts : 24);
        memcpy(seed + 24, &counter, sizeof counter < 8 ? sizeof counter : 8);
        ssn_sha256(seed, sizeof seed, digest);
        take = n - got < 32 ? n - got : 32;
        memcpy(out + got, digest, take);
        got += take;
    }
}

#if HAVE_CURL
/* 1, 2, 4 seconds and so on, with jitter so that many devices do not retry together. */
static double backoff(int attempt) {
    uint8_t r[4];
    double base = attempt >= 5 ? 30.0 : (double)(1 << attempt);
    uint32_t v;
    if (base > 30) base = 30;
    random_bytes(r, sizeof r);
    v = ((uint32_t)r[0] << 24) | ((uint32_t)r[1] << 16) | ((uint32_t)r[2] << 8) | r[3];
    return base * (0.5 + ((double)v / 4294967296.0) / 2.0);
}

#endif /* HAVE_CURL */

static ssn_traffic_item *copy_items(const ssn_traffic_item *items, size_t n) {
    ssn_traffic_item *copy;
    if (n == 0) return NULL;
    copy = (ssn_traffic_item *)malloc(n * sizeof *copy);
    if (copy) memcpy(copy, items, n * sizeof *copy);
    return copy;
}

/* ------------------------------------------------------------------ options and lifetime */

void ssn_options_init(ssn_options *o) {
    memset(o, 0, sizeof *o);
    o->transport = SSN_TRANSPORT_UDP;
    o->udp_layout = SSN_LAYOUT_BINARY;
    o->udp_port = 0;
    o->timeout = 10.0;
    o->udp_reply_timeout = 1.5;
    o->max_retries = 3;
    o->min_interval = 1.0;
    ssn_link_supervision_init(&o->link);
}

void ssn_link_supervision_init(ssn_link_supervision *l) {
    memset(l, 0, sizeof *l);
    l->silence_before_rebind = 5.0;
    l->min_rebind_interval = 5.0;
    l->max_rebind_interval = 30.0;
    l->rebind_jitter = 1.0;
    l->rebind_timeout = 10.0;
    l->startup_grace = 3.0;
    l->offline_warning_interval = 30.0;
}

const char *ssn_link_state_name(ssn_link_state state) {
    switch (state) {
    case SSN_LINK_CONNECTING: return "connecting";
    case SSN_LINK_CONNECTED: return "connected";
    case SSN_LINK_DEGRADED: return "degraded";
    case SSN_LINK_LOST: return "lost";
    case SSN_LINK_KEY_REVOKED: return "key_revoked";
    }
    return "unknown";
}

bool ssn_https_available(void) { return HAVE_CURL ? true : false; }

ssn_result ssn_client_new(const char *api_key, const ssn_options *options, ssn_client **out, ssn_error *err) {
    ssn_options defaults;
    const ssn_options *o = options;
    ssn_client *c;
    const char *base, *netloc, *end;
    size_t n;
    if (out == NULL) return fail(err, SSN_ERR_INVALID, "client: missing");
    *out = NULL;
    if (o == NULL) {
        ssn_options_init(&defaults);
        o = &defaults;
    }
    if (o->transport != SSN_TRANSPORT_DEFAULT && o->transport != SSN_TRANSPORT_UDP &&
        o->transport != SSN_TRANSPORT_HTTPS)
        return fail(err, SSN_ERR_INVALID, "transport: udp or https");
    if (o->udp_layout != SSN_LAYOUT_BINARY && o->udp_layout != SSN_LAYOUT_TEXT)
        return fail(err, SSN_ERR_INVALID, "udp_layout: binary or text");
    if (o->link.silence_before_rebind < 0 || o->link.min_rebind_interval < 0 || o->link.max_rebind_interval < 0 ||
        o->link.rebind_jitter < 0 || o->link.rebind_timeout < 0 || o->link.startup_grace < 0 ||
        o->link.offline_warning_interval < 0)
        return fail(err, SSN_ERR_INVALID, "link: every interval is 0 or more");
    if (o->link.max_rebind_interval < o->link.min_rebind_interval)
        return fail(err, SSN_ERR_INVALID, "link.max_rebind_interval: at least min_rebind_interval");
    c = (ssn_client *)calloc(1, sizeof *c);
    if (c == NULL) return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
    if (ssn_keys_derive(api_key, &c->keys) != SSN_OK) {
        free(c);
        return fail(err, SSN_ERR_INVALID, "api_key: a SafeSky Network API key starts with ssn_test_ or ssn_live_");
    }
    base = o->base_url ? o->base_url : (c->keys.sandbox ? SSN_SANDBOX_BASE_URL : SSN_PRODUCTION_BASE_URL);
    netloc = strstr(base, "://");
    if (netloc == NULL || netloc[3] == '\0') {
        free(c);
        return fail(err, SSN_ERR_INVALID, "base_url: an address such as https://sandbox-api.safesky-network.com");
    }
    netloc += 3;
    end = netloc;
    while (*end && *end != '/' && *end != '?' && *end != '#') end++;
    c->base_url = dup_string(base);
    c->host = (char *)malloc((size_t)(end - netloc) + 1);
    c->udp_host = dup_string(o->udp_host ? o->udp_host
                                         : (c->keys.sandbox ? SSN_SANDBOX_UDP_HOST : SSN_PRODUCTION_UDP_HOST));
    c->ca_file = o->ca_file ? dup_string(o->ca_file) : NULL;
    c->scratch = (ssn_traffic_item *)malloc(SCRATCH_ITEMS * sizeof(ssn_traffic_item));
    if (c->base_url == NULL || c->host == NULL || c->udp_host == NULL || c->scratch == NULL ||
        (o->ca_file && c->ca_file == NULL)) {
        free(c->base_url);
        free(c->host);
        free(c->udp_host);
        free(c->ca_file);
        free(c->scratch);
        free(c);
        return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
    }
    memcpy(c->host, netloc, (size_t)(end - netloc));
    c->host[end - netloc] = '\0';
    n = strlen(c->base_url);
    while (n > 0 && c->base_url[n - 1] == '/') c->base_url[--n] = '\0';
    c->udp_port = o->udp_port ? o->udp_port : SSN_UDP_PORT;
    c->transport = o->transport == SSN_TRANSPORT_HTTPS ? SSN_TRANSPORT_HTTPS : SSN_TRANSPORT_UDP;
    c->layout = o->udp_layout;
    c->timeout = o->timeout;
    c->udp_reply_timeout = o->udp_reply_timeout;
    c->max_retries = o->max_retries < 0 ? 0 : o->max_retries;
    c->min_interval = o->min_interval;
    c->udp = NULL;
    c->link.options = o->link;
    c->link.state = SSN_LINK_CONNECTING;
    c->clock = default_clock;
    c->factory = posix_transport_new;
    c->jitter = default_jitter;
    pthread_mutex_init(&c->udp_lock, NULL);
    pthread_mutex_init(&c->link_lock, NULL);
    pthread_mutex_init(&c->wait_lock, NULL);
    pthread_mutex_init(&c->state_lock, NULL);
    pthread_mutex_init(&c->http_lock, NULL);
    *out = c;
    return SSN_OK;
}

void ssn_client_free(ssn_client *c) {
    size_t i;
    if (c == NULL) return;
    if (c->udp != NULL) c->udp->close(c->udp);
#if HAVE_CURL
    if (c->curl) curl_easy_cleanup(c->curl);
#endif
    for (i = 0; i < c->entry_count; i++) {
        free(c->entries[i].traffic);
        free(c->entries[i].advisories);
    }
    free(c->entries);
    free(c->waiting);
    free(c->scratch);
    free(c->base_url);
    free(c->host);
    free(c->udp_host);
    free(c->ca_file);
    pthread_mutex_destroy(&c->udp_lock);
    pthread_mutex_destroy(&c->link_lock);
    pthread_mutex_destroy(&c->wait_lock);
    pthread_mutex_destroy(&c->state_lock);
    pthread_mutex_destroy(&c->http_lock);
    memset(&c->keys, 0, sizeof c->keys);
    free(c);
}

const char *ssn_client_kid(const ssn_client *c) { return c->keys.kid; }
const char *ssn_client_base_url(const ssn_client *c) { return c->base_url; }
const char *ssn_client_udp_host(const ssn_client *c) { return c->udp_host; }
uint16_t ssn_client_udp_port(const ssn_client *c) { return c->udp_port; }

void ssn_send_result_free(ssn_send_result *r) {
    if (r == NULL) return;
    free(r->traffic);
    r->traffic = NULL;
    r->traffic_count = 0;
    free(r->advisories);
    r->advisories = NULL;
    r->advisories_count = 0;
}

void ssn_batch_result_free(ssn_batch_result *r) {
    if (r == NULL) return;
    free(r->refused);
    r->refused = NULL;
    r->refused_count = 0;
}

void ssn_traffic_result_free(ssn_traffic_result *r) {
    if (r == NULL) return;
    free(r->traffic);
    r->traffic = NULL;
    r->traffic_count = 0;
    free(r->advisories);
    r->advisories = NULL;
    r->advisories_count = 0;
}

/* Moves the advisories of a malloc'd array of items (told apart by their type, as a UDP reply or an older server
 * mixes them with the aircraft) into an array of their own, and keeps the aircraft in place. False when out of
 * memory; the items are then untouched. */
static bool split_advisories(ssn_traffic_item **items, size_t *count, ssn_traffic_item **advisories,
                             size_t *advisory_count) {
    size_t i, aircraft = 0, found = 0;
    ssn_traffic_item *out;
    for (i = 0; i < *count; i++) found += (*items)[i].is_advisory ? 1 : 0;
    if (found == 0) return true;
    out = (ssn_traffic_item *)malloc(found * sizeof *out);
    if (out == NULL) return false;
    found = 0;
    for (i = 0; i < *count; i++) {
        if ((*items)[i].is_advisory) {
            out[found++] = (*items)[i];
        } else {
            if (aircraft != i) (*items)[aircraft] = (*items)[i];
            aircraft++;
        }
    }
    *count = aircraft;
    if (aircraft == 0) {
        free(*items);
        *items = NULL;
    }
    *advisories = out;
    *advisory_count = found;
    return true;
}

/* ------------------------------------------------------------------ cadence */

static cadence_entry *find_entry(ssn_client *c, const char *id) {
    size_t i;
    for (i = 0; i < c->entry_count; i++) {
        if (strcmp(c->entries[i].id, id) == 0) return &c->entries[i];
    }
    return NULL;
}

/* True (and the last traffic copied into result) when this position must not be sent: same aircraft less than
 * min_interval ago, or a fix not newer than the last one sent (the API would drop both). */
static bool skip(ssn_client *c, const ssn_position *p, ssn_send_result *result) {
    cadence_entry *e;
    bool skipped = false;
    pthread_mutex_lock(&c->state_lock);
    e = find_entry(c, p->id);
    if (e != NULL &&
        !ssn_cadence_allows(true, e->sent_at, e->last_update, clock_now(c), p->last_update, c->min_interval)) {
        result->traffic = copy_items(e->traffic, e->count);
        result->traffic_count = result->traffic ? e->count : 0;
        result->advisories = copy_items(e->advisories, e->advisory_count);
        result->advisories_count = result->advisories ? e->advisory_count : 0;
        skipped = true;
    }
    pthread_mutex_unlock(&c->state_lock);
    return skipped;
}

static void record(ssn_client *c, const ssn_position *p, const ssn_send_result *result) {
    cadence_entry *e;
    pthread_mutex_lock(&c->state_lock);
    e = find_entry(c, p->id);
    if (e == NULL) {
        if (c->entry_count == c->entry_cap) {
            size_t cap = c->entry_cap ? c->entry_cap * 2 : 8;
            cadence_entry *grown = (cadence_entry *)realloc(c->entries, cap * sizeof *grown);
            if (grown == NULL) {
                pthread_mutex_unlock(&c->state_lock);
                return;
            }
            c->entries = grown;
            c->entry_cap = cap;
        }
        e = &c->entries[c->entry_count++];
        memset(e, 0, sizeof *e);
        ssn__copy(e->id, sizeof e->id, p->id, strlen(p->id));
    }
    free(e->traffic);
    e->traffic = copy_items(result->traffic, result->traffic_count);
    e->count = e->traffic ? result->traffic_count : 0;
    free(e->advisories);
    e->advisories = copy_items(result->advisories, result->advisories_count);
    e->advisory_count = e->advisories ? result->advisories_count : 0;
    e->sent_at = clock_now(c);
    e->last_update = p->last_update;
    pthread_mutex_unlock(&c->state_lock);
}

/* The last traffic and advisories received for an aircraft, into a result that repeats them. */
static void last_traffic(ssn_client *c, const char *id, ssn_send_result *result) {
    cadence_entry *e;
    pthread_mutex_lock(&c->state_lock);
    e = find_entry(c, id);
    if (e != NULL) {
        result->traffic = copy_items(e->traffic, e->count);
        result->traffic_count = result->traffic ? e->count : 0;
        result->advisories = copy_items(e->advisories, e->advisory_count);
        result->advisories_count = result->advisories ? e->advisory_count : 0;
    }
    pthread_mutex_unlock(&c->state_lock);
}

/* ------------------------------------------------------------------ replace, never queue */

static waiting_entry *find_waiting(ssn_client *c, const char *id) {
    size_t i;
    for (i = 0; i < c->waiting_count; i++) {
        if (strcmp(c->waiting[i].id, id) == 0) return &c->waiting[i];
    }
    return NULL;
}

/* Registers a position of an aircraft as the one waiting for the flow. The ticket is the newest for its id. */
static unsigned long take_ticket(ssn_client *c, const char *id) {
    waiting_entry *e;
    unsigned long ticket;
    pthread_mutex_lock(&c->wait_lock);
    ticket = ++c->tickets;
    e = find_waiting(c, id);
    if (e == NULL) {
        if (c->waiting_count == c->waiting_cap) {
            size_t cap = c->waiting_cap ? c->waiting_cap * 2 : 8;
            waiting_entry *grown = (waiting_entry *)realloc(c->waiting, cap * sizeof *grown);
            if (grown == NULL) {
                pthread_mutex_unlock(&c->wait_lock);
                return 0; /* no room to remember it: the position is sent as if alone */
            }
            c->waiting = grown;
            c->waiting_cap = cap;
        }
        e = &c->waiting[c->waiting_count++];
        memset(e, 0, sizeof *e);
        ssn__copy(e->id, sizeof e->id, id, strlen(id));
    }
    e->ticket = ticket;
    pthread_mutex_unlock(&c->wait_lock);
    return ticket;
}

/* True when this ticket is still the newest for its aircraft, in which case it is taken off the list. False
 * when a newer position replaced it while it waited (the newest took the entry with it). */
static bool claim_ticket(ssn_client *c, const char *id, unsigned long ticket) {
    waiting_entry *e;
    bool mine = false;
    if (ticket == 0) return true;
    pthread_mutex_lock(&c->wait_lock);
    e = find_waiting(c, id);
    if (e != NULL && e->ticket == ticket) {
        mine = true;
        *e = c->waiting[--c->waiting_count];
    }
    pthread_mutex_unlock(&c->wait_lock);
    return mine;
}

/* ------------------------------------------------------------------ UDP */

/* The real transport: a UDP socket on an ephemeral port, the host resolved at every open so that a rebind after
 * a network change never reuses a stale address. The socket is non blocking: a send never holds the caller, a
 * full buffer is EAGAIN and counts as unanswered. */
typedef struct {
    ssn__udp_transport base;
    char host[256];
    uint16_t port;
    int sock;
    struct sockaddr_storage target;
    socklen_t target_len;
} posix_transport;

/* The resolver runs on a helper thread, so that a rebind never holds a send beyond the limit. A job the caller
 * gave up on is freed by the thread when the resolver returns. */
typedef struct {
    pthread_mutex_t lock;
    pthread_cond_t done_cond;
    char host[256];
    char port[8];
    struct addrinfo *res;
    int rc;
    bool done;
    bool abandoned;
} resolve_job;

static void free_job(resolve_job *job) {
    pthread_mutex_destroy(&job->lock);
    pthread_cond_destroy(&job->done_cond);
    free(job);
}

static void *resolve_main(void *arg) {
    resolve_job *job = (resolve_job *)arg;
    struct addrinfo hints, *res = NULL;
    int rc;
    memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_DGRAM;
    rc = getaddrinfo(job->host, job->port, &hints, &res);
    pthread_mutex_lock(&job->lock);
    if (job->abandoned) {
        pthread_mutex_unlock(&job->lock);
        if (res != NULL) freeaddrinfo(res);
        free_job(job);
        return NULL;
    }
    job->rc = rc;
    job->res = res;
    job->done = true;
    pthread_cond_signal(&job->done_cond);
    pthread_mutex_unlock(&job->lock);
    return NULL;
}

/* Resolves host:port within timeout seconds. 0 and *out on success; ETIMEDOUT when the resolver overran the
 * limit; another errno otherwise. message says what went wrong. */
static int resolve_within(const char *host, uint16_t port, double timeout, struct addrinfo **out, char *message,
                          size_t cap) {
    struct addrinfo hints;
    char port_text[8];
    resolve_job *job;
    pthread_t thread;
    pthread_attr_t attr;
    struct timespec until;
    int rc;
    *out = NULL;
    snprintf(port_text, sizeof port_text, "%u", (unsigned)port);
    memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_DGRAM;
    hints.ai_flags = AI_NUMERICHOST;
    if (getaddrinfo(host, port_text, &hints, out) == 0 && *out != NULL) return 0; /* an address: no lookup */
    job = (resolve_job *)calloc(1, sizeof *job);
    if (job == NULL) {
        snprintf(message, cap, "out of memory");
        return ENOMEM;
    }
    pthread_mutex_init(&job->lock, NULL);
    pthread_cond_init(&job->done_cond, NULL);
    snprintf(job->host, sizeof job->host, "%s", host);
    memcpy(job->port, port_text, sizeof job->port);
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    rc = pthread_create(&thread, &attr, resolve_main, job);
    pthread_attr_destroy(&attr);
    if (rc != 0) {
        free_job(job);
        snprintf(message, cap, "resolver thread: %s", strerror(rc));
        return rc;
    }
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += (time_t)timeout;
    until.tv_nsec += (long)((timeout - (double)(time_t)timeout) * 1e9);
    if (until.tv_nsec >= 1000000000L) {
        until.tv_sec += 1;
        until.tv_nsec -= 1000000000L;
    }
    pthread_mutex_lock(&job->lock);
    while (!job->done) {
        if (pthread_cond_timedwait(&job->done_cond, &job->lock, &until) == ETIMEDOUT) break;
    }
    if (!job->done) {
        job->abandoned = true;
        pthread_mutex_unlock(&job->lock);
        snprintf(message, cap, "no network path to the API after %.1f s", timeout);
        return ETIMEDOUT;
    }
    rc = job->rc;
    *out = job->res;
    pthread_mutex_unlock(&job->lock);
    free_job(job);
    if (rc != 0 || *out == NULL) {
        snprintf(message, cap, "%s", rc != 0 ? gai_strerror(rc) : "no address");
        if (*out != NULL) freeaddrinfo(*out);
        *out = NULL;
        return EHOSTUNREACH;
    }
    return 0;
}

static int posix_open(ssn__udp_transport *base, double timeout, char *message, size_t cap) {
    posix_transport *t = (posix_transport *)base;
    struct addrinfo *res = NULL;
    int e = resolve_within(t->host, t->port, timeout, &res, message, cap);
    if (e != 0) return e;
    t->sock = socket(res->ai_family, SOCK_DGRAM, 0);
    if (t->sock < 0) {
        e = errno;
        freeaddrinfo(res);
        snprintf(message, cap, "socket: %s", strerror(e));
        return e;
    }
    fcntl(t->sock, F_SETFL, fcntl(t->sock, F_GETFL, 0) | O_NONBLOCK);
    memcpy(&t->target, res->ai_addr, res->ai_addrlen);
    t->target_len = (socklen_t)res->ai_addrlen;
    freeaddrinfo(res);
    return 0;
}

static int posix_send(ssn__udp_transport *base, const uint8_t *data, size_t len) {
    posix_transport *t = (posix_transport *)base;
    ssize_t n;
    if (t->sock < 0) return EBADF;
    do {
        n = sendto(t->sock, data, len, 0, (const struct sockaddr *)&t->target, t->target_len);
    } while (n < 0 && errno == EINTR);
    return n < 0 ? errno : 0;
}

static int posix_receive(ssn__udp_transport *base, uint8_t *buf, size_t cap, double timeout) {
    posix_transport *t = (posix_transport *)base;
    double deadline = monotonic_now() + timeout;
    if (t->sock < 0) {
        errno = EBADF;
        return -1;
    }
    for (;;) {
        struct pollfd pfd;
        double remaining = deadline - monotonic_now();
        ssize_t n;
        int pr;
        if (remaining <= 0) return 0;
        pfd.fd = t->sock;
        pfd.events = POLLIN;
        pfd.revents = 0;
        pr = poll(&pfd, 1, (int)(remaining * 1000.0) + 1);
        if (pr < 0 && errno == EINTR) continue;
        if (pr < 0) return -1;
        if (pr == 0) return 0;
        n = recv(t->sock, buf, cap, 0);
        if (n >= 0) return (int)n;
        if (errno == EINTR || errno == EAGAIN) continue;
        return -1; /* for example a port unreachable reported on the socket: no answer */
    }
}

static void posix_drain(ssn__udp_transport *base) {
    posix_transport *t = (posix_transport *)base;
    uint8_t scrap[64]; /* a datagram longer than this is dropped whole */
    if (t->sock < 0) return;
    while (recv(t->sock, scrap, sizeof scrap, MSG_DONTWAIT) >= 0) {
    }
}

static void posix_close(ssn__udp_transport *base) {
    posix_transport *t = (posix_transport *)base;
    if (t->sock >= 0) close(t->sock);
    free(t);
}

static ssn__udp_transport *posix_transport_new(const char *host, uint16_t port, void *user) {
    posix_transport *t = (posix_transport *)calloc(1, sizeof *t);
    (void)user;
    if (t == NULL) return NULL;
    t->base.open = posix_open;
    t->base.send = posix_send;
    t->base.receive = posix_receive;
    t->base.drain = posix_drain;
    t->base.close = posix_close;
    snprintf(t->host, sizeof t->host, "%s", host);
    t->port = port;
    t->sock = -1;
    return &t->base;
}

int ssn__classify_udp_errno(int error) {
    switch (error) {
    case ENETUNREACH:
    case ENETDOWN:
    case EHOSTUNREACH:
#if defined(EHOSTDOWN)
    case EHOSTDOWN:
#endif
    case EADDRNOTAVAIL:
    case ECONNREFUSED:
    case ECONNRESET:
    case EPERM:
    case ETIMEDOUT:
    case EAGAIN:
#if defined(EWOULDBLOCK) && EWOULDBLOCK != EAGAIN
    case EWOULDBLOCK:
#endif
    case ENOBUFS:
        return SSN__FAILURE_OFFLINE;
    case EBADF:
    case ENOTCONN:
    case EPIPE:
    case ECANCELED:
    case ENOTSOCK:
        return SSN__FAILURE_DEAD_SOCKET;
    default:
        return SSN__FAILURE_OTHER;
    }
}

/* ------------------------------------------------------------------ link supervision */

static double default_jitter(double max_seconds, void *user) {
    uint8_t b[4];
    uint32_t v;
    (void)user;
    random_bytes(b, sizeof b);
    v = ((uint32_t)b[0] << 24) | ((uint32_t)b[1] << 16) | ((uint32_t)b[2] << 8) | b[3];
    return max_seconds * ((double)v / 4294967296.0);
}

/* A state change, or -1 when the state did not change. */
static int transition(link_supervisor *l, ssn_link_state next) {
    if (next == l->state) return -1;
    l->state = next;
    return (int)next;
}

/* Marks a send about to go; the startup grace counts from the first one. */
static void note_send(ssn_client *c) {
    pthread_mutex_lock(&c->link_lock);
    if (!c->link.has_first_send) {
        c->link.has_first_send = true;
        c->link.first_send_at = clock_now(c);
    }
    pthread_mutex_unlock(&c->link_lock);
}

/* Whether the socket must be rebound now: a platform signal asked for it, or the link is lost (five seconds of
 * silence noticed at an unanswered send) and the backoff allows another attempt. */
static bool rebind_due(ssn_client *c) {
    link_supervisor *l = &c->link;
    bool due;
    pthread_mutex_lock(&c->link_lock);
    if (l->rebind_requested) {
        due = true;
    } else if (l->state != SSN_LINK_LOST) {
        due = false;
    } else {
        due = !l->has_next_rebind || clock_now(c) >= l->next_rebind_at;
    }
    pthread_mutex_unlock(&c->link_lock);
    return due;
}

/* Records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s and so on,
 * plus the jitter. */
static void note_rebind(ssn_client *c) {
    link_supervisor *l = &c->link;
    double jitter = c->jitter(l->options.rebind_jitter, c->hooks_user);
    double wait;
    int i;
    pthread_mutex_lock(&c->link_lock);
    l->rebind_requested = false;
    l->rebinds++;
    wait = l->options.min_rebind_interval;
    for (i = 1; i < l->rebinds && wait < l->options.max_rebind_interval; i++) wait *= 2;
    if (wait > l->options.max_rebind_interval) wait = l->options.max_rebind_interval;
    wait += jitter;
    if (wait < 0) wait = 0;
    l->has_next_rebind = true;
    l->next_rebind_at = clock_now(c) + wait;
    pthread_mutex_unlock(&c->link_lock);
}

/* Records a reply: the link works. */
static int note_reply(ssn_client *c, bool key_revoked) {
    link_supervisor *l = &c->link;
    int changed;
    pthread_mutex_lock(&c->link_lock);
    l->unanswered = 0;
    l->rebinds = 0;
    l->has_next_rebind = false;
    l->rebind_requested = false;
    l->has_last_reply = true;
    l->last_reply_at = clock_now(c);
    changed = transition(l, key_revoked ? SSN_LINK_KEY_REVOKED : SSN_LINK_CONNECTED);
    pthread_mutex_unlock(&c->link_lock);
    return changed;
}

/* Records a send that got no reply (or could not leave). The silence is the time since the last reply or, before
 * any reply, since the first send: at five seconds of it the link is lost; under it the link is degraded. The
 * count of unanswered sends goes on for the app, it no longer decides. */
static int note_unanswered(ssn_client *c) {
    link_supervisor *l = &c->link;
    int changed = -1;
    double now = clock_now(c), silence = 0;
    pthread_mutex_lock(&c->link_lock);
    l->unanswered++;
    if (l->has_last_reply) {
        silence = now - l->last_reply_at;
    } else if (l->has_first_send) {
        silence = now - l->first_send_at;
    }
    if (silence >= l->options.silence_before_rebind) {
        changed = transition(l, SSN_LINK_LOST);
    } else if (l->has_last_reply || l->state != SSN_LINK_CONNECTING) {
        /* Before the first reply the client is still connecting, not degraded. */
        changed = transition(l, SSN_LINK_DEGRADED);
    }
    pthread_mutex_unlock(&c->link_lock);
    return changed;
}

static void link_status(ssn_client *c, ssn_link_status *s) {
    link_supervisor *l = &c->link;
    pthread_mutex_lock(&c->link_lock);
    memset(s, 0, sizeof *s);
    s->state = l->state;
    s->unanswered_sends = l->unanswered;
    s->rebinds = l->rebinds;
    s->has_last_reply = l->has_last_reply;
    if (l->has_last_reply) s->since_last_reply = clock_now(c) - l->last_reply_at;
    pthread_mutex_unlock(&c->link_lock);
}

static void fill_link(ssn_client *c, ssn_send_result *result) {
    result->has_link = true;
    link_status(c, &result->link);
}

/* Tells the observer about a state change (-1: none). Called without link_lock. */
static void changed(ssn_client *c, int state) {
    ssn_link_observer observer;
    if (state < 0) return;
    pthread_mutex_lock(&c->link_lock);
    observer = c->observer;
    pthread_mutex_unlock(&c->link_lock);
    if (observer.state_changed != NULL) observer.state_changed((ssn_link_state)state, observer.user);
}

/* An offline warning, at most one per offline_warning_interval. */
static void warn(ssn_client *c, const char *fmt, ...) {
    link_supervisor *l = &c->link;
    ssn_link_observer observer;
    char message[320];
    double t = clock_now(c);
    va_list ap;
    pthread_mutex_lock(&c->link_lock);
    if (l->has_last_warning && t - l->last_warning_at < l->options.offline_warning_interval) {
        pthread_mutex_unlock(&c->link_lock);
        return;
    }
    l->has_last_warning = true;
    l->last_warning_at = t;
    observer = c->observer;
    pthread_mutex_unlock(&c->link_lock);
    if (observer.warning == NULL) return;
    va_start(ap, fmt);
    vsnprintf(message, sizeof message, fmt, ap);
    va_end(ap);
    observer.warning(message, observer.user);
}

/* The current flow, or a new one when there is none. An open that fails or overruns the rebind limit leaves no
 * flow: the send counts as unanswered and the next attempt follows the backoff. Called under udp_lock. */
static ssn__udp_transport *open_if_needed(ssn_client *c) {
    ssn__udp_transport *fresh;
    char message[160];
    int e;
    if (c->udp != NULL) return c->udp;
    fresh = c->factory(c->udp_host, c->udp_port, c->hooks_user);
    if (fresh == NULL) {
        warn(c, "UDP %s:%u: out of memory", c->udp_host, (unsigned)c->udp_port);
        return NULL;
    }
    message[0] = '\0';
    e = fresh->open(fresh, c->link.options.rebind_timeout, message, sizeof message);
    if (e != 0) {
        fresh->close(fresh); /* a socket that opened after the limit is closed, never leaked */
        warn(c, "UDP %s:%u: %s", c->udp_host, (unsigned)c->udp_port, message[0] ? message : strerror(e));
        return NULL;
    }
    c->udp = fresh;
    return fresh;
}

/* Closes the flow (exactly once) and opens a new one: the host is resolved again, the local port is new. */
static bool replace_transport(ssn_client *c) {
    if (c->udp != NULL) {
        c->udp->close(c->udp);
        c->udp = NULL;
    }
    return open_if_needed(c) != NULL;
}

/* A rebind decided by the supervisor: counted for the backoff, then the flow is replaced. */
static bool rebind(ssn_client *c) {
    note_rebind(c);
    return replace_transport(c);
}

/* The outcome of a send that got no reply: counted, never an error. When this unanswered send is the one that
 * makes the link lost (five seconds of silence) or the backoff has elapsed meanwhile, the socket is rebound right
 * away, so the next position goes out on a fresh one. Releases udp_lock. */
static ssn_result unanswered(ssn_client *c, ssn_send_result *result, bool recover) {
    changed(c, note_unanswered(c));
    if (recover && rebind_due(c)) rebind(c);
    pthread_mutex_unlock(&c->udp_lock);
    result->transport = SSN_TRANSPORT_UDP;
    result->answered = false;
    fill_link(c, result);
    return SSN_OK;
}

void ssn_client_link_status(ssn_client *c, ssn_link_status *status) {
    if (c == NULL || status == NULL) return;
    link_status(c, status);
}

void ssn_client_set_link_observer(ssn_client *c, const ssn_link_observer *observer) {
    if (c == NULL) return;
    pthread_mutex_lock(&c->link_lock);
    if (observer != NULL) {
        c->observer = *observer;
    } else {
        memset(&c->observer, 0, sizeof c->observer);
    }
    pthread_mutex_unlock(&c->link_lock);
}

/* Ignored during the startup grace and before the first send, and when network names the network of the previous
 * signal that carried one (the same network reported again). */
void ssn_client_notify_network_changed_to(ssn_client *c, const char *network) {
    link_supervisor *l;
    double t;
    char id[SSN_NETWORK_ID_SIZE];
    if (c == NULL) return;
    l = &c->link;
    t = clock_now(c);
    if (network != NULL) ssn__copy(id, sizeof id, network, strlen(network)); /* truncated, always the same way */
    pthread_mutex_lock(&c->link_lock);
    if (network != NULL) {
        /* The identity is recorded even during the grace: the same network reported later is a repeat. */
        if (l->has_last_network && strcmp(id, l->last_network) == 0) {
            pthread_mutex_unlock(&c->link_lock);
            return;
        }
        memcpy(l->last_network, id, strlen(id) + 1);
        l->has_last_network = true;
    }
    if (l->has_first_send && t - l->first_send_at >= l->options.startup_grace) {
        l->rebinds = 0;
        l->has_next_rebind = false;
        l->rebind_requested = true;
    }
    pthread_mutex_unlock(&c->link_lock);
}

void ssn_client_notify_network_changed(ssn_client *c) { ssn_client_notify_network_changed_to(c, NULL); }

void ssn__client_use_test_hooks(ssn_client *c, ssn__clock_fn clock, ssn__transport_factory factory,
                                ssn__jitter_fn jitter, void *user) {
    if (clock != NULL) c->clock = clock;
    if (factory != NULL) c->factory = factory;
    if (jitter != NULL) c->jitter = jitter;
    c->hooks_user = user;
}

typedef struct {
    bool have;
    ssn_traffic_item *items;
    size_t count;
} part;

static void free_parts(part *parts) {
    int i;
    for (i = 0; i < PARTS; i++) free(parts[i].items);
}

static ssn_result send_udp(ssn_client *c, const ssn_position *p, ssn_send_result *result, ssn_error *err) {
    uint8_t datagram[SSN_DATAGRAM_SIZE];
    uint8_t reply_buf[65536];
    size_t len = 0, total_items = 0;
    part parts[PARTS];
    unsigned total = 0, received = 0;
    bool have_total = false;
    double deadline;
    ssn_result r;
    int i, e;
    unsigned long ticket;
    ssn__udp_transport *t;
    r = ssn_encode_datagram(&c->keys, p, c->layout, datagram, sizeof datagram, &len);
    if (r != SSN_OK)
        return fail(err, r, r == SSN_ERR_BUFFER ? "the position does not fit one datagram"
                                                : "the position does not fit the UDP layout (altitude, speeds and "
                                                  "accuracies have limits)");
    memset(parts, 0, sizeof parts);
    /* One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
     * aircraft replaces it (the older is skipped), so positions never pile up behind a slow link. */
    ticket = take_ticket(c, p->id);
    pthread_mutex_lock(&c->udp_lock);
    if (!claim_ticket(c, p->id, ticket)) {
        pthread_mutex_unlock(&c->udp_lock);
        last_traffic(c, p->id, result);
        result->transport = SSN_TRANSPORT_UDP;
        result->skipped = true;
        result->answered = false;
        fill_link(c, result);
        return SSN_OK;
    }
    note_send(c);
    /* A rebind the backoff now allows, or one a platform signal asked for, happens before the send. */
    if (rebind_due(c) && !rebind(c)) return unanswered(c, result, true);
    t = open_if_needed(c);
    if (t == NULL) return unanswered(c, result, true);
    t->drain(t); /* late replies to an earlier datagram are not read as replies to this one */
    e = t->send(t, datagram, len);
    if (e != 0) {
        switch (ssn__classify_udp_errno(e)) {
        case SSN__FAILURE_OFFLINE:
            warn(c, "UDP %s:%u: %s", c->udp_host, (unsigned)c->udp_port, strerror(e));
            return unanswered(c, result, true);
        case SSN__FAILURE_DEAD_SOCKET:
            /* The socket itself is gone (the system closed it): a fresh one at once, outside the backoff. This
             * send counts as unanswered; the next one goes out on the new socket. */
            warn(c, "UDP %s:%u: %s", c->udp_host, (unsigned)c->udp_port, strerror(e));
            replace_transport(c);
            return unanswered(c, result, false);
        default:
            pthread_mutex_unlock(&c->udp_lock);
            return fail(err, SSN_ERR_TRANSPORT, "UDP send to %s:%u: %s", c->udp_host, (unsigned)c->udp_port,
                        strerror(e));
        }
    }
    deadline = clock_now(c) + c->udp_reply_timeout;
    while (!have_total || received < total) {
        double remaining = deadline - clock_now(c);
        ssn_reply reply;
        int n;
        if (remaining <= 0) break;
        n = t->receive(t, reply_buf, sizeof reply_buf, remaining);
        if (n <= 0) break; /* nothing within the wait, or an error reported on the socket: no answer */
        if (ssn_decode_reply(reply_buf, (size_t)n, &reply, c->scratch, SCRATCH_ITEMS) != SSN_OK) continue;
        if (reply.kind == SSN_REPLY_REFUSAL) {
            /* A refusal is a reply: the link works. A revoked key is told apart for the app. */
            changed(c, note_reply(c, strcmp(reply.refusal.reason, "key_revoked") == 0));
            pthread_mutex_unlock(&c->udp_lock);
            free_parts(parts);
            return refused(err, SSN_ERR_REFUSED, &reply.refusal);
        }
        if (reply.index >= PARTS) continue;
        if (!parts[reply.index].have) received++;
        free(parts[reply.index].items);
        parts[reply.index].have = true;
        parts[reply.index].items = copy_items(c->scratch, reply.count);
        parts[reply.index].count = parts[reply.index].items ? reply.count : 0;
        total = reply.total;
        have_total = true;
    }
    if (received == 0) {
        free_parts(parts);
        return unanswered(c, result, true);
    }
    changed(c, note_reply(c, false));
    pthread_mutex_unlock(&c->udp_lock);
    result->transport = SSN_TRANSPORT_UDP;
    fill_link(c, result);
    for (i = 0; i < PARTS; i++) total_items += parts[i].count;
    result->answered = true;
    result->accepted = true;
    if (total_items > 0) {
        size_t o = 0;
        result->traffic = (ssn_traffic_item *)malloc(total_items * sizeof(ssn_traffic_item));
        if (result->traffic == NULL) {
            free_parts(parts);
            return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
        }
        for (i = 0; i < PARTS; i++) {
            if (parts[i].count > 0) {
                memcpy(result->traffic + o, parts[i].items, parts[i].count * sizeof(ssn_traffic_item));
                o += parts[i].count;
            }
        }
        result->traffic_count = total_items;
        /* The datagrams carry an advisory among the aircraft, told apart by its type: the app sees one shape. */
        if (!split_advisories(&result->traffic, &result->traffic_count, &result->advisories,
                              &result->advisories_count)) {
            free_parts(parts);
            ssn_send_result_free(result);
            return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
        }
    }
    free_parts(parts);
    return SSN_OK;
}

/* ------------------------------------------------------------------ HTTPS */

typedef struct {
    char *data;
    size_t len;
    size_t cap;
} buffer;

static bool buffer_append(buffer *b, const void *data, size_t n) {
    if (b->len + n + 1 > b->cap) {
        size_t cap = b->cap ? b->cap : 1024;
        char *grown;
        while (cap < b->len + n + 1) cap *= 2;
        grown = (char *)realloc(b->data, cap);
        if (grown == NULL) return false;
        b->data = grown;
        b->cap = cap;
    }
    memcpy(b->data + b->len, data, n);
    b->len += n;
    b->data[b->len] = '\0';
    return true;
}

static void append_number(buffer *b, double x) {
    char tmp[48];
    ssn__writer w;
    ssn__w_init(&w, tmp, sizeof tmp);
    ssn__w_number(&w, x);
    buffer_append(b, tmp, w.len);
}

static void append_param(buffer *q, const char *name, double value) {
    if (q->len > 0) buffer_append(q, "&", 1);
    buffer_append(q, name, strlen(name));
    buffer_append(q, "=", 1);
    append_number(q, value);
}

#if HAVE_CURL

typedef struct {
    bool has_retry_after;
    char retry_after[32];
    char reason_phrase[64];
} seen_headers;

static size_t on_body(char *ptr, size_t size, size_t nmemb, void *userdata) {
    buffer *b = (buffer *)userdata;
    size_t n = size * nmemb;
    return buffer_append(b, ptr, n) ? n : 0;
}

static bool header_is(const char *line, size_t n, const char *name) {
    size_t k = strlen(name), i;
    if (n < k + 1 || line[k] != ':') return false;
    for (i = 0; i < k; i++) {
        char a = line[i], b = name[i];
        if (a >= 'A' && a <= 'Z') a = (char)(a - 'A' + 'a');
        if (a != b) return false;
    }
    return true;
}

static void trimmed_copy(char *dst, size_t cap, const char *s, size_t n) {
    while (n > 0 && (*s == ' ' || *s == '\t')) {
        s++;
        n--;
    }
    while (n > 0 && (s[n - 1] == '\r' || s[n - 1] == '\n' || s[n - 1] == ' ' || s[n - 1] == '\t')) n--;
    ssn__copy(dst, cap, s, n);
}

static size_t on_header(char *ptr, size_t size, size_t nmemb, void *userdata) {
    seen_headers *h = (seen_headers *)userdata;
    size_t n = size * nmemb;
    if (n >= 5 && memcmp(ptr, "HTTP/", 5) == 0) {
        /* A new status line (after a 100 Continue for instance): forget the previous headers. */
        size_t i = 0;
        int spaces = 0;
        memset(h, 0, sizeof *h);
        while (i < n && spaces < 2) {
            if (ptr[i] == ' ') spaces++;
            i++;
        }
        if (spaces == 2) trimmed_copy(h->reason_phrase, sizeof h->reason_phrase, ptr + i, n - i);
    } else if (header_is(ptr, n, "retry-after")) {
        h->has_retry_after = true;
        trimmed_copy(h->retry_after, sizeof h->retry_after, ptr + 12, n - 12);
    }
    return n;
}

static pthread_once_t curl_once = PTHREAD_ONCE_INIT;
static bool curl_gzip = false;

static void curl_init_once(void) {
    curl_version_info_data *info;
    curl_global_init(CURL_GLOBAL_DEFAULT);
    info = curl_version_info(CURLVERSION_NOW);
    curl_gzip = info != NULL && (info->features & CURL_VERSION_LIBZ) != 0;
}

static bool certificate_error(CURLcode rc) {
    return rc == CURLE_PEER_FAILED_VERIFICATION || rc == CURLE_SSL_CACERT_BADFILE || rc == CURLE_SSL_ISSUER_ERROR;
}

static ssn_result certificate_failure(ssn_error *err, const char *what, CURLcode rc) {
    return fail(err, SSN_ERR_TRANSPORT,
                "%s: the certificate of the API could not be verified (%s). Install the system's CA certificates "
                "(the ca-certificates package on Linux) or give a CA bundle with the ca_file option.",
                what, curl_easy_strerror(rc));
}

static ssn_result ensure_curl(ssn_client *c, ssn_error *err) {
    pthread_once(&curl_once, curl_init_once);
    if (c->curl == NULL) c->curl = curl_easy_init();
    if (c->curl == NULL) return fail(err, SSN_ERR_NO_MEMORY, "libcurl could not start");
    return SSN_OK;
}

static void common_options(ssn_client *c, const char *url, buffer *answer, seen_headers *seen) {
    long ms = (long)(c->timeout * 1000.0);
    curl_easy_reset(c->curl);
    curl_easy_setopt(c->curl, CURLOPT_URL, url);
    curl_easy_setopt(c->curl, CURLOPT_USERAGENT, SSN_USER_AGENT);
    curl_easy_setopt(c->curl, CURLOPT_NOSIGNAL, 1L);
    curl_easy_setopt(c->curl, CURLOPT_TIMEOUT_MS, ms > 0 ? ms : 1L);
    curl_easy_setopt(c->curl, CURLOPT_CONNECTTIMEOUT_MS, ms > 0 ? ms : 1L);
    curl_easy_setopt(c->curl, CURLOPT_WRITEFUNCTION, on_body);
    curl_easy_setopt(c->curl, CURLOPT_WRITEDATA, (void *)answer);
    curl_easy_setopt(c->curl, CURLOPT_HEADERFUNCTION, on_header);
    curl_easy_setopt(c->curl, CURLOPT_HEADERDATA, (void *)seen);
    if (curl_gzip) curl_easy_setopt(c->curl, CURLOPT_ACCEPT_ENCODING, "gzip");
    if (c->ca_file) curl_easy_setopt(c->curl, CURLOPT_CAINFO, c->ca_file);
}

static struct curl_slist *add_header(struct curl_slist *list, const char *name, const char *value, bool *ok) {
    char line[512];
    struct curl_slist *next;
    snprintf(line, sizeof line, "%s: %s", name, value);
    next = curl_slist_append(list, line);
    if (next == NULL) *ok = false;
    return next ? next : list;
}

#endif /* HAVE_CURL */

#if !HAVE_CURL
static ssn_result no_https(ssn_error *err) {
    return fail(err, SSN_ERR_UNSUPPORTED,
                "HTTPS is not available: this libssnet was built without libcurl (build it with SSN_WITH_CURL=1). "
                "UDP works.");
}
#endif

/* One signed call, with the retries of the specification. answer receives the body of a 2xx answer. */
static ssn_result request(ssn_client *c, const char *method, const char *path, const char *query, const char *body,
                          size_t body_len, buffer *answer, ssn_error *err) {
#if HAVE_CURL
    const uint8_t *raw = (const uint8_t *)body;
    uint8_t *gz = NULL;
    size_t raw_len = body_len;
    bool gzipped = false;
    buffer url = {NULL, 0, 0};
    char what[96];
    int attempt;
    ssn_result r = SSN_OK;
    snprintf(what, sizeof what, "%s %s", method, path);
    if (body != NULL && body_len > SSN_GZIP_ABOVE_BYTES) {
        size_t gz_len;
        r = ssn__gzip((const uint8_t *)body, body_len, &gz, &gz_len);
        if (r != SSN_OK) return fail(err, r, "gzip of the body failed");
        raw = gz;
        raw_len = gz_len;
        gzipped = true;
    }
    if (!buffer_append(&url, c->base_url, strlen(c->base_url)) || !buffer_append(&url, path, strlen(path)) ||
        (query && query[0] && (!buffer_append(&url, "?", 1) || !buffer_append(&url, query, strlen(query))))) {
        free(gz);
        free(url.data);
        return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
    }
    pthread_mutex_lock(&c->http_lock);
    r = ensure_curl(c, err);
    for (attempt = 0; r == SSN_OK; attempt++) {
        struct timespec now;
        uint8_t rnd[16];
        char date[SSN_DATE_SIZE], nonce[SSN_NONCE_SIZE];
        ssn_signed_headers signed_headers;
        struct curl_slist *headers = NULL;
        seen_headers seen;
        bool ok = true;
        CURLcode rc;
        long status = 0;
        ssn_refusal refusal;
        /* A new date and nonce for every attempt: a nonce is accepted once. */
        clock_gettime(CLOCK_REALTIME, &now);
        ssn_format_date((int64_t)now.tv_sec, (int)(now.tv_nsec / 1000000), date);
        random_bytes(rnd, sizeof rnd);
        ssn_format_uuid4(rnd, nonce);
        if (ssn_sign_http(&c->keys, method, path, query, c->host, date, nonce, raw, raw_len, &signed_headers) !=
            SSN_OK) {
            r = fail(err, SSN_ERR_INVALID, "%s: the request could not be signed (too many query parameters)", what);
            break;
        }
        headers = add_header(headers, "Authorization", signed_headers.authorization, &ok);
        headers = add_header(headers, "X-SS-Date", signed_headers.date, &ok);
        headers = add_header(headers, "X-SS-Nonce", signed_headers.nonce, &ok);
        headers = add_header(headers, "X-SS-Alg", SSN_ALGORITHM, &ok);
        headers = add_header(headers, "Accept", "application/json", &ok);
        headers = add_header(headers, "Host", c->host, &ok);
        if (body != NULL) headers = add_header(headers, "Content-Type", "application/json", &ok);
        if (gzipped) headers = add_header(headers, "Content-Encoding", "gzip", &ok);
        headers = curl_slist_append(headers, "Expect:");
        if (!ok || headers == NULL) {
            curl_slist_free_all(headers);
            r = fail(err, SSN_ERR_NO_MEMORY, "out of memory");
            break;
        }
        answer->len = 0;
        if (answer->data) answer->data[0] = '\0';
        memset(&seen, 0, sizeof seen);
        common_options(c, url.data, answer, &seen);
        curl_easy_setopt(c->curl, CURLOPT_HTTPHEADER, headers);
        if (strcmp(method, "POST") == 0) {
            curl_easy_setopt(c->curl, CURLOPT_POST, 1L);
            curl_easy_setopt(c->curl, CURLOPT_POSTFIELDS, raw ? (const char *)raw : "");
            curl_easy_setopt(c->curl, CURLOPT_POSTFIELDSIZE_LARGE, (curl_off_t)raw_len);
        } else {
            curl_easy_setopt(c->curl, CURLOPT_HTTPGET, 1L);
        }
        rc = curl_easy_perform(c->curl);
        curl_slist_free_all(headers);
        if (rc != CURLE_OK) {
            if (certificate_error(rc)) {
                r = certificate_failure(err, what, rc); /* retrying will not help */
                break;
            }
            if (attempt >= c->max_retries) {
                r = fail(err, SSN_ERR_TRANSPORT, "%s: %s", what, curl_easy_strerror(rc));
                break;
            }
            sleep_seconds(backoff(attempt));
            continue;
        }
        curl_easy_getinfo(c->curl, CURLINFO_RESPONSE_CODE, &status);
        if (status >= 200 && status < 300) break;
        ssn_decode_refusal(answer->data, answer->len, (int)status, &refusal);
        if (refusal.message[0] == '\0') ssn__copy(refusal.message, sizeof refusal.message, seen.reason_phrase,
                                                  strlen(seen.reason_phrase));
        if (status == 429) {
            bool has_wait = false;
            double wait = 0;
            if (seen.has_retry_after) {
                char *end = NULL;
                double v = strtod(seen.retry_after, &end);
                if (end != seen.retry_after && v == v) {
                    has_wait = true;
                    wait = v < 0 ? 0 : (v > 300 ? 300 : v);
                }
            }
            if (attempt >= c->max_retries) {
                r = refused(err, SSN_ERR_RATE_LIMITED, &refusal);
                if (err) {
                    err->has_retry_after = has_wait;
                    err->retry_after = wait;
                }
                break;
            }
            sleep_seconds(has_wait ? wait : backoff(attempt));
            continue;
        }
        if (status == 502 || status == 503 || status == 504) {
            if (attempt >= c->max_retries) {
                r = fail(err, SSN_ERR_TRANSPORT, "%s: %ld %s, still after %d retries", what, status,
                         refusal.message, c->max_retries);
                if (err) {
                    err->has_refusal = true;
                    err->refusal = refusal;
                }
                break;
            }
            sleep_seconds(backoff(attempt));
            continue;
        }
        /* Other refusals are final: retrying the same message would be refused again. */
        r = refused(err, SSN_ERR_REFUSED, &refusal);
        break;
    }
    pthread_mutex_unlock(&c->http_lock);
    free(gz);
    free(url.data);
    return r;
#else
    (void)c;
    (void)method;
    (void)path;
    (void)query;
    (void)body;
    (void)body_len;
    (void)answer;
    return no_https(err);
#endif
}

/* Decodes a traffic answer into two new arrays: the aircraft and the advisories (NULL when there is none). */
static ssn_result traffic_answer(const buffer *answer, ssn_answer *decoded, ssn_traffic_item **items,
                                 ssn_traffic_item **advisories, ssn_error *err) {
    const char *json = answer->data ? answer->data : "";
    size_t n;
    *items = NULL;
    *advisories = NULL;
    if (ssn_decode_answer(json, answer->len, decoded, NULL, 0) != SSN_OK)
        return fail(err, SSN_ERR_DECODE, "the answer of the API is not the expected JSON");
    n = decoded->traffic_total + decoded->advisory_total;
    if (n == 0) return SSN_OK;
    *items = (ssn_traffic_item *)malloc(n * sizeof(ssn_traffic_item));
    if (*items == NULL) return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
    ssn_decode_answer(json, answer->len, decoded, *items, n);
    if (decoded->advisory_count > 0) {
        *advisories = copy_items(*items + decoded->count, decoded->advisory_count);
        if (*advisories == NULL) {
            free(*items);
            *items = NULL;
            return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
        }
    }
    if (decoded->count == 0) {
        free(*items);
        *items = NULL;
    }
    return SSN_OK;
}

/* ------------------------------------------------------------------ public calls */

ssn_result ssn_send_position(ssn_client *c, const ssn_position *position, const ssn_send_options *options,
                             ssn_send_result *result, ssn_error *err) {
    ssn_position p;
    const char *why = NULL;
    ssn_transport transport;
    ssn_result r;
    if (c == NULL || position == NULL || result == NULL) return fail(err, SSN_ERR_INVALID, "missing argument");
    memset(result, 0, sizeof *result);
    p = *position;
    if (p.last_update == 0) p.last_update = (int64_t)time(NULL);
    if (ssn_position_validate(&p, &why) != SSN_OK) return fail(err, SSN_ERR_INVALID, "%s", why);
    transport = options && options->transport != SSN_TRANSPORT_DEFAULT ? options->transport : c->transport;
    if (transport != SSN_TRANSPORT_UDP && transport != SSN_TRANSPORT_HTTPS)
        return fail(err, SSN_ERR_INVALID, "transport: udp or https");
    result->transport = transport;
    if (skip(c, &p, result)) {
        result->skipped = true;
        result->answered = false;
        if (transport == SSN_TRANSPORT_UDP) fill_link(c, result);
        return SSN_OK;
    }
    if (transport == SSN_TRANSPORT_UDP) {
        r = send_udp(c, &p, result, err);
    } else {
        char body[2048];
        size_t body_len = 0;
        buffer query = {NULL, 0, 0}, answer = {NULL, 0, 0};
        ssn_answer decoded;
        if (ssn_position_json(&p, body, sizeof body, &body_len) != SSN_OK)
            return fail(err, SSN_ERR_INVALID, "the position is too large for one message");
        if (options && options->radius > 0) append_param(&query, "radius", (double)options->radius);
        if (options && options->altitude_delta > 0)
            append_param(&query, "altitude_delta", (double)options->altitude_delta);
        r = request(c, "POST", "/v1/positions", query.data, body, body_len, &answer, err);
        if (r == SSN_OK) r = traffic_answer(&answer, &decoded, &result->traffic, &result->advisories, err);
        if (r == SSN_OK) {
            result->traffic_count = decoded.count;
            result->advisories_count = decoded.advisory_count;
            result->answered = true;
            result->accepted = decoded.accepted;
        }
        free(query.data);
        free(answer.data);
    }
    if (r != SSN_OK) {
        ssn_send_result_free(result);
        return r;
    }
    record(c, &p, result);
    return SSN_OK;
}

ssn_result ssn_send_positions(ssn_client *c, const ssn_position *positions, size_t count, ssn_batch_result *result,
                              ssn_error *err) {
    ssn_position *stamped;
    size_t i, start;
    int64_t now = (int64_t)time(NULL);
    ssn_result r = SSN_OK;
    if (c == NULL || result == NULL || (positions == NULL && count > 0))
        return fail(err, SSN_ERR_INVALID, "missing argument");
    memset(result, 0, sizeof *result);
    if (count == 0) return SSN_OK;
    stamped = (ssn_position *)malloc(count * sizeof *stamped);
    if (stamped == NULL) return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
    for (i = 0; i < count; i++) {
        const char *why = NULL;
        stamped[i] = positions[i];
        if (stamped[i].last_update == 0) stamped[i].last_update = now;
        if (ssn_position_validate(&stamped[i], &why) != SSN_OK) {
            free(stamped);
            return fail(err, SSN_ERR_INVALID, "position %lu: %s", (unsigned long)i, why);
        }
    }
    for (start = 0; start < count && r == SSN_OK; start += SSN_BATCH_MAX) {
        size_t n = count - start < SSN_BATCH_MAX ? count - start : SSN_BATCH_MAX;
        size_t cap = n * 512 + 16, len = 0, accepted = 0, total = 0;
        char *body = NULL;
        buffer answer = {NULL, 0, 0};
        for (;;) {
            char *grown = (char *)realloc(body, cap);
            if (grown == NULL) {
                r = fail(err, SSN_ERR_NO_MEMORY, "out of memory");
                break;
            }
            body = grown;
            r = ssn_positions_json(stamped + start, n, body, cap, &len);
            if (r != SSN_ERR_BUFFER) break;
            cap *= 2;
        }
        if (r != SSN_OK) {
            if (r != SSN_ERR_NO_MEMORY) r = fail(err, r, "the batch could not be written");
            free(body);
            break;
        }
        r = request(c, "POST", "/v1/positions", NULL, body, len, &answer, err);
        free(body);
        if (r == SSN_OK) {
            const char *json = answer.data ? answer.data : "";
            if (ssn_decode_batch_answer(json, answer.len, &accepted, NULL, 0, NULL, &total) != SSN_OK) {
                r = fail(err, SSN_ERR_DECODE, "the answer of the API is not the expected JSON");
            } else {
                result->accepted_count += accepted;
                if (total > 0) {
                    ssn_batch_refusal *grown = (ssn_batch_refusal *)realloc(
                        result->refused, (result->refused_count + total) * sizeof(ssn_batch_refusal));
                    if (grown == NULL) {
                        r = fail(err, SSN_ERR_NO_MEMORY, "out of memory");
                    } else {
                        size_t k, got = 0;
                        result->refused = grown;
                        ssn_decode_batch_answer(json, answer.len, &accepted, grown + result->refused_count, total,
                                                &got, &total);
                        for (k = 0; k < got; k++) grown[result->refused_count + k].index += start;
                        result->refused_count += got;
                    }
                }
            }
        }
        free(answer.data);
    }
    free(stamped);
    if (r != SSN_OK) ssn_batch_result_free(result);
    return r;
}

static ssn_result traffic_query(ssn_client *c, buffer *query, ssn_traffic_result *result, ssn_error *err) {
    buffer answer = {NULL, 0, 0};
    ssn_answer decoded;
    ssn_result r = request(c, "GET", "/v1/traffic", query->data, NULL, 0, &answer, err);
    if (r == SSN_OK) r = traffic_answer(&answer, &decoded, &result->traffic, &result->advisories, err);
    if (r == SSN_OK) {
        result->traffic_count = decoded.count;
        result->advisories_count = decoded.advisory_count;
        result->limits = decoded.limits;
    }
    free(answer.data);
    free(query->data);
    return r;
}

static void altitude_params(buffer *q, const ssn_traffic_options *o) {
    if (o && o->has_altitude_min) append_param(q, "altitude_min", (double)o->altitude_min);
    if (o && o->has_altitude_max) append_param(q, "altitude_max", (double)o->altitude_max);
}

/* Appends &id=<ids>, the aircraft the app publishes itself, once each id is checked: 50 at most, each 1 to 20
 * printable ASCII characters without spaces. Commas go as they are, like in bbox. */
static ssn_result ids_param(buffer *q, const ssn_traffic_options *o, ssn_error *err) {
    const char *s, *start;
    size_t count = 0;
    if (o == NULL || o->ids == NULL || o->ids[0] == '\0') return SSN_OK;
    start = o->ids;
    for (s = o->ids;; s++) {
        if (*s == ',' || *s == '\0') {
            size_t n = (size_t)(s - start);
            if (++count > SSN_MAX_TRAFFIC_IDS)
                return fail(err, SSN_ERR_INVALID, "ids: at most %d ids in one traffic query", SSN_MAX_TRAFFIC_IDS);
            if (n == 0 || n > SSN_ID_MAX)
                return fail(err, SSN_ERR_INVALID, "ids: each id is 1 to 20 printable ASCII characters without spaces");
            if (*s == '\0') break;
            start = s + 1;
        } else if ((unsigned char)*s <= 0x20 || (unsigned char)*s >= 0x7F) {
            return fail(err, SSN_ERR_INVALID, "ids: each id is 1 to 20 printable ASCII characters without spaces");
        }
    }
    buffer_append(q, "&id=", 4);
    buffer_append(q, o->ids, strlen(o->ids));
    return SSN_OK;
}

ssn_result ssn_get_traffic(ssn_client *c, double latitude, double longitude, const ssn_traffic_options *options,
                           ssn_traffic_result *result, ssn_error *err) {
    buffer q = {NULL, 0, 0};
    ssn_result r;
    if (c == NULL || result == NULL) return fail(err, SSN_ERR_INVALID, "missing argument");
    memset(result, 0, sizeof *result);
    append_param(&q, "lat", latitude);
    append_param(&q, "lng", longitude);
    if (options && options->radius > 0) append_param(&q, "radius", (double)options->radius);
    altitude_params(&q, options);
    if ((r = ids_param(&q, options, err)) != SSN_OK) {
        free(q.data);
        return r;
    }
    if (q.data == NULL) return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
    return traffic_query(c, &q, result, err);
}

ssn_result ssn_get_traffic_in_box(ssn_client *c, double min_latitude, double min_longitude, double max_latitude,
                                  double max_longitude, const ssn_traffic_options *options,
                                  ssn_traffic_result *result, ssn_error *err) {
    buffer q = {NULL, 0, 0};
    ssn_result r;
    if (c == NULL || result == NULL) return fail(err, SSN_ERR_INVALID, "missing argument");
    memset(result, 0, sizeof *result);
    /* bbox is west, south, east, north. */
    buffer_append(&q, "bbox=", 5);
    append_number(&q, min_longitude);
    buffer_append(&q, ",", 1);
    append_number(&q, min_latitude);
    buffer_append(&q, ",", 1);
    append_number(&q, max_longitude);
    buffer_append(&q, ",", 1);
    append_number(&q, max_latitude);
    altitude_params(&q, options);
    if ((r = ids_param(&q, options, err)) != SSN_OK) {
        free(q.data);
        return r;
    }
    if (q.data == NULL) return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
    return traffic_query(c, &q, result, err);
}

ssn_result ssn_health(ssn_client *c, ssn_health_result *result, ssn_error *err) {
    if (c == NULL || result == NULL) return fail(err, SSN_ERR_INVALID, "missing argument");
    memset(result, 0, sizeof *result);
#if HAVE_CURL
    {
        buffer url = {NULL, 0, 0}, answer = {NULL, 0, 0};
        seen_headers seen;
        CURLcode rc;
        long status = 0;
        ssn_result r = SSN_OK;
        const char *what = "GET /v1/network/health";
        if (!buffer_append(&url, c->base_url, strlen(c->base_url)) ||
            !buffer_append(&url, "/v1/network/health", 18))
            return fail(err, SSN_ERR_NO_MEMORY, "out of memory");
        pthread_mutex_lock(&c->http_lock);
        r = ensure_curl(c, err);
        if (r == SSN_OK) {
            struct curl_slist *headers = curl_slist_append(NULL, "Accept: application/json");
            memset(&seen, 0, sizeof seen);
            common_options(c, url.data, &answer, &seen);
            curl_easy_setopt(c->curl, CURLOPT_HTTPGET, 1L);
            if (headers) curl_easy_setopt(c->curl, CURLOPT_HTTPHEADER, headers);
            rc = curl_easy_perform(c->curl);
            curl_slist_free_all(headers);
            if (rc != CURLE_OK) {
                r = certificate_error(rc) ? certificate_failure(err, what, rc)
                                          : fail(err, SSN_ERR_TRANSPORT, "%s: %s", what, curl_easy_strerror(rc));
            } else {
                curl_easy_getinfo(c->curl, CURLINFO_RESPONSE_CODE, &status);
                if (status < 200 || status >= 300)
                    r = fail(err, SSN_ERR_TRANSPORT, "%s: %ld %s", what, status, seen.reason_phrase);
            }
        }
        pthread_mutex_unlock(&c->http_lock);
        if (r == SSN_OK) {
            ssn__json j;
            bool first = true;
            char key[24];
            const char *json = answer.data ? answer.data : "";
            ssn__copy(result->raw, sizeof result->raw, json, answer.len);
            ssn__json_init(&j, json, answer.len);
            if (ssn__json_expect(&j, '{')) {
                while (ssn__json_more(&j, '}', &first)) {
                    bool has;
                    double v;
                    if (!ssn__json_string(&j, key, sizeof key) || !ssn__json_expect(&j, ':')) break;
                    if (strcmp(key, "ok") == 0 && (ssn__json_peek(&j) == 't' || ssn__json_peek(&j) == 'f')) {
                        ssn__json_bool(&j, &result->ok);
                    } else if (strcmp(key, "api") == 0 && ssn__json_peek(&j) == '"') {
                        ssn__json_string(&j, result->api, sizeof result->api);
                    } else if (strcmp(key, "backend") == 0 && ssn__json_peek(&j) == '"') {
                        ssn__json_string(&j, result->backend, sizeof result->backend);
                    } else if (strcmp(key, "udp_port") == 0 && ssn__json_peek(&j) != '"') {
                        if (ssn__json_opt_number(&j, &has, &v) && has) result->udp_port = (long)v;
                    } else {
                        ssn__json_skip(&j);
                    }
                }
            }
            if (j.error) r = fail(err, SSN_ERR_DECODE, "%s: the answer is not the expected JSON", what);
        }
        free(url.data);
        free(answer.data);
        return r;
    }
#else
    return no_https(err);
#endif
}
