#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Uses the Java library from a new Maven project, the way a developer does: checks what the release
# holds (the library with its manifest, its licence files, its sources and javadoc jars, a pom with
# what Maven Central asks and no runtime dependency), then builds a new project that depends on it
# and runs a program that checks the version and opens and closes a client.
#
#   tools/smoke-java.sh <version> <folder written by mvn deploy (app/safesky/...)>   before publication
#   tools/smoke-java.sh <version>                                                     after: from Maven Central
set -eu

version=$1
source=${2:-}
work=$(mktemp -d "${TMPDIR:-/tmp}/safesky-network-smoke-XXXXXX")
trap 'rm -rf "$work"' EXIT
artifact=safesky-network-java

if [ -n "$source" ]; then
  dir="$source/app/safesky/$artifact/$version"
  for suffix in .jar -sources.jar -javadoc.jar .pom; do
    [ -f "$dir/$artifact-$version$suffix" ] || { echo "$artifact-$version$suffix is missing from $dir"; exit 1; }
  done
  listing=$(unzip -l "$dir/$artifact-$version.jar")
  for file in app/safesky/network/SafeSkyNetworkClient.class META-INF/LICENSE META-INF/NOTICE; do
    printf '%s' "$listing" | grep -q " $file\$" || { echo "$file missing from the jar"; exit 1; }
  done
  manifest=$(unzip -p "$dir/$artifact-$version.jar" META-INF/MANIFEST.MF | tr -d '\r')
  for expected in "Implementation-Version: $version" "Automatic-Module-Name: app.safesky.network"; do
    printf '%s' "$manifest" | grep -qF "$expected" || { echo "the manifest lacks $expected"; exit 1; }
  done
  unzip -l "$dir/$artifact-$version-sources.jar" | grep -q " app/safesky/network/SafeSkyNetworkClient.java\$" || { echo "the sources jar lacks the client"; exit 1; }
  unzip -l "$dir/$artifact-$version-javadoc.jar" | grep -q "/SafeSkyNetworkClient.html\$" || { echo "the javadoc jar lacks the client"; exit 1; }
  python3 - "$dir/$artifact-$version.pom" "$version" <<'EOF'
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
for dependency in pom.findall("m:dependencies/m:dependency", ns):
    if (dependency.findtext("m:scope", namespaces=ns) or "compile") != "test":
        problems.append("runtime dependency " + (dependency.findtext("m:artifactId", namespaces=ns) or "?"))
if problems: sys.exit("the pom: " + "; ".join(problems))
EOF
  repository="<repositories><repository><id>release</id><url>file://$source</url></repository></repositories>"
else
  repository=""
fi

cd "$work"
mkdir -p smoke/src/main/java
cat > smoke/pom.xml <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>smoke</groupId>
  <artifactId>smoke</artifactId>
  <version>1</version>
  <properties>
    <maven.compiler.release>11</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>
  $repository
  <dependencies>
    <dependency>
      <groupId>app.safesky</groupId>
      <artifactId>$artifact</artifactId>
      <version>$version</version>
    </dependency>
  </dependencies>
</project>
EOF
cat > smoke/src/main/java/Smoke.java <<EOF
import app.safesky.network.SafeSkyNetworkClient;

public class Smoke {
    public static void main(String[] args) throws Exception {
        if (!SafeSkyNetworkClient.VERSION.equals("$version")) {
            System.out.println("Version " + SafeSkyNetworkClient.VERSION);
            System.exit(1);
        }
        try (SafeSkyNetworkClient client = SafeSkyNetworkClient.builder("ssn_test_unittest0000000000000000000000000000000000").build()) {
        }
        System.out.println("import ok: safesky-network-java/" + SafeSkyNetworkClient.VERSION);
    }
}
EOF
cd smoke
# A local repository of its own: the library must come from the release, never from ~/.m2.
mvn -B -ntp -q -Dmaven.repo.local="$work/m2" compile dependency:build-classpath -Dmdep.outputFile=classpath.txt > build.log 2>&1 || { cat build.log; exit 1; }
java -cp "target/classes:$(cat classpath.txt)" Smoke
