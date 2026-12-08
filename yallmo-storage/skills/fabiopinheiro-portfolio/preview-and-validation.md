# Preview and validation

Use [How to run](how-to-run.md) for installation, Scala.js watcher and Vite startup. The existing Yallmo backend on **8080** must use persistent storage and configure `fabiopinheiro_portfolio` / `nopassword` plus provider-free `Echo`.

## Manual conversation check

1. Open the base page at **http://127.0.0.1:5173** (sandbox mapping: [localhost:15173](http://localhost:15173/)). It sends nothing automatically.
2. Type **Hello** in Message and click Send, or press Enter. First Send creates a session and writes `#conversation=portfolio-<uuid>` into the URL. While waiting, the pending text is explicitly unconfirmed. Saved history then shows **You: Hello** and **Echo: ECHO: Hello**.
3. Send another message. It continues the same session from the last saved reply, not another root.
4. Refresh the **full conversation URL**. Expect **Restoring conversation…** followed by the saved transcript and **Conversation restored. Continue with Echo.** No prompt is replayed.
5. Send again after restoring. The next user message should follow the last saved assistant reply in that same session.

The chat's existing centered one-third desktop column, mobile gutters, history-above-composer arrangement and scrolling are unchanged.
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
