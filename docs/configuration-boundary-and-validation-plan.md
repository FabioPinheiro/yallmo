# Plan: configuration interface and reusable selected-tool validation

**Status:** validation ownership, an application-owned configuration service and focused read-only accessors are implemented in the working tree. Factories take `ConfigService` only. There are no configuration setters, reload methods or new refresh behavior.

**Starting point:** [architecture review, candidate 01](architecture-review-tmp/architecture-review-20261125T232048Z.html#tool-selection), checked against source at HEAD `d5fc7a7`.

## Direction and scope

Build toward an application-owned configuration service, but preserve today's behavior in the initial work:

- One immutable configuration snapshot is used for the application lifetime.
- All configured capability IDs are checked before orchestration storage opens.
- Agent/provider construction and executable selections remain lazy and cached.
- Existing explicit credential replacement remains unchanged.

Do not implement live updates, automatic file watching, refresh methods, revision publication or broad migration of configuration readers in this delivery. Establish the interfaces those changes will need, without advertising functionality that does not exist.

Deliver this in two independently reviewable slices:

1. **Reusable validation:** move configured capability-validation knowledge into the existing selection module.
2. **Fixed configuration service:** introduce a configuration acquisition interface at application composition, backed by the same startup data. Ordinary consumers use focused reads rather than retaining the whole configuration.

Both initial slices are implemented narrowly. File-backed application composition passes the loaded service through construction. `ServerApplication.make` captures its source once and shares an owned fixed service with the catalog. Factory inputs are concrete `ConfigService`; explicit configuration data is adapted at call sites with `ConfigService.fixed(config)`. Ordinary consumers now use focused accessors instead of retaining whole snapshots; the fixed implementation and runtime caches remain unchanged.

## 1. Original ownership: application composition knows private declarations

```mermaid
flowchart TB
    File[Configuration file] --> Load[ConfigFile loads immutable Config]
    Load --> App[ServerApplication composition]
    Shared[Available shared tools and skills] --> App
    Private[Coach-private declarations] --> App
    App --> Eager[Loop over all configured agents and validate IDs]
    Eager --> Catalog[Construct AgentCatalog with the snapshot]
    Catalog --> Storage[Open orchestration storage]
    Catalog --> Lazy[Later: resolve selected agent lazily]
    Lazy --> Resolver[ToolWiringResolver validates actual bindings]
    Resolver --> Cached[Cache complete executable selection]
```

**Original problem:** application composition had to recognize Coach and assemble its declaration catalog, duplicating selection-related knowledge outside the module that owns configured selection.

The two validation timings are intentional. Startup checks configuration without constructing private implementations. Selection checks what the actual wiring produces.

## 2. Slice 1: reusable validation, same runtime behavior

```mermaid
flowchart TB
    Config[Explicit configuration snapshot] --> App[ServerApplication composition]
    Available[Available shared tools and skills] --> App
    App --> Validate[AgentCatalog.validateCapabilities]
    Private[Canonical private declarations] --> Validate
    Validate --> Rules[AgentCapabilities.validateIds]
    Rules --> Ready[Configuration accepted]
    Ready --> Construct[Construct catalog and open orchestration storage]
    Construct --> Lazy[Later: lazy selected-agent resolution]
    Lazy --> Resolver[ToolWiringResolver]
    Resolver --> Rules
    Resolver --> Selected[Validated executable selection]
```

**What changes:** the server asks one question: “Are all configured capability IDs valid against the available declarations?” The selection module owns the per-agent loop and private declaration coordination.

**What does not change:** the server still decides when startup validation runs. The resolver still validates actual base/final catalogs, membership and implementations later. Both timings use existing ID-validation rules; they do not use an artificially identical catalog.

### Implemented interface

On the existing `AgentCatalog` companion:

```scala
def validateCapabilities(
    candidate: Config,
    available: StaticContext[Any]
): Either[YallmoError, Unit]
```

Taking an explicit candidate is deliberate. A future reload must validate proposed configuration **before** publishing it as current. This validator must not fetch configuration implicitly from a service.

### Files and modifications

Paths are relative to the repository root.

| File | Implemented change |
| --- | --- |
| `server/src/main/scala/fmgp/yallmo/server/application/ServerApplication.scala` | Replaced the per-agent loop and Coach supplement with one validation call at the same startup position. |
| `core/jvm/src/main/scala/fmgp/yallmo/orchestration/AgentCatalog.scala` | Owns declaration-only batch validation and focused configuration reads. |
| Existing server/core test suites | Reused startup, private-tool and runtime regressions; removed redundant assertions and obsolete composition aliases. |
| Current architecture guides | Describe the implemented ownership and read-only interface. |

Preserved behavior:

- `Config`: immutable data, JSON representation and configuration-file format.
- `ConfigFile`: file loading/persistence and existing structural/reference checks remain unchanged; its unused capability helper is removed (see compatibility note).
- `AgentCapabilities`: existing validation and restriction semantics.
- `ToolWiringResolver`: selected binding behavior. Modify only if a demonstrated duplication warrants a small internal change.
- `CoachToolDefinition` and Coach wiring: continue owning canonical declarations and private implementations.
- `AgentCatalog.make` for direct generic callers: do not impose new eager checks against its default empty context.

### Availability is not execution permission

Use canonical `CoachToolDefinition` declarations, deriving function definitions from that declaration rather than copying a list or depending on notebook implementation construction.

Startup validation does not install functions in the shared context, execute wiring, initialize providers or open agent roots. Do not add declaration-only metadata to the resolver's actual base/final ID catalog. A function missing from both actual catalogs must not become valid merely because startup recognized its name.

## 3. Slice 2: fixed configuration service at composition

```mermaid
flowchart TB
    File[Configuration file] --> Loader[Existing ConfigFile loading]
    Loader --> Source[Injected ConfigService]
    Embedded[ConfigService.fixed for explicit data] --> Source
    Source --> Capture[Read source once at application construction]
    Capture --> Owned[Application-owned fixed configuration service]
    Owned --> App[ServerApplication retains service]
    Owned --> Catalog[AgentCatalog retains same service and runtime caches]
    App --> Validate[Validate captured snapshot before storage opens]
```

**Purpose:** separate obtaining configuration from using an explicit snapshot to validate and construct the application.

Initial scope:

- Introduce a small configuration service interface in core, near the existing configuration types; keep file I/O in the existing JVM loader.
- Focused effectful accessors return agents, providers, users and port settings without filesystem I/O per read. `snapshot` remains for whole-configuration construction and capability validation.
- Supply a fixed adapter constructed from an explicit `Config`; no mutable state is required yet.
- File-backed application composition passes `ConfigService.load(path)`'s result into construction. `make` reads the source once and creates an owned fixed service, retained by the application and passed by identity to the catalog. Workspace wrapping preserves both the captured snapshot and owned service.
- `ServerApplication.make/workspace` and `AgentCatalog.make` take concrete `ConfigService` parameters. Explicit-data callers use `ConfigService.fixed(config)`; no `Config | ConfigService` union or normalization helper is retained. Direct catalog construction retains the injected service and reads only configured agent IDs for collision validation, without a whole-snapshot argument or refresh.
- Ordinary agent, provider and summary lookups use focused accessors. `agentSummaries` is now effectful; its RPC, skill-inspection and embedded REPL callers sequence the read. Whole snapshots are not retained by `ServerApplication` or `AgentCatalog`.
- Port and authentication projections are captured at construction through focused getters for lifetime-bound adapters. Existing caches, filesystem roots and explicit credential replacement remain unchanged.
- Ordinary read migration is implemented, but values remain fixed. Updating configuration and refreshing derived runtime state are not part of this delivery.
- Do not expose a no-op `reload` method or add speculative update/revision machinery.

The fixed adapter is an intentional first delivery of the requested architecture, not a claim that multiple configuration implementations or live refresh already exist. Dependency injection can be explicit; a broad `ZLayer` conversion is not required.

**Implemented files:** `ConfigService.scala` contains the contract, fixed adapter and loader delegation. `ServerApplication.scala` owns the fixed service; `AgentCatalog.scala` retains that dependency. Existing call sites now explicitly wrap configuration data. One existing application test checks injected construction, shared service identity and exposed agent definitions; the existing private-file test checks snapshot retention. No new suite was added.

## 4. Focused reads, not updates

```mermaid
flowchart TB
    Service[ConfigService: fixed read-only implementation] --> Agent[agent and agents]
    Service --> Provider[provider]
    Service --> Startup[users and browserAudioPort]
    Agent --> Catalog[Lazy catalog lookup and selected generation]
    Agent --> Display[Effectful agent summaries and transcriber settings]
    Provider --> Connection[Lazy provider lookup with existing credential overrides]
    Startup --> Resources[Construct authentication and listener adapters]
    Service --> Snapshot[Whole snapshot only for construction and validation]
```

The focused interface is `agent(id)`, `agents`, `provider(id)`, `users` and `browserAudioPort`. Missing agent/provider lookups retain their existing typed errors. A selected generation reads one agent definition and passes it through its internal binding helpers. Runtime provider overrides contain only existing explicit credential replacements, not a duplicate whole configuration.

All getters still return the fixed startup data. There are no setters, mutable configuration, reload methods, refresh hooks or new cache invalidation. Future update behavior is deliberately not designed in this delivery.

## Delivery checklist

### Initial delivery — keep tests small

- [x] Move startup/private-declaration validation into `AgentCatalog`; reuse `validateIds` and remove the unused `ConfigFile.validateCapabilities` helper rather than retain two batch validators.
- [x] Replace the old helper-only test with a concise Coach-only declaration check. Existing composition coverage already tests explicit private functions, direct invocation, managed execution and cached selections.
- [x] Shorten the existing startup rejection test, preserving unselected-agent and pre-storage assertions. Recovery after failed startup is covered separately; do not duplicate its fixture.
- [x] Introduce fixed configuration acquisition and extend the existing private-file test to show later edits do not change its captured snapshot. Remove redundant default-field assertions.
- [x] Route ordinary runtime reads through focused accessors; keep fixed values, authorization, lazy roots, caches and existing credential replacement unchanged. Factory parameters require `ConfigService`; callers explicitly use the fixed adapter. No new test suites, mocks or parameterized validation matrix.
- [x] Retain one application-owned service and share it with the catalog; update the existing application test rather than add a new fixture.
- [x] Update ownership documentation. Final test results are recorded below.

**Compatibility notes:** removing public `ConfigFile.validateCapabilities[R]` is an intentional source/binary break for external callers, if any. The only repository caller was its test. Candidate startup validation now belongs to `AgentCatalog`; no compatibility wrapper is retained. The follow-on ownership slice also deliberately changes `ServerApplication.make/workspace` and `AgentCatalog.make` inputs to `ConfigService`; external source callers must wrap data with `ConfigService.fixed(config)` and recompile. The focused-read slice changes `ServerApplication.agentSummaries` to `UIO[Vector[AgentSummary]]`; callers must sequence that effect.

### Validation

Use the narrowest relevant suites, initially:

```sh
sbt 'core/testOnly fmgp.yallmo.orchestration.AgentCapabilitiesSuite fmgp.yallmo.orchestration.ToolWiringSuite fmgp.yallmo.orchestration.AgentCatalogSuite fmgp.yallmo.orchestration.config.ConfigFileSuite; server/testOnly fmgp.yallmo.server.application.ServerApplicationSuite fmgp.yallmo.server.application.ServerCompositionSuite'
```

Initial and final post-format runs: **115 passed, zero failures/skips** each (76 core, 39 server). Final log: `/tmp/yallmo-config-validation-final.log`; initial log: `/tmp/yallmo-config-validation-tests.log`. An initial selector using the Scala build variable `coreJVM` was rejected before tests; the actual sbt project ID is `core`.

The earlier validation slice reused three existing tests/suites: **29 lines added, 45 removed (net 16 fewer)**, with no increase in test count. The follow-on ownership slice adapts one existing test and mechanically migrates fixture call sites to the service-only signatures; it adds no test cases. Existing wiring, capability, catalog, file-loading and server composition suites provide the remaining coverage. Independent read-only review found no behavior regression or essential coverage loss; its compatibility note is recorded above.

Ownership follow-up final validation: **116 passed, zero failures/skips** (77 core, 39 server), plus `repl/Test/compile` passed. The follow-up reuses the existing application test and migrates factory call sites; it introduces no test cases. Exact-file formatting covered 13 changed JVM Scala files. Final log: `/tmp/yallmo-config-ownership-final.log`.

```sh
sbt 'core/testOnly fmgp.yallmo.orchestration.AgentCapabilitiesSuite fmgp.yallmo.orchestration.AgentCatalogSuite fmgp.yallmo.orchestration.config.ConfigFileSuite fmgp.yallmo.orchestration.FolderStructureAgentSuite fmgp.yallmo.agents.CoachAgentSuite; server/testOnly fmgp.yallmo.server.application.ServerApplicationSuite fmgp.yallmo.server.application.ServerCompositionSuite; repl/Test/compile'
```

Focused-read follow-up final validation: **99 passed, zero failures/skips** (56 core, 43 server), plus `repl/Test/compile` passed. No new test cases or suites were added. Existing summary tests were adapted to sequence one service read rather than repeat synchronous projection calls. Eight affected Scala files were formatted by exact path. Final log: `/tmp/yallmo-config-accessors-final.log`.

```sh
sbt 'core/testOnly fmgp.yallmo.orchestration.AgentCatalogSuite fmgp.yallmo.orchestration.config.ConfigFileSuite fmgp.yallmo.orchestration.FolderStructureAgentSuite fmgp.yallmo.agents.CoachAgentSuite; server/testOnly fmgp.yallmo.server.application.ServerApplicationSuite fmgp.yallmo.server.application.ServerCompositionSuite fmgp.yallmo.server.application.SkillInspectionSuite; repl/Test/compile'
```

An independent read-only review of the focused-read changes found no issues, including typed lookup errors, credential-override precedence and lock ownership. It did not rerun tests. `git diff --check` passes, and pre-existing staged changes are preserved. All changed Scala sources are JVM-only; no shared-source/Scala.js compile is required. No real-provider, browser or real Scalamode compiler run is implied or expected for this scope.

## Final cleanup review

- Removed the leftover whole-`Config` argument from catalog construction. Collision validation now uses configured agent IDs obtained through the focused accessor.
- Removed two redundant skill-test assertions: field equality already covered by full-value equality, and identity comparison against the same object's alias.
- Removed nine pass-through/tuple aliases left over from the old composition interface and corrected the stale “same master” test description.
- Kept separate startup skill validation, pre-storage rejection, credential replacement, permission, cache-generation and root-isolation checks; the read-only test audit found no obsolete suite that warranted deletion.
- Corrected stale proposal wording and snapshot-validation descriptions. No new public-interface changes, configuration mutation or reload behavior were introduced in cleanup.

Final post-format validation: **106 passed, zero failures/skips** (63 core, 43 server), plus `repl/Test/compile` passed. No test cases were added or removed. Three affected Scala files were formatted by exact path. Log: `/tmp/yallmo-final-cleanup-final.log`. Whitespace checks passed and the pre-existing staged diff was hash-checked unchanged.

## Acceptance and limits

The immediate result is reusable declaration validation with no Coach-specific coordination in server composition. The follow-on result is a concrete configuration dependency retained by the application and shared with its catalog, with focused read-only methods backed by the chosen fixed snapshot. Neither result introduces live reload or changes authorization semantics.

Preserve eager validation before orchestration storage opens, lazy selected binding, generation caching, filter-before-wiring, trusted additions, the skill-reader exception and independent lower-level guards. Startup skill loading, tool probes and standalone lease acquisition remain separate; do not claim startup has no filesystem I/O.

No new agent kind, declaration discovery framework, permission redesign, arbitrary local-ID guarantee, profile/memory implementation or prompt-acceptance change is justified by this plan. Stop for a decision if either initial slice requires runtime refresh or changed validation timing.
