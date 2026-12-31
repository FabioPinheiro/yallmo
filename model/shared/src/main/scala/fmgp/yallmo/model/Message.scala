package fmgp.yallmo.model

import fmgp.yallmo.model.llm.ProviderContinuation
import zio.Chunk
import zio.json.{DeriveJsonCodec, EncoderOps, JsonCodec, JsonDecoder, JsonEncoder, jsonHint}
import zio.json.ast.Json

import java.time.Instant
import scala.util.Try
import fmgp.yallmo.tool.{FunctionCall, FunctionCallOutput}

/** A full SHA-256 address used by persisted artifacts. */
opaque type MessageId = String
object MessageId {
  private val Pattern = "sha256:[0-9a-f]{64}".r

  def from(value: MessageData): MessageId = unsafe(s"sha256:${Utils.sha256(value.toJson)}")
  def from(value: String): Either[String, MessageId] =
    Either.cond(
      Pattern.matches(value),
      value,
      "artifact id must be sha256: followed by 64 lowercase hexadecimal characters"
    )

  /** Creates a content address from the SHA-256 of UTF-8 text. */
  def sha256(value: String): MessageId = unsafe(s"sha256:${Utils.sha256(value)}")
  def unsafe(value: String): MessageId = value

  def value(id: MessageId): String = id

  given JsonCodec[MessageId] = JsonCodec.string.transformOrFail(MessageId.from, MessageId.value)
}

given JsonCodec[Instant] = JsonCodec.string.transformOrFail(
  value => Try(Instant.parse(value)).toEither.left.map(_.getMessage),
  _.toString
)

final case class MessageData(
    agentId: AgentId,
    parentId: Option[MessageId],
    timestamp: Instant,
    payload: MessagePayload
) derives JsonCodec

/** A message address whose immutable data may be unavailable while reading incomplete history. */
sealed trait MessageMaybe {
  def id: MessageId
}

/** A missing history object, not a persisted message or a model-facing payload. */
final case class MessageMissing(id: MessageId) extends MessageMaybe derives JsonCodec

object MessageMaybe {
  // Encoding only: omit unavailable data without adding an ADT tag or changing the full Message envelope.
  private final case class Envelope(
      id: MessageId,
      data: Option[MessageData],
      inference: Option[InferenceMetadata] = None
  ) derives JsonEncoder

  /** Preserve Message's id/data wire format and hash validation. Only an absent data field denotes a missing message;
    * present but null, malformed or hash-mismatched data must never silently become MessageMissing.
    */
  given JsonCodec[MessageMaybe] = JsonCodec(
    summon[JsonEncoder[Envelope]].contramap[MessageMaybe] {
      case message: Message   => Envelope(message.id, Some(message.data), message.inference)
      case MessageMissing(id) => Envelope(id, None)
    },
    summon[JsonDecoder[Json]].mapOrFail[MessageMaybe] {
      case obj: Json.Obj =>
        if obj.fields.exists(_._1 == "data") then obj.as[Message]
        else obj.as[MessageMissing]
      case _ => Left("expected a message object")
    }
  )
}

final case class Message(id: MessageId, data: MessageData, inference: Option[InferenceMetadata] = None)
    extends MessageMaybe {
  def agentId: AgentId = data.agentId
  def parentId: Option[MessageId] = data.parentId
  def timestamp: Instant = data.timestamp
  def payload: MessagePayload = data.payload

}

object Message {

  /** Full id/data envelope; decoding verifies its content address, not author permissions or payload visibility. */
  given JsonCodec[Message] = DeriveJsonCodec
    .gen[Message]
    .transformOrFail(
      message => Either.cond(message.id == MessageId.from(message.data), message, "message id does not match data"),
      identity
    )

  def apply(data: MessageData): Message =
    new Message(MessageId.from(data), data)

  export MessagePayload.{Assistant, Context, Directive, Instructions, RagResult, Reasoning, ToolCall, ToolOutput, User}
}

/** Optional provider-supplied purpose of an assistant segment, independent of turn completion. */
enum AssistantPhase derives JsonCodec {
  case Commentary
  case FinalAnswer
}

/** Ordered, provider-neutral context exchanged with a language model. */
sealed trait MessagePayload derives JsonCodec {

  /** Provider-neutral role; the transcript label and provider placement are separate. */
  def role: MessageRole
  def contentStr: String

  /** Binary content is referenced, never embedded in a message. */
  def blobIds: Chunk[BlobId] = Chunk.empty
}

/** The container format of audio supplied to a multimodal model request. */
enum AudioFormat(val wireName: String) {
  case Wav extends AudioFormat("wav")
}

object AudioFormat {
  given JsonCodec[AudioFormat] = JsonCodec.string.transformOrFail(
    value => AudioFormat.values.find(_.wireName == value).toRight("Unsupported audio format"),
    _.wireName
  )
}

object MessagePayload {

  /** Audio content stored separately from the immutable message. */
  final case class AudioAttachment(
      blobId: BlobId,
      format: AudioFormat,
      description: Option[String] = None
  ) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.User
    override def blobIds: Chunk[BlobId] = Chunk(blobId)
    override def contentStr: String =
      s"AudioAttachment(blobId=${blobId.value}, format=${format.wireName}${description.fold("")(value =>
          s", description=$value"
        )})"
    override def toString: String = contentStr
  }

  final case class User(text: String) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.User
    override def contentStr: String = text
  }

  final case class Assistant(text: String, phase: Option[AssistantPhase] = None) extends MessagePayload
      derives JsonCodec {
    override def role: MessageRole = MessageRole.Assistant
    override def contentStr: String = text
  }

  final case class Context(label: String, text: String) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.Context
    // FIXME (untrusted vs trusted source data)
    // - untrusted -> is user role
    // - ??? -> assistant relo -> we need to review
    // - very trusted system context -> is developer role

    override def contentStr: String = s"$label:\n$text"
  }

  /** Legacy retrieval payload retained so persisted conversations remain readable; no runner action produces it. */
  final case class RagResult @deprecated(
    "Use MessagePayload.Context(label, text) for new retrieval results.",
    "2.0.0"
  ) (
      retrieverKey: String,
      documents: Chunk[RagDocument]
  ) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.Context
    override def contentStr: String =
      documents
        .map(document => s"source=${document.source}\n${document.text}")
        .mkString(s"RAG result from $retrieverKey:\n", "\n\n", "")
  }

  object RagResult {
    @deprecated("Use MessagePayload.Context(label, text) for new retrieval results.", "2.0.0")
    def apply(retrieverKey: String, documents: Chunk[RagDocument]): RagResult = new RagResult(retrieverKey, documents)
  }

  final case class Reasoning(summary: Option[String], continuation: ProviderContinuation) extends MessagePayload
      derives JsonCodec {
    override def role: MessageRole = MessageRole.Reasoning
    override def contentStr: String = summary.getOrElse("")
  }

  /** A tool invocation recorded before execution, including host-assigned IDs for non-native calls. */
  final case class ToolCall(call: FunctionCall) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.ToolCall
    override def contentStr: String = call.argumentsJson
  }

  /** A trusted result (including failures) linked to its recorded request by call ID. */
  final case class ToolOutput(output: FunctionCallOutput) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.ToolResult
    override def contentStr: String = output.output
    override def blobIds: Chunk[BlobId] = Chunk.fromIterable(output.artifact.toSeq.flatMap(_.files.map(_.blobId)))
  }

  /** Trusted application guidance, distinct from the current agent's instructions. Only rendering guidance carries a
    * `clientCapabilities` snapshot; general directives keep their text-only persisted form.
    */
  final case class Directive(text: String, clientCapabilities: Option[ClientCapabilities] = None) extends MessagePayload
      derives JsonCodec {
    override def role: MessageRole = MessageRole.Developer
    override def contentStr: String = text
  }

  object Directive {

    /** The text extractor also applies to directives carrying structured rendering guidance. */
    def unapply(directive: Directive): Some[String] = Some(directive.text)

    /** Format replies for this conversation without changing the agent's tool permissions. */
    def fromClientCapabilities(capabilities: ClientCapabilities): Directive = {
      val formats = "Text" +: capabilities.renderingFormats.toVector.sorted
      val snippets = ClientCapabilities.plainTextSnippetKinds.toVector.sorted.mkString(", ")
      Directive(
        s"Use only these rendering formats for replies in this conversation: ${formats.mkString("; ")}. " +
          s"Plain text may include these snippet types: $snippets.",
        Some(capabilities)
      )
    }

    def latestClientCapabilities(newestFirst: Iterator[MessagePayload]): Option[ClientCapabilities] =
      newestFirst.collect { case directive: Directive => directive.clientCapabilities }.flatten.nextOption()

    /** Project rendering guidance without moving it or dropping unrelated directives. */
    def withLatestRendering(ancestry: Seq[MessagePayload]): Seq[MessagePayload] = {
      val latest = ancestry.lastIndexWhere(isRendering)
      if latest < 0 then ancestry
      else
        ancestry.zipWithIndex.collect { case (payload, index) if index == latest || !isRendering(payload) => payload }
    }

    private def isRendering(payload: MessagePayload): Boolean = payload match {
      case directive: Directive => directive.clientCapabilities.nonEmpty
      case _                    => false
    }
  }

  /** Trusted selection metadata. Persisted in ancestry, never sent to a model or accepted as external input. */
  @jsonHint("WorkspaceChanged") // Preserve the serialized tag and existing message IDs.
  final case class Workspace(workspace: WorkspaceContext) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.Workspace
    override def contentStr: String = workspace.toString
  }

  /** The immutable system instruction for this request; it must be the final input item. */
  final case class Instructions(text: String) extends MessagePayload derives JsonCodec {
    override def role: MessageRole = MessageRole.System
    override def contentStr: String = text
  }
}
