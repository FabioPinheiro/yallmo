#!/bin/sh
set -eu

# Keep xtables' lock on the only writable filesystem.
export XTABLES_LOCKFILE=/run/firewall/xtables.lock
rm -f /run/firewall/ready

# Install deny-by-default rules BEFORE resolving the host or marking readiness.
# Loopback belongs to this isolated namespace, not to the macOS host. It also
# carries Docker's embedded DNS (127.0.0.11, with Docker-managed port translation).
iptables-restore <<'RULES'
*filter
:INPUT DROP [0:0]
:FORWARD DROP [0:0]
:OUTPUT DROP [0:0]
-A INPUT -i lo -j ACCEPT
-A INPUT -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
-A OUTPUT -o lo -j ACCEPT
-A OUTPUT -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
COMMIT
RULES

# No IPv6 egress bypass. Fail startup if IPv6 rules cannot be installed.
ip6tables-restore <<'RULES'
*filter
:INPUT DROP [0:0]
:FORWARD DROP [0:0]
:OUTPUT DROP [0:0]
-A INPUT -i lo -j ACCEPT
-A OUTPUT -o lo -j ACCEPT
COMMIT
RULES

# Resolve once per firewall startup. Use only IPv4 answers; fail if none remain.
# A changed Docker Desktop host address requires recreating this project.
host_ips="$(dig +short +time=2 +tries=3 @127.0.0.11 host.docker.internal A | awk '
  /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$/ {
    n = split($0, octets, ".")
    valid = (n == 4)
    for (i = 1; i <= n; i++) if (octets[i] > 255) valid = 0
    if (valid) print
  }
')"
if [ -z "$host_ips" ]; then
  echo >&2 "Cannot resolve host.docker.internal to IPv4; refusing to start tunnel"
  exit 1
fi

for host_ip in $host_ips; do
  # Host origins: these are the ONLY allowed host destination ports/protocol.
  iptables -A OUTPUT -d "$host_ip/32" -p tcp \
    -m multiport --dports 8080,15173 -j ACCEPT
  echo "Allowed host origins: $host_ip TCP 8080,15173"
done

# Cloudflare Tunnel's documented global edge ranges, port 7844 only.
# QUIC uses UDP; HTTP/2 fallback uses TCP. No general Internet/HTTPS egress.
# https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/configure-tunnels/tunnel-with-firewall/
for edge in 198.41.192.0/24 198.41.200.0/24; do
  iptables -A OUTPUT -d "$edge" -p udp --dport 7844 -j ACCEPT
  iptables -A OUTPUT -d "$edge" -p tcp --dport 7844 -j ACCEPT
done

touch /run/firewall/ready
echo 'Firewall ready: all other non-loopback egress is blocked (IPv4 and IPv6)'
# Remain the owner of the network namespace. Rules persist if this process exits
# while cloudflared still shares the namespace; there is no permissive cleanup.
exec sleep infinity
