# How can a sender forward content without reading it?

**Agreed:** the message part specifies intent. `Reference(id)` passes the ID only. `Attachment(id)` automatically requests the content for model input. The sender does not have to load it first. Tools can operate on IDs, and a frontend can fetch a resource without invoking a model.

| Scenario | Intended result |
| --- | --- |
| A user asks about an attached report. | Include the report in the first model request. No extra inference to ask for a read. |
| An agent sends a report to the user. | The frontend can open the ID directly. Showing or downloading it does not put the report in the agent's context. |
| A tool lists files by creation date. | The user receives the ordered list. The calling model receives `Reference(listing)` and status, not the rows. A follow-up can attach the result if still available. |
| An orchestrator forwards a plan. | It can name the plan by ID and send `Attachment(plan)` to a specific running agent. Only the receiving model needs the contents. |
| A tool accepts an image on stdin. | The tool consumes bytes. That alone is not model input. |

**Open:** should forwarding create a distinct addressed message for each recipient, or should the host route a tool result directly to a client and record only the reference in the calling conversation? Separate messages make each recipient's intent explicit but create more history. Direct routing avoids duplication but needs a record of what went where. Neither should reinterpret a retained `Reference` as an attachment without an explicit action.

Check source access and permission to share with the destination. A stopped agent must not silently redirect to a different run. See [model input history](model-input.md) for what was actually sent.
