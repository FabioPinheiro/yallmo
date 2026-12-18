#!/bin/sh
set -eu
: "${SSH_PUBLIC_KEY:?Supply the runner public key}"
mkdir -p /run/sshd /var/lib/ssh-host
host_key=/var/lib/ssh-host/ed25519
if [ ! -f "$host_key" ]; then
  ssh-keygen -q -t ed25519 -N '' -f "$host_key"
fi
printf '%s\n' "$SSH_PUBLIC_KEY" > /run/authorized_keys
chmod 644 /run/authorized_keys
chown runner:runner /workspace
exec /usr/sbin/sshd -D -e -h "$host_key" \
  -o PidFile=/run/sshd.pid -o AuthorizedKeysFile=/run/authorized_keys \
  -o AllowUsers=runner -o PermitRootLogin=no -o AuthenticationMethods=publickey \
  -o PasswordAuthentication=no -o KbdInteractiveAuthentication=no -o DisableForwarding=yes
