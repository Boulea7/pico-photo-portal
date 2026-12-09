#!/bin/sh
set -eu
ios_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
check_binary=$(mktemp "${TMPDIR:-/tmp}/photoportal-ios-check.XXXXXXXX")
trap 'rm -f "$check_binary"' EXIT
xcrun swiftc -parse-as-library -o "$check_binary" \
  "$ios_dir/App/NearbyInvitation.swift" "$ios_dir/Shared/Relay.swift" "$ios_dir/Shared/PhotoPreparation.swift" "$ios_dir/Tests/NativeChecks.swift"
node "$ios_dir/Tests/RelayFixture.mjs" "$check_binary"
