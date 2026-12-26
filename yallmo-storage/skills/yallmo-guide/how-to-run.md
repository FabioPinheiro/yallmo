# How to run

## Build frontend and run Yallmo

```sh
sbt ';server/bundle;server/run --storage ./yallmo-storage --config ./yallmo.yaml'
```

## Run with the existing frontend bundle

```sh
sbt 'server/run --storage ./yallmo-storage --config ./yallmo.yaml' # http://lovalhost:8080
sbt '~webHarness/fastLinkJS'
npm --prefix web-harness/vite run dev # http://lovalhost:5173 (port 15173 on the host)
```

## REPL

```sh
sbt --server -no-server 'repl/run --user-name fabio --server ws://127.0.0.1:8080/rpc'
```

## SBX with systemd

If `ssh-add` reports `Error connecting to agent: No such file or directory`,
[recreate the SSH agent socket on the Mac](ssh.md#create-or-recreate-the-ssh-agent-socket-on-the-mac)
and reload the key.

```sh
sbx stop yallmo-sandbox; sbx env rm . # sbx env plan .
sbx env run .
```

Inside a fresh SBX shell, as **agent** (bus settings are configured automatically):

```sh
systemctl --user start yallmo-dev.service
systemctl --user status yallmo-dev.service
systemctl --user restart yallmo-dev.service
systemctl --user stop yallmo-dev.service
tail -F "$WORKSPACE_DIR/yallmo-storage/logs/yallmo.log"
```

Open **http://localhost:8080**. SBX boot prepares systemd but leaves Yallmo stopped.
Start and restart fail with a nonzero exit if build and HTTP readiness take more
than five minutes. Restart has a separate two-minute stop timeout.
The UI's **Rebuild & restart** stops, rebuilds and starts the app only for authenticated administrators (`admin: true`).

Configuration and storage are the existing `./yallmo.yaml` and `./yallmo-storage`,
relative to `sbxenv.yaml` (`workspace: .`).

See [SBX setup](../../../docker/yallmo-sandbox/kit-yallmo/README.md) for runtime details.
