# Standalone speech recognition engine

This directory is the complete build context. No sbt build, Yallmo assets or browser page is needed.
**Nemotron Labs Unified ASR 0.6B INT8** is the default at `ws://127.0.0.1:6006/stream`.
Audio streams over WebSocket v1, but recognition runs on Finish. Expect final text, not live previews.

```sh
docker build -t yallmo-sherpa-onnx:dev docker/sherpa-onnx
docker run --rm --name yallmo-sherpa-onnx --cpus=2 --memory=2g \
  -p 127.0.0.1:6006:6006 yallmo-sherpa-onnx:dev
curl --fail http://127.0.0.1:6006/ready
docker stats --no-stream yallmo-sherpa-onnx
```

## Docker Compose

From `docker/sherpa-onnx`, plain `up` starts only `nemotron-unified`. If upgrading from the two-service setup,
first run `docker compose --profile deprecated down` once to release the old ports and container name.
This stops both engines but keeps the images. Return any client configured for the experiment on `6007` to `6006`.

```sh
docker compose up -d --build
docker compose ps
curl --fail http://127.0.0.1:6006/ready  # model starts with pisar-nemotron-unified-
docker compose logs -f nemotron-unified
```

**Upgrading from the old `sherpa` service:** remove the old container before starting `nemotron-unified`.
Both use the fixed container name `yallmo-sherpa-onnx`. When ready for a brief interruption, run
`docker stop yallmo-sherpa-onnx` and, if it still exists, `docker rm yallmo-sherpa-onnx`.

Each service has its own 2 CPU / 2 GiB limit, a `/ready` health check and a model baked into its image.
Only `nemotron-unified` restarts automatically with Docker unless explicitly stopped.

Optional host environment settings:

- `SHERPA_PORT=6008`: override Unified's host port (default `6006`). Reserve `6007` for the deprecated service.
- `SHERPA_AUTH_TOKEN`: supply a runtime secret token, never a literal committed value or build argument. Configure
  the matching token in Yallmo as documented below. A private Compose `.env` beside this file can supply these values;
  do not commit it, and do not share `docker compose config` output when it contains a resolved token.

Yallmo in SBX can use `ws://host.docker.internal:6006/stream` (host-port approval may be required). Yallmo directly on
that host uses `ws://127.0.0.1:6006/stream`. A peer container attached to this Compose project's network can use
`ws://nemotron-unified:6006/stream` (alias `sherpa`). Adjust Yallmo's
endpoint if `SHERPA_PORT` changes. This does not expose an unauthenticated engine on a public interface.

## Unified offline recognition

This is **finish-only** v1: up to 30 seconds in RAM, no partials, then one final and Completed. Empty, digital silence and sub-80 ms recordings return an empty final. The [Pisar INT8 export](https://huggingface.co/pisar/nemotron-unified-asr-0.6b-sherpa-onnx) has a load-time language prompt. Switching between `auto`, `en` and `pt-PT` (generic `pt`) reloads the recognizer before Ready. Allow ~660 MB writable temporary disk for a private encoder copy on explicit prompt loads. No audio goes to disk. The original weights and `/models/LICENSE.md` stay in the image.

## Deprecated: Nemotron 3.5 streaming

For live previews, explicitly target the deprecated service. It publishes `ws://127.0.0.1:6007/stream`,
uses port `6006` inside its own container, and has no automatic restart policy. No fallback is automatic.

```sh
docker compose up -d --build nemotron-streaming
curl --fail http://127.0.0.1:6007/ready
docker compose stop nemotron-streaming
```

### Future removal checklist

Remove only the Nemotron 3.5-specific parts of these shared files:

- `compose.yaml`: `nemotron-streaming`, its `deprecated` profile and host port `6007`.
- `prepare_model.py`: `MULTILINGUAL`, `MULTILINGUAL_SHA256` and the `nemotron-multilingual` download branch.
- `server.py`: the 3.5 model entry, language option handling and 1 s streaming flush for that profile.
- `test_server.py`: retire the 3.5-specific stream-option tests and keep multilingual validation for Unified.
- `evaluate.py` and this guide: remove the old `6007` comparison option and examples if no longer needed.

Keep `unified.py`, the v1 partial/final protocol and the online decoder used by `zipformer-en`.

## Private replay

Run one engine at a time for benchmarks. Targeting a service with `up` does not stop the other one.

Use Python 3.11 and the pinned `websockets` from `requirements.txt` on the host. Keep a consented JSONL manifest and recordings **outside the repository**. Each line is an object like `{"wav":"clip.wav","group":"mixed","language":"auto","reference":"Abre o pull request."}`. Paths are relative to the manifest. Use groups `en`, `pt-PT` or `mixed`, and 16 kHz PCM16 mono WAVs up to 30 s. Use `auto` for a common-mode comparison; evaluate explicit prompts separately. If needed, set `SHERPA_AUTH_TOKEN` in the host environment to match the server.

```sh
python evaluate.py /private/path/corpus.jsonl --port 6006  # Unified
# In a separate run with the deprecated service:
python evaluate.py /private/path/corpus.jsonl --port 6007  # Nemotron 3.5
```

Check the model identity and matching corpus digest. Audio is paced in 100 ms chunks. Output contains per-clip timings, word counts and edit distances, plus per-group and overall WER fractions, not transcripts. Normalization uses Unicode case folding, NFC and non-alphanumeric word boundaries; accents remain significant. A missing first nonempty partial is `null`. Finish-to-Completed is not Buddy insertion latency. Collect resource measurements separately.

## Runtime notes

Use native ARM64 on Apple Silicon, not forced AMD64 emulation. The 2 GiB budget is provisional;
check OOM status and actual memory with `docker inspect` / `docker stats`. Build-time model downloads
are checksum pinned in `prepare_model.py`; Python dependencies and base release are explicit. There
is no runtime installation or download. Runtime UID/GID is 65534. Do not infer model licensing from
sherpa's code license; review the upstream model card and terms before distributing weights.

Both Nemotron models support the same language controls.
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
5. Client text `{"type":"finish"}` triggers offline recognition or flushes the streaming recognizer. Server emits final then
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
and e.g. `ws://nemotron-unified:6006/stream`; their localhost addresses are not shared.

## Checks

```sh
python -m unittest discover -s docker/sherpa-onnx -p 'test_*.py'
sbt 'core/testOnly *SherpaOnnxProviderSuite'
```

The Python tests mock recognition, but exercise real local WebSocket framing, Busy, release, auth,
configuration validation and explicit completion. They are not Docker/model-accuracy tests. The core
fake-engine suite tests transport and domain invariants. `SherpaOnnxIntegrationSuite` can run against
an already-running engine using the documented sbt test environment variables; it logs counts/timing,
not transcripts. Never ask an operator to install Python scripts on their Mac for Yallmo acceptance.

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
The integration suite expects Unified to return one final without live previews. Streaming engines must produce
partials before EOF. All engines must send explicit completion.
