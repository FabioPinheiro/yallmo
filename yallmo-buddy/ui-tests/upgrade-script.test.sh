#!/bin/bash
# Installer-flow tests with mocked macOS/build tools. Never touches /Applications or a real user's data.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TEMP=$(mktemp -d "${TMPDIR:-/tmp}/yallmo-buddy-upgrade-test.XXXXXX")
trap 'rm -rf "$TEMP"' EXIT
mkdir -p "$TEMP/bin"
cat > "$TEMP/bin/uname" <<'STUB'
#!/bin/bash
printf 'Darwin\n'
STUB
cat > "$TEMP/bin/pgrep" <<'STUB'
#!/bin/bash
[[ ${MOCK_APP_RUNNING:-0} == 1 || -e "$MOCK_RUNNING_MARKER" ]]
STUB
cat > "$TEMP/bin/plutil" <<'STUB'
#!/bin/bash
set -e
file="${@: -1}"
[[ -f "$file" ]] || exit 1
value=$(sed -n "s|.*<key>$2</key><string>\([^<]*\)</string>.*|\1|p" "$file")
[[ -n "$value" ]] || exit 1
printf '%s\n' "$value"
STUB
cat > "$TEMP/bin/ditto" <<'STUB'
#!/bin/bash
printf 'ditto %s\n' "$*" >> "$MOCK_LOG"
cp -R "$1" "$2"
[[ ${MOCK_COPY_FAILURE:-0} != 1 ]] || exit 1
if [[ ${MOCK_START_DURING_COPY:-0} == 1 ]]; then touch "$MOCK_RUNNING_MARKER"; fi
STUB
cat > "$TEMP/bin/codesign" <<'STUB'
#!/bin/bash
printf 'codesign %s\n' "$*" >> "$MOCK_LOG"
target="${@: -1}"
if [[ "$target" == "$MOCK_DEST_APP" ]]; then
  [[ ${MOCK_FINAL_VERIFY_FAILURE:-0} != 1 ]] || exit 1
else
  [[ ${MOCK_STAGE_VERIFY_FAILURE:-0} != 1 ]] || exit 1
fi
STUB
cat > "$TEMP/bin/open" <<'STUB'
#!/bin/bash
printf 'open %s\n' "$*" >> "$MOCK_LOG"
[[ ${MOCK_OPEN_FAILURE:-0} != 1 ]]
STUB
chmod +x "$TEMP/bin/"*
export PATH="$TEMP/bin:$PATH"
prepare() {
  CASE="$TEMP/$1"
  mkdir -p "$CASE/scripts" "$CASE/install dir" "$CASE/new-app/Contents/MacOS"
  cp "$ROOT/scripts/upgrade-app.sh" "$CASE/scripts/upgrade-app.sh"
  cat > "$CASE/new-app/Contents/Info.plist" <<'PLIST'
<?xml version="1.0"?><plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>fmgp.yallmo.buddy</string>
<key>CFBundleShortVersionString</key><string>0.2.0</string>
<key>CFBundleVersion</key><string>2</string>
</dict></plist>
PLIST
  printf '%s\n' 'new executable' > "$CASE/new-app/Contents/MacOS/YallmoBuddy"
  cat > "$CASE/scripts/build-app.sh" <<'STUB'
#!/bin/bash
set -euo pipefail
printf 'build %s\n' "$*" >> "$MOCK_LOG"
[[ ${MOCK_BUILD_FAILURE:-0} != 1 ]] || exit 1
root=$(cd "$(dirname "$0")/.." && pwd)
mkdir -p "$root/build"
cp -R "$root/new-app" "$root/build/YallmoBuddy.app"
STUB
  chmod +x "$CASE/scripts/build-app.sh"
  export MOCK_LOG="$CASE/tools.log" MOCK_DEST_APP="$CASE/install dir/YallmoBuddy.app" MOCK_RUNNING_MARKER="$CASE/running"
  printf '%s\n' 'user settings and history' > "$CASE/user-data"
}
old_bundle() {
  cp -R "$CASE/new-app" "$MOCK_DEST_APP"
  printf '%s\n' 'old executable' > "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy"
  ln "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy" "$CASE/old-reference"
}
upgrade() { bash "$CASE/scripts/upgrade-app.sh" --app "$MOCK_DEST_APP" "$@"; }
assert_old() {
  test "$(cat "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy")" = 'old executable'
  test "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy" -ef "$CASE/old-reference"
}
assert_clean() {
  ! compgen -G "$CASE/install dir/.YallmoBuddy-upgrade.*" >/dev/null
  test "$(cat "$CASE/user-data")" = 'user settings and history'
}
assert_new() {
  test "$(cat "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy")" = 'new executable'
  test ! "$MOCK_DEST_APP/Contents/MacOS/YallmoBuddy" -ef "$CASE/build/YallmoBuddy.app/Contents/MacOS/YallmoBuddy"
  grep -q 'Installed Yallmo Buddy · v0.2.0 (build 2)' "$CASE/output.log"
  test ! -e "$CASE/install dir/.YallmoBuddy-upgrade.lock"
  test "$(cat "$CASE/user-data")" = 'user settings and history'
}

prepare upgrade
old_bundle
upgrade > "$CASE/output.log" 2>&1
assert_new
backup=$(sed -n 's/^Previous app backup: //p' "$CASE/output.log")
test "$backup/Contents/MacOS/YallmoBuddy" -ef "$CASE/old-reference"
test "$(cat "$CASE/old-reference")" = 'old executable'
grep -Fxq "open $MOCK_DEST_APP" "$MOCK_LOG"
test "$(grep -c '^codesign ' "$MOCK_LOG")" = 2

prepare first-install
upgrade > "$CASE/output.log" 2>&1
assert_new; assert_clean
! grep -q 'Previous app backup:' "$CASE/output.log"

prepare no-open
upgrade --no-open > "$CASE/output.log" 2>&1
assert_new; assert_clean
! grep -q '^open ' "$MOCK_LOG"

prepare optional-tests
upgrade --test > "$CASE/output.log" 2>&1
assert_new; assert_clean
grep -Fxq 'build --test' "$MOCK_LOG"

prepare running
old_bundle
if MOCK_APP_RUNNING=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old; assert_clean
test ! -e "$MOCK_LOG"

prepare build-failure
old_bundle
if MOCK_BUILD_FAILURE=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old; assert_clean
! grep -q '^ditto ' "$MOCK_LOG"

prepare copy-failure
old_bundle
if MOCK_COPY_FAILURE=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old; assert_clean
! grep -q '^open ' "$MOCK_LOG"

prepare stage-verification-failure
old_bundle
if MOCK_STAGE_VERIFY_FAILURE=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old; assert_clean

prepare final-verification-failure
old_bundle
if MOCK_FINAL_VERIFY_FAILURE=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old; assert_clean
! grep -q '^open ' "$MOCK_LOG"

prepare first-install-verification-failure
if MOCK_FINAL_VERIFY_FAILURE=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
test ! -e "$MOCK_DEST_APP"
assert_clean

prepare started-during-copy
old_bundle
if MOCK_START_DURING_COPY=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old; assert_clean

prepare locked
old_bundle
mkdir "$CASE/install dir/.YallmoBuddy-upgrade.lock"
if upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old
test -d "$CASE/install dir/.YallmoBuddy-upgrade.lock"
test ! -e "$MOCK_LOG"

prepare wrong-app
old_bundle
sed 's/fmgp.yallmo.buddy/example.unrelated/' "$MOCK_DEST_APP/Contents/Info.plist" > "$CASE/info"
cp "$CASE/info" "$MOCK_DEST_APP/Contents/Info.plist"
if upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
assert_old; assert_clean
test ! -e "$MOCK_LOG"

prepare symlink
ln -s "$CASE/new-app" "$MOCK_DEST_APP"
if upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
test -L "$MOCK_DEST_APP"
assert_clean
test ! -e "$MOCK_LOG"

prepare launch-failure
old_bundle
if MOCK_OPEN_FAILURE=1 upgrade > "$CASE/output.log" 2>&1; then exit 1; fi
# Failure to launch does not undo a successfully verified installation.
assert_new
backup=$(sed -n 's/^Previous app backup: //p' "$CASE/output.log")
test "$backup/Contents/MacOS/YallmoBuddy" -ef "$CASE/old-reference"

prepare invalid-arguments
if upgrade --unknown > "$CASE/output.log" 2>&1; then exit 1; fi
if upgrade --app > "$CASE/output.log" 2>&1; then exit 1; fi
if upgrade --app relative/YallmoBuddy.app > "$CASE/output.log" 2>&1; then exit 1; fi
assert_clean
test ! -e "$MOCK_LOG"

prepare build-destination
mkdir "$CASE/build"
if upgrade --app "$CASE/build/YallmoBuddy.app" > "$CASE/output.log" 2>&1; then exit 1; fi
assert_clean
test ! -e "$MOCK_LOG"

printf '%s\n' '17 upgrade checks passed: install/replace, backup, rollback, fresh inodes, launch, optional tests, locks, running-app guards and destination checks. Build/macOS tools were mocked.'
