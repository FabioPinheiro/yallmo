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
| Application sidebar  | Shared app toolbar                                            |
|                      | Account / agent selection / connection controls               |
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