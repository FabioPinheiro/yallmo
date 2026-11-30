#!/bin/bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
RUN_TESTS=false
case "${1:-}" in
  "") ;;
  --test) RUN_TESTS=true ;;
  --help|-h)
    printf '%s\n' 'Usage: build-app.sh [--test]' \
      'Builds build/YallmoBuddy.app. Quit all running copies before rebuilding.' \
      'Tests are optional and run only with --test; XCTest may require full Xcode.'
    exit 0 ;;
  *) printf 'Unknown argument: %s\nUsage: build-app.sh [--test]\n' "$1" >&2; exit 2 ;;
esac
if [[ $# -gt 1 ]]; then printf '%s\n' 'Usage: build-app.sh [--test]' >&2; exit 2; fi
if [[ $(uname -s) != Darwin ]]; then
  printf '%s\n' 'Build this native app on macOS 14+ with Xcode Command Line Tools (xcode-select --install).' >&2
  exit 1
fi
command -v swift >/dev/null || { printf '%s\n' 'Swift is required to build, not to run the resulting app.' >&2; exit 1; }
require_app_stopped() {
  if pgrep -x YallmoBuddy >/dev/null 2>&1; then
    printf '%s\n' 'Quit YallmoBuddy using its Quit menu item before rebuilding; closing the window is not enough.' \
      'No running process was stopped automatically.' >&2
    exit 1
  fi
}
require_app_stopped
BUILD="$ROOT/build"
APP="$BUILD/YallmoBuddy.app"
LOCK="$BUILD/.package-lock"
mkdir -p "$BUILD"
if ! mkdir "$LOCK" 2>/dev/null; then
  printf '%s\n' 'Another packaging operation owns build/.package-lock. Wait for it to finish.' \
    'If an earlier build was forcibly killed, remove that empty lock only after confirming no build is running.' >&2
  exit 1
fi
STAGE=""
HAD_PREVIOUS=false
PUBLISHED=false
COMMITTED=false
cleanup() {
  local result=$?
  trap - EXIT
  # Roll back publication failures without rewriting either executable in place.
  if [[ "$COMMITTED" == false && -n "$STAGE" ]]; then
    if [[ "$PUBLISHED" == true && -e "$APP" ]]; then
      mv "$APP" "$STAGE/rejected.app" || result=1
    fi
    if [[ "$HAD_PREVIOUS" == true && ! -e "$APP" ]]; then
      mv "$STAGE/previous.app" "$APP" || result=1
    fi
  fi
  if [[ -n "$STAGE" && -d "$STAGE" ]]; then
    if [[ "$COMMITTED" == false && -e "$STAGE/previous.app" ]]; then
      printf 'Rollback could not finish. Previous bundle preserved at: %s\n' "$STAGE/previous.app" >&2
      result=1
    else
      # Only our mktemp-owned staging directory is removed, never the installed app or user history.
      rm -rf "$STAGE" || result=1
    fi
  fi
  rmdir "$LOCK" || result=1
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
if "$RUN_TESTS"; then
  if ! swift test --package-path "$ROOT"; then
    printf '%s\n' 'Tests failed; no new app bundle was created.' \
      'If XCTest cannot be resolved, select a full Xcode installation for tests.' \
      'A normal app-only build does not require XCTest: rerun without --test.' >&2
    exit 1
  fi
fi
# Select only the executable product: packaging must not build XCTest targets.
swift build --package-path "$ROOT" --product YallmoBuddy -c release
BIN=$(swift build --package-path "$ROOT" --product YallmoBuddy -c release --show-bin-path)
STAGE=$(mktemp -d "$BUILD/.package-XXXXXX")
STAGED_APP="$STAGE/YallmoBuddy.app"
mkdir -p "$STAGED_APP/Contents/MacOS" "$STAGED_APP/Contents/Resources"
# Always copy to a fresh inode. Never overwrite or re-sign a published/mapped executable.
cp "$BIN/YallmoBuddy" "$STAGED_APP/Contents/MacOS/YallmoBuddy"
cp "$ROOT/Resources/Info.plist" "$STAGED_APP/Contents/Info.plist"
cp "$ROOT/Resources/YallmoBuddy.icns" "$STAGED_APP/Contents/Resources/YallmoBuddy.icns"
plutil -lint "$STAGED_APP/Contents/Info.plist"
IDENTITY=${YALLMO_BUDDY_SIGN_IDENTITY:--}
codesign --force --options runtime --sign "$IDENTITY" \
  --entitlements "$ROOT/Resources/YallmoBuddy.entitlements" "$STAGED_APP"
codesign --verify --strict --all-architectures --verbose=2 "$STAGED_APP"
require_app_stopped
if [[ -e "$APP" ]]; then
  mv "$APP" "$STAGE/previous.app"
  HAD_PREVIOUS=true
fi
mv "$STAGED_APP" "$APP"
PUBLISHED=true
# Moving the complete signed bundle must not change any sealed bytes.
codesign --verify --strict --all-architectures --verbose=2 "$APP"
COMMITTED=true
printf '\nBuilt: %s\nOpen with: open "%s"\n' "$APP" "$APP"
printf '%s\n' 'Local development build; no Apple notarization or installation was performed.' \
  'Optional: move the whole bundle to /Applications/YallmoBuddy.app before granting permissions. Keep that path stable.'
