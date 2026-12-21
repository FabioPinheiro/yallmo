# Capabilities architecture

> REPL startup is client-only. The embedded audio/voice and debug implementations and tests remain available for
> follow-up work; references below to embedded startup describe the retained adapter, not `ReplMain`.

This document describes the implemented configuration and enforcement flow, not a future permission system.

The central rule is: **configuration restricts what trusted application code makes available; the model may propose actions, but does not authorize or execute them.** Prompt instructions alone are not an authorization boundary.

## 1. Three separate concerns

| Concern | Examples | Owner |
| --- | --- | --- |
| Agent settings | Model, system prompt, guidelines, thinking level, parallel tool calls | `AgentConfig.config`, decoded by `ConfiguredAgentSettings`; used by the application/program to assemble requests |
| Capability authorization | Which tools, functions and skills an agent may use | `AgentCapabilities`, configured adapters, native programs and `AgentRunner` |
| Adapter/model support | Whether a request can encode audio or use a particular provider protocol | Concrete agent/provider adapter; actual endpoint/model acceptance may only be known at invocation |

Core settings decoding does not supply an assistant persona. `ConfiguredAgentSettings.decode(definition)` requires a configured prompt; callers may instead pass `defaultSystemPrompt = Some(applicationPrompt)` for an absent prompt. An explicitly blank prompt remains invalid, even when a fallback is supplied. The REPL owns its terminal fallback in `ReplStartup.DefaultSystemPrompt`; its transcription path supplies no fallback and therefore requires an explicit configured prompt.

An audio-capable agent is not automatically a transcription agent. An agent using a tool-capable model is not automatically authorized to execute tools. `parallelToolCalls = true` does not grant tools or make runner action execution concurrent.

## 2. Configuration structure

Capabilities belong to an agent definition, alongside—not inside—its model/prompt `config` object. For example, this **agent-definition fragment** permits directory listing and file reads without shell or write access, and disables skills:

```json
{
  "agentType": "OAIAgent",
  "providerIds": ["local"],
  "config": {
    "model": "configured-model",
    "systemPrompt": "Inspect the workspace and explain your findings.",
    "parallelToolCalls": false
  },
  "capabilities": {
    "tools": ["filesystem"],
    "functions": ["read", "ls"],
    "skills": []
  }
}
```

A complete configuration also needs the agent's map key and a matching provider definition. Tool IDs must exist in the application's available catalog; the example does not install tools or configure an endpoint.

`AgentCapabilities.tools` is `Option[Set[ToolKey]]`; `functions` is `Option[Set[FunctionKey]]`.

A **tool** is a capability group; a **function** is one callable operation, and a **function call** is one invocation with a call ID and arguments. Each `ToolDefinition` exposes `name: ToolKey` and `functions: Set[FunctionToolDefinition]`; membership is never inferred from a prefix. `FunctionKey` remains an opaque string without an owning-tool back-reference. Its companion contains constructors/codecs and the shared `FunctionKey.scalamode` wire key. Most built-in tool declarations live in `model/shared/src/main/scala/fmgp/yallmo/tool/`; the shared `ScalamodeToolDefinition` and its service bindings live in `scalamode/shared/src/main/scala/fmgp/yallmo/tool/scalamode/`. JVM and Scala.js use the same declarations; only the host process/compiler engine lives in core JVM.

The shared tool API lives in `fmgp.yallmo.tool`: built-in declarations, `FunctionKey`, `ToolKey`, `FunctionCall`, `FunctionCallId`, `FunctionCallOutput`, `FunctionGenericOutput`, `ScalaModeOutput` and `ScalaModeResult`. The call/result types are defined in [FunctionCall.scala](../model/shared/src/main/scala/fmgp/yallmo/tool/FunctionCall.scala). Scala callers must import these types from this package; this source/binary package move does not change their JSON representation, persisted message hashes or provider-visible names.

| Tool key | Callable function names |
| --- | --- |
| `filesystem` | `read`, `ls` |
| `filesystemWrite` | `write`, `edit` |
| `workspace` | `cwd` |
| `remoteWorkspace` | `remoteConnect`, `remoteStatus`, `remoteDisconnect` |
| `bash` | `bash` |
| `repositoryChanges` | `repositoryChanges`, `gitCommit` |
| `scalamode` | `scalamode` |
| `sdlc` | `sdlc_set`, `sdlc_read_task`, `sdlc_set_intents`, `sdlc_read_intent`, `sdlc_list` |

**Migration:** Rename `remote` to `remoteWorkspace` in `capabilities.tools`. The function names `remoteConnect`, `remoteStatus` and `remoteDisconnect` are unchanged. Use `functions` for operation names. The stock `readFile`, `listFiles` and `remoteChdir` functions have retired. Replace `readFile` with `read`, replace `listFiles` with `ls`, and use `cwd` with `path` instead of `remoteChdir` with `directory`. A legacy filesystem-only tool grant needs a private `filesystem.root` or explicit `read` and/or `ls` function grants; see [scope and examples](SERVICE_TOOLS_WIRING.md#what-configuration-controls). Stored calls are not rewritten.

Both restrictions must pass. For example, `tools: [sdlc]` with `functions: [sdlc_read_task, sdlc_read_intent, sdlc_list]` grants read-only SDLC access. A function allowlist cannot re-enable a disabled tool. `gitCommit` additionally requires `users.<username>.enableGitCommit: true` for the authenticated account; neither agent capabilities nor administrator status can replace that grant.

| JSON form | Representation | Meaning |
| --- | --- | --- |
| Missing `capabilities`, or `"capabilities": {}` | All fields `None` | Inherit the application's existing setup for each category |
| Field omitted from a partial object | That field is `None` | Inherit that category only |
| `"tools": []` | `Some(Set.empty)` | Disable tools; do not inherit them |
| `"tools": ["sdlc"]` | `Some(Set(ToolKey.Sdlc))` | Permit the available SDLC functions |
| `"functions": ["read"]` | `Some(Set(FilesystemToolDefinition.Read))` | Permit only this function, subject to the tool restriction |
| `"functions": []` | `Some(Set.empty)` | Disable every function |

These semantics apply independently to tools, functions and skills. In particular, `{"tools": []}` does **not** disable inherited skills. Unknown capability fields are rejected, including the removed `retrievers` and `extensions` fields; delete those fields from older configurations.

Tool and function IDs match their definitions' `.name` values exactly; skills use `.key`. Function definitions use a `FunctionKey` as their provider `name`; the owning tool has a separate `ToolKey`. Allowlists are sets, not execution-order declarations: filtering preserves the application's catalog order. An allowlist cannot create a missing capability or provide its implementation.

The active orchestration API supports tool calls only: retriever actions and automatic context extensions have been
removed. Legacy `MessagePayload.RagResult` payloads remain decodable/renderable for saved-conversation compatibility;
they do not grant or execute retrieval. The standalone local [RAG library](RAG.md) is independent of agent capabilities.

### Available definitions versus executable implementations

`StaticContext[R].functions` contains model-facing schemas; `.tools` contains `ToolDefinition`s exposing the complete function definitions. Selection retains declared function names with available implementations and uses the schemas selected at binding. No callable definition stores reverse ownership metadata. Skill instructions remain separate from executable tools.

The runner holds a map of executable `AgentFunction[R & RunContext]` implementations. `AgentTool[R]` binds implementations for the functions exposed by its `ToolDefinition`. `ResolvedAgent.functions` carries `AgentFunction[RunContext]` implementations, while `.tools` is their grouped view. The same `FunctionToolDefinition` is used by registration, orchestration and providers; there is no intermediate function-definition DTO. Provider requests remain flat `FunctionToolDefinition`s. `AgentTurnRequest.toolGroups` carries the host-only membership catalog for direct-request filtering; provider mappers never send this catalog.

A tool must be both authorized in the effective context and backed by a registered implementation before it can run. Merely including it in configuration or a model response is insufficient.

## 3. Ownership and source map

All source paths below are relative to the repository root.

| Component | Responsibility |
| --- | --- |
| [`AgentCapabilities.scala`](../core/shared/src/main/scala/fmgp/yallmo/orchestration/config/AgentCapabilities.scala) | Decode optional allowlists; validate IDs/catalog uniqueness (`validateIds`); validate then filter context (`resolve`); intersect restrictions (`intersect`); filter assembled tool requests (`filterRequest`) |
| [`ConfigFile.scala`](../core/jvm/src/main/scala/fmgp/yallmo/orchestration/config/ConfigFile.scala) | Load private files and validate configuration structure/references; does not own tool availability |
| [`ConfigService.scala`](../core/jvm/src/main/scala/fmgp/yallmo/orchestration/config/ConfigService.scala) | Focused read-only agent/provider/user/port accessors; whole snapshots only for construction/validation. Application and catalog share a fixed service; no configuration updates or runtime refresh |
| [`AgentCatalog.scala`](../core/jvm/src/main/scala/fmgp/yallmo/orchestration/AgentCatalog.scala) | Validate candidate capability IDs using per-agent declaration availability; lazily cache executable generations, adapters and providers; preserve rooted filesystems across explicit credential replacement |
| [`ConfiguredAgent.scala`](../core/shared/src/main/scala/fmgp/yallmo/orchestration/ConfiguredAgent.scala) | Apply tool restrictions even to fully assembled direct requests; reject prohibited tool-call responses |
| [`OAIAgent.scala`](../core/jvm/src/main/scala/fmgp/yallmo/provider/oai/OAIAgent.scala), [`ChatGPTAgent.scala`](../core/jvm/src/main/scala/fmgp/yallmo/provider/openai/ChatGPTAgent.scala) | Own agent identity, `turn`, canonical request/response mapping through protocol mappers, and turn diagnostics |
| [`OAILlmProvider.scala`](../core/jvm/src/main/scala/fmgp/yallmo/provider/oai/OAILlmProvider.scala), [`OpenAiCodexClient.scala`](../core/jvm/src/main/scala/fmgp/yallmo/provider/openai/OpenAiCodexClient.scala) | Own provider inference/HTTP completion and provider-specific credentials; neither is an `Agent` or exposes `turn` |
| [`AgentInstance.scala`](../core/shared/src/main/scala/fmgp/yallmo/orchestration/AgentInstance.scala) | Define the program-side policy and `configuredContext` hook used by the runner |
| [`NativeFunctionAgent.scala`](../core/shared/src/main/scala/fmgp/yallmo/orchestration/NativeFunctionAgent.scala) | Combine program/adapter policies; assemble native requests from filtered context; decode responses into proposed actions |
| [`AgentRunner.scala`](../core/shared/src/main/scala/fmgp/yallmo/orchestration/AgentRunner.scala) | Consume a complete configured selection (or resolve context for generic programs); authorize actions and validate arguments before executing implementations |
| [`FunctionApproval.scala`](../core/shared/src/main/scala/fmgp/yallmo/orchestration/FunctionApproval.scala) | Optional additional approval guard around a tool implementation |
| [`ReplStartup.scala`](../repl/src/main/scala/fmgp/yallmo/repl/ReplStartup.scala) | Adapt retained embedded selections and enforce local voice requirements; connected startup remains client-only |

`OpenAiCodexClient` retains its existing name but is a provider connection, not a second agent. `ChatGPTAgent` validates/maps native requests before asking that connection to complete a wire request; OAuth credentials, refresh coordination, HTTP headers, SSE decoding, and transport timeouts remain in the connection. Named agents sharing one connection therefore share account state, not agent identity. Native request-body mapping lives in `OpenAiCodexTurnMapper`, not in the provider connection.

`HasAgentCapabilities` carries the runtime adapter's policy into a bound or environment-resolved native program. The configured wrapper preserves the `AudioAgent` capability marker. When all policy fields are omitted, `ConfiguredAgent.apply` returns the original adapter unchanged.

## 4. Startup and resolution flow

```text
Private configuration file
  -> ConfigService.load (delegates to ConfigFile.loadOrInitialize / validate)
       structural fields and agent/provider references
  -> Application reads the injected service once and owns a fixed service for the chosen snapshot
       catalog receives that same service; explicit Config callers use ConfigService.fixed
       ordinary agent/provider lookups use focused accessors, not a retained whole Config
  -> Application constructs available base capability catalogs
  -> ServerApplication.make calls AgentCatalog.validateCapabilities
       every configured agent's IDs against startup availability
       unknown IDs fail construction even for unselected agents
  -> AgentCatalog.resolve(agentId), when needed
       initialize/cache adapter and provider locally; attach configured restrictions
       bind program/blob reader and selected base tools
       validate base keys/memberships; filter before Agent.toolWirings
       call toolWirings(filteredTools); validate output without filtering it
       validate explicit policy IDs against accumulated available IDs
       cache one complete ResolvedAgent generation
  -> AgentRunner.execution(resolved) / invocation(resolved)
```

Loading/lookup does not perform inference or authenticate against an endpoint. Settings decoding and capability validation are also local operations. A registry uses an immutable configuration snapshot; editing the file does not change already-created adapters or policies automatically.

There are two capability-validation timings. `ServerApplication.make` asks `AgentCatalog.validateCapabilities` to check **every configured agent** before catalog construction and orchestration storage opening. It checks the available startup declarations without initializing agents or opening their roots. Unknown IDs on unselected agents still fail construction. This declaration-only operation accepts an explicit candidate snapshot and reuses `AgentCapabilities.validateIds`; it does not read a configuration service implicitly. `ConfigFile.validate` alone cannot check tool/skill IDs because the file does not define those catalogs. The connected REPL does not compose tools.

`Agent.toolWirings(tools: Seq[AgentTool[RunContext]]): IO[YallmoError, Seq[AgentTool[RunContext]]]` preserves its input by default. `ToolWiring` is an ordinary function alias with the same input/output types, used for utility factories. Wiring runs once per cached resolved generation, not per turn. Configured and filesystem-binding wrappers forward the method. Resolution filters ordinary capabilities only before wiring and validates final output; the protected readSkill/searchSkills pair is rechecked and content-narrowed both before and after wiring. Trusted wiring owns added capabilities and internal composition; existing lower-level request guards remain separate.

Separately, `AgentCatalog.resolve` validates selected-agent policies against the **accumulated available IDs**, including those introduced by later wiring stages. The resolver recognizes later-stage IDs, but a server configuration can name only IDs available at startup. Startup metadata is not added to the resolver's actual base/final catalogs. The eager check is not removed or deferred.

`validateIds` rejects unknown IDs with `InvalidConfig`, naming the agent, capability field and unknown IDs, without filtering or constructing a restricted context. `resolve` reuses that validation before restricting contexts for its other callers. The input catalog is filtered before wiring; its output is structurally validated without further filtering. A separate available-ID catalog remembers base and final output IDs, avoiding confusion between denied and nonexistent capabilities. Internal intermediate outputs are not observed. An implementation unavailable in both the base and final output cannot be enabled by naming it in an allowlist.

The server supplies available tools and discovers skills under `<storage>/skills` at startup. One application-owned `SkillService` snapshots complete skills (instructions and supporting Markdown sections) in memory until restart. The available `StaticContext.skills` retains the complete catalog for allowlist ID validation, including skills with `disableModelInvocation = true`; existing per-agent allowlists narrow that catalog. Native and decision-agent prompts advertise only XML-escaped names and descriptions in `<available_skills>`, omitting disabled-for-model entries and empty catalogs. Advertisement and activation guidance require the effective `readSkill` definition **and** an executable reader. Denying the `skills` tool group or `readSkill` function, or removing the reader through selected tool wiring, hides the catalog rather than widening policy. Available skill IDs remain independent for configuration validation and the transcription effective-empty guard. Instructions, sections and filesystem paths are not eagerly injected. Progressive disclosure concerns LLM context, not lazy filesystem reads.

Set `hide-from-catalog: true` in `SKILL.md` frontmatter to keep a skill out of `<available_skills>` while leaving it discoverable via `searchSkills`. The flag defaults to `false` and does not change `readSkill` permissions. Set `disable-model-invocation: true` to omit the skill from both the catalog and search; if both flags are set, this stricter behavior wins. If no skill is advertised but the agent has searchable skills and both tools, the instructions include search guidance without an empty catalog.

### Atomic skill permission and semantic search

`readSkill` and `searchSkills` share one permission decision. Explicit `functions` allowlists must list both or
neither; partial lists fail eagerly with migration instructions. Prefer `tools: [skills]` without a function
allowlist. Listing neither denies both; disabled tools cannot be enabled by function names. A paired grant is
valid when the search backend is disabled: availability is not read denial. Search guidance requires a concrete
executable search implementation and reader, not merely a declaration. Both tools intersect complete immutable
Skill values; matching names do not authorize substituted content.

`SkillSearchTool` requires `RunContext` through ZIO R. The runner supplies a fresh active-history snapshot before
each action, after appending the preceding result, retaining its existing history-head fences. Direct tool
invocation supplies only its temporary input, never a previous session snapshot. Exact loaded main/section refs
are excluded before topK. Search returns complete selected passages without excerpt or serialized-JSON caps,
and produces ordinary correlated generic output, not SkillLoaded.
Cached resolved functions and credential generations retain no session exclusions. See [RAG](RAG.md) for host
settings, lazy bounded LRU index lifetime, real ONNX acquisition and native cancellation/shutdown limitations.

Custom ToolWiring/Agent.toolWirings collections now carry AgentTool[RunContext]; ordinary AgentFunction[Any]
implementations remain usable by contravariance. Scalamode DefaultBinding is now DefaultBinding[-R]; ordinary
bindings use DefaultBinding[Any], and overrides forward the generic bindDefaultScalamode[R1 <: R] hook so
provided infrastructure/approval guards cannot erase a newly bound runtime requirement. Captured-native-read
RPC services are built per invocation with that call's immutable snapshot and retain exact native closures.

### Skill activation: `skills` / `readSkill`

The provider-neutral function has this exact input schema (descriptions omitted):

```json
{"type":"object","properties":{"name":{"type":"string"},"section":{"type":"string"}},"required":["name"],"additionalProperties":false}
```

`name` is required and nonblank. `section`, when supplied, must be a nonblank exact skill-relative key; nulls, invalid types and unknown arguments fail at both the runner/schema and direct implementation boundaries. There is no normalization, alias, filesystem fallback or general file read. The immutable reader is bound to the final selected agent's authorized skills after policy intersection and tool wiring. Each runner call narrows the bound reader again to the effective context, including direct invocation and section reads. Guessing a globally known but denied name produces the same `UnknownSkill` error as an unknown name; missing sections fail explicitly with `UnknownSkillSection`. `disableModelInvocation` hides automatic advertisements, not permission to read an otherwise authorized skill; explicit activation commands remain deferred.

Results are JSON text encoded with zio-json:

- Main: `{"name":"example","content":"MAIN instructions","availableSections":["references/a.md","references/z.md"]}`. Section keys are sorted; section contents are absent.
- Section: `{"name":"example","section":"references/a.md","content":"selected section"}`. No main instructions, sibling content or sibling section names.

Both use the ordinary runner action budget, timeout and matching trusted tool call/result history; there is no loaded-skills registry or additional `RunContext` field.

`AgentTurnRequest.skills` is a default-empty **host-only** catalog, never serialized as Skill objects. Canonical `input` stays catalog-free. Native programs attach the effective catalog separately; `AgentCapabilities.filterRequest` applies skill restrictions even for skills-only policies. The pure `modelInput` projection appends catalog and brief activation guidance to final Instructions only if the permitted reader definition remains. Repeated filtering/validation/projection does not mutate canonical input or duplicate blocks, and opaque continuations remain untouched. OAI Chat Completions and OpenAI Codex mappers consume `modelInput` after request filtering. Custom provider adapters must use this same final projection rather than serializing the host-only catalog. `/tools` reports application-level availability, not necessarily a selected agent's effective permissions.

### Native read roots and default Scalamode services

Coding agents can use relative, parent and absolute paths. `read`, `ls`, `write`, `edit` and `bash` follow the workspace captured on each call. `cwd` changes directory on that machine, not machines. SSH access still requires `remoteWorkspace`. The SFTP adapter does not grant Bash. Private `filesystem.root` overrides native file access with a fixed, local-only root; it does not sandbox Bash. Git remains local-only and SDLC uses shared storage.

Default ChatGPT Scalamode services run on the host. Rooted reads require `read` and an injected `FsRead`; mutations additionally require both `write` and `edit` and an injected `FsWrite`. Explicit trusted `withFilesystem` wiring retains its independent native `readFile`/`listFiles` RPC methods, not advertised as stock tools.
Folder programs advertise/execute no tools, including direct invocation.

## 5. Combining program and configured restrictions

`NativeFunctionAgent` can have its own `capabilities` in addition to the runtime adapter's configured policy. Neither can widen the other:

| Program field | Adapter field | Effective field |
| --- | --- | --- |
| Omitted | Omitted | Inherit the application's available category |
| Explicit set | Omitted | Program set |
| Omitted | Explicit set | Adapter set |
| Explicit set A | Explicit set B | Intersection of A and B |

An explicit empty set therefore wins over any broader set. For example, if the adapter permits `write` and `edit`, but the program permits only `edit`, the effective context contains only `edit`.

Both original policies are validated against the available catalog, not just their intersection. A typo in the adapter configuration is not hidden just because the program's empty allowlist would remove it. Catalog resolution applies the intersection only before trusted wiring and then performs validation-only ID checks once the complete base/final available-ID catalog is known; the server's earlier startup check remains in place. Ordinary standalone native programs validate against their supplied context.

This works for both `program.bind(adapter)` and native programs resolving `Agent[Any]` from the ZIO environment.

## 6. Conversational turn and action flow

```text
Orchestrator.submit(sessionId, authorId, task, runner.execution(agent, availableContext))
  -> persist the user prompt and supply ordered background transcript saves
  -> internal runner: agent.configuredContext(availableContext)
       validate and filter policy; compute effective context
  -> each turn:
       derive a fresh RunContext snapshot from managed history
       -> agent.next(task, effectiveContext, runContext)
       -> native program assembles request
            filtered tools become function definitions
            visible filtered skills contribute the names/descriptions catalog; disabled entries are omitted
       -> configured adapter filters direct tool definitions/choice
       -> concrete Agent.turn performs one provider request
       -> configured adapter checks returned tool calls
       -> native program proposes an AgentDecision
       -> runner handles the decision:
            final answer -> schedule transcript save -> return
            actions -> schedule calls save -> authorize, validate, execute
                    -> schedule each result save -> next turn
  -> drain pending saves; log errors/warn about any unsaved messages
```

### Before inference

- Denied tools are removed from the context advertised to the program.
- Denied and disabled-for-model skills are omitted from the metadata catalog; skill instructions and sections are never eagerly injected.
- `NativeFunctionAgent` filters the assembled tool request using its combined policy as well as constructing it from the filtered context.

### At execution

For `CallExternalFunction`, the runner checks the effective tool definition, validates model-produced arguments against its input schema, and looks up the implementation before calling `execute`.

These checks still apply if a program proposes an action that was never advertised. Denial must not execute the implementation. Tool failures/denials become structured tool-result messages so the loop can respond. Turn/action budgets and the run timeout apply independently of capability permissions.

`FunctionApproval.guard` can add an approval decision before an already-authorized tool implementation runs. Allowlists do not automatically install this guard, and approval is not a replacement for membership checks or argument validation. Implementations remain responsible for their own domain/resource safety.

## 7. Direct assembled requests cannot bypass tool policy

A caller can bypass native prompt assembly and call a resolved configured adapter directly, or call `Orchestrator.turn`. These paths still pass through `ConfiguredAgent` for configured policies.

When a `tools` or `functions` allowlist is explicit, `filterRequest`:

1. Removes function definitions whose names or tool memberships are not allowed.
2. Narrows the host-side tool groups to the remaining functions.
3. Disables parallel tool calls when no function definitions remain.

The exposed function list is the request-level control: an empty list requests text only; otherwise the model may answer directly or call an exposed function. There is no forced-function selection.

For an explicit tools or functions policy, the adapter also rejects a returned function call if it was not advertised in the filtered request. This is a typed `InvalidConfig` failure before any execution.

If both tool/function allowlists are omitted, the extra response guard preserves existing behavior; skill allowlists still narrow the host-only request skill catalog. The runner's effective-context checks still authorize execution on the runner path. An adapter turn itself does not execute tools or enter an orchestration loop.

## 8. REPL transcription is application policy

An explicitly selected embedded transcriber is an ordinary agent from the same catalog and remains selectable for normal use. There is no special core `ConfiguredTranscriber` type or transcription resolver in `AgentCatalog`. The REPL's `Transcriber` service invokes that agent and handles transcript validation/retention; it is an application service, not a new agent type.

`ReplStartup.voice` owns the voice-specific setup:

1. Missing `transcriberAgent` returns no voice service; there is no chat-agent/provider/model fallback.
2. An explicit reference must resolve to a configured agent with an explicit nonblank model and system prompt.
3. Resolve its policy against the application's available context and require the **effective** function and skill catalogs to be empty. Conflicting policy fails startup instead of silently enabling capabilities.
4. Resolve the ordinary agent through `getAudioAgent` and pass it plus generic settings directly to [`Transcriber`](../repl/src/main/scala/fmgp/yallmo/repl/voice/Transcriber.scala).

Use the following explicit policy for the voice agent so future application catalogs cannot accidentally enable inherited features:

```json
{
  "capabilities": {
    "tools": [],
    "skills": []
  }
}
```

Omitted settings can pass the effective-empty check when the inherited catalogs are already empty; they do not mean that the category is permanently disabled.

Each voice invocation sends one fresh request containing only current audio and configured instructions, no tools or continuation, and `parallelToolCalls = false`. It bypasses the conversational runner, so no skills or follow-up tool loop are applied. Unexpected calls or unsupported/blank responses fail without execution. Audio is first appended as a `MessagePayload.AudioAttachment` reference with separately stored bytes in a generated session.
`Orchestrator.turn` supplies `AgentTurnRequest.readBlob`; inference failure leaves that audio intact. A valid assistant
transcript is then appended before text is offered to the editable draft. Recordings survive draft discard when using
filesystem storage.

The generic audio marker/lookup does not prove the selected remote model accepts audio. Shared audio agents are not globally forced into these single-turn/no-tools restrictions: those are properties of the REPL voice invocation.

## 9. Trust boundaries and limitations

- **Not a sandbox:** trusted Scala code can construct raw adapters or invoke tools directly. Registry wrappers protect configured-agent paths; application code must preserve those paths.
- **Raw provider APIs:** `inferenceWithTextAndTools` is deprecated at the text-provider interface; `generateWithTools` is deprecated on the common provider API and explicitly on the OAI/Codex implementations. Their internal `toolLoop`/`executeTool` helpers are also deprecated. These APIs remain for compatibility but do not pass through the configured agent wrapper/runner. Use `Agent` with `NativeFunctionAgent`/`AgentRunner` for new tool-executing code; deprecation does not retrofit policy enforcement into the legacy path.
- **Caller-supplied agents:** `AgentCatalog.fromAgents`/registered instances are returned as supplied, without inventing configuration policy for them. Program-side policy and runner checks still apply when used through the runner.
- **Not transcript sanitization:** allowlists prevent fresh capability application/execution. They do not remove old tool results, previously inserted skill text, or arbitrary caller-provided context from history. Direct-request filtering does not identify the origin of text inside a payload.
- **Blob access is not a new authorization policy:** `readBlob` is a request-local function, not serialized content.
  `Orchestrator.turn` binds its own Storage reader; `NativeFunctionAgent.bind(adapter, orchestrator.readBlob)` binds the
  reader for runner calls. Direct adapters default to `Blob.unavailable` and need an explicit reader for audio. The capability allowlists do not scope blob reads to particular sessions or agents; trusted callers own access control.
- **Not credentials/provider routing policy:** these allowlists do not grant accounts, endpoints or providers. Model/prompt settings are also not grants.
- **No remote probes:** successful local validation proves references, catalogs and adapter compatibility, not authentication, remote availability or model capabilities.
- **Secret-safe diagnostics:** never log the full configuration, credentials, raw recordings, or hidden skill contents to explain a policy error.

## 10. Tests and related documentation

- [`AgentCapabilitiesSuite`](../core/jvm/src/test/scala/fmgp/yallmo/orchestration/AgentCapabilitiesSuite.scala): omitted/empty/partial settings, unknown IDs, intersections, direct-request bypass attempts, filtered skills and denied actions.
- [`AgentCatalogSuite`](../core/jvm/src/test/scala/fmgp/yallmo/orchestration/AgentCatalogSuite.scala): generic resolution/cache/audio checks and configured tool-request boundary.
- [`ReplStartupSuite`](../repl/src/test/scala/fmgp/yallmo/repl/ReplStartupSuite.scala): application-specific voice validation, inherited policies, ordinary selection and isolated retention.
- [`TranscriberSuite`](../repl/src/test/scala/fmgp/yallmo/repl/voice/TranscriberSuite.scala): fresh tool-free turns, unexpected response rejection and retention failures.
- [Agent/provider configuration](CONFIG_AGENT_PROVIDER.md) — its opening section describes the current implementation; later sections include historical designs.
- [REPL usage](REPL.md) and [secret-free configuration example](examples/yallmo.json).
