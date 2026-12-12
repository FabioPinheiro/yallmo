# Context optimization heuristics

**Design intent — not implemented.** The calculations below are proposals for discussion, not runtime behavior or agreed thresholds.

## Goal: reduce the cost of completing a task without losing useful context

Compare with keeping the context unchanged: how many tokens enter the context, how large does it get, and what is the total cost to complete equivalent work? A smaller prompt can cost more if it breaks prompt-cache reuse or forces the model to recover missing information.

- **Limit growth.** Avoid adding information before it is useful. Progressive disclosure, just-in-time injection and isolated tasks with selective return can keep unnecessary detail out of subsequent calls.
- **Compact existing context.** Reduce what subsequent calls carry forward. Compact replaces older history with a summary; pruning can omit obsolete attempts or tool traces. Count the cost of generating a summary and the risk of losing information needed later. Here the main question is: **change the context now, keep it, or wait until the cache would miss anyway?**

The two approaches may have examples described in [Context Flow Patterns](context-flow-patterns.md).

## Challenges

There are several challenges in figuring out the parameters of the heuristics:

- **Know the current cost model:**
  Combine provider-specific pricing mechanics with current model rates for input, output, cache reads and write durations. Confirm whether write charges replace or supplement input billing, retention/refresh rules, currency, units, source and effective date. Normalize rates before calculating; retention does not guarantee a hit.

- **Calculate or estimate tokens per model:**
  Tokenization differs across models, and some tokenizers are unavailable. Distinguish estimates from provider-reported counts and account for message formatting, tools and non-text input—not just characters.

- **Predict cache misses:**
  Estimate whether unchanged context would hit and how much reuse an edit would invalidate. Consider shared prefixes, session/fork, cache age, routing and retention; misses can be partial. Charge only for reuse lost because of the change.

- **Estimate the number of benefiting calls:**
  Predict how many model calls will reuse the reduced context before the task ends or the context changes again. Distinguish calls expected within an active agentic loop from calls dependent on future user turns. User continuation, idle gaps, task changes and early loop completion make this uncertain; a configured loop limit is an upper bound, not an expected call count.

- **Look ahead at context growth — deferred:**
  Estimate how much context will accumulate before reconsidering a removal.
  Tokens appended after the proposed edit point may become cached, increasing the retained region that a later edit would invalidate.
  Compare removing now with waiting and removing later, not only with keeping the context unchanged. This lookahead is not included in the current heuristic.

- **Account for extended-retention caching — deferred::**
  Selecting retention durations and accounting for their write costs is a separate challenge.

  The illustrative 30m and 12h write options below are outside the current heuristics until we start using the **Cached specialist** pattern in [Context Flow Patterns](context-flow-patterns.md).

- ??? more

## Heuristics & calculations

| Symbol | Meaning |
| --- | --- |
| `D` | Estimated tokens removed, net of replacement text. |
| `R` | Estimated retained tokens in the region whose cache reuse the change would invalidate if it were cached. Exclude any earlier prefix that remains reusable. |
| `N` | Expected number of model calls benefiting from the reduction before the task ends or the context changes again, including the next call; at least one. |
| `U` | Uncached input price per token. |
| `C` | Cached input price per token, in the same currency as `U`. |
| `p` | Probability that the affected region would already miss the cache on the next call **without changing the context**, from `0` (certain hit) to `1` (certain miss). |

Token counts and probabilities are estimates. Normalize prices to per-token units, and count model calls rather than user turns. Assume `D > 0`, `R ≥ 0` and `U ≥ C ≥ 0`.

### Economic guard

**Change the context when expected savings cover the additional cache-loss penalty:**

```text
D × (N × C + p × (U − C)) ≥ (1 − p) × R × (U − C)
```

The left side is the expected savings from removing tokens; the right side is the expected penalty on retained tokens that lose cache reuse.

```text
Savings on the next call = D × ((1 − p) × C + p × U)
Savings on later calls   = (N − 1) × D × C
Cache-loss penalty       = (1 − p) × R × (U − C)
```

The miss probability affects **both sides**: a change cannot lose reuse that was already unavailable, and removing tokens that would have been uncached saves their uncached price on the next call.

- **Certain hit (`p = 0`):** the guard becomes `D × C × N ≥ R × (U − C)`.
- **Certain miss (`p = 1`):** there is no additional cache-loss penalty. Removing tokens saves uncached input on the next call and cached input on later calls.

### Assumptions and scope

This guard models removal from one affected region: the changed region is uncached on the next call, and both candidates are cached on later calls. The unchanged region is treated as either a hit or a miss on the next call. Partial hits need a more detailed estimate of the affected regions; `p` is not the fraction of tokens that miss.

**Current scope:** ordinary cache reuse without separate cache-write charges. Extended-retention selection and write-cost calculations remain deferred. Lookahead over context growth and future removal decisions is also deferred; the current guard compares removing now with keeping those tokens over the chosen call horizon.

The guard compares input costs only. For each candidate, including keeping the context unchanged, compare the cost of completing equivalent work. Add any differing costs for output, System-1 decisions, summarization, introducing replacement text, reloading or recovery. A removal must cover those additional costs as well; the guard alone is not a complete compaction cost model.

### Estimate tokens consistently

**Proposed approach:** use a consistent local tokenizer to estimate candidate changes, prefer provider-specific counting when available, and treat estimates as uncertain. An exact tokenizer match is useful but is not required for every decision.

*We can gather statistics over the uncertain and estimates error (figure out the **error margin**)*

*For OpenAI o200k_base is a good tokenizer for estimation*

### Estimate the benefiting call horizon

Condition `N` on the current [Context Flow Pattern](context-flow-patterns.md) and task stage. An agentic loop is a form of multi-turn conversation, not a mutually exclusive alternative: distinguish continuations within the current user turn from later turns requiring another user message.

At the start of a loop, estimate remaining model calls from likely work and comparable executions; near completion, revise downward. Do not equate tool calls with model calls: several tools can run before one continuation. In user-driven exchanges, do not assume the user will continue or return while the cache is warm. Idle gaps also affect cache-miss estimates, beyond the current guard's assumption of cached later calls.

### Handle uncertainty conservatively

For optional cache-breaking changes near break-even, compare a **lower estimate of savings** with an **upper estimate of cache-loss penalty**. Use a conservative estimate of remaining calls; defer the change if the benefit depends on a narrow margin. Context-window pressure or task correctness may still require a change regardless of financial payback.

The expected number of remaining calls, `N`, remains a separate uncertainty. Even exact token counts cannot make a change profitable if the task ends before its predicted payback.

## Examples & use cases

### Context changes

These are proposed applications of the guard, drawing on [Context Flow Patterns](context-flow-patterns.md):

| Use case | Context change |
| --- | --- |
| Dynamic skills | Adjust the skill index as tasks change; complementary skills may be useful together. Removing an index entry does not remove instructions already loaded. |
| Deduplicate reads | Keep the most recent equivalent skill or file content; remove older duplicates. The same name or path does not guarantee equivalent versions, sections or ranges. |
| Failed-attempt pruning | Remove obsolete attempts and low-value steps, retaining needed error feedback and useful findings. |
| Tool-trace pruning | Replace a tool call and result with the useful returned content as standalone context, omitting the execution trace. |
| Compact | Replace older history with a summary, retaining recent messages. Count net removal and summary-generation costs. |

These changes affect subsequent model inputs, not stored execution history. Preserve needed provenance and valid tool-call/result structure. For every removal, estimate `D` net of replacement text and `R` from the earliest edit; removing old material can invalidate a large cached suffix. Retaining useful information takes priority over token savings.

### Model-price example

**User-supplied illustrative rates, not verified provider pricing.** Assume USD per million tokens; confirm actual units, effective date and billing mechanics before use.

| Model | Input | Output | Cached input | 30m write | 12h write |
| --- | ---: | ---: | ---: | ---: | ---: |
| `gpt-6.3-astra` | $8.00 | $40.00 | $0.40 | $10.00 | $20.00 |

The write options are deferred and not covered by the current guard.

### Cache state and call horizon

- **Recent continuation:** likely cache reuse can make an early edit expensive.
- **Fork or old session:** shared prefixes, cache age and routing determine reuse—not session identity. If the context would miss anyway, an edit causes no additional cache-loss penalty.
- **User exchange:** further calls depend on whether and when the user replies; a long session does not justify a large `N`.
- **Agentic loop:** an active task may support more calls without user input. Revise `N` downward near completion; interruptions and early success remain possible.

### Removal with a warm or cold cache

At separate illustrative rates of $2.00/M uncached and $0.50/M cached, remove 200 tokens from a 10,000-token affected block. Assume no separate write charge and cached later calls.

| Next-call cache state without removal | Keep: next-call cost | Remove: next-call cost | Break-even, including next call |
| --- | ---: | ---: | ---: |
| Certain hit | $0.0050 | $0.0196 | 147 calls |
| Certain miss | $0.0200 | $0.0196 | 1 call |

A warm-cache edit costs $0.0146 extra initially; each later call saves $0.0001. A cold-cache edit saves $0.0004 immediately.

### Net removal and estimation error

- **Compaction:** replacing 2,000 tokens with a 300-token summary removes 1,700 tokens. Generating and introducing the summary also costs money.
- **Token estimates:** a shared 15% overestimate of `D` and `R` cancels out in the guard, with other estimates fixed. Uneven error across prose, code and JSON does not necessarily cancel.

### Lookahead — deferred

Removing now can be cheaper than performing the same removal later, without being cheaper than keeping the tokens indefinitely.

Using the rates above, assume a 200-token removal and 20,000 tokens of additional cached growth after the edit point over 10 calls. Both decision points are certain cache hits.

| Removal point | Retained cached tokens invalidated | Cache-loss penalty |
| --- | ---: | ---: |
| Now | 9,800 | $0.0147 |
| After growth | 29,800 | $0.0447 |

Waiting adds $0.0300 to the later penalty and $0.0010 for carrying the removable tokens: **$0.0310 more** than removing now. Shared costs of introducing new context cancel out. Only growth that becomes reusable and lies in the invalidated region increases the penalty.

If the cache expires before the later edit, waiting may instead be preferable. A future extension should compare **remove now**, **keep**, and **wait then reconsider**, accounting for growth, future miss probability and context-window pressure.
