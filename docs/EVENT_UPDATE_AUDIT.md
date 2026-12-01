# Event/update audit

## Scope

Review of the inventory/delta implementation, with a targeted producer/storage reduction of no-op publications.
The two intended subscriptions and the wire contract are unchanged. No real provider, user conversation or
production connection is accessed by these tests.

## Browser subscription ownership

A real Chromium test of the SPA with a synthetic RPC peer observed:

| View/state | Steady-state event subscriptions |
| --- | --- |
| Visible Chat | One `inventory`, one `session` for the selected/prospective conversation |
| Visible live Graph | One explicit `all`; Chat's two subscriptions are cancelled |
| Other views | None |
| Reconnected Chat | One new inventory/session pair; old socket subscriptions are gone |

The test repeats Chat → Graph → Chat three times, selects the already-mounted Chat route, leaves for All messages,
returns, and closes/reconnects the socket. Subscriptions do not accumulate. It also verifies that those read-only
transitions send neither `turn.submit` nor `sessions.list`.

This is evidence about the tested current build, not a capture of the user's deployed browser. There can be a short
handoff while cancellation waits for an outstanding bootstrap result. Persistent extra subscriptions need an actual
request/response/lifecycle capture.

Implementation: `ChatModel` owns an inventory and a selected-session feed, `ChatView` enters/leaves that ownership,
and `ConversationGraphView` owns its separate global feed only while mounted. Feed cancellation removes the browser
listener immediately and unsubscribes its server ID when known. Reconnect retires the old connection generation.

## Producer amplification reproduced with only the intended feeds

The deterministic core audit creates an existing session containing a human and an assistant, submits one prompt,
appends one assistant message, and lets the managed writer finish. It then uses a later participant mutation as a
FIFO barrier on each subscription, excluding that marker's notifications. There are no tools, retries or sleeps.
Execution runs exactly once.

Measured before the reduction: **26 `events.update`-equivalent deliveries: 18 selected-session events + 8 inventory
events**. Measured after: **8 deliveries: 6 selected-session events + 2 inventory events** (18 fewer, about 69%).
A new conversation additionally has its session-creation events. Tools/reasoning add checkpoints and further updates.

Baseline operation breakdown (before reduction):

| Source | Operations | Session notifications | Inventory notifications | Total |
| --- | ---: | ---: | ---: | ---: |
| Already-present participant registrations | 5 | 10 | 5 | 15 |
| Persist user prompt and advance head | 1 | 2 | 1 | 3 |
| Persist assistant immutable object | 1 | 2 | 0 | 2 |
| Publish assistant as canonical head | 1 | 2 | 1 | 3 |
| Final checkpoint republishes unchanged head | 1 | 2 | 1 | 3 |
| **Total** | **9** | **18** | **8** | **26** |

Of the baseline's eight canonical session confirmations, **six report unchanged state** (ignoring the newly assigned
event revision). There were also seven empty pending observations. These were storage-operation publications, not
extra provider calls or proof of duplicate browser subscriptions.

After reduction:

| Source | Operations published | Session notifications | Inventory notifications | Total |
| --- | ---: | ---: | ---: | ---: |
| Already-present participant registrations | 0 | 0 | 0 | 0 |
| Persist user prompt and advance head | 1 | 2 | 1 | 3 |
| Persist assistant immutable object | 1 | 2 | 0 | 2 |
| Publish assistant as canonical head | 1 | 2 | 1 | 3 |
| Acknowledged final checkpoint | 0 | 0 | 0 | 0 |
| **Total** | **3** | **6** | **2** | **8** |

There are now two canonical confirmations, neither unchanged, and one empty pending observation (the real head CAS).
If the assistant is not initially enrolled, its real enrollment adds two session notifications and one inventory
notification: **11 total (8 session + 3 inventory)**. The later FIFO marker is also a real new enrollment and is
excluded from both measurements, not suppressed.

A separate real-WebSocket regression runs the configured server/agent runner against a synthetic provider, keeps the
inventory and selected-session subscriptions on one authenticated socket, and submits two consecutive turns to an
existing conversation. Each turn produces exactly **6 session + 2 inventory = 8** notifications as history grows.
It checks that only the latest prompt/reply IDs are transmitted and that the provider executes exactly once per turn.
The same real-mutation FIFO barrier is used; there is no timing-based notification drain.

### Baseline causes

- `OrchestratorLive.submit` calls `addSessionAgent` for the prompt author even when already enrolled.
- Every managed checkpoint loops through **all distinct authors in the active history**, calling `addSessionAgent`
  again, then calls `compareAndSetSessionHead`.
- The finalizer enqueues another checkpoint even after the last append's checkpoint succeeded.
- Previously, `StorageEvents` published pending/terminal observations even for an already-enrolled participant,
  and the managed writer published the final head again after acknowledgement.
- `OrchestrationEvents` assigns a fresh canonical revision, then fans each session confirmation out to both the
  selected-session and metadata-only inventory subscriptions.

Without the reduction, update volume scaled with the number of checkpoints and historical authors, not just newly
generated messages.

## Three different kinds of apparent duplication

1. **Cross-subscription metadata:** the same canonical operation reaches inventory and session scopes, with different
   subscription IDs/nonces. Inventory contains no message bodies. This supports sidebar updates for other conversations.
2. **Persistence versus membership:** a message can appear pending, confirmed stored, then included with a canonical
   head change. Object persistence is not proof of transcript membership. The head publication may need to supply that
   object to a subscriber that joined after its independent write but before publication.
3. **No-op publications:** previously, repeated participant registrations and the unchanged final checkpoint produced
   new operation IDs/revisions even though displayed state was unchanged. This is the baseline's unnecessary
   amplification removed by this change.

Compare `(subscriptionId, nonce, sequence, change.kind, operationId)` before calling frames duplicate deliveries.
Matching message content or message ID alone is insufficient. Real A → B → A transitions and failed-acknowledgement
recovery must not be discarded by naïve content/head deduplication.

## Implemented reduction and safety boundaries

- `StorageEvents.addSessionAgent` checks enrollment under the existing mutation gate. Already-enrolled calls still
  reach the backend (preserving its results and typed errors), but create no observation, operation ID or revision.
  Real enrollment keeps the existing pending/terminal and canonical metadata publications. Orchestrator author
  validation still runs before this storage seam, including for an already-enrolled but unknown identity.
- The managed writer records acknowledgement only when its CAS succeeds. Only the final checkpoint can skip a
  publication, and only when its exact active snapshot matches the last acknowledged publication. Ordinary queued
  publications and direct storage CAS calls are not deduplicated; real A → B → A transitions and conflicts remain.
- A recovered storage read is **not** an acknowledgement. Failed/unacknowledged CAS attempts retain their finalization
  retry, whether the write failed before persistence, the acknowledgement was lost after persistence, or recovery
  reads failed. Object persistence is always drained/retried before deciding whether final publication is needed.
  Independently stored side branches remain immutable objects; skipping final publication cannot make them canonical.
- No subscription is removed, no debounce/sleep/drop is introduced, and no subscription-lifetime seen-message cache
  is added. Real-operation pending/confirmed/uncertain transitions, ancestry deltas, late bootstrap and contiguous
  per-subscription sequences keep their existing behavior.

Deterministic regressions assert exact plain-turn and new-assistant-enrollment counts, unchanged participant results
and backend errors, missing-session and author-validation errors, and final-checkpoint-only recovery on both memory
and filesystem storage. Recovery variants cover failed object persistence, pre-CAS failure, lost CAS acknowledgement,
and lost acknowledgement plus failed recovery reads. Existing managed/rebase/append/branch tests cover conflicts,
stale side-branch retention and immutable persistence; event tests cover late bootstrap, scoped deltas and A → B → A.

Separately consider whether empty pending metadata observations need to be sent. Avoid blind batching/dropping or
removing the inventory feed just to hide the traffic.

## Live diagnostics and reproduction

At DEBUG level the server now emits `Event subscription registered` and `Event subscription stopped` with the
connection ID, subscription ID, nonce and active count; registration includes scope. No message bodies are logged.
For a steady Chat connection the registered count should settle at two, not keep increasing on every send.

Tests:

- `OrchestrationEventsSuite`: `audit one plain managed turn...` reports producer counts and asserts exact counts for
  both already-enrolled and newly-enrolled assistants, using a real later participant mutation as a FIFO marker.
- `ManagedHistorySubmitSuite`: `final checkpoint retries...` proves finalization still retries earlier failures without
  needing another generated message (four fault modes on each backend).
- `ServerSubmissionSuite`: `real WebSocket plain turns retain the eight-notification budget...` verifies two turns,
  exact on-wire per-subscription counts, contiguous sequences, compact deltas and one provider execution per turn.
- `subscription-lifecycle.spec.js`: checks the actual SPA's subscription ownership through navigation/reconnect.
- `OrchestratorServerLoggingSuite`: validates scope/nonce/connection correlation and counts 1 → 2 → 1 → 0.

```sh
sbt 'core/testOnly fmgp.yallmo.orchestration.OrchestrationEventsSuite -- --tests *audit*'
npm --prefix web-harness/vite run test:recovery -- --grep 'intended subscriptions'
```

The browser test uses the recovery configuration's optional `YALLMO_TEST_CHROMIUM_EXECUTABLE` override when the pinned
Playwright browser is not installed. Protocol semantics remain in [server/PROTOCOL.md](../server/PROTOCOL.md).
