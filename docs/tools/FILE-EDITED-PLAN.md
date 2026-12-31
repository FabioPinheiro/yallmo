# FileEdited: short confirmations and a readable transcript diff

**Scope:** successful built-in `edit` calls. Keep the requested replacements in the original call, record where they matched, and let the Web Harness render the diff. Do not change `write`.

## Result format

```scala
final case class AppliedEdit(startLine: Int, startColumn: Int)

final case class FileEdited(
    callId: FunctionCallId,
    path: String,
    edits: Vector[AppliedEdit],
    workspace: WorkspaceContext
) extends FunctionCallOutput {
  def name: FunctionKey = FilesystemWriteToolDefinition.Edit
  def output: String = FileEdited.summary(edits.size)
}
```

```text
ToolCall(edit)                 ToolOutput(FileEdited)
  path, oldText, newText         callId, path, workspace, positions
           │                               ├── model: Applied 2 edits.
           └────────── matching call ──────┘
                            ↓
                 Web Harness: before/after diff
```

- `edits(i)` identifies the start of **argument `i` in the original file**. Lines and UTF-16 columns are one-based, excluding an initial BOM. For `a\r\nb`, requests for `b` then `a` return `(2, 1)` then `(1, 1)`, even if the first replacement changes line counts.
- Derive `Applied 1 edit.` or `Applied N edits.` from the vector size. Store the requested path, not a resolved host path. No `diffPreview`, duplicate text, `displayOutput`, extra count fields or backend truncation.
- This is a display diff of the requested replacements at the matched positions, not a byte-exact patch. The filesystem may adapt newline conventions.

## Implementation

1. **Model and compatibility.** Add the success type and codec to `FunctionCall.scala`. Validate the path, 1–128 positions (reuse `MaxEdits`) and positive coordinates. For `name == edit`, try `FileEdited` first, then `FunctionGenericOutput` if the typed fields are absent or cannot be parsed. Preserve valid generic text, including historical hunks and errors. If neither format decodes, return an error. Leave other discriminators and stored history alone.
2. **Execution.** Add `ExternalFunctionResult.FileEdited(path, edits)` with the same summary helper. Use the existing `FunctionContract[A, B]` result mapping and generalize `WorkspaceFileTool` and `withFile` to return `B`. Keep `read`, `ls` and `write` on `String`.
3. **Positions and publication.** Carry argument indexes through `EditTool`'s sorted region walk. Compute locations against the original before writing; return them in argument order only after `replace` succeeds. Preserve exact matching, newline/BOM handling, limits, overlap rejection and the shared mutation lock. `AgentRunner` attaches the edit call's ID and workspace. Failures stay generic. Do not accept another tool's result as a successful edit.
4. **Transcript.** Expose optional, bounded position metadata in live and saved message projections, including event size accounting. Resolve the matching `edit` call by ID in the result's ancestry, not by adjacency or global ID lookup. Pair replacements with positions **before** sorting for display. Show the summary and removed/added text; keep any shortening expandable and UI-only. If the call is unavailable or mismatched, show the summary. Render historical generic text unchanged. No new diff endpoint or filesystem reads.

## Acceptance checks

- Round-trip typed results on JVM and JS. Exercise old generic successes, errors, invalid typed fields with valid generic fallback, and payloads valid as neither.
- Check out-of-order and same-line replacements, multiline changes, deletion, Unicode, BOM, LF/CRLF, more than eight edits, long text and failed writes. Verify final file bytes and positions.
- Check runner, history and provider requests. Only the tool-result text is shortened; the original call still contains the path and replacements. Check both singular and plural summaries.
- Verify live and reopened transcripts, branch-safe pairing, missing/mismatched calls, expandable long diffs and event bounds. Run focused suites, format only changed Scala files and check whitespace.
