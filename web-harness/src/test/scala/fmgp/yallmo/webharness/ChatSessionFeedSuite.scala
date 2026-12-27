package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.orchestration.{EventOrigin, EventSession, SessionId, SessionInfo, SessionMetadata}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.time.Instant
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import zio.Chunk
import zio.json.*

final class ChatSessionFeedSuite extends FunSuite {
  private val id = SessionId.unsafe("chat")
  private val first = MessageSnapshot(
    MessageId.unsafe("sha256:" + "a" * 64),
    AgentId("human"),
    None,
    Instant.parse("2026-01-01T00:00:00Z"),
    "user",
    Some("hello"),
    Chunk.empty
  )
  private val last = first.copy(id = MessageId.unsafe("sha256:" + "b" * 64), parentId = Some(first.id))
  private def session(head: MessageSnapshot, revision: Long): EventSession =
    EventSession(id, Chunk.empty, if head.id == first.id then 1L else 2L, Some(head.id), revision)
  private class Feed(callback: EventsUpdate.Params => Unit) {
    val result = Promise[EventsSubscribe.Result]()
    var cancelled = false
    def baseline(): Unit = result.success(
      EventsSubscribe.Result(
        "sub",
        "stream",
        "nonce",
        10,
        Chunk(first),
        Chunk(session(first, 1)),
        Chunk.empty,
        SubscriptionScope.Session(id)
      )
    )
    def event(sequence: Long, change: EventChange, stream: String = "stream"): Unit =
      callback(EventsUpdate.Params("sub", stream, "nonce", sequence, change, Some(EventOrigin(id))))
  }
  private class Harness {
    private val callbacks = mutable.Queue.empty[Runnable]
    given ExecutionContext = new ExecutionContext {
      def execute(callback: Runnable): Unit = callbacks.enqueue(callback)
      def reportFailure(error: Throwable): Unit = throw error
    }
    val feeds = mutable.ArrayBuffer.empty[Feed]
    var state = ChatFeedState()
    val model = new ChatSessionFeed(
      id,
      (scope, callback) => {
        assertEquals(scope, SubscriptionScope.Session(id))
        val feed = new Feed(callback)
        feeds += feed
        EventSubscription(feed.result.future, () => feed.cancelled = true)
      },
      value => state = value
    )
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    def start(): Feed = { model.start(); feeds.last }
    def ids: List[MessageId] = state.snapshot.toList.flatMap(_.messages.map(_.id))
  }

  test("projected usage survives wire baseline, live ownership, duplicate replay and a new stream baseline") {
    val h = new Harness
    // Recovery requires a separate head-bound read; EventSession does not report ownership.
    val projected = MessageUsageFixtures.history.copy(id = id, toolRecovery = None)
    val headers = MessageUsageFixtures.headers
    val canonical = EventSession.from(MessageUsageFixtures.session, 1L).copy(id = id)
    def baseline(feed: Feed, messages: Seq[MessageSnapshot], stream: String, revision: Long): Unit = {
      val result = EventsSubscribe.Result(
        "sub",
        stream,
        "nonce",
        10L,
        messages,
        List(
          canonical.copy(messageCount = messages.size.toLong, head = messages.lastOption.map(_.id), revision = revision)
        ),
        Chunk.empty,
        SubscriptionScope.Session(id)
      )
      feed.result.success(result.toJson.fromJson[EventsSubscribe.Result].fold(fail(_), identity))
      h.flush()
    }
    def event(feed: Feed, sequence: Long, change: EventChange, stream: String = "stream"): Unit = {
      val decoded = change.toJson.fromJson[EventChange].fold(fail(_), identity)
      feed.event(sequence, decoded, stream)
    }
    val initial = h.start()
    baseline(initial, headers, "stream", 1L)
    assertEquals(h.state.snapshot, Some(projected))
    assertEquals(h.state.snapshot.get.messages.map(_.inference), MessageUsageFixtures.messages.map(_.inference))
    assertEquals(h.state.pending, Nil)

    // Reconnect through the existing lifecycle; reasoning and tool-call owners remain distinct from their siblings.
    val live = h.start()
    baseline(live, headers.take(1), "stream", 2L)
    val owner = headers(1)
    event(live, 11L, EventChange.Pending("turn", headers.drop(1)))
    assertEquals(h.state.pending, headers.drop(1))
    assertEquals(h.state.pending.head.inference, Some(MessageUsageFixtures.inference))
    event(live, 12L, EventChange.Confirmed("turn", headers, List(canonical.copy(revision = 3L))))
    assertEquals(h.state.snapshot, Some(projected))
    assertEquals(h.state.pending, Nil)
    event(live, 12L, EventChange.Pending("duplicate-sequence", List(owner)))
    event(live, 13L, EventChange.Confirmed("replay", headers, List(canonical.copy(revision = 3L))))
    assertEquals(h.state.snapshot, Some(projected))
    assertEquals(h.state.pending, Nil)

    val reconnect = h.start()
    assert(live.cancelled)
    baseline(reconnect, headers, "replacement-stream", 4L)
    event(live, 14L, EventChange.Pending("retired", List(owner)))
    event(
      reconnect,
      11L,
      EventChange.Confirmed("replay", headers, List(canonical.copy(revision = 4L))),
      "replacement-stream"
    )
    assertEquals(h.state.snapshot, Some(projected))
    assertEquals(h.ids.distinct.size, headers.size)
    assertEquals(h.state.pending, Nil)
    h.model.stop()
  }

  test("a small pending baseline preserves both omitted-content headers without promoting either") {
    val h = new Harness
    val feed = h.start()
    val a = first.copy(content = None)
    val b = last.copy(content = None)
    feed.result.success(
      EventsSubscribe.Result(
        "sub",
        "stream",
        "nonce",
        10L,
        Nil,
        List(EventSession(id, Nil, 0L, None, 1L)),
        Chunk(EventPending("operation", List(a, b), Some(EventOrigin(id)))),
        SubscriptionScope.Session(id)
      )
    )
    h.flush()
    assertEquals(h.state.pending.map(_.id).toSet, Set(a.id, b.id))
    assert(h.state.pending.forall(_.content.isEmpty))
    assert(h.state.snapshot.get.messages.isEmpty)
    assert(h.state.baseline)
  }

  test("canonical info-only events refresh metadata while preserving the transcript") {
    val h = new Harness
    val f = h.start()
    f.baseline()
    h.flush()
    val meta = Some(SessionMetadata(updatedAt = Some(first.timestamp), revision = 1L))
    val info = Some(SessionInfo(title = Some("Updated"), goals = Some("Learn")))
    val updated = session(first, 2L).copy(meta = meta, info = info)
    f.event(11, EventChange.Confirmed("info", Chunk.empty, Chunk(updated)))
    assertEquals(h.ids, List(first.id))
    assertEquals(h.state.snapshot.flatMap(_.meta), meta)
    assertEquals(h.state.snapshot.flatMap(_.info), info)
    assertEquals(h.state.pending, Nil)
  }

  test("early pending replay and canonical confirmation dedupe by real ID, duplicate sequence ignored") {
    val h = new Harness
    val f = h.start()
    f.event(11, EventChange.Pending("op", Chunk(last)))
    f.baseline()
    h.flush()
    assertEquals(h.state.pending.map(_.id), List(last.id))
    f.event(12, EventChange.Confirmed("op", Chunk(first, last), Chunk(session(last, 2))))
    assertEquals(h.ids, List(first.id, last.id))
    assertEquals(h.state.pending, Nil)
    f.event(12, EventChange.Uncertain("duplicate"))
    assertEquals(h.feeds.size, 1)
  }

  test("object persistence keeps pending publication visible until canonical CAS, and rebase prunes conflicts") {
    val h = new Harness
    val f = h.start()
    f.baseline()
    h.flush()
    f.event(11, EventChange.Pending("tool", Chunk(last)))
    f.event(12, EventChange.Confirmed("tool", Chunk(last), Chunk.empty))
    assertEquals(h.state.pending.map(_.id), List(last.id))
    assertEquals(h.ids, List(first.id))
    f.event(13, EventChange.Confirmed("cas", Chunk(first, last), Chunk(session(last, 2))))
    assertEquals(h.state.pending, Nil)
    assertEquals(h.ids, List(first.id, last.id))
    val branch = last.copy(id = MessageId.unsafe("sha256:" + "c" * 64))
    f.event(14, EventChange.Pending("conflict", Chunk(branch)))
    f.event(15, EventChange.Confirmed("conflict", Chunk(branch), Chunk.empty))
    assertEquals(h.state.pending.map(_.id), List(branch.id))
    f.event(16, EventChange.Confirmed("rebase", Chunk(first, last), Chunk(session(last, 3))))
    assertEquals(h.state.pending, Nil)
    assertEquals(h.ids, List(first.id, last.id))
  }

  for mode <- List("uncertain", "gap", "identity", "ancestry", "overflow") do
    test(s"$mode removes provisional ghosts and permits only one bounded read-only recovery") {
      val h = new Harness
      val f = h.start()
      f.baseline()
      h.flush()
      f.event(11, EventChange.Pending("ghost", Chunk(last)))
      mode match {
        case "gap"      => f.event(13, EventChange.Pending("x", Chunk(last)))
        case "identity" => f.event(12, EventChange.Pending("x", Chunk(last)), "wrong")
        case "ancestry" =>
          val missing = last.copy(parentId = Some(MessageId.unsafe("sha256:" + "c" * 64)))
          f.event(12, EventChange.Confirmed("x", Chunk(missing), Chunk(session(missing, 2))))
        case "overflow" =>
          f.event(12, EventChange.Pending("large", Chunk(last.copy(content = Some("x" * (2 * 1024 * 1024 + 1))))))
        case _ => f.event(12, EventChange.Uncertain("x"))
      }
      assert(f.cancelled)
      assertEquals(h.state.pending, Nil)
      assertEquals(h.ids, List(first.id))
      assertEquals(h.feeds.size, 2)
      val recovery = h.feeds.last
      recovery.baseline()
      h.flush()
      recovery.event(11, EventChange.Uncertain("again"))
      assertEquals(h.feeds.size, 2)
      assert(h.state.error.nonEmpty)
    }

  test("cancel before baseline retires queued callbacks and preserves new scope") {
    val h = new Harness
    val old = h.start()
    h.model.stop()
    val next = h.start()
    old.baseline()
    old.event(11, EventChange.Pending("old", Chunk(last)))
    next.baseline()
    h.flush()
    assert(old.cancelled)
    assertEquals(h.ids, List(first.id))
    assertEquals(h.state.pending, Nil)
  }

  test("bootstrap overflow cancels before acknowledgement without admitting late baseline") {
    val h = new Harness
    val f = h.start()
    (1 to 129).foreach(index => f.event(index.toLong, EventChange.Pending("op", Chunk(last))))
    assert(f.cancelled)
    assertEquals(h.feeds.size, 2)
    f.baseline()
    h.flush()
    assertEquals(h.ids, Nil)
  }
}
