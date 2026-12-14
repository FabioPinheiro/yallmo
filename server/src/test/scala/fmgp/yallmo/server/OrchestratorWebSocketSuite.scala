package fmgp.yallmo.server

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse, ProviderContinuation, ProviderId}
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.net.URI
import java.net.http.{HttpClient as JHttpClient, WebSocket as JWebSocket}
import java.util.concurrent.{CompletableFuture, CompletionStage, LinkedBlockingQueue, TimeUnit}
import munit.FunSuite
import zio.*
import zio.http.{
  ChannelEvent,
  Handler,
  Method,
  Request,
  Routes,
  Server,
  WebSocketApp,
  WebSocketChannel,
  WebSocketFrame,
  handler
}
import zio.json.*
import zio.json.ast.Json

final class OrchestratorWebSocketSuite extends FunSuite {
  private val author = AgentId("user-human")
  private val sessionId = SessionId.unsafe("session-one")
  private val agent = new Agent[Any] {
    val id: AgentId = author
    def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
      ZIO.dieMessage("Transport read invoked an agent")
  }

  private def live = application.TestServerApplication.make(Chunk(agent))

  test("archive metadata is durable, reversible and published to session inventory over WebSocket") {
    run(ZIO.scoped(for {
      backend <- live
      master = backend.application.master
      original <- master.createSession(sessionId, Chunk(author))
      port <- fmgp.yallmo.server.TestWebSession.start(backend)
      client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      inventory <- client.subscribeEvents("archive-inventory", SubscriptionScope.Sessions())
      archived <- client.setSessionArchived(SessionsArchive.Params(sessionId, 0L, true))
      archiveUpdate <- client.nextEventUpdate(inventory.subscriptionId)
      loaded <- client.sessionState(sessionId)
      unarchived <- client.setSessionArchived(SessionsArchive.Params(sessionId, 1L, false))
      unarchiveUpdate <- client.nextEventUpdate(inventory.subscriptionId)
      saved <- master.loadSession(sessionId)
    } yield {
      assert(archived.meta.flatMap(_.archivedAt).nonEmpty)
      assertEquals(loaded, archived)
      val change = archiveUpdate.change.asInstanceOf[EventChange.Confirmed]
      assert(change.messages.isEmpty)
      assertEquals(change.sessions.head.meta, archived.meta)
      assertEquals(unarchived.meta.flatMap(_.archivedAt), None)
      assertEquals(unarchiveUpdate.change.asInstanceOf[EventChange.Confirmed].sessions.head.meta, unarchived.meta)
      assertEquals(saved.messages, original.messages)
      assertEquals(saved.agentIds, original.agentIds)
    }))
  }

  test("viewer subscriptions multiplex pending and canonical updates with replies; legacy clients receive none") {
    run(ZIO.scoped {
      for {
        backend <- live
        master = backend.application.master
        _ <- master.createSession(sessionId, Chunk(author))
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        first <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        second <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        legacy <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        baseline <- first.subscribeEvents("first")
        other <- second.subscribeEvents("second")
        saved <- master.append(sessionId, author, Chunk(MessagePayload.User("pushed")))
        reads <- first.listSessions.zipPar(second.listAgentIds).zipPar(legacy.listMessages)
        events <- first.nextEventUpdate.zip(first.nextEventUpdate)
        others <- second.nextEventUpdate.zip(second.nextEventUpdate)
        waiting <- first.nextEventUpdate.either.fork
        _ <- first.unsubscribeEvents(baseline.subscriptionId)
        stopped <- waiting.join
        replacement <- first.subscribeEvents("replacement")
        _ <- first.unsubscribeEvents(baseline.subscriptionId) // Stale unsubscribe cannot close the replacement.
        _ <- master.append(sessionId, author, Chunk(MessagePayload.User("still pushed")))
        next <- first.nextEventUpdate.zip(first.nextEventUpdate)
        _ <- first.unsubscribeEvents(replacement.subscriptionId)
        _ <- second.unsubscribeEvents(other.subscriptionId)
        _ <- master.append(sessionId, author, Chunk(MessagePayload.User("unsubscribed")))
        inventory <- first.listMessages
      } yield {
        assertEquals(stopped, Left(OrchestratorClient.Error.Disconnected))
        assertEquals(baseline.messages, Chunk.empty)
        assertEquals(baseline.sessions.head.head, None)
        assertEquals(events._1.subscriptionId, baseline.subscriptionId)
        assertEquals(others._1.subscriptionId, other.subscriptionId)
        assertEquals(events._1.change, others._1.change)
        assertEquals(events._2.sequence, events._1.sequence + 1)
        assert(events._1.change.isInstanceOf[EventChange.Pending])
        val confirmed = events._2.change.asInstanceOf[EventChange.Confirmed]
        assertEquals(confirmed.messages.map(_.id), saved.messages.map(_.id))
        assertEquals(confirmed.sessions.head.head, saved.messages.lastOption.map(_.id))
        assert(confirmed.sessions.head.revision > baseline.sessions.head.revision)
        assertEquals(reads._3.map(_.content), Chunk(None))
        assertEquals(next._1.subscriptionId, replacement.subscriptionId)
        assertEquals(inventory.map(_.content), Chunk(None, None, None))
      }
    })
  }

  test("JVM client lists only its socket's active subscriptions without consuming events") {
    run(ZIO.scoped(for {
      backend <- live
      master = backend.application.master
      port <- fmgp.yallmo.server.TestWebSession.start(backend)
      client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      other <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      empty <- client.listEventSubscriptions
      inventory <- client.subscribeEvents("sessions", SubscriptionScope.Sessions())
      session <- client.subscribeEvents("chat", SubscriptionScope.Session(sessionId))
      foreign <- other.subscribeEvents("other", SubscriptionScope.All())
      _ <- master.createSession(sessionId, Chunk(author))
      listed <- client.listEventSubscriptions
      isolated <- other.listEventSubscriptions
      event <- client.nextEventUpdate(session.subscriptionId)
      _ <- client.unsubscribeEvents(session.subscriptionId)
      remaining <- client.listEventSubscriptions
      _ <- client.unsubscribeEvents(inventory.subscriptionId)
      stopped <- client.listEventSubscriptions
    } yield {
      def descriptor(baseline: EventsSubscribe.Result): EventsSubscriptions.Subscription =
        EventsSubscriptions.Subscription(
          baseline.subscriptionId,
          baseline.streamId,
          baseline.nonce,
          baseline.scope,
          baseline.startSequence
        )
      assertEquals(empty, Chunk.empty)
      assertEquals(listed, Chunk(descriptor(inventory), descriptor(session)).sortBy(_.subscriptionId))
      assertEquals(isolated, Chunk(descriptor(foreign)))
      assertEquals(event.subscriptionId, session.subscriptionId)
      assertEquals(event.sequence, session.startSequence + 1)
      assertEquals(remaining, Chunk(descriptor(inventory)))
      assertEquals(stopped, Chunk.empty)
    }))
  }

  test("JVM scoped client waits before creation and ignores unrelated stream traffic without sequence gaps") {
    run(ZIO.scoped {
      for {
        backend <- live
        master = backend.application.master
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        scope = SubscriptionScope.Session(sessionId)
        baseline <- client.subscribeEvents("scoped", scope)
        _ <- master.createSession(SessionId.unsafe("other"), Chunk(author))
        _ <- master.append(SessionId.unsafe("other"), author, Chunk(MessagePayload.User("unrelated")))
        _ <- master.createSession(sessionId, Chunk(author))
        _ <- master.append(sessionId, author, Chunk(MessagePayload.User("scoped")))
        events <- ZIO.collectAll(List.fill(4)(client.nextEventUpdate))
        _ <- client.unsubscribeEvents(baseline.subscriptionId)
      } yield {
        assertEquals(baseline.scope, scope)
        assert(baseline.sessions.isEmpty && baseline.messages.isEmpty)
        assertEquals(events.map(_.sequence), (baseline.startSequence + 1 to baseline.startSequence + 4).toList)
        assert(events.forall(_.origin.exists(_.sessionId == sessionId)))
        val finalChange = events.last.change.asInstanceOf[EventChange.Confirmed]
        assertEquals(finalChange.messages.map(_.content), Chunk(None))
        assertEquals(finalChange.sessions.map(_.id), Chunk(sessionId))
      }
    })
  }

  test("concurrent inventory and paged session history keep a small append proportional to the new message") {
    run(ZIO.scoped(for {
      backend <- live
      master = backend.application.master
      _ <- master.createSession(sessionId, Chunk(author))
      _ <- ZIO.foreachDiscard(1 to 8)(index =>
        master.append(sessionId, author, Chunk(MessagePayload.User(s"PRIVATE_HISTORY_$index" + "x" * 200000)))
      )
      port <- fmgp.yallmo.server.TestWebSession.start(backend)
      client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      inventory <- client.subscribeEvents("inventory", SubscriptionScope.Sessions())
      baseline <- client.subscribeEvents("chat", SubscriptionScope.Session(sessionId))
      loaded <- client.loadSession(sessionId)
      saved <- master.append(sessionId, author, Chunk(MessagePayload.User("tiny new message")))
      pending <- client.nextEventUpdate(baseline.subscriptionId)
      confirmed <- client.nextEventUpdate(baseline.subscriptionId)
      summary <- client.nextEventUpdate(inventory.subscriptionId)
      title <- client.renameSession(SessionsRename.Params(sessionId, 0L, Some("Renamed")))
      metadata <- client.sessionState(sessionId)
      _ <- client.unsubscribeEvents(baseline.subscriptionId)
      _ <- master.append(sessionId, author, Chunk(MessagePayload.User("inventory remains active")))
      renameSummary <- client.nextEventUpdate(inventory.subscriptionId)
      nextSummary <- client.nextEventUpdate(inventory.subscriptionId)
    } yield {
      assert(inventory.messages.isEmpty && inventory.pending.isEmpty)
      assertEquals(inventory.sessions.head.messageCount, 8L)
      assertEquals(baseline.messages.size, 8)
      assertEquals(loaded.messages.map(_.copy(content = None)), baseline.messages)
      assert(!baseline.historyDeferred) // Client assembles bounded pages before publishing the baseline.
      assertEquals(pending.sequence, baseline.startSequence + 1)
      assertEquals(confirmed.sequence, baseline.startSequence + 2)
      val change = confirmed.change.asInstanceOf[EventChange.Confirmed]
      assertEquals(change.messages.map(_.content), Chunk(None))
      assertEquals(change.sessions.head.head, saved.messages.lastOption.map(_.id))
      assertEquals(change.sessions.head.messageCount, 9L)
      val summaryChange = summary.change.asInstanceOf[EventChange.Confirmed]
      assert(summaryChange.messages.isEmpty)
      assertEquals(summaryChange.sessions.head.messageCount, 9L)
      val wire = JsonRpc.Notification(EventsUpdate.method, confirmed).toJson
      assert(RpcWire.size(wire) < 4096)
      assert(!wire.contains("PRIVATE_HISTORY"))
      assert(!title.toJson.contains("\"messages\""))
      assertEquals(title.messageCount, 9L)
      assertEquals(metadata, title)
      assertEquals(title.info.flatMap(_.title), Some("Renamed"))
      assert(renameSummary.change.asInstanceOf[EventChange.Confirmed].messages.isEmpty)
      assertEquals(nextSummary.change.asInstanceOf[EventChange.Confirmed].sessions.head.messageCount, 10L)
    }))
  }

  test("large graph baselines page all stored branches, including messages without session heads") {
    run(ZIO.scoped(for {
      backend <- live
      master = backend.application.master
      _ <- master.createSession(sessionId, Chunk(author))
      _ <- ZIO.foreachDiscard(1 to 8)(index =>
        master.append(sessionId, author, Chunk(MessagePayload.User(s"graph-$index" + "x" * 200000)))
      )
      session <- master.loadSession(sessionId)
      detached <- master.rebase(session.messages.head.id, session.messages.last.id, None)
      stored <- master.listMessages
      port <- fmgp.yallmo.server.TestWebSession.start(backend)
      client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      baseline <- client.subscribeEvents("graph", SubscriptionScope.All())
      _ <- master.append(sessionId, author, Chunk(MessagePayload.User("live after paging")))
      pending <- client.nextEventUpdate(baseline.subscriptionId)
      confirmed <- client.nextEventUpdate(baseline.subscriptionId)
    } yield {
      assertEquals(baseline.messages.map(_.id).toSet, stored.map(_.id).toSet)
      assertEquals(baseline.messages.size, stored.size)
      assert(detached.forall(message => baseline.messages.exists(_.id == message.id)))
      assertEquals(baseline.sessions.head.head, session.messages.lastOption.map(_.id))
      assert(!baseline.historyDeferred && baseline.historyHeads.isEmpty)
      assertEquals(pending.sequence, baseline.startSequence + 1)
      assertEquals(confirmed.sequence, baseline.startSequence + 2)
      assertEquals(
        confirmed.change.asInstanceOf[EventChange.Confirmed].messages.map(_.content),
        Chunk(None)
      )
    }))
  }

  test("oversized Unicode bodies never enter event frames and explicit ID reads reconstruct complete public content") {
    val body = "PRIVATE🦆\"\n" * 140000
    run(ZIO.scoped(for {
      backend <- live
      master = backend.application.master
      _ <- master.createSession(sessionId, Chunk(author))
      port <- fmgp.yallmo.server.TestWebSession.start(backend)
      client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      baseline <- client.subscribeEvents("large-body", SubscriptionScope.Session(sessionId))
      saved <- master.append(sessionId, author, Chunk(MessagePayload.User(body)))
      pending <- client.nextEventUpdate(baseline.subscriptionId)
      confirmed <- client.nextEventUpdate(baseline.subscriptionId)
      complete <- client.readMessage(saved.messages.last.id)
    } yield {
      assert(pending.change.asInstanceOf[EventChange.Pending].messages.forall(_.content.isEmpty))
      assert(confirmed.change.asInstanceOf[EventChange.Confirmed].messages.forall(_.content.isEmpty))
      assert(RpcWire.size(pending.toJson) < 2048)
      assertEquals(complete.content, Some(body))
      assertEquals(complete.copy(content = None), confirmed.change.asInstanceOf[EventChange.Confirmed].messages.head)
    }))
  }

  test("large live header batches are delivered atomically through references without body reads") {
    run(ZIO.scoped(for {
      backend <- live
      master = backend.application.master
      _ <- master.createSession(sessionId, Chunk(author))
      port <- fmgp.yallmo.server.TestWebSession.start(backend)
      client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      baseline <- client.subscribeEvents("large-batch")
      saved <- master.append(sessionId, author, (1 to 1200).map(i => MessagePayload.User(i.toString)))
      pending <- client.nextEventUpdate(baseline.subscriptionId)
      confirmed <- client.nextEventUpdate(baseline.subscriptionId)
      paged <- client.subscribeEvents("fixed-membership")
    } yield {
      val provisional = pending.change.asInstanceOf[EventChange.Pending]
      val canonical = confirmed.change.asInstanceOf[EventChange.Confirmed]
      assertEquals(provisional.messages.size, 1200)
      assertEquals(canonical.messages.map(_.id), saved.messages.map(_.id))
      assert(canonical.messages.forall(_.content.isEmpty))
      assertEquals(confirmed.sequence, pending.sequence + 1)
      assertEquals(paged.messages.map(_.id).toSet, saved.messages.map(_.id).toSet)
    }))
  }

  for fault <- List("none", "disconnect", "expired") do
    test(
      s"JVM complete terminal continuation preserves oversized AgentResult and never replays: fault=$fault"
    ) {
      val id = MessageId.sha256("terminal")
      val outcome: BranchOutcome = BranchOutcome.Succeeded(
        id,
        id,
        id,
        fmgp.yallmo.orchestration.AgentResult(author, "🦆\"\n" * 220000),
        Chunk.empty
      )
      val text = outcome.toJson
      run(ZIO.scoped(for {
        executions <- Ref.make(0)
        port <- peer { (channel, request) =>
          if request.method == BranchesSubmit.method then
            executions.update(_ + 1) *> reply(channel, request.id, RpcContinuation("result").toJsonAST.toOption.get)
          else if request.method == EventsRead.method then {
            val params = request.params.as[EventsRead.Params].toOption.get
            if fault == "disconnect" && params.offset > 0 then channel.shutdown
            else if fault == "expired" then
              channel.send(
                ChannelEvent.Read(WebSocketFrame.Text(JsonRpc.Failure(request.id, JsonRpc.Error.InvalidParams).toJson))
              )
            else {
              val end = MessagesRead.end(text, params.offset)
              reply(
                channel,
                request.id,
                EventsRead
                  .Result(params.offset, text.substring(params.offset, end), text.length, end == text.length)
                  .toJsonAST
                  .toOption
                  .get
              )
            }
          } else ZIO.fail(new AssertionError("Unexpected request"))
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        result <- client.submitBranch(BranchesSubmit.Params(id, author, BranchesSubmit.Task("prompt"), author)).either
        count <- executions.get
      } yield {
        if fault == "none" then assertEquals(result, Right(outcome))
        else if fault == "expired" then assertEquals(result, Left(OrchestratorClient.Error.InvalidResponse))
        else assert(result.isLeft)
        assertEquals(count, 1)
      }))
    }

  for fault <- List("remote", "interrupt") do
    test(s"consumed referenced events retire the JVM feed on $fault during assembly") {
      run(ZIO.scoped(for {
        secondChunk <- Promise.make[Nothing, Unit]
        port <- peer { (channel, request) =>
          if request.method == EventsSubscribe.method then
            for {
              _ <- reply(
                channel,
                request.id,
                EventsSubscribe
                  .Result("sub", "stream", "reference-failure", 0L, Nil, Nil, Chunk.empty)
                  .toJsonAST
                  .toOption
                  .get
              )
              _ <- ZIO.foreachDiscard(
                List(
                  EventsUpdate.Params("sub", "stream", "reference-failure", 1L, EventChange.Referenced("ref")),
                  EventsUpdate.Params("sub", "stream", "reference-failure", 2L, EventChange.Pending("later", Nil))
                )
              ) { event =>
                channel.send(
                  ChannelEvent.Read(WebSocketFrame.Text(JsonRpc.Notification(EventsUpdate.method, event).toJson))
                )
              }
            } yield ()
          else if request.method == EventsRead.method then {
            val params = request.params.as[EventsRead.Params].toOption.get
            if params.offset == 0 then
              reply(channel, request.id, EventsRead.Result(0, "partial", 100, false).toJsonAST.toOption.get)
            else
              secondChunk.succeed(()).unit *> (if fault == "remote" then
                                                 channel.send(
                                                   ChannelEvent.Read(
                                                     WebSocketFrame.Text(
                                                       JsonRpc.Failure(request.id, JsonRpc.Error.InvalidParams).toJson
                                                     )
                                                   )
                                                 )
                                               else ZIO.unit)
          } else reply(channel, request.id, Json.Arr())
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        _ <- client.subscribeEvents("reference-failure")
        reading <- client.nextEventUpdate("sub").either.fork
        _ <- secondChunk.await
        outcome <- if fault == "interrupt" then reading.interrupt else reading.await
        later <- client.nextEventUpdate("sub").either
      } yield {
        assert(outcome.isInterrupted || outcome.toEither.exists(_.isLeft))
        assert(later.isLeft, "sequence 2 must never be delivered after consumed sequence 1 was lost")
      }))
    }

  test("interrupting an empty JVM event wait leaves the connection usable") {
    run(ZIO.scoped(for {
      port <- peer { (channel, request) =>
        if request.method == EventsSubscribe.method then
          reply(
            channel,
            request.id,
            EventsSubscribe.Result("sub", "stream", "empty-wait", 0L, Nil, Nil, Chunk.empty).toJsonAST.toOption.get
          )
        else reply(channel, request.id, Json.Arr())
      }
      client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
      _ <- client.subscribeEvents("empty-wait")
      waiting <- client.nextEventUpdate.fork
      _ <- ZIO.yieldNow *> waiting.interrupt
      stillConnected <- client.listSessions.either
    } yield assertEquals(stillConnected, Right(Chunk.empty))))
  }

  test("JVM graph demultiplexing accepts notification before subscribe response and interleaved request IDs") {
    run(ZIO.scoped {
      for {
        port <- peer { (channel, request) =>
          if request.method == EventsSubscribe.method then
            for {
              _ <- channel.send(
                ChannelEvent.Read(
                  WebSocketFrame.Text(
                    JsonRpc
                      .Notification(
                        EventsUpdate.method,
                        EventsUpdate.Params("sub", "stream", "early", 1L, EventChange.Pending("op", Chunk.empty))
                      )
                      .toJson
                  )
                )
              )
              _ <- reply(
                channel,
                request.id,
                EventsSubscribe
                  .Result("sub", "stream", "early", 0L, Chunk.empty, Chunk.empty, Chunk.empty)
                  .toJsonAST
                  .fold(fail(_), identity)
              )
            } yield ()
          else reply(channel, request.id, Json.Arr())
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        baseline <- client.subscribeEvents("early")
        listed <- client.listSessions
        early <- client.nextEventUpdate
      } yield {
        assertEquals(baseline.startSequence, 0L)
        assertEquals(early.sequence, 1L)
        assertEquals(early.nonce, "early")
        assertEquals(listed, Chunk.empty)
      }
    })
  }

  for fault <- List("gap", "stream", "subscription") do
    test(s"JVM event feed rejects wrong $fault without weakening response validation") {
      run(ZIO.scoped {
        for {
          port <- peer { (channel, request) =>
            for {
              _ <- reply(
                channel,
                request.id,
                EventsSubscribe
                  .Result("sub", "stream", "checked", 0L, Chunk.empty, Chunk.empty, Chunk.empty)
                  .toJsonAST
                  .fold(fail(_), identity)
              )
              _ <- channel.send(
                ChannelEvent.Read(
                  WebSocketFrame.Text(
                    JsonRpc
                      .Notification(
                        EventsUpdate.method,
                        EventsUpdate.Params(
                          if fault == "subscription" then "wrong" else "sub",
                          if fault == "stream" then "wrong" else "stream",
                          "checked",
                          if fault == "gap" then 2L else 1L,
                          EventChange.Uncertain("op")
                        )
                      )
                      .toJson
                  )
                )
              )
            } yield ()
          }
          client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
          _ <- client.subscribeEvents("checked")
          result <- client.nextEventUpdate.either
        } yield assertEquals(result, Left(OrchestratorClient.Error.InvalidResponse))
      })
    }

  test("JVM bounds notification-before-response buffering and fails explicitly on overflow") {
    run(ZIO.scoped {
      for {
        port <- peer { (channel, _) =>
          ZIO.foreachDiscard(1 to 129) { sequence =>
            channel.send(
              ChannelEvent.Read(
                WebSocketFrame.Text(
                  JsonRpc
                    .Notification(
                      EventsUpdate.method,
                      EventsUpdate.Params(
                        "sub",
                        "stream",
                        "overflow",
                        sequence.toLong,
                        EventChange.Pending(s"op-$sequence", Chunk.empty)
                      )
                    )
                    .toJson
                )
              )
            )
          }
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        result <- client.subscribeEvents("overflow").either
      } yield assertEquals(result, Left(OrchestratorClient.Error.InvalidResponse))
    })
  }

  for invalid <- List(
      """{"jsonrpc":"2.0","method":"unknown.event","params":{}}""",
      """{"jsonrpc":"2.0","method":"events.update","id":"bad","params":{}}""",
      """{"jsonrpc":"2.0","method":"events.update","result":[],"params":{}}""",
      """{"jsonrpc":"2.0","method":"events.update","params":{},"params":{}}""",
      """{"jsonrpc":"2.0","method":"events.update","params":{"subscriptionId":"s","streamId":"s","nonce":"n","sequence":1,"sequence":2,"change":{"kind":"uncertain","operationId":"o"}}}""",
      JsonRpc
        .Notification(
          EventsUpdate.method,
          EventsUpdate.Params("unsolicited", "stream", "nonce", 1L, EventChange.Uncertain("op"))
        )
        .toJson
    )
  do
    test(s"JVM rejects malformed or unsolicited event notification: ${invalid.take(90)}") {
      run(ZIO.scoped {
        for {
          port <- peer { (channel, _) => channel.send(ChannelEvent.Read(WebSocketFrame.Text(invalid))) }
          client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
          failure <- client.listSessions.either
        } yield assertEquals(failure, Left(OrchestratorClient.Error.InvalidResponse))
      })
    }

  test("WS client reads the supplied live master, including appends after connection") {
    run(ZIO.scoped {
      for {
        backend <- live
        master = backend.application.master
        _ <- master.createSession(sessionId, Chunk(author))
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        info <- client.initialize()
        sessions <- client.listSessions
        before <- client.loadSession(sessionId)
        _ <- master.append(sessionId, author, Chunk(MessagePayload.User("Hello")))
        after <- client.loadSession(sessionId)
        messages <- client.listMessages
        agents <- client.listAgentIds
        // Stay below the connection's nonwaiting worker bound; overload behavior is tested separately.
        concurrent <- ZIO.foreachPar(1 to 20)(_ => client.loadSession(sessionId)).withParallelism(4)
      } yield {
        assertEquals(info.identity.role, Role.Operator)
        assertEquals(info.notifications, List(EventsUpdate.method))
        assert(info.methods.contains(TurnSubmit.method))
        assertEquals(sessions.map(_.id), Chunk(sessionId))
        assertEquals(before.messages, Chunk.empty)
        assertEquals(after.messages.map(_.content.get), Chunk("Hello"))
        assertEquals(messages, after.messages.map(_.copy(content = None)))
        assertEquals(agents.toSet, Set(author) ++ TestWebSession.observerActors)
        assertEquals(concurrent.map(_.messages.size).toSet, Set(1))
      }
    })
  }

  test("human viewer presence is connection-owned, deduplicated and removed only after the final socket closes") {
    val removed = new LinkedBlockingQueue[String]()
    val capture = ZLogger.default.map { line =>
      if line.contains("Viewer identity removed") then removed.offer(line)
      ()
    }
    def awaitRemoval: Task[String] = ZIO.attemptBlocking {
      Option(removed.poll(3, TimeUnit.SECONDS)).getOrElse(throw new AssertionError("No identity removal"))
    }
    run(ZIO.scoped {
      for {
        _ <- MainServer.configureLogging(LogLevel.Info, capture).build
        backend <- live
        master = backend.application.master
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        endpoint = s"ws://127.0.0.1:$port/rpc"
        browser <- raw(port)
        _ <- initialize(browser)
        observer <- fmgp.yallmo.server.TestWebSession.connect(endpoint)
        initial <- observer.listAgentIds
        alice = AgentId("user-alice")
        bob = AgentId("user-bob")
        pair <- ZIO.foreachPar(1 to 2)(_ =>
          fmgp.yallmo.server.TestWebSession
            .connect(endpoint, userId = Some(UserId(AgentId.value(alice).stripPrefix("user-"))))
        )
        other <- fmgp.yallmo.server.TestWebSession.connect(
          endpoint,
          userId = Some(UserId(AgentId.value(bob).stripPrefix("user-"))),
          clientName = "connected-repl"
        )
        bound <- other.initialize("different-client-metadata")
        all <- observer.listAgentIds
        _ <- pair.head.close
        _ <- awaitRemoval
        retained <- observer.listAgentIds
        _ <- pair.last.close
        _ <- awaitRemoval
        isolated <- observer.listAgentIds
        _ <- other.close
        _ <- awaitRemoval
        finalIds <- observer.listAgentIds
        registered <- master.listAgentIds
        _ <- browser.send(JsonRpc.Request(Json.Str("browser"), AgentsList.method, Empty()).toJson)
        browserIds <- browser.read
      } yield {
        assertEquals(initial.toSet, Set(author) ++ TestWebSession.observerActors)
        assertEquals(
          bound.identity,
          Identity(
            UserId(AgentId.value(bob).stripPrefix("user-")),
            Role.Operator,
            Chunk(bob, UserId.websiteAgent(UserId(AgentId.value(bob).stripPrefix("user-"))))
          )
        )
        assertEquals(
          all.toSet,
          Set(alice, bob, author, AgentId("web-user-alice"), AgentId("web-user-bob")) ++ TestWebSession.observerActors
        )
        assertEquals(retained, all)
        assertEquals(isolated.toSet, Set(bob, author, AgentId("web-user-bob")) ++ TestWebSession.observerActors)
        assertEquals(finalIds.toSet, Set(author) ++ TestWebSession.observerActors)
        assertEquals(registered, Chunk(author))
        assertEquals(
          decode[JsonRpc.Success[Chunk[AgentId]]](browserIds).result.toSet,
          Set(author) ++ TestWebSession.observerActors
        )
      }
    })
  }

  test("aborted and rejected-frame authenticated sockets remove presence") {
    val identities = new LinkedBlockingQueue[String]()
    val capture = ZLogger.default.map { line =>
      if line.contains("Viewer identity") then identities.offer(line)
      ()
    }
    def identityLog: Task[String] = ZIO.attemptBlocking {
      Option(identities.poll(3, TimeUnit.SECONDS)).getOrElse(throw new AssertionError("Missing identity lifecycle log"))
    }
    run(ZIO.scoped {
      for {
        _ <- MainServer.configureLogging(LogLevel.Info, capture).build
        backend <- live
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        observer <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        _ <- identityLog // authenticated observer registration
        _ <- ZIO.foreachDiscard(List(false, true)) { rejectFrame =>
          for {
            socket <- raw(port, user = "alice")
            label = AgentId("alice")
            _ <- socket.send(
              JsonRpc
                .Request(
                  Json.Str("init"),
                  Initialize.method,
                  Initialize.Params("raw", Some(label).map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
                )
                .toJson
            )
            _ <- socket.read
            registration <- identityLog
            present <- observer.listAgentIds
            _ <- if rejectFrame then socket.sendBinary else socket.abort
            removal <- identityLog
            absent <- observer.listAgentIds
          } yield {
            assert(present.contains(AgentId("user-" + AgentId.value(label))))
            assertEquals(absent.toSet, Set(author) ++ TestWebSession.observerActors)
            assert(registration.contains("registered"))
            assert(removal.contains("removed"))
            List(registration, removal).foreach { line =>
              assert(!line.contains('\u001b'))
              assert(!line.contains('\u009b'))
              assert(!line.contains("evil\n"))
            }
          }
        }
      } yield ()
    })
  }

  test("raw sockets retain their authenticated principal on every reinitialize") {
    run(ZIO.scoped {
      for {
        backend <- live
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        human <- raw(port, user = "alice")
        alice = AgentId("user-alice")
        replies <- ZIO.foreach(List(Some(alice), Some(alice), Some(AgentId("user-bob")), None)) { id =>
          human.send(
            JsonRpc
              .Request(
                Json.Str("init"),
                Initialize.method,
                Initialize.Params("raw", id.map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
              )
              .toJson
          ) *> human.read
        }
        browser <- raw(port)
        _ <- initialize(browser)
        _ <- initialize(browser)
        _ <- browser.send(
          JsonRpc
            .Request(
              Json.Str("add"),
              Initialize.method,
              Initialize.Params("raw", Some(alice).map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
            )
            .toJson
        )
        added <- browser.read
        _ <- browser.send(JsonRpc.Request(Json.Str("agents"), AgentsList.method, Empty()).toJson)
        ids <- browser.read
      } yield {
        assertEquals(
          decode[JsonRpc.Success[Initialize.Result]](replies.head).result.identity,
          Identity(
            UserId(AgentId.value(alice).stripPrefix("user-")),
            Role.Operator,
            Chunk(alice, UserId.websiteAgent(UserId(AgentId.value(alice).stripPrefix("user-"))))
          )
        )
        assertEquals(replies(1), replies.head)
        assertEquals(
          List(decode[JsonRpc.Failure](replies(2)).error.code),
          List(ErrorCode.Forbidden)
        )
        assertEquals(decode[JsonRpc.Success[Initialize.Result]](replies(3)).result.identity.id, UserId("alice"))
        assertEquals(decode[JsonRpc.Failure](added).error.code, ErrorCode.Forbidden)
        assertEquals(
          decode[JsonRpc.Success[Chunk[AgentId]]](ids).result.toSet,
          Set(alice, author, AgentId("web-user-alice")) ++ TestWebSession.observerActors
        )
      }
    })
  }

  test("WS results exclude private provider continuations and return typed remote errors") {
    run(ZIO.scoped {
      for {
        backend <- live
        master = backend.application.master
        _ <- master.createSession(sessionId, Chunk(author))
        _ <- master.append(
          sessionId,
          author,
          Chunk(
            MessagePayload.Reasoning(
              Some("Public summary"),
              ProviderContinuation(ProviderId.unsafe("provider"), Some("private-item"), "private-ciphertext")
            )
          )
        )
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        messages <- client.listMessages
        missing <- client.loadSession(SessionId.unsafe("missing")).either
      } yield {
        assertEquals(messages.head.content, None)
        assert(!messages.toJson.contains("private-item"))
        assert(!messages.toJson.contains("private-ciphertext"))
        assertEquals(missing, Left(OrchestratorClient.Error.Remote(JsonRpc.Error(ErrorCode.NotFound, "Not found"))))
      }
    })
  }

  test("blob chunks, offsets and limits use the existing master without a blob REST endpoint") {
    run(ZIO.scoped {
      for {
        backend <- live
        master = backend.application.master
        _ <- master.createSession(sessionId, Chunk(author))
        blob = BlobId.fresh()
        _ <- master.appendWithBlobBytes(
          sessionId,
          author,
          MessagePayload.AudioAttachment(blob, AudioFormat.Wav),
          Chunk[Byte](0, 1, -1)
        )
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        listed <- client.listBlobIds
        first <- client.readBlob(blob, 0, 2)
        last <- client.readBlob(blob, 2, 2)
        eof <- client.readBlob(blob, 3, 2)
        invalid <- ZIO.foreach(List((-1L, 2), (4L, 2), (0L, 0), (0L, MaxBlobChunkBytes + 1))) { case (offset, max) =>
          client.readBlob(blob, offset, max).either
        }
      } yield {
        assertEquals(listed, Chunk(blob))
        assertEquals(first.dataBase64, "AAE=")
        assert(!first.eof)
        assertEquals(last.dataBase64, "/w==")
        assert(last.eof)
        assertEquals(eof.dataBase64, "")
        assert(eof.eof)
        assert(invalid.forall(_ == Left(OrchestratorClient.Error.Remote(JsonRpc.Error.InvalidParams))))
      }
    })
  }

  test("raw JSON-RPC requires per-connection initialization and rejects invalid params and unknown methods") {
    run(ZIO.scoped {
      for {
        backend <- live
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        socket <- raw(port)
        _ <- socket.send("""{"jsonrpc":"2.0","id":"before","method":"sessions.list","params":{}}""")
        before <- socket.read
        _ <- socket.send(
          JsonRpc
            .Request(
              Json.Str("collision"),
              Initialize.method,
              Initialize.Params("test", Some(author).map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
            )
            .toJson
        )
        collision <- socket.read
        _ <- socket.send("""{"jsonrpc":"2.0","id":"after-failure","method":"agents.list","params":{}}""")
        unauthorized <- socket.read
        observer <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        unpolluted <- observer.listAgentIds
        _ <- initialize(socket)
        _ <- socket.send("""{"jsonrpc":"2.0","id":"invalid","method":"sessions.create","params":{}}""")
        invalid <- socket.read
        _ <- socket.send("""{"jsonrpc":"2.0","id":"unknown","method":"unknown.method","params":{}}""")
        unknown <- socket.read
        other <- raw(port)
        _ <- other.send("""{"jsonrpc":"2.0","id":"other","method":"sessions.list","params":{}}""")
        isolated <- other.read
      } yield {
        assertEquals(decode[JsonRpc.Failure](before).error.code, ErrorCode.Unauthorized)
        assertEquals(decode[JsonRpc.Failure](collision).error.code, ErrorCode.Forbidden)
        assertEquals(decode[JsonRpc.Failure](unauthorized).error.code, ErrorCode.Unauthorized)
        assertEquals(unpolluted.toSet, Set(author) ++ TestWebSession.observerActors)
        assertEquals(decode[JsonRpc.Failure](invalid).error, JsonRpc.Error.InvalidParams)
        assertEquals(decode[JsonRpc.Failure](unknown).error, JsonRpc.Error.MethodNotFound)
        assertEquals(decode[JsonRpc.Failure](isolated).error.code, ErrorCode.Unauthorized)
      }
    })
  }

  test("raw protocol handles parse/validation errors, batches, null/numeric IDs and notifications") {
    run(ZIO.scoped {
      for {
        backend <- live
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        socket <- raw(port)
        _ <- initialize(socket)
        _ <- socket.send("{} {}")
        parse <- socket.read
        _ <- socket.send("""{"jsonrpc":"1.0","id":true,"method":"sessions.list"}""")
        invalid <- socket.read
        _ <- socket.send(
          """[{"jsonrpc":"2.0","id":null,"method":"sessions.list"},1,{"jsonrpc":"2.0","method":"agents.list"},{"jsonrpc":"2.0","id":7,"method":"missing"}]"""
        )
        batch <- socket.read
        _ <- socket.send("""[{"jsonrpc":"2.0","method":"sessions.list"}]""")
        noReply <- socket.poll
        _ <- socket.send("[]")
        empty <- socket.read
      } yield {
        assertEquals(decode[JsonRpc.Failure](parse).error, JsonRpc.Error.ParseError)
        assertEquals(decode[JsonRpc.Failure](invalid).error, JsonRpc.Error.InvalidRequest)
        val responses = decode[List[Json]](batch)
        assertEquals(responses.size, 3)
        assertEquals(responses.head.as[JsonRpc.Success[Json]].toOption.map(_.id), Some(Json.Null))
        assertEquals(responses.last.as[JsonRpc.Failure].toOption.map(_.id), Some(Json.Num(7)))
        assertEquals(noReply, None)
        assertEquals(decode[JsonRpc.Failure](empty).error, JsonRpc.Error.InvalidRequest)
      }
    })
  }

  test("fragmented text is assembled and foreign browser origins are rejected") {
    run(ZIO.scoped {
      for {
        backend <- live
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        socket <- raw(port)
        _ <- socket.send(
          """{"jsonrpc":"2.0","id":"utf8","method":"initialize","params":{"clientName":"""",
          false
        )
        _ <- socket.send("日本🙂\"}}", true)
        reply <- socket.read
        browser <- raw(port, Some("https://browser.internal:9443")).either
      } yield {
        assertEquals(decode[JsonRpc.Success[Initialize.Result]](reply).id, Json.Str("utf8"))
        assert(browser.isLeft)
      }
    })
  }

  test("client sends human label and custom name in the first initialize and retains it on repeated initialize") {
    run(ZIO.scoped {
      for {
        seen <- Ref.make(Vector.empty[Initialize.Params])
        alice = AgentId("user-alice")
        port <- peer(
          (_, _) => ZIO.unit,
          initializeWith = Some { (channel, request) =>
            val params = request.params.as[Initialize.Params].fold(fail(_), identity)
            seen.update(_ :+ params) *> reply(
              channel,
              request.id,
              Initialize
                .Result(
                  "peer",
                  Identity(
                    params.userId.getOrElse(UserId("local-viewer")),
                    Role.Viewer,
                    params.userId.fold(Chunk.empty[AgentId])(id => Chunk(UserId.chatAgent(id), UserId.websiteAgent(id)))
                  ),
                  Nil,
                  Nil,
                  MaxBlobChunkBytes
                )
                .toJsonAST
                .fold(fail(_), identity)
            )
          }
        )
        client <- fmgp.yallmo.server.TestWebSession.connect(
          s"ws://127.0.0.1:$port/rpc",
          userId = Some(UserId(AgentId.value(alice).stripPrefix("user-"))),
          clientName = "repl"
        )
        repeated <- client.initialize("renamed")
        requests <- seen.get
      } yield {
        assertEquals(
          requests,
          Vector(
            Initialize.Params("repl", Some(alice).map(id => UserId(AgentId.value(id).stripPrefix("user-")))),
            Initialize.Params("renamed", Some(alice).map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
          )
        )
        assertEquals(
          repeated.identity,
          Identity(
            UserId(AgentId.value(alice).stripPrefix("user-")),
            Role.Viewer,
            Chunk(alice, UserId.websiteAgent(UserId(AgentId.value(alice).stripPrefix("user-"))))
          )
        )
      }
    })
  }

  test("failed initialization closes the client scope for ignored labels, wrong roles and remote rejection") {
    run(ZIO.scoped {
      ZIO.foreachDiscard(List("ignored", "operator", "rejected")) { mode =>
        for {
          closed <- Promise.make[Nothing, Unit]
          port <- peer(
            (_, _) => ZIO.unit,
            initializeWith = Some { (channel, request) =>
              if mode == "rejected" then
                channel.send(
                  ChannelEvent.Read(
                    WebSocketFrame.Text(
                      JsonRpc
                        .Failure(
                          request.id,
                          JsonRpc.Error(ErrorCode.Forbidden, "Initialization rejected")
                        )
                        .toJson
                    )
                  )
                )
              else
                reply(
                  channel,
                  request.id,
                  Initialize
                    .Result(
                      "old-peer",
                      Identity(
                        UserId(
                          AgentId
                            .value(if mode == "ignored" then author else AgentId("user-alice"))
                            .stripPrefix("user-")
                        ),
                        if mode == "operator" then Role.Operator else Role.Viewer,
                        Chunk(
                          if mode == "ignored" then author else AgentId("user-alice"),
                          UserId.websiteAgent(
                            UserId(
                              AgentId
                                .value(if mode == "ignored" then author else AgentId("user-alice"))
                                .stripPrefix("user-")
                            )
                          )
                        )
                      ),
                      Nil,
                      Nil,
                      MaxBlobChunkBytes
                    )
                    .toJsonAST
                    .fold(fail(_), identity)
                )
            },
            onClose = closed.succeed(()).unit
          )
          result <- fmgp.yallmo.server.TestWebSession
            .connect(s"ws://127.0.0.1:$port/rpc", userId = Some(UserId("alice")))
            .either
          _ <- closed.await.timeoutFail(new AssertionError("Failed initialize leaked its socket"))(3.seconds)
        } yield {
          if mode == "rejected" then
            assertEquals(
              result,
              Left(
                OrchestratorClient.Error.Remote(
                  JsonRpc.Error(ErrorCode.Forbidden, "Initialization rejected")
                )
              )
            )
          else assertEquals(result, Left(OrchestratorClient.Error.InvalidResponse))
        }
      }
    })
  }

  test("client correlates out-of-order replies, not arrival order") {
    run(ZIO.scoped {
      for {
        first <- Ref.make(Option.empty[Json])
        port <- peer { (channel, request) =>
          if request.method == SessionsList.method then first.set(Some(request.id))
          else
            for {
              id <- first.get.someOrFail(new IllegalStateException("Missing first request"))
              _ <- reply(channel, request.id, Json.Arr(Json.Str("remote-agent")))
              _ <- reply(channel, id, Json.Arr())
            } yield ()
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        sessions <- client.listSessions.fork
        _ <- first.get.repeatUntil(_.isDefined)
        agents <- client.listAgentIds
        loaded <- sessions.join
      } yield {
        assertEquals(loaded, Chunk.empty)
        assertEquals(agents, Chunk(AgentId("remote-agent")))
      }
    })
  }

  test("request timeout removes its pending entry and a late reply does not break the next request") {
    run(ZIO.scoped {
      for {
        port <- peer { (channel, request) =>
          if request.method == SessionsList.method then ZIO.sleep(750.millis) *> reply(channel, request.id, Json.Arr())
          else reply(channel, request.id, Json.Arr(Json.Str("still-connected")))
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc", 500.millis)
        timedOut <- client.listSessions.either
        agents <- client.listAgentIds
      } yield {
        assertEquals(timedOut, Left(OrchestratorClient.Error.RequestTimedOut))
        assertEquals(agents, Chunk(AgentId("still-connected")))
      }
    })
  }

  test("interrupting a local wait sends no cancellation or replay and ignores its late reply") {
    run(ZIO.scoped {
      for {
        abandoned <- Promise.make[Nothing, Json]
        methods <- Ref.make(Vector.empty[String])
        port <- peer { (channel, request) =>
          methods.update(_ :+ request.method) *>
            (if request.method == SessionsList.method then abandoned.succeed(request.id).unit
             else
               abandoned.await.flatMap(id => reply(channel, id, Json.Arr())) *>
                 reply(channel, request.id, Json.Arr(Json.Str("still-connected"))))
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        wait <- client.listSessions.fork
        _ <- abandoned.await
        _ <- wait.interrupt
        agents <- client.listAgentIds
        seen <- methods.get
      } yield {
        assertEquals(agents, Chunk(AgentId("still-connected")))
        assertEquals(seen, Vector(SessionsList.method, AgentsList.method))
      }
    })
  }

  test("disconnect fails pending requests and explicit close makes subsequent calls fail promptly") {
    run(ZIO.scoped {
      for {
        port <- peer { (channel, _) => channel.shutdown }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        pending <- client.listSessions.either
        _ <- client.close
        after <- client.listSessions.either
      } yield {
        assertEquals(pending, Left(OrchestratorClient.Error.Disconnected))
        assertEquals(after, Left(OrchestratorClient.Error.Disconnected))
      }
    })
  }

  test("pending requests are bounded and interruption frees a slot") {
    run(ZIO.scoped {
      for {
        seen <- Ref.make(0)
        port <- peer { (channel, request) =>
          if request.method == SessionsList.method then seen.update(_ + 1)
          else reply(channel, request.id, Json.Arr(Json.Str("available")))
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        pending <- ZIO.foreach(1 to 128)(_ => client.listSessions.fork)
        _ <- seen.get.repeatUntil(_ == 128)
        overflow <- client.listAgentIds.either
        _ <- pending.head.interrupt
        agents <- client.listAgentIds
        _ <- client.close
        stopped <- ZIO.foreach(pending.tail)(_.await)
      } yield {
        assertEquals(overflow, Left(OrchestratorClient.Error.TooManyPendingRequests))
        assertEquals(agents, Chunk(AgentId("available")))
        assert(stopped.forall(_.isFailure))
      }
    })
  }

  test("malformed server replies fail pending calls as protocol errors") {
    run(ZIO.scoped {
      for {
        port <- peer { (channel, _) => channel.send(ChannelEvent.Read(WebSocketFrame.Text("{bad"))) }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        result <- client.listSessions.either
      } yield assertEquals(result, Left(OrchestratorClient.Error.InvalidResponse))
    })
  }

  test("scope exit closes clients and rejects invalid endpoints without opening connections") {
    run(ZIO.scoped {
      for {
        backend <- live
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        scope <- Scope.make
        client <- fmgp.yallmo.server.TestWebSession
          .connect(s"ws://127.0.0.1:$port/rpc")
          .provideEnvironment(ZEnvironment(scope))
        _ <- scope.close(Exit.unit)
        closed <- client.listSessions.either
        invalid <- ZIO.foreach(List("http://localhost/rpc", "ws://user:secret@localhost/rpc", "not a URL")) { url =>
          fmgp.yallmo.server.TestWebSession.connect(url).either
        }
      } yield {
        assertEquals(closed, Left(OrchestratorClient.Error.Disconnected))
        assert(invalid.forall(_ == Left(OrchestratorClient.Error.InvalidEndpoint)))
      }
    })
  }

  test("client assembles fragmented replies including a Unicode code point split across wire frames") {
    run(ZIO.scoped {
      for {
        port <- peer { (channel, request) =>
          val output = JsonRpc.Success(request.id, Chunk(AgentId("日本🙂"))).toJson
          val start = output.indexOf('日')
          val bytes = Chunk.fromArray(output.substring(start).getBytes(java.nio.charset.StandardCharsets.UTF_8))
          channel.send(ChannelEvent.Read(WebSocketFrame.Text(output.substring(0, start), false))) *>
            channel.send(ChannelEvent.Read(WebSocketFrame.Continuation(bytes.take(2), false))) *>
            channel.send(ChannelEvent.Read(WebSocketFrame.Continuation(bytes.drop(2), true)))
        }
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        agents <- client.listAgentIds
      } yield assertEquals(agents, Chunk(AgentId("日本🙂")))
    })
  }

  test("client rejects binary and oversized assembled replies and cleans up pending requests") {
    run(ZIO.scoped {
      ZIO.foreachDiscard(List(false, true)) { oversized =>
        for {
          port <- peer { (channel, request) =>
            if !oversized then channel.send(ChannelEvent.Read(WebSocketFrame.Binary(Chunk[Byte](1))))
            else {
              val output = JsonRpc.Success(request.id, Chunk("x" * RpcWire.MaxMessageBytes)).toJson
              val middle = output.length / 2
              channel.send(ChannelEvent.Read(WebSocketFrame.Text(output.take(middle), false))) *>
                channel.send(
                  ChannelEvent.Read(
                    WebSocketFrame.Continuation(
                      Chunk.fromArray(output.drop(middle).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                      true
                    )
                  )
                )
            }
          }
          client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
          pending <- client.listAgentIds.either
          after <- client.listAgentIds.either
        } yield {
          assertEquals(pending, Left(OrchestratorClient.Error.InvalidResponse))
          assertEquals(after, Left(OrchestratorClient.Error.Disconnected))
        }
      }
    })
  }

  private def peer(
      respond: (WebSocketChannel, JsonRpc.Request[Json.Obj]) => Task[Unit],
      initializeWith: Option[(WebSocketChannel, JsonRpc.Request[Json.Obj]) => Task[Unit]] = None,
      onClose: UIO[Unit] = ZIO.unit
  ): ZIO[Scope, Throwable, Int] = {
    val socket: WebSocketApp[Any] = Handler.webSocket { channel =>
      channel
        .receiveAll {
          case ChannelEvent.Read(WebSocketFrame.Text(text)) =>
            val request = decode[JsonRpc.Request[Json.Obj]](text)
            if request.method == Initialize.method then
              initializeWith.fold(
                channel.send(
                  ChannelEvent.Read(
                    WebSocketFrame.Text(
                      JsonRpc
                        .Success(
                          request.id,
                          Initialize.Result(
                            "peer",
                            Identity(
                              UserId(AgentId.value(author).stripPrefix("user-")),
                              Role.Viewer,
                              Chunk(author, UserId.websiteAgent(UserId(AgentId.value(author).stripPrefix("user-"))))
                            ),
                            List(SessionsList.method, AgentsList.method),
                            Nil,
                            MaxBlobChunkBytes
                          )
                        )
                        .toJson
                    )
                  )
                )
              )(handler => handler(channel, request))
            else respond(channel, request)
          case ChannelEvent.Read(_: WebSocketFrame.Close) => channel.shutdown
          case _                                          => ZIO.unit
        }
        .ensuring(channel.shutdown *> onClose)
    }
    for {
      env <- Server.defaultWith(_.binding("127.0.0.1", 0).gracefulShutdownTimeout(100.millis)).build
      port <- Server
        .install(Routes(Method.GET / "rpc" -> handler { (_: Request) => socket.toResponse }))
        .provideEnvironment(env)
    } yield port
  }

  private def reply(channel: WebSocketChannel, id: Json, result: Json): Task[Unit] =
    channel.send(ChannelEvent.Read(WebSocketFrame.Text(JsonRpc.Success(id, result).toJson)))

  private final class Raw(socket: JWebSocket, messages: LinkedBlockingQueue[Either[Throwable, String]]) {
    def abort: UIO[Unit] = ZIO.succeed(socket.abort())
    def sendBinary: Task[Unit] =
      ZIO
        .attemptBlocking(socket.sendBinary(java.nio.ByteBuffer.wrap(Array[Byte](1)), true).get(3, TimeUnit.SECONDS))
        .unit
    def send(text: String, last: Boolean = true): Task[Unit] =
      ZIO.attemptBlocking(socket.sendText(text, last).get(3, TimeUnit.SECONDS)).unit
    def read: Task[String] = ZIO.attemptBlocking {
      Option(messages.poll(3, TimeUnit.SECONDS))
        .getOrElse(throw new AssertionError("No WebSocket reply"))
        .fold(throw _, identity)
    }
    def poll: Task[Option[Either[Throwable, String]]] =
      ZIO.attemptBlocking(Option(messages.poll(100, TimeUnit.MILLISECONDS)))
  }

  private def raw(port: Int, origin: Option[String] = None, user: String = "observer"): ZIO[Scope, Throwable, Raw] =
    for {
      http <- ZIO.acquireRelease(ZIO.attempt(JHttpClient.newHttpClient()))(client =>
        ZIO.attemptBlocking(client.close()).ignore
      )
      messages = new LinkedBlockingQueue[Either[Throwable, String]]()
      listener = new JWebSocket.Listener {
        private val text = new StringBuilder
        override def onOpen(socket: JWebSocket): Unit = { socket.request(1); () }
        override def onText(socket: JWebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
          text.append(data)
          if last then { messages.offer(Right(text.toString)); text.clear() }
          socket.request(1)
          CompletableFuture.completedFuture(null)
        }
        override def onError(socket: JWebSocket, error: Throwable): Unit = { messages.offer(Left(error)); () }
      }
      cookie <- TestWebSession.cookie(port, user)
      socket <- ZIO.acquireRelease(ZIO.attemptBlocking {
        val builder = http.newWebSocketBuilder().connectTimeout(java.time.Duration.ofSeconds(3))
        builder.header("Cookie", cookie)
        builder.header("Origin", origin.getOrElse(s"http://127.0.0.1:$port"))
        builder.buildAsync(URI.create(s"ws://127.0.0.1:$port/rpc"), listener).get(3, TimeUnit.SECONDS)
      })(socket => ZIO.succeed(socket.abort()))
    } yield new Raw(socket, messages)

  private def initialize(socket: Raw): Task[Unit] =
    socket.send(
      JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("test")).toJson
    ) *> socket.read.unit

  private def decode[A: JsonDecoder](value: String): A = value.fromJson[A].fold(fail(_), identity)

  private def run[A](effect: ZIO[Any, Any, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe
        .run(effect.timeoutFail(new AssertionError("WebSocket test timed out"))(15.seconds))
        .getOrThrowFiberFailure()
    }
}
