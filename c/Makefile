# libssnet, the C library of the SafeSky Network API.
#
#   make lib                     the static library, UDP only (build/udp/libssnet.a)
#   make lib SSN_WITH_CURL=1     with HTTPS through libcurl (build/curl/libssnet.a)
#   make test [SSN_WITH_CURL=1]  builds and runs the tests
#   make examples [SSN_WITH_CURL=1]
#   make clean
#   make install PREFIX=/usr/local [SSN_WITH_CURL=1]
#
# The portable core alone (no heap, no OS) is build/<variant>/libssnet_core.a, made of src/ssn_sha256.c,
# src/ssn_core.c, src/ssn_codec.c and src/ssn_json.c: copy those four files and include/safesky_network.h
# into a firmware project instead.

CC ?= cc
SSN_WITH_CURL ?= 0
SSN_TEST_ZLIB ?= 1
PREFIX ?= /usr/local

WARNINGS = -Wall -Wextra -Werror -pedantic
CFLAGS ?= -O2
SSN_CFLAGS = -std=c99 $(WARNINGS) -Iinclude

ifeq ($(SSN_WITH_CURL),1)
VARIANT = curl
SSN_CFLAGS += -DSSN_WITH_CURL=1
LIBS = -lcurl -lpthread
else
VARIANT = udp
LIBS = -lpthread
endif

ifeq ($(SSN_TEST_ZLIB),1)
TEST_CFLAGS = -DSSN_TEST_ZLIB=1
TEST_LIBS = -lz
endif

BUILD = build/$(VARIANT)
CORE_SRC = src/ssn_sha256.c src/ssn_core.c src/ssn_codec.c src/ssn_json.c
CLIENT_SRC = src/ssn_gzip.c src/ssn_client.c
CORE_OBJ = $(CORE_SRC:src/%.c=$(BUILD)/%.o)
CLIENT_OBJ = $(CLIENT_SRC:src/%.c=$(BUILD)/%.o)
HEADERS = include/safesky_network.h src/ssn_internal.h

LIB = $(BUILD)/libssnet.a
CORE_LIB = $(BUILD)/libssnet_core.a
TESTS = $(BUILD)/ssn_tests
EXAMPLES = $(BUILD)/demo_circuit $(BUILD)/live_check

.PHONY: all lib test examples clean install

all: lib

lib: $(LIB) $(CORE_LIB)

$(BUILD)/%.o: src/%.c $(HEADERS)
	@mkdir -p $(BUILD)
	$(CC) $(SSN_CFLAGS) $(CFLAGS) -c $< -o $@

$(LIB): $(CORE_OBJ) $(CLIENT_OBJ)
	rm -f $@
	ar rcs $@ $^

$(CORE_LIB): $(CORE_OBJ)
	rm -f $@
	ar rcs $@ $^

$(TESTS): tests/test_main.c tests/test_core.c tests/test_client.c tests/test_link.c tests/harness.h $(LIB)
	$(CC) $(SSN_CFLAGS) $(CFLAGS) $(TEST_CFLAGS) -Isrc tests/test_main.c tests/test_core.c tests/test_client.c \
		tests/test_link.c $(LIB) $(LIBS) $(TEST_LIBS) $(LDFLAGS) -o $@

test: $(TESTS)
	./$(TESTS)

$(BUILD)/demo_circuit: examples/demo_circuit.c $(LIB)
	$(CC) $(SSN_CFLAGS) $(CFLAGS) $< $(LIB) $(LIBS) -lm $(LDFLAGS) -o $@

$(BUILD)/live_check: examples/live_check.c $(LIB)
	$(CC) $(SSN_CFLAGS) $(CFLAGS) $< $(LIB) $(LIBS) $(LDFLAGS) -o $@

examples: $(EXAMPLES)

install: lib
	mkdir -p $(DESTDIR)$(PREFIX)/include $(DESTDIR)$(PREFIX)/lib/pkgconfig
	cp include/safesky_network.h $(DESTDIR)$(PREFIX)/include/
	cp $(LIB) $(CORE_LIB) $(DESTDIR)$(PREFIX)/lib/
	sed -e 's|@PREFIX@|$(PREFIX)|' -e 's|@LIBS@|$(LIBS)|' libssnet.pc.in > $(DESTDIR)$(PREFIX)/lib/pkgconfig/libssnet.pc

clean:
	rm -rf build
