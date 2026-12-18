package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.config.{ConfigDocument, ConfigService}
import fmgp.yallmo.tool.{FunctionKey, FunctionToolDefinition, ToolDefinition, ToolKey}
import java.nio.file.Path
import munit.FunSuite
import zio.*
import zio.http.Client

final class ConfiguredBudgetSuite extends FunSuite {
  private val assistant = AgentId("assistant")
  private val user = AgentId("human")
  private val session = SessionId.unsafe("budget-test")
  private val key = FunctionKey.unsafe("probe")

  private def catalog(budget: String, neverFinishTool: Boolean = false): Task[AgentCatalog[Any]] = {
    val yaml = s"""agents:
  assistant:
    agentType: OAIAgent
    providerIds: [local]
    budget: $budget
    config:
      model: test
      systemPrompt: Test
providers:
  local:
    providerType: OAI
    endpoint: http://localhost:1/v1
"""
    val tool = new AgentFunction[Any] {
      val definition = FunctionToolDefinition(key, "Probe")
      def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
        if neverFinishTool then ZIO.never else ZIO.succeed(ExternalFunctionResult("ok"))
    }
    for {
      document <- ZIO.fromEither(ConfigDocument.parse(Path.of("test.yaml"), yaml))
      catalog <- AgentCatalog
        .make(
          ConfigService.fixed(document.config),
          Chunk.empty[Agent[Any]],
          context =
            StaticContext[Any]("Test", tools = Chunk(ToolDefinition(ToolKey.unsafe("probe"), Set(tool.definition)))),
          functionsFor = _ => Chunk(tool)
        )
        .provide(Client.default)
    } yield catalog
  }

  private def program(neverFinish: Boolean = false): AgentInstance[Any] = new AgentInstance[Any] {
    val id: AgentId = assistant
    def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
      if neverFinish then ZIO.never
      else
        ZIO.succeed(
          AgentTurn(
            None,
            AgentDecision.Actions(
              Chunk(LlmAction.CallExternalFunction(ExternalFunctionCall(key, "{}")))
            )
          )
        )
  }

  test("YAML budgets travel with cached resolved generations") {
    run {
      for {
        instances <- catalog("{maxTurns: 7, maxActions: 9, timeoutSeconds: 15}")
        binding <- instances.resolve(assistant)
        cached <- instances.resolve(assistant)
      } yield {
        assertEquals(binding.budget, AgentBudget(7, 9, 15.seconds))
        assert(binding eq cached)
      }
    }
  }

  test("configured execution enforces YAML turn and action limits") {
    for (budget, expected) <- Seq(
        "{maxTurns: 2, maxActions: 8}" -> YallmoError.TurnLimitExceeded(2),
        "{maxTurns: 8, maxActions: 1}" -> YallmoError.ActionLimitExceeded(1)
      )
    do
      run {
        for {
          instances <- catalog(budget)
          binding <- instances.resolve(assistant)
          _ <- instances.registerUser(user)
          orchestrator <- OrchestratorLive.inMemory(instances)
          _ <- orchestrator.createSession(session, Chunk(user, assistant))
          outcome <- orchestrator
            .submit(session, user, AgentTask("loop"), AgentRunner.execution(binding, _ => program()))
            .either
            .timeoutFail(new AssertionError("Configured limit was not enforced"))(5.seconds)
        } yield assertEquals(outcome.left.toOption.map(_.error), Some(expected))
      }
  }

  test("configured loop and direct tool invocation both enforce the YAML timeout") {
    run {
      for {
        instances <- catalog("{timeoutSeconds: 1}", neverFinishTool = true)
        binding <- instances.resolve(assistant)
        _ <- instances.registerUser(user)
        orchestrator <- OrchestratorLive.inMemory(instances)
        _ <- orchestrator.createSession(session, Chunk(user, assistant))
        loop <- orchestrator
          .submit(session, user, AgentTask("wait"), AgentRunner.execution(binding, _ => program(neverFinish = true)))
          .either
          .timeoutFail(new AssertionError("Configured loop timeout was not enforced"))(5.seconds)
        direct <- AgentRunner
          .invocation(binding)
          .invoke(
            MessagePayload.ToolCall(
              fmgp.yallmo.tool.FunctionCall(
                fmgp.yallmo.tool.FunctionCallId.unsafe("direct"),
                key,
                "{}",
                workspace = WorkspaceContext.Here
              )
            )
          )
          .either
          .timeoutFail(new AssertionError("Configured invocation timeout was not enforced"))(5.seconds)
      } yield {
        assertEquals(loop.left.toOption.map(_.error), Some(YallmoError.AgentTimedOut(1.second)))
        assertEquals(direct, Left(YallmoError.AgentTimedOut(1.second)))
      }
    }
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
