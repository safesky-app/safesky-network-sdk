#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Uses the Swift package from an empty package, the way a developer does: an executable that depends
# on SafeSkyNetwork, compiled in the Swift 6 language mode, checks the version and opens and closes a
# client.
#
#   tools/smoke-swift.sh <version> <path to the package>   before publication: the package from a folder
#   tools/smoke-swift.sh <version>                         after publication: the tag v<version> of
#                                                          https://github.com/safesky-app/safesky-network-swift
set -eu

version=$1
source=${2:-}
work=$(mktemp -d "${TMPDIR:-/tmp}/safesky-network-smoke-XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/Smoke/Sources/Smoke"
cd "$work/Smoke"

if [ -n "$source" ]; then
  dependency=".package(name: \"safesky-network-swift\", path: \"$source\")"
else
  dependency=".package(url: \"https://github.com/safesky-app/safesky-network-swift.git\", exact: \"$version\")"
fi

cat > Package.swift <<EOF
// swift-tools-version:6.0
import PackageDescription

let package = Package(
    name: "Smoke",
    platforms: [.macOS(.v12)],
    dependencies: [$dependency],
    targets: [
        .executableTarget(name: "Smoke", dependencies: [
            .product(name: "SafeSkyNetwork", package: "safesky-network-swift"),
        ]),
    ]
)
EOF

cat > Sources/Smoke/main.swift <<EOF
import Foundation
import SafeSkyNetwork

guard safeSkyNetworkVersion == "$version" else {
    print("safeSkyNetworkVersion \(safeSkyNetworkVersion)")
    exit(1)
}
let client = try SafeSkyNetworkClient(apiKey: "ssn_test_unittest0000000000000000000000000000000000")
await client.close()
print("import ok: safesky-network-swift/\(safeSkyNetworkVersion)")
EOF

swift build --quiet
swift run --skip-build Smoke
