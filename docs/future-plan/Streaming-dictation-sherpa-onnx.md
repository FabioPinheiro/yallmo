# Live dictation through a configurable sherpa-onnx provider

> **Agent-owned configuration:** live transcription is encapsulated in `StreamingTranscriberAgent`, configured as
> `agents.Transcriber-SherpaOnnx` with provider `sherpa-onnx`. Language/retention live in that agent's `config`.
> The browser's batch agent is renamed `Transcriber-Gemma4`. `audio.start` explicitly selects an agent ID;
> initialize advertises per-agent defaults, and the streaming agent is not a chat-turn program.


Status: source implemented and reviewed; core-provider and real-browser integration against the reachable host engine
now pass. **Not fully accepted** for real Mac microphone/device behavior or same-recording mixed-language quality.
SBX-local Docker image build, independent host image inspection/restart, and resource measurements remain unverified.
This is the approved plan plus historical checkpoints and the follow-up verification below; not every gate has passed.

### Latest language requirement

The desired bilingual behavior is **English and Portuguese (Portugal) in the same recording**, without manually
switching language between recordings. Separate English/Portuguese modes, or an Auto option that merely detects
one language, do not establish this requirement. Same-recording mixed-language recognition has not been verified.

Until representative mixed English/European-Portuguese audio passes acceptance, **English is the supported fallback**
(`agents.Transcriber-SherpaOnnx.config.language: en`). Existing Portuguese/Auto implementation paths are experimental, not accepted bilingual
support. The language-selector work below is not a substitute for this gate; product presentation must not imply it
satisfies simultaneous-language support. Do not silently change the model to the smaller English baseline merely to
select English. Add a mixed-language test, including within-sentence switching and European Portuguese speakers,
before enabling/claiming bilingual support.

### Implementation checkpoint (2026-11-30)

- Phases 1–6 have additive source paths in model/core/protocol/server/web-harness and the standalone engine directory.
  Existing batch recording/public DSP behavior is preserved. No new Scala module or JNI dependency was added.
- `AudioSegmentId` (model) and `AudioRecordingId` (protocol) are separate opaque canonical UUID strings with validated
  codecs following BlobId conventions. Segments keep identity through partial revisions/final; sequence numbers remain
  numeric ordering, not identities. `AudioStreamFormat` avoids colliding with the existing batch `AudioFormat`.
- `persistAudio` defaults to false; configured retention commits only after explicit provider completion. The 16 full
  recording reservations total 15,360,000 PCM bytes. Input/event/socket queues and browser credits are bounded; overflow
  fails explicitly. Partials are bounded rather than coalesced. Storage preparation/response-wait deadlines are 15/10 seconds, **not physical commit deadlines**.
  Up to four application-owned commits retain identity, staging and their original PCM reservation until definitive
  cleanup. Publication and Begin/Read storage calls no longer hold the upload-registry permit. A timed-out or ambiguous
  publication returns `Uncertain(blobId)` with usable transcript; no replay/ID reuse/rollback is implied. Connection
  cleanup no longer waits for the commit; application shutdown may still wait indefinitely for uninterruptible I/O.
- Focused transport (9), live service/RPC (14), actual-uploader/storage (5), protocol (41 on each JVM/JS), and browser
  model suites (including 6 live-model tests) pass, as do real-worklet-code/DSP/frontend JS (99) and retained browser
  bridge/prototype (32) tests. Model audio tests pass
  on JVM/JS (3 each); legacy blob lifecycle suites pass (32 JVM tests). Affected server RPC/WebSocket/logging/provider-catalog
  regressions passed in the implementation checkpoint; affected RPC/WebSocket suites pass again (41), as do logging
  regressions (11) and shared Scala.js blob lifecycle tests (15). Shared coreJS compiles,
  the web app links, and the REPL compiles. Changed Scala sources were formatted with scalafmt 3.11.4; diff checks pass.
  RPC tests exercise concurrent orchestration/audio notifications, without invoking a chat agent. Full native-browser
  synthetic-MediaStream automation was not performed. A pinned opt-in Playwright harness now exists under
  `web-harness/vite/e2e/live-audio.spec.js`, covering real worklet/RPC/provider/engine, concurrent chat/subscriptions,
  exact retained WAV and cancel. Discovery passes; actual execution remains an outstanding container/browser gate.
- Core → **native SBX** Nemotron protocol 1 was exercised with English (265,856 PCM bytes, 82 partials before EOF,
  3 finals, 9,421 ms total) and Portuguese (225,288 bytes, 70 partials before EOF, 1 final, 7,597 ms total). Input was paced
  at 100 ms per 3,200-byte chunk; Portuguese was synthetic speech resampled from 22,050 Hz. These are total workflow
  times, including input pacing/initial silence, **not word latency or accuracy claims**. Native Python 3.14 used
  sherpa 2.0.3 / websockets 12.0 / numpy 2.5.5; this differs from the image's pinned Python 3.11 / numpy 2.2.6 environment.
  The temporary native engine was stopped after testing. No container/image identity exists.
- Phase 0 bounded provisioning stopped conclusively: SBX Linux aarch64 uid 1000 has no Docker CLI/socket/sudo; official
  Docker 28.5.1 rootlesskit reports no subordinate UID ranges for `agent`, and mapping helpers are absent. No host daemon,
  elevated privileges, mapping edits or network-policy bypass was used. Operator prerequisite: permitted **SBX-local**
  Docker, or standard rootless UID/GID ranges and helpers provisioned externally. Do not repeat unsafe setup attempts.
- Phases 0/7 actual-container gates remain **blocked**, not replaced by native tests. Outstanding acceptance includes
  real image isolated/offline build/run/non-root/architecture, English/Portuguese through container, restart/loss/slow
  consumers, actual browser→RPC→container, CPU/RAM/end-to-end latency, retained playback, and real Mac microphone/device
  and recognition-quality checks. Actual-uploader tests now gate filesystem publication across the response deadline and disconnect, prove registry
  progress/reservation transfer, and reconcile late success/failure. Real-device playback/pathological-I/O acceptance
  remains outstanding.

Permanent usage/contract documentation: `docker/sherpa-onnx/README.md`, `server/PROTOCOL.md`,
`server/README-SERVER.md`, `web-harness/README.md`, `docs/CLIENT_CONTROLS.md`, `docs/CONFIG_AGENT_PROVIDER.md`.


## 1. Agreed design

- Put `LlmProviderAudioStreaming` and provider-neutral streaming audio types in **model**, alongside `LlmProviderAudio`. A streaming-audio capability does not require text-generation support.
- Implement **SherpaOnnxProvider** in **core/JVM**. It connects to a configured WebSocket endpoint.
- Package the recognition process independently under **docker/sherpa-onnx**. This replaces/promotes the former recognition experiment; it is not a new sbt module.
- Keep Python plus the sherpa-onnx bindings initially. No Java/JNI dependency enters Yallmo's JVM. The engine's implementation language remains private to its network interface.
- Build and run an actual engine image inside SBX, then test Yallmo against that container. A native Python test does not count as Docker acceptance.
- Support deploying the same container on another machine without changing the provider interface or browser implementation.
- Reuse the existing authenticated **/rpc** WebSocket, adding speech requests and transient speech notifications.
- Add a **new** streaming capture/state/preview path. Preserve the existing batch `VoiceRecorder` / `VoiceTransfer` / `VoiceModel` behavior.
- Forward audio while recording, buffer a bounded recording in server memory, and persist audio only after successful finalization when retention is enabled.
- Show live text as a preview; insert the completed transcript into the originating draft using the existing safe cursor/version rules. Never send a chat turn automatically.

The provider's input is audio; its output is transcription events/text, not synthesized audio. TTS is outside this change.

## 2. Architecture and ownership

```text
Browser
  new AudioWorklet capture -> bounded PCM chunks
       | audio requests over existing /rpc
       v
Yallmo server
  authentication + connection-owned live recording
  ordered admission -> RAM recording buffer -> bounded provider input
       |                                      |
       |                                core: SherpaOnnxProvider
       |                                      | WebSocket
       |                                      v
       |                                standalone sherpa container
       |                                loaded model + per-recording stream
       |                                      |
       +--- audio.update notifications <-----+
       |
       +--- after finalization: existing blob storage
```

The provider owns engine transport, wire validation, input/output concurrency, and cleanup. It does not own browser identities, RPC subscriptions, draft editing, blob storage, or chat history.

A server live-recording module owns connection authorization, duration/memory limits, chunk ordering, provider execution scope, event delivery, and optional persistence. It must be distinct from ordinary chat invocation lifetime: live recognition is cancelled on browser connection loss rather than continuing as a detached agent invocation.

The engine owns model loading and inference. It does not import Yallmo code, serve Yallmo assets, or persist recordings. Standalone deployment must build from its own directory.

## 3. Delivery order and gates

### Phase 0 — establish actual Docker access in SBX

1. Inspect architecture, available Docker CLI, daemon access, and container networking.
2. Use/provision the permitted SBX Docker setup and prove `docker version` / `docker info` work. Do not silently switch to the operator's host Docker daemon or call a native Python process a container test.
3. Record how the Yallmo server reaches ports published by the nested daemon. Verify the route with an actual request.
4. If Docker access/capabilities cannot be established, report that execution blocker explicitly; continue only with clearly labeled non-container checks where useful.

Planning-time observation: this session currently exposes neither a `docker` command nor `/var/run/docker.sock` / `/run/docker.sock`. This is an execution prerequisite to resolve, not a reason to change the agreed deployment architecture.

### Phase 1 — promote the standalone recognition image and formalize its interface

Create `docker/sherpa-onnx/` containing:

- `Dockerfile`, pinned Python requirements, model preparation/download code.
- A standalone streaming server, protocol documentation, contract fixtures, and tests.
- A README with build/run, model choice, readiness, limits, remote deployment, and troubleshooting instructions.
- Narrow build context/ignore rules; no dependency on a Yallmo build or `browser-STT-TTS/vosk.html`.

Retain the tested models:

- Default: `sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11`.
- Optional smaller English baseline: `sherpa-onnx-streaming-zipformer-en-2023-06-26`.

Keep checksum verification and explicit model/dependency versions. Load the model once per process; create a recognition stream per recording. The default model supports the exposed choices `en`, `pt-PT`, and `auto`. Automatic detection is not a promised code-switching guarantee. Vocabulary hints remain explicitly unsupported for the multilingual profile until a separate verified tokenizer integration exists; the English profile may continue to support them.

Define a versioned engine protocol rather than treating the current Vosk-like experiment as a stable standard:

- HTTP operational readiness information with model identifier, protocol version, and model readiness. This is not a Yallmo capability-discovery interface.
- No provider capabilities method, `TranscriptionCapabilities` type, or `audio.capabilities` RPC in v1. Start validates the requested language/format/hints; Ready confirms acceptance, loaded model, and agreed format/limits.
- WebSocket `/stream`: initial configuration, a Ready response, binary little-endian PCM16 audio, and explicit Finish.
- Responses distinguish partial text, finalized segment, completed recording, and structured error. Include segment identity and monotonic update identity; a partial replaces text, never appends blindly.
- Normal EOF drains accepted audio, flushes model lookahead, emits the remaining final segment if applicable, and emits an explicit Completed marker. Socket close alone is not successful completion.
- Closing/cancelling releases the recognition stream and admission slot. A running native decode may finish its current operation; cancellation must not publish late results or leave its resource ownership ambiguous.
- Enforce message bounds, idle/setup/finalization deadlines, format/language validation, and bounded inference admission. Initially admit one active recording per engine process and reject additional work as Busy rather than growing a queue.
- Do not log audio, transcripts, vocabulary hints, bearer tokens, or raw protocol envelopes. Operational logs may contain bounded identifiers, counts, timings, and failure categories.

Use the existing Python wrapper as the starting point. Use an upstream server instead only if its verified interface satisfies the same language, completion, and lifecycle contract; do not remove required behavior merely to avoid a small wrapper.

Run as non-root. No package installation/model downloads at runtime. A loopback-published port is the default local deployment. For remote deployment, support server-to-server authentication and document TLS termination or a trusted encrypted private network. Credentials come from environment/secret configuration, never browser parameters or an image layer.

**Gate:** actual image built in SBX, readiness observed, binary audio produces partial/final/completed messages, cancellation frees capacity, and a second client gets an explicit Busy response.

### Phase 2 — provider-neutral interface in model

Add the capability and audio types under `model/shared/src/main/scala/fmgp/yallmo/model/llm/`, alongside `LlmProviderAudio`:

- `LlmProviderAudioStreaming`.
- `AudioStreamConfig` and validated language/audio-format values.
- `AudioChunk` carrying bounded audio bytes, not base64 or blob references.
- `AudioStreamEvent` as below.
- Audio-stream failures in `model/shared/src/main/scala/fmgp/yallmo/model/YallmoError.scala`, not a separate transcription/speech error hierarchy.

Implemented interface and illustrative output types:

```scala
trait LlmProviderAudioStreaming {
  def inferenceWithAudioStream(
      config: AudioStreamConfig,
      audio: ZStream[Any, YallmoError, AudioChunk]
  ): ZStream[Any, YallmoError, AudioStreamEvent]
}

enum AudioStreamEvent {
  case Started(model: String)
  case TextPartial(segmentId: AudioSegmentId, text: String)
  case TextFinal(segmentId: AudioSegmentId, text: String)
  case Completed
}
```

`TextPartial` replaces the provisional text of its segment; it is not an append-only token delta. `TextFinal` commits one segment once. `Completed` means all accepted audio has been processed, not that storage or draft insertion has completed. The first implementation consumes audio and emits text; generated audio/TTS and general realtime multimodal conversations are not added speculatively.

Provider failures use the ZIO error channel, not a duplicate Failed event. Add narrowly scoped expected cases in `YallmoError`, e.g. `AudioStreamBusy`, `AudioStreamTimedOut(stage)`, and `AudioStreamFailed(message)`, and reuse `InvalidConfig`, `AuthenticationFailure`, and `ProtocolFailure` where appropriate. Messages must be sanitized. Cancellation is interruption plus resource cleanup, not a promise to emit another provider event after interruption.

No capabilities method is necessary. Provider construction/catalog lookup remain inert; readiness and option validation occur when opening the stream. Configured UI defaults and clear Start rejection are sufficient initially. Dynamic language/hotword discovery can be added later if needed.

Specify these invariants in Scaladoc and tests:

- Input completion means Finish, not Cancel. Output completion requires validated engine completion.
- Output interruption cancels input consumption and releases transport resources.
- Input failures are not converted into successful EOF.
- Partial text revises the current segment. A final segment is committed once; a final segment is not recording completion.
- No automatic replay, reconnect/resume, translation, storage, or implicit chat-message creation.
- PCM16 mono 16 kHz is the first supported format. Keep both format and byte bounds explicit rather than accepting arbitrary media containers.

The existing model module already depends on ZIO and ZIO Streams. No new Scala module, Python/JNI dependency, HTTP client, or engine-specific wire codec belongs in model.

### Phase 3 — configurable provider implementation in core

Add `core/jvm/src/main/scala/fmgp/yallmo/provider/sherpa/SherpaOnnxProvider.scala`, with private engine wire codecs nearby.

Implementation responsibilities:

- Capture the application-owned ZIO HTTP client through construction/layer wiring.
- Validate the configured endpoint and optional credentials without contacting the endpoint during construction.
- Acquire one WebSocket per transcription stream with scoped cleanup.
- Validate protocol version and the Ready acceptance of language/format before sending audio; there is no capabilities preflight call.
- Consume audio and receive transcript events concurrently using bounded queues; never collect the audio stream or all result events.
- Forward normal input completion as Finish. Drain valid final messages and require Completed within a deadline.
- Convert structured engine errors, protocol errors, premature closure, connection failures, and timeouts into expected `YallmoError` values. Sanitized errors must not expose request bodies or credentials.
- On interruption or failure, interrupt sibling work and close the socket. Do not leave sender/receiver fibers running.

Add `ProviderConfig.SherpaOnnx` in `core/shared/.../config/ProviderConfig.scala`. Initial configurable values: endpoint, optional authentication token, and bounded connection/finalization timeout settings. Use the existing `${ENV_NAME}` substitution facility; preserve unresolved references when editing config files and redact token-bearing values in display/logging.

Configure a `StreamingTranscriberAgent` under `agents`; keep the connection definition under `providers`:

```yaml
providers:
  sherpa-onnx:
    providerType: SherpaOnnx
    endpoint: ws://127.0.0.1:6006/stream

agents:
  Transcriber-SherpaOnnx:
    agentType: StreamingTranscriberAgent
    providerIds: [sherpa-onnx]
    capabilities:
      tools: []
      skills: []
    config:
      language: en
      persistAudio: false
```

The agent-owned settings are implemented. Without a configured streaming agent, no live control is offered.
The separate batch dictation path uses `Transcriber-Gemma4`.

The address depends on topology: SBX loopback for a nested daemon publishing there; `ws://sherpa:6006/stream` for peer containers on a named Docker network; a secured configured address for another machine. Never infer that two containers share localhost.

Extend existing provider resolution minimally:

- `AgentCatalog` currently caches/returns `LlmProvider | SOMProvider`, and `initializeProvider` currently returns `LlmProvider`. Extend these capability selections to include `LlmProviderAudioStreaming`, with a focused typed lookup for streaming audio.
- Do not make Sherpa pretend to implement text generation or tool calls. Text-agent selection of a speech-only provider must produce a clear configuration/capability error.
- Update exhaustive `ProviderConfig` matches, credential-safe provider administration/listing projections, and affected tests/UI display handling. No generic provider-registry rewrite is required.
- Keep configuration snapshots and lazy initialization conventions intact; do not mutate existing providers when unrelated files change.

**Gate:** a core provider streams against the actual SBX container; fake-engine tests cover malformed responses, premature close, invalid sequence/segment transitions, Busy, unsupported language, auth rejection, slow consumers, cancellation, and finalization timeout.

### Phase 4 — connection-owned live recording and RPC

Add a server application module such as `server/.../application/LiveAudioService.scala`, composed through the existing application/execution-service wiring. Its lifecycle is scoped to a browser connection, not to the detached chat execution scope.

Reuse `/rpc` with new typed protocol definitions in `protocol/.../YallmoProtocol.scala`:

- `audio.start`: language and client nonce, returning a server-generated recording ID and negotiated limits after provider acceptance; unsupported options fail explicitly.
- `audio.append`: recording ID, sequence number, `dataBase64`; acknowledges next expected sequence after bounded admission, not inference completion.
- `audio.finish`: recording ID and final sequence; acknowledges finalization admission quickly.
- `audio.cancel`: idempotent cancellation before persistence commit.
- `audio.update`: connection-owned transient events with recording ID, client nonce, update sequence, and the event below.

The RPC event includes recording/storage lifecycle, which does not belong in provider output:

```scala
enum AudioUpdate {
  case Started(model: String)
  case TextPartial(segmentId: AudioSegmentId, text: String)
  case TextFinal(segmentId: AudioSegmentId, text: String)
  case Persisting
  case Completed(transcript: String, storage: AudioStorageResult)
  case Cancelled
  case Failed(code: String, message: String)
}
```

`AudioStorageResult` distinguishes not requested, saved blob ID, definite pre-commit failure, and uncertain publication
with a stable blob ID for read-only reconciliation. Provider Completed starts optional persistence; it is not forwarded as a second recording Completed. RPC Completed is emitted once when the recording workflow has finished. RPC Failed is a sanitized projection of `YallmoError`, never serialization of a Throwable. IDs/notification sequence belong in the envelope, not provider types.

The client registers its nonce listener before Start, because updates may precede the Start response. A recording ID is not a conversation/session ID and is never sufficient authority on another connection.

Initial transport is JSON text/base64 because `WebSocketText` currently rejects binary frames. This preserves the existing endpoint/frame contract; it is still real streaming. At 16 kHz mono PCM16, 100 ms is 3,200 raw bytes, about 4.3 KB base64. Binary multiplexing is a future optimization, not part of this delivery.

Server state machine:

```text
Starting -> Recording -> Finalizing -> Persisting -> Completed
      \          \            \
       +----------+------------+-> Cancelled / Failed
```

Requirements:

- Start/append/finish/cancel require an initialized authenticated Operator and bind work to that exact connection.
- Reuse session revocation/logout cleanup. Disconnect, navigation-driven cancellation, timeout, and server shutdown release the input queue/provider stream and unfinished RAM buffer.
- Initially one live recording per connection; global memory reservation and engine capacity are explicit. The implemented starting budget is a 30-second recording limit, at most 960,000 PCM bytes per recording, and 16 MiB total PCM reservation. Bound transient copies as well; this is not an exact JVM heap guarantee.
- A bounded FIFO orders audio before the provider. Duplicate, missing, or out-of-order chunks fail clearly; do not silently drop or replay audio. Finish is accepted only after the declared final sequence was admitted.
- Keep RPC handlers short. Inference and finalization use owned fibers; no long-held connection state lock or per-chunk synchronous inference in an RPC handler.
- Server notifications share the existing serialized socket writer. Extend notification plumbing without replacing `events.subscribe` or persisting live preview events. Ensure chat and speech notifications coexist without loss/starvation.
- Coalesce obsolete partials where safe; never silently drop finalized segments or terminal events. Slow consumers must be bounded and fail explicitly, not retain an unlimited transcript/audio backlog.
- Add audio methods to initialized method advertisement only when configured. Configuration availability does not prove readiness; `audio.start` performs actual admission/readiness validation. No `audio.capabilities` method in v1.
- Existing RPC trace redaction covers `dataBase64`; extend tests/redaction to prevent preview text and new credential fields from leaking through trace/error paths.

### Phase 5 — end-of-recording persistence

Retain admitted PCM in the server recording buffer while simultaneously feeding the provider. Do not use a blob upload as the provider input and do not wait for persistence to begin inference.

On Finish:

1. Stop accepting new chunks and drain admitted audio.
2. Send provider EOF, receive final segment(s), require provider Completed.
3. If retention is enabled, construct a canonical PCM16 WAV from the exact buffered audio.
4. Use existing blob storage/finalization APIs. Only publish a blob ID after completion; abort failed/incomplete writes.
5. Emit the recording terminal outcome, with transcript and an explicit storage result: not requested, saved blob ID, or storage failure.
6. Release the RAM reservation and session resources.

Recognition and persistence errors are distinct. A storage failure must not discard a usable completed transcript. No automatic retry/replay or automatic chat submission occurs.

Cancel/disconnect before commit drops the buffer and cancels recognition. Persistence needs an explicit commit point: after commit starts, cancellation must not promise that the recording was deleted or never stored. A committed but unobserved blob may remain after disconnect; do not pretend this is a transactional rollback of storage and client delivery. Bound connection cleanup and response waiting, not uninterruptible physical filesystem I/O. Transfer admitted commits
into bounded application-owned slots with their retained byte reservations; return an explicit uncertain blob identity
on a wait deadline or ambiguous failure. Application shutdown still owns/waits for these commits and may stall on
pathological I/O. This is the supervisor-approved correction to the original hard commit-lifetime requirement.

No new durable chat session or fake Transcriber assistant message is needed for live preview. This change does not implement the separate blob-metadata/media-preview future plan or claim cross-store atomicity that current storage lacks.

### Phase 6 — additive browser capture and preview

Add streaming-specific files/classes, for example:

- `web-harness/vite/streaming-capture-worklet.js` and a small streaming browser adapter.
- `LiveVoiceRecorder.scala`, `LiveAudioClient.scala`, and `LiveVoiceModel.scala` in web-harness.
- A Live dictation control and preview in `ChatView.scala`, composed through the existing app lifecycle.

Keep current `VoiceRecorder`, `VoiceTransfer`, `VoiceModel`, legacy dictation keys, and retained REPL browser bridge working. Do not wire the prototype's deprecated ScriptProcessor into production.

Capture requirements:

- A user click owns AudioContext activation and microphone permission; no automatic recording or device access.
- Mono downmix and stateful anti-aliased resampling to 16 kHz, then emit approximately 100 ms PCM16 chunks. Retain only filter history and a bounded short queue in the browser, not the complete recording.
- New chunk-emitting resampling must have chunk-boundary/golden tests against the existing verified audio behavior. If sharing internals requires refactoring, preserve old public interfaces and byte-level expectations; otherwise leave the old path intact.
- Send one append request at a time initially, waiting for admission acknowledgement; bound pending captured audio to about one second. If the server/connection cannot keep up, stop with an explicit error rather than silently dropping samples.
- Stop flushes the last short chunk, waits for its acknowledgement, then sends Finish. Cancel closes capture and signals cancellation without EOF or replay.
- Deadline/late-permission cleanup, microphone unplug, pagehide/freeze/navigation, logout/disconnect, and stale callbacks are all tested. Tracks close immediately on Stop, not after recognition/storage completes.

UI requirements:

- Use Laminar/Airstream state for finalized segments plus the current partial, with visible connecting/listening/finalizing/persisting/error states.
- Offer configured language choices (initial multilingual setup: English, Portuguese/Portugal, Auto). `audio.start` must reject options the actual engine does not support. Keep hints disabled for the multilingual setup; the English setup may configure them. No runtime capabilities-discovery dependency is introduced.
- Partial revisions replace the provisional segment; final segments commit once. Ignore stale generation/recording IDs and duplicate event revisions.
- Preserve finalized preview text for explicit recovery on failure, without mislabeling it as a completed recording.
- On success, use the existing originating-conversation/cursor/version insertion rules. Never overwrite edits or insert into a newly selected conversation. Nothing is submitted automatically.
- Coordinate with TTS/blob playback and other capture paths: do not allow simultaneous old/new microphone recordings. Keep the new path separate and explicit; do not remap old shortcuts silently.

### Phase 7 — actual container integration and acceptance

Build and run inside SBX, using an image that has actually been built (not a presumed published placeholder):

```sh
docker build -t yallmo-sherpa-onnx:dev docker/sherpa-onnx

docker run --rm --name yallmo-sherpa-onnx \
  --cpus=2 --memory=2g \
  -p 127.0.0.1:6006:6006 \
  yallmo-sherpa-onnx:dev
```

Verify the daemon is the intended SBX daemon and document the server endpoint for the observed topology. The 2 GiB limit is an initial budget; detect/reveal OOM instead of claiming it is sufficient on all machines. Native ARM64 is required for the Apple Silicon-oriented test; no forced AMD64 emulation.

Acceptance sequence:

1. Build without relying on Yallmo source/assets outside `docker/sherpa-onnx`.
2. Observe readiness and exact model identity; confirm runtime works without model/package downloads.
3. Core provider -> container with prerecorded English and Portuguese: see partials before audio ends, final segments, Completed, normal cleanup.
4. Same tests with controlled slow input/output, concurrent admission, EOF, cancellation, invalid config, auth failure, connection loss, and container restart. A dropped connection must not be replayed automatically.
5. Browser -> existing /rpc -> core provider -> actual container. Use synthetic MediaStream for automation, preserving the real AudioWorklet, network provider, and container inference path.
6. Test chat subscriptions/requests concurrently with live audio and preview updates.
7. Test retained audio is byte-correct/playable, unavailable before storage completion, and not persisted after pre-commit cancellation; separately test persistence failure and disconnect during commit.
8. Test user edits, selection changes, navigation, stale updates, denied/late microphone permission, recording limits, and legacy batch dictation regression.
9. Real Mac microphone acceptance remains an explicit manual check; synthetic input is not evidence of OS permission/device behavior or recognition accuracy for a real speaker. Do not make the operator install/run host-side Python verification scripts.
10. Measure CPU/RAM through Docker and end-to-end latency at capture, admission, first partial, finalization, and persistence. Report prerecorded input pacing and initial silence rather than presenting them as pure word latency.

Record image ID/tag, architecture, protocol/model versions, commands, actual results, resource measurements, and any remaining manual checks. Stop/release temporary test containers and verify cleanup rather than leaving multiple recognition engines consuming memory unintentionally.

## 4. Test and documentation coverage

- Model: validated formats/config, audio event invariants, terminal semantics, and narrowly scoped `YallmoError` additions.
- Core: fake engine protocol/error/cancellation tests and real-container integration tests; configuration round trips, defaults, env substitution, provider capability rejection, and safe displays.
- Server/protocol: new codecs; connection ownership, sequence enforcement, bounded queues/reservations, transient event coexistence, revoke/disconnect cleanup, storage outcomes, and redaction.
- Browser: DSP correctness, streaming worklet lifecycle, RPC backpressure/final flush, preview reconciliation, insertion safety, and old/new capture exclusion.
- Docker: isolated build context, non-root runtime, readiness, model checksum, offline runtime, limits/auth, architecture, actual run.

Use focused tests first, then affected regressions. Expected commands include:

```sh
sbt ';model/testOnly *AudioStreamingSuite;core/testOnly *SherpaOnnxProviderSuite;server/testOnly *LiveAudioServiceSuite *AudioRpcSuite'
sbt ';protocol/test;webHarness/test;modelJS/testOnly *AudioStreamingSuite;protocolJS/test'
npm --prefix web-harness/vite test
node --test browser-STT-TTS/*.test.js
sbt 'webHarness/fastLinkJS'
```

Resolve new suite names to their final names during implementation. Verify model/protocol Scala.js compatibility where new shared types/codecs are added. Run scalafmt for Scala changes without accepting unrelated formatter churn; use `git diff --check`.

Update `server/PROTOCOL.md`, server/web-harness READMEs, client controls for the additive action, configuration examples, standalone image README, and all references to the former experiment path. Keep `browser-STT-TTS/vosk.html` as an optional standalone test page, updating its commands/protocol adapter if retained; it is not a production image dependency. Remove the old experiment directory only after its useful tests/docs are migrated and references are updated.

## 5. Non-goals and completion criteria

Not included: TTS, general realtime LLM conversations, agent/tool execution during dictation, a new Scala speech module, JNI integration, unlimited-duration recordings, automatic speech restart/reconnect, guaranteed mixed-language code-switching, multilingual hotword support, or changes to existing batch dictation behavior.

Done means: a configurable core `SherpaOnnxProvider` implementing the model interface; a standalone engine image built and run in SBX; live browser audio and preview over the existing authenticated RPC connection; correct cancellation/backpressure/finalization; optional end-only storage; retained legacy behavior; and test evidence that clearly distinguishes native, container, automated-browser, and real-microphone checks.


## Independent review corrections (2026-11-30)

- P1 verified/fixed in source: external Begin/Read checks and publication run outside upload-registry critical sections;
  committing handles retain identity/bytes and cannot expire/abort/reuse while publishing. Live response deadlines no
  longer masquerade as forced commit deadlines. Commit ownership transfers to a four-slot application scope, retaining
  its original PCM reservation until actual cleanup. `Uncertain(blobId)` preserves transcript/reconciliation and cannot
  trigger replay. Actual uploader + gated StorageFS tests cover deadline, disconnect, late success/failure, and unrelated
  registry progress. Physical I/O and application shutdown are explicitly not claimed to be bounded.
- P2 fixed: audio-only sanitized error mapping distinguishes Busy, Rejected, TimedOut (-32008), and InternalError without
  changing legacy mappings. Tests assert exact categories and actual duplicate/foreign-ID/sequence/timeout wire outcomes.
- Full-browser source harness is authored/discoverable, not executed/accepted. Docker provisioning was not retried; all
  previously blocked actual-container and real-microphone gates remain blocked/manual respectively.


## Follow-up implementation review and host-engine verification (2026-11-30)

This section supersedes the historical claims above that all real engine/browser execution was blocked. The operator
made the host engine reachable at `ws://host.docker.internal:6006/stream`. Model readiness reported protocol 1 and
`sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11`. No host Docker socket was used and no image/container
ID, architecture, offline-build behavior, resource limits, or restart was independently inspected.

Fresh review found and corrected two issues:

1. A provisional duplicate Begin could hide published content, or a timed read could retarget a later rejected Begin.
   Reads now capture the original registry snapshot before the external storage lookup, always prefer published content,
   and only await the originally captured upload. External reads/waits retain no registry permit. Two shared deterministic
   regressions cover both an already-published blob and publication followed by a gated duplicate Begin; they run on
   both JVM storage implementations and Scala.js. Existing abort/expiry waiter semantics remain covered.
2. The browser harness counted empty partial text and stopped before meaningful speech. It now includes a second of
   leading silence, requires nonempty partial recognition, and plays the full fixture before Finish. A configured
   `YALLMO_LIVE_CHROMIUM_EXECUTABLE` permits use of an installed browser without altering the pinned Playwright package.

A further engine unit test gates native decode and verifies that cancellation keeps Busy until native ownership ends,
never delivers a late result to the closed client, and allows a subsequent session after release.

Fresh execution evidence (not only test discovery):

- Core provider -> real host engine: **2 passed**, English and Portuguese/Portugal, paced 3,200-byte chunks/100 ms,
  partial updates before EOF and explicit completion. English: 265,856 PCM bytes, 82 partial updates, 3 finals,
  9,419 ms total. Portuguese: 225,288 bytes, 70 partial updates, 1 final, 7,561 ms total. Partials include provisional
  updates; totals include input pacing/silence and are not pure word latency or accuracy scores.
- Production packaged Yallmo server -> real host engine, real Chromium AudioContext/AudioWorklet and authenticated
  `/rpc`: **3 passed** in about **25.3 s** (English, Portuguese, cancellation). Tests verify meaningful preview before
  Finish, full fixture capture including leading silence, immediate track cleanup, stable draft insertion, no auto-send,
  concurrent chat/subscriptions, and byte-exact admitted PCM versus retained WAV. The temporary authenticated server,
  configuration and storage were isolated from normal user data. Only microphone input was synthetic. Chat used a
  deterministic local OAI backend; chat orchestration/network execution was real, but text-model inference was stubbed.
- Actual host engine also rejected a concurrent client as Busy, rejected invalid language with a bounded error, and
  released cancelled/rejected sessions so a following stream could explicitly complete.
- JVM blob suites **36 passed**; Scala.js blob suite **17 passed**; server lifecycle/storage/RPC **19 passed**;
  fake-engine provider **9 passed**; live browser model **6 passed**; frontend/DSP **99 passed**; retained browser
  bridge/prototype **32 passed**; standalone engine Python tests **13 passed**. Scala formatting, production bundle/JAR
  packaging, and whitespace checks passed. Final review found no remaining source-level blockers.

This verifies the implementation's audio transport and lifecycle against the host service; it does not validate
real Mac microphone permissions/devices, speaker accuracy, mixed English/European-Portuguese speech in one recording,
physical playback, host Docker image metadata/restart, CPU/RAM, or forcibly bounded filesystem shutdown. The latest
bilingual requirement and English fallback above remain unchanged. English/Portuguese-mode tests are not proof of
accepted same-recording bilingual support. Operator-owned host services were not stopped or reconfigured.
