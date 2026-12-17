/* A tiny assertion harness and a JSON reader for the shared test vectors. */
#ifndef SSN_TEST_HARNESS_H
#define SSN_TEST_HARNESS_H

#include <stdio.h>
#include <string.h>

#include "safesky_network.h"

extern int ssn_t_checks;
extern int ssn_t_failures;
extern const char *ssn_t_current;

#define CHECK(cond)                                                                                         \
    do {                                                                                                    \
        ssn_t_checks++;                                                                                     \
        if (!(cond)) {                                                                                      \
            ssn_t_failures++;                                                                               \
            fprintf(stderr, "  FAIL %s (%s:%d): %s\n", ssn_t_current, __FILE__, __LINE__, #cond);           \
        }                                                                                                   \
    } while (0)

#define CHECK_STR(expected, actual)                                                                         \
    do {                                                                                                    \
        const char *e_ = (expected), *a_ = (actual);                                                        \
        ssn_t_checks++;                                                                                     \
        if (e_ == NULL || a_ == NULL || strcmp(e_, a_) != 0) {                                              \
            ssn_t_failures++;                                                                               \
            fprintf(stderr, "  FAIL %s (%s:%d): %s\n    expected: %s\n    actual:   %s\n", ssn_t_current,   \
                    __FILE__, __LINE__, #actual, e_ ? e_ : "(null)", a_ ? a_ : "(null)");                   \
        }                                                                                                   \
    } while (0)

#define CHECK_INT(expected, actual)                                                                         \
    do {                                                                                                    \
        long long e_ = (long long)(expected), a_ = (long long)(actual);                                     \
        ssn_t_checks++;                                                                                     \
        if (e_ != a_) {                                                                                     \
            ssn_t_failures++;                                                                               \
            fprintf(stderr, "  FAIL %s (%s:%d): %s: expected %lld, got %lld\n", ssn_t_current, __FILE__,    \
                    __LINE__, #actual, e_, a_);                                                             \
        }                                                                                                   \
    } while (0)

typedef void (*ssn_t_fn)(void);
void ssn_t_run(const char *name, ssn_t_fn fn);
void ssn_t_skip(const char *name, const char *why);

/* ------------------------------------------------------------------ vectors */

/* A JSON value as a span of the file. */
typedef struct {
    const char *p;
    size_t len;
} jv;

/* The vectors file, loaded once. */
jv vectors(void);
jv jget(jv object, const char *key);       /* len 0 when absent */
jv jindex(jv array, size_t index);         /* len 0 when absent */
size_t jlen(jv array);
bool jnull(jv value);
const char *jstr(jv value, char *buf, size_t cap); /* the unescaped string */
double jnum(jv value);                     /* through strtod, independent of the library's reader */

/* ------------------------------------------------------------------ suites */

void core_tests(void);
void client_tests(void);
void link_tests(void);

#endif
