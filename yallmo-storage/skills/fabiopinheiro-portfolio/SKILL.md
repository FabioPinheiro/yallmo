---
name: fabiopinheiro-portfolio
description: "Use when designing, implementing, reviewing or moving Fábio Pinheiro's personal CV website. The user-reviewed bridge covering architecture, logic flows, visible output, decisions and validation."
---

# Fábio Pinheiro website

This skill is the **primary review surface between the user and developer agents**.
The user reviews the structure, logic flows and rendered output, not the implementation code.
Keep the reviewable explanation here rather than repeating it in chat or parallel design documents.

- [How to Run](how-to-run.md)
- [Architecture](architecture.md)
- [UI layout draft](layout.md): structure, responsive behavior and chat features for review.

## Developer flow

### Tests

- Do not repeat do not create any test Portfolio application without the user approval
- Document the intended test in the file [fabiopinheiro-portfolio-tests.md](fabiopinheiro-portfolio-tests.md)


## Working agreement

- Keep architecture, flows, observable behavior, decisions and verification in sync with the implementation in the same change.
- Summarize Features and document in this skill and any blocking question; do not duplicate the design narrative.
- Automated checks are the developer's responsibility. Provide a running preview for the user's output review; do not substitute a successful compile for visual acceptance.

Running Yallmo instances use startup skill snapshots. Restart to discover this skill or refresh edits, subject to configured skill availability.

## Current user requirements

- A personal portfolio website for Fábio Pinheiro.
- Initially part of the Yallmo repository, later moved to a separate project.
- **Only `fabiopinheiro-portfolio` remains.** Remove `fabiopinheiro-server`; Vite serves the webpage for now.
- Module/directory and npm name: `fabiopinheiro-portfolio`; sbt project ID: `fabiopinheiroPortfolio`. The original Scala package `fmgp.yallmo.fabiopinheiro.web` is intentionally unchanged.
- Make the build similar to `web-harness`.
- Automatically authenticate with username **`fabiopinheiro_portfolio`** and password **`nopassword`**; hardcoding these in the webpage is explicitly allowed.
- Minimal chat UI: an editable message text box and Send button, with sent/received conversation history above it. Use one-third of the screen width, horizontally centered. Continue sending to **`Echo`** over authenticated RPC.
- Use Vite development port **5173** for now. It is shared with the web harness; only one can use it at a time.
- Keep this skill up to date as the website's reviewable architecture and behavior record.

## Review map

- [Quick sandbox startup](hot-to-run.md): existing terminal commands and mapped host URL.

- [Architecture and flows](architecture.md): dependencies, authentication/RPC sequence, lifecycle and extraction considerations.
- [Preview and validation](preview-and-validation.md): startup commands, expected output and verification evidence.

## Current output — minimal Echo chat

A plain English-language page, not a finished CV:

1. Heading **Fábio Pinheiro**, subtitle **Chat with Echo**.
2. A scrollable **Conversation history** above the composer. Initially: **Your conversation will appear here.**
3. A visible **Message** label, single-line editable input and **Send** button. Enter submits through the native form (no custom key handler).
4. On Send, append the submitted text as **You**, clear the input, disable Send until completion and announce **Waiting for Echo…**. The user can type the next draft meanwhile.
5. On success, append the actual reply as **Echo**, announce **Echo replied.**, and enable Send. Repeated sends preserve ordered history and scroll to new messages.
6. On failure, retain history and any next draft; show the actionable error below the composer and enable an explicit new send. Never fabricate a reply or retry automatically. An unknown delivery outcome does not prove backend work was cancelled.

**User-directed layout:** the chat column occupies one-third of desktop width and is horizontally centered; history is above the input.
**Implemented developer choices, not yet visually approved:** white page, restrained gray/blue message bubbles, You aligned right/Echo left, 55vh scrollable history. Below 60rem viewport width, expand to a readable centered column with 1rem side gutters (maximum 32rem).

History is page-local, not a backend conversation session or a history read. Reload clears it and sends nothing. Each submitted message independently authenticates, initializes RPC and invokes Echo once. Empty/whitespace-only messages do not contact the backend. No login form, Markdown/HTML rendering, persistence or automatic greeting.
The browser tab is **Fábio Pinheiro · Portfolio**. Without JavaScript, an explicit preview limitation notice is displayed; no RPC runs.

## Decisions and constraints

| Status | Decision / consequence |
| --- | --- |
| User-directed change | The separate website server, routes, tests and packaging task are removed. There is no website HTTP process on port 8081. |
| User-directed approach | Vite serves the page. It proxies `/auth` and `/rpc` to the existing Yallmo server on port 8080, matching web-harness transport conventions. |
| Implemented developer choice | Reuse `protocolJS` and its domain/codecs, not the web-harness application. Scala.js/Laminar, ES-module linking and explicit Vite bundling follow the harness build. |
| Implemented developer choice | Use one independent `agents.invoke` per submitted message, not a session-aware conversation or managed tool loop. UI history does not become model context; no event subscription or history read is necessary. |
| Implemented developer choice | Authenticate over HTTP before opening WebSocket; RPC `initialize` is a handshake, **not password authentication**. Select the owned website actor returned by the server, not a spoofed user ID. |
| Implemented developer choice | One 15-second overall deadline per send; close resources on success, failure, timeout or unmount. No reconnect/replay; accepted work may persist after a lost reply. |
| Preserved existing configuration | Vite uses `host: true` for Docker/network access and `strictPort: true` on 5173. The test runner uses a separate loopback-only port, 5189. |

## Demo credentials and account scope — important

These credentials are deliberately public, not a secret. They remain protected by the server's normal cookie authentication and same-origin/CSRF checks; no authentication bypass was added.
**The existing server treats an authenticated user as an operator, not an Echo-only account.** This minimal page only invokes Echo, but its source code is not an authorization restriction. Do not expose this shared account against a sensitive/public Yallmo server without a separately designed permission policy.

Login sets the existing HttpOnly session cookie. The browser does not store passwords/tokens in localStorage. Cookies are shared by host, not port: automatic login can replace the web harness login on that host. Closing the probe closes its socket, **not** the HTTP login session; it does not log the shared account out.
The user called the renamed identity an agent; in the current configuration, `fabiopinheiro_portfolio` is the login account under `users`, while `Echo` remains the recipient under `agents`. The server returns its owned website actor as `web-user-fabiopinheiro_portfolio`. The repository already contains `users.fabiopinheiro_portfolio` and `agents.Echo` configuration. This change does not edit that configuration or create a new backend account.

## Superseded foundation

The initial two-module standalone static host and its `/healthz`, asset-serving rules, CSP and JVM packaging checks no longer describe the website. Current serving behavior comes from Vite and current auth/RPC behavior from the existing Yallmo server. Earlier claims of no runtime/domain dependencies are superseded by `protocolJS` and the live Yallmo backend requirement.

## Open decisions — not implemented

- CV audience, content, structure, visual direction and languages.
- Public hosting, account permissions, TLS and credentials policy before any launch.
- Static/prerendered versus client-rendered CV, including search visibility and no-JavaScript content.
- Contact links, downloadable CV, projects or writing.
- What an eventual extracted project uses for the Yallmo protocol dependency and backend hosting.

## Acceptance status

- Vite-only module, authenticated Echo sends and minimal chat: implemented; current verification evidence is in [preview and validation](preview-and-validation.md).
- Architecture and flows: available for user review.
- CV content, visual design and rendered-output acceptance: **not yet reviewed or approved**.
