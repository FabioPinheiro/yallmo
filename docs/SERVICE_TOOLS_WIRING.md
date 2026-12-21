# Agent tool wiring

**Parent:** [Service wiring and component boundaries](SERVICE_WIRING.md).

This page describes how tool declarations become callable functions for a selected agent, and what those functions depend on.

## Definitions versus execution

The contracts `ToolKey`, `ToolDefinition`, `FunctionKey` and `FunctionToolDefinition` live in `fmgp.yallmo.tool`, with their sources in the shared `model` module. A tool groups complete function definitions:

```scala
trait ToolDefinition {
  def name: ToolKey
  def functions: Set[FunctionToolDefinition]
}
```

| Type | Responsibility |
| --- | --- |
| `ToolKey` | Opaque identifier for a tool group, such as `sdlc` or `filesystem`. |
| `FunctionKey` | Opaque identifier for one callable operation, such as `sdlc_read_task`. |
| `ToolDefinition` | Declares a tool's name and the functions it exposes. Contains no execution logic. |
| `FunctionToolDefinition` | A function's name, description and input schema. The same type is used in declarations, orchestration and native model requests. |
| [`FunctionContract[A, B]`][contract] | Associates a schema with typed arguments, decoding, validation and the result returned to the runner. |
| `TypedAgentFunction[R, A, B]` | Implements `run` on validated arguments. Its final `execute` delegates decoding and result formatting to the contract. |
| `AgentFunction[R]` | Binds one `FunctionToolDefinition` to an `execute` implementation and its required environment. |
| `ScalamodeFunction[R]` | Scalamode-specific subtype owning explicit default-binding and executor-rebinding opt-in hooks. |
| `AgentTool[R]` | Groups bound `AgentFunction[R]` implementations under a `ToolDefinition`. |
| `ToolWiring` | Alias for one ordinary function: `Seq[AgentTool[Any]] => IO[YallmoError, Seq[AgentTool[Any]]]`. |

`AgentFunction`, `AgentTool` and the top-level `ToolWiring` alias live together in shared `model`, retaining the `fmgp.yallmo.orchestration` package. `Agent.toolWirings(tools: Seq[AgentTool[Any]]): IO[YallmoError, Seq[AgentTool[Any]]]` defaults to `ZIO.succeed(tools)`. Agents compose utility functions explicitly inside this method; there is no wiring wrapper, extra agent hierarchy or local-function marker trait.

`AgentFunction` exposes only `definition` and `execute`. Scalamode integration lives in `fmgp.yallmo.tool.scalamode.ScalamodeFunction` in shared `model`, with explicit `withExecutor` and default-binding opt-in hooks. Environment binding and approval guards preserve that explicit integration; opaque wrappers do not acquire it from a matching name or schema.

The built-in objects in [the model's tool declarations][declarations] implement `ToolDefinition` and own their function keys and schemas. `FunctionKey` itself contains no built-in catalog or tool back-reference. Membership comes from `ToolDefinition.functions`, never from parsing a name prefix.

Workspace functions use shared contracts in `model` on both JVM and Scala.js. For example, `FilesystemToolDefinition.read.decode(json)` returns `Either[String, ReadArguments]`. Both the local and SSH adapters receive the same arguments. `core` owns I/O, output bounds and file-dependent edit checks. `server` owns authorization, directory validation and selection changes. Neither live transports nor host paths are part of the shared contract.

The former `AgentToolDefinition` and `AgentFunctionDefinition` types have been removed.

## Configuration → agent tools

```mermaid
flowchart TD
    Definitions["ToolDefinition declarations<br/>sets of FunctionToolDefinition"] --> Register["ApplicationTools.evaluate<br/>probe dependencies and register shared functions"]
    Implementations["AgentFunction implementations<br/>services and execution logic"] --> Register
    Register --> Bind["ApplicationTools.selected<br/>bind selected services and filesystem"]
    Config["Agent configuration<br/>agentType, filesystem.root, capabilities"] --> Bind
    Bind --> Policy["AgentCatalog.resolve<br/>validate base bindings, filter before wiring"]
    Local["Agent.toolWirings<br/>trusted agent wiring"] --> Policy
    Policy --> Stages["Validate returned catalog<br/>no output filtering"]
    Config --> Policy
    Stages --> Agent["ResolvedAgent<br/>permitted definitions and bound functions"]
    Agent --> Model["NativeFunctionAgent<br/>advertise flat FunctionToolDefinition list"]
    Model --> Runner["AgentRunner<br/>authorize FunctionKey and validate arguments"]
    Agent --> Runner
    Runner --> Execute["AgentFunction.execute"]
```

1. **Declare:** each `ToolDefinition` exposes a set of complete `FunctionToolDefinition`s. For example, `SdlcToolDefinition` exposes the five planning operations.
2. **Register:** [`ApplicationTools.evaluate`][registration] probes dependencies and supplies available shared `AgentFunction`s. `ApplicationTools.ToolDefinitions` is the shared declaration catalog.
3. **Bind:** [`ApplicationTools.selected`][registration] binds file functions to an explicit agent root or the captured workspace. Bash/Git keep the workspace; SDLC keeps server storage. A binding can also select API descriptions, such as a code-only compiled Scala service.
4. **Wire:** [`AgentCatalog.resolve`][catalog] validates base keys/memberships, filters the base catalog by effective policy, then calls `adapter.toolWirings(filteredTools)` once. The returned catalog is validated but **not filtered again**. Wiring owns additions and internal composition order. Duplicate tool/function keys or mismatched declarations/implementations fail with `InvalidConfig`; replacement is explicit, never a silent merge.
5. **Keep definitions aligned:** [`ToolDefinition.available`][tool-definition] selects available base implementations and their bound schema variants. Wiring must return matching declarations and implementations. A separate available-ID catalog remembers base and final output IDs (including denied base IDs); `AgentCapabilities.validateIds` checks explicit policies after wiring so local IDs work and typos/unavailable IDs still fail, without constructing a restricted output context. Internal intermediate catalogs are not inspected by the resolver.
6. **Expose:** `ResolvedAgent.context.functions` contains the permitted flat `FunctionToolDefinition` list; `context.tools` contains the matching `ToolDefinition`s. `ResolvedAgent.functions` carries the bound implementations, and `.tools` provides their `AgentTool` grouping. Registration alone does not grant permission.
7. **Advertise:** [`NativeFunctionAgent`][native] puts the same permitted definitions into `AgentTurnRequest.tools` without converting them to another definition type. `request.toolGroups` carries host-only membership metadata for direct-request filtering; provider mappers do not send that catalog.
8. **Execute:** [`AgentRunner`][runner] resolves the requested `FunctionKey`, requires an effective advertised definition and a registered implementation, validates arguments against the selected schema, then calls `AgentFunction.execute`. Direct tool-call invocation uses the same checks without requiring model inference.

The server also retains an **earlier eager validation**: `ServerApplication.make` calls `AgentCatalog.validateCapabilities` before catalog construction and orchestration storage opening. The catalog checks every configured agent against the available startup declarations without initializing agents or opening their roots. Unknown IDs on unselected agents fail construction. This operation accepts an explicit candidate configuration, independently of configuration acquisition. The resolver still validates actual base/final bindings; recognizing a declaration at startup does not install its implementation or make arbitrary future local IDs valid.

### Explicit utility composition

Factories return ordinary functions using the `ToolWiring` alias; agents opt in by composing them inside `toolWirings`. For example, using already-bound fake or application functions:

```scala
import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.tool.*
import zio.*

object ExampleToolWiring {
  def add(tool: AgentTool[Any]): ToolWiring =
    tools => ZIO.succeed(tools :+ tool)

  def replace(tool: AgentTool[Any]): ToolWiring =
    tools => ZIO.succeed(tools.filterNot(_.name == tool.name) :+ tool)
}

// Inside an Agent implementation; services/functions are captured at initialization:
// override def toolWirings(tools: Seq[AgentTool[Any]]): IO[YallmoError, Seq[AgentTool[Any]]] =
//   for {
//     added <- ExampleToolWiring.add(extraTool)(tools)
//     replaced <- ExampleToolWiring.replace(selectedVariant)(added)
//   } yield replaced
```

The default method preserves the permitted base catalog. Factories can add, remove or replace tools, but must update a replaced function's declaration as well as its implementation. Wiring runs at resolution, not on LLM turns; successful resolution is cached until generation invalidation (for example credential replacement). Resolution filters **only before** wiring; trusted factories own the capabilities they add and there are no filtering boundaries between composed calls. Existing lower-level request filtering remains independent of this resolution contract. Wiring is not a sandbox for arbitrary code or hidden captured authority.

`ConfiguredAgent` forwards the delegate's wiring but its lower-level `turn` method only filters the request's supplied `toolGroups`. It does not infer ownership from function names or execute wiring per turn. Callers bypassing resolved invocation must supply matching membership metadata for group-restricted functions; without it those functions are safely removed. Normal resolved direct/session invocation already supplies the final catalog.

### What configuration controls

An agent-definition fragment can restrict tools and choose a private local root:

```yaml
filesystem:
  root: /srv/private/reader
capabilities:
  tools: [filesystem]
  functions: [read, ls]
```

`capabilities.tools` names `ToolKey`s; `capabilities.functions` names `FunctionKey`s. Both restrictions must pass. A function allowlist can narrow a tool's available operations, but cannot re-enable a disabled tool.

This **selects existing capabilities**, not new implementations or dependencies. Explicitly naming an unknown or unavailable tool/function fails validation. Read functions must already be registered; an agent root alone does not install them.

| Configuration / agent | Result |
| --- | --- |
| `tools` and `functions` omitted | Inherit available functions, subject to the agent's built-in restrictions. |
| `tools: [filesystem]` | Allow rooted reads with `filesystem.root`; see migration below for unrestricted reads. |
| `functions: [read]` | Permit only this function, subject to any tool-group restriction. |
| `tools: []` or `functions: []` | Disable all callable functions. Other capability categories remain independent. |
| `EchoAgent` | No callable functions, including direct tool-call invocation. |

**Migration:** replace stock `readFile` with `read`, replace `listFiles` with `ls`, and replace `remoteChdir(directory)` with `cwd(path)`. A legacy explicit `filesystem` tool grant without `bash`, `workspace` or `filesystemWrite` and without a function allowlist must select `filesystem.root` for containment or explicitly allow `read` and/or `ls` in `capabilities.functions` for unrestricted paths. Keep all other intended function grants in that allowlist. Omitted tool and function restrictions inherit the available tools, including mutations. For the full enforcement flow, see [Capabilities architecture](Capabilities_Architecture.md).

## Tool groups, functions and dependencies

A function must be both available and permitted by the selected agent.

| Tool group | Function | Description | Dependencies |
| --- | --- | --- | --- |
| `filesystem` | `read` | `path`, optional 1-based `offset` and line `limit`. | UTF-8, up to 2,000 lines or 50 KiB per page. |
| `filesystem` | `ls` | Optional `path` (default current directory) and `limit` (default 500). Sorted names include dotfiles and `/` after directories. | Local or SFTP. No Bash or mutation grant needed. Up to 50 KiB. |
| `filesystemWrite` | `write` | `path`, `content`. Create parent directories and replace the file. | Local or SSH workspace, or writable private root. |
| `filesystemWrite` | `edit` | `path`, `edits: [{oldText, newText}]`. Validate all unique, non-overlapping matches in the original before replacing. | Readable and writable file, up to 4 MiB. |
| `bash` | `bash` | `command`, optional positive `timeout` in seconds (fractions allowed). | Local Bash or SSH exec; configured timeout if omitted. |
| `workspace` | `cwd` | `path`: validate and select a relative or absolute directory. | Captured local or authorized SSH workspace. |
| `remoteWorkspace` | `remoteConnect`, `remoteStatus`, `remoteDisconnect` | Select a configured `target`, inspect status, or return to local routing. | Configured SSH targets. |
| `repositoryChanges` | `repositoryChanges` | Inspect Git status or fetch the staged or unstaged patch, optionally filtered by path. | `GitClient`, Git on `PATH`, workspace that is a Git work tree. |
| `repositoryChanges` | `gitCommit` | Create a signed commit from the current index. | Same local Git requirements, an authenticated account grant, and a working Git signer at invocation. |
| `scalamode` | `scalamode` | Evaluate restricted Scala code. | `ScalaExecutor`, Scala CLI and provisioned compiler/runtime dependencies. ChatGPT defaults include hello and permission-dependent host filesystem services; the executor owns invocation-scoped local RPC. |
| `sdlc` | `sdlc_list` | Search/page task and intent summaries. | Shared `SdlcService`, backed by yallmo-storage `FsRead` / `FsWrite`. |
| `sdlc` | `sdlc_read_task` | Read task snapshots by ID. | Same shared `SdlcService`; task journal. |
| `sdlc` | `sdlc_set` | Create/update task snapshots with revision checks. | Same shared `SdlcService`; task journal and reference validation. |
| `sdlc` | `sdlc_read_intent` | Read intent snapshots by ID. | Same shared `SdlcService`; intent journal. |
| `sdlc` | `sdlc_set_intents` | Create/update intent snapshots with revision checks. | Same shared `SdlcService`; intent journal and task-reference validation. |

### Scope matters

- **Workspace files:** relative paths start in the captured cwd. Absolute paths and `..` are allowed. A configured `filesystem.root` instead binds local files to that root, rejecting absolute paths, parent traversal, symlinks and remote file operations.
- **SSH:** `read`, `ls`, `write`, and `edit` use SFTP over the same authenticated transport as Bash without needing the Bash grant. Existing-file replacement needs `posix-rename@openssh.com`. Failures never fall back to local files or replay mutations. A successful `cwd` or connect/disconnect updates accepted history. Request dependent operations in a fresh batch.
- **Bash/Git:** the workspace is their working directory. An agent's read root does not relocate them or sandbox Bash. The native Git functions do not run in SSH workspaces.
- **Scala:** the base executor is code-only. ChatGPT defaults expose hello and rooted host services using executor-owned scoped local RPC. Custom bindings and partial grants are preserved. All bindings use the same `scalamode` name and code-only schema; explicit native exact-delegation wiring captures only filtered functions. See [Scala tool restrictions](tools/TOOL-SCALA-SCRIPT.md).
- **SDLC:** all five functions share yallmo-storage journals at `sdlc/tasks.jsonl` and `sdlc/intents.jsonl`. They need no Bash/Git/Scala dependency. See [SDLC tools](sdlc/README-SDLC.md).

## Show a file patch

Call `repositoryChanges` with `{"view":"unstaged","path":"src/Example.scala"}` for working-tree edits relative to the index. Use `"staged"` to compare the index to `HEAD`. The optional path is literal, relative to the selected local workspace directory, and only supported for the diff views. Omit it for the whole patch. Untracked files are listed in status but are not part of the diff.

The `output` field contains the unified patch. To show it to the user, place the patch in a Markdown `diff` code block, and say if `truncated` is true. An empty `output` means Git found no changes in that view for the selected path.

## Signed commits

Set `users.<username>.enableGitCommit: true` in the server configuration and restart to grant the native `gitCommit` function to that authenticated account. It is off by default and independent of `admin`. A top-level `enableGitCommit` setting is ignored. The server checks the account for tool listings and execution, including explicit invocations, continuation, regeneration and branch turns. The function also requires the selected agent's capabilities to allow it. To keep an agent read-only for Git, allow `repositoryChanges` but not `gitCommit` in `capabilities.functions`.

Call `gitCommit` with `{"message":"Describe the staged changes"}`. It passes `--gpg-sign` even if `commit.gpgSign` is false, and never retries unsigned. It does not stage, amend or push. Git uses the local repository's signing configuration and ordinary commit hooks; enable the tool only for trusted local workspaces. Review `repositoryChanges` with `view: staged` before committing. A Git error is reported to the caller; after a timeout, check repository status or history before retrying.

This requirement covers `gitCommit`, not Git run independently (for example via Bash). `commit.gpgSign=true` also makes signing the default for ordinary CLI commits; use repository rules requiring signed commits if you need enforcement on pushed branches. For sandbox signer setup and current limitations, see [the Git kit](../docker/yallmo-sandbox/kit-git/README.md#signature-verification-and-signing).

## Implementation references

- [ToolDefinition contract and availability filtering][tool-definition] · [FunctionToolDefinition schema][function-definition] · [built-in declarations][declarations].
- [AgentFunction and AgentTool execution types][execution-types] · [registration and selected-function binding][registration] · [agent selection][catalog].
- [Capability filtering][policy] · [native request assembly][native] · [runner permission/schema checks][runner].
- [Workspace file implementations][filesystem] · [Bash][bash] · [Git inspection][git] · [Scala][scala].
- [SDLC implementation][sdlc] · [shared planning service][sdlc-service].

[tool-definition]: ../model/shared/src/main/scala/fmgp/yallmo/tool/ToolDefinition.scala
[contract]: ../model/shared/src/main/scala/fmgp/yallmo/tool/FunctionContract.scala
[function-definition]: ../model/shared/src/main/scala/fmgp/yallmo/tool/FunctionToolDefinition.scala
[declarations]: ../model/shared/src/main/scala/fmgp/yallmo/tool/
[execution-types]: ../model/shared/src/main/scala/fmgp/yallmo/orchestration/AgentTool.scala
[registration]: ../server/src/main/scala/fmgp/yallmo/server/application/ApplicationTools.scala
[catalog]: ../core/jvm/src/main/scala/fmgp/yallmo/orchestration/AgentCatalog.scala
[policy]: ../core/shared/src/main/scala/fmgp/yallmo/orchestration/config/AgentCapabilities.scala
[native]: ../core/shared/src/main/scala/fmgp/yallmo/orchestration/NativeFunctionAgent.scala
[runner]: ../core/shared/src/main/scala/fmgp/yallmo/orchestration/AgentRunner.scala
[filesystem]: ../core/jvm/src/main/scala/fmgp/yallmo/tool/WorkspaceFileTools.scala
[bash]: ../core/jvm/src/main/scala/fmgp/yallmo/tool/BashTool.scala
[git]: ../core/jvm/src/main/scala/fmgp/yallmo/tool/RepositoryChangesTool.scala
[scala]: ../scalamode/shared/src/main/scala/fmgp/yallmo/tool/scalamode/ScalamodeTool.scala
[sdlc]: ../core/shared/src/main/scala/fmgp/yallmo/tool/sdlc/SdlcTools.scala
[sdlc-service]: ../core/shared/src/main/scala/fmgp/yallmo/tool/sdlc/SdlcService.scala

### Opt-in Scalamode read-service stage

The canonical `ScalaExecutor` pure contract/defaults/compiler pin belong to **shared model**. Shared
`ScalamodeToolDefinition`, `ScalamodeTool`, `ScalamodeService`, the API-only `ScalaCodeExecutorServices` capability/extension
and wiring factory belong to **scalamode**, retaining `fmgp.yallmo.tool.scalamode`. Service overrides opt into the
capability; external selective callers import `fmgp.yallmo.tool.scalamode.executeWithServices`. Base-only executors
reject services without pure fallback. The API module depends only on
model/filesystem/rpc (plus pinned libraries), never core/server. Core alone owns
[`ScalaCodeExecutors`](../core/jvm/src/main/scala/fmgp/yallmo/tool/scalamode/execution/ScalaCodeExecutors.scala):
`ApplicationTools.live` installs `.live`, and explicitly configured host/test construction uses `.layer(...)`.
Process execution/compiler/source/diagnostic helpers stay core-only, outside every child classpath. The child API
still owns its small compiled runners. API factories/interfaces on the child classpath grant no ambient safe
capability; actual compiler-negative probes cover executor lookup, broader tool/RPC factories and private checks.

The JVM utility `AgentToolWirings.withFilesystem(executor, route, endpoint)` returns the existing **function alias**
`ToolWiring`. Capture explicit trusted executor/route/endpoint dependencies at agent construction and call the
factory inside `Agent.toolWirings`. It replaces only an already-permitted default Scalamode definition, preserving custom service bindings and order,
deriving its API from the
exact already-filtered `filesystem/readFile` and `filesystem/listFiles` implementations/definitions. It never
exports raw `FsRead`, a registry, write/patch tools or recursive Scalamode. Each generated native call is validated
against the selected schema. Partial permission changes the docs and compiled view; the host also denies absent
operations. Missing either tool or usable native reads is an identity operation. Native output stays tool text and failures retain kind/message. Two resolved agents retain their
independently selected roots/implementations. No default agent receives this service and startup capability validation is unchanged. ApplicationTools
binds only native filesystem functions, never an automatic filesystem Scalamode replacement. Trusted agent closures can still capture authority not visible to catalog policy.

[Service contracts, executable explicit-dependency example and tests](tools/TOOL-SCALA-SCRIPT.md#agent-defined-service-bindings-opt-in)
cover the generic host descriptor (not a ZIO environment), custom pure helpers, explicit scoped concrete RPC bindings,
code-only `ScalamodeTool.withServices`, narrow child classpaths and compiler/sandbox limitations.

Current validation and historical relocation/service counts live in the [durable plan](AGENT_TOOL_WIRING_PLAN.md).
The generic service suite retains real pinned/offline compiler/RPC coverage; retired dedicated filesystem-mode
suites are removed, not retained for compatibility. These checks do not establish OS isolation.

`HelloWorldService` is a pure compiled **Scalamode service**, not a standalone native tool. ChatGPTAgent's
`toolWirings` runs custom composition first, then `AgentToolWirings.withDefaults(scalaCodeExecutor, filesystem, filesystemWrite)`. This replaces
only the permitted default Scalamode function. Snippets call `hello.helloWorld` (or
`ZIO.succeed(hello.helloWorld)`) and receive `Hello world`. The function remains named `scalamode`, with the same
code-only schema; its structured inspector/model metadata includes the greeting service. No `helloWorld` tool or
function key is installed. Missing Scalamode and existing custom service bindings are preserved; bindings are not
implicitly merged or overwritten.

Catalog-created ChatGPT agents, including `sol`, receive this wiring. Server workspace composition passes its
already-configured `ScalaExecutor` through the catalog; direct construction defaults to a resource-free live
executor description and can explicitly supply `scalaCodeExecutor`. No compilation occurs at construction or
resolution. `AgentToolWirings.withService(service, executor)` supports explicitly selecting another compiled service;
`withDefaults` exposes rooted host `fs` alongside hello when both `read` and `FsRead` are available. Mutations also require both `write` and `edit` and an injected `FsWrite`. Private roots override the host workspace; selecting SSH does not move Scalamode.
`withFilesystem` remains an explicit caller-owned-listener exact-delegation choice. Existing resolved
generations remain cached: restart the application to observe new code/wiring.

## Backend-preserving Scalamode integration

`ScalamodeTool.withServices` returns an integrated `ScalamodeFunction`, not an opaque closure. Its immutable API-owned
`ScalamodePlan` captures original timeout, output budget, dependency grants and exact optional service descriptor.
Default service wiring transforms that plan only for explicitly eligible unbound defaults. Environment and approval
wrappers forward executor rebinding structurally and rewrap the result, so approval runs once at the same boundary.
Opaque custom functions, even with the default name/schema, are not substituted. Custom integrated functions must
explicitly implement `withExecutor`; inspected metadata is never enough to recreate their authority. The operator
JVM/Scala.js selector invokes this same selected operation with a request-local executor. See the
[tool guide](tools/TOOL-SCALA-SCRIPT.md) and [parity delivery record](tools/SCALAMODE-BACKEND-PARITY-PLAN.md).

### Captured Scala execution environment

Agent-level `scalamodeExecution` selects `jvm` (checked default), `js-node` or `jvm-unrestricted`, outside model generation
settings and the code-only schema. `AgentCatalog` applies the selection after service wiring under the same configuration
generation lock, publishing executable functions and environment-correct definitions together. Configured Node selection
requires the startup-provisioned engine. No global executor default is changed and there is no fallback.

`ScalamodeFunction.withExecutor` preserves the captured environment; `withExecutionEnvironment` is the explicit trusted
selection hook. Provisioning and approval wrappers forward both structurally, retaining exact service descriptors,
dependency grants, limits and guards. Manual overrides see the new definition at approval. Omitted operator selection
uses the agent default; explicit `jvm` means checked JVM, never “use agent configuration”. Opaque custom functions do not
acquire these hooks from matching names or schemas.

Actual environment metadata is host-supplied on results/messages/snapshots; legacy absence remains unknown. Unrestricted
JVM imports real `zio.*` and uses the server startup CWD with OS-user authority, while build/log/marker files remain
invocation-local. Rooted RPC capabilities still constrain RPC calls, not direct JVM operations. See the
[execution contract](tools/TOOL-SCALA-SCRIPT.md) for authority, package migration and validation.
