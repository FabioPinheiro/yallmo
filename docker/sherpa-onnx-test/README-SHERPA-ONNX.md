# Local sherpa-onnx live dictation test

Run from the **Yallmo repository root**:

```sh
docker build -t sherpa-asr -f docker/sherpa-onnx-test/Dockerfile .

docker run --rm \
  --name sherpa-asr \
  --cpus=2 --memory=2g \
  -p 127.0.0.1:6006:6006 \
  sherpa-asr
```

If an older `sherpa-asr` container is running, stop it before starting the rebuilt image.
Open **http://localhost:6006**, select **English**, **Português (Portugal)**, **Português (Brasil)**,
or **Auto-detect**, click **Start**, and allow microphone access. **Stop** releases the microphone and
flushes the final result. Stop before selecting another language, then Start again.
The page automatically selects its own WebSocket endpoint.

## Default: multilingual Nemotron

- Real streaming: incremental encoder state, partial text, silence-based final segments, and EOF flush.
- `sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11`, based on
  [NVIDIA Nemotron 3.5 ASR Streaming](https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b).
  The upstream sherpa documentation lists both `pt-PT` and `pt-BR` as transcription-ready locales.
- One multilingual model; changing language does not download or load another model. The selected
  language is set on each stream before audio. Auto is automatic detection, **not a guarantee of
  accurate mid-sentence language switching**. Start with an explicit language for a useful comparison.
- First build downloads a checksum-verified **~453 MiB** archive, retaining **~650 MiB** of INT8 model
  files and tokens. Internet is needed at build time, not at runtime.
- Uses greedy decoding. Vocabulary hints are **disabled for this profile** until its tokenizer/hotword
  integration has been verified. Existing hints cannot silently affect the multilingual recognizer.
- See NVIDIA's upstream model license/terms; do not infer the weights' license from sherpa's code license.
- This model is substantially larger than the original Zipformer. A native Linux ARM64 test process
  used about **1.35 GiB RSS** after several short requests. That is not a Mac/Docker memory guarantee;
  the 2 GiB Docker limit is an initial test budget. Monitor `docker stats sherpa-asr`.

## Smaller English-only model, with vocabulary hints

To keep the original model instead:

```sh
docker build --build-arg ASR_MODEL=zipformer-en \
  -t sherpa-asr-en -f docker/sherpa-onnx-test/Dockerfile .

docker run --rm --name sherpa-asr-en \
  --cpus=2 --memory=2g -p 127.0.0.1:6006:6006 sherpa-asr-en
```

This uses `sherpa-onnx-streaming-zipformer-en-2023-06-26` (model card: Apache-2.0), INT8, about 71 MB of
model graphs. Its build downloads a ~296 MiB archive. Only English is accepted. Vocabulary hints use
BPE with `modified_beam_search`, score 1.5, up to 50 ASCII phrases of 100 characters each. `/`, `:`, `#`,
and embedded line breaks are reserved. Overboosting can hurt ordinary recognition. Hints are not
free-form instructions or guaranteed spellings. This baseline was less accurate than Vosk on the
number-recitation sample, though it matched its bundled English sentence sample.

## Runtime and protocol

- Native ARM64 wheels on Apple Silicon, or AMD64 wheels on Intel. Do **not** force `linux/amd64` on
  Apple Silicon. CPU-only under Docker Desktop; no Metal acceleration.
- Two inference threads, one client at a time. No authentication/TLS: publish on loopback only.
- Audio, transcripts, and hints are not persisted by this adapter. This is not a production server.

Our adapter deliberately uses a small Vosk-compatible protocol (not sherpa's upstream example protocol):

1. Text: `{"config":{"sample_rate":16000,"language":"pt-PT"}}`. Default language is `en`.
   Only the English Zipformer profile accepts optional `"hotwords":["Scala","ZIO"]`.
2. Binary: little-endian mono PCM16 chunks, declared rate 8–96 kHz (internally resampled).
3. Responses: `{"partial":"..."}` or finalized `{"text":"..."}`; errors use `{"error":"..."}`.
4. Text: `{"eof":1}` flushes the final result, then the server closes normally.

The same `browser-STT-TTS/vosk.html` still works with Vosk on port 2700, but the English Vosk container
ignores the language/hints fields. A dropdown does not make that Vosk model multilingual.

## Checks

With Python dependencies from `requirements.txt` installed:

```sh
python -m unittest discover -s docker/sherpa-onnx-test -p 'test_*.py'
node --test browser-STT-TTS/*.test.js
```

Both real models were exercised on native Linux ARM64. The multilingual model received synthetic
Portuguese speech with `pt-PT`, `pt-BR`, and `auto`, plus prerecorded English. Partial/final results and
normal EOF closure worked. Synthetic Portuguese transcription contained errors: this checks language
routing and streaming, not accuracy for a real Portuguese speaker. Real Mac microphone/audio quality,
Docker image build/start, and code-switching remain acceptance checks; native sandbox runs do not
establish a completed Docker build or real Mac microphone capture.
