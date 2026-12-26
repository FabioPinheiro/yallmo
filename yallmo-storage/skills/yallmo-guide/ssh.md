# SSH access from macOS and the SBX sandbox

SBX forwards a dedicated Mac SSH agent at `~/.ssh/agent/sbx-ssh-agent.sock`.
The private key stays on the Mac. The `kit-ssh-agent` grant in `sbxenv.yaml`
is unrestricted, so load only keys you intend to expose to the sandbox.

## Create or recreate the SSH agent socket on the Mac

Run this on the **Mac**, not inside SBX, on first setup or if `ssh-add` reports
`Error connecting to agent: No such file or directory` after a reboot or agent
exit. Skip this step if the agent is already running. The 90-minute key expiry
only removes the key, not the socket.

```bash
SBX_AGENT_SOCK="$HOME/.ssh/agent/sbx-ssh-agent.sock"
mkdir -p -m 700 "$HOME/.ssh/agent"
/usr/bin/ssh-agent -a "$SBX_AGENT_SOCK" -s
```

If SBX is already configured, [reload the key](#reload-the-key-on-the-mac)
and [verify forwarding inside SBX](#verify-inside-sbx). No need to repeat the
one-time settings.

## One-time SBX configuration on the Mac

```bash
sbx settings set ssh.agentSocketPath "$HOME/.ssh/agent/sbx-ssh-agent.sock"
sbx settings set ssh.agentForwardingEnabled true
sbx daemon restart
sbx env run .
```

## Reload the key on the Mac

```bash
SSH_AUTH_SOCK="$HOME/.ssh/agent/sbx-ssh-agent.sock" /usr/bin/ssh-add -t 90m "$HOME/.ssh/id_ed25519_sbx"
SSH_AUTH_SOCK="$HOME/.ssh/agent/sbx-ssh-agent.sock" /usr/bin/ssh-add -l
# To unload the key early:
# SSH_AUTH_SOCK="$HOME/.ssh/agent/sbx-ssh-agent.sock" /usr/bin/ssh-add -d "$HOME/.ssh/id_ed25519_sbx.pub"
```

## Verify inside SBX

```bash
(
  pub=$(mktemp) || exit 1
  trap 'rm -f "$pub"' EXIT
  ssh-add -L > "$pub" &&
    printf 'SBX signing probe\n' |
    ssh-keygen -Y sign -n git -f "$pub" >/dev/null &&
    echo 'SBX agent signing OK'
)
```

This checks the sandbox shell, not `yallmo-dev.service` itself.
[kit-git](../../../docker/yallmo-sandbox/kit-git/README.md#use-the-ssh-signing-key)
sets the public signing key. When both kits are present and the socket is
available at bootstrap, the service uses the same forwarded agent from its
private namespace. The grant remains unrestricted; only load intended keys.

## Yallmo remote workspace over the forwarded agent

The server never needs the private key file. Configure the target in `yallmo.yaml`
with `sshAgent: env` (the service process reads `SSH_AUTH_SOCK`, which `kit-yallmo`
sets to `/run/ssh-agent.sock`) or an explicit absolute socket path, plus a pinned
host-key fingerprint instead of a `known_hosts` file:

```yaml
remotes:
  rpi5:
    host: rpi5
    port: 22
    user: fabio
    sshAgent: env
    hostKeyFingerprint: SHA256:w+RUg/QJFranEFijXJA/3LtXO0YB3p6VxhMd+1jwYBQ
    directory: /home/fabio
```

Read the fingerprint from the host key type you intend to pin and never from an
unverified connection:

```bash
ssh-keyscan rpi5 | ssh-keygen -lf -
```

Each target requires exactly one of `privateKey`/`sshAgent` and exactly one of
`knownHosts`/`hostKeyFingerprint`; a changed host key fails closed. The first agent
identity the remote accepts is used. Loading configuration never dials and never
lists agent keys; the listing happens on the first validation or Bash call.

## Authorize the key on rpi3 (optional)

Only needed for SSH login, not for Git signing. On the Mac, generate the key
only if it does not already exist:

```bash
ssh-keygen -t ed25519 -f "$HOME/.ssh/id_ed25519_sbx" -C 'fabio-sbx-rpi3'
```

Authorize only the public key on the Pi, then test direct access from the Mac:

```bash
ssh fabio@rpi3 'umask 077; mkdir -p ~/.ssh; cat >> ~/.ssh/authorized_keys; chmod 700 ~/.ssh; chmod 600 ~/.ssh/authorized_keys' < "$HOME/.ssh/id_ed25519_sbx.pub"
ssh -o IdentitiesOnly=yes -i "$HOME/.ssh/id_ed25519_sbx" fabio@rpi3
```

For direct access from Pi independently of the forwarded agent, the existing
explicit-key command is:

```text
/remote ssh fabio@rpi3 -i /Users/fabio/workspace/yallmo/yallmo-storage/ssh/yallmo-sandbox-ssh
```
