#!/bin/bash
# Validate the existing workspace paths as agent; never read/copy the YAML or
# create a replacement storage directory. Host-mount UID views may differ.
set -euo pipefail
umask 077
[[ "$(id -u)" == 1000 ]] || { printf 'Expected agent UID 1000\n' >&2; exit 1; }
source /usr/local/libexec/coursier-env.sh
if [[ ! -f "$1/yallmo.yaml" || ! -r "$1/yallmo.yaml" ]]; then
  printf 'Expected readable existing configuration: %s/yallmo.yaml\n' "$1" >&2
  exit 1
fi
if [[ ! -d "$1/yallmo-storage" ]]; then
  printf 'Expected existing storage directory: %s/yallmo-storage\n' "$1" >&2
  exit 1
fi
mkdir -p -- /home/agent/.sbt/boot "$1/yallmo-storage/logs"
for path in /var/cache/coursier/1000 /home/agent/.sbt/boot "$1/yallmo-storage" "$1/yallmo-storage/logs"; do
  if [[ ! -d "$path" || ! -r "$path" || ! -w "$path" || ! -x "$path" ]]; then
    printf 'Not a readable/writable/searchable agent directory: %s\n' "$path" >&2
    exit 1
  fi
done
# These are private local caches, not host-mounted application data.
for cache in /var/cache/coursier/1000 /home/agent/.sbt/boot; do
  if [[ -L "$cache" || "$(stat -c %u -- "$cache")" != 1000 ]]; then
    printf 'Private cache must be a non-symlink owned by agent UID 1000: %s\n' "$cache" >&2
    exit 1
  fi
done
