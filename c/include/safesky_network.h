/*
 * libssnet: client for the SafeSky Network API (API specification 4.7).
 *
 * Two layers in one header.
 *
 * 1. The portable core (SSN core): no operating system call and no heap allocation, usable on a
 *    microcontroller. SHA-256, HMAC-SHA256, HKDF, the key identifier, base64 and base64url, the text and
 *    binary datagrams written into a buffer you supply, the decoding of UDP replies and HTTPS answers into
 *    structures you supply, the HTTPS canonical request and the four signed headers for a device that
 *    uses its own HTTP stack, and the cadence rule. Sources: ssn_sha256.c, ssn_core.c, ssn_codec.c,
 *    ssn_json.c.
 *
 * 2. The POSIX client (ssn_client.c, Linux and macOS): UDP send_position with reply reassembly, timeouts
 *    and link supervision in flight (specification 4.8), and the HTTPS calls through libcurl when built with
 *    SSN_WITH_CURL=1, with retries and backoff. Without libcurl the client offers UDP only and its HTTPS calls
 *    return SSN_ERR_UNSUPPORTED.
 *
 * Every public symbol starts with ssn_ (or SSN_ for macros and constants).
 */
#ifndef SAFESKY_NETWORK_H
#define SAFESKY_NETWORK_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define SSN_VERSION "0.3.1"
#define SSN_USER_AGENT "safesky-network-c/" SSN_VERSION
#define SSN_ALGORITHM "SS-HMAC-SHA256-V1"

/* ------------------------------------------------------------------ sizes */

#define SSN_ID_MAX 20               /* characters of a position id */
#define SSN_RF_IDS_MAX 3            /* rf_ids of one position */
#define SSN_KID_BYTES 16            /* the raw key identifier */
#define SSN_KID_SIZE 23             /* the kid in base64url (22 characters) and the NUL */
#define SSN_KEY_BYTES 32            /* a derived signing key */
#define SSN_UDP_SIGNATURE_BYTES 16  /* the truncated HMAC of a datagram */
#define SSN_DATAGRAM_SIZE 512       /* reserve this for one position datagram, either layout */
#define SSN_REPLY_SIZE 4096         /* reserve this for one reply datagram (the API never sends more) */
#define SSN_REPLY_ITEMS_MAX 20      /* aircraft in one reply datagram: 20 binary, 10 text */
#define SSN_UDP_TRAFFIC_MAX 50      /* aircraft in a whole UDP reply, every part together */
#define SSN_DATE_SIZE 25            /* 2026-11-15T12:00:00.000Z and the NUL */
#define SSN_NONCE_SIZE 37           /* a UUID and the NUL */
#define SSN_AUTHORIZATION_SIZE 160  /* the Authorization header value and the NUL */
#define SSN_QUERY_PARTS_MAX 32      /* query parameters the canonical request can sort */
#define SSN_BATCH_MAX 500           /* positions in one HTTPS batch */
#define SSN_MAX_TRAFFIC_IDS 50      /* ids one traffic query may leave out (GET /v1/traffic, id) */
#define SSN_GZIP_ABOVE_BYTES 1024   /* HTTPS bodies larger than this are gzipped by the client */

#define SSN_TEXT_ID_SIZE 32         /* id of a traffic item, truncated beyond 31 bytes */
#define SSN_TEXT_CALL_SIGN_SIZE 32  /* call sign of a traffic item */
#define SSN_TEXT_TRANSPONDER_SIZE 24
#define SSN_TEXT_REMARKS_SIZE 64    /* remarks of an advisory, truncated beyond 63 bytes */
#define SSN_NETWORK_ID_SIZE 64      /* identity of a reported network, truncated beyond 63 bytes */
#define SSN_REASON_SIZE 48
#define SSN_FIELD_SIZE 48
#define SSN_MESSAGE_SIZE 320

/* ------------------------------------------------------------------ results */

typedef enum {
    SSN_OK = 0,
    SSN_ERR_INVALID = 1,       /* an argument or a position the library refuses before sending */
    SSN_ERR_BUFFER = 2,        /* the buffer you supplied is too small */
    SSN_ERR_DECODE = 3,        /* not a reply or an answer of the SafeSky Network API */
    SSN_ERR_REFUSED = 4,       /* the API refused the message: see the refusal */
    SSN_ERR_RATE_LIMITED = 5,  /* a kind of refusal: still 429 after waiting as asked */
    SSN_ERR_TRANSPORT = 6,     /* the API could not be reached, after the retries */
    SSN_ERR_NO_MEMORY = 7,     /* the POSIX client could not allocate */
    SSN_ERR_UNSUPPORTED = 8    /* HTTPS in a client built without libcurl */
} ssn_result;

/* The name of a result, for example "SSN_ERR_REFUSED". */
const char *ssn_result_name(ssn_result result);

/* True for SSN_ERR_REFUSED and SSN_ERR_RATE_LIMITED (rate limited is a kind of refusal). */
bool ssn_is_refused(ssn_result result);

/* ------------------------------------------------------------------ messages */

/* The frozen type codes of the UDP layouts (specification 5.2). A code never changes meaning. */
typedef enum {
    SSN_TYPE_UNKNOWN = 0,
    SSN_TYPE_GLIDER = 1,
    SSN_TYPE_PARA_GLIDER = 2,
    SSN_TYPE_HAND_GLIDER = 3,
    SSN_TYPE_HELICOPTER = 4,
    SSN_TYPE_UAV = 5,                 /* a drone sends its position with it like any other aircraft */
    SSN_TYPE_PARACHUTE = 6,
    SSN_TYPE_MOTORPLANE = 7,
    SSN_TYPE_JET = 8,
    SSN_TYPE_AIRSHIP = 9,
    SSN_TYPE_BALLOON = 10,
    SSN_TYPE_GYROCOPTER = 11,
    SSN_TYPE_FLEX_WING_TRIKES = 12,
    SSN_TYPE_PARA_MOTOR = 13,
    SSN_TYPE_THREE_AXES_LIGHT_PLANE = 14,
    SSN_TYPE_PAV = 15,
    SSN_TYPE_MILITARY = 16,           /* received only */
    SSN_TYPE_STATIC_OBJECT = 17,      /* received only */
    SSN_TYPE_SLACKLINE = 18           /* received only */
} ssn_aircraft_type;

#define SSN_TYPE_COUNT 19

/* "MOTORPLANE" for 7; "UNKNOWN" for a code outside the table. */
const char *ssn_type_name(int code);
/* The code of a type name, or -1 when the name is not a type. */
int ssn_type_code(const char *name);
/* True for the 16 types a client may send (every type but MILITARY, STATIC_OBJECT, SLACKLINE). */
bool ssn_type_is_sendable(int code);

typedef enum { SSN_AIRBORNE = 0, SSN_GROUNDED = 1 } ssn_aircraft_status;

/*
 * One position of one aircraft. Start from ssn_position_init (or a zeroed structure).
 *
 * Units: degrees for latitude, longitude and course (true), metres above mean sea level for altitude,
 * metres per second for ground_speed and vertical_rate, metres for the accuracies. last_update is the time
 * of the fix in seconds since the epoch (UTC); 0 means "now" for the POSIX client, while the core refuses
 * 0 because it has no clock. id is your own stable identifier, at most 20 characters, never personal data.
 * Strings are borrowed, never copied: they must stay valid during the call.
 */
typedef struct {
    const char *id;
    double latitude;
    double longitude;
    double altitude;
    double ground_speed;
    double course;
    ssn_aircraft_type aircraft_type;
    ssn_aircraft_status status;
    int64_t last_update;
    bool has_vertical_rate;
    double vertical_rate;
    const char *call_sign;                  /* NULL: none */
    const char *rf_ids[SSN_RF_IDS_MAX];     /* ICAO address, FLARM ID, Remote ID */
    size_t rf_id_count;
    bool has_accuracy;
    double accuracy;
    bool has_altitude_accuracy;
    double altitude_accuracy;
} ssn_position;

void ssn_position_init(ssn_position *position);

/* Checks what the library can check before sending (the API checks everything again). Returns SSN_OK or
 * SSN_ERR_INVALID; *why (when not NULL) then points to a static explanation. */
ssn_result ssn_position_validate(const ssn_position *position, const char **why);

/* One aircraft around you, or one advisory: an activity announced in an area (most often a drone operation,
 * specification 4.9) rather than an aircraft in flight. id is the identifier the Network shows, never the
 * sender's own id. distance is in metres from the point you asked about (absent for an area query).
 *
 * An advisory has is_advisory true (transponder_type ADVISORY, whatever the case), its position at the centre of
 * the area, its altitude the maximum altitude of the activity, and call_sign the name the operator gave it. Over
 * HTTPS it also carries its area: has_advisory_radius with advisory_radius in metres (a circle of this radius
 * always holds the whole area) and advisory_remarks, the operator's free text (empty when none). The GeoJSON
 * outline (area) is not decoded by this library. Over UDP it carries the radius only, when the reply carries it
 * (has_advisory_radius, advisory_radius); advisory_remarks stays empty. */
typedef struct {
    char id[SSN_TEXT_ID_SIZE];
    double latitude;
    double longitude;
    bool has_altitude;
    double altitude;
    int64_t last_update;
    bool has_ground_speed;
    double ground_speed;
    bool has_course;
    double course;
    ssn_aircraft_type aircraft_type;   /* an unknown code or name gives SSN_TYPE_UNKNOWN */
    ssn_aircraft_status status;
    bool has_vertical_rate;
    double vertical_rate;
    bool has_call_sign;
    char call_sign[SSN_TEXT_CALL_SIGN_SIZE];
    bool has_transponder_type;
    char transponder_type[SSN_TEXT_TRANSPONDER_SIZE];
    bool has_distance;
    uint32_t distance;
    bool is_advisory;
    bool has_advisory_radius;
    long advisory_radius;
    char advisory_remarks[SSN_TEXT_REMARKS_SIZE];
} ssn_traffic_item;

/* Why the API refused a message: reason is a stable key (specification 4.6), field names the offending field
 * when there is one, message explains it in plain words. */
typedef struct {
    int status;                          /* HTTP status; 400 for a text UDP refusal; 0 in a batch refusal */
    char reason[SSN_REASON_SIZE];
    bool has_field;
    char field[SSN_FIELD_SIZE];
    char message[SSN_MESSAGE_SIZE];
} ssn_refusal;

/* ------------------------------------------------------------------ core: hashing and encoding */

typedef struct {
    uint32_t state[8];
    uint64_t length;
    uint8_t block[64];
    size_t used;
} ssn_sha256_ctx;

void ssn_sha256_init(ssn_sha256_ctx *ctx);
void ssn_sha256_update(ssn_sha256_ctx *ctx, const void *data, size_t len);
void ssn_sha256_final(ssn_sha256_ctx *ctx, uint8_t out[32]);
void ssn_sha256(const void *data, size_t len, uint8_t out[32]);

typedef struct {
    ssn_sha256_ctx inner;
    ssn_sha256_ctx outer;
} ssn_hmac_ctx;

void ssn_hmac_sha256_init(ssn_hmac_ctx *ctx, const void *key, size_t key_len);
void ssn_hmac_sha256_update(ssn_hmac_ctx *ctx, const void *data, size_t len);
void ssn_hmac_sha256_final(ssn_hmac_ctx *ctx, uint8_t out[32]);
void ssn_hmac_sha256(const void *key, size_t key_len, const void *data, size_t len, uint8_t out[32]);

/* HKDF (RFC 5869) with SHA-256. out_len at most 8160. */
ssn_result ssn_hkdf_sha256(const void *ikm, size_t ikm_len, const void *salt, size_t salt_len, const void *info,
                           size_t info_len, uint8_t *out, size_t out_len);

/* Base64 with padding and base64url without padding. Both write a NUL; *out_len (may be NULL) gets the
 * length without it. SSN_ERR_BUFFER when out is too small (it needs 4 * ceil(len / 3) + 1 bytes). */
ssn_result ssn_base64(const void *data, size_t len, char *out, size_t cap, size_t *out_len);
ssn_result ssn_base64url(const void *data, size_t len, char *out, size_t cap, size_t *out_len);

/* Lowercase hexadecimal, with a NUL (cap at least 2 * len + 1). */
ssn_result ssn_hex(const void *data, size_t len, char *out, size_t cap);

/* ------------------------------------------------------------------ core: keys and signing */

typedef enum { SSN_LAYOUT_BINARY = 0, SSN_LAYOUT_TEXT = 1 } ssn_udp_layout;

/* Everything derived from one API key. The key itself never travels. */
typedef struct {
    char kid[SSN_KID_SIZE];             /* base64url of kid_bytes */
    uint8_t kid_bytes[SSN_KID_BYTES];   /* first 16 bytes of SHA-256("kid:" + key) */
    uint8_t http_key[SSN_KEY_BYTES];    /* HKDF-SHA256, salt safesky-hmac-salt-v1, info auth-v1 */
    uint8_t udp_key[SSN_KEY_BYTES];     /* HKDF-SHA256, salt safesky-hmac-salt-v1, info udp-v1 */
    bool sandbox;                       /* the key starts with ssn_test_ */
} ssn_keys;

/* Derives the kid and both signing keys. SSN_ERR_INVALID unless the key starts with ssn_test_ or ssn_live_. */
ssn_result ssn_keys_derive(const char *api_key, ssn_keys *keys);

/* The UDP signature: HMAC-SHA256 of the payload bytes with the UDP key, first 16 bytes. */
void ssn_sign_udp(const ssn_keys *keys, const uint8_t *payload, size_t len, uint8_t out[SSN_UDP_SIGNATURE_BYTES]);

/* The query parameters sorted as raw strings, joined by '&'. */
ssn_result ssn_canonical_query(const char *query, char *out, size_t cap, size_t *out_len);

/* The canonical request of SS-HMAC: method, path, sorted query, host:<host>, x-ss-date:<date>,
 * x-ss-nonce:<nonce>, an empty line and the hexadecimal SHA-256 of the body bytes as sent (after gzip),
 * joined by line feeds. Written with a NUL. */
ssn_result ssn_canonical_request(const char *method, const char *path, const char *query, const char *host,
                                 const char *date, const char *nonce, const uint8_t *body, size_t body_len,
                                 char *out, size_t cap, size_t *out_len);

/* The four signed headers of an HTTPS request, for a device that uses its own HTTP stack. Send
 *   Authorization: <authorization>
 *   X-SS-Date: <date>
 *   X-SS-Nonce: <nonce>
 *   X-SS-Alg: SS-HMAC-SHA256-V1
 * and a Host header equal to the host you signed. */
typedef struct {
    char authorization[SSN_AUTHORIZATION_SIZE];
    char date[SSN_DATE_SIZE];
    char nonce[SSN_NONCE_SIZE];
} ssn_signed_headers;

/* Signs one request without building the canonical request in memory. query may be NULL or empty. date
 * comes from ssn_format_date, nonce from ssn_format_uuid4: a new nonce for every attempt. */
ssn_result ssn_sign_http(const ssn_keys *keys, const char *method, const char *path, const char *query,
                         const char *host, const char *date, const char *nonce, const uint8_t *body,
                         size_t body_len, ssn_signed_headers *out);

/* The X-SS-Date format: ISO 8601 UTC with milliseconds, 2026-11-15T12:00:00.000Z, from UTC seconds. */
ssn_result ssn_format_date(int64_t unix_seconds, int milliseconds, char out[SSN_DATE_SIZE]);

/* A UUID version 4 from 16 random bytes you supply (the core has no source of randomness). */
void ssn_format_uuid4(const uint8_t random[16], char out[SSN_NONCE_SIZE]);

/* ------------------------------------------------------------------ core: positions */

/* The text payload (the positional JSON array) and the binary payload, without header or signature. */
ssn_result ssn_text_payload(const ssn_position *position, char *out, size_t cap, size_t *out_len);
ssn_result ssn_binary_payload(const ssn_position *position, uint8_t *out, size_t cap, size_t *out_len);

/* A whole signed datagram: "SSN1 <kid> <signature>\n<payload>" or "SSN2" | kid | signature | payload.
 * Validates the position first. Reserve SSN_DATAGRAM_SIZE bytes. last_update must be set. */
ssn_result ssn_encode_datagram(const ssn_keys *keys, const ssn_position *position, ssn_udp_layout layout,
                               uint8_t *out, size_t cap, size_t *out_len);

/* The HTTPS body of one position (a JSON object) and of a batch (a JSON array). Validates first. */
ssn_result ssn_position_json(const ssn_position *position, char *out, size_t cap, size_t *out_len);
ssn_result ssn_positions_json(const ssn_position *positions, size_t count, char *out, size_t cap,
                              size_t *out_len);

/* ------------------------------------------------------------------ core: replies and answers */

typedef enum { SSN_REPLY_TRAFFIC = 1, SSN_REPLY_REFUSAL = 2 } ssn_reply_kind;

/* One reply datagram: part index of total with its aircraft, or a refusal. */
typedef struct {
    ssn_reply_kind kind;
    unsigned index;
    unsigned total;
    size_t count;      /* aircraft written into your array */
    size_t declared;   /* aircraft the datagram carries (more than count when your array was too small) */
    ssn_refusal refusal;
} ssn_reply;

/* Decodes a reply datagram of either layout. Aircraft go into items (up to capacity, nearest first).
 * SSN_ERR_DECODE when the datagram is not a reply. */
ssn_result ssn_decode_reply(const uint8_t *data, size_t len, ssn_reply *reply, ssn_traffic_item *items,
                            size_t capacity);

/* The limits the API applied to a traffic query (absent ones have has_ false). */
typedef struct {
    bool has_radius;
    double radius;
    bool has_max_radius;
    double max_radius;
    bool has_max_box_degrees;        /* no longer sent since 10 December 2026: a box has any size */
    double max_box_degrees;
    bool has_max_aircraft;
    double max_aircraft;
} ssn_limits;

/* An HTTPS answer to POST /v1/positions (one position) or GET /v1/traffic: the aircraft, then the advisories.
 *
 * The API returns the advisories in their own array beside the traffic; an older server puts them among the
 * aircraft, told apart by their type. Either way the decoder gives one shape: the aircraft first in your array
 * (items[0] to items[count - 1]), the advisories after them (items[count] to items[count + advisory_count - 1]),
 * each group nearest first. Call with capacity 0 to size your array: traffic_total + advisory_total items. An
 * array that is too small keeps the aircraft first, then as many advisories as fit. */
typedef struct {
    bool accepted;
    size_t traffic_total;   /* aircraft in the answer */
    size_t count;           /* aircraft written into your array, first */
    size_t advisory_total;  /* advisories in the answer */
    size_t advisory_count;  /* advisories written into your array, after the aircraft */
    ssn_limits limits;
} ssn_answer;

ssn_result ssn_decode_answer(const char *json, size_t len, ssn_answer *answer, ssn_traffic_item *items,
                             size_t capacity);

/* One refused position of a batch, with its index in the list you sent. */
typedef struct {
    size_t index;
    char id[SSN_TEXT_ID_SIZE];
    ssn_refusal refusal;
} ssn_batch_refusal;

/* An HTTPS answer to a batch. refused_total counts the refusals; up to capacity go into refused. */
ssn_result ssn_decode_batch_answer(const char *json, size_t len, size_t *accepted_count,
                                   ssn_batch_refusal *refused, size_t capacity, size_t *count,
                                   size_t *refused_total);

/* The refusal in the JSON body of a 4xx answer. Without a reason in the body, reason is "http_<status>". */
ssn_result ssn_decode_refusal(const char *json, size_t len, int http_status, ssn_refusal *refusal);

/* ------------------------------------------------------------------ core: cadence */

/* The cadence rule (specification 4.7): a position of an aircraft may be sent when none was sent before, or
 * when the last one went out at least min_interval seconds ago (monotonic clock) and its last_update is
 * greater than the last one sent. Otherwise the API would drop it. */
bool ssn_cadence_allows(bool sent_before, double last_sent_at, int64_t last_sent_update, double now,
                        int64_t last_update, double min_interval);

/* A small table for a device that tracks several aircraft, in memory you supply. */
typedef struct {
    char id[SSN_ID_MAX + 1];
    double sent_at;
    int64_t last_update;
} ssn_cadence_slot;

/* True when the position of id may be sent now. */
bool ssn_cadence_check(const ssn_cadence_slot *slots, size_t count, const char *id, double now,
                       int64_t last_update, double min_interval);
/* Records a send. A new aircraft takes a free slot, or the slot sent longest ago. */
void ssn_cadence_record(ssn_cadence_slot *slots, size_t count, const char *id, double now, int64_t last_update);

/* ------------------------------------------------------------------ core: units */

/* Unit conversions between the units of the API and the units pilots read. The API speaks metres for altitude,
 * metres per second for ground speed and vertical rate, and metres for distance; a cockpit shows feet, knots,
 * feet per minute and nautical miles. Each converts one way, exactly, with no rounding: round only when you
 * display. Part of the portable core. */
double ssn_feet_to_metres(double feet);                                    /* altitude */
double ssn_metres_to_feet(double metres);                                  /* altitude */
double ssn_knots_to_metres_per_second(double knots);                       /* ground speed */
double ssn_metres_per_second_to_knots(double metres_per_second);           /* ground speed */
double ssn_feet_per_minute_to_metres_per_second(double feet_per_minute);   /* vertical rate */
double ssn_metres_per_second_to_feet_per_minute(double metres_per_second); /* vertical rate */
double ssn_kilometres_to_nautical_miles(double kilometres);                /* distance */
double ssn_nautical_miles_to_kilometres(double nautical_miles);            /* distance */

/* ------------------------------------------------------------------ POSIX client */

typedef enum { SSN_TRANSPORT_DEFAULT = 0, SSN_TRANSPORT_UDP = 1, SSN_TRANSPORT_HTTPS = 2 } ssn_transport;

#define SSN_SANDBOX_BASE_URL "https://sandbox-api.safesky-network.com"
#define SSN_SANDBOX_UDP_HOST "sandbox-udp.safesky-network.com"
#define SSN_PRODUCTION_BASE_URL "https://api.safesky-network.com"
#define SSN_PRODUCTION_UDP_HOST "udp.safesky-network.com"
#define SSN_UDP_PORT 52100

/* ------------------------------------------------------------------ link supervision (specification 4.8)
 *
 * In flight the client keeps the UDP link alive on its own. A reply from the API is the only proof the link
 * works: five seconds without a reply, noticed at an unanswered send, rebind the socket (closed, host resolved
 * again, new local port), the next rebinds spaced 5, 10, 20, 30 s plus up to 1 s of jitter until a reply comes
 * back. A socket the system closed is replaced at once. Being offline is a state your app reads, never an error. */

typedef enum {
    SSN_LINK_CONNECTING = 0,       /* no reply yet since the client started */
    SSN_LINK_CONNECTED = 1,        /* the last send was answered */
    SSN_LINK_DEGRADED = 2,         /* sends went unanswered, under five seconds of silence */
    SSN_LINK_LOST = 3,             /* five seconds without a reply: the client rebinds the socket with a backoff */
    SSN_LINK_KEY_REVOKED = 4       /* the API answered that the key is revoked: the link works, the key does not */
} ssn_link_state;

/* The name of a state, for example "connected". */
const char *ssn_link_state_name(ssn_link_state state);

/* The link as the client sees it: the state and the counters behind it. */
typedef struct {
    ssn_link_state state;
    int unanswered_sends;          /* consecutive sends without a reply */
    int rebinds;                   /* rebinds of the socket since the last reply */
    bool has_last_reply;           /* false before the first reply */
    double since_last_reply;       /* seconds since the last reply, when has_last_reply */
} ssn_link_status;

/* The parameters of link supervision. The defaults (ssn_link_supervision_init) are those of the specification,
 * identical in every library; change them only with a reason. */
typedef struct {
    double silence_before_rebind;  /* 5 seconds without a reply (since the last one, or the first send before any)
                                      before an unanswered send rebinds the socket */
    double min_rebind_interval;    /* 5 seconds between the first rebind and the next; doubles up to the maximum */
    double max_rebind_interval;    /* 30 seconds at most between two rebinds */
    double rebind_jitter;          /* up to 1 second added to each interval, so devices do not rebind together */
    double rebind_timeout;         /* 10 seconds for a rebind (resolving the host, binding) before it has failed */
    double startup_grace;          /* 3 seconds after the first send during which a network change is ignored */
    double offline_warning_interval; /* 30 seconds between two offline warnings */
} ssn_link_supervision;

void ssn_link_supervision_init(ssn_link_supervision *link);

/* What your app wants to hear from the link: every state change, and the rate limited offline warnings. Both are
 * called on the thread that sends. Either function may be NULL. */
typedef struct {
    void (*state_changed)(ssn_link_state state, void *user);
    void (*warning)(const char *message, void *user);
    void *user;
} ssn_link_observer;

/* Options of a client. Always start from ssn_options_init, which sets the defaults below. */
typedef struct {
    ssn_transport transport;       /* SSN_TRANSPORT_UDP (default) or SSN_TRANSPORT_HTTPS, for send_position */
    ssn_udp_layout udp_layout;     /* SSN_LAYOUT_BINARY (default) or SSN_LAYOUT_TEXT */
    const char *base_url;          /* NULL: from the key. For example http://localhost:8090 for a local API */
    const char *udp_host;          /* NULL: from the key */
    uint16_t udp_port;             /* 0: 52100 */
    double timeout;                /* 10 seconds to wait for an HTTPS answer */
    double udp_reply_timeout;      /* 1.5 seconds to wait for the UDP replies */
    int max_retries;               /* 3 retries after a 429, a 502, 503 or 504, or a network error */
    double min_interval;           /* 1 second between two positions of the same aircraft */
    const char *ca_file;           /* NULL: the system's certificates. A CA bundle for HTTPS otherwise */
    ssn_link_supervision link;     /* the defaults of ssn_link_supervision_init */
} ssn_options;

void ssn_options_init(ssn_options *options);

/* What went wrong in a client call. */
typedef struct {
    ssn_result code;
    char message[256];
    bool has_refusal;              /* SSN_ERR_REFUSED and SSN_ERR_RATE_LIMITED */
    ssn_refusal refusal;
    bool has_retry_after;          /* SSN_ERR_RATE_LIMITED, when the API said how long to wait */
    double retry_after;            /* seconds */
} ssn_error;

typedef struct ssn_client ssn_client;

/* A client for one API key: ssn_test_ (sandbox) or ssn_live_ (live Network); the prefix picks the
 * addresses. options may be NULL for the defaults. err may be NULL. */
ssn_result ssn_client_new(const char *api_key, const ssn_options *options, ssn_client **client, ssn_error *err);
void ssn_client_free(ssn_client *client);

const char *ssn_client_kid(const ssn_client *client);
const char *ssn_client_base_url(const ssn_client *client);
const char *ssn_client_udp_host(const ssn_client *client);
uint16_t ssn_client_udp_port(const ssn_client *client);

/* True when the library was built with libcurl (SSN_WITH_CURL=1), so the HTTPS calls work. */
bool ssn_https_available(void);

/* The UDP link as the client sees it from the replies of the API (specification 4.8). */
void ssn_client_link_status(ssn_client *client, ssn_link_status *status);
/* Registers what your app wants to hear from the link; it replaces the previous observer. NULL clears it. */
void ssn_client_set_link_observer(ssn_client *client, const ssn_link_observer *observer);
/* Tells the client that the network changed (a new interface, a new address): the next send rebinds the socket
 * first, whatever the backoff. Ignored during the startup grace. Without it the client still recovers, five
 * seconds of silence later. Every call counts; when your platform tells which network it reports, prefer
 * ssn_client_notify_network_changed_to. */
void ssn_client_notify_network_changed(ssn_client *client);
/* The same, with the identity of the network your platform reported (its handle, its name or its transport, for
 * example "100:cellular"): the same network reported again is ignored, so a platform that repeats its signal never
 * rebinds a working socket. The identity is recorded even during the startup grace and before the first send. It
 * is copied into the client, truncated beyond SSN_NETWORK_ID_SIZE - 1 bytes (63, never inside a UTF-8 character),
 * always the same way: two identities that differ only beyond that count as the same network. NULL counts every
 * call, as ssn_client_notify_network_changed does. */
void ssn_client_notify_network_changed_to(ssn_client *client, const char *network);

/* Options of one send_position call. Zero means "the client's choice" or "the API's default". */
typedef struct {
    ssn_transport transport;       /* SSN_TRANSPORT_DEFAULT: the client's transport */
    long radius;                   /* metres of traffic around the position, over HTTPS; 0: the API's default */
    long altitude_delta;           /* metres above and below, over HTTPS; 0: the API's default */
} ssn_send_options;

/* The outcome of ssn_send_position. Free it with ssn_send_result_free.
 * answered is false when no answer came back over UDP (the datagram or its reply was lost, or the API
 * dropped a position sent too fast): not an error, the next position simply follows. accepted is then
 * meaningless. skipped is true when the library did not send at all because the same aircraft was sent less
 * than min_interval ago, its last_update did not move on, or a newer position of the same aircraft replaced it
 * while it waited; traffic and advisories then repeat the last ones received. After a UDP send, has_link is true and link is
 * the state of the UDP link. */
typedef struct {
    bool answered;
    bool accepted;
    ssn_traffic_item *traffic;        /* aircraft only */
    size_t traffic_count;
    ssn_traffic_item *advisories;     /* the activities announced around the position (specification 4.9) */
    size_t advisories_count;          /* 0, with advisories NULL, when there is none */
    ssn_transport transport;
    bool skipped;
    bool has_link;
    ssn_link_status link;
} ssn_send_result;

typedef struct {
    size_t accepted_count;
    ssn_batch_refusal *refused;
    size_t refused_count;
} ssn_batch_result;

typedef struct {
    ssn_traffic_item *traffic;        /* aircraft only */
    size_t traffic_count;
    ssn_traffic_item *advisories;     /* the activities announced in the area (specification 4.9) */
    size_t advisories_count;
    ssn_limits limits;
} ssn_traffic_result;

/* Optional parameters of a traffic query. Zero radius: the API's default. ids: the ids you publish your own
 * aircraft under, separated by commas, 50 at most (one for an app, several for a batch): they stay out of the
 * answer, as in the reply to a position; NULL or empty: none. */
typedef struct {
    long radius;
    bool has_altitude_min;
    long altitude_min;
    bool has_altitude_max;
    long altitude_max;
    const char *ids;
} ssn_traffic_options;

typedef struct {
    bool ok;
    char api[64];
    char backend[32];
    long udp_port;
    char raw[1024];                /* the JSON answer as received, truncated to 1023 bytes */
} ssn_health_result;

/* Sends one position and returns the traffic around it. options may be NULL. */
ssn_result ssn_send_position(ssn_client *client, const ssn_position *position, const ssn_send_options *options,
                             ssn_send_result *result, ssn_error *err);

/* Sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most 500, gzipped
 * when large. One refused position never fails the others: it is listed with its index in your array. */
ssn_result ssn_send_positions(ssn_client *client, const ssn_position *positions, size_t count,
                              ssn_batch_result *result, ssn_error *err);

/* The traffic around a point (radius in metres, the API applies its default and maximum), over HTTPS. */
ssn_result ssn_get_traffic(ssn_client *client, double latitude, double longitude,
                           const ssn_traffic_options *options, ssn_traffic_result *result, ssn_error *err);

/* The traffic in a bounding box (of any size). options->radius is ignored. */
ssn_result ssn_get_traffic_in_box(ssn_client *client, double min_latitude, double min_longitude,
                                  double max_latitude, double max_longitude, const ssn_traffic_options *options,
                                  ssn_traffic_result *result, ssn_error *err);

/* The API's public health answer. Needs no signature. */
ssn_result ssn_health(ssn_client *client, ssn_health_result *result, ssn_error *err);

void ssn_send_result_free(ssn_send_result *result);
void ssn_batch_result_free(ssn_batch_result *result);
void ssn_traffic_result_free(ssn_traffic_result *result);

#ifdef __cplusplus
}
#endif

#endif /* SAFESKY_NETWORK_H */
