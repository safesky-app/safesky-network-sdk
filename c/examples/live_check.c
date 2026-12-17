/*
 * Checks the library against the SafeSky Network API sandbox, one line per step, and exits non zero on anything
 * unexpected. The HTTPS steps need a build with SSN_WITH_CURL=1.
 *
 *     make examples SSN_WITH_CURL=1
 *     ./build/curl/live_check ssn_test_...        (or SAFESKY_NETWORK_KEY=ssn_test_... ./build/curl/live_check)
 */
#define _POSIX_C_SOURCE 200809L
#if defined(__APPLE__)
#define _DARWIN_C_SOURCE
#endif

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "safesky_network.h"

#define LANG "c"
#define CALL_SIGN "SDKTEST"

static int failures = 0;

static ssn_position pos(const char *id, double latitude) {
    ssn_position p;
    ssn_position_init(&p);
    p.id = id;
    p.latitude = latitude;
    p.longitude = 4.7005;
    p.altitude = 450;
    p.ground_speed = 42;
    p.course = 90;
    p.aircraft_type = SSN_TYPE_MOTORPLANE;
    p.call_sign = CALL_SIGN;
    return p;
}

static void unexpected(const char *step, ssn_result r, const ssn_error *err) {
    failures++;
    printf("%s: UNEXPECTED %s: %s\n", step, ssn_result_name(r), err->message);
}

static void udp_step(ssn_client *c, const char *step, const char *id, double latitude) {
    ssn_position p = pos(id, latitude);
    ssn_send_result r;
    ssn_error err;
    ssn_result rc = ssn_send_position(c, &p, NULL, &r, &err);
    if (rc != SSN_OK) {
        unexpected(step, rc, &err);
        return;
    }
    if (!r.answered) {
        failures++;
        printf("%s: UNEXPECTED no answer within the reply timeout\n", step);
    } else {
        printf("%s: accepted, %lu aircraft\n", step, (unsigned long)r.traffic_count);
    }
    ssn_send_result_free(&r);
}

static void refusal_step(ssn_client *c, const char *step, const char *id, double altitude, ssn_transport transport) {
    ssn_position p = pos(id, 50.8798);
    ssn_send_options o;
    ssn_send_result r;
    ssn_error err;
    ssn_result rc;
    memset(&o, 0, sizeof o);
    o.transport = transport;
    p.altitude = altitude;
    rc = ssn_send_position(c, &p, &o, &r, &err);
    if (ssn_is_refused(rc) && strcmp(err.refusal.reason, "units") == 0) {
        printf("%s: %d %s %s\n", step, err.refusal.status, err.refusal.reason,
               err.refusal.has_field ? err.refusal.field : "(no field)");
    } else if (rc == SSN_OK) {
        failures++;
        printf("%s: UNEXPECTED %s, not refused\n", step, r.answered ? "accepted" : "no answer");
        ssn_send_result_free(&r);
    } else {
        unexpected(step, rc, &err);
    }
}

int main(int argc, char **argv) {
    const char *key = argc > 1 ? argv[1] : getenv("SAFESKY_NETWORK_KEY");
    ssn_options options;
    ssn_client *c = NULL, *text = NULL;
    ssn_error err;
    ssn_result rc;
    if (key == NULL || strncmp(key, "ssn_test_", 9) != 0) {
        fprintf(stderr, "usage: live_check ssn_test_... (or SAFESKY_NETWORK_KEY): a sandbox key\n");
        return 2;
    }
    if (!ssn_https_available()) printf("note: built without libcurl, the HTTPS steps will fail (SSN_WITH_CURL=1)\n");
    ssn_options_init(&options);
    if (ssn_client_new(key, &options, &c, &err) != SSN_OK) {
        fprintf(stderr, "%s\n", err.message);
        return 2;
    }

    {
        ssn_health_result h;
        rc = ssn_health(c, &h, &err);
        if (rc != SSN_OK) {
            unexpected("health", rc, &err);
        } else {
            printf("health: %s\n", h.raw);
            if (!h.ok) {
                failures++;
                printf("health: UNEXPECTED ok is not true\n");
            }
        }
    }

    udp_step(c, "udp binary", LANG "-udp-bin", 50.8798);

    options.udp_layout = SSN_LAYOUT_TEXT;
    if (ssn_client_new(key, &options, &text, &err) == SSN_OK) {
        udp_step(text, "udp text", LANG "-udp-txt", 50.8801);
        ssn_client_free(text);
    } else {
        unexpected("udp text", err.code, &err);
    }

    {
        ssn_position p = pos(LANG "-https", 50.8805);
        ssn_send_options o;
        ssn_send_result r;
        memset(&o, 0, sizeof o);
        o.transport = SSN_TRANSPORT_HTTPS;
        o.radius = 5000;
        rc = ssn_send_position(c, &p, &o, &r, &err);
        if (rc != SSN_OK) {
            unexpected("https", rc, &err);
        } else {
            size_t i;
            printf("https: %s, %lu aircraft;", r.accepted ? "accepted" : "NOT accepted",
                   (unsigned long)r.traffic_count);
            for (i = 0; i < r.traffic_count && i < 5; i++)
                printf(" %s", r.traffic[i].has_call_sign ? r.traffic[i].call_sign : "-");
            printf("\n");
            if (!r.accepted) failures++;
            ssn_send_result_free(&r);
        }
    }

    {
        static const char *ids[3] = {LANG "-fleet-0", LANG "-fleet-1", LANG "-fleet-2"};
        ssn_position fleet[3];
        ssn_batch_result b;
        int i;
        for (i = 0; i < 3; i++) fleet[i] = pos(ids[i], 50.88 + i / 1000.0);
        rc = ssn_send_positions(c, fleet, 3, &b, &err);
        if (rc != SSN_OK) {
            unexpected("batch", rc, &err);
        } else {
            size_t k;
            printf("batch: %lu accepted, %lu refused\n", (unsigned long)b.accepted_count,
                   (unsigned long)b.refused_count);
            for (k = 0; k < b.refused_count; k++)
                printf("batch: refused %lu %s %s: %s\n", (unsigned long)b.refused[k].index, b.refused[k].id,
                       b.refused[k].refusal.reason, b.refused[k].refusal.message);
            if (b.accepted_count != 3 || b.refused_count != 0) failures++;
            ssn_batch_result_free(&b);
        }
    }

    {
        struct timespec ts = {3, 0};
        nanosleep(&ts, NULL);
    }

    {
        ssn_traffic_options o;
        ssn_traffic_result t;
        memset(&o, 0, sizeof o);
        o.radius = 3000;
        rc = ssn_get_traffic(c, 50.8798, 4.7005, &o, &t, &err);
        if (rc != SSN_OK) {
            unexpected("traffic around", rc, &err);
        } else {
            size_t i, ours = 0;
            for (i = 0; i < t.traffic_count; i++)
                if (t.traffic[i].has_call_sign && strcmp(t.traffic[i].call_sign, CALL_SIGN) == 0) ours++;
            printf("traffic around: %lu aircraft, ours: %lu, limits: radius %g, max_radius %g, max_aircraft %g\n",
                   (unsigned long)t.traffic_count, (unsigned long)ours, t.limits.radius, t.limits.max_radius,
                   t.limits.max_aircraft);
            ssn_traffic_result_free(&t);
        }
    }

    {
        ssn_traffic_result t;
        rc = ssn_get_traffic_in_box(c, 50.5, 4.0, 51.0, 4.9, NULL, &t, &err);
        if (rc != SSN_OK) {
            unexpected("box", rc, &err);
        } else {
            printf("box: %lu aircraft\n", (unsigned long)t.traffic_count);
            ssn_traffic_result_free(&t);
        }
    }

    refusal_step(c, "refusal over https", LANG "-refused", 99999, SSN_TRANSPORT_HTTPS);
    refusal_step(c, "refusal over udp", LANG "-refused-udp", 20000, SSN_TRANSPORT_UDP);

    ssn_client_free(c);
    printf("%s\n", failures == 0 ? "live check: all steps as expected" : "live check: UNEXPECTED results above");
    return failures == 0 ? 0 : 1;
}
