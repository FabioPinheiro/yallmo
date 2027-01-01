# Plans and delivery status

Unfinished proposals stay here. Implemented plan and execution records are retired to
[`lixo/completed/`](../lixo/completed/README.md), including records with pending acceptance or known defects.
Remaining managed-history, blob-storage and SDLC work is tracked in [TODO.md](../TODO.md).
Retiring a plan does **not** close its defects or certify manual acceptance, security or connected-client parity.
Current behavior belongs in the user and architecture guides, not historical task boards.
`lixo/` is ignored by Git; its records are local reference material, not a versioned archive.

## Active plans and proposals

| Plan | Disposition |
| --- | --- |
| [Graph Explorer](GRAPH_EXPLORER_PLAN.md#restart-here) | The read-only `#/graph-explorer` route is implemented and verified through 7.6a/b; not deployed. Next: 7.6 **Find** (reviewed, not implemented), then the 7.7 code/example cleanup gate before Phase 8 release QA. |
| [OpenAI usage persistence and cache UI](OPENAI_USAGE_IMPLEMENTATION_PLAN.md) | Phase 1 implemented. [Behavior/UI reference](OPENAI_PROMPT_CACHE_AND_USAGE.md). |
| [Scalamode backend parity](tools/SCALAMODE-BACKEND-PARITY-PLAN.md) | Implemented in working tree; independent code-level review accepted after transport-ordering fixes. Minimum-Node and opt-in production-route tests passed. Deployment/manual acceptance, complete selected-agent runtime matrix and broad-core SDLC failures remain open. |
| [Debug by message ID](transcriber/DEBUG_BY_MESSAGE_ID_PLAN.md) | Future work. `/debug message <hash>` is not implemented; connected `/debug request` is a different delivered feature. |
| [Local TTS: remaining work](tts/REMAINING_PLAN.md) | [Web Harness Read and Auto-read](../web-harness/README-WEB-HARNESS.md#read-messages-aloud) and [saved TtsAgent audio](../server/PROTOCOL.md#local-speech-optional) implemented. Remaining: Web recovery and touch targets, standalone Buddy playback, shared contract checks and migration verification for affected stores. |
| [Nemotron / Parakeet dictation evaluation](transcriber/NEMOTRON_PARAKEET_EVALUATION_PLAN.md) | Unimplemented proposal. Revisit the baseline before testing Parakeet: Unified is now the default. |
| [MCP / UTCP architecture and roadmap](tools/MCP_UTCP_IMPLEMENTATION_PLAN.md) | Reviewed proposal; MCP Streamable HTTP only (no stdio), restricted UTCP HTTP/JSON, optional MCP publication later. UTCP-backed MCP integration is an explicit implementation choice, not universal compatibility. No implementation yet. |
| [Skill RAG search implementation](future-plan/Skill-retrieval-and-remote-onnx.md) | Planned; model-callable `searchSkills` over authorized ONNX/in-memory skill indexes, with canonical `readSkill` references. Ordered local delivery phases; Docker retrieval remains future work. |
| [Research sub-agent and web search](../core/shared/src/main/scala/fmgp/yallmo/tool/WEB_SEARCH_PLAN.md) | Proposed; the research child and search service/tool are not implemented. |
| [Pi runner](../core/src/main/scala/fmgp/yallmo/provider/pi/PI_DEV_PROVIDER_PLAN.md) | TODO placeholder, not a completed delivery. |
| [SSH remote workspace](tools/TOOL-SSH.md) | Proposed architecture; routed workspace/controller implementation remains open. |
| [System One in the REPL](system_one/SYSTEM_ONE_IN_REPL.md) | Reviewed proposal; `/so run` and the modal request builder are not implemented. |
| [System One orchestration](system_one/ORCHESTRATION_RESEARCH.md) | Research/proposal; the decision-model foundation exists, but the closed worker registry/selector is not delivered. |
| [OpenAI Decisions API](../model/shared/src/main/scala/fmgp/yallmo/model/som/Support-OpenAI-Decisions-API.md) | Research placeholder, not an implemented integration. |

## Implementation and research references kept in place

User identity is implemented with explicit owned actors; see the [wire contract](../server/PROTOCOL.md#connection-and-capabilities).
Authentication remains separate.

These are still useful reference documents, not active execution boards:

- [Scala script tool](tools/TOOL-SCALA-SCRIPT.md): implemented `ScalamodeTool`/`ScalaExecutor` and matching suites. OS/container sandboxing is explicitly future work, not delivered protection.
- [Jev API research](system_one/JEV_API_RESEARCH.md): the initial `SOMProvider`/`JevHttpProvider`/`SystemOneDecisionAgent` foundation is implemented. Keep the research because routing and Laya experiments remain proposals; use the [System One overview](system_one/System_One_Overview.md) for today's API.
- [Scala Metals](tools/TOOL-SCALA-METALS.md): integration research, not a completed tool.

## Open follow-ups from archived deliveries

### Interrupted tool calls and session recovery

The [recovery contract](../server/PROTOCOL.md#historical-tool-recovery) requires confirmation before a rewind. Moving the head pauses the session without replaying tools or undoing external effects.

- [ ] Show an inline explanation in Chat when an invalid exchange or failed history check disables Send. Verify the explanation is visible without pressing Enter and that no recovery action is offered.
- [ ] Test a competing head change during live cleanup. Reopen storage and verify the gap remains detectable without attaching results to the competing branch.
- [ ] Cancel at the result-append boundary and verify the original exit and exactly one output per accepted call when cleanup succeeds.

### Connected REPL integration

The client-only startup cutover and `/debug request` transport are delivered; see the
[archived plan and handoff](../lixo/completed/README.md#client-only-repl).
The [REPL guide](REPL.md) and [server guide](../server/README.md) own the current runtime/security contract.

- [ ] Integrate remote `/tools`, richer agent information, terminal provider creation/editing, voice/TTS, human interactions and remaining diagnostics (`/debug print|export`). Preserve the existing implementations/tests until parity is decided; do not restore a local startup fallback.
- [ ] Resolve retained legacy voice test failures. The archived request-debug handoff records **231/237 REPL tests passing, six voice failures**; this is historical evidence, not a new test result or a green full-suite claim.
- [ ] Perform a real-provider, separate-process terminal smoke test; fake-provider/socket coverage is not provider acceptance.
- [ ] Decide compatibility-code retirement only after feature-parity review. Authentication and run-management/status/cancellation APIs remain separate work; the current deployment requires trusted access.

### Voice/browser manual acceptance

The embedded browser-audio and transcriber implementations passed their recorded automated/review gates.
Their legacy backends are retained, but the standalone browser setup page has been removed and the client-only CLI
does not enable them remotely. Earlier passing suites do not supersede the later voice failures above.

- [ ] Verify real JVM and browser microphones, intelligible configured-provider transcription, audible browser/OS TTS, and actual UI/storage/debug output.
- [ ] Verify cancellation, consecutive recordings, chat-agent switching, disabled voice and draft/cursor preservation without auto-submission.
- [ ] For any future terminal browser-audio replacement, verify permissions/device changes, background/re-enable behavior and disconnection. The former setup page and its manual checklist have been removed.

The old inline/redacted-audio design is superseded by [blob storage](../lixo/completed/orchestration/ATTACHMENTS_AND_BLOB_STORAGE_PLAN.md).
Recordings are retained as blobs; message hashes have no audio exception. Multi-step session/audio/transcript
retention is not transactional, and the blob append defect tracked in [TODO.md](../TODO.md#follow-ups-from-retired-plans) remains open.

## Retired records

- Tool exchange recovery plan (`TOOL_EXCHANGE_RECOVERY_PLAN.md`); [follow-ups](#interrupted-tool-calls-and-session-recovery) remain open.
- Conversation graph push-update plan.
- User identity plan.
- Initial SDLC design/delivery plan; deferred extensions remain in `TODO.md`.
- Managed history/rebase plan and acceptance procedure; acceptance remains pending.
- Attachments/blob-storage plan; the failed-message-append defect remains open.
- Browser STT/TTS design and execution plans.
- Transcriber-as-agent design and execution plans.
- Client-only REPL startup plan and continuation handoff, including delivered request diagnostics.

See the [archive index](../lixo/completed/README.md) for delivery evidence and links. Historical checklists/logs are
preserved; source names, security assumptions, dependency versions and `/tmp` artifact paths there may be stale.
