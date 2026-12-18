#!/usr/bin/env bash
# Disposable loopback-only OpenSSH fixture. Never reads SSH config or existing keys, and uses no host mounts.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
fixture=$(mktemp -d /tmp/yallmo-docker-ssh.XXXXXX)
name="yallmo-ssh-smoke-$$"
cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  docker network rm "$name" >/dev/null 2>&1 || true
  docker image rm "$name" >/dev/null 2>&1 || true
  rm -rf "$fixture"
  # The thin client keeps `set` overrides across commands. Never leave a deleted fixture in subsequent tests.
  if [[ ${configured:-} == yes ]]; then
    sbt 'set server / Test / envVars -= "YALLMO_TEST_DOCKER_SSH_TARGET"' >/dev/null
  fi
}
trap cleanup EXIT INT TERM
ssh-keygen -q -t ed25519 -N '' -f "$fixture/identity"
cp "$fixture/identity.pub" "$fixture/authorized_keys"
printf '*\n!Dockerfile\n!authorized_keys\n' > "$fixture/.dockerignore"
cat > "$fixture/Dockerfile" <<'EOF'
FROM alpine:3.21
RUN apk add --no-cache openssh bash coreutils && adduser -D runner && passwd -d runner && mkdir /workspace
COPY authorized_keys /authorized_keys
RUN chmod 644 /authorized_keys
CMD ["/bin/sh", "-c", "mkdir -p /run/sshd; ssh-keygen -q -t ed25519 -N '' -f /run/host_key; exec /usr/sbin/sshd -D -e -h /run/host_key -o PidFile=/run/sshd.pid -o PasswordAuthentication=no -o KbdInteractiveAuthentication=no -o AuthenticationMethods=publickey -o AuthorizedKeysFile=/authorized_keys -o AllowUsers=runner"]
EOF
docker build -t "$name" "$fixture"
docker network create --opt com.docker.network.bridge.enable_icc=false "$name" >/dev/null
docker run -d --rm --name "$name" --network "$name" --read-only \
  --tmpfs /run --tmpfs /tmp --tmpfs /workspace:mode=1777 -p 127.0.0.1::22 "$name" >/dev/null
for attempt in $(seq 1 50); do
  if docker exec "$name" test -f /run/host_key.pub; then break; fi
  sleep 0.1
done
port=$(docker port "$name" 22/tcp | cut -d: -f2)
docker exec "$name" cat /run/host_key.pub > "$fixture/host_key.pub"
printf '[127.0.0.1]:%s %s\n' "$port" "$(cat "$fixture/host_key.pub")" > "$fixture/known_hosts"
printf '{"host":"127.0.0.1","port":%s,"user":"runner","privateKey":"%s/identity","knownHosts":"%s/known_hosts","directory":"/workspace"}\n' \
  "$port" "$fixture" "$fixture" > "$fixture/target.json"
# Explicit fork env also works with sbt's thin client, which may not inherit the invoking shell's environment.
configured=yes
sbt "set server / Test / envVars += (\"YALLMO_TEST_DOCKER_SSH_TARGET\" -> \"$fixture/target.json\"); server/testOnly fmgp.yallmo.server.application.ConversationWorkspacesSuite"
