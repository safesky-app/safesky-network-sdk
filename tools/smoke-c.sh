#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Builds the C library from its source tarball, the way a developer does: unpacks it, builds and
# installs it with HTTPS (libcurl) into an empty prefix, then compiles a program against the
# installed header with the flags of libssnet.pc and runs it. Checks the version, the User-Agent,
# HTTPS support, and that a client opens and closes.
#
#   tools/smoke-c.sh <version> <safesky-network-c-<version>.tar.gz>
#
# Needs a C compiler, make, libcurl with its headers, and pkg-config (or PKG_CONFIG naming another).
set -eu

version=$1
tarball=$(cd "$(dirname "$2")" && pwd)/$(basename "$2")
pkg_config=${PKG_CONFIG:-pkg-config}
work=$(mktemp -d "${TMPDIR:-/tmp}/safesky-network-smoke-XXXXXX")
trap 'rm -rf "$work"' EXIT
cd "$work"

tar xzf "$tarball"
src="safesky-network-c-$version"
[ -f "$src/Makefile" ] || { echo "$tarball does not unpack to $src/"; exit 1; }
for file in LICENSE NOTICE README.md CHANGELOG.md include/safesky_network.h libssnet.pc.in; do
  [ -f "$src/$file" ] || { echo "$file missing from the tarball"; exit 1; }
done

make -s -C "$src" lib SSN_WITH_CURL=1
make -s -C "$src" install SSN_WITH_CURL=1 PREFIX="$work/prefix" > /dev/null

cat > smoke.c <<EOF
#include <stdio.h>
#include <string.h>
#include <safesky_network.h>

int main(void) {
    ssn_options options;
    ssn_client *client = NULL;
    ssn_error err;
    if (strcmp(SSN_VERSION, "$version") != 0) { printf("SSN_VERSION %s\n", SSN_VERSION); return 1; }
    if (strcmp(SSN_USER_AGENT, "safesky-network-c/$version") != 0) { printf("SSN_USER_AGENT %s\n", SSN_USER_AGENT); return 1; }
    if (!ssn_https_available()) { printf("built without HTTPS\n"); return 1; }
    ssn_options_init(&options);
    if (ssn_client_new("ssn_test_unittest0000000000000000000000000000000000", &options, &client, &err) != SSN_OK) {
        printf("ssn_client_new: %s\n", err.message);
        return 1;
    }
    ssn_client_free(client);
    printf("import ok: %s\n", SSN_USER_AGENT);
    return 0;
}
EOF
export PKG_CONFIG_PATH="$work/prefix/lib/pkgconfig"
[ "$($pkg_config --modversion libssnet)" = "$version" ] || { echo "libssnet.pc says $($pkg_config --modversion libssnet)"; exit 1; }
# shellcheck disable=SC2046
${CC:-cc} -std=c99 -Wall -Wextra -Werror smoke.c $($pkg_config --cflags --libs libssnet) -o smoke
./smoke
