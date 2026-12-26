# Goal: read text aloud in Yallmo with local voices

**Done:** The [Piper and Kokoro services](../../docker/tts/README-TTS.md) expose the same [OpenAI-style speech API](../../docker/tts/openapi.yaml). Yallmo can load both connections and select a default. It does not yet send speech requests to them.

## Yallmo configuration

Each `LocalTts` entry in `providers` names one service. Its `endpoint` is the HTTP(S) base URL including `/v1`, and its `model` is any nonblank ID accepted by that service. Yallmo preserves it unchanged. `piper` and `kokoro` are examples, not an allowlist. The provider ID is independent of the model name. These are output providers, not chat or transcription providers for `agents.*.providerIds`.

[The workspace config](../../yallmo.yaml) uses `host.docker.internal` for sandbox access. [The host example](../examples/yallmo.yaml) uses loopback. Set `defaultTts.providerId` and `defaultTts.voice` together, then restart Yallmo. Example pairs are `tts-piper` with `en_US-lessac-medium` and `tts-kokoro` with `af_heart`. Omit `defaultTts` for no default. Loading checks the URLs, provider reference and nonblank voice offline. Only the service can confirm whether that voice is installed.

## Proposed Yallmo provider (not implemented)

Use a single `LocalTtsProvider` implementing the existing JVM `TtsService` for both engines. Construct it from `ConfigService.defaultTts` and the shared ZIO HTTP client, independently of the ASAR cloud-provider selector. The configured model is authoritative. A local request needs an explicit installed voice, not Gemini's default voice or OpenAI credentials.

The provider should expose model and voice discovery (`GET /models`, `GET /voices?model=…`) and use `POST /audio/speech` relative to the configured base. For plain text, send `model`, `voice`, `input` and `response_format: wav`. Respect the 500-character and 8192-byte limits; return ordered PCM `AudioChunk`s decoded from bounded mono 16-bit WAV responses at their actual header sample rate. No network streaming is implied. Surface unavailable services, model mismatches, missing voices and malformed audio without switching providers.

**Acceptance:** A mock service for each engine verifies the selected route and JSON body, distinct sample rates, valid PCM without WAV headers, and no contact with the unselected engine on success or failure.

## Proposed [Yallmo Buddy](../../yallmo-buddy/README-yallmo-buddy.md) feature: Speak Selection

**Goal:** Select text in another macOS app and hear it without switching apps or changing the clipboard.

- **Settings → Read Aloud:** Keep Buddy standalone. Save the speech service URL, discovered model and voice, speed and customizable shortcut locally. Include a Test Voice button.
- **Select and speak:** Press **⌥⌘R** to read the focused app’s selection using macOS Accessibility. Keep Fn for dictation. If selection is unavailable, offer an explicit **Read Clipboard** action after the user copies text. Never read the clipboard automatically or store the text in history.
- **Control playback:** A small floating player shows sentence progress with Previous, Pause/Resume, Next and Stop. Queue speech by sentence, splitting long sentences to fit the service limits. Stop, a new selection request or dictation cancels the old queue and ignores late responses. Never play while recording.
