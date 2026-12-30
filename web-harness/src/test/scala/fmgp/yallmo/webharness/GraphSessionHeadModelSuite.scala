package fmgp.yallmo.webharness

import fmgp.yallmo.model.{MessageId, UserId}
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import zio.Chunk

final class GraphSessionHeadModelSuite extends FunSuite {
  private val id = SessionId.unsafe("main")
  private val original = MessageId.sha256("original")
  private val target = MessageId.sha256("target")
  private val competing = MessageId.sha256("competing")
  private val info = Initialize.Result(
    "server",
    Identity(UserId("test"), Role.Operator, Chunk.empty),
    List(SessionsMoveHead.method),
    Nil,
    MaxBlobChunkBytes
  )

  private class Harness {
    val callbacks = mutable.Queue.empty[Runnable]
    given ExecutionContext = new ExecutionContext {
      def execute(r: Runnable): Unit = callbacks.enqueue(r)
      def reportFailure(e: Throwable): Unit = throw e
    }
    val writes = mutable.ArrayBuffer.empty[(SessionsMoveHead.Params, Promise[SessionState])]
    val reads = mutable.ArrayBuffer.empty[(SessionId, Promise[SessionState])]
    val updates = mutable.ArrayBuffer.empty[SessionState]
    var connection = 1L
    var busy = false
    var running = Set.empty[SessionId]
    val model = new GraphSessionHeadModel(
      params => { val p = Promise[SessionState](); writes += params -> p; p.future },
      session => { val p = Promise[SessionState](); reads += session -> p; p.future },
      () => connection,
      () => busy,
      updates += _,
      sessionBusy = session => running.contains(session)
    )
    model.configure(info)
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    def snapshot(head: MessageId): SessionState = SessionState(id, Nil, 1, Some(head))
    def change(): Unit = model.change(id, Some(original), MessageId.value(target))
  }

  test("capture the original head once, block double save, apply acknowledgement, never auto-retry") {
    val h = new Harness
    h.change()
    h.model.change(id, Some(competing), MessageId.value(target))
    h.model.save(id); h.model.save(id)
    assertEquals(h.writes.size, 1)
    assertEquals(h.writes.head._1, SessionsMoveHead.Params(id, Some(original), target))
    h.writes.head._2.success(h.snapshot(target)); h.flush()
    assertEquals(h.updates.toList, List(h.snapshot(target)))
    assertEquals(h.model.drafts.now()(id).expectedHead, Some(target))
    h.model.save(id)
    assertEquals(h.writes.size, 1)
  }

  test("conflict/unknown requires explicit reload and review; read never repeats the mutation") {
    val h = new Harness
    h.change(); h.model.save(id)
    h.writes.head._2.failure(new RuntimeException("conflict")); h.flush()
    assert(h.model.drafts.now()(id).needsRefresh)
    h.model.save(id)
    assertEquals(h.writes.size, 1)
    h.model.refresh(id)
    h.reads.head._2.success(h.snapshot(competing)); h.flush()
    assertEquals(h.writes.size, 1)
    val draft = h.model.drafts.now()(id)
    assertEquals(draft.head, MessageId.value(target))
    assertEquals(draft.expectedHead, Some(competing))
    assert(!draft.needsRefresh)
    h.model.save(id)
    assertEquals(h.writes.last._1.expectedHead, Some(competing))
  }

  test("disconnect invalidates callbacks and preserves an uncertain edit across reconnect") {
    val h = new Harness
    h.change(); h.model.save(id)
    h.model.disable(); h.connection += 1
    h.model.configure(info)
    h.writes.head._2.success(h.snapshot(target)); h.flush()
    assertEquals(h.updates.toList, Nil)
    assert(h.model.drafts.now()(id).needsRefresh)
    h.model.save(id)
    assertEquals(h.writes.size, 1)
  }

  test("observed server activity blocks only the affected session even for direct save calls") {
    val h = new Harness
    h.change()
    h.running = Set(id)
    h.model.save(id)
    assert(h.writes.isEmpty)
    val other = SessionId.unsafe("independent")
    h.model.change(other, Some(original), MessageId.value(target))
    h.model.save(other)
    assertEquals(h.writes.map(_._1.sessionId).toList, List(other))
    h.running = Set.empty
    h.model.save(id)
    assertEquals(h.writes.map(_._1.sessionId).toList, List(other, id))
  }

  test("capabilities, busy work and malformed targets prevent writes; empty sessions use an explicit expected null") {
    val h = new Harness
    h.change(); h.busy = true; h.model.save(id)
    assert(h.writes.isEmpty)
    h.busy = false
    h.model.configure(info.copy(identity = Identity(UserId("viewer"), Role.Viewer, Chunk.empty)))
    h.model.save(id)
    assert(h.writes.isEmpty)
    h.model.configure(info)
    h.model.change(id, Some(original), "invalid"); h.model.save(id)
    assert(h.writes.isEmpty)
    val empty = SessionId.unsafe("empty")
    h.model.change(empty, None, MessageId.value(target)); h.model.save(empty)
    assertEquals(h.writes.head._1, SessionsMoveHead.Params(empty, None, target))
  }
}
