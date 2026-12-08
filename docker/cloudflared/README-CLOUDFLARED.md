# Port-restricted Cloudflare Tunnel for the macOS sandbox

Run this Compose project **on the macOS host**, using Docker Desktop, not inside
SBX. Start the sandbox and its services separately. Host mappings stay as declared
in [`sbxenv.yaml`](../../sbxenv.yaml):

| Service | Allowed host TCP port | Sandbox port | Cloudflare origin URL |
| --- | --- | --- | --- |
| Yallmo server | 8080 | 8080 | `http://host.docker.internal:8080` |
| Vite development server | 15173 | 5173 | `http://host.docker.internal:15173` |

## Enforced network restrictions

Compose runs two containers sharing **one isolated network namespace**:

- **`firewall`** installs deny-by-default IPv4/IPv6 rules. It alone has `NET_ADMIN`.
- **`cloudflared`** starts only after the firewall is ready. It runs non-root,
  without any Linux capabilities, and cannot change the rules.

The only permitted non-loopback outbound traffic is:

| Destination | Protocol / port | Purpose |
| --- | --- | --- |
| IPv4 address(es) resolved for `host.docker.internal` at startup | TCP 8080, 15173 | The two sandbox services |
| Cloudflare edge ranges `198.41.192.0/24`, `198.41.200.0/24` | UDP/TCP 7844 | QUIC tunnel / HTTP/2 fallback |

Loopback inside this namespace is allowed, including Docker's embedded DNS at
`127.0.0.11`; it is **not the Mac's localhost**. Reply traffic is allowed for
established IPv4 connections. All other non-loopback traffic is dropped, including
other host ports, other LAN/container addresses, general Internet HTTPS, and IPv6.
No host ports are published; neither container uses host networking or mounts the
Docker socket. A changed Cloudflare route **cannot bypass** these firewall rules.

The required Cloudflare/DNS exceptions mean this is not literally a two-port-only
Internet connection: those exceptions are necessary to operate a tunnel. Optional
Cloudflare features needing additional destinations (such as external HTTPS
lookups) will fail closed. The global edge ranges follow
[Cloudflare's tunnel firewall requirements](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/configure-tunnels/tunnel-with-firewall/);
review the rules if Cloudflare changes them.

These restrictions apply to the connector, not to the macOS host or SBX as a whole.
Anyone with Docker-administrator access can change the deployment/firewall. An
allowed origin could also expose other resources itself; this is a destination-port
firewall, not an HTTP-path or application-permissions policy.

## Configure Cloudflare

1. Create a remotely managed Cloudflare Tunnel and obtain its connector token.
2. Add **only two published application routes**, using your own public hostnames
   (for example `yallmo.example.com` and `dev.example.com`) and the origin URLs above.
3. Protect **both hostnames with Cloudflare Access policies before starting the
   connector**, especially the development server. Keep Yallmo authentication enabled.
   A tunnel provides connectivity; it does not itself authenticate visitors.

Do not change the SBX host bindings from `127.0.0.1` to `0.0.0.0` to expose the tunnel.

## Start from the repository root

```bash
# Replace the placeholder locally; never commit the real value.
export CLOUDFLARED_TUNNEL_TOKEN='your-cloudflare-tunnel-token'
docker compose -f docker/cloudflared/compose.yaml up -d --build
unset CLOUDFLARED_TUNNEL_TOKEN
```

To avoid placing the token in shell history, use a hidden prompt instead of the
assignment above. In **Bash**:

```bash
read -r -s -p 'Cloudflare tunnel token: ' CLOUDFLARED_TUNNEL_TOKEN; printf '\n'
export CLOUDFLARED_TUNNEL_TOKEN
docker compose -f docker/cloudflared/compose.yaml up -d --build
unset CLOUDFLARED_TUNNEL_TOKEN
```

The host variable `CLOUDFLARED_TUNNEL_TOKEN` is passed as **`TUNNEL_TOKEN`** inside
cloudflared, the name its CLI actually expects. Compose rejects a missing/empty
token. It is not written to a repository file or command arguments. Docker
administrators can still inspect container environment variables, and `docker
compose config` can render the secret: do not share that output. Unsetting the
shell variable does not remove it from an already-created container.

**After restarting Docker Desktop, run `up -d` again with the token set.** Automatic
restart is deliberately disabled for cloudflared: Docker's restart policies do not
honor Compose health dependencies on daemon startup, which could otherwise let the
connector start in a fresh namespace before the firewall rules are installed.
Use Compose `up`, not a direct `docker start` of the connector. If the connector
exits, restart it via Compose as well. If the firewall process exits while the
connector is running, its rules remain in their shared namespace.

Compose also interpolates the file for management commands, so set/export the token
again before using them (then unset it when finished):

```bash
docker compose -f docker/cloudflared/compose.yaml ps
docker compose -f docker/cloudflared/compose.yaml logs --tail 50 firewall cloudflared
docker compose -f docker/cloudflared/compose.yaml down
```

For an update, export the real token again, run `docker compose -f
docker/cloudflared/compose.yaml pull cloudflared`, then `docker compose -f
docker/cloudflared/compose.yaml up -d --build`. Recreate both containers with
`up -d --build --force-recreate` if Docker Desktop's host IP changes. The connector
uses `latest`, matching the original `docker run` command; pin a digest if needed.

## Verify

First check the origins on your Mac:

```bash
curl -I http://127.0.0.1:8080
curl -I http://127.0.0.1:15173
```

Then inspect the installed rules (with the token exported for Compose):

```bash
docker compose -f docker/cloudflared/compose.yaml exec firewall iptables -S OUTPUT
docker compose -f docker/cloudflared/compose.yaml exec firewall ip6tables -S OUTPUT
```

Both OUTPUT policies must be `DROP`. Only the IPv4 rules have non-loopback
exceptions. You can test connections from the **restricted namespace** using the
firewall container's `nc` (a failed connection times out rather than being rejected):

```bash
# Allowed, provided the service is running:
docker compose -f docker/cloudflared/compose.yaml exec firewall \
  sh -c 'printf "HEAD / HTTP/1.0\r\n\r\n" | nc -w 3 host.docker.internal 8080'
# Blocked, even if a service is listening on host port 18080:
docker compose -f docker/cloudflared/compose.yaml exec firewall \
  nc -w 3 host.docker.internal 18080
```

For a meaningful negative test, first confirm the forbidden port responds from the
Mac or an unrestricted container. A closed port alone does not prove a firewall.
The automated live test creates listening mock origins for both allowed ports and
a forbidden port, checks an unrestricted baseline, then probes the shared namespace:

```bash
python3 -m unittest docker.tests.test_cloudflared -v
YALLMO_RUN_DOCKER_NETWORK_TESTS=1 python3 -m unittest docker.tests.test_cloudflared -v
```

Host-loopback forwarding depends on Docker Desktop settings/version; a healthy
firewall does not guarantee that the host origins are reachable. If Vite rejects
the public hostname, allow **your exact hostname** in its server configuration;
do not disable host checking globally. Neither that frontend configuration nor
Cloudflare DNS/Access/routes is provisioned by this Compose file.
