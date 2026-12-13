# How to run

The browser uses same-origin `/auth/*` and `/rpc`, authenticating as `fabiopinheiro_portfolio` / `nopassword`. Vite proxies these routes to the fixed **https://yallmo.fabiopinheiro.com** / **wss://yallmo.fabiopinheiro.com/rpc** backend, after validating original HTTP/WS origins. It does not target the old local backend. Production must expose equivalent same-origin routes. The recipient comes from authenticated `initialize.defaultAgentId`, validated against `configuredAgentIds`. `yallmo.yaml` sets this user's default to `portfolio`: `gpt-6.1-sol` via `sbx-openai`, with only read-only skill capabilities. Visitors see answers and useful follow-ups, not skill files or lookup commentary. See [preview and validation](preview-and-validation.md) for checks.


## Backend activation

Restart the Yallmo server using the updated `yallmo.yaml`; runtime/config/skill snapshots do not automatically reload changed permissions, prompts or moved skill files. Include `fabiopinheiro-portfolio-experiences`, `scala-developer` and `yallmo-guide` under the server's storage skills. The old developer skill is not granted to the portfolio agent. The `sbx-openai` provider must already have working credentials and model access. The browser does not need a rebuild when only the user's default recipient changes; reconnect to obtain the new handshake. No remote server restart/deployment or paid model test was performed by this change.

## First-time setup:

```shell
cd fabiopinheiro-portfolio/vite
npm ci
cd ../..
```

## Terminal 1 — compile Scala.js and watch for changes:

```shell
sbt '~fabiopinheiroPortfolio/fastLinkJS' # Wait for the first successful compilation.
```

## Terminal 2 — start the website:


```shell
npm --prefix fabiopinheiro-portfolio/vite run dev
```

Open (port 5173 inside the sbx) [http://localhost:15173/](http://localhost:15173/)



The page automatically authenticates and validates the connection before unlocking Message; it does not automatically submit a prompt or create a conversation. A failed connection requires explicit Retry connection. Sandbox egress permission for `yallmo.fabiopinheiro.com:443` covers HTTPS and WSS. The existing `sbxenv.yaml` host lifecycle is the appropriate place to persist that rule. The Node development proxy honors operator `HTTPS_PROXY`/`NO_PROXY` settings on Node 24.5+. The user reports connectivity is working; the new skill-backed configuration has not been live-model-tested.

Conversations are saved by the backend. Start at the base URL for a fresh conversation; first Send adds `#conversation=portfolio-<uuid>`. Keep/bookmark that full URL to resume after refresh. Loading a conversation URL reads its saved transcript without sending a message. If the session is missing, fix the backend/storage selection or remove the fragment to start fresh; the page never silently replaces it.
