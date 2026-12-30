package fmgp.yallmo.server

import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.orchestration.{AgentResult, EventSession, SessionActivitySnapshot, SessionId, SessionInfo}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.time.Instant
import munit.ZSuite
import zio.*
import zio.json.*
import zio.json.ast.Json

final class EventPagesSuite extends ZSuite {
  private val header =
    MessageSnapshot(MessageId.sha256("header"), AgentId("author"), None, Instant.EPOCH, "user", None, Chunk.empty)
  private val initial = EventsSubscribe.Result("sub", "stream", "nonce", 0L, Nil, Nil, Chunk.empty)

  private def read(pages: EventPages, token: String): IO[JsonRpc.Error, String] = {
    def loop(offset: Int, text: String): IO[JsonRpc.Error, String] =
      pages.read(EventsRead.Params(token, offset)).flatMap { page =>
        assert(MessagesRead.valid(offset, page.text, page.total, page.eof))
        assert(RpcWire.size(JsonRpc.Success(Json.Str("request"), page).toJson) < RpcWire.MaxMessageBytes)
        if page.eof then ZIO.succeed(text + page.text) else loop(offset + page.text.length, text + page.text)
      }
    loop(0, "")
  }

  testZ("a small multi-message pending operation is consolidated even without a continuation") {
    val second = header.copy(id = MessageId.sha256("second"), parentId = Some(header.id))
    for {
      pages <- EventPages.make
      _ <- pages.register("sub")
      first <- pages.baseline(initial.copy(pending = Chunk(EventPending("operation", Seq(header, second)))))
    } yield {
      assertEquals(first.next, None)
      assertEquals(first.pending, Chunk(EventPending("operation", Seq(header, second))))
    }
  }

  testZ("two concurrent reservations transfer atomically before either finalizer releases its reservation") {
    for {
      pages <- EventPages.make
      _ <- pages.register("sub")
      _ <- ZIO.foreachDiscard(1 to 4094)(_ => pages.reference("sub", "header"))
      a <- pages.reserveTerminal
      b <- pages.reserveTerminal
      first <- pages.completeTerminal(a, Json.Str("first" * 60000))
      // Deliberately hold A's acquire/release finalizer until B has committed its completed result.
      second <- pages.completeTerminal(b, Json.Str("second" * 60000))
      _ <- pages.releaseTerminal(a) *> pages.releaseTerminal(b)
      blocked <- pages.reserveTerminal.either
      firstText <- read(pages, first.as[RpcContinuation].toOption.get.continuation)
      secondText <- read(pages, second.as[RpcContinuation].toOption.get.continuation)
      next <- pages.reserveTerminal
      _ <- pages.releaseTerminal(next)
    } yield {
      assert(blocked.isLeft)
      assertEquals(firstText.fromJson[String], Right("first" * 60000))
      assertEquals(secondText.fromJson[String], Right("second" * 60000))
    }
  }

  testZ("fixed header pages are count/byte bounded and retain disconnected and backdated membership") {
    val headers =
      (0 until 400).map(i => header.copy(id = MessageId.sha256(i.toString), timestamp = Instant.EPOCH.minusSeconds(i)))
    for {
      pages <- EventPages.make
      _ <- pages.register("sub")
      first <- pages.baseline(initial.copy(messages = headers))
      all <- {
        def loop(
            value: EventsSubscribe.Result,
            counts: List[Int]
        ): IO[JsonRpc.Error, (EventsSubscribe.Result, List[Int])] = value.next match {
          case None        => ZIO.succeed((value, counts))
          case Some(token) =>
            for {
              text <- read(pages, token)
              page <- ZIO.fromEither(text.fromJson[EventsSubscribe.Result]).orDieWith(new RuntimeException(_))
              _ = assert(page.messages.size <= 128)
              merged <- ZIO.fromEither(appendEventPage(value, page)).orDieWith(new RuntimeException(_))
              result <- loop(merged, page.messages.size :: counts)
            } yield result
        }
        loop(first, List(first.messages.size))
      }
    } yield {
      assert(first.messages.nonEmpty && first.messages.size <= 128 && first.next.nonEmpty)
      assertEquals(all._1.messages, headers)
      assert(all._2.size > 1)
      assert(all._1.messages.forall(_.content.isEmpty))
    }
  }

  testZ("activity snapshots paginate running reservations without duplicating or changing their revision") {
    val snapshot = SessionActivitySnapshot(42L, (1 to 300).map(i => SessionId.unsafe(s"running-$i")))
    for {
      pages <- EventPages.make
      _ <- pages.register("sub")
      first <- pages.baseline(initial.copy(activity = Some(snapshot)))
      all <- {
        def loop(value: EventsSubscribe.Result): IO[JsonRpc.Error, EventsSubscribe.Result] = value.next match {
          case None        => ZIO.succeed(value)
          case Some(token) =>
            for {
              text <- read(pages, token)
              page = text.fromJson[EventsSubscribe.Result].toOption.get
              _ = assert(page.activity.get.running.size <= 128)
              merged = appendEventPage(value, page).toOption.get
              result <- loop(merged)
            } yield result
        }
        loop(first)
      }
    } yield {
      assertEquals(first.activity.get.running.size, 128)
      assert(first.next.nonEmpty)
      assertEquals(all.activity, Some(snapshot))
      assertEquals(
        appendEventPage(first, first.copy(activity = Some(snapshot.copy(revision = 43L)))),
        Left("Event page identity changed")
      )
    }
  }

  testZ("large session and pending metadata use complete JSON chunks, not partial canonical values") {
    val metadata = EventSession(
      SessionId.unsafe("large"),
      Seq(AgentId("author")),
      0L,
      None,
      0L,
      info = Some(SessionInfo(title = Some("🦆\"\n" * 200000)))
    )
    val pending = EventPending("operation" * 40000, Seq(header))
    for {
      pages <- EventPages.make
      _ <- pages.register("sub")
      first <- pages.baseline(initial.copy(sessions = Seq(metadata), pending = Chunk(pending)))
      text <- read(pages, first.next.get)
      page = text.fromJson[EventsSubscribe.Result].toOption.get
      rest <- read(pages, page.next.get)
      last = rest.fromJson[EventsSubscribe.Result].toOption.get
    } yield {
      assert(first.sessions.isEmpty && first.pending.isEmpty)
      assertEquals(page.sessions, Seq(metadata))
      assertEquals(last.pending, Chunk(pending))
    }
  }

  testZ("continuations enforce offsets, consume EOF once, and unsubscribe/disconnect release retained pages") {
    for {
      pages <- EventPages.make
      _ <- pages.register("sub")
      token <- pages.reference("sub", "🦆" * 40000)
      bad <- pages.read(EventsRead.Params(token, 1)).either
      _ <- read(pages, token)
      consumed <- pages.read(EventsRead.Params(token)).either
      other <- pages.reference("sub", "retained")
      _ <- pages.remove("sub")
      removed <- pages.read(EventsRead.Params(other)).either
      late <- pages.reference("sub", "late publication").either
      _ <- pages.close
      closed <- pages.baseline(initial).either
    } yield {
      assert(bad.isLeft && consumed.isLeft && removed.isLeft && late.isLeft && closed.isLeft)
    }
  }

  testZ("terminal capacity is reserved before authoring; a fixed oversized result is decoded without reexecution") {
    val text = "🦆\"\n" * 300000
    val result: BranchOutcome = BranchOutcome.Succeeded(
      header.id,
      header.id,
      header.id,
      AgentResult(header.agentId, text),
      Chunk.fromIterable((0 until 1000).map(i => header.copy(id = MessageId.sha256(i.toString))))
    )
    for {
      pages <- EventPages.make
      executions <- Ref.make(0)
      envelope <- pages.terminal(executions.update(_ + 1).as(result.toJsonAST.toOption.get))
      token = envelope.as[RpcContinuation].toOption.get.continuation
      _ <- ZIO.foreachDiscard(1 until OrchestratorWSServer.MaxConnectionWorkers)(_ =>
        pages.terminal(ZIO.succeed(Json.Str("other" * 80000)))
      )
      blocked <- pages.terminal(executions.update(_ + 1).as(Json.Obj())).either
      transferred <- read(pages, token)
      decoded = transferred.fromJson[BranchOutcome]
      count <- executions.get
      accepted <- pages.terminal(ZIO.succeed(Json.Obj())).either
    } yield {
      assertEquals(decoded, Right(result))
      assertEquals(count, 1)
      assert(blocked.left.exists(_.code == ErrorCode.Busy))
      assert(accepted.isRight)
    }
  }

  testZ("a reserved terminal entry remains available at the retained-entry boundary") {
    for {
      pages <- EventPages.make
      _ <- pages.register("sub")
      _ <- ZIO.foreachDiscard(1 until 4096)(_ => pages.reference("sub", "header"))
      executions <- Ref.make(0)
      envelope <- pages.terminal(executions.update(_ + 1).as(Json.Str("result" * 60000)))
      token = envelope.as[RpcContinuation].toOption.get.continuation
      blocked <- pages.terminal(executions.update(_ + 1).as(Json.Obj())).either
      count <- executions.get
      text <- read(pages, token)
    } yield {
      assertEquals(text.fromJson[String], Right("result" * 60000))
      assertEquals(count, 1)
      assert(blocked.left.exists(_.code == ErrorCode.Busy))
    }
  }

  testZ("losing an oversized completed terminal transfer is unknown and never reexecutes authoring") {
    for {
      pages <- EventPages.make
      executions <- Ref.make(0)
      envelope <- pages.terminal(executions.update(_ + 1).as(Json.Str("x" * 400000)))
      token = envelope.as[RpcContinuation].toOption.get.continuation
      _ <- pages.read(EventsRead.Params(token))
      _ <- pages.close
      lost <- pages.read(EventsRead.Params(token, MessagesRead.MaxChunkChars)).either
      count <- executions.get
    } yield {
      assert(lost.isLeft)
      assertEquals(count, 1)
    }
  }
}
