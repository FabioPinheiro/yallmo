# Standalone streaming recognition engine

This directory is the complete build context. No sbt build, Yallmo assets or browser page is needed.
The image loads the model once, creates a recognition stream per recording and never stores recordings.

```sh
docker build -t yallmo-sherpa-onnx:dev docker/sherpa-onnx
docker run --rm --name yallmo-sherpa-onnx --cpus=2 --memory=2g \
  -p 127.0.0.1:6006:6006 yallmo-sherpa-onnx:dev
curl --fail http://127.0.0.1:6006/ready
docker stats --no-stream yallmo-sherpa-onnx
```

## Docker Compose

From the repository root:

```sh
docker compose -f docker/sherpa-onnx/compose.yaml up -d --build
docker compose -f docker/sherpa-onnx/compose.yaml ps
docker compose -f docker/sherpa-onnx/compose.yaml logs -f sherpa

# Stop and remove the Compose container/network; retain the built image:
docker compose -f docker/sherpa-onnx/compose.yaml down
```

Or run `docker compose up -d --build` directly from this directory. If the earlier `docker run` container named
`yallmo-sherpa-onnx` is still running, stop/remove it before using Compose; also make sure port 6006 is free.
Compose does not adopt a manually created container with the same name.

The service builds locally, uses the default multilingual model, publishes **127.0.0.1:6006** only, and retains the
2 CPU / 2 GiB initial budget. It starts on Docker daemon restart unless explicitly stopped, and its health check uses
`/ready`. The model stays in the image; no runtime model-download volume is necessary. No architecture is forced.

Optional host environment settings:

- `ASR_MODEL=zipformer-en`: rebuild with the smaller English model instead.
- `SHERPA_PORT=6007`: publish a different host port (container port remains 6006).
- `SHERPA_AUTH_TOKEN`: supply a runtime secret token, never a literal committed value or build argument. Configure
  the matching token in Yallmo as documented below. A private Compose `.env` beside this file can supply these values;
  do not commit it, and do not share `docker compose config` output when it contains a resolved token.

Yallmo in SBX can use `ws://host.docker.internal:6006/stream` (host-port approval may be required). Yallmo directly on
that host uses `ws://127.0.0.1:6006/stream`. A peer container attached to this Compose project's network can use
`ws://sherpa:6006/stream`; a separate Compose project is not automatically attached to that network. Adjust Yallmo's
endpoint if `SHERPA_PORT` changes. This does not expose an unauthenticated engine on a public interface.

## Runtime notes

Use native ARM64 on Apple Silicon, not forced AMD64 emulation. The 2 GiB budget is provisional;
check OOM status and actual memory with `docker inspect` / `docker stats`. Build-time model downloads
are checksum pinned in `prepare_model.py`; Python dependencies and base release are explicit. There
is no runtime installation or download. Runtime UID/GID is 65534. Do not infer model licensing from
sherpa's code license; review the upstream model card and terms before distributing weights.

Default model: `sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11`.
Languages: `en`, `pt-PT`, `auto`. Auto is not a code-switching guarantee. Multilingual hints
are explicitly rejected until tokenizer integration is verified. English baseline:

```sh
docker build --build-arg ASR_MODEL=zipformer-en -t yallmo-sherpa-onnx:en docker/sherpa-onnx
```

This selects `sherpa-onnx-streaming-zipformer-en-2023-06-26`; only `en` is accepted. The engine wire
protocol optionally accepts up to 50 ASCII hotwords of 100 characters. `/ : #` and line breaks are
reserved. Yallmo's initial live-dictation UI does not expose hints.

## Shutdown and CPU-identification warnings

Ctrl+C in a foreground run is an expected stop, not an inference failure. Python's asyncio runner cancels the server
before raising KeyboardInterrupt; the entry point handles that user interrupt without printing a cancellation traceback.
Other runtime failures and unrelated cancellations remain visible. Rebuild the image to include source changes; an
already-built container does not pick up an edited `server.py`.

An ONNX Runtime `Unknown CPU vendor` warning is separate from shutdown. CPU identification may be incomplete in a VM;
the warning alone does not establish a model failure, especially if Ready and actual recognition succeed. It is not
suppressed here. If recognition or performance is affected, inspect the image architecture/runtime rather than assuming
the warning is harmless. Native ARM64 remains preferred on Apple Silicon.

## Version 1 protocol

HTTP `GET /ready` returns `{ "version": 1, "model": "...", "ready": true }` after model loading.
Readiness is operational, not a provider capability-discovery method. WebSocket `/stream`:

1. Client text: `{"type":"start","version":1,"config":{"language":"en","format":"pcm16le-mono-16000"}}`.
2. Server `ready` includes `version`, `model`, accepted `language`/`format`, `maxChunkBytes:6400`,
   `maxRecordingBytes:960000`. Send no audio before Ready.
3. Binary raw little-endian PCM16 mono 16 kHz; nonempty, even-sized chunks up to 6400 bytes.
4. Server `partial` / `final` include a canonical lowercase UUID `segmentId`, positive monotonic
   `sequence` and replacement `text`. Partial revisions and their final share the same ID; the next
   segment gets a new ID. A final is not recording completion; even an empty final closes its segment.
5. Client text `{"type":"finish"}` flushes lookahead and drains audio. Server emits final then
   `{"type":"completed","sequence":N}`. Socket closure without Completed is failure, even code 1000.
6. Closing the socket cancels, never finishes. There is no replay/reconnect/resume.

Structured errors: `{"type":"error","code":"Busy"}`; other bounded codes are `Authentication`,
`InvalidConfig`, `Protocol`, `Timeout`, `Limit`, `Inference`. No exception text, transcript, hints,
audio or credential values are logged. Frames are limited to 8192 bytes, inbound queue to two,
setup/idle to ten seconds, decode/finalization operation to fifteen, and result writes to five.
One active stream is admitted per process, including setup. A second client gets Busy, not a queue.
Native inference already running cannot be forcibly killed safely: on cancellation/decode timeout its
admission slot is retained until that operation returns; no late results are published to the cancelled
recording. A stuck native operation requires process replacement, never concurrent reuse of its model.

## Remote deployment and topology

For server-to-server authentication set `SHERPA_AUTH_TOKEN` through a runtime secret/environment file
and configure Yallmo `authToken: ${SHERPA_AUTH_TOKEN}`. Never put secrets in build args, browser params
or image layers. Use TLS termination (`wss://.../stream`) or a trusted encrypted private network;
a bearer token over a public plaintext connection is not secure. Readiness exposes model identity but
not secrets. Keep the local published port loopback-only. Peer containers use a named Docker network
and e.g. `ws://sherpa:6006/stream`; their localhost addresses are not shared.

## Checks and current execution gate

```sh
python -m unittest discover -s docker/sherpa-onnx -p 'test_*.py'
sbt 'core/testOnly *SherpaOnnxProviderSuite'
```

The Python tests mock recognition, but exercise real local WebSocket framing, Busy, release, auth,
configuration validation and explicit completion. They are not Docker/model-accuracy tests. The core
fake-engine suite tests transport and domain invariants. `SherpaOnnxIntegrationSuite` can run against
an already-running engine using the documented sbt test environment variables; it logs counts/timing,
not transcripts. Never ask an operator to install Python scripts on their Mac for Yallmo acceptance.

**Docker acceptance is not established in this implementation run.** SBX is Linux aarch64, uid 1000,
without Docker CLI/socket/sudo. An approved isolated attempt with official Docker 28.5.1 aarch64
rootless extras stopped because rootlesskit reports no subuid ranges for `agent`; helpers are absent.
No host daemon/socket was used, system UID mappings were not changed, and no daemon was started.
An operator must provision permitted SBX-local Docker or its standard rootless prerequisites before
image build/run, container inference, CPU/RAM and container-network acceptance can be claimed.

For an already-running engine and pre-recorded **mono PCM16 16 kHz** English/Portuguese WAV fixtures, opt in without
installing anything on the operator's host. With sbt's persistent thin-client server, pass test-process environment
explicitly (the build's Scala identifier is `coreJVM`, while its task ID is `core`):

```sh
sbt ';set coreJVM / Test / envVars ++= Map("SHERPA_TEST_ENDPOINT" -> "ws://127.0.0.1:6006/stream", "SHERPA_TEST_EN_WAV" -> "/absolute/english.wav", "SHERPA_TEST_PT_WAV" -> "/absolute/portuguese.wav");core/testOnly *SherpaOnnxIntegrationSuite'
sbt reload # remove temporary session settings after testing
```

For authenticated engines provide `SHERPA_TEST_AUTH_TOKEN` securely to the **test process**, never in a command logged
with a literal token. Unconfigured integration tests are marked ignored, not reported as successful inference. The
suite paces 3,200-byte chunks at 100 ms and reports only byte counts, partial/final counts and total workflow timing.
The implementation checkpoint in the approved plan records a successful **native**, not container, English/Portuguese
run and its differing native numpy version. Container and real-browser/microphone acceptance are still outstanding.


## Follow-up host-engine implementation verification

The earlier SBX-local image-build limitation remains, but a running host engine is now reachable from SBX at
`ws://host.docker.internal:6006/stream`. Two actual core integration tests (English/Portuguese) and three real Chromium
worklet -> authenticated Yallmo RPC -> provider -> host-engine tests passed. The browser tests verify live nonempty
preview, final insertion without auto-send, exact retained WAV bytes, concurrent test-chat traffic and cancellation.
Microphone fixtures were synthetic/prerecorded and the text-model backend was a local deterministic test fixture;
recognition itself was real. Busy admission, invalid-language rejection and subsequent admission after cancellation
also passed against the host engine. This is stronger than readiness/native-fake evidence, but not host Docker
inspection: image ID/architecture/resource limits, standalone SBX image build, restart and real Mac microphone or
mixed-language accuracy remain unverified. See the follow-up checkpoint in the implementation plan for counts/limits.
