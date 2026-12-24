# Resources: referring to something without loading it

**Agreed direction for the model, not implemented.** [Plan and open questions](README.md) · [Multimodal messages](multimodal-messages.md)

## Goal

Two agents independently name the same recording. One transcribes it; the other can refer to the recording or the transcript. A message naming either still decodes and verifies when all added descriptions have been discarded and the source is offline.

## One name: ResourceId

A **resource** is something participants can identify and discuss. A **reference** names it by `ResourceId` without asking for its content. An **attachment** uses the same ID but requests its content automatically as model input. The ID is immutable. It is not a content version, a permission grant or a command to read anything.

Use a typed Scala ADT and one encoded string in JSON. Reuse the target's existing identity. Never allocate a new resource ID just because another agent mentions it, or derive it from a mutable description. Two uploads of identical bytes may have different `BlobId`s; two references to the same `BlobId` must agree.

```scala
enum ResourceId { // illustrative subset; new ID types are proposals
  case Message(id: MessageId)
  case Blob(id: BlobId)
  case Session(id: SessionId)
  case Tool(key: ToolKey)
  case AgentConfig(id: AgentId)
  case AgentRun(id: AgentRunId)
  case Pipe(id: PipeId)
  case Socket(id: SocketId)
}
```

Examples of `<kind>:<kind-specific identity>`; exact [encoding and scope](open-questions/identity.md) are open.

```text
msg:sha256:debc0fdd4cdc047367bc8148ec0cfc10177541197b71a4d6385d09aab689e8c5
session:05cb14e6-0e9e-4a2e-80e5-ea0b57e234b4
debug:LLM:Request:0a01a74f-d9be-4056-9d2c-d64d999238ca-request
workspace:SSH:rpi5
workspace:HERE:/home/dir/file.json
tool:XPTO
tool:XPTO:run-1234
agent-config:transcriber
agent-run:run-1234
pipe:run-1234:input-1
socket:run-1234:incoming-1
```

## Content mutability belongs to the kind

Every kind must say **what the ID denotes** and **whether its content can change**. The following are the proposed meanings. Availability is independent: immutable content can expire. Live streams are mutable and may also be consumed by reading them.

| Target of the ID | Content | Meaning |
| --- | --- | --- |
| Completed Blob | Immutable | One stored byte sequence. |
| Message | Immutable | Its hashed `MessageData`, not later observations about it. |
| Recorded event, debug LLM request or RPC entry | Immutable | One finalized record. Later events have their own identities. |
| Session | Mutable | Its current head and session state. An individual message stays fixed. |
| Workspace | Mutable | The named workspace, not a frozen directory tree. |
| Workspace file or directory by path | Mutable | The location's current contents or listing. A saved listing is a separate immutable result. |
| Skill package by name | Mutable | The package including its files. The current running catalog only refreshes on restart. A pinned package version is immutable. |
| Collection of resources or messages | Mutable if named and editable; immutable if recorded | Distinguish an editable collection from a fixed list of IDs. Fixing membership does not freeze the members. |
| Tool or agent configuration by name | Mutable | The definition currently bound to the name, not a particular execution. |
| Tool invocation or result recorded as an event | Immutable | What was called or returned. Live progress is not part of that record. |
| Running agent | Mutable | A particular instance with changing state. Only a live, authorized instance can receive a message and reply. Never substitute another run. |
| Pipe | Mutable, live | A particular stream, potentially single-reader. Not a stored file. |
| Socket | Mutable, live | A particular endpoint or connection, not a stable copy of incoming bytes. |

Pipes and sockets are [future resource kinds](open-questions/pipes-and-sockets.md), not current IPC capabilities. An agent should be able to pass a pipe to Scalamode or share an incoming socket stream using a resource ID, without translating it into Bash syntax.

## ResourceInfo is an optional service entry

`ResourceService` may have **no entry** for a valid `ResourceId`. A lookup can return `None` even when the underlying resource is readable. Conversely, an entry can describe a resource that is no longer available. Looking up an entry is not the same as resolving the resource.

```scala
// Illustrative fields; the service lookup returns Option[ResourceInfo].
final case class ResourceInfo(
    id: ResourceId,
    lastUpdate: Instant,
    ttl: Option[Duration],
    description: Option[String],
    metadata: ResourceMetadata
)
```

- `lastUpdate` tracks the **last update to this entry**. It can start at the Blob's creation time if the initial information was recorded then. Later changes to the description, TTL or stored metadata update it, even for an immutable Blob. A lookup alone does not. No separate `ResourceInfo.createdAt` is required.
- The entry can have fixed, typed fields and extensible metadata contributed by agents or tools. For example, an agent can link a new transcript to a recording. Individual additions may carry their own author and observation time. A source modification time, if known, is a separate fact, not the entry's `lastUpdate`.
- The entry's TTL concerns the information held by the service. Losing that information does not expire the target, invalidate the ID or close a stream. See [retention and TTL choices](open-questions/resource-info.md).

## ResourceService need not store anything

The simplest valid implementation discards every addition and always returns `None`. Other implementations may retain entries in memory, persist them, or combine those policies. There is no mandatory registration before using an ID. A service that retains information can record the first contribution and update the entry on subsequent changes.

Do not rely on optional entries for message reconstruction, authorization, stream ownership or durable evidence of what a model received. An attachment can still be resolved without a `ResourceInfo` entry.

## References and attachments in messages

The immutable message records the ID, not today's `ResourceInfo`. In ordinary text, write [`$Ref(workspace:HERE:/docs/plan.md)`](inline-references.md). Humans and models can mention the ID without a tool. Parsing uses the encoded ID, not a mutable display name. Decoding, hashing and reconstructing a message never reads a file, opens a socket, contacts SSH or consults the service.

An authorized frontend can fetch current information or content without calling a model. Referring to a skill does not enable it or record a `SkillLoaded` result. A collection reference does not recursively read its members. A model that receives a reference gets only the identifier. It may ask an authorized tool to inspect or process it; the tool can return another reference or an attachment.

An attachment changes **request preparation**, not message reconstruction. When that part is in model input, Yallmo tries to read the identified resource directly and include its content in place. A workspace document keeps its workspace ID; no Blob is created to share it. A Blob that already exists can itself be attached. Neither reference nor attachment guarantees availability or grants access. See [changing content](open-questions/content-versions.md) and [unavailable attachments](open-questions/unavailable-attachments.md).
