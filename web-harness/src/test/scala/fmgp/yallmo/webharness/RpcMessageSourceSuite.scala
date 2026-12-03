package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, Message, MessageData, MessageId}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.time.Instant
import munit.FunSuite
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import zio.*
import zio.json.*

final class RpcMessageSourceSuite extends FunSuite {
  import OrchestratorWSClientSuite.Harness

  private val original = Message(MessageData(AgentId("author"), None, Instant.EPOCH, Message.User("one")))
  private val first = MessageSnapshot.complete(original)
  private val second = first.copy(id = MessageId.sha256("second"), parentId = Some(first.id), content = Some("two"))

  private def run(effect: ZIO[Scope, Any, Unit]): Future[Unit] = Unsafe.unsafe { (unsafe: Unsafe) ?=>
    Runtime.default.unsafe.runToFuture(
      ZIO
        .scoped(effect)
        .mapError(error => new AssertionError(error.toString))
        .timeoutFail(new AssertionError("RPC message repository test timed out"))(5.seconds)
    )
  }
  private def awaitCached(repository: MessageRepository, id: MessageId): ZIO[Scope, Nothing, MessageSnapshot] =
    for {
      changes <- repository.subscribe
      result <- {
        def read: UIO[MessageSnapshot] = repository.cached(id).flatMap {
          case Some(value) => ZIO.succeed(value)
          case None        => changes.take *> ZIO.suspendSucceed(read)
        }
        read
      }
    } yield result

  test("a Unicode body larger than one WebSocket frame is assembled once and never cached partially") {
    val h = new Harness()
    val body = "🦆\"\n" * 220000
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      loading <- repository.get(first.id).fork
      duplicate <- repository.get(first.id).fork
      _ <- {
        def serve(index: Int): Task[Unit] = for {
          request <- ZIO.fromFuture(_ => h.awaitRequest(MessagesRead.method, index))
          params = request.params.toJson.fromJson[MessagesRead.Params].toOption.get
          end = MessagesRead.end(body, params.offset)
          cached <- repository.cached(first.id)
          _ <- ZIO.succeed(assertEquals(cached, None))
          _ <- ZIO.succeed(
            h.reply(
              request,
              MessagesRead.Result(
                first.copy(content = None),
                params.offset,
                body.substring(params.offset, end),
                body.length,
                end == body.length
              )
            )
          )
          _ <- if end == body.length then ZIO.unit else serve(index + 1)
        } yield ()
        serve(0)
      }
      result <- loading.join
      shared <- duplicate.join
    } yield {
      assertEquals(result.content, Some(body))
      assertEquals(shared, result)
      assert(h.sent.count(_.method == MessagesRead.method) > 1)
      assertEquals(h.sent.count(_.method == MessagesAncestors.method), 0)
    })
  }

  test("get uses one bounded RPC request for exactly the requested ID, then reads from cache") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      loading <- repository.get(second.id).fork
      request <- ZIO.fromFuture(_ => h.awaitRequest(MessagesRead.method))
      params = request.params.toJson.fromJson[MessagesRead.Params].toOption.get
      _ <- ZIO.succeed(h.reply(request, MessagesRead.Result(second.copy(content = None), 0, "two", 3, true)))
      result <- loading.join
      cached <- repository.get(second.id)
      parent <- repository.cached(first.id)
    } yield {
      assertEquals(params, MessagesRead.Params(second.id))
      assertEquals(result, second)
      assertEquals(cached, second)
      assertEquals(parent, None)
      assertEquals(h.sent.map(_.method).toList, List(Initialize.method, MessagesRead.method))
      assertEquals(h.sockets.size, 1)
    })
  }

  test("baseline and confirmed updates populate the repository, pending and retired events do not") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      feed <- ZIO.succeed(h.client.subscribeEvents(_ => ()))
      request <- ZIO.fromFuture(_ => h.awaitRequest(EventsSubscribe.method))
      nonce = request.params.toJson.fromJson[EventsSubscribe.Params].toOption.get.nonce
      _ <- ZIO.succeed(
        h.reply(
          request,
          EventsSubscribe.Result(
            "sub",
            "stream",
            nonce,
            0L,
            Chunk(first),
            Nil,
            Chunk(EventPending("optimistic", Chunk(second)))
          )
        )
      )
      _ <- ZIO.fromFuture(_ => feed.result)
      baseline <- awaitCached(repository, first.id)
      pending <- repository.cached(second.id)
      _ <- ZIO.succeed(
        h.sockets.last.events.message(
          JsonRpc
            .Notification(
              EventsUpdate.method,
              EventsUpdate.Params("sub", "stream", nonce, 1L, EventChange.Pending("op", Chunk(second)))
            )
            .toJson
        )
      )
      stillPending <- repository.cached(second.id)
      _ <- ZIO.succeed(
        h.sockets.last.events.message(
          JsonRpc
            .Notification(
              EventsUpdate.method,
              EventsUpdate.Params("sub", "stream", nonce, 2L, EventChange.Confirmed("op", Chunk(second), Nil))
            )
            .toJson
        )
      )
      confirmed <- awaitCached(repository, second.id)
      _ <- repository.clear
      _ <- ZIO.succeed(feed.cancel())
      unsubscribe <- ZIO.fromFuture(_ => h.awaitRequest(EventsUnsubscribe.method))
      _ <- ZIO.succeed(h.reply(unsubscribe, Empty()))
      _ <- ZIO.succeed(
        h.sockets.last.events.message(
          JsonRpc
            .Notification(
              EventsUpdate.method,
              EventsUpdate.Params("sub", "stream", nonce, 3L, EventChange.Confirmed("retired", Chunk(first), Nil))
            )
            .toJson
        )
      )
      ignored <- repository.cached(first.id)
    } yield {
      assertEquals(baseline, first)
      assertEquals(pending, None)
      assertEquals(stillPending, None)
      assertEquals(confirmed, second)
      assertEquals(ignored, None)
      assertEquals(h.sent.count(_.method == EventsSubscribe.method), 1)
      assertEquals(h.sent.count(_.method == MessagesAncestors.method), 0)
    })
  }

  test("confirmed events before the bootstrap reply can satisfy get without another RPC") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      feed <- ZIO.succeed(h.client.subscribeEvents(_ => ()))
      request <- ZIO.fromFuture(_ => h.awaitRequest(EventsSubscribe.method))
      nonce = request.params.toJson.fromJson[EventsSubscribe.Params].toOption.get.nonce
      _ <- ZIO.succeed(
        h.sockets.last.events.message(
          JsonRpc
            .Notification(
              EventsUpdate.method,
              EventsUpdate.Params("sub", "stream", nonce, 1L, EventChange.Confirmed("saved", Chunk(first), Nil))
            )
            .toJson
        )
      )
      observed <- awaitCached(repository, first.id)
      cached <- repository.get(first.id)
      _ <- ZIO.succeed(h.reply(request, EventsSubscribe.Result("sub", "stream", nonce, 0L, Nil, Nil, Chunk.empty)))
      _ <- ZIO.fromFuture(_ => feed.result)
    } yield {
      assertEquals(observed, first)
      assertEquals(cached, first)
      assertEquals(h.sent.count(_.method == MessagesAncestors.method), 0)
    })
  }

  test("list, session, ancestry and invocation replies feed the same public-message cache") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      listing <- ZIO.succeed(h.client.messages())
      request <- ZIO.fromFuture(_ => h.awaitRequest(MessagesList.method))
      _ <- ZIO.succeed(h.reply(request, Chunk(first)))
      _ <- ZIO.fromFuture(_ => listing)
      listed <- awaitCached(repository, first.id)
      _ <- repository.clear
      session <- ZIO.succeed(h.client.session("session"))
      sessionRequest <- ZIO.fromFuture(_ => h.awaitRequest(SessionsGet.method))
      _ <- ZIO.succeed(
        h.reply(
          sessionRequest,
          SessionSnapshot(
            fmgp.yallmo.orchestration.SessionId.unsafe("session"),
            Nil,
            Chunk(first)
          )
        )
      )
      _ <- ZIO.fromFuture(_ => session)
      selected <- awaitCached(repository, first.id)
      _ <- repository.clear
      invoked <- ZIO.succeed(h.client.invokeAgent(AgentsInvoke.Params(original.agentId, original, original.agentId)))
      invocationRequest <- ZIO.fromFuture(_ => h.awaitRequest(AgentsInvoke.method))
      _ <- ZIO.succeed(h.reply(invocationRequest, original))
      _ <- ZIO.fromFuture(_ => invoked)
      saved <- awaitCached(repository, first.id)
      cached <- repository.get(first.id)
    } yield {
      assertEquals(listed, first)
      assertEquals(selected, first)
      assertEquals(saved, first)
      assertEquals(cached, first)
      assertEquals(h.sent.count(_.method == MessagesAncestors.method), 0)
    })
  }

  test("failed branch replies still cache their confirmed saved messages") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      branch <- ZIO.succeed(
        h.client.submitBranch(
          BranchesSubmit.Params(
            first.id,
            original.agentId,
            BranchesSubmit.Task("prompt"),
            original.agentId
          )
        )
      )
      request <- ZIO.fromFuture(_ => h.awaitRequest(BranchesSubmit.method))
      _ <- ZIO.succeed(
        h.reply(
          request,
          BranchOutcome.Failed(
            first.id,
            PromptAcceptance.Accepted,
            Some(second.id),
            Some(second.id),
            Chunk(second),
            ApplicationError("execution_failed", "Saved prompt, execution failed")
          ): BranchOutcome
        )
      )
      _ <- ZIO.fromFuture(_ => branch)
      saved <- awaitCached(repository, second.id)
      cached <- repository.get(second.id)
    } yield {
      assertEquals(saved, second)
      assertEquals(cached, second)
      assertEquals(h.sent.count(_.method == MessagesAncestors.method), 0)
    })
  }

  test("disconnect clears cached values immediately on lookup and reconnect rejects old socket observations") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      _ <- repository.remember(Chunk(first))
      oldSocket = h.sockets.last
      _ <- ZIO.succeed(h.client.close())
      absent <- repository.cached(first.id)
      _ <- ZIO.fromFuture(_ => h.initialize())
      _ <- ZIO.succeed(
        oldSocket.events.message(
          JsonRpc
            .Notification(
              EventsUpdate.method,
              EventsUpdate.Params("old", "stream", "events-1", 1L, EventChange.Confirmed("old", Chunk(first), Nil))
            )
            .toJson
        )
      )
      after <- repository.cached(first.id)
    } yield {
      assertEquals(absent, None)
      assertEquals(after, None)
      assertEquals(h.sockets.size, 2)
    })
  }

  test("missing message errors remain typed and do not create cache entries") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      repository <- MessageRepository.make(new RpcMessageSource(h.client))
      _ <- ZIO.fromFuture(_ => h.initialize())
      loading <- repository.get(first.id).either.fork
      request <- ZIO.fromFuture(_ => h.awaitRequest(MessagesRead.method))
      _ <- ZIO.succeed(
        h.sockets.last.events
          .message(JsonRpc.Failure(request.id, JsonRpc.Error(ErrorCode.NotFound, "Not found")).toJson)
      )
      failure <- loading.join
      ids <- repository.knownIds
    } yield {
      assertEquals(failure, Left(MessageRepository.Error.NotFound(first.id)))
      assertEquals(ids, Chunk.empty)
    })
  }

  for (
    page <- List(
      MessagesRead.Result(second.copy(content = None), 0, "two", 3, true),
      MessagesRead.Result(first.copy(content = None), 1, "one", 3, true),
      MessagesRead.Result(first, 0, "one", 3, true),
      MessagesRead.Result(
        first.copy(content = None),
        0,
        "x" * (MessagesRead.MaxChunkChars + 1),
        MessagesRead.MaxChunkChars + 1,
        true
      )
    )
  )
    test(
      s"invalid single-message replies are not cached: ${page.header.id} offset=${page.offset} length=${page.text.length}"
    ) {
      val h = new Harness()
      run(for {
        _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
        repository <- MessageRepository.make(new RpcMessageSource(h.client))
        _ <- ZIO.fromFuture(_ => h.initialize())
        loading <- repository.get(first.id).either.fork
        request <- ZIO.fromFuture(_ => h.awaitRequest(MessagesRead.method))
        _ <- ZIO.succeed(h.reply(request, page))
        failure <- loading.join
        ids <- repository.knownIds
      } yield {
        assert(failure.isLeft)
        assertEquals(ids, Chunk.empty)
      })
    }

  test("closing the scope detaches its RPC observer and prevents later cache writes") {
    val h = new Harness()
    run(for {
      _ <- ZIO.addFinalizer(ZIO.succeed(h.client.close()))
      owner <- Scope.make
      repository <- owner.extend(MessageRepository.make(new RpcMessageSource(h.client)))
      _ <- ZIO.fromFuture(_ => h.initialize())
      _ <- owner.close(Exit.unit)
      listing <- ZIO.succeed(h.client.messages())
      request <- ZIO.fromFuture(_ => h.awaitRequest(MessagesList.method))
      _ <- ZIO.succeed(h.reply(request, Chunk(first)))
      _ <- ZIO.fromFuture(_ => listing)
      ids <- repository.knownIds
      failure <- repository.get(first.id).either
    } yield {
      assertEquals(ids, Chunk.empty)
      assertEquals(failure, Left(MessageRepository.Error.Closed))
    })
  }
}
