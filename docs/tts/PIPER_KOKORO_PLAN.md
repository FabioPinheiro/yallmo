# Goal: read text aloud in Yallmo with local voices

**Done:** The [Piper and Kokoro services](../../docker/tts/README-TTS.md) and their shared [HTTP API](../../docker/tts/openapi.yaml) are complete. Both support model and voice discovery and return WAV audio. Choosing a default voice or engine is not a prerequisite for integration.

**Next: integrate local speech playback with Yallmo.** The proposed first client is [Yallmo Buddy](../../yallmo-buddy/README-yallmo-buddy.md), starting with a short sample in Settings. Buddy does not yet have TTS controls.

## Acceptance criteria for Buddy

- Users can configure both service URLs, select an engine and see only its installed voices. Switching engines and relaunching Buddy preserve each engine’s preferred voice.
- Play reads the same sample with either engine at the sample rate declared in the WAV header.
- Stop, switching engines or starting dictation stops playback and prevents a pending response from playing later. No audio plays while the microphone is recording.
- If a service or voice is unavailable, Buddy explains the failure without silently switching engines or blocking dictation. Speech playback does not use dictation credentials or write to transcript history.

**Open scope question:** Should the first version also read user-entered text, or is a Settings sample enough?
