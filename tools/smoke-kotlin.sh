#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Uses the Kotlin library, and the Android library on top of it, from new Gradle projects, the way a
# developer does: checks what the release holds (the core with its manifest and its licence files,
# the Android library as an AAR that depends on the core at the same version, the sources and
# javadoc jars of both, poms with what Maven Central asks), builds a new Kotlin/JVM project that
# depends on the core and runs a program that checks the version and opens and closes a client, and,
# where the Android SDK is (ANDROID_HOME), builds a new Android library module that depends on the
# Android library, so both resolve as a developer's build resolves them.
#
#   tools/smoke-kotlin.sh <version> <folder written by Gradle's bundle repository (app/safesky/...)>   before publication
#   tools/smoke-kotlin.sh <version>                                                                     after: from Maven Central
set -eu

version=$1
source=${2:-}
work=$(mktemp -d "${TMPDIR:-/tmp}/safesky-network-smoke-XXXXXX")
trap 'rm -rf "$work"' EXIT
core=safesky-network-kotlin
android=safesky-network-android

check_pom() {
  python3 - "$1" "$2" "$3" <<'EOF'
import sys, xml.etree.ElementTree as ET
ns = {"m": "http://maven.apache.org/POM/4.0.0"}
pom = ET.parse(sys.argv[1]).getroot()
text = lambda path: (pom.findtext(path, namespaces=ns) or "").strip()
problems = []
if text("m:version") != sys.argv[2]: problems.append("version " + text("m:version"))
for path in ["m:name", "m:description", "m:url", "m:licenses/m:license/m:name", "m:licenses/m:license/m:url",
             "m:developers/m:developer/m:name", "m:scm/m:url", "m:scm/m:connection", "m:scm/m:developerConnection"]:
    if not text(path): problems.append(path.replace("m:", "") + " is empty")
if "Apache License" not in text("m:licenses/m:license/m:name"): problems.append("licence " + text("m:licenses/m:license/m:name"))
allowed = set(sys.argv[3].split(","))
for dependency in pom.findall("m:dependencies/m:dependency", ns):
    if (dependency.findtext("m:scope", namespaces=ns) or "compile") == "test": continue
    coordinate = "%s:%s:%s" % tuple(dependency.findtext("m:" + f, namespaces=ns) for f in ("groupId", "artifactId", "version"))
    if coordinate not in allowed: problems.append("dependency " + coordinate)
if problems: sys.exit(sys.argv[1].rsplit("/", 1)[-1] + ": " + "; ".join(problems))
EOF
}

if [ -n "$source" ]; then
  dir="$source/app/safesky/$core/$version"
  for suffix in .jar -sources.jar -javadoc.jar .pom .module; do
    [ -f "$dir/$core-$version$suffix" ] || { echo "$core-$version$suffix is missing from $dir"; exit 1; }
  done
  listing=$(unzip -l "$dir/$core-$version.jar")
  for file in app/safesky/network/Client.class META-INF/LICENSE META-INF/NOTICE; do
    printf '%s' "$listing" | grep -q " $file\$" || { echo "$file missing from the jar"; exit 1; }
  done
  unzip -p "$dir/$core-$version.jar" META-INF/MANIFEST.MF | tr -d '\r' | grep -qF "Implementation-Version: $version" || { echo "the manifest lacks Implementation-Version: $version"; exit 1; }
  unzip -l "$dir/$core-$version-sources.jar" | grep -q " app/safesky/network/Client.kt\$" || { echo "the sources jar lacks the client"; exit 1; }
  unzip -l "$dir/$core-$version-javadoc.jar" | grep -q " index.html\$" || { echo "the javadoc jar lacks its page"; exit 1; }
  # The Kotlin standard library is the only runtime dependency of the core.
  stdlib=$(python3 -c 'import re,sys; print(re.search(r"<artifactId>kotlin-stdlib</artifactId>\s*<version>([^<]+)", open(sys.argv[1]).read()).group(1))' "$dir/$core-$version.pom")
  check_pom "$dir/$core-$version.pom" "$version" "org.jetbrains.kotlin:kotlin-stdlib:$stdlib"

  dir="$source/app/safesky/$android/$version"
  for suffix in .aar -sources.jar -javadoc.jar .pom .module; do
    [ -f "$dir/$android-$version$suffix" ] || { echo "$android-$version$suffix is missing from $dir"; exit 1; }
  done
  listing=$(unzip -l "$dir/$android-$version.aar")
  for file in classes.jar AndroidManifest.xml; do
    printf '%s' "$listing" | grep -q " $file\$" || { echo "$file missing from the AAR"; exit 1; }
  done
  unzip -p "$dir/$android-$version.aar" classes.jar > "$work/classes.jar"
  unzip -l "$work/classes.jar" | grep -q " app/safesky/network/android/AndroidNetwork.class\$" || { echo "AndroidNetwork missing from the AAR"; exit 1; }
  unzip -l "$dir/$android-$version-sources.jar" | grep -q "/AndroidNetwork.kt\$" || { echo "the Android sources jar lacks AndroidNetwork"; exit 1; }
  # The Android library depends on the core at its own version, and on nothing else.
  check_pom "$dir/$android-$version.pom" "$version" "app.safesky:$core:$version,org.jetbrains.kotlin:kotlin-stdlib:$stdlib"
  repository="maven { url = uri(\"file://$source\") }"
else
  repository=""
fi

cd "$work"
mkdir -p jvm/src/main/kotlin
cat > jvm/settings.gradle.kts <<EOF
pluginManagement {
    repositories { gradlePluginPortal(); mavenCentral() }
}
rootProject.name = "smoke"
EOF
cat > jvm/build.gradle.kts <<EOF
plugins {
    kotlin("jvm") version "1.9.24"
    application
}
repositories {
    $repository
    mavenCentral()
}
dependencies {
    implementation("app.safesky:$core:$version")
}
// Java 8 bytecode, as the library: a plain JDK on the machine, whatever its version, builds it.
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}
kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
}
application {
    mainClass.set("SmokeKt")
}
EOF
cat > jvm/src/main/kotlin/Smoke.kt <<EOF
import app.safesky.network.Client
import app.safesky.network.VERSION
import kotlin.system.exitProcess

fun main() {
    if (VERSION != "$version") {
        println("Version \$VERSION")
        exitProcess(1)
    }
    Client("ssn_test_unittest0000000000000000000000000000000000").use { }
    println("import ok: safesky-network-kotlin/\$VERSION")
}
EOF
(cd jvm && gradle --console=plain -q run > build.log 2>&1 || { cat build.log; exit 1; }; cat build.log | grep -v "^$")

if [ -n "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" ]; then
  # A new Android library module that depends on the Android library: resolves the AAR and the core.
  mkdir -p android/lib/src/main
  cat > android/settings.gradle.kts <<EOF
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories {
        $repository
        google()
        mavenCentral()
    }
}
rootProject.name = "smoke-android"
include(":lib")
EOF
  cat > android/build.gradle.kts <<EOF
plugins {
    id("com.android.library") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
EOF
  cat > android/lib/build.gradle.kts <<EOF
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "smoke.lib"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
}
dependencies {
    implementation("app.safesky:$android:$version")
}
EOF
  mkdir -p android/lib/src/main/kotlin/smoke/lib
  cat > android/lib/src/main/kotlin/smoke/lib/Smoke.kt <<EOF
package smoke.lib

import android.content.Context
import app.safesky.network.Client
import app.safesky.network.android.AndroidNetwork

object Smoke {
    fun attach(context: Context, client: Client): AndroidNetwork = AndroidNetwork.attach(context, client)
}
EOF
  printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android" />\n' > android/lib/src/main/AndroidManifest.xml
  (cd android && gradle --console=plain -q :lib:assembleRelease > build.log 2>&1 || { cat build.log; exit 1; })
  echo "android ok: safesky-network-android/$version resolves from a new Android library module"
else
  echo "android skipped: no Android SDK (ANDROID_HOME), the AAR was checked without a build"
fi
