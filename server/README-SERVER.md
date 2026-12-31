# Orchestrator WebSocket server and website

`OrchestratorWSServer(configured)` hosts static assets and JSON-RPC `/rpc` on the same listener
(fixed to `0.0.0.0`) using the configured backend's application master. Standalone startup requires `--config`;
no additional runtime/storage owner or runner/service is created.
HTTP serves static assets, WebSocket upgrades and read-only SDLC inspection;
conversation/blob requests still use JSON-RPC, not REST endpoints.

## Web authentication

The standalone host requires at least one configured user; an empty/missing `users` mapping stops startup.
Embedded `OrchestratorWSServer` instances also fail closed on the network without users (only assets/login stay public).
Trusted direct in-process `OrchestratorRpc.openConnection` callers retain their existing initialization policy;
no network endpoint uses that policy.

In your **private**, gitignored `yallmo.yaml` (JSON supports the same structure):

```yaml
users:
  Fabio:
    secretHash: '${YALLMO_FABIO_PASSWORD_HASH}'
    defaultAgentId: sol # optional; must match an entry under agents
    admin: false # optional; true permits restart only on a supported managed dev host
```

Set that variable in the **server process** to a generated hash, or put the generated string directly in `secretHash`.
The preferred format is `pbkdf2-sha256$600000$<32 lowercase hex salt>$<64 lowercase hex hash>`: JDK
`PBKDF2WithHmacSHA256`, exactly **600000 iterations**, a fresh cryptographically random **16-byte salt** per password hash,
and a **256-bit** derived key. The salt is nonsecret and stored alongside the hash in this one string; login reads that
stored salt, never generates a new one. Generate it with Python's standard library from an interactive terminal
(the password is hidden and never placed on the command line or in shell history):

```sh
python3 -c 'import getpass, hashlib, secrets; p = getpass.getpass("Password: "); s = secrets.token_bytes(16); print("pbkdf2-sha256$600000$" + s.hex() + "$" + hashlib.pbkdf2_hmac("sha256", p.encode("utf-8"), s, 600000, dklen=32).hex())'
```

Copy the output into the private config or server environment. Use a nonblank password of at most 1024 UTF-16 code units
(JVM characters); no Unicode normalization is applied. Names are case-sensitive, nonblank and at most 128 characters.
Loading uses the existing `${NAME}` expansion and never rewrites references with values. Restart to apply credential changes.
Each user requires a `secretHash` string; missing or malformed/unsupported hashes fail config validation.
The mapping key (for example `Fabio`) supplies the model's `User.id: UserId`; do not repeat `id` inside the credential.
The removed plaintext `secret` field is rejected, including alongside `secretHash`.
Keep config/environment and process memory private; hashes still permit offline guessing.

**Fixed-salt compatibility:** existing `pbkdf2-sha256$600000$yallmo$<64 lowercase hex hash>` strings remain accepted,
using the literal UTF-8 salt `yallmo`. They are weaker: identical passwords produce identical hashes, allowing attackers
to reuse guessing work across users/installations. To replace one, rerun the interactive command above with the normal
password, replace `secretHash` (or its server environment variable), then restart; this generates a new random salt.
New hashes should always use random salts. Use long, strong, unique passwords and HTTPS; hashing does not protect passwords
in transit. Login always sends the **normal password**, not the stored hash, over HTTPS. The server derives on ZIO's
blocking executor and compares fixed-length digests in constant time.
Oversized passwords are rejected before the KDF; unknown users receive the same KDF work as configured accounts.
Temporary password character arrays are cleared where practical, but JVM/JSON strings cannot be reliably erased.
There is no password recovery, account management, MFA or per-user resource isolation. Every authenticated account is an
**Operator**, including provider administration and powerful configured tools; only provision trusted operators.
`admin` defaults to `false` for existing users. Add `admin: true` yourself to the intended existing user entry to allow
server restart on supported managed dev hosts; restart normally to apply config changes. Only the authenticated
principal's effective configured user grants admin, never claimed initialize IDs or client flags. Provider management
and other Operator capabilities are unchanged. This is not a multi-tenant auth system.

Open the website and sign in before any app views or WebSocket are mounted. `POST /auth/login` accepts JSON
`{username,password}`; `GET /auth/session` restores only `{username}`; `POST /auth/logout` revokes the cookie's session.
Login/logout require an exact same-origin `Origin` and `X-Yallmo-CSRF: 1`; there is no CORS access. `/rpc` requires a valid
session **before upgrade** and exact same-origin Origin. RPC initialize may omit `userId`, but cannot claim a different
user. All non-static HTTP routes (including SDLC) require the same cookie; assets/index/login remain public.
Same-origin comparisons use the original `Host`, not untrusted forwarded headers. **Preserve Host and Origin** at your
reverse proxy; Vite proxies `/auth`, `/rpc` and `/api/sdlc` without rewriting Host/Origin, so localhost:5173 works without
a permissive origin exception. Non-browser safe HTTP reads can omit Origin; WebSockets cannot.

Cookies are opaque 256-bit random tokens, host-only, `HttpOnly`, `SameSite=Strict`, `Path=/`, and `Secure` for HTTPS login
Origins. **Terminate/enforce HTTPS at a trusted reverse proxy for remote use**, preserve the browser's HTTPS Origin, and
block direct unencrypted access to the backend. Do not rely on forwarded-proto headers or run a remote HTTP login.
The backend listener itself is plain HTTP on `0.0.0.0`. Use HTTP only for private local development.
Passwords never enter browser storage, URLs, RPC payloads or application logs. Sessions are bounded to 1024 per host,
expire after eight hours (not sliding), and are lost on restart. Login admission is globally limited to five attempts/sec;
failed credentials get the same empty 401 response. Add edge rate limiting for an internet-facing deployment.
Logout and expiry close active sockets and prevent new RPC admission; already-admitted application work is **not cancelled**.

The JVM client's `OrchestratorWSClient.connect(..., userId = Some(UserId("Fabio")), password = Some(secret))` uses the same
HTTP login and session-cookie handshake. The connected REPL reads optional `YALLMO_PASSWORD` from its process environment;
set it privately (do not place secrets on command lines or in shell history) and use `--user-name Fabio`. Environment values
are plaintext and may be visible to privileged processes. Without credentials, the standalone host rejects the upgrade;
there is no anonymous viewer or public-operator fallback. The JVM client does not persist credentials/cookies or auto-retry
login, and its session expires under the same rules as a browser session.

## SBX development service and browser restart

Use the [SBX systemd user service](../docker/yallmo-sandbox/kit-yallmo/README.md) as `agent` to bundle the current checkout and
run through sbt. `ExecStartPre` runs `server/bundle`; `ExecStart` runs `server/run` without a restart flag.
The standalone host automatically offers restart support only on Linux inside the validated exact `yallmo-dev.service`
user-unit cgroup. Manual/non-systemd/non-Linux runs start normally without restart capability. Detection never starts
the app or changes unit lifecycle. Only authenticated users configured with `admin: true` are advertised `server.restart`
and can request it; the web UI also requires that advertised method, since admin alone does not establish host support.
Administrators can interrupt all work and restart the entire process. Keep this dev server local/trusted. Restarts clear login sessions.
The fixed restart command accepts no browser-supplied executable, unit or arguments, uses no sudo, and submits once
per server process. A failed build stays stopped; inspect `./yallmo-storage/logs/yallmo.log`.
See [protocol semantics](PROTOCOL.md#development-restart) and [run commands](../yallmo-storage/skills/yallmo-guide/how-to-run.md).

## Connected terminal prompts

```sh
# Private config contains a configured agent bob and its provider. Use separate storage ownership.
mkdir -p ./yallmo-storage
sbt 'server/run --storage ./yallmo-storage --config ./private/server.json --workspace .'
# Another interactive terminal (no client-local config/provider/audio bootstrap):
sbt --server -no-server 'repl/run --user-name alice --server ws://127.0.0.1:8080/rpc --agent bob --log-level warning'
```

Type a prompt: the client creates once if necessary, retains that ID, then submits once. Later prompts reuse it.
`/new [name]` creates explicitly; `/session list`, `/session resume <id>` and `/history` read server storage freshly.
No selected configured agent means guidance with **zero prompt writes/session creation**; configure the user's
`defaultAgentId`, choose `--agent`, or use the agent picker from the [client controls guide](../docs/CLIENT_CONTROLS.md#connected-repl-keys).
Initialize's optional `configuredAgentIds` supplies assistant choices, not the mixed human/presence `agents.list`.
Remote provider/model metadata remains unknown; selection is per-client, never a global execution preference.

Without client `--server`, the REPL connects to `ws://127.0.0.1:8080/rpc`. It is client-only; connection failure
never starts a local application.
`--transcriber-agent` is rejected before networking, with or without an endpoint override. `/tools`, `/debug print|export`,
provider creation/editing, voice/TTS and attachment upload remain unavailable in the terminal client, even for Operator.
Negotiated Operators can list providers and log in from the provider picker using the existing WebSocket. See [REPL](../docs/REPL.md).

The index retains 128 sessions in memory, survives client reconnect, and is lost on server restart. Reads reject captures
over 256 KiB, symlinks and corrupt data without exposing server paths. See [protocol](PROTOCOL.md#provider-request-diagnostics).

Initialized human presence is connection-owned and deduplicated. Dynamically registered submitted authors remain for
runtime/process lifetime after disconnect, independently of viewer cleanup. Configured/supplied ID collisions and
identity rebinding are rejected; known humans may reconnect. Human labels do not make executable assistants.

## Provider login in the browser

Start with `--config` pointing at your private JSON/YAML configuration, then open the website's **Providers** tab
(`#/providers`, NORMAL key `p`). Existing providers show their type and credential presence. ChatGPT profiles offer
**Log in** or **Reconnect login**. Open the OpenAI link, approve access, and paste the full final localhost callback URL
into the private callback field. The localhost page may fail to load; copy its address anyway. Click **Complete login**,
then wait for **Login saved and active**. Future requests use the new credentials immediately; no restart or agent
reselection is needed. Already-running requests keep their previous binding. No model request is needed to log in.

Provider OAuth uses the authenticated application WebSocket and server-owned atomic config persistence; it is separate from web-account HTTP login.
Tokens never return to the browser. Login replaces only the affected runtime provider and lazily rebinds its dependent
agents, preserving filesystem capabilities and leaving other providers/users untouched. A save-only fallback reports
`restartRequired: true` if that provider cannot be activated in the startup snapshot (e.g. added externally after
startup). Saves and activation are serialized so concurrent logins cannot leave disk and runtime out of order.
This feature does not add profile editing or general configuration reload. Credentials configured
is not a validity check; automatic refresh during inference remains separate and memory-only. Keep the server private:
every signed-in user is an Operator; provider management has no separate administrative role.
See [protocol details](PROTOCOL.md#provider-administration-and-browser-login).

The connected REPL exposes the same server login through its provider picker, using terminal-private hidden callback
input, not slash commands or local OAuth/config files. See [REPL controls](../docs/CLIENT_CONTROLS.md#connected-repl-keys).
Both clients honor active versus restart-required results and never retry uncertain login completion. After Complete
may have been sent, interrupting only abandons the client wait; the server may still save and activate credentials.

## Independent agent calls

The generic JSON-RPC `agents.invoke` method accepts `{agentId, input: Message}` and returns the recipient's response
`Message`, without imposing a payload role. It saves input and response independently of sessions, preserving the
input's content address and linking the response to it. The input author must match the request's explicit user-owned `actingAgentId`.
An existing parent is allowed without inheriting its history. An input can reference a blob still arriving through
`blobs.upload`: invocation waits without blocking subsequent upload commands on the socket.

Text input gets at most one agent turn; model-requested actions are rejected and require `turn.submit` instead.
A direct `ToolCall` executes through the selected
agent's authorized runner and returns a correlated `ToolOutput` without inference. Registered approval gates,
argument validation and deadlines still apply. No session is required or created.
The browser's [Scalamode page](../web-harness/README.md#scalamode) uses this path with the **Run scalamode** button for restricted Scala execution. `ApplicationTools` registers `scalamode`; server tool availability and agent permissions still apply.

Failures can leave accepted input; disconnect abandons the local wait, not admitted execution. Repeating an invocation
can repeat provider/tool side effects. Inspect message history before manually repeating uncertain requests.
See [wire contract](PROTOCOL.md#independent-agent-invocation) for authorization, limits and persistence semantics.
The [browser dictation UI](../web-harness/README.md#dictation) uses this path and generic uploads; no voice-specific
endpoint or session is introduced. General execution cancellation remains separate pending work.

## BloodCode

Install [kit-blood](../docker/yallmo-sandbox/kit-blood/README.md) on the **Linux server**. Run `yallmo-blood probe wasm` (or `probe native`) as the unprivileged service account before configuring the server. Keep the launcher, its resources and dependency cache outside writable agent workspaces. The launcher is trusted executable code, not an uploaded tool.

Merge this example into the private server configuration. Keep the existing provider, model, authentication and permissions; add `bloodcode` to any explicit tool **and** function allowlists instead of replacing existing grants.

```yaml
bloodcode:
  executable: /usr/local/bin/yallmo-blood
agents:
  my-agent:
    # existing agentType, provider and model settings here
    bloodcodeExecution: wasm
```

Restart after configuration changes. Omitting `bloodcodeExecution` keeps this tool off for that agent. Configured targets are probed at startup; a failed probe is a configuration error. Use `native` for a Linux program with `pub fn main()` that returns text output instead of a browser app. There is no fallback between targets. The native probe compiles and executes a fixed test program, not agent input. Only use this on an operator-controlled installation with appropriate outer workload limits, not as multi-tenant isolation.

For `wasm`, ask the agent to build an interactive Blood UI with `bloodcode`. The agent supplies [one preview source](../docker/yallmo-sandbox/kit-blood/examples/preview/switches.blood) (max 128 KiB), optionally starting with `// Title: My app`. Yallmo supplies the surface wrapper and locked dependencies. Open the confirmed result in [WASM Apps](../web-harness/README-WEB-HARNESS.md#wasm-apps). No model-generated JavaScript or native executable is sent to the browser.

## Shared planning tools

Configured workspace startup registers the `sdlc` tool group with functions
`sdlc_list`, `sdlc_set`, `sdlc_read_task`, `sdlc_set_intents` and `sdlc_read_intent`.
Agents inherit them unless an explicit `capabilities.tools` allowlist excludes
`sdlc` or a `capabilities.functions` allowlist excludes individual function IDs.
Old per-operation `tools` entries must move to `functions`; both allowlists must
permit a function for it to be available. See [capability migration](../docs/Capabilities_Architecture.md).
Storage uses `FsRead`/`FsWrite` at
`<--storage>/sdlc/tasks.jsonl` and `<--storage>/sdlc/intents.jsonl`. With
`--storage ./yallmo-storage`, both journals are in `./yallmo-storage/sdlc`.

The main creates one `SdlcService`, shared by all agent tools and HTTP routes.
Replacement edits require the `expectedRevision` returned by a full read; stale
batches are rejected. `sdlc_list` provides bounded summaries/search for discovery.
For explicit history-preserving checkpoint maintenance, stop the server and run
`server/runMain fmgp.yallmo.server.SdlcMaintenanceMain ./yallmo-storage`.
Neither `--workspace` nor selecting another agent filesystem changes it.
Startup itself creates no planning files.

Open **SDLC** (`#/sdlc`) to inspect full stored task/intent JSON. The page uses
`GET /api/sdlc/tasks` and `GET /api/sdlc/intents`, returning bare arrays with
timestamps and archived records. It does not use WebSocket/RPC for this data.
HTTP requests invoke no agents, create no conversations, and cannot mutate plans.

These endpoints require no WebSocket identity or agent selection. **Any trusted-host reader can read
planning text; agent tool allowlists do not filter HTTP inspection.** Embedded
hosts enable it by passing their shared service as `sdlc = Some(service)` to
`OrchestratorWSServer`. Responses are noncacheable; journal errors return sanitized
JSON failures. Unknown application/API paths remain 404.
See [SDLC configuration, usage and storage guarantees](../plan-tool/README.md).

## Submission lifetime and uncertainty

`Orchestrator.submit` is the public agent-loop boundary. Core saves the prompt, then schedules ordered transcript saves
before tools and after each result without blocking inference/tool work. Pending writes drain before return; failures log
errors and any remaining unsaved messages log a warning. Generated output is best-effort, not guaranteed durable. RPC never
preappends input.
The configured application owns work beyond disconnect. Closing/interruption abandons the local wait, **not remote
execution**. Reconnect, resume the retained session and read `/history` to observe completion. Never automatically
resubmit/replay after a lost reply. A lost create reply may leave an unknown empty session; inspect `/session list`.

Success returns a sanitized snapshot/result and the actual durable message suffix. Accepted failures retain the prompt
and earlier saved checkpoints. Storage/defect/shutdown uncertainty is Unknown, not an assertion of nonacceptance or rollback. A known
head is sent as `expectedHead`; mismatch/Busy retains client session state and requests refresh before manual retry.
Resume resets old opaque continuation on the next turn; binding changes and restart also derive server boundaries.
Visible history is preserved; the client never sends continuation offsets or stores provider state.

A short root-local filesystem mutation mutex coordinates publication/snapshot capture, **not provider/tool execution**.
Nonwaiting same-session turn exclusion rejects Busy; independent sessions execute concurrently. There is no global
agent/run gate. Already-closed scope cannot hang waits.
Browser submissions may opt into bounded, authenticated `turn.recover` status lookup; see
[disconnect recovery](PROTOCOL.md#browser-disconnect-recovery). It retains only status, not a replayable response.
There is no cancellation API, full-result run registry, durable command ledger, replay or exactly-once/crash transaction claim.
Legacy/uncooperative separate storage owners still must not write the same root concurrently.

## Development

Prerequisites: the repository's JDK/sbt, Node 22.12+ (or 20.19+) and npm.

```sh
# Repository root:
npm --prefix web-harness/vite ci
sbt 'webHarness/fastLinkJS'
sbt 'server/run --storage ./zzz --config ./private/server.json'
```

In another terminal:

```sh
npm --prefix web-harness/vite run dev
```

Open **http://127.0.0.1:5173**. Vite uses `host: true`, listening on all interfaces, including the Docker network.
It proxies WebSocket `/rpc` to `127.0.0.1:8080` with `ws: true`, preserving the real browser Origin.
If the backend uses another port, update `web-harness/vite/vite.config.js`. Vite's development/HMR socket is separate from the
website's single application socket.

Both the development server/proxy and backend listen on all interfaces.
For Docker, publish the Vite port on host loopback only (for example `127.0.0.1:5173:5173`), or use a trusted network.
The backend accepts arbitrary browser Origins; network access must be restricted to trusted users.

For continuous Scala.js linking, run `sbt '~webHarness/fastLinkJS'`. Vite bundles already-linked JavaScript; it does not
launch sbt or compile Scala.

## Production

```sh
sbt 'server/bundle'
sbt 'server/run --storage ./zzz --config ./private/server.json'
```

Open **http://127.0.0.1:8080**. The bundle task full-links Scala.js, runs Vite from `web-harness/vite/`,
and packages `web-harness/vite/dist/` in the server JAR.
Ordinary JVM compilation/test/run does not invoke npm or build the frontend. Without packaged assets, `/` returns 503;
`/rpc` still works. Asset/API misses return 404, never fallback HTML. The module JAR includes assets, not JVM dependencies;
use sbt's runtime classpath or a normal JVM distribution.

Website infrastructure lives in [`fmgp.yallmo.server.website`](src/main/scala/fmgp/yallmo/server/website/):
`WebAssets` serves the packaged SPA and applies response security headers; `SdlcHttpRoutes` exposes the read-only
planning inspector endpoints. `OrchestratorWSServer` remains in `fmgp.yallmo.server` and combines these with the shared
JSON-RPC WebSocket transport. Asset URLs and the `/web-harness/` classpath resource root are unchanged.
Run the website tests with `sbt 'server/testOnly fmgp.yallmo.server.website.*'`.

The entry point is [`fmgp.yallmo.server.MainServer`](src/main/scala/fmgp/yallmo/server/MainServer.scala).
Direct JVM launchers must use this class; `server/run` and the Docker entrypoint select it automatically.
Its command-line arguments are unchanged:

```text
--storage <existing-directory> --config <path> [--workspace <existing-directory>]
  [--port <1-65535>] [--log-level <trace|debug|info|warning|error|fatal|off>]
```

The listener always binds to `0.0.0.0` for trusted Docker/multi-machine access; the bind address is not configurable:

```sh
sbt 'server/run --storage ./yallmo-storage --config ./private/server.json --workspace . --port 8080'
```

Publish/map port 8080 only onto the trusted network and connect to `ws://<docker-host>:8080/rpc` (or open
`http://<docker-host>:8080` for packaged assets). Do not publish it to the public internet. Embedded callers can use
`start(port = 8080)`; it also binds to `0.0.0.0`. No Origin rewriting or stripping is needed. FIXME

### Configured startup

The storage root must already exist; opening storage can initialize missing storage files/subdirectories.
Startup requires a configuration path:

```sh
mkdir -p ./yallmo-storage
sbt 'server/run --storage ./yallmo-storage --config ./private/server.json --workspace ./my-project'
```

Server-owned `ConfigFile` loading reads the private configuration or initializes an empty catalog (private POSIX
permissions). `--config` accepts `.yaml`/`.yml` as well as existing JSON paths, with the same typed validation.
YAML catalog updates retain comments and unknown fields; loading never rewrites existing files. See the
[configuration formats and explicit migration guide](../docs/CONFIG_AGENT_PROVIDER.md#json-and-yaml-configuration).
Keep it private: it can contain provider credentials. Standalone startup registers configured agents
only, without a fake local human, OS-name lookup, selection, login or inference. `userName`, `defaultAgentId` and
`transcriberAgent` were removed from Config; old terminal preferences no longer apply. Unknown raw fields survive
catalog edits but do not become active server preferences.

The client-only REPL requires `--user-name <id>` and accepts optional `--agent <id>`, `--log-level` and `--server`.
The default endpoint is `ws://127.0.0.1:8080/rpc`; there is no embedded application or local execution fallback.
It never loads `yallmo.json`, probes tools, constructs providers or acquires local audio/login services.
`--config`/`--storage` belong to server startup; the REPL rejects them and `--transcriber-agent`.
Authenticated human actors use `user-<username>`; network identity comes from the HTTP session, never a client claim.
The provider picker exposes server listing and private ChatGPT login when all four provider methods are negotiated;
provider creation/editing, voice and interactive human transport remain pending. Configured prompts and session/history
commands use standalone server storage. Existing embedded adapters, audio/voice and debug implementations and their tests are retained for follow-up
integration; none is entered by the client-only startup path.

`--workspace` defaults to the server process working directory. It must be an existing directory
and is canonicalized once. Bash/Git use that workspace. `readFile`/`listFiles` instead use the configured agent's
`FsRead` when present, otherwise workspace, independently of Scala RPC wiring. Startup probes directory access,
Bash/Scala CLI availability and Git worktree membership, then validates configured capabilities against the available catalog. Apart from the explicitly configured BloodCode readiness checks above, it does not execute tools or agents.
Tool composition, availability models/probes and service layers live in server-module `ApplicationTools`.
`ServerApplication` owns scoped services, one `AgentCatalog` and one orchestration master. The REPL
connects over WebSocket and has no local tool probing or execution path. Tool implementations remain in core;
read-only file tools now use the shared `filesystem` capabilities.


SDLC remains bound to the shared yallmo-storage service, not to an agent root.
Paths must be relative to the selected read root (`.` lists the root); empty/absolute paths, `..` and symlinks are rejected.
A listing fails if any direct entry is a symlink. Direct module callers must also supply a root with no symlink
ancestors; server workspace configuration is canonicalized before opening. Inaccessible workspaces omit shared read
tools from startup availability. An invalid explicit agent root fails selection rather than falling back; operation
failures become tool execution errors.

These workspace roots are **not a sandbox**. Configured agent filesystem roots retain core's existing cwd-relative
semantics; `--workspace` does not silently rewrite them.

Configured mode retains complete executable `ResolvedAgent` generations in `AgentCatalog`: program, effective static
context and bound tools travel together. The WebSocket host derives its filesystem master from the required configured backend. Author/session,
Busy/expected-head and continuation policy are applied directly by
[`ServerExecutionService`](src/main/scala/fmgp/yallmo/server/application/ServerExecutionService.scala) before orchestration.
Client and core tool-service layers surround the entire host scope, so captured HTTP services outlive application work. Configured connections with a claimed human ID can execute; anonymous connections remain viewers.
Authentication is explicitly deferred; a claimed `UserId` selects server-owned actors, not an authenticated principal.

### Startup validation failures

Startup exceptions retain their underlying storage or capability-validation cause. For `objects.jsonl`, diagnostics
identify the physical 1-based line (including blank lines), the message ID when decodable, and the failed check.
Hash mismatches show the stored ID and the ID computed from the current canonical message encoding; this can indicate
changed data or incompatible serialization, not necessarily intentional tampering. Missing-parent errors identify both
the child and the missing parent. Invalid JSON/schema errors omit stored content and decoder input.

Loading remains fail-fast: the reported record is the **first** invalid record, not an exhaustive corruption report.
Startup does not repair records or rewrite their IDs. Stop writers and back up the store before attempting recovery;
removing/replacing a message can break later parent references and session heads. These are local startup diagnostics,
not additional details exposed through RPC errors.

### Standalone storage ownership lease

Standalone startup canonicalizes the existing storage root and hold a nonblocking OS `FileChannel.tryLock` on
`.yallmo-server.lock` for the host scope. Concurrent standalone owners (including same-JVM owners and symlink root
aliases) are rejected. Symlink lock files are rejected. Scope exit or failed startup releases the lock/channel, but
**never deletes the lock file**, avoiding replacement-inode races.

This is a cooperative standalone ownership lease, **not** a storage mutation mutex, authentication boundary or full
external-writer exclusion. Legacy local and embedded users do not yet participate in the lease: they still **must not
write this root concurrently**. Admission/cutover for those users remains future work; do not remove/replace the lock
file while an owner is running.

## Logging

The standalone server defaults to **INFO**. Choose a minimum level at startup:

```sh
sbt 'server/run --storage ./zzz --config ./private/server.json --log-level debug'
sbt 'server/run --storage ./zzz --config ./private/server.json --port 8080 --log-level=trace'
```

Levels are case-insensitive; both `--log-level debug` and `--log-level=debug` work, in any option order.
`warning`, `error` and `fatal` select higher thresholds; `off` suppresses application ZIO logs (not sbt/SLF4J output).
The configured console logger is installed before HTTP startup so connection fibers inherit it.
Unexpected domain/storage failures log their original cause at ERROR **before** being sanitized to the browser's
`Internal error`. Request logs include `rpcMethod` and, for session reads/submissions, `sessionId` (and submission
`agentId`). Execution failures/defects also log their causes. Expected NotFound/Conflict/authorization responses do
not become ERROR logs. Error causes can contain sensitive provider details; keep server logs private.

| Level | Server output |
| --- | --- |
| INFO (default) | Startup/listening/shutdown and each established WebSocket connection/disconnection. Connection events include a shared `connectionId`; the connected event includes peer IP when available. |
| DEBUG | INFO plus incoming/outgoing JSON-RPC message directions and byte counts, close status, and startup storage path. No full RPC payloads. |
| TRACE | DEBUG plus full incoming/outgoing JSON-RPC text payloads, including malformed incoming JSON. Payloads are JSON-string escaped so control characters/newlines do not create extra log lines. |

**TRACE is sensitive:** transcript/tool text can contain secrets and outgoing blob chunks contain base64 attachment
bytes. Enable it only for private local debugging; do not publish/share raw logs. Startup emits a warning when TRACE
is selected. Upgrade headers, cookies and query strings are not included in the new connection/payload logs. These
are application-message logs, not HTTP asset bodies or WebSocket ping/pong dumps.

Embedded servers use their caller's ZIO logging configuration; configure the logger before calling `start`.

## Embed and connect

With an already-created `ServerExecutionService` backend:

```scala
import fmgp.yallmo.server.{OrchestratorWSServer, OrchestratorWSClient}
import zio.*

ZIO.scoped {
  for {
    port <- new OrchestratorWSServer(configured).start(0) // all interfaces, ephemeral port
    client <- OrchestratorWSClient.connect(s"ws://127.0.0.1:$port/rpc")
    sessions <- client.listSessions
  } yield sessions
}
```

`routes` can also be installed in an existing host. Construction starts no listener. Scope exit shuts down the listener
and client resources. The JVM client implements the transport-neutral `OrchestratorClient`, not the in-process execution
interface. `connect` completes initialization before returning; `close` is available for explicit disconnection.

## Protocol and clients

Initialized clients can opt into `events.subscribe` / `events.unsubscribe` and receive redacted `events.update`
notifications on the same `/rpc` socket. `events.subscriptions` (`{}`) lists only that socket's active subscription
descriptors (ID, stream ID, nonce, scope, original start sequence), without messages or side effects;
the JVM client exposes this as `listEventSubscriptions`. Storage and pending live delivery run in parallel; terminal confirmation or
uncertainty is explicit, and only canonical ordered outcomes move session pointers. Register-before-snapshot bootstrap
includes bounded in-flight observations. Each connection supports up to eight independent feeds, each with a 128-event / 2-MiB buffer; overflow
or a 5-second send stall closes that socket with 1013 for snapshot recovery. Storage and other subscribers are not
subject to browser eviction. There is no durable replay or external-process filesystem watching. See the protocol's
subscription section for nonce, revision, bootstrap and failure semantics.
Omitted scope selects metadata-only inventory. Pass `{"kind":"all"}` explicitly for the global graph, or
`{"kind":"session","sessionId":"chat-<uuid>"}` for canonical ancestry plus session/turn-attributed live observations.
A missing session can be subscribed before `TurnSubmit.Target.New(Some(id))` without creating it. Canonical updates
include newly required ancestry deltas, not full history; origin metadata never implies message ownership or successful head publication. Sequence is contiguous
per subscription, independent of canonical session revisions. See `PROTOCOL.md` for reconciliation and pre-Send Chat.

[PROTOCOL.md](PROTOCOL.md) specifies exact JSON-RPC method names, params/results, errors and notifications. Wire DTOs
use derived zio-json codecs. Domain IDs, session summaries, tasks/results and tool definitions reuse the existing
model types. Only message/session snapshots exclude private provider continuations.

Enabled methods:

- `initialize`
- `sessions.list`, `sessions.state`, `sessions.get`
- `messages.list`, `messages.ancestors`, `agents.list`
- `blobs.list`, `blobs.read`

Configured trusted-environment Operators additionally enable `turn.submit` with explicit New/Existing targets, `turn.generate` for [manual execution from saved history](PROTOCOL.md#manual-generation-from-saved-history), and `branches.submit` for a truly
sessionless managed branch from an exact persisted parent. Other mutation/control/
diagnostic definitions remain disabled; no progress notifications are advertised. Unix-domain sockets remain deferred.
The JVM client uses dependency-free public JDK WebSocket (JDK 21+ resource lifecycle), not a synthetic-Origin transport;
it never bypasses server policy. Read `capabilities` from cached initialization, not a second initialize.

The website uses `web-harness/.../OrchestratorWSClient.scala`, a browser-native WebSocket adapter with a Future API.
`webHarness` depends on `protocolJS`, which depends on `modelJS`. The `protocol/shared/src` directory owns the
JSON-RPC envelopes and wire types; their existing `fmgp.yallmo.server` packages are unchanged. The JVM-only server
depends on `protocolJVM` and `coreJVM`. There is no direct source inclusion or duplicate browser DTO layer.
Models, including System One/macros, compile and test on both platforms; the browser does not depend on core/providers/tools.
The JVM client and transport adapters remain in `server/`.

Both clients correlate concurrent requests over one connection and bound pending requests to 128. Request deadlines
are 15 seconds by default for reads/create; `turn.submit`, `turn.generate` and `branches.submit` have no short read deadline. Timeout/interruption abandons the local wait, not server work. Close/error fails pending
requests; late replies are ignored. The JVM client reconnects explicitly; the browser automatically retries transient
socket initialization up to five times with backoff. Neither replays requests.

The browser socket belongs to the application root, opens on mount and closes on unmount/page unload. Tabs reuse it.
The toolbar reports reconnect progress and offers explicit Reconnect after exhaustion. Close code/reason/clean status
reach the browser console and notification; server-initiated closes log reasons with connection IDs. A recovering Chat
submission uses `turn.recover` and a fresh canonical history baseline, never resubmission or replay of abandoned queries.

## Website behavior and downloads

Eight hash-linked tabs preserve browser back/forward; the conversation sidebar selects sessions:

- Chat: session picker, ordered transcript and composer.
- Conversation graph: interactive Cytoscape DAG of all stored messages (no depth cutoff), missing-parent placeholders
  and distinct session → published-head pointers. Stable timestamp/ancestry lanes, gesture pan/zoom and query-only keyboard-selectable search results.
  Session nodes sit below heads; one draggable message-card inspector closes on outside click or Escape.
  Live snapshots poll every two seconds while connected and visible, preserving the view and updating sidebar sessions.
  The bottom composer submits an unnamed branch from the selected message without creating or moving any session.
  See [Conversation DAG inspector](../docs/CONVERSATION_GRAPH.md) for polling and branch semantics.
- Agents: registered IDs, without initializing agents.
- Providers: configured providers and operator login controls.
- Blobs: actual stored IDs, including unreferenced blobs.
- Scalamode: direct restricted Scala execution through the configured agent.
- SDLC: read-only task and intent inspection.

Only the mounted tab queries data. Transcript text is rendered as text, never HTML. Function-call arguments are
pretty-printed; tool-result JSON fields/output and long-text collapse behavior are preserved.

Attachment links now download via sequential `blobs.read` RPC chunks on the same socket, not Fetch or a blob HTTP URL.
The browser validates IDs, offsets, total size, EOF and decoded chunk sizes before constructing a local Blob/download.
Chunks are at most 64 KiB decoded; downloads are capped at **64 MiB** in the browser. Partial-transfer errors are shown
next to the link. Leaving the application closes requests and discards partial data. Object URLs and timers are cleaned
up. Other tab queries can interleave with chunk requests.

## Security and transport limits

- The listener always binds to **0.0.0.0** for trusted-network access. No operator authentication.
- Host and Origin are unrestricted, including browser WebSocket upgrades. Network reachability is the trust boundary.
- `local-viewer` / `viewer` is a local marker, not an authenticated OS principal.
- Static responses use no-store, nosniff, no-referrer, frame denial and a restrictive CSP allowing the same-host WebSocket.
  Diagrams use client-created opaque `srcdoc` documents and lazy JavaScript assets only: no image/HTML rendering endpoint,
  image Blob permission, renderer route or framing exception. All server documents retain `X-Frame-Options: DENY` and
  `frame-ancestors 'none'`. The build emits private `diagram-script-hashes.txt` metadata; the server reads it once to
  authorize exactly the trusted renderer/display runtimes in CSP (no arbitrary inline scripts/eval). If metadata is
  absent/unreadable/malformed, a warning is emitted once and neither runtime is authorized; the rest of the app stays
  available. Validation requires exactly two distinct, well-formed hashes, with no silent filtering/truncation. Each child
  document further restricts itself to its own runtime hash and no
  external connections/images/fonts/objects/forms/nested frames. SVG is sanitized before entering the display sandbox.
  Raw Markdown HTML/images are still escaped by the frontend renderer.
- HTTP writes are rejected. Filesystem paths, agent objects and private provider continuations are not normal RPC values.
- Eight nonwaiting connection workers keep reads responsive during execution; overload closes with 1013. Batches
  process sequentially within a worker; writes/control sends serialize. JSON messages are bounded to 1 MiB assembled, batches to 64 members. Oversized responses close with 1009. Large snapshots
  can hit the message limit; pagination is not implemented. Core's existing full-blob in-memory reads are unchanged.
- Frames are assembled with a total byte bound. In pinned ZIO HTTP 3.0.1, bytes already lost by decoding an initial
  fragment that splits a UTF-8 code point cannot be recovered; that case (and non-final initial U+FFFD) is rejected with
  1007 rather than silently corrupted. Splits across continuation frames are decoded together.
- ZIO HTTP's own inbound event queue is unbounded. These limits do not make the listener a hardened public server.

Do not publicly proxy/tunnel this listener. Keep every direct/proxied access path inside the trusted environment.

## Validation

```sh
sbt 'server/testOnly *'
sbt 'protocol/testOnly fmgp.yallmo.server.jsonrpc.YallmoProtocolSuite'
sbt 'protocolJS/testOnly fmgp.yallmo.server.jsonrpc.YallmoProtocolSuite'
sbt 'repl/testOnly fmgp.yallmo.repl.Connected* fmgp.yallmo.repl.terminal.ConnectedTerminalSuite'
sbt 'webHarness/testOnly *'
sbt 'webHarness/fastLinkJS'
sbt 'server/bundle'
```

Server tests cover real WebSocket reads/errors, shared-master visibility, blob chunks, request correlation, timeout,
close/scope cleanup, protocol/fragment bounds, SPA asset boundaries, unrestricted trusted Host/Origin access, removed REST routes, CLI
options, configured composition/tool availability, service lifetime, viewer guards and configured REPL/browser execution, concurrent independent turns, Busy/head conflict, detached
completion, closed-scope delivery and overload, standalone root
lease contention/cleanup/aliases, connection-ID logging and INFO/DEBUG/TRACE/OFF filtering. Frontend tests cover shared-domain wire decoding, hash navigation, text/tool formatting, socket lifecycle,
reconnect without replay, deadlines, out-of-order replies and partial-download validation.

Historical website migration validation: **44 server tests + 22 frontend tests** (not current full-suite counts). A real standalone `--log-level trace` smoke check verified
the startup warning, connection/disconnection ID and both RPC payload directions. Scala.js linking and the production
bundle were validated during the website migration. Vite reports
its size advisory for the current approximately 1 MB JavaScript bundle (about 288 KB gzip); bundling succeeds.

Browser smoke checks exercised the packaged production host and Vite proxy using an isolated three-message fixture:
all five tabs, graph nodes/inspectors, literal HTML text, multiline tool output, a byte-exact attachment download, one
application WebSocket/initialization, and zero legacy API requests. The prior broken REST-viewer suite was replaced
by tests for the new host; no test-source exclusions are needed.

## User and acting-agent identities

Initialization claims a `UserId` (for example `fabio`) and returns owned actors in `identity.agentIds`.
Chat selects `user-fabio`; website/harness features select `web-user-fabio` on the same connection.
`turn.submit`, `turn.generate`, `branches.submit` and `agents.invoke` require `actingAgentId`, separate from recipient `agentId`.
The server validates ownership and invocation message authorship before execution. No implicit sessions or
authentication are introduced; recipient capability checks remain unchanged. See [the wire contract](PROTOCOL.md#connection-and-capabilities).

Conversation allocation is part of `turn.submit`: use `target: {kind: "new", name?: SessionId}` for the first prompt
and `target: {kind: "existing", sessionId: SessionId}` for later prompts. `sessions.create` instead creates a session pointer at an existing message without executing an agent.
New/Existing are explicit; missing IDs never silently create or resume a session. Execution failures retain any
allocated session ID, and clients never retry an unknown first submission automatically.

### Unnamed branch execution

`branches.submit` accepts strict `{parentId, agentId, task: {prompt}, actingAgentId}` on configured Operator connections.
It validates complete immutable ancestry before accepting the user prompt, runs the configured model/tool runner with a
fresh inherited-provider-continuation scope, and returns distinct `BranchOutcome` terminal data with real public message
IDs. It never allocates a session or touches membership/head pointers. Generated writes drain and are verified before
success; uncertain/partial failures require inventory inspection, not automatic retry. Application-owned work survives
loss of the caller's wait; configured budgets still apply. This is not transactional storage or exactly-once tool execution.
See [graph composer/API details](../docs/CONVERSATION_GRAPH.md#unnamed-branch-composer) and [the wire contract](PROTOCOL.md#sessionless-branch-submission).

## Streaming live dictation

The optional [live-dictation configuration](../docs/CONFIG_AGENT_PROVIDER.md#optional-streaming-live-dictation) selects a
named `SherpaOnnx` provider backed by the [independent engine image](../docker/sherpa-onnx/README-SHERPA-ONNX-DOCKER.md). No Python/JNI
runtime is added to the Yallmo JVM. Authenticated Operators use the same `/rpc` socket; there is no new unauthenticated
speech endpoint or capability-discovery call. See [the protocol](PROTOCOL.md#streaming-live-audio) for messages.

`LiveAudioService` owns each recording under both the application execution scope and its browser connection scope.
Logout/revocation, transport loss and shutdown interrupt live recognition rather than detaching it as a chat invocation.
The server reserves one full 960,000-byte PCM budget per recording (30 seconds at mono 16 kHz PCM16), up to 16
reservations / 15,360,000 reserved PCM bytes. This is not an exact JVM heap bound: WAV construction and transport copies
are separately bounded per recording. One recording is allowed per connection; each engine process admits one stream.
The input FIFO holds 12 chunks, the live-event queue 32 events and the shared notification writer queue 64 envelopes.
An overflowing audio queue fails explicitly; chat and speech pumps share the existing serialized socket writer.
Samples are never silently dropped/replayed. Consumer overflow closes the connection rather than silently dropping a
final/terminal event. Partials are currently bounded, not coalesced. Setup, idle input, recognition and persistence
have deadlines; recording bytes cannot exceed 30 seconds even when sent faster than realtime.

Recognition streams live while admitted PCM is kept in RAM. Nothing is written to blob storage until valid provider
Completed. Optional persistence constructs a canonical mono 16 kHz PCM16 WAV, appends it through an existing bounded
blob uploader, and publishes a BlobId only after `complete` succeeds. Preparing has a 15-second response deadline; after admission the commit response wait is at most ten seconds. These
are **not filesystem-I/O deadlines**. Publication executes in one of four bounded application-owned commit slots, outside
the upload registry permit. Its original PCM reservation and staging bytes stay charged until definitive cleanup, even
after the browser disconnects. The uploader retains identity and bytes while committing; neither Begin/Read storage
checks nor publication hold the registry permit. Legacy Complete still waits for its definitive outcome.

The live path bounds PCM reservation to 15,360,000 bytes; WAV construction and uploader staging are separate copies,
bounded by the 16-recording limit and existing global 16 MiB upload-staging limit respectively (headers add 44 bytes per WAV). Up to four commit staging buffers
and their storage adapter copies can outlive connections. This is bounded accounting, not an exact heap guarantee;
blocking filesystem/native memory adds overhead. Once a commit is admitted, Cancel cannot promise deletion.

A ten-second wait expiry or ambiguous publication failure yields `AudioStorageResult.Uncertain(blobId)` with usable
transcript and a stable read-only reconciliation identity. No retry, ID reuse, second Completed event or storage rollback
is implied. A failure before commit admission yields `Failed`. Disconnect releases capture/provider/connection state
promptly while the bounded application commit retains ownership. Application shutdown still waits for uninterruptible
publication and may stall on pathological filesystem I/O. This limitation is intentional and is not hidden behind an
outer timeout. Audio and transcript payloads, hints and credential-bearing fields are excluded from RPC traces.

Acceptance status: source/fake-engine/DSP/lifecycle tests and native model tests are supplemented by real core-provider
and Chromium→authenticated RPC→provider tests against `ws://host.docker.internal:6006/stream`. English/Portuguese,
meaningful partials before Finish, exact retained WAV bytes, safe draft insertion, concurrent deterministic test-chat
traffic, cancellation and no auto-send passed. Synthetic microphone input and a stub chat model were used; recognition
and the audio path were real. Follow-up review also added direct/replacement duplicate-Begin blob-read regressions.
Actual SBX-local image build and host image identity/resource inspection remain unverified, not replaced by these tests.
Real Mac microphone/device/accuracy, same-recording language switching, playback and resource measurements remain checks.
