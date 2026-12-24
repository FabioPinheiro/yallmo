# How do two agents agree on a ResourceId?

**Open: scope and wire grammar.** The [typed ID](../resources.md) is agreed. The string must be deterministic and reversible, including IDs that already contain colons.

Split at the **first** colon. The kind owns the remainder: `msg:` must preserve `sha256:…`. For compound values, a fixed number of leading segments with a free-form final path is readable but requires restrictions on leading names. Escaping each component supports more names but requires one canonical encoding. Validate known kinds; consider preserving unknown kinds for round-tripping without allowing resolution or execution.

| Target | Risk | Candidate rule |
| --- | --- | --- |
| `workspace:HERE:/a:b` | Two agents interpret `HERE` differently. | Bind the workspace to a common authority, not the reader's current directory. Keep remote path semantics. |
| `tool:XPTO:run-1234` | A tool name contains a colon or run numbers repeat. | Distinguish tool definition from invocation. Qualify local IDs with their owning scope. |
| `agent-run:…`, `pipe:…`, `socket:…` | Names, file descriptors and ports get reused. | Identify one instance, including owner and generation where needed. A stale ID must not reopen its successor. |
| Skill package | Today's `SkillRef` can select only the main instructions or a section. | Give the entire package a distinct meaning from an individual read. |

**Test case:** an agent on another machine receives an old ID. Either it resolves the same intended target within the authorized scope, or it reports that it cannot. It must not guess a local substitute.
