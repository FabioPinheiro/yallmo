# Local Piper and Kokoro speech for Yallmo

Both CPU services implement the [shared HTTP API](openapi.yaml). Neither starts
dictation nor requires the Yallmo server. [Web Harness playback](../../web-harness/README-WEB-HARNESS.md#read-messages-aloud)
uses these services through Yallmo. [Standalone Buddy playback](../../docs/tts/REMAINING_PLAN.md#standalone-yallmo-buddy) is planned.

## Start and listen

Use Docker Compose, `curl` and `ffplay` (part of FFmpeg). From the repository root:

```sh
cd docker/tts
docker compose up --build --wait piper kokoro
```

Play Kokoro directly without saving a WAV file:

```sh
curl -fsS http://127.0.0.1:6017/v1/audio/speech \
  -H 'Content-Type: application/json' \
  -d '{"model":"kokoro","voice":"af_heart","input":"Welcome to Yallmo Buddy.","speed":1.15}' | ffplay -nodisp -autoexit -loglevel quiet -i -
```

List the available voice IDs:

```sh
curl -fsS http://127.0.0.1:6016/v1/voices
curl -fsS http://127.0.0.1:6017/v1/voices
```

| Service | Installed English voices | WAV sample rate |
| --- | --- | --- |
| Piper | Lessac (`en-US`) and Alba (`en-GB`), both medium | 22,050 Hz |
| Kokoro v1.0 | 20 US (`af_`, `am_`) and 8 British (`bf_`, `bm_`) | 24,000 Hz |

Piper has [other voices](https://rhasspy.github.io/piper-samples/); the image
only downloads these two. Kokoro uses one full-precision model with a shared
speaker table. Only its English voices are exposed.

Run `docker compose down` here to remove both containers. If needed, export
`PIPER_PORT` or `KOKORO_PORT` before running Compose and adjust the URLs accordingly.
The services have no authentication; keep the loopback bindings. Only the build
needs external network access.

## Text-to-WAV latency

**Piper was approximately 10× faster than Kokoro** in our [local benchmark](benchmark.py).

| Model | Voices tested | Average warm latency |
| --- | --- | ---: |
| Piper | Lessac, Alba | 255 ms |
| Kokoro | Heart, Emma | 2,583 ms |

Each average covers 20 sequential requests for the same passage (10 per voice),
excluding the first request for each voice. Latency runs from sending the text
until the complete WAV arrives, excluding model startup and playback.

<details>
<summary>Results by voice</summary>

The Docker sandbox reached both running services via `host.docker.internal`.
Each row uses one HTTP connection for the first request and 10 repeats of
“Welcome to Yallmo Buddy. You can listen to this message in a local voice.”

| Engine | Voice | First (ms) | Warm mean (ms) | Warm median (ms) | Warm min–max (ms) | Mean warm WAV (s) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Piper | Lessac (`en_US-lessac-medium`) | 310.8 | 249.9 | 247.5 | 238.0–273.6 | 3.94 |
| Kokoro | Heart (`af_heart`) | 2625.5 | 2498.5 | 2498.4 | 2480.4–2518.6 | 4.22 |
| Piper | Alba (`en_GB-alba-medium`) | 290.9 | 260.2 | 255.7 | 247.0–294.8 | 4.08 |
| Kokoro | Emma (`bf_emma`) | 2677.9 | 2668.4 | 2665.9 | 2654.7–2689.3 | 4.42 |

</details>

With both services running, from `docker/tts` (Python 3, standard library only):

```sh
python3 benchmark.py
python3 benchmark.py --piper en_GB-alba-medium --kokoro bf_emma --repeats 10
```

The script reports the first request separately and validates each WAV without
saving or playing it. It honors `PIPER_PORT` and `KOKORO_PORT`. From a Docker
sandbox, use `--host host.docker.internal` to reach the host services.

## Shared HTTP contract

[OpenAPI 3.1 specification](openapi.yaml). An OpenAI-style subset, not a drop-in
replacement. Each port serves **one model**: `piper` on 6016 or `kokoro` on 6017.
There is no routing between services. After loading, `GET /v1/models` and the
local extension `GET /v1/voices?model=kokoro` (filter optional) both return
`{"object":"list","data":[...]}`. Each voice has `object`, `model`, `id`, `name`
and BCP 47 `language`. Use the installed ID, not the display name.

### Plain text

Try Piper with slower speech and longer natural pauses:

```sh
curl -fsS http://127.0.0.1:6016/v1/audio/speech \
  -H 'Content-Type: application/json' \
  -d '{"model":"piper","voice":"en_US-lessac-medium","input":"Welcome to Yallmo Buddy. How can I help?","speed":0.9,"options":{"silence_scale":0.5}}' | ffplay -nodisp -autoexit -loglevel quiet -i -
```

| JSON field | Meaning |
| --- | --- |
| `model`, `input` | Required model ID and nonblank input string. |
| `voice` | Required for text. For SSML, default voice; optional if all speech is inside named voices. |
| `speed` | Synthesis rate, 0.5–2, default 1. Higher is faster. |
| `response_format` | Only `wav` (default). Complete `audio/wav` response, mono 16-bit PCM. Read the sample rate from the WAV header. |
| `input_type` | Local extension: `text` (default, no markup interpretation) or `ssml`. |
| `options.silence_scale` | Local extension, e.g. `"options":{"silence_scale":0.5}`. Scale detected pauses in generated audio, 0–2, default 0.2. Does not scale explicit breaks. |

Unsupported fields (including `instructions` and `stream_format`) are errors.

### SSML

Use JSON to combine request-level settings with markup:

```sh
curl -fsS http://127.0.0.1:6017/v1/audio/speech \
  -H 'Content-Type: application/json' \
  -d '{"model":"kokoro","voice":"af_heart","input_type":"ssml","input":"<speak>Hello!<break time=\"500ms\"/><voice name=\"bm_george\">Welcome back.</voice></speak>"}' | ffplay -nodisp -autoexit -loglevel quiet -i -
```

Or send XML directly. For native XML supply `model` and
optional default `voice` in the query, not in the document:

```sh
curl -fsS 'http://127.0.0.1:6016/v1/audio/speech?model=piper&voice=en_US-lessac-medium' \
  -H 'Content-Type: application/ssml+xml' \
  -d '<speak>Welcome back. <prosody rate="80%" volume="-4dB">This part is slower and quieter.</prosody></speak>' | ffplay -nodisp -autoexit -loglevel quiet -i -
```

Both paths use the same [W3C SSML 1.1](https://www.w3.org/TR/speech-synthesis11/)
**subset**. The server parses a bounded speech plan, merges adjacent compatible
text, phonemizes it, then joins speech and silence in one WAV. Separate inference
calls can affect intonation; prefer complete sentences for voice changes.

| Markup | Effect |
| --- | --- |
| `<speak>` | Root. Optional `version="1.1"`, SSML namespace and `xml:lang` (`en`, `en-US`, `en-GB`). Voice determines pronunciation. |
| `<voice name="af_heart">` | Switch to an installed voice on this service until the closing tag. |
| `<prosody rate="80%" volume="-6dB">` | Either or both. Rates multiply the enclosing speed (effective 0.5–2); gain adds in dB (effective −60 to +12, clipped to PCM range). |
| `<break time="500ms"/>` | Insert silence, rounded to the nearest sample. Seconds such as `0.5s` also work; use whole milliseconds. Natural pauses may add to this. |
| `<sub alias="A P I">API</sub>` | Speak the alias instead of the enclosed text. |
| `<p>`, `<s>` | Paragraph and sentence boundaries. Start separate speech segments without adding a fixed pause. |

Unknown tags or attributes, DTDs, entity declarations and external resources
are rejected. There is no pitch, emotion, phoneme or external audio element.

### Limits and errors

- UTF-8 body up to 8 KiB, 500 text characters after substitution (including
  spaces), 12 levels below the root, 32 rendered segments, 10 seconds total
  explicit silence and 90 seconds of output. Phoneme budgets: 512 per sentence,
  1,024 overall and 510 per Kokoro segment. No truncation or voice fallback.
- Errors use `{"error":{"message":"Voice not installed","type":"invalid_request_error","param":"voice","code":"not_found"}}`.
  Status: invalid input (400), unknown model/voice (404), limit exceeded (413),
  wrong content type (415), no speech (422), synthesis failure (500) or busy (503).
- One synthesis at a time per container. No queue, streaming or saved WAVs.
  Disconnecting does not interrupt native inference.

## Build and verification

Both images use Sherpa-ONNX 2.x and `piper-phonemize` for eSpeak phonemes.
`voices.py` checks the [upstream archives](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models)
against pinned SHA-256 digests. Each build runs `test_server.py` as the non-root
runtime user, switching voices and validating actual WAV samples over HTTP.
Piper model cards are retained under `/models/<voice-id>/MODEL_CARD` and the
Kokoro license under `/models/kokoro/LICENSE`. Review voice, dataset and dependency
licenses before redistributing images.
