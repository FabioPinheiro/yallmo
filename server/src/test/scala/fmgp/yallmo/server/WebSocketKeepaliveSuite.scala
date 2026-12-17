package fmgp.yallmo.server

import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.Initialize
import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.nio.ByteBuffer
import java.util.concurrent.{CompletableFuture, CompletionStage, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import munit.ZSuite
import zio.*
import zio.http.WebSocketFrame
import zio.json.*
import zio.json.ast.Json

final class WebSocketKeepaliveSuite extends ZSuite {
  override val munitTimeout = scala.concurrent.duration.Duration(45, "seconds")

  testZ("idle connections send repeated protocol Pings; closing the scope stops the sleeping sender") {
    bounded(for {
      result <- ZIO.scoped(for {
        h <- Harness.make
        _ <- OrchestratorWSServer.keepAlive(h.send, h.shutdown).withClock(h.clock).forkScoped
        first <- h.intervals.take
        before <- h.sent.poll
        _ <- first.release.succeed(())
        ping <- h.sent.take
        second <- h.intervals.take
        _ <- second.release.succeed(())
        nextPing <- h.sent.take
        sleeping <- h.intervals.take
      } yield {
        assertEquals(before, None)
        assertEquals(ping, WebSocketFrame.Ping)
        assertEquals(nextPing, WebSocketFrame.Ping)
        (h, sleeping)
      })
      (h, sleeping) = result
      _ <- sleeping.stopped.await
      _ <- sleeping.release.succeed(())
      after <- h.sent.poll
      shutdowns <- h.shutdowns.get
    } yield {
      assertEquals(after, None)
      assertEquals(shutdowns, 0)
    })
  }

  testZ("a failed Ping send shuts down the connection once and ends the keepalive") {
    bounded(ZIO.scoped(for {
      h <- Harness.make
      worker <- OrchestratorWSServer
        .keepAlive(_ => ZIO.fail(new java.io.IOException("test transport failure")), h.shutdown)
        .withClock(h.clock)
        .forkScoped
      interval <- h.intervals.take
      _ <- interval.release.succeed(())
      _ <- worker.join
      shutdowns <- h.shutdowns.get
      further <- h.intervals.poll
    } yield {
      assertEquals(shutdowns, 1)
      assertEquals(further, None)
    }))
  }

  testZ("a stalled Ping send is interrupted at its deadline and shuts down the connection") {
    bounded(ZIO.scoped(for {
      h <- Harness.make
      started <- Promise.make[Nothing, Unit]
      interrupted <- Promise.make[Nothing, Unit]
      worker <- OrchestratorWSServer
        .keepAlive(_ => (started.succeed(()) *> ZIO.never).ensuring(interrupted.succeed(()).unit), h.shutdown)
        .withClock(h.clock)
        .forkScoped
      interval <- h.intervals.take
      _ <- interval.release.succeed(())
      deadline <- h.deadlines.take
      _ <- started.await
      _ <- deadline.release.succeed(())
      _ <- worker.join
      _ <- interrupted.await
      shutdowns <- h.shutdowns.get
    } yield assertEquals(shutdowns, 1)))
  }

  testZ("the Ping deadline includes contention for the shared socket writer") {
    bounded(ZIO.scoped(for {
      h <- Harness.make
      writes <- Semaphore.make(1)
      held <- Promise.make[Nothing, Unit]
      _ <- writes.withPermit(held.succeed(()) *> ZIO.never).forkScoped
      _ <- held.await
      worker <- OrchestratorWSServer
        .keepAlive(frame => writes.withPermit(h.send(frame)), h.shutdown)
        .withClock(h.clock)
        .forkScoped
      interval <- h.intervals.take
      _ <- interval.release.succeed(())
      deadline <- h.deadlines.take
      _ <- deadline.release.succeed(())
      _ <- worker.join
      shutdowns <- h.shutdowns.get
      sent <- h.sent.poll
    } yield {
      assertEquals(shutdowns, 1)
      assertEquals(sent, None)
    }))
  }

  testZ("the authenticated HTTP host sends a real Ping before RPC initialization and still serves RPC afterward") {
    ZIO
      .scoped(for {
        backend <- application.TestServerApplication.make()
        port <- TestWebSession.start(backend)
        cookie <- TestWebSession.cookie(port)
        http <- ZIO.acquireRelease(ZIO.attempt(HttpClient.newHttpClient()))(client =>
          ZIO.attemptBlocking(client.close()).ignore
        )
        ping = new CountDownLatch(1)
        replies = new LinkedBlockingQueue[String]()
        listener = new WebSocket.Listener {
          private val text = new StringBuilder
          override def onOpen(socket: WebSocket): Unit = { socket.request(1); () }
          override def onPing(socket: WebSocket, message: ByteBuffer): CompletionStage[?] = {
            ping.countDown()
            super.onPing(socket, message)
          }
          override def onText(socket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
            text.append(data)
            if last then { replies.offer(text.toString); text.clear() }
            socket.request(1)
            CompletableFuture.completedFuture(null)
          }
        }
        socket <- ZIO.acquireRelease(ZIO.attemptBlocking {
          http
            .newWebSocketBuilder()
            .header("Origin", s"http://127.0.0.1:$port")
            .header("Cookie", cookie)
            .buildAsync(URI.create(s"ws://127.0.0.1:$port/rpc"), listener)
            .get(3, TimeUnit.SECONDS)
        })(socket => ZIO.succeed(socket.abort()))
        received <- ZIO.attemptBlockingInterrupt(ping.await(35, TimeUnit.SECONDS))
        _ <- ZIO.attempt(assert(received, "No server-originated protocol Ping received"))
        _ <- ZIO.attemptBlocking {
          socket
            .sendText(
              JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("keepalive-test")).toJson,
              true
            )
            .get(3, TimeUnit.SECONDS)
        }
        reply <- ZIO.attemptBlocking(Option(replies.poll(3, TimeUnit.SECONDS)))
      } yield {
        val initialized = reply.flatMap(_.fromJson[JsonRpc.Success[Initialize.Result]].toOption)
        assert(initialized.nonEmpty, s"Initialization failed after keepalive: $reply")
        assertEquals(initialized.get.id, Json.Str("init"))
      })
      .timeoutFail(new AssertionError("Real WebSocket keepalive test timed out"))(40.seconds)
  }

  private def bounded[A](effect: Task[A]): Task[A] =
    effect.timeoutFail(new AssertionError("Keepalive test timed out"))(5.seconds)

  private final case class Sleep(release: Promise[Nothing, Unit], stopped: Promise[Nothing, Unit])

  /** Explicit sleep gates avoid wall-clock waits/races in interval, timeout and scope-cleanup tests. */
  private final case class Harness(
      intervals: Queue[Sleep],
      deadlines: Queue[Sleep],
      sent: Queue[WebSocketFrame],
      shutdowns: Ref[Int]
  ) {
    val clock: Clock = new Clock {
      export Clock.ClockLive.{currentTime, currentDateTime, instant, javaClock, localDateTime, nanoTime, scheduler}
      def sleep(duration: => Duration)(using Trace): UIO[Unit] =
        if duration == OrchestratorWSServer.KeepAliveInterval then waitOn(intervals)
        else if duration == OrchestratorWSServer.KeepAliveSendTimeout then waitOn(deadlines)
        else Clock.ClockLive.sleep(duration)

      private def waitOn(queue: Queue[Sleep]): UIO[Unit] = for {
        release <- Promise.make[Nothing, Unit]
        stopped <- Promise.make[Nothing, Unit]
        _ <- (queue.offer(Sleep(release, stopped)) *> release.await).ensuring(stopped.succeed(()).unit)
      } yield ()
    }
    def send(frame: WebSocketFrame): Task[Unit] = sent.offer(frame).unit
    def shutdown: UIO[Unit] = shutdowns.update(_ + 1)
  }

  private object Harness {
    def make: UIO[Harness] = for {
      intervals <- Queue.unbounded[Sleep]
      deadlines <- Queue.unbounded[Sleep]
      sent <- Queue.unbounded[WebSocketFrame]
      shutdowns <- Ref.make(0)
    } yield Harness(intervals, deadlines, sent, shutdowns)
  }
}
