package fmgp.yallmo.webharness

import fmgp.yallmo.model.UserId
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import zio.Chunk

final class ServerRestartModelSuite extends FunSuite {
  import ServerRestartPhase.*
  private val info = Initialize.Result(
    "server",
    Identity(UserId("test"), Role.Operator, Chunk.empty, admin = true),
    List(ServerRestart.method),
    Nil,
    1024
  )

  private class Harness {
    private val callbacks = mutable.Queue.empty[Runnable]
    given ExecutionContext = new ExecutionContext {
      def execute(runnable: Runnable): Unit = callbacks.enqueue(runnable)
      def reportFailure(error: Throwable): Unit = throw error
    }
    val requests = mutable.ArrayBuffer.empty[Promise[ServerRestart.Result]]
    val probes = mutable.ArrayBuffer.empty[Promise[Boolean]]
    val timers = mutable.ArrayBuffer.empty[(Int, () => Unit)]
    val cancelled = mutable.Set.empty[Int]
    var starting = 0
    var rejected = 0
    var ready = 0
    val model = new ServerRestartModel(
      () => { val p = Promise[ServerRestart.Result](); requests += p; p.future },
      () => { val p = Promise[Boolean](); probes += p; p.future },
      () => starting += 1,
      () => rejected += 1,
      () => ready += 1,
      (delay, callback) => {
        val index = timers.size
        timers += ((delay, callback))
        () => { cancelled += index; () }
      }
    )
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    def submit(): Unit = { model.configure(info); model.begin(); model.confirm() }
    def nextProbe(): Unit = timers.last._2()
  }

  test("capability, administrator and operator checks precede confirmation; cancel never submits") {
    val h = new Harness
    h.model.begin()
    assertEquals(h.model.phase.now(), Idle)
    h.model.configure(info.copy(methods = Nil))
    h.model.begin()
    assertEquals(h.model.phase.now(), Idle)
    h.model.configure(info.copy(identity = info.identity.copy(admin = false)))
    h.model.begin()
    assertEquals(h.model.phase.now(), Idle)
    h.model.configure(info.copy(identity = info.identity.copy(role = Role.Viewer)))
    h.model.begin()
    assertEquals(h.model.phase.now(), Idle)
    h.model.configure(info)
    h.model.begin()
    assertEquals(h.model.phase.now(), Confirming)
    h.model.cancelConfirmation()
    h.model.confirm()
    assertEquals(h.requests.size, 0)
    h.model.begin()
    h.model.disconnected()
    h.model.confirm()
    assertEquals(h.model.phase.now(), Idle)
    assertEquals(h.requests.size, 0)
  }

  test("confirm is single-flight; only a new login gate, not a live old session, completes waiting") {
    val h = new Harness
    h.submit()
    h.model.confirm()
    h.model.begin()
    assertEquals(h.requests.size, 1)
    assertEquals(h.starting, 1)
    assert(h.model.restarting)
    h.requests.head.success(ServerRestart.Result(true))
    h.flush()
    assertEquals(h.model.phase.now(), Waiting)
    assertEquals(h.timers.map(_._1).toList, List(1200000, 3000))
    h.nextProbe()
    h.probes.last.success(false)
    h.flush()
    assertEquals(h.ready, 0)
    h.nextProbe()
    h.probes.last.success(true)
    h.flush()
    assertEquals(h.ready, 1)
    assert(h.cancelled.contains(0))
    assertEquals(h.requests.size, 1)
  }

  test("lost acknowledgment and disconnect check readiness without reconnecting or replaying") {
    val h = new Harness
    h.submit()
    h.model.disconnected()
    h.requests.head.failure(new OrchestratorWSClient.SocketClosed(1006, "", false))
    h.flush()
    assertEquals(h.model.phase.now(), Uncertain)
    for _ <- 0 until 3 do {
      h.nextProbe()
      h.probes.last.failure(new RuntimeException("offline"))
      h.flush()
    }
    h.model.configure(info)
    h.model.begin()
    h.model.confirm()
    assertEquals(h.requests.size, 1)
    assertEquals(h.rejected, 0)
    assertEquals(h.ready, 0)
  }

  test("explicit authorization/contract rejection stops checks and resumes normal connection handling") {
    for error <- List(
        JsonRpc.Error.MethodNotFound,
        JsonRpc.Error.InvalidParams,
        JsonRpc.Error(ErrorCode.Forbidden, "denied"),
        JsonRpc.Error(ErrorCode.Unauthorized, "denied")
      )
    do {
      val h = new Harness
      h.submit()
      h.requests.head.failure(new OrchestratorWSClient.RpcException(error))
      h.flush()
      assertEquals(h.model.phase.now(), Failed)
      assert(!h.model.restarting)
      assertEquals(h.rejected, 1)
      assertEquals(h.cancelled.toSet, Set(0, 1))
      h.nextProbe()
      assertEquals(h.probes.size, 0)
    }
  }

  test("internal error remains an uncertain outcome, never permission to replay") {
    val h = new Harness
    h.submit()
    h.requests.head.failure(new OrchestratorWSClient.RpcException(JsonRpc.Error.InternalError))
    h.flush()
    assertEquals(h.model.phase.now(), Uncertain)
    assertEquals(h.rejected, 0)
    h.nextProbe()
    assertEquals(h.probes.size, 1)
    assertEquals(h.requests.size, 1)
  }

  test("deadline cancels polling and ignores late request/probe callbacks") {
    val h = new Harness
    h.submit()
    h.nextProbe()
    h.timers.head._2()
    assertEquals(h.model.phase.now(), TimedOut)
    h.requests.head.success(ServerRestart.Result(true))
    h.probes.head.success(true)
    h.flush()
    assertEquals(h.model.phase.now(), TimedOut)
    assertEquals(h.ready, 0)
    assert(h.model.restarting)
  }

  test("logout/unmount cancels timers and retires already queued callbacks") {
    val h = new Harness
    h.submit()
    h.nextProbe()
    h.model.stop()
    h.requests.head.success(ServerRestart.Result(true))
    h.probes.head.success(true)
    h.flush()
    h.timers.foreach(_._2())
    assertEquals(h.ready, 0)
    assertEquals(h.probes.size, 1)
    assertEquals(h.requests.size, 1)
    assert(h.cancelled.contains(0))
  }
}
