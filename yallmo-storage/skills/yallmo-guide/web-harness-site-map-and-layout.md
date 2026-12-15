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
  - #/sdlc



## Site Layout

### Shared application navigation

- **Left sidebar:** views and conversations.
- **Desktop (>700px):** navigation stays left, content in the middle, settings always open on the right; sidebars scroll independently.
- **Phone (≤700px):** tap the whole YALLMO bar to open navigation; the whole drawer scrolls.
- **Phone top row:** YALLMO on the left, `Title (<session name>)` centered, microphone and Settings gear on the right; no second toolbar row.
- Tap the YALLMO area to open navigation; microphone/settings act independently. Desktop keeps its sidebars.
- **Floating controls:** only after the YALLMO top bar scrolls fully out of view; menu at top left, microphone and settings at top right, above the keyboard.
- Return to the top: all floating controls disappear together; use the normal top-bar controls. Keyboard resizing alone does not show them.
- **Close navigation:** tap the YALLMO bar inside the drawer, tap outside, Escape, or select a view/conversation.
- Only one side drawer opens at a time; background controls are inactive while open.

```text
Desktop: [ Navigation ] [ Content / Graph + node details ] [ Settings ]
Phone:   [ YALLMO ] [ Chat (<session name>) ] [ Microphone / Settings ]
         [ Content ] + left navigation drawer OR right settings drawer
```

#### Controls & settings — right-hand drawer

- **Desktop:** always open beside the content; no gear, close button, backdrop, or blocked page.
- **Phone:** closed by default; Settings gear opens a right overlay, up to 360px / 90% of the screen, above the keyboard.
- **Sections, top to bottom:**
  - **Agent:** chat-agent picker.
  - **Live dictation:** start/stop, language, transcription agent, preview, cancel; Chat only when available.
  - **Playback:** read replies aloud.
  - **Connection:** status and Reconnect.
  - **Development (authenticated administrator plus detected Linux user-unit support only):** Rebuild & restart, with native modal confirmation, one-shot RPC submission and bounded read-only readiness checks. All active work is interrupted; returning to the site requires sign-in. `initialize.identity.admin` and advertised `server.restart` are both required; admin alone does not establish host support. Users default to `admin: false`; configure `users.<name>.admin: true` in the private server config to grant authority. Manual/non-systemd/non-Linux hosts run normally with no control.
  - **Interface:** DEBUG and commands/keyboard shortcuts.
  - **Account:** signed-in user and Log out.
- The whole drawer scrolls, including the preview; changes apply immediately.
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
│ Nothing is sent automatically.   │
├──────────────────────────────────┤
│ PLAYBACK                         │
│ [ Read replies aloud: Off      ] │
├──────────────────────────────────┤
│ CONNECTION                       │
│ ● Connected                      │
│ [ Reconnect                    ] │
├──────────────────────────────────┤
│ INTERFACE                        │
│ [ DEBUG: Off                   ] │
│ [ Commands & shortcuts         ] │
├──────────────────────────────────┤
│ ACCOUNT                          │
│ Signed in as Fábio               │
│ [ Log out                      ] │
└──────────────────────────────────┘
```

- Example values; the whole panel scrolls. ✕ appears on phones only.
- While recording: **Stop live dictation** and **Cancel** are available.
- Transcription-agent picker appears when multiple agents are available.


### Page #chat

...

### Page `#/graph` — layout draft

The page has two different sidebars:

- **Application sidebar, on the left:** shared navigation and conversation/session list.
- **Information sidebar, on the right:** details and reply controls for the selected graph node. Have two format:
  - **Message information**
  - **Session information**

#### Desktop layout

```text
+----------------------+---------------------------------------------------------------+
| Application sidebar  | Current view / quick microphone                               |
|                      | Settings stays in a separate rightmost desktop column         |
| Views                +---------------------------------------------------------------+
| - Chat               | Search... | Branches [Current + fork v] | Reorganize | Live   |
|                      +---------------------------------+-----------------------------+
| - Conversation graph |                                 | Message information [Focus] |
| - Other views        |                                 +-----------------------------+
|                      | Graph viewport                  | Scrollable information body |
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

The information header switches between **Message information** and **Session information**. It contains only **Focus** as its action; there are no **Close** or **Information** buttons.

With no selected node, the information sidebar is hidden and the graph uses the entire graph stage. The application sidebar remains independent.

#### Graph toolbar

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