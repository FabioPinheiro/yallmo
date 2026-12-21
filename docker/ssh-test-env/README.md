# Local SSH workspace for Yallmo

Run from the repository root, on the same machine as the Yallmo server. Requires Docker, Git, Bash, `ssh` and `ssh-keygen`.

```sh
./docker/ssh-test-env/start.sh
ssh -F yallmo-storage/ssh/docker-sshd/config docker-ssh
```

The first command builds `yallmo-ssh:local` if the container doesn't exist, starts `yallmo-ssh` on `127.0.0.1:2222`, and verifies a login. It can also resume a stopped container. The login is `runner` with Bash, Git and GNU timeout in `/workspace`. This is a Docker volume, **not** a mount of the host checkout. No host SSH configuration is changed.

`start.sh` generates a dedicated Ed25519 key under the Git-ignored `yallmo-storage/ssh/docker-sshd/`. Only its public key goes to the container. The script pins the server key using Docker, not a network scan, and refuses an unexpected replacement. The image contains neither private key. Root login, password authentication and SSH forwarding are disabled.

## Yallmo

Start or restart Yallmo from the repository root using `--config ./yallmo.yaml` so its relative key paths resolve correctly. Choose **sol** or **astra** in a conversation. Ask it to connect to the **docker-ssh** target, then run `whoami; hostname; pwd`. Expected: `runner`, `yallmo-ssh`, `/workspace`.

Both agents inherit `remoteWorkspace` and `bash` because their tool allowlists are omitted. `remoteConnect({"target":"docker-ssh"})` selects the container for ordinary Bash. `remoteStatus` inspects routing; `remoteDisconnect` returns to local execution. **Bash is local before selection and after disconnect**; the agent prompt is not a security boundary. Use explicit tool allowlists for restricted agents. Yallmo needs to share the Docker host's loopback interface; `127.0.0.1` in another container points to that container instead.

## Lifecycle

```sh
docker stop yallmo-ssh       # stop without removing data
./docker/ssh-test-env/start.sh        # resume and verify
docker logs --tail 20 yallmo-ssh
```

To rebuild after changing the image, remove only the container (`docker rm -f yallmo-ssh`) and run `./docker/ssh-test-env/start.sh`. The `yallmo-ssh-host` and `yallmo-ssh-workspace` named volumes preserve the host identity and workspace across recreation. Removing those volumes destroys the server identity and workspace data respectively.
