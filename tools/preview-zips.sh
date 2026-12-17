#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Builds the preview zips of the mobile libraries, for a partner who tests them before they are published
# (SafeSky-Network-API-Libraries-Release-SPEC-V1.md, section 13). Runs the tests first; stops at the first failure.
#
#   sdk/tools/preview-zips.sh [<output folder>]      default: deliverables/ at the root of the repository
#
#   safesky-network-android-<version>.zip   a local Maven repository (safesky-maven/: the core and the Android
#                                           library, with POMs and sources), INSTALL.md, README, CHANGELOG, LICENSE
#   safesky-network-swift-<version>.zip     the Swift package source (safesky-network-swift/), INSTALL.md
#
# Needs the Android SDK (ANDROID_HOME, or ~/Library/Android/sdk), Gradle, Swift and zip.
set -eu

SDK="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$SDK/../deliverables}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

KOTLIN_VERSION="$(node "$SDK/tools/release.mjs" version kotlin)"
SWIFT_VERSION="$(node "$SDK/tools/release.mjs" version swift)"
node "$SDK/tools/release.mjs" check kotlin
node "$SDK/tools/release.mjs" check swift

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# ---------------------------------------------------------------- Android
echo "▶ Kotlin and Android $KOTLIN_VERSION: tests, then the local Maven repository"
(
  cd "$SDK/kotlin"
  rm -rf build/safesky-maven
  gradle --console=plain -q test publishAllPublicationsToPreviewRepository
)
[ -f "$SDK/kotlin/build/safesky-maven/app/safesky/safesky-network-android/$KOTLIN_VERSION/safesky-network-android-$KOTLIN_VERSION.aar" ] \
  || { echo "the Android library is missing from the Maven repository (no Android SDK?)" >&2; exit 1; }

A="$WORK/safesky-network-android-$KOTLIN_VERSION"
mkdir -p "$A"
cp -R "$SDK/kotlin/build/safesky-maven" "$A/safesky-maven"
find "$A/safesky-maven" -name 'maven-metadata*' -o -name '*.md5' -o -name '*.sha256' -o -name '*.sha512' | xargs rm -f
cp "$SDK/kotlin/README.md" "$SDK/kotlin/CHANGELOG.md" "$SDK/kotlin/LICENSE" "$SDK/kotlin/NOTICE" "$A/"
cat > "$A/INSTALL.md" <<EOF
# SafeSky Network API for Android, $KOTLIN_VERSION (preview)

This zip holds a local Maven repository with two libraries, until they are on Maven Central:

* \`app.safesky:safesky-network-android:$KOTLIN_VERSION\`, the Android library (Android 7 and later), and
* \`app.safesky:safesky-network-kotlin:$KOTLIN_VERSION\`, the core it depends on, fetched with it.

## Install

1. Copy the folder \`safesky-maven\` into your project, next to \`settings.gradle.kts\`.
2. Add it to your repositories, in \`settings.gradle.kts\`:

   \`\`\`kotlin
   dependencyResolutionManagement {
       repositories {
           google()
           mavenCentral()
           maven { url = uri("safesky-maven") }
       }
   }
   \`\`\`

3. Add the library to your app module:

   \`\`\`kotlin
   dependencies {
       implementation("app.safesky:safesky-network-android:$KOTLIN_VERSION")
   }
   \`\`\`

When the libraries are on Maven Central, remove the \`maven { url = uri("safesky-maven") }\` line: nothing else changes.

## Use

\`README.md\` is the full documentation, also on the SafeSky Network Developer Portal (Libraries, Kotlin). Read
the Android section first: attach the client to the network of the phone with
\`AndroidNetwork.attach(applicationContext, client)\`, and read **What stays yours** (a foreground service of
type \`location\` in flight, a position at every fix, the link state shown to the pilot).

An app that keeps its own UDP socket uses \`Datagrams\` instead (README, **Your own socket**): it signs and
encodes each position and reads the replies, and the app does the rest of the link itself.

Your sandbox key (\`ssn_test_\`) comes from the SafeSky Team, separately from this zip. Keep it out of the code
you commit.

## Feedback

Send the SafeSky Team what you see, with the version above: the link states your app went through (from a
\`LinkObserver\`), the warnings, and the phone and Android version. \`CHANGELOG.md\` lists what is in this version.
EOF

# ---------------------------------------------------------------- Swift
echo "▶ Swift $SWIFT_VERSION: tests, then the package source"
( cd "$SDK/swift" && swift test > "$WORK/swift-test.log" 2>&1 ) || { tail -30 "$WORK/swift-test.log" >&2; exit 1; }
grep -E 'Executed [0-9]+ tests' "$WORK/swift-test.log" | tail -1

S="$WORK/safesky-network-swift-$SWIFT_VERSION"
P="$S/safesky-network-swift"
mkdir -p "$P"
# Tracked files and new files not ignored (so an uncommitted source is not left out): no build output, no local state.
( cd "$SDK/swift" && git ls-files -z --cached --others --exclude-standard | xargs -0 -I{} sh -c 'mkdir -p "$1/$(dirname "{}")" && cp "{}" "$1/{}"' _ "$P" )
cat > "$S/INSTALL.md" <<EOF
# SafeSky Network API for iOS, $SWIFT_VERSION (preview)

This zip holds the Swift package \`SafeSkyNetwork\` (iOS 15, macOS 12, watchOS 8, tvOS 15), until it is published.

## Install

1. Copy the folder \`safesky-network-swift\` next to your Xcode project.
2. In Xcode, choose File, then Add Package Dependencies, then Add Local, and select that folder.
3. Add the product \`SafeSkyNetwork\` to your app target.

Or, in a \`Package.swift\`:

\`\`\`swift
dependencies: [
    .package(path: "../safesky-network-swift"),
],
targets: [
    .target(name: "MyApp", dependencies: [
        .product(name: "SafeSkyNetwork", package: "safesky-network-swift"),
    ]),
]
\`\`\`

When the package is published, replace the local folder with its address: nothing else changes.

## Use

\`safesky-network-swift/README.md\` is the full documentation, also on the SafeSky Network Developer Portal
(Libraries, Swift). The client watches the network itself; read **What stays yours** (the location background
mode, a position at every fix, the link state shown to the pilot).

An app that keeps its own UDP connection uses \`Datagrams\` instead (README, **Your own socket**): it signs and
encodes each position and reads the replies, and the app does the rest of the link itself.

Your sandbox key (\`ssn_test_\`) comes from the SafeSky Team, separately from this zip. Keep it out of the code
you commit.

## Feedback

Send the SafeSky Team what you see, with the version above: the link states your app went through (from a
\`LinkObserver\`), the warnings, and the device and iOS version. \`CHANGELOG.md\` lists what is in this version.
EOF

# ---------------------------------------------------------------- Zips
rm -f "$OUT"/safesky-network-android-*.zip "$OUT"/safesky-network-swift-*.zip "$OUT"/safesky-network-kotlin-*.zip
( cd "$WORK" && zip -qr "$OUT/safesky-network-android-$KOTLIN_VERSION.zip" "safesky-network-android-$KOTLIN_VERSION" )
( cd "$WORK" && zip -qr "$OUT/safesky-network-swift-$SWIFT_VERSION.zip" "safesky-network-swift-$SWIFT_VERSION" )
ls -la "$OUT"/safesky-network-*.zip
