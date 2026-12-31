package fmgp.yallmo.orchestration

import fmgp.yallmo.fs.FsRead
import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.config.{ConfiguredAgentSettings, ProviderId}
import fmgp.yallmo.tool.{FunctionKey, ToolDefinition}
import zio.*

/** One immutable configured generation: program, effective policy/context and its bound implementations travel
  * together, including the run budget captured when this generation was resolved.
  */
final case class ResolvedAgent private[orchestration] (
    program: AgentInstance[Any],
    context: StaticContext[Any],
    functions: Chunk[AgentFunction[RunContext]],
    adapter: Agent[Any],
    filesystem: Option[FsRead],
    providerId: Option[ProviderId],
    settings: Option[ConfiguredAgentSettings],
    budget: AgentBudget = AgentBudget.default
) {

  /** Bind runtime-owned conversation operations without changing the configured policy or widening its functions. */
  def bindFunctions(
      transform: AgentFunction[RunContext] => AgentFunction[RunContext],
      promptSnapshot: Option[String] = None
  ): ResolvedAgent = copy(
    context = promptSnapshot.fold(context)(text => context.copy(systemPrompt = systemPrompt + "\n\n" + text)),
    functions = functions.map(transform)
  )

  /** Narrow one caller's selection, removing the implementation as well as its advertised definition. */
  def withoutFunction(key: FunctionKey): ResolvedAgent = {
    val permitted = context.functions.filterNot(_.name == key)
    copy(
      context = context.copy(functions = permitted, tools = ToolDefinition.available(context.tools, permitted)),
      functions = functions.filterNot(_.definition.name == key)
    )
  }

  def tools: Chunk[AgentTool[RunContext]] = AgentTool.group(context.tools, functions)
  def id: AgentId = program.id
  def systemPrompt: String = context.systemPrompt
}

/** One provider-free text or audio turn; also denies direct tool invocations, which do not call next. */
object ProviderFreeAgentProgram {
  def apply(
      adapter: Agent[Any],
      policy: fmgp.yallmo.orchestration.config.AgentCapabilities,
      readBlob: BlobId => IO[YallmoError, Blob]
  ): AgentInstance[Any] = new AgentInstance[Any] {
    val id: AgentId = adapter.id
    override val capabilities = policy.copy(tools = Some(Set.empty))
    def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
      for {
        response <- adapter.turn(
          AgentProviderInput.prepare(
            fmgp.yallmo.model.llm.AgentTurnRequest(
              model = "",
              input = current.messages.filterNot(_.isInstanceOf[MessagePayload.Workspace])
            ),
            readBlob
          )
        )
        text = response.output.collect { case MessagePayload.Assistant(value, _) => value }.mkString
        audioOnly = response.output.nonEmpty && response.output.forall(_.isInstanceOf[MessagePayload.AudioAttachment])
        textOnly = text.trim.nonEmpty && response.output.forall(_.isInstanceOf[MessagePayload.Assistant])
        _ <- ZIO
          .fail(YallmoError.InvalidAgentDecision(s"Agent '${AgentId.value(id)}' must return non-blank text or audio"))
          .unless(textOnly || audioOnly)
      } yield AgentTurn(response.output, AgentDecision.FinalAnswer(text), response.inference, response.blobs)
  }
}
