# YallmoBuddy — native macOS voice companion

Status: SwiftUI/AppKit implementation and browser UI preview are present. The operator reports the updated build
working on macOS; the full native acceptance matrix is not yet recorded. Fresh identity: `fmgp.yallmo.buddy`; no old
settings/history/token migration. See `README-yallmo-buddy.md` for build and preview instructions. The operator removed
the Scala/JVM requirement: this is a thin native client, not a packaged Yallmo runtime. Docker was not started or changed.

The UI includes history/search, live preview, engine testing, permissions and settings. The insertion adapter
uses native Unicode keyboard events; this is a prototype choice, not a claim about Wispr's proprietary internals.
Native Output switches independently control typing and opt-in clipboard copying (off by default); both persist
immediately. A completed transcript is copied before attempting typing when enabled, and explicit Type again uses
the current copy preference. Partial/cancelled/empty recognition never automatically writes to the clipboard.

The operator reported Chrome/VS Code failures with "Cannot verify a focused input" while physical typing worked.
The adapter now performs bounded accessibility warm-up/retries rather than requiring a focused element on the first
query, retaining permission/focus/secure-field checks. AX errors are surfaced without reading destination text.
The operator subsequently reported the updated build working. Detailed Chrome/VS Code and safety acceptance checks
remain documented in the README; Linux checks alone cannot establish the fix.

`scripts/upgrade-app.sh` is the unified local install/upgrade entry point: it rebuilds, stages/verifies, replaces
at a stable installation path, retains the previous bundle and opens the installed copy. Version/build metadata
comes from the source Info.plist, never an automatic version bump. User data is not reset or migrated by upgrading.

## Read-aloud Teacher implementation (pending macOS verification)

Buddy now has an independent direct Piper/Kokoro HTTP client, saved voice/speed/shortcut settings, explicit selection
and clipboard readers, sentence playback in a nonactivating floating panel, and Record practice. Initial Kokoro voice
discovery prefers Heart (`af_heart`). Selection and practice text/audio are memory-only. Practice uses sherpa with
ordinary dictation outputs disabled and never adds history, including on failure. Fn continues ordinary dictation.
No Yallmo server or embedded runtime is needed. Version 0.3.0 (build 3) adds one sequential background synthesis
producer while playback runs. Pending audio is bounded to three minutes with worst-case per-request reservations,
plus byte/item caps; Stop/navigation/replacement/dictation discard the queue. The operator reports the initial native
flow roughly working after compilation fixes, but this optimization still needs native validation. See the [README](README-yallmo-buddy.md#read-aloud-teacher-select--listen--repeat)
for usage, boundaries and outstanding acceptance checks. Native compilation, AX focus/permissions, shortcut delivery,
playback cancellation and shared cross-client fixtures still need verification; this is not an acceptance claim.

## Required experience

Like Wispr Flow: press a button/global shortcut, speak, stop/release, and have the finished transcript inserted
automatically at the cursor in the active application. A clipboard-only result requiring the user to paste is not the
normal workflow. The utility should not steal focus. Do not synthesize Enter/Send after inserting text.

Wispr's actual insertion mechanism is not yet verified. Do not claim it types individual Unicode key events, writes
Accessibility text attributes, or temporarily uses the clipboard and posts Cmd-V without source evidence. These can
produce similar user experiences but have different compatibility and permission trade-offs.

## Minimal implementation direction

Prefer Swift/AppKit with native audio APIs. No JVM, Scala runtime, embedded AgentCatalog, browser or Yallmo server is
required for the first version.

```text
button / global shortcut
          |
native microphone capture + PCM conversion
          |
ws://127.0.0.1:6006/stream -> existing sherpa Docker container
          |
partial/final/completed messages
          |
automatic insertion at the cursor
```

The native application only needs:

- Fn/Globe hold-to-talk, a Record/Stop button fallback, status indicator, and minimal endpoint/language settings.
- Microphone authorization, capture and conversion to mono 16 kHz little-endian PCM16.
- A small WebSocket client for the existing version-1 engine protocol.
- Automatic cross-application text insertion via a small native adapter; compare its behavior with Wispr when research access is available.
- Bounded capture/send queues, explicit Stop/Cancel, and clear engine-down/Busy errors.
- A normally installed `.app` with a stable bundle identifier; signed/notarized distribution where appropriate.

Use the existing engine protocol/fixtures as the contract. Wait for Ready before forwarding audio; send Finish on Stop,
wait for explicit Completed, and insert the finished transcript once. Closing the stream cancels rather than finishes.
No engine modification is needed for this first bounded client.

## Permissions to confirm on the target macOS

- Microphone consent and `NSMicrophoneUsageDescription`; audio-input entitlement for the chosen signing configuration.
- Accessibility/system-control access for cross-application insertion. Verify actual labels and APIs on the target OS.
- The selected Fn/Globe hold-to-talk control uses a listen-only CoreGraphics event tap and Input Monitoring access.
  It reads Fn flags/chord activity, not character strings. It never suppresses keys or logs keystrokes. macOS Fn actions
  and other dictation applications' Fn bindings must be disabled/changed to avoid conflicts.
- Apple Speech Recognition is not used: recognition happens in sherpa.
- Screen Recording is not required for the proposed microphone-only feature.
- Avoid AppleScript/System Events unless research establishes a reason; those can add Automation permissions.

User consent, signing entitlements and notarization are separate concerns. A signed app cannot grant its own access.
Native packaging and actual permission/input behavior must be verified on macOS; Linux/SBX checks are insufficient.

## Wispr-specific research blocker

Requests to `wisprflow.ai` and `docs.wisprflow.ai` returned an environment policy response requiring domain approval.
Search-engine access was blocked too. Official Wispr behavior/internals have therefore not been verified in this run.
Approval is needed before making claims from those sites. Apple documentation access was similarly blocked earlier.

After access is available, verify Wispr's documented:

1. Toggle versus hold-to-talk behavior and stop-to-insertion flow.
2. Accessibility/microphone requirements and any Input Monitoring requirement.
3. Whether insertion uses synthetic typing, clipboard-backed paste, Accessibility writes, or documented fallbacks.
4. Clipboard behavior and focus behavior, without assuming proprietary implementation details that aren't public.

## Existing implementation references inspected

These are supporting references, not evidence of Wispr's implementation:

- [KeyboardShortcuts](https://github.com/sindresorhus/KeyboardShortcuts) and its [Carbon implementation](https://github.com/sindresorhus/KeyboardShortcuts/blob/main/Sources/KeyboardShortcuts/HotKey.swift): registered global key-down/key-up callbacks.
- [VoiceInk](https://github.com/Beingpax/VoiceInk): native microphone authorization and cross-application insertion. GPLv3; studying behavior is not permission to copy its implementation into another license.
- [Handy](https://github.com/cjpais/Handy) and its [macOS paste handling](https://github.com/cjpais/Handy/blob/main/src-tauri/src/paste_tx/macos.rs): automatic insertion and documented clipboard-restoration races.

A generated Cmd-V can provide automatic keyboard-like insertion without a manual paste step; that does not prove
Wispr uses it. Conversely, direct Unicode event injection is not guaranteed to work identically in every application.
The selection should be based on evidence and tests, not an assumed requirement to embed a large runtime.

## Later Yallmo integration

Keep a narrow transport adapter so the native client can later target Yallmo's authenticated `audio.*` RPC, explicitly
selecting a configured streaming agent, instead of connecting directly to the container. That does not require embedding
Scala in the Mac application. Optional additional Yallmo text-agent processing can be a separate later feature.

## Current engine constraints

The wrapper accepts one active stream, chunks up to 6,400 bytes and at most 960,000 PCM bytes (about 30 seconds).
Honor these limits initially. Longer dictation needs a separate bounded engine/client design, not blind reconnect or
replay. The browser and Mac client will contend for the same engine slot if both record simultaneously.
