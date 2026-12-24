# How should inline references be written and recognized?

**Agreed intent:** [inline references](../inline-references.md) work in plain text without tools. A mention carries the same encoded `ResourceId` as a structured reference and never requests automatic loading. The spelling is open; `$Ref(...)` in the drafts is illustrative.

## Which prefix for `Ref(...)`?

The shortlist keeps explicit parentheses. In `See @Ref(workspace:HERE:/docs/Plan B.md).` the space belongs to the path and the final period does not. All three candidates have the same parsing rules.

| Candidate | What the prefix suggests |
| --- | --- |
| `@Ref(...)` | A mention, familiar from chat. May share the `@` prefix with participant mentions. |
| `!Ref(...)` | A visually distinct marker, but it can suggest a command or action. |
| `$Ref(...)` | A symbolic reference, but it can suggest variable substitution. |

**Preference for discussion:** choose one canonical spelling. `@Ref(...)` best conveys that mentioning a resource does not execute anything or substitute its contents.

## Parsing edge cases

| Question | Options and trade-offs |
| --- | --- |
| What if a path includes `)`? | Reserve it as the closing delimiter and escape it inside the ID, or balance parentheses. Balancing handles common filenames but not unmatched parentheses. Define one reversible rule alongside the [ID grammar](identity.md), including literal escape characters. |
| How can someone quote a marker? | An explicit escape such as `\$Ref(...)` works in plain text. Ignoring Markdown code spans and fences makes examples convenient but ties extraction to the Markdown dialect. |
| Which fields count? | Start with user and assistant text. Tool-result prose could also be useful, but arbitrary logs and JSON can contain examples. Opt in by text field rather than scanning every string in a payload. |
| What about a future resource kind? | Preserve the text regardless. Returning an opaque unknown ID supports newer senders; omitting it from typed results avoids presenting it as actionable. Neither option authorizes access. |

**Preference for discussion:** a single shared plain-text parser, not a frontend-only Markdown extension. Keep the text untouched even when a marker is malformed, escaped or unsupported.
