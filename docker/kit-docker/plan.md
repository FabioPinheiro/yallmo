# Plan: optional Docker kit for SBX

Status: proposed; blocked on verifying an SBX-supported daemon execution environment
with the required capabilities. This document does not implement or enable the kit.

## Goal and boundary

Add `docker/kit-docker/` as an optional SBX mixin that provides a usable Docker
CLI and a rootful Docker daemon within the SBX microVM/sandbox boundary. Images,
containers, networks, build cache, and volumes belong to SBX, independently of
Docker Desktop's engine on the Mac.

- Do not mount the Mac's Docker socket or connect to its Docker API.
- Use the sandbox-local Unix socket `/var/run/docker.sock`; do not expose a TCP API.
- Keep the interactive workload, Pi, and Yallmo running as `agent`, not root.
- Start the daemon through SBX lifecycle management, not an interactive terminal.
- Keep the existing workload, Pi, and Zsh kits optional and independently usable.
- Rootless Docker is not the target implementation. Do not require `uidmap`,
  subordinate UID/GID allocations, or a user-level systemd service for this kit.

Here, “independent” means independent Docker engine state and API access, not
independence from SBX's microVM kernel, resource limits, or network policy.

## What the manual setup established

- The initial environment was Linux ARM64 with user `agent` (UID 1000), without
  a Docker CLI, running daemon, or usable Docker socket.
- Docker's official ARM64 static CLI/engine binaries were installed manually at
  `/home/agent/.local/lib/docker/29.10.1/`, with SHA-256 verification.
- `uidmap` and `iptables` were subsequently installed manually. `uidmap` was for
  the earlier rootless approach and is not required for the rootful design.
- Starting `dockerd` initially failed because it could not locate `docker-proxy`.
  Adding the binary directory to `PATH` and setting `--userland-proxy-path`
  explicitly resolved binary discovery, but did not establish a healthy daemon.
- A probe from `agent` initially returned socket permission denied. After the
  permissions were changed, `/var/run/docker.sock` was `root:agent`, mode `0660`.
  A subsequent `docker run --rm hello-world` still could not connect to a daemon.
  Correct socket ownership alone is not proof of daemon readiness.
- Restarting the daemon from the operator's root shell failed while registering
  the bridge driver and creating the iptables NAT chain `DOCKER`:

  ```text
  iptables v1.8.11 (nf_tables): Could not fetch rule set generation id:
  Permission denied (you must be root)
  ```

- That same shell reported:

  ```text
  uid=0(root) gid=0(root) groups=0(root)
  CapEff: 00000000a82425fb
  CapBnd: 00000000a82425fb
  ```

  Both masks exclude `CAP_NET_ADMIN` (bit 12) and `CAP_SYS_ADMIN` (bit 21).
  Missing `CAP_NET_ADMIN` blocks normal bridge/firewall setup; nested mounts may
  additionally require `CAP_SYS_ADMIN` and appropriate kernel/security policy.
  These capabilities cannot simply be enabled by the process when they are absent
  from its bounding set. Root UID, package installation, socket ownership changes,
  and daemon restarts do not repair this provisioning restriction.
- No successful automated `hello-world`, build/run, persistence, or lifecycle
  acceptance has been demonstrated. The earlier report of Docker working is
  superseded by these startup and connection failures.

## 1. Verify the SBX integration contract

This is a blocking provisioning gate, not a problem the image build can solve.
Before implementing lifecycle hooks, inspect the installed SBX version, kit schema,
and a fresh sandbox. Collect `sbx --version`, `sbx env run --help`, and the exact
host-side command used to open the operator's root shell. In that shell, record
`id` and `grep -E 'CapEff|CapBnd' /proc/self/status`.

Choose and document one verified execution model:

1. A daemon running directly in SBX's sufficiently privileged microVM environment,
   with only its SBX-local Unix socket made available to the workload; or
2. A kit-owned daemon inside a workload container provisioned with SBX-supported
   nested-Docker permissions. Recreate the workload if its launch configuration
   must change; root inside the current restricted container is insufficient.

Do not assume a kit lifecycle declaration can grant capabilities or execute in the
microVM. Do not assume full privileged mode is either available or mandatory;
verify the minimum supported permissions and confinement settings for the chosen
model. If neither execution model is supported, record the kit as blocked rather
than falling back to the Mac's engine.

Record:

- Where a lifecycle hook with `user: "0"` executes: the workload container or the
  microVM, and how its permissions compare with the restricted manual root shell.
- Whether rootful Docker can create mounts, cgroups, bridge networks, and firewall
  rules there. UID 0 alone does not establish those permissions.
- Whether `/var/run/docker.sock` is already supplied by SBX, who owns its daemon,
  and whether that daemon is microVM-local rather than the Mac's engine.
- Whether background hooks receive termination signals and how their logs and
  failures are surfaced.
- How root-owned persistent volumes and socket permissions are represented.
- For a microVM-side daemon, how workspace paths and numeric socket group IDs are
  mapped into the workload. Bind-mount source paths resolve on the daemon's
  filesystem, not automatically in the CLI's container. Verify these semantics
  before promising ordinary workspace bind mounts.

If SBX already provides a suitable microVM-local daemon, document that integration
and avoid starting a second daemon over its socket. Otherwise manage a kit-owned
instance. Do not silently use an unknown existing daemon or remove its socket.
If additional permissions are necessary, use only verified SBX options, document
microVM isolation implications, and require operator approval for broader privileges.

## 2. Planned files and composition

| File | Responsibility |
| --- | --- |
| `docker/kit-docker/kit.yaml` | Mixin arguments, storage, and root lifecycle hooks |
| `docker/kit-docker/kit.dockerfile` | Verified engine/CLI, Buildx, and runtime dependencies |
| `docker/kit-docker/docker-service` | Small launcher/control interface for the kit-owned daemon |
| `docker/kit-docker/README.md` | Installation, permissions, operations, troubleshooting, and recovery |
| `docker/tests/test_sandbox_docker.py` | Offline kit, launcher, and configuration contract tests |

Follow existing schema-v3 mixin examples in
`docker/yallmo-sandbox/kit-pi/` and `kit-zsh/`: contribute runtime files without
replacing the workload's entrypoint, user, home, or shell. Do not copy a whole
`/etc/group`, package database, or unrelated base-image filesystem into the mixin.
Verify package-file export also preserves dependencies and necessary configuration.

## 3. Installation

- Build as root using the same Ubuntu-based image argument as the workload.
- Pin Docker and Buildx versions and verify published checksums. The manually
  tested engine version is a starting point, not an instruction to fetch `latest`.
- Support `aarch64`/`arm64`; either support `x86_64`/`amd64` as well or reject it
  clearly. Map Docker and Buildx's architecture naming explicitly.
- Install engine binaries together under a root-owned system location such as
  `/usr/local/lib/docker/<version>/`, with CLI links on the normal system `PATH`.
- Include `docker`, `dockerd`, `containerd`, `ctr`, `runc`, `docker-init`, and
  `docker-proxy`. Check dependencies for the selected engine release.
- Install and verify the Buildx CLI plugin so ordinary `docker build` works with
  the selected modern engine. Compose is optional and outside initial acceptance.
- Install required runtime packages, including `iptables` and CA certificates,
  using `apt-get update` before installation. Verify any additional requirements.
- Never depend on `/home/agent/.pi/agent/bin`, this session's manual installation,
  or a root shell inheriting `agent`'s `PATH`.
- Do not try to repair microVM kernel support by running `modprobe` during an
  image build; diagnose kernel/capability failures at runtime.

## 4. Daemon lifecycle and state

For a kit-owned daemon:

- Implement this lifecycle only after the provisioning gate passes. Use the
  verified SBX root startup hook, background lifecycle, and long-running capability
  where necessary; no systemd requirement. `user: "0"` is not a capability grant.
- Diagnose insufficient capabilities before startup where practical, including
  the effective and bounding sets of the actual daemon execution environment.
  A privileged microVM-side daemon must not be rejected just because its CLI's
  workload container has a restricted capability set. Report provisioning failures
  distinctly from client socket access errors; never treat them as retryable
  installation or ownership problems.
- Start exactly one daemon per socket/data directory. Interactive reconnections
  must not start additional daemons. Never delete a socket or PID file merely
  because an unprivileged client cannot connect.
- Set an explicit daemon `PATH` covering the installed Docker binaries and system
  tools, and an absolute `--userland-proxy-path`.
- Bind only `unix:///var/run/docker.sock`. Keep default bridge networking and
  firewall support unless actual SBX acceptance requires a documented alternative.
  Do not disable iptables, use `--bridge=none`, or switch the acceptance tests to
  host networking to hide the confirmed provisioning failure. Such a restricted
  diagnostic configuration is not the planned usable Docker environment.
- Use a dedicated SBX-managed persistent volume for `/var/lib/docker`, with a
  documented size and root ownership. Keep sockets, PIDs, and execution state
  ephemeral. Verify the chosen storage driver supports that volume's filesystem.
- Forward only explicitly required proxy/certificate environment variables to the
  daemon. Verify registry access through SBX policy; allow only necessary registry,
  authentication, and blob-delivery endpoints. Do not forward OAuth credentials.
- Provide bounded readiness checks using server API responses, not socket existence.
- Expose start/stop/status/logs operations with actionable errors. Startup failure
  must leave the interactive workload accessible for diagnosis.
- Ensure normal sandbox shutdown terminates the daemon cleanly. Document container
  shutdown behavior; do not promise restart-policy behavior without testing it.
- If a supervisor is needed, reuse the repository's established approach without
  accidentally coupling Docker availability to Yallmo service startup.

## 5. Access for `agent`

- Make the socket accessible to `agent` without running the whole workload as root.
- Prefer `dockerd --group agent` if that group exists in the daemon's execution
  environment and matches `agent`'s numeric GID in the workload, avoiding fragile
  group-file merges. Verify a root-owned, group-accessible socket with mode `0660`;
  never use `chmod 666`.
- For an already-running daemon, root may temporarily apply
  `chgrp agent /var/run/docker.sock` and `chmod 660 /var/run/docker.sock` where
  the group mapping is valid. Persist access through daemon configuration, not
  repeated chmod commands. This fixes client access only, not daemon startup or
  missing capabilities.
- Confirm `docker info`, `docker build`, and `docker run` work as UID 1000.
- Leave the default Docker context usable without `DOCKER_HOST` overrides. Detect
  conflicting user overrides and report them rather than changing private config.
- Document that Docker API access grants root-equivalent control within the daemon's
  SBX boundary, including accessible sandbox mounts. It must not imply Mac access.

## 6. Environment integration and operator documentation

Add an optional kit entry to the root `sbxenv.yaml` only when implementing and
reviewing the integration on the host; this plan does not edit the protected file:

```yaml
# Append to the existing kits list; preserve the workload/Pi/Zsh entries.
- source: ./docker/kit-docker
  args:
    image: docker.io/fmgp/yallmo:latest
```

Document the verified kit ordering, version arguments, registry policy, disk sizing,
and required approvals. Kit additions require the documented SBX recreation flow.
Do not invent a privileged-mode flag or infer support from generic Docker CLI
options. Document the exact supported SBX provisioning steps and required approval
for either microVM-side daemon access or a nested-capable workload. Make any launch
configuration change on the host, not by attempting to self-elevate inside SBX.
Update `docker/README-DOCKER.md` with a link and distinguish this daemon from
ordinary Docker Desktop usage.

Cover socket permission errors, duplicate-daemon detection, missing `docker-proxy`,
registry/proxy failures, unsupported storage filesystems, mount/cgroup/netfilter
failures, and disk exhaustion. Preserve data by default; reset/prune instructions
must be explicit, destructive, and opt-in. Never add automatic pruning.

## 7. Tests and acceptance gates

### Offline tests

- Validate mixin schema shape, pinned versions/checksum handling, architecture
  selection, exported files, and preservation of the workload user/entrypoint.
- Test the launcher with fake commands: explicit proxy path and environment,
  readiness timeout, duplicate startup, permission failures, shutdown, and logs.
- Cover UID 0 with the observed restricted capability mask, bridge/NAT permission
  failure, and a stale but accessible socket. None may be reported as ready.
  Test the distinction between restricted client and daemon execution environments.
- Assert no Mac socket mount, TCP Docker listener, real credentials, world-writable
  socket, or dependency on the manually installed home-directory binaries.
- Run existing sandbox composition and lifecycle tests to detect regressions.

### Fresh SBX acceptance (required)

0. Pass the SBX provisioning gate: record the supported daemon execution model,
   actual daemon capabilities, required kernel/security settings, and a successful
   bridge/firewall setup. If SBX cannot support it, stop and report the blocker.
1. Create a clean sandbox with the kit and verified provisioning configuration;
   do not reuse manual package/binary changes.
2. As `agent`, confirm `docker version` reports both Client and Server and
   `docker info` reports the intended SBX-local engine and data root.
3. Run `docker run --rm hello-world` and verify ordinary bridge networking/DNS
   and registry pulls under the configured SBX network policy.
4. Build and run a small image as `agent`, including a `RUN` step to exercise the
   build executor, not just image metadata creation. Verify Buildx is installed.
5. Test a workspace bind mount and a named volume; check ownership and sandbox
   filesystem visibility. Test a published container port through SBX forwarding.
6. Disconnect all shells and reconnect: the same engine remains usable, without a
   duplicate daemon. Stop/restart SBX and verify image/volume persistence.
7. Verify documented removal/recreation retention semantics separately; restart
   persistence does not prove that removing a sandbox retains its volume.
8. Reproduce the project's `docker/sherpa-onnx/` image build/run and container tests;
   keep any model/provider/network blockers separate from Docker provisioning.
9. Verify the engine endpoint is internal to SBX and no Mac Docker API is consumed.

Acceptance requires successful server API calls, build/run tests, UID-1000 access,
and lifecycle checks. CLI help output or an existing socket alone is insufficient.
Record the tested SBX version, architecture, engine/Buildx versions, storage driver,
required privileges, and any remaining limitations before marking this complete.
