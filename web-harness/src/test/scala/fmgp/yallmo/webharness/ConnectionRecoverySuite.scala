package fmgp.yallmo.webharness

import fmgp.yallmo.model.UserId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import zio.Chunk

final class ConnectionRecoverySuite extends FunSuite {
  private val info = Initialize.Result("server", Identity(UserId("viewer"), Role.Viewer, Chunk.empty), Nil, Nil, 1024)
  private def lost = new OrchestratorWSClient.SocketClosed(1006, "", false)

  private class Harness {
    private val callbacks = mutable.Queue.empty[Runnable]
    given ExecutionContext = new ExecutionContext {
      def execute(runnable: Runnable): Unit = callbacks.enqueue(runnable)
      def reportFailure(error: Throwable): Unit = throw error
    }
    val attempts = mutable.ArrayBuffer.empty[Promise[Initialize.Result]]
    val timers = mutable.ArrayBuffer.empty[(Int, () => Unit)]
    val cancelled = mutable.Set.empty[Int]
    val waiting = mutable.ArrayBuffer.empty[Int]
    val stopped = mutable.ArrayBuffer.empty[Throwable]
    val notices = mutable.ArrayBuffer.empty[UiNotice]
    var connected = 0
    val recovery = new ConnectionRecovery(
      () => { val result = Promise[Initialize.Result](); attempts += result; result.future },
      () => (),
      _ => connected += 1,
      (_, attempt, _) => waiting += attempt,
      error => stopped += error,
      (delay, callback) => {
        val index = timers.size
        timers += ((delay, callback))
        () => { cancelled += index; () }
      },
      () => 0.5,
      notice => { notices += notice; () }
    )
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    def fail(): Unit = { recovery.disconnected(lost); attempts.last.failure(lost); flush() }
  }

  test("notification service receives attempt starts, scheduled retries, success and final failure") {
    val h = new Harness
    h.recovery.reconnect()
    assertEquals(h.notices.last, UiNotice("Connecting to server."))
    h.attempts.last.success(info)
    h.flush()
    assertEquals(h.notices.last, UiNotice("Connected to server."))
    h.recovery.disconnected(lost)
    assertEquals(h.notices.last.level, "warn")
    assert(h.notices.last.message.contains("code=1006"))
    assert(h.notices.last.message.contains("attempt 1/5 scheduled in 1.0 seconds"))
    h.timers.last._2()
    assertEquals(h.notices.last, UiNotice("Reconnecting to server (attempt 1/5)."))
    h.attempts.last.success(info)
    h.flush()
    assertEquals(h.notices.last, UiNotice("Reconnected to server on attempt 1/5. No requests were resent."))
    h.recovery.disconnected(new OrchestratorWSClient.SocketClosed(1008, "Session expired", true))
    assertEquals(h.notices.last.level, "error")
    assert(h.notices.last.message.contains("Session expired"))
    h.recovery.stop()
    val count = h.notices.size
    h.recovery.disconnected(lost)
    h.timers.head._2()
    h.flush()
    assertEquals(h.notices.size, count)
  }

  test("unexpected close retries initialization with bounded exponential backoff; success resets the series") {
    val h = new Harness
    h.recovery.reconnect()
    h.attempts.last.success(info)
    h.flush()
    h.recovery.disconnected(lost)
    assertEquals(h.timers.map(_._1).toList, List(1000))
    for index <- 0 until 5 do {
      h.timers(index)._2()
      h.fail()
    }
    assertEquals(h.attempts.size, 6)
    assertEquals(h.timers.map(_._1).toList, List(1000, 2000, 4000, 8000, 16000))
    assertEquals(h.stopped.size, 1)
    h.recovery.reconnect()
    h.attempts.last.success(info)
    h.flush()
    h.recovery.disconnected(lost)
    assertEquals(h.waiting.last, 1)
    h.recovery.stop()
  }

  test("logout/unmount cancels timers and ignores queued timer and connect callbacks") {
    val h = new Harness
    h.recovery.reconnect()
    h.fail()
    h.recovery.stop()
    assert(h.cancelled.contains(0))
    h.timers.head._2() // A callback already queued before clearTimeout is harmless.
    assertEquals(h.attempts.size, 1)
    h.recovery.reconnect()
    h.recovery.stop()
    h.attempts.last.success(info)
    h.flush()
    assertEquals(h.connected, 0)
  }

  test("explicit reconnect cancels the scheduled retry and never creates parallel attempts") {
    val h = new Harness
    h.recovery.reconnect()
    h.recovery.reconnect()
    assertEquals(h.attempts.size, 1)
    h.fail()
    h.recovery.reconnect()
    assert(h.cancelled.contains(0))
    h.timers.head._2()
    assertEquals(h.attempts.size, 2)
    h.recovery.stop()
  }

  test("authentication, protocol and oversized-message failures do not retry") {
    for code <- List(1002, 1003, 1007, 1008, 1009) do {
      val h = new Harness
      h.recovery.reconnect()
      h.attempts.last.failure(new OrchestratorWSClient.SocketClosed(code, "Rejected", false))
      h.flush()
      assertEquals(h.timers.size, 0)
      assertEquals(h.stopped.size, 1)
      h.recovery.stop()
    }
    assert(OrchestratorWSClient.retryable(new OrchestratorWSClient.ConnectionTimeout))
    assert(OrchestratorWSClient.retryable(new OrchestratorWSClient.RequestTimeout(Initialize.method)))
    assert(!OrchestratorWSClient.retryable(new OrchestratorWSClient.RequestTimeout(SessionsList.method)))
  }

  test("close after initialization but before the success callback cannot report a dead socket as connected") {
    val h = new Harness
    h.recovery.reconnect()
    h.attempts.last.success(info)
    h.recovery.disconnected(lost)
    h.flush()
    assertEquals(h.connected, 0)
    assertEquals(h.timers.size, 1)
    assert(!h.notices.exists(_.message == "Connected to server."))
    h.recovery.stop()
  }
}
