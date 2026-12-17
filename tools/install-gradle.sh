#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Installs a Gradle release from services.gradle.org, checks it against the SHA-256 published
# beside it, and puts its bin folder on the PATH of the next steps. In place of a third party setup
# action: the SDK workflows run GitHub's own actions only. The Kotlin build names the version it
# is tested with; the runner's own Gradle may be newer than the Kotlin plugin supports.
#
#   tools/install-gradle.sh 8.10
set -eu

version=$1
distributions=https://services.gradle.org/distributions
dir=${RUNNER_TEMP:-${TMPDIR:-/tmp}}/gradle-install-$version
mkdir -p "$dir"
cd "$dir"
zip=gradle-$version-bin.zip
curl -fsSL -o "$zip" "$distributions/$zip"
expected=$(curl -fsSL "$distributions/$zip.sha256" | cut -d' ' -f1)
actual=$(sha256sum "$zip" | cut -d' ' -f1)
if [ "$expected" != "$actual" ]; then
  echo "Gradle $version: the archive's SHA-256 is $actual, the published one $expected"; exit 1
fi
unzip -q -o "$zip"
rm "$zip"
"$dir/gradle-$version/bin/gradle" --version
if [ -n "${GITHUB_PATH:-}" ]; then echo "$dir/gradle-$version/bin" >> "$GITHUB_PATH"; fi
