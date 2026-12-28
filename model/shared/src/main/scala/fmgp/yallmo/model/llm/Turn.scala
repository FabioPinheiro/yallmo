package fmgp.yallmo.model.llm

import fmgp.yallmo.model.{
  Blob,
  BlobId,
  MessagePayload,
  ToolExchanges,
  YallmoError,
  ExecutionId,
  InferenceMetadata,
  CacheKey,
  TurnId
}
import fmgp.yallmo.tool.{FunctionToolDefinition, SkillsToolDefinition}
import fmgp.yallmo.skill.Skill
import zio.*
import fmgp.yallmo.orchestration.config.ProviderId
import fmgp.yallmo.tool.ToolDefinition

/** Provider-neutral stop reason for a completed model turn. */
enum LlmStopReason {
  case Stop
  case ToolUse
  case Length
  case ContentFilter
  case Unknown(value: String)
}

/** One fully assembled model request. Adapters may read referenced blobs but do not execute tools. `readBlob` is a
  * request-local read-only dependency, not serialized content. Orchestrator supplies its Storage reader.
  *
  * [[tools]] lists the functions the model may call; an empty list requests a text-only response. When functions are
  * exposed, the model may either answer directly or call an exposed function.
  *
  * TODO REVIEW the readBlob should be a ZStream
  */
final case class AgentTurnRequest(
    model: String,
    input: Seq[MessagePayload],
    tools: Chunk[FunctionToolDefinition] = Chunk.empty,
    parallelToolCalls: Boolean = false,
    options: ProviderGenerateOptions = ProviderGenerateOptions(),
    readBlob: BlobId => IO[YallmoError, Blob] = Blob.unavailable,
    // Host-only membership catalog, never projected into provider JSON.
    toolGroups: Chunk[ToolDefinition] = Chunk.empty,
    // Host-only catalog; never serialize Skill objects. Only metadata is projected after all policy filtering.
    skills: Seq[Skill] = Seq.empty,
    // Host-only correlation, never projected into provider JSON or retained by cached adapters as current state.
    executionId: Option[ExecutionId] = None,
    providerId: Option[ProviderId] = None,
    // Host-selected cache grouping, serialized only by compatible provider mappers.
    cacheKey: Option[CacheKey] = None,
    // Host-only turn identity. New requests get a fresh ID; copies preserve it. Never projected into provider JSON.
    turnId: TurnId = TurnId.fresh
) {

  /** Pure final-input projection, including for requests rebuilt from raw managed history. */
  def modelInput: Seq[MessagePayload] = {
    val catalog = SkillsToolDefinition.renderCatalog(skills, tools)
    val visible = MessagePayload.Directive
      .withLatestRendering(input)
      .filterNot(_.isInstanceOf[MessagePayload.Workspace])
    visible.lastOption match {
      case Some(MessagePayload.Instructions(text)) if catalog.nonEmpty =>
        visible.dropRight(1) :+ MessagePayload.Instructions(s"$text\n\n$catalog")
      case _ => visible
    }
  }

  def validate: Either[String, AgentTurnRequest] =
    val duplicateToolNames =
      tools.map(_.name).groupBy(identity).collect { case (name, names) if names.size > 1 => name }
    for {
      _ <- Either.cond(model.trim.nonEmpty, (), "model must not be blank")
      _ <- input.lastOption match {
        case Some(MessagePayload.Instructions(text)) if text.trim.nonEmpty => Right(())
        case Some(MessagePayload.Instructions(_))                          => Left("instructions must not be blank")
        case _ => Left("the final input item must be instructions")
      }
      _ <- Either.cond(
        duplicateToolNames.isEmpty,
        (),
        s"duplicate function tools: ${duplicateToolNames.mkString(", ")}"
      )
      _ <- tools.foldLeft[Either[String, Unit]](Right(()))((result, tool) =>
        result.flatMap(_ => tool.validate.map(_ => ()))
      )
      _ <- ToolExchanges.validatePayloads(input.iterator).left.map(_.reason)
      _ <- options.validate
    } yield this
}

/** One parsed response. [[output]] preserves response ordering; generated [[blobs]] must be persisted before output. */
final case class AgentTurnResponse(
    output: Chunk[MessagePayload],
    stopReason: LlmStopReason,
    responseId: Option[String] = None,
    inference: Option[InferenceMetadata] = None,
    blobs: Chunk[Blob] = Chunk.empty
)
