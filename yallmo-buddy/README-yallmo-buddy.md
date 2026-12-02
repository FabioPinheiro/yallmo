# Yallmo Buddy

A small **SwiftUI/AppKit macOS application**, separate from Yallmo's server. Its source includes microphone capture,
direct sherpa WebSocket streaming, transcript history, permission controls and native Unicode keyboard-event insertion.

**Fresh identity:** bundle ID / settings domain / Keychain service `fmgp.yallmo.buddy`, executable and bundle
`YallmoBuddy` / `YallmoBuddy.app`, and history under `~/Library/Application Support/YallmoBuddy/`.
This is a fresh install. No old settings, tokens or history are read or migrated; permissions must be granted to the new
app. The old installed app and its data are not deleted by these scripts. Quit the old app before launching this one so
two clients do not respond to Fn at the same time.

**Status:** the earlier prototype has been built and exercised by the operator on macOS; this newly branded build still
needs a Mac rebuild. This development environment is Linux with no Swift compiler. Browser/packaging checks here do not
establish native microphone, signing, permission or keyboard-insertion acceptance. Wispr's proprietary implementation
has not been verified; this does not claim to reproduce its internals.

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

## Fresh installation from Terminal

Quit the previous app first; deleting its bundle alone does not stop a running Fn listener. After building, this installs
YallmoBuddy without copying any previous app data. An existing YallmoBuddy bundle is moved aside before copying, never
overwritten in place. The previous app is left for you to delete.

```sh
(
  set -e
  ./yallmo-buddy/scripts/build-app.sh
  if [ -e /Applications/YallmoBuddy.app ]; then
    backup=$(mktemp -d "${TMPDIR:-/tmp}/YallmoBuddy-backup.XXXXXX")
    mv /Applications/YallmoBuddy.app "$backup/YallmoBuddy.app"
    echo "Previous YallmoBuddy build: $backup"
  fi
  ditto yallmo-buddy/build/YallmoBuddy.app /Applications/YallmoBuddy.app
  codesign --verify --strict /Applications/YallmoBuddy.app
  open /Applications/YallmoBuddy.app
)
```

Grant Microphone, Accessibility and Input Monitoring to **YallmoBuddy** as a new application. Its new bundle ID does
not reuse the previous application's permission grants or preferences.

## What the app provides

- Live workspace with language selection, Record / Stop, Cancel, partial previews and the 30-second engine limit.
- A menu-bar item and **Fn/Globe hold-to-talk**: hold to record, release to finish and type. Quick taps under 150 ms are
  ignored; Fn+another key/modifier cancels the gesture rather than intercepting ordinary Fn shortcuts. Record/Stop
  buttons still support click-to-toggle. The earlier Control–Option–Space binding is no longer used.
- Transcript history with date, duration, language, outcome, Copy, and explicit Type again for complete transcripts.
- Connection test covering HTTP readiness, WebSocket admission, selected language and explicit completion. It briefly
  occupies the engine's one recording slot, but captures no microphone, inserts no text and creates no history item.
- Microphone and Accessibility status/actions, operational diagnostics without transcript/token payloads.
- Optional bearer token stored in macOS Keychain; endpoint and nonsecret preferences stored in UserDefaults.
- Bounded, opt-in local text history. **Audio is never saved.** History is session-only by default.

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

The native app uses **Unicode keyboard events**, not automatic clipboard replacement. Only the explicit Copy action
changes the clipboard. Applications may reject synthetic events; "Keyboard events sent" is not proof that the entire
text was accepted. Verify the destination before using Type again, especially after an interrupted insertion. Newlines
and tabs are flattened to spaces; detected secure/password fields are refused. Permission and app-compatibility tests
on a real Mac are mandatory before trusting this with important documents or terminals.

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

No transcription analytics or external text processing is added. The engine endpoint is the only recognition service.
The destination application may have its own cloud synchronization. The later Yallmo integration is not implemented.

## Tests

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
Packaging flow can also be checked with `bash yallmo-buddy/ui-tests/build-script.test.sh`; that uses mocked tools,
not native compilation or signing.

Protocol tests cover partial replacement, explicit completion, ordering errors, endpoint validation and safe engine
errors. They do not verify native integration.

Fn gesture state has a standalone check runner that only needs the Swift compiler, **not XCTest or full Xcode**:

```sh
./yallmo-buddy/scripts/test-gesture.sh
```

It checks hold/release, quick taps, repeated events, modifier chords, another-key cancellation, listener interruption,
and prevention of late starts. It does not establish real macOS event-tap delivery or microphone behavior.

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
