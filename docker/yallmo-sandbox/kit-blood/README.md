# Blood for Docker SBX

This optional mixin installs [Blood 0.0.26](https://github.com/anomalyco/blood/releases/tag/v0.0.26),
Clang, LLD (`wasm-ld`), Bubblewrap and the offline `yallmo-blood` adapter. It
uses checksum-pinned Linux ARM64 and x86-64 Blood releases. Native builds target
the sandbox's CPU and Linux ABI, not the host OS.

## Enable on the host

Add this entry under `kits:` in the repository's `sbxenv.yaml`, matching the
`kit-yallmo` image tag or digest, then recreate the sandbox. The adapter needs
working unprivileged user namespaces; no extra mounts, elevated privileges or
Docker daemon access are needed. Do not relax sandbox controls to pass a probe.

```yaml
  - source: ./docker/yallmo-sandbox/kit-blood
    args:
      image: docker.io/fmgp/yallmo:latest
```

## Native Linux and WASI Preview 1

```sh
blood new hello
cd hello
blood check
blood test
blood build
blood run
blood build --target wasm32-wasi -o hello-wasi.wasm
```

The generated program prints to stdout. Use a WASI Preview 1 host to run
`hello-wasi.wasm`. Blood's WASI support is limited to standard I/O.

## Bare WebAssembly

`wasm32-unknown` has no stdout. For a module callable by a host, use `@export`
and `--emit cdylib`. From the checkout root, build the [calculator example](examples/wasm/):

```sh
cd docker/yallmo-sandbox/kit-blood/examples/wasm
blood build --target wasm32-unknown --emit cdylib -o /tmp/calculator.wasm
```

The module exports `add(i32, i32) -> i32`. See [the smoke test](tests/smoke.sh)
for Node.js examples of running both modules. For more details, run `blood guide ffi`
or read the bundled upstream skill at `/opt/blood/share/skill/SKILL.md`.

## Offline adapter (Linux)

```sh
yallmo-blood probe wasm
yallmo-blood probe native
yallmo-blood wasm < /usr/share/kit-blood/examples/preview/switches.blood > surface.wasm
yallmo-blood native < main.blood
```

Each target accepts one nonempty UTF-8 source file (128 KiB maximum). A probe
uses no stdin and succeeds only when its required controls and toolchain work.
The Wasm probe verifies locked dependencies offline, compiles the bundled switches
fixture and validates its surface ABI (allow up to 120 seconds at startup). The
native probe compiles and runs a fixed `main` through both namespaces. Probes
produce no stdout. Failures are nonzero and report bounded diagnostics on
stderr. Callers must check the exit status, not treat file creation as success.

- **Wasm** uses the tracked `resources/package.blood`, `package.lock` and
  `frame.blood`. Submit one source in namespace `preview` defining `Model`,
  `Msg`, `draw` and `on` with the same interfaces as the switches example. On
  success stdout is only the raw `surface.wasm` bytes (8 MiB maximum), not JS,
  HTML, base64 or log text. `blood-ui-v1` requires the import-free surface ABI:
  the lifecycle, input, edit, rendering and accessibility exports in `frame`,
  Blood's runtime helpers, and a single unshared memory, capped at 64 MiB by
  the linker. The adapter checks the ABI without executing Wasm. A browser host
  must independently validate the module and limit its execution.
- **Native** builds a `pub fn main` with no third-party dependencies and runs
  only the resulting ELF in a new namespace. The runner receives no source,
  compiler, `/proc`, inherited environment or user arguments. Zero exit yields
  UTF-8 stdout (64 KiB maximum; nonprinting characters other than newlines
  and tabs are removed to protect terminal users). Nonzero exit, timeout, malformed text or a
  stream limit produces no stdout and never falls back to running outside the
  sandbox.

The Linux boundary targets **operator-controlled single-tenant SBX/hosts**, not
hostile multi-tenant deployment. Run as an unprivileged service account with a
trusted kit/toolchain and ordinary system directories (`/usr/bin`, `/usr/lib`,
`/usr/include`, `/opt/blood`) containing no private or writable host mounts.
Bubblewrap creates separate user, mount, PID, IPC, cgroup, UTS and network
namespaces. It clears the environment, drops capabilities, prevents nested user
namespaces, and sees no checkout, home directories, credential/socket paths or
host tmp. Compilation mounts the compiler, system toolchain, locked package
cache and a new read-only `/proc`; native execution mounts only its executable,
loader and selected glibc runtime libraries. Both use a seccomp policy blocking
network sockets and selected kernel interfaces; native forbids child processes
and threads. The adapter never runs `ldd` on submitted output.

| Limit | Compile | Native run |
| --- | ---: | ---: |
| CPU affinity | 1 logical CPU | 1 logical CPU |
| CPU time, per process | 90 s | 2 s |
| Wall time | 120 s (native probe: 20 s) | 5 s |
| Address space, per process | 3 GiB | 256 MiB |
| Tasks in PID namespace | 8, including sandbox helper/reaper | no forks/threads |
| Writable tmpfs size | 256 MiB | 16 MiB |
| Regular file size | 128 MiB | 16 MiB |
| Open files, per process | 128 | 128 |

Source input has a 10 s deadline. Kernel cores are disabled. Exceeding 32 KiB
of captured stderr in either phase fails the job; the adapter sanitizes and
bounds diagnostics. Cancelling via SIGTERM kills the Bubblewrap session and
its PID namespace; Bubblewrap's parent-death handling also covers a killed
caller. There is no delegated cgroup requirement: memory is bounded per process,
**not** by a cgroup aggregate, and concurrent calls add up. Operators should
bound concurrency and provide outer workload limits, especially on small hosts.

## Provision and verify

The image build provisions pinned upstream deps as `agent` in a fresh staging
cache, checks that the checked-in lock did not change, and installs only the
package trees and provenance receipts (not Git mirrors) as a root-owned seed
that `agent` cannot modify. The offline Docker check runs `pkg fetch --frozen`
as `agent` against a temporary copy, because Blood requires the cache to be
owned by its caller. The Wasm adapter mounts the kit seed read-only and makes
its caller-owned copy in each build's private, size-limited tmpfs. It does not
import `~/.cache/blood`, honor a `BLOOD_PKG_CACHE` override, contact GitHub, or
fall back to another target.

To provision and test a checkout inside a supported SBX with Blood 0.0.26 at
`/opt/blood`, Clang 16+, `wasm-ld`, Bubblewrap with `--size` and
`--disable-userns`, `libseccomp.so.2`, Python 3.8+ and Node.js:

```sh
kit=docker/yallmo-sandbox/kit-blood
work=$(mktemp -d)
cp -R "$kit"/{bin,resources,examples} "$work/"
# This provisioning step needs Git and network access to the pinned upstream.
bash "$work/resources/provision-packages.sh" "$work/packages"
# The probes and all builds/runs below use no network or developer cache.
python3 "$kit/tests/adapter.py" "$work/bin/yallmo-blood"
rm -rf "$work"
```

The adapter test exercises real Wasm switches, both probes, native execution,
negative inputs, cancellation, and native visibility of secrets and host paths.
In an installed SBX, run `python3 "$kit/tests/adapter.py" "$(command -v yallmo-blood)"`
as `agent` to test against the shipped root-owned seed rather than a local copy.
The existing image smoke test checks the general-purpose compiler separately
(native, WASI, bare `add` export). To repeat it inside SBX:

```sh
bash docker/yallmo-sandbox/kit-blood/tests/smoke.sh
```
