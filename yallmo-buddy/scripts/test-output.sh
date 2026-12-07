#!/bin/bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
command -v swiftc >/dev/null || { printf '%s\n' 'Swift is required for these checks. XCTest and full Xcode are not required.' >&2; exit 1; }
TEMP=$(mktemp -d "${TMPDIR:-/tmp}/yallmo-buddy-output-XXXXXX")
trap 'rm -rf "$TEMP"' EXIT
SOURCES=("$ROOT/Sources/YallmoBuddyCore/FocusedInputReadiness.swift")
if [[ $(uname -s) == Darwin ]]; then
  SOURCES+=("$ROOT/Sources/YallmoBuddy/TranscriptClipboard.swift")
fi
swiftc -swift-version 5 -parse-as-library "${SOURCES[@]}" "$ROOT/ui-tests/output/main.swift" -o "$TEMP/check-output"
"$TEMP/check-output"
