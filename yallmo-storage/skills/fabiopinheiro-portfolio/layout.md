# Layout — agent-first conversational portfolio

## User direction and implementation status

The user clarified: **“I want a Different portfolio. I want it to be a agents chat bot at a first glance.”**

The chat is the portfolio’s primary interface, not a demo beneath a conventional CV. This supersedes the earlier portfolio-first proposal with long selected-work, timeline and contact sections. It also supersedes the old one-third-width, centered desktop chat layout: the draft gives the conversation most of the available space, with a compact profile alongside it.

**Implemented:** agent-first UI in the existing application, without public draft/preview labels, and a dedicated server-side portfolio assistant configuration. No separate prototype/test application was created. The browser selects the authenticated user's `defaultAgentId`; it contains no hardcoded recipient. Remote agent activation/inference remains unverified.

## First-glance layout

```text
┌───────────────────────────────────────────────────────────────┐
│ fp  fábio pinheiro                                             │
├───────────────────┬───────────────────────────────────────────┤
│ Hello, I’m        │ ┌───────────────────────────────────────┐ │
│ Fábio             │ │                                       │ │
│ Pinheiro.         │ │                                       │ │
│                   │ │ ✳ Portfolio agent   Connection state  │ │
│ Scala engineer.   │ │    Fábio Pinheiro · Portfolio         │ │
│ Systems thinker.  │ ├───────────────────────────────────────┤ │
│ Curious builder.  │ │ ✳                                     │ │
│                   │ │ Start with a question.                │ │
│ Short context     │ │ Follow your curiosity.                │ │
│ about my work     │ │                                       │ │
│                   │ │ [What have you built?] [Identity work]│ │
│ Experience themes │ │ [Search at Nezasa]     [Experiments]  │ │
│                   │ │                                       │ │
│                   │ │ Conversation replaces welcome        │ │
│                   │ ├───────────────────────────────────────┤ │
│ Not another       │ │ Message                               │ │
│ résumé page.      │ │ [Message / backend state] [Action]   │ │
│                   │ │ Actual status or actionable error     │ │
│                   │ └───────────────────────────────────────┘ │
└───────────────────┴───────────────────────────────────────────┘
```

### Desktop

- Warm off-white canvas, charcoal text, restrained green/teal accents and editorial serif headings.
- Small brand header only; no draft/preview label or traditional section-navigation bar.
- A compact left profile introduces Fábio and four experience themes. It is context, not a full résumé or sidebar of saved sessions.
- The larger right-hand surface is a framed, working conversation with an agent-style identity header, welcome state, suggested questions, history and composer.
- No development notice above the chat. The subtitle is “Fábio Pinheiro · Conversational portfolio” and the footer says “You’re chatting with an AI assistant about Fábio’s work. Ask for clarification whenever you need it.”
- Viewport-aware panel sizing keeps the composer visible on typical desktop screens while history scrolls independently. On short screens or enlarged text, page scrolling is allowed rather than clipping controls.

### Mobile

- Stack a compact name/role block above the conversation. Hide the longer biography, experience-theme list and decorative profile footer to make the chat prominent sooner.
- Retain the AI disclosure, header and composer. The chat history/welcome region scrolls inside the panel; the composer is outside that region.
- Suggested questions use two columns when space permits, one on the narrowest screens.
- Keep gutters and a readable minimum panel height. Especially short viewports may require page scrolling; no control is hidden to force a one-screen layout.

Modern Web Guidance informed rem-based sizing, bounded fluid typography and dynamic viewport sizing. No new fonts, icons, UI dependencies or motion libraries were added.

## Welcome and suggestions

Welcome title: **“Start with a question. Follow your curiosity.”** Supporting text is “Start a conversation, or choose a question below.” The profile theme heading is “Areas of experience.” No public copy describes the page as a draft, preview or unfinished idea.

The four questions are:

1. **The overview:** “What have you built?”
2. **Identity & systems:** “Tell me about your identity work.”
3. **Engineering decisions:** “How did you approach search at Nezasa?”
4. **Beyond the day job:** “What are you experimenting with?”

Suggestions are disabled until the backend is connected and any selected history has been restored. Once enabled, selecting a question **only fills and focuses the editable message input**. It does not submit, authenticate, open RPC or fabricate an answer. The visitor can edit it, then use Send or Enter. Actual replies come from the server-selected default agent; saved assistant messages display their actual agent ID as author. When history is non-empty, the welcome and questions give way to the transcript.

## Backend connection and composer

The fixed backend is **https://yallmo.fabiopinheiro.com**, with **wss://yallmo.fabiopinheiro.com/rpc** for RPC. Mount automatically checks/authenticates and validates the live socket, without submitting a message or creating a conversation. There is no localhost fallback.

- **Connecting:** input and suggestions disabled; the composer button reads “Connecting…” and is disabled.
- **Not connected:** input/suggestions disabled. The empty input's exact placeholder is **“Backend https://yallmo.fabiopinheiro.com not connected.”** The same composer button becomes **“Retry connection”**, enabled for explicit retry. The header badge also says “Not connected.”
- **Connected:** normal editable message input and **Send** return after identity/capability validation and any necessary history reconciliation. Keep the live socket open between turns so actual disconnect/offline events lock the bar.
- Remove the earlier visible diagnostic block with raw `TypeError`/fetch/CORS text and the redundant “Not connected to the backend. Messaging is locked; your draft is kept.” line. A concise visually hidden live connection description remains for assistive technology.
- Unsent drafts remain in memory across disconnection/retry. If a draft is already displayed, it stays in the disabled input rather than being erased merely to show a placeholder.
- Retry only reconnects and reads saved history; it never replays a submitted prompt. Initial connection timeout is 15 seconds; turn/restore timeout remains 30 seconds. No automatic reconnect loop.

The repository backend currently uses same-origin checks, no CORS and SameSite=Strict cookies. A localhost preview may therefore stay disconnected; `credentials: include` does not bypass browser/server restrictions. No backend security policy was changed. Remote egress approval is also pending in the sandbox, so the endpoint is configured but live connection is not verified.

## Existing conversation behavior — preserved

- Fresh base-page load authenticates/initializes automatically, but submits no message and creates no conversation. No model greeting is inserted into history.
- Message remains a labeled, single-line input inside a native form. Enter submits; there is no custom submission key handler.
- While a request is pending, show the user text as unconfirmed, clear the submitted draft and disable Send; the next draft remains editable.
- Backend-confirmed messages replace the pending view. Replies are literal plain text, never executable HTML or fabricated portfolio content.
- One session is created on first send; subsequent sends continue it. `#conversation=...` retains the session selection and reload reads saved history without replaying prompts.
- Unknown outcomes or failed reads lock messaging and retain the visible transcript/draft; explicit Retry connection or reload reconciles saved history. No automatic authoring retries.
- The keyboard skip link focuses the composer input, or its retry action when disabled, without overwriting the conversation fragment.
- Existing history announcements, visible sender labels, focus indicators and message scrolling remain. No automatic input focus on fresh load.

See [preview and validation](preview-and-validation.md) for checks and [architecture](architecture.md) for the existing transport. Older references to centered one-third sizing in those historical records are superseded by this draft.

## Configured assistant and experience material

`yallmo.yaml` configures `agents.portfolio` as a `ChatGPTAgent` using `gpt-6.1-sol` via `sbx-openai`, and sets `users.fabiopinheiro_portfolio.defaultAgentId` to it. Only the `skills` group with paired `readSkill`/`searchSkills` is allowed, restricted to `fabiopinheiro-portfolio-experiences`, `scala-developer` and `yallmo-guide`. There is no filesystem or command/execution capability. The prompt combines a conservative factual background with relevant on-demand skill reads. No unreviewed dates, numerical impacts, customer names, private links or credentials are copied into that prompt. The model must admit unknown details and identify itself as an AI assistant, not Fábio.

The browser requires `initialize.defaultAgentId` to exist in `configuredAgentIds` before unlocking and uses it for `turn.submit`; there is no hardcoded recipient or model in the UI and no fallback to Echo/the first configured agent. Server restart with the updated configuration is needed for activation; no remote restart or live model test was performed.

The [experience evidence bank](../fabiopinheiro-portfolio-experiences/README.md) informs the curated prompt and question themes. The browser does **not** import raw Markdown. The agent can read relevant evidence through its restricted skill reader; visitors see answers, not skill files, paths or lookup narration. Skills are not secrets: displaying their implementation is outside the conversation's goal. Useful clarifying/follow-up questions are encouraged without blocking straightforward answers. The chat renders only user messages and non-Commentary assistant answers; all internal roles remain stored but are not shown, including after reload. Curated subjects include:

- [Lace / identity architecture](../fabiopinheiro-portfolio-experiences/IOG/lace-identity-wallet.md): leadership, protocols and separation of identity indexing/verification.
- [Nezasa search](../fabiopinheiro-portfolio-experiences/Nezasa/mongodb-elasticsearch-search-platform.md): Scala/Cats Effect, search read models, indexing and recovery.
- [Akilo](../fabiopinheiro-portfolio-experiences/Akilo/fresh-food-marketplace.md): founder/product ownership.
- [Identus](../fabiopinheiro-portfolio-experiences/LFDT-Identus/identus-open-source-maintenance.md): voluntary open-source maintenance, distinct from employment.
- [ASAR](../fabiopinheiro-portfolio-experiences/Personal/asar-location-aware-voice-agent.md): experimental personal work, not a production service.

Yallmo is user-confirmed as Fábio's latest public project and the backend powering this assistant. The agent can use `yallmo-guide` for accurate technical explanations, distinguishing implemented capabilities from plans. Review answer quality after runtime activation; configured skill access is not proof of live retrieval. Do not treat every draft statement or `TODO` as an approved answer. Restricted model tools are not an account-authorization policy; visitor permissions and privacy remain unresolved. Public hosting and the existing shared-account authorization risk remain unresolved.

## Review and next decisions

- User visual acceptance of the conversational layout is pending.
- Profile wording is draft positioning, not a confirmed job title or availability claim.
- Do not add a conventional case-study page, long timeline, contact form or fictional external links merely to fill the design.
- Next operational step: activate the updated server configuration and verify live default-agent/model behavior. Expand the curated factual subset only after review; distinguish known, uncertain and unavailable answers.
- The page remains JavaScript-rendered. Without JavaScript, the notice is “Enable JavaScript to use this conversational portfolio.” Internal implementation/verification status remains documented here; it is not shown as a public draft label.

Verification and screenshots are recorded in [preview and validation](preview-and-validation.md). Existing E2E changes are recorded in [the test request list](fabiopinheiro-portfolio-tests.md); no new test Portfolio application is authorized by this draft.
