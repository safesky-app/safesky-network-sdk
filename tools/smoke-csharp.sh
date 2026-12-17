#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Uses the C# package from a new console app, the way a developer does: checks what the package holds
# (the library for net10.0 with its XML documentation, README, NOTICE, the Apache-2.0 licence
# expression, the repository and its commit, no dependency), then adds it to a new console app, builds
# it with warnings as errors and runs a program that checks the version and opens and closes a client.
#
#   tools/smoke-csharp.sh <version> <folder holding SafeSky.Network.<version>.nupkg>   before publication
#   tools/smoke-csharp.sh <version>                                                    after: from nuget.org
set -eu

version=$1
source=${2:-}
work=$(mktemp -d "${TMPDIR:-/tmp}/safesky-network-smoke-XXXXXX")
trap 'rm -rf "$work"' EXIT

if [ -n "$source" ]; then
  package="$source/SafeSky.Network.$version.nupkg"
  [ -f "$package" ] || { echo "$package is missing"; exit 1; }
  [ -f "$source/SafeSky.Network.$version.snupkg" ] || { echo "the symbols package is missing"; exit 1; }
  listing=$(unzip -l "$package")
  for file in lib/net10.0/SafeSky.Network.dll lib/net10.0/SafeSky.Network.xml README.md NOTICE; do
    printf '%s' "$listing" | grep -q " $file\$" || { echo "$file missing from the package"; exit 1; }
  done
  nuspec=$(unzip -p "$package" SafeSky.Network.nuspec)
  for expected in "<version>$version</version>" '<license type="expression">Apache-2.0</license>' \
                  'url="https://github.com/safesky-app/safesky-network-sdk"' 'commit="'; do
    printf '%s' "$nuspec" | grep -qF "$expected" || { echo "the nuspec lacks $expected"; exit 1; }
  done
  if printf '%s' "$nuspec" | grep -q "<dependency "; then echo "the package has dependencies"; exit 1; fi
  feed="<add key=\"local\" value=\"$source\" />"
else
  feed='<add key="nuget.org" value="https://api.nuget.org/v3/index.json" />'
fi

cd "$work"
cat > NuGet.config <<EOF
<?xml version="1.0" encoding="utf-8"?>
<configuration>
  <packageSources>
    <clear />
    $feed
  </packageSources>
</configuration>
EOF
export DOTNET_NOLOGO=1 DOTNET_CLI_TELEMETRY_OPTOUT=1
dotnet new console --name Smoke --output Smoke --framework net10.0 > /dev/null
cd Smoke
dotnet add package SafeSky.Network --version "$version" > /dev/null
cat > Program.cs <<EOF
using SafeSky.Network;

string found = SafeSkyNetworkClient.Version;
if (found != "$version")
{
    Console.WriteLine("Version " + found);
    return 1;
}
await using (var client = new SafeSkyNetworkClient("ssn_test_unittest0000000000000000000000000000000000"))
{
}
Console.WriteLine("import ok: safesky-network-csharp/" + SafeSkyNetworkClient.Version);
return 0;
EOF
dotnet build -c Release -warnaserror -nologo -v quiet > build.log 2>&1 || { cat build.log; exit 1; }
dotnet run -c Release --no-build
