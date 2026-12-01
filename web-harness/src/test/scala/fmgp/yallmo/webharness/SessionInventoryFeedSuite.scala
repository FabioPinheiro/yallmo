package fmgp.yallmo.webharness

import fmgp.yallmo.model.AgentId
import fmgp.yallmo.orchestration.{EventSession, SessionId, SessionInfo}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import zio.Chunk

final class SessionInventoryFeedSuite extends FunSuite {
  private val id = SessionId.unsafe("one")
  private def session(revision: Long, count: Long = 1L) =
    EventSession(
      id,
      Chunk(AgentId("author")),
      count,
      None,
      revision,
      info = Some(SessionInfo(title = Some(s"v$revision")))
    )

  private class Source(val callback: EventsUpdate.Params => Unit) {
    val result = Promise[EventsSubscribe.Result]()
    var cancelled = false
    def baseline(sessions: Seq[EventSession] = List(session(2))): Unit = result.success(
      EventsSubscribe.Result(
        "inventory",
        "stream",
        "nonce",
        10L,
        Nil,
        sessions,
        Chunk.empty,
        SubscriptionScope.Sessions()
      )
    )
    def event(sequence: Long, change: EventChange, stream: String = "stream"): Unit =
      callback(EventsUpdate.Params("inventory", stream, "nonce", sequence, change))
  }
  private class Harness {
    private val callbacks = mutable.Queue.empty[Runnable]
    given ExecutionContext = new ExecutionContext {
      def execute(runnable: Runnable): Unit = callbacks.enqueue(runnable)
      def reportFailure(error: Throwable): Unit = throw error
    }
    val sources = mutable.ArrayBuffer.empty[Source]
    val errors = mutable.ArrayBuffer.empty[String]
    val snapshots = mutable.ArrayBuffer.empty[List[EventSession]]
    val feed = new SessionInventoryFeed(
      callback => {
        val source = new Source(callback)
        sources += source
        EventSubscription(source.result.future, () => source.cancelled = true)
      },
      value => { snapshots += value; () },
      reason => { errors += reason; () }
    )
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    def start(): Source = { feed.start(); sources.last }
  }

  test("early metadata updates are buffered; snapshot revisions dominate stale buffered changes") {
    val h = new Harness
    val source = h.start()
    source.event(11, EventChange.Confirmed("old", Nil, List(session(1, 0))))
    source.baseline()
    h.flush()
    assertEquals(h.snapshots.last, List(session(2)))
    source.event(12, EventChange.Confirmed("new", Nil, List(session(3, 5))))
    assertEquals(h.snapshots.last, List(session(3, 5)))
    assert(h.errors.isEmpty)
    h.feed.stop()
  }

  test("sequence gaps recover reads once, and retired callbacks cannot mutate the replacement") {
    val h = new Harness
    val source = h.start()
    source.baseline()
    h.flush()
    source.event(12, EventChange.Confirmed("gap", Nil, List(session(3))))
    assert(source.cancelled)
    assertEquals(h.sources.size, 2)
    val replacement = h.sources.last
    replacement.baseline(List(session(4)))
    h.flush()
    source.event(11, EventChange.Confirmed("retired", Nil, List(session(100))))
    assertEquals(h.snapshots.last, List(session(4)))
    replacement.event(15, EventChange.Confirmed("gap", Nil, List(session(5))))
    assert(replacement.cancelled)
    assertEquals(h.sources.size, 2)
    h.feed.stop()
  }

  test("pending and uncertain observations cannot be mistaken for confirmed inventory metadata") {
    for change <- List[EventChange](EventChange.Pending("op", Nil), EventChange.Uncertain("op")) do {
      val h = new Harness
      val source = h.start()
      source.baseline()
      h.flush()
      source.event(11, change)
      assert(source.cancelled)
      assert(h.errors.nonEmpty)
      assertEquals(h.snapshots.last, List(session(2)))
      h.feed.stop()
    }
  }

  test("stop cancels the subscription and ignores a late bootstrap response") {
    val h = new Harness
    val source = h.start()
    h.feed.stop()
    source.baseline()
    h.flush()
    assert(source.cancelled)
    assert(h.snapshots.isEmpty)
    assert(h.errors.isEmpty)
  }
}
