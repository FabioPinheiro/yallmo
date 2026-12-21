# Goal: add filesystem operations without a second workspace router

**V2 design review — proposed.** See the [roadmap and acceptance criteria](remote-tool.md). Current behavior is documented in [Workspaces](../yallmo-storage/skills/yallmo-guide/workspaces.md) and [Lifetimes](../yallmo-storage/skills/yallmo-guide/lifetimes.md).

## Existing execution path to keep

| Question | Authority |
| --- | --- |
| Where should the next workspace-aware call run? | Latest trusted `MessagePayload.Workspace` in accepted message ancestry, subject to agent policy. Legacy `Here` uses the configured local binding. |
| Where does this call run? | `FunctionCall.workspace`, fixed before dispatch and mirrored by its generic output, including errors and skips. |
| Is an SSH connection open? | Application-scoped `SshWorkspace` cache keyed by configured machine. The cwd belongs to the invocation, not the socket. |

`WorkspaceBindings` binds authorized implementations, not mutable selection. Do not reintroduce a `SessionId` map or predict later calls after a workspace change. A successful control appends its output and hidden event together. Later calls in that batch are skipped and require a fresh batch. An unavailable selected SSH target stays unavailable; it never becomes a local file operation.

V1 read/list tools currently pass relative paths through their configured local `FsRead`; explicit `Local(cwd)` does not relocate them, and SSH is blocked. They reject absolute paths, `..` and symlinks. Local cwd relocation and unrestricted navigation are V2 proposals, not implemented behavior.

## V2.1 decision: project paths versus rooted capabilities

Review [WorkspaceFileTools.scala](../core/jvm/src/main/scala/fmgp/yallmo/tool/WorkspaceFileTools.scala), [WorkspaceFunction.scala](../core/jvm/src/main/scala/fmgp/yallmo/tool/WorkspaceFunction.scala), [WorkspaceBindings.scala](../server/src/main/scala/fmgp/yallmo/server/application/WorkspaceBindings.scala) and [Fs.scala](../filesystem/shared/src/main/scala/fmgp/yallmo/fs/Fs.scala) before selecting an adapter.

- Proposed project navigation, subject to V2 review: a project cwd is a starting point. `/home/dev/project` plus `../notes.txt` can reach `/home/dev/notes.txt`. An absolute path starts at the selected machine's root. Validate components in order: `missing/../file` must not bypass a missing component or symlink check.
- An explicitly rooted capability has a different contract: relative paths only, no parent traversal or symlinks. Never replace a private root with unrestricted SFTP. If its restrictions cannot be enforced remotely, deny the operation.
- Compare Pi's read ranges and truncation with the current Yallmo schema. Decide how to bound bytes as well as lines, handle an oversized line and report invalid encoding without buffering an entire remote file.
- Prefer scoped SFTP streams on the existing SSH transport. Verify channel cleanup on early termination and cancellation. Do not share an SFTP client concurrently without a documented guarantee.

**Review outcome needed:** identify which existing path and stream operations can be shared, and explain any remaining difference between local and SFTP behavior. Do not weaken `FsRead` to accommodate project navigation.

## V2.2 decision: safe mutation without a second edit implementation

- Compare Pi's write/edit arguments with `FsWrite` and current agent permissions. `FsWrite` also supports deleting trees, moving files and opening long-lived writers. Do not expose those operations or implement unrelated methods solely to satisfy the interface.
- Decide how newly introduced write permissions interact with inherited tools. A read-only filesystem binding must not gain write access. Decide whether a write may create missing parents or replace existing files.
- Validate edits against one original snapshot. Keep read, conflict check and replacement on the same recorded machine and cwd. Decide how to handle changed files, metadata preservation and servers without safe replacement semantics.
- Distinguish readiness retries from mutation replay. If connectivity fails after dispatch, report uncertainty. Neither a rename nor a pre-write comparison alone guarantees an atomic, conflict-free edit.

**Review outcome needed:** agree on authorization and failure behavior before exposing `writeFile` and `editFile`. Image results, remote Git and live command output are outside V2.

---

<details>
<summary>Historical V1 proposal — retained for rationale, not current behavior</summary>

The original sketches below predate persisted selection and on-demand reconnection. Their execution-owned selection, background retry proposal and open decisions are superseded by the guides above.

## Goal

Let an agent work on a remote project through the ordinary working tools, using SSHJ rather than a local SSH subprocess. Authenticate once, reuse the SSH connection, and open a fresh exec channel for each command. Reuse tool behavior instead of maintaining separate local and remote tool implementations.

Success means that selecting a remote workspace makes the applicable file and command functions operate on that workspace, with explicit target visibility, consistent tool behavior, bounded output, safe resource ownership, and no silent fallback to the local machine.

The `pi-ssh-remote` extension provides the motivating pattern: tool factories receive replaceable operations, such as `createReadTool(cwd, { operations: remoteReadOps() })`. Yallmo will use its ZIO dependency environment for the equivalent seam, rather than copying the TypeScript factory structure literally.

## Decisions

- Use **SSHJ** for JVM-native SSH client execution.
- Keep one authenticated connection per managed remote target, with fresh exec channels per command and SFTP channels for file operations.
- Execute commands non-interactively, without a PTY or a persistent shell.
- Separate model-facing function definitions from implementation-facing operations.
- Bind operations to a workspace; do not represent a remote working directory as a host-side `java.nio.file.Path`.
- Reuse validation, edit logic, output formatting, and limits across local and remote execution.
- Let `remote` select a coherent bundle of workspace operations.
- Define named remote targets in a top-level `remotes:` section of `yallmo.yaml`; configuration, active selection, and live connection lifetime are separate concerns.
- Follow Pi's model-visible status pattern: supply a workspace snapshot at agent-run start and report control changes through tool results, rather than appending connection status to every Bash result.
- Keep live connections, credentials, and background fibers in a scoped runtime module, not in `RunContext`.
- Reconnect failed transports in the background where appropriate, but never automatically replay an operation whose remote outcome may be unknown.

## Two interfaces, one implementation seam

The **model-facing interface** consists of function names, arguments, descriptions, and results. The **implementation-facing interface** consists of operations for reading, writing, editing, and executing commands.

Remote support primarily changes the second interface. The first changes only when adding functionality such as text ranges, image results, or live output.

```text
Model-facing functions
    │
    ├── read  ── validation, limits, result presentation ──┐
    ├── write ── validation, result presentation ─────────┤
    ├── edit  ── shared edit algorithm ──────────────────┤
    └── bash  ── validation, limits, result presentation ─┘
                                                        │
                                                        ▼
                                             Workspace operations
                                                /           \
                                               ▼             ▼
                                         Local adapter   SSH adapter
```

These are conceptual working-function names. Current Yallmo exposes `readFile` and `listFiles`; the Pi-style four-function set must not be mistaken for an already implemented Yallmo tool set.

### Existing seams and required adjustment

Current code already separates some behavior from execution:

- `core/jvm/src/main/scala/fmgp/yallmo/tool/WorkspaceFileTools.scala`: `ReadTool`, `LsTool`, `WriteTool` and `EditTool` use `WorkspaceFiles`.
- `filesystem/shared/src/main/scala/fmgp/yallmo/fs/Fs.scala`: filesystem operation interfaces.
- `core/jvm/src/main/scala/fmgp/yallmo/tool/BashTool.scala`: argument parsing and result rendering around `BashExecutor`.
- `core/jvm/src/main/scala/fmgp/yallmo/tool/ToolServices.scala`: `BashExecutor` currently accepts a local `Path` for each invocation.

The proposed command operations are workspace-bound. Illustratively:

```scala
trait BashOperations:
  def execute(
      command: String,
      timeout: Duration,
      maxOutputBytes: Int
  ): Task[CommandOutput]
```

The local adapter owns a local directory. The SSH adapter owns a remote directory and references the connection manager. Callers do not construct remote command wrappers or manage connections.

The final type names and migration details are not fixed here. This sketch preserves the existing bounded-result shape; it does not yet expose live output.

## SSH connection and command model

```text
One persistent authenticated SSH connection
    ├── Exec channel → command A → output + exit status → close
    ├── Exec channel → command B → output + exit status → close
    └── SFTP channel → file operation → release/close
```

Each exec request runs a fresh non-interactive command. On a typical OpenSSH server, the command string is evaluated through the account's configured shell; exact server behavior can be constrained by server configuration. There is no interactive shell protocol and no prompt detection.

Consequences:

- Authentication and transport are reused; shell state is not.
- `cd`, exported variables, aliases, and shell options do not persist between commands.
- Dependent shell operations belong in one command, for example `cd /srv/project && pwd && ls -la`.
- SSH supplies per-command exit status when the server reports it. A nonzero status is a command result, not automatically a failed ZIO effect.
- Transport/authentication/I/O failure is distinct from a command's exit status. Missing exit status must not be invented as success.

### Remote command wrapper

The remote adapter applies the saved directory and a remote timeout before running the user command. Conceptually:

```text
Fresh exec channel
    └── Apply remote working directory
          └── Apply remote timeout
                └── Run non-interactive Bash command
```

```bash
cd -- '/srv/project' &&
timeout --signal=TERM --kill-after=5s 30s bash -c 'your command'
```

This is illustrative, not a string-concatenation recipe. Directory and command strings require correct shell quoting, including embedded single quotes. Timeout values must be validated. Required remote utilities must be checked or their absence reported explicitly.

Use `bash -c` by default, matching current local execution. This intentionally differs from `pi-ssh-remote` v0.1.16, which wraps commands with `bash -lc`. Login behavior should be an explicit option if introduced: startup files may change the environment, emit output, or change directories. The saved working directory must remain meaningful under the selected behavior.

A **remote timeout** attempts to terminate the remote command. A separate **client deadline** bounds waiting when the transport stalls. Closing an SSH channel does not guarantee that all remote descendants have stopped; this design is not process containment.

### Output

Read command output continuously and preserve back-pressure. Retain only the configured bounded amount for the final model-facing result, recording truncation. Continue draining or discarding excess output so SSH flow control cannot stall the command merely because the retention limit was reached.

Live output needs an explicit event/callback/stream extension to the operations interface; the current `Task[CommandOutput]` shape only returns a final result. Exact event shape and stdout/stderr presentation remain to be designed.

## Remote file operations

| Function | Remote implementation |
| --- | --- |
| Read | SFTP for metadata and binary reads, including images where the function supports them; bounded remote commands such as `sed` or `head` for text ranges where useful. |
| Write | SFTP writes; parent-directory creation through supported SFTP operations or a correctly quoted remote command. |
| Edit | Reuse the edit algorithm with remote read/write operations rather than duplicating edit logic. |
| Bash | Fresh SSH exec channel, applying saved directory and timeout, with continuously drained output. |

Remote filesystem operations must preserve the filesystem interface's path validation, root rules, symlink policy, ordering, error meanings, encoding behavior, and relevant limits. SFTP does not automatically supply these guarantees. Any intentional difference requires an explicit contract change.

Prefer temporary-file upload followed by rename where supported to reduce partial-file exposure. Do not claim universal atomicity: rename capabilities and semantics depend on the remote server/filesystem. Detect intervening file changes during edits where possible; shared edit logic alone does not provide concurrency safety.

SFTP channel/client concurrency and reuse are private implementation decisions. Do not assume one SFTP client can be shared concurrently without checking its contract.

## Remote target configuration

A top-level `remotes:` section in `yallmo.yaml` defines named, host-configured targets. The `remote` control functions select targets by those names. The exact entry schema, supported SSH options, and credential-reference format remain to be designed; this document does not establish callable or configuration field contracts beyond the `remotes:` section itself.

Keep three concerns distinct:

- **Configuration:** which named targets are available and how trusted host code resolves their connection settings and credential references. Do not put password or private-key contents in model-visible arguments or context.
- **Selection:** which local or remote workspace a conversation or execution currently uses. Defining a target does not select it or grant permission to use it.
- **Connection lifetime:** when an authenticated transport is opened, reused, reconnected, or closed. A configured target does not require an open connection, and configuration alone does not determine selection persistence.

Selection lifetime, restoration, and whether idle connections should be closed remain open. Named target configuration does not settle those runtime policies.

## Target selection through `remote`

Illustrative control functions:

```text
remote.connect(target = "rpi3", directory = "/srv/project")
remote.status()
remote.disconnect()
```

Prefer trusted, host-configured target names referencing host-held credentials. Do not require the model to supply passwords or private-key contents. Verify host keys using trusted configuration; never install an accept-all verifier.

```text
remote.connect("rpi3", "/srv/project")
                    │
                    ▼
        Selected workspace operations
            ├── Remote filesystem operations
            └── Remote bash operations
                    │
                    ▼
          Shared SSH connection manager
```

Connect and validate the remote working directory before atomically selecting the new bundle. If the requested directory is missing or inaccessible, fail selection and leave the existing workspace unchanged; do not substitute the remote home directory. Reconnection must likewise validate the saved directory before making the workspace ready, and report it as unavailable if validation fails. This intentionally differs from `pi-ssh-remote` v0.1.16, which can fall back to the remote home directory with a warning during connection establishment. Return a clear summary of the target, directory, connection state, and affected functions. Disconnection and any explicit return to local execution must also be visible.

Each invocation captures its selected operations once. In particular, an edit must not read on one host and write on another after a concurrent target switch. The bundle stays fixed, although its connection manager may replace a failed transport for subsequent operations.

A target-switching call and its dependent working calls must be ordered, not run concurrently in the same tool batch. Authorization still applies independently of selection; selecting a target does not grant new permissions.

## Model-visible workspace status

Follow the status-reporting pattern of `pi-ssh-remote` v0.1.16:

- At the start of each agent run, assemble a model-visible prompt snapshot from trusted runtime state. Identify connection availability, effective local/remote routing, the connected target and saved remote cwd when applicable, and which working functions follow that selection. Never expose passwords, private-key contents, or passphrases.
- Tool descriptions explain that the applicable working functions use the selected workspace. The snapshot describes routing; trusted runtime code enforces it independently of what the model remembers.
- During a run, `remote` control results report selection, directory, and connection changes immediately. `remote.status` provides an explicit current-state query.
- Ordinary Bash results contain command output, exit status, timeout/truncation information, or errors. Do not append a standard connection-status summary to every Bash result, and do not require a separate status refresh before every internal model request. The run-start snapshot remains in context; control results communicate changes during the run.
- At the next run start, assemble a fresh snapshot rather than relying solely on an old connection result remaining in conversation history, including after a conversation is resumed. This does not decide whether selection or a live connection is restored automatically.

The precise prompt section names and rendering are implementation details. Server-memory injection is separate from connection-status reporting and is not specified here.

## Runtime ownership and `RunContext`

`model/shared/src/main/scala/fmgp/yallmo/orchestration/RunContext.scala` is currently a fresh per-turn payload snapshot, not an owner of long-lived resources. Use its execution identity to reach runtime-owned workspace state where appropriate. The model-visible snapshot above does not require storing live state in `RunContext`; an immutable target summary may be carried there if needed. Live clients, secrets, and fibers must not be.

The following shows an execution-owned arrangement; whether selection should instead outlive an execution is an open lifetime decision below.

```text
RunContext
    └── executionId
            │
            ▼
    Execution workspace [runtime-only, scoped]
        ├── Selected target: Local | Remote(remoteId)
        ├── Local adapter
        └── Remote adapter
            └── SSH connection manager
                ├── Current authenticated connection
                ├── Health / reconnect state
                └── Scoped reconnect worker
```

The owning ZIO scope manages connections, outstanding channels, and the reconnect worker. Use scoped acquisition and a scoped background fiber (`forkScoped`); closing the owner stops retries and releases resources. Keep SSHJ and its JVM resources out of shared JVM/Scala.js model code.

Target switches must retain resources needed by already-running invocations or explicitly cancel those invocations according to a documented policy. They must not accidentally redirect them.

## Reconnection is not operation replay

```text
Disconnected → Connecting → Ready
                    ↑          │
                    └─ Backoff ←┘

Authentication / host-key failure → Blocked
Owner scope ends                 → Closed
```

The diagram is conceptual. One connection manager coordinates replacement so concurrent callers do not start competing reconnect loops.

This policy intentionally differs from `pi-ssh-remote` v0.1.16. Its `withReconnect` helper can reconnect and retry the supplied operation once after a reconnectable error, including SFTP writes and the complete `remote` exec operation; ordinary Bash uses that helper around opening the exec channel. Yallmo must not automatically replay an operation whose remote outcome may be unknown. The capped exponential backoff and jitter below are also Yallmo policy, not behavior supplied by that version of the extension.

| Situation | Required behavior |
| --- | --- |
| No connection before dispatch | Wait for readiness within a deadline, or fail clearly. |
| Transient connectivity loss | Background reconnect with capped exponential backoff and jitter while the owner remains active. |
| Authentication rejected or host key changed | Block automatic retry and surface the problem. |
| Saved working directory missing or inaccessible after reconnect | Keep the workspace unavailable and report the directory failure; do not switch to home or local execution. |
| Transport lost during command/write/edit | Fail the invocation and report that the remote outcome may be unknown. |
| Owner closed | Stop reconnecting and close resources. |

For example, a deployment may have started before its connection dropped. Reconnecting must not run the deployment again. The same uncertainty applies to interrupted file mutations. Do not apply a blanket ZIO retry policy to side-effecting tool operations.

Never fall back to local execution because the remote is unavailable. Reconnection restores transport for future operations; it does not recreate lost shell state or prove the outcome of an earlier invocation.

## What becomes remote, and what does not

Selection applies to an explicit set of working functions, not to the whole harness:

- Project file functions and Bash use the selected workspace.
- Repository inspection needs the same routing if it is advertised as inspecting the selected project.
- Credentials, conversation storage, and the skill catalog remain host-managed.
- Scalamode remains host-side execution unless separately redesigned. Selecting SSH does not relocate arbitrary JVM code.

Remote working-directory selection is not an OS sandbox, and rooted filesystem rules do not constrain arbitrary Bash commands. Document actual permissions rather than implying containment.

## Open decisions

- **Selection lifetime:** reset at execution end, or persist across executions in a conversation? A scoped runtime owner is required either way.
- **Remote target schema:** exact entries under the agreed top-level `remotes:` section in `yallmo.yaml`, including supported SSH options and host-held credential references.
- **Exact control contract:** function names, disconnect/local-selection semantics, and prompt snapshot rendering. Run-start status snapshots and immediate control-result reporting are agreed; per-Bash status repetition is not required.
- **Live output contract:** event shape, output ordering, and delivery alongside bounded final results.
- **Switch handling:** finish or explicitly cancel in-flight calls, and define ownership when multiple executions share conversation-level selection.
- **Remote compatibility:** supported operating systems, required shell utilities, and handling of login environments.

These questions do not change the agreed seam: reusable working tools depend on workspace-bound operations; the remote adapter owns SSH details behind that interface. This document records the architecture, not a step-by-step implementation plan.

</details>
