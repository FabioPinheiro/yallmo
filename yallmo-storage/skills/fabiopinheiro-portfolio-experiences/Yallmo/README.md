# Yallmo — experimental Scala AI-agent orchestrator

## Identity

- **Company:** Personal project, not employment.
- **Project / product:** Yallmo — Yet Another Large Language Module Orchestrator.
- **Domain:** AI-agent orchestration, context management, local AI, developer tools and voice interfaces.
- **Role / title:** Creator and developer; no formal employment title claimed.
- **Employment type:** Independent experimental development.
- **Status:** Personal engineering laboratory; not evidence of production readiness or commercial adoption.
- **Dates:** Available repository history covers **2026-10-05–2026-12-18**. The first commit is already titled “Yallmo V2”; this is not the original project's confirmed start date.
- **Location / working model:** TODO: confirm if relevant to applications.
- **Links:** [Repository](https://github.com/FabioPinheiro/yallmo) · [Dated feature timeline](feature-timeline.md).
- **Evidence snapshot:** Tracked history through [`b75ebda`](https://github.com/FabioPinheiro/yallmo/commit/b75ebda14b797bd4bbd251897f23717d6085bf06). Draft evidence, not blanket publication approval; later uncommitted changes are outside this snapshot.

## Project context

Yallmo is Fábio's experimental Scala 3 / ZIO platform for understanding and building LLM-agent applications. Its first version extracted LLM and text-to-speech logic from ASAR; it subsequently grew into a provider-neutral agent runtime with persisted conversations, tools, browser and terminal clients, voice input and inspectable execution history. The central principle is that models propose responses or actions, while trusted application code controls permissions, execution and recording. Local models and user control are a long-term direction, alongside implemented remote-provider integrations.

## My remit and ownership

Repository authorship and the first-person project README support creator/developer attribution to Fábio. The available history records implementation across these areas:

- Agent-loop architecture, provider integrations, configuration and capability enforcement.
- Immutable conversation history, persistence, branching/rebasing and execution recovery.
- Browser and terminal harnesses for operating and inspecting agents.
- Scala code execution, rooted filesystem capabilities and typed RPC between runtimes.
- Skill loading, local semantic retrieval and structured planning tools.
- Voice transcription, a native macOS dictation companion and development/deployment tooling.

This records technical contribution, not a claim about team size, exclusive authorship of every line, or how much implementation was delegated to coding agents. The README explicitly reflects on LLM-assisted development, human architectural review and retaining responsibility for the result.

## Evidence and raw notes

### 1. Controlled agent execution and multiple providers

- **Problem / opportunity:** Explore model-driven workflows without treating generated text as authority to perform side effects.
- **Action / delivery:** Built a transcript-driven runner that validates proposed tool calls, applies capability/approval checks, enforces budgets, executes permitted functions and returns normalized results to the next turn. Added agent-first configuration, provider management and interactive ChatGPT subscription login alongside OpenAI-compatible endpoints, including local model services.
- **Technical context:** Scala 3, ZIO, typed decisions, native structured function calls, provider adapters and JSON/YAML configuration. Application composition and resource lifetime are separate from agent-turn preparation and the shared execution loop.
- **Result / impact:** A working laboratory for comparing providers and agent behavior under application-owned controls; no provider-parity or reliability metric is established.
- **Evidence or source:** [Project README](../../../../README.md), [mental model](../../../../docs/MENTAL_MODEL.md), commits `11ef9fc`, `216ac36`, `c2b9650`, `5b33126`, `4a0be64`.

### 2. Persisted, inspectable and rewritable conversation history

- **Problem / opportunity:** Keep execution evidence separate from the context selected for future model turns, including after failures or history changes.
- **Action / delivery:** Added durable submissions, incremental asynchronous message saves, managed history and immutable rebasing. Added a live conversation DAG, message inspection, retry/continue/regenerate workflows and recovery after client disconnection without automatically replaying submissions.
- **Technical context:** Content-derived immutable message IDs, parent-linked ancestry, asynchronous parent-order persistence, compare-and-set session-head publication, WebSocket events and subscriptions.
- **Result / impact:** Original and alternative branches can be inspected while active context evolves. Persistence/publication remain best-effort in documented cases; this is not a crash-transactional or exactly-once execution guarantee.
- **Evidence or source:** [Mental model](../../../../docs/MENTAL_MODEL.md), [conversation graph](../../../../docs/CONVERSATION_GRAPH.md), commits `181538c`, `e926225`, `474c905`, `c868277`, `d97756a`, `c5a44f8`, `936d553`.

### 3. Scalamode and reusable typed RPC

- **Problem / opportunity:** Let agents use Scala programs and host-provided services while making execution backends, permissions and resource ownership explicit.
- **Action / delivery:** Introduced compiler-restricted Scala execution, rooted filesystem APIs, ZIO evaluation, structured results and an operator playground. Developed a standalone typed RPC module for unary effects, typed domain errors and backpressured server-to-client streams; used it to expose reviewed host services to JVM and Node/Scala.js execution. Added incremental JS linking, startup timing and a separately configurable unrestricted JVM mode.
- **Technical context:** Scala 3 compile-time contract derivation, ZIO/ZStream, WebSockets, scoped tickets, Scala CLI, Scala.js and fresh Node processes per evaluation.
- **Result / impact:** JVM and Node snippets can use the same host service contracts without giving the RPC module a dependency on Yallmo's agent orchestration. Repeat-run linking was optimized, but no independently measured speedup is recorded here.
- **Boundary:** Compiler restrictions and rooted APIs are **not an OS sandbox**. Unrestricted JVM execution has the host user's permissions. An unsafe dynamic-execution experiment was introduced and then removed; historical presence is not a current security claim.
- **Evidence or source:** [Scalamode](../../../../scalamode/README.md), [typed RPC](../../../../rpc/README-RPC.md), commits `bfec7bc`, `ae24ae3`, `97b1e74`, `cd6416c`, `813e1d0`, `e67c5b5`, `4a0be64`, `1feb8d2`, `c91c5b6`, `d4f6ffe`.

### 4. Context, knowledge and planning tools

- **Problem / opportunity:** Keep useful guidance and project evidence accessible without injecting every document into every model request.
- **Action / delivery:** Added authorized, progressive skill reads and a skill explorer; tracked exact loaded main/section references; added optional local ONNX-backed semantic search that excludes already loaded references using current conversation context. Added shared task/intent planning records through SDLC tools and a discover–inspect–call HTTP manual gateway named `utpc` in this codebase.
- **Technical context:** Markdown skills, per-agent authorization, local embeddings, in-memory vector indexing, structured task/intent journals and schema-validated HTTP tool execution.
- **Result / impact:** Guidance and evidence can be loaded on demand, while planning records and external APIs are available through explicit tools. This does not imply automatic long-term memory, automatic skill refresh, general MCP compatibility or a deployed autonomous multi-agent workforce.
- **Evidence or source:** [Glossary](../../yallmo-guide/yallmo-glossary.md), commits `6118290`, `61d7e37`, `8d4318c`, `001cc82`, `41e793c`, `5162191`, `abac0c6`, `a9a0cf5`.

### 5. Clients, voice and concrete applications

- **Problem / opportunity:** Make agent behavior usable and observable beyond a command-line demo, and experiment with voice-first input.
- **Action / delivery:** Built a server-owned runtime with a connected REPL and Scala.js/Laminar web harness over JSON-RPC/WebSocket. Added interactive chat, live graph inspection, authentication, conversation metadata, usage/cache diagnostics, responsive controls and sandboxed Mermaid rendering. Implemented audio-blob retention, transcription agents, live sherpa-onnx dictation and the native macOS YallmoBuddy companion. Added an agent-first, skill-backed personal portfolio client using the same backend.
- **Result / impact:** Multiple concrete interfaces exercise the shared orchestration runtime. Automated test coverage exists in the repository, but real microphone/provider acceptance, full connected-REPL parity and production outcomes must not be inferred from feature commits.
- **Evidence or source:** [Client controls](../../../../docs/CLIENT_CONTROLS.md), [web harness map](../../yallmo-guide/web-harness-site-map-and-layout.md), commits `6443de5`, `b55b206`, `59d9fbe`, `ce104c7`, `3bba5c1`, `7313402`, `a2ac70c`, `81285f0`.

### 6. Reproducible development and remote execution

- **Action / delivery:** Added multi-architecture runtime/development Docker images, composable sandbox kits, local model/ASR integration, Metals MCP exposure through MCPFS, native user-systemd management and history-selected SSH workspaces for ordinary Bash execution.
- **Technical context:** Docker/SBX, Pi development tooling, SSHJ, host-key verification, bounded command output/timeouts and application-scoped transport reuse. Saved conversation ancestry selects the workspace; each recorded invocation fixes its own destination.
- **Result / impact:** Supports local development and explicitly authorized remote Bash without automatic command replay or local fallback after remote failure. Remote file/Git adapters and relocation of rooted local file tools remain unimplemented; selecting SSH does not move Scalamode to that machine.
- **Evidence or source:** [Docker setup](../../../../docker/README-DOCKER.md), [workspaces](../../yallmo-guide/workspaces.md), commits `5401d41`, `f4537fd`, `a98aa86`, `487c2cc`, `3fc294f`.

## Technologies and practices

- **Languages / frameworks:** Scala 3, ZIO, ZIO Streams, ZIO HTTP, zio-json, Scala.js, Laminar; native macOS companion (see its implementation for platform details).
- **Platform / infrastructure:** JVM, Node.js, sbt, Scala CLI, Vite, Docker, Docker Sandbox/SBX, systemd, SSH, local model services, sherpa-onnx and ONNX embeddings.
- **Architecture / protocols:** Provider-neutral models, application-owned tool execution, immutable message DAGs, capability-based APIs, JSON-RPC/WebSocket, compile-time typed RPC, streaming/backpressure and explicit resource lifetimes.
- **Delivery / quality:** LLM-assisted development, compiler-guided refactoring, MUnit/munit-zio tests, browser/integration checks, container builds and dependency-security maintenance. Repository coverage is evidence of implemented checks, not a claim that every suite currently passes.
- **Domain knowledge:** Agent loops, context selection, retrieval, model authentication, prompt caching/usage accounting, speech-to-text and human/agent responsibility boundaries.

## CV-ready bullets

**Proposed wording for review** — source-backed, but not yet approved public copy:

- Built Yallmo, an experimental Scala 3/ZIO agent orchestrator combining provider-neutral model integration, application-controlled tool execution and persisted conversation history.
- Developed a standalone compile-time-derived RPC module supporting typed ZIO errors and backpressured streams, and integrated shared host services with JVM and Scala.js/Node code execution.
- Implemented browser and terminal agent harnesses with live conversation-DAG inspection, history-based recovery, on-demand skill access and local streaming voice input.

## Cover-letter angle

Yallmo is evidence of hands-on exploration of AI infrastructure rather than only prompting an external API: designing execution boundaries, inspecting model/tool flows and managing context and resource lifetimes. It is particularly relevant to Scala, AI-platform and developer-tooling roles. The README also provides first-person reflection on compiler feedback, maintainability and retaining human architectural responsibility during LLM-assisted development.

## Keywords for tailoring

Scala 3, ZIO, Scala.js, AI agents, LLM orchestration, local AI, tool calling, context engineering, RAG, ONNX, typed RPC, WebSockets, streaming, backpressure, immutable history, developer tools, speech recognition, Docker, SSH, LLM-assisted development

## Open questions / gaps

- Confirm the original Yallmo/ASAR extraction date and any earlier repository history; the V2 root commit is only the first available snapshot.
- Confirm role wording and the split between Fábio's direct implementation, coding-agent implementation and architectural/review ownership before publishing detailed attribution.
- Record actual users, deployment status, operational experience and any measured latency, cost, accuracy or productivity outcomes. None are established by this summary.
- Recheck current tests and manual acceptance before claiming reliability, complete client/backend parity or security guarantees.
- Review publication/confidentiality and approve CV bullets separately; avoid exposing provider traces, credentials or private runtime data.
- Treat profiles, generalized memory, specialist delegation and other research notes as plans unless implementation is separately confirmed.

## Sources and maintenance

The summary uses the tracked project README, architecture/feature guides and Git commits through the evidence snapshot above. The companion [timeline](feature-timeline.md) provides a concise, dated milestone list; dates describe repository evidence, not releases or the first time a capability ever existed. Prefer code and feature-specific guides when a historical planning document conflicts with implemented behavior. Keep the two files aligned when extending the snapshot.
