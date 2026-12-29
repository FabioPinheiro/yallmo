# Yallmo Buddy

A small **SwiftUI/AppKit macOS application**, separate from Yallmo's server. Its source includes microphone capture,
direct sherpa WebSocket streaming, transcript history, permission controls and native Unicode keyboard-event insertion.

**Fresh identity:** bundle ID / settings domain / Keychain service `fmgp.yallmo.buddy`, executable and bundle
`YallmoBuddy` / `YallmoBuddy.app`, and history under `~/Library/Application Support/YallmoBuddy/`.
This is a fresh install. No old settings, tokens or history are read or migrated; permissions must be granted to the new
app. The old installed app and its data are not deleted by these scripts. Quit the old app before launching this one so
two clients do not respond to Fn at the same time.

**Status:** the operator reports the updated build working on macOS. This is a practical smoke-test report, not a
completed acceptance matrix; the detailed native checks below remain relevant. This development environment is Linux
with no Swift compiler. Browser/packaging checks here do not establish native microphone, signing, permission or
keyboard-insertion acceptance. Wispr's proprietary implementation has not been verified; this does not claim to
reproduce its internals.

## Open the UI preview now

Open [`preview.html`](preview.html) directly in your browser:

```sh
open yallmo-buddy/preview.html
```

The original YallmoBuddy icon is included as SVG/PNG and a packaged macOS ICNS asset.

The preview has a searchable sample history, transcript details, settings and a **real optional WebSocket connectivity
probe**. Sample history is explicitly labelled and starts empty. Nothing is persisted. It cannot record a microphone or
type into another application; those are native app features. Recording is visibly disabled in the preview.

**Test connection** sends Start → Ready → Finish → Completed without audio. The container must be running. Browser
local-network restrictions may prevent this test; an engine requiring an Authorization header must be tested in the
native app instead. Tokens must never be put into URLs. The native test additionally checks HTTP readiness.

## Build and open the native app on your Mac

Requires **macOS 14+** and Xcode Command Line Tools for building. No third-party Swift packages are used.

```sh
# Only if developer tools are not installed:
xcode-select --install

# Quit every running copy of YallmoBuddy first (closing the window is not enough).
# From the repository root:
./yallmo-buddy/scripts/build-app.sh && open yallmo-buddy/build/YallmoBuddy.app
```

The script builds only the `YallmoBuddy` release executable, constructs a fresh temporary app bundle, signs and
verifies it, then publishes it as `build/YallmoBuddy.app`. It never overwrites or re-signs the published executable
in place. Signing/verification failures preserve the previous bundle; publication verification failures roll back.
Concurrent packaging and rebuilding while YallmoBuddy is running are rejected, without automatically killing anything.
It does **not** run XCTest tests by default. It does not start Docker, install anything into Applications, notarize,
publish or change your system permissions. The resulting
native app needs no Scala, Java, Node or Python installation. It is built for the build Mac's architecture.

The build message distinguishes three separate things:

- **Signing:** the script locally signs the bundle so macOS can check its integrity.
- **Installation:** it does not copy the bundle into `/Applications`; you choose where to keep it.
- **Notarization:** it does not submit the app to Apple's notarization service. That is not required for a personal local
  build; it is useful for polished distribution to other Macs.

Keep the app at one consistent path before granting permissions, for example `/Applications/YallmoBuddy.app`.
You can also keep using the build path if it stays the same. Moving the bundle or changing its development signature
can require permission reapproval. Set `YALLMO_BUDDY_SIGN_IDENTITY` if you have a suitable signing identity. Use
Apple's normal local-build approval flow; do not disable Gatekeeper or other system security globally.

## Version label and manual updates

The sidebar footer and menu-bar menu display the version of the **running app bundle**, for example
`Yallmo Buddy · v0.3.0 (build 3)`. The single source of version numbers is `Resources/Info.plist`:

- `CFBundleShortVersionString`: manually maintained major.minor.patch release version.
- `CFBundleVersion`: manually incremented integer build number for a new shared/test build.

To change a version, edit those source fields, quit Buddy completely, then rebuild using `scripts/build-app.sh`.
Reopen the rebuilt bundle or replace the entire installed app at its existing location while it is stopped (see the
installation commands below). There is no automatic updater. Never edit the installed bundle's Info.plist: that
invalidates its signature and does not change the running process. Running without a packaged bundle (`swift run`)
displays `Yallmo Buddy · unversioned build` rather than a guessed release number.

## If macOS reports `CODESIGNING / Invalid Page`

This means macOS rejected an executable page's code signature. The stack frame where it happened is not by itself
proof of a Swift callback bug. Replacing/re-signing an executable in place, especially while an old process still maps
it, is a possible cause. The packaging script now uses a fresh executable inode and a verified staged bundle instead.

Quit the app using its menu-bar **Quit YallmoBuddy** action, rebuild, then open the newly published bundle. Do not
modify its executable or other sealed files after signing, and quit installed copies before replacing them too.

```sh
./yallmo-buddy/scripts/build-app.sh && open yallmo-buddy/build/YallmoBuddy.app
# Optional on-disk signature diagnostic:
codesign --verify --strict --all-architectures --verbose=2 yallmo-buddy/build/YallmoBuddy.app
```

On-disk verification is not a runtime test and does not repair an already running process. If a fresh build still
fails, retain that verification output and the new crash report for diagnosis. Do not disable SIP, Gatekeeper,
hardened runtime, or add unsigned-executable-memory entitlements to work around this failure.

The build uses `build/.package-lock`. If a packaging process was forcibly killed, remove the empty lock only after
confirming no other build is still running. A normal failure cleans up its own lock and staging directory.

## Install or upgrade from Terminal

Quit Buddy completely using its menu-bar **Quit YallmoBuddy** action, then run from the repository root:

```sh
./yallmo-buddy/scripts/upgrade-app.sh
```

This works for both a first installation and an upgrade at `/Applications/YallmoBuddy.app`. It builds the **current
local source**, copies to a fresh staged bundle on the destination filesystem, verifies its signature, moves the
previous app aside, publishes/verifies the replacement and opens that exact installed copy. It prints the installed
version, build number, location and previous-app backup path. It does **not** fetch source updates or increment
version numbers: those come from `Resources/Info.plist`.

Settings, saved history and Keychain tokens are left untouched. Do not delete user data to upgrade. Keep using the
same installation path; macOS may still request permission reapproval after a development signature change.
On a first install, grant Microphone, Accessibility and Input Monitoring as needed. This bundle ID does not migrate
another application's data or permissions; the installer refuses to overwrite an unrelated app or a symlink.

Options:

```sh
# Include XCTest protocol/focus tests before building (may require full Xcode):
./yallmo-buddy/scripts/upgrade-app.sh --test
# Install without launching:
./yallmo-buddy/scripts/upgrade-app.sh --no-open
# Keep an existing custom installation location (the parent folder must exist and be writable):
./yallmo-buddy/scripts/upgrade-app.sh --app "$HOME/Applications/YallmoBuddy.app"
```

The command refuses to proceed while any Buddy copy is running and rechecks before replacing it; it never kills the
app automatically or uses sudo. Installation is serialized by `.YallmoBuddy-upgrade.lock` in the destination folder.
If forcibly interrupted, remove that empty lock only after confirming no upgrade is running.

Build/copy/staged-verification failures leave the installed app untouched. Final-verification failures attempt to
restore the previous bundle; if rollback cannot complete, the backup path is printed and preserved for recovery.
Successfully replaced app bundles are retained under the printed `.YallmoBuddy-upgrade.XXXXXX/previous.app` path in
the destination folder. You can manually remove an old backup after confirming the upgrade works. A launch failure
does not undo a successfully verified installation. This is a local development installer, not an automatic updater
or Apple notarization workflow.

## What the app provides

- Live workspace with language selection, Record / Stop, Cancel, partial previews and the 30-second engine limit.
- A menu-bar item and **Fn/Globe hold-to-talk**: hold to record, release to finish and type. Quick taps under 150 ms are
  ignored; Fn+another key/modifier cancels the gesture rather than intercepting ordinary Fn shortcuts. Record/Stop
  buttons still support click-to-toggle. The earlier Control–Option–Space binding is no longer used.
- Transcript history with date, duration, language, outcome, Copy, and explicit Type again for complete transcripts.
- Independent **Type at cursor** and **Copy completed text to clipboard** switches in the main window's Output box
  and Settings. These switches save immediately. Clipboard copying is off by default.
- Connection test covering HTTP readiness, WebSocket admission, selected language and explicit completion. It briefly
  occupies the engine's one recording slot, but captures no microphone, inserts no text and creates no history item.
- Microphone and Accessibility status/actions, operational diagnostics without transcript/token payloads.
- Optional bearer token stored in macOS Keychain; endpoint and nonsecret preferences stored in UserDefaults.
- Bounded, opt-in local text history. **Audio is never saved.** History is session-only by default.

## Read-aloud Teacher: select → listen → repeat

**Native validation is partial:** the operator reports the initial Teacher flow roughly working after compilation
fixes. The new 0.3.0 background synthesis optimization and detailed acceptance checks remain unverified. The browser
preview is unchanged and does not include the Teacher controls.

1. Run the existing [Kokoro service](../docker/tts/README-TTS.md) (default `http://127.0.0.1:6017`). Buddy calls it
   directly; the Yallmo server can stay stopped. Piper is also supported by selecting its service URL, usually port 6016.
2. In Settings → **Read-aloud Teacher · Local TTS**, choose **Discover voices**. The first Kokoro discovery prefers
   Heart (`af_heart`, not `ah_heart`). Choose a different installed voice if desired, adjust speed (0.5–2×), and use
   **Test Voice**. URL, model, voice, speed and the selected Command–Option shortcut save automatically. Editing the
   URL invalidates model/voice choices. A missing saved voice is an error, never a silent fallback.
3. Select text in another application and press **⌥⌘R**. Alternatively use **Speak Selection** in the menu bar or main
   window. Accessibility permission is required for selection reading. The app reads only AXSelectedText from that
   application's focused control: it does not read the entire field/document, activate the source app, simulate Copy,
   or inspect the clipboard. If the source does not expose a selection, copy text yourself and explicitly click
   **Read clipboard**, or enter text in the Teacher editor. Transcript cards also have **Read aloud**.
4. Use **Previous**, **Pause/Resume**, **Next** and **Stop** in the nonactivating floating player or main window.
   Navigation is by sentence, even when a sentence needs several requests. Closing the floating player hides it;
   use Stop to cancel. A new read, endpoint/voice/speed change, or dictation cancels the old request and playback.
   Late responses cannot restart a cancelled read. Fn remains dictation; selection shortcut options are ⌥⌘R/T/S.
5. Click **Record practice**, repeat the teacher text, then **Stop practice**. This uses the existing sherpa endpoint
   and selected recognition language, with the same 30-second limit. Compare the in-memory practice transcript with
   the reference. Practice never types, copies or adds to history, even if ordinary dictation outputs/history are on.
   This is listen-and-repeat practice, **not pronunciation grading or model/voice training**. To listen again, press
   Read aloud; starting practice always stops playback first so the recognizer does not transcribe the teacher.

Selections, speech audio, reference text and practice transcripts stay in memory, not saved history. Selected text is
sent only to the configured speech service; practice audio goes only to the configured recognition service. Remote
speech services require HTTPS; URL credentials and redirects are refused. No recognition bearer token is forwarded to
TTS. Audio is bounded to complete mono PCM16 WAVs, at the header's actual rate, up to 90 seconds per clip. Requests are
plain text, at most 500 Unicode code points and 8192 encoded bytes. After the first clip is ready, playback starts
immediately and a single producer synthesizes the following clips one by one in the background. Pending audio is
capped at **three minutes**, excluding the currently playing clip, with additional byte and item limits. Before each
request Buddy reserves room for the provider's maximum 90-second clip, so buffering can stop below three minutes
rather than overshoot it. Playback frees capacity and resumes prefetch automatically; pausing never lets the queue
grow unbounded. Stop, navigation, replacement and dictation discard the queue and cancel the producer. Background
work does not change the displayed current sentence. Selections are limited to 50,000 code points. Failures are shown
without automatic retries or engine fallback.

### Teacher acceptance checks on macOS

- Build and run `swift test --package-path yallmo-buddy`; the new `SpeechProtocolTests` cover discovery, exact JSON
  fields, Unicode/escaped input, request limits, both provider sample rates and malformed/truncated/overlong WAVs.
- With Yallmo stopped, discover and test Kokoro Heart, then explicitly switch to Piper. Verify only the selected
  service receives requests, and restarting Buddy preserves the configured endpoint/voice/speed/shortcut.
- Try selection reading in TextEdit, Chrome and VS Code with Accessibility allowed, denied and revoked. An unsupported
  selection must show an explanation; the clipboard must remain untouched and must never be read automatically.
- Check shortcut registration conflicts, changing the shortcut, and Fn dictation while the floating player is visible.
  The player and global shortcut must not steal source focus. Entering text manually requires no Accessibility access.
- Try multi-sentence text, a sentence over 500 code points, emoji, quotes and newlines; verify sentence navigation,
  pause during synthesis, ordered clips, Stop/replacement during a slow request, and discarded late responses.
  Verify the next synthesis starts while the current clip is playing, with only one request in flight. Pause for
  several minutes and confirm prefetch stops at the bounded queue; resume and verify it restarts as clips are consumed.
- Stop the selected service, select a missing voice, return invalid/oversized WAV data and simulate HTTP 503/413.
  Errors must not cause another engine to be contacted or a completed clip to replay.
- Enable typing, copying and saved history, then complete/cancel/fail practice. Neither a destination field, clipboard
  nor saved history may change. Ordinary dictation must still honor its own output preferences afterward.

Cross-client shared fixtures and automated native playback/cancellation/Accessibility integration checks remain future
validation work; pure Swift protocol tests and packaging mocks are not substitutes for these checks.

## First run

1. Start your existing sherpa container when ready; no image changes are needed for this client.
2. Default endpoint: `ws://localhost:6006/stream`. Set another port in Settings if required. Remote endpoints must use
   `wss://` with a valid certificate. The app rejects URL userinfo, query parameters and fragments.
3. Set an optional token in Settings if the engine requires it. Save settings stores it in Keychain.
4. Click **Test connection**. It reports real failure/Busy if the container is stopped or another client owns the engine.
5. Grant Microphone and Accessibility permission. Enable **Input Monitoring** for the Fn listener using the UI's Allow
   button. If macOS requests a restart, quit and reopen the app; returning to the app also rechecks permissions.
   Automatic typing can be switched off for recording/history tests without Accessibility. Record/Stop buttons work
   without the Fn listener.
6. In **System Settings → Keyboard**, set **Press Fn/🌐 key to → Do Nothing** (wording varies with keyboard/macOS).
   Change/disable Apple's double-Fn Dictation shortcut too. Quit Wispr Flow or change its Fn shortcut while testing this
   app, otherwise both apps may respond. This listener does not suppress macOS or another app's keys.
7. Focus a text field and **hold Fn/Globe**. Wait for the Recording indicator, speak, then **release Fn**. The microphone
   stops, queued audio drains, and completed text is automatically typed. No Enter/Send key is generated. The destination
   is selected at release; if another app subsequently steals focus, the transcript remains available for recovery.
8. Optionally enable **Copy completed text to clipboard** in the Output box. Turn **Type at cursor** off for
   clipboard-only operation; Accessibility permission is not required in that mode. With both off, results stay in
   history only. With both on, copying happens before typing, so a typing failure does not lose the clipboard result.

### Fn behavior and limits

- Use an Apple keyboard or a keyboard that reports the actual macOS Fn/Globe key. Many third-party Fn keys are handled
  entirely by keyboard firmware and are invisible to macOS; those cannot trigger this listener.
- The listener examines Fn flags and whether another key is pressed while Fn is held; it never reads character strings,
  stores keystrokes, or logs them. It uses a listen-only event tap and therefore needs Input Monitoring permission.
- A short tap never opens a recording. Releasing during connection/permission setup cancels it rather than starting
  capture after release. There is no always-on microphone or background pre-recording; first-use/device startup adds
  latency. Wait for Recording before speaking.
- Fn presses during an existing test/manual recording/finalization are ignored; releasing them does not stop an
  unrelated operation. Losing the listener or pressing another key during a Fn recording cancels it, without typing.
- A small watchdog checks for a missed Fn release so recording cannot depend on receiving exactly one key-up event.
- The engine still limits audio to 30 seconds. If reached while Fn remains held, capture stops and the app waits for
  release before typing. This wait is bounded to 60 seconds, after which text is kept for manual recovery instead.
- The system menu Record/Stop buttons remain available if Fn listening cannot be enabled. Shortcut customization is
  not implemented yet. Physical key delivery, permission grant/revocation, system-shortcut conflicts and device behavior
  still need validation on your Mac.

### Typing, clipboard output and focus recovery

The native app types using **Unicode keyboard events**, not automatic Cmd-V. Applications may reject synthetic
input; "Keyboard events sent" is not proof that the entire text was accepted. Verify the destination before using
Type again, especially after an interrupted insertion. Typed newlines and tabs are flattened to spaces; detected
secure/password fields are refused.

Before typing, Buddy requires a focused Accessibility element. If Chrome/VS Code's lazily initialized interface is
not ready, Buddy reads the application's AXRole and requests AXManualAccessibility or AXEnhancedUserInterface only
where advertised as writable. It retries the focus/security probe at most 16 times, 200 ms apart, with 200 ms AX
messaging timeouts. Permission loss, app termination, switching to another app, and detected secure fields stop the
attempt. Text delivery itself is never retried automatically. Returning from Buddy waits for application activation
rather than assuming it completes within a fixed 180 ms.

**Copy completed text to clipboard** is an independent, opt-in output, not a paste fallback. It replaces the existing
clipboard with the exact completed transcript (including original newlines/tabs) and leaves it there for manual paste.
It also applies to an explicit Type again, even if typing fails or no destination is available. Partial, cancelled and
empty recognition results are not automatically copied. Recording snapshots the switches at its start. With copying
off, neither recognition nor Type again touches the clipboard; the explicit Copy button still works. Turning copying
off or clearing history does not erase an already copied transcript. Other applications, clipboard managers and
system clipboard synchronization may read or retain copied text.

The current status is the **info-circle line above the transcript**, below Output. **Connection & typing diagnostics**
records AX operation names/error codes and typing failures, never the focused field's text or transcript contents.
Permission and app-compatibility tests on a real Mac remain mandatory before trusting important documents or terminals.

## History and privacy

Enable **Save transcript history on this Mac** explicitly if desired. Saved text is kept under:

```text
~/Library/Application Support/YallmoBuddy/history.json
```

History is bounded to 100 entries / about 1.5 MB of transcript text; it is not an unlimited archive. Current-session
history is not written unless saving is enabled. Saving uses a private directory/file and atomic replacement. Turning
saving off and clicking Save removes this app's saved history. Clear history asks for confirmation. An unreadable
history file is left untouched rather than overwritten automatically. Failed recognition can retain clearly marked
incomplete text for manual recovery; Cancel discards the active recording without adding a transcript.

No transcription analytics is added. The engine endpoint is the only recognition service; explicitly requested
read-aloud text goes to the separately configured speech service.
The destination application may have its own cloud synchronization. The later Yallmo integration is not implemented.

## Tests

Speech protocol and lookahead checks can run with Command Line Tools alone (no XCTest or full Xcode):

`bash yallmo-buddy/scripts/test-speech.sh`

They cover actual WAV duration, ordered buffering, the three-minute reservation, byte/item limits, reset,
malformed audio and Unicode segmentation. They do not establish native audio or network cancellation behavior.

The normal app build needs Swift developer tools, not XCTest. To explicitly run the protocol tests before packaging:

```sh
./yallmo-buddy/scripts/build-app.sh --test
```

Or run `swift test --package-path yallmo-buddy` separately. Some Command Line Tools installations do not include
XCTest. If testing fails with `unable to resolve module dependency: 'XCTest'`, use a full Xcode installation for tests,
for example with a per-command developer-directory selection (adjust the path to your installed Xcode):

```sh
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer swift test --package-path yallmo-buddy
```

This does not change the system-wide developer-tool selection. Full Xcode is not required just to package the app.
The script stops on an explicitly requested test failure; it never silently reports failed tests as passing.
Packaging flow can also be checked with `bash yallmo-buddy/ui-tests/build-script.test.sh`. Installation/upgrade flow
is checked with `bash yallmo-buddy/ui-tests/upgrade-script.test.sh`, including first install, replacement/backup,
rollback, running-app guards, destination checks, launch failures and optional tests. Both use mocked tools and
isolated temporary directories, not native compilation, signing or your real Applications folder.

Protocol tests cover partial replacement, explicit completion, ordering errors, endpoint validation and safe engine
errors. They do not verify native integration.

Fn gesture state has a standalone check runner that only needs the Swift compiler, **not XCTest or full Xcode**:

```sh
./yallmo-buddy/scripts/test-gesture.sh
```

It checks hold/release, quick taps, repeated events, modifier chords, another-key cancellation, listener interruption,
and prevention of late starts. It does not establish real macOS event-tap delivery or microphone behavior.

Output regression checks also require only the Swift compiler, not XCTest:

```sh
./yallmo-buddy/scripts/test-output.sh
```

They cover immediate/lazy focus readiness, bounded retries, focus loss before/after an AX probe, secure-field
rejection and cancellation. On macOS they also check clipboard on/off behavior, exact Unicode copying and preservation
of all existing clipboard types when disabled, using a private test pasteboard (never your general clipboard). These
checks simulate readiness; they do not prove Chrome/Electron's actual AX tree activation.

After rebuilding, manually verify on your Mac:

- Dictation and Type again in Chrome's address bar, a webpage text field, a contenteditable editor, VS Code and TextEdit,
  including immediately after launching the destination (cold accessibility tree).
- A detected password field remains blocked. Switching apps while Buddy is waiting never types into the new app.
- All four typing/copying combinations, clipboard-only operation with Accessibility denied, and switch persistence
  after quitting/reopening. With copying off, pre-existing text and non-text clipboard data remain unchanged.
- With both outputs on, a typing failure still leaves the completed transcript on the clipboard, and the status reports
  both results. Cancel, partial/error responses and empty recognition leave the clipboard alone.

The browser preview tests reuse the repository's existing Playwright installation (development-only):

```sh
npm --prefix web-harness/vite ci
# Use an installed Chromium, or install the version pinned by the web harness.
YALLMO_BUDDY_CHROMIUM=/path/to/chromium node yallmo-buddy/ui-tests/preview.test.cjs
```

These tests use a **mock WebSocket**, not real sherpa inference. They check the preview's UI and protocol probe only.
Native acceptance must separately cover permission grant/denial/revocation, TextEdit/browser/editor/terminal typing,
actual audio devices, partial/final accuracy, Stop versus Cancel, engine-down/Busy, focus changes, the 30-second limit,
clipboard preservation, history opt-in/deletion and installed/rebuilt app identity.
