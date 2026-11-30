#!/bin/bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
command -v swiftc >/dev/null || { printf '%s\n' 'Swift is required for these checks. XCTest and full Xcode are not required.' >&2; exit 1; }
TEMP=$(mktemp -d "${TMPDIR:-/tmp}/yallmo-buddy-gesture-XXXXXX")
trap 'rm -rf "$TEMP"' EXIT
swiftc -swift-version 5 "$ROOT/Sources/YallmoBuddyCore/PushToTalkGesture.swift" "$ROOT/ui-tests/gesture/main.swift" -o "$TEMP/check-gesture"
"$TEMP/check-gesture"
