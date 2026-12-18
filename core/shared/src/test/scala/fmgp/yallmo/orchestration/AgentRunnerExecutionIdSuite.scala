package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.tool.*
import munit.ZSuite
import zio.*
import RunnerTestSupport.*

final class AgentRunnerExecutionIdSuite extends ZSuite {
  private val id = AgentId("identity-probe")
  private val key = FunctionKey.unsafe("probe")
  private def call(label: String) =
    FunctionCall(FunctionCallId.unsafe(label), key, "{}", workspace = WorkspaceContext.Here)

  testZ("model turns, refreshed tools, continuations and final snapshot retain execution identity and cache key") {
    for {
      requests <- Ref.make(Chunk.empty[AgentTurnRequest])
      contexts <- Ref.make(Chunk.empty[RunContext])
      provider = new Agent[Any] {
        val id: AgentId = AgentRunnerExecutionIdSuite.this.id
        def turn(request: AgentTurnRequest) = requests.updateAndGet(_ :+ request).map { seen =>
          AgentTurnResponse(
            if seen.size == 1 then
              Chunk(MessagePayload.ToolCall(call("first")), MessagePayload.ToolCall(call("second")))
            else Chunk(MessagePayload.Assistant("done")),
            LlmStopReason.Stop
          )
        }
      }
      tool = new AgentFunction[RunContext] {
        val definition = FunctionToolDefinition(key, "Record the current context")
        def execute(call: ExternalFunctionCall) =
          ZIO.serviceWithZIO[RunContext](current => contexts.update(_ :+ current)).as(ExternalFunctionResult("result"))
      }
      native = NativeFunctionAgent[Agent[Any]](id, "fake-model").bind[Any](provider)
      // Exercise the copy-based continuation helper on both managed turns, too.
      program = AgentContinuations.withCurrentContinuations(native, start = 1)
      runner = new AgentRunner[Any](Map(key -> tool))
      context = StaticContext[Any]("Test", functions = Chunk(tool.definition))
      cacheKey = CacheKey.fromSession(SessionId.unsafe("key-probe"))
      result <- runner.runWithContext(
        program,
        AgentTask("use probe"),
        context,
        RunContext(executionId = None, cacheKey = Some(cacheKey))
      )
      seen <- requests.get
      tools <- contexts.get
    } yield {
      assertEquals(seen.size, 2)
      assertEquals(seen.map(_.cacheKey), Chunk(Some(cacheKey), Some(cacheKey)))
      assertEquals(tools.map(_.cacheKey), Chunk(Some(cacheKey), Some(cacheKey)))
      assertEquals(result.runContext.cacheKey, Some(cacheKey))
      assertEquals(tools.size, 2)
      val executionId = result.runContext.executionId
      assert(executionId.nonEmpty)
      assertEquals(seen.map(_.executionId), Chunk(executionId, executionId))
      assertEquals(tools.map(_.executionId), Chunk(executionId, executionId))
      assertEquals(tools.head.messages.count(_.isInstanceOf[MessagePayload.ToolOutput]), 0)
      assertEquals(tools.last.messages.count(_.isInstanceOf[MessagePayload.ToolOutput]), 1)
      assertEquals(result.runContext.messages.count(_.isInstanceOf[MessagePayload.ToolOutput]), 2)
    }
  }

  testZ("single-message tools and model invocations receive present request-local execution IDs") {
    for {
      tools <- Ref.make(Chunk.empty[RunContext])
      models <- Ref.make(Chunk.empty[RunContext])
      tool = new AgentFunction[RunContext] {
        val definition = FunctionToolDefinition(key, "Record the current context")
        def execute(call: ExternalFunctionCall) =
          ZIO.serviceWithZIO[RunContext](current => tools.update(_ :+ current)).as(ExternalFunctionResult("result"))
      }
      program = new AgentInstance[Any] {
        val id: AgentId = AgentRunnerExecutionIdSuite.this.id
        def next(task: AgentTask, context: StaticContext[Any], current: RunContext) =
          models
            .update(_ :+ current)
            .as(AgentTurn(Some(MessagePayload.Assistant("done")), AgentDecision.FinalAnswer("done")))
      }
      invocation = new AgentRunner[Any](Map(key -> tool))
        .invocation(program, StaticContext[Any]("Test", functions = Chunk(tool.definition)))
      _ <- invocation.invoke(MessagePayload.ToolCall(call("direct-first")))
      _ <- invocation.invoke(MessagePayload.ToolCall(call("direct-second")))
      _ <- invocation.invoke(MessagePayload.User("hello"))
      toolContexts <- tools.get
      modelContexts <- models.get
    } yield {
      val all = toolContexts ++ modelContexts
      assertEquals(all.size, 3)
      assert(all.forall(_.executionId.nonEmpty))
      assert(all.forall(_.cacheKey.isEmpty))
      assertEquals(all.map(_.executionId).distinct.size, 3)
      assertEquals(toolContexts.head.messages, Seq(MessagePayload.ToolCall(call("direct-first"))))
      assertEquals(modelContexts.head.messages, Seq(MessagePayload.User("hello")))
    }
  }
}
