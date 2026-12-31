package fmgp.yallmo.orchestration

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.config.{AgentCapabilities, HasAgentCapabilities}
import zio.*
import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.{AgentTask, AgentTurn, ExternalFunctionCall, RunContext, StaticContext}

/** An agent that uses provider-native function calls while leaving execution to [[AgentRunner]]. Ordinary submissions
  * enter through inherited nextManaged; provider rendering still consumes the temporary per-turn RunContext payload
  * snapshot.
  */
final case class NativeFunctionAgent[R <: Agent[Any]](
    id: AgentId,
    model: String,
    options: ProviderGenerateOptions = ProviderGenerateOptions(responseMimeType = None),
    parallelToolCalls: Boolean = false,
    override val capabilities: AgentCapabilities = AgentCapabilities()
) extends AgentInstance[R] {
  override def configuredContext(staticContext: StaticContext[R]): ZIO[R, YallmoError, StaticContext[R]] =
    ZIO.serviceWithZIO[Agent[Any]](provider => ZIO.fromEither(resolveContext(provider, staticContext)))

  override def next(
      task: AgentTask,
      staticContext: StaticContext[R],
      runContext: RunContext
  ): ZIO[R, YallmoError, AgentTurn] =
    ZIO.serviceWithZIO[Agent[Any]] { provider =>
      nextWith(staticContext, runContext, provider.turn, policyFor(provider), Blob.unavailable)
    }

  /** Binds a resolved runtime adapter explicitly rather than requiring a global Agent service.
    *
    * @tparam R1
    *   environment used by the enclosing runner's tools/context, not by this already-initialized adapter
    * @param provider
    *   resolved agent used for every provider-native turn in this program
    */
  def bind[R1](provider: Agent[Any], readBlob: BlobId => IO[YallmoError, Blob] = Blob.unavailable): AgentInstance[R1] =
    new AgentInstance[R1] {
      override val id: AgentId = NativeFunctionAgent.this.id
      override val capabilities: AgentCapabilities = policyFor(provider)
      override def configuredContext(context: StaticContext[R1]): IO[YallmoError, StaticContext[R1]] =
        ZIO.fromEither(resolveContext(provider, context))
      override def next(
          task: AgentTask,
          staticContext: StaticContext[R1],
          runContext: RunContext
      ): ZIO[R1, YallmoError, AgentTurn] =
        nextWith(
          staticContext,
          runContext,
          provider.turn,
          capabilities,
          readBlob
        )
    }

  private def resolveContext[A](
      provider: Agent[Any],
      context: StaticContext[A]
  ): Either[YallmoError, StaticContext[A]] =
    for {
      _ <- capabilities.resolve(id, context)
      _ <- provider match {
        case configured: HasAgentCapabilities => configured.capabilities.resolve(id, context).map(_ => ())
        case _                                => Right(())
      }
      resolved <- policyFor(provider).resolve(id, context)
    } yield resolved

  private def policyFor(provider: Agent[Any]): AgentCapabilities = provider match {
    case configured: HasAgentCapabilities => capabilities.intersect(configured.capabilities)
    case _                                => capabilities
  }

  private def nextWith[R1](
      staticContext: StaticContext[R1],
      runContext: RunContext,
      send: AgentTurnRequest => ZIO[R1, YallmoError, AgentTurnResponse],
      policy: AgentCapabilities,
      readBlob: BlobId => IO[YallmoError, Blob]
  ): ZIO[R1, YallmoError, AgentTurn] =
    ZIO.suspendSucceed {
      val context = policy.restrict(staticContext)
      val request = AgentTurnRequest(
        model = model,
        input = NativeFunctionAgent.input(runContext, context),
        tools = context.functions,
        skills = context.skills,
        toolGroups = context.tools,
        parallelToolCalls = parallelToolCalls,
        options = options,
        executionId = runContext.executionId,
        cacheKey = runContext.cacheKey
      )
      send(AgentProviderInput.prepare(policy.filterRequest(request), readBlob))
        .mapError(error => YallmoError.AgentExecutionFailed(id, error.getMessage, error))
        .flatMap { response =>
          val toolCalls = response.output.collect { case MessagePayload.ToolCall(call) => call }
          val text = response.output.collect {
            case MessagePayload.Assistant(value, phase) if !phase.contains(AssistantPhase.Commentary) => value
          }.mkString
          if response.stopReason == LlmStopReason.Length || response.stopReason == LlmStopReason.ContentFilter then
            InferenceMetadata.logUnstored(response.inference) *>
              ZIO.fail(YallmoError.InvalidAgentDecision("Provider returned incomplete or filtered output"))
          else if toolCalls.nonEmpty then
            ZIO.succeed(
              AgentTurn(
                response.output,
                AgentDecision.Actions(
                  toolCalls.map(call =>
                    LlmAction.CallExternalFunction(ExternalFunctionCall(call.name, call.argumentsJson, Some(call.id)))
                  )
                ),
                response.inference,
                response.blobs
              )
            )
          else
            ZIO
              .fromOption(Option.when(text.trim.nonEmpty)(text))
              .orElseFail(
                YallmoError.InvalidAgentDecision("provider returned neither final text nor function calls")
              )
              .tapError(_ => InferenceMetadata.logUnstored(response.inference))
              .map(text =>
                AgentTurn(
                  response.output,
                  AgentDecision.FinalAnswer(text),
                  response.inference,
                  response.blobs
                )
              )
        }
    }
}

object NativeFunctionAgent {
  private def instructions(staticContext: StaticContext[?]): String =
    staticContext.systemPrompt

  private def input(runContext: RunContext, staticContext: StaticContext[?]): Seq[MessagePayload] =
    runContext.messages.flatMap {
      case payload: MessagePayload.AudioAttachment           => Chunk(payload)
      case payload: MessagePayload.User                      => Chunk(payload)
      case payload: MessagePayload.Assistant                 => Chunk(payload)
      case payload: MessagePayload.ToolCall                  => Chunk(payload)
      case payload: MessagePayload.ToolOutput                => Chunk(payload)
      case payload: MessagePayload.Reasoning                 => Chunk(payload)
      case MessagePayload.RagResult(retrieverKey, documents) =>
        val rendered = documents.map(document => s"source=${document.source}\n${document.text}").mkString("\n\n")
        Chunk(MessagePayload.Context(s"RAG result from $retrieverKey", rendered))
      case payload: MessagePayload.Context   => Chunk(payload)
      case payload: MessagePayload.Directive => Chunk(payload)
      // Only the active agent supplies this request's instructions, even after an agent switch.
      case _: MessagePayload.Instructions | _: MessagePayload.Workspace => Chunk.empty
    } :+ MessagePayload.Instructions(instructions(staticContext))

}
