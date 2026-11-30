# Draft: Plan — Website voice activation through sherpa-onnx

**Status:** Research and proposed plan; not implemented or validated end to end.

**Purpose:** Keep a server-side option for detecting when a website user starts and stops speaking. Voice activation would be optional and explicitly enabled by the user. This draft does not select or replace a default approach.

## What we researched

### Names and responsibilities

| Name | Meaning |
| --- | --- |
| VAD | Voice Activity Detection: detecting human speech versus silence or other sounds. It does not transcribe words or identify the speaker. |
| Silero VAD | A small trained neural-network model that estimates whether audio contains speech. |
| ONNX | A portable model format, usually distributed as an `.onnx` file. |
| ONNX Runtime | The inference engine that executes an ONNX model. |
| sherpa-onnx | A speech-processing toolkit built on ONNX Runtime. It supports transcription and Silero VAD, among other tasks. |
| `@ricky0123/vad-web` | A browser library integrating microphone capture, Silero VAD and ONNX Runtime Web. |

**Conclusion:** We do not need to implement a speech-detection algorithm. We can reuse Silero through either a browser library or sherpa-onnx.

### Option A: Detection inside the browser

The website can run Silero locally using `@ricky0123/vad-web` and ONNX Runtime Web. A custom integration is possible, but is not necessary just to own the website's voice behaviour.

Measured uncompressed assets from `@ricky0123/vad-web@0.0.31` and ONNX Runtime Web `1.22.0`:

- Silero v6 model: approximately **2.33 MB**.
- CPU/WebAssembly runtime: approximately **11.21 MB**.
- Supporting JavaScript and audio worklet: approximately **0.14 MB**.
- Baseline total: approximately **13.7 MB**, before HTTP compression. Only one model is needed; other runtime variants can be larger.

These are asset sizes, not RAM estimates or measured network transfer. Assets can be loaded on demand and cached.

**Conclusion:** Browser-side detection avoids sending silence to the server and avoids network delay for detection, but requires a model/runtime download and uses the user's CPU. Replacing the browser library would not remove the model/runtime cost.

### Plan B: Detection in our sherpa container

Sherpa's upstream microphone example demonstrates Silero through its `VoiceActivityDetector` API. Our existing container has sherpa-onnx, but `docker/sherpa-onnx/server.py` currently exposes transcription only.

Existing pieces we can reuse:

- Microphone capture in `web-harness/src/main/scala/fmgp/yallmo/webharness/LiveVoiceRecorder.scala` and its browser audio pipeline.
- The container's WebSocket/audio integration patterns.
- The existing audio format: PCM16 little-endian, mono, 16 kHz.

Missing pieces:

- A compatible Silero model packaged into the container.
- A dedicated VAD WebSocket endpoint and speech-start / speech-end events.
- Browser-compatible authentication and independent VAD session/resource limits.

The transcription recognizer already has endpoint detection, but that is not an exposed VAD interface. Its current one-stream admission policy and approximately 30-second recording limit are not suitable unchanged for ongoing listening.

**Conclusion:** Reusing the container is feasible, but not available just by connecting another socket to the current endpoint.

## Proposed Plan B flow

```text
User explicitly enables voice activation and grants microphone permission
    → Website streams microphone audio over a secure WebSocket
    → Container runs Silero VAD through sherpa-onnx
    → Container returns speech-start / speech-end events
    → Website updates its speaking indicator
User disables voice activation or leaves the page
    → Stop capture, close the connection and release session resources
```

Voice activation means detecting speech after listening has been enabled. It cannot bypass microphone permission or activate a disabled microphone by voice. A specific phrase such as “Hey Yallmo” would require separate wake-word detection.

## Small implementation plan

1. **Add container-side VAD.** Package a compatible model, create separate detector state for each admitted session, and configure speech thresholds and minimum speech/silence durations.
2. **Add a bounded WebSocket contract.** For example, `/vad` accepts the existing audio format and returns ready, speech-start, speech-end and error events. Define chunk limits, maximum session duration, concurrency and disconnect cleanup independently of transcription.
3. **Secure browser access.** Use WSS, validate allowed Origins and choose browser-compatible authentication, such as a short-lived connection ticket or authenticated gateway. Native browser WebSockets cannot set our existing arbitrary Authorization header; never expose the shared container token in the frontend.
4. **Wire an explicit website toggle.** Reuse microphone capture, display listening/speaking/error states, and stop cleanly on disable, navigation or connection failure. Do not silently resume listening after failure.
5. **Validate before extending behaviour.** Test real microphones, mobile Safari/Chrome, background speech, assistant speaker playback, network delay, concurrent sessions and cancellation. Measure server CPU/RAM and tune pause handling so normal gaps between words do not end speech too early.

For the first increment, use VAD events for a visual indicator only. Automatically starting/stopping transcription can follow as a separate behaviour decision. Retain a short audio pre-buffer when adding that behaviour so detection delay does not clip the first word.

If VAD and transcription later run together, consider a single audio connection carrying both event types rather than uploading the same audio twice. The initial VAD-only endpoint should leave existing transcription behaviour unchanged.

## Simple conclusions and trade-offs

- **Yes:** sherpa-onnx can provide server-side voice detection using Silero.
- **No browser model download:** only microphone capture and transport are needed on the website.
- **Continuous upload while enabled:** silence must reach the server too. Our PCM format uses approximately **32 KB/second or 1.92 MB/minute**, before transport overhead.
- **Network and server dependency:** detection gains network latency and consumes server capacity; it cannot work offline.
- **Not speaker recognition:** other people, television or assistant playback may trigger detection. Echo cancellation helps but does not guarantee correct interruption handling.
- **Website-only UX, server-side inference:** this is not browser-local processing. The listening indicator must make continuous microphone streaming clear.

**When to choose Plan B:** when avoiding browser inference assets is more important than local processing, and continuous microphone streaming to our server is acceptable.

**Out of scope:** wake words, speaker identification, automatic message sending and changing transcription behaviour in the initial increment.

## Research references

- [Silero VAD](https://github.com/snakers4/silero-vad)
- [Browser VAD integration](https://github.com/ricky0123/vad)
- [Browser model selection](https://github.com/ricky0123/vad/blob/master/docs/user-guide/models.md)
- [Browser integration and assets](https://github.com/ricky0123/vad/blob/master/docs/user-guide/browser.md)
- [Sherpa Silero microphone VAD example](https://github.com/k2-fsa/sherpa-onnx/blob/master/python-api-examples/vad-microphone.py)
- Existing container implementation and protocol: `docker/sherpa-onnx/server.py` and `docker/sherpa-onnx/README.md`.
