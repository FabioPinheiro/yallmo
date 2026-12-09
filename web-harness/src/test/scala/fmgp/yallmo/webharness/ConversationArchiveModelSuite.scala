package fmgp.yallmo.webharness

import fmgp.yallmo.model.UserId
import fmgp.yallmo.orchestration.{SessionId, SessionMetadata}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.time.Instant
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import zio.Chunk

final class ConversationArchiveModelSuite extends FunSuite {
  private val id = SessionId.unsafe("archive-test")
  private val initial = SessionState(id, Nil, 0L, None, Some(SessionMetadata(revision = 3L)))
  private val archived = initial.copy(meta = Some(SessionMetadata(archivedAt = Some(Instant.EPOCH), revision = 4L)))
  private val info = Initialize.Result(
    "server",
    Identity(UserId("test"), Role.Operator, Chunk.empty),
    List(SessionsArchive.method),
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
    val requests = mutable.ArrayBuffer.empty[(SessionsArchive.Params, Promise[SessionState])]
    val reads = mutable.ArrayBuffer.empty[Promise[SessionState]]
    val accepted = mutable.ArrayBuffer.empty[SessionState]
    val model = new ConversationArchiveModel(
      params => { val p = Promise[SessionState](); requests += params -> p; p.future },
      session => { assertEquals(session, id); val p = Promise[SessionState](); reads += p; p.future },
      () => connection,
      snapshot => { accepted += snapshot; () },
      _ => ()
    )
    model.configure(info)
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
  }

  test("archive and unarchive capture revisions, prevent duplicate saves and publish confirmed metadata") {
    val h = new Harness
    h.model.set(initial, true); h.model.set(initial, true)
    assertEquals(h.requests.size, 1)
    assertEquals(h.requests.head._1, SessionsArchive.Params(id, 3L, true))
    h.requests.head._2.success(archived); h.flush()
    assertEquals(h.accepted.toList, List(archived))
    h.model.set(archived, false)
    assertEquals(h.requests.last._1, SessionsArchive.Params(id, 4L, false))
    h.requests.last._2.success(initial.copy(meta = Some(SessionMetadata(revision = 5L)))); h.flush()
    assertEquals(h.accepted.size, 2)
    assert(h.model.attempts.now().isEmpty)
  }

  test("lost responses and disconnects require explicit reconciliation and never replay a mutation") {
    for disconnect <- List(false, true) do {
      val h = new Harness
      h.model.set(initial, true)
      if disconnect then { h.model.disable(); h.connection += 1; h.model.configure(info) }
      h.requests.head._2.failure(new RuntimeException("lost")); h.flush()
      assert(h.model.attempts.now()(id).needsRefresh)
      h.model.set(initial, true)
      assertEquals(h.requests.size, 1)
      h.model.refresh(id)
      h.reads.head.success(archived); h.flush()
      assertEquals(h.accepted.toList, List(archived))
      assertEquals(h.requests.size, 1)
      h.model.set(archived, false)
      assertEquals(h.requests.last._1.expectedRevision, 4L)
    }
  }

  test("viewer and unavailable capabilities cannot mutate; mismatched acknowledgements require reconciliation") {
    val h = new Harness
    h.model.configure(info.copy(identity = info.identity.copy(role = Role.Viewer)))
    h.model.set(initial, true)
    h.model.configure(info.copy(methods = Nil))
    h.model.set(initial, true)
    assert(h.requests.isEmpty)
    h.model.configure(info)
    h.model.set(initial, true)
    h.requests.head._2.success(initial); h.flush()
    assert(h.accepted.isEmpty)
    assert(h.model.attempts.now()(id).needsRefresh)
  }
}
