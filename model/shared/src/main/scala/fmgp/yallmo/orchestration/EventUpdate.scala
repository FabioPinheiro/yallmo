package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment

import fmgp.yallmo.model.{AgentId, AssistantPhase, BlobId, Message, InferenceMetadata, MessageId, MessagePayload}
import fmgp.yallmo.tool.{AppliedEdit, FileEdited, FunctionCallId, FunctionKey, WasmArtifact}
import java.time.Instant
import zio.Chunk

/** Session selection follows canonical ancestry, not exclusive ownership of immutable messages. */
enum EventScope {
  case All
  case Messages
  case Graph
  case Sessions
  case Session(sessionId: SessionId)
}

/** Observation provenance only. A persisted object is not necessarily on this session's canonical head. */
final case class EventOrigin(sessionId: SessionId, turnId: Option[String] = None)

/** Ephemeral admission state, independent of transcript/head revisions. Absent IDs are idle at `revision`. Includes
  * reservations for sessions not yet created (e.g. regeneration destinations). Never persisted.
  */
final case class SessionActivitySnapshot(revision: Long, running: Seq[SessionId])

/** Process-local canonical session snapshot. `revision` orders live outcomes; it is distinct from the durable
  * info/archive revision in `meta` and is not a durable replay cursor.
  */
final case class EventSession(
    id: SessionId,
    agentIds: Seq[AgentId],
    messageCount: Long,
    head: Option[MessageId],
    revision: Long,
    error: Option[String] = None,
    meta: Option[SessionMetadata] = None,
    info: Option[SessionInfo] = None,
    canContinue: Boolean = false
)

object EventSession {

  /** Eligibility of the stored context only; execution admission and authorization remain the caller's concern. */
  def canContinue(session: Session): Boolean =
    GenerationContext.continueFrom(session).isRight

  def from(session: Session, revision: Long): EventSession =
    EventSession(
      session.id,
      session.agentIds,
      session.messages.size.toLong,
      session.messages.lastOption.map(_.id),
      revision,
      meta = session.meta,
      info = session.info,
      canContinue = canContinue(session)
    )
}

/** Public projection retained by bounded subscriber queues, never raw provider continuation payloads. */
final case class EventMessage(
    id: MessageId,
    agentId: AgentId,
    parentId: Option[MessageId],
    timestamp: Instant,
    role: String,
    content: Option[String],
    blobIds: Chunk[BlobId],
    toolName: Option[FunctionKey],
    executionEnvironment: Option[ScalaExecutionEnvironment] = None,
    loadedSkills: Chunk[fmgp.yallmo.skill.SkillRef] = Chunk.empty,
    inference: Option[InferenceMetadata] = None,
    phase: Option[AssistantPhase] = None,
    artifact: Option[WasmArtifact] = None,
    toolCallId: Option[FunctionCallId] = None,
    appliedEdits: Option[Vector[AppliedEdit]] = None
)

object EventMessage {
  def from(message: Message): EventMessage = EventMessage(
    message.id,
    message.agentId,
    message.parentId,
    message.timestamp,
    message.payload.role.wireName,
    None,
    message.payload.blobIds,
    message.payload match {
      case MessagePayload.ToolCall(call)     => Some(call.name)
      case MessagePayload.ToolOutput(output) => Some(output.name)
      case _                                 => None
    },
    message.payload match {
      case MessagePayload.ToolOutput(output: fmgp.yallmo.tool.ScalaModeOutput) => output.executionEnvironment
      case _                                                                   => None
    },
    message.payload match {
      case MessagePayload.ToolOutput(loaded: fmgp.yallmo.tool.SkillLoaded) =>
        Chunk.fromIterable(loaded.skills.keys.toVector.sortBy(_.value))
      case _ => Chunk.empty
    },
    message.inference,
    message.payload match {
      case MessagePayload.Assistant(_, phase) => phase
      case _                                  => None
    },
    artifact = message.payload match {
      case MessagePayload.ToolOutput(output) => output.artifact
      case _                                 => None
    },
    toolCallId = message.payload match {
      case MessagePayload.ToolCall(call)     => Some(call.id)
      case MessagePayload.ToolOutput(output) => Some(output.callId)
      case _                                 => None
    },
    appliedEdits = message.payload match {
      case MessagePayload.ToolOutput(output: FileEdited) if FileEdited.validEdits(output.edits) => Some(output.edits)
      case _                                                                                    => None
    }
  )
}

/** Public message observations and payload-free admission changes enter live fan-out. */
enum EventUpdate {
  case Pending(operationId: String, messages: Seq[EventMessage])
  case Confirmed(operationId: String, messages: Seq[EventMessage], sessions: Seq[EventSession])
  case Uncertain(operationId: String)
  case Activity(sessionIds: Seq[SessionId], running: Boolean, revision: Long)
}

final case class SequencedEventUpdate(sequence: Long, change: EventUpdate, origin: Option[EventOrigin] = None)
