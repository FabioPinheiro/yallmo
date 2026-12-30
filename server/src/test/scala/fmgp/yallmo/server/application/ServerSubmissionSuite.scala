package fmgp.yallmo.server.application

import fmgp.yallmo.model.*
import fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.{AgentCapabilities, AgentConfig, Config, ProviderConfig, ProviderId}
import fmgp.yallmo.server.*
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import fmgp.yallmo.tool.*
import java.nio.file.{Files, Path}
import java.util.Comparator
import munit.FunSuite
import zio.{Config as _, *}
import zio.http.{Version as HttpVersion, *}
import zio.json.*
import zio.json.ast.Json

final class ServerSubmissionSuite extends FunSuite {
  private val human = AgentId("user-local-human")
  private val first = AgentId("first")
  private val second = AgentId("second")
  private val provider = ProviderId.unsafe("fake")
  private val definition = AgentConfig(
    "OAIAgent",
    Seq(provider),
    Json.Obj("model" -> Json.Str("test")),
    capabilities = AgentCapabilities(functions = Some(Set.empty))
  )
  private val config = Config(
    agents = Map(first -> definition, second -> definition),
    providers = Map(provider -> ProviderConfig.OAI("http://fake.invalid/v1"))
  )
  private def answer: Response =
    Response.text("""{"choices":[{"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}]}""")

  test("RPC reads use the configured backend's application master") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("Reading must not invoke a provider"))
        session <- app.application.master.createSession(SessionId.unsafe("same-master"), Chunk(first))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        _ <- ZIO.addFinalizer(rpc.disconnect(connection))
        _ <- rpc.handle(
          JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("test")).toJson,
          connection
        )
        response <- rpc.handle(JsonRpc.Request(Json.Str("sessions"), SessionsList.method, Empty()).toJson, connection)
      } yield assertEquals(
        decode[JsonRpc.Success[Chunk[SessionSummary]]](response.get).result.map(_.id),
        Chunk(session.id)
      )
    })
  }

  test("tools.list is a viewer read of each agent's resolved, capability-filtered function schemas") {
    run(ZIO.scoped {
      val readable = definition.copy(capabilities =
        AgentCapabilities(
          tools = Some(Set(FilesystemToolDefinition.name)),
          functions = Some(Set(FilesystemToolDefinition.ReadDefinition.name))
        )
      )
      for {
        app <- application(
          _ => ZIO.dieMessage("Tool inspection must not call a provider"),
          config.copy(agents = Map(first -> definition, second -> readable))
        )
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        _ <- ZIO.addFinalizer(rpc.disconnect(connection))
        unauthorized <- rpc.handle(
          JsonRpc.Request(Json.Str("before"), ToolsList.method, ToolsList.Params(second)).toJson,
          connection
        )
        initialized <- rpc.handle(
          JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("viewer")).toJson,
          connection
        )
        empty <- rpc.handle(
          JsonRpc.Request(Json.Str("empty"), ToolsList.method, ToolsList.Params(first)).toJson,
          connection
        )
        effective <- rpc.handle(
          JsonRpc.Request(Json.Str("readable"), ToolsList.method, ToolsList.Params(second)).toJson,
          connection
        )
        selected <- app.application.resolve(second)
        messages <- app.application.master.listMessages
        sessions <- app.application.master.listSessions
      } yield {
        assertEquals(decode[JsonRpc.Failure](unauthorized.get).error.code, ErrorCode.Unauthorized)
        val info = decode[JsonRpc.Success[Initialize.Result]](initialized.get).result
        assertEquals(info.identity.role, Role.Viewer)
        assert(info.methods.contains(ToolsList.method))
        assertEquals(decode[JsonRpc.Success[ToolsList.Result]](empty.get).result, Chunk.empty)
        val tools = decode[JsonRpc.Success[ToolsList.Result]](effective.get).result
        assertEquals(tools, ToolsList.from(selected.context.tools))
        assertEquals(tools.map(_.name), Chunk(FilesystemToolDefinition.name))
        assertEquals(tools.head.functions.map(_.name), Chunk(FilesystemToolDefinition.ReadDefinition.name))
        assertEquals(tools.head.functions.head.inputSchema, selected.functions.head.definition.inputSchema)
        assertEquals(messages, Chunk.empty)
        assertEquals(sessions, Chunk.empty)
      }
    })
  }

  test("model turns advertise and execute gitCommit only for the authenticated account with a grant") {
    val git = RepositoryChangesToolDefinition
    val grantedId = UserId("alice")
    val deniedId = UserId("bob")
    val configuration = config.copy(
      agents =
        Map(first -> definition.copy(capabilities = AgentCapabilities(functions = Some(Set(git.Inspect, git.Commit))))),
      users = Map(
        grantedId -> TestWebSession.users(grantedId).copy(enableGitCommit = true),
        deniedId -> TestWebSession.users(deniedId).copy(admin = true)
      )
    )
    val proposeCommit = Response.text(
      """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"model-commit","type":"function","function":{"name":"gitCommit","arguments":"{\"message\":\"Model commit\"}"}}]},"finish_reason":"tool_calls"}]}"""
    )

    run(ZIO.scoped {
      for {
        writes <- Ref.make(Chunk.empty[String])
        requests <- Ref.make(Chunk.empty[String])
        app <- application(
          request =>
            request.body.asString.flatMap { raw =>
              val hasToolOutput = ujson.read(raw)("messages").arr.exists(_("role").str == "tool")
              requests.update(_ :+ raw).as(if hasToolOutput then answer else proposeCommit)
            },
          configuration,
          toolServices(Some(message => writes.update(_ :+ message).as(CommandOutput(0, false, "signed", false))))
        )
        rpc = new OrchestratorRpc(app)
        denied <- rpc.openAuthenticatedConnection(deniedId)
        granted <- rpc.openAuthenticatedConnection(grantedId)
        _ <- ZIO.addFinalizer(rpc.disconnect(denied) *> rpc.disconnect(granted))
        submit = (connection: OrchestratorRpc.Connection, user: UserId) => {
          val params = TurnSubmit.Params(TurnSubmit.Target.New(), first, AgentTask("Commit"), UserId.chatAgent(user))
          val init = JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("test"))
          val turn = JsonRpc.Request(Json.Str("turn"), TurnSubmit.method, params)
          rpc.handle(init.toJson, connection) *> rpc.handle(turn.toJson, connection).map { reply =>
            decode[JsonRpc.Success[TurnOutcome]](reply.get).result
          }
        }
        deniedTurn <- submit(denied, deniedId)
        deniedRequests <- requests.getAndSet(Chunk.empty)
        deniedWrites <- writes.get
        grantedTurn <- submit(granted, grantedId)
        grantedRequests <- requests.get
        grantedWrites <- writes.get
      } yield {
        def advertised(raw: String): Set[String] =
          ujson.read(raw).obj.get("tools").fold(Set.empty[String])(_.arr.map(_("function")("name").str).toSet)

        assert(deniedTurn.isInstanceOf[TurnOutcome.Failed])
        assertEquals(deniedRequests.size, 1)
        assertEquals(advertised(deniedRequests.head), Set(git.Inspect.value))
        assertEquals(deniedWrites, Chunk.empty)
        assert(grantedTurn.isInstanceOf[TurnOutcome.Succeeded])
        assertEquals(grantedRequests.size, 2)
        assertEquals(advertised(grantedRequests.head), Set(git.Inspect.value, git.Commit.value))
        assertEquals(grantedWrites, Chunk("Model commit"))
      }
    })
  }

  test("tools.list rejects unknown, presence-only and malformed IDs without leaking resolution details") {
    run(ZIO.scoped {
      val broken = definition.copy(agentType = "private-agent-type")
      for {
        app <- application(
          _ => ZIO.dieMessage("Tool inspection must not call a provider"),
          config.copy(agents = Map(first -> broken))
        )
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        _ <- ZIO.addFinalizer(rpc.disconnect(connection))
        _ <- rpc.handle(
          JsonRpc
            .Request(Json.Str("init"), Initialize.method, Initialize.Params("test", Some(UserId("presence"))))
            .toJson,
          connection
        )
        missing <- ZIO.foreach(List(AgentId("unknown"), UserId.chatAgent(UserId("presence")))) { id =>
          rpc.handle(JsonRpc.Request(Json.Str("missing"), ToolsList.method, ToolsList.Params(id)).toJson, connection)
        }
        malformed <- rpc.handle(
          """{"jsonrpc":"2.0","id":"bad","method":"tools.list","params":{"agentId":" "}}""",
          connection
        )
        unavailable <- rpc.handle(
          JsonRpc.Request(Json.Str("broken"), ToolsList.method, ToolsList.Params(first)).toJson,
          connection
        )
      } yield {
        missing.foreach(reply => assertEquals(decode[JsonRpc.Failure](reply.get).error.code, ErrorCode.NotFound))
        assertEquals(decode[JsonRpc.Failure](malformed.get).error, JsonRpc.Error.InvalidParams)
        assertEquals(
          decode[JsonRpc.Failure](unavailable.get).error,
          JsonRpc.Error(ErrorCode.Rejected, "Agent tool context unavailable")
        )
        assert(!unavailable.get.contains("private-agent-type"))
      }
    })
  }

  test("configured server executes once with durable claimed author, prompt and real message delta IDs") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        client <- fmgp.yallmo.server.TestWebSession.connect(
          s"ws://127.0.0.1:$port/rpc",
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        info <- client.capabilities
        outcome <- client.submitTurn(
          TurnSubmit.Target.New(Some(SessionId.unsafe("created"))),
          first,
          AgentTask("prompt"),
          human
        )
        created = outcome.asInstanceOf[TurnOutcome.Succeeded].session
        stored <- app.application.master.loadSession(created.id)
        count <- calls.get
        _ <- client.close
        again <- fmgp.yallmo.server.TestWebSession.connect(
          s"ws://127.0.0.1:$port/rpc",
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        reloaded <- again.loadSession(created.id)
      } yield {
        assertEquals(
          info.get.identity,
          Identity(
            UserId(AgentId.value(human).stripPrefix("user-")),
            Role.Operator,
            Chunk(human, UserId.websiteAgent(UserId(AgentId.value(human).stripPrefix("user-"))))
          )
        )
        assertEquals(info.get.methods.size, 38)
        assert(info.get.methods.contains(SessionsActivity.method))
        assertEquals(info.get.configuredAgentIds, Some(Chunk(first, second)))
        assertEquals(count, 1)
        assertEquals(stored.messages.map(_.agentId), Chunk(human, first))
        assertEquals(
          stored.messages.map(_.payload),
          Chunk(MessagePayload.User("prompt"), MessagePayload.Assistant("answer"))
        )
        val success = outcome.asInstanceOf[TurnOutcome.Succeeded]
        assertEquals(success.session, SessionState.from(stored))
        assert(!outcome.toJson.contains("newMessages"))
        assert(!outcome.toJson.contains("\"messages\""))
        assertEquals(SessionState.from(reloaded), success.session)
      }
    })
  }

  test("unnamed submissions allocate distinct bare UUID session IDs") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.succeed(answer))
        firstTurn <- app.submit(human, TurnSubmit.Target.New(None), first, "first")
        secondTurn <- app.submit(human, TurnSubmit.Target.New(None), first, "second")
      } yield {
        val firstId = firstTurn.asInstanceOf[TurnOutcome.Succeeded].session.id.value
        val secondId = secondTurn.asInstanceOf[TurnOutcome.Succeeded].session.id.value
        assertNotEquals(firstId, secondId)
        for id <- List(firstId, secondId) do assertEquals(java.util.UUID.fromString(id).toString, id)
      }
    })
  }

  test(
    "turn.generate over WebSocket forks a historical prompt despite a stale observed head, with the selected agent and paged result"
  ) {
    run(ZIO.scoped {
      val token = "00000000-0000-0000-0000-000000000011"
      val large = "x" * (300 * 1024)
      for {
        calls <- Ref.make(0)
        app <- application(_ =>
          calls.updateAndGet(_ + 1).map {
            case 3 =>
              Response
                .text(s"""{"choices":[{"message":{"role":"assistant","content":"$large"},"finish_reason":"stop"}]}""")
            case _ => answer
          }
        )
        port <- TestWebSession.start(app)
        client <- TestWebSession.connect(s"ws://127.0.0.1:$port/rpc", userId = Some(UserId("local-human")))
        source = SessionId.unsafe("historical")
        _ <- client.submitTurn(TurnSubmit.Target.New(Some(source)), first, AgentTask("original"), human)
        _ <- client.submitTurn(TurnSubmit.Target.Existing(source), first, AgentTask("later"), human)
        before <- client.loadSession(source)
        selected = before.messages(1)
        request = TurnGenerate.Params(
          source,
          TurnGenerate.Mode.Regenerate(selected.id),
          selected.id,
          second,
          human,
          Some(token)
        )
        generated <- client.generateTurn(request)
        destination = generated.asInstanceOf[GenerationOutcome.Succeeded]
        fork <- client.loadSession(destination.session.id)
        recovered <- client.recoverTurn(token)
        after <- client.loadSession(source)
        count <- calls.get
      } yield {
        assertEquals(selected.phase, None)
        assertNotEquals(fork.id, source)
        assertEquals(java.util.UUID.fromString(fork.id.value).toString, fork.id.value)
        assertEquals(fork.info.flatMap(_.title), Some(s"regenerate-${MessageId.value(selected.id)}"))
        assertEquals(destination.result.text, large)
        assertEquals(destination.session, SessionState.from(fork))
        assertEquals(fork.messages.init, before.messages.take(1))
        assertEquals(fork.messages.last.agentId, second)
        assertEquals(fork.messages.last.phase, None)
        assertEquals(recovered, TurnRecover.Result.Succeeded(Some(fork.id)))
        assertEquals(after, before)
        assertEquals(count, 3)
      }
    })
  }

  test("truncated native inference keeps only the saved prompt for an explicit Continue") {
    run(ZIO.scoped {
      val source = SessionId.unsafe("truncated")
      for {
        calls <- Ref.make(0)
        app <- application(_ =>
          calls.updateAndGet(_ + 1).map {
            case 1 =>
              Response
                .text("""{"choices":[{"message":{"content":"partial private output"},"finish_reason":"length"}]}""")
            case _ => answer
          }
        )
        outcome <- app.submit(human, TurnSubmit.Target.New(Some(source)), first, "original")
        saved <- app.application.master.loadSession(source)
        before <- calls.get
        continued <- app.generate(source, TurnGenerate.Mode.Continue, saved.messages.last.id, second)
        after <- app.application.master.loadSession(source)
        count <- calls.get
      } yield {
        assert(outcome.isInstanceOf[TurnOutcome.Failed])
        assert(!outcome.toJson.contains("partial private output"))
        assertEquals(before, 1)
        assertEquals(saved.messages.map(_.payload), Seq(MessagePayload.User("original")))
        assert(SessionState.from(saved).canContinue)
        assert(continued.isInstanceOf[GenerationOutcome.Succeeded])
        assertEquals(after.messages.init, saved.messages)
        assertEquals(after.messages.last.payload, MessagePayload.Assistant("answer"))
        assertEquals(count, 2)
      }
    })
  }

  test("unconfigured regeneration is rejected without a destination and releases admission without replay") {
    run(ZIO.scoped {
      val owner = UserId("local-human")
      val token = "00000000-0000-0000-0000-000000000013"
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        source = SessionId.unsafe("generate-missing-agent")
        _ <- app.submit(human, TurnSubmit.Target.New(Some(source)), first, "original")
        master = app.application.master
        before <- master.loadSession(source)
        head = before.messages.last.id
        mode = TurnGenerate.Mode.Regenerate(head)
        rejected <- app.generate(source, mode, head, AgentId("not-configured"), Some(owner -> token)).either
        status <- app.recoverTurn(owner, token)
        inventory <- master.listSessions
        rejectedCalls <- calls.get
        duplicate <- app.generate(source, mode, head, second, Some(owner -> token)).either
        generated <- app.generate(source, mode, head, second)
        destination = generated.asInstanceOf[GenerationOutcome.Succeeded].session
        fork <- master.loadSession(destination.id)
        after <- master.loadSession(source)
        count <- calls.get
      } yield {
        assertEquals(
          rejected,
          Left(JsonRpc.Error(ErrorCode.Rejected, "Invalid author or assistant configuration"))
        )
        assertEquals(status, TurnRecover.Result.Failed())
        assertEquals(inventory.map(_.id), Chunk(source))
        assertEquals(rejectedCalls, 1)
        assertEquals(duplicate.left.toOption.map(_.code), Some(ErrorCode.Conflict))
        assertNotEquals(fork.id, source)
        assertEquals(fork.messages.init, before.messages.init)
        assertEquals(fork.messages.last.agentId, second)
        assertEquals(after, before)
        assertEquals(count, 2)
      }
    })
  }

  test("regeneration rejects an active original execution before forking, then succeeds after it finishes") {
    run(ZIO.scoped {
      val source = SessionId.unsafe("original-still-running")
      for {
        calls <- Ref.make(0)
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        _ <- ZIO.addFinalizer(release.succeed(()).unit)
        app <- application(_ =>
          calls.updateAndGet(_ + 1).flatMap {
            case 2 => entered.succeed(()) *> release.await.as(answer)
            case _ => ZIO.succeed(answer)
          }
        )
        _ <- app.submit(human, TurnSubmit.Target.New(Some(source)), first, "original")
        original <- app.application.master.loadSession(source)
        observedHead = original.messages.last.id
        active <- app.submit(human, TurnSubmit.Target.Existing(source), first, "still running").forkScoped
        _ <- entered.await
        busy <- app.generate(source, TurnGenerate.Mode.Regenerate(observedHead), observedHead, second).either
        inventory <- app.application.master.listSessions
        during <- calls.get
        _ <- release.succeed(())
        _ <- active.join
        generated <- app.generate(source, TurnGenerate.Mode.Regenerate(observedHead), observedHead, second)
        destination = generated.asInstanceOf[GenerationOutcome.Succeeded].session.id
        fork <- app.application.master.loadSession(destination)
        after <- app.application.master.loadSession(source)
        count <- calls.get
      } yield {
        assertEquals(busy.left.toOption.map(_.code), Some(ErrorCode.Busy))
        assertEquals(inventory.map(_.id), Chunk(source))
        assertEquals(during, 2)
        assertNotEquals(destination, source)
        assertEquals(fork.messages.init, original.messages.take(1))
        assertEquals(after.messages.take(2), original.messages)
        assertEquals(count, 3)
      }
    })
  }

  test(
    "failed regeneration keeps both sessions busy through disconnect; owner recovers the destination and continues once"
  ) {
    run(ZIO.scoped {
      val owner = UserId("local-human")
      val token = "00000000-0000-0000-0000-000000000012"
      for {
        calls <- Ref.make(0)
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        app <- application(_ =>
          calls.updateAndGet(_ + 1).flatMap {
            case 2 =>
              entered.succeed(()) *> release.await.as(Response.text("PRIVATE").status(Status.InternalServerError))
            case _ => ZIO.succeed(answer)
          }
        )
        source = SessionId.unsafe("retry-original")
        _ <- app.submit(human, TurnSubmit.Target.New(Some(source)), first, "keep once")
        master = app.application.master
        before <- master.loadSession(source)
        head = before.messages.last.id
        request = TurnGenerate.Params(source, TurnGenerate.Mode.Regenerate(head), head, second, human, Some(token))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openAuthenticatedConnection(owner)
        _ <- initializeUpload(rpc, connection, None)
        activityFeed <- master.events.subscribe(EventScope.Sessions, includeActivity = true)
        wait <- rpc.handle(JsonRpc.Request(Json.Str("generate"), TurnGenerate.method, request).toJson, connection).fork
        _ <- entered.await
        _ <- rpc.disconnect(connection)
        _ <- wait.interrupt
        inventory <- master.listSessions
        destination = inventory.find(_.id != source).get.id
        activityStart <- activityFeed.take
        activityDuring <- master.events.activitySnapshot(EventScope.Sessions)
        duplicate <- app.generate(source, request.mode, head, second, Some(owner -> token)).either
        busySource <- app.generate(source, request.mode, head, second).either
        busyTarget <- app.submit(human, TurnSubmit.Target.Existing(destination), first, "must not append").either
        observer <- rpc.openAuthenticatedConnection(owner)
        _ <- ZIO.addFinalizer(rpc.disconnect(observer))
        _ <- initializeUpload(rpc, observer, None)
        move = SessionsMoveHead.Params(source, Some(head), before.messages.head.id)
        busyMove <- rpc.handle(JsonRpc.Request(Json.Str("move"), SessionsMoveHead.method, move).toJson, observer)
        running <- app.recoverTurn(owner, token)
        _ <- release.succeed(())
        status <- (ZIO.yieldNow *> app.recoverTurn(owner, token))
          .repeatUntil(!_.isInstanceOf[TurnRecover.Result.Running])
        activityEnd <- activityFeed.take.repeatUntil(_.change match {
          case EventUpdate.Activity(_, false, _) => true
          case _                                 => false
        })
        activityAfter <- master.events.runningSessions
        _ <- activityFeed.close
        hidden <- app.recoverTurn(UserId("other"), token)
        retained <- master.loadSession(destination)
        retry = TurnGenerate.Params(destination, TurnGenerate.Mode.Continue, retained.messages.last.id, first, human)
        reply <- rpc.handle(JsonRpc.Request(Json.Str("retry"), TurnGenerate.method, retry).toJson, observer)
        outcome = decode[JsonRpc.Success[GenerationOutcome]](reply.get).result
        completed <- master.loadSession(destination)
        after <- master.loadSession(source)
        count <- calls.get
      } yield {
        val reservation = activityStart.change.asInstanceOf[EventUpdate.Activity]
        assertEquals(reservation.sessionIds.toSet, Set(source, destination))
        assert(reservation.running)
        assertEquals(activityDuring.running.toSet, Set(source, destination))
        assertEquals(activityEnd.change.asInstanceOf[EventUpdate.Activity].sessionIds.toSet, Set(source, destination))
        assertEquals(activityAfter, Set.empty)
        assertEquals(duplicate.left.toOption.map(_.code), Some(ErrorCode.Conflict))
        assertEquals(busySource.left.toOption.map(_.code), Some(ErrorCode.Busy))
        assertEquals(busyTarget.left.toOption.map(_.code), Some(ErrorCode.Busy))
        assertEquals(decode[JsonRpc.Failure](busyMove.get).error.code, ErrorCode.Busy)
        assertEquals(running, TurnRecover.Result.Running())
        assertEquals(status, TurnRecover.Result.Failed(Some(destination)))
        assertEquals(hidden, TurnRecover.Result.Unknown())
        assertEquals(retained.messages, before.messages.init)
        assert(SessionState.from(retained).canContinue)
        assertEquals(outcome.asInstanceOf[GenerationOutcome.Succeeded].session, SessionState.from(completed))
        assertEquals(completed.messages.init, retained.messages)
        assertEquals(completed.messages.last.agentId, first)
        assertEquals(after, before)
        assertEquals(count, 3)
      }
    })
  }

  test("real WebSocket plain turns retain the eight-notification budget as conversation history grows") {
    def throughMarker(
        client: OrchestratorWSClient,
        subscriptionId: String,
        marker: AgentId
    ): IO[OrchestratorClient.Error, List[EventsUpdate.Params]] = {
      def loop(events: List[EventsUpdate.Params]): IO[OrchestratorClient.Error, List[EventsUpdate.Params]] =
        client.nextEventUpdate(subscriptionId).flatMap { event =>
          val all = events :+ event
          event.change match {
            case EventChange.Confirmed(_, _, sessions) if sessions.exists(_.agentIds.contains(marker)) =>
              ZIO.succeed(all)
            case _ => loop(all)
          }
        }
      loop(Nil)
    }
    run(ZIO.scoped(for {
      calls <- Ref.make(0)
      backend <- application(_ => calls.update(_ + 1).as(answer))
      session <- seed(backend, human, Some(SessionId.unsafe("wire-notification-budget")))
      master = backend.application.master
      _ <- master.addSessionAgent(session.id, first)
      _ <- master.append(session.id, human, Chunk(MessagePayload.User("earlier prompt")))
      initial <- master.append(session.id, first, Chunk(MessagePayload.Assistant("earlier answer")))
      head <- Ref.make(initial.messages.lastOption.map(_.id))
      port <- TestWebSession.start(backend)
      client <- TestWebSession.connect(s"ws://127.0.0.1:$port/rpc", userId = Some(UserId("local-human")))
      inventory <- client.subscribeEvents("wire-inventory", SubscriptionScope.Sessions())
      scoped <- client.subscribeEvents("wire-chat", SubscriptionScope.Session(session.id))
      measurements <- ZIO.foreach(1 to 2) { index =>
        for {
          expected <- head.get
          outcome <- client.submitTurn(
            TurnSubmit.Target.Existing(session.id),
            first,
            AgentTask(s"prompt-$index"),
            human,
            expected
          )
          completed = outcome.asInstanceOf[TurnOutcome.Succeeded]
          _ <- head.set(completed.session.head)
          marker = AgentId(s"wire-marker-$index")
          _ <- backend.application.registerUser(marker)
          _ <- master.addSessionAgent(session.id, marker)
          sessionEvents <- throughMarker(client, scoped.subscriptionId, marker)
          inventoryEvents <- throughMarker(client, inventory.subscriptionId, marker)
          saved <- master.loadSession(session.id)
        } yield (index, completed, sessionEvents.dropRight(2), inventoryEvents.dropRight(1), saved)
      }
      executions <- calls.get
    } yield {
      assertEquals(executions, 2)
      assertEquals(scoped.messages.size, 2)
      measurements.foreach { (index, completed, sessionEvents, inventoryEvents, saved) =>
        assertEquals(sessionEvents.size, 6)
        assertEquals(inventoryEvents.size, 2)
        assertEquals(sessionEvents.size + inventoryEvents.size, 8)
        assertEquals(completed.session.messageCount, 2L + index * 2L)
        assertEquals(completed.session.head, saved.messages.lastOption.map(_.id))
        assert(sessionEvents.forall(_.subscriptionId == scoped.subscriptionId))
        assert(inventoryEvents.forall(_.subscriptionId == inventory.subscriptionId))
        assert(sessionEvents.sliding(2).forall(pair => pair.size < 2 || pair.last.sequence == pair.head.sequence + 1))
        assert(inventoryEvents.sliding(2).forall(pair => pair.size < 2 || pair.last.sequence == pair.head.sequence + 1))
        assert(inventoryEvents.forall(_.change match {
          case EventChange.Confirmed(_, messages, sessions) => messages.isEmpty && sessions.size == 1
          case _                                            => false
        }))
        val observedIds = sessionEvents
          .flatMap(_.change match {
            case EventChange.Pending(_, messages)      => messages.map(_.id)
            case EventChange.Confirmed(_, messages, _) => messages.map(_.id)
            case _                                     => Nil
          })
          .toSet
        assertEquals(observedIds, saved.messages.takeRight(2).map(_.id).toSet)
      }
    }))
  }

  private val unanswered = FunctionCall(
    FunctionCallId.unsafe("gap-B"),
    FunctionKey.unsafe("bash"),
    "PRIVATE-arguments",
    Some("PRIVATE-provider"),
    WorkspaceContext.Here
  )

  test("reopening a partial batch offers only confirmed rewind; reconcile a lost reply without generation or replay") {
    import scala.jdk.CollectionConverters.*
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    val id = SessionId.unsafe("rewind")
    val sibling = unanswered.copy(id = FunctionCallId.unsafe("done-A"))
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        root <- temporaryRoot
        path <- ZIO.attemptBlocking(Files.writeString(root.resolve("config.json"), config.toJson))
        open = ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => calls.update(_ + 1).as(answer))) ++ tools)
        saved <- ZIO.scoped {
          for {
            app <- open
            _ <- app.application.master.createSession(id, Chunk(first))
            session <- app.application.master.append(
              id,
              first,
              Seq(
                MessagePayload.User("PRIVATE-original"),
                MessagePayload.ToolCall(sibling),
                MessagePayload.ToolCall(unanswered),
                MessagePayload.ToolOutput(
                  FunctionGenericOutput(sibling.id, sibling.name, "PRIVATE-output", sibling.workspace)
                ),
                MessagePayload.User("PRIVATE-later")
              )
            )
          } yield session
        }
        app <- open
        master = app.application.master
        before <- master.listMessages
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openAuthenticatedConnection(UserId("local-human"))
        _ <- ZIO.addFinalizer(rpc.disconnect(connection))
        _ <- initializeUpload(rpc, connection, None)
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        stateWire = JsonRpc.Request(Json.Str("state"), SessionsState.method, SessionsState.Params(id)).toJson
        read = rpc.handle(stateWire, connection).map(r => decode[JsonRpc.Success[SessionState]](r.get).result)
        state <- read
        snapshot <- rpc
          .handle(JsonRpc.Request(Json.Str("get"), SessionsGet.method, SessionsGet.Params(id)).toJson, connection)
          .map(r => decode[JsonRpc.Success[SessionSnapshot]](r.get).result)
        point = state.toolRecovery.get.asInstanceOf[ToolRecovery.Rewind]
        rejected <- app.submit(human, TurnSubmit.Target.Existing(id), first, "PRIVATE-draft")
        move = SessionsMoveHead.Params(id, Some(point.observedHead), point.targetHead, Some(true))
        send = (params: SessionsMoveHead.Params) =>
          rpc.handle(JsonRpc.Request(Json.Str("move"), SessionsMoveHead.method, params).toJson, connection)
        unconfirmed <- send(move.copy(confirmRecovery = None))
        wrong <- send(move.copy(head = saved.messages(1).id))
        untouched <- master.loadSession(id)
        _ <- send(move).unit // discard the acknowledgement
        reconciled <- read
        duplicate <- send(move)
        after <- master.listMessages
        moved <- master.loadSession(id)
        providerCalls <- calls.get
      } yield {
        assertEquals(snapshot.toolRecovery, state.toolRecovery)
        assertEquals(
          point,
          ToolRecovery.Rewind(
            saved.messages.last.id,
            saved.messages.head.id,
            saved.messages.head.id,
            Seq(MissingToolCall(saved.messages(2).id, unanswered.id, unanswered.name)),
            4
          )
        )
        val failure = rejected.asInstanceOf[TurnOutcome.Failed]
        assertEquals(failure.acceptance, PromptAcceptance.NotAccepted)
        assertEquals(failure.error.message, point.guidance)
        assertEquals(untouched.messages, saved.messages)
        Seq(unconfirmed, wrong).foreach(r =>
          assertEquals(decode[JsonRpc.Failure](r.get).error.code, ErrorCode.Rejected)
        )
        assertEquals(decode[JsonRpc.Failure](duplicate.get).error.code, ErrorCode.Conflict)
        assertEquals(reconciled.head, Some(point.targetHead))
        assert(reconciled.canContinue && reconciled.toolRecovery.isEmpty)
        assertEquals(moved.messages, saved.messages.take(1))
        assertEquals(after.toSet, before.toSet)
        assertEquals(providerCalls, 0)
        val lines = logs.asScala.toList
        def contains(level: String, text: String) = lines.exists(l => l.contains(s"level=$level") && l.contains(text))
        assert(contains("ERROR", "Tool exchange incomplete"))
        assert(contains("INFO", "Tool recovery requested"))
        assert(contains("WARN", "Tool recovery outcome=blocked"))
        assert(contains("WARN", "Tool recovery outcome=conflict"))
        assert(contains("INFO", "Tool recovery outcome=moved"))
        assertEquals(lines.count(_.contains("outcome=moved")), 1)
        assert(lines.exists(l => l.contains("session=rewind") && l.contains("excluded=4") && l.contains("gap-B:bash")))
        assert(!lines.exists(_.contains("PRIVATE-")))
      }
    })
  }

  test("confirmed recovery refuses duplicate, cross-task and non-resumable histories and a changed head") {
    val call = MessagePayload.ToolCall(unanswered)
    val result = MessagePayload.ToolOutput(
      FunctionGenericOutput(unanswered.id, unanswered.name, "PRIVATE-output", unanswered.workspace)
    )
    val prompt = MessagePayload.User("PRIVATE-prompt")
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("no inference"))
        master = app.application.master
        _ <- ZIO.foreachDiscard(
          List(Seq(prompt, call, call), Seq(prompt, call, prompt, result), Seq(call), Seq(prompt, call))
        ) { path =>
          val id = SessionId.fresh()
          for {
            _ <- master.createSession(id, Chunk(first))
            saved <- master.append(id, first, path)
            stale = path.size == 2
            latest <- if stale then master.append(id, first, Seq(prompt)) else ZIO.succeed(saved)
            response <- app
              .moveSessionHead(SessionsMoveHead.Params(id, saved.ref.head, saved.messages.head.id, Some(true)))
              .either
            after <- master.loadSession(id)
          } yield {
            assertEquals(
              response.left.toOption.map(_.code),
              Some(if stale then ErrorCode.Conflict else ErrorCode.Rejected)
            )
            assertEquals(after, latest)
          }
        }
      } yield ()
    })
  }

  test("a disconnected live tool owns admission; no historical rewind until the worker finishes") {
    val git = RepositoryChangesToolDefinition
    val configuration = config.copy(agents =
      Map(first -> definition.copy(capabilities = AgentCapabilities(functions = Some(Set(git.Inspect, git.Commit)))))
    )
    val propose = Response.text(
      """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"live","type":"function","function":{"name":"gitCommit","arguments":"{\"message\":\"Model commit\"}"}}]},"finish_reason":"tool_calls"}]}"""
    )
    run(ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        requests <- Ref.make(0)
        app <- application(
          _ => requests.updateAndGet(_ + 1).map(n => if n == 1 then propose else answer),
          configuration,
          toolServices(Some(_ => entered.succeed(()) *> release.await.as(CommandOutput(0, false, "signed", false))))
        )
        id = SessionId.fresh()
        waiter <- app.submit(human, TurnSubmit.Target.New(Some(id)), first, "commit", allowGitCommit = true).fork
        _ <- entered.await
        _ <- waiter.interrupt
        master = app.application.master
        saved <- master.loadSession(id).repeatUntil(_.messages.last.payload.isInstanceOf[MessagePayload.ToolCall])
        rpc = new OrchestratorRpc(app)
        observer <- rpc.openAuthenticatedConnection(UserId("local-human"))
        _ <- ZIO.addFinalizer(rpc.disconnect(observer))
        _ <- initializeUpload(rpc, observer, None)
        state <- rpc
          .handle(JsonRpc.Request(Json.Str("state"), SessionsState.method, SessionsState.Params(id)).toJson, observer)
          .map(r => decode[JsonRpc.Success[SessionState]](r.get).result)
        move = SessionsMoveHead.Params(id, saved.ref.head, saved.messages.head.id, Some(true))
        reply <- rpc.handle(JsonRpc.Request(Json.Str("move"), SessionsMoveHead.method, move).toJson, observer)
        unchanged <- master.loadSession(id)
        _ <- release.succeed(())
        completed <- master.loadSession(id).repeatUntil(_.messages.last.payload.isInstanceOf[MessagePayload.Assistant])
      } yield {
        assertEquals(state.toolRecovery, Some(ToolRecovery.Active(saved.messages.last.id)))
        assertEquals(decode[JsonRpc.Failure](reply.get).error.code, ErrorCode.Busy)
        assertEquals(unchanged, saved)
        assertEquals(SessionState.from(completed).toolRecovery, None)
      }
    })
  }

  test("an unexpected recovery read failure logs only the requested guard and a safe failure outcome") {
    import scala.jdk.CollectionConverters.*
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("no inference"))
        id = SessionId.unsafe("unreadable")
        _ <- seed(app, human, Some(id))
        _ <- ZIO.attemptBlocking(
          Files.writeString(app.workspace.resolve("refs/sessions/unreadable.json"), "PRIVATE-corrupt")
        )
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        request = SessionsMoveHead.Params(id, Some(MessageId.sha256("old")), MessageId.sha256("target"), Some(true))
        response <- app.moveSessionHead(request).either
      } yield {
        assertEquals(response.left.toOption, Some(JsonRpc.Error.InternalError))
        assert(logs.asScala.exists(l => l.contains("level=ERROR") && l.contains("Tool recovery outcome=failed")))
        assert(!logs.asScala.exists(_.contains("PRIVATE-")))
      }
    })
  }

  test("pre-submission storage failures log their cause before becoming an Internal error") {
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    val missing = MessageId.sha256("missing-submission-message")
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("broken")))
        _ <- ZIO.attemptBlocking(
          Files.writeString(
            backend.workspace.resolve("refs/sessions/broken.json"),
            s"""{"agentIds":["${AgentId.value(human)}"],"head":"${MessageId.value(missing)}"}"""
          )
        )
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        _ <- initializeUpload(rpc, connection, Some(human))
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        reply <- rpc
          .handle(
            JsonRpc
              .Request(
                Json.Str("submit"),
                TurnSubmit.method,
                TurnSubmit.Params(TurnSubmit.Target.Existing(session.id), first, AgentTask("PRIVATE_PROMPT"), human)
              )
              .toJson,
            connection
          )
          .map(_.get)
        count <- calls.get
      } yield {
        assertEquals(reply.fromJson[JsonRpc.Failure].toOption.get.error, JsonRpc.Error.InternalError)
        assert(!reply.contains(MessageId.value(missing)))
        assert(!reply.contains("PRIVATE_PROMPT"))
        assertEquals(count, 0)
        assertEquals(logs.size(), 1)
        val line = logs.get(0)
        assert(line.contains("level=ERROR"))
        assert(line.contains("Configured domain operation failed"))
        assert(line.contains("session refers to missing message"))
        assert(line.contains(MessageId.value(missing)))
        assert(line.contains("rpcMethod=turn.submit"))
        assert(line.contains("sessionId=broken"))
        assert(line.contains(s"agentId=${AgentId.value(first)}"))
        assert(!line.contains("PRIVATE_PROMPT"))
      }
    })
  }

  test("accepted typed provider failure is sanitized and leaves prompt once; later submission succeeds") {
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ =>
          calls.updateAndGet(_ + 1).map {
            case 1 => Response.text("PRIVATE /secret credential").status(Status.InternalServerError)
            case _ => answer
          }
        )
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("failed")))
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        failed <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "keep")
        recovered <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "continue")
        loaded <- app.application.master.loadSession(session.id)
      } yield {
        val failure = failed.asInstanceOf[TurnOutcome.Failed]
        assertEquals(failure.acceptance, PromptAcceptance.Accepted)
        assertEquals(failure.session.get.messageCount, 1L)
        assert(failure.session.get.head.nonEmpty)
        assert(!failed.toJson.contains("\"messages\""))
        assert(!(failure: TurnOutcome).toJson.contains("PRIVATE"))
        assert(!(failure: TurnOutcome).toJson.contains("credential"))
        assert(logs.toString.contains("Session execution failed"))
        assert(logs.toString.contains("PRIVATE /secret credential"))
        assert(recovered.isInstanceOf[TurnOutcome.Succeeded])
        assertEquals(
          loaded.messages.map(_.payload),
          Chunk(MessagePayload.User("keep"), MessagePayload.User("continue"), MessagePayload.Assistant("answer"))
        )
      }
    })
  }

  test("provider defect returns terminal Unknown with safe snapshot and releases admission") {
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ =>
          calls.updateAndGet(_ + 1).flatMap {
            case 1 => ZIO.dieMessage("PRIVATE stack /secret credential")
            case _ => ZIO.succeed(answer)
          }
        )
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("defect")))
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        failed <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "keep")
        success <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "continue")
      } yield {
        val failure = failed.asInstanceOf[TurnOutcome.Failed]
        assertEquals(failure.acceptance, PromptAcceptance.Unknown)
        assertEquals(failure.session.get.messageCount, 1L)
        assert(failure.session.get.head.nonEmpty)
        assert(!failed.toJson.contains("\"messages\""))
        assert(!(failure: TurnOutcome).toJson.contains("PRIVATE"))
        assert(logs.toString.contains("Configured operation failed unexpectedly"))
        assert(logs.toString.contains("PRIVATE stack /secret credential"))
        assert(success.isInstanceOf[TurnOutcome.Succeeded])
      }
    })
  }

  for failProvider <- List(false, true) do
    test(s"independent sockets observe whole-turn ownership, mid-turn baselines and release: failure=$failProvider") {
      run(ZIO.scoped {
        for {
          entered <- Promise.make[Nothing, Unit]
          release <- Promise.make[Nothing, Unit]
          app <- application(_ =>
            entered.succeed(()) *> release.await *>
              ZIO.succeed(if failProvider then Response.text("Synthetic failure").status(Status.InternalServerError)
              else answer)
          )
          session <- seed(app, human, Some(SessionId.unsafe("observed-turn")))
          port <- fmgp.yallmo.server.TestWebSession.start(app)
          endpoint = s"ws://127.0.0.1:$port/rpc"
          actor <- fmgp.yallmo.server.TestWebSession.connect(endpoint, userId = Some(UserId("local-human")))
          observer <- fmgp.yallmo.server.TestWebSession.connect(endpoint)
          baseline <- observer.subscribeEvents("activity", SubscriptionScope.Sessions(), activity = true)
          turn <- actor.submitTurn(TurnSubmit.Target.Existing(session.id), first, AgentTask("observed"), human).fork
          _ <- entered.await
          start <- observer.nextEventUpdate(baseline.subscriptionId)
          // Opening on an independent connection after admission must not depend on witnessing the start event.
          late <- fmgp.yallmo.server.TestWebSession.connect(endpoint)
          during <- late.subscribeEvents("late", SubscriptionScope.Session(session.id), activity = true)
          _ <- actor.close
          stillRunning <- app.application.master.events.runningSessions
          _ <- release.succeed(())
          _ <- turn.await
          end <- observer
            .nextEventUpdate(baseline.subscriptionId)
            .repeatUntil(_.change match {
              case EventChange.Activity(_, false, _) => true
              case _                                 => false
            })
          lateEnd <- late
            .nextEventUpdate(during.subscriptionId)
            .repeatUntil(_.change match {
              case EventChange.Activity(_, false, _) => true
              case _                                 => false
            })
          after <- app.application.master.events.runningSessions
          reconnected <- fmgp.yallmo.server.TestWebSession.connect(endpoint)
          idle <- reconnected.subscribeEvents("idle", SubscriptionScope.Sessions(), activity = true)
        } yield {
          assertEquals(baseline.activity.map(_.running), Some(Seq.empty))
          val started = start.change.asInstanceOf[EventChange.Activity]
          assertEquals(started.sessionIds, Seq(session.id))
          assert(started.running)
          assertEquals(start.origin, None)
          assertEquals(during.activity.map(_.running), Some(Seq(session.id)))
          assert(during.activity.get.revision >= started.revision)
          assertEquals(stillRunning, Set(session.id))
          assertEquals(after, Set.empty)
          assertEquals(idle.activity.map(_.running), Some(Seq.empty))
          assertEquals(end.change, lateEnd.change)
          assert(end.change.asInstanceOf[EventChange.Activity].revision > started.revision)
        }
      })
    }

  test("independent sessions overlap providers; same-session Busy rejects without a second prompt") {
    run(ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        calls <- Ref.make(0)
        release <- Promise.make[Nothing, Unit]
        app <- application(_ =>
          calls.updateAndGet(_ + 1).flatMap(n => ZIO.when(n == 2)(entered.succeed(()))) *> release.await.as(answer)
        )
        backend = app
        one <- seed(backend, human, Some(SessionId.unsafe("one")))
        two <- seed(backend, human, Some(SessionId.unsafe("two")))
        a <- backend.submit(human, TurnSubmit.Target.Existing(one.id), first, "one").fork
        b <- backend.submit(human, TurnSubmit.Target.Existing(two.id), second, "two").fork
        _ <- entered.await
        busy <- backend.submit(human, TurnSubmit.Target.Existing(one.id), second, "must not append").either
        during <- app.application.master.loadSession(one.id)
        _ <- release.succeed(())
        _ <- a.join.zipPar(b.join)
      } yield {
        assertEquals(busy.left.toOption.map(_.code), Some(ErrorCode.Busy))
        assertEquals(during.messages.map(_.payload), Chunk(MessagePayload.User("one")))
      }
    })
  }

  test("expectedHead is checked under admission before membership/prompt writes; None skips") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("head")))
        stale <- backend
          .submit(
            AgentId("other-human"),
            TurnSubmit.Target.Existing(session.id),
            first,
            "no",
            Some(MessageId.unsafe("sha256:" + "a" * 64))
          )
          .either
        after <- app.application.master.loadSession(session.id)
        before <- calls.get
        success <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "yes")
        current = success.asInstanceOf[TurnOutcome.Succeeded].session
        matched <- backend.submit(
          human,
          TurnSubmit.Target.Existing(session.id),
          first,
          "matched",
          current.head
        )
      } yield {
        assertEquals(stale.left.toOption.map(_.code), Some(ErrorCode.Conflict))
        assertEquals(SessionSnapshot.from(after), session)
        assertEquals(before, 0)
        assert(matched.isInstanceOf[TurnOutcome.Succeeded])
      }
    })
  }

  test("selected assistants must be configured, never registered humans or arbitrary presence IDs") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("must not execute"))
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("selection")))
        rejected <- ZIO.foreach(List(human, AgentId("viewer")))(id =>
          backend.submit(human, TurnSubmit.Target.Existing(session.id), id, "no").either
        )
        after <- app.application.master.loadSession(session.id)
      } yield {
        assert(rejected.forall(_.left.toOption.exists(_.code == ErrorCode.Rejected)))
        assertEquals(after.messages, Chunk.empty)
      }
    })
  }

  test("disconnect interrupts only wait; same socket reads remain responsive while provider is blocked") {
    run(ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        finished <- Promise.make[Nothing, Unit]
        app <- application(_ => (entered.succeed(()) *> release.await.as(answer)).ensuring(finished.succeed(()).unit))
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        endpoint = s"ws://127.0.0.1:$port/rpc"
        client <- fmgp.yallmo.server.TestWebSession.connect(
          endpoint,
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        session <- seed(app, human, Some(SessionId.unsafe("disconnect")))
        wait <- client.submitTurn(TurnSubmit.Target.Existing(session.id), first, AgentTask("keep"), human).fork
        _ <- entered.await
        during <- client.loadSession(session.id)
        pendingCapture <- client.providerRequest(session.id)
        _ <- client.close
        lost <- wait.await
        observer <- fmgp.yallmo.server.TestWebSession.connect(
          endpoint,
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        busy <- observer
          .submitTurn(TurnSubmit.Target.Existing(session.id), first, AgentTask("not retried"), human)
          .either
        _ <- release.succeed(())
        _ <- finished.await
        after <- (ZIO.yieldNow *> observer.loadSession(session.id)).repeatUntil(_.messages.size == 2)
        diagnostic <- (ZIO.yieldNow *> observer.providerRequest(session.id)).repeatUntil(_.providerRequest.nonEmpty)
      } yield {
        assertEquals(during.messages.map(_.content.get), Chunk("keep"))
        assertEquals(pendingCapture.providerRequest, None)
        assert(diagnostic.toJson.contains("keep"))
        assertEquals(lost.causeOption.flatMap(_.failureOption), Some(OrchestratorClient.Error.Disconnected))
        assertEquals(
          busy.left.toOption.collect { case OrchestratorClient.Error.Remote(error) => error.code },
          Some(ErrorCode.Busy)
        )
        assertEquals(after.messages.map(_.content.get), Chunk("keep", "answer"))
      }
    })
  }

  test("authenticated turn recovery follows original execution across disconnect and never replays provider work") {
    run(ZIO.scoped {
      val owner = UserId("local-human")
      val token = "00000000-0000-0000-0000-000000000001"
      def initialize(rpc: OrchestratorRpc, connection: OrchestratorRpc.Connection) =
        rpc.handle(JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("test")).toJson, connection)
      def recover(rpc: OrchestratorRpc, connection: OrchestratorRpc.Connection) =
        rpc
          .handle(JsonRpc.Request(Json.Str("status"), TurnRecover.method, TurnRecover.Params(token)).toJson, connection)
          .map(value => decode[JsonRpc.Success[TurnRecover.Result]](value.get).result)
      for {
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1) *> entered.succeed(()) *> release.await.as(answer))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openAuthenticatedConnection(owner)
        _ <- initialize(rpc, connection)
        session <- seed(app, human, Some(SessionId.unsafe("recover-original")))
        request = TurnSubmit.Params(
          TurnSubmit.Target.Existing(session.id),
          first,
          AgentTask("keep"),
          human,
          recoveryId = Some(token)
        )
        waiter <- rpc.handle(JsonRpc.Request(Json.Str("turn"), TurnSubmit.method, request).toJson, connection).fork
        _ <- entered.await
        _ <- rpc.disconnect(connection)
        _ <- waiter.interrupt
        observer <- rpc.openAuthenticatedConnection(owner)
        _ <- ZIO.addFinalizer(rpc.disconnect(observer))
        _ <- initialize(rpc, observer)
        during <- recover(rpc, observer)
        other <- rpc.openAuthenticatedConnection(UserId("other"))
        _ <- ZIO.addFinalizer(rpc.disconnect(other))
        _ <- initialize(rpc, other)
        privateStatus <- recover(rpc, other)
        duplicate <- rpc.handle(JsonRpc.Request(Json.Str("duplicate"), TurnSubmit.method, request).toJson, observer)
        _ <- release.succeed(())
        terminal <- (ZIO.yieldNow *> recover(rpc, observer)).repeatUntil(_.isInstanceOf[TurnRecover.Result.Succeeded])
        after <- app.application.master.loadSession(session.id)
        count <- calls.get
      } yield {
        assertEquals(during, TurnRecover.Result.Running())
        assertEquals(privateStatus, TurnRecover.Result.Unknown())
        assertEquals(decode[JsonRpc.Failure](duplicate.get).error.code, ErrorCode.Conflict)
        assertEquals(terminal, TurnRecover.Result.Succeeded())
        assertEquals(after.messages.map(_.payload).size, 2)
        assertEquals(count, 1)
      }
    })
  }

  test("interrupting a local turn wait leaves server execution running once and the same socket usable") {
    run(ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1) *> entered.succeed(()) *> release.await.as(answer))
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        client <- fmgp.yallmo.server.TestWebSession.connect(
          s"ws://127.0.0.1:$port/rpc",
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        session <- seed(app, human, Some(SessionId.unsafe("abandoned")))
        wait <- client.submitTurn(TurnSubmit.Target.Existing(session.id), first, AgentTask("keep running"), human).fork
        _ <- entered.await
        interrupted <- wait.interrupt
        during <- client.loadSession(session.id)
        busy <- client.submitTurn(TurnSubmit.Target.Existing(session.id), first, AgentTask("not retried"), human).either
        _ <- release.succeed(())
        after <- (ZIO.yieldNow *> client.loadSession(session.id)).repeatUntil(_.messages.size == 2)
        executions <- calls.get
      } yield {
        assert(interrupted.isInterrupted)
        assertEquals(during.messages.map(_.content.get), Chunk("keep running"))
        assertEquals(
          busy.left.toOption.collect { case OrchestratorClient.Error.Remote(error) => error.code },
          Some(ErrorCode.Busy)
        )
        assertEquals(after.messages.map(_.content.get), Chunk("keep running", "answer"))
        assertEquals(executions, 1)
      }
    })
  }

  test("anonymous clients cannot gain authority from clientName") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("no execution"))
        rpc = new OrchestratorRpc(app)
        results <- ZIO.foreach(List("connected-repl-operator", "browser")) { clientName =>
          for {
            connection <- rpc.openConnection
            response <- rpc.handle(
              JsonRpc
                .Request(
                  Json.Str("init"),
                  Initialize.method,
                  Initialize.Params(clientName, None)
                )
                .toJson,
              connection
            )
            info = decode[JsonRpc.Success[Initialize.Result]](response.get).result
            rejected <- rpc.handle(
              JsonRpc
                .Request(
                  Json.Str("submit"),
                  TurnSubmit.method,
                  TurnSubmit.Params(TurnSubmit.Target.New(), first, AgentTask("rejected"), human)
                )
                .toJson,
              connection
            )
            _ <- rpc.disconnect(connection)
          } yield (info, decode[JsonRpc.Failure](rejected.get).error.code)
        }
      } yield results.foreach { case (info, code) =>
        assertEquals(info.identity.role, Role.Viewer)
        assertEquals(info.methods.size, 21)
        assert(info.methods.contains(SessionsActivity.method))
        assertEquals(code, ErrorCode.Forbidden)
      }
    })
  }

  test("operator capability is per connection and first initialized identity cannot change") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("no execution"))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        response <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("init"),
              Initialize.method,
              Initialize.Params("any-name", Some(human).map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
            )
            .toJson,
          connection
        )
        changed <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("change"),
              Initialize.method,
              Initialize.Params("any-name", Some(UserId("changed")))
            )
            .toJson,
          connection
        )
        tools <- rpc.handle(
          JsonRpc.Request(Json.Str("tools"), ToolsList.method, ToolsList.Params(first)).toJson,
          connection
        )
        _ <- rpc.disconnect(connection)
      } yield {
        val info = decode[JsonRpc.Success[Initialize.Result]](response.get).result
        assertEquals(
          info.methods.takeRight(17),
          List(
            TurnSubmit.method,
            TurnGenerate.method,
            TurnRecover.method,
            SessionsRename.method,
            SessionsArchive.method,
            SessionsMoveHead.method,
            SessionsCreate.method,
            BranchesSubmit.method,
            DiagnosticsRequest.method,
            BlobsUpload.method,
            AgentsInvoke.method,
            SpeechSynthesize.method,
            ScalamodeCapabilities.method,
            ProvidersList.method,
            ProvidersLoginStart.method,
            ProvidersLoginComplete.method,
            ProvidersLoginCancel.method
          )
        )
        assertEquals(info.notifications, List(EventsUpdate.method))
        assertEquals(decode[JsonRpc.Failure](changed.get).error.code, ErrorCode.Conflict)
        assertEquals(decode[JsonRpc.Success[ToolsList.Result]](tools.get).result, Chunk.empty)
      }
    })
  }

  test("turn waits schedule no read deadline even when the caller clock would expire every sleep immediately") {
    val noDeadline = new Clock {
      export Clock.ClockLive.{currentTime, currentDateTime, instant, javaClock, localDateTime, nanoTime, scheduler}
      def sleep(duration: => Duration)(using Trace): UIO[Unit] =
        ZIO.dieMessage(s"Unexpected client read deadline $duration")
    }
    run(ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        app <- application(_ => entered.succeed(()) *> release.await.as(answer))
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        client <- fmgp.yallmo.server.TestWebSession.connect(
          s"ws://127.0.0.1:$port/rpc",
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        session <- seed(app, human, Some(SessionId.unsafe("deadline")))
        wait <- client
          .submitTurn(TurnSubmit.Target.Existing(session.id), first, AgentTask("long"), human)
          .withClock(noDeadline)
          .fork
        _ <- entered.await
        _ <- release.succeed(())
        outcome <- wait.join
        before <- app.application.master.loadSession(session.id)
        generated <- client
          .generateTurn(
            TurnGenerate.Params(
              before.id,
              TurnGenerate.Mode.Regenerate(before.messages.last.id),
              before.messages.last.id,
              second,
              human
            )
          )
          .withClock(noDeadline)
        branch <- client
          .submitBranch(
            BranchesSubmit.Params(before.messages.last.id, first, BranchesSubmit.Task("long branch"), human)
          )
          .withClock(noDeadline)
        after <- app.application.master.loadSession(session.id)
      } yield {
        assert(outcome.isInstanceOf[TurnOutcome.Succeeded])
        assert(generated.isInstanceOf[GenerationOutcome.Succeeded])
        assert(branch.isInstanceOf[BranchOutcome.Succeeded])
        assertEquals(after, before)
      }
    })
  }

  test("closed application scope cannot hang new/existing submit or start provider work") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        owner <- Scope.make
        app <- application(_ => calls.update(_ + 1).as(answer)).provideEnvironment(ZEnvironment(owner))
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("closed")))
        _ <- owner.close(Exit.unit)
        created <- backend
          .submit(human, TurnSubmit.Target.New(Some(SessionId.unsafe("too-late"))), first, "too late")
          .either
        outcomes <- ZIO.foreach(1 to 20)(_ =>
          backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "too late").either
        )
        count <- calls.get
      } yield {
        assert(created.toOption.forall {
          case failed: TurnOutcome.Failed => failed.acceptance == PromptAcceptance.Unknown && failed.session.isEmpty;
          case _                          => false
        })
        assert(outcomes.forall {
          case Left(error)                       => error.code != ErrorCode.Busy
          case Right(failed: TurnOutcome.Failed) => failed.acceptance == PromptAcceptance.Unknown
          case _                                 => false
        })
        assertEquals(count, 0)
      }
    })
  }

  test("Origin-bearing browser can submit New and read diagnostics with its claimed author") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        environment <- (ZLayer.succeed(Client.Config.default.webSocketConfig(RpcWire.webSocketConfig)) ++
          ZLayer.succeed(
            zio.http.netty.NettyConfig.defaultWithFastShutdown
          ) ++ DnsResolver.default >>> Client.live).build
        replies <- zio.Queue.bounded[String](4)
        sessionId = SessionId.unsafe("browser-created")
        requests = List(
          JsonRpc
            .Request(
              Json.Str("init"),
              Initialize.method,
              Initialize.Params("browser", Some(human).map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
            )
            .toJson,
          JsonRpc
            .Request(
              Json.Str("submit"),
              TurnSubmit.method,
              TurnSubmit.Params(TurnSubmit.Target.New(Some(sessionId)), first, AgentTask("browser prompt"), human)
            )
            .toJson,
          JsonRpc
            .Request(Json.Str("diagnostic"), DiagnosticsRequest.method, DiagnosticsRequest.Params(sessionId))
            .toJson
        )
        socket = Handler
          .webSocket { channel =>
            for {
              remaining <- Ref.make(requests)
              sendNext = remaining
                .modify {
                  case head :: tail => (Some(head), tail)
                  case Nil          => (None, Nil)
                }
                .flatMap {
                  case Some(text) => channel.send(ChannelEvent.Read(WebSocketFrame.Text(text)))
                  case None       => channel.shutdown
                }
              _ <- channel.receiveAll {
                case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) => sendNext
                case ChannelEvent.Read(WebSocketFrame.Text(text)) => replies.offer(text) *> sendNext
                case _                                            => ZIO.unit
              }
            } yield ()
          }
          .withConfig(RpcWire.webSocketConfig)
        cookie <- TestWebSession.cookie(port, AgentId.value(human).stripPrefix("user-"))
        _ <- socket
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            Headers(Header.Custom("Cookie", cookie), Header.Custom("Origin", s"http://127.0.0.1:$port"))
          )
          .provideSomeEnvironment[Scope](_.add(environment.get[Client]))
        initialized <- replies.take
        submitted <- replies.take
        diagnostic <- replies.take
        stored <- app.application.master.loadSession(sessionId)
        count <- calls.get
      } yield {
        val info = decode[JsonRpc.Success[Initialize.Result]](initialized).result
        assertEquals(
          info.identity,
          Identity(
            UserId(AgentId.value(human).stripPrefix("user-")),
            Role.Operator,
            Chunk(human, UserId.websiteAgent(UserId(AgentId.value(human).stripPrefix("user-"))))
          )
        )
        assertEquals(
          info.methods.takeRight(17),
          List(
            TurnSubmit.method,
            TurnGenerate.method,
            TurnRecover.method,
            SessionsRename.method,
            SessionsArchive.method,
            SessionsMoveHead.method,
            SessionsCreate.method,
            BranchesSubmit.method,
            DiagnosticsRequest.method,
            BlobsUpload.method,
            AgentsInvoke.method,
            SpeechSynthesize.method,
            ScalamodeCapabilities.method,
            ProvidersList.method,
            ProvidersLoginStart.method,
            ProvidersLoginComplete.method,
            ProvidersLoginCancel.method
          )
        )
        assert(decode[JsonRpc.Success[TurnOutcome]](submitted).result.isInstanceOf[TurnOutcome.Succeeded])
        assert(decode[JsonRpc.Success[DiagnosticsRequest.Result]](diagnostic).result.providerRequest.nonEmpty)
        assertEquals(stored.messages.map(_.agentId), Chunk(human, first))
        assertEquals(
          stored.messages.map(_.payload),
          Chunk(MessagePayload.User("browser prompt"), MessagePayload.Assistant("answer"))
        )
        assertEquals(count, 1)
      }
    })
  }

  test("connection overload closes bounded waits without cancelling application tasks or leaking presence") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        allEntered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        app <- application(_ =>
          calls
            .updateAndGet(_ + 1)
            .flatMap(n =>
              ZIO.when(n == OrchestratorWSServer.MaxConnectionWorkers)(allEntered.succeed(()))
            ) *> release.await.as(answer)
        )
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        endpoint = s"ws://127.0.0.1:$port/rpc"
        client <- fmgp.yallmo.server.TestWebSession.connect(
          endpoint,
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        sessions <- ZIO.foreach(1 to OrchestratorWSServer.MaxConnectionWorkers)(n =>
          seed(app, human, Some(SessionId.unsafe(s"overload-$n")))
        )
        waits <- ZIO.foreach(sessions)(session =>
          client.submitTurn(TurnSubmit.Target.Existing(session.id), first, AgentTask("keep"), human).fork
        )
        _ <- allEntered.await
        overflow <- client.listSessions.either
        stopped <- ZIO.foreach(waits)(_.await)
        _ <- release.succeed(())
        observer <- fmgp.yallmo.server.TestWebSession.connect(
          endpoint,
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        stored <- ZIO.foreach(sessions)(session =>
          (ZIO.yieldNow *> observer.loadSession(session.id))
            .repeatUntil(_.messages.size == 2)
        )
        ids <- app.application.master.listAgentIds
        count <- calls.get
      } yield {
        assertEquals(overflow, Left(OrchestratorClient.Error.Disconnected))
        assert(stopped.forall(_.isFailure))
        assertEquals(count, OrchestratorWSServer.MaxConnectionWorkers)
        assert(stored.forall(_.messages.map(_.content.get) == Chunk("keep", "answer")))
        assert(ids.contains(human)) // Submitted humans intentionally survive connection cleanup.
      }
    })
  }

  test("turn.submit persists rendering guidance per conversation and projects only the selected ancestry to Codex") {
    run(ZIO.scoped {
      val capabilities = ClientCapabilities(true, false, false, false, false, false, false)
      val updated = capabilities.copy(markdown = false, images = true)
      val oldDirective = MessagePayload.Directive.fromClientCapabilities(capabilities)
      val newDirective = MessagePayload.Directive.fromClientCapabilities(updated)
      val claims = java.util.Base64.getUrlEncoder
        .withoutPadding()
        .encodeToString(
          """{"https://api.openai.com/auth":{"chatgpt_account_id":"fake"}}""".getBytes(
            java.nio.charset.StandardCharsets.UTF_8
          )
        )
      val credentials = fmgp.yallmo.orchestration.config
        .OAuthCredentialsConfig(s"header.$claims.signature", "fake-refresh", Long.MaxValue)
      val configuration = Config(
        agents = Map(first -> definition.copy(agentType = "ChatGPTAgent")),
        providers = Map(provider -> ProviderConfig.ChatGPT(Some(credentials)))
      )
      for {
        seen <- Ref.make(Vector.empty[String])
        app <- application(
          request =>
            request.body.asString.flatMap(body => seen.updateAndGet(_ :+ body)).map { requests =>
              Response.text(
                s"""data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","encrypted_content":"fixture-${requests.size}"},{"type":"message","phase":"final_answer","content":[{"type":"output_text","text":"answer"}]}]}}

"""
              )
            },
          configuration
        )
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openAuthenticatedConnection(UserId("local-human"))
        _ <- ZIO.addFinalizer(rpc.disconnect(connection))
        _ <- initializeUpload(rpc, connection, Some(human))
        submit = (target: TurnSubmit.Target, prompt: String, snapshot: Option[ClientCapabilities]) =>
          rpc
            .handle(
              JsonRpc
                .Request(
                  Json.Str(prompt),
                  TurnSubmit.method,
                  TurnSubmit.Params(target, first, AgentTask(prompt), human, clientCapabilities = snapshot)
                )
                .toJson,
              connection
            )
            .map(reply =>
              decode[JsonRpc.Success[TurnOutcome]](reply.get).result.asInstanceOf[TurnOutcome.Succeeded].session
            )
        initial <- submit(TurnSubmit.Target.New(), "initial", Some(capabilities))
        isolated <- submit(TurnSubmit.Target.New(), "isolated", None)
        target = TurnSubmit.Target.Existing(initial.id)
        _ <- submit(target, "same", Some(capabilities))
        omitted <- submit(target, "omitted", None)
        changed <- submit(target, "changed", Some(updated))
        stored <- app.application.master.loadSession(changed.id)
        other <- app.application.master.loadSession(isolated.id)
        regenerated <- app.generate(changed.id, TurnGenerate.Mode.Regenerate(omitted.head.get), changed.head.get, first)
        fork <- app.application.master.loadSession(regenerated.asInstanceOf[GenerationOutcome.Succeeded].session.id)
        requests <- seen.get
      } yield {
        val inputMessages = stored.messages.filter(message =>
          message.payload.isInstanceOf[MessagePayload.Directive] || message.payload.isInstanceOf[MessagePayload.User]
        )
        assertEquals(
          inputMessages.map(_.payload),
          Seq(
            oldDirective,
            Message.User("initial"),
            Message.User("same"),
            Message.User("omitted"),
            newDirective,
            Message.User("changed")
          )
        )
        assertEquals(inputMessages(1).parentId, Some(inputMessages.head.id))
        assertEquals(inputMessages(4).parentId, omitted.head)
        assertEquals(inputMessages(5).parentId, Some(inputMessages(4).id))
        assertEquals(inputMessages.map(_.agentId).distinct, Seq(human))
        assert(!other.messages.exists(_.payload.isInstanceOf[MessagePayload.Directive]))
        assertEquals(
          fork.messages.collect { case message if message.payload == oldDirective => message.id },
          Seq(inputMessages.head.id)
        )
        assert(!fork.messages.exists(_.payload == newDirective))

        val bodies = requests.map(ujson.read(_))
        val inputs = bodies.map(_("input").arr.toVector)
        def texts(items: Seq[ujson.Value], role: String) = items
          .filter(_.obj.get("role").exists(_.str == role))
          .map(_("content")(0)("text").str)
        assert(bodies.forall(_("instructions").str.nonEmpty))
        assertEquals(
          inputs.map(texts(_, "developer")),
          Vector(
            Vector(oldDirective.text),
            Vector.empty,
            Vector(oldDirective.text),
            Vector(oldDirective.text),
            Vector(newDirective.text),
            Vector(oldDirective.text)
          )
        )
        assertEquals(inputs.head.map(_("role").str), Vector("developer", "user"))
        assertEquals(inputs(4).takeRight(2).map(_("role").str), Vector("developer", "user"))
        assertEquals(texts(inputs(4).takeRight(2), "user"), Vector("changed"))
        assertEquals(
          inputs(4).flatMap(_.obj.get("encrypted_content").map(_.str)),
          Vector("fixture-1", "fixture-3", "fixture-4")
        )
        assertEquals(texts(inputs.last, "user"), Vector("initial", "same", "omitted"))
        assert(!inputs.last.exists(_.obj.contains("encrypted_content")))
      }
    })
  }

  test("server continuation policy survives same-binding turns but resets on explicit reset, switch and restart") {
    run(ZIO.scoped {
      for {
        seen <- Ref.make(Vector.empty[String])
        root <- temporaryRoot
        payload = java.util.Base64.getUrlEncoder
          .withoutPadding()
          .encodeToString(
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"fake"}}""".getBytes(
              java.nio.charset.StandardCharsets.UTF_8
            )
          )
        credentials = fmgp.yallmo.orchestration.config
          .OAuthCredentialsConfig(s"header.$payload.signature", "fake-refresh", Long.MaxValue)
        configuration = Config(
          agents = Map(
            first -> definition.copy(agentType = "ChatGPTAgent"),
            second -> definition.copy(agentType = "ChatGPTAgent")
          ),
          providers = Map(provider -> ProviderConfig.ChatGPT(Some(credentials)))
        )
        path <- ZIO.attemptBlocking(Files.writeString(root.resolve("config.json"), configuration.toJson))
        client = fakeClient(request =>
          request.body.asString.flatMap(body => seen.updateAndGet(_ :+ body)).map { requests =>
            Response.text(
              s"""data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","encrypted_content":"private-${requests.size}","summary":[{"type":"summary_text","text":"summary"}]},{"type":"message","phase":"commentary","content":[{"type":"output_text","text":"working"}]},{"type":"message","phase":"final_answer","content":[{"type":"output_text","text":"answer"}]}]}}

"""
            )
          }
        )
        owner <- Scope.make
        app <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(client) ++ tools)
          .provideEnvironment(ZEnvironment(owner))
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("continuation")))
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "first")
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "same")
        diagnostic <- backend.providerRequest(session.id)
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "reset", resetContinuation = true)
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "after reset")
        beforeRewrite <- app.application.master.loadSession(session.id)
        continuationProvider = fmgp.yallmo.model.llm.ProviderId.unsafe("openai-codex-responses")
        stale = MessagePayload.Reasoning(
          Some("different summary"),
          fmgp.yallmo.model.llm.ProviderContinuation(continuationProvider, None, "private-1")
        )
        fresh = MessagePayload.Reasoning(
          Some("fresh"),
          fmgp.yallmo.model.llm.ProviderContinuation(continuationProvider, None, "private-after-rebase")
        )
        program = new AgentInstance[Any] {
          val id = first
          def next(task: AgentTask, context: StaticContext[Any], current: RunContext) =
            ZIO.dieMessage("Managed entry point required")
          override def nextManaged(
              task: AgentTask,
              context: StaticContext[Any],
              current: RunContext,
              history: ManagedHistory
          ) =
            for {
              initial <- history.initialMessages
              _ <- history.rebase(initial(initial.size - 2).id, initial.last.id, None)
              _ <- history.messages
            } yield AgentTurn(
              Some(MessagePayload.Assistant("compacted")),
              AgentDecision.FinalAnswer("compacted"),
              Chunk(stale, fresh)
            )
        }
        rewritten <- app.application.master.submit(
          session.id,
          human,
          AgentTask("shorten"),
          new AgentRunner[Any](Map.empty).execution(program, StaticContext[Any]("Synthetic"))
        )
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "after shortening")
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), second, "switch")
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "switch back")
        _ <- owner.close(Exit.unit)
        restarted <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(client) ++ tools)
        result <- restarted
          .submit(human, TurnSubmit.Target.Existing(session.id), first, "unknown after restart")
        stored <- restarted.application.master.loadSession(session.id)
        latestAnswer = stored.messages.reverseIterator.find(_.payload.isInstanceOf[MessagePayload.Assistant]).get
        regenerated <- restarted.generate(
          session.id,
          TurnGenerate.Mode.Regenerate(latestAnswer.id),
          stored.messages.last.id,
          first
        )
        forkId = regenerated.asInstanceOf[GenerationOutcome.Succeeded].session.id
        same <- restarted.application.master
          .append(forkId, human, Chunk(MessagePayload.User("same after regeneration")))
        _ <- restarted.generate(forkId, TurnGenerate.Mode.Continue, same.messages.last.id, first)
        switched <- restarted.application.master
          .append(forkId, human, Chunk(MessagePayload.User("switch while continuing")))
        continued <- restarted.generate(forkId, TurnGenerate.Mode.Continue, switched.messages.last.id, second)
        rpc = new OrchestratorRpc(restarted)
        connection <- rpc.openAuthenticatedConnection(UserId("local-human"))
        _ <- ZIO.addFinalizer(rpc.disconnect(connection))
        _ <- initializeUpload(rpc, connection, None)
        move = SessionsMoveHead.Params(
          forkId,
          continued.asInstanceOf[GenerationOutcome.Succeeded].session.head,
          stored.messages.last.id
        )
        moved <- rpc.handle(JsonRpc.Request(Json.Str("move"), SessionsMoveHead.method, move).toJson, connection)
        imported <- restarted.application.master.append(forkId, human, Chunk(MessagePayload.User("after head move")))
        _ <- restarted.generate(forkId, TurnGenerate.Mode.Continue, imported.messages.last.id, second)
        original <- restarted.application.master.loadSession(session.id)
        requests <- seen.get
        inventory <- restarted.application.master.listMessages
      } yield {
        assertEquals(
          rewritten.session.messages.map(_.payload),
          Chunk(MessagePayload.User("shorten"), MessagePayload.Assistant("compacted"), stale, fresh)
        )
        assert(beforeRewrite.messages.forall(inventory.contains))
        assert(rewritten.session.messages.forall(inventory.contains))
        def reasoning(body: String) =
          ujson.read(body)("input").arr.toVector.flatMap(item => item.obj.get("encrypted_content").map(_.str))
        assert(result.isInstanceOf[TurnOutcome.Succeeded])
        assertEquals(result.asInstanceOf[TurnOutcome.Succeeded].result.text, "answer")
        assertEquals(
          stored.messages.takeRight(2).map(_.payload),
          Seq(
            MessagePayload.Assistant("working", Some(AssistantPhase.Commentary)),
            MessagePayload.Assistant("answer", Some(AssistantPhase.FinalAnswer))
          )
        )
        def phases(body: String) = ujson.read(body)("input").arr.toVector.flatMap(_.obj.get("phase").map(_.str))
        assertEquals(phases(requests(1)), Vector("commentary", "final_answer"))
        assertEquals(phases(requests(8)), phases(requests(7))) // Regeneration retains the original prompt's prefix.
        assertEquals(
          requests.map(reasoning),
          Vector(
            Vector.empty,
            Vector("private-1"),
            Vector.empty,
            Vector("private-3"),
            Vector("private-after-rebase"),
            Vector.empty,
            Vector.empty,
            Vector.empty,
            Vector.empty, // Regenerate never inherits the source's private continuations.
            Vector("private-9"), // Only the destination's new continuation survives a same-agent Continue.
            Vector.empty, // Switched agent.
            Vector.empty // Moving the head imported an unrelated continuation, even though the agent didn't change.
          )
        )
        assert(requests.forall(body => ujson.read(body).obj.get("tools").forall(_.arr.isEmpty)))
        assert(diagnostic.toJson.contains("<redacted>"))
        assert(!diagnostic.toJson.contains("private-1"))
        assert(!diagnostic.toJson.contains("fake-refresh"))
        assert(!diagnostic.toJson.contains("header."))
        assertEquals(decode[JsonRpc.Success[SessionState]](moved.get).result.head, Some(stored.messages.last.id))
        assertEquals(original, stored)
        assert(!regenerated.toJson.contains("private-"))
        assertEquals(stored.messages.count(_.payload.isInstanceOf[MessagePayload.Reasoning]), 6)
        assertEquals(stored.messages.count(_.payload.isInstanceOf[MessagePayload.User]), 5)
        assert(!SessionSnapshot.from(stored).toJson.contains("private-"))
      }
    })
  }

  test("request diagnostics return actual provider bodies, isolate concurrent sessions and survive reconnect") {
    run(ZIO.scoped {
      for {
        seen <- Ref.make(Set.empty[Json.Obj])
        app <- application(request =>
          request.body.asString.flatMap(body =>
            ZIO
              .fromEither(body.fromJson[Json.Obj])
              .mapError(new Exception(_))
              .flatMap(value => seen.update(_ + value))
              .as(answer)
          )
        )
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        endpoint = s"ws://127.0.0.1:$port/rpc"
        client <- fmgp.yallmo.server.TestWebSession.connect(
          endpoint,
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        one <- seed(app, human, Some(SessionId.unsafe("debug-one")))
        two <- seed(app, human, Some(SessionId.unsafe("debug-two")))
        empty <- client.providerRequest(one.id)
        _ <- client
          .submitTurn(TurnSubmit.Target.Existing(one.id), first, AgentTask("only-one"), human)
          .zipPar(client.submitTurn(TurnSubmit.Target.Existing(two.id), second, AgentTask("only-two"), human))
        firstCapture <- client.providerRequest(one.id)
        secondCapture <- client.providerRequest(two.id)
        bodies <- seen.get
        _ <- client.close
        observer <- fmgp.yallmo.server.TestWebSession.connect(
          endpoint,
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        retained <- observer.providerRequest(one.id)
        sessions <- observer.listSessions
      } yield {
        assertEquals(empty.providerRequest, None)
        val documents = List(firstCapture.providerRequest.get, secondCapture.providerRequest.get)
        assertEquals(
          documents.map(document => document.fields.toMap.apply("payload").asInstanceOf[Json.Obj]).toSet,
          bodies
        )
        assert(firstCapture.toJson.contains("only-one")); assert(!firstCapture.toJson.contains("only-two"))
        assert(secondCapture.toJson.contains("only-two")); assert(!secondCapture.toJson.contains("only-one"))
        assertEquals(retained, firstCapture)
        assertEquals(sessions.size, 2)
        assert(!retained.toJson.contains("-request.json"))
        assert(!retained.toJson.contains(app.workspace.toString))
      }
    })
  }

  test("typed failures and defects retain the latest attempted request instead of the earlier successful capture") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ =>
          calls.updateAndGet(_ + 1).flatMap {
            case 1 => ZIO.succeed(answer)
            case 2 => ZIO.succeed(Response.text("PRIVATE provider error").status(Status.InternalServerError))
            case _ => ZIO.dieMessage("PRIVATE provider defect")
          }
        )
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("diagnostic-failures")))
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "success")
        before <- backend.providerRequest(session.id)
        failed <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "typed-failure")
        typed <- backend.providerRequest(session.id)
        defect <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "defect-failure")
        after <- backend.providerRequest(session.id)
      } yield {
        assert(failed.isInstanceOf[TurnOutcome.Failed]); assert(defect.isInstanceOf[TurnOutcome.Failed])
        assert(typed.toJson.contains("typed-failure")); assert(after.toJson.contains("defect-failure"))
        assertNotEquals(before, typed); assertNotEquals(typed, after)
        assert(!typed.toJson.contains("PRIVATE")); assert(!after.toJson.contains("PRIVATE"))
      }
    })
  }

  test("a turn without provider work clears the earlier capture and new server instances have no capture index") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        configuration = config.copy(agents =
          config.agents
            .updated(second, AgentConfig("EchoAgent"))
        )
        path <- ZIO.attemptBlocking(Files.writeString(root.resolve("config.json"), configuration.toJson))
        owner <- Scope.make
        app <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => ZIO.succeed(answer))) ++ tools)
          .provideEnvironment(ZEnvironment(owner))
        session <- seed(app, human, Some(SessionId.unsafe("no-stale-capture")))
        _ <- app.submit(human, TurnSubmit.Target.Existing(session.id), first, "captured")
        before <- app.providerRequest(session.id)
        _ <- app.submit(human, TurnSubmit.Target.Existing(session.id), second, "no-provider")
        cleared <- app.providerRequest(session.id)
        _ <- app.submit(human, TurnSubmit.Target.Existing(session.id), first, "captured-again")
        _ <- owner.close(Exit.unit)
        restarted <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => ZIO.succeed(answer))) ++ tools)
        absent <- restarted.providerRequest(session.id)
      } yield {
        assert(before.providerRequest.nonEmpty)
        assertEquals(cleared.providerRequest, None)
        assertEquals(absent.providerRequest, None)
      }
    })
  }

  test("diagnostic reads bound files, reject corrupt data and symlinks, and tolerate a deleted capture") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.succeed(answer))
        backend = app
        session <- seed(backend, human, Some(SessionId.unsafe("capture-limits")))
        _ <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "small")
        valid <- backend.providerRequest(session.id)
        turnId = ujson.read(valid.toJson)("providerRequest")("turnId").str
        path = backend.workspace.resolve("logs").resolve("debug").resolve(s"$turnId-request.json")
        _ <- ZIO.attemptBlocking(Files.writeString(path, "x" * (DiagnosticsRequest.MaxCaptureBytes + 1)))
        large <- backend.providerRequest(session.id).either
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        client <- fmgp.yallmo.server.TestWebSession.connect(
          s"ws://127.0.0.1:$port/rpc",
          userId = Some(UserId(AgentId.value(human).stripPrefix("user-")))
        )
        oversizedReply <- client.providerRequest(session.id).either
        stillConnected <- client.listSessions
        _ <- ZIO.attemptBlocking(Files.writeString(path, "{broken json"))
        corrupt <- backend.providerRequest(session.id).either
        _ <- ZIO.attemptBlocking(Files.delete(path))
        missing <- backend.providerRequest(session.id)
        secret <- ZIO.attemptBlocking(
          Files.writeString(backend.workspace.resolve("private.json"), "{\"secret\":\"PRIVATE\"}")
        )
        _ <- ZIO.acquireRelease(ZIO.attemptBlocking(Files.createSymbolicLink(path, secret)))(_ =>
          ZIO.attemptBlocking(Files.deleteIfExists(path)).orDie
        )
        symlink <- backend.providerRequest(session.id).either
        unknown <- backend.providerRequest(SessionId.unsafe("unknown")).either
      } yield {
        assertEquals(large.left.toOption.map(_.code), Some(ErrorCode.Rejected))
        assertEquals(
          oversizedReply.left.toOption.collect { case OrchestratorClient.Error.Remote(error) =>
            error.code
          },
          Some(ErrorCode.Rejected)
        )
        assertEquals(stillConnected.map(_.id), Chunk(session.id))
        assertEquals(corrupt.left.toOption.map(_.code), Some(ErrorCode.Rejected))
        assertEquals(missing.providerRequest, None)
        assertEquals(symlink.left.toOption.map(_.code), Some(ErrorCode.Rejected))
        assertEquals(unknown.left.toOption.map(_.code), Some(ErrorCode.NotFound))
        assert(!symlink.toString.contains("PRIVATE")); assert(!symlink.toString.contains(secret.toString))
      }
    })
  }

  test("diagnostics require initialization and operator permission, not clientName or a submitted file path") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("diagnostics must not execute"))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        uninitialized <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("read"),
              DiagnosticsRequest.method,
              DiagnosticsRequest.Params(SessionId.unsafe("missing"))
            )
            .toJson,
          connection
        )
        replies <- ZIO.foreach(List("operator-debug", "browser")) { clientName =>
          for {
            viewer <- rpc.openConnection
            initialized <- rpc.handle(
              JsonRpc
                .Request(
                  Json.Str("init"),
                  Initialize.method,
                  Initialize.Params(clientName, None.map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
                )
                .toJson,
              viewer
            )
            result <- rpc.handle(
              JsonRpc
                .Request(
                  Json.Str("read"),
                  DiagnosticsRequest.method,
                  DiagnosticsRequest.Params(SessionId.unsafe("missing"))
                )
                .toJson,
              viewer
            )
            _ <- rpc.disconnect(viewer)
          } yield (
            decode[JsonRpc.Success[Initialize.Result]](initialized.get).result,
            decode[JsonRpc.Failure](result.get).error.code
          )
        }
        _ <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("init"),
              Initialize.method,
              Initialize.Params("operator", Some(human).map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
            )
            .toJson,
          connection
        )
        invalid <- rpc.handle(
          JsonRpc
            .Request(Json.Str("bad"), DiagnosticsRequest.method, Json.Obj("sessionId" -> Json.Str("../private")))
            .toJson,
          connection
        )
        _ <- rpc.disconnect(connection)
      } yield {
        assertEquals(decode[JsonRpc.Failure](uninitialized.get).error.code, ErrorCode.Unauthorized)
        replies.foreach { case (info, code) =>
          assert(!info.methods.contains(DiagnosticsRequest.method)); assertEquals(code, ErrorCode.Forbidden)
        }
        assertEquals(decode[JsonRpc.Failure](invalid.get).error, JsonRpc.Error.InvalidParams)
      }
    })
  }

  test("blobs.upload authorization and discovery require initialized configured operators") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("Upload must never invoke a provider"))
        rpc = new OrchestratorRpc(app)
        uninitialized <- rpc.openConnection
        command = BlobsUpload.Params.Begin(BlobId.fresh(), 0)
        before <- uploadCall(rpc, uninitialized, command)
        replies <- ZIO.foreach(List(None, Some(AgentId("")))) { claimed =>
          for {
            connection <- rpc.openConnection
            initialized <- initializeUpload(rpc, connection, claimed)
            rejected <- uploadCall(rpc, connection, command)
            _ <- rpc.disconnect(connection)
          } yield (initialized, rejected)
        }
        _ <- rpc.disconnect(uninitialized)
      } yield {
        assertEquals(decode[JsonRpc.Failure](before).error.code, ErrorCode.Unauthorized)
        // Blank identities are rejected by the UserId codec and remain uninitialized.
        replies.foreach { case (initialized, rejected) =>
          initialized
            .fromJson[JsonRpc.Success[Initialize.Result]]
            .foreach(value => assert(!value.result.methods.contains(BlobsUpload.method)))
          assert(
            Set(ErrorCode.Forbidden, ErrorCode.Unauthorized).contains(decode[JsonRpc.Failure](rejected).error.code)
          )
        }
      }
    })
  }

  test(
    "blobs.upload validates canonical bounded base64 and offsets, isolates same-user connections, and wakes awaiters"
  ) {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("Upload must never invoke a provider"))
        rpc = new OrchestratorRpc(app)
        owner <- rpc.openConnection
        alien <- rpc.openConnection
        info <- initializeUpload(rpc, owner, Some(human))
        _ <- initializeUpload(rpc, alien, Some(human))
        id = BlobId.fresh()
        begun <- uploadCall(rpc, owner, BlobsUpload.Params.Begin(id, 3))
        _ = assertEquals(decode[JsonRpc.Success[BlobsUpload.Result]](begun).result, BlobsUpload.Result.Begun(id))
        waiter <- app.application.master.readBlob(id, BlobUploadLimits.AwaitTimeout).either.fork
        _ <- (ZIO.yieldNow *> waiter.status).repeatUntil(_.isInstanceOf[Fiber.Status.Suspended])
        invalid <- ZIO.foreach(
          List("!", "AQ", "AR==", "AQ==\n", "A" * (BlobsUpload.MaxEncodedChunkChars + 1), "AAAA" * 21846)
        ) { encoded =>
          uploadCall(rpc, owner, BlobsUpload.Params.Append(id, 0, encoded))
        }
        unauthorized <- ZIO.foreach(
          List[BlobsUpload.Params](
            BlobsUpload.Params.Append(id, 0, "AQID"),
            BlobsUpload.Params.Complete(id),
            BlobsUpload.Params.Abort(id)
          )
        )(uploadCall(rpc, alien, _))
        foreignDuplicate <- uploadCall(rpc, alien, BlobsUpload.Params.Begin(id, 0))
        badOffset <- uploadCall(rpc, owner, BlobsUpload.Params.Append(id, 1, "AQID"))
        appended <- uploadCall(rpc, owner, BlobsUpload.Params.Append(id, 0, "AQID"))
        pending <- waiter.poll
        duplicate <- uploadCall(rpc, owner, BlobsUpload.Params.Begin(id, 0))
        completed <- uploadCall(rpc, owner, BlobsUpload.Params.Complete(id))
        result <- waiter.join
        _ <- rpc.disconnect(owner)
        _ <- rpc.disconnect(alien)
        sessions <- app.application.master.listSessions
        messages <- app.application.master.listMessages
      } yield {
        assert(decode[JsonRpc.Success[Initialize.Result]](info).result.methods.contains(BlobsUpload.method))
        invalid.foreach(value => assertEquals(decode[JsonRpc.Failure](value).error, JsonRpc.Error.InvalidParams))
        unauthorized.foreach(value => assertEquals(decode[JsonRpc.Failure](value).error.code, ErrorCode.NotFound))
        assertEquals(decode[JsonRpc.Failure](foreignDuplicate).error.code, ErrorCode.Conflict)
        assertEquals(decode[JsonRpc.Failure](badOffset).error.code, ErrorCode.Rejected)
        assertEquals(decode[JsonRpc.Failure](duplicate).error.code, ErrorCode.Conflict)
        assertEquals(
          decode[JsonRpc.Success[BlobsUpload.Result]](appended).result,
          BlobsUpload.Result.Appended(id, 3)
        )
        assertEquals(pending, None)
        assertEquals(decode[JsonRpc.Success[BlobsUpload.Result]](completed).result, BlobsUpload.Result.Completed(id))
        assertEquals(result, Right(Blob(id, Chunk[Byte](1, 2, 3))))
        assertEquals(sessions, Chunk.empty)
        assertEquals(messages, Chunk.empty)
      }
    })
  }

  test("blobs.upload disconnect races cannot leak newly admitted uploads; Abort is cleanup only") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("Upload must never invoke a provider"))
        rpc = new OrchestratorRpc(app)
        owner <- rpc.openConnection
        _ <- initializeUpload(rpc, owner, Some(human))
        id = BlobId.fresh()
        begun <- uploadCall(rpc, owner, BlobsUpload.Params.Begin(id, 3))
        _ = assertEquals(decode[JsonRpc.Success[BlobsUpload.Result]](begun).result, BlobsUpload.Result.Begun(id))
        waiter <- app.application.master.readBlob(id, BlobUploadLimits.AwaitTimeout).either.fork
        _ <- (ZIO.yieldNow *> waiter.status).repeatUntil(_.isInstanceOf[Fiber.Status.Suspended])
        _ <- uploadCall(rpc, owner, BlobsUpload.Params.Append(id, 0, "AQ=="))
        _ <- uploadCall(rpc, owner, BlobsUpload.Params.Abort(id))
        aborted <- waiter.join
        racedId = BlobId.fresh()
        _ <- uploadCall(rpc, owner, BlobsUpload.Params.Begin(racedId, 3)).zipPar(rpc.disconnect(owner))
        absent <- app.application.master.readBlob(racedId, BlobUploadLimits.AwaitTimeout).either
        remaining <- app.application.master.listBlobIds
      } yield {
        // Suspension alone does not prove the bounded wait has captured its dependency yet.
        assert(
          aborted == Left(YallmoError.BlobUploadFailed(BlobUploadFailure.Aborted)) ||
            aborted == Left(YallmoError.BlobMissing(id))
        )
        assertEquals(absent, Left(YallmoError.BlobMissing(racedId)))
        assertEquals(remaining, Chunk.empty)
      }
    })
  }

  test("connection maps drop terminal uploaders automatically without new traffic") {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("Upload must never invoke a provider"))
        rpc = new OrchestratorRpc(app)
        owner <- rpc.openConnection
        _ <- initializeUpload(rpc, owner, Some(human))
        time <- Ref.make(0L)
        sleeping <- Promise.make[Nothing, Unit]
        wake <- Promise.make[Nothing, Unit]
        clock = new Clock {
          export Clock.ClockLive.{currentTime, currentDateTime, javaClock, localDateTime, scheduler, instant}
          def nanoTime(using Trace): UIO[Long] = time.get
          def sleep(duration: => Duration)(using Trace): UIO[Unit] =
            if duration == BlobUploadLimits.IdleTimeout then sleeping.succeed(()) *> wake.await
            else ZIO.never
        }
        id = BlobId.fresh()
        _ <- uploadCall(rpc, owner, BlobsUpload.Params.Begin(id, 1)).withClock(clock)
        _ <- sleeping.await
        before <- owner.uploads.get
        _ <- time.set(10.seconds.toNanos)
        _ <- wake.succeed(())
        after <- (ZIO.yieldNow *> owner.uploads.get).repeatUntil(_.isEmpty)
        replacement <- uploadCall(rpc, owner, BlobsUpload.Params.Begin(id, 0))
        _ <- uploadCall(rpc, owner, BlobsUpload.Params.Complete(id))
        completed <- owner.uploads.get
        _ <- rpc.disconnect(owner)
      } yield {
        assertEquals(before.size, 1)
        assertEquals(after.size, 0)
        assertEquals(decode[JsonRpc.Success[BlobsUpload.Result]](replacement).result, BlobsUpload.Result.Begun(id))
        assertEquals(completed.size, 0)
      }
    })
  }

  test("WebSocket upload control remains responsive while an early orchestrator await is pending") {
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    run(ZIO.scoped {
      for {
        _ <- MainServer.configureLogging(LogLevel.Trace, capture).build
        app <- application(_ => ZIO.dieMessage("Upload must never invoke a provider"))
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        channelReady <- Promise.make[Nothing, WebSocketChannel]
        replies <- Queue.unbounded[String]
        socket = Handler.webSocket { channel =>
          channel.receiveAll {
            case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) =>
              channelReady.succeed(channel).unit
            case ChannelEvent.Read(WebSocketFrame.Text(value)) => replies.offer(value).unit
            case _                                             => ZIO.unit
          }
        }
        environment <- Client.default.build
        cookie <- TestWebSession.cookie(port, AgentId.value(human).stripPrefix("user-"))
        _ <- socket
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            Headers(Header.Custom("Cookie", cookie), Header.Custom("Origin", s"http://127.0.0.1:$port"))
          )
          .provideSomeEnvironment[Scope](_.add(environment.get[Client]))
        channel <- channelReady.await
        send = (method: String, params: Json) =>
          channel.send(
            ChannelEvent.Read(WebSocketFrame.Text(JsonRpc.Request(Json.Str("request"), method, params).toJson))
          ) *> replies.take
        _ <- send(
          Initialize.method,
          Initialize.Params("test", Some(UserId("local-human"))).toJsonAST.toOption.get
        )
        id = BlobId.fresh()
        begun <- send(BlobsUpload.method, (BlobsUpload.Params.Begin(id, 3): BlobsUpload.Params).toJsonAST.toOption.get)
        _ = assertEquals(decode[JsonRpc.Success[BlobsUpload.Result]](begun).result, BlobsUpload.Result.Begun(id))
        waiter <- app.application.master.readBlob(id, BlobUploadLimits.AwaitTimeout).fork
        _ <- (ZIO.yieldNow *> waiter.status).repeatUntil(_.isInstanceOf[Fiber.Status.Suspended])
        _ <- send(
          BlobsUpload.method,
          (BlobsUpload.Params.Append(id, 0, "AQID"): BlobsUpload.Params).toJsonAST.toOption.get
        )
        pending <- waiter.poll
        _ <- send(BlobsUpload.method, (BlobsUpload.Params.Complete(id): BlobsUpload.Params).toJsonAST.toOption.get)
        blob <- waiter.join
        // Disconnect cleanup also reaches awaiters on real sockets, without another upload-control RPC.
        next = BlobId.fresh()
        _ <- send(BlobsUpload.method, (BlobsUpload.Params.Begin(next, 1): BlobsUpload.Params).toJsonAST.toOption.get)
        disconnected <- app.application.master.readBlob(next, BlobUploadLimits.AwaitTimeout).either.fork
        _ <- (ZIO.yieldNow *> disconnected.status).repeatUntil(_.isInstanceOf[Fiber.Status.Suspended])
        _ <- channel.shutdown
        failure <- disconnected.join
      } yield {
        assertEquals(pending, None)
        assertEquals(blob.bytes, Chunk[Byte](1, 2, 3))
        assert(!logs.toString.contains("AQID"))
        assert(logs.toString.contains("<redacted>"))
        assert(
          failure == Left(YallmoError.BlobUploadFailed(BlobUploadFailure.Aborted)) ||
            failure == Left(YallmoError.BlobMissing(next))
        )
      }
    })
  }

  test("provider login over WebSocket validates state, saves privately and never traces OAuth material") {
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    run(ZIO.scoped {
      for {
        _ <- MainServer.configureLogging(LogLevel.Trace, capture).build
        exchanges <- Ref.make(0)
        app <- application(
          request =>
            request.body.asString.flatMap(body =>
              ZIO.attempt {
                assertEquals(request.url.toString, "https://auth.openai.com/oauth/token")
                assert(body.contains("code=PRIVATE_AUTH_CODE"))
                assert(body.contains("code_verifier="))
              } *> exchanges
                .update(_ + 1)
                .as(
                  Response.text(
                    """{"access_token":"PRIVATE_ACCESS_TOKEN","refresh_token":"PRIVATE_REFRESH_TOKEN","expires_in":3600}"""
                  )
                )
            ),
          config.copy(providers = config.providers.updated(ProviderId.unsafe("account"), ProviderConfig.ChatGPT()))
        )
        port <- fmgp.yallmo.server.TestWebSession.start(app)
        ready <- Promise.make[Nothing, WebSocketChannel]
        replies <- Queue.unbounded[String]
        socket = Handler.webSocket { channel =>
          channel.receiveAll {
            case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) =>
              ready.succeed(channel).unit
            case ChannelEvent.Read(WebSocketFrame.Text(value)) => replies.offer(value).unit
            case _                                             => ZIO.unit
          }
        }
        http <- Client.default.build
        cookie <- TestWebSession.cookie(port, AgentId.value(human).stripPrefix("user-"))
        _ <- socket
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            Headers(Header.Custom("Cookie", cookie), Header.Custom("Origin", s"http://127.0.0.1:$port"))
          )
          .provideSomeEnvironment[Scope](_.add(http.get[Client]))
        channel <- ready.await
        send = (method: String, params: Json) =>
          channel.send(
            ChannelEvent.Read(WebSocketFrame.Text(JsonRpc.Request(Json.Str("provider"), method, params).toJson))
          ) *> replies.take
        initialized <- send(
          Initialize.method,
          Initialize.Params("web-test", Some(UserId("local-human"))).toJsonAST.toOption.get
        )
        before <- send(ProvidersList.method, Json.Obj())
        started <- send(ProvidersLoginStart.method, ProvidersLoginStart.Params("account").toJsonAST.toOption.get)
        login = decode[JsonRpc.Success[ProvidersLoginStart.Result]](started).result
        rejected <- send(
          ProvidersLoginComplete.method,
          ProvidersLoginComplete
            .Params(login.attemptId, "http://localhost:1455/auth/callback?code=PRIVATE_AUTH_CODE&state=wrong")
            .toJsonAST
            .toOption
            .get
        )
        startedAgain <- send(ProvidersLoginStart.method, ProvidersLoginStart.Params("account").toJsonAST.toOption.get)
        next = decode[JsonRpc.Success[ProvidersLoginStart.Result]](startedAgain).result
        state = java.net.URI
          .create(next.authorizationUrl)
          .getRawQuery
          .split("&")
          .find(_.startsWith("state="))
          .get
          .stripPrefix("state=")
        params = ProvidersLoginComplete.Params(
          next.attemptId,
          s"http://localhost:1455/auth/callback?code=PRIVATE_AUTH_CODE&state=$state"
        )
        completed <- send(ProvidersLoginComplete.method, params.toJsonAST.toOption.get)
        replay <- send(ProvidersLoginComplete.method, params.toJsonAST.toOption.get)
        after <- send(ProvidersList.method, Json.Obj())
        count <- exchanges.get
        sessions <- app.application.master.listSessions
        messages <- app.application.master.listMessages
        saved <- ZIO.attemptBlocking(Files.readString(app.workspace.resolve("config.json")))
        _ <- channel.shutdown
      } yield {
        assert(
          decode[JsonRpc.Success[Initialize.Result]](initialized).result.methods.contains(ProvidersLoginStart.method)
        )
        assertEquals(
          decode[JsonRpc.Success[ProvidersList.Result]](before).result.find(_.id == "account").get.credentials,
          ProviderCredentialStatus.LoggedOut
        )
        assertEquals(decode[JsonRpc.Failure](rejected).error.code, ErrorCode.Rejected)
        assertEquals(decode[JsonRpc.Success[ProvidersLoginComplete.Result]](completed).result.restartRequired, false)
        assertEquals(decode[JsonRpc.Failure](replay).error.code, ErrorCode.NotFound)
        assertEquals(
          decode[JsonRpc.Success[ProvidersList.Result]](after).result.find(_.id == "account").get.credentials,
          ProviderCredentialStatus.Configured
        )
        assertEquals(count, 1)
        assertEquals(sessions, Chunk.empty)
        assertEquals(messages, Chunk.empty)
        assert(saved.contains("PRIVATE_ACCESS_TOKEN"))
        List("PRIVATE_AUTH_CODE", "PRIVATE_ACCESS_TOKEN", "PRIVATE_REFRESH_TOKEN", state, next.attemptId).foreach(
          secret => assert(!logs.toString.contains(secret), "OAuth material leaked to logs")
        )
        assert(!List(before, after, completed, rejected, replay).mkString.contains("PRIVATE_"))
      }
    })
  }

  test("successful provider login activates fresh tokens for the next server turn without rebuilding the application") {
    def token(account: String): String = {
      val payload = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(
        s"""{"https://api.openai.com/auth":{"chatgpt_account_id":"$account"}}""".getBytes(
          java.nio.charset.StandardCharsets.UTF_8
        )
      )
      s"header.$payload.synthetic-signature"
    }
    val account = ProviderId.unsafe("account")
    val native = AgentConfig(
      "ChatGPTAgent",
      Seq(account),
      Json.Obj("model" -> Json.Str("test")),
      capabilities = AgentCapabilities(functions = Some(Set.empty))
    )
    val definition = Config(
      agents = Map(first -> native, second -> native),
      providers = Map(
        account -> ProviderConfig.ChatGPT(
          Some(
            fmgp.yallmo.orchestration.config.OAuthCredentialsConfig(token("before"), "before-refresh", Long.MaxValue)
          )
        )
      )
    )
    run(ZIO.scoped {
      for {
        headers <- Ref.make(Vector.empty[String])
        app <- application(
          request =>
            if request.url.toString == "https://auth.openai.com/oauth/token" then
              ZIO.succeed(
                Response.text(
                  ujson.write(
                    ujson.Obj(
                      "access_token" -> token("after"),
                      "refresh_token" -> "after-refresh",
                      "expires_in" -> 3600
                    )
                  )
                )
              )
            else
              headers
                .update(_ :+ request.headers.get("Authorization").getOrElse(""))
                .as(
                  Response.text(
                    "data: " + ujson.write(
                      ujson.Obj(
                        "type" -> "response.done",
                        "response" -> ujson.Obj(
                          "status" -> "completed",
                          "output" -> ujson.Arr(
                            ujson.Obj(
                              "type" -> "message",
                              "content" -> ujson.Arr(ujson.Obj("type" -> "output_text", "text" -> "answer"))
                            )
                          )
                        )
                      )
                    ) + "\n\n"
                  )
                )
          ,
          definition
        )
        backend = app
        warmed <- backend.application.resolve(second)
        session <- seed(backend, human, Some(SessionId.unsafe("live-login")))
        before <- backend.submit(human, TurnSubmit.Target.Existing(session.id), first, "before login")
        owner = java.util.UUID.randomUUID()
        login <- backend.providers.start(owner, "account")
        state = java.net.URI
          .create(login.authorizationUrl)
          .getRawQuery
          .split("&")
          .find(_.startsWith("state="))
          .get
          .stripPrefix("state=")
        completed <- backend.providers.complete(
          owner,
          ProvidersLoginComplete.Params(
            login.attemptId,
            s"http://localhost:1455/auth/callback?code=synthetic-code&state=$state"
          )
        )
        after <- backend.submit(human, TurnSubmit.Target.Existing(session.id), second, "after login")
        rebound <- backend.application.resolve(second)
        sent <- headers.get
        stored <- app.application.master.loadSession(session.id)
        saved <- ZIO.attemptBlocking(
          Files.readString(backend.workspace.resolve("config.json")).fromJson[Config].toOption.get
        )
      } yield {
        assert(!completed.restartRequired)
        assert(before.isInstanceOf[TurnOutcome.Succeeded])
        assert(after.isInstanceOf[TurnOutcome.Succeeded])
        assert(!(warmed eq rebound))
        assert(!(warmed.program eq rebound.program))
        assert(!(warmed.adapter eq rebound.adapter))
        assertEquals(sent, Vector(s"Bearer ${token("before")}", s"Bearer ${token("after")}"))
        assertEquals(
          stored.messages.map(_.payload),
          Chunk(
            MessagePayload.User("before login"),
            MessagePayload.Assistant("answer"),
            MessagePayload.User("after login"),
            MessagePayload.Assistant("answer")
          )
        )
        assertEquals(
          saved.providers(account).asInstanceOf[ProviderConfig.ChatGPT].credentials.map(_.accessToken),
          Some(token("after"))
        )
        assert(app.application.master eq backend.application.master)
      }
    })
  }

  test("provider RPCs require a configured operator and bind attempts to the exact connection") {
    run(ZIO.scoped {
      for {
        app <- application(
          _ => ZIO.dieMessage("Invalid login must not exchange tokens"),
          config.copy(providers = config.providers.updated(ProviderId.unsafe("account"), ProviderConfig.ChatGPT()))
        )
        rpc = new OrchestratorRpc(app)
        owner <- rpc.openConnection
        other <- rpc.openConnection
        viewer <- rpc.openConnection
        _ <- initializeUpload(rpc, owner, Some(human))
        _ <- initializeUpload(rpc, other, Some(human))
        info <- initializeUpload(rpc, viewer, None)
        call = (connection: OrchestratorRpc.Connection, method: String, params: Json) =>
          rpc.handle(JsonRpc.Request(Json.Str("provider"), method, params).toJson, connection).map(_.get)
        forbidden <- ZIO.foreach(
          List(
            ProvidersList.method,
            ProvidersLoginStart.method,
            ProvidersLoginComplete.method,
            ProvidersLoginCancel.method
          )
        )(method => call(viewer, method, Json.Obj()))
        started <- call(owner, ProvidersLoginStart.method, ProvidersLoginStart.Params("account").toJsonAST.toOption.get)
        login = decode[JsonRpc.Success[ProvidersLoginStart.Result]](started).result
        _ <- call(
          other,
          ProvidersLoginCancel.method,
          ProvidersLoginCancel.Params(login.attemptId).toJsonAST.toOption.get
        )
        foreign <- call(
          other,
          ProvidersLoginComplete.method,
          ProvidersLoginComplete.Params(login.attemptId, "secret-code").toJsonAST.toOption.get
        )
        oversized <- call(
          owner,
          ProvidersLoginComplete.method,
          ProvidersLoginComplete
            .Params(login.attemptId, "x" * (ProvidersLoginComplete.MaxRedirectChars + 1))
            .toJsonAST
            .toOption
            .get
        )
        _ <- rpc.disconnect(owner)
        absent <- app.providers
          .complete(owner.id, ProvidersLoginComplete.Params(login.attemptId, "secret-code"))
          .either
        racing <- rpc.openConnection
        _ <- initializeUpload(rpc, racing, Some(human))
        raced <- call(racing, ProvidersLoginStart.method, ProvidersLoginStart.Params("account").toJsonAST.toOption.get)
          .zipPar(rpc.disconnect(racing))
        _ <- ZIO.foreachDiscard(raced.fromJson[JsonRpc.Success[ProvidersLoginStart.Result]].toOption) { value =>
          app.providers
            .complete(racing.id, ProvidersLoginComplete.Params(value.result.attemptId, "secret-code"))
            .either
            .map { result =>
              assertEquals(result.swap.toOption.get.code, ErrorCode.NotFound)
            }
        }
        _ <- rpc.disconnect(other)
        _ <- rpc.disconnect(viewer)
      } yield {
        assert(!decode[JsonRpc.Success[Initialize.Result]](info).result.methods.contains(ProvidersList.method))
        forbidden.foreach(reply => assertEquals(decode[JsonRpc.Failure](reply).error.code, ErrorCode.Forbidden))
        assertEquals(decode[JsonRpc.Failure](foreign).error.code, ErrorCode.NotFound)
        assertEquals(decode[JsonRpc.Failure](oversized).error, JsonRpc.Error.InvalidParams)
        assertEquals(absent.swap.toOption.get.code, ErrorCode.NotFound)
      }
    })
  }

  test("one user switches owned actors without reconnecting; ownership and authorship precede execution") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        initialized <- initializeUpload(rpc, connection, Some(AgentId("user-fabio")))
        info = decode[JsonRpc.Success[Initialize.Result]](initialized).result
        chat = AgentId("user-fabio")
        website = AgentId("web-user-fabio")
        send = (method: String, params: Json) =>
          rpc.handle(JsonRpc.Request(Json.Str("identity"), method, params).toJson, connection).map(_.get)
        turn <- send(
          TurnSubmit.method,
          TurnSubmit.Params(TurnSubmit.Target.New(), first, AgentTask("chat"), chat).toJsonAST.toOption.get
        )
        session = decode[JsonRpc.Success[TurnOutcome]](turn).result.asInstanceOf[TurnOutcome.Succeeded].session
        secondTurn <- send(
          TurnSubmit.method,
          TurnSubmit
            .Params(TurnSubmit.Target.Existing(session.id), first, AgentTask("website"), website)
            .toJsonAST
            .toOption
            .get
        )
        input = Message(MessageData(website, None, java.time.Instant.EPOCH, Message.User("independent")))
        invoked <- send(AgentsInvoke.method, AgentsInvoke.Params(first, input, website).toJsonAST.toOption.get)
        stored <- app.application.master.listMessages
        invalidActors <- ZIO.foreach(List(AgentId("user-bob"), first)) { actor =>
          ZIO.foreach(
            List(
              TurnSubmit.method -> TurnSubmit
                .Params(TurnSubmit.Target.New(), first, AgentTask("rejected"), actor)
                .toJsonAST
                .toOption
                .get,
              TurnSubmit.method -> TurnSubmit
                .Params(TurnSubmit.Target.Existing(session.id), first, AgentTask("rejected"), actor)
                .toJsonAST
                .toOption
                .get,
              AgentsInvoke.method -> AgentsInvoke.Params(first, input, actor).toJsonAST.toOption.get
            )
          ) { case (method, params) => send(method, params) }
        }
        forged <- send(AgentsInvoke.method, AgentsInvoke.Params(first, input, chat).toJsonAST.toOption.get)
        missing <- send(TurnSubmit.method, Json.Obj())
        foreign <- rpc.openConnection
        _ <- initializeUpload(rpc, foreign, Some(AgentId("user-bob")))
        stolen <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("stolen"),
              TurnSubmit.method,
              TurnSubmit.Params(TurnSubmit.Target.New(), first, AgentTask("stolen"), chat)
            )
            .toJson,
          foreign
        )
        sessions <- app.application.master.listSessions
        history <- app.application.master.loadSession(session.id)
        count <- calls.get
        _ <- rpc.disconnect(connection)
        _ <- rpc.disconnect(foreign)
      } yield {
        assertEquals(info.identity, Identity(UserId("fabio"), Role.Operator, Chunk(chat, website)))
        assert(decode[JsonRpc.Success[TurnOutcome]](turn).result.isInstanceOf[TurnOutcome.Succeeded])
        assert(decode[JsonRpc.Success[TurnOutcome]](secondTurn).result.isInstanceOf[TurnOutcome.Succeeded])
        assertEquals(history.messages.filter(_.payload.role == MessageRole.User).map(_.agentId), Chunk(chat, website))
        assertEquals(stored.find(_.id == input.id), Some(input))
        assertEquals(decode[JsonRpc.Success[Message]](invoked).result.agentId, first)
        invalidActors.flatten.foreach(reply =>
          assertEquals(decode[JsonRpc.Failure](reply).error.code, ErrorCode.Forbidden)
        )
        assertEquals(decode[JsonRpc.Failure](forged).error.code, ErrorCode.Forbidden)
        assertEquals(decode[JsonRpc.Failure](missing).error, JsonRpc.Error.InvalidParams)
        assertEquals(decode[JsonRpc.Failure](stolen.get).error.code, ErrorCode.Forbidden)
        assertEquals(sessions.size, 1)
        assertEquals(count, 3)
      }
    })
  }

  test("new submit rejects invalid recipient/head before allocation and existing never creates") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        backend = app
        name = SessionId.unsafe("not-created")
        invalidRecipient <- backend.submit(human, TurnSubmit.Target.New(Some(name)), AgentId("missing"), "no").either
        invalidHead <- backend
          .submit(human, TurnSubmit.Target.New(Some(name)), first, "no", Some(MessageId.sha256("head")))
          .either
        absent <- backend.submit(human, TurnSubmit.Target.Existing(name), first, "no").either
        sessions <- app.application.master.listSessions
        messages <- app.application.master.listMessages
        count <- calls.get
      } yield {
        assertEquals(invalidRecipient.swap.toOption.get.code, ErrorCode.Rejected)
        assertEquals(invalidHead, Left(JsonRpc.Error.InvalidParams))
        assertEquals(absent.swap.toOption.get.code, ErrorCode.NotFound)
        assertEquals(sessions.size, 0)
        assertEquals(messages.size, 0)
        assertEquals(count, 0)
      }
    })
  }

  test("new named submit returns failed execution's session; duplicate New conflicts and Existing continues") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ =>
          calls.updateAndGet(_ + 1).map(n => if n == 1 then Response.status(Status.InternalServerError) else answer)
        )
        backend = app
        name = SessionId.unsafe("new-failure")
        failed <- backend.submit(human, TurnSubmit.Target.New(Some(name)), first, "keep once")
        duplicate <- backend.submit(human, TurnSubmit.Target.New(Some(name)), first, "never append").either
        continued <- backend.submit(human, TurnSubmit.Target.Existing(name), first, "continue")
        stored <- app.application.master.loadSession(name)
        sessions <- app.application.master.listSessions
        count <- calls.get
      } yield {
        val failure = failed.asInstanceOf[TurnOutcome.Failed]
        assertEquals(failure.acceptance, PromptAcceptance.Accepted)
        assertEquals(failure.session.map(_.id), Some(name))
        assertEquals(duplicate.swap.toOption.get.code, ErrorCode.Conflict)
        assert(continued.isInstanceOf[TurnOutcome.Succeeded])
        assertEquals(
          stored.messages.filter(_.payload.role == MessageRole.User).map(_.payload.contentStr),
          Chunk("keep once", "continue")
        )
        assertEquals(sessions.size, 1)
        assertEquals(count, 2)
      }
    })
  }

  test("generated New submissions each execute once and standalone session creation requires an existing head") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- application(_ => calls.update(_ + 1).as(answer))
        backend = app
        outcomes <- ZIO.foreachPar(1 to 2)(n => backend.submit(human, TurnSubmit.Target.New(), first, s"prompt-$n"))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        initialized <- initializeUpload(rpc, connection, Some(human))
        removed <- rpc.handle(JsonRpc.Request(Json.Str("removed"), "sessions.create", Empty()).toJson, connection)
        sessions <- app.application.master.listSessions
        count <- calls.get
        _ <- rpc.disconnect(connection)
      } yield {
        assertEquals(outcomes.map(_.asInstanceOf[TurnOutcome.Succeeded].session.id).toSet.size, 2)
        assertEquals(sessions.size, 2)
        assertEquals(count, 2)
        assert(decode[JsonRpc.Success[Initialize.Result]](initialized).result.methods.contains(SessionsCreate.method))
        assertEquals(decode[JsonRpc.Failure](removed.get).error, JsonRpc.Error.InvalidParams)
      }
    })
  }

  private def initializeUpload(
      rpc: OrchestratorRpc,
      connection: OrchestratorRpc.Connection,
      claimed: Option[AgentId]
  ): UIO[String] =
    rpc
      .handle(
        JsonRpc
          .Request(
            Json.Str("init"),
            Initialize.method,
            Json.Obj(
              Chunk("clientName" -> Json.Str("test")) ++ Chunk
                .fromIterable(claimed.map(id => "userId" -> Json.Str(AgentId.value(id).stripPrefix("user-"))))
            )
          )
          .toJson,
        connection
      )
      .map(_.get)

  private def uploadCall(
      rpc: OrchestratorRpc,
      connection: OrchestratorRpc.Connection,
      command: BlobsUpload.Params
  ): UIO[String] =
    rpc.handle(JsonRpc.Request(Json.Str("upload"), BlobsUpload.method, command).toJson, connection).map(_.get)

  test("branches.submit is owned, strict, sessionless, fresh-continuation execution from an old immutable parent") {
    run(ZIO.scoped {
      for {
        seen <- Ref.make(Chunk.empty[String])
        app <- application(request => request.body.asString.flatMap(body => seen.update(_ :+ body)).as(answer))
        backend = app
        _ <- backend.application.registerUser(human)
        seeded <- app.application.master.createSession(SessionId.unsafe("branch-source"), Chunk(human, first))
        chain <- app.application.master.append(seeded.id, human, Chunk(MessagePayload.User("ancestor")))
        reasoning = MessagePayload.Reasoning(
          Some("visible summary"),
          fmgp.yallmo.model.llm
            .ProviderContinuation(fmgp.yallmo.model.llm.ProviderId.unsafe("test"), None, "PRIVATE_BRANCH_CONTINUATION")
        )
        parent <- app.application.master
          .append(seeded.id, first, Chunk(reasoning, MessagePayload.Assistant("selected old answer")))
        before <- app.application.master.append(seeded.id, human, Chunk(MessagePayload.User("unselected descendant")))
        rpc = new OrchestratorRpc(app)
        connection <- rpc.openConnection
        initialized <- rpc.handle(
          JsonRpc
            .Request(Json.Str("init"), Initialize.method, Initialize.Params("test", Some(UserId("local-human"))))
            .toJson,
          connection
        )
        parentId = parent.messages.last.id
        params = BranchesSubmit.Params(parentId, first, BranchesSubmit.Task("new branch"), human)
        rejected <- ZIO.foreach(
          List(
            params.copy(actingAgentId = AgentId("user-other")),
            params.copy(agentId = human),
            params.copy(parentId = MessageId.sha256("missing")),
            params.copy(task = BranchesSubmit.Task("  "))
          )
        )(value => rpc.handle(JsonRpc.Request(Json.Str("reject"), BranchesSubmit.method, value).toJson, connection))
        untouched <- app.application.master.listMessages
        terminal <- rpc.handle(JsonRpc.Request(Json.Str("branch"), BranchesSubmit.method, params).toJson, connection)
        after <- app.application.master.loadSession(seeded.id)
        sessions <- app.application.master.listSessions
        inventory <- app.application.master.listMessages
        requests <- seen.get
        viewer <- rpc.openConnection
        _ <- rpc.handle(
          JsonRpc.Request(Json.Str("viewer"), Initialize.method, Initialize.Params("viewer")).toJson,
          viewer
        )
        forbidden <- rpc.handle(JsonRpc.Request(Json.Str("forbidden"), BranchesSubmit.method, params).toJson, viewer)
      } yield {
        val info = decode[JsonRpc.Success[Initialize.Result]](initialized.get).result
        assert(info.methods.contains(BranchesSubmit.method))
        rejected.foreach(reply => assert(reply.get.fromJson[JsonRpc.Failure].isRight))
        assertEquals(untouched.size, before.messages.size)
        val result = decode[JsonRpc.Success[BranchOutcome]](terminal.get).result.asInstanceOf[BranchOutcome.Succeeded]
        assertEquals(result.parentId, parentId)
        assertEquals(result.newMessages.head.parentId, Some(parentId))
        assertEquals(result.newMessages.head.agentId, human)
        assertEquals(result.newMessages.last.id, result.head)
        assertEquals(result.newMessages.size, 2)
        assertEquals(after, before)
        assertEquals(sessions.map(_.id), Chunk(seeded.id))
        result.newMessages.foreach(message => assert(inventory.exists(_.id == message.id)))
        assertEquals(requests.size, 1)
        assert(
          requests.head.contains("ancestor") && requests.head.contains("selected old answer") && requests.head.contains(
            "new branch"
          )
        )
        assert(!requests.head.contains("unselected descendant"))
        assert(!requests.head.contains("PRIVATE_BRANCH_CONTINUATION"))
        assertEquals(requests.head.sliding("new branch".length).count(_ == "new branch"), 1)
        assert(!terminal.get.contains("PRIVATE_BRANCH_CONTINUATION"))
        assert(inventory.exists(_.payload == reasoning))
        assertEquals(chain.messages.size, 1)
        assertEquals(decode[JsonRpc.Failure](forbidden.get).error.code, ErrorCode.Forbidden)
      }
    })
  }

  test(
    "fresh branch execution filters only inherited provider continuations, retaining new ones and stored originals"
  ) {
    run(ZIO.scoped {
      for {
        app <- application(_ => ZIO.dieMessage("Synthetic runner must not call a provider"))
        backend = app
        _ <- backend.application.registerUser(human)
        original = MessagePayload.Reasoning(
          Some("old summary"),
          fmgp.yallmo.model.llm
            .ProviderContinuation(fmgp.yallmo.model.llm.ProviderId.unsafe("test"), None, "old-private")
        )
        fresh = MessagePayload.Reasoning(
          Some("fresh summary"),
          fmgp.yallmo.model.llm
            .ProviderContinuation(fmgp.yallmo.model.llm.ProviderId.unsafe("test"), None, "fresh-private")
        )
        session <- app.application.master.createSession(SessionId.unsafe("reasoning-source"), Chunk(human, first))
        before <- app.application.master
          .append(session.id, first, Chunk(original, MessagePayload.Assistant("old answer")))
        calls <- Ref.make(0)
        key = FunctionKey.unsafe("probe")
        tool = new AgentFunction[Any] {
          val definition = FunctionToolDefinition(key, "Synthetic")
          def execute(call: ExternalFunctionCall) = { val _ = call; ZIO.succeed(ExternalFunctionResult("ok")) }
        }
        program = new AgentInstance[Any] {
          val id = first
          def next(task: AgentTask, context: StaticContext[Any], current: RunContext) = {
            val _ = (task, context)
            calls.updateAndGet(_ + 1).flatMap { count =>
              ZIO.succeed {
                assert(!current.messages.contains(original))
                if count == 1 then
                  AgentTurn(
                    Some(MessagePayload.Assistant("tool")),
                    AgentDecision.Actions(Chunk(LlmAction.CallExternalFunction(ExternalFunctionCall(key, "{}")))),
                    Chunk(fresh)
                  )
                else {
                  assert(current.messages.contains(fresh))
                  AgentTurn(Some(MessagePayload.Assistant("done")), AgentDecision.FinalAnswer("done"))
                }
              }
            }
          }
        }
        execution = new AgentRunner[Any](Map(key -> tool)).execution(
          fmgp.yallmo.orchestration.AgentContinuations.withCurrentContinuations(program, Int.MaxValue),
          StaticContext[Any]("Synthetic", functions = Chunk(tool.definition))
        )
        result <- app.application.master.submitBranch(before.messages.last.id, human, AgentTask("branch"), execution)
        after <- app.application.master.loadSession(session.id)
        inventory <- app.application.master.listMessages
        count <- calls.get
      } yield {
        assertEquals(count, 2)
        assertEquals(after, before)
        assert(inventory.exists(_.payload == original))
        assert(result.newMessages.exists(_.payload == fresh))
        assert(!result.newMessages.map(MessageSnapshot.from).toJson.contains("fresh-private"))
      }
    })
  }

  test("branch failure retains accepted IDs, leaves pointers unchanged and outlives its caller wait") {
    run(ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        completed <- Promise.make[Nothing, Unit]
        app <- application(_ =>
          entered.succeed(()) *> release.await *> completed.succeed(()).as(Response.status(Status.InternalServerError))
        )
        backend = app
        _ <- backend.application.registerUser(human)
        session <- app.application.master.createSession(SessionId.unsafe("unchanged"), Chunk(human))
        before <- app.application.master.append(session.id, human, Chunk(MessagePayload.User("old")))
        waiter <- backend.submitBranch(human, before.messages.last.id, first, "retained branch prompt").fork
        _ <- entered.await
        _ <- waiter.interrupt
        _ <- release.succeed(())
        _ <- completed.await
        after <- app.application.master.loadSession(session.id)
        inventory <- app.application.master.listMessages
        sessions <- app.application.master.listSessions
        // A separate failed execution returns confirmed acceptance, not a synthetic session.
        failed <- backend.submitBranch(human, before.messages.last.id, first, "another branch")
      } yield {
        val result = failed.asInstanceOf[BranchOutcome.Failed]
        assertEquals(result.acceptance, PromptAcceptance.Accepted)
        assert(result.promptId.nonEmpty && result.head.nonEmpty)
        assertEquals(result.newMessages.head.parentId, Some(before.messages.last.id))
        assertEquals(result.newMessages.head.role, "user")
        assertEquals(after, before)
        assertEquals(sessions.map(_.id), Chunk(session.id))
        assert(inventory.exists(_.payload == MessagePayload.User("retained branch prompt")))
        assert(!result.error.message.contains("http"))
      }
    })
  }

  List(
    ("insufficient_quota", "provider_quota_exceeded"),
    ("rate_limit_exceeded", "provider_rate_limited"),
    ("unknown_private_code", "provider_too_many_requests"),
    ("transport_timeout", "provider_timed_out")
  ).foreach { (failureKind, expectedCode) =>
    test(s"Codex $expectedCode reaches accepted turn and branch failures without retries or pointer changes") {
      val payload = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(
        """{"https://api.openai.com/auth":{"chatgpt_account_id":"synthetic"}}""".getBytes(
          java.nio.charset.StandardCharsets.UTF_8
        )
      )
      val codex = config.copy(
        agents = Map(first -> definition.copy(agentType = "ChatGPTAgent")),
        providers = Map(
          provider -> ProviderConfig.ChatGPT(
            Some(
              fmgp.yallmo.orchestration.config
                .OAuthCredentialsConfig(s"header.$payload.signature", "synthetic", Long.MaxValue)
            )
          )
        )
      )
      run(ZIO.scoped {
        for {
          calls <- Ref.make(0)
          app <- application(
            _ =>
              calls.update(_ + 1) *> (if failureKind == "transport_timeout" then
                                        ZIO.fail(new java.net.http.HttpTimeoutException("PRIVATE transport body"))
                                      else
                                        ZIO.succeed(
                                          Response
                                            .text(
                                              s"""{"error":{"code":"$failureKind","message":"PRIVATE provider body"}}"""
                                            )
                                            .status(Status.TooManyRequests)
                                        )),
            codex
          )
          session <- seed(app, human, Some(SessionId.unsafe("typed-failure")))
          turn <- app.submit(human, TurnSubmit.Target.Existing(session.id), first, "keep once")
          before <- app.application.master.loadSession(session.id)
          parent = before.messages.last.id
          generated <- app.generate(session.id, TurnGenerate.Mode.Continue, parent, first)
          branch <- app.submitBranch(human, parent, first, "branch once")
          after <- app.application.master.loadSession(session.id)
          inventory <- app.application.master.listMessages
          count <- calls.get
        } yield {
          val failedTurn = turn.asInstanceOf[TurnOutcome.Failed]
          val failedBranch = branch.asInstanceOf[BranchOutcome.Failed]
          assertEquals(failedTurn.acceptance, PromptAcceptance.Accepted)
          assertEquals(failedTurn.error.code, expectedCode)
          val failedGeneration = generated.asInstanceOf[GenerationOutcome.Failed]
          assertEquals(failedGeneration.session, Some(SessionState.from(before)))
          assertEquals(failedGeneration.error.code, expectedCode)
          assertEquals(failedTurn.session.map(_.head), Some(Some(parent)))
          assert(failedTurn.error.message.contains("refresh session"))
          assertEquals(before.messages.map(_.payload), Chunk(MessagePayload.User("keep once")))
          assertEquals(failedBranch.acceptance, PromptAcceptance.Accepted)
          assertEquals(failedBranch.error.code, expectedCode)
          assert(failedBranch.error.message.contains("inspect saved messages"))
          assertEquals(failedBranch.newMessages.map(_.role), Chunk("user"))
          assertEquals(inventory.count(_.payload == MessagePayload.User("branch once")), 1)
          assertEquals(failedBranch.newMessages.head.parentId, Some(parent))
          assertEquals(failedBranch.promptId, failedBranch.head)
          assertEquals(failedBranch.head, Some(failedBranch.newMessages.head.id))
          assertEquals(after, before)
          assertEquals(count, 3)
          List(turn.toJson, generated.toJson, branch.toJson).foreach { json =>
            assert(!json.contains("PRIVATE"))
            assert(!json.contains("unknown_private_code"))
            assert(json.contains("No automatic retry"))
          }
        }
      })
    }
  }

  private def application(
      respond: Request => Task[Response],
      configuration: Config = config,
      toolEnvironment: ULayer[ServerApplication.ToolEnvironment] = tools
  ): ZIO[Scope, Throwable, ServerExecutionService] =
    for {
      root <- temporaryRoot
      path <- ZIO.attemptBlocking(Files.writeString(root.resolve("config.json"), configuration.toJson))
      app <- ServerApplication
        .open(root, path, Some(root))
        .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(respond)) ++ toolEnvironment)
    } yield app

  private def temporaryRoot: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("yallmo-submission-"))) { root =>
      ZIO.attemptBlocking {
        val paths = Files.walk(root)
        try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
        finally paths.close()
      }.orDie
    }

  private val tools: ULayer[ServerApplication.ToolEnvironment] = toolServices(None)

  private def toolServices(commit: Option[String => UIO[CommandOutput]]): ULayer[ServerApplication.ToolEnvironment] = {
    def unexpected[A]: UIO[A] = ZIO.dieMessage("Unexpected tool execution")

    val bash = new BashExecutor {
      def isAvailable: UIO[Boolean] = ZIO.succeed(false)
      def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] =
        unexpected
    }
    val git = new GitClient {
      def isAvailable: UIO[Boolean] = ZIO.succeed(commit.nonEmpty)
      def isWorkTree(workspace: Path): UIO[Boolean] = if commit.nonEmpty then ZIO.succeed(true) else unexpected
      def status(workspace: Path): IO[GitError, CommandOutput] = unexpected
      def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] = unexpected
      def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] = unexpected
      def commitSigned(workspace: Path, message: String) = commit.fold(unexpected[CommandOutput])(_(message))
    }
    val scala = new ScalaExecutor {
      def isAvailable: UIO[Boolean] = ZIO.succeed(false)
      def execute(
          code: String,
          timeout: Duration,
          maxOutputBytes: Int,
          dependencies: Seq[String]
      ): Task[ExternalFunctionResult.ScalaMode] = unexpected
    }
    ZLayer.succeed[BashExecutor](bash) ++
      ZLayer.succeed[GitClient](git) ++ ZLayer.succeed[ScalaExecutor](scala)
  }

  private def fakeClient(respond: Request => Task[Response]): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      def request(
          version: HttpVersion,
          method: Method,
          url: URL,
          headers: Headers,
          body: Body,
          sslConfig: Option[ClientSSLConfig],
          proxy: Option[Proxy]
      )(using Trace): Task[Response] = {
        val _ = (sslConfig, proxy)
        respond(Request(version = version, method = method, url = url, headers = headers, body = body))
      }
      def socket[Env1 <: Any](version: HttpVersion, url: URL, headers: Headers, app: WebSocketApp[Env1])(using
          Trace,
          Scope =:= Scope
      ): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("Unexpected provider WebSocket")
      }
    })

  private def decode[A: JsonDecoder](input: String): A = input.fromJson[A].fold(fail(_), identity)
  private def run[A](effect: ZIO[Any, Any, A]): A = Unsafe.unsafe { unsafe ?=>
    Runtime.default.unsafe
      .run(effect.timeoutFail(new AssertionError("Submission test timed out"))(25.seconds))
      .getOrThrowFiberFailure()
  }
  private def seed(
      backend: ServerExecutionService,
      author: AgentId,
      name: Option[SessionId]
  ): IO[YallmoError, SessionSnapshot] =
    for {
      _ <- backend.application.registerUser(author)
      session <- backend.application.master
        .createSession(name.getOrElse(SessionId.fresh()), Chunk(author))
    } yield SessionSnapshot.from(session)

}
