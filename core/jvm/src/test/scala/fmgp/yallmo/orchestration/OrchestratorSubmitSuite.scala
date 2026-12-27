package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.{FunctionKey, FunctionToolDefinition}

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse}
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*
import munit.FunSuite
import zio.*

final class OrchestratorSubmitSuite extends FunSuite {
  test("the core orchestrator flushes the prompt before execution and persists only the response delta") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId, assistantId))
          _ <- orchestrator.append(sessionId, userId, Chunk(MessagePayload.User("earlier")))
          _ <- orchestrator.append(sessionId, assistantId, Chunk(MessagePayload.Assistant("previous answer")))
          expected = Chunk(
            MessagePayload.User("earlier"),
            MessagePayload.Assistant("previous answer"),
            MessagePayload.User("now")
          )
          program = new AgentInstance[Any] {
            override val id: AgentId = assistantId
            override def configuredContext(context: StaticContext[Any]): IO[YallmoError, StaticContext[Any]] =
              ZIO.succeed {
                assertEquals(Files.readAllLines(root.resolve("objects.jsonl")).size(), 3)
                context
              }
            override def next(
                task: AgentTask,
                context: StaticContext[Any],
                current: RunContext
            ): IO[YallmoError, AgentTurn] =
              ZIO.succeed {
                assertEquals(current.messages, expected)
                AgentTurn(Some(MessagePayload.Assistant("answer")), AgentDecision.FinalAnswer("answer"))
              }
          }
          turn <- orchestrator.submit(sessionId, userId, AgentTask("now"), runner.execution(program, context))
          reopened <- open(root)
          stored <- reopened.loadSession(sessionId)
        } yield {
          assertEquals(turn.session, stored)
          assertEquals(stored.messages.map(_.payload), expected :+ MessagePayload.Assistant("answer"))
          assertEquals(stored.messages.map(_.agentId), Chunk(userId, assistantId, userId, assistantId))
          assertEquals(turn.newMessages, Chunk(MessagePayload.User("now"), MessagePayload.Assistant("answer")))
          assertEquals(Files.readAllLines(root.resolve("objects.jsonl")).size(), 4)
        }
      }
    }
  }

  test("a real runner timeout leaves the accepted prompt available in the error and on disk") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          execution = runner.execution(program(_ => ZIO.never), context, AgentBudget.default.copy(timeout = 25.millis))
          failed <- orchestrator.submit(sessionId, userId, AgentTask("keep me"), execution).either
          reopened <- open(root)
          stored <- reopened.loadSession(sessionId)
        } yield {
          val failure = failed.swap.toOption.get
          assert(failure.error.isInstanceOf[YallmoError.AgentTimedOut])
          assertEquals(failure.acceptedSession, Some(stored))
          assertEquals(stored.messages.map(_.payload), Chunk(MessagePayload.User("keep me")))
          assertEquals(stored.agentIds, Chunk(userId))
        }
      }
    }
  }

  test("a failed prompt write prevents the agent loop from starting") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          called <- Ref.make(false)
          _ <- ZIO.attempt {
            Files.delete(root.resolve("objects.jsonl"))
            Files.createDirectory(root.resolve("objects.jsonl"))
          }
          execution = runner.execution(program(_ => called.set(true).as(answer)), context)
          failed <- orchestrator.submit(sessionId, userId, AgentTask("cannot save"), execution).either
          wasCalled <- called.get
        } yield {
          assert(!wasCalled)
          assertEquals(failed.swap.toOption.get.acceptedSession, None)
          assert(failed.swap.toOption.get.error.isInstanceOf[YallmoError.StorageFailed])
        }
      }
    }
  }

  test("interrupting execution does not remove the prompt that the orchestrator already saved") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          started <- Promise.make[Nothing, Unit]
          execution = runner.execution(program(_ => started.succeed(()) *> ZIO.never), context)
          fiber <- orchestrator.submit(sessionId, userId, AgentTask("cancelled"), execution).fork
          _ <- started.await
          _ <- fiber.interrupt
          stored <- orchestrator.loadSession(sessionId)
        } yield assertEquals(stored.messages.map(_.payload), Chunk(MessagePayload.User("cancelled")))
      }
    }
  }

  test("unregistered execution is rejected before accepting the prompt") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          invalid = new AgentExecution[Any] {
            override val agentId: AgentId = AgentId("unknown")
            override private[orchestration] def run(
                task: AgentTask,
                history: ManagedHistory,
                cacheKey: Option[fmgp.yallmo.model.CacheKey]
            ): IO[YallmoError, AgentTurnResult] =
              ZIO.dieMessage("Unknown execution must not run")
          }
          failed <- orchestrator.submit(sessionId, userId, AgentTask("reject"), invalid).either
          stored <- orchestrator.loadSession(sessionId)
        } yield {
          assertEquals(failed, Left(SessionSubmitFailure(YallmoError.UnknownAgent(AgentId("unknown")), None)))
          assertEquals(stored.messages, Chunk.empty)
        }
      }
    }
  }

  test("a registered user cannot execute a turn or accept a prompt as an assistant") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          invalid = new AgentExecution[Any] {
            override val agentId: AgentId = userId
            override private[orchestration] def run(
                task: AgentTask,
                history: ManagedHistory,
                cacheKey: Option[fmgp.yallmo.model.CacheKey]
            ): IO[YallmoError, AgentTurnResult] =
              ZIO.dieMessage("A user has no executable agent")
          }
          failed <- orchestrator.submit(sessionId, userId, AgentTask("reject"), invalid).either
          stored <- orchestrator.loadSession(sessionId)
        } yield {
          assertEquals(failed, Left(SessionSubmitFailure(YallmoError.UnknownAgent(userId), None)))
          assertEquals(stored.messages, Chunk.empty)
        }
      }
    }
  }

  test("an execution cannot change its response author") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          invalid = new AgentExecution[Any] {
            override val agentId: AgentId = assistantId
            override private[orchestration] def run(
                task: AgentTask,
                history: ManagedHistory,
                cacheKey: Option[fmgp.yallmo.model.CacheKey]
            ): IO[YallmoError, AgentTurnResult] =
              ZIO.succeed(AgentTurnResult(AgentResult(userId, "bad"), RunContext(executionId = None)))
          }
          failed <- orchestrator.submit(sessionId, userId, AgentTask("preserve"), invalid).either
          stored <- orchestrator.loadSession(sessionId)
        } yield {
          assert(failed.swap.toOption.get.error.isInstanceOf[YallmoError.InvalidAgentDecision])
          assertEquals(stored.messages.map(_.payload), Chunk(MessagePayload.User("preserve")))
        }
      }
    }
  }

  test("an empty response still returns the saved prompt without an empty append") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          execution = new AgentExecution[Any] {
            override val agentId: AgentId = assistantId
            override private[orchestration] def run(
                task: AgentTask,
                history: ManagedHistory,
                cacheKey: Option[fmgp.yallmo.model.CacheKey]
            ): IO[YallmoError, AgentTurnResult] =
              ZIO.succeed(AgentTurnResult(AgentResult(assistantId, "done"), RunContext(executionId = None)))
          }
          result <- orchestrator.submit(sessionId, userId, AgentTask("no response message"), execution)
        } yield assertEquals(result.newMessages, result.session.messages.map(_.payload))
      }
    }
  }

  test("checkpoints save calls during tool execution and each output before the next tool finishes") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          tool = new AgentFunction[Any] {
            val definition = FunctionToolDefinition(
              FunctionKey.unsafe("probe"),
              "Check persistence"
            )
            def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
              awaitStored(orchestrator) { messages =>
                val calls = messages.count(_.isInstanceOf[MessagePayload.ToolCall])
                val outputs = messages.count(_.isInstanceOf[MessagePayload.ToolOutput])
                calls == 2 && outputs == (if call.argumentsJson == "{}" then 0 else 1)
              }.as(ExternalFunctionResult("saved"))
          }
          configuredRunner = new AgentRunner[Any](Map(tool.definition.name -> tool))
          configuredContext = context.copy(functions = Chunk(tool.definition))
          execution = configuredRunner.execution(twoCalls(tool.definition.name), configuredContext)
          turn <- orchestrator.submit(sessionId, userId, AgentTask("tools"), execution)
          reopened <- open(root)
          stored <- reopened.loadSession(sessionId)
        } yield {
          val payloads = stored.messages.map(_.payload)
          assertEquals(
            payloads.map(_.getClass.getSimpleName),
            Chunk("User", "Assistant", "ToolCall", "ToolCall", "ToolOutput", "ToolOutput", "Assistant")
          )
          val calls = payloads.collect { case MessagePayload.ToolCall(call) => call }
          val outputs = payloads.collect { case MessagePayload.ToolOutput(output) => output }
          assertEquals(calls.map(_.id), outputs.map(_.callId))
          assertEquals(calls.map(_.id).distinct.size, 2)
          assertEquals(turn.session, stored)
          assertEquals(turn.newMessages, payloads)
          assertEquals(Files.readAllLines(root.resolve("objects.jsonl")).size(), payloads.size)
        }
      }
    }
  }

  test("interrupting B persists A's real result, undetermined B and skipped C before shutdown") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          started <- Promise.make[Nothing, Unit]
          tool = new AgentFunction[Any] {
            val definition =
              FunctionToolDefinition(FunctionKey.unsafe("probe"), "Two tools")
            def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
              if call.argumentsJson == "{}" then ZIO.succeed(ExternalFunctionResult("first result"))
              else started.succeed(()) *> ZIO.never
          }
          execution = new AgentRunner[Any](Map(tool.definition.name -> tool))
            .execution(batch(tool.definition.name, 3), context.copy(functions = Chunk(tool.definition)))
          fiber <- orchestrator.submit(sessionId, userId, AgentTask("cancel tools"), execution).fork
          _ <- started.await
          exit <- fiber.interrupt
          reopened <- open(root)
          stored <- reopened.loadSession(sessionId)
        } yield {
          assert(exit.isInterrupted)
          val outputs = stored.messages.collect {
            case Message(_, MessageData(_, _, _, MessagePayload.ToolOutput(out)), _) => out.output
          }
          assertEquals(outputs.size, 3)
          assertEquals(outputs.head, "first result")
          assert(outputs(1).contains("Outcome undetermined"))
          assert(outputs(2).contains("Skipped"))
          assert(GenerationContext.continueFrom(stored).isRight)
        }
      }
    }
  }

  test("budget exhaustion, defects and timeouts preserve their exit and close only the accepted batch") {
    val defect = new RuntimeException("synthetic tool defect")
    List("budget", "defect", "timeout").foreach { mode =>
      withRoot { root =>
        run {
          for {
            orchestrator <- open(root)
            _ <- orchestrator.createSession(sessionId, Chunk(userId))
            tool = new AgentFunction[Any] {
              val definition = FunctionToolDefinition(FunctionKey.unsafe("probe"), "probe")
              def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
                if call.argumentsJson == "{}" then ZIO.succeed(ExternalFunctionResult("first"))
                else if mode == "timeout" then ZIO.never
                else ZIO.die(defect)
            }
            budget = AgentBudget.default.copy(maxActions = if mode == "budget" then 1 else 2, timeout = 1.second)
            execution = new AgentRunner[Any](Map(tool.definition.name -> tool))
              .execution(twoCalls(tool.definition.name), context.copy(functions = Chunk(tool.definition)), budget)
            exit <- orchestrator.submit(sessionId, userId, AgentTask(mode), execution).exit
            stored <- orchestrator.loadSession(sessionId)
          } yield {
            val cause = exit.causeOption.get
            mode match {
              case "defect"  => assert(cause.defects.contains(defect))
              case "timeout" =>
                assertEquals(cause.failureOption.map(_.error), Some(YallmoError.AgentTimedOut(budget.timeout)))
              case _ => assertEquals(cause.failureOption.map(_.error), Some(YallmoError.ActionLimitExceeded(1)))
            }
            assert(GenerationContext.continueFrom(stored).isRight)
            assertEquals(stored.messages(stored.messages.size - 2).payload.contentStr, "first")
            assert(stored.messages.last.payload.contentStr.contains(if mode == "budget" then "Skipped"
            else "Outcome undetermined"))
          }
        }
      }
    }
  }

  test("an inference failure exposes the latest saved tool checkpoints in the submission error") {
    withRoot { root =>
      run {
        for {
          orchestrator <- open(root)
          _ <- orchestrator.createSession(sessionId, Chunk(userId))
          tool = new AgentFunction[Any] {
            val definition =
              FunctionToolDefinition(FunctionKey.unsafe("probe"), "Successful tool")
            def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
              ZIO.succeed(ExternalFunctionResult(call.argumentsJson))
          }
          base = twoCalls(tool.definition.name)
          failing = program { current =>
            if current.messages.exists(_.isInstanceOf[MessagePayload.ToolOutput]) then
              ZIO.fail(YallmoError.InvalidConfig("inference failed"))
            else base.next(AgentTask("fail"), context, current)
          }
          execution = new AgentRunner[Any](Map(tool.definition.name -> tool))
            .execution(failing, context.copy(functions = Chunk(tool.definition)))
          failed <- orchestrator.submit(sessionId, userId, AgentTask("fail"), execution).either
          stored <- orchestrator.loadSession(sessionId)
        } yield {
          val failure = failed.swap.toOption.get
          assertEquals(failure.error, YallmoError.InvalidConfig("inference failed"))
          assertEquals(failure.acceptedSession, Some(stored))
          assertEquals(stored.messages.size, 6)
          assertEquals(stored.messages.count(_.payload.isInstanceOf[MessagePayload.ToolOutput]), 2)
        }
      }
    }
  }

  test("failed checkpoint writes log errors and warn about all unsaved generated messages without failing execution") {
    withRoot { root =>
      val logs = new CopyOnWriteArrayList[String]()
      run {
        withLogs(logs) {
          for {
            orchestrator <- open(root)
            _ <- orchestrator.createSession(sessionId, Chunk(userId))
            execution = runner.execution(
              program { _ =>
                ZIO.succeed {
                  Files.move(root.resolve("objects.jsonl"), root.resolve("objects.backup"))
                  Files.createDirectory(root.resolve("objects.jsonl"))
                  AgentTurn(
                    Some(MessagePayload.Assistant("answer despite storage failure")),
                    AgentDecision.FinalAnswer("answer despite storage failure"),
                    Chunk(MessagePayload.Context("extra", "context"))
                  )
                }
              },
              context
            )
            turn <- orchestrator.submit(sessionId, userId, AgentTask("continue"), execution)
          } yield {
            assertEquals(turn.result.text, "answer despite storage failure")
            assertEquals(turn.session.messages.map(_.payload), Chunk(MessagePayload.User("continue")))
            assertEquals(turn.newMessages.size, 3)
            assert(
              logs.asScala.exists(line =>
                line.contains("level=ERROR") && line.contains("checkpoint persistence failed")
              )
            )
            assert(
              logs.asScala.exists(line =>
                line.contains("level=WARN") && line.contains("2 generated message(s) not stored")
              )
            )
          }
        }
      }
    }
  }

  test("tools continue after a checkpoint error and later snapshots retry the unsaved suffix") {
    withRoot { root =>
      val logs = new CopyOnWriteArrayList[String]()
      run {
        withLogs(logs) {
          for {
            orchestrator <- open(root)
            _ <- orchestrator.createSession(sessionId, Chunk(userId))
            tool = new AgentFunction[Any] {
              val definition = FunctionToolDefinition(
                FunctionKey.unsafe("probe"),
                "Recover storage"
              )
              def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
                if call.argumentsJson != "{}" then ZIO.succeed(ExternalFunctionResult("second"))
                else
                  (ZIO.yieldNow *> ZIO.succeed(logs.asScala.exists(_.contains("checkpoint persistence failed"))))
                    .repeatUntil(identity)
                    .timeoutFail(YallmoError.InvalidConfig("Checkpoint did not run during the tool"))(5.seconds) *>
                    ZIO.succeed {
                      Files.delete(root.resolve("objects.jsonl"))
                      Files.move(root.resolve("objects.backup"), root.resolve("objects.jsonl"))
                      ExternalFunctionResult("recovered")
                    }
            }
            base = twoCalls(tool.definition.name)
            recovering = program { current =>
              if !current.messages.exists(_.isInstanceOf[MessagePayload.ToolOutput]) then
                ZIO.succeed {
                  Files.move(root.resolve("objects.jsonl"), root.resolve("objects.backup"))
                  Files.createDirectory(root.resolve("objects.jsonl"))
                } *> base.next(AgentTask("recover"), context, current)
              else ZIO.succeed(answer)
            }
            execution = new AgentRunner[Any](Map(tool.definition.name -> tool))
              .execution(recovering, context.copy(functions = Chunk(tool.definition)))
            turn <- orchestrator.submit(sessionId, userId, AgentTask("recover"), execution)
            reopened <- open(root)
            stored <- reopened.loadSession(sessionId)
          } yield {
            assertEquals(turn.session, stored)
            assertEquals(turn.newMessages, stored.messages.map(_.payload))
            assertEquals(stored.messages.size, 7)
            assert(logs.asScala.exists(_.contains("checkpoint persistence failed")))
            assert(!logs.asScala.exists(_.contains("generated message(s) not stored")))
          }
        }
      }
    }
  }

  private def twoCalls(key: FunctionKey): AgentInstance[Any] = batch(key, 2)

  private def batch(key: FunctionKey, count: Int): AgentInstance[Any] =
    program { current =>
      if current.messages.exists(_.isInstanceOf[MessagePayload.ToolOutput]) then ZIO.succeed(answer)
      else
        ZIO.succeed(
          AgentTurn(
            Some(MessagePayload.Assistant("using tools")),
            AgentDecision.Actions(
              Chunk.tabulate(count) { index =>
                val args = if index == 0 then "{}" else """{"second":true}"""
                LlmAction.CallExternalFunction(ExternalFunctionCall(key, args))
              }
            )
          )
        )
    }

  private def awaitStored(orchestrator: Orchestrator[Any])(
      ready: Seq[MessagePayload] => Boolean
  ): IO[YallmoError, Session] =
    (ZIO.yieldNow *> orchestrator.loadSession(sessionId))
      .repeatUntil(session => ready(session.messages.map(_.payload)))
      .timeoutFail(YallmoError.InvalidConfig("Checkpoint was not saved during tool execution"))(5.seconds)

  private def withLogs[E, A](logs: CopyOnWriteArrayList[String])(effect: IO[E, A]): IO[E, A] =
    ZIO.scoped {
      val logger = ZLogger.default.map(line => { logs.add(line); () })
      (Runtime.removeDefaultLoggers >>> Runtime.addLogger(logger)).build *> effect
    }

  private val sessionId = SessionId.unsafe("main")
  private val userId = AgentId("human")
  private val assistantId = AgentId("assistant")
  private val context = StaticContext[Any]("Test")
  private def runner = new AgentRunner[Any](Map.empty)
  private def answer = AgentTurn(Some(MessagePayload.Assistant("ok")), AgentDecision.FinalAnswer("ok"))

  private def program(respond: RunContext => IO[YallmoError, AgentTurn]): AgentInstance[Any] =
    new AgentInstance[Any] {
      override val id: AgentId = assistantId
      override def next(task: AgentTask, context: StaticContext[Any], current: RunContext): IO[YallmoError, AgentTurn] =
        respond(current)
    }

  private def open(root: Path): IO[YallmoError, Orchestrator[Any]] = {
    def participant(agentId: AgentId): Agent[Any] = new Agent[Any] {
      override val id: AgentId = agentId
      override def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
        ZIO.dieMessage("Only the supplied execution should be invoked")
    }
    for {
      instances <- AgentCatalog.fromAgents(Chunk(participant(assistantId)))
      _ <- instances.registerUser(userId)
      orchestrator <- OrchestratorLive.filesystem(root, instances)
    } yield orchestrator
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }

  private def withRoot(test: Path => Unit): Unit = {
    val root = Files.createTempDirectory("yallmo-orchestrator-submit-")
    try test(root)
    finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }
}
