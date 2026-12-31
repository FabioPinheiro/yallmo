package fmgp.yallmo.orchestration

import fmgp.yallmo.model.MessagePayload.AudioAttachment
import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.tool.{BloodCodeOutput, SkillsToolDefinition}
import fmgp.yallmo.orchestration.config.AgentCapabilities
import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, LlmProvider, ProviderGenerateOptions}
import zio.*
import fmgp.yallmo.orchestration.{AgentDecision, AgentTask, AgentTurn, RunContext, StaticContext}

/** The two text values sent to a text-generation provider for one agent turn.
  *
  * TODO rename to ModelTextPromt
  */
final case class AgentPrompt(
    systemInstruction: String,
    prompt: String
)

/** A participant in an agent run.
  *
  * An agent proposes a decision; it never executes tools itself. Those side effects belong to [[AgentRunner]].
  */
trait AgentInstance[R] {
  def id: AgentId

  def capabilities: AgentCapabilities = AgentCapabilities()

  /** Called before any extension or action; native programs also resolve their bound adapter's policy here. */
  def configuredContext(staticContext: StaticContext[R]): ZIO[R, YallmoError, StaticContext[R]] =
    ZIO.fromEither(capabilities.resolve(id, staticContext))

  /** Ordinary orchestrated execution only. Programs can inspect stable accepted/generated Message identities here.
    * Invocation uses next with temporary input, not a managed multi-turn history. RunContext is a fresh per-turn
    * payload snapshot; generated messages are accepted only through runner decisions, not through this read capability.
    */
  def nextManaged(
      task: AgentTask,
      staticContext: StaticContext[R],
      runContext: RunContext,
      @scala.annotation.unused history: ManagedHistory
  ): ZIO[R, YallmoError, AgentTurn] = next(task, staticContext, runContext)

  def next(
      task: AgentTask,
      staticContext: StaticContext[R],
      runContext: RunContext
  ): ZIO[R, YallmoError, AgentTurn]

}

private[orchestration] object AgentProviderInput {

  /** A provider gets tool result text and audio dependencies, not browser-build files or blob references. */
  def prepare(request: AgentTurnRequest, readBlob: BlobId => IO[YallmoError, Blob]): AgentTurnRequest = {
    val audio = request.input.collect { case attachment: AudioAttachment => attachment.blobId }.toSet
    request.copy(
      input = request.input.map {
        case MessagePayload.ToolOutput(output: BloodCodeOutput) =>
          MessagePayload.ToolOutput(output.copy(artifact = None))
        case payload => payload
      },
      readBlob = id => if audio.contains(id) then readBlob(id) else Blob.unavailable(id)
    )
  }
}

/** Decodes one text-model response into the next trusted orchestration decision.
  *
  * A production decoder can use structured JSON output or provider-native function calls. Keeping it separate from the
  * agent makes provider protocol parsing testable and prevents the runtime from executing unparsed model text.
  */
trait AgentDecisionCodec {
  def instructions: String

  def decode(response: String, staticContext: StaticContext[?]): IO[YallmoError, AgentDecision]
}

/** An LLM-backed agent whose model response is decoded into an [[AgentDecision]]. */
final case class LlmDecisionAgent(
    id: AgentId,
    decisionCodec: AgentDecisionCodec,
    options: ProviderGenerateOptions = ProviderGenerateOptions.fast,
    model: Option[String] = None
) extends AgentInstance[LlmProvider] {

  override def next(
      task: AgentTask,
      staticContext: StaticContext[LlmProvider],
      runContext: RunContext
  ): ZIO[LlmProvider, YallmoError, AgentTurn] =
    for {
      agentPrompt <- LlmDecisionAgent.renderPrompt(task, staticContext, runContext, decisionCodec)
      turn <- ZIO
        .serviceWithZIO[LlmProvider](
          _.inferenceWithText(
            agentPrompt.prompt,
            options.copy(systemInstruction = Some(agentPrompt.systemInstruction)),
            model
          )
        )
        .mapError(error => YallmoError.AgentExecutionFailed(id, error.getMessage, error))
        .flatMap(response =>
          decisionCodec.decode(response, staticContext).map(AgentTurn(Some(MessagePayload.Assistant(response)), _))
        )
    } yield turn
}

object LlmDecisionAgent {
  private[orchestration] def renderPrompt(
      task: AgentTask,
      staticContext: StaticContext[?],
      runContext: RunContext,
      decisionCodec: AgentDecisionCodec
  ): UIO[AgentPrompt] =
    renderTask(task, staticContext, runContext).map(prompt =>
      AgentPrompt(systemInstruction(staticContext, decisionCodec), prompt)
    )

  private[orchestration] def systemInstruction(
      staticContext: StaticContext[?],
      decisionCodec: AgentDecisionCodec
  ): String =
    Chunk(
      staticContext.systemPrompt,
      SkillsToolDefinition.renderCatalog(staticContext.skills, staticContext.functions),
      decisionCodec.instructions
    ).filter(_.nonEmpty).mkString("\n\n")

  private[orchestration] def renderTask(
      task: AgentTask,
      staticContext: StaticContext[?],
      runContext: RunContext
  ): UIO[String] =
    for {
      history <- ZIO.foreach(runContext.messages.filterNot(_.isInstanceOf[MessagePayload.Workspace])) {
        case _: AudioAttachment =>
          val message = "SYSTEM ERROR: decision agents do not support audio input"
          ZIO.logError(message).as(message)
        case MessagePayload.User(text)                         => ZIO.succeed(s"User: $text")
        case MessagePayload.Assistant(text, _)                 => ZIO.succeed(s"Assistant: $text")
        case MessagePayload.RagResult(retrieverKey, documents) =>
          ZIO.succeed {
            val renderedDocuments = documents
              .map { document =>
                val score = document.score.fold("")(value => s", score=$value")
                s"id=${document.id}, source=${document.source}$score\n${document.text}"
              }
              .mkString("\n\n")
            s"RAG result from $retrieverKey:\n$renderedDocuments"
          }
        case MessagePayload.ToolCall(call) =>
          ZIO.succeed(s"Function call ${call.name}: ${call.argumentsJson}")
        case MessagePayload.ToolOutput(output) =>
          ZIO.succeed(s"Function output from ${output.name}:\n${output.output}")
        case MessagePayload.Reasoning(summary, _) =>
          ZIO.succeed(s"Reasoning: ${summary.getOrElse("<provider continuation>")}")
        case MessagePayload.Context(label, text) => ZIO.succeed(s"$label:\n$text")
        case MessagePayload.Directive(text)      => ZIO.succeed(s"Developer: $text")
        case MessagePayload.Instructions(text)   => ZIO.succeed(s"Instructions: $text")
        case _: MessagePayload.Workspace         => ZIO.succeed("")
      }
      capabilities = Chunk(
        staticContext.functions
          .map(function => s"Function: ${function.name} — ${function.description}")
          .mkString("\n")
      ).filter(_.nonEmpty)
    } yield (capabilities ++ history :+ s"Task: ${task.prompt}").mkString("\n\n")
}
