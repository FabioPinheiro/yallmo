# SSH inside the SBX sandbox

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



# SSH access from macOS and the SBX sandbox

## setup 

```shell
## 1. Create or check the key — on the Host
ssh-keygen -t ed25519 -f ~/.ssh/id_ed25519_sbx -C "fabio-sbx-rpi3"
ls -l ~/.ssh/id_ed25519_sbx ~/.ssh/id_ed25519_sbx.pub
## 2. Authorize the public key — from the Host
cat ~/.ssh/id_ed25519_sbx.pub | ssh fabio@rpi3 'umask 077; mkdir -p ~/.ssh; cat >> ~/.ssh/authorized_keys; chmod 700 ~/.ssh; chmod 600 ~/.ssh/authorized_keys'
## 3. Test the dedicated key — from the Host
ssh -o IdentitiesOnly=yes -i ~/.ssh/id_ed25519_sbx fabio@rpi3
```


## Load Key

```shell
## 4. Load the key into the Mac's SSH agent
ssh-add -t 1h ~/.ssh/id_ed25519_sbx
ssh-add -l
ssh-add -d ~/.ssh/id_ed25519_sbx
```

## Setup SBX

Docker `sbx` has built-in agent forwarding; a custom tunnel or ordinary Docker container socket mount is not needed. Run from the Mac terminal where `ssh-add -l` lists the intended key:

```shell
## 5. Enable Docker `sbx` SSH-agent forwarding — on the Mac
printf '%s\n' "$SSH_AUTH_SOCK"
ssh-add -l
sbx settings set ssh.agentForwardingEnabled true
sbx settings set ssh.agentSocketPath "$SSH_AUTH_SOCK"
I 
```
Do not set the socket path if `SSH_AUTH_SOCK` is empty or the agent is unavailable. Restarting the daemon can interrupt active connections; reconnect to the sandbox afterward.



### Required V3 kit capability

V3 kits must request `ssh-agent@1` for the phase that needs it. Local support requires Docker `sbx` v0.48.0 or later. Check on the Mac:

```bash
sbx version
```

`docker/yallmo-sandbox/kit-yallmo/kit.yaml` declares the sandbox-wide grant (not the optional Pi mixin):

```yaml
capabilities:
  - type: com.docker.sandbox/ssh-agent@1
    description: Use the host SSH agent without copying private keys
    config:
      phase: runtime
      unrestricted: true
```


## test

After restart test
`sbx exec yallmo-sandbox sh -lc 'printf "%s\\n" "$SSH_AUTH_SOCK"; ssh-add -l`
