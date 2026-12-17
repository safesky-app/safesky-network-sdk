/*
 * Flies a demo circuit against the SafeSky Network API sandbox.
 *
 * A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
 * the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
 * descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
 * turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
 * take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.
 *
 *     export SAFESKY_NETWORK_KEY=ssn_test_...
 *     ./build/udp/demo_circuit
 *     ./build/udp/demo_circuit --fault knots             # see the check catch a wrong unit
 *     ./build/udp/demo_circuit --lat 48.6 --lng 2.3 --elevation 90 --heading 70
 *     ./build/curl/demo_circuit --transport https        # a desk test over HTTPS (built with SSN_WITH_CURL=1)
 *
 * The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can read
 * the check, and never lets them be used for a submission, which needs flights of your own integration (API
 * specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
 * a second per aircraft. The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other
 * aircraft. The route is shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.
 */
#define _POSIX_C_SOURCE 200809L
#if defined(__APPLE__)
#define _DARWIN_C_SOURCE
#endif

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "safesky_network.h"

#define EARTH_RADIUS 6371000.0
#define PI 3.14159265358979323846
#define NOTICE_SECONDS 10.0 /* the landing notice: GROUNDED positions after the landing, then nothing */
#define CLIMB_RATE 3.0 /* metres per second, up and down */
#define CALL_SIGN "DEMO" /* marks a demo flight for the technical check: scored, never used for a submission */

static const char *const FAULTS[] = {"knots", "feet", "fpm", "ellipsoid", "jump", "new-id"};
#define FAULT_COUNT (sizeof FAULTS / sizeof FAULTS[0])

/* The route in metres in the frame of the take off: f ahead along the take off heading, l to the left. Scaled as a
 * whole to the time in the air; the turns between the legs are arcs. Shared by the nine libraries: change it
 * everywhere or nowhere. */
#define LEG_COUNT 8
static const double ROUTE[LEG_COUNT + 1][2] = {{0, 0},       {2000, 0},     {5500, -2500}, {8000, 2500}, {4500, 6000},
                                               {1500, 1500}, {-1500, 1500}, {-1500, 0},    {0, 0}};
#define TURN_RATE (3.0 * PI / 180.0) /* a rate one turn, radians per second */
#define SEGMENT_MAX (2 * LEG_COUNT - 1) /* a line per leg and an arc per turn */

typedef struct {
    const char *key;
    double lat, lng, elevation, heading, height, speed, minutes, interval;
    const char *id;
    const char *type;
    const char *fault; /* NULL: none */
    const char *transport;
    const char *layout;
} args;

/* One piece of the route as flown: a line from a point along a direction, or an arc around a centre. */
typedef struct {
    double len;             /* metres */
    bool arc;
    double from[2], u[2];   /* a line: its start and its unit direction */
    double c[2], start;     /* an arc: its centre and the angle of its start, radians */
    double sign;            /* an arc: 1 turning left, -1 turning right */
} segment;

/* The route flown at a speed for about a time: its segments, the radius of its turns and its length. */
typedef struct {
    segment segs[SEGMENT_MAX];
    int count;
    double radius;
    double length;
} route;

/* The flight as a function of the time since the first position, in seconds: what the aircraft reports before any
 * fault. It takes off from the airfield, flies the route and lands where it took off. */
typedef struct {
    route r;
    double airborne;   /* seconds in the air */
    double climb;      /* seconds of climb, and of descent */
    double total;      /* seconds from the first position to the last */
} circuit;

typedef struct {
    double latitude, longitude, altitude, ground_speed, course, vertical_rate;
    ssn_aircraft_status status;
    bool has_airborne_seconds; /* false on the ground */
    double airborne_seconds;
} sample;

static void usage(FILE *out) {
    fprintf(out,
            "usage: demo_circuit [--help] [--key KEY] [--lat LAT] [--lng LNG] [--elevation ELEVATION]\n"
            "                    [--heading HEADING] [--height HEIGHT] [--speed SPEED] [--minutes MINUTES]\n"
            "                    [--interval INTERVAL] [--id ID] [--type TYPE] [--fault FAULT]\n"
            "                    [--transport {udp,https}] [--layout {binary,text}]\n"
            "\n"
            "Fly a demo circuit against the SafeSky Network API sandbox: one complete flight from a real airfield,\n"
            "a local tour and a circuit. The technical check scores it as a demo flight, never used for a submission.\n"
            "\n"
            "options:\n"
            "  -h, --help             show this help message and exit\n"
            "  --key KEY              a sandbox key, ssn_test_... (default: SAFESKY_NETWORK_KEY)\n"
            "  --lat LAT              airfield latitude, degrees (default: 50.56814, Baisy-Thy EBBY)\n"
            "  --lng LNG              airfield longitude, degrees (default: 4.435219)\n"
            "  --elevation ELEVATION  airfield elevation, metres AMSL (above mean sea level) (default: 160)\n"
            "  --heading HEADING      take off and landing heading, degrees true (default: 250)\n"
            "  --height HEIGHT        height of the tour above the airfield, metres (default: 400)\n"
            "  --speed SPEED          ground speed in the air, metres per second (default: 30)\n"
            "  --minutes MINUTES      time in the air, the route scaled to it (default: 16)\n"
            "  --interval INTERVAL    seconds between two positions, 1 at least (default: 1)\n"
            "  --id ID                your identifier for the aircraft (default: demo-circuit-1)\n"
            "  --type TYPE            aircraft type, for example GLIDER or PARA_GLIDER (default: MOTORPLANE)\n"
            "  --fault FAULT          reproduce one classic mistake: knots, feet, fpm, ellipsoid, jump, new-id\n"
            "  --transport {udp,https}  udp, as an app on board sends; https for a desk test (default: udp;\n"
            "                         https needs a build with SSN_WITH_CURL=1)\n"
            "  --layout {binary,text}   UDP layout (default: binary)\n");
}

static bool number(const char *text, double *out) {
    char *end = NULL;
    *out = strtod(text, &end);
    return end != text && *end == '\0';
}

static bool known_fault(const char *name) {
    size_t i;
    for (i = 0; i < FAULT_COUNT; i++) {
        if (strcmp(name, FAULTS[i]) == 0) return true;
    }
    return false;
}

static int parse(int argc, char **argv, args *a) {
    int i;
    a->key = getenv("SAFESKY_NETWORK_KEY");
    a->lat = 50.56814;
    a->lng = 4.435219;
    a->elevation = 160;
    a->heading = 250;
    a->height = 400;
    a->speed = 30;
    a->minutes = 16;
    a->interval = 1;
    a->id = "demo-circuit-1";
    a->type = "MOTORPLANE";
    a->fault = NULL;
    a->transport = "udp";
    a->layout = "binary";
    for (i = 1; i < argc; i++) {
        char name[32];
        const char *value = NULL;
        const char *eq = strchr(argv[i], '=');
        bool ok = true;
        if (strcmp(argv[i], "-h") == 0 || strcmp(argv[i], "--help") == 0) {
            usage(stdout);
            exit(0);
        }
        if (strncmp(argv[i], "--", 2) != 0) {
            fprintf(stderr, "demo_circuit: unexpected argument %s\n", argv[i]);
            return 2;
        }
        if (eq != NULL) {
            size_t n = (size_t)(eq - argv[i]);
            if (n >= sizeof name) n = sizeof name - 1;
            memcpy(name, argv[i], n);
            name[n] = '\0';
            value = eq + 1;
        } else {
            snprintf(name, sizeof name, "%s", argv[i]);
            if (i + 1 >= argc) {
                fprintf(stderr, "demo_circuit: %s needs a value\n", name);
                return 2;
            }
            value = argv[++i];
        }
        if (strcmp(name, "--key") == 0) a->key = value;
        else if (strcmp(name, "--lat") == 0) ok = number(value, &a->lat);
        else if (strcmp(name, "--lng") == 0) ok = number(value, &a->lng);
        else if (strcmp(name, "--elevation") == 0) ok = number(value, &a->elevation);
        else if (strcmp(name, "--heading") == 0) ok = number(value, &a->heading);
        else if (strcmp(name, "--height") == 0) ok = number(value, &a->height);
        else if (strcmp(name, "--speed") == 0) ok = number(value, &a->speed);
        else if (strcmp(name, "--minutes") == 0) ok = number(value, &a->minutes);
        else if (strcmp(name, "--interval") == 0) ok = number(value, &a->interval);
        else if (strcmp(name, "--id") == 0) a->id = value;
        else if (strcmp(name, "--type") == 0) a->type = value;
        else if (strcmp(name, "--fault") == 0) {
            a->fault = value[0] ? value : NULL;
            ok = a->fault == NULL || known_fault(value);
        } else if (strcmp(name, "--transport") == 0) {
            a->transport = value;
            if (strcmp(value, "auto") == 0) {
                fprintf(stderr, "--transport auto is retired: an app on board publishes over UDP only (the default); "
                                "https is for a desk test.\n");
                return 2;
            }
            ok = strcmp(value, "udp") == 0 || strcmp(value, "https") == 0;
        } else if (strcmp(name, "--layout") == 0) {
            a->layout = value;
            ok = strcmp(value, "binary") == 0 || strcmp(value, "text") == 0;
        } else {
            fprintf(stderr, "demo_circuit: unknown option %s\n", name);
            return 2;
        }
        if (!ok) {
            fprintf(stderr, "demo_circuit: invalid value for %s: %s\n", name, value);
            return 2;
        }
    }
    return 0;
}

/* The point `distance` metres away from (lat, lng) on `bearing` degrees. */
static void destination(double lat, double lng, double bearing, double distance, double *out_lat, double *out_lng) {
    double d = distance / EARTH_RADIUS, b = bearing * PI / 180.0, p1 = lat * PI / 180.0, l1 = lng * PI / 180.0;
    double p2 = asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(b));
    double l2 = l1 + atan2(sin(b) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2));
    *out_lat = p2 * 180.0 / PI;
    *out_lng = fmod(l2 * 180.0 / PI + 540.0, 360.0) - 180.0;
}

/* Initial bearing from the first point to the second, degrees clockwise from true north. */
static double bearing(double lat1, double lng1, double lat2, double lng2) {
    double p1 = lat1 * PI / 180.0, p2 = lat2 * PI / 180.0, dl = (lng2 - lng1) * PI / 180.0;
    double y = sin(dl) * cos(p2), x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl);
    return fmod(atan2(y, x) * 180.0 / PI + 360.0, 360.0);
}

/* tan(|turn i| / 2), 0 before the first turn and after the last. */
static double half_turn(const double *turns, int count, int i) {
    return i >= 0 && i < count ? tan(fabs(turns[i]) / 2) : 0;
}

/* The route flown at `speed` for about `airborne_seconds`. */
static void make_route(double airborne_seconds, double speed, route *r) {
    double len[LEG_COUNT], u[LEG_COUNT][2], turns[LEG_COUNT - 1];
    double p = 0, g = 0, f = INFINITY, want, r0, k, radius, cursor[2] = {0, 0};
    int i;
    for (i = 0; i < LEG_COUNT; i++) {
        double df = ROUTE[i + 1][0] - ROUTE[i][0], dl = ROUTE[i + 1][1] - ROUTE[i][1];
        len[i] = hypot(df, dl);
        u[i][0] = df / len[i];
        u[i][1] = dl / len[i];
    }
    /* The signed turn at each inner point, left positive. */
    for (i = 0; i < LEG_COUNT - 1; i++) {
        turns[i] = atan2(u[i][0] * u[i + 1][1] - u[i][1] * u[i + 1][0], u[i][0] * u[i + 1][0] + u[i][1] * u[i + 1][1]);
    }
    for (i = 0; i < LEG_COUNT; i++) p += len[i];
    for (i = 0; i < LEG_COUNT - 1; i++) g += 2 * tan(fabs(turns[i]) / 2) - fabs(turns[i]);
    for (i = 0; i < LEG_COUNT; i++) {
        double hold = len[i] / (half_turn(turns, LEG_COUNT - 1, i - 1) + half_turn(turns, LEG_COUNT - 1, i));
        if (hold < f) f = hold;
    }
    /* Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two turns,
     * otherwise the largest radius they hold. */
    want = airborne_seconds * speed;
    r0 = speed / TURN_RATE;
    k = (want + r0 * g) / p;
    radius = r0;
    if (r0 > k * f) {
        k = want / (p - f * g);
        radius = k * f;
    }
    r->count = 0;
    r->radius = radius;
    r->length = 0;
    for (i = 0; i < LEG_COUNT; i++) {
        double v[2], t = radius * half_turn(turns, LEG_COUNT - 1, i), t1[2], d, sign;
        segment *line = &r->segs[r->count++], *arc;
        v[0] = ROUTE[i + 1][0] * k;
        v[1] = ROUTE[i + 1][1] * k;
        t1[0] = v[0] - u[i][0] * t;
        t1[1] = v[1] - u[i][1] * t;
        memset(line, 0, sizeof *line);
        line->len = hypot(t1[0] - cursor[0], t1[1] - cursor[1]);
        line->from[0] = cursor[0];
        line->from[1] = cursor[1];
        line->u[0] = u[i][0];
        line->u[1] = u[i][1];
        if (i == LEG_COUNT - 1) break;
        d = turns[i];
        sign = d > 0 ? 1 : d < 0 ? -1 : 0;
        arc = &r->segs[r->count++];
        memset(arc, 0, sizeof *arc);
        arc->arc = true;
        arc->len = radius * fabs(d);
        arc->c[0] = t1[0] - sign * u[i][1] * radius;
        arc->c[1] = t1[1] + sign * u[i][0] * radius;
        arc->start = atan2(t1[1] - arc->c[1], t1[0] - arc->c[0]);
        arc->sign = sign;
        cursor[0] = v[0] + u[i + 1][0] * t;
        cursor[1] = v[1] + u[i + 1][1] * t;
    }
    for (i = 0; i < r->count; i++) r->length += r->segs[i].len;
}

/* The point (f, l) of the route at a distance `s` along it. */
static void route_at(const route *r, double s, double *f, double *l) {
    int n;
    for (n = 0; n < r->count; n++) {
        const segment *g = &r->segs[n];
        if (s <= g->len || n == r->count - 1) {
            if (!g->arc) {
                *f = g->from[0] + g->u[0] * s;
                *l = g->from[1] + g->u[1] * s;
            } else {
                double th = g->start + g->sign * s / r->radius;
                *f = g->c[0] + r->radius * cos(th);
                *l = g->c[1] + r->radius * sin(th);
            }
            return;
        }
        s -= g->len;
    }
    *f = 0;
    *l = 0;
}

static void make_circuit(const args *a, circuit *c) {
    make_route(a->minutes * 60, a->speed, &c->r);
    c->airborne = c->r.length / a->speed;
    c->climb = a->height / CLIMB_RATE;
    /* Nothing before take off: the first position is the first airborne one. After the landing, the landing notice. */
    c->total = c->airborne + NOTICE_SECONDS;
}

/* Where the aircraft is `tau` seconds after take off. */
static void at(const args *a, const circuit *c, double tau, double *lat, double *lng) {
    double f, l, s = a->speed * tau;
    route_at(&c->r, s < c->r.length ? s : c->r.length, &f, &l);
    destination(a->lat, a->lng, a->heading - atan2(l, f) * 180.0 / PI, hypot(f, l), lat, lng);
}

static void sample_at(const args *a, const circuit *c, double t, sample *s) {
    double tau, p_lat, p_lng, n_lat, n_lng;
    memset(s, 0, sizeof *s);
    if (t > c->airborne) {
        s->latitude = a->lat;
        s->longitude = a->lng;
        s->altitude = a->elevation;
        s->status = SSN_GROUNDED;
        return;
    }
    tau = t;
    at(a, c, tau, &s->latitude, &s->longitude);
    /* The course looks one second ahead, or one second back at the end of the route. */
    if (tau + 1 <= c->airborne) {
        p_lat = s->latitude;
        p_lng = s->longitude;
        at(a, c, tau + 1, &n_lat, &n_lng);
    } else {
        at(a, c, tau - 1, &p_lat, &p_lng);
        n_lat = s->latitude;
        n_lng = s->longitude;
    }
    if (tau < c->climb) {
        s->altitude = a->elevation + CLIMB_RATE * tau;
        s->vertical_rate = CLIMB_RATE;
    } else if (tau > c->airborne - c->climb) {
        s->altitude = a->elevation + CLIMB_RATE * (c->airborne - tau);
        s->vertical_rate = -CLIMB_RATE;
    } else {
        s->altitude = a->elevation + a->height;
        s->vertical_rate = 0;
    }
    s->ground_speed = a->speed;
    s->course = bearing(p_lat, p_lng, n_lat, n_lng);
    s->status = SSN_AIRBORNE;
    s->has_airborne_seconds = true;
    s->airborne_seconds = tau;
}

/* One classic mistake, applied to what the aircraft reports (API specification 4.7). The id the aircraft sends
 * is written into id_buf, which must hold SSN_ID_MAX + 3 characters. */
static void apply_fault(const args *a, const circuit *c, double t, sample *s, char *id_buf, size_t id_size) {
    const char *fault = a->fault == NULL ? "" : a->fault;
    snprintf(id_buf, id_size, "%s", a->id);
    if (strcmp(fault, "knots") == 0) s->ground_speed *= 1.944;
    if (strcmp(fault, "feet") == 0) s->altitude *= 3.281;
    if (strcmp(fault, "ellipsoid") == 0) s->altitude += 45;
    if (strcmp(fault, "fpm") == 0) s->vertical_rate *= 196.85;
    if (strcmp(fault, "jump") == 0 && s->has_airborne_seconds && s->airborne_seconds > 0
        && (long)floor(s->airborne_seconds + 0.5) % 120 == 0) {
        double lat = s->latitude, lng = s->longitude;
        destination(lat, lng, 90, 2000, &s->latitude, &s->longitude);
    }
    /* A device that regenerates its id halfway keeps the new one until it is switched off. */
    if (strcmp(fault, "new-id") == 0 && t > c->airborne / 2) {
        snprintf(id_buf, id_size, "%s-2", a->id);
    }
}

static double wall_clock(void) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec / 1e9;
}

static void pause_seconds(double s) {
    struct timespec ts;
    ts.tv_sec = (time_t)s;
    ts.tv_nsec = (long)((s - (double)ts.tv_sec) * 1e9);
    nanosleep(&ts, NULL);
}

int main(int argc, char **argv) {
    args a;
    circuit c;
    ssn_options options;
    ssn_send_options send;
    ssn_client *client = NULL;
    ssn_error err;
    double started_at;
    long step;
    int sent = 0, code, rc = parse(argc, argv, &a);
    if (rc != 0) {
        usage(stderr);
        return rc;
    }
    if (a.key == NULL || strncmp(a.key, "ssn_test_", 9) != 0) {
        fprintf(stderr, "Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.\n");
        return 2;
    }
    if (a.interval < 1) {
        fprintf(stderr, "--interval: 1 second at least, the cadence the API accepts per aircraft.\n");
        return 2;
    }
    if (a.speed <= 0 || a.minutes <= 0) {
        fprintf(stderr, "--speed and --minutes: above 0.\n");
        return 2;
    }
    code = ssn_type_code(a.type);
    if (code < 0 || !ssn_type_is_sendable(code)) {
        fprintf(stderr, "--type: one of UNKNOWN, GLIDER, PARA_GLIDER, HAND_GLIDER, HELICOPTER, PARACHUTE, "
                        "MOTORPLANE, JET, AIRSHIP, BALLOON, GYROCOPTER, FLEX_WING_TRIKES, PARA_MOTOR, "
                        "THREE_AXES_LIGHT_PLANE, PAV.\n");
        return 2;
    }
    if (strcmp(a.transport, "https") == 0 && !ssn_https_available()) {
        fprintf(stderr, "--transport https needs a build with SSN_WITH_CURL=1; this one sends over UDP only "
                        "(the default, as an app on board sends).\n");
        return 2;
    }
    ssn_options_init(&options);
    options.transport = strcmp(a.transport, "https") == 0 ? SSN_TRANSPORT_HTTPS : SSN_TRANSPORT_UDP;
    options.udp_layout = strcmp(a.layout, "text") == 0 ? SSN_LAYOUT_TEXT : SSN_LAYOUT_BINARY;
    if (ssn_client_new(a.key, &options, &client, &err) != SSN_OK) {
        fprintf(stderr, "%s\n", err.message);
        return 2;
    }

    make_circuit(&a, &c);
    started_at = wall_clock();
    printf("Flying %.0f minutes from %.10g, %.10g (%g m) as %s over %s", floor(c.airborne / 60 + 0.5), a.lat, a.lng,
           a.elevation, a.id, options.transport == SSN_TRANSPORT_HTTPS ? "HTTPS" : "UDP");
    if (options.transport == SSN_TRANSPORT_UDP) printf(" (%s)", a.layout);
    if (a.fault != NULL) printf(", with the fault \"%s\"", a.fault);
    printf(".\n");
    fflush(stdout);
    for (step = 0;; step++) {
        double t = (double)step * a.interval, now, wait;
        sample s;
        char id_buf[SSN_ID_MAX + 3];
        ssn_position p;
        ssn_send_result result;
        ssn_result r;
        char state[160], clock_text[16];
        time_t clock_now;
        struct tm local;
        size_t i;
        const ssn_traffic_item *nearest = NULL;
        if (t > c.total) break;
        sample_at(&a, &c, t, &s);
        apply_fault(&a, &c, t, &s, id_buf, sizeof id_buf);
        now = wall_clock();
        ssn_position_init(&p);
        p.id = id_buf;
        p.latitude = s.latitude;
        p.longitude = s.longitude;
        p.altitude = floor(s.altitude + 0.5);
        p.ground_speed = floor(s.ground_speed * 10 + 0.5) / 10;
        p.course = floor(s.course * 10 + 0.5) / 10;
        p.aircraft_type = (ssn_aircraft_type)code;
        p.status = s.status;
        p.has_vertical_rate = true;
        p.vertical_rate = floor(s.vertical_rate * 10 + 0.5) / 10;
        p.call_sign = CALL_SIGN;
        p.last_update = (int64_t)now;
        memset(&send, 0, sizeof send);
        send.transport = options.transport;
        r = ssn_send_position(client, &p, &send, &result, &err);
        if (ssn_is_refused(r)) {
            fprintf(stderr, "Refused: %s (%s): %s\n", err.refusal.reason,
                    err.refusal.has_field ? err.refusal.field : "None", err.refusal.message);
            ssn_client_free(client);
            return 1;
        }
        if (r != SSN_OK) {
            fprintf(stderr, "%s: %s\n", ssn_result_name(r), err.message);
            ssn_client_free(client);
            return 1;
        }
        sent++;
        for (i = 0; i < result.traffic_count; i++) {
            const ssn_traffic_item *item = &result.traffic[i];
            if (item->has_distance && (nearest == NULL || item->distance < nearest->distance)) nearest = item;
        }
        if (!result.answered) {
            snprintf(state, sizeof state, "no answer (link %s)",
                     result.has_link ? ssn_link_state_name(result.link.state) : "unknown");
        } else {
            snprintf(state, sizeof state, "%lu aircraft around", (unsigned long)result.traffic_count);
        }
        if (nearest != NULL) {
            size_t n = strlen(state);
            snprintf(state + n, sizeof state - n, ", nearest %s at %.1f km",
                     nearest->has_call_sign && nearest->call_sign[0] ? nearest->call_sign : nearest->id,
                     nearest->distance / 1000.0);
        }
        clock_now = (time_t)now;
        localtime_r(&clock_now, &local);
        strftime(clock_text, sizeof clock_text, "%H:%M:%S", &local);
        printf("%s %-8s %.5f %.5f %.0f m %s\n", clock_text, p.status == SSN_GROUNDED ? "grounded" : "airborne",
               p.latitude, p.longitude, p.altitude, state);
        fflush(stdout);
        ssn_send_result_free(&result);
        /* Stay on the planned clock, whatever a request took. */
        wait = started_at + (double)(step + 1) * a.interval - wall_clock();
        if (wait > 0) pause_seconds(wait);
    }
    printf("Landed after %d positions, landing notice sent: one complete flight, scored by the technical check as a "
           "demo flight.\n",
           sent);
    ssn_client_free(client);
    return 0;
}
