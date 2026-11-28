# scalamode

Cross-published API, tool composition and compiled child runtime for the single code-only `scalamode` tool.
No core/server dependency, application classpath or new sbt project is introduced.

- CrossProject: `scalamode`; task IDs: `scalamode` (JVM), `scalamodeJS` (Scala.js).
- Artifact: `yallmo-scalamode`; sources: `shared`, `jvm`, `js`.
- Parent: `fmgp.yallmo.tool.scalamode`; shared tool/service code at the root, with `execution`, `runtime`, `safe` and `unrestricted` subpackages.
- Dependencies: matching model/filesystem/RPC projects, pinned Scala/ZIO, upickle for strict shared code-only decoding,
  Scala.js java-time support. JVM and explicitly provisioned Node own their respective transport/logger implementations.

## Ownership and source migration

| Module/package | Ownership |
| --- | --- |
| Model shared / `scalamode.execution` | `ScalaExecutor`: existing pure execution/availability contract, compiler/dependency pins and explicit environment support |
| Model shared / `scalamode` | Canonical `ScalaExecutionEnvironment` enum and `ScalamodeFunction` integration/settings/rebinding |
| API shared / `scalamode` | `ScalamodeTool`, definition/plan, service descriptors, `AgentToolWirings`, public restricted `ScalaToolApi`, filesystem/native read contracts and adapters |
| API shared / `scalamode.safe`, `scalamode.unrestricted` | Dedicated `SafeProgram` and `UnrestrictedProgram` source helpers, all declarations `private[scalamode]` |
| API / `scalamode.runtime` | Public `ScalaRuntime`, shared `ScalaLogRecord`, matching JVM/JS `ScalaRuntimePlatform` child support |
| Core JVM / `scalamode.execution` | `ScalaCodeExecutors`, `ScalaProgram`, `ScalaProcess`, invocation lifecycle, restricted `ScalaJsCompiler` and reviewed classpaths |

Former `fmgp.yallmo.tool.scalamode` consumers must recompile with the new packages. `ScalaCodeExecutor` becomes
`ScalaExecutor`, `ScalaTool` becomes `ScalamodeTool`, `ScalaToolRuntime` becomes `ScalaRuntime`,
`ScalamodeLogRecord` becomes `ScalaLogRecord`, and host `ScalamodeProgram` / `ScalamodeProcess` become
`ScalaProgram` / `ScalaProcess`. Factory `ScalaCodeExecutors` remains accurately named. Generated strings, class anchors,
runner references and linker initializers move together; no compatibility wrappers are provided.
Public compiled facade/service/runtime APIs remain accessible to generated snippets, not hidden in the private helpers.

## Environment selection

`ScalaExecutionEnvironment` has exactly `Jvm` (`jvm`, default), `JsNode` (`js-node`) and `JvmUnrestricted`
(`jvm-unrestricted`). Trusted agent `scalamodeExecution` configuration or explicit operator selection chooses it;
there is no model-facing environment/safety argument and no fallback. Omitted operator selection uses agent configuration;
explicit `jvm` overrides an unrestricted default back to checked JVM.

`ScalamodePlan` captures environment, original limits/dependency grants and the exact service descriptor. Definition,
inspection imports and executable binding come from that same plan. `ScalamodeFunction.withExecutor` replaces only an
engine within that environment; `withExecutionEnvironment` explicitly changes selection. Environment provisioning,
default service wiring and approval wrappers forward both hooks without reconstructing bindings from metadata.
Unsupported opaque custom functions fail explicit selection. The canonical executor's `forEnvironment` fails closed
unless the engine explicitly supports the requested environment. Node never supplies unrestricted JVM or vice versa.

## Source APIs and child runtime

Checked JVM and Node import `ScalaToolApi as tool` and `tool.*`, plus `scala.language.experimental.safe`.
The facade exposes `api` and narrow `ZIO.succeed`, `fail`, `attempt`, `fromEither`, `foreach`, `unit` constructors,
not the full ZIO companion. Reviewed helpers keep their `@caps.assumeSafe` bridges; callbacks remain checked.
Both compiler phases use capture checking/modularity in checked environments only.

Unrestricted JVM imports real `zio.*`, not the facade. Use `Console.printLine`; direct stdout printing is also allowed.
Plain values and inferred environment-free effects remain supported by typed `ScalaRuntime.evaluate` overloads;
there are no `Any` casts/runtime effect tests before overload selection. Generated unrestricted wrappers use
`@experimental` solely to reference existing experimental safe-compatible service signatures, not safe mode.
Normal imports/annotations/backticks and direct JVM access are permitted. Scala CLI directives/dependency imports remain
host-only in every environment.

ZIOApp owns execution, typed failures, defects, finalizers and INFO-and-above bounded JSON logging. Runtime markers signal
entry into evaluation without consuming output budget. In unrestricted JVM, actual relative paths use the server startup
CWD captured by the executor; sources/build/logs/markers stay invocation-local, with absolute log/marker paths independent
of execution CWD. Checked execution retains its temporary CWD. Other than launcher-injection cleanup and closed stdin,
children inherit the server environment/credentials. Unrestricted code runs with OS-user authority; RPC roots do not
confine direct JVM filesystem calls. Safe mode, heap/deadline/output limits and process-tree cleanup are not an OS sandbox.

## Services and grants

`ScalaCodeExecutorServices` is the existing API-only opt-in capability, self-typed to `ScalaExecutor`; it adds only
`executeWithServices`, not a second pure execution interface. Selective callers import
`fmgp.yallmo.tool.scalamode.executeWithServices`. Base custom executors reject services without pure fallback.
Service implementations receive the original trusted dependency grants.

`ScalamodeService.Binding` captures parameter/API types, compiled runner, error type, constants and reviewed JVM/JS
`Products`. `scalaApi` / inspection metadata documents public signatures only, never endpoints, tickets, dispatchers,
runner implementations or artifact paths. Updating prose grants no authority. Exact bindings/services/guards/limits
survive overrides. Safe-compatible public helpers can be used unchanged by unrestricted snippets.

`ChatGPTAgent` installs hello and, when both native read/list functions survive filtering, the selected rooted filesystem
API by default. Explicit read/write grants retain their permissions. `AgentToolWirings.withFilesystem` instead delegates
exact already-filtered native functions. Local service bindings lazily share one listener per JVM executor layer;
tickets/connections remain invocation-scoped. Pure services and explicit caller-owned transports do not open it.
Unrestricted JVM uses the same RPC registration, redaction, approval and lifetime handling as checked JVM.

Node uses a retained compiler/linker plus fresh children, reviewed platform product/dependency mappings, native WebSocket
and explicit Node bootstrap. Unsupported/missing products fail, never strip services or fall back. Browser JS transport
and unrestricted Node/WASM are not provided. Shared tool/wiring/inspection factories do not acquire capabilities merely
by being linked in a browser.

## Results and validation

The existing structured `ScalaModeOutput` adds optional host `executionEnvironment` metadata, retained through failures,
storage and UI without changing provider output projection or the `scalamode` discriminator. Legacy absence stays unknown
(both JVM and Node predate this field). Existing result phases, logs, byte budgets and millisecond timings remain.
Source positions use explicit preparation offsets; successful values are never remapped. Setup diagnostics/bootstrap
secrets stay hidden in every service-bound environment.

Portable `ScalaToolSuite`, `ScalamodeSharedSuite`, service contracts and JS runtime failure tests run on JVM/JS;
JVM tests cover logging and wiring. Real host/service/Node suites live in core; `scalamodeTestFixtures` is test-only and
requires an explicit service product grant to enter a child classpath. API tests never depend on core.

```bash
sbt 'scalamode/testOnly *; scalamodeJS/testOnly *'
sbt 'model/compile; modelJS/compile; scalamode/compile; scalamodeJS/compile; core/compile; coreJS/compile'
```

See [the Scalamode tool contract](../docs/tools/TOOL-SCALA-SCRIPT.md) for configuration, authority, provisioning and real-test
commands, and [the delivery record](../docs/tools/TOOL-SCALA-EXEC-PLAN.md) for measured acceptance evidence.
