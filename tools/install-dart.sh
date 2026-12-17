#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Installs a Dart SDK on a Linux x64 runner from Google's Dart archive, the source dart.dev
# downloads from, checks it against the SHA-256 the archive publishes beside it, and puts its bin
# folder on the PATH of the next steps. In place of a third party setup action: the SDK workflows
# run GitHub's own actions only.
#
#   tools/install-dart.sh 3.0.7     a given stable release (the lowest the package supports)
#   tools/install-dart.sh latest    the latest stable release
set -eu

version=$1
archive=https://storage.googleapis.com/dart-archive/channels/stable/release
if [ "$version" = latest ]; then
  version=$(curl -fsS "$archive/latest/VERSION" | python3 -c 'import json,sys; print(json.load(sys.stdin)["version"])')
fi
dir=${RUNNER_TEMP:-${TMPDIR:-/tmp}}/dart-$version
mkdir -p "$dir"
cd "$dir"
zip=dartsdk-linux-x64-release.zip
curl -fsSO "$archive/$version/sdk/$zip"
expected=$(curl -fsS "$archive/$version/sdk/$zip.sha256sum" | cut -d' ' -f1)
actual=$(sha256sum "$zip" | cut -d' ' -f1)
if [ "$expected" != "$actual" ]; then
  echo "Dart $version: the archive's SHA-256 is $actual, the published one $expected"; exit 1
fi
unzip -q "$zip"
rm "$zip"
"$dir/dart-sdk/bin/dart" --version
if [ -n "${GITHUB_PATH:-}" ]; then echo "$dir/dart-sdk/bin" >> "$GITHUB_PATH"; fi
