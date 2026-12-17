/* Internal helpers shared by the core and the POSIX client. Not part of the public API. */
#ifndef SSN_INTERNAL_H
#define SSN_INTERNAL_H

#include "safesky_network.h"

/* ------------------------------------------------------------------ a writer into a caller buffer */

typedef struct {
    char *buf;
    size_t cap;
    size_t len;
    bool overflow;
} ssn__writer;

void ssn__w_init(ssn__writer *w, char *buf, size_t cap);
void ssn__w_bytes(ssn__writer *w, const void *data, size_t len);
void ssn__w_char(ssn__writer *w, char c);
void ssn__w_str(ssn__writer *w, const char *s);
void ssn__w_int(ssn__writer *w, int64_t value);
/* A number as the text layout writes it: integral values without a decimal part, others with the fewest
 * decimals that read back as the same double. */
void ssn__w_number(ssn__writer *w, double value);
/* A JSON string in ASCII, escaped as Python's json.dumps(ensure_ascii=True) does. */
void ssn__w_json_string(ssn__writer *w, const char *s);
/* Writes the NUL when there is room; SSN_ERR_BUFFER when anything did not fit. */
ssn_result ssn__w_finish(ssn__writer *w, size_t *out_len);

/* Rounds half up, as Java's Math.round does: floor(x + 0.5). */
int64_t ssn__round(double x);

/* Copies a string into a fixed buffer, truncated on a UTF-8 boundary. */
void ssn__copy(char *dst, size_t cap, const char *src, size_t len);

/* ------------------------------------------------------------------ the UDP transport of the POSIX client
 *
 * One UDP flow to the API, behind a table of functions so that the link scenarios of sdk/README.md run against a
 * fake transport and a fake clock. The core never uses it. */

typedef struct ssn__udp_transport ssn__udp_transport;
struct ssn__udp_transport {
    /* Resolves the host and binds a socket on a new local port, within timeout seconds. Returns 0, or an errno
     * (ETIMEDOUT when the limit was overrun) and writes what went wrong into message. */
    int (*open)(ssn__udp_transport *t, double timeout, char *message, size_t cap);
    /* Sends one datagram. Returns 0, or an errno. */
    int (*send)(ssn__udp_transport *t, const uint8_t *data, size_t len);
    /* Waits up to timeout seconds for one datagram. Returns its length, 0 when none came, -1 on an error. */
    int (*receive)(ssn__udp_transport *t, uint8_t *buf, size_t cap, double timeout);
    /* Drops late replies to an earlier datagram. */
    void (*drain)(ssn__udp_transport *t);
    /* Closes the socket and frees the transport. */
    void (*close)(ssn__udp_transport *t);
};

typedef ssn__udp_transport *(*ssn__transport_factory)(const char *host, uint16_t port, void *user);
typedef double (*ssn__clock_fn)(void *user);
typedef double (*ssn__jitter_fn)(double max_seconds, void *user);

/* The three classes of a UDP failure (specification 4.8): offline (quiet, counted), dead socket (replaced at
 * once), other (returned to the caller). */
enum { SSN__FAILURE_OFFLINE = 0, SSN__FAILURE_DEAD_SOCKET = 1, SSN__FAILURE_OTHER = 2 };
int ssn__classify_udp_errno(int error);

/* Injects the clock, the transport and the jitter for the shared link scenarios. Tests only. */
void ssn__client_use_test_hooks(ssn_client *client, ssn__clock_fn clock, ssn__transport_factory factory,
                                ssn__jitter_fn jitter, void *user);

/* ------------------------------------------------------------------ a JSON reader, no heap */

typedef struct {
    const char *p;
    const char *end;
    bool error;
    int depth;
} ssn__json;

void ssn__json_init(ssn__json *j, const char *text, size_t len);
/* The next significant character, or 0 at the end. */
char ssn__json_peek(ssn__json *j);
bool ssn__json_expect(ssn__json *j, char c);
/* Iterates the elements of an array or the members of an object opened with ssn__json_expect('[' or '{').
 * Returns false at the closing character (consumed) or on an error. */
bool ssn__json_more(ssn__json *j, char close, bool *first);
/* Consumes null when it is next. */
bool ssn__json_null(ssn__json *j);
bool ssn__json_string(ssn__json *j, char *out, size_t cap);
bool ssn__json_number(ssn__json *j, double *out);
bool ssn__json_bool(ssn__json *j, bool *out);
bool ssn__json_skip(ssn__json *j);
/* A number from its text, as JSON writes it. */
bool ssn__parse_number(const char *s, size_t len, double *out);

/* An optional number or null. */
bool ssn__json_opt_number(ssn__json *j, bool *has, double *out);
/* An optional string or null. */
bool ssn__json_opt_string(ssn__json *j, bool *has, char *out, size_t cap);

/* ------------------------------------------------------------------ gzip (POSIX client) */

/* Compresses data into a gzip member (deflate with fixed Huffman codes). Allocates *out with malloc. */
ssn_result ssn__gzip(const uint8_t *data, size_t len, uint8_t **out, size_t *out_len);

#endif
