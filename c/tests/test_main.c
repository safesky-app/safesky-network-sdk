/* Runs every test: make test. */
#include <stdlib.h>

#include "harness.h"
#include "ssn_internal.h"

int ssn_t_checks = 0;
int ssn_t_failures = 0;
const char *ssn_t_current = "";
static int tests_run = 0, tests_failed = 0, tests_skipped = 0;

void ssn_t_run(const char *name, ssn_t_fn fn) {
    int before = ssn_t_failures;
    ssn_t_current = name;
    fn();
    tests_run++;
    if (ssn_t_failures != before) {
        tests_failed++;
        printf("FAIL %s\n", name);
    } else {
        printf("ok   %s\n", name);
    }
    fflush(stdout);
}

void ssn_t_skip(const char *name, const char *why) {
    tests_skipped++;
    printf("skip %s: %s\n", name, why);
}

/* ------------------------------------------------------------------ vectors file */

static char *file_data = NULL;
static size_t file_len = 0;

jv vectors(void) {
    jv v;
    if (file_data == NULL) {
        const char *path = getenv("SSN_VECTORS");
        FILE *f;
        long n;
        if (path == NULL) path = "../test-vectors/network-api-vectors.json";
        f = fopen(path, "rb");
        if (f == NULL) {
            fprintf(stderr, "cannot open %s (run the tests from sdk/c, or set SSN_VECTORS)\n", path);
            exit(2);
        }
        fseek(f, 0, SEEK_END);
        n = ftell(f);
        fseek(f, 0, SEEK_SET);
        file_data = (char *)malloc((size_t)n + 1);
        if (file_data == NULL || fread(file_data, 1, (size_t)n, f) != (size_t)n) exit(2);
        file_data[n] = '\0';
        file_len = (size_t)n;
        fclose(f);
    }
    v.p = file_data;
    v.len = file_len;
    return v;
}

static jv span_of(ssn__json *j) {
    jv v;
    ssn__json_peek(j);
    v.p = j->p;
    if (!ssn__json_skip(j)) {
        v.len = 0;
        return v;
    }
    v.len = (size_t)(j->p - v.p);
    return v;
}

jv jget(jv object, const char *key) {
    ssn__json j;
    bool first = true;
    char name[64];
    jv none = {NULL, 0};
    if (object.len == 0) return none;
    ssn__json_init(&j, object.p, object.len);
    if (!ssn__json_expect(&j, '{')) return none;
    while (ssn__json_more(&j, '}', &first)) {
        jv value;
        if (!ssn__json_string(&j, name, sizeof name) || !ssn__json_expect(&j, ':')) return none;
        value = span_of(&j);
        if (strcmp(name, key) == 0) return value;
    }
    return none;
}

jv jindex(jv array, size_t index) {
    ssn__json j;
    bool first = true;
    size_t i = 0;
    jv none = {NULL, 0};
    if (array.len == 0) return none;
    ssn__json_init(&j, array.p, array.len);
    if (!ssn__json_expect(&j, '[')) return none;
    while (ssn__json_more(&j, ']', &first)) {
        jv value = span_of(&j);
        if (i++ == index) return value;
    }
    return none;
}

size_t jlen(jv array) {
    size_t n = 0;
    while (jindex(array, n).len > 0) n++;
    return n;
}

bool jnull(jv value) { return value.len == 0 || (value.len == 4 && memcmp(value.p, "null", 4) == 0); }

const char *jstr(jv value, char *buf, size_t cap) {
    ssn__json j;
    if (value.len == 0) return NULL;
    ssn__json_init(&j, value.p, value.len);
    if (!ssn__json_string(&j, buf, cap)) return NULL;
    return buf;
}

double jnum(jv value) {
    char tmp[64];
    size_t n = value.len < sizeof tmp - 1 ? value.len : sizeof tmp - 1;
    memcpy(tmp, value.p, n);
    tmp[n] = '\0';
    return strtod(tmp, NULL);
}

int main(void) {
    printf("libssnet %s tests (HTTPS %s)\n", SSN_VERSION,
           ssn_https_available() ? "through libcurl" : "not built: UDP only");
    core_tests();
    client_tests();
    link_tests();
    printf("\n%d tests, %d failed, %d skipped; %d checks, %d failed\n", tests_run, tests_failed, tests_skipped,
           ssn_t_checks, ssn_t_failures);
    free(file_data);
    return ssn_t_failures == 0 ? 0 : 1;
}
