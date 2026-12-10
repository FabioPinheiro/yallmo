# Android native read-aloud — draft implementation plan

**Status:** Draft recommendation; not approved or implemented.

**Goal:** Reuse the Web Harness interface in an Android app, generate speech with Android's installed
text-to-speech engine, and keep prepared audio playing when the screen is locked or another app is open.

## 1. Recommendation and scope

Build a small Android wrapper with a trusted WebView and a native speech/playback module. Keep ordinary browsers
on the existing browser-speech implementation. Start with a platform proof before choosing a wrapper framework
or committing to a distribution/build setup.

The native path is:

```text
Existing Read / Auto-read controls
  -> trusted, versioned web-to-native interface
  -> Android TextToSpeech.synthesizeToFile
  -> temporary app-private audio files
  -> AndroidX Media3 player + MediaSessionService
  -> speaker/headphones + notification/lock-screen controls
```

This does not require a Yallmo speech server, a new agent, or a browser-downloaded speech model. Android's selected
speech engine may still need a voice-data download and may use a network service. Require an installed offline
voice for an explicit offline mode; do not silently substitute a network voice.

A SPA is a single-page application. A PWA is an installable website. Merely installing the website as a PWA, or
putting it in a plain WebView, does **not** expose Android's native TTS file-generation capability. The native
integration is essential. A Trusted Web Activity is not a substitute for this interface either.

### First-release scope

- Read one message at a time; a new request replaces the previous request, with no implicit history queue.
- Preserve the current verbatim message text, including Markdown/code. No summary or text-generation step.
- Generate all bounded chunks for a request before playback in the first version. This prioritizes predictable
  background playback over low initial latency; progressive synthesis can be evaluated later.
- Play/pause/stop from Android media controls; stop/replace from the web interface.
- Continue an accepted, prepared playback request through screen lock and ordinary app backgrounding.
- Keep existing Auto-read eligibility: only newly completed replies from eligible submissions, not history replay.
- No new claim that chat execution, WebSocket connectivity, or newly arriving Auto-read replies work while the
  WebView is suspended. Native background chat/submission ownership would be a separate project.
- No microphone permission for read-aloud; retain existing dictation permissions and behavior separately.

## 2. Current implementation and integration points

Inspect these files again before implementation; this draft describes the current source, not a new contract:

- `web-harness/src/main/scala/fmgp/yallmo/webharness/MessageSpeech.scala`: owns Read/Stop, Auto-read preference,
  replacement/cancellation, playback callbacks, browser start/completion timeouts, and per-control unmount stops.
  Its `Playback` interface already provides a useful seam for browser and native adapters.
- `web-harness/src/main/scala/fmgp/yallmo/webharness/MessageText.scala`: `forSpeech` currently preserves text verbatim.
- `web-harness/src/main/scala/fmgp/yallmo/webharness/ChatView.scala`: selects completed replies for Auto-read;
  visibility, conversation changes and unmount currently stop speech.
- `web-harness/src/main/scala/fmgp/yallmo/webharness/App.scala`: selects browser playback and wires application,
  disconnect, capture and page lifecycle stops.
- `web-harness/src/test/scala/fmgp/yallmo/webharness/MessageSpeechSuite.scala`: existing playback/preference tests.
- `web-harness/README-WEB-HARNESS.md`, “Read messages aloud”: current user-facing behavior.

**Important:** swapping the playback adapter alone will not solve background reading. The current UI deliberately
stops speech when hidden, and its short browser-start deadline is unsuitable for native file generation.

## 3. Ownership and the native interface

Keep a deep native module: engine initialization, chunking, temporary files, playback, audio focus, foreground
execution, notification controls and cleanup live behind one small interface, not in Scala.js UI handlers.

Proposed interface, subject to the proof:

- A version/capability handshake: availability, initialization status, offline-voice readiness and supported controls.
- `read(requestId, text)`: validates and replaces the current request; acknowledges acceptance or a typed rejection.
- `stop(requestId)`: idempotently cancels synthesis/playback for that request only.
- A state subscription/snapshot: `idle`, `preparing`, `playing`, `paused`, `completed`, `cancelled`, or `failed`, keyed
  by request ID. Pause/resume initially belong to native media controls, not additional web commands.

The native module is authoritative after admission. Browser callbacks are observers, not the clock that keeps
playback alive. The same interface should be exercised by automated tests using fake engines and players.

Requirements:

- Ignore late synthesis/player events for replaced or cancelled IDs; old cancellation must not stop a newer request.
- Distinguish accepted/preparing from audibly playing. Show preparation in the UI and allow Stop during preparation.
- Replace browser-specific timers with adapter-aware preparation deadlines and native-owned playback deadlines.
  JavaScript timer throttling must not cancel valid native playback after the screen locks.
- On UI resume, fetch the native snapshot and reconcile state before accepting new commands; do not replay requests.
- A full web-document reload is not ordinary Activity recreation: stop the old request and invalidate its interface
  session. Android Activity recreation may reconnect to the still-running native module without restarting speech.

### Lifecycle policy to implement explicitly

| Event | Proposed Android behavior |
| --- | --- |
| Screen locked / app backgrounded | Continue prepared playback; native module owns it. |
| Return to app / Activity recreated | Reconcile native state; do not restart the text. |
| Read another message | Cancel old work and replace atomically. |
| Stop / Auto-read disabled | Cancel active work and remove temporary audio. |
| Switch conversation or deliberately leave the owning message view | Preserve existing stop behavior. |
| Start microphone capture | Stop speech first; retain the existing capture exclusion. |
| RPC disconnect while backgrounded | Allow the already-admitted local playback to finish; no new work. |
| Logout, account/server change, or navigation outside the trusted app document | Stop playback, clear files and invalidate the interface session. |
| Force-stop, process death, explicit native Stop | Stop; no automatic recovery or replay. |

Keep browser lifecycle behavior unchanged. Separate background visibility from deliberate navigation, logout and
security teardown; do not simply remove every existing `speech.stop()` call. Ensure a background disconnect cannot
later restart a request or admit speech from a stale chat session.

## 4. Native synthesis and media playback

1. Initialize Android `TextToSpeech` asynchronously. Discover engine/voice availability and handle missing language
   data, unsupported languages, engine failure and user cancellation with actionable messages.
2. Select an installed offline voice when offline mode is enabled. Check engine-reported network requirements and
   verify the claimed offline behavior on a real device with networking disabled. Do not promise that arbitrary
   third-party speech engines honor privacy settings.
3. Split long text without dropping/reordering content, respecting `TextToSpeech.getMaxSpeechInputLength()`.
   Set explicit total text, chunk-count, preparation-time and generated-byte limits in the platform proof.
4. Use `synthesizeToFile` with request/chunk IDs and completion/error callbacks. Only admit successfully completed
   files to playback. A cancelled request must never publish late output to the player.
5. Keep output in an app-private, non-backed-up temporary location with unpredictable names, no exported file
   access and no transcript text in filenames/logs. Delete partial/completed output on cancellation, completion,
   logout and failure; sweep abandoned files on startup. Enforce a disk budget and handle storage exhaustion.
6. Play the prepared files as an ordered Media3 playlist. Verify engine output compatibility, chunk transitions,
   pause/resume and end-of-playback cleanup rather than assuming a particular encoding or seamless joins.
7. Use `MediaSessionService` and a media-playback foreground service with correct service declarations,
   permissions and notification/channel behavior for the selected Android target SDK. Admit the initial request
   while the Activity is visible/user-authorized; do not rely on unrestricted foreground-service starts in the background.
8. Confirm what is allowed during synthesis/preparation, including notification timing and service-start deadlines,
   against current Android guidance. If preparation cannot safely continue in the background, cancel it with a clear
   status and require the app to stay visible until audio is ready; background synthesis is not an MVP guarantee.
9. Handle audio-focus loss, calls, output-device changes/headphone removal and native Stop predictably. Display
   generic media metadata by default so private conversation text is not exposed on the lock screen.
10. Release TTS/player resources, audio focus, foreground state and notifications when idle. Do not request blanket
    battery-optimization exemptions as the default solution.

A foreground service improves background playback but does not make the app immortal. Force-stop, process death,
OEM battery restrictions, missing voices and storage failures remain possible and must be documented honestly.

## 5. WebView trust and security

- Decide whether the wrapper loads bundled web assets or one explicitly trusted HTTPS origin. Document authentication,
  WebSocket configuration and asset/native-version compatibility before implementation.
- Prefer origin-restricted AndroidX WebKit messaging with main-frame validation. Do not expose a broad
  `addJavascriptInterface` object to arbitrary pages, frames or remotely supplied HTML.
- Allow only the minimum speech commands with strict payload schemas, request/session IDs, size limits and rate limits.
  No arbitrary native method calls, file paths, URLs, JavaScript evaluation or credential access.
- Disable/remove the interface on non-allowlisted navigation; send external links to the system browser. Reject TLS
  errors and mixed content. Keep ordinary transcript content inert and audit any HTML rendering/XSS paths.
- Treat a trusted-origin script compromise as native speech access: origin checks do not replace web content security.
- Do not persist message text or audio beyond the active request. No audio/transcript analytics or backend upload.
- Restrict external media controllers to intended transport actions; do not allow them to inject arbitrary speech text.

## 6. Implementation phases

- [ ] **Phase 0 — native feasibility spike.** On the target Android phone, synthesize a bounded real message using an
  offline voice, play its file with Media3, lock the screen and switch apps. Exercise media controls, focus loss and
  cleanup. Record Android/engine versions, latency, output size and foreground-service constraints. Choose explicit
  request limits. Stop and revise the design if these checks fail.
- [ ] **Phase 1 — wrapper/build choice.** Select a minimal Kotlin/WebView wrapper or a framework with a narrow native
  plugin. Decide SDK levels, trusted content loading, signing/distribution, authentication and upgrade compatibility.
  Keep Android build/release tooling separate from the existing sbt web build unless justified otherwise.
- [ ] **Phase 2 — native module and tests.** Implement the synthesis/playback state machine, cancellation, bounded files,
  media controls and foreground ownership; test through the interface with controlled engine/player fakes.
- [ ] **Phase 3 — trusted interface.** Add origin/session checks, capabilities, request validation, snapshots and native
  state notifications. Test untrusted frames/navigation, malformed requests and incompatible versions.
- [ ] **Phase 4 — Web Harness adapter.** Select native playback only after a successful handshake; retain browser speech
  elsewhere. Update preparing/paused states, timeout ownership and the specific lifecycle policies above. Preserve
  text preparation, replacement, capture exclusion and Auto-read eligibility. Never fall back to another engine
  halfway through a failed request without explicit user action.
- [ ] **Phase 5 — acceptance and documentation.** Run the matrix below on a real phone, update Read/Auto-read usage docs,
  record measured limits and remaining issues, and only then label background reading supported.

## 7. Validation and acceptance

Automated checks:

- Existing browser Read/Stop and Auto-read tests remain green; no history replay or microphone capture regression.
- Native module: async initialization, text limits/chunk order, cancellation in every state, replacement races, late
  callbacks, offline-voice rejection, disk exhaustion, deadlines, idempotent cleanup and process-start orphan sweep.
- Interface: origin/frame/version/session rejection, bounded inputs, snapshot reconciliation, no duplicate playback
  after resume/reload and no private text in logs or media metadata.
- Lifecycle: hidden browser still stops; backgrounded Android playback continues; explicit navigation/logout stops;
  background disconnect does not cancel admitted local audio or admit new speech.

Real-device release gates:

- Begin reading in the visible app, wait for prepared playback, lock for several minutes and listen through completion.
- Repeat with another app foregrounded; exercise play/pause/stop from notification and lock screen.
- Test a short message and a long chunked message, code/Markdown, non-ASCII text and each language we claim to support.
- Test offline operation after voice installation, missing voice data, denied applicable notification permissions,
  low storage, interrupted preparation, engine failure and service-start rejection.
- Test calls/audio focus, headphones/Bluetooth changes, Activity recreation, page reload, network disconnect,
  explicit logout, force-stop and relaunch. Check that audio does not unexpectedly resume and files are cleaned up.
- Record preparation latency, gaps between chunks, peak temporary storage and battery observations. Emulator/unit
  results alone do not establish locked-screen behavior on the target device or across Android manufacturers.

**MVP acceptance:** an explicitly started, bounded request plays its locally generated audio with the screen locked,
can be controlled/stopped outside the app, preserves existing browser behavior, and neither leaks nor indefinitely
retains transcript/audio data. Background generation and background arrival of new replies are separate guarantees.

## 8. Decisions still open

- Minimum/target Android SDK and supported device/engine matrix.
- Minimal native wrapper versus an existing wrapper framework; bundled assets versus a trusted hosted origin.
- Supported languages/voices, initial offline-mode default and installation/settings UX.
- Request limits and acceptable full-generation startup delay; whether later work needs progressive generation.
- User-visible Android background-reading preference and pause/resume representation in the existing web controls.
- Signing/distribution route and how native-interface compatibility is coordinated with web deployments.

## 9. References to verify during implementation

- [Android TextToSpeech](https://developer.android.com/reference/android/speech/tts/TextToSpeech)
- [Android Voice capabilities](https://developer.android.com/reference/android/speech/tts/Voice)
- [Media3 background playback](https://developer.android.com/media/media3/session/background-playback)
- [Foreground-service restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [Android WebView native-interface risks](https://developer.android.com/privacy-and-security/risks/insecure-webview-native-bridges)
- [AndroidX WebViewCompat](https://developer.android.com/reference/androidx/webkit/WebViewCompat)

These are implementation verification sources, not claims that a platform spike has already passed.
