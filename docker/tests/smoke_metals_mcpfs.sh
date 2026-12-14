#!/usr/bin/env bash
# Opt-in live FUSE smoke test. Run inside a fresh sandbox with fuse@1 approved.
# Uses an empty temporary workspace; never imports or runs the repository build.
set -euo pipefail
for tool in mcpfs-metals metals-mcp fusermount3 mountpoint timeout; do
  command -v "$tool" >/dev/null || { echo "Missing command: $tool" >&2; exit 1; }
done
# Fail before creating a mount that the installed helper cannot unmount.
if [[ ! -r /etc/mtab ]]; then
  echo 'Missing/unreadable /etc/mtab: rebuild the MCPFS kit or ask an administrator to restore /etc/mtab -> /proc/self/mounts before mounting.' >&2
  exit 1
fi
root="$(mktemp -d "${TMPDIR:-/tmp}/metals-mcpfs-smoke.XXXXXXXX")"
pid=''
cleanup() {
  local status=$?
  trap - EXIT INT TERM
  if mountpoint -q -- "$root/mount"; then
    if ! fusermount3 -u -- "$root/mount"; then
      # Do not delete/traverse the still-mounted tree, but stop our own child.
      if [[ -n "$pid" ]]; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
      fi
      echo "Could not unmount $root/mount; leaving temporary files for inspection." >&2
      echo "After repairing the reported error, run: fusermount3 -u -- '$root/mount'" >&2
      exit 1
    fi
  fi
  if [[ -n "$pid" ]]; then
    # timeout forwards TERM to its child process group; bound stuck server shutdown.
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  fi
  if [[ $status != 0 ]]; then cat "$root/server.log" >&2 || true; fi
  rm -rf -- "$root"
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir "$root/workspace" "$root/mount"
metals-mcp --version
# Use private sibling directories outside the source tree, with no build to execute.
timeout --signal=TERM --kill-after=5s 90s \
  mcpfs-metals "$root/workspace" "$root/mount" > "$root/server.log" 2>&1 &
pid=$!
for ((i=0; i<120; i++)); do
  mountpoint -q -- "$root/mount" && break
  if ! kill -0 "$pid" 2>/dev/null; then
    echo 'MCPFS exited before mounting.' >&2; exit 1
  fi
  sleep 0.5
done
mountpoint -q -- "$root/mount" || { echo 'Timed out waiting for FUSE mount.' >&2; exit 1; }
ls "$root/mount/tools"
test -r "$root/mount/tools/compile-module"
test -x "$root/mount/tools/list-modules"
timeout 10s "$root/mount/tools/compile-module" --help
# A successful call on an empty workspace should simply report no build targets.
timeout 15s "$root/mount/tools/list-modules" '{}' > "$root/result"
cat "$root/result"
printf '\n'
fusermount3 -u -- "$root/mount"
wait "$pid"
pid=''
echo 'PASS: Metals catalog discovery, tool help, tool invocation and clean unmount via MCPFS.'
