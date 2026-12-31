# Site Map and Layout

## site map


TODO FIXME make it look Like a folder structure
- login
- Yallmo
  - #/Chat
  - #/graph
  - #/agents
  - #/skills
  - #/providers
  - #/blobs
  - #/scalamode
  - #/wasm — WASM Apps; `#/wasm/<message-id>` selects one saved build. See [the viewer guide](../../../web-harness/README-WEB-HARNESS.md#wasm-apps).
  - #/sdlc



## Site Layout

### Shared application navigation

- **Left sidebar:** views and conversations.
- **Desktop (>700px):** navigation stays left, content in the middle, settings always open on the right; sidebars scroll independently.
- **Phone (≤700px):** tap the whole YALLMO bar to open navigation; the whole drawer scrolls.
- **Phone top row:** YALLMO on the left, the active session name (or `New conversation`) centered on Chat without a `Chat (…)` wrapper, microphone and Settings three-dot button (`⋮`) on the right; no second toolbar row. Other views keep their view names; the toolbar tooltip matches the visible caption.
- Tap the YALLMO area to open navigation; microphone/settings act independently. Desktop keeps its sidebars.
- **Floating controls:** only after the YALLMO top bar scrolls fully out of view; menu at top left, microphone and settings at top right, above the keyboard.
- Return to the top: all floating controls disappear together; use the normal top-bar controls. Keyboard resizing alone does not show them.
- **Close navigation:** tap the YALLMO bar inside the drawer, tap outside, Escape, or select a view/conversation.
- Only one side drawer opens at a time; background controls are inactive while open.

```text
Desktop: [ Navigation ] [ Content / Graph + node details ] [ Settings ]
Phone:   [ YALLMO ] [ <session name> ] [ Microphone / Settings ]
         [ Content ] + left navigation drawer OR right settings drawer
```

#### Controls & settings — right-hand drawer

- **Desktop:** always open beside the content; no opener, close button, backdrop, or blocked page.
- **Phone:** closed by default; Settings three-dot button (`⋮`) opens a right overlay, up to 360px / 90% of the screen, above the keyboard.
- **Sections, top to bottom:**
  - **Session:** on Chat, the session name followed by a single **Edit · Reload · Archive/Unarchive · Fork** action row. On Graph the heading is **Graph**, followed by metadata search, Branches, Author, Reorganize and Live. These no longer occupy a row above the content. The graph information sidebar stays separate.
  - A horizontal separator followed by **Controls & settings** introduces the existing controls below. Other pages show only **Controls & settings**, without an empty page section or separator.
  - **Agent:** chat-agent picker.
  - **Read aloud:** Browser by default. Operators can select local voices in `tts` configuration order for manual reads of visible text in Chat and Graph, including pending/detached cards without a session. Read uses stateless `speech.synthesize` and never saves text/audio or invokes an agent. Read always uses the selected voice, without fallback. Local Auto-read requires fresh in-memory consent for the selected voice, independently of the saved browser preference; voice changes and reconnect clear local consent. Only new successful replies in the visible active Chat qualify, never history, recovered replies or partial/tool output. During a read the right sidebar shows clip progress and Previous, Pause/Resume, Next and Stop buttons. Play retries the current clip if the browser blocks audio. Both browser and local voices navigate within the current message and stay paused when skipping while paused. After Stop or the last clip, the sidebar stays visible in the Stopped state; Play restarts at the beginning. Switching browser tabs or windows does not stop an existing read, although browsers and operating systems can suspend background playback. New Auto-reads still require a visible chat. Local playback caches validated clips and the split plan in memory for the current message and voice. Back and replay after Stop or completion reuse clips even during a slow prefetch. Changing message, text, voice, chat or connection clears the cache. It retains up to 64 MiB or 1,024 clips, evicting least recently used clips first, independently of the three-minute lookahead. Stop still releases players and object URLs. Closing the drawer does not cancel speech.
    - **Sentence highlight:** Manual Read and Auto-read use the playing clip, not lookahead, to highlight the current sentence in its message. Length-limited clips and local split retries share the same sentence. Pause keeps the highlight; Stop and completion clear it. CSS Custom Highlights leave Markdown, selection and links intact. Unmatched text (such as a block announcement) and unsupported browsers continue playing without a highlight.
    - **Native media controls:** `MessageSpeech` publishes the active browser/local read to a feature-detected `MediaSessionController`, independently of drawer mounting or focus. Media Session Play/Pause is idempotent; Previous/Next navigate clips (and preserve pause), and Stop cancels playback. Metadata uses the reading caption, Yallmo artist and clip number; preparing/paused/blocked reads are not reported as playing. Stop, completion, failure and context cleanup remove action handlers and metadata and reset playback state. No silent audio is used to force OS activation; native `speechSynthesis` media-key/background support remains browser/OS-dependent. Unsupported APIs/actions leave the in-app player usable. Seeking by seconds and lock-screen replay after completion are not exposed.
  - **Live dictation:** start/stop, language, transcription agent, preview, cancel; Chat only when available.
  - **Batch dictation (DEBUG only):** record/stop, timer and discard immediately after Live dictation; Chat only when the batch transcriber is available.
  - **Compact view:** group intermediate messages.
  - **Shared action stack (no Connection, Development or Interface headings or internal separators):** connection status, Reconnect, optional Rebuild & restart, DEBUG and commands/keyboard shortcuts.
    - **Rebuild & restart (authenticated administrator plus detected Linux user-unit support only):** with native modal confirmation, one-shot RPC submission and bounded read-only readiness checks. All active work is interrupted; returning to the site requires sign-in. `initialize.identity.admin` and advertised `server.restart` are both required; admin alone does not establish host support. Users default to `admin: false`; configure `users.<name>.admin: true` in the private server config to grant authority. Manual/non-systemd/non-Linux hosts run normally with no control.
  - **Account <username>:** username appears in the heading (no “Signed in as” line), followed by Log out.
- The whole drawer scrolls, including the preview; changes apply immediately.
- The live-dictation preview is hidden when idle and empty. It appears during capture/finalization or when retained transcript text or a failure needs review; hiding it never clears text or stops capture.
- **Close on phones:** tap outside, Escape, or ✕; focus returns to the opener.
- Closing preserves recording, preview, draft, and Graph selection/details.
- Quick microphone and settings control the same recording; agent selection is inside settings, not a floating icon.
- Commands open a separate palette; desktop settings stays visible, the phone drawer closes first.


##### Sidebar draft

```text
┌──────────────────────────────────┐
│ Controls & settings          ✕   │
├──────────────────────────────────┤
│ AGENT                            │
│ Chat agent                       │
│ [ Ananse                     ▾ ] │
├──────────────────────────────────┤
│ READ ALOUD                       │
│ [ Browser default            ▾ ] │
│ [ Auto-read                    ] │
│ Reading · New reply       [Stop] │
├──────────────────────────────────┤
│ LIVE DICTATION                   │
│ [ 🎙 Start live dictation      ] │
│ Language                         │
│ [ English                    ▾ ] │
│ Transcription agent              │
│ [ Transcriber                ▾ ] │
│ Preview                          │
│ ┌──────────────────────────────┐ │
│ │ Your words appear here…      │ │
│ └──────────────────────────────┘ │
├──────────────────────────────────┤
│ [ Compact view                 ] │
├──────────────────────────────────┤
│ ● Connected                      │
│ [ Reconnect                    ] │
│ [ Rebuild & restart (if enabled)] │
│ [ DEBUG: Off                   ] │
│ [ Commands & shortcuts         ] │
├──────────────────────────────────┤
│ ACCOUNT Fábio                    │
│ [ Log out                      ] │
└──────────────────────────────────┘
```

- Example values; the whole panel scrolls. ✕ appears on phones only.
- While recording: **Stop live dictation** and **Cancel** are available.
- Transcription-agent picker appears when multiple agents are available.


### Page #chat

The transcript and composer fill the content area. A **Session:** heading, session name and single-row **Edit · Reload · Archive/Unarchive · Fork** actions are at the top of the right-hand panel, above a horizontal separator and the **Controls & settings** heading (the three-dot drawer on phones), not above the transcript. Closing and reopening the drawer preserves title drafts. The rename keyboard command opens the drawer when necessary. **Fork** opens a native **Create Session** dialog at the captured saved head. The default `fork-<headMessageId>` title is editable; **Cancel**/Escape do nothing, and **Create Session** creates a new session without changing the source or its draft. The new session joins the conversation list; it is not automatically opened.

The composer has no visible “Message” label (the text area keeps a screen-reader label) and no actions row. A compact circular up-arrow Send button sits to the right of the text area. Waiting/recovery status and conversation notices, including terminal errors, appear in a single local grey `message message-fake` card at the end of the transcript, never as a persisted message or usage entry. Terminal notices remain in that card for review after the pending turn resolves; agent-selection warnings remain near the input. Batch dictation lives beside Live dictation in the debug-only settings controls, not in the composer.

### Page `#/graph` — layout draft

In addition to the shared rightmost Controls & settings panel, the graph has two navigation/detail panes:

- **Application sidebar, on the left:** shared navigation and conversation/session list.
- **Information sidebar, on the right:** details and reply controls for the selected graph node. Have two format:
  - **Message information**
  - **Session information**

#### Desktop layout

```text
+----------------------+---------------------------------------------------------------+
| Application sidebar  | Graph viewport                  | Message information [Focus] |
| Views                |                                 +-----------------------------+
| - Chat               |                                 | Scrollable information body |
| - Conversation graph |                                 |                             |
| - Other views        |                                 |                             |
| Conversations        |                                 |                             |
| - Session A          | Message nodes and ancestry      | Inline metadata             |
| - Session B          | edges, including forks          | Related messages / sessions |
| - ...                |                                 | Loaded skills               |
|                      | Session markers point to heads  | Message content             |
|                      |                                 |                             |
|                      |                                 +-----------------------------+
|                      |                                 | Message...                  |
|                      |                                 |                 [Send reply]|
+----------------------+---------------------------------+-----------------------------+
                                                        ^
                                               Draggable resize divider
```

The redundant “Conversation graph” title bar is omitted. The main content starts with the graph viewport. Search, filters, Reorganize and Live are in the separate rightmost **Controls & settings** panel, above Agent. On phones, open the three-dot button (`⋮`) to reach them; choosing a search result closes the drawer and reveals the selected node. The diagram above omits this shared rightmost settings column.

The information header switches between **Message information** and **Session information**. It contains only **Focus** as its action; there are no **Close** or **Information** buttons.

With no selected node, the information sidebar is hidden and the graph uses the entire graph stage. The application sidebar remains independent.

#### Graph toolbar

Mounted once in the right-hand controls panel while Graph is active. The renderer owns the external controls slot and removes its toolbar when destroyed; route changes do not leave duplicate controls. Chat controls are Laminar-owned and mount only while Chat is active.

| Control | Layout and behavior |
| --- | --- |
| Search | Searches message IDs, roles, authors and session titles. Results appear below the field only while searching. This is metadata search, not message-content search. Selecting a result opens its information and navigates to it. |
| Branches | Native select with **All**, **Current**, and **Current + fork**. **Current + fork** is the default. |
| Author | Native dropdown: **ALL** (default), **ME**, then individual human and non-human author IDs |
| Reorganize | Explicitly rebuilds the top-down layout with oldest-to-newest root and sibling-branch ordering, then fits the visible graph. Applies historical reordering for late arrivals. Preserves selection, information, filters, messages and session heads. Disabled for an empty inventory. |
| Live | Checked by default. Controls incoming graph updates; it does not execute an agent. |

Branch visibility:

- **All:** all graph inventory, including unrelated conversation roots.
- **Current:** the selected message's ancestry and descendants; selecting a session anchors this view at its head.
- **Current + fork:** also retains alternative branches at every ancestral split, including their descendants and associated session markers. Selecting a newer fork must not hide earlier forks.

Graph ordering and stability:

- **Vertical position follows ancestry**
- **Horizontal tree order uses the root message's creation timestamp**
- **Sibling branches use the first child's creation timestamp**

### Interrupted tool calls

Chat marks unanswered calls inline and shows **Recover from here…** directly on the earlier prompt or completed result. Compact view keeps that row and unanswered calls outside collapsed groups. Graph shows the same controls on message cards in the selected session's inspector; selecting a bare message switches to branch mode instead.

The native review dialog lists records leaving the active path, highlights later user prompts and warns that external changes cannot be undone. **Cancel** has initial focus. **Move back** moves only the session pointer, keeps the draft and pauses. After review, explicitly **Continue** or send a new prompt.

### Session creation confirmation

Chat **Fork** and Graph message **New Session** share one application-owned native modal. It captures the message before opening, focuses the title input and provides exactly **Cancel** and **Create Session** buttons. Confirmation validates a nonblank single-line title (up to 256 characters), generates one stable session ID, and submits `sessions.create` once with the captured head and title. Closing with Cancel/Escape or changing routes makes no request. Disconnection closes unsubmitted dialogs; uncertain submitted outcomes still require explicit review and are never automatically replayed. Graph acknowledgements update markers even while Live is paused. The title is persisted in the creation request, not by a later rename.
