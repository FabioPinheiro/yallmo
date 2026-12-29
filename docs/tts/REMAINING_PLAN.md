# Goal: recover interrupted Web reads and speak macOS selections with local voices

[Web Harness Read and Auto-read](../../web-harness/README-WEB-HARNESS.md#read-messages-aloud) already use stateless synthesis. [TtsAgent](../../server/PROTOCOL.md#local-speech-optional) deliberately saves audio. Keep those paths independent. The remaining work is below.

## Web Harness

- [ ] **Recover from synthesis failures.** Offer Retry for a busy, unreachable or timed-out service. For a missing model or voice, direct the user to the voice selector or server configuration. Retry must not replay completed clips, switch voices or resume a cancelled read.
- [ ] **Handle provider length limits.** The client already splits oversized inline WAVs. Distinguish a recoverable provider length rejection (HTTP 413) from invalid input or configuration. Verify that only the unplayed segment is split, Unicode text is preserved, and retries stop at one code point. Saved narration must still reject oversized input as a whole.
- [ ] **Make message controls easy to tap.** Verify that both Read and Stop on message cards have at least 44 × 44 CSS pixel touch targets, including in a narrow phone layout.

## Standalone Yallmo Buddy

The native implementation now includes voice discovery/settings, Speak Selection (default ⌥⌘R, configurable to
⌥⌘T/S), explicit Read Clipboard, a nonactivating sentence player and listen-and-repeat practice. Kokoro discovery
prefers `af_heart`. See the [Teacher workflow and acceptance checks](../../yallmo-buddy/README-yallmo-buddy.md#read-aloud-teacher-select--listen--repeat).
The operator reports the initial native flow roughly working after compilation fixes. Version 0.3.0 adds sequential
background synthesis while playback runs, with a three-minute pending-audio limit (reserving 90 seconds per request),
plus byte/item caps. That optimization and the detailed acceptance matrix remain unverified; the items below stay open.
The browser preview is unchanged. Practice uses sherpa but bypasses dictation typing, clipboard and history outputs.

- [ ] **Configure and test a voice.** Buddy connects directly to the [Piper or Kokoro API](../../docker/tts/openapi.yaml), without the Yallmo server. Save the URL, discovered model and voice, speed (0.5–2×) and configurable shortcut locally. Changing the endpoint invalidates stale choices. Test Voice speaks a fixed sample.
- [ ] **Speak Selection.** From the menu bar or ⌥⌘R, read the focused app’s selection using macOS Accessibility without moving focus. Explain missing permission and offer to open settings. If no selection is available, offer explicit Read Clipboard. Never change the clipboard, read it automatically, or save selection text to history.
- [ ] **Control playback.** A floating player shows sentence progress, Previous, Pause/Resume, Next and Stop. Navigation follows sentences even when one requires several clips. Stop, replacement and dictation cancel pending playback and discard late results. Fn stays assigned to dictation. Verify sequential background synthesis, bounded buffering while paused, and automatic refill as playback consumes clips. Test with the Yallmo server stopped.
- [ ] **Verify both clients against the same fixtures.** Check discovery, selected route and request body, the 500-code-point and 8192-byte encoded limits, emoji and escaped text, and ordered playback with one request in flight. Validate complete mono PCM16 WAVs at their actual rates (Piper 22,050 Hz, Kokoro 24,000 Hz). Reject truncated or oversized audio and durations over 90 seconds. Never contact an unselected engine, even on failure.

## Legacy stores only

- [ ] **Verify offline migration before deployment to an affected store.** Follow the [legacy store guidance](../../server/PROTOCOL.md#legacy-speech-stores) on a backup copy. Verify that the new build opens it and that unrelated messages, session heads, ordinary attachments and shared blobs are unchanged. No startup migration is planned.
