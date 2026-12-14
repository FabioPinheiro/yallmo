# Optional MCPFS kit

A sandbox **mixin** adding [OpenAI MCPFS](https://github.com/openai/mcpfs), a developer
experiment exposing MCP servers as a read-only filesystem. Resources and skills
become files; tools become executable shell commands. **Not production-ready.**

Includes `mcpfs`, `mcpfs-fusefs`, `mcpfs-virtiofs`, Bash, FUSE 3 (including the
root-owned setuid `fusermount3` helper), OpenSSL runtime libraries and CA certificates.
Rust/Cargo, the C compiler, pkg-config, OpenSSL headers, Git and Python are build/test
prerequisites installed **only in the builder**, not added to the runtime by this kit.
No MCP server, automatic mount, credentials, home directory, entrypoint, persistent
volume or network allowlist is configured. The virtio-fs backend is included but
starting a VM/VMM and its device provisioning are outside this kit.

## Enable on the host

Add this entry to the existing `kits` list in the root `sbxenv.yaml`, preserving the
other entries and settings. The environment file is protected inside the sandbox.
Use exactly the workload's `image` argument (preferably the same immutable digest):

```yaml
  - source: ./docker/yallmo-sandbox/kit-mcpfs
    args:
      image: docker.io/fmgp/yallmo:latest
      mcpfs_revision: 48b359f59fb58b7d679594d42dadaa205fd2e62c
```

Requires an Ubuntu workload with the named runtime packages, on amd64 or arm64.
The builder imports the pinned **Rust 1.95.0** toolchain from the official
`rust:1.95.0-slim-bookworm` image: upstream uses match-arm `if let` guards, which
Ubuntu 26.04's Rust 1.93 cannot compile. Native dependencies still come from the
workload's apt repositories; no remote installer or different apt codename is used.

Requires a runtime that actually permits non-root FUSE mounts. The upstream
`com.docker.sandbox/fuse@1` capability describes an openable `/dev/fuse` and mount
support, including `CAP_SYS_ADMIN` in the bounding set, independently of
`privileged@1`. However, **SBX v0.56.0 rejects that capability type**. Its declaration
is currently commented out in `kit.yaml` to allow resolution on that release.
On the user's existing sandbox composition, mounting and tool execution worked
without this declaration; that does not establish support in every SBX composition
or a standalone least-privilege configuration.

On runtimes supporting `fuse@1`, enable the declaration and approve it on the host.
The grant is sandbox-wide and makes `CAP_SYS_ADMIN` reachable through every
setuid-root program, not only `fusermount3`. See the
[upstream FUSE capability contract](https://github.com/docker/sandbox-kit-spec/blob/main/docs/spec/capabilities/com.docker.sandbox/fuse@1.md).
There is no automatic privileged fallback, chmod of `/dev/fuse`, `allow_other`, or
custom root startup hook. Installing binaries alone cannot grant FUSE access:
review the runtime and composition on the host, then use the live smoke test.

Kit changes require recreation. **Back up sandbox-local files and any Docker data
first**; removing a sandbox may delete its runtime-managed Docker store. On the host:

```bash
sbx --version
sbx env plan .
# Only after reviewing the plan and backing up:
sbx env rm .
sbx env run .
```

## Mount a server manually

Inside the fresh sandbox as `agent`, use a sandbox-local mountpoint, **not a shared
host workspace or a directory containing files**:

```bash
mcpfs --help
mcpfs-fusefs --help
fusermount3 --version
ls -l /dev/fuse
mkdir -p "$HOME/mcp/openai-docs"
mcpfs-fusefs mount https://developers.openai.com/mcp "$HOME/mcp/openai-docs"
```

The mount runs in the foreground. In a second sandbox terminal:

```bash
ls "$HOME/mcp/openai-docs/tools"
"$HOME/mcp/openai-docs/tools/search_openai_docs" --help
"$HOME/mcp/openai-docs/tools/search_openai_docs" --query 'Responses API streaming'
fusermount3 -u -- "$HOME/mcp/openai-docs"
```

If SBX policy blocks the endpoint, explicitly allow only the required host from
the host terminal, for example:

```bash
sbx policy allow network --sandbox yallmo-sandbox developers.openai.com:443
```

Other HTTP servers and any subprocesses launched through `stdio://` need their own
reviewed policy, software and authentication. This kit does not bundle arbitrary
MCP server runtimes or bypass egress controls. Never bake bearer tokens into the kit,
environment file or repository. Authenticated endpoints must use HTTPS. The mount
process must receive credentials through an explicitly reviewed secret mechanism.

**A read-only mount does not make MCP tools read-only.** Executing a tool can change
remote state using the daemon's credentials; a timed-out call may already have done
so. Reading a tool script or its help does not execute the tool. Use trusted MCP
servers only: their catalogs are processed immediately at mount startup. Only
resources, skills and tools are mapped, not all MCP protocol interactions.

If mounting fails, inspect the FUSE capability approval, device permissions, setuid
helper and runtime mount/security policy. Do not fix it with world-writable device
permissions or `--privileged`. Stop/unmount manually before stopping the sandbox;
mounts are not persistent or automatically recreated.

### Missing `/etc/mtab` during unmount

SBX v0.56.0 was observed to omit `/etc/mtab`: mounting, tool discovery and invocation
worked, but `fusermount3 -u` failed with `failed to open /etc/mtab`. The kit now exports
the standard `/etc/mtab -> /proc/self/mounts` symlink and validates it in the runtime
check stage. It is generated system layout, not a file listed by the FUSE package.
The launcher and smoke test refuse to create new mounts while it is missing.

For an already-running sandbox, an **administrator/root shell inside that sandbox**
can restore the link (this intentionally fails rather than overwriting an existing
file or link):

```bash
ln -s /proc/self/mounts /etc/mtab
```

Then, as the original mount owner, unmount the exact path reported by the failed
smoke test with `fusermount3 -u -- /tmp/metals-mcpfs-smoke.XXXXXXXX/mount` (substitute
the actual path). A timed-out daemon may leave a disconnected FUSE mount: restore
the link and unmount before removing temporary files. **Do not recursively delete
the still-mounted directory.** Rebuild/recreate the kit for the durable fix; back up
sandbox-local data first. No additional device permissions are needed for this fix.

## Try Scala Metals through MCPFS

Agent workflow: [Metals MCPFS skill](../../../yallmo-storage/skills/metals-mcpfs/SKILL.md)
with [actual Yallmo exploration results](../../../yallmo-storage/skills/metals-mcpfs/references/yallmo-exploration.md).

Use **both `kit-yallmo` and `kit-mcpfs`**. The workload now installs the standalone
`metals-mcp` launcher in addition to the editor language server. Its small wrapper
initializes the existing per-user Coursier caches and does not write status to stdout.
Rebuild/recreate the workload as well as the MCPFS kit; older images containing
only `metals` do not supply the standalone executable. See
[Metals MCP documentation](https://scalameta.org/metals/docs/features/mcp/).

After enabling the MCPFS kit on the host and recreating with FUSE approval, run
inside the sandbox from the **Scala repository root**:

```bash
metals-mcp --version
mkdir -p "$HOME/mcp/metals"
mcpfs-metals "$PWD" "$HOME/mcp/metals"
```

This stays in the foreground and launches:

```text
mcpfs-fusefs mount stdio:// MOUNTPOINT -- \
  metals-mcp --workspace WORKSPACE --transport stdio
```

There is no HTTP listener, bearer token, port forwarding or separate server to
manage. MCPFS owns the stdio child; do not start a second Metals instance for this
mount. The helper requires separate, existing directories and an empty unmounted
mountpoint. It cannot detect all SBX host-shared directories: choose a sandbox-local
path yourself. Do not mount over project files, or inside the source tree.

From another sandbox terminal (the tool names below were verified against Metals
**1.6.9**, which advertised 17 tools):

```bash
ls "$HOME/mcp/metals/tools"
cat "$HOME/mcp/metals/tools/compile-module" # Description/schema; no execution.
"$HOME/mcp/metals/tools/list-modules" --help

# Build import can run build definitions and download dependencies.
# Only do this for a trusted checkout:
"$HOME/mcp/metals/tools/import-build" '{}'
"$HOME/mcp/metals/tools/list-modules" '{}'

# Choose a real module name from list-modules, not a filesystem directory:
"$HOME/mcp/metals/tools/compile-module" --module 'YOUR_MODULE_NAME'
"$HOME/mcp/metals/tools/glob-search" --query 'ScalaExecutor'

# Use each tool's --help for the installed version's exact parameters.
fusermount3 -u -- "$HOME/mcp/metals"
```

An empty/new workspace can expose tools before it has imported build targets.
Indexing/build import may take time. If compilation/search has no targets, inspect
the project-local `.metals/metals.log`, then run `import-build` and `list-modules`.
Dependency/build downloads still need the workload's existing network policy;
stdio removes only the network hop between MCPFS and Metals. Do not concurrently
use the same `.metals` state from separate editor and standalone Metals processes;
use a separate worktree for an independent experiment if needed.

For an isolated live acceptance test inside the FUSE-approved sandbox:

```bash
bash docker/tests/smoke_metals_mcpfs.sh
```

This creates an empty temporary workspace, mounts its Metals server, reads tool
help, invokes `list-modules`, unmounts and cleans up. It does **not** import or
compile the repository. A successful empty-workspace response is `No modules
(build targets) found, try running import-build` (wording may vary by version).

**Timeout caveat:** the pinned MCPFS starts cancelling an MCP tool request after
five seconds without a response. Initial build imports, compilation and tests may
exceed that window; the successful discovery smoke test does not establish that
all long-running Metals operations will complete through this experimental bridge.
A timeout is not proof that the operation did not start or change state. Inspect
Metals logs/build state before retrying; use a direct MCP client when necessary.

The helper is deliberately manual: no startup hook, automatic build import,
formatting, compilation or test execution. Those operations and Scalafix can run
project code and/or change files. Mounts do not survive sandbox recreation.

## Build and validate

**Validated:** Linux arm64 build against `yallmo:local` (Ubuntu 26.04), upstream
workspace tests, fresh-workload library/CLI checks, final scratch-overlay export,
and all 11 offline kit/helper tests. The updated Yallmo workload also builds.
A disposable container composed from that workload and the MCPFS overlay passed
`smoke_metals_mcpfs.sh` as `agent`: Metals **1.6.9**, all **17** tool files, generated
help, `list-modules` invocation, and clean FUSE unmount. The container used explicit
`/dev/fuse` device access and `SYS_ADMIN`, not blanket privileged mode, and mounted
no host workspace. This verifies the bridge, **not SBX capability provisioning**.
User validation on **SBX v0.56.0** confirmed assembly, mounting, 17 tool files and
`list-modules`, but unmount failed due to missing `/etc/mtab`. The new symlink fix
and preflight checks have offline regression coverage; a rebuilt live SBX unmount
still needs validation. amd64 and compilation/tests on this repository also remain
unvalidated.

MCPFS defaults to the full commit ID above. `mcpfs_revision` accepts only a full
lowercase 40-character Git commit ID, not a branch or tag. Cargo uses the upstream
lockfile (`--locked`). Apt versions remain repository-selected; record/reuse an
immutable built kit for exact deployment. Installed provenance lives under
`/usr/share/mcpfs/`: revision, build toolchain, runtime package manifest, license
and upstream README. Runtime updates require rebuilding/recreating; package metadata
is deliberately not overlaid into the workload's dpkg database.

The Dockerfile runs upstream workspace tests (excluding the explicitly ignored live
FUSE test), then checks all three CLIs and library resolution as an overlay on a
fresh workload. For a local runtime-check image from the repository root:

```bash
docker build --build-arg YALLMO_IMAGE=yallmo:local \
  --target mcpfs-check -t yallmo-mcpfs:validation \
  -f docker/yallmo-sandbox/kit-mcpfs/kit.dockerfile \
  docker/yallmo-sandbox/kit-mcpfs
python3 -m unittest discover -s docker/tests -p 'test_sandbox_mcpfs.py' -v
```

The default final image is a **scratch filesystem overlay for SBX**, not a standalone
container. Build/runtime checks do not prove host SBX assembly or FUSE provisioning.
Fresh-SBX acceptance still requires mounting a trusted server, listing/reading its
resources/skills, invoking a harmless tool and cleanly unmounting as `agent`. Test
amd64 and arm64 separately before claiming both validated.

To remove, unmount first, remove only this kit entry on the host, then back up and
recreate the sandbox. Remove separately added server-specific network rules if no
longer needed. Nothing automatically removes remote side effects or workspace writes.
