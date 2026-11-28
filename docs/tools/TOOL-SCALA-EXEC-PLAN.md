# Scalamode execution environments — implementation plan

Status: implemented in the working tree. Independent review's explicit-override defect is fixed and re-review found no actionable issues in that correction. Packaged-artifact checks and the final Node regression pass; see section 9 for final evidence and remaining optional/manual coverage. External glossary terminology review remains pending. This plan supersedes the separate `scalaexec` tool proposal.

## 1. Contract and vocabulary

Keep **one tool and callable name: `scalamode`**, with exactly `{"code":"..."}` as its model-facing input. Select execution through trusted agent configuration or the existing operator selector, never through a model-supplied argument.

| Execution environment | Backend | Source restrictions | Automatically imported API | Bound RPC services |
|---|---|---|---|---|
| `jvm` — default | JVM | Safe mode, capture checking and modularity | Existing restricted facade | Preserved |
| `js-node` | Scala.js / Node | Same restricted policy | Existing restricted facade | Preserved |
| `jvm-unrestricted` | JVM | No safe mode, capture-checking or modularity flags | Real `import zio.*` | Preserved |

Missing configuration keeps the current restricted JVM default. No automatic retry/fallback into another environment. Unrestricted Node and WASM execution are out of scope.

### Five working definitions

Use these terms consistently in code, diagrams and tests. They remain subject to glossary review; update the Yallmo glossary after that review, not implicitly through this plan.

| Term | Definition | Naming target |
|---|---|---|
| **Scalamode** | The tool that executes Scala code in a selected **Scala execution environment**, with explicitly bound capabilities available to the code. | `ScalamodeTool.execute(call)` |
| **Scala program** | Prepared Scala sources and the compilation and source-position information needed for one execution. A program is data, not a process. | `ScalaProgram` |
| **Scala execution environment** | A host-selected combination of backend, compiler restrictions and available APIs. | `ScalaExecutionEnvironment`: `Jvm`, `JsNode`, `JvmUnrestricted` |
| **Scala executor** | The host-side implementation that compiles a **Scala program**, launches it and collects its outcome, managing deadlines, captured output and cleanup. | `ScalaExecutor.execute(...)` |
| **Scala runtime** | The child-side implementation that evaluates the program's value or effect and supports execution logging. | `ScalaRuntime.evaluate(...)` |

Rename existing types where these terms replace them; do not create a second executor/runtime interface just to introduce the vocabulary. Existing factory/helper names may remain where accurate.

### Behaviour retained and changed

- Preserve block-body submission, plain final values and returned environment-free ZIO effects. The ZIO runner owns effect execution, finalization and logging; do not require a new wrapper from the model.
- In unrestricted mode, use the real ZIO companion and `Console.printLine`; do not inject `ScalaToolApi as tool` or `tool.*`. Keep service parameters/constants available through the existing typed bindings.
- ZIO Console is the supported printing convention, not confinement. Unrestricted JVM code can also call `System.out`/`Predef.println`; capture this output without claiming it is forbidden. Successful stdout may contain explicit prints followed by the printed final value. ZIO logs remain separate on success.
- RPC services, grants, endpoints, ticket scope and approvals stay the same in every environment. Direct JVM operations in unrestricted mode can bypass the rooted RPC access path; its roots do not constrain direct filesystem calls.
- Keep pinned compiler/dependencies, explicit child classpaths, deadlines, heap settings, bounded output and cleanup. Do not add application `fullClasspath`, model-selected dependencies or Scala CLI directives. Separate directive handling from the restricted keyword blacklist.
- Unrestricted execution has the OS permissions of Yallmo's process, not automatically root/admin. Safe mode is defense in depth, not an OS sandbox; process-tree cleanup and resource controls are operational limits, not adversarial containment.
- Proposed interpretation of “same root as Yallmo”: unrestricted program relative paths resolve against the server's startup working directory, not an agent RPC root or storage directory. Capture that directory at startup. Confirm this interpretation before implementing the working-directory change. Preserve existing restricted behaviour.
- Compilation still uses an invocation-local temporary build directory. Runtime logs and timing markers must remain in that temporary directory even when the execution working directory differs; pass absolute paths rather than relying on runtime CWD. Preserve current launcher-environment injection cleanup and closed stdin; otherwise document inherited environment/credential access.

## 2. Package and file ownership

Use `fmgp.yallmo.tool.scalamode` as the single parent, **without creating new sbt modules or a repeated inner `scalamode` package**. Keep shared tool/service code directly in that parent and dedicated source preparation in `safe` and `unrestricted`.

```text
fmgp.yallmo.tool.scalamode
├── ScalamodeTool.scala                 One tool across environments
├── ScalamodeToolDefinition.scala       Environment-aware description
├── ScalamodePlan.scala                 Captured environment, settings and services
├── ScalaExecutionEnvironment.scala     One enum for config and protocol
├── ScalamodeFunction.scala             Existing integration / rebinding hooks
├── ScalamodeService.scala              Shared typed service descriptors
├── AgentToolWirings.scala              Shared existing service wiring
├── ScalaToolApi.scala                  Public restricted facade
├── ... existing capability APIs and RPC adapters
├── execution/                         Host-side execution mechanics
│   ├── ScalaExecutor.scala
│   ├── ScalaCodeExecutors.scala
│   ├── ScalaProgram.scala
│   ├── ScalaProcess.scala
│   └── ScalaJsCompiler.scala
├── runtime/                           Compiled child-side support
│   ├── ScalaRuntime.scala
│   ├── ScalaRuntimePlatform.scala       Matching JVM/JS implementations
│   └── ScalaLogRecord.scala
├── safe/                              private[scalamode]
│   └── SafeProgram.scala
└── unrestricted/                      private[scalamode]
    └── UnrestrictedProgram.scala
```

Paths above are **target package/file names**, not a list of new files to create. Move/rename existing code wherever possible. The only dedicated source-preparation helpers are the two concrete `SafeProgram` and `UnrestrictedProgram` implementations; no policy trait, plugin registry, new service layer or independent safety booleans.

All declarations in `scalamode.safe` and `scalamode.unrestricted` are **`private[scalamode]`**. They prepare data for the shared executor; the executor never imports those private helpers directly. Keep callable factories and public compiled snippet APIs outside these private packages: generated snippets and external callers must still be able to use the supported interface. In particular, the restricted facade/service signatures cannot simply be made inaccessible to generated code.

### Existing module placement stays intact

- `model/shared`: executor contract, execution-environment enum, rebinding contracts and result data.
- `scalamode/shared`: tool/definition/plan, typed services, shared child runtime and source-preparation helpers that need only strings/shared types. No process or filesystem setup here.
- `scalamode/jvm` and `/js`: matching child runtime/platform implementations.
- `core/jvm`: JVM driver, Scala CLI options/processes/classpaths, host program/diagnostic handling and Node compiler/linker. Existing module dependency direction remains unchanged.
- `server`, `protocol`, `web-harness`: configuration integration, operator selection and presentation.

The `ScalaProgram` model carries prepared sources, explicit source offsets and the selected environment; the common driver derives CLI arguments from that closed enum. Source helpers do not need to import core's program implementation: use the existing shared representation or a small shared prepared-source value only if crossing modules requires it. Do not introduce a public interface for each generated source fragment.

Package moves change host source imports and embedded fully qualified names; document the migration. Tool/function wire IDs remain `scalamode`. Update source strings, metadata, class anchors, visibility and JVM/JS tests together. Do not add compatibility wrappers unless an actual supported external caller requires them.

### 2.1 File ownership diagram

```mermaid
flowchart LR
  subgraph Safe["DEDICATED: scalamode.safe — private to scalamode"]
    S["SafeProgram.scala<br/>Restricted lexical checks<br/>safe import, facade, capture/modularity flags"]
  end
  subgraph Common["SHARED: scalamode parent"]
    T["ScalamodeTool.scala<br/>ScalamodeToolDefinition.scala<br/>ScalamodePlan.scala"]
    C["ScalaExecutionEnvironment.scala<br/>ScalamodeFunction.scala"]
    R["ScalamodeService.scala<br/>AgentToolWirings.scala<br/>Existing capability APIs / RPC adapters"]
  end
  subgraph Unrestricted["DEDICATED: scalamode.unrestricted — private to scalamode"]
    U["UnrestrictedProgram.scala<br/>Ordinary JVM validation<br/>import zio.*; no restricted flags"]
  end
  subgraph Mechanics["SHARED: execution / runtime"]
    P["ScalaProgram.scala<br/>ScalaCodeExecutors.scala<br/>ScalaProcess.scala"]
    RT["ScalaRuntime.scala<br/>ScalaRuntimePlatform.scala<br/>ScalaLogRecord.scala"]
  end
  C --> T
  R --> T
  T --> S
  T --> U
  S -- "prepared source" --> P
  U -- "prepared source" --> P
  P --> RT
```

Arrows show conceptual use/data flow, not sbt dependencies. The compiled child runtime does not depend on the host driver. The restricted facade remains available for safe source preparation; unrestricted snippets never import it.

### 2.2 Execution diagram

```mermaid
flowchart TB
  Config["Trusted agent configuration<br/>default: jvm"] --> Resolve
  Operator["Existing operator selector<br/>optional explicit override"] --> Resolve
  Call["scalamode call: code only<br/>Existing capability and approval checks"] --> Resolve
  Resolve{"Resolve environment once<br/>retain services, limits and guards"}
  Resolve -- "jvm / js-node" --> Safe["SafeProgram<br/>Restricted source preparation"]
  Resolve -- "jvm-unrestricted" --> Host["UnrestrictedProgram<br/>Real zio.* plus the same bound services"]
  Safe -- "jvm" --> JVM["Shared JVM compile/run lifecycle"]
  Host --> JVM
  Safe -- "js-node" --> Node["Existing restricted Node engine"]
  JVM --> Result["Structured scalamode result<br/>Actual environment, diagnostics, logs and timings"]
  Node --> Result
```

No fallback/escalation arrow. Unsupported environment/backend combinations fail before compilation or service execution.

## 3. File-by-file refactoring inventory

The paths in this section are **current paths**, before the package moves. They identify the existing places that must be changed or deliberately retained.

### 3.1 Tool, validation and captured settings

Base: `scalamode/shared/src/main/scala/fmgp/yallmo/tool/scalamode/`.

| File / functions | Required change |
|---|---|
| `ScalaTool.scala`: constructor, `executeWith`, `validate`, `withServices` | Keep one tool. Retain common strict code-only decoding, empty/size checks and error mapping in the shared parent. Move the restricted lexical checks into `safe.SafeProgram`; unrestricted preparation permits normal imports, annotations/backticks and JVM access. Handle directives separately; do not merely delete all validation. Thread the environment through default and service-bound calls. |
| `ScalamodePlan.scala`: `definition`, `function` | Capture environment with settings and the existing service descriptor. Select source preparation once; preserve it through rebinding and environment provisioning. Do not rebuild a service binding from inspection metadata. |
| `ScalamodeToolDefinition.scala`: `BuiltinApi`, `Default`, `withServices` | Keep existing safe API documentation for checked environments. Add a description/import-documentation branch for unrestricted mode near the end of delivery. Keep service documentation in all branches. No new tool definition/key. |
| `AgentToolWirings.scala`: `withDefaults`, `withServiceInternal`, `withHelloWorld`, filesystem bindings | Apply the same existing service wiring to all environments. Preserve captured environment, timeout, byte limit and dependency grants; do not reset to safe JVM while attaching a service. Update literal source/package/type/runner names. |

`model/shared/src/main/scala/fmgp/yallmo/tool/scalamode/ScalamodeFunction.scala`: extend `Settings`, `DefaultBinding`, `withExecutor`/selection hooks and `provideEnvironment` as necessary to carry the selected environment without losing guards/services. Keep ordinary executor replacement distinct from an explicit environment change. Unsupported opaque custom functions fail clearly; never reconstruct their implementation from a familiar name/schema.

`core/shared/src/main/scala/fmgp/yallmo/orchestration/FunctionApproval.scala` and `model/shared/src/main/scala/fmgp/yallmo/orchestration/AgentTool.scala`: preserve the same environment and integration hooks through approval and environment-provisioning wrappers. Approval must see the resolved tool definition and occur before compilation or service effects.

### 3.2 Source generation, options, classpaths and diagnostics

File: `core/jvm/src/main/scala/fmgp/yallmo/tool/scalamode/ScalamodeProgram.scala`.

| Existing responsibility | Required split / retention |
|---|---|
| `purePreamble`, `snippet`, `servicePreamble` | Dedicated safe and unrestricted preparation. Both pure and service-bound unrestricted snippets omit the safe/facade imports and use real `zio.*`. Preserve typed service parameters, constants and inferred result typing; avoid importing the real and facade ZIO companions together. Only retain service-specific `CanFail` evidence/imports where required by generated code. |
| `compilerArguments`, `compileArguments`, `arguments`, `nodeCompileArguments` | Share pinned compiler, offline configuration, explicit classpaths, dependency assembly and color handling. Add capture-checking/modularity only for `jvm`/`js-node`, in both compile and run-stage compilation. Reject unrestricted Node combinations. One enum match is enough; no compiler-policy hierarchy. |
| `main`, `serviceMain` | Share the ZIO runner and service callback semantics. Do not remove RPC integration from unrestricted execution. Preserve typed effect evaluation and final-value printing. Update renamed runtime references. |
| `reviewedClasspath`, `apiClasspath`, `serviceClasspath`, `JvmTransportDependencies`, `RuntimeDependencies` | Keep explicit reviewed runtime/service products and required dependencies for all applicable environments. Unrestricted source uses full ZIO but not application `fullClasspath`. Retain granted service products in both JVM variants. |
| `nodeClasspath`, `nodeDependencies`, `nodeServiceClasspath` | Preserve reviewed Scala.js artifacts/dependency mappings. Package/runtime renames must be reflected in generated/linker inputs; no unrestricted Node implementation. |
| `preambleLines`, `compilationDiagnostics`, `remapDiagnostics`, `remapDiagnosticsAt`, `displayDiagnostics`, `finish` | Generalize the existing program/diagnostic handling with explicit offsets for each prepared source. Do not default unrestricted diagnostics to the old safe preamble length. Preserve byte budgets and unmodified successful values. |
| `hideSetupDiagnostics`, `redactBootstrap`, `validateRpcEndpoint` | Apply appropriate setup-diagnostic hiding and RPC endpoint/ticket redaction to every service-bound environment, including unrestricted. Unrestricted access is not a reason to leak bootstrap secrets in diagnostic formatting. |

### 3.3 Executor, process and runtime

Base: `core/jvm/src/main/scala/fmgp/yallmo/tool/scalamode/`.

- `ScalaCodeExecutors.scala`: `live/layer/make`, `makeExecutor`, `execute`, `executeWithServices`, private `run` must use one resolved environment consistently for validation, source generation and both command stages. Keep the existing lifecycle rather than extracting another driver interface. Preserve availability probing, exact-version checks, temporary cleanup, deadlines, phase/result semantics and all timings.
- `ScalamodeInvocation.scala`: `validate` currently repeats the restricted validator; make both validation seams environment-aware. Keep `prepare`, `localListener`/`Listener`, scoped tickets and timeout handling shared across safe and unrestricted service calls. `timedOut` must retain the actual environment.
- `ScalamodeProcess.scala`: `runProcess`, `readRuntimeLogs`, `stop` remain shared. Separate build directory, child working directory, absolute log path and absolute marker path. Verify the actual evaluated JVM's CWD, not only Scala CLI's launcher CWD. Preserve bounded streams, stdin delivery/closure, launcher-injection cleanup, cancellation and best-effort descendant termination.
- `ScalaJsCompiler.scala`: retain the current restricted validation/linker/child lifecycle. Continue to reject unsupported environment/source combinations. Update package/runtime references, service source and diagnostic offsets without changing its permission semantics.

`model/shared/src/main/scala/fmgp/yallmo/tool/scalamode/ScalaCodeExecutor.scala`: evolve/rename the existing contract to `ScalaExecutor`; use the same canonical environment type as tool configuration, not a second backend/policy enum. Keep service-aware execution via the existing API extension, not a new parallel interface.

Runtime files under `scalamode/`:

- `shared/.../ScalaToolRuntime.scala`: rename/move to `ScalaRuntime`; retain `evaluate` overloads and `runPure`. Do not erase inferred effects to `Any` before overload selection.
- `jvm/.../ScalaToolRuntimePlatform.scala`: keep `runRpc`, marker creation, bootstrap and bounded file logger; RPC now serves both JVM variants. Make log/marker locations explicit and independent of execution CWD.
- `js/.../ScalaToolRuntimePlatform.scala`, JVM/JS `ScalamodePlatform.scala`, `shared/.../ScalamodeLogRecord.scala`: update names/source references together; preserve Node transport and shared log encoding.

### 3.4 Existing API/service files are shared, not unrestricted duplicates

Under `scalamode/shared/src/main/scala/fmgp/yallmo/tool/scalamode/`:

- `ScalamodeService.scala` and `ScalaCodeExecutorServices.scala`: retain typed descriptors, products, dependency grants and service execution for all environments. Update package names and reserved generated identifiers when necessary.
- `FilesystemService.scala`, `FilesystemApi.scala`, `FilesystemRuntime.scala`, `NativeReadTools.scala`, `NativeReadToolsRuntime.scala`, `HelloWorldService.scala`, `FilesystemModes.scala`: preserve the same APIs/adapters and service grants. They do not become unrestricted machine-access wrappers; direct JVM APIs provide that additional access.
- `ScalaToolApi.scala`: retain safe-bridge annotations and facade for checked source, accessible to generated code. Do not delete `@caps.assumeSafe` globally or import the facade into unrestricted snippets. The public safe-compatible service helpers can be used unchanged by unrestricted code.

## 4. Configuration, protocol, results and presentation

### Trusted environment selection

- `core/shared/src/main/scala/fmgp/yallmo/orchestration/config/AgentConfig.scala`: proposed typed agent-level `scalamodeExecution` setting, defaulting to `jvm`. Keep it out of model generation settings and out of function arguments. Main-config permission ceilings are deferred; do not invent a permission framework or new CLI opt-in for this change.
- `core/jvm/src/main/scala/fmgp/yallmo/orchestration/AgentCatalog.scala`: resolve/cache the selected tool environment as part of the same agent configuration snapshot as services and settings. Reconfiguration must not mix an old tool description with a new executor/environment.
- `server/.../application/ApplicationTools.scala`, `ServerApplication.scala`, and configured provider/program construction (including `core/jvm/.../provider/openai/ChatGPTAgent.scala`): retain one registered tool and apply agent-specific environment selection without mutating a global default executor. Keep existing capability allowlists/approvals; omitted configuration stays safe.
- `protocol/shared/src/main/scala/fmgp/yallmo/server/protocol/YallmoProtocol.scala`: import and use the canonical `ScalaExecutionEnvironment` directly, including `jvm-unrestricted`; do not retain a `ScalamodeExecution` type/value compatibility alias. Callers import the same model enum. Preserve `jvm`, `js-node`, field name `scalamodeExecution`, and rejection of explicit null/unknown values. Update codec error messages and capability discovery where required.
- `server/.../application/ServerExecutionService.scala`, `ServerApplication.scala`, `core/shared/.../orchestration/AgentRunner.scala`: an omitted operator selector uses the selected agent's configured environment; an explicit selector overrides it for that invocation. Explicit `jvm` must select checked JVM, not mean “whatever the agent default is.” Keep selection restricted to an explicit Scalamode call and existing operator authorization. Preserve services and approvals on overrides. Unavailable environments fail, never fall back.
- `server/.../application/ScalaJsRuntime.scala`: retain Node provisioning and reporting; it does not implement the new JVM environment. Check availability for configured Node execution as well as manual selection.
- REPL remains a server client (`repl/.../ReplLaunchOptions.scala`, `ReplMain.scala`): no local execution toggle/fallback. No new tool/function key in `ToolKey.scala` or `FunctionKey.scala`; no separate startup registration path.

### Actual environment in results

Keep `ScalaModeOutput.name == scalamode` and existing structured results. Add optional host-supplied `executionEnvironment` metadata to `ExternalFunctionResult.ScalaMode` (`model/.../orchestration/OrchestrationModels.scala`) and `ScalaModeOutput`/codecs (`model/.../tool/FunctionCall.scala`). Map it through `AgentRunner.toolMessage`, including compilation failures, timeouts and early failures after resolution. Never infer it from snippet output or current configuration.

Older saved outputs have **unknown** environment when the field is absent: both JVM and Node existed already. Do not label all legacy records as JVM. Preserve existing result/log/timing fields, provider output projection and strict reserved-name decoding; no second result type/discriminator is needed.

### Environment-aware description — late delivery step

After execution/configuration works, update `ScalamodeToolDefinition` and service inspection metadata so the published description/import examples match the resolved environment:

- `jvm`: checked JVM and the restricted facade; bound service signatures.
- `js-node`: checked Scala.js/Node, its supported dependencies and the restricted facade; bound service signatures.
- `jvm-unrestricted`: ordinary JVM, real `zio.*`, `Console.printLine`, direct OS-user authority, no sandbox claim; the same bound service signatures.

Keep one code schema and one identity. Produce definition and executable binding from the same captured environment. For manual overrides, approval/UI inspection must use the override's effective definition, not stale default prose. Do not ship a release with misleading restricted documentation for unrestricted execution.

`web-harness/.../ScalamodeModel.scala`, `ScalamodeView.scala`: extend the existing selector, display its actual selected environment, and send nondefault explicit selections correctly even when an agent's configured default is not JVM. Distinguish “use agent configuration” from explicitly selecting checked JVM. Retain pending-call/call-ID matching and show returned environment metadata.

`web-harness/.../ScalamodeApiView.scala`, `AgentToolsModel.scala`, `AgentToolsView.scala`: show environment-correct imports/services and authority. `ToolCallContent.scala`, `App.scala`: keep existing single-tool code rendering; show trusted environment metadata in results where available. Do not derive an old execution's environment from the currently selected UI option.

Update `docs/tools/TOOL-SCALA-SCRIPT.md`, `scalamode/README.md` and affected wiring/configuration docs. `build.sbt` needs only genuine package/resource/test wiring changes, not new projects or project-wide removal of capture checking.

## 5. Delivery order

1. **Characterize existing behaviour.** Lock down safe JVM/Node source checks, both compiler stages, service grants, approvals/rebinding, diagnostics and legacy result decoding.
2. **Move/rename with behaviour unchanged.** Establish the packages and vocabulary; update generated fully qualified names, class anchors, tests and resource references. Keep public compiled API accessibility. Run JVM/shared/JS compilation before adding unrestricted behaviour.
3. **Separate dedicated preparation.** Put existing restricted validation/imports in `private[scalamode] safe.SafeProgram`; add `private[scalamode] unrestricted.UnrestrictedProgram`. Generalize the existing program's offsets and common option assembly, without adding a policy framework.
4. **Implement the environment end to end.** Add the canonical enum/config/protocol value, environment-preserving plan/rebinding, unrestricted JVM preparation and the same RPC services. Keep all defaults checked; reject unsupported combinations. Implement working-directory/log-path separation after confirming the chosen root.
5. **Record and expose actual execution.** Carry trusted environment metadata through success/failure results, storage round trips and the existing UI selector. Keep historical absence unknown and preserve existing output semantics/timings.
6. **Publish environment-aware descriptions and documentation.** Generate accurate descriptions/import/service metadata from the effective environment, including manual overrides. Review the five definitions; then update the Yallmo glossary and align remaining code terminology. No implementation-only detail belongs in the glossary.
7. **Final regression and acceptance.** Run affected JVM and JS suites, Node provisioning-dependent tests where available, and harmless unrestricted integration tests. Format changed Scala files and review unrelated formatter churn.

## 6. Acceptance checklist

- One `scalamode` tool, unchanged code-only schema/identity. Missing configuration remains capture-checked JVM; the model cannot select or disable restrictions through extra arguments.
- Configuration and explicit operator selection support exactly `jvm`, `js-node`, `jvm-unrestricted`. Resolve one environment per invocation; preserve bound services, guards, limits and dependency grants during overrides/rebinding. No fallback.
- Both pure and service-bound unrestricted sources use real `zio.*`; neither compiler phase receives safe/capture-checking/modularity setup. Existing checked JVM and Node behaviour remains covered, including ambient-access rejection.
- Unrestricted code can use temporary test files, a loopback network service, a benign child process and a test environment value. Real ZIO, `Console.printLine`, plain final values, typed failures and finalizers work. Do not test against user files or external services.
- The same RPC services work in every environment. Their permissions still govern RPC operations, not direct JVM access. Endpoint/ticket redaction, service scope and approval remain intact.
- Execution CWD matches the confirmed Yallmo root; source/build/log/marker files stay invocation-local and are cleaned up. Verify with code executed in the child, not only command construction.
- Both validation seams select the right source rules. Test ordinary annotations/backticks/imports separately from the host-only dependency/directive contract.
- Actual environment survives results/messages/storage/UI, including errors/timeouts after selection. Older missing metadata remains unknown; legacy JSON and provider output projection continue working.
- Published tool description/imports/API inspection match the effective environment. No restricted facade documentation is presented as the unrestricted interface.
- Only dedicated implementation helpers are package-private under `safe`/`unrestricted`; generated snippets still compile against supported runtime/service APIs on JVM and JS. Host/core classes never enter child classpaths.
- Deadlines, bounded output, source positions, cleanup, compilation-versus-execution results, all timings and Node restrictions regress successfully. Do not assert OS sandboxing or adversarial containment.

Primary suites: existing `ScalaToolSuite`, `ScalamodeSharedSuite`, `AgentToolWiringsSuite`, `ScalamodeInspectionSuite`, `ScalaToolRuntimeSuite`, `ScalaCodeExecutorSuite`, `ScalaCodeExecutorNodeSuite`, `ScalamodeProcessSuite`, `ScalamodeServiceSuite`, `ScalamodeRebindingSuite`, configuration/capability suites, `WorkflowSuite`, `MessagePayloadSuite`, `YallmoProtocolSuite`, `ApplicationToolsSuite`, `AgentsInvokeSuite`, `ServerCompositionSuite`, `ScalamodeModelSuite` and `AgentToolsModelSuite`. Extend these rather than creating a parallel new-tool test hierarchy. Confirm task IDs before running narrow sbt suites, then compile affected JVM/JS modules and run scalafmt for Scala changes.


## 7. Implementation delivery record (2026-11-27)

### Delivered

- Moved existing host mechanics to `scalamode.execution`, child support to `scalamode.runtime`, and shared tool/service code
  to `scalamode`; updated generated sources, runtime/runner/class anchors, linker initializers, callers and tests.
  Public compiled facade/service APIs remain accessible. Dedicated `safe.SafeProgram` and
  `unrestricted.UnrestrictedProgram` helpers are `private[scalamode]`; no new sbt projects or driver interface.
- Added canonical `ScalaExecutionEnvironment` (`jvm`, `js-node`, `jvm-unrestricted`), checked defaults, strict code-only
  tool input, separate host-only directive validation, environment-aware source offsets and both JVM command phases.
  Unrestricted source imports real `zio.*`, not the facade. Generated wrappers carry `@experimental` only to consume
  existing experimental safe-compatible service signatures, without safe/capture-checking/modularity compilation.
- Captured environment/settings/services in plans and forwarded explicit selection separately from engine replacement
  through default wiring, environment provisioning and approval. Agent configuration and operator overrides resolve
  executable and definition coherently; explicit JVM overrides configured unrestricted JVM. No fallback.
- Implemented startup-CWD capture in the JVM executor and separate unrestricted child CWD versus invocation-local
  absolute source/log/marker paths. Actual evaluated child CWD and harmless direct OS access were exercised.
- Added actual optional environment metadata to results, persisted outputs, events/snapshots and UI. Historical absence
  remains unknown. Updated selector, environment-specific descriptions/import/service inspection, migration and wiring docs.
  External glossary skills deliberately remain unchanged pending terminology review.

### Validation evidence (not a pre-change baseline)

Implementation and migration were developed together; a separate behavior-unchanged pre-migration compile checkpoint was
not recorded. Existing regression suites and real execution were run after implementation instead.

- `sbt 'model/compile; modelJS/compile; scalamode/compile; scalamodeJS/compile; core/compile; coreJS/compile; protocol/compile; protocolJS/compile; server/compile; repl/compile; webHarness/compile'`: passed.
- Broad final regression: model **113 passed**, API JVM **45 passed**, affected core/workflow/config/rebinding **76 passed**,
  protocol **39 passed**. Server batch: **90 passed, 4 skipped, 1 failed** on a stale tooling expectation; see below.
- Corrected focused `BundledJsArtifactsSuite`: **8 passed, 3 skipped**. Web Scalamode/Agent tools: **28 passed**.
  Full API JS: **23 passed**. These completed before the original worker timed out; their log contains terminal summaries.
- Recovery completed the interrupted `modelJS/Test/compile; coreJS/Test/compile; protocolJS/Test/compile; repl/Test/compile`:
  all passed. `server/Test/scalafmtCheck` passed; `scalafmtAll` had previously formatted Scala changes, with unrelated
  formatter-only churn removed. Changed-work whitespace check passes excluding untouched user `NOTES.md` whitespace.
- Opt-in real compiler run (`ScalaCodeExecutorSuite`, `ScalamodeServiceSuite`, `FilesystemServiceCompilerSuite`,
  `ScalaJsServiceParitySuite` with pinned CLI/Node/service artifact test grants): **78 passed**. Includes unrestricted
  plain values, real ZIO/Console/finalizers/typed failure, temporary file, loopback socket, benign process, inherited
  harmless test environment, actual child CWD, separate logs/markers, RPC and checked ambient-access rejection.
- Restricted Node suite: **7 passed** including process lifecycle and retained-linker 64-call rotation. Four parity
  tests skipped in that earlier command were subsequently exercised in the 78-test run. The final additional Node
  environment assertions were compiled, but that Node test was not rerun after adding those assertions.
- Pinned Scala.js CLI dependencies needed cache provisioning before real Node regression passed. sbt 2 stale virtual
  test outputs after package migration required rebuilding generated API JS test outputs; no source policy or pins
  were relaxed. Shell-prefixed test variables did not reach an existing sbt server; explicit forked-test envVars did.

### Residual gate and approved baseline-fixture correction

Supervisor approved removing only `closure-compiler-v20220202.jar` from the strict expected tooling set in
`BundledJsArtifactsSuite`: baseline `build.sbt` explicitly excludes that dependency. The ordinary focused suite then
passed; the exact-set/resource checks were retained and the dependency was not reintroduced.

Recovery additionally ran `show server/Compile/packageBin`, then the single packaged-JAR test with
`server / Test / envVars += ("YALLMO_TEST_SERVER_JAR" -> ".../target/out/jvm/scala-3.10.1/yallmo-server/yallmo-server_3-2.0.0-SNAPSHOT.jar")`.
The packaged probe **failed (1 test)**: the resulting jar still contains a `scalamode-linker/classpath.txt` naming the
excluded closure compiler. Current package mappings include stale generated
`target/out/jvm/scala-3.10.1/yallmo-server/resource_managed/main/scalamode-linker/` contents, whereas current `build.sbt`
generates linker tooling under **core** resources. Baseline/stale-artifact origin is suspected, not independently proven.
No generated server resources were deleted and no packaging/build source was changed; supervisor directed handing this
failure to independent review rather than widening the recovery scope into packaging work.

Independent review must assess that packaging failure and this implementation before acceptance. No browser manual
walkthrough, missing-Node/empty-cache process variant, or complete application-wide integration sweep is claimed here.
All acceptance bullets above remain the review checklist, not an assertion that untested paths have been proven.
The original staged plan and pre-existing `NOTES.md` edits were preserved; this delivery record is unstaged.


## 8. Independent-review correction: explicit override with unavailable default (2026-11-27)

The reviewer identified P1: configuring unavailable `js-node` prevented an explicit available JVM override because agent
resolution still eagerly required the configured engine. The supervisor approved invocation-aware resolution without a
placeholder executor or fallback. The fix reuses the existing resolution pipeline under its initialization lock:

- The trusted explicit executor is supplied to catalog resolution. Override-specific bindings bypass **both** initialized
  and resolved default-agent caches, using the same filesystem/provider caches and capability/service/approval wiring.
  Ordinary one-argument resolution is unchanged and still rejects unavailable configured Node. Cached defaults are neither
  read as override adapters nor replaced by override bindings.
- End-to-end testing uncovered a second eager lookup in `OrchestratorLive.invoke`: target validation and response-author
  persistence revalidated the configured default. With additional supervisor approval, the same trusted override now
  reaches those target-only checks through an overload of the existing invocation pipeline. Input-author validation,
  unrelated persistence paths, message-id/blob ordering, accepted-input-on-failure and event semantics retain their ordinary
  path. No identity checks are bypassed. Existing two-argument invocation and one-argument resolver APIs remain available.
- An opaque custom function can now be rejected at override-aware resolution rather than later execution. The server
  preserves the fixed unsupported-selection explanation as a sanitized rejection, without exposing arbitrary config errors
  or reconstructing opaque bindings.

Added `AgentsInvokeSuite` regressions cover unavailable configured Node with explicit checked and unrestricted JVM,
with/without default services, retained original limits/dependency grants, approval-before-execution, actual environment
metadata, persisted output author, omission before/after overrides still failing, and cached available defaults retaining
identity while override adapters are distinct. `OrchestratorInvokeSuite` additionally exercises invalid input authors and
unknown targets through the trusted-override path on both storage backends.

Focused post-format validation: `sbt 'core/testOnly *OrchestratorInvokeSuite *AgentCatalogSuite; server/testOnly *AgentsInvokeSuite *ServerCompositionSuite'`
passed: core **46 passed** (20 invocation, 26 catalog); server **49 passed, 1 skipped** (31 invocation tests including the
new regressions, 19 composition tests). The skip is the opt-in live provisioned manual JVM/Node server test; that test
was not exercised here. Earlier evidence covers the underlying real runtime/services, not this skipped server path. Log: `/tmp/scalamode-review-fix-final.log`.
Targeted `scalafmtOnly` on the six changed Scala files passed; changed-work whitespace validation passed excluding untouched
user `NOTES.md`. Prior broad compiler/runtime/JS evidence is retained, not rerun. The packaged-JAR residual from section 7
remains open and was neither weakened nor retested here. Re-review of the correction and clean packaged-artifact validation
are still required before final acceptance. No staging, user-note, build-packaging or external glossary changes were made.


## 9. Final review and packaged-artifact validation (2026-11-27)

This section supersedes the open review/packaging gates recorded historically in sections 7–8.

- Independent re-review of the P1 correction found **no actionable issues**. It confirmed explicit selection reaches
  resolution, target validation and response persistence, with both default caches isolated and normal input-author
  validation unchanged. The preceding full-change review plus this bounded re-review cover the implemented correction;
  neither is a claim of exhaustive application-wide testing.
- A parent-run `server/clean` followed by packaging removed stale generated server linker resources. The original isolated
  server-JAR probe then failed with a missing linker resource, confirming its assertion targeted the wrong artifact:
  unchanged `build.sbt` packages linker tooling in **core**, while server packages the four reviewed Scala.js IR products.
- Corrected `BundledJsArtifactsSuite` to check server IR products in the isolated server JAR and added a separate isolated
  core-JAR tooling check. Both classloaders have no parent; the strict exact tooling allowlist and nested-JAR content checks
  remain intact. No production packaging/build source was changed or excluded dependency reintroduced.
- Parent packaged both actual JARs and ran the entire corrected suite with explicit forked-test environment variables
  `YALLMO_TEST_SERVER_JAR` and `YALLMO_TEST_CORE_JAR`: **10 passed, 2 skipped**, including both packaged-artifact tests.
  The skips are the missing-Node process variant and the opt-in bundled live JS provisioning test. Log:
  `/tmp/scalamode-parent-packaged-artifacts.log`. The changed Scala test was formatted with targeted `scalafmtOnly`.
- Parent reran the final `ScalaCodeExecutorNodeSuite` with provisioned Scala CLI/Node and reviewed artifacts:
  **7 passed, no skips**, including the previously unexecuted final environment assertions, offline-cache fail-closed checks
  and retained-linker lifecycle tests. Log: `/tmp/scalamode-parent-final-node.log`.

Reproduction of the packaged checks: package `core / Compile / packageBin` and `server / Compile / packageBin`; set
both JAR-path variables through `server / Test / envVars` (not only shell-prefix variables when sbt is already running),
then run `server/testOnly *BundledJsArtifactsSuite`. Production resources are checked in their owning artifact, not a
hypothetical standalone server JAR containing dependency resources.

The earlier passing model/API/core/protocol/web/real-compiler/service-parity/JS-compilation evidence remains valid and
is not double-counted as new execution. Browser manual interaction, the opt-in live manual server invocation path,
missing-Node process variant and an exhaustive application integration sweep remain unclaimed. The external Yallmo
glossary is intentionally unchanged until terminology review. No commits or new staging; user `NOTES.md` and the original
staged plan were preserved.


## 10. Flattened package layout (2026-11-28)

Renamed the tool package root to `fmgp.yallmo.tool.scalamode` and removed the repeated inner package.
Shared tool/service/environment classes now sit directly in the root, with `execution`, `runtime`, `safe` and
`unrestricted` beneath it. Moved 46 Scala source/test files and updated imports, package-scoped visibility,
generated source/RPC runner names, documentation and Docker build-context sentinels. Dedicated helpers remain
`private[scalamode]`; internal shared mechanics use the same parent scope. No compatibility aliases, new modules,
artifact-coordinate changes or behaviour/wire-format changes were introduced in that package-only pass. The later module/artifact rename is recorded in section 11.

Validation after this move:

- Affected JVM and Scala.js modules compiled, including server, REPL and web harness.
- Model **85**, API JVM **45**, focused core **39**, protocol **39**, server invocation **30**, web **45**, and
  API JS **23** tests passed. The one opt-in live server test was skipped. Core JS and REPL tests also compiled.
  Log: `/tmp/scalamode-flatten-tests.log`.
- Provisioned JVM executor/service suites: **73 passed**, including checked and unrestricted generated snippets,
  real ZIO and RPC service execution. Log: `/tmp/scalamode-flatten-real.log`.
- Real Node values/effects/failures/truncation smoke test: **1 passed**, with reviewed artifacts using the new
  package names. Log: `/tmp/scalamode-flatten-node.log`. An earlier incorrectly escaped Node filter selected zero
  tests; that invocation is not counted as Node validation.
- Targeted scalafmt ran on the 88 changed Scala files, with no unrelated source formatting. Old tool namespace,
  repeated-inner-package and obsolete package-visibility searches are empty in current sources.

The broader optional/manual coverage caveats in section 9 still apply. This package-only pass did not create commits
or run staging/reset operations; unrelated notes were preserved.


## 11. Module, build and artifact rename (2026-11-28)

Renamed the existing module folder to `scalamode/` and its module documentation to `scalamode/README.md`.
The cross-project is `scalamode`, with JVM/JS references `scalamodeJVM` / `scalamodeJS`, task IDs `scalamode` /
`scalamodeJS`, and artifact base name `yallmo-scalamode`. Scala packages and the callable identity are unchanged.
Updated root aggregation/dependencies, reviewed JS artifact names, bundled resources, artifact-discovery tests,
Docker input rules/sentinels and documentation links/commands together. No compatibility project alias or new module.

Validation after explicitly reloading sbt:

- New project IDs load; affected JVM/JS modules, core, protocol, server, REPL and web harness compile.
- Actual JVM/JS `packageBin` outputs use `yallmo-scalamode_3` / `yallmo-scalamode_sjs1_3`.
- Module JVM tests **45 passed**; module JS tests **23 passed**.
- Actual core/server packaged-artifact suite **10 passed, 2 skipped**, preserving strict reviewed-resource checks.
- Renamed Node artifact-contract check **1 passed**; real Node value/effect/failure/truncation smoke test **1 passed**.
- Focused unrestricted JVM/source/RPC tests **5 passed**; checked JVM hello/RPC test **1 passed** using the renamed module.
- Targeted Scala formatting and sbt formatting completed. Docker-context unittest was skipped because the optional
  Python Docker SDK is unavailable; no Docker image build is claimed.

Logs: `/tmp/scalamode-module-rename-compile.log`, `/tmp/scalamode-module-rename-tests.log`,
`/tmp/scalamode-module-rename-jvm-format.log`. Earlier optional/manual coverage limits still apply.
