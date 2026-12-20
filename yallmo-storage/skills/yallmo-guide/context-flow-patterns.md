# Context Flow Patterns

(Not a standardized term!)

AI context-flow patterns are reusable ways to decide what information reaches an AI, when it reaches it, and how it changes as work progresses.

## List of Context flow patterns
- [x] Single turn
- [x] Multi-turn conversation
  - [x] Agentic loop
- [x] Fork
  - [x] By the way (Claude Code `/btw`)
  - [ ] Edit and resubmit
- [x] Regenerate
- [ ] Steer message vs Follow-up queue
  - [ ] Steer message
    - REVIEW [OpenAI Mid-turn steering](https://developers.openai.com/api/docs/guides/steering) - Mid-turn steering lets users add requirements or change direction without waiting for a response to finish.
  - [ ] Follow-up message queue
- [ ] Context injection
  - (Skill injection when JIT conditions are met)
  - (Documents/documentation injection when JIT conditions are met)
  - (AST Symbols injection when JIT conditions are met)
- [ ] Progressive disclosure
- [ ] Parallel tool calls
- [ ] Compact
- [x] Tree navigation (Pi `/tree`)
  - [ ] Rewind (Claude Code `/rewind`)
- [ ] Subagent delegation
  - [ ] Fan-out / Fan-in
- [ ] Isolated task with selective return
- [ ] Context reset
- [ ] Handoff
- Experimental ideas
  - [ ] Failed-attempt pruning
  - [ ] Tool-trace pruning
  - [x] Context retrieval
  - [ ] Cached specialist
  - [ ] Swarm
    - Need unbound parallelism work
    - Need Machine capable of running
    - Need Commication tools 
- REVIEW OpenAI flow
  - [ ] [Persistent Reasoning](https://developers.openai.com/api/docs/guides/persistent-reasoning) what is?
  - [ ] [Background mode](https://developers.openai.com/api/docs/guides/background) - 

# Glossary:
- **Input / Prompt** - Everything supplied to the model for one call.
- **Output / Completion** - What the model generates, including a response or a request to call a tool.
- **Conversation history / History** - Earlier history plus the previous user message and model output, including any tool calls and tool results, as included in the current context.
- **Continuation** - Another model call using the existing conversation history plus new information, allowing the model to decide what to do next.
- **User turn** - A user message and the execution that follows it, until a final response returns control to the user or execution is interrupted.
- **Session** - A named, movable reference to a conversation's current head message, whose ancestry defines its history and from which the conversation continues.

## Single turn

A Prompt → Completion flow for self-contained questions or tasks, where the model uses only the supplied input and its built-in knowledge, without conversation history, tool calls, or RAG injections.

```text
Input / Prompt --> Model --> Output / Completion
```

**Example — Transcriber:**
- **Input:** A single input combining the system prompt, audio, and any additional instructions.
- **Output:** The audio transcription.

See type 'TurnId'

## Multi turn

A conversation continued across multiple user turns, where each prompt includes conversation history and the new user message so the model can build on previous exchanges.

The basic flow uses one Prompt → Completion exchange per user turn, without tool calls or additional model calls within that turn; the agentic pattern below extends this with model-directed continuations.
- **Input:** Conversation history and the new user message, together with applicable instructions.
- **Output:** One completion, retained in the history for subsequent turns.

```text
History + user message --> Model --> Completion
```

### Agentic loop

A specific multi-turn pattern where each user turn may contain multiple model calls. When the model requests a tool call, the harness executes it, appends the result to the conversation history, and calls the model again. This continuation gives control back to the model so it can examine the result and decide what to do next: request another tool or produce a final response.

Within the harness's execution limits, the model decides when its work is complete and returns control to the user through a final response, ending the user turn. This supports tasks requiring external information, actions, or iterative work without a new user message at every step.

- **Input:** Conversation history and the new user message, together with applicable instructions and available tool definitions.
- **Output:** A final response that returns control to the user, with intermediate model outputs and tool interactions recorded as part of the conversation history.

```text
History + user message --> Model --> Completion (user turn)
                            | ^
                            | +---------------------------------------+
                            v                                         |
                         Tool call --> Harness executes tool --> Tool result
```

See type 'TurnLoopId'

# Patterns

| Name                | Description |
| ---                 | ---         |
| Agentic loop        | (See above) |
| Fork                | Creates another session at a selected message, leaving two sessions that share history up to that point and can continue independently. |
| Regenerate          | Runs again from the same starting context to obtain another result, using either the same model or a different one. |
| By the way          | (Claude `/btw`) A fork-like side exchange using the current session's history, with one Prompt → Completion exchange and no tools or agentic continuation; it creates no new session, does not interrupt the main task, and leaves the original session's history and head unchanged. |
| Steer Message       | User-provided context or instructions, incorporated as soon as possible before the next model call to redirect ongoing work without starting a new turn. |
| Context injection   | System-provided information inserted between model calls to inform ongoing work; retrieval such as RAG supplies relevant data or while a System-1 decision component can decide whether, when, or what to inject. |
| Progressive disclosure | Exposes information in stages, starting with a concise overview and loading further detail as needed; expansion can be triggered by the model, harness, or user. |
| Parallel tool calls | A specific flow within the Agentic loop: the model requests several tools in one completion; the harness executes independent calls concurrently and returns their results to the model so it can decide what to do next. |
| Compact             | Reduces conversation context by replacing older exchanges with a generated summary while retaining recent messages unchanged; subsequent model calls receive the summary plus those recent messages. |
| Tree navigation     | (pi.dev `/tree`) Similar to fork but moves the existing session's head to a selected message, including one on another branch; optionally carries a summary of the path being left into the destination's context. |
| Rewind              | (Claude`/rewind`) A specific case of **tree navigation** that moves back to an earlier ancestor on the current path, without creating another session. |
| ---                 | ---         |
| Subagent delegation | Gives another agent a task and selected context; its result returns to the parent conversation without necessarily importing its full history.|
| Isolated task with selective return | Executes a task, potentially an Agentic loop, on a branch from the main branch, then carries back only relevant findings or a summary; if nothing is relevant, no findings are carried back. The task branch's intermediate exchanges remain outside the main branch's active context. |

**Experimental IDEAS:**
| Name                | Description |
| ---                 | ---         |
| Failed-attempt pruning | During the Agentic loop, removes failed attempts and low-value intermediate steps from subsequent model context as soon as they are no longer needed, retaining information useful for continuing the task. |
| Tool-trace pruning | Replaces a tool call and its result in subsequent model context with the useful returned content as standalone context, preserving the knowledge while omitting its execution trace; the original interaction remains in stored history. |
| Context retrieval   | Fetches relevant information and adds it to the next model input without requiring the full source material in conversation history. |
| Cached specialist | Specialized agents answers delegated questions in fresh runs starting from the same preloaded specialist context (instructions, skills, and references), without retaining previous questions and answers. The stable prefix is eligible for provider prompt-cache reuse, but cache hits are not guaranteed. (We can use prompt_cache_retention and prompt_cache_options for optional extended retention)|

**Feature?**
| Name                | Description |
| ---                 | ---         |
| Follow-up queue    | Queues a user message until the active agentic turn finishes, then starts the next user turn. Unlike Steer, it does not redirect the current work. |
| Edit and resubmit   | Like Tree navigation an combination of Fork + Regenerate. Changes an earlier user message and continues the session from that point (creating an alternative conversation path).|
| Fan-out / Fan-in    | Like Subagent delegation but with ulti agens. Sends independent tasks to several agents, then brings their results together for the coordinating model.|
| Context reset       | Starts subsequent model calls without the previous conversation history; whether this creates another session is a separate design decision.|
| Handoff             | Transfers responsibility for continuing the conversation to another agent, supplying history or a summary.|


### Regenerate

In Yallmo Chat, **Regenerate** calls the selected agent in a new session sharing the original history through the user prompt, inclusive. The source session and its later replies stay intact. `GenerationContext.forAnswer` selects the original prompt. The application explicitly calls `fork(promptId, target)` and then `generate(target, execution)`; core generation does not create sessions and regeneration has no source-head condition. Chat and the server use the same turn-boundary check: the answer must end a user turn (ignoring trailing reasoning) and cannot be `Commentary`. An older reply without a phase can qualify by position, without modifying its stored value. The server validates the full prompt and tool exchanges before execution.

**Retry** after a known failure and **Continue** on an eligible saved conversation call `generate(session, execution)` in the existing session instead; retry is not a fork. Neither appends the prompt again. The server rejects overlapping execution as Busy until earlier application-owned work has actually stopped or completed. The wire-level Continue request still checks its observed head; core generation captures the current saved head internally and uses CAS only to protect publication. Completed tool results remain in context; the agent can choose new actions. Neither operation rolls back external effects. Both modes use [`turn.generate`](../../../server/PROTOCOL.md#manual-generation-from-saved-history), not `turn.submit` or an automatic retry.

```text
Same starting context ─┬─> Model A ─┬─> Completion A
                       │            └─> Completion A′
                       └─> Model B ───> Completion B
```

### Steer Message

```text
Active turn --> Next model input --> Model --> ... --> Completion (user turn)
                       ^
                       |
                 Steer message
```

The harness incorporates the message at the next safe boundary; it does not necessarily interrupt an ongoing model call or tool execution.

**Safe boundary:** Before the next model call, without changing an ongoing operation's input. After a model response or tool result, before the next model call.

### Progressive disclosure & Context injection

| Term | What it describes |
| --- | --- |
| Progressive disclosure | **How much:** expose information in stages instead of supplying everything upfront. The model, harness, or user can trigger the expansion. |
| Just-in-time (JIT) context loading | **When:** load information when it becomes relevant or necessary. |
| Context injection | **How it enters:** add information to the model's context. |
| Model-directed retrieval | **Who decides:** the model requests more information, usually through a tool. |

**Example — Skills:**

1. **Initially:** the model sees skill names and short descriptions.
2. **When relevant:** the model reads a selected skill's full instructions, or the harness injects them.
3. **If needed:** the model reads supporting references linked from those instructions.

```text
Skill index ──> Selected skill instructions ──> Relevant supporting references
```

This is **progressive disclosure** because information is exposed in stages, and **JIT context loading** when the instructions and references are loaded only when needed. Loading can be model-directed through a tool or driven by the harness through context injection.

### Isolated task with selective return

Executes a task on a branch from the **main branch**, sharing its history up to the branching point, then carries back only relevant findings, possibly as a summary. The isolated task can itself be an **Agentic loop**, making multiple model calls and using tools before deciding what, if anything, is worth returning.

```text
Main branch ──┬────────────────────────────────────────> Continue
              │                                              ^
              └─> Task branch ──> Select findings            │
                  (Agentic loop)      ├─ Relevant findings ──┘
                                      │  or summary
                                      └─ None ──> No findings returned
```

The defining behavior is branching from the main branch and selectively carrying findings back, rather than importing the task branch's full history. Intermediate exchanges and tool traces stay outside the main branch's active context; this does not imply undoing tool side effects.

**Examples and related mechanisms:** Pi `/tree` — manual branch navigation with an optional summary; Claude Code research subagents (e.g. **Explore**) — isolated research returning findings rather than the full trace.

### Failed-attempt pruning

During an active agentic turn, the harness removes failed attempts and low-value intermediate steps from subsequent model context as soon as they are no longer needed, without waiting for the task to succeed or the user turn to finish.

```text
Attempt --> Error --> Prune unnecessary details --> Model --> Retry or next action
```

Keep the error feedback needed for the model's next decision, useful findings, and successful outcomes. Remove obsolete attempts as complete interactions, keeping tool calls and their results paired.

```text
Before: Useful history + obsolete attempts + redundant steps + needed feedback
After:  Useful history + needed feedback --> Next model call
```

Pruning changes the active model context, not the stored execution history, session head, or tool side effects. Unlike Compact, it selectively omits unnecessary steps rather than replacing older history with a summary.

### Compact

The summary is the model's output; the recent messages are retained unchanged by the harness.

```text
Older history + summarization instructions --> Model --> Summary

Summary + retained recent messages --> Context for subsequent model calls
```

An existing summary can also be included when summarizing again. Recent messages are typically retained according to a token budget, rather than a fixed number of messages.

### Tree navigation and rewind

**Tree navigation** moves the existing session's head to a selected message, including one on another branch. **Rewind** is the specific case of moving back to an earlier ancestor on the current path. Neither creates another session or deletes messages.

**Summarization is optional:** Pi `/tree` can summarize the path being left after the common ancestor and add that summary at the destination. Without it, navigation simply changes the active path.
**Claude Code's Summarize from here** is different: it summarizes messages from a selected point onward while preserving earlier context, without moving to another branch.

```text
Pi: navigation WITH optional summary               Claude Code: summarize from here

Before:                                           Before (select B):
A --+--> B --> C --> D (leave)                     A --> B --> C --> D
    +--> E --> F      (destination)

After:                                            Active context afterward:
A --+--> B --> C --> D (preserved)                 A --> Summary(B, C, D)
    +--> E --> F --> Summary(B, C, D)
```

In the Pi example, navigating without summarization ends at F with context A, E, F. Rewinding from D to A is also tree navigation, but moves to an ancestor rather than another branch.


