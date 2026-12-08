# How to run

The existing Yallmo server must be running on port **8080**, with `fabiopinheiro_portfolio` / `nopassword` and configured agent `Echo`. The page uses Vite proxies for auth/RPC; no separate website server is needed. See [preview and validation](preview-and-validation.md) for the full flow and checks.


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



Conversations are saved by the backend. Start at the base URL for a fresh conversation; first Send adds `#conversation=portfolio-<uuid>`. Keep/bookmark that full URL to resume after refresh. Loading a conversation URL reads its saved transcript without sending a message. If the session is missing, fix the backend/storage selection or remove the fragment to start fresh; the page never silently replaces it.
