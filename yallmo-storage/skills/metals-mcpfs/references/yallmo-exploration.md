# Yallmo exploration: evidence and recovery

## Scope and versions

Recorded 2026-12-14 in the Linux arm64 Yallmo sandbox, as non-root `agent`:

- Metals MCP **1.6.9**.
- MCPFS commit **48b359f59fb58b7d679594d42dadaa205fd2e62c**.
- Scala **3.10.1**, sbt **2.0.9**, Bloop/plugin **2.1.2**, JDK **25.0.5.1**.
- Actual FUSE mount in the sandbox, not merely a raw MCP handshake.
- No formatting, refactoring or test execution was requested. The explicit Bloop
  export **did compile RPC main/test fixture sources as a build side effect**.
  This is why even build-metadata generation must be treated as code execution.

This is point-in-time evidence, not a guarantee of other versions or every tool.

## First attempt: existing checkout metadata was not portable

`mcpfs-metals WORKSPACE MOUNTPOINT` successfully exposed all 17 tool files.
`list-modules` reported no build targets. `import-build` failed at the MCPFS
boundary with nonzero exit and:

```json
{"error":{"message":"request timeout after PT5S"}}
```

The existing workspace's `.metals/metals.log` reported:

- An H2 AUTO_SERVER connection refused at a localhost port, then fallback to an
  in-memory database. Existing host-side metadata/locks were not usable here.
- Bloop compiler/dependency paths pointing at `/Users/.../Library/Caches/Coursier/`
  that did not exist in Linux.

These are **build/index state problems**, not evidence that MCPFS cannot transport
Metals tools. The original `.metals`, `.bloop` and `.bsp` files were not deleted,
rewritten or "fixed" by path substitution. No host editor process was stopped.
Generated logs/cache activity occurred normally; tracked Scala sources were not edited.

## Recovery used for this experiment

1. Unmounted the first mount.
2. Made a sandbox-local temporary copy of **current working-tree** tracked build
   and module files (692 files at the time). This was a buildable source snapshot,
   not a copy of private `yallmo.yaml`, runtime storage, dependency directories or
   generated `.metals`/`.bloop`/`.bsp`/`target` state. A clean separate worktree is
   another option, but by itself does not include uncommitted changes.
3. Tried native sbt BSP using the documented `--default-bsp-to-build-tool` Metals
   override. It generated an sbt BSP configuration, but module discovery did not
   become ready during the bounded attempt. This does not establish a general
   incompatibility between sbt 2 and Metals; the path was not debugged fully.
4. Stopped that mount. In the **temporary copy only**, added a separate sbt plugin
   file containing:

   ```scala
   addSbtPlugin("ch.epfl.scala" % "sbt-bloop" % "2.1.2")
   ```

   Then ran the explicit fallback command:

   ```bash
   sbt 'reload; bloopInstall'
   ```

   This succeeded and exported 44 local build-target configurations. It was an
   external build-tool fallback, **not an MCPFS tool-call success**. Metals had
   rewritten the temporary auto-generated `project/metals.sbt` for the native sbt
   attempt, so the separate plugin file was necessary. Do not copy this workaround
   into the original project blindly or manually edit auto-generated files.
5. After shutting down the temporary mount, preserved its native-sbt `.metals`
   and `.bsp` state under alternate names in that temporary directory. Fresh
   Metals state then selected the local Bloop configurations. This was confined
   to the experiment's own workspace, not deletion of another session's database.
6. Mounted again with ordinary `mcpfs-metals TEMP_WORKSPACE MOUNTPOINT`, triggered
   initialization with one `list-modules`, waited for indexing (about six seconds
   in its log), then queried again. Module discovery succeeded.

For a new project, start with normal import and local generated metadata. This
recovery is a diagnosis record, not a mandatory sequence for every invocation.
Long imports should generally be bootstrapped outside the five-second MCPFS call
window. Never repeatedly invoke imports solely because the client timed out.

## Successful exploration through executable tool files

All commands below went through `MOUNT/tools/*` and therefore through MCPFS, not
manual source searching disguised as MCP evidence.

### Modules and symbol discovery

- `list-modules '{}'`: **44** JVM/JS/test build targets, including `model`, `modelJS`,
  `core`, `coreJS`, `filesystem`, `filesystemJS`, `rpc`, `rpcJS`, `scalamode`,
  `scalamodeJS`, `server`, `repl`, `webHarness`, and fixture/test targets.
- `glob-search --query ScalaExecutor`: companion object and trait
  `fmgp.yallmo.tool.scalamode.execution.ScalaExecutor`.
- `typed-glob-search '{"query":"ScalaExecutor","symbolType":["trait","object"]}'`:
  the same two kinds with fully qualified names.
- `glob-search --query AgentCatalog`, `ServerApplication`, `FilesystemApi`, and
  `ScalaCodeExecutors`: found the corresponding Yallmo types.
- Broad `glob-search --query Rpc`: mixed project, test and dependency symbols and
  an explicit truncation warning. Prefer a specific name or typed query.

### Source and documentation

Successful `get-source` calls, with explicit module context:

| Symbol | Module | Finding from returned source/docs |
| --- | --- | --- |
| `fmgp.yallmo.tool.scalamode.execution.ScalaExecutor` | `model` | Host-supplied execution contract; `forEnvironment` fails closed by default; `execute` takes timeout, output-byte budget and trusted dependency coordinates. |
| `fmgp.yallmo.tool.scalamode.execution.ScalaCodeExecutors` | `core` | JVM/process implementation and factory; Node path delegates to `ScalaJsCompiler.make`; JVM executor rebinding rejects `JsNode`. |
| `fmgp.yallmo.orchestration.AgentCatalog` | `core` | Lazy runtime/provider caches under a semaphore; explicit credential replacement; failures not cached; initialized rooted filesystems retained for rebinding. |
| `fmgp.yallmo.server.application.ServerApplication` | `server` | Trusted in-process composition of catalog, orchestration and tool environment; standalone factory adds execution lifetime/request policy through `ServerExecutionService`. |
| `fmgp.rpc.Rpc` | `rpc` | `bind` builds host dispatch; `client` makes the typed remote interface; inline derivation builds the contract. Domain failures and sanitized infrastructure failures are separate. |
| `fmgp.yallmo.tool.scalamode.FilesystemApi` | `scalamode` | Combined `FsRead`/`FsWriteApi` snippet view only when the host explicitly grants both; unary write view deliberately omits scoped writers and upload streams. |

`get-docs` returned meaningful ScalaDoc for `ScalaExecutor`, `AgentCatalog`,
`ServerApplication` and `Rpc`. The detailed `ScalaExecutor` source returned by MCP
was byte-for-byte identical to the current source file (checked with `cmp`).

Warm calls in this run were about **11–19 ms** for module listing, symbol search,
source retrieval and docs. These are local observations, not a benchmark promise;
startup, downloads and indexing took much longer.

## Partial/failed capabilities: do not overclaim

- `inspect --fqcn ... --module ...` for the above types returned only an empty
  body and `[Inspected from 'MODULE' module]`, even though search/docs/source worked.
- `get-usages` for `ScalaExecutor` returned empty output. This did **not** prove
  the type was unused; source retrieval already showed imports/references.
- Metals logged a misconfiguration warning for 44 build targets, missing Java
  sources, and duplicate H2 top-level-symbol insertion warnings while indexing
  Scala sources. The precise cause of empty inspection/usages was **not resolved**;
  do not attribute it conclusively to one warning.
- Native sbt BSP readiness and compiler-backed member inspection still need a
  separate investigation. No compile/test MCP tool was validated against Yallmo.
- Despite the documented default outline mode, local `get-source` calls without
  `--detailed` returned full source bodies in this version/run. Inspect actual
  output and limit what enters context; do not assume guaranteed redaction.
- No automatic long-running-call retry or MCPFS timeout change was implemented.

## Cleanup and next checks

The exploration mount was cleanly unmounted and the temporary workspace's own sbt
server was shut down with `sbt shutdown`. The live Yallmo server and its sbt process
were left running. A reusable Bloop daemon may remain; do not stop it globally if
other workspaces could share it. No mounts should be left from this experiment.

The temporary workspace/log paths are ephemeral; this document preserves the
relevant results without making them required runtime paths. Useful next checks:

1. Diagnose target misconfiguration and make `inspect` return real members.
2. Validate SemanticDB-backed `get-usages` after a trusted narrow compile.
3. Evaluate long-call cancellation behavior for import/compile/test separately.
4. Repeat on amd64 and with the chosen newer Metals version, if upgraded.

For bridge-only verification in an empty workspace, use
`bash docker/tests/smoke_metals_mcpfs.sh`; that is a different claim from successful
project compilation or full semantic navigation.
