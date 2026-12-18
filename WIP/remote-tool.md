# Goal: use the same project tools on local and SSH workspaces

**Next: V2 — filesystem operations.** Start by comparing the existing read/list tools and rooted filesystem APIs with Pi's `read`, `write`, `edit` and `pi-ssh-remote` implementations. Decide what can be reused before adding any interface. V2 is proposed, not implemented.

| Phase | Result | Status |
| --- | --- | --- |
| V1 | Ordinary Bash over SSHJ, named targets, remote controls and idle reconnection | Implemented |
| V1.1 | Shared `WorkspaceContext` and `WorkspaceFunction`; local read/list roots preserved, SSH file access blocked | Implemented |
| V1.2 | Selection from accepted message ancestry; recorded call destinations; machine-scoped SSH reuse | Implemented |
| V2 | Decide local cwd/path navigation; add local and SSH reads, listings, writes and edits | Next |
| V3 | Route repository inspection to the recorded workspace | Later |
| V4 | Live command output alongside bounded final results | Future |

See [V2 design questions](remote-tool-architecture.md), [implemented workspace behavior](../yallmo-storage/skills/yallmo-guide/workspaces.md) and [resource lifetimes](../yallmo-storage/skills/yallmo-guide/lifetimes.md). The [naming note](my-notes-about-workspace.md) remains open; V2 does not require renaming the controls.

V1 `readFile`/`listFiles` remain bound to the originally configured local filesystem root, even for explicit `Local(cwd)`. Absolute paths and `..` remain forbidden; SSH file access fails closed. Filesystem relocation and unrestricted project navigation are deferred to V2. Bash/Git cwd routing and persisted workspace history are unchanged.

## V2.1 — Read and list over SFTP

**Goal:** `readFile` and `listFiles` work on the machine and directory recorded in `FunctionCall.workspace`, using the existing tool names and permissions.

- Compare local and remote path handling, including absolute paths, `..`, symlinks, missing components and independently restricted roots. Keep `FsRead`'s rooted contract intact.
- Reuse the application SSH cache. Scope SFTP channels to operations, not conversations. Keep SSHJ in core JVM.
- Propose bounded UTF-8 reads with 1-based line `offset` and `limit`. Decide defaults, truncation reporting and compatibility with existing callers before changing the schema. Preserve sorted listings and meaningful errors.

**Acceptance:** Run the same fixtures locally and in disposable Docker/OpenSSH. Verify relative and absolute reads, upward navigation, private-root denial, ordering, invalid UTF-8, range boundaries, large files and early stream closure. A missing target or failed SFTP operation must never read a local file. Verify the destination after restart and on a branch.

## V2.2 — Write and edit on both machines

**Goal:** expose `writeFile` and `editFile` without granting existing read-only agents write access.

- Agree on write authorization, create/replace behavior, missing parents and size limits. Use the smallest existing operations that satisfy those requirements.
- Share one exact-match edit algorithm. Validate every replacement against the original text; reject missing, ambiguous or overlapping matches before writing.
- Keep the entire edit on one recorded workspace. Check for intervening changes where possible. Prefer temporary upload and rename where supported; document actual guarantees and cleanup behavior.

**Acceptance:** Verify identical local/SSH results for authorized writes and multi-edits. Cover denied writes, conflicts, failed validation, cancellation, connection loss and cleanup. After dispatch, never replay a mutation or claim success when its outcome is unknown.

## Review and validation

For each section, review implementation and independent review summaries against the actual changes. Resolve findings, update this plan and the guide, then adapt the next section. Use focused JVM and Scala.js checks plus `bash server/src/test/resources/remote-workspace-smoke.sh` with disposable credentials. No real SSH targets. Keep Git inspection blocked remotely until V3; skills, storage and Scalamode remain host-side.

## Completed work — evidence

- V1: tests covered cancellation isolation, host-key and authentication rejection, output limits, timeouts, lazy reconnection and no replay. Pi 0.1.16 uses keepalives and reconnect-on-close; Yallmo deliberately expires idle transports and reconnects only on demand.
- V1.2: final focused runs passed 27 model, 214 core, 55 protocol, 95 server and 17 REPL tests. Six server cases were skipped without provisioning; the separate Docker smoke run passed all 13 cases. It covered shutdown/reopen, branch and head changes, rebase and missing targets. The full model suite separately reported an unrelated `SkillSearchSuite` failure. These are historical results, not V2 validation.
