# SSH inside the SBX sandbox (deprecated)

## PI.dev remove

`/remote ssh fabio@rpi3 -i /Users/fabio/workspace/yallmo/yallmo-storage/ssh/yallmo-sandbox-ssh`


## Create a dedicated key inside SBX

```shell
(
  set -eu
  umask 077
  key=yallmo-storage/ssh/yallmo-sandbox-ssh

  # Confirm the private key will be ignored by Git before creating it.
  git check-ignore -q -- "$key"
  mkdir -p yallmo-storage/ssh
  chmod 700 yallmo-storage/ssh

  for path in "$key" "$key.pub"; do
    if [ -e "$path" ] || [ -L "$path" ]; then
      printf 'Refusing to overwrite: %s\n' "$path" >&2
      exit 1
    fi
  done

  ssh-keygen -q -t ed25519 -N '' -C 'yallmo-sandbox-ssh' -f "$key"
  chmod 600 "$key"
  chmod 644 "$key.pub"

  ssh-keygen -lf "$key.pub"
  git check-ignore -v -- "$key" "$key.pub"
)
# To inspect the existing public key and its fingerprint:
cat yallmo-storage/ssh/yallmo-sandbox-ssh.pub
ssh-keygen -lf yallmo-storage/ssh/yallmo-sandbox-ssh.pub
```

**Creation does not authorize or expire the key.** A one-day limit must be configured on `rpi3`, for example with `expiry-time="YYYYMMDDHHMMSSZ"` on this public key's `authorized_keys` entry. `ssh-add -t` is not a server-enforced expiry. Expiry blocks new authentication, not existing sessions. For access that the sandbox cannot renew itself, the remote account must not be able to change its authorization or use sudo to bypass the restriction.



## User

```shell
## On Host
cat ./yallmo-storage/ssh/yallmo-sandbox-ssh.pub | ssh fabio@rpi3 'umask 077; mkdir -p ~/.ssh; cat >> ~/.ssh/authorized_keys; chmod 700 ~/.ssh; chmod 600 ~/.ssh/authorized_keys'

## On SBX
ssh -o IdentitiesOnly=yes -i ./yallmo-storage/ssh/yallmo-sandbox-ssh fabio@rpi3
```