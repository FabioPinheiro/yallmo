# What if an attachment is unavailable?

**Agreed:** `Attachment(id)` requests automatic inclusion. It does not guarantee success. A deleted file, offline SSH workspace, expired resource, denied read, unsupported format or oversized input must not invalidate the message. An identifier is not permission. A plain `Reference(id)` does not trigger a read or an availability check.

**Open:** what should the caller see when the attachment cannot be included?

| Option | Benefit | Cost |
| --- | --- | --- |
| Stop before inference and report the problem | Avoids an answer about a document the model never saw. | One stale attachment in retained history could block unrelated questions. |
| Continue with an explicit unavailable marker at that position | Keeps conversation and part order intact. | The answer may be incomplete; both the user and model must know the content was absent. |
| Stop for new attachments, mark unavailable historical ones | Protects immediate intent without blocking every later turn. | Requires distinguishing new from retained messages. An old attachment may still be essential. |

Never silently treat an unavailable attachment as an ordinary reference, substitute a different resource, bypass permissions or pretend content was included. Report only reasons the recipient may see. Record the [actual outcome](model-input.md) separately from the immutable part. A later attempt can succeed with the same ID.
