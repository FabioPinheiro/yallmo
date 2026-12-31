---
name: yallmo-guide
description: "Yallmo's self-knowledge and architecture guide. Use when explaining, discussing, designing, or modifying Yallmo. Covers its glossary, conceptual boundaries, architecture, capabilities, internal behavior, and design decisions. Distinguishes implemented behavior from planned concepts."
---

# Yallmo glossary

See [Yallmo Glossary](yallmo-glossary.md):
- Agent
- Directive
- Profile
- Tool
- Function
- Skill
- Resource (planned)
- Provider
- Memory

## Keep up to date

It's very important to update this documentation / skill when:
- Adding new term or refining the Glossary definition.
- Changing and create logic flows or making important structural/architecture decisions that is necessary for the understanding of the application.

## Context management

- [Messages and OpenAI request mappings](messages.md): all Yallmo payloads, transcript roles, and how Chat Completions and Codex Responses handle each one.
- [Context Flow Patterns](context-flow-patterns.md): ways to control what reaches the model and when.
- [Context optimization heuristics](context-optimization-heuristics.md) **(proposed, not implemented)**: limiting growth, compacting context, and deciding when changing the available skills is worth a prompt-cache miss.
- [Lifetimes](lifetimes.md): application-owned resources, persisted accepted conversation ancestry, and recorded per-invocation destinations.




## Architecture decisions

- [Workspaces](workspaces.md) **(SSH Bash and conversation controls implemented; SFTP/file/Git adapters planned)**: portable workspace context and invocation seam, configured local filesystem roots (cwd relocation deferred to V2), inherited or restricted tool access, persisted accepted-ancestry selection, recorded-call routing, application-scoped lazy SSH machine cache, fail-closed remote file/Git functions, status snapshots and no command replay.

## Related implementation documentation

- [BloodCode, Scalamode and WASM Apps](modecode.md): execution targets, tool outputs, stored builds and browser execution.

- [How to run](how-to-run.md): server/frontend build, REPL, and SBX's no-Docker systemd setup (root bootstrap; native agent user-unit commands).
- [Config providers secrets in sbx](config-providers-in-sbx): Config providers secrets in sbx
- [SSH access](ssh.md): dedicated Mac key setup for `rpi3`, public-key authorization, agent loading, and Docker `sbx` native agent-forwarding configuration without copying private keys into the sandbox.

- [Agent types and execution flows](agents-types.md): agent overview, concise program/logic descriptions, configuration availability, and shared execution boundaries.
- [RPC methods and web-page usage](rpc-methods.md): complete protocol inventory and the methods each page uses and why. This records implementation behavior, separately from the conceptual definitions above.

- [Digital fabrication](../digital-fabrication/SKILL.md): load the `digital-fabrication` skill for workshop machine profiles, design workflows and exporters. It is separate from the optional Docker SBX Blender dependencies.

- [Local TTS — Piper and Kokoro](../../../docker/tts/README-TTS.md): `fmgp.yallmo.tts.TtsService.default` resolves the first entry in the ordered `tts` list and synthesizes complete WAV `AudioClip`s on demand. This JVM service is separate from ASAR cloud speech. [Two independent TTS paths](../../../server/PROTOCOL.md#local-speech-optional) are implemented: manual Web Harness Read and opted-in local Auto-read prepare/segment visible text once on the client and call operator-only `speech.synthesize` with an advertised opaque `voiceId`, receiving bounded WAV bytes inline without message/session/blob persistence. `SpeechQueue` starts playback immediately, then synthesizes sequentially with one request in flight per read. It reserves 90 seconds per request against a three-minute pending buffer excluding the playing clip, with additional byte/item caps and cleanup on cancellation. An explicitly configured `TtsAgent` accepts `User(text)` through ordinary `agents.invoke`, or synthesizes only the final User/Assistant text in session turns (`turn.submit`), ignoring earlier history without deleting it. It persists the input, child `AudioAttachment` and generated WAV; orchestration stores generated blobs before publishing their referencing messages. Its singular `providerId` and `config.voice` are independent of `tts`. Legacy speech records must be cleaned offline before deploying the payload removal; no startup cleanup. Optional `users.<name>.defaultTTS` seeds Web Harness Read and Auto-read through `initialize.defaultTTS`: `providerId: browser` or no provider uses browser speech; a local provider selects its first entry in `tts` unless an explicit matching `voice` is supplied. The server resolves this selection to an opaque voice ID. `autoRead` defaults to false within the block. Local Auto-read reads only new successful replies in the visible active chat; consent is in-memory, separate from the saved browser preference and cleared on voice changes/reconnect. Standalone Buddy now implements direct local Piper/Kokoro discovery and synthesis, AX-selected-text reading (default ⌥⌘R, configurable to ⌥⌘T/S), explicit clipboard reading, a nonactivating sentence player, and listen-and-repeat practice. Kokoro discovery prefers `af_heart`. Buddy 0.3.0 overlaps playback with one sequential background synthesis producer, bounding pending audio to three minutes with worst-case 90-second request reservations and additional byte/item caps; cancellation/navigation discards the queue. It needs no Yallmo server: selections/reference text/audio stay in memory, and practice recognition bypasses ordinary typing, clipboard and history outputs. Native build, permissions, playback/cancellation and cross-client fixture acceptance remain unverified; see [Buddy's Teacher workflow](../../../yallmo-buddy/README-yallmo-buddy.md#read-aloud-teacher-select--listen--repeat) and [remaining TTS verification](../../../docs/tts/REMAINING_PLAN.md).

### Web Harness

- [Harness Website Map](web-harness-site-map-and-layout.md)
- [Harness Internal State](web-harness-state.md)

## Additional web clients

- [Fábio Pinheiro website (Skill fabiopinheiro-portfolio)]: user-reviewed architecture and flows for the Vite-served portfolio website and its authenticated session-backed conversation, temporarily built in this repository.
- [ASAR]: TODO link to the project

## PLANS

- [Resources and multimodal messages: plan and open questions](resources-and-multimodal-messages/README.md) **(draft, not implemented)**: [typed ResourceId, content mutability and ResourceService](resources-and-multimodal-messages/resources.md), [inline `$Ref(...)` mentions](resources-and-multimodal-messages/inline-references.md), [references, automatic attachments and OpenAI mappings](resources-and-multimodal-messages/multimodal-messages.md), and future [pipes and sockets for agents and Scalamode](resources-and-multimodal-messages/open-questions/pipes-and-sockets.md).

- [Blender kit and visual feedback](kit-blender-plan.md): optional Docker SBX `kit-blender` provides headless rendering, preview and embroidery dependencies; Yallmo `viewImage` and `viewVideo` for agent review are still proposed.


When create architectural plan for Yallmo.

- The goal Should have Title goal.
- It should be easy to identify/Measure if the goal was achieved.
- Unreview plan should not be documented step by step. The user NEEDS to prove the plan.
- We can document the intention of the USER. On each phase we can review the USER intention and the setp by setp still match.
