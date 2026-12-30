#!/usr/bin/env bash
set -euo pipefail

# SBX forwards to eth0, but Roam accepts local HTTP owner links only on loopback.
# Bind just the SBX interface, not docker0 or a wildcard. Keep hostIP local in sbxenv.yaml.
address=$(node -p 'require("node:os").networkInterfaces().eth0?.find(a => a.family === "IPv4")?.address ?? ""')
if [[ -z "$address" ]]; then
  echo 'Pi Roam: no SBX IPv4 address on eth0.' >&2
  exit 1
fi

# Seed Roam from the public kit template, never the mounted CLI credentials.
# Publish a complete file only once; existing Roam config (including JSONC) is user-owned.
config=${XDG_CONFIG_HOME:-$HOME/.config}/pi/server/default
if [[ ! -e "$config/models.json" && ! -L "$config/models.json" ]]; then
  (
    umask 077
    mkdir -p "$config"
    tmp=$(mktemp "$config/.models.XXXXXX")
    trap 'rm -f "$tmp"' EXIT
    jq -e '.providers["sbx-openai"] | select(.models | length > 0) |
      {providers: {"sbx-openai": (. + {apiKey: "oai-oat01-proxy-managed"})}}' \
      /usr/local/share/kit-pi/models.json > "$tmp"
    mv -nT "$tmp" "$config/models.json"
  )
fi

pi-roam login --link --host 127.0.0.1 --port 8799
echo 'Keep this terminal open for browser access. Ctrl-C stops forwarding; pi-roam stop shuts down Roam.' >&2
exec socat "TCP4-LISTEN:8799,bind=$address,reuseaddr,fork" TCP4:127.0.0.1:8799
