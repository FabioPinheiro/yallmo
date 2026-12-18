#!/usr/bin/env bash
# Start (or resume) the local Yallmo SSH target without touching the user's SSH configuration.
set -euo pipefail
cd "$(dirname "$0")/../.."
name=yallmo-ssh
keys="$PWD/yallmo-storage/ssh/docker-sshd"
umask 077
git check-ignore -q -- "$keys/identity" || { echo 'Refusing to generate a non-ignored key.' >&2; exit 1; }
mkdir -p "$keys"
if [[ ! -e $keys/identity && ! -e $keys/identity.pub ]]; then
  ssh-keygen -q -t ed25519 -N '' -C yallmo-docker-ssh -f "$keys/identity"
fi
[[ -f $keys/identity && -f $keys/identity.pub ]] || { echo 'Incomplete SSH key pair.' >&2; exit 1; }
if docker container inspect "$name" >/dev/null 2>&1; then
  docker start "$name" >/dev/null
else
  docker build -t "$name:local" docker/ssh-test-env
  docker network inspect "$name" >/dev/null 2>&1 || docker network create --opt com.docker.network.bridge.enable_icc=false "$name" >/dev/null
  docker run -d --name "$name" --hostname "$name" --network "$name" \
    --read-only --tmpfs /run --tmpfs /tmp \
    -v yallmo-ssh-host:/var/lib/ssh-host -v yallmo-ssh-workspace:/workspace \
    -e SSH_PUBLIC_KEY="$(cat "$keys/identity.pub")" \
    -p 127.0.0.1:2222:22 "$name:local" >/dev/null
fi
# Trust the public host key from Docker, not a network scan. Never silently replace a pin.
for attempt in {1..50}; do
  if docker exec "$name" test -s /var/lib/ssh-host/ed25519.pub 2>/dev/null; then break; fi
  sleep 0.1
done
pin="[127.0.0.1]:2222 $(docker exec "$name" cat /var/lib/ssh-host/ed25519.pub)"
if [[ ! -e $keys/known_hosts ]]; then
  printf '%s\n' "$pin" > "$keys/known_hosts"
elif ! grep -Fxq -- "$pin" "$keys/known_hosts"; then
  echo "Host key changed; verify the Docker volume and $keys/known_hosts before proceeding." >&2
  exit 1
fi
cat > "$keys/config" <<EOF
Host docker-ssh
    HostName 127.0.0.1
    Port 2222
    User runner
    IdentityFile "$keys/identity"
    IdentitiesOnly yes
    IdentityAgent none
    UserKnownHostsFile "$keys/known_hosts"
    StrictHostKeyChecking yes
EOF
ssh -F "$keys/config" -o BatchMode=yes -o ConnectionAttempts=5 docker-ssh 'whoami; hostname; pwd; timeout --version | head -1'
echo 'Connect: ssh -F yallmo-storage/ssh/docker-sshd/config docker-ssh'
