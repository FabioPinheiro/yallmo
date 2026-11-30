#!/bin/bash
# Packaging-flow tests with stubbed Swift/Apple tools. Not a macOS signing/runtime test.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TEMP=$(mktemp -d "${TMPDIR:-/tmp}/yallmo-buddy-build-test-XXXXXX")
trap 'rm -rf "$TEMP"' EXIT
mkdir -p "$TEMP/bin" "$TEMP/product"
printf '%s\n' 'mock executable' > "$TEMP/product/YallmoBuddy"
cat > "$TEMP/bin/uname" <<'STUB'
#!/bin/bash
printf 'Darwin\n'
STUB
cat > "$TEMP/bin/pgrep" <<'STUB'
#!/bin/bash
[[ ${MOCK_APP_RUNNING:-0} == 1 || -e "$MOCK_RUNNING_MARKER" ]]
STUB
cat > "$TEMP/bin/swift" <<'STUB'
#!/bin/bash
printf 'swift %s\n' "$*" >> "$MOCK_LOG"
if [[ $1 == test && ${MOCK_TEST_FAILURE:-0} == 1 ]]; then
  printf "unable to resolve module dependency: 'XCTest'\n" >&2
  exit 1
fi
if [[ $1 == build && ${MOCK_BUILD_FAILURE:-0} == 1 ]]; then exit 1; fi
if [[ " $* " == *' --show-bin-path '* ]]; then printf '%s\n' "$MOCK_PRODUCT"; fi
STUB
cat > "$TEMP/bin/plutil" <<'STUB'
#!/bin/bash
printf 'plutil %s\n' "$*" >> "$MOCK_LOG"
STUB
cat > "$TEMP/bin/codesign" <<'STUB'
#!/bin/bash
printf 'codesign %s\n' "$*" >> "$MOCK_LOG"
target="${@: -1}"
if [[ $1 == --force ]]; then
  [[ ${MOCK_SIGN_FAILURE:-0} != 1 ]] || exit 1
  if [[ ${MOCK_START_DURING_SIGN:-0} == 1 ]]; then touch "$MOCK_RUNNING_MARKER"; fi
fi
if [[ $1 == --verify ]]; then
  if [[ "$target" == "$MOCK_DEST_APP" ]]; then
    [[ ${MOCK_FINAL_VERIFY_FAILURE:-0} != 1 ]] || exit 1
  else
    [[ ${MOCK_STAGED_VERIFY_FAILURE:-0} != 1 ]] || exit 1
  fi
fi
STUB
chmod +x "$TEMP/bin/"*
export PATH="$TEMP/bin:$PATH" MOCK_PRODUCT="$TEMP/product"
prepare() {
  CASE="$TEMP/$1"
  mkdir -p "$CASE/scripts" "$CASE/Resources"
  cp "$ROOT/scripts/build-app.sh" "$CASE/scripts/build-app.sh"
  cp "$ROOT/Resources/"* "$CASE/Resources/"
  export MOCK_LOG="$CASE/tools.log" MOCK_DEST_APP="$CASE/build/YallmoBuddy.app" MOCK_RUNNING_MARKER="$CASE/running"
}
old_bundle() {
  mkdir -p "$MOCK_DEST_APP/Contents/MacOS"
  printf '%s\n' 'previous executable' > "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy"
  # Keep an inode reference, analogous to an old process's mapped executable.
  ln "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy" "$CASE/old-executable-reference"
}
assert_old_untouched() {
  test "$(cat "$CASE/old-executable-reference")" = 'previous executable'
  test "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy" -ef "$CASE/old-executable-reference"
}
assert_cleanup() {
  test ! -e "$CASE/build/.package-lock"
  ! compgen -G "$CASE/build/.package-*" >/dev/null
}

prepare app-only
old_bundle
bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1
! grep -q '^swift test ' "$MOCK_LOG"
grep -q -- '--product YallmoBuddy -c release' "$MOCK_LOG"
test "$(cat "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy")" = 'mock executable'
test "$(cat "$CASE/old-executable-reference")" = 'previous executable'
test ! "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy" -ef "$CASE/old-executable-reference"
test ! "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy" -ef "$MOCK_PRODUCT/YallmoBuddy"
test ! -d "$CASE/build/Yallmo Buddy.app"
test -f "$MOCK_DEST_APP/Contents/Resources/YallmoBuddy.icns"
test "$(grep -c '^codesign --verify ' "$MOCK_LOG")" = 2
grep '^codesign --force ' "$MOCK_LOG" | grep -q '/.package-'
assert_cleanup

prepare with-tests
bash "$CASE/scripts/build-app.sh" --test > "$CASE/output.log" 2>&1
grep -q '^swift test ' "$MOCK_LOG"
test -f "$MOCK_DEST_APP/Contents/Info.plist"
assert_cleanup

prepare failed-tests
old_bundle
if MOCK_TEST_FAILURE=1 bash "$CASE/scripts/build-app.sh" --test > "$CASE/output.log" 2>&1; then exit 1; fi
! grep -q '^swift build ' "$MOCK_LOG"
grep -q 'normal app-only build does not require XCTest' "$CASE/output.log"
assert_old_untouched; assert_cleanup

prepare failed-build
old_bundle
if MOCK_BUILD_FAILURE=1 bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1; then exit 1; fi
! grep -q '^codesign ' "$MOCK_LOG"
assert_old_untouched; assert_cleanup

prepare failed-sign
old_bundle
if MOCK_SIGN_FAILURE=1 bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old_untouched; assert_cleanup

prepare failed-staged-verification
old_bundle
if MOCK_STAGED_VERIFY_FAILURE=1 bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old_untouched; assert_cleanup

prepare failed-final-verification
old_bundle
if MOCK_FINAL_VERIFY_FAILURE=1 bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old_untouched; assert_cleanup

prepare running-app
old_bundle
if MOCK_APP_RUNNING=1 bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1; then exit 1; fi
test ! -e "$MOCK_LOG"
assert_old_untouched

prepare app-started-during-build
old_bundle
if MOCK_START_DURING_SIGN=1 bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old_untouched; assert_cleanup

prepare concurrent-packager
old_bundle
mkdir "$CASE/build/.package-lock"
if bash "$CASE/scripts/build-app.sh" > "$CASE/output.log" 2>&1; then exit 1; fi
test ! -e "$MOCK_LOG"
test -d "$CASE/build/.package-lock"
assert_old_untouched
printf '%s\n' '10 packaging checks passed: fresh executable inode, staged signing, failure rollback, running-app guards, locking, optional tests. Swift/signing tools were mocked.'
