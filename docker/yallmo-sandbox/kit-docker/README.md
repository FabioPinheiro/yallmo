# Optional Docker kit for local SBX

An optional **mixin** adding Docker Engine, Buildx and Compose to the existing
Yallmo workload. It adapts Docker's
[`ubuntu-docker` example](https://github.com/docker/sandbox-kit-spec/tree/main/examples/ubuntu-docker)
without replacing the workload, Pi/Zsh kits, agent user, home or entrypoint.

**SBX owns the daemon and its storage.** This kit installs the tools, requests
runtime support and checks readiness. It has no daemon supervisor, root startup
script, PID management or separate engine-data volume. It never mounts or calls
the Mac's Docker engine.

**Validation:** offline installation/export and readiness tests pass. A real kit
image build and fresh-SBX acceptance are still required; no host `sbx` CLI or
Docker build engine is available in this implementation environment.

## Requirements and startup

- A **local** SBX runtime supporting either `dockerd@1`, or the legacy
  `com.docker.sandboxes.start-docker=true` image label plus `privileged@1`.
  The legacy path is documented upstream for **sbx 0.50.1**; other versions must
  be checked, not assumed compatible. Cloud sandboxes are not supported.
- An Ubuntu-based Yallmo image whose codename is published by Docker's Ubuntu
  repository, on **arm64 or amd64**. Use exactly the workload's image argument,
  preferably the same digest, so native dependency exports match.
- Explicit host approval for sandbox-wide privilege, and working microVM
  support for nested mounts, cgroups, storage, bridge networking and netfilter.
  UID 0 alone is not sufficient. Rootless Docker is not part of this kit.

The descriptor follows upstream's transition pattern: optional `dockerd@1`,
required `privileged@1`, and the autostart label in the final mixin image. V3
specification §10 merges explicit mixin labels into the assembled workload.
The optional capability is not an optional working engine: an agent-owned,
bounded startup check reports if neither startup mechanism produced a usable
engine. SBX may fail startup earlier if its own engine readiness check fails.
There is no second launcher or silent manual fallback.

Docker socket access gives `agent` root-equivalent control **inside SBX**, including
access to host files already mounted as workspaces. Privilege is sandbox-wide,
not scoped to the mixin. Removing the kit cannot undo changes containers made to
shared files or external systems.

Do not combine this kit with another Docker provider, a custom engine-startup
hook, or a separately declared `/var/lib/docker` volume. The build rejects a
workload that already supplies `dockerd` or `/etc/docker/daemon.json`.

## Enable — on the host

Include this entry in the existing `kits` list in the root `sbxenv.yaml`, preserving
its workload/Pi/Zsh entries and all other settings. If it is already present, do
not add it again:

```yaml
  - source: ./docker/yallmo-sandbox/kit-docker
    args:
      image: docker.io/fmgp/yallmo:latest
```

The kit lives beside the other sandbox kits under `docker/yallmo-sandbox/`.
Keep `image` identical to the workload's image argument. SBX protects environment
files read-only, so edit and review any configuration changes on the host.

From the host repository root, first inspect the version and planned requests:

```bash
sbx --version
sbx env plan .
```

An existing sandbox needs recreation to change its composition. **Back up its
writable-layer files and export important Docker images/volume data first.**
After reviewing the storage warnings below:

```bash
sbx env rm .       # DESTRUCTIVE: may delete the runtime-managed Docker store.
sbx env plan .
sbx env run .
```

Explicitly approve the runtime privilege/storage requests. Do not attempt to
self-elevate inside the old restricted sandbox or bypass SBX with the Mac socket.

## Use and diagnose

As `agent` inside the fresh sandbox:

```bash
docker-sandbox-check            # Default readiness timeout: 30s; maximum 300s.
docker version                 # Must report Client and Server.
docker info
docker buildx version
docker compose version
docker run --rm hello-world
cat /usr/share/yallmo-docker/packages.tsv
```

The check uses `/usr/bin/docker` against the fixed Unix socket, ignores remote
context/TLS/API environment overrides, and requires a server response with data
root `/var/lib/docker` and socket ownership/mode `root:agent`, `0660`. It does not
start a daemon, change permissions, delete sockets or rewrite private Docker
configuration. Each CLI attempt is bounded, including a hung client.

Ordinary CLI commands still honor your saved context and environment. If they
point elsewhere, inspect `docker context show`, `DOCKER_HOST`, `DOCKER_CONTEXT`
and TLS overrides yourself. The kit does not change them automatically.

Use SBX to stop/start the sandbox, not a kit-specific engine manager. Logs,
termination and daemon proxy/certificate handling belong to the runtime. Inspect
SBX diagnostics and its daemon logs (legacy runtimes commonly use
`/var/log/dockerd.log`). The kit's only hook runs as `agent` and requests no
credential environment variables.

| Failure | Check |
| --- | --- |
| No server / readiness timeout | SBX version, assembled autostart label or granted `dockerd@1`, runtime logs and privilege approval. Installing packages alone does not start Docker. |
| Bridge/NAT, cgroup or mount permission failure | Actual daemon capabilities and microVM kernel/security support. Root UID and socket chmod do not fix missing provisioning. |
| Socket access denied / unsafe mode | Runtime socket setup and `/etc/docker/daemon.json` (`group: agent`). Never make the socket world-writable. |
| Pull/build failure | Network policy, registry authentication, and runtime/build/container proxy and CA configuration. Do not disable certificate checks or bake credentials into the kit. |
| Unsupported Ubuntu repository | Docker must publish the workload's codename. Choose a supported workload image; the build never silently substitutes `noble`. |
| Storage error / no space | Runtime disk allocation, storage driver and `docker system df`. The kit never resets or prunes data automatically. |

Default bridge networking and firewall behavior stay enabled. There is no
iptables-disabling or host-network workaround. Runtime policy allows only Docker
Hub registry/auth/blob hosts. Other registries or downloads in Dockerfile `RUN`
steps need separate host-side policy review. Build-time apt traffic uses the
builder's network, not the sandbox runtime allowlist. Published application ports
also need SBX host forwarding; this kit publishes no host ports or Docker TCP API.

## Storage, migration and removal

**This is a storage-contract change from the earlier unvalidated implementation.**

| Execution path | Data lifetime |
| --- | --- |
| Granted `dockerd@1` | Private engine storage survives stop/start and in-place container replacement. **Removing the sandbox deletes it**, even if another sandbox reuses the same name. |
| Legacy autostart label | No kit-managed persistent volume; verify stop/start behavior on the installed runtime. Do not promise recreation persistence. |
| Earlier kit-owned `volume@1` | Its contract retained data after sandbox deletion. That volume is no longer requested by this kit. |

There is no separate 20 GiB volume or capacity guarantee now. Do not add a
`volume@1` at `/var/lib/docker` alongside `dockerd@1`: the specification forbids
that combination.

Before migrating an existing Docker environment, export needed images with
`docker image save` and back up named-volume contents. Prefer a separate test
sandbox first. Do not assume a retained volume from the earlier design will be
attached by the new runtime-managed design. This refactor does **not** delete or
migrate any existing volume; use the installed runtime's documented procedures
and explicit operator approval for destructive cleanup of old retained storage.

To remove the kit:

1. Back up important writable-layer files and Docker data **before** removal.
2. On the host, remove only its entry from `sbxenv.yaml`.
3. Recreate with `sbx env rm .`, `sbx env plan .`, `sbx env run .`. Engine data may
   be deleted; re-adding the kit does not restore it.
4. Check the assembled configuration no longer requests the kit's autostart,
   privileges or registry allowances. Other selected kits may independently
   request overlapping capabilities. Remove separately added Docker-only policy
   rules if any; no kit files need uninstalling inside the replacement sandbox.

Shared workspace writes/ownership changes are not rolled back. No automatic
pruning, retained-volume deletion or Mac Docker cleanup is performed.

## Installation and maintenance

The build installs `docker-ce`, `docker-ce-cli`, `containerd.io`,
`docker-buildx-plugin` and `docker-compose-plugin` from Docker's **signed Ubuntu
repository**. It derives the codename and architecture from the matching workload
image; unsupported distributions, architectures or repositories fail explicitly.
Like the upstream example, package versions are not pinned: rebuilding takes
current repository versions. `packages.tsv` records the engine/plugin package
versions and architectures actually installed. Publish/pin the built kit by
immutable digest when exact reuse is needed.

Only package deltas and required runtime files are exported. No dpkg/apt state,
user/group database, Docker apt-source configuration, private home or whole base
filesystem is overlaid. Generated CA-store and iptables frontend links are
included explicitly. Because the workload's package database is intentionally
unchanged, update the engine by rebuilding/recreating this mixin, not by assuming
`apt upgrade` inside the sandbox manages it.

A clean workload validation stage checks the exported binaries, daemon config,
Buildx and Compose, including non-root use, before producing the mixin. It does
not launch a daemon during an image build.

## Validation

```bash
python3 -m unittest discover -s docker/tests -p 'test_sandbox_docker.py' -v
```

Use PyYAML in an isolated test environment to include descriptor checks. Tests
execute the actual install/export shell with fake apt/dpkg inputs, and exercise
readiness against a synthetic CLI/socket. They do not prove SBX integration.

Before claiming the kit operational, complete the checklist in [`plan.md`](plan.md):
assemble/build the real image, verify its label and selected runtime capability,
then test server access, build/run, Compose, bridge DNS, mounts, published ports,
shutdown, persistence and removal on a **fresh** sandbox. Record the installed SBX
version, Ubuntu release, architecture, engine/plugin versions and storage driver.
