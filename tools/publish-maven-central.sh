#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Publishes a Maven repository folder to Maven Central through the Central Portal's publisher API,
# in place of a publishing plugin: signs every file with the release key, writes the checksums,
# zips the folder in the Maven repository layout and uploads it as one deployment that the portal
# validates and publishes on its own (publishingType AUTOMATIC). The decision to publish is taken
# before, by the approval of the environment that holds the secrets.
#
#   tools/publish-maven-central.sh <folder> <deployment name> <artifactId:version>...
#
# The folder is what `mvn deploy -DaltDeploymentRepository=bundle::file://...` or Gradle's
# publishing to a local repository wrote: app/safesky/<artifactId>/<version>/... with the pom, the
# library, its sources and javadoc jars. The coordinates name what the folder holds; one already
# on Maven Central is taken out of the bundle (a version there never changes), so rerunning after a
# failure is safe. When every coordinate is already published, nothing is uploaded.
#
# Environment: MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD (a Central Portal user token),
# MAVEN_GPG_PRIVATE_KEY (the ASCII armoured private key) and MAVEN_GPG_PASSPHRASE. None is printed.
# MAVEN_CENTRAL_DRY_RUN=1 signs, checks and zips without talking to the portal (a rehearsal with any key).
set -euo pipefail

folder=$1
name=$2
shift 2
coordinates=("$@")
namespace=app.safesky
portal=https://central.sonatype.com/api/v1/publisher

dry_run=${MAVEN_CENTRAL_DRY_RUN:-}
for variable in MAVEN_CENTRAL_USERNAME MAVEN_CENTRAL_PASSWORD MAVEN_GPG_PRIVATE_KEY MAVEN_GPG_PASSPHRASE; do
  if [ -z "${!variable:-}" ]; then
    echo "::error::the secret $variable is missing (environment maven of the mirror)"; exit 1
  fi
done
[ -d "$folder/${namespace//.//}" ] || { echo "$folder holds no $namespace folder"; exit 1; }
[ ${#coordinates[@]} -gt 0 ] || { echo "give the artifactId:version pairs the folder holds"; exit 1; }

work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/maven-central-XXXXXX")
chmod 700 "$work"
trap 'rm -rf "$work"' EXIT
# The token goes to curl through a file, never on a command line.
printf 'Authorization: Bearer %s\n' "$(printf '%s:%s' "$MAVEN_CENTRAL_USERNAME" "$MAVEN_CENTRAL_PASSWORD" | base64 | tr -d '\n')" > "$work/auth"
chmod 600 "$work/auth"

published() {
  [ -z "$dry_run" ] || return 1
  curl -fsS -H @"$work/auth" "$portal/published?namespace=$namespace&name=$1&version=$2" \
    | python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("published") is True else 1)'
}

pending=0
for coordinate in "${coordinates[@]}"; do
  artifact=${coordinate%%:*}
  version=${coordinate#*:}
  dir="$folder/${namespace//.//}/$artifact/$version"
  if published "$artifact" "$version"; then
    echo "$namespace:$artifact:$version is already on Maven Central"
    rm -rf "$dir"
    continue
  fi
  [ -d "$dir" ] || { echo "$dir is missing from the folder"; exit 1; }
  for suffix in .pom .jar -sources.jar -javadoc.jar; do
    file="$dir/$artifact-$version$suffix"
    if [ "$suffix" = .jar ] && [ ! -f "$file" ] && [ -f "$dir/$artifact-$version.aar" ]; then continue; fi
    [ -f "$file" ] || { echo "$file is missing: Maven Central wants the pom, the library, its sources and its javadoc"; exit 1; }
  done
  pending=$((pending + 1))
done
if [ "$pending" -eq 0 ]; then echo "nothing to publish"; exit 0; fi

# Repository metadata belongs to the registry, not to a deployment.
find "$folder" -name 'maven-metadata.xml*' -delete
# Empty folders left by a coordinate taken out.
find "$folder" -type d -empty -delete

export GNUPGHOME="$work/gnupg"
mkdir -m 700 "$GNUPGHOME"
printf '%s' "$MAVEN_GPG_PRIVATE_KEY" | gpg --batch --quiet --import
fingerprint=$(gpg --batch --list-secret-keys --with-colons | awk -F: '/^fpr/ { print $10; exit }')
[ -n "$fingerprint" ] || { echo "::error::MAVEN_GPG_PRIVATE_KEY holds no secret key"; exit 1; }
echo "signing with ${fingerprint:24}"

# One detached ASCII signature and the md5 and sha1 checksums for every file of the deployment.
while IFS= read -r -d '' file; do
  case "$file" in *.asc|*.md5|*.sha1|*.sha256|*.sha512) continue ;; esac
  rm -f "$file.asc"
  printf '%s' "$MAVEN_GPG_PASSPHRASE" | gpg --batch --quiet --pinentry-mode loopback --passphrase-fd 0 \
    --local-user "$fingerprint" --armor --detach-sign --output "$file.asc" "$file"
  md5sum "$file" | cut -d' ' -f1 > "$file.md5"
  sha1sum "$file" | cut -d' ' -f1 > "$file.sha1"
  sha256sum "$file" | cut -d' ' -f1 > "$file.sha256"
  sha512sum "$file" | cut -d' ' -f1 > "$file.sha512"
done < <(find "$folder" -type f -print0)

bundle="$work/bundle.zip"
(cd "$folder" && zip -qr "$bundle" .)
echo "deployment $name:"
(cd "$folder" && find . -type f ! -name '*.asc' ! -name '*.md5' ! -name '*.sha*' | sort | sed 's|^\./|  |')
if [ -n "$dry_run" ]; then
  # Every signature verifies with the public half, every file has its checksums.
  while IFS= read -r -d '' file; do
    case "$file" in *.asc|*.md5|*.sha1|*.sha256|*.sha512) continue ;; esac
    gpg --batch --quiet --verify "$file.asc" "$file" 2> /dev/null || { echo "$file: its signature does not verify"; exit 1; }
    [ "$(cat "$file.sha1")" = "$(sha1sum "$file" | cut -d' ' -f1)" ] || { echo "$file: wrong sha1"; exit 1; }
  done < <(find "$folder" -type f -print0)
  echo "dry run: $(unzip -l "$bundle" | tail -1 | awk '{print $2}') files in the bundle, nothing uploaded"
  exit 0
fi

encoded_name=$(python3 -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$name")
deployment=$(curl -fsS -H @"$work/auth" -H 'User-Agent: safesky-network-sdk release' \
  -F "bundle=@$bundle;type=application/octet-stream" \
  "$portal/upload?name=$encoded_name&publishingType=AUTOMATIC")
[ -n "$deployment" ] || { echo "::error::the Central Portal returned no deployment id"; exit 1; }
echo "uploaded: deployment $deployment"

# The portal validates the bundle (signatures against the key servers, checksums, the pom, the
# sources and javadoc jars), then publishes it. Usually a few minutes.
previous=""
for i in $(seq 1 120); do
  answer=$(curl -fsS -X POST -H @"$work/auth" -H 'User-Agent: safesky-network-sdk release' "$portal/status?id=$deployment")
  state=$(printf '%s' "$answer" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("deploymentState", ""))')
  if [ "$state" != "$previous" ]; then echo "$(date -u +%H:%M:%S) $state"; previous=$state; fi
  case "$state" in
    PUBLISHED)
      printf '%s' "$answer" | python3 -c 'import json,sys; [print("  " + p) for p in json.load(sys.stdin).get("purls", [])]'
      exit 0 ;;
    FAILED)
      echo "::error::the Central Portal refused deployment $deployment"
      printf '%s\n' "$answer" | python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin).get("errors", {}), indent=2))'
      echo "Open https://central.sonatype.com/publishing/deployments to read the validation; a failed deployment is dropped there."
      exit 1 ;;
  esac
  sleep 10
done
echo "::error::deployment $deployment is still $previous after 20 minutes: look at https://central.sonatype.com/publishing/deployments"
exit 1
