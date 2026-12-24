# What if an attached document changes?

**Agreed:** attaching a document does not copy it into a Blob. The message holds `Attachment(id)`. Model request preparation resolves that ID, not a document embedded in history. A `Reference(id)` never triggers this read.

On Monday the user attaches a workspace file and asks for a review. On Tuesday the file changes. On Wednesday the same message is included in model input again. The original message and its ID have not changed. Its contents alone cannot prove which bytes the model saw on Monday.

**Open: how should a later request handle a changed source?**

| Option | Benefit | Cost |
| --- | --- | --- |
| Read the current source automatically | Works without version tracking or copies. | A previous answer may refer to different text. |
| Read the current source and flag known changes | Makes new content visible without an extra inference. | Needs reliable source revision information or prior read evidence; a change may be undetectable. |
| Require confirmation on a detected change | Helps avoid unintentionally sharing newly added content. | Interrupts the request and still depends on change detection. |

An existing immutable message, Blob or source-native revision can be attached directly by its own ID. No new resource is required. If a target is gone, use the [unavailable attachment policy](unavailable-attachments.md). Reconstructing history alone must never read a source or consume a live stream.
