# Docker & Sandbox

Run commands from the repository root unless noted. Requires Docker Engine/Desktop
with Buildx; the sandbox also needs Docker Sandboxes (`sbx`).

## Start Yallmo

First create a private `./yallmo.yaml` with at least one `users.<username>.secretHash`,
using the [authentication guide](../server/README-SERVER.md#web-authentication).
Add agents/providers using the [provider configuration guide](../docs/CONFIG_AGENT_PROVIDER.md).
Do not deploy the public account in `docker/tests/fixtures/server-config.yaml`.

```bash
docker pull fmgp/yallmo:latest
docker volume create yallmo-config
# Seed the config volume once, as UID 1000, with owner-only permissions.
docker run --rm -i --mount type=volume,src=yallmo-config,dst=/config \
  fmgp/yallmo:latest bash -c 'umask 077; cat > /config/yallmo.yaml' < ./yallmo.yaml
docker run -d --name yallmo -p 127.0.0.1:8080:8080 \
  --mount type=volume,src=yallmo-data,dst=/data \
  --mount type=volume,src=yallmo-config,dst=/config \
  fmgp/yallmo:latest server --storage /data --config /config/yallmo.yaml --workspace /workspace
```

Open **http://127.0.0.1:8080** and sign in with your configured account.

```bash
docker logs --tail 50 -f yallmo       # Follow logs
docker stop yallmo                   # Stop
docker start yallmo                  # Start again
docker rm -f yallmo                  # Remove container; data volume survives
```

## Build locally

```bash
docker buildx build --pull --load -f docker/Dockerfile --target runtime -t yallmo:local .
docker run --rm -it yallmo:local bash  # Development shell
bash docker/tests/smoke.sh yallmo:local
```

To start your local build, use `yallmo:local` in the start command above.
Add `--platform linux/amd64` or `--platform linux/arm64` to choose an architecture.
The image includes the server, website, Node/npm, Python, Git, SSH client, sbt,
Coursier, Scala CLI and its `scala` alias (default to Scala **3.10.1**). Metals, Bloop and Pi are sandbox-kit-only;
no SSH server is installed. The full Scala distribution/offline Maven repository is not bundled.
Keep `docker/Dockerfile.dockerignore`: it excludes private runtime data from builds.

## npm/tar security compatibility patch

The image temporarily uses **npm 12.2.3 with tar 8.1.3**. Published npm 12.2.3 bundles
vulnerable tar 7.5.22; `npm@latest` does not fix that. Installing tar globally or adding
an override to the frontend project does not replace npm's private bundled dependency.
Replacing that dependency alone breaks npm because tar 8 uses a different streaming API.

`docker/image/npm-tar8.patch` vendors the compatibility changes for npm, `libnpmdiff`,
`pacote`, and `node-gyp`, and updates their tar dependency declarations. Sources:

- [npm migration tracking issue](https://github.com/npm/cli/issues/10404), with the npm/`libnpmdiff`
  changes from `fabenejr/cli` commit `61792df64535787033e87ddc397ac378a20459a2`.
- [pacote migration PR #549](https://github.com/npm/pacote/pull/549), production changes from
  `fabenejr/pacote` commit `c8d6f938467e9ead64e68e58a0de114ee3a54219`.
- [node-gyp migration PR #3396](https://github.com/nodejs/node-gyp/pull/3396), adapted to
  keep the download stream open and drain it fully before checksum verification, as discussed there.

These are **downstream patches, not an official patched npm release**. They are vendored
rather than downloaded from moving branches during the build. npm is pinned deliberately;
`git apply --check` fails the image build if the expected sources change. Remove this patch
and resume normal npm upgrades once a supported release migrates all bundled consumers to
patched tar. Do not run `npm install -g npm@latest` inside this image in the meantime:
it can restore the vulnerable bundled version.

Trivy's HIGH/CRITICAL publication policy remains unchanged. The sandbox separately
installs npm/Pi: this patch does not remediate npm installations performed later by that kit.

## Image scan

The runtime image removes Ubuntu's bundled `/usr/bin/pebble`: Yallmo uses `tini`
instead. This removes the vulnerable Go binary from the runtime filesystem
without suppressing its Trivy findings.

```bash
# Build
docker buildx build --pull --no-cache --load --provenance=false -f docker/Dockerfile --target runtime -t yallmo:local .

### Scan on docker vs Scan on macOS ###

# Scan exactly as CI does
mkdir -p /tmp/yallmo-scan /tmp/yallmo-trivy/tmp /tmp/yallmo-trivy/cache
docker save --output /tmp/yallmo-scan/image.tar yallmo:local
docker run --rm \
     --mount type=bind,src=/tmp/yallmo-scan,dst=/scan,readonly \
     --mount type=bind,src=/tmp/yallmo-trivy,dst=/trivy-work \
     -e TMPDIR=/trivy-work/tmp \
     aquasec/trivy:latest image \
     --cache-dir /trivy-work/cache \
     --input /scan/image.tar \
     --exit-code 1 \
     --severity HIGH,CRITICAL

rm /tmp/yallmo-scan/image.tar; rmdir /tmp/yallmo-scan

# Optional: run Trivy on macOS
trivy image --exit-code 1 --severity HIGH,CRITICAL yallmo:local

trivy image \
  --severity HIGH,CRITICAL \
  --format json --output /tmp/yallmo-trivy.json \
  yallmo:local
```

## Development sandbox (experimental)

The sandbox adds Bash, Metals (including standalone `metals-mcp`), Bloop, Pi, `pi-subagents`, `pi-ssh-remote`, Playwright/MCP,
`gh`, `vim` and `htop`. Its toolchain base is the **published** `fmgp/yallmo:latest`;
the development service builds and runs the mounted checkout through sbt.
The Pi mixin explicitly provisions Node/npm from the official `node:latest` image and
refreshes npm before installing Pi and Playwright, so it also supports published
Yallmo images that do not yet include Node/npm.
Metals and Bloop use upstream Coursier installations, without forced dependency versions.
Their reported dependency CVEs remain a kit concern: moving them out of the published
Yallmo image does not patch them. The publication scan covers Yallmo, not the derived kit.
Live sandbox creation and host-proxy authentication still need host validation.

The environment composes a workload and optional mixin kits:

- [`kit-yallmo/`](yallmo-sandbox/kit-yallmo/README.md) — workload: development tools,
  root namespace bootstrap, unprivileged Yallmo user-unit controls, SDK checkout launch,
  shared network/host-credential policy and interactive shell launcher. Requests
  runtime privilege for namespace/cgroup setup; the app itself runs as `agent`.
- `kit-pi/` — mixin: Pi CLI, Pi Roam, extensions, Playwright/MCP, public configuration
  templates and `prepare.py`. Removing it leaves a working Yallmo development shell;
  also remove the `/home/agent/.pi` and `/home/agent/.agents/skills` mounts and the
  port 8799 mapping when omitting this kit.
- `kit-zsh/` — optional mixin: Zsh configuration and separate private persistent Bash/Zsh histories.
- `kit-docker/` — optional mixin: sandbox-local Docker Engine, Buildx and Compose; see below.
- [`kit-blood/`](yallmo-sandbox/kit-blood/README.md) — optional Blood compiler, Clang and LLD
  for native Linux, bare WebAssembly and WASI Preview 1 builds.
- [`kit-blender/`](yallmo-sandbox/kit-blender/README.md) — opt-in mixin for headless
  Cycles CPU rendering with Blender's `bpy`, FFmpeg, FFprobe, Pillow, NumPy and
  pyembroidery. The [digital-fabrication skill](../yallmo-storage/skills/digital-fabrication/SKILL.md)
  provides the exporters separately.
- [`kit-mcpfs/`](yallmo-sandbox/kit-mcpfs/README.md) — optional mixin: OpenAI MCPFS,
  FUSE 3 and runtime dependencies; requires working runtime FUSE access. SBX
  v0.56.0 does not recognize upstream `fuse@1`; see the compatibility notes.
  Mount trusted MCP servers manually; no server or credentials are configured.
  With `kit-yallmo`, use `mcpfs-metals WORKSPACE MOUNTPOINT` to expose Metals tools
  over stdio; see the kit README for build import, discovery and unmounting.
- [`kit-git/`](yallmo-sandbox/kit-git/README.md) — optional mixin: Git preferences,
  GnuPG for commit-signature verification, and optional host-provided commit
  identity through `git-identity@1` (local SBX
  v0.48.0+). No personal name/email is stored in the kit or environment file;
  identity comes from host Git settings, not service secrets. GitHub
  authentication and signing settings are unchanged.

The `pi/`, `workspace/` and `yallmo-workspace/` directories remain user-managed
state beside the kits. No existing profile contents are rewritten by this split.

The kit now uses [systemd namespaces](yallmo-sandbox/kit-yallmo/README.md).
A root startup hook creates the namespace and delegates `agent`'s user manager;
native `systemctl --user` controls need no root or manual bus exports. There is
no Supervisor or custom app-control command. Source-level namespace, public user
bus, real Yallmo and browser restart passed live testing; automatic startup and
fresh-shell setup still need host validation after recreating SBX with the new kit.

The Pi launcher defaults to `PI_CLIPBOARD_OSC52=1` so Pi's `/copy` and Ctrl+X send
text to the host terminal clipboard. The optional shell kit also exports this default
from its Bash (`.bashrc`) and Zsh (`.zshrc`) startup configs, so clipboard forwarding
survives a Pi update replacing the launcher. Explicit values such as
`PI_CLIPBOARD_OSC52=0` are preserved. This requires an OSC 52-capable terminal (such as Ghostty) with
clipboard writes allowed; no `wl-clipboard` installation is needed. In an existing
sandbox, run `export PI_CLIPBOARD_OSC52=1` before launching Pi to apply the workaround
without recreating the sandbox.

On the host, from the repository root:

```bash
python3 docker/yallmo-sandbox/kit-pi/prepare.py # Once: create missing Pi files from local templates
sbx login
sbx secret set openai --oauth       # Once per host
sbx secret set github --command 'gh auth token' # Once per host but requires 'gh auth login'
# sbx secret set github --sandbox yallmo-github # create the token and inserted here
# Optional Git identity for kit-git: verify both settings on the host.
# git config --global --get user.name
# git config --global --get user.email
# The git-identity@1 capability supplies these defaults; no identity secrets needed.
sbx env plan .
sbx env run .
```

### Optional Docker Engine inside SBX

[`yallmo-sandbox/kit-docker/`](yallmo-sandbox/kit-docker/README.md) is an opt-in mixin for a sandbox-local
rootful Docker engine, Buildx and Compose, separate from Docker Desktop's engine
on the Mac. It adapts Docker's `ubuntu-docker` example: SBX owns daemon startup
and storage through `dockerd@1` or the documented legacy autostart label. There
is no custom daemon supervisor. Local-runtime compatibility, explicit
sandbox-wide privilege approval and fresh-SBX validation are required.

Use `source: ./docker/yallmo-sandbox/kit-docker` in the root environment's kits
list. Enable/remove the entry on the host and
recreate the sandbox, preserving the existing Yallmo/Pi/Zsh entries. **Back up
Docker data first: removing the sandbox can delete the runtime-managed engine
store.** There is no separate retained Docker-volume request now, and the kit
does not delete older retained volumes automatically. See its README for setup,
storage migration, acceptance and undo. Offline tests do not establish that
nested Docker works; never mount the Mac's socket to bypass provisioning.

### Sandbox mounts

Host mount sources in `sbxenv.yaml` resolve relative to that file, not your shell's
working directory. `workspace: .` shares the repository root at its host absolute
path, for example `/Users/fabio/workspace/yallmo`. SBX supplies that path through
`WORKSPACE_DIR`; the workload shell validates it and starts there. The Pi kit also
declares these fixed sandbox destinations:

| Host directory (relative to root `sbxenv.yaml`) | Sandbox path | Purpose |
| --- | --- | --- |
| `./docker/yallmo-sandbox/pi` | `/home/agent/.pi` | Sandbox-specific Pi profile |
| `./yallmo-storage/skills` | `/home/agent/.agents/skills` | Shared Yallmo/Pi skills; automatically discovered by Pi |

The Pi kit declares `/home/agent/.agents/skills`; `sbxenv.yaml` selects Yallmo's
skills folder as its host source. Without that mapping, SBX supplies a persistent,
managed host directory instead. No `skills` setting is needed in Pi's settings:
`~/.agents/skills/` is a default discovery location, alongside its existing
`~/.pi/agent/skills/`. Recreate the sandbox when adding or changing a mount; after
that, skill edits only need Pi's `/reload`.

Bash/Zsh starts in the checkout at `WORKSPACE_DIR`. Pi launched there uses the
checkout as its session directory; Playwright MCP defaults to that session directory
because its template omits `cwd`. You can still `cd` to another project before
launching Pi, or explicitly configure the MCP server's `cwd` (relative paths resolve
against Pi's session directory). The ordinary `playwright` CLI retains its caller's
working directory. No wrapper forces browser tools back to the checkout.
`WORKSPACE_DIR` also supplies the unit's working directory. With `workspace: .`,
the service uses the existing `./yallmo.yaml` and `./yallmo-storage` beside
`sbxenv.yaml`, not a sandbox-specific dataset.

When upgrading, remove exactly this line from the root `sbxenv.yaml` **on the Mac**:

```yaml
  /home/agent/workspace: ./docker/yallmo-sandbox/workspace
```

Keep `workspace: .` and the Pi/skills mount entries. Do not bypass SBX's read-only
protection to edit the environment from inside the sandbox. Recreate SBX from the
Mac after the kit and mount changes. The old host `docker/yallmo-sandbox/workspace/`
directory, `hello.py` and any user projects are **not deleted or migrated**; they
remain reachable through the checkout, without a separate coding mount.

Existing Pi profiles are not synchronized by `prepare.py`. If your persisted
`docker/yallmo-sandbox/pi/agent/mcp.json` (inside SBX:
`/home/agent/.pi/agent/mcp.json`) still has `"cwd": "/home/agent/workspace"` under
`mcpServers.playwright`, manually remove that property and its separating comma,
preserving all other settings. Keep or change an intentionally chosen project
`cwd` instead if desired. Reload Pi with `/reload` (or relaunch it) afterward.
No private profile is read or rewritten by this upgrade.

**The repository mount exposes the entire checkout**, including any `.env`, local
credentials/data, and `docker/yallmo-sandbox/` (the kit and sandbox-specific Pi profile).
Only enable this workspace for agents you trust with those files. Review changes to
the environment file and kit before running host-side `sbx env` commands again.
`writableEnvFiles` remains disabled. Keep `sbxenv.yaml` at the workspace root so
its parent is the workspace mount itself, not a subdirectory the sandbox can rename
to bypass the file's read-only mount. This protects the environment file, not the
writable kit sources or other repository contents. For stronger isolation, keep the
environment, kits and private data outside the checkout.

If you run from `docker/yallmo-sandbox` instead, use `sbx env plan ../..` and
`sbx env run ../..`.

When upgrading from the nested environment file, use the root `sbxenv.yaml` and
remove the obsolete `docker/yallmo-sandbox/sbxenv.yaml` **on the host**. A running
sandbox may prevent removing its mounted file from inside the sandbox. Recreate
the sandbox from the repository root (see below) to apply the new file location
and its read-only protection. The sandbox name, kit directories and host data
locations are unchanged; do not move `pi/`, `workspace/` or `yallmo-workspace/`.

Uncomment the GitHub commands if needed; approve its credential request too.
The GitHub token stays on the host; `gh` and HTTPS Git use the sandbox proxy.
Without that binding, `gh` is installed but unauthenticated. Recreate an existing
sandbox to apply the new credential capability.

Approve the host-managed OAuth request, repository workspace, shared skills and
private Pi mounts.
`kit-pi/prepare.py` creates only missing `auth.json`, `settings.json`, `mcp.json` and
`models.json` in ignored `docker/yallmo-sandbox/pi/agent/` from the local
`kit-pi/templates/`. It never reads or imports a host `~/.pi/agent`, skills, sessions or
model catalog; no host Pi installation is required. Existing profile contents,
including any skills you add manually, are left alone. It also validates that
`auth.json` contains only the public proxy placeholder and sets private permissions.
Git ignores the profile except for `pi/agent/skills/`: edit skills there and use
`git add docker/yallmo-sandbox/pi/agent/skills/` to version them after reviewing
for private content. Shared skills in `yallmo-storage/skills/` and project skills
in `.pi/skills/` are also trackable; other Yallmo storage and Pi state stay ignored.
Review skills for private content before adding them to Git. Ignoring the other
files only excludes them from Git; it never prevents editing them through the bind mount.

#### Pi Roam in the Mac browser

Run `pi-roam-sbx` as `agent` inside the sandbox. Open the **one-time owner link**
printed in the terminal on your Mac (`http://127.0.0.1:8799/…`). Keep the link
private. It expires after ten minutes; `pi-roam login --link` in a second sandbox
shell issues a fresh one.

Keep the first terminal open. SBX forwards to the sandbox's `eth0`, but Roam only
accepts local HTTP sign-in on loopback. The launcher starts Roam on `127.0.0.1:8799`
and runs the workload's `socat` on `eth0:8799` to relay HTTP and WebSockets.
Keep `hostIP: 127.0.0.1` in `sbxenv.yaml`: this relay treats forwarded connections
as local. Ctrl-C stops the relay; run `pi-roam stop` to stop the server too.

On first launch, `pi-roam-sbx` creates `~/.config/pi/server/default/models.json`
under the active XDG config root if the file is missing. It copies only `sbx-openai`
from the kit's public model template and supplies the SBX OAuth placeholder. Select
**Sandbox ChatGPT (host OAuth)** in Roam; no separate OpenAI login is needed when
host OAuth is configured. Check the provider with `pi-roam config check`.

The launcher leaves existing files untouched, so later template changes do not
replace your model list. Roam does not read the mounted Pi CLI credentials. Back up
any sandbox-local Roam data you need before recreating SBX (`pi-roam paths`).

#### List and update Pi models

`prepare.py` is one-time initialization, not synchronization. The custom
`sbx-openai` provider uses an explicit model list; it does not inherit Pi's built-in
OpenAI Codex catalog or discover every model accepted by the sandbox proxy.

**List the current configuration.** Inside Pi, open `/model` to see models with
usable authentication. From a sandbox shell:

```bash
pi --list-models
# Inspect the explicit sandbox model definitions, including context/output limits:
jq '.providers["sbx-openai"].models[] |
    {id, name, contextWindow, maxTokens, thinkingLevelMap}' \
  /home/agent/.pi/agent/models.json
```

**Find a new model's exact ID and metadata.** Browse <https://pi.dev/models> and
check the **OpenAI Codex** provider for this ChatGPT/Codex subscription route.
Refresh Pi's catalog from a sandbox shell with:

```bash
pi update --models
```

This refreshes Pi's model catalog, **not** the custom entries in `models.json`.
For an offline reference, the current npm installation also bundles Codex metadata
at the following internal path (the layout can change between Pi versions):

```bash
jq '.[][] | select(.id == "gpt-6.3-astra") |
    {id, name, reasoning, input, contextWindow, maxTokens, thinkingLevelMap}' \
  "$(npm root -g)/@earendil-works/pi-coding-agent/node_modules/@earendil-works/pi-ai/dist/providers/data/openai-codex.json"
```

Change the model ID to inspect another model, or remove `select(...) |` to list
all bundled Codex entries. The bundled snapshot is not updated by
`pi update --models`; consult the online catalog if it lacks a newly released model.
Neither catalog proves that your account or the sandbox gateway accepts a model.
The gateway's `GET /backend-api/codex/models?client_version=...` response was also
incomplete when tested here: it omitted the working Sol model, so do not use it to
replace the configured list automatically.

**Add or update a custom model manually:**

1. Edit `docker/yallmo-sandbox/pi/agent/models.json` from the repository root, or
   `/home/agent/.pi/agent/models.json` inside the sandbox. These are the same
   bind-mounted file. Add an object under `providers["sbx-openai"].models`, keeping
   existing entries unless you intentionally want to remove one.
2. Use the exact catalog `id`, model-specific `contextWindow`, `maxTokens`, input
   types and `thinkingLevelMap`. Copy the existing sandbox entry's `samplingParams`
   (`instructions` and `store: false`) and zero `cost` fields. Keep the provider's
   endpoint, `openai-responses` API, headers, compatibility settings and sentinel
   authentication unchanged; do not copy the built-in provider's API/auth setup.
   Zero token prices are intentional for this subscription route, not API prices.
   For example, `gpt-6.3-astra` has a 272,000-token context and 128,000-token maximum
   output in the bundled Codex catalog; do not copy Sol's 500,000-token context.
3. Make the same model-list change in
   `docker/yallmo-sandbox/kit-pi/templates/models.json` for future profiles. The live
   profile is Git-ignored; the template is versioned. Editing the template or
   rerunning `prepare.py` never overwrites an existing live file.
4. Check JSON syntax with `jq empty /home/agent/.pi/agent/models.json` inside the
   sandbox. Open `/model` to reload it, then select the new model and try a short
   prompt to verify gateway/account access. **No image rebuild or sandbox recreation
   is needed.** Changing the available models does not change the default; use
   `Ctrl+S` in `/model` if you also want to save a new default.

**Authentication:** `sbx-openai` already uses host-managed ChatGPT credentials;
never copy real OAuth tokens into that entry or put secrets in the workspace.
The Pi launcher also permits independent normal `/login` credentials for other
providers, either alone or alongside `sbx-openai`; this does not connect the built-in
providers to the sandbox's sentinel flow. Those logins store credentials in the
private mounted profile. `prepare.py` still requires sentinel-only authentication,
so do not rerun it after adding normal logins.

Bash/Zsh opens with the user bus configured; **Yallmo and Pi both stay manual**:

```bash
pi
# Alternative Pi provider; requires Docker Model Runner's host TCP API and model:
pi --provider docker-mr --model ai/gemma4:E4B

systemctl --user status yallmo-dev.service
systemctl --user start yallmo-dev.service    # Build/start; wait for owned-listener readiness
systemctl --user restart yallmo-dev.service  # Stop, rebuild, start
systemctl --user stop yallmo-dev.service     # Stop only Yallmo, not the manager
tail -F "$WORKSPACE_DIR/yallmo-storage/logs/yallmo.log"
tail -n 100 /run/yallmo-service/manager.log   # Namespace bootstrap diagnostics
```

Open **http://127.0.0.1:8080**. The private PID namespace shares SBX networking;
there is no inner Docker bridge or port publish. Keep the Mac-side forward on
`hostIP: 127.0.0.1`. Port conflicts fail without killing another listener.

Native `start`/`restart` wait for the unit's build and HTTP readiness under one
5-minute startup deadline. A startup timeout kills the unit's process group and
returns a nonzero exit status. Restart has a separate two-minute stop timeout before
starting again. Failures leave the shell and user manager available without retries.
The root hook prepares systemd automatically but **never starts Yallmo**. Start it
explicitly as `agent`; normal controls talk only to that user's bus. No `sudo` is used.

**Existing configuration/storage are used directly:** `./yallmo.yaml` and
`./yallmo-storage` relative to `sbxenv.yaml`. Build/app logs are in
`./yallmo-storage/logs/yallmo.log` (10 MiB with three backups). There are no
config copies, replacement datasets or application files under `/run/yallmo`. Namespace
startup diagnostics are at `/run/yallmo-service/manager.log` inside SBX; use
`tail -n 100 /run/yallmo-service/manager.log`. Private root units and runtime sockets are ephemeral; no
configuration/data directory is recursively chowned or deleted on shutdown.

The kit keeps the sandbox manager and any manually started Yallmo running after
you exit Bash. To pause the whole sandbox, run `sbx stop yallmo-sandbox` on the host.
Every SBX boot leaves Yallmo stopped; there is no app-autostart setting or saved
stop marker. The UI's rebuild/restart explicitly stops, rebuilds and starts the
user unit. To inspect from another host terminal:

From the repository root:

```bash
sbx env exec . -- bash -c 'systemctl --user status yallmo-dev.service'
sbx env exec . -- bash -c 'tail -F "$WORKSPACE_DIR/yallmo-storage/logs/yallmo.log"'
```

`docker/yallmo-sandbox/pi/` and any historical `workspace/` or `yallmo-workspace/`
directories persist on the host and remain writable through the checkout. Back
them up; removing an extra mount does not delete their contents. The original host
Pi profile is not mounted or synced.

### Optional Zsh kit

`docker/yallmo-sandbox/kit-zsh/` is a separate mixin that **installs Zsh**, bundles
`zshrc` at `/usr/share/yallmo-zsh/zshrc`, and declares a private 512 MiB persistent
volume at `/home/agent/.zsh-data`. SBX's `lifecycle.files` feature generates an
agent-owned `/home/agent/.zshrc` that sources the bundled config; `overwrite: false`
preserves an existing `.zshrc` rather than replacing local edits.

Select all three kits and Zsh with the following configuration. On the **host**,
update the kit sources in `sbxenv.yaml` at the repository root (preserve its other fields):

```yaml
kits:
  - source: ./docker/yallmo-sandbox/kit-yallmo
    args:
      image: docker.io/fmgp/yallmo:latest
  - source: ./docker/yallmo-sandbox/kit-pi
    args:
      image: docker.io/fmgp/yallmo:latest
  - source: ./docker/yallmo-sandbox/kit-zsh
    args:
      image: docker.io/fmgp/yallmo:latest

env:
  YALLMO_SHELL: /bin/zsh
  # Keep the existing YALLMO_* environment entries here too.
```

Use the same image argument for all kits so native libraries stay compatible.
The Bash launcher initializes the existing tool environment and reports service
status before handing off to Zsh. Pi validates its public auth sentinel only when
you launch `pi`; a missing Pi profile never blocks the workload shell. The shell
launcher forwards arguments and sets `SHELL`; it does not change the account's
login shell or start Pi automatically. Run `bash` when you need a Bash session.

Kit/volume additions require sandbox recreation; follow the upgrade procedure below
and back up any sandbox-local work first. Environment files may be protected
read-only inside SBX, so make and review these edits on the host.

Current local SBX releases retain persistent kit volumes across removal/recreation
when the sandbox name, kit source and volume path stay stable. Check your host's
`sbx` version and storage behavior before relying on removal for important data.
A different name gets separate storage. This volume is private state, not a backup.

The old Compose history directory (now `kit-zsh/zsh-data/`) is ignored by Git and
excluded from the Zsh build context. Its history is **not** read or imported automatically. If needed,
migrate it explicitly after reviewing it for secrets. The kit preserves your prompt,
completion and keybinding preferences, expands home paths correctly, and leaves
SBX-managed GitHub credentials untouched.

### Upgrade an existing sandbox

When upgrading from the old layout, use the three kit sources under
`./docker/yallmo-sandbox/` shown above in the root `sbxenv.yaml` **on the host**
before running `sbx env` again. SBX may mount that file read-only inside a running
sandbox. All three kits should use the same image argument, as shown above.
The renamed Zsh kit may receive a new history volume: back up any important
history and sandbox-local `.zshrc` before removal. The host-mounted Pi profile
and workspaces do not move.

Kit/image/mount changes require a fresh sandbox. Remove the obsolete coding mount
and update an old Playwright MCP `cwd` as described in [Sandbox mounts](#sandbox-mounts).
Do not move or delete historical `workspace/` or `yallmo-workspace/` data, including
`hello.py` and user projects. The service uses the checkout's existing `yallmo.yaml`
and `yallmo-storage/` in place; this upgrade does not migrate older datasets.

### Update Pi and recreate the environment

The Pi kit accepts an optional `pi_version` argument, defaulting to `latest`.
It maps to Docker's `PI_VERSION` build argument for both `@earendil-works/pi-coding-agent`
and `@earendil-works/pi-roam`. To pin Pi, choose a version published for both packages
under **only the Pi kit's arguments** in `sbxenv.yaml` at the repository root
**on the host** (the running sandbox mounts this file read-only):

```yaml
  - source: ./docker/yallmo-sandbox/kit-pi
    args:
      image: docker.io/fmgp/yallmo:latest
      pi_version: "1.12.0"
```

Changing `pi_version` invalidates the npm install layer and downstream layers,
while earlier layers remain eligible for reuse. With an unchanged value (including
`latest`), Docker can reuse the cached layer even if npm publishes a newer Pi
release. `pullPolicy: always` refreshes image pulls, not cached npm installs.
Pi extensions, npm, and Playwright/MCP still use `@latest`, so pinning Pi alone
does not fully lock the toolchain.

An existing sandbox must also be recreated to use the new kit output. `sbx env run`
reattaches an existing sandbox without re-provisioning. Back up sandbox-local files
first, then run these commands **on the host**, from the repository root (removal
ends sessions in the old sandbox):

```bash
sbx env rm .
# Review the creation plan, then create the environment with the updated Pi kit.
sbx env plan .
sbx env run .
```

Do not substitute a standalone `sbx create --name yallmo-rebuild ...`: that creates
a separate sandbox, not the environment named `yallmo-sandbox`, and does not apply
this environment's workspace/profile mounts.

For a broader cache reset, `sbx kit builder rm --force` removes the shared builder
and its build cache, affecting other environments too. If it reports
`sbx-kit-builder` not found, there is no builder there to remove; `--force` skips
confirmation but does not create a missing builder. Changing `pi_version`
avoids needing that global reset for version changes.

After recreation, check the installed Pi version from a second host terminal.
If an exact version was specified, it should match that version.
`pi-cli` bypasses the profile-checking `pi` launcher:

```bash
sbx env exec . -- /usr/local/bin/pi-cli --version
sbx env exec . -- /usr/local/bin/pi-roam --version
```

The `pi/` profile and historical `workspace/` and `yallmo-workspace/` directories
remain on the host; sandbox recreation does not remove them.

## Publish to Docker Hub

Requires Docker/Buildx, curl and Trivy. On macOS, install Trivy with
`brew install trivy`. No additional registry CLI is needed. From the repository root:

```bash
docker login --username YOUR_DOCKERHUB_USER
bash docker/publish.sh                          # Both architectures → fmgp/yallmo
bash docker/publish.sh --arch x86_64             # amd64 only
bash docker/publish.sh --arch aarch64            # arm64 only
```

The script builds, smoke-tests and scans every selected image before uploading.
High/critical Trivy findings block publication. Selected images are pushed to
`staging-amd64` / `staging-arm64`, replacing those tags rather than accumulating
per-run upload tags. Each successful run creates one `build-ID` tag combining
the images selected for that run. If only one architecture is selected, the
build tag contains only that image; an older opposite-architecture staging image
is never included.
**Only a successful two-architecture run updates multi-architecture `latest`.**
Single-architecture runs leave it unchanged. Emulated builds can be slow.

Both local publishing and GitHub Actions reload the scanned archives before
`docker push`. Final tags are assembled from immutable digests returned by those
pushes, not by resolving the mutable staging tags again. A failed run can leave
staging partially updated; use `latest` or a successful `build-ID` tag for deployment.
The old `latest-amd64` / `latest-arm64` aliases are no longer updated.

Build IDs currently differ by publisher:

- Local: `build-YYYYMMDDHHMMSS-PID-RANDOM` (UTC build-start timestamp, process ID,
  and Bash random number).
- GitHub Actions: `build-RUN_ID-ATTEMPT` (GitHub workflow run ID and rerun attempt,
  not a timestamp).

`build-*` identifies an automated build, not a semantic release version.

For GitHub Actions, select **Docker images → Run workflow**. It also runs weekly,
Sunday at **05:23 UTC**, for both architectures. Publishing requires `main` and:

- Variables: `DOCKERHUB_USERNAME`, `DOCKERHUB_PUBLISH=true`.
- Secret: `DOCKERHUB_TOKEN` (Docker Hub PAT with Read & Write).

Otherwise, the workflow only builds, tests and scans. Never commit tokens.

## other commands

```bash
sbx exec -it yallmo-sandbox bash # connect

sbx policy allow network --sandbox yallmo-sandbox '**'          # add allow-all rule
sbx policy rm network --sandbox yallmo-sandbox --resource '**'  # remove  allow-all rule
```
