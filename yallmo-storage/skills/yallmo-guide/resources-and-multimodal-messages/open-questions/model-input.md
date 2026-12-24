# What did the model receive?

**Agreed:** `Attachment(id)` requests inclusion, not proof of success. `Reference(id)` gives the model the ID, not the resource body. Neither part changes when a request succeeds or fails.

| Event | Model input |
| --- | --- |
| A user opens a report in the frontend. | No inference. An authorized client read only. |
| M1: `Reference(report)` | Request A carries the ID only. The model may use it with an authorized tool. |
| M2: `Attachment(report)` | Request B automatically includes the report if available. |
| A later request retains M2 but the report is gone. | The attachment still exists; its content cannot be included. |
| Fork at M1. | The fork inherits the mention, not M2 or B's read. No new inference is implied. |

**Open: how much evidence per request?** Recording status per message part is compact but cannot distinguish content revisions. Adding a source revision, selection or digest when available can help detect changes but does not recover the content. Neither requires archiving documents. History alone records intent, not the result.

Distinguish omitted, ID only, content included and attachment unavailable. Tie the outcome to the request attempt and source, such as a message ID and part position. A provider file ID used to supply media counts as content, not merely a mention. A tool privately reading a Blob does not.

Prepared, sent and acknowledged are different claims. An interrupted request may leave the outcome unknown. A missing record is not proof of omission. The frontend could distinguish “last request” from “ever shared on this branch”; neither proves that the model paid attention. Evidence cannot rely on optional `ResourceService` annotations.
