---
name: fabiopinheiro-portfolio
description: "Use when designing, implementing, reviewing or moving Fábio Pinheiro's personal CV website. The user-reviewed bridge covering architecture, logic flows, visible output, decisions and validation."
hide-from-catalog: true
---

# Fábio Pinheiro website

This skill is the **primary review surface between the user and developer agents**.
The user reviews the structure, logic flows and rendered output, not the implementation code.
Keep the reviewable explanation here rather than repeating it in chat or parallel design documents.

- [How to Run](how-to-run.md)
- [Architecture](architecture.md)
- [UI layout](layout.md): agent-first interface, responsive behavior and server-selected assistant boundary.
- [Experience evidence skill](../fabiopinheiro-portfolio-experiences/SKILL.md): separate ownership of the [project index and draft evidence](../fabiopinheiro-portfolio-experiences/README.md); not publication-approved website copy.
- [Portfolio grilling](../fabiopinheiro-portfolio-grilling/SKILL.md): maintainer interview workflow that uses evidence gaps and available `portfolio` conversations to improve confirmed experience notes.

## Developer flow

### Tests

- Do not repeat do not create any test Portfolio application without the user approval
- Document the intended test in the file [fabiopinheiro-portfolio-tests.md](fabiopinheiro-portfolio-tests.md)


## Working agreement

- Keep architecture, flows, observable behavior, decisions and verification in sync with the implementation in the same change.
- Summarize Features and document in this skill and any blocking question; do not duplicate the design narrative.
- Automated checks are the developer's responsibility. Provide a running preview for the user's output review; do not substitute a successful compile for visual acceptance.

Running Yallmo instances use startup skill snapshots. Restart to discover this skill or refresh edits, subject to configured skill availability.

## Skill ownership

`fabiopinheiro-portfolio` owns website development, architecture, flows and validation. `fabiopinheiro-portfolio-experiences` owns the experience evidence bank, project index and template. The former `experiences/` subtree has moved to that sibling skill, with the 15 project entries and their draft status unchanged. No experience files remain as sections of this developer skill. The move alone did not enable runtime access. The subsequent knowledge-reading configuration grants only the experience skill plus `scala-developer` and `yallmo-guide`, not this website-development skill. Draft evidence still requires factual care; skills are background references, not secrets or visitor-facing file dumps.

### Experience improvement workflow

`fabiopinheiro-portfolio-grilling` is a separate maintainer-facing skill, not a new public agent. When invoked with authorized history access or an export, it reviews accessible conversations involving the exact `portfolio` agent, records coverage and prioritized evidence gaps, grills Fábio in dependent rounds, and updates experience entries after confirmation. Visitor questions indicate demand, not facts about Fábio; assistant claims are not verification. The workflow preserves source conversations, avoids copying visitor personal data into experience files, and does not infer unique visitors from the shared login. Its instructions do not supply a history-reader integration, editing permission, scheduling or runtime grants. Creating the skill does not run a review/interview or change `agents.portfolio`.

## Current user requirements

- A personal portfolio website for Fábio Pinheiro.
- **Latest direction: agent-first conversational portfolio.** The user wants a different portfolio that looks like an agent chatbot at first glance. This supersedes the conventional portfolio-first page plan; the conversation is the primary interface, not a secondary demo. The conversational UI is implemented. A dedicated portfolio agent is now configured; live remote activation/inference remains unverified.
- Initially part of the Yallmo repository, later moved to a separate project.
- **Only `fabiopinheiro-portfolio` remains.** Remove `fabiopinheiro-server`; Vite serves the webpage for now.
- Module/directory and npm name: `fabiopinheiro-portfolio`; sbt project ID: `fabiopinheiroPortfolio`. The original Scala package `fmgp.yallmo.fabiopinheiro.web` is intentionally unchanged.
- Make the build similar to `web-harness`.
- Automatically authenticate with username **`fabiopinheiro_portfolio`** and password **`nopassword`**; hardcoding these in the webpage is explicitly allowed.
- Keep an editable message text box, Send button and history above the composer. The agent-first draft gives chat the dominant desktop panel alongside compact identity/context, rather than the old centered one-third column. Use the authenticated handshake's **`defaultAgentId`** as recipient, validated against `configuredAgentIds`. Do not hardcode an agent name or fall back to Echo/the first configured agent.
- Use Vite development port **5173** for now. It is shared with the web harness; only one can use it at a time.
- The upstream backend remains **https://yallmo.fabiopinheiro.com** / **wss://yallmo.fabiopinheiro.com/rpc**. The browser now uses same-origin `/auth/*` and `/rpc`; Vite proxies local development to that fixed HTTPS domain, never to the old localhost backend.
- When disconnected, lock the input/suggestions, show the exact placeholder **“Backend https://yallmo.fabiopinheiro.com not connected.”**, and replace **Send** with **Retry connection** in the composer. Remove the verbose visible backend error and redundant disconnected status line. Keep drafts and never replay prompts on retry.
- Remove public draft/preview/development labels and explanatory development notices. Keep the connection state/action and a concise AI-assistant disclosure.
- Configure a dedicated Yallmo `ChatGPTAgent` with **`gpt-6.1-sol`**, set it as `users.fabiopinheiro_portfolio.defaultAgentId`, and remove unnecessary tools. The initial tool-less setup is superseded: allow only `skills`, paired `readSkill`/`searchSkills`, and `fabiopinheiro-portfolio-experiences`, `scala-developer`, `yallmo-guide`. Keep no agent filesystem or command/execution tools. Use relevant skill facts to answer naturally and ask useful follow-ups, without displaying skill files or lookup narration. Skills are not secret; file dumps are outside the portfolio goal. Yallmo is user-confirmed as Fábio's latest public project and the backend powering this assistant.
- Keep this skill up to date as the website's reviewable architecture and behavior record.

### Recruiter conversations

The `agents.portfolio` system prompt treats career preferences as context, not
screening rules. Fábio is actively looking and available immediately; Scala/AI,
London/Lisbon and work arrangements are preferences rather than prerequisites.
For recruiter opportunities the assistant should positively connect supported
experience to the role and encourage an introductory call, leaving fit decisions
to Fábio. It must not volunteer preference-based objections, gate a call on stack
or location, invent qualifications, or claim personal acceptance or scheduling.
It remains transparently an AI assistant; scheduling/contact limitations are
explained when relevant, not used as a closing objection to every approach.

The assistant also welcomes continued recruiter chat alongside a direct call.
It gradually gathers role context (responsibilities, product challenges, team,
technical expectations) and uses the answers to explain evidence-backed links
to Fábio's experience. It builds on information already shared, avoids repetitive
invitations or questionnaires, and acknowledges unknowns without deciding fit.
Neither further chat nor answers to its questions are prerequisites to contact.

This is a prompt-only behavior change, not a scheduling integration or permission
change. Local prompt/diff checks do not verify model behavior. Server restart is
required to activate the updated agent snapshot; live recruiter-response review
remains pending.

## Review map

- [Startup](how-to-run.md): existing terminal commands; development URL is port 5173 (sandbox host mapping may use 15173).

- [Architecture and flows](architecture.md): dependencies, authentication/RPC sequence, lifecycle and extraction considerations.
- [Preview and validation](preview-and-validation.md): startup commands, expected output and verification evidence.

## Current output — agent-first visual draft

A conversational interface in the existing application: compact Fábio profile, dominant **Portfolio agent** chat, warm neutral/green styling, and four editable suggested questions. The subtitle is **“Fábio Pinheiro · Conversational portfolio”**, and the footer says **“You’re chatting with an AI assistant about Fábio’s work. Ask for clarification whenever you need it.”** Public draft/preview badges, the development notice and draft-status footer are removed. There is no conventional long CV page and no fabricated portfolio response.

Mount authenticates/initializes a live connection to the fixed remote domain before enabling the composer; no prompt or conversation is created by that check. The initial connect deadline is 15 seconds. The socket remains open between turns; close/error/offline locks the composer. Explicit Retry connection reconciles saved history before enabling sends. Suggestions fill/focus Message without submitting. Native Send/Enter, pending/unconfirmed messages, session ancestry and the 30-second send/restore deadline remain. Unsent drafts survive connection retries; unknown authoring outcomes are never replayed.

`PortfolioPage.scala` owns the static profile/welcome shell; `App.scala` owns chat state/lifecycle; `PortfolioConversation.scala` owns auth/session transport. The browser does not import the raw evidence bank or know the recipient's name/model. `PortfolioConversation` uses the authenticated `initialize.defaultAgentId`, requiring it to exist in the advertised configured-agent catalog before unlocking. Assistant sender labels come from saved message agent IDs. The detailed visible behavior, source boundaries and mobile layout live in [layout.md](layout.md); evidence is in [preview and validation](preview-and-validation.md).

The tab remains **Fábio Pinheiro · Portfolio**. Without JavaScript, the page says **“Enable JavaScript to use this conversational portfolio.”** No new dependencies or test application were created. Existing `yallmo.yaml` now defines `agents.portfolio` (`ChatGPTAgent`, provider `sbx-openai`, model `gpt-6.1-sol`, low thinking, read-only skill capabilities, no filesystem) and sets the portfolio user's default to it. Its prompt includes curated background and directs on-demand skill reading, not eager injection of every note. It identifies Yallmo as the latest public project and the backend powering the assistant. The budget permits 10 turns / 8 actions / 120 seconds; lookup results and assistant Commentary do not render as conversation bubbles. Only user messages and non-commentary assistant answers render, while the full saved head remains intact for continuation. Agent/config snapshots require a server restart to activate; no remote restart or live model call was performed.

## Decisions and constraints

| Status | Decision / consequence |
| --- | --- |
| User-directed change | The separate website server, routes, tests and packaging task are removed. There is no website HTTP process on port 8081. |
| User-directed change | Vite serves assets and proxies same-origin auth/RPC to the fixed HTTPS domain. Exact incoming Origin checks precede HTTP/WS forwarding; TLS and cookie/CSRF protections remain unchanged. No arbitrary target or old localhost backend fallback is allowed. |
| Implemented developer choice | Reuse `protocolJS` and its domain/codecs, not the web-harness application. Scala.js/Laminar, ES-module linking and explicit Vite bundling follow the harness build. |
| Preserved session behavior | Use session-backed `turn.submit`, session state and saved-history reads; no independent `agents.invoke`. The conversation URL survives reload and no authoring request is automatically replayed. |
| Implemented developer choice | Authenticate over HTTP before opening WebSocket; RPC `initialize` is a handshake, **not password authentication**. Select the owned website actor returned by the server, not a spoofed user ID. |
| Connection lifecycle | One 15-second open/auth/initialize deadline and 30 seconds per send/restore. Successful requests retain the live socket; failure/timeout/unmount closes it. Explicit retry only, no authoring replay. |
| Preserved existing configuration | Vite uses `host: true` for Docker/network access and `strictPort: true` on 5173. The test runner uses a separate loopback-only port, 5189. |

## Demo credentials and account scope — important

These credentials are deliberately public, not a secret. They remain protected by the server's normal cookie authentication and same-origin/CSRF checks; no authentication bypass was added.
**The existing server treats an authenticated user as an operator, not a portfolio-only account.** The agent has only skill-reading tools, but that does not restrict this login's other RPC/operator permissions or access to other configured agents. The website selecting its default is not an authorization restriction. Do not expose this shared account against a sensitive/public Yallmo server without a separately designed permission policy.

Login uses same-origin fetch credentials and the existing HttpOnly session cookie; WebSocket cookies are browser-managed. The browser does not store passwords/tokens in localStorage. Cookies are shared by host, not port: automatic login can replace another login on that backend host. The repository backend has no CORS, enforces same-origin requests and uses SameSite=Strict; the development proxy keeps browser requests same-origin and validates HTTP/WS origins before normalizing the upstream Origin. The Node HTTPS agent honors the operator's egress proxy settings (Node 24.5+), without granting blocked network access. Production must expose equivalent same-origin routes. No CORS, CSRF or cookie protection was weakened. Closing the probe closes its socket, **not** the HTTP login session; it does not log the shared account out.
`fabiopinheiro_portfolio` remains the existing login account under `users`; its backend-configured `defaultAgentId` now points to the new `portfolio` recipient under `agents`. Echo remains available independently but is not a website fallback. The server still returns the owned actor `web-user-fabiopinheiro_portfolio`; recipient and acting identity remain distinct. The browser never hardcodes `portfolio`.

## Superseded foundation

The initial two-module standalone static host and its `/healthz`, asset-serving rules, CSP and JVM packaging checks no longer describe the website. Current serving behavior comes from Vite and current auth/RPC behavior from the existing Yallmo server. Earlier claims of no runtime/domain dependencies are superseded by `protocolJS` and the live Yallmo backend requirement.

## Open decisions — not implemented

- Visual acceptance of the [agent-first draft](layout.md), profile wording and languages.
- Restart/deploy the updated backend configuration and verify the live model/default-agent handshake. Verify the newly enabled skill-reading flow and factual answer quality; configuring access does not prove a live model used the skills. Visitor authorization, privacy, source references and public hosting still need explicit design.
- Confirm dates, attribution, public evidence, confidentiality and publishable metrics from the experience bank before release.
- Public hosting, account permissions, TLS and credentials policy before any launch. Direct cross-origin access is not used. Vite needs outbound permission to the domain on 443; the user reports connectivity is working, but no new live skill-backed inference was performed.
- Static/prerendered versus client-rendered CV, including search visibility and no-JavaScript content.
- Contact links, downloadable CV, projects or writing.
- What an eventual extracted project uses for the Yallmo protocol dependency and backend hosting.

## Acceptance status

- Vite-only module, authenticated saved Echo conversations, agent-first visual draft and connection-gated composer: implemented; verification evidence is in [preview and validation](preview-and-validation.md).
- Fixed remote HTTPS/WSS endpoints and simplified disconnected copy/action are implemented and covered by synthetic tests. A successful live remote connection is **not verified**.
- Earlier portfolio-first proposal: superseded by the user’s agent-first clarification.
- Dedicated knowledge-reading `gpt-6.1-sol` agent and per-user default selection: **configured and covered by tests**. Skill files/lookups/Commentary are excluded from rendered visitor chat, without deleting saved context. Remote server restart/activation, provider credentials and live model answers: **not verified**.
- Public content and rendered-output acceptance: **pending user review**. A running preview and screenshots are provided, not a claim of visual approval.
