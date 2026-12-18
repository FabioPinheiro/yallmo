package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.{FunctionCall, FunctionCallId, FunctionGenericOutput, FunctionKey, FunctionToolDefinition}

import RunnerTestSupport.*

import fmgp.yallmo.model.*
import munit.ZSuite
import zio.*
final class AgentInvocationSuite extends ZSuite {
  private val id = AgentId("recipient")
  private val call = FunctionCall(
    FunctionCallId.unsafe("direct-call"),
    FunctionKey.unsafe("echo"),
    "{}",
    workspace = WorkspaceContext.Here
  )

  private def agent: AgentInstance[Any] = new AgentInstance[Any] {
    val id: AgentId = AgentInvocationSuite.this.id
    def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
      ZIO.succeed(AgentTurn(Some(Message.Assistant("handled")), AgentDecision.FinalAnswer("handled")))
  }

  testZ("historical calls and supplied ToolOutput data do not execute tools") {
    for {
      calls <- Ref.make(0)
      tool = new AgentFunction[Any] {
        val definition = FunctionToolDefinition(FunctionKey.unsafe("echo"), "test")
        def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
          calls.update(_ + 1).as(ExternalFunctionResult("output"))
      }
      runner = new AgentRunner[Any](Map(FunctionKey.unsafe("echo") -> tool))
      context = StaticContext[Any]("", functions = Chunk(tool.definition))
      _ <- runner.runWithContext(
        agent,
        AgentTask("continue"),
        context,
        RunContext(Chunk(Message.ToolCall(call)), executionId = None)
      )
      reply <- runner
        .invocation(agent, context)
        .invoke(
          Message.ToolOutput(FunctionGenericOutput(call.id, call.name, "data", workspace = WorkspaceContext.Here))
        )
      count <- calls.get
    } yield {
      assertEquals(count, 0)
      assertEquals(reply, InvocationOutput(Message.Assistant("handled")))
    }
  }

  testZ("invoke returns the model payload and its optional inference metadata together") {
    val inference = InferenceMetadata(
      TurnId.fresh,
      ExecutionId.fresh,
      None,
      "fixture-model",
      Some(ModelUsage(inputTokens = Some(12L), outputTokens = Some(3L)))
    )
    val measured = new AgentInstance[Any] {
      val id: AgentId = AgentInvocationSuite.this.id
      def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
        ZIO.succeed(
          AgentTurn(
            Seq(Message.Assistant("measured")),
            AgentDecision.FinalAnswer("measured"),
            Some(inference)
          )
        )
    }
    new AgentRunner[Any](Map.empty)
      .invocation(measured, StaticContext[Any]("Test"))
      .invoke(Message.User("hello"))
      .map(output => assertEquals(output, InvocationOutput(Message.Assistant("measured"), Some(inference))))
  }

  testZ("invoke returns explicit tool output without inference metadata") {
    for {
      calls <- Ref.make(0)
      tool = new AgentFunction[Any] {
        val definition = FunctionToolDefinition(call.name, "test")
        def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
          calls.update(_ + 1).as(ExternalFunctionResult("tool output"))
      }
      output <- new AgentRunner[Any](Map(call.name -> tool))
        .invocation(agent, StaticContext[Any]("Test", functions = Chunk(tool.definition)))
        .invoke(Message.ToolCall(call))
      count <- calls.get
    } yield {
      assertEquals(count, 1)
      assertEquals(
        output,
        InvocationOutput(
          Message.ToolOutput(
            FunctionGenericOutput(call.id, call.name, "tool output", workspace = WorkspaceContext.Here)
          )
        )
      )
    }
  }

  testZ("a direct call is bounded and interrupts its tool without asking the agent for a turn") {
    for {
      cancelled <- Ref.make(false)
      tool = new AgentFunction[Any] {
        val definition = FunctionToolDefinition(FunctionKey.unsafe("echo"), "test")
        def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
          ZIO.never.onInterrupt(cancelled.set(true))
      }
      neverInfer = new AgentInstance[Any] {
        val id: AgentId = AgentInvocationSuite.this.id
        def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
          ZIO.dieMessage("Direct tools must not invoke the agent")
      }
      runner = new AgentRunner[Any](Map(FunctionKey.unsafe("echo") -> tool))
      context = StaticContext[Any]("", functions = Chunk(tool.definition))
      result <- runner
        .invocation(neverInfer, context, AgentBudget(1, 1, 50.millis))
        .invoke(Message.ToolCall(call))
        .either
      interrupted <- cancelled.get
    } yield {
      assertEquals(result, Left(YallmoError.AgentTimedOut(50.millis)))
      assert(interrupted)
    }
  }

  testZ("invalid budgets prevent direct execution") {
    for {
      runner = new AgentRunner[Any](Map.empty)
      result <- runner
        .invocation(agent, StaticContext[Any](""), AgentBudget(1, 0, 1.second))
        .invoke(Message.ToolCall(call))
        .either
    } yield assert(result.left.toOption.exists(_.isInstanceOf[YallmoError.InvalidAgentBudget]))
  }

}
