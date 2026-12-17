#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Uses the Go library from an empty module, the way a developer does, and checks that it builds,
# reports its version and that a client opens and closes.
#
#   tools/smoke-go.sh <version> <path to the module>   before publication: the module from a folder
#   tools/smoke-go.sh <version>                        after publication: go get through the Go proxy
#
# Without a path, the module comes from GOPROXY (proxy.golang.org by default), checked against the
# checksum database: what a developer gets.
set -eu

version=$1
source=${2:-}
module=safesky-network.com/sdk/go
work=$(mktemp -d "${TMPDIR:-/tmp}/safesky-network-smoke-XXXXXX")
trap 'rm -rf "$work"' EXIT
cd "$work"

go mod init smoke > /dev/null 2>&1
if [ -n "$source" ]; then
  go mod edit -require="$module@v$version" -replace="$module=$source"
else
  go get "$module@v$version"
fi

cat > main.go <<EOF
package main

import (
	"fmt"
	"os"

	safeskynetwork "$module"
)

func main() {
	if safeskynetwork.Version != "$version" {
		fmt.Println("Version", safeskynetwork.Version)
		os.Exit(1)
	}
	client, err := safeskynetwork.NewClient("ssn_test_unittest0000000000000000000000000000000000")
	if err != nil {
		fmt.Println("NewClient:", err)
		os.Exit(1)
	}
	if err := client.Close(); err != nil {
		fmt.Println("Close:", err)
		os.Exit(1)
	}
	fmt.Println("import ok: safesky-network-go/" + safeskynetwork.Version)
}
EOF
go mod tidy
go vet ./...
go run .
