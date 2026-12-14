package fmgp.yallmo.webharness

import com.raquo.airstream.ownership.ManualOwner
import fmgp.yallmo.model.{MessageId, UserId}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import zio.Chunk

final class GraphSessionCreateModelSuite extends FunSuite {
  private val head = MessageId.sha256("head")
  private val other = MessageId.sha256("other")
  private val info = Initialize.Result(
    "server",
    Identity(UserId("test"), Role.Operator, Chunk.empty),
    List(SessionsCreate.method),
    Nil,
    MaxBlobChunkBytes
  )

  private class Harness {
    val callbacks = mutable.Queue.empty[Runnable]
    given ExecutionContext = new ExecutionContext {
      def execute(r: Runnable): Unit = callbacks.enqueue(r)
      def reportFailure(e: Throwable): Unit = throw e
    }
    var connection = 1L
    var busy = false
    val requests = mutable.ArrayBuffer.empty[(SessionsCreate.Params, Promise[SessionState])]
    val accepted = mutable.ArrayBuffer.empty[SessionState]
    val owner = new ManualOwner
    val model = new GraphSessionCreateModel(
      params => { val p = Promise[SessionState](); requests += params -> p; p.future },
      () => connection,
      () => busy
    )
    model.created.events.foreach(snapshot => { accepted += snapshot; () })(using owner)
    model.configure(info)
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    def success: SessionState = SessionState(requests.last._1.name, Nil, 1, Some(requests.last._1.head))
  }

  test("capture a stable new ID and head, prevent double creation and publish only a matching acknowledgement") {
    val h = new Harness
    h.model.createAt(head); h.model.createAt(head); h.model.createAt(other)
    assertEquals(h.requests.size, 1)
    assertEquals(h.requests.head._1.head, head)
    val id = h.requests.head._1.name.value
    assertEquals(java.util.UUID.fromString(id).toString, id)
    val snapshot = h.success
    h.requests.head._2.success(snapshot); h.flush()
    assertEquals(h.accepted.toList, List(snapshot))
    assert(!h.model.attempts.now()(head).saving)
    assert(!h.model.attempts.now()(head).reviewRequired)
    h.owner.killSubscriptions()
  }

  test("disconnect or a lost response requires explicit review and never replays creation") {
    for disconnect <- List(false, true) do {
      val h = new Harness
      h.model.createAt(head)
      if disconnect then { h.model.disable(); h.connection += 1; h.model.configure(info) }
      h.requests.head._2.failure(new RuntimeException("lost")); h.flush()
      assert(h.model.attempts.now()(head).reviewRequired)
      assert(h.model.attempts.now()(head).notice.contains(h.requests.head._1.name.value))
      h.model.createAt(head)
      assertEquals(h.requests.size, 1)
      h.model.reviewed(head); h.model.createAt(head)
      assertEquals(h.requests.size, 2)
      assert(h.requests.head._1.name != h.requests.last._1.name)
      h.owner.killSubscriptions()
    }
  }

  test("capabilities and busy work prevent creation; a known rejection does not count as a session") {
    val h = new Harness
    h.model.configure(info.copy(identity = info.identity.copy(role = Role.Viewer)))
    h.model.createAt(head)
    assert(h.requests.isEmpty)
    h.model.configure(info)
    h.busy = true; h.model.createAt(head)
    assert(h.requests.isEmpty)
    h.busy = false; h.model.createAt(head)
    h.requests.head._2.failure(new OrchestratorWSClient.RpcException(JsonRpc.Error(ErrorCode.NotFound, "missing")))
    h.flush()
    assert(h.accepted.isEmpty)
    assert(!h.model.attempts.now()(head).reviewRequired)
    h.owner.killSubscriptions()
  }

  test("mismatched replies are uncertain and cannot create a session at a different message") {
    val h = new Harness
    h.model.createAt(head)
    h.requests.head._2.success(h.success.copy(head = Some(other))); h.flush()
    assert(h.accepted.isEmpty)
    assert(h.model.attempts.now()(head).reviewRequired)
    h.owner.killSubscriptions()
  }
}
