#!/bin/bash
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd -P)
APP=/Applications/YallmoBuddy.app
RUN_TESTS=false
OPEN_APP=true
usage() {
  printf '%s\n' 'Usage: upgrade-app.sh [--app /absolute/path/YallmoBuddy.app] [--test] [--no-open]' \
    'Quit every running copy of Buddy first. Builds, verifies, installs/upgrades, and opens the app.' \
    'Default location: /Applications/YallmoBuddy.app. Settings, history and Keychain are left untouched.' \
    'The previous app bundle is kept as a backup; the path is printed. No version numbers are incremented.'
}
while [[ $# -gt 0 ]]; do
  case "$1" in
    --app)
      if [[ $# -lt 2 || "$2" == --* ]]; then usage >&2; exit 2; fi
      APP=$2; shift 2 ;;
    --test) RUN_TESTS=true; shift ;;
    --no-open) OPEN_APP=false; shift ;;
    --help|-h) usage; exit 0 ;;
    *) printf 'Unknown argument: %s\n' "$1" >&2; usage >&2; exit 2 ;;
  esac
done
if [[ $(uname -s) != Darwin ]]; then
  printf '%s\n' 'Run this upgrade on macOS with Xcode Command Line Tools installed.' >&2; exit 1
fi
if [[ "$APP" != /* || "$(basename "$APP")" != YallmoBuddy.app ]]; then
  printf '%s\n' '--app must be an absolute path ending in /YallmoBuddy.app.' >&2; exit 2
fi
PARENT=$(dirname "$APP")
if [[ ! -d "$PARENT" || ! -w "$PARENT" ]]; then
  printf 'Destination folder must exist and be writable: %s\nChoose a writable location with --app; do not run the build using sudo.\n' "$PARENT" >&2
  exit 1
fi
PARENT=$(cd "$PARENT" && pwd -P)
APP="$PARENT/YallmoBuddy.app"
SOURCE="$ROOT/build/YallmoBuddy.app"
if [[ "$APP" == "$SOURCE" ]]; then
  printf '%s\n' 'For the build-folder copy, use scripts/build-app.sh directly. Choose another installation location for upgrades.' >&2
  exit 2
fi
require_app_stopped() {
  if pgrep -x YallmoBuddy >/dev/null 2>&1; then
    printf '%s\n' 'Quit YallmoBuddy using its Quit menu item before upgrading; closing its window is not enough.' \
      'No running process was stopped automatically.' >&2
    exit 1
  fi
}
check_destination() {
  if [[ -L "$APP" ]]; then
    printf 'Refusing to replace a symlink: %s\n' "$APP" >&2; exit 1
  fi
  if [[ -e "$APP" ]]; then
    local identifier
    identifier=$(plutil -extract CFBundleIdentifier raw -o - "$APP/Contents/Info.plist") || return 1
    if [[ "$identifier" != fmgp.yallmo.buddy ]]; then
      printf 'Refusing to replace a bundle that is not Yallmo Buddy: %s\n' "$APP" >&2; exit 1
    fi
  fi
}
for tool in pgrep plutil ditto codesign; do
  command -v "$tool" >/dev/null || { printf 'Required macOS tool is unavailable: %s\n' "$tool" >&2; exit 1; }
done
if "$OPEN_APP"; then command -v open >/dev/null || { printf '%s\n' 'The macOS open command is unavailable.' >&2; exit 1; }; fi
require_app_stopped
check_destination
LOCK="$PARENT/.YallmoBuddy-upgrade.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  printf 'Another upgrade owns %s. Wait for it to finish.\n' "$LOCK" >&2
  exit 1
fi
STAGE=""
HAD_PREVIOUS=false
PUBLISHED=false
COMMITTED=false
cleanup() {
  local result=$?
  trap - EXIT
  if [[ "$COMMITTED" == false && -n "$STAGE" ]]; then
    if [[ "$PUBLISHED" == true && -e "$APP" ]]; then
      mv "$APP" "$STAGE/rejected.app" || result=1
    fi
    if [[ "$HAD_PREVIOUS" == true && ! -e "$APP" ]]; then
      mv "$STAGE/previous.app" "$APP" || result=1
    fi
  fi
  if [[ -n "$STAGE" && -d "$STAGE" ]]; then
    if [[ -e "$STAGE/previous.app" ]]; then
      if [[ "$COMMITTED" == false ]]; then
        printf 'Rollback could not finish. Previous app preserved at: %s/previous.app\n' "$STAGE" >&2
        result=1
      fi
      # On success this directory is the retained backup, not disposable staging.
    else
      rm -rf "$STAGE" || result=1
    fi
  fi
  rmdir "$LOCK" || result=1
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
if "$RUN_TESTS"; then "$ROOT/scripts/build-app.sh" --test; else "$ROOT/scripts/build-app.sh"; fi
require_app_stopped
STAGE=$(mktemp -d "$PARENT/.YallmoBuddy-upgrade.XXXXXX")
STAGED_APP="$STAGE/YallmoBuddy.app"
# Copy to a fresh bundle on the destination filesystem, never over a published/mapped executable.
ditto "$SOURCE" "$STAGED_APP"
codesign --verify --strict --all-architectures --verbose=2 "$STAGED_APP"
IDENTIFIER=$(plutil -extract CFBundleIdentifier raw -o - "$STAGED_APP/Contents/Info.plist")
if [[ "$IDENTIFIER" != fmgp.yallmo.buddy ]]; then
  printf '%s\n' 'The built bundle does not have the expected Yallmo Buddy identity.' >&2; exit 1
fi
VERSION=$(plutil -extract CFBundleShortVersionString raw -o - "$STAGED_APP/Contents/Info.plist")
BUILD=$(plutil -extract CFBundleVersion raw -o - "$STAGED_APP/Contents/Info.plist")
require_app_stopped
check_destination
if [[ -e "$APP" ]]; then
  mv "$APP" "$STAGE/previous.app"
  HAD_PREVIOUS=true
fi
mv "$STAGED_APP" "$APP"
PUBLISHED=true
codesign --verify --strict --all-architectures --verbose=2 "$APP"
COMMITTED=true
printf '\nInstalled Yallmo Buddy · v%s (build %s)\nLocation: %s\n' "$VERSION" "$BUILD" "$APP"
if "$HAD_PREVIOUS"; then printf 'Previous app backup: %s/previous.app\n' "$STAGE"; fi
printf '%s\n' 'Settings, history and Keychain were left untouched. macOS may still request permission reapproval.'
if "$OPEN_APP"; then open "$APP"; fi
