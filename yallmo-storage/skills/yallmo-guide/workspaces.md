# workspaces

**Status:** JVM SSH Bash and persisted-history workspace controls are implemented. Remote SFTP/file/Git adapters and live output are future work, not callable V1 features.

## Workspace contract (implemented)

`WorkspaceContext` is one portable enum: `Here`, `Local(cwd)`, or `SSH(machine, cwd)`. It is not a filesystem, authorization grant or containment root. It contains no JVM paths, credentials, SSHJ objects or live resources and compiles for Scala.js. Remote directories retain remote syntax; they are never parsed as host paths.

There are exactly three authorities:

- The latest persisted `MessagePayload.Workspace(workspace)` in chronological **accepted ancestry** selects the next operation. Calls, outputs and status text never select a workspace. Legacy ancestry with no event resolves to `Here`, mapped to the configured local cwd for workspace-aware operations. Runs do not synthesize selection events.
- `FunctionCall.workspace` alone fixes an actual invocation's destination. `FunctionGenericOutput.workspace` mirrors its call, including failures and skips. Moving a head or making another selection never redirects already recorded work.
- The application-scoped SSH machine cache owns only resources, not selection. There is no session workspace map, selected reference, speculative batch projection or captured-selection mismatch check.

The small stateless `WorkspaceBindings` server binding uses `AgentRunner.execution(..., bindAccepted)` for run-start prompts and tools, including submit, generate and branch execution. Core resolves effective accepted history again before each batch. `WorkspaceFunction.inWorkspace` preserves the implementation and its independently rooted capabilities. `CapturedWorkspace` is one invocation's context and optional Bash executor; the application, not the history or DTO, owns transport lifetime.

Environment binding forwards this integration using `AgentFunction.provideEnvironment`. The original tool implementation, Bash timeout/output settings and bound capabilities survive selection. An opaque trusted replacement of an existing project function is conservatively local-only unless it implements the seam; it is never reconstructed as unrestricted remote Bash. Legacy function keys are used only to install that fail-closed compatibility guard, not to dispatch remote operations. Other host tools do not opt into workspace routing.

### Configured local filesystem roots (V1)

Startup `readFile`/`listFiles` use the `FsRead` capability rooted at the originally configured workspace. Explicit per-agent filesystem roots remain independent and take precedence. `.` denotes the bound root; empty paths, absolute paths, parent traversal (`..`, even inside a path) and symlinks are rejected. No machine-root capability or host-path translation is installed.

**Filesystem relocation is deferred to V2.** Both `Here` and explicit `Local(cwd)` retain the original read/list capability: selecting a different local cwd does not relocate these tools or widen their permissions. SSH selections fail closed before parsing arguments or using local I/O. Bash and Git still honor local cwd selection; authorized arbitrary execution is not filesystem containment.

`FsRead`/`FsWrite` contracts are unchanged. `AgentCatalog` captures explicit private roots; `ApplicationTools.selected` rebinds only its known filesystem implementations, never arbitrary custom functions by name. `ServerApplication.make` retains its existing `selectedFunctions` callback contract (private root or default filesystem). Environment bindings preserve these capabilities and the local-only guard. Host Scalamode, storage/SDLC and skills retain their own roots. As with the existing filesystem, path checks are not an OS sandbox: concurrent mutation can race with checks, and hard-link aliases are not prevented.

## Implemented V1

An agent with access to the remote tool can select a trusted named SSH workspace and continue using ordinary `bash`. There is no separate remote-exec function or local SSH subprocess. SSHJ exists only in core JVM; shared models and Scala.js do not depend on it.

### Trusted configuration and permissions

The top-level `remotes:` map in the server's JSON/YAML configuration contains named targets. Each key is a `MachineId` (an opaque string, 1–128 characters, no colons, control characters or surrounding whitespace). This restriction applies to the ID, not to the host address or path. Loading configuration neither connects nor selects a target. Illustrative configuration (not an installed target):

```yaml
remotes:
  buildbox:
    host: buildbox.example.invalid
    port: 22
    user: developer
    privateKey: /absolute/host/path/to/identity
    knownHosts: /absolute/host/path/to/known_hosts
    directory: /srv/project
  agentbox:
    host: agentbox.example.invalid
    port: 22
    user: developer
    sshAgent: env
    hostKeyFingerprint: SHA256:w+RUg/QJFranEFijXJA/3LtXO0YB3p6VxhMd+1jwYBQ
    directory: /srv/project
agents:
  remote-developer:
    agentType: OAIAgent
    providerIds: [my-provider]
    config:
      model: my-model
    capabilities:
      tools: [remote, bash, filesystem, repositoryChanges, skills]
```

- Exactly one authentication source per target: `privateKey` (an unencrypted key file) or `sshAgent`. `sshAgent: env` resolves the server process's `SSH_AUTH_SOCK` at connect time; any other value is a literal absolute Unix socket path (in Docker SBX, `/run/ssh-agent.sock`). An agent-held key never leaves the agent: only a public-key listing and sign requests cross the socket, and the first identity the agent lists that the server accepts is used.
- Exactly one host-key trust source per target: `knownHosts` (an OpenSSH known_hosts file) or `hostKeyFingerprint` (`SHA256:<unpadded base64>`, exactly as `ssh-keyscan host | ssh-keygen -lf -` prints it). Unknown or changed keys fail closed; there is no accept-all verifier.
- V1 supports file-held, unencrypted private keys and agent-held keys; passwords, interactive authentication, jump hosts, passphrase prompts and `ProxyCommand`-style agent constraints are not supported.
- **No tilde expansion:** credential references are literal host paths (relative paths use the server process directory). Remote directories must be absolute POSIX paths without control characters and are never host-side `Path` values. Config's explicit `${NAME}` substitution still applies when loading a configuration file.
- **Normal tool inheritance:** the server offers `remote` when `remotes` has at least one target. Omitting `capabilities.tools` inherits all available tools, including `remote`. This gives unrestricted agents access to every configured SSH target. To keep an agent local, set an explicit tool allowlist without `remote` (or `tools: []` for no tools). A `capabilities.functions` allowlist can hide controls but cannot override tool restrictions or detach an authorized agent from the conversation's workspace.
- Bash is separately authorized: enabling `remote` does not enable `bash`. Selection grants no additional functions. Native request filtering and trusted tool wiring respect these restrictions.
- A workspace starting directory (local or remote) is not a sandbox. Authorized Bash can access anything allowed to the remote account. Rooted host filesystem restrictions do not constrain arbitrary Bash or Scalamode.

### Controls and routing

All four functions belong to the existing `remote` tool group:

| Function | Arguments | Behavior |
| --- | --- | --- |
| `remoteConnect` | `target`: configured name | Authenticate and validate the configured directory and Bash/GNU timeout before returning a typed selection change. |
| `remoteStatus` | none | Show workspace routing, target/cwd and transport state without dialing. |
| `remoteChdir` | `directory`: absolute remote POSIX path | Validate a new directory on the recorded current target, then return a typed selection change. No shell expansion or home substitution. |
| `remoteDisconnect` | none | Explicitly return this conversation to local routing. |

Only successful authorized `remoteConnect`, `remoteChdir` and `remoteDisconnect` results change selection. They return `ExternalFunctionResult.WorkspaceChanged`; the runner appends the generic result and hidden typed event together through its fenced history append. Failed, denied or stale controls never change accepted selection. `remoteStatus` returns text only and never dials.

Batches are stamped purely from one accepted selection, without guessing earlier controls' outcomes. Process through the **first attempted change**, then return an explanatory skip result for **every** later call (including host tools), whether that change succeeds, fails or is denied. The model must request a fresh batch for dependent operations. Status is not a change. Generic outputs always mirror their recorded call destination.

For remote-enabled agents:

- Ordinary `bash` uses the selected SSH workspace; legacy history and disconnect use the configured local cwd.
- `readFile`, `listFiles`, `repositoryChanges` and `gitCommit` **fail closed** when remote is selected, including if its transport is unavailable. V1 does not implement remote file or Git routing; these functions must never silently use the host project instead. Authorized Bash can perform remote file/Git commands explicitly.
- `gitCommit` requires a grant on the authenticated account (`users.<username>.enableGitCommit`) and permission from the selected agent's capabilities. It follows captured local cwd, commits the current index with Git's configured signer, and never retries unsigned. This does not impose a signing policy on Bash.
- Skills, conversation/storage/SDLC functions and Scalamode remain host-side. Selecting SSH does not relocate arbitrary JVM/Scala.js execution or harness storage.
- At each execution entry (session or branch), a fresh system-prompt snapshot identifies local or remote routing and transport state. Snapshot/status reads never connect. Successful control results communicate changes during the run; ordinary Bash output has no status suffix.

Agents whose tool allowlist excludes `remote` use the same workspace contract with a fixed local context. They receive neither remote tools nor an injected remote snapshot and cannot access accepted SSH selections. Agents authorized for remote routing retain a saved SSH selection even if its machine disappears from configuration or no remotes remain: prompt/status report unavailable and execution fails closed, never silently local. Previously persisted tool results can of course remain in shared conversation history; they do not grant remote authorization.

### Scalamode: execution backend versus workspace

Selecting SSH changes where ordinary Bash runs, **not where Scalamode runs**. The configured JVM or Node backend still executes on the host. Its working directory is chosen by the executor, not by `remoteChdir`. Any injected filesystem capabilities retain their host-side roots. For example, with `buildbox:/srv/project` selected, `bash("pwd")` starts in `/srv/project` on `buildbox`, but a Scalamode filesystem read does not read from `buildbox`.

Giving host-executed Scala code access to workspace-aware operations and moving the Scala runtime itself to another machine are separate future decisions. Neither follows from selecting a workspace.

### What conversation storage records

`WorkspaceContext` encodes as a single string when present:

| Scala value | JSON in a containing object |
| --- | --- |
| `Here` | `{}` |
| `Local("path/to/folder")` | `{"workspace":"CWD:path/to/folder"}` |
| `SSH(MachineId("buildbox"), "/srv/a:b")` | `{"workspace":"SSH:buildbox:/srv/a:b"}` |

Only a missing workspace field decodes to `Here`. It has no standalone JSON value; explicit `null`, empty paths and the old object format are rejected. The colon after the SSH machine ID ends the ID, not the path. The codec validates the ID syntax; `remoteConnect` looks it up in the configured `remotes` map before selecting a workspace.

Conversation storage stays on the host. Scala callers must supply `workspace` when constructing `FunctionCall` and `FunctionGenericOutput`. Older JSON without that field still decodes as `Here`; re-encoding leaves it out, preserving legacy content-based IDs. `Here` means use the original binding, not proof of local execution. Skill loads are always `Here`. Remote controls run on the host but record their current workspace so `executeAt` receives it; successful typed changes describe the next selection. Other host tools stay `Here`. `ScalaModeOutput.executionEnvironment` identifies the separate host execution backend.

Providers propose calls with `Here`. Before persisting a batch the trusted runner records the effective history selection for workspace-aware Bash, project files, Git and controls, preserving provider item IDs and order. Explicitly restricted agents instead stamp their fixed configured local workspace. Dispatch uses the recorded workspace, including legacy `Here` through `executeAt`, never a current mutable selection. The field describes the intended destination, not evidence that the operation succeeded or even ran. Provider arguments and output text are unchanged.

Hidden workspace events persist in storage and protocol history, but are filtered from provider/native/decision inputs. External append/invoke and agent-output boundaries reject manufactured selection events. Scala callers supply both call and generic-result workspace explicitly; there are no constructor defaults.

Direct `agents.invoke` calls do not change a conversation. A `Local` workspace supplies the starting directory to Bash and Git; `readFile`/`listFiles` retain their configured local roots until V2. Direct SSH Bash uses the application-scoped lazy transport for the named configured target. It requires Bash and `remoteConnect` permission plus `remoteChdir` permission for a non-default directory. No SSH authorization comes from the field itself. Unknown targets, unauthorized requests and unsupported remote file/Git operations fail without running locally. Reading stored messages never dispatches commands.

Successful remote control results include routing information as text. They are not an execution log for subsequent calls: an agent without remote permission can run locally in the same conversation, and an in-flight call can finish after a switch. Do not infer a past call’s workspace from the latest control result or current selection.

### History and resource ownership

Selection follows accepted ancestry across messages, agent switches, full application shutdown/reopening, forks, regeneration and branch-only submissions. Head moves and rebases select only events retained in the resulting chronological ancestry; orphaned or stale events remain audit objects, not routing authority. A branch requires no live session binding. Embedded callers using `ServerApplication.make` alone do not install the scoped machine runtime.

Application construction creates a bounded cache with one lazy transport owner per immutable configured machine, independent of sessions and cwd. It loads no keys and opens no sockets until authorized validation or Bash execution. Each invocation carries its own immutable cwd and shares the machine transport; failed directory validation cannot poison another cwd. Disconnect changes history, not resource ownership. Idle expiry closes sockets, while full application shutdown closes all transports and channels. There are no retired selections or retained session metadata. `RunContext` owns no SSH clients, credentials or background fibers.

### Connection and command behavior

`core/jvm/.../tool/SshWorkspace.scala` owns an immutable configured machine, authenticated transport, active-call accounting and idle expiry; invocation cwd is separate. `BashTool.inWorkspace` shares ordinary parsing and result rendering with the existing local tool.

- One authenticated connection is reused, with a fresh non-interactive exec channel per command. No PTY, login shell, persistent environment, aliases or persistent `cd` state. Dependent shell operations belong in one command.
- Directory and command strings are independently shell-quoted, including embedded single quotes. Each command runs conceptually as `cd -- <cwd> && exec timeout --signal=TERM --kill-after=5s <duration>s bash -c <command>`.
- V1 requires Linux/OpenSSH, a POSIX-compatible account shell, Bash and GNU timeout. Connect/reconnect validates required utilities; each invocation validates its own directory. There is no home-directory substitution.
- Both stdout and stderr drain concurrently into one bounded retained result; excess bytes are discarded while draining continues. Final output reports exit code, timeout and truncation, not live events.
- Connect/handshake and SSH request waits are bounded. After authentication the live socket has no read timeout; 15-second keepalives with at most three misses detect silent transport loss, without killing quiet commands merely for exceeding the handshake timeout. Per-command remote timeout and a separate client deadline bound waiting; cleanup may also consume a bounded SSH request wait.
- Idle transport closes after five minutes without active calls. Merely selected workspaces do not dial in the background. The next pending invocation lazily opens a connection and validates its recorded directory.
- Concurrent pending callers coordinate readiness. Only **pre-dispatch** transient readiness failures receive up to three attempts with bounded jittered backoff. Authentication rejection, host-key failure and invalid cwd do not automatically retry. A status/prompt read never triggers retries.
- Dispatched commands are **never replayed**, and unavailable SSH never falls back to local execution. Missing exit status, transport loss, interruption and client deadline do not imply command success; the remote outcome may be unknown.
- Interruption or a channel-local failure closes that invocation's channel, not other healthy channels on the shared transport. Only an unusable shared connection is invalidated.

### Validation and limitations

Focused loopback MINA tests use generated temporary credentials and real Bash/GNU timeout. They cover quoting, output bounds, timeouts, missing status, transport loss, idle reopening, retries, scope cleanup, concurrent cancellation isolation, rejected authentication/disconnect and a quiet command longer than ten seconds.

Run the disposable Docker/OpenSSH conversation smoke test with:

```sh
bash server/src/test/resources/remote-workspace-smoke.sh
```

The script generates isolated test credentials, builds an unprivileged read-only Alpine/OpenSSH fixture, publishes SSH only on loopback, uses tmpfs and no host mounts, and traps cleanup of its container/network/image and temporary files. It tests actual server submissions across messages, conversation isolation, inherited and restricted tool permissions, snapshots, failed selection, fail-closed routing, typed events and skip-after-change behavior, full application shutdown/reopening without connect, branches/forks/generation/head moves, missing saved targets, recorded in-flight destinations and scoped shutdown. It never uses configured user targets or keys. Without the opt-in fixture, the Docker-specific MUnit cases are skipped; ordinary local capability tests still run.

Known V1 limitations:

- GNU timeout exit statuses 124/137 are conventionally treated as timeout; intentional commands exiting with these codes are indistinguishable.
- Closing an SSH channel or timing out does not prove that all remote descendants stopped. This is not process containment or an exactly-once protocol.
- Stalled channel acquisition/cleanup and half-open network failure have bounded library waits but lack dedicated fault-injection coverage. Do not interpret smoke success as exhaustive network testing.
- No local read/list relocation, unrestricted project path navigation, SFTP, remote project file/Git tool adapter, live stdout/stderr events or background reconnection merely because a target is selected. Persisted selection restoration is implemented, without startup dialing.

## Future direction, not implemented

V2 must first decide local cwd relocation and project-path navigation alongside remote file semantics; neither is implemented in V1. Future workspace-bound file operations must use the existing captured-workspace seam and reuse existing `FsRead`/write/edit validation and result presentation rather than introducing a parallel command framework. A workspace directory must not be reinterpreted as a root; independently configured filesystem restrictions still apply. SFTP must preserve explicit root, symlink, encoding, ordering, limits and failure contracts; it does not supply these automatically. Multi-step operations must capture one workspace for their entire lifetime. Writes/edits must not be replayed after an uncertain transport outcome.

Live output would need an explicit event/stream extension beyond the current `Task[CommandOutput]` result. SFTP channel concurrency, safe upload/rename behavior and any remote Scalamode design remain separate future decisions. None changes V1's no-fallback/no-replay contract.
