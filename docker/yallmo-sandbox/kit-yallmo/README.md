# Yallmo SBX: native systemd user commands

## Create or rebuild

From the **Mac checkout root**:

When upgrading, remove the obsolete `/home/agent/yallmo-workspace` entry from
`mounts` and `YALLMO_WORKSPACE` from `env` in `sbxenv.yaml`, if still present.
Also remove exactly this coding-mount line from `mounts` **on the Mac**:

```yaml
  /home/agent/workspace: ./docker/yallmo-sandbox/workspace
```

Keep `workspace: .` and the Pi/skills mount entries. Do not bypass SBX's read-only
environment-file protection. Keep all old host directories/data, including
`workspace/hello.py` and user projects, untouched: nothing is deleted or migrated.
The shell and service now use the checkout's existing files.

```sh
sbx env plan .
sbx env run .
```

For kit/image updates, save your work and back up sandbox-only files, stop/close
its sessions, then run `sbx env rm .` first. `env run` otherwise only reattaches to
the existing sandbox without re-provisioning it. Host-mounted data remains outside
SBX; old inner-Docker data is not migrated and may be lost during recreation.

### Opt into the host SSH agent

The workload itself does not grant SSH-agent access. If `sbxenv.yaml` includes
`kit-ssh-agent`, point SBX at a dedicated Mac agent containing only keys you
intend to expose. Review the grant with `sbx env plan .` from the Mac checkout.
If you added the mixin to an existing environment, follow the recreation steps
above to apply it.

The grant is **unrestricted**: sandbox processes can request arbitrary
signatures or authenticate wherever those keys are accepted and the network
policy permits. It does not copy private keys into the sandbox.

The workload includes `socat` for SBX's socket relay. In a fresh sandbox shell,
`ssh-add -l` should list the selected keys. For signed commits by default, enable
[kit-git](../kit-git/README.md#enable-on-the-host) and load its selected key into
the Mac agent.

When both kits are present and SBX supplies its agent socket at bootstrap,
`yallmo-dev.service` also gets that socket and the pinned public signing defaults.
If the socket cannot be mounted, Yallmo starts without those signing defaults;
`gitCommit` never falls back to an unsigned commit. The service keeps its private home and `/run`; no host Git config or private key
is mounted. The **unrestricted** grant also applies to the service and its child
processes, not just `gitCommit`. Keep only intended keys in the forwarded agent.

The checkout's `yallmo.yaml` grants `users.fabio.enableGitCommit` to Fabio only.
The selected agent must also allow `gitCommit`. Remove the per-user grant to
hide and deny the native function for that account; remove the SSH agent mixin
and recreate SBX to revoke socket access for the service.
When testing, use a throwaway repository as the local workspace, stage a file,
call `gitCommit`, then run `git verify-commit HEAD` there.

## Normal use

Bash/Zsh opens in the checkout supplied by SBX's `WORKSPACE_DIR`; the workload
fails clearly if that directory is missing or inaccessible. No separate coding
mount is required. Pi launched from this shell and its default Playwright MCP
server use the same checkout. To work elsewhere, `cd` to your chosen project
before launching Pi; an explicit MCP `cwd` is still supported. Existing Pi profiles
are never rewritten: manually remove only the old `"cwd": "/home/agent/workspace"`
property under `mcpServers.playwright` in the persisted `mcp.json`, preserving
other settings, then `/reload` or relaunch Pi. See the [mount upgrade guide](../../README-DOCKER.md#sandbox-mounts).

In a fresh SBX **agent** shell, no manual exports or root commands are needed:

```sh
systemctl --user start yallmo-dev.service
systemctl --user status yallmo-dev.service
systemctl --user restart yallmo-dev.service
systemctl --user stop yallmo-dev.service
```

Open **http://localhost:8080**. Port 8080 is fixed. Yallmo is **never started at SBX
boot**: only the private systemd managers start. Opening a shell waits for the
manager, not for Yallmo, and never starts/builds the app. A failed bootstrap leaves
the shell available for diagnostics.

Native systemctl owns the jobs. Start waits for the build and for Yallmo's own
listener to serve HTTP. If either hangs, one 5-minute startup deadline kills the
service process group, marks the unit failed, and makes `systemctl` exit nonzero.
Restart stops the old process group (with a separate two-minute stop timeout),
then uses the same startup deadline. Use `systemctl --user status yallmo-dev.service`
and the persistent log below to diagnose failures. Stop leaves the manager
available. There is no app restart loop, boot-enable action, saved-stop marker,
or custom `yallmo-service` command.

The UI's **Rebuild & restart** submits the same fixed user-unit restart only for
authenticated administrators. Add `admin: true` yourself to the intended existing
`users.<name>` entry in your private config (default `false`), then restart normally.
The standalone host automatically detects support on Linux inside the validated exact
`yallmo-dev.service` user-unit cgroup; there is no restart flag. Manual/non-systemd/
non-Linux runs start normally without restart capability. Detection does not start
the app or change unit lifecycle. The UI requires the advertised `server.restart`
method as well as `initialize.identity.admin`; admin alone does not establish host support.
Restart interrupts active work; keep this dev server local/trusted,
with the Mac forward on `hostIP: 127.0.0.1`. Stop the managed unit before running
another backend against the same storage. PIDs in native status are namespace-local.

## Checking the BloodCode compiler sandbox

With [kit-blood](../kit-blood/README.md) installed, check the service's own
namespace **before** enabling [BloodCode](../../../server/README-SERVER.md) in
`yallmo.yaml`. A successful probe in the outer SBX shell is not sufficient:

```sh
systemd-run --user --pipe --quiet --wait /usr/local/bin/yallmo-blood probe wasm
```

If the outer probe works but the service reports `No permissions to create a
new namespace`, make sure SBX was recreated with the updated `kit-yallmo`.
Older bootstrap scripts stacked a second mount on `/`, preventing nested user
namespaces. Restarting `yallmo-dev.service` alone reuses that mount namespace.
Do not disable the compiler sandbox or run Yallmo as root.

## Data and logs

Paths are relative to the directory containing `sbxenv.yaml`. With `workspace: .`,
SBX's `WORKSPACE_DIR` supplies that directory as the unit's working directory:

- `./yallmo.yaml`: the existing configuration, read in place.
- `./yallmo-storage`: the existing application storage, used in place.
- `./yallmo-storage/logs/yallmo.log`: bounded build/app output.

The launcher resolves these paths against that directory before sbt forks the
server. Missing configuration/storage fails explicitly; no replacement dataset
is created or migrated. There are no config copies, data aliases or application
files under `/run/yallmo`. Only the log subdirectory is created if needed, as agent.
Keep backups of the existing storage. The former `YALLMO_WORKSPACE` setting and
sandbox-specific dataset are no longer used.

```sh
tail -F "$WORKSPACE_DIR/yallmo-storage/logs/yallmo.log"  # 10 MiB + 3 backups
tail -n 100 /run/yallmo-service/manager.log           # Root bootstrap diagnostics
```

The private journal is volatile (32 MiB); outer-shell journalctl cannot directly
see that namespace's journal. Use the persistent file log above.

The source checkout must come from SBX's `WORKSPACE_DIR`, contain `build.sbt`, and
be outside `/home/agent` (which is masked by a private home in the namespace).
Install frontend dependencies with `npm --prefix web-harness/vite ci` if needed.
Avoid simultaneous sbt builds against the same checkout.

## Root and user-bus setup

The fixed root lifecycle command is:

```text
/usr/bin/python3 -I /opt/yallmo-service/boot.py
```

Root owns private PID/mount/cgroup namespaces and the private systemd PID 1.
SBX's own PID 1 is unchanged. The kit requests `privileged@1` for setup: approve
only kit code you trust with this privilege. **Agent's user manager, sbt, and
Yallmo all run as UID 1000.** No root command-proxy server, sudo or inner Docker
runtime is used. `kit-docker` remains optional for unrelated tools.

Root verifies a real outer UID 1000 can query the user manager, then atomically
publishes `/run/yallmo-service/user` as a root-owned link to this boot's private
user runtime. Every boot uses a fresh directory, but shells use one stable address:

```text
DBUS_SESSION_BUS_ADDRESS=unix:path=/run/yallmo-service/user/bus
```

Agent's Bash/Zsh startup sets this address and unsets `XDG_RUNTIME_DIR` **only in
the outer sandbox**. Otherwise systemctl prefers a private socket that does not
work across PID namespaces. Root/other users and the app's in-namespace runtime
environment are unchanged. The workload's `BASH_ENV` composes the unchanged
Coursier helper with bus setup; the shared toolchain script is not patched.
There are no systemctl aliases or replacement binaries.
From the Mac, use a shell to load this setup for one-off commands:

```sh
sbx env exec . -- bash -c 'systemctl --user status yallmo-dev.service'
```

Absolute paths and Python `-I` protect root startup from user-provided launchers
and Python site-packages. The root hook consumes only its declared inputs for
proxy/trust and namespace setup. When the workload entrypoint opens a shell, it
snapshots every `YALLMO_` variable supplied to the workload in a private runtime
file read by `yallmo-dev.service`. No provider-specific allowlist is needed. A bare
`sbx env exec` does not refresh the snapshot; after changing the SBX environment,
launch through the workload entrypoint and then start or restart the service.
Use only public SBX placeholders for provider credentials in this environment.
The existing YAML is read without rewriting its configured credentials. The
entire checkout is still visible, including private files and profiles stored
within it; use this workspace only with trusted operators.

If the manager is unavailable, inspect its log and restart SBX from the Mac to
rerun the root hook. Do not repair this with recursive ownership changes.

## Implementation review and validation

- `service/boot.py`, `yallmo_service/runtime.py`: root startup, private state and shutdown.
- `yallmo_service/namespace.py`, `assets/namespace.sh`, `assets/system/`: pinned handles, mounts and scoped cleanup.
- `service/bash-env.sh`, `service/user-bus.sh`: workload-only shell composition and bus settings, not app-control wrappers.
- `environment.py`, `assets/prepare-agent.sh`: trusted runtime defaults, `YALLMO_` prefix forwarding, and agent-side directory checks.
- `assets/user/`, `assets/start.sh`, `assets/launch.sh`, `ready.py`, `output.py`: bounded startup, owned-listener readiness and bounded logs.

Unit templates substitute escaped `@WORKSPACE@` and `@SERVICE@` paths. Scripts
execute directly from the installed package; private units/environment use
`/etc/systemd/user`, and home isolation uses private temporary backing state.
`/run/yallmo-service` exposes manager sockets, diagnostics, and the per-boot
workload environment snapshot, not persistent application config or data.
There are no shipped smoke/integration runners or chains of script rewrites.

Live source testing confirmed namespace startup, agent-side access checks,
persistent-mount startup, the public user-bus transport, real Yallmo and browser
restart. Fresh-shell setup and stable-link transport are covered by tests. A
rebuilt kit still needs host-side validation of automatic startup, fresh-shell
native commands, and data persistence across SBX restarts. Source edits do not
update an already-installed image.
