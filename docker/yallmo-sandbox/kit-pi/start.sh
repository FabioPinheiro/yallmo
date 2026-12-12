#!/usr/bin/env bash
# Validate only when Pi is launched; the workload shell works without a Pi profile.
set -euo pipefail
export PI_CODING_AGENT_DIR=/home/agent/.pi/agent
export PI_CLIPBOARD_OSC52="${PI_CLIPBOARD_OSC52:-1}"
export PLAYWRIGHT_BROWSERS_PATH=/opt/playwright-browsers
if [[ ! -f "$PI_CODING_AGENT_DIR/settings.json" || ! -f "$PI_CODING_AGENT_DIR/models.json" ]]; then
  printf 'Missing mounted Pi configuration. On the host, run python3 docker/yallmo-sandbox/kit-pi/prepare.py from the repository root to create missing files.\n' >&2
  exit 1
fi
# Support proxy-managed access, normal Pi logins, or both. A missing auth.json
# is valid before the first /login. When present, sbx-openai must retain its
# public sentinel: the host proxy owns that provider's actual OAuth credentials.
if [[ -f "$PI_CODING_AGENT_DIR/auth.json" ]] && ! jq -e '
    type == "object" and
    (if has("sbx-openai") then
      .["sbx-openai"] == {"type":"api_key","key":"oai-oat01-proxy-managed"}
    else true end)
  ' "$PI_CODING_AGENT_DIR/auth.json" >/dev/null 2>&1; then
  printf 'Expected a Pi auth.json object; if sbx-openai is configured, it must use the public OAuth sentinel. Other provider logins are allowed.\n' >&2
  exit 1
fi
exec /usr/local/bin/pi-cli "$@"
