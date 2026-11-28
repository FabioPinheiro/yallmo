# Scala execution (`scalamode`)

Scalamode is one tool, registered once by `ApplicationTools`. Its callable name and model-facing schema remain
`scalamode` and exactly `{"code":"..."}`. Extra fields (including environment, safety, mode or dependencies) are rejected.
Submit a Scala block body; its last expression is returned. Plain values and inferred environment-free
`ZIO[Any, E, A]` effects both work. The child ZIO runtime executes effects and owns failure reporting and finalization.

## Trusted execution environments

| Wire value | Execution | Source and imported API |
| --- | --- | --- |
| `jvm` (default) | JVM | Checked source: safe import, capture checking and modularity; restricted `ScalaToolApi` facade |
| `js-node` | Scala.js / Node | Same checked source policy and facade; reviewed Scala.js products/dependency mappings only |
| `jvm-unrestricted` | JVM | Ordinary Scala with real `import zio.*`; no safe import, capture-checking or modularity flags in either compiler phase |

An agent's trusted top-level configuration selects its environment, independently of model generation settings:

```yaml
agents:
  my-agent:
    agentType: OAIAgent
    providerIds: [local]
    scalamodeExecution: jvm-unrestricted
```

Omission selects checked JVM. Explicit null and unknown selections are rejected. Resolution captures the executable,
description, services and settings in the same agent generation; no global default executor is mutated.
Configured Node execution requires the same startup-provisioned Node engine as manual selection.

The operator-only `agents.invoke` selector is also named `scalamodeExecution`. It is permitted only on an explicit
Scalamode ToolCall under existing operator authorization. Omission uses the selected agent configuration;
explicit `jvm` always selects checked JVM, even for an unrestricted agent. The browser distinguishes **Use agent
configuration**, **Checked JVM**, **Scala.js / Node**, and **Unrestricted JVM**. Overrides retain the exact bound services,
limits, dependency grants and approval wrappers. Approval sees the effective environment-specific definition before
compilation or service effects. Opaque custom functions must explicitly support selection; metadata/name matching never
reconstructs their implementation. Unavailable environments fail; there is no fallback or automatic escalation.
The REPL remains a server client, not an alternate local execution path.

### Checked JVM and Node

Automatically imported:

```scala
import fmgp.yallmo.tool.scalamode.{ScalaToolApi as tool}
import tool.*
```

`tool.api` / `api` prints a fixed API greeting. `ZIO` is a restricted facade with `succeed`, `fail`, `attempt`,
`fromEither`, `foreach` and `unit`, not the full library companion. For example:

```scala
ZIO.foreach(List(1, 2, 3))(n => ZIO.succeed(n * 2)).map(_.sum)
```

The result is `12\n`. Callbacks remain compiler-checked. Direct file/network/process/environment access, reflection,
casts, global printing and full ZIO runtime acquisition are rejected by the compiler. Lexical checks additionally
reject annotations, Unicode escapes, backticks and safety overrides, conservatively including in literals/comments.
Reviewed public capability helpers retain their narrow `@caps.assumeSafe` bridges. Safe mode is defense in depth,
**not an OS sandbox or hostile-code containment guarantee**.

Node uses a retained server-owned compiler/linker workspace, with fresh Node children for every evaluation and
bounded workspace rotation. Node 22.4+ with native WebSocket and pinned cached compiler/dependencies must be provisioned.
It has no unrestricted variant, browser execution or WASM path. Unsupported dependency/product grants fail before
execution; there is no service stripping or JVM fallback.

### Unrestricted JVM

Automatically imported: real `zio.*`, without `ScalaToolApi as tool` or `tool.*`:

```scala
for {
  _ <- Console.printLine("hello")
  value <- ZIO.attempt(java.nio.file.Path.of(".").toRealPath().toString)
} yield value
```

`Console.printLine` is the supported printing convention, not confinement. Direct `System.out` / `Predef.println`
are also allowed; stdout captures explicit prints followed by the printed final value. Successful ZIO logs remain
separate. Normal imports, annotations and backticks are permitted. Generated wrappers carry `@experimental` to use
existing safe-compatible service signatures; this does not enable safe/capture-checking/modularity compilation.

Unrestricted code has the server process's **OS-user authority**, not automatically root/admin. It can directly access
files, network, child processes and inherited environment/credentials. RPC roots constrain RPC operations, not direct
JVM access. Do not expose this execution to untrusted callers or claim sandboxing.

Relative paths in the actual evaluated child resolve against the server's **startup working directory**, captured by
the JVM executor at startup, not an agent RPC root, workspace storage root or temporary build directory. Compilation
still runs in an invocation-local temporary directory. Runtime source arguments, log and timing-marker paths are
absolute when runtime CWD differs; temporary sources/build/logs/markers are cleaned up together. Checked environments
retain their temporary execution CWD. Trusted embedded callers may supply the executor's `workingDirectory` seam.

## Execution mechanics and limits

- Compiler pin: `ScalaExecutor.ScalaVersion` (`3.10.1`); mandatory ZIO `2.1.27`, ZIO JSON `1.1.3` and ZIO Streams
  `2.1.27`. Trusted `dependencies: Seq[String]` grants replace optional defaults, never the mandatory runtime dependencies.
- JVM performs explicit `scala-cli compile` then `scala-cli run --main-class ScalamodeMain`. Both stages derive restrictions
  from the same closed environment enum. Scala CLI's default Bloop behavior is retained; offline cache misses may cause
  its scalac fallback. Host execution never retries in another Scala execution environment.
- Explicit reviewed API/filesystem/RPC/model products plus descriptor-granted service products form the child classpath;
  never application `fullClasspath`, core or server. Classpath presence is not a capability grant in checked source.
- Directives (`//>`) and dependency imports remain host-only in **every** environment, independently of checked lexical
  validation. There are no model-selected dependencies or Scala CLI arguments.
- Defaults: 45-second combined deadline, 128 MiB evaluation heap, 64 KiB shared output/log retention and 65,536 source
  characters. Extra stream bytes are drained/discarded. Log files are bounded to the budget plus one overflow byte.
- Stdin carries invocation-scoped RPC bootstrap only, then closes. JVM launchers remove `JAVA_TOOL_OPTIONS`,
  `JDK_JAVA_OPTIONS`, `_JAVA_OPTIONS` and `CLASSPATH`; Node also removes `NODE_OPTIONS` and `NODE_PATH`. Other environment
  variables are inherited. Cleanup best-effort terminates descendants on timeout/cancellation. These are operational
  limits, not adversarial containment or hard whole-process CPU/memory/disk quotas.

## Bound services and integration

`ScalamodeService` remains a host-authored typed descriptor with `binding`, `apiDocs`, optional `scalaApi` and local or
explicit RPC transport. `ScalamodeTool.withServices(service, ...)` captures it behind the same code-only schema.
`ScalaCodeExecutorServices` is the existing API-only service opt-in; base custom executors fail services explicitly.
Selective callers import `fmgp.yallmo.tool.scalamode.executeWithServices`.

Every environment retains the same typed parameters/constants, reviewed products, dependency grants, dispatcher,
scoped tickets/endpoints, permission guards and approvals. Endpoint/ticket redaction and trusted setup-diagnostic hiding
apply to unrestricted execution too. `ChatGPTAgent` binds hello and, when both native read/list functions are permitted,
the selected rooted filesystem API by default. A private root takes precedence over the workspace; writes require an
explicit write capability. `AgentToolWirings.withFilesystem` instead delegates exact already-filtered native read/list
functions. Direct unrestricted JVM access does not inherit these RPC restrictions.

The Agent tools inspector publishes imports, service signatures and authority from the captured effective definition.
The operator playground explains explicit override authority separately. Inspection never executes snippets, reflects
host implementations, exposes endpoints/tickets or grants additional services.

## Results, logs and diagnostics

`ScalaModeOutput.name` remains `scalamode`, with the existing `Executed`, `CompilationError` and `TimedOut` results,
logs, exit code, truncation and millisecond timings. Optional host-supplied `executionEnvironment` records the actual
resolved environment on successful results, compiler/runtime failures and errors/timeouts after selection. It survives
messages, persistence, event/snapshot projection and UI. **Absent historical metadata means unknown**, not JVM: old
records may have used Node. Providers still receive the computed result output, not a new discriminator or wrapper.

`compilationTime` includes JVM compilation or Node IR compilation/linking; `executionTime` includes launch/bootstrap,
run-stage compilation and log collection. `executionSetupTime` is optional launch-to-observed-evaluation timing, included
in execution time. `totalTime` includes preparation, service setup, both stages and cleanup. Old missing phase timings
decode as zero; missing setup measurement stays absent. Old `timedOut` flags still decode into `TimedOut`.

Submitted-code diagnostic positions start at line 1, using each prepared source's explicit preamble offset. Source
columns and successful values are not rewritten; generated EOF braces map to submitted EOF. Setup source excerpts and
RPC bootstrap secrets are hidden. Successful ZIO logs stay separate from stdout; failures combine retained diagnostics
once. Reserved-name decoding never falls back to generic output.

## Packages and migration

- `model/shared`: `fmgp.yallmo.tool.scalamode.execution.ScalaExecutor` (formerly `ScalaCodeExecutor`), and
  `scalamode.ScalaExecutionEnvironment` / `ScalamodeFunction`.
- `scalamode`: shared `scalamode.ScalamodeTool` (formerly `ScalaTool`), plan/definition/services/public facade;
  private `scalamode.safe.SafeProgram` and `scalamode.unrestricted.UnrestrictedProgram` preparation helpers.
- Child support: `scalamode.runtime.ScalaRuntime` (formerly `ScalaToolRuntime`), matching platform implementations and
  `ScalaLogRecord` (formerly `ScalamodeLogRecord`). Public compiled runtime and service signatures remain accessible.
- `core/jvm`: `scalamode.execution.ScalaCodeExecutors`, `ScalaProgram` (formerly `ScalamodeProgram`), `ScalaProcess`
  (formerly `ScalamodeProcess`), invocation lifecycle and restricted Node compiler. No new sbt modules or parallel driver.

Recompile source consumers with the new packages/names; no compatibility aliases are provided. Generated source strings,
class anchors and linker `ScalamodeMain` / `ScalamodeSnippet` names migrate together. `withExecutor` preserves the captured
environment; explicit `withExecutionEnvironment` changes it while retaining services/guards/settings. Callable IDs and
wire values `jvm` / `js-node` remain unchanged, with `jvm-unrestricted` added.

## Validation and provisioning

```bash
sbt 'model/testOnly *MessagePayloadSuite; scalamode/testOnly *ScalaToolSuite *ScalamodeSharedSuite *ScalaToolRuntimeSuite; core/testOnly *ScalaCodeExecutorSuite *ScalamodeServiceSuite *ScalamodeRebindingSuite; protocol/testOnly *YallmoProtocolSuite; server/testOnly *AgentsInvokeSuite; webHarness/testOnly *ScalamodeModelSuite'
sbt 'set coreJVM / Test / envVars ++= Map("YALLMO_TEST_SCALA_CLI" -> "/usr/local/bin/scala-cli", "YALLMO_EXEC_TEST_VALUE" -> "harmless"); core/testOnly *ScalaCodeExecutorSuite *ScalamodeServiceSuite *FilesystemServiceCompilerSuite'
```

Set test envVars explicitly for an existing sbt server; shell-prefixed variables may not reach its forked JVM.
For packaged-artifact checks, package core and server, set `YALLMO_TEST_CORE_JAR` and `YALLMO_TEST_SERVER_JAR` through
`server / Test / envVars` to their actual `Compile / packageBin` outputs, then run `server/testOnly *BundledJsArtifactsSuite`.
The isolated core JAR must contain the allowlisted linker tooling; the isolated server JAR must contain the four reviewed
Scala.js IR products. Dependency resources are not expected inside a standalone server JAR.
For real Node regressions also set `YALLMO_TEST_NODE`, `YALLMO_TEST_NODE_ARTIFACT_ROOT` and
`YALLMO_TEST_JS_SERVICE_ARTIFACT` to the cross-published fixture jar. Package the reviewed JS model/filesystem/RPC/API
and fixture products first. Real tests use only temporary files, loopback services and harmless child processes.

Warm pinned Scala/compiler/ZIO and Scala.js CLI/linker dependencies **as the service user with its cache environment**
using trusted source without `--offline`. Execution remains offline and fails clearly when cache entries are absent.
See [the execution-environments delivery record](TOOL-SCALA-EXEC-PLAN.md) for tested coverage and remaining review gates.
