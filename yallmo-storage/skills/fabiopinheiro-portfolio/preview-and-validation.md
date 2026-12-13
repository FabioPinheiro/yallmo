# Preview and validation

## Current milestone — experience skill and knowledge-backed conversation

- Created `fabiopinheiro-portfolio-experiences` as a standalone storage skill. Moved all 15 project entries plus index and template out of the website-development skill; all 17 moved files were checksum-verified unchanged. Updated cross-skill links and checked 47 local links at the move checkpoint. The new skill's main instructions were subsequently refined for conversational use; the moved evidence remains unchanged.
- `agents.portfolio` remains `gpt-6.1-sol` / `sbx-openai`, low thinking and sequential tool calls. It now allows only the `skills` group with paired `readSkill`/`searchSkills`, restricted to `fabiopinheiro-portfolio-experiences`, `scala-developer` and `yallmo-guide`. No filesystem, shell, editing or deployment tools. Budget: **10 turns, 8 actions, 120 seconds**. The user/default-agent handshake remains unchanged.
- User direction: consult skills to answer questions and ask useful follow-ups, not display the skills. They are **not secret**; dumping their implementation is outside the portfolio's goal. Prompt and experience-skill guidance request natural, supported answers without file dumps, internal paths or lookup narration. Technical references are not proof of personal project experience. Yallmo is user-confirmed as Fábio's latest public project and the backend powering the assistant.
- `App.accept` displays only visitor messages and non-Commentary assistant answers. Skill tool calls/results, reasoning, context, system messages and assistant Commentary remain saved background context, not chat bubbles. Missing assistant phase remains compatible. Synthetic send/reload/next-turn checks preserve the actual saved head and prove no prompt replay. This is presentation filtering, not server authorization.
- Development requests stay same-origin. Vite validates HTTP/WS Origin before forwarding to the fixed remote HTTPS domain; TLS, cookies and backend CORS/CSRF policy remain unchanged. The Node HTTPS agent honors operator egress proxy settings, and Origin is configured before request construction to avoid late-header errors. The preview responds on **http://localhost:15173/** through the sandbox mapping.
- Verification: **52 desktop/mobile browser tests**, **7 focused Node proxy tests**, **18 ConfigFileSuite tests** and **18 FileSkillServiceSuite tests passed**. Scala.js linking, scoped formatting/check and production bundling passed. No separate test application or new runtime dependency was introduced. Modern Web Guidance informed retaining safe plain-text rendering; no new HTML insertion or unrelated security policy was added.
- Production JS: approximately **1.12 MB minified / 307 kB gzip**, with the existing chunk-size advisory and dependency/sourcemap warnings. Initial local test assertion types and formatter file paths were corrected before the final successful checks.
- **Activation:** the user reports connectivity is working. This new skill/prompt/configuration requires backend restart/redeployment because Yallmo uses startup snapshots. No remote restart or live model inference was performed by this change; synthetic checks do not prove that the deployed model has used the skills. Skill-reading restrictions do not narrow the public login's existing operator RPC permissions.

The records below are historical milestones. Their tool-less, direct-cross-origin and Echo descriptions are superseded by the current milestone.

## Earlier milestone — tool-less portfolio agent and per-user default recipient

- `yallmo.yaml` now defines `agents.portfolio` as `ChatGPTAgent` using `sbx-openai` / **gpt-6.1-sol**, low thinking, explicit empty tools/functions/skills and no filesystem. A short curated factual prompt covers the selected professional/open-source/experimental work while withholding unreviewed dates, metrics, customer names and private links. Budget: two turns, one action, 120 seconds.
- `users.fabiopinheiro_portfolio.defaultAgentId` points to that agent. The browser does **not** contain the agent ID or model: it takes `initialize.defaultAgentId` for the authenticated account, checks that it is advertised in `configuredAgentIds`, and uses it for `turn.submit`. Missing/unknown defaults or missing catalogs keep messaging locked, with no Echo/first-entry fallback. Saved assistant author labels use the message's actual agent ID.
- Draft/preview/development notices and Echo-specific copy are absent from the now-linked running UI. The subtitle is “Fábio Pinheiro · Conversational portfolio”; the footer identifies an AI assistant. Browser inspection confirmed the old “A note on this draft” and Echo notice are absent. Reload **http://localhost:15173/** through the documented sandbox mapping.
- Development linking, scoped formatting/check and the **production bundle passed**. The earlier unrelated `Message.finalAnswerTo` compilation blocker is resolved in the current working tree; no model source was changed for this portfolio task.
- Existing synthetic desktop/mobile suite: **48 passed**. It uses an arbitrary default recipient with an unused catalog entry first, checks submitted recipient/actual sender labels, and covers absent/unknown defaults, absent catalog, connection locking/retry, saved sessions, continuations, failures, lost replies and public copy cleanup. No new test application was created.
- Existing `ConfigFileSuite`: **18 passed**, including a synthetic tool-less `gpt-6.1-sol` portfolio/default-user configuration test. No network/model call is made by this suite. Initial browser-run failures were stale Echo wording and the no-JavaScript matcher; these test assertions were corrected and the full suite rerun successfully.
- Production JS is approximately **1.12 MB minified / 307 kB gzip**; the existing chunk-size advisory and development dependency warnings remain.
- **Activation not performed:** the remote Yallmo server must restart/deploy using the updated config and working provider credentials. No remote restart, live model inference or real conversation was submitted. Sandbox domain approval and the existing same-origin/no-CORS/SameSite cookie policy still limit live verification. Zero agent tools does not restrict the shared login's operator RPC permissions.

The records below are historical milestones, not current blockers or current recipient selection.

## Earlier copy cleanup — initially blocked, now resolved above

User requested removal of public draft-page information. Source changes remove the header draft badge, above-chat development notice, draft footer, “Echo preview” subtitle and “The idea” wording. The remaining footer is factual: **“Echo repeats your messages; it does not answer questions about my experience.”** The no-JavaScript notice now says **“Enable JavaScript to use this conversational portfolio.”** Unused badge/notice CSS is removed; viewport panel sizing reclaims the space without changing connection/session behavior.

Verification of this cleanup:

- Scoped `fabiopinheiroPortfolio/scalafmt` passed.
- Normal `fabiopinheiroPortfolio/fastLinkJS` is blocked by unrelated in-progress model changes: `GenerationStart.scala` lines 34/61 reference `Message.finalAnswerTo`, which is absent from `Message`. Those files were not changed for this task.
- The existing E2E expectations were updated for absent public draft/preview copy, the concise Echo footer and the no-JavaScript wording. They have **not** been run against the new UI because linking is blocked; the 44-pass evidence below predates this cleanup.
- Until linking succeeds, the running Vite preview may still serve the previously linked Scala.js UI. Do not treat source edits or prior screenshots as visual acceptance of the cleanup.
- The responsive sizing cleanup retains rem/dynamic-viewport patterns from Modern Web Guidance.

## Latest update — remote connection gate and simplified offline composer

The client now uses **https://yallmo.fabiopinheiro.com/auth/** and **wss://yallmo.fabiopinheiro.com/rpc** directly. Vite's localhost backend proxies were removed. Mount checks/authenticates and validates a live RPC connection before allowing messages; no conversation/turn is created by the check. Successful requests retain the socket. Failed/closed/offline connections lock the input/suggestions, and explicit retry restores selected history without replaying prompts.

Per the latest user wording, the disconnected input's exact placeholder is **“Backend https://yallmo.fabiopinheiro.com not connected.”** The composer button is **Retry connection**, not Send; on successful connection it returns to Send. The verbose fetch/CORS diagnostic block and the redundant disconnected status sentence are removed. A concise visually hidden live description remains; unsent drafts are retained. The connecting action is disabled and reads “Connecting…”.

Verification of this update:

- Scoped Scala.js compilation/linking, formatting and format check passed.
- Existing synthetic desktop/mobile suite: **44 passed**, including fixed HTTPS/WSS URLs, connection/auth/handshake failures and deadlines, no startup turn/session, idle socket loss, offline handling, draft retention, explicit retry, unknown-outcome read-only reconciliation, exact offline placeholder/button and removal of the extra error block/status text. No separate test application was created.
- Real preview rendered the expected disconnected state at 1440px, 390px and 320px with no horizontal page overflow. Input was disabled, Retry connection enabled, `chat-status` empty and no diagnostic block present. Screenshot: `fabiopinheiro-portfolio/target/backend-disconnected-desktop.png` (generated, not versioned).
- The domain could not be live-verified: sandbox egress returned **“Approval required for yallmo.fabiopinheiro.com:443”**. This is a sandbox network-policy response, not proof the backend is down. No live prompt or conversation was submitted.
- Separately, the repository backend enforces same-origin requests, no CORS and SameSite=Strict cookies. A localhost browser may remain locked until compatible hosting or an explicitly approved origin/proxy policy is arranged. `credentials: include` does not bypass this; no backend permission, CSRF, CORS or cookie policy was weakened.
- Modern Web Guidance informed native disabled controls, visible labeling and the concise accessible connection description.

The earlier evidence below describes previous milestones. Claims that page load makes no auth/RPC request, successful sends close sockets, or Vite proxies to localhost are superseded by this update.

## Current preview — agent-first visual draft

The user clarified that the portfolio must look like an agent chatbot at first glance. The implemented [layout](layout.md) supersedes the earlier long-CV proposal and the historical one-third-width geometry below. Open **http://localhost:15173/** through the documented sandbox mapping, or **http://127.0.0.1:5173/** where Vite runs. The preview server was started for this review; it is not a permanent deployment or Scala watch process.

The existing app has a compact profile, dominant conversational panel and suggested questions (now gated on connection). A visible notice states that the recipient remains Echo and the experience bank is **not** connected to an agent. The visual shell renders without the backend; sending/restoring now uses the fixed remote domain described above. No backend/account/configuration or raw evidence files were changed.

### Verification of this draft

- `fabiopinheiroPortfolio/fastLinkJS`, scoped `scalafmt`, `scalafmtCheck` and `bundleFrontend` passed.
- Existing synthetic desktop/mobile suite: **34 passed**. Narrow changes cover dominant chat geometry, the visible Echo disclaimer, suggestion selection without auth/RPC, and keyboard skip-link focus without losing the conversation URL; all previous session/error scenarios still pass. No new test application was created.
- Browser preview checked at 1440×1000 and 1280×800 desktop, 390×844 and 375×812 mobile, plus 320px width: no page-level horizontal overflow. The composer remains visible on the representative mobile viewports while welcome/history can scroll inside the panel.
- A 200% root text-size check at 1280px retained the input and Send control without horizontal overflow; this is a narrow automated layout check, not full assistive-technology or browser-zoom acceptance.
- Selecting a suggestion filled/focused Message with **zero auth/RPC requests**. No live conversation was submitted for this visual draft. Synthetic tests exercise actual submit/restore UI behavior against their mock backend.
- Screenshots, generated and not versioned: `fabiopinheiro-portfolio/target/agent-first-desktop.png` and `fabiopinheiro-portfolio/target/agent-first-mobile.png`.
- The production JS remains approximately **1.10 MB minified / 302 kB gzip**, with the existing Vite chunk-size advisory. Existing Node deprecation and development sourcemap warnings remain.
- Modern Web Guidance informed responsive text/viewport sizing. No new runtime dependencies, fonts, icon library, tracking or motion were added.

**Pending:** user visual acceptance, other browser engines/assistive technology and a separately designed portfolio-aware agent/public knowledge subset. Public-hosting authorization risks in the main skill remain unresolved. Historical live-session evidence below is not a new verification run against the visual draft.

Use [How to run](how-to-run.md) for installation, Scala.js watcher and Vite startup. The existing Yallmo backend on **8080** must use persistent storage and configure `fabiopinheiro_portfolio` / `nopassword` plus provider-free `Echo`.

## Manual conversation check

1. Open the base page at **http://127.0.0.1:5173** (sandbox mapping: [localhost:15173](http://localhost:15173/)). It sends nothing automatically.
2. Type **Hello** in Message and click Send, or press Enter. First Send creates a session and writes `#conversation=portfolio-<uuid>` into the URL. While waiting, the pending text is explicitly unconfirmed. Saved history then shows **You: Hello** and **Echo: ECHO: Hello**.
3. Send another message. It continues the same session from the last saved reply, not another root.
4. Refresh the **full conversation URL**. Expect **Restoring conversation…** followed by the saved transcript and **Conversation restored. Continue with Echo.** No prompt is replayed.
5. Send again after restoring. The next user message should follow the last saved assistant reply in that same session.

The history-above-composer arrangement and session behavior remain. The agent-first visual draft supersedes the old centered one-third desktop column; see the current-preview section above.
A matching authenticated cookie is reused, not replaced on every send/refresh. The backend must use the same persistent storage to resume sessions. A missing/invalid session is reported and never silently replaced; remove the fragment and reload the base page only when deliberately starting fresh.

A timeout, disconnect, head conflict or failed history read pauses Send until refresh so unconfirmed work is not automatically replayed. Prior visible history, the pending text and any next draft remain on the current page; unsent draft text itself is not persisted across refresh. If a failed first request created no session, fix the error and remove its URL fragment to start fresh. No provider is needed for Echo, and its latest-text echo behavior itself is not a test of model recall.

## Narrow build/format checks

From the repository root:

```sh
sbt 'fabiopinheiroPortfolio/fastLinkJS'
sbt 'fabiopinheiroPortfolio/scalafmt'
sbt 'fabiopinheiroPortfolio/bundleFrontend'
```

The bundle checks full Scala.js linking and production Vite output in `fabiopinheiro-portfolio/vite/dist`. It does not configure a production authenticated deployment or a separate website server.

## Automated browser checks

After installation and development linking:

```sh
cd fabiopinheiro-portfolio/vite
npx playwright install chromium
npm test
```

The runner owns loopback Vite **5189**; leave that port free. The normal preview on **5173** may remain running. A preinstalled compatible browser can be selected with:

```sh
FABIOPINHEIRO_TEST_CHROMIUM_EXECUTABLE=/path/to/chromium npm test
```

Tests use synthetic auth/RPC and a mock backend retaining sessions across browser reloads; no live provider/storage access is required. They verify:

- Hardcoded login/CSRF header, no socket on rejected login, cookie reuse for later turns/reload.
- Fresh/blank input causes no backend request. New on first `turn.submit`, Existing with prior confirmed `expectedHead` afterward. No `agents.invoke`.
- One selected session survives sends/reload; subsequent user messages parent to prior replies. Reload is read-only and never duplicates prompts.
- Paged `messages.ancestors` and chunked `messages.read` produce complete ordered text. Terminal continuations use `events.read`.
- Lost terminal replies recover saved turns on reload. Conflicts pause sends and reconcile on reload. Failed turns retain their allocated session and actual saved input.
- Missing sessions do not allocate replacements; malformed ancestry/RPC responses and missing capabilities pause rather than fabricating history.
- Stable keyed history nodes, native Enter, pending-send guard, retained next draft, literal HTML-looking text, scrolling, no horizontal overflow and unchanged desktop/mobile sizing.
- Login and reply deadlines, no automatic retry and the no-JavaScript notice.

A 401 from the initial `/auth/session` cookie probe is expected before first login. The success test permits only that specific console diagnostic; other console/page errors still fail it.

## Current verification evidence — saved conversations

| Check | Result |
| --- | --- |
| `fabiopinheiroPortfolio/fastLinkJS` | Scala compilation and development linking passed. |
| `fabiopinheiroPortfolio/scalafmt` and `scalafmtCheck` | Scoped formatting and check passed. |
| `fabiopinheiroPortfolio/bundleFrontend` | Full linking and production Vite build passed. |
| Synthetic Playwright desktop/mobile suite | **34 passed** in Chromium, including session creation/continuation, paging/chunk hydration, terminal continuation, failures, lost replies, conflicts and reload. |
| Live browser → Vite 5173 → existing backend 8080 | First submission used New, second used Existing with the saved reply head. Actual backend ancestry confirmed the second user message's parent was the first reply. Refresh restored all four messages without resubmitting. |
| Live follow-up after restoration | Restored the same four-message session in an isolated browser, sent a third message with Existing and the correct head guard, then refreshed. All six messages returned with intact parent chain and unchanged transcript. One login was reused across send/refresh; no unexpected console/page errors. |
| Preview | Vite remains available on 5173 / sandbox host mapping 15173. |

Live verification used provider-free Echo and created actual synthetic smoke-test sessions/messages in the running backend; no real user conversation or backend configuration was edited. An initial live experiment exposed the server's 200ms login rate limit when reauthenticating on every send/refresh. The final implementation checks/reuses the cookie and subsequent verification passed. An unauthenticated `/auth/session` 401 before first login is expected, not a failed round trip.

The generated mobile screenshot is `fabiopinheiro-portfolio/target/session-conversation-mobile.png` (not versioned). Prior UI layout measurements are historical evidence for unchanged styles, not new user visual acceptance. Prior independent-invocation results are superseded for conversation semantics.

Modern Web Guidance informed retaining native forms, labels, Enter submission, plain-text rendering and the pending-submit guard. No new dependencies were added. Production JS is approximately **1.08 MB minified / 298 kB gzip**, with Vite's existing >500 kB advisory unsuppressed. Node 26 emits a Playwright dependency deprecation warning; Vite may report unavailable dependency sourcemap sources. This ARM64 host uses preinstalled Chromium via `FABIOPINHEIRO_TEST_CHROMIUM_EXECUTABLE`.

Not yet verified: other browser engines, assistive-technology usability, enlarged zoom, print, search visibility, public-hosting authorization/privacy, long-running model providers, very large real transcripts or performance budgets. The simple client has a documented 30-second exchange deadline, 10,000-message history ceiling and bounded body/continuation reads; it reports an error instead of silently truncating history.
