# Yallmo — feature timeline

Major milestones from Git history, with at most one entry per day. Dates are commit author dates, not release dates; minor fixes, refactors and UI polish are omitted.

The available history starts with “Yallmo V2”, not the original project's creation. Source: [repository](https://github.com/FabioPinheiro/yallmo), through `b75ebda` (2026-12-18). See the [project summary](README.md) for architecture, evidence and limitations.

## October 2026

| Date | Milestone |
| --- | --- |
| 2026-10-05 | V2 baseline: Scala/ZIO agent loop, providers, tools, REPL, storage, local RAG and text-to-speech. |
| 2026-10-16 | Interactive ChatGPT subscription login. |
| 2026-10-18 | Agent/provider configuration and browser microphone/TTS support. |
| 2026-10-20 | Voice transcription became a first-class agent. |
| 2026-10-21 | Audio attachments stored as referenced blobs. |
| 2026-10-22 | Durable submissions, compiler-restricted Scala execution and rooted filesystem APIs. |
| 2026-10-23 | Server/browser architecture with WebSocket JSON-RPC and shared JVM/Scala.js modules. |
| 2026-10-25 | Server-owned execution with a connected terminal REPL. |
| 2026-10-26 | Interactive agent chat and a career-coaching agent. |
| 2026-10-27 | Browser dictation, blob uploads and shared browser/terminal controls. |
| 2026-10-28 | Scalamode playground and direct agent invocation. |
| 2026-10-29 | Standalone typed RPC with domain errors and backpressured streams. |
| 2026-10-30 | Scalamode filesystem access through scoped RPC; unsafe dynamic-execution experiment removed. |
| 2026-10-31 | YAML configuration, ZIO evaluation in Scalamode and incremental transcript persistence. |

## November 2026

| Date | Milestone |
| --- | --- |
| 2026-11-04 | Managed conversation history and immutable rebasing. |
| 2026-11-05 | Structured SDLC planning tools, live provider login and Mermaid diagrams. |
| 2026-11-06 | Interactive conversation DAG with branch replies and live WebSocket updates. |
| 2026-11-07 | Live orchestration messages streamed into Chat. |
| 2026-11-08 | Multi-architecture runtime and development Docker images. |
| 2026-11-09 | Composable Yallmo, Pi and shell sandbox kits. |
| 2026-11-16 | Agent-owned tool bindings and compiled Scalamode services. |
| 2026-11-18 | Authenticated web sessions and incremental Scala.js linking. |
| 2026-11-19 | Unified JVM/Node Scalamode service execution. |
| 2026-11-23 | Authorized, on-demand skill loading. |
| 2026-11-24 | Skill-inspection APIs and a browser skill explorer. |
| 2026-11-25 | UTPC gateway for discovering and calling schema-defined HTTP APIs. |
| 2026-11-28 | Optional unrestricted JVM execution in Scalamode, separate from restricted mode. |
| 2026-11-30 | Local streaming dictation with sherpa-onnx and the native macOS YallmoBuddy companion. |

## December 2026

| Date | Milestone |
| --- | --- |
| 2026-12-01 | Disconnected-turn recovery without replaying submissions. |
| 2026-12-03 | Message contents loaded on demand. |
| 2026-12-06 | Context-aware semantic skill search using local ONNX embeddings. |
| 2026-12-09 | Conversation archiving, global debug controls and responsive navigation. |
| 2026-12-10 | Persisted per-message inference usage. |
| 2026-12-11 | Session-scoped prompt caching and inference diagnostics. |
| 2026-12-13 | Agent-first portfolio client backed by scoped experience skills. |
| 2026-12-14 | Retry/continue/regenerate from saved history; Metals MCP exposed through MCPFS in the sandbox. |
| 2026-12-15 | Native user-systemd management inside the sandbox. |
| 2026-12-16 | Compact chat view and simpler conversation/skill navigation. |
| 2026-12-17 | Sandboxed Mermaid rendering and idle WebSocket keepalives. |
| 2026-12-18 | History-selected SSH workspaces for remote Bash, without automatic command replay or local fallback. |
