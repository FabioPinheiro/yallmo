package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse, ProviderContinuation, ProviderId}
import fmgp.yallmo.tool.{FunctionCall, FunctionCallId, FunctionGenericOutput, FunctionKey, FunctionToolDefinition}
import java.nio.file.Files
import java.time.Instant
import java.util.Comparator
import munit.FunSuite
import zio.*
import zio.json.*

final class OrchestratorGenerateSuite extends FunSuite {
  private val source = SessionId.unsafe("source")
  private val destination = SessionId.unsafe("destination")
  private val user = AgentId("human")
  private val first = AgentId("first")
  private val second = AgentId("second")
  private val task = AgentTask("  original prompt  ")
  private val prompt = Message.User(task.prompt)
  private val failure = YallmoError.InvalidAgentDecision("synthetic failure")
  private val context = StaticContext[Any]("Test")
  private val key = FunctionKey.unsafe("probe")
  private val call = FunctionCall(FunctionCallId.unsafe("a"), key, "{}", workspace = WorkspaceContext.Here)
  private val output =
    Message.ToolOutput(FunctionGenericOutput(call.id, key, "result", workspace = WorkspaceContext.Here))
  private val reasoning = Message.Reasoning(None, ProviderContinuation(ProviderId.unsafe("fixture"), None, "opaque"))
  private val finalTurn = AgentTurn(Some(Message.Assistant("done")), AgentDecision.FinalAnswer("done"))

  test("Astra: reject submission before saving, then explicitly rewind and continue without replay") {
    run(for {
      live <- memory
      saved <- live.append(source, user, Seq(prompt))
      _ <- live.addSessionAgent(source, first)
      _ <- live.append(source, first, Seq(Message.ToolCall(call)))
      broken <- live.append(source, user, Seq(Message.User("later"), Message.User("latest")))
      failure <- live.submit(source, user, AgentTask("unsent"), never).flip
      unchanged <- live.loadSession(source)
      recovery = GenerationContext.recoveryPoint(unchanged).get
      moved <- live.moveSessionHead(source, Some(recovery.observedHead), recovery.targetHead)
      stale <- live.moveSessionHead(source, Some(recovery.observedHead), recovery.targetHead).either
      old <- live.getMessage(recovery.observedHead)
      turn <- live.generate(
        source,
        execution(first) { (_, current) =>
          ZIO.succeed {
            assertEquals(current.messages, Seq(prompt))
            finalTurn
          }
        }
      )
    } yield {
      assert(failure.error.isInstanceOf[YallmoError.InvalidMessage])
      assertEquals(failure.acceptedSession, None)
      assertEquals(unchanged, broken)
      assertEquals(moved.messages, saved.messages)
      assert(stale.isLeft)
      assertEquals(old, broken.messages.lastOption)
      assertEquals(turn.session.messages.map(_.payload), Seq(prompt, Message.Assistant("done")))
    })
  }

  test("generate retries the saved task in the same session without adding a prompt or creating a session") {
    run(for {
      live <- memory
      saved <- live.append(source, user, Seq(prompt))
      failed <- live.generate(source, execution(first)((_, _) => ZIO.fail(failure))).either
      turn <- live.generate(
        source,
        execution(second) { (actual, current) =>
          ZIO.succeed {
            assertEquals(actual, task)
            assertEquals(current.messages, Seq(prompt))
            finalTurn
          }
        }
      )
      stored <- live.loadSession(source)
      sessions <- live.listSessions
    } yield {
      assertEquals(sessions.map(_.id), Chunk(source))
      assertEquals(failed, Left(SessionSubmitFailure(failure, Some(saved))))
      assertEquals(turn.session, stored)
      assertEquals(turn.newMessages.toList, List(Message.Assistant("done")))
      assertEquals(stored.messages.init, saved.messages)
      assertEquals(stored.messages.last.agentId, second)
      assertEquals(EventMessage.from(stored.messages.last).phase, None)
      assert(stored.agentIds.contains(second))
    })
  }

  test("generate after a failed inference uses completed tool results without replay or foreign continuations") {
    run(for {
      live <- memory
      executions <- Ref.make(0)
      original <- Ref.make(Option.empty[ExecutionId])
      tool = new AgentFunction[Any] {
        val definition = FunctionToolDefinition(key, "probe")
        def execute(request: ExternalFunctionCall) = executions.update(_ + 1).as(ExternalFunctionResult("result"))
      }
      runner = new AgentRunner[Any](Map(key -> tool))
      program = agent(first) { (_, current) =>
        if current.messages.last == output then ZIO.fail(failure)
        else
          original
            .set(current.executionId)
            .as(
              AgentTurn(
                Seq(Message.Assistant("working"), Message.ToolCall(call), reasoning, Message.Assistant("waiting")),
                AgentDecision
                  .Actions(Chunk(LlmAction.CallExternalFunction(ExternalFunctionCall(key, "{}", Some(call.id)))))
              )
            )
      }
      result <- live
        .submit(source, user, task, runner.execution(program, context.copy(functions = Chunk(tool.definition))))
        .either
      saved = result.swap.toOption.get.acceptedSession.get
      excluded = AgentContinuations.continuations(saved.messages.map(_.payload))
      selected = agent(second) { (actual, current) =>
        original.get.map { previous =>
          assertEquals(actual, task)
          assert(current.executionId.nonEmpty && current.executionId != previous)
          assertEquals(current.messages, saved.messages.map(_.payload).filterNot(_ == reasoning))
          finalTurn
        }
      }
      turn <- live.generate(
        source,
        runner.execution(AgentContinuations.withCurrentContinuations(selected, 0, Some(excluded)), context)
      )
      count <- executions.get
    } yield {
      assertEquals(saved.messages.last.payload, output)
      assert(saved.messages.forall(m => EventMessage.from(m).phase.isEmpty))
      assertEquals(turn.session.messages.init, saved.messages)
      assertEquals(turn.session.messages.last.parentId, Some(saved.messages.last.id))
      assertEquals(count, 1)
    })
  }

  test("after restart only the last final assistant segment regenerates, sharing historical prompt ancestry") {
    val root = Files.createTempDirectory("yallmo-generate-")
    try
      run(for {
        original <- catalog.flatMap(OrchestratorLive.filesystem(root, _))
        _ <- original.createSession(source, Seq(user))
        _ <- original.append(source, user, Seq(Message.User("prior history")))
        answer <- original.submit(
          source,
          user,
          task,
          execution(first) { (_, _) =>
            ZIO.succeed(
              AgentTurn(
                Seq(
                  reasoning,
                  Message.Assistant("a", Some(AssistantPhase.Commentary)),
                  reasoning,
                  Message.Assistant("b", Some(AssistantPhase.FinalAnswer)),
                  reasoning
                ),
                AgentDecision.FinalAnswer("b")
              )
            )
          }
        )
        before <- original.append(source, user, Seq(Message.User("later prompt")))
        fresh <- AgentCatalog.fromAgents(Chunk(adapter(second)))
        live <- OrchestratorLive.filesystem(root, fresh)
        stored <- live.loadSession(source)
        prefix = stored.messages.take(2)
        anchor = stored.messages(5)
        invalid = GenerationContext.forAnswer(stored, stored.messages(3).id)
        selection <- ZIO.fromEither(GenerationContext.forAnswer(stored, anchor.id))
        forked <- live.fork(selection.promptId, destination)
        turn <- live.generate(
          forked.id,
          execution(second) { (actual, current) =>
            ZIO.succeed {
              assertEquals(actual, task)
              assertEquals(current.messages, prefix.map(_.payload))
              assertEquals(current.cacheKey, Some(CacheKey.fromSession(destination)))
              finalTurn
            }
          }
        )
        reopened <- OrchestratorLive.filesystem(root, fresh)
        fork <- reopened.loadSession(destination)
        after <- reopened.loadSession(source)
        objectById <- reopened.getMessage(anchor.id)
      } yield {
        assert(invalid.isLeft)
        assertEquals(after, before)
        assertEquals(answer.session.messages, after.messages.init)
        assertEquals(EventMessage.from(stored.messages(3)).phase, Some(AssistantPhase.Commentary))
        assertEquals(EventMessage.from(anchor).phase, Some(AssistantPhase.FinalAnswer))
        assertEquals(objectById, Some(anchor))
        assertEquals(turn.session, fork)
        assertEquals(fork.info, None)
        assertEquals(fork.messages.init, prefix)
        assertEquals(fork.messages.last.parentId, Some(prefix.last.id))
        assertEquals(EventMessage.from(fork.messages.last).phase, None)
        assertEquals(fork.messages.last.agentId, second)
      })
    finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }

  test("a terminal legacy filesystem answer regenerates without rewriting saved history") {
    val root = Files.createTempDirectory("yallmo-generate-legacy-")
    try {
      val saved = run(for {
        live <- catalog.flatMap(OrchestratorLive.filesystem(root, _))
        _ <- live.createSession(source, Seq(user, first))
        saved <- live.append(source, user, Seq(prompt))
        session <- live.append(source, first, Seq(Message.Assistant("legacy answer")))
      } yield {
        assertEquals(session.messages.head, saved.messages.head)
        session
      })
      val objects = root.resolve("objects.jsonl")
      val legacy = saved.messages
        .map(message => s"""{"id":${message.id.toJson},"kind":"msg","value":${message.data.toJson}}""")
        .mkString("", "\n", "\n")
      Files.writeString(objects, legacy)
      run(for {
        live <- catalog.flatMap(OrchestratorLive.filesystem(root, _))
        loaded <- live.loadSession(source)
        head = loaded.messages.last.id
        selection <- ZIO.fromEither(GenerationContext.forAnswer(loaded, head))
        forked <- live.fork(selection.promptId, destination)
        turn <- live.generate(forked.id, execution(second)((_, _) => ZIO.succeed(finalTurn)))
        after <- live.loadSession(source)
        objectById <- live.getMessage(head)
      } yield {
        assertEquals(loaded, saved)
        assertEquals(after, saved)
        assertEquals(turn.session.messages.init, saved.messages.init)
        assertEquals(EventMessage.from(loaded.messages.last).phase, None)
        assertEquals(objectById, Some(saved.messages.last))
        assert(Files.readString(objects).startsWith(legacy))
      })
    } finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }

  test("generate rejects missing, empty and completed sessions without execution or session creation") {
    run(for {
      live <- memory
      empty <- live.generate(source, never).either
      missing <- live.generate(destination, never).either
      firstTurn <- live.submit(source, user, task, execution(first)((_, _) => ZIO.succeed(finalTurn)))
      completed <- live.generate(source, never).either
      after <- live.loadSession(source)
      sessions <- live.listSessions
    } yield {
      assert(empty.left.exists(_.acceptedSession.isEmpty))
      assert(missing.left.exists(_.acceptedSession.isEmpty))
      assert(completed.left.exists(_.acceptedSession.isEmpty))
      assertEquals(after, firstTurn.session)
      assertEquals(sessions.map(_.id), Chunk(source))
    })
  }

  test("explicit historical fork is independent of later source messages; failed generation retries its same target") {
    run(for {
      live <- memory
      firstTurn <- live.submit(source, user, task, execution(first)((_, _) => ZIO.succeed(finalTurn)))
      saved = firstTurn.session
      selection <- ZIO.fromEither(GenerationContext.forAnswer(saved, saved.messages.last.id))
      advanced <- live.append(source, user, Seq(Message.User("later task")))
      forked <- live.fork(selection.promptId, destination)
      failed <- live.generate(destination, execution(second)((_, _) => ZIO.fail(failure))).either
      retained <- live.loadSession(destination)
      retried <- live.generate(destination, execution(second)((_, _) => ZIO.succeed(finalTurn)))
      after <- live.loadSession(source)
      sessions <- live.listSessions
    } yield {
      assertEquals(forked.messages, saved.messages.init)
      assertEquals(retained, forked)
      assertEquals(failed, Left(SessionSubmitFailure(failure, Some(retained))))
      assertEquals(retried.session.id, destination)
      assertEquals(retried.session.messages.init, retained.messages)
      assertEquals(after, advanced)
      assertEquals(sessions.map(_.id).toSet, Set(source, destination))
    })
  }

  test("generate captures the session head internally and never overwrites a competing append") {
    run(for {
      live <- memory
      saved <- live.append(source, user, Seq(prompt))
      turn <- live.generate(
        source,
        execution(second) { (actual, current) =>
          assertEquals(actual, task)
          assertEquals(current.messages, saved.messages.map(_.payload))
          live.append(source, user, Seq(Message.User("competing append"))).as(finalTurn)
        }
      )
      canonical <- live.loadSession(source)
      inventory <- live.listMessages
      sessions <- live.listSessions
    } yield {
      assertEquals(canonical.messages.init, saved.messages)
      assertEquals(canonical.messages.last.payload, Message.User("competing append"))
      assertEquals(turn.session.messages, saved.messages)
      assertEquals(turn.newMessages.toList, List(Message.Assistant("done")))
      assert(
        inventory.exists(message => message.payload == Message.Assistant("done") && message.parentId == saved.ref.head)
      )
      assertEquals(sessions.map(_.id), Chunk(source))
    })
  }

  test("only terminal non-commentary text with a valid user task and closed exchanges is an anchor") {
    def history(payloads: MessagePayload*): Session = {
      val messages = payloads.foldLeft(Vector.empty[Message]) { (chain, payload) =>
        chain :+ Message(MessageData(first, chain.lastOption.map(_.id), Instant.EPOCH, payload))
      }
      Session(source, Seq(first), messages)
    }
    val legacy = history(prompt, Message.Assistant("unknown"))
    val request = Message.ToolCall(call)
    val answer = Message.Assistant("answer", Some(AssistantPhase.FinalAnswer))
    val commentary = Message.Assistant("working", Some(AssistantPhase.Commentary))
    def regenerate(session: Session, index: Int) =
      GenerationContext.forAnswer(session, session.messages(index).id)
    val historical = history(prompt, commentary, answer, Message.Assistant("last"), reasoning, Message.User("next"))
    assertEquals(regenerate(historical, 3), Right(GenerationContext(historical.messages.head.id, task)))
    Seq(0, 1, 2, 4, 5).foreach(index => assert(regenerate(historical, index).isLeft))
    val completed = history(prompt, request, output, answer, reasoning)
    assert(regenerate(completed, 3).isRight)
    assert(regenerate(history(prompt, answer, request, output), 1).isLeft)
    assert(regenerate(history(prompt, Message.Assistant("text"), request, output), 1).isLeft)
    val broken = legacy.copy(messages = legacy.messages.tail)
    assert(regenerate(broken, 0).isLeft)
    Seq(
      history(answer),
      history(prompt, MessagePayload.AudioAttachment(BlobId.fresh(), AudioFormat.Wav), answer),
      history(prompt, Message.User("  "), answer),
      history(prompt, commentary),
      history(prompt, Message.Assistant("  ")),
      history(prompt, request, Message.User("different task"), answer),
      history(prompt, request, answer),
      history(prompt, output, answer),
      history(
        prompt,
        request,
        Message.ToolOutput(
          FunctionGenericOutput(call.id, FunctionKey.unsafe("other"), "bad", workspace = WorkspaceContext.Here)
        ),
        answer
      )
    ).foreach(session => assert(regenerate(session, session.messages.size - 1).isLeft))
    Seq(
      legacy,
      history(prompt, answer, request, output),
      history(Message.User("  ")),
      history(request, output),
      history(prompt, request),
      history(prompt, request, Message.ToolCall(call.copy(id = FunctionCallId.unsafe("b"))), output),
      history(prompt, output),
      history(prompt, request, output, output),
      history(prompt, request, prompt, output),
      history(
        prompt,
        request,
        Message.ToolOutput(
          FunctionGenericOutput(call.id, FunctionKey.unsafe("other"), "bad", workspace = WorkspaceContext.Here)
        )
      )
    )
      .foreach(session => assert(GenerationContext.continueFrom(session).isLeft))
  }

  private def adapter(agentId: AgentId): Agent[Any] = new Agent[Any] {
    val id = agentId
    def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] = ZIO.dieMessage("Unexpected provider call")
  }

  private def catalog = AgentCatalog.fromAgents(Chunk(adapter(first), adapter(second))).tap(_.registerUser(user))
  private def memory = catalog.flatMap(OrchestratorLive.inMemory).tap(_.createSession(source, Seq(user)))
  private def agent(
      agentId: AgentId
  )(respond: (AgentTask, RunContext) => IO[YallmoError, AgentTurn]): AgentInstance[Any] =
    new AgentInstance[Any] {
      val id = agentId
      def next(task: AgentTask, context: StaticContext[Any], current: RunContext) = respond(task, current)
    }
  private def execution(agentId: AgentId)(respond: (AgentTask, RunContext) => IO[YallmoError, AgentTurn]) =
    new AgentRunner[Any](Map.empty).execution(agent(agentId)(respond), context)
  private def never = execution(second)((_, _) => ZIO.dieMessage("Invalid request executed"))
  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
