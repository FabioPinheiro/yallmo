# Git Category-Based Change Review Plan

Status: Proposed design; implementation has not started.

## Goal

Build a continuous review workflow for uncommitted Git changes, organized by meaningful categories rather than primarily by file.

A review group may span many files, and a single file may contain changes belonging to several groups. Users should be able to approve repeated changes together and focus their attention according to intent, code ownership, and personal priorities.

The system must control patches programmatically. Interactive Git staging is not the integration mechanism.

## Scope

The initial workflow is:

1. Capture changes.
2. Reconcile them with previous captures.
3. Classify them using multiple methods.
4. Group and prioritize them for review.
5. Record approval of exact change revisions.
6. Stage approved changes while continuing to track them.

Repeat the workflow as editing continues, without requiring a commit between captures.

Deferred:

- Splitting selections into multiple commits.
- Detailed user-specific ranking policies.
- Standing policies that automatically approve future changes.
- Arbitrary semantic splitting of intertwined edits.

## Working concepts

These are proposed terms, not finalized project-wide terminology.

- **Capture:** An observation of HEAD, the index, and relevant working-file contents, including relevant untracked files.
- **Change:** A tracked edit whose identity can persist across captures.
- **Change revision:** The exact before/after content of a change at an observation.
- **Patch:** Instructions generated to apply selected changes against a particular Git state. A patch is not a durable change identity.
- **Classification:** A category assignment or other classification evidence, with its source and relevant confidence or explanation.
- **Review group:** A view over change revisions that the user can inspect or approve together.
- **Approval:** A user decision accepting specific change revisions.
- **Staging:** Materializing a selected set of approved revisions in Git's index.

Review groups and future commit groups are separate concepts.

## Stage 1: Capture changes

Record enough repository state to distinguish:

- Committed content at HEAD.
- Content already staged in the index.
- Current working-file content.
- Relevant untracked files.
- Capture identity and observation time.

Do not use only the ordinary unstaged diff: changes must remain tracked after staging. Do not treat staged and unstaged diffs as an independent union; they can overlap or cancel each other.

Start with addressable textual edits, allowing one tracked change to appear within a file that contains other changes. Git's initial hunk boundaries are a starting point, not a permanent semantic partition.

Identify unsupported or coarsely handled cases explicitly, including binary files, renames, file modes, symlinks, submodules, and unresolved merge conflicts.

Capture consistency must be checked: if relevant files, HEAD, or the index change during observation, retry or mark the capture invalid rather than presenting it as a coherent snapshot.

## Stage 2: Reconcile repeated captures

Compare each capture with the previously tracked state.

| Observation | Expected behavior |
| --- | --- |
| Unchanged edit | Preserve identity, classification, and approval. |
| Edit shifted by unrelated surrounding changes | Preserve identity and approval only when exact correspondence is reliably established. |
| Edit content changed | Record a new revision; require review of the revised content. |
| New edit | Add it for classification. |
| Edit removed or reverted | Retain history; remove it from active review. |
| Edit split or merged | Record the relationship; do not silently transfer approval when correspondence is ambiguous. |
| Index changed externally | Reconcile staging status without assuming the tool owns the whole index. |

Similarity may suggest correspondence, but it must not authorize carrying approval onto different content.

### Time tracking

Git does not provide per-edit timestamps for uncommitted changes. Initially record:

- First observation time.
- Last observed content-change time.
- Capture in which a revision first appeared.

These describe observations, not exact edit times or authorship. Changes made and reverted between captures are not recoverable from snapshots alone. Exact timing or agent attribution requires separate operation-level instrumentation.

## Stage 3: Classify changes

Support multiple classification methods:

1. **LLM:** Infer intent, propose categories, and explain assignments.
2. **System One:** Classify against established categories; confirm the intended mechanism before implementation.
3. **Change similarity:** Detect repeated or structurally similar transformations across files.
4. **Observation time:** Associate revisions with temporal batches across captures.

Retain classification provenance. Confidence values from different methods must not be assumed directly comparable.

Avoid forcing all concerns into a single exclusive category. Possible dimensions include:

- Intent: bug fix, refactoring, observability.
- Code role: production code, tests, documentation.
- Ownership: user-owned or agent-delegated.
- Pattern: repeated migration or mechanical transformation.
- Temporal batch: changes first observed during a particular period.

Classify new and revised changes incrementally. Reclassification may also be necessary when categories, classifier versions, or relevant context change. Reclassification alone must not rewrite the content covered by an approval.

## Stage 4: Group and prioritize review

Construct views over tracked changes rather than duplicating them.

Requirements:

- Groups can span files.
- A file can appear in several groups.
- A change can be discoverable through several views with one underlying approval state.
- Users can correct category assignments.
- Users can approve repeated changes together.
- File paths and exact changed content remain inspectable.
- Dependencies and inseparable edits are visible.

Preserve information needed for future user-specific ordering, but defer the ranking policy. Code ownership, risk, similarity, and tests are potential inputs, not settled priorities.

## Stage 5: Record approval

Approval applies to exact change revisions and the membership shown when a batch is approved.

Approving a category does not approve future changes added to that category. If standing approval policies are introduced later, they must be explicit and separate.

Keep approval distinct from staging and discarding:

- Approval records acceptance of content.
- Staging selects content for the next commit.
- Discarding removes content and requires a separate destructive action.

A revised change requires renewed approval. Harmless relocation may preserve approval only after reliable correspondence checking.

## Stage 6: Stage approved changes

For an approved selection:

1. Verify the selected revisions against the current repository state.
2. Resolve overlaps and dependencies.
3. Generate patches deterministically against the appropriate index state.
4. Validate the resulting staged snapshot.
5. Apply the selection without changing working files or overwriting unrelated staged work.
6. Reconcile and record which approved revisions are represented in the index.

Git mechanisms to evaluate:

- `git apply --cached --check` for patch applicability checking.
- `git apply --cached` for index-only patch application.
- `GIT_INDEX_FILE` for constructing and validating a selection in an isolated index.

The exact mechanism for safely updating the real index is an implementation decision. Separate check/apply commands are not an atomic transaction; concurrent index changes must be detected and handled.

Never rely on an LLM to regenerate the patch being approved or staged. Classification can be probabilistic; patch construction and content verification must be deterministic.

Staging must not erase tracking. An approved revision can remain staged while a newer working-file revision needs review. If the index changes externally, report or reconcile divergence rather than silently overwriting it.

Testing must target the selected staged snapshot, not merely the complete working directory, which may contain supporting edits excluded from the selection.

## Safety invariants

1. No content is staged by this workflow unless covered by the user's approval.
2. New category members do not inherit previous batch approval.
3. Approval does not transfer to different content through fuzzy matching.
4. Unrelated staged work is preserved.
5. Staging does not modify working files.
6. Tracked changes do not disappear solely because they were staged.
7. Ambiguous correspondence, overlap, dependency, or concurrent modification is surfaced rather than guessed away.
8. Approval, staging, and discarding remain separate actions.

## Implementation milestones

### Milestone 1: Capture and reconciliation

Build the repository observation and tracking foundation before classifiers or review UI.

Verify:

- Multiple edits within a file and across files.
- New edits arriving before any commit.
- Harmless line shifts.
- Changed, reverted, split, and merged edits.
- Staged changes remaining tracked.
- External staging and index divergence.
- Relevant untracked files.
- Concurrent changes during capture.

### Milestone 2: Deterministic selection and staging

Build selected snapshots and patches, preserve existing staged work, and reject unsafe or stale selections. Test against real temporary Git repositories.

### Milestone 3: Classification

Add a shared classification result format and integrate methods incrementally. Evaluate classification quality separately from patch correctness.

### Milestone 4: Review groups and approval

Support cross-file grouping, category corrections, exact-revision approval, and batch approval with fixed membership. User-specific prioritization can follow.

### Later: Commit planning

Explore splitting approved selections into independently valid commits without equating review categories with commit boundaries.

## Open decisions

- What exactly does System One refer to in this workflow?
- What is the smallest supported reviewable edit in the first implementation?
- How is durable change identity established and ambiguous correspondence presented?
- Which non-text Git changes are supported initially?
- How are dependencies detected and communicated?
- Where are review history, classifications, and approvals persisted?
- What happens when HEAD changes, the user commits externally, or branches are switched?
- What isolation and concurrency strategy protects the real index?
- What operation-level instrumentation, if any, is needed for timing and agent attribution?

## References

- Git partial staging and patch editing: https://git-scm.com/docs/git-add
- Applying patches to the index: https://git-scm.com/docs/git-apply
- Alternate index files (`GIT_INDEX_FILE`): https://git-scm.com/docs/git
