#!/bin/bash
set -euo pipefail
umask 077
[[ "$(id -u)" == 1000 ]] || { printf 'Expected agent UID 1000\n' >&2; exit 1; }
[[ "${YALLMO_SBX_OPENAI_ACCESS_TOKEN:-}" == oai-oat01-proxy-managed &&
   "${YALLMO_SBX_OPENAI_REFRESH_TOKEN:-}" == oai-ort01-proxy-managed ]] || exit 1
case "${1:-}" in
  bundle) exec /usr/local/bin/sbt --server -no-server 'server/bundle' ;;
  run) exec /usr/local/bin/sbt --server -no-server \
    "server/run --storage \"$PWD/yallmo-storage\" --config \"$PWD/yallmo.yaml\" --workspace \"$PWD\" --port 8080" ;;
  *) exit 2 ;;
esac
