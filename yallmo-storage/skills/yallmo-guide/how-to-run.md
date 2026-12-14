# How to run

## Build frontend and run Yallmo

```sh
sbt ';server/bundle;server/run --storage ./yallmo-storage --config ./yallmo.yaml'
```

## Run with the existing frontend bundle

```sh
sbt 'server/run --storage ./yallmo-storage --config ./yallmo.yaml' # http://lovalhost:8080
sbt '~webHarness/fastLinkJS'
npm --prefix web-harness/vite run dev # http://lovalhost:5173 (port 15173 on the host)
```

## REPL

```sh
sbt --server -no-server 'repl/run --user-name fabio --server ws://127.0.0.1:8080/rpc'
```
