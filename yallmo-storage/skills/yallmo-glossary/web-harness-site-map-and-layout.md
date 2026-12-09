# Site Map and Layout

## site map


TODO FIXME make it look Like a folder structure
- login
- Yallmo
  - #/Chat
  - #/messages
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
- **Desktop (>700px):** sidebar stays visible; only conversations scroll.
- **Phone (≤700px):** tap the whole YALLMO bar to open navigation; the whole drawer scrolls.
- **Top bar:** current view, quick microphone (Chat only), and Settings.
- **When off-screen:** floating menu at top left; microphone and settings at top right, above the keyboard.
- **Close navigation:** tap outside, Escape, Close menu, or select a view/conversation.
- Only one side drawer opens at a time; background controls are inactive while open.

#### Controls & settings — right-hand drawer

- **Open:** Settings gear; closed by default.
- **Layout:** right overlay, up to 360px wide and 90% of the visible screen; fits above the keyboard.
- **Sections, top to bottom:**
  - **Agent:** chat-agent picker.
  - **Live dictation:** start/stop, language, transcription agent, preview, cancel; Chat only when available.
  - **Playback:** read replies aloud.
  - **Connection:** status and Reconnect.
  - **Interface:** DEBUG and commands/keyboard shortcuts.
  - **Account:** signed-in user and Log out.
- The whole drawer scrolls, including the preview; changes apply immediately.
- **Close:** tap outside, Escape, or ✕; focus returns to the opener.
- Closing preserves recording, preview, draft, and Graph selection/details.
- Quick microphone and settings control the same recording; agent selection is inside settings, not a floating icon.
- Commands open a separate palette, closing settings first.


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

- Example values; the whole panel scrolls.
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
| Application sidebar  | Current view / quick microphone / Settings                    |
|                      | Settings opens an overlay, not another graph layout column    |
| Views                +---------------------------------------------------------------+
| - Chat               | Search... | Branches [Current + fork v] | Reorganize | Live   |
| - All messages       +---------------------------------+-----------------------------+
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