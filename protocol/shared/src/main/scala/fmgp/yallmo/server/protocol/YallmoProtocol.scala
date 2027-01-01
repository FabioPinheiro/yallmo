package fmgp.yallmo.server.protocol

import fmgp.yallmo.model.{
  AgentId,
  AssistantPhase,
  BlobId,
  BlobUploadLimits,
  ClientCapabilities,
  Message,
  MessageId,
  MessagePayload,
  ToolExchanges,
  UserId
}
import fmgp.yallmo.model.llm.{AudioLanguage, AudioSegmentId, JsonSchema}
import fmgp.yallmo.orchestration.{
  AgentResult,
  AgentTask,
  EventMessage,
  EventOrigin,
  EventScope,
  EventSession,
  GenerationContext,
  Session,
  SessionActivitySnapshot,
  SessionId,
  SessionInfo,
  SessionMetadata,
  SessionSummary
}
import fmgp.yallmo.tool.{
  AppliedEdit,
  FunctionCallId,
  FunctionKey,
  FunctionToolDefinition,
  ToolDefinition,
  ToolKey,
  WasmArtifact
}
import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment

import java.time.Instant

import zio.Chunk
import zio.json.*
import zio.json.ast.Json

/** The Yallmo application contract, identical on WebSocket and Unix-domain sockets. Each operation declares its
  * JSON-RPC method, named Params and Result. This defines messages only: no handler, listener or runtime is started.
  * Domain values are reused directly. History uses redacted snapshots to exclude private provider continuations;
  * agents.invoke exchanges payload-flexible Messages through a configured recipient. Client and server share one
  * current contract, without application-version negotiation. See server/PROTOCOL.md.
  */
object YallmoProtocol {
  val MaxBlobChunkBytes: Int = BlobUploadLimits.MaxChunkBytes

  // Missing domain codecs are derived here, without changing persistence formats or core/model ownership.
  given JsonCodec[SessionSummary] = DeriveJsonCodec.gen[SessionSummary]
  given JsonCodec[AgentTask] = DeriveJsonCodec.gen[AgentTask]
  given JsonCodec[AgentResult] = DeriveJsonCodec.gen[AgentResult]
  given JsonCodec[JsonSchema] = DeriveJsonCodec.gen[JsonSchema]
  given JsonCodec[FunctionToolDefinition] = DeriveJsonCodec.gen[FunctionToolDefinition]

  /** Public projection of a domain message: opaque provider continuation data is deliberately not a wire field. */
  final case class MessageSnapshot(
      id: MessageId,
      agentId: AgentId,
      parentId: Option[MessageId],
      timestamp: Instant,
      role: String,
      content: Option[String],
      blobIds: Chunk[BlobId],
      toolName: Option[FunctionKey] = None,
      executionEnvironment: Option[ScalaExecutionEnvironment] = None,
      loadedSkills: Seq[fmgp.yallmo.skill.SkillRef] = Seq.empty,
      inference: Option[fmgp.yallmo.model.InferenceMetadata] = None,
      phase: Option[AssistantPhase] = None,
      artifact: Option[WasmArtifact] = None,
      toolCallId: Option[FunctionCallId] = None,
      appliedEdits: Option[Vector[AppliedEdit]] = None
  ) derives JsonCodec

  object MessageSnapshot {
    def from(message: EventMessage): MessageSnapshot = MessageSnapshot(
      message.id,
      message.agentId,
      message.parentId,
      message.timestamp,
      message.role,
      message.content,
      message.blobIds,
      message.toolName,
      message.executionEnvironment,
      message.loadedSkills.toSeq,
      message.inference,
      Option.when(message.role == "assistant")(message.phase).flatten,
      artifact = message.artifact,
      toolCallId = message.toolCallId,
      appliedEdits = message.appliedEdits
    )

    def from(message: Message): MessageSnapshot = from(EventMessage.from(message))

    /** Explicit complete public body; never includes private provider continuation data. */
    def complete(message: Message): MessageSnapshot = from(message).copy(content = Some(message.payload.contentStr))
  }

  /** Identifies an unanswered call even when the public message body is deferred or collapsed. */
  final case class MissingToolCall(messageId: MessageId, callId: FunctionCallId, name: FunctionKey) derives JsonCodec

  /** Advisory only, bound to one exact persisted head. Active work is not evidence of a historical failure. */
  @jsonDiscriminator("kind")
  sealed trait ToolRecovery derives JsonCodec {
    def observedHead: MessageId

    def guidance: String = this match {
      case _: ToolRecovery.Active  => "The session is busy. Refresh after execution finishes."
      case _: ToolRecovery.Invalid => "Tool history is inconsistent. Review the saved messages or start a new session."
      case _: ToolRecovery.NoPoint =>
        "A previous tool call has no recorded result. It may have changed external state. No complete, resumable exchange was found."
      case _: ToolRecovery.Rewind =>
        "A previous tool call has no recorded result. It may have changed external state. Continuing from the last complete exchange leaves later messages on the old branch."
    }
  }
  object ToolRecovery {
    @jsonHint("active") final case class Active(observedHead: MessageId) extends ToolRecovery
    @jsonHint("invalid") final case class Invalid(observedHead: MessageId) extends ToolRecovery
    @jsonHint("noPoint") final case class NoPoint(observedHead: MessageId, missing: Seq[MissingToolCall])
        extends ToolRecovery
    @jsonHint("rewind") final case class Rewind(
        observedHead: MessageId,
        targetHead: MessageId,
        visibleMessage: MessageId,
        missing: Seq[MissingToolCall],
        excludedCount: Int
    ) extends ToolRecovery

    def from(session: Session, active: Boolean): Option[ToolRecovery] =
      session.messages.lastOption.flatMap { head =>
        ToolExchanges.inspect(session.messages.iterator.map(_.payload)) match {
          case ToolExchanges.Complete     => None
          case _ if active                => Some(Active(head.id))
          case ToolExchanges.Invalid      => Some(Invalid(head.id))
          case gap: ToolExchanges.Missing =>
            val missing = session.messages.flatMap { message =>
              message.payload match {
                case MessagePayload.ToolCall(call) if gap.ids.contains(call.id) =>
                  Some(MissingToolCall(message.id, call.id, call.name))
                case _ => None
              }
            }
            Some(GenerationContext.recoveryPoint(session) match {
              case Some(point) =>
                Rewind(point.observedHead, point.targetHead, point.visibleMessage, missing, point.excludedCount)
              case None => NoPoint(head.id, missing)
            })
        }
      }
  }

  /** Session metadata is reused, but messages are public snapshots rather than raw persisted provider payloads.
    *
    * TODO REVIEW And consider merging the logic of canContinue and toolRecovery!
    */
  final case class SessionSnapshot(
      id: SessionId,
      agentIds: Seq[AgentId],
      messages: Seq[MessageSnapshot],
      meta: Option[SessionMetadata] = None,
      info: Option[SessionInfo] = None,
      historyHead: Option[MessageId] = None,
      canContinue: Boolean = false,
      toolRecovery: Option[ToolRecovery] = None
  ) derives JsonCodec

  object SessionSnapshot {
    def from(session: Session): SessionSnapshot = from(session, active = false)

    def from(session: Session, active: Boolean): SessionSnapshot =
      SessionSnapshot(
        session.id,
        session.agentIds,
        session.messages.map(MessageSnapshot.from),
        session.meta,
        session.info,
        canContinue = EventSession.canContinue(session),
        toolRecovery = ToolRecovery.from(session, active)
      )
  }

  /** Metadata and immutable head reference only. Mutation replies never carry a transcript. */
  final case class SessionState(
      id: SessionId,
      agentIds: Seq[AgentId],
      messageCount: Long,
      head: Option[MessageId],
      meta: Option[SessionMetadata] = None,
      info: Option[SessionInfo] = None,
      canContinue: Boolean = false,
      toolRecovery: Option[ToolRecovery] = None
  ) derives JsonCodec {
    def summary: SessionSummary = SessionSummary(id, messageCount, agentIds, meta, info)
  }
  object SessionState {
    def from(session: Session): SessionState = from(session, active = false)

    def from(session: Session, active: Boolean): SessionState =
      SessionState(
        session.id,
        session.agentIds,
        session.messages.size.toLong,
        session.messages.lastOption.map(_.id),
        session.meta,
        session.info,
        canContinue = EventSession.canContinue(session),
        toolRecovery = ToolRecovery.from(session, active)
      )

    /** Project a fully loaded snapshot; deferred histories must be resolved before deriving their message count. */
    def from(snapshot: SessionSnapshot): SessionState = {
      require(snapshot.historyHead.isEmpty, "Resolve deferred session history before projecting its state")
      SessionState(
        snapshot.id,
        snapshot.agentIds,
        snapshot.messages.size.toLong,
        snapshot.messages.lastOption.map(_.id),
        snapshot.meta,
        snapshot.info,
        canContinue = snapshot.canContinue,
        toolRecovery = snapshot.toolRecovery
      )
    }
  }

  given JsonCodec[SessionActivitySnapshot] = DeriveJsonCodec.gen[SessionActivitySnapshot]

  /** Read-only capability and fresh admission snapshot. Subscribe with activity=true for race-free live observation. */
  object SessionsActivity {
    val method = "sessions.activity"
    final case class Params(scope: SubscriptionScope = SubscriptionScope.Sessions()) derives JsonCodec
    final case class Result(streamId: String, activity: SessionActivitySnapshot) derives JsonCodec
  }

  given JsonCodec[EventSession] = DeriveJsonCodec.gen[EventSession]

  given JsonCodec[EventOrigin] = DeriveJsonCodec.gen[EventOrigin]

  sealed trait SubscriptionScope {
    def domain: EventScope
  }
  object SubscriptionScope {
    final case class All() extends SubscriptionScope {
      def domain: EventScope = EventScope.All
    }
    final case class Messages() extends SubscriptionScope {
      def domain: EventScope = EventScope.Messages
    }
    final case class Graph() extends SubscriptionScope {
      def domain: EventScope = EventScope.Graph
    }
    final case class Sessions() extends SubscriptionScope {
      def domain: EventScope = EventScope.Sessions
    }
    final case class Session(sessionId: SessionId) extends SubscriptionScope {
      def domain: EventScope = EventScope.Session(sessionId)
    }

    // The Scala Sessions scope retains the existing "inventory" wire kind.
    @jsonNoExtraFields
    private final case class Wire(kind: String, sessionId: Option[SessionId] = None) derives JsonCodec
    given JsonCodec[SubscriptionScope] = summon[JsonCodec[Wire]].transformOrFail(
      {
        case Wire("all", None)         => Right(All())
        case Wire("messages", None)    => Right(Messages())
        case Wire("graph", None)       => Right(Graph())
        case Wire("inventory", None)   => Right(Sessions())
        case Wire("session", Some(id)) => Right(Session(id))
        case _                         => Left("Expected all, messages, graph, inventory or session subscription scope")
      },
      {
        case All()       => Wire("all")
        case Messages()  => Wire("messages")
        case Graph()     => Wire("graph")
        case Sessions()  => Wire("inventory")
        case Session(id) => Wire("session", Some(id))
      }
    )
  }

  final case class EventPending(
      operationId: String,
      messages: Seq[MessageSnapshot],
      origin: Option[EventOrigin] = None
  ) derives JsonCodec

  /** Pending is an overlay, never proof of persistence. Uncertain invalidates the feed and requires a new baseline. */
  @jsonDiscriminator("kind")
  sealed trait EventChange derives JsonCodec
  object EventChange {
    @jsonHint("pending")
    final case class Pending(operationId: String, messages: Seq[MessageSnapshot]) extends EventChange
    @jsonHint("confirmed")
    final case class Confirmed(operationId: String, messages: Seq[MessageSnapshot], sessions: Seq[EventSession])
        extends EventChange
    @jsonHint("uncertain")
    final case class Uncertain(operationId: String) extends EventChange

    /** Independent of message/head revisions; only sent to explicitly opted-in subscriptions. */
    @jsonHint("activity")
    final case class Activity(sessionIds: Seq[SessionId], running: Boolean, revision: Long) extends EventChange
    @jsonHint("referenced")
    final case class Referenced(token: String) extends EventChange
  }

  object EventsSubscribe {
    val method: String = "events.subscribe"
    @jsonNoExtraFields
    final case class Params(
        nonce: String,
        scope: SubscriptionScope = SubscriptionScope.Sessions(),
        activity: Option[Boolean] = None
    ) derives JsonCodec
    final case class Result(
        subscriptionId: String,
        streamId: String,
        nonce: String,
        startSequence: Long,
        messages: Seq[MessageSnapshot],
        sessions: Seq[EventSession],
        pending: Chunk[EventPending],
        scope: SubscriptionScope = SubscriptionScope.All(),
        // Retained legacy wire defaults; current fixed-membership pagination uses next.
        historyDeferred: Boolean = false,
        historyHeads: Seq[MessageId] = Seq.empty,
        next: Option[String] = None,
        activity: Option[SessionActivitySnapshot] = None
    ) derives JsonCodec
  }

  /** Merge pages from exactly one captured baseline, retaining pending as an overlay. */
  def appendEventPage(a: EventsSubscribe.Result, b: EventsSubscribe.Result): Either[String, EventsSubscribe.Result] =
    if a.copy(
        messages = Seq.empty,
        sessions = Seq.empty,
        pending = Chunk.empty,
        next = None,
        activity = a.activity.map(_.copy(running = Seq.empty))
      ) !=
        b.copy(
          messages = Seq.empty,
          sessions = Seq.empty,
          pending = Chunk.empty,
          next = None,
          activity = b.activity.map(_.copy(running = Seq.empty))
        )
    then Left("Event page identity changed")
    else
      Right(
        a.copy(
          messages = a.messages ++ b.messages,
          sessions = a.sessions ++ b.sessions,
          pending =
            Chunk.fromIterable((a.pending ++ b.pending).groupBy(p => (p.operationId, p.origin)).values.map { group =>
              group.head.copy(messages = group.flatMap(_.messages))
            }),
          next = b.next,
          activity =
            a.activity.map(snapshot => snapshot.copy(running = snapshot.running ++ b.activity.toSeq.flatMap(_.running)))
        )
      )

  /** Transport-only envelope for a completed turn/branch result; retrieval never reexecutes authoring. */
  @jsonNoExtraFields
  final case class RpcContinuation(continuation: String) derives JsonCodec

  /** Connection/subscription-owned immutable JSON continuation. Decode only after complete assembly. */
  object EventsRead {
    val method = "events.read"
    @jsonNoExtraFields
    final case class Params(token: String, offset: Int = 0) derives JsonCodec
    final case class Result(offset: Int, text: String, total: Int, eof: Boolean) derives JsonCodec
  }

  /** Public content chunks use UTF-16 code-unit offsets, never splitting a surrogate pair. `header.content` is None;
    * only a fully assembled body may enrich a MessageSnapshot to Some(content), including Some("").
    */
  object MessagesRead {
    val method = "messages.read"
    val MaxChunkChars = 32768
    @jsonNoExtraFields
    final case class Params(id: MessageId, offset: Int = 0) derives JsonCodec
    final case class Result(header: MessageSnapshot, offset: Int, text: String, total: Int, eof: Boolean)
        derives JsonCodec

    def end(text: String, offset: Int): Int = {
      val candidate = (offset.toLong + MaxChunkChars).min(text.length.toLong).toInt
      if candidate < text.length && candidate > offset && Character.isHighSurrogate(text.charAt(candidate - 1)) &&
        Character.isLowSurrogate(text.charAt(candidate))
      then candidate - 1
      else candidate
    }

    def valid(offset: Int, text: String, total: Int, eof: Boolean): Boolean =
      offset >= 0 && total >= offset && text.length <= MaxChunkChars &&
        text.length.toLong + offset <= total && eof == (offset.toLong + text.length == total) &&
        (text.nonEmpty || eof)
  }

  /** Read-only snapshot of subscriptions registered on the calling connection, without history or pending messages. */
  object EventsSubscriptions {
    val method: String = "events.subscriptions"
    final case class Params()
    object Params {
      // Validate both textual JSON and AST decoding; an empty derived product accepts extra AST fields.
      given JsonCodec[Params] = summon[JsonCodec[Json]].transformOrFail(
        {
          case Json.Obj(fields) if fields.isEmpty => Right(Params())
          case _                                  => Left("Expected empty subscription listing params")
        },
        _ => Json.Obj()
      )
    }

    /** `startSequence` is the original subscription baseline, not a current cursor or a durable replay position. */
    final case class Subscription(
        subscriptionId: String,
        streamId: String,
        nonce: String,
        scope: SubscriptionScope,
        startSequence: Long
    ) derives JsonCodec
    type Result = Chunk[Subscription]
  }

  object EventsUnsubscribe {
    val method: String = "events.unsubscribe"
    @jsonNoExtraFields
    final case class Params(subscriptionId: String) derives JsonCodec
    type Result = Empty
  }

  object EventsUpdate {
    val method: String = "events.update"
    @jsonNoExtraFields
    final case class Params(
        subscriptionId: String,
        streamId: String,
        nonce: String,
        sequence: Long,
        change: EventChange,
        origin: Option[EventOrigin] = None
    ) derives JsonCodec
  }

  final case class Empty() derives JsonCodec

  enum Role derives JsonCodec {
    @jsonHint("viewer") case Viewer
    @jsonHint("operator") case Operator
  }

  /** The connected user and its server-provisioned actors; recipient agents are advertised separately. */
  final case class Identity(id: UserId, role: Role, agentIds: Chunk[AgentId], admin: Boolean = false)
      derives JsonCodec {
    def chatAgent: Option[AgentId] = agentIds.find(_ == UserId.chatAgent(id))
    def websiteAgent: Option[AgentId] = agentIds.find(_ == UserId.websiteAgent(id))
  }
  final case class ApplicationError(code: String, message: String) derives JsonCodec

  /** Known execution error codes. Clients can render local guidance without trusting a remote error message.
    * ApplicationError.code stays open to unknown codes from other server versions.
    */
  enum ExecutionIssue(val code: String, val guidance: String) {
    case QuotaExceeded
        extends ExecutionIssue(
          "provider_quota_exceeded",
          "Provider quota or billing limit reached (HTTP 429). Check the account's usage limits, plan and billing."
        )
    case RateLimited
        extends ExecutionIssue(
          "provider_rate_limited",
          "Provider rate limit reached (HTTP 429). Wait before submitting another request."
        )
    case TooManyRequests
        extends ExecutionIssue(
          "provider_too_many_requests",
          "The provider returned HTTP 429; the limit type is unknown. Check account usage and limits."
        )
    case ProviderTimedOut
        extends ExecutionIssue(
          "provider_timed_out",
          "The provider request timed out before a complete response arrived."
        )
    case AgentTimedOut
        extends ExecutionIssue(
          "agent_timed_out",
          "The agent run budget expired. Review saved progress before continuing."
        )
  }

  /** Configuration-scoped selection for ephemeral playback; never an agent identity or provider override. */
  final case class SpeechSettings(voiceId: String, model: String, voice: String) derives JsonCodec

  /** Initial Web Harness preference. No voiceId means browser speech, not the first server voice. */
  final case class SpeechDefault(voiceId: Option[String], autoRead: Boolean) derives JsonCodec

  object SpeechSynthesize {
    val method = "speech.synthesize"
    // Base64 plus the complete RPC envelope remains comfortably below RpcWire's unchanged 1 MiB cap.
    val MaxWavBytes = 512 * 1024
    val MaxTextCodePoints = 500
    val AudioTooLarge = -32020

    @jsonNoExtraFields
    final case class Params(voiceId: String, text: String) derives JsonCodec
    final case class Result(wavBase64: String) derives JsonCodec
  }

  object Initialize {
    val method: String = "initialize"

    /** Claimed local user, not an authenticated identity. Transport/server policy determines capabilities. */
    @jsonNoExtraFields
    final case class Params(clientName: String, userId: Option[UserId] = None) derives JsonCodec
    @jsonNoExtraFields
    final case class Result(
        serverInstanceId: String,
        identity: Identity,
        methods: List[String],
        notifications: List[String],
        maxBlobChunkBytes: Int,
        configuredAgentIds: Option[Chunk[AgentId]] = None,
        streamingTranscribers: Chunk[StreamingTranscriberSettings] = Chunk.empty,
        // Initial recipient preference only; never an acting identity or an instruction to execute.
        defaultAgentId: Option[AgentId] = None,
        speech: List[SpeechSettings] = Nil,
        defaultTTS: Option[SpeechDefault] = None
    ) derives JsonCodec
  }

  /** Defaults only, never a readiness/capabilities promise. Start performs actual engine admission. */
  final case class StreamingTranscriberSettings(agentId: AgentId, language: AudioLanguage, persistAudio: Boolean)
      derives JsonCodec

  enum AudioStorageResult derives JsonCodec {
    case NotRequested
    case Saved(blobId: BlobId)
    case Uncertain(blobId: BlobId)
    case Failed
  }

  /** Transient recording workflow events; partial text replaces, rather than appends to, its segment. */
  enum AudioUpdate derives JsonCodec {
    case Started(model: String)
    case TextPartial(segmentId: AudioSegmentId, text: String)
    case TextFinal(segmentId: AudioSegmentId, text: String)
    case Persisting
    case Completed(transcript: String, storage: AudioStorageResult)
    case Cancelled
    case Failed(code: String, message: String)
  }

  object AudioStart {
    val method = "audio.start"
    @jsonNoExtraFields
    final case class Params(agentId: AgentId, nonce: String, language: Option[AudioLanguage] = None) derives JsonCodec
    final case class Result(
        recordingId: AudioRecordingId,
        maxChunkBytes: Int = 6400,
        maxRecordingBytes: Int = 960000,
        maxDurationSeconds: Int = 30
    ) derives JsonCodec
  }
  object AudioAppend {
    val method = "audio.append"
    @jsonNoExtraFields
    final case class Params(recordingId: AudioRecordingId, sequence: Long, dataBase64: String) derives JsonCodec {
      override def toString: String = s"AudioAppend($recordingId,$sequence,<redacted>)"
    }
    final case class Result(nextSequence: Long) derives JsonCodec
  }
  object AudioFinish {
    val method = "audio.finish"
    @jsonNoExtraFields
    final case class Params(recordingId: AudioRecordingId, finalSequence: Long) derives JsonCodec
    type Result = Empty
  }
  object AudioCancel {
    val method = "audio.cancel"
    @jsonNoExtraFields
    final case class Params(recordingId: AudioRecordingId) derives JsonCodec
    type Result = Empty
  }
  object AudioUpdated {
    val method = "audio.update"
    final case class Params(recordingId: AudioRecordingId, nonce: String, sequence: Long, update: AudioUpdate)
        derives JsonCodec {
      override def toString: String = s"AudioUpdate($recordingId,$sequence,<redacted>)"
    }
  }

  final case class SkillSummary(
      name: String,
      description: String,
      disableModelInvocation: Boolean,
      documentCount: Int,
      author: Option[String],
      version: Option[String]
  ) derives JsonCodec

  final case class SkillDiagnostic(resource: String, message: String) derives JsonCodec
  final case class SkillAgentAvailability(agentId: AgentId, available: Boolean, error: Option[String]) derives JsonCodec

  object SkillsList {
    val method: String = "skills.list"
    type Params = Empty
    final case class Result(skills: Chunk[SkillSummary], diagnostics: Chunk[SkillDiagnostic]) derives JsonCodec
  }

  object SkillsRead {
    val method: String = "skills.read"
    @jsonNoExtraFields
    final case class Params(name: String, section: Option[String] = None) derives JsonCodec
    final case class Result(skill: SkillSummary, content: String, sections: Chunk[String], metadata: Json.Obj)
        derives JsonCodec
  }

  object AgentsSkills {
    val method: String = "agents.skills"
    @jsonNoExtraFields
    final case class Params(agentId: AgentId) derives JsonCodec
    final case class Result(skills: Chunk[SkillSummary], modelDiscoveryAvailable: Boolean) derives JsonCodec
  }

  /** Explicit configured-context preview, not conversation history or provider-owned instructions. */
  object AgentsInstructions {
    val method: String = "agents.instructions"
    @jsonNoExtraFields
    final case class Params(agentId: AgentId) derives JsonCodec

    /** Final provider-neutral instruction text (including skill advertisement/guidance), plus separately sent schemas.
      * Empty instructions indicate a provider-free agent. Content is complete, never abbreviated.
      */
    final case class Result(instructions: String, tools: ToolsList.Result) derives JsonCodec
  }

  object SkillsAvailability {
    val method: String = "skills.availability"
    @jsonNoExtraFields
    final case class Params(name: String) derives JsonCodec
    final case class Result(agents: Chunk[SkillAgentAvailability]) derives JsonCodec
  }

  /** Metadata-only inventory: never includes message bodies, message IDs, or transcript snapshots. Fetch selected
    * history explicitly with sessions.get or a session-scoped events.subscribe.
    */
  object SessionsList {
    val method: String = "sessions.list"
    type Params = Empty
    type Result = Chunk[SessionSummary]
  }

  /** Bounded page of current session pointers in ascending ID order, including empty and archived sessions. */
  object SessionsPage {
    val method = "sessions.page"
    val MaxSessions = 32
    val MaxBytes = 256 * 1024

    @jsonNoExtraFields
    final case class Params(after: Option[SessionId] = None, limit: Int = MaxSessions) derives JsonCodec
    final case class Pointer(id: SessionId, head: Option[MessageId], title: Option[String], archived: Boolean)
        derives JsonCodec
    final case class Result(sessions: Chunk[Pointer], next: Option[SessionId]) derives JsonCodec
  }

  /** Read one session's metadata/head without loading history onto the wire. */
  object SessionsState {
    val method = "sessions.state"
    final case class Params(sessionId: SessionId) derives JsonCodec
    type Result = SessionState
  }

  object SessionsGet {
    val method: String = "sessions.get"
    final case class Params(sessionId: SessionId) derives JsonCodec
    type Result = SessionSnapshot
  }

  /** Display-title mutation only; session identity, lineage and other info fields are preserved. */
  object SessionsRename {
    val method: String = "sessions.rename"
    val MaxTitleLength: Int = 256

    /** title must be present: a nonblank single line sets it, explicit null resets the display-name fallback. */
    @jsonNoExtraFields
    final case class Params(
        sessionId: SessionId,
        expectedRevision: Long,
        @jsonExplicitNull title: Option[String]
    ) derives JsonCodec
    type Result = SessionState
  }

  /** Organizational archive state only; does not change history, participants or execution. */
  object SessionsArchive {
    val method: String = "sessions.archive"
    @jsonNoExtraFields
    final case class Params(sessionId: SessionId, expectedRevision: Long, archived: Boolean) derives JsonCodec
    type Result = SessionState
  }

  /** Operator-only compare-and-set of a session pointer to an existing message. On a broken path, only an explicit
    * confirmRecovery=true with the observed head and recomputed Rewind target is accepted. No messages are rewritten.
    */
  object SessionsMoveHead {
    val method: String = "sessions.moveHead"
    @jsonNoExtraFields
    final case class Params(
        sessionId: SessionId,
        @jsonExplicitNull expectedHead: Option[MessageId],
        head: MessageId,
        confirmRecovery: Option[Boolean] = None
    ) derives JsonCodec
    type Result = SessionState
  }

  /** Creates a new named session at an existing message, without executing an agent or copying messages. */
  object SessionsCreate {
    val method = "sessions.create"

    /** Optional title is set at creation; omission preserves the existing fork-from-message default. */
    @jsonNoExtraFields
    final case class Params(name: SessionId, head: MessageId, title: Option[String] = None) derives JsonCodec

    def defaultTitle(head: MessageId): String = s"fork-${MessageId.value(head)}"

    def validTitle(value: String): Boolean =
      value.trim.nonEmpty && value.trim.length <= SessionsRename.MaxTitleLength &&
        !value.exists(char => Character.isISOControl(char) || char == '\u2028' || char == '\u2029')
    type Result = SessionState
  }

  object SessionsFork {
    val method: String = "sessions.fork"

    /** Fork the current head only; name is an ID/name, never a filesystem path. */
    final case class Params(
        sourceSessionId: SessionId,
        name: Option[SessionId] = None,
        expectedHead: Option[MessageId] = None
    ) derives JsonCodec
    type Result = SessionState
  }

  /** Bounded traversal of immutable ancestry, anchored to a captured head, independent of later pointer changes. Each
    * page is in transcript order; next is the parent preceding its oldest message. stopBefore is excluded.
    */
  object MessagesAncestors {
    val method = "messages.ancestors"
    val MaxMessages = 64
    val MaxBytes = 768 * 1024
    @jsonNoExtraFields
    final case class Params(
        head: MessageId,
        stopBefore: Option[MessageId] = None,
        maxMessages: Int = MaxMessages,
        maxBytes: Int = MaxBytes
    ) derives JsonCodec
    final case class Result(messages: Chunk[MessageSnapshot], next: Option[MessageId]) derives JsonCodec
  }

  /** Authenticated, read-only page of persisted public headers (content = None), including detached messages. */
  object MessagesPage {
    val method = "messages.page"
    val MaxMessages = 32
    val TargetMaxBytes = 256 * 1024

    /** Exclusive seek key: continue with messages strictly older in the timestamp/ID order. */
    final case class Cursor(timestamp: Instant, id: MessageId) derives JsonCodec

    @jsonNoExtraFields
    final case class Params(
        before: Option[Cursor] = None,
        limit: Int = MaxMessages,
        graph: Boolean = false,
        parent: Option[MessageId] = None,
        head: Option[MessageId] = None
    ) derives JsonCodec

    final case class Pointer(id: SessionId, title: Option[String]) derives JsonCodec
    final case class Detail(
        id: MessageId,
        childCount: Int,
        sessions: Chunk[Pointer],
        moreSessions: Boolean,
        pairedWithParent: Boolean
    ) derives JsonCodec

    /** Graph details, when requested, are parallel to messages. Ancestry pages never have a next cursor. */
    final case class Result(
        messages: Chunk[MessageSnapshot],
        next: Option[Cursor],
        graph: Option[Chunk[Detail]] = None
    ) derives JsonCodec
  }

  object MessagesList {
    val method: String = "messages.list"
    type Params = Empty
    type Result = Chunk[MessageSnapshot]
  }

  object AgentsList {
    val method: String = "agents.list"
    type Params = Empty
    type Result = Chunk[AgentId]
  }

  enum ProviderKind derives JsonCodec {
    case OAI, ChatGPT, SherpaOnnx, LocalTts
  }

  /** Presence only; configured credentials may be expired or revoked. No secrets or endpoints are exposed. */
  enum ProviderCredentialStatus derives JsonCodec {
    @jsonHint("not-applicable") case NotApplicable
    @jsonHint("logged-out") case LoggedOut
    @jsonHint("configured") case Configured
  }

  final case class ProviderSummary(
      id: String,
      providerType: ProviderKind,
      credentials: ProviderCredentialStatus
  ) derives JsonCodec

  object ProvidersList {
    val method: String = "providers.list"
    type Params = Empty
    type Result = Chunk[ProviderSummary]
  }

  object ProvidersLoginStart {
    val method: String = "providers.login.start"
    final case class Params(providerId: String) derives JsonCodec
    final case class Result(attemptId: String, authorizationUrl: String, expiresAtMillis: Long) derives JsonCodec {
      override def toString: String = "ProviderLoginStarted(<redacted>)"
    }
  }

  object ProvidersLoginComplete {
    val method: String = "providers.login.complete"
    val MaxRedirectChars: Int = 16384
    final case class Params(attemptId: String, redirectUrl: String) derives JsonCodec {
      override def toString: String = "ProviderLoginComplete(<redacted>)"
    }

    /** False means privately saved and active for future runtime requests; true means saved only, requiring restart. */
    final case class Result(restartRequired: Boolean) derives JsonCodec
  }

  object ProvidersLoginCancel {
    val method: String = "providers.login.cancel"
    final case class Params(attemptId: String) derives JsonCodec
    type Result = Empty
  }

  /** Opt-in, authenticated dev-host control. Success acknowledges submission, not rebuild/startup completion. */
  object ServerRestart {
    val method: String = "server.restart"
    final case class Params()
    object Params {
      // Zero-field derivation ignores extras; explicitly reject every client-supplied argument.
      given JsonCodec[Params] = JsonCodec(
        JsonEncoder[Json].contramap(_ => Json.Obj()),
        JsonDecoder[Json].mapOrFail {
          case Json.Obj(fields) if fields.isEmpty => Right(Params())
          case _                                  => Left("server.restart requires an empty parameters object")
        }
      )
    }
    @jsonNoExtraFields
    final case class Result(accepted: Boolean) derives JsonCodec
  }

  /** Read-only operator capability discovery, separate from strict legacy initialize codecs. */
  object ScalamodeCapabilities {
    val method = "scalamode.capabilities"
    type Params = Empty
    @jsonNoExtraFields
    final case class Result(jsNodeAvailable: Boolean, reason: String) derives JsonCodec
  }

  object AgentsInvoke {
    val method: String = "agents.invoke"

    /** Independent invocation: no session fields, inherited history or prior provider continuation. The input author
      * must match the explicitly selected, user-owned actingAgentId. Payload support belongs to the recipient; a parent
      * must exist but does not load history.
      */
    @jsonNoExtraFields
    final case class Params(
        agentId: AgentId,
        input: Message,
        actingAgentId: AgentId,
        scalamodeExecution: Option[ScalaExecutionEnvironment] = None
    )
    object Params {
      private val derived = DeriveJsonCodec.gen[Params]
      given JsonCodec[Params] = JsonCodec(
        derived.encoder,
        JsonDecoder[Json].mapOrFail {
          case value: Json.Obj if value.fields.exists { case (key, field) =>
                key == "scalamodeExecution" && field == Json.Null
              } =>
            Left("scalamodeExecution must be jvm, js-node or jvm-unrestricted when supplied")
          case value => derived.decoder.fromJsonAST(value)
        }
      )
    }
    type Result = Message
  }

  /** Read-only, configured-agent inspection of effective tools after capability filtering and wiring. Resolves the same
    * cached context used by execution, without inference or tool invocation. Tool membership is retained explicitly;
    * nonconfigured registry/presence IDs have no inspectable context.
    */
  object ToolsList {
    val method: String = "tools.list"
    final case class Params(agentId: AgentId) derives JsonCodec

    /** One resolved tool group, containing only its effective callable functions. */
    final case class Tool(name: ToolKey, functions: Chunk[FunctionToolDefinition]) derives JsonCodec

    /** Stable presentation order without inferring membership from function names. */
    def from(tools: Chunk[ToolDefinition]): Result =
      tools.sortBy(_.name.value).map(tool => Tool(tool.name, Chunk.fromIterable(tool.functions).sortBy(_.name.value)))

    type Result = Chunk[Tool]
  }

  object BlobsList {
    val method: String = "blobs.list"
    type Params = Empty
    type Result = Chunk[BlobId]
  }

  object BlobsRead {
    val method: String = "blobs.read"

    /** offset >= 0; maxBytes must be in 1..MaxBlobChunkBytes. Limits apply to decoded bytes, not base64 characters. */
    final case class Params(blobId: BlobId, offset: Long, maxBytes: Int = MaxBlobChunkBytes) derives JsonCodec
    final case class Result(blobId: BlobId, offset: Long, dataBase64: String, totalBytes: Long, eof: Boolean)
        derives JsonCodec
  }

  object BlobsUpload {
    val method: String = "blobs.upload"
    val MaxEncodedChunkChars: Int = 4 * ((MaxBlobChunkBytes + 2) / 3)

    /** Every command/result uses the caller's BlobId; Begin echoes it without allocating another identity. Commands are
      * connection-owned and ordered, with no automatic retry, replay or resume guarantee.
      */
    @jsonDiscriminator("command")
    sealed trait Params derives JsonCodec
    object Params {
      @jsonHint("begin") final case class Begin(blobId: BlobId, totalBytes: Long) extends Params
      @jsonHint("append") final case class Append(blobId: BlobId, offset: Long, dataBase64: String) extends Params {
        override def toString: String = s"Append($blobId,$offset,<redacted>)"
      }
      @jsonHint("complete") final case class Complete(blobId: BlobId) extends Params
      @jsonHint("abort") final case class Abort(blobId: BlobId) extends Params
    }
    @jsonDiscriminator("status")
    sealed trait Result derives JsonCodec
    object Result {
      @jsonHint("begun") final case class Begun(blobId: BlobId) extends Result
      @jsonHint("appended") final case class Appended(blobId: BlobId, nextOffset: Long) extends Result
      @jsonHint("completed") final case class Completed(blobId: BlobId) extends Result
      @jsonHint("aborted") final case class Aborted(blobId: BlobId) extends Result
    }
  }

  object TurnSubmit {
    val method: String = "turn.submit"

    /** Explicit conversation destination: New allocates only as part of submission, Existing never creates. */
    sealed trait Target
    object Target {
      final case class New(name: Option[SessionId] = None) extends Target
      final case class Existing(sessionId: SessionId) extends Target

      // Strict product decoding avoids discriminator fields being treated as unknown by subtype codecs.
      @jsonNoExtraFields
      private final case class Wire(kind: String, name: Option[SessionId] = None, sessionId: Option[SessionId] = None)
          derives JsonCodec
      given JsonCodec[Target] = summon[JsonCodec[Wire]].transformOrFail(
        {
          case Wire("new", name, None)          => Right(New(name))
          case Wire("existing", None, Some(id)) => Right(Existing(id))
          case _                                => Left("Expected a new or existing conversation target")
        },
        {
          case New(name)    => Wire("new", name = name)
          case Existing(id) => Wire("existing", sessionId = Some(id))
        }
      )
    }

    /** The actor authors the prompt; agentId selects the recipient. expectedHead is valid only for Existing. New
      * returns its allocated session even if execution fails. recoveryId opts into bounded user-scoped status lookup,
      * not idempotency or permission to replay. No automatic retries, replay or rollback.
      *
      * @param clientCapabilities
      *   full rendering snapshot for this conversation, not the connection. Send it with the first prompt or a later
      *   prompt that changes it. Omission does not replace a previous snapshot.
      */
    @jsonNoExtraFields
    final case class Params(
        target: Target,
        agentId: AgentId,
        task: AgentTask,
        actingAgentId: AgentId,
        expectedHead: Option[MessageId] = None,
        resetContinuation: Boolean = false,
        recoveryId: Option[String] = None,
        clientCapabilities: Option[ClientCapabilities] = None
    ) derives JsonCodec
    type Result = TurnOutcome

    /** Only these JSON-RPC failures establish rejection before execution; InternalError is an unknown outcome. */
    def isKnownRejection(code: Int): Boolean =
      Set(
        ErrorCode.Busy,
        ErrorCode.Conflict,
        ErrorCode.Unauthorized,
        ErrorCode.Forbidden,
        ErrorCode.NotFound,
        ErrorCode.Rejected,
        -32601,
        -32602
      ).contains(code)
  }

  /** Manual execution on saved context. Continue checks the observed head before generating in the existing session;
    * regeneration selects an answer without a source-head condition, then the server explicitly forks at its prompt and
    * generates in the new session. expectedHead remains a wire field but is checked only for Continue.
    */
  object TurnGenerate {
    val method: String = "turn.generate"

    enum Mode {
      case Continue
      case Regenerate(answerId: MessageId)
    }
    object Mode {
      @jsonNoExtraFields
      private final case class Wire(kind: String, answerId: Option[MessageId] = None) derives JsonCodec
      given JsonCodec[Mode] = summon[JsonCodec[Wire]].transformOrFail(
        {
          case Wire("continue", None)           => Right(Continue)
          case Wire("regenerate", Some(answer)) => Right(Regenerate(answer))
          case _                                => Left("Expected continue or regenerate with an answer ID")
        },
        {
          case Continue             => Wire("continue")
          case Regenerate(answerId) => Wire("regenerate", Some(answerId))
        }
      )
    }

    @jsonNoExtraFields
    final case class Params(
        source: SessionId,
        mode: Mode,
        expectedHead: MessageId,
        agentId: AgentId,
        actingAgentId: AgentId,
        recoveryId: Option[String] = None
    ) derives JsonCodec
    type Result = GenerationOutcome
    def isKnownRejection(code: Int): Boolean = TurnSubmit.isKnownRejection(code)
  }

  /** No prompt is authored. The returned state identifies the actual execution session, even on a known failure. */
  @jsonDiscriminator("status")
  sealed trait GenerationOutcome derives JsonCodec
  object GenerationOutcome {
    @jsonHint("succeeded") final case class Succeeded(session: SessionState, result: AgentResult)
        extends GenerationOutcome
    @jsonHint("failed") final case class Failed(session: Option[SessionState], error: ApplicationError)
        extends GenerationOutcome
  }

  /** Read-only, authenticated lookup of one original submission. Never authoring replay or a retry token. Records are
    * process-local and bounded; Unknown includes restart, expiry and requests never admitted. Terminal status
    * deliberately excludes transcripts/provider output: generation may report its destination for a fresh subscription.
    */
  object TurnRecover {
    val method: String = "turn.recover"
    @jsonNoExtraFields
    final case class Params(recoveryId: String) derives JsonCodec

    @jsonDiscriminator("status")
    sealed trait Result derives JsonCodec
    object Result {
      @jsonHint("running") final case class Running() extends Result
      @jsonHint("succeeded") final case class Succeeded(sessionId: Option[SessionId] = None) extends Result
      @jsonHint("failed") final case class Failed(sessionId: Option[SessionId] = None) extends Result
      @jsonHint("unknown") final case class Unknown() extends Result
    }

    def validId(id: String): Boolean =
      id.length == 36 && id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
  }

  object BranchesSubmit {
    val method: String = "branches.submit"
    @jsonNoExtraFields
    final case class Task(prompt: String) derives JsonCodec
    @jsonNoExtraFields
    final case class Params(parentId: MessageId, agentId: AgentId, task: Task, actingAgentId: AgentId) derives JsonCodec
    type Result = BranchOutcome
    def isKnownRejection(code: Int): Boolean = TurnSubmit.isKnownRejection(code)
  }

  /** Sessionless terminal outcome. head is confirmed stored; unknown failures may have additional saved artifacts. No
    * session identifier or opaque provider continuation is a wire field.
    */
  @jsonDiscriminator("status")
  sealed trait BranchOutcome derives JsonCodec
  object BranchOutcome {
    @jsonHint("succeeded")
    final case class Succeeded(
        parentId: MessageId,
        promptId: MessageId,
        head: MessageId,
        result: AgentResult,
        newMessages: Chunk[MessageSnapshot]
    ) extends BranchOutcome
    @jsonHint("failed")
    final case class Failed(
        parentId: MessageId,
        acceptance: PromptAcceptance,
        promptId: Option[MessageId],
        head: Option[MessageId],
        newMessages: Chunk[MessageSnapshot],
        error: ApplicationError
    ) extends BranchOutcome
  }

  /** Authoritative prompt persistence, not run admission. Unknown is required when acceptance cannot be established. */
  enum PromptAcceptance derives JsonCodec {
    @jsonHint("notAccepted") case NotAccepted
    @jsonHint("accepted") case Accepted
    @jsonHint("unknown") case Unknown
  }

  /** Terminal execution results. Rejections before execution use JSON-RPC errors. No run registry or replay API. */
  @jsonDiscriminator("status")
  sealed trait TurnOutcome derives JsonCodec

  object TurnOutcome {
    @jsonHint("succeeded")
    final case class Succeeded(
        session: SessionState,
        result: AgentResult
    ) extends TurnOutcome

    @jsonHint("failed")
    final case class Failed(
        acceptance: PromptAcceptance,
        session: Option[SessionState],
        error: ApplicationError
    ) extends TurnOutcome
  }

  // Disabled future drafts below: not advertised, implemented, or part of active turn submission semantics.
  enum RunStatus derives JsonCodec {
    @jsonHint("queued") case Queued
    @jsonHint("running") case Running
    @jsonHint("succeeded") case Succeeded
    @jsonHint("failed") case Failed
    @jsonHint("cancelled") case Cancelled
  }

  object RunsGet {
    val method: String = "runs.get"
    final case class Params(runId: String) derives JsonCodec

    /** outcome is absent while queued/running and present for a terminal status. */
    final case class Result(
        runId: String,
        commandId: String,
        sessionId: SessionId,
        agentId: AgentId,
        status: RunStatus,
        outcome: Option[TurnOutcome]
    ) derives JsonCodec
  }

  object RunsCancel {
    val method: String = "runs.cancel"
    type Params = RunsGet.Params

    /** True acknowledges recorded/already-pending cancellation, not termination or undo; terminal runs return false.
      * Missing/expired runs are NotFound. Control must remain responsive independently of a long turn.
      */
    final case class Result(runId: String, requested: Boolean) derives JsonCodec
  }

  object CommandsGet {
    val method: String = "commands.get"
    final case class Params(commandId: String) derives JsonCodec

    /** Identity-scoped lookup within serverInstanceId. Absent run is a retained dedup tombstone after detail expiry,
      * not an unknown command or permission to re-execute. New commands are Busy when the bounded ledger is full.
      */
    final case class Result(runId: String, run: Option[RunsGet.Result]) derives JsonCodec
  }

  /** Explicit operator-only access to the latest captured provider request for a session, not a new inference. */
  object DiagnosticsRequest {
    val method: String = "diagnostics.request"
    val MaxCaptureBytes: Int = 256 * 1024
    final case class Params(sessionId: SessionId) derives JsonCodec

    /** Capture metadata and redacted request body, never a server path or transport credentials. Absence means no
      * retained capture (including restart/eviction). Conversation/tool text remains sensitive.
      */
    final case class Result(providerRequest: Option[Json.Obj]) derives JsonCodec
  }

  object DiagnosticsMessage {
    val method: String = "diagnostics.message"
    final case class Params(sessionId: SessionId, messageId: MessageId) derives JsonCodec

    /** Authorized/redacted data only. Absence means that no captured provider request is available. */
    final case class Result(message: MessageSnapshot, providerRequest: Option[Json.Obj]) derives JsonCodec
  }

  object TurnStarted {
    val method: String = "turn.started"

    /** Registration/admission notification, not confirmation of prompt persistence. */
    final case class Params(@jsonExplicitNull turnId: Json, commandId: String, runId: String, sessionId: SessionId)
        derives JsonCodec
  }

  object TurnProgress {
    val method: String = "turn.progress"

    /** Transient sanitized display text, not a persisted message, replay cursor or raw provider payload. */
    final case class Params(runId: String, text: String) derives JsonCodec
  }

  /** Application errors in the JSON-RPC envelope. Rejection data uses ApplicationError; standard errors stay standard.
    */
  object ErrorCode {
    val Unauthorized: Int = -32002
    val Forbidden: Int = -32003
    val NotFound: Int = -32004
    val Conflict: Int = -32005
    val Busy: Int = -32006
    val Rejected: Int = -32007
    val TimedOut: Int = -32008
  }
}
