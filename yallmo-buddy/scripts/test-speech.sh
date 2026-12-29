#!/bin/bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
command -v swiftc >/dev/null || { printf '%s\n' 'Swift is required for these checks. XCTest and full Xcode are not required.' >&2; exit 1; }
TEMP=$(mktemp -d "${TMPDIR:-/tmp}/yallmo-buddy-speech-XXXXXX")
trap 'rm -rf "$TEMP"' EXIT
swiftc -swift-version 5 "$ROOT/Sources/YallmoBuddyCore/SpeechProtocol.swift" \
  "$ROOT/Sources/YallmoBuddyCore/SpeechLookaheadBuffer.swift" \
  "$ROOT/ui-tests/speech/main.swift" -o "$TEMP/check-speech"
"$TEMP/check-speech"
