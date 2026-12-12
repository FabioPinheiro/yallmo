package fmgp.yallmo.webharness

import com.raquo.airstream.ownership.ManualOwner
import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.orchestration.{
  AgentResult,
  EventOrigin,
  EventSession,
  SessionId,
  SessionInfo,
  SessionMetadata,
  SessionSummary
}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.time.Instant
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import zio.Chunk
import zio.json.*
import zio.json.ast.Json

final class ChatModelSuite extends FunSuite {
  private val assistant = AgentId("assistant")
  private val first = message('a', None, "user")
  private val tool = message('b', Some(first.id), "tool_call")
  private val output = message('c', Some(tool.id), "tool_output")
  private val reply = message('d', Some(output.id), "assistant")
  private def message(char: Char, parent: Option[MessageId], role: String): MessageSnapshot = MessageSnapshot(
    MessageId.unsafe("sha256:" + char.toString * 64),
    assistant,
    parent,
    Instant.parse("2026-01-01T00:00:00Z").plusSeconds(char.toLong),
    role,
    Some("same text"),
    Chunk.empty
  )

  private class Harness(recoverable: Boolean = false, defaultAgentId: Option[AgentId] = None) {
    private val callbacks = mutable.Queue.empty[Runnable]
    given executionContext: ExecutionContext = new ExecutionContext {
      def execute(runnable: Runnable): Unit = callbacks.enqueue(runnable)
      def reportFailure(error: Throwable): Unit = throw error
    }
    val socket = new OrchestratorWSClientSuite.Harness()
    val recoveryTimers = mutable.ArrayBuffer.empty[() => Unit]
    val cancelledRecoveryTimers = mutable.Set.empty[Int]
    val notices = mutable.ListBuffer.empty[UiNotice]
    val model = new ChatModel(
      socket.client,
      notify = notice => { notices += notice; () },
      schedule = (_, callback) => {
        val index = recoveryTimers.size
        recoveryTimers += callback
        () => { cancelledRecoveryTimers += index; () }
      }
    )
    private val owner = new ManualOwner
    val replies = mutable.ListBuffer.empty[CompletedChatReply]
    model.completedReplies.events.foreach(reply => { replies += reply; () })(using owner)
    def flush(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    def reconcilePublication(): Unit = { recoveryTimers.last.apply(); flush() }
    val methods = List(TurnSubmit.method) ++ Option.when(recoverable)(TurnRecover.method)
    val initialization = socket.initialize(methods = methods, configured = Some(Chunk(assistant)))
    flush()
    val info = initialization.value.get.get.copy(defaultAgentId = defaultAgentId)
    model.enter()
    model.configure(info)
    flush()
    def request(method: String, index: Int = -1): JsonRpc.Request[Json.Obj] = {
      val requests = socket.sent.filter(_.method == method)
      if index < 0 then requests.last else requests(index)
    }
    def params[A: JsonDecoder](request: JsonRpc.Request[Json.Obj]): A =
      request.params.toJson.fromJson[A].fold(fail(_), identity)
    def inventoryRequest: JsonRpc.Request[Json.Obj] = socket.sent
      .filter(_.method == EventsSubscribe.method)
      .find(request => params[EventsSubscribe.Params](request).scope == SubscriptionScope.Sessions())
      .get
    def replyInventory(
        request: JsonRpc.Request[Json.Obj],
        summaries: Seq[SessionSummary],
        revision: Long = 1L
    ): Unit = {
      val p = params[EventsSubscribe.Params](request)
      socket.reply(
        request,
        EventsSubscribe.Result(
          "inventory",
          "stream",
          p.nonce,
          0L,
          Nil,
          summaries.map(s =>
            EventSession(s.id, s.agentIds, s.messageCount, None, revision, meta = s.meta, info = s.info)
          ),
          Chunk.empty,
          p.scope
        )
      )
      flush()
    }
    def subscribeCount: Int = socket.sent.count(_.method == EventsSubscribe.method)
    def target: SessionId = params[EventsSubscribe.Params](request(EventsSubscribe.method)).scope match {
      case SubscriptionScope.Session(id) => id
      case _                             => fail("Chat must subscribe to one session")
    }
    private var sequence = 0L
    def baseline(messages: List[MessageSnapshot] = Nil, revision: Long = 1L): Unit = {
      flush()
      val request = this.request(EventsSubscribe.method)
      val p = params[EventsSubscribe.Params](request)
      sequence = 0
      socket.reply(
        request,
        EventsSubscribe.Result(
          "sub" + subscribeCount,
          "stream",
          p.nonce,
          0,
          Chunk.fromIterable(messages),
          if messages.isEmpty then Chunk.empty
          else Chunk(EventSession(target, Chunk(assistant), messages.size.toLong, Some(messages.last.id), revision)),
          Chunk.empty,
          p.scope
        )
      )
      flush()
    }
    def event(change: EventChange, origin: Boolean = true): Unit = {
      sequence += 1
      val p = params[EventsSubscribe.Params](request(EventsSubscribe.method))
      socket.sockets.last.events.message(
        JsonRpc
          .Notification(
            EventsUpdate.method,
            EventsUpdate.Params(
              "sub" + subscribeCount,
              "stream",
              p.nonce,
              sequence,
              change,
              Option.when(origin)(EventOrigin(target, Some("turn")))
            )
          )
          .toJson
      )
      flush()
    }
    def confirm(messages: List[MessageSnapshot], revision: Long): Unit = event(
      EventChange.Confirmed(
        "op",
        Chunk.fromIterable(messages),
        Chunk(EventSession(target, Chunk(assistant), messages.size.toLong, messages.lastOption.map(_.id), revision))
      )
    )
    def send(): JsonRpc.Request[Json.Obj] = {
      model.selectAgent("assistant")
      model.draft("captured prompt")
      model.send()
      flush()
      request(TurnSubmit.method)
    }
    def finish(turn: JsonRpc.Request[Json.Obj], messages: List[MessageSnapshot]): Unit = {
      val id = params[TurnSubmit.Params](turn).target match {
        case TurnSubmit.Target.New(Some(id)) => id
        case TurnSubmit.Target.Existing(id)  => id
        case _                               => fail("target ID must be known before Send")
      }
      socket.reply(
        turn,
        TurnOutcome.Succeeded(
          SessionState.from(SessionSnapshot(id, Chunk(assistant), Chunk.fromIterable(messages))),
          AgentResult(assistant, "done")
        ): TurnOutcome
      )
      flush()
    }
    def ids: List[MessageId] = model.state.now().current.snapshot.toList.flatMap(_.messages.map(_.id))
    def close(): Unit = { owner.killSubscriptions(); model.leave(); socket.client.close(); flush() }
  }

  test("configured default selects a recipient on connection and when opening another conversation, without sending") {
    val h = new Harness(defaultAgentId = Some(assistant))
    assertEquals(h.model.state.now().current.agent, Some(assistant))
    h.model.resume("saved")
    assertEquals(h.model.state.now().current.agent, Some(assistant))
    h.model.newConversation("")
    assertEquals(h.model.state.now().current.agent, Some(assistant))
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 0)
    h.close()
  }

  test("reconnection retains manual recipient choices and deliberate deselection") {
    val h = new Harness(defaultAgentId = Some(assistant))
    val other = AgentId("other")
    val info = h.info.copy(configuredAgentIds = Some(Chunk(assistant, other)))
    h.model.configure(info)
    h.model.selectAgent("other")
    h.model.disable()
    h.model.configure(info)
    assertEquals(h.model.state.now().current.agent, Some(other))
    h.model.selectAgent("")
    h.model.disable()
    h.model.configure(info)
    assertEquals(h.model.state.now().current.agent, None)
    h.close()
  }

  test("missing or unadvertised defaults leave recipient selection manual") {
    for default <- List(None, Some(AgentId("unknown"))) do {
      val h = new Harness(defaultAgentId = default)
      assertEquals(h.model.state.now().current.agent, None)
      h.model.resume("saved")
      assertEquals(h.model.state.now().current.agent, None)
      h.close()
    }
  }

  test("streaming transcribers cannot be selected as the default recipient") {
    val h = new Harness
    val model = new ChatModel(h.socket.client)(using h.executionContext)
    model.configure(
      h.info.copy(
        defaultAgentId = Some(assistant),
        streamingTranscribers =
          Chunk(StreamingTranscriberSettings(assistant, fmgp.yallmo.model.llm.AudioLanguage.English, false))
      )
    )
    assertEquals(model.state.now().current.agent, None)
    model.leave()
    h.close()
  }

  test("conversation state retains message-owned usage from wire baselines and live pending through reload") {
    val h = new Harness
    val fixture = MessageUsageFixtures
    val expected = fixture.history.copy(agentIds = List(assistant))
    h.model.resume(fixture.session.id.value)
    h.baseline(fixture.headers.take(1))
    h.event(EventChange.Pending("native", fixture.headers.drop(1)))
    assertEquals(h.model.state.now().current.serverPending, fixture.headers.drop(1))
    assertEquals(h.model.state.now().current.serverPending.head.inference, Some(fixture.inference))
    h.confirm(fixture.headers, 2L)
    assertEquals(h.model.state.now().current.snapshot, Some(expected))
    assertEquals(h.model.state.now().current.serverPending, Nil)
    h.confirm(fixture.headers, 2L)
    assertEquals(h.ids, fixture.messages.map(_.id))
    h.model.reload()
    h.baseline(fixture.headers, 2L)
    assertEquals(h.model.state.now().current.snapshot, Some(expected))
    assertEquals(h.model.state.now().current.snapshot.get.messages.map(_.inference), fixture.messages.map(_.inference))
    assertEquals(h.model.state.now().current.serverPending, Nil)
    assertEquals(h.socket.sent.count(_.method == MessagesRead.method), 0)
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 0)
    assert(h.replies.isEmpty)
    h.close()
  }

  test("graph session replies reuse Existing submissions and a session feed without another inventory feed") {
    val h = new Harness
    h.model.leave()
    h.flush()
    val inventoryBefore = h.socket.sent.count(r =>
      r.method == EventsSubscribe.method &&
        h.params[EventsSubscribe.Params](r).scope == SubscriptionScope.Sessions()
    )
    h.model.resume("main")
    h.model.enter(refreshSessions = false)
    h.baseline(List(first))
    val turn = h.send()
    val params = h.params[TurnSubmit.Params](turn)
    assertEquals(params.target, TurnSubmit.Target.Existing(SessionId.unsafe("main")))
    assertEquals(params.expectedHead, Some(first.id))
    assertEquals(
      h.socket.sent.count(r =>
        r.method == EventsSubscribe.method &&
          h.params[EventsSubscribe.Params](r).scope == SubscriptionScope.Sessions()
      ),
      inventoryBefore
    )
    assertEquals(h.socket.sent.count(_.method == BranchesSubmit.method), 0)
    h.model.resume("elsewhere")
    assertEquals(h.model.state.now().pending.map(_.conversation), Some("main"))
    assertEquals(h.params[TurnSubmit.Params](turn), params)
    h.close()
  }

  test("completed replies come only from successful local turns, not history, pending messages or the last record") {
    val h = new Harness
    h.model.resume(h.target.value)
    h.baseline(List(first, tool, output, reply))
    assert(h.replies.isEmpty)
    val turn = h.send()
    val reasoning = message('e', Some(reply.id), "reasoning")
    h.event(EventChange.Pending("thinking", Chunk(reasoning)))
    h.confirm(List(first, tool, output, reply, reasoning), 2)
    assert(h.replies.isEmpty)
    h.finish(turn, List(first, tool, output, reply, reasoning))
    assertEquals(h.replies.toList, List(CompletedChatReply(h.target.value, "done")))
    h.model.reload()
    h.baseline(List(first, tool, output, reply, reasoning), 2)
    assertEquals(h.replies.size, 1)
    h.close()
  }

  test("failed and unknown turn outcomes never emit an automatic reply") {
    for knownRejection <- List(true, false) do {
      val h = new Harness
      h.baseline()
      val turn = h.send()
      val error = if knownRejection then JsonRpc.Error(-32602, "rejected") else JsonRpc.Error.InternalError
      h.socket.sockets.last.events.message(JsonRpc.Failure(turn.id, error).toJson)
      h.flush()
      assert(h.replies.isEmpty)
      h.close()
    }
  }

  test("unnamed subscription is read-only and ready before New(Some(id)); Send fabricates no message") {
    val h = new Harness
    h.model.selectAgent("assistant")
    h.model.draft("captured prompt")
    h.model.send()
    h.flush()
    assert(!h.socket.sent.exists(_.method == TurnSubmit.method))
    val intended = h.target
    assertEquals(h.model.state.now().sessions, Nil)
    h.baseline()
    val turn = h.send()
    assertEquals(h.params[TurnSubmit.Params](turn).target, TurnSubmit.Target.New(Some(intended)))
    assertEquals(h.model.state.now().active, intended.value)
    assertEquals(h.model.state.now().pending.map(_.conversation), Some(intended.value))
    assertEquals(h.ids, Nil)
    assertEquals(h.model.state.now().current.serverPending, Nil)
    assertEquals(h.model.state.now().current.draft, "")
    assert(h.model.state.now().pending.nonEmpty)
    h.close()
  }

  test("real prompt, tool call, tool output and reply are visible while terminal execution is blocked; IDs dedupe") {
    val h = new Harness
    h.baseline()
    val turn = h.send()
    h.model.draft("next draft")
    h.event(EventChange.Pending("prompt", Chunk(first)))
    assertEquals(h.ids, Nil)
    assertEquals(h.model.state.now().current.serverPending.map(_.id), List(first.id))
    assert(h.model.state.now().pending.nonEmpty)
    val stages = List(first, tool, output, reply)
    stages.indices.foreach { index =>
      h.confirm(stages.take(index + 1), index.toLong + 1)
      assertEquals(h.ids, stages.take(index + 1).map(_.id))
      assert(h.model.state.now().pending.nonEmpty)
    }
    assertEquals(h.model.state.now().current.serverPending, Nil)
    h.finish(turn, List(first)) // Deliberately older than the push-owned transcript.
    assertEquals(h.ids, stages.map(_.id))
    assertEquals(h.model.state.now().current.draft, "next draft")
    assert(h.model.state.now().pending.isEmpty)
    h.confirm(stages, 4)
    assertEquals(h.ids, stages.map(_.id))
    val next = h.send()
    assertEquals(h.params[TurnSubmit.Params](next).expectedHead, Some(reply.id))
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 2)
    assert(!h.socket.sent.exists(r => r.method == SessionsGet.method || r.method == MessagesList.method))
    h.close()
  }

  test("successful live completion does not refetch inventory or lose streamed summaries to a late list response") {
    val h = new Harness
    val inventory = h.inventoryRequest
    h.baseline()
    val turn = h.send()
    h.confirm(List(first, tool, output, reply), 2)
    val reads = h.socket.sent.count(_.method == SessionsList.method)
    h.finish(turn, List(first)) // The event-owned summary is newer than the terminal snapshot.
    assertEquals(h.socket.sent.count(_.method == SessionsList.method), reads)
    assertEquals(h.model.state.now().sessions.find(_.id == h.target).get.messageCount, 4L)
    val other = SessionSummary(SessionId.unsafe("other"), 7L, Chunk(assistant))
    h.replyInventory(inventory, List(SessionSummary(h.target, 0L, Chunk(assistant)), other))
    h.flush()
    assertEquals(h.model.state.now().sessions.find(_.id == h.target).get.messageCount, 4L)
    assert(h.model.state.now().sessions.contains(other))
    h.close()
  }

  test("a reply before streamed history reconciles the summary without a sessions.list request") {
    val h = new Harness
    h.baseline()
    val turn = h.send()
    val reads = h.socket.sent.count(_.method == SessionsList.method)
    val subscriptions = h.subscribeCount
    h.finish(turn, List(first, reply))
    assertEquals(h.socket.sent.count(_.method == SessionsList.method), reads)
    assertEquals(h.subscribeCount, subscriptions)
    assertEquals(h.model.state.now().sessions, Nil) // Terminal replies do not fabricate event-owned state.
    h.confirm(List(first, tool, output, reply), 2)
    assert(!h.model.state.now().current.reloadRequired)
    h.reconcilePublication() // A cancelled timeout cannot trigger a late baseline.
    assertEquals(h.subscribeCount, subscriptions)
    assertEquals(h.model.state.now().sessions.find(_.id == h.target).get.messageCount, 4L)
    assertEquals(h.socket.sent.count(_.method == SessionsList.method), reads)
    h.close()
  }

  test("successful background completion relies on the independent inventory feed without refetching") {
    val h = new Harness
    h.model.resume("origin")
    h.baseline(List(first))
    val turn = h.send()
    h.model.resume("other")
    h.baseline(List(first))
    val reads = h.socket.sent.count(_.method == SessionsList.method)
    h.finish(turn, List(first, tool))
    assertEquals(h.socket.sent.count(_.method == SessionsList.method), reads)
    assertEquals(h.model.state.now().active, "other")
    h.close()
  }

  test(
    "terminal before first observation creates no transcript and waits for canonical membership before the next Send"
  ) {
    val h = new Harness
    h.baseline()
    val turn = h.send()
    h.model.draft("next draft")
    h.finish(turn, List(first))
    assertEquals(h.ids, Nil)
    assert(h.model.state.now().pending.isEmpty)
    assert(!h.model.state.now().canSend)
    h.confirm(List(first), 1)
    assert(h.model.state.now().canSend)
    assertEquals(h.ids, List(first.id))
    h.close()
  }

  test("named New collision preserves unsent intent and draft until explicit resume") {
    val h = new Harness
    h.model.newConversation("taken")
    h.model.selectAgent("assistant")
    h.model.draft("retain New draft")
    h.baseline(List(first))
    assert(h.model.state.now().current.creating)
    assert(h.model.state.now().current.nameCollision)
    assertEquals(h.model.state.now().current.draft, "retain New draft")
    assertEquals(h.ids, Nil)
    h.model.send()
    h.flush()
    assert(!h.socket.sent.exists(_.method == TurnSubmit.method))
    assert(h.model.state.now().current.notice.contains("Explicitly resume"))
    h.model.resume("taken")
    h.baseline(List(first))
    assert(!h.model.state.now().current.creating)
    assertEquals(h.model.state.now().conversations("").draft, "retain New draft")
    val turn = h.send()
    assertEquals(h.params[TurnSubmit.Params](turn).target, TurnSubmit.Target.Existing(SessionId.unsafe("taken")))
    h.close()
  }

  test("populated history gates a terminal head until one post-terminal baseline reconciles a competing rebase") {
    val h = new Harness
    h.model.resume("saved")
    h.baseline(List(first))
    val turn = h.send()
    h.model.draft("next draft")
    val subscriptions = h.subscribeCount
    h.finish(turn, List(first, tool))
    assertEquals(h.ids, List(first.id))
    assertEquals(h.model.state.now().current.terminalHead, Some(tool.id))
    assert(!h.model.state.now().canSend)
    assertEquals(h.subscribeCount, subscriptions)
    h.reconcilePublication()
    assertEquals(h.subscribeCount, subscriptions + 1)
    h.model.send()
    h.flush()
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    // A competing canonical rebase need not retain the terminal head. Its fresh baseline is authoritative.
    h.baseline(List(first), revision = 3)
    assertEquals(h.model.state.now().current.terminalHead, None)
    assert(h.model.state.now().canSend)
    assertEquals(h.ids, List(first.id))
    val next = h.send()
    assertEquals(h.params[TurnSubmit.Params](next).expectedHead, Some(first.id))
    h.close()
  }

  for recoveryFails <- List(false, true) do
    test(
      s"unchanged-head publication failure reconciles provisional cards once after success: recoveryFails=$recoveryFails"
    ) {
      val h = new Harness
      h.model.resume("saved")
      h.baseline(List(first))
      val turn = h.send()
      h.model.draft("next draft")
      h.event(EventChange.Pending("tool", Chunk(tool)))
      h.event(EventChange.Confirmed("tool", Chunk(tool), Chunk.empty))
      h.confirm(List(first), revision = 2) // Failed publication recovered the unchanged canonical head.
      assertEquals(h.model.state.now().current.serverPending.map(_.id), List(tool.id))
      val subscriptions = h.subscribeCount
      h.finish(turn, List(first))
      assertEquals(h.subscribeCount, subscriptions)
      h.reconcilePublication()
      assertEquals(h.model.state.now().current.terminalHead, None)
      assertEquals(h.model.state.now().current.serverPending, Nil)
      assertEquals(h.ids, List(first.id))
      assert(!h.model.state.now().canSend)
      assertEquals(h.subscribeCount, subscriptions + 1)
      if recoveryFails then {
        val request = h.request(EventsSubscribe.method)
        h.socket.sockets.last.events.message(JsonRpc.Failure(request.id, JsonRpc.Error.InternalError).toJson)
        h.flush()
        assert(!h.model.state.now().canSend)
      } else {
        h.baseline(List(first), revision = 3)
        assert(h.model.state.now().canSend)
      }
      assertEquals(h.model.state.now().current.serverPending, Nil)
      assertEquals(h.model.state.now().current.draft, "next draft")
      assertEquals(h.ids, List(first.id))
      assertEquals(h.subscribeCount, subscriptions + 1)
      assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
      h.close()
    }

  test(
    "terminal after switching conversations cannot reconcile against a pre-terminal baseline or gate unrelated drafts"
  ) {
    val h = new Harness
    h.model.resume("origin")
    h.baseline(List(first))
    val turn = h.send()
    h.model.draft("captured next draft")
    h.model.resume("other")
    h.baseline(List(first))
    h.model.selectAgent("assistant")
    h.model.draft("other draft")
    val subscriptions = h.subscribeCount
    h.finish(turn, List(first, tool))
    assertEquals(h.subscribeCount, subscriptions)
    assert(h.model.state.now().canSend)
    assertEquals(h.model.state.now().current.draft, "other draft")
    assertEquals(h.model.state.now().conversations("origin").terminalHead, Some(tool.id))
    h.model.resume("origin")
    assert(!h.model.state.now().canSend)
    h.baseline(List(first, tool, output), revision = 3)
    assert(h.model.state.now().canSend)
    assertEquals(h.model.state.now().current.draft, "captured next draft")
    assertEquals(h.ids, List(first.id, tool.id, output.id))
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    h.close()
  }

  test("independent inventory updates a background conversation without changing the selected transcript or polling") {
    val h = new Harness
    h.replyInventory(h.inventoryRequest, Nil)
    h.baseline()
    val turn = h.send()
    val origin = h.target
    h.model.resume("other")
    h.baseline(List(first))
    val inventory = h.params[EventsSubscribe.Params](h.inventoryRequest)
    h.socket.sockets.last.events.message(
      JsonRpc
        .Notification(
          EventsUpdate.method,
          EventsUpdate.Params(
            "inventory",
            "stream",
            inventory.nonce,
            1L,
            EventChange
              .Confirmed("background", Nil, List(EventSession(origin, List(assistant), 4L, Some(reply.id), 5L)))
          )
        )
        .toJson
    )
    h.flush()
    h.finish(turn, List(first, tool, output, reply))
    assertEquals(h.model.state.now().sessions.find(_.id == origin).get.messageCount, 4L)
    assertEquals(h.model.state.now().active, "other")
    assertEquals(h.ids, List(first.id))
    assert(!h.socket.sent.exists(_.method == SessionsList.method))
    h.close()
  }

  test("named draft subscribes to the requested ID without creating persisted inventory") {
    val h = new Harness
    h.model.newConversation("named")
    h.flush()
    assertEquals(h.target, SessionId.unsafe("named"))
    h.baseline()
    val turn = h.send()
    assertEquals(h.params[TurnSubmit.Params](turn).target, TurnSubmit.Target.New(Some(SessionId.unsafe("named"))))
    assertEquals(h.model.state.now().sessions, Nil)
    h.close()
  }

  test(
    "other-client canonical changes merge inventory without transcript reads; branches and stale revisions excluded"
  ) {
    val h = new Harness
    h.model.resume(h.target.value)
    h.baseline(List(first))
    h.model.updateSummaries(List(SessionSummary(SessionId.unsafe("other"), 7L, Chunk.empty)))
    h.event(EventChange.Pending("branch", Chunk(tool)), origin = false)
    assertEquals(h.model.state.now().current.serverPending, Nil)
    h.event(EventChange.Confirmed("branch", Chunk(tool), Chunk.empty))
    assertEquals(h.ids, List(first.id))
    h.confirm(List(first, tool), 2)
    assertEquals(h.ids, List(first.id, tool.id))
    h.confirm(List(first), 3) // A -> B -> A is a new canonical revision.
    assertEquals(h.ids, List(first.id))
    h.confirm(List(first, tool), 2)
    assertEquals(h.ids, List(first.id))
    assert(h.model.state.now().sessions.exists(_.id.value == "other"))
    assert(!h.socket.sent.exists(_.method == SessionsGet.method))
    h.close()
  }

  test("terminal after route switch updates only captured draft and does not bypass paused Graph inventory") {
    val h = new Harness
    h.model.resume(h.target.value)
    h.baseline(List(first))
    val origin = h.target.value
    val turn = h.send()
    h.model.draft("next original")
    h.model.resume("other")
    h.flush()
    h.baseline(List(first))
    h.model.draft("unrelated draft")
    h.model.leave()
    h.flush()
    val reads = h.socket.sent.size
    h.finish(turn, List(first))
    assertEquals(h.model.state.now().active, "other")
    assertEquals(h.model.state.now().current.draft, "unrelated draft")
    assertEquals(h.model.state.now().conversations(origin).draft, "next original")
    assertEquals(h.socket.sent.size, reads)
    assert(!h.model.state.now().current.feedReady)
    h.model.enter()
    h.flush()
    assert(h.model.state.now().current.loading)
    h.baseline(List(first))
    assertEquals(h.model.state.now().current.draft, "unrelated draft")
    assert(h.model.state.now().current.resetContinuation)
    h.close()
  }

  ExecutionIssue.values.foreach { issue =>
    test(s"accepted ${issue.code} is visible in chat without replaying the prompt") {
      val h = new Harness
      h.model.resume(h.target.value)
      h.baseline(List(first))
      val turn = h.send()
      val session = SessionState.from(SessionSnapshot(h.target, Chunk(assistant), Chunk(first)))
      h.socket.reply(
        turn,
        TurnOutcome.Failed(
          PromptAcceptance.Accepted,
          Some(session),
          ApplicationError(issue.code, issue.guidance)
        ): TurnOutcome
      )
      h.flush()
      val state = h.model.state.now()
      assert(h.notices.exists(n => n.level == "error" && n.message.contains(issue.guidance)))
      assert(state.current.notice.contains(issue.guidance))
      assert(state.current.reviewRequired && !state.canSend)
      assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
      h.close()
    }
  }

  test("failure retains confirmed history and next draft, removes pending observations, and requires explicit review") {
    val h = new Harness
    h.model.resume(h.target.value)
    h.baseline(List(first))
    val turn = h.send()
    h.model.draft("keep next draft")
    h.event(EventChange.Pending("ghost", Chunk(tool)))
    h.socket.reply(
      turn,
      TurnOutcome.Failed(PromptAcceptance.Unknown, None, ApplicationError("conflict", "rebase")): TurnOutcome
    )
    h.flush()
    assertEquals(h.ids, List(first.id))
    assertEquals(h.model.state.now().current.serverPending, Nil)
    assertEquals(h.model.state.now().current.draft, "keep next draft")
    assert(h.model.state.now().current.reviewRequired)
    assert(!h.model.state.now().canSend)
    h.model.reload()
    h.flush()
    h.baseline(List(first))
    assert(!h.model.state.now().current.reviewRequired)
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    h.close()
  }

  test("disconnect restores captured draft, explicit reconnect keeps review gate until reload, no replay") {
    val h = new Harness
    h.model.resume(h.target.value)
    h.baseline(List(first))
    h.send()
    h.model.disable()
    h.socket.client.close()
    h.flush()
    assertEquals(h.model.state.now().current.draft, "captured prompt")
    assert(h.model.state.now().current.reviewRequired)
    val init = h.socket.initialize(methods = List(TurnSubmit.method), configured = Some(Chunk(assistant)))
    h.flush()
    h.model.configure(init.value.get.get)
    h.flush()
    h.baseline(List(first))
    assert(h.model.state.now().current.reviewRequired)
    h.model.reload()
    h.flush()
    h.baseline(List(first))
    assert(!h.model.state.now().current.reviewRequired)
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    h.close()
  }

  for existing <- List(false, true) do
    test(
      s"disconnect recovers the original running turn and canonical completion without authoring replay (existing=$existing)"
    ) {
      val h = new Harness(recoverable = true)
      if existing then { h.model.resume(h.target.value); h.baseline(List(first)) }
      else h.baseline()
      val turn = h.send()
      val token = h.params[TurnSubmit.Params](turn).recoveryId.get
      assert(TurnRecover.validId(token))
      h.model.draft("next draft")
      h.model.disable()
      h.socket.client.close()
      h.flush()
      assert(h.model.state.now().pending.exists(_.recovering))
      assertEquals(h.model.state.now().current.draft, "next draft")
      val init = h.socket.initialize(methods = h.methods, configured = Some(Chunk(assistant)))
      h.flush()
      h.model.configure(init.value.get.get)
      h.flush()
      h.baseline(List(first))
      val lookup = h.request(TurnRecover.method)
      assertEquals(h.params[TurnRecover.Params](lookup).recoveryId, token)
      h.socket.reply(lookup, TurnRecover.Result.Running(): TurnRecover.Result)
      h.flush()
      assert(h.model.state.now().pending.nonEmpty)
      assert(!h.model.state.now().canSend)
      if existing then { h.model.resume(h.model.state.now().active); h.baseline(List(first)) }
      h.recoveryTimers.last()
      h.flush()
      h.socket.reply(h.request(TurnRecover.method), TurnRecover.Result.Succeeded(): TurnRecover.Result)
      h.flush()
      assert(h.model.state.now().pending.isEmpty)
      assertEquals(h.model.state.now().current.notice, "")
      assertEquals(
        h.notices.toList,
        List(
          UiNotice(
            "Connection recovered. The original turn completed; refreshing saved history. No prompt was resent."
          )
        )
      )
      assert(!h.model.state.now().canSend) // Completion alone is not a canonical history baseline.
      h.baseline(List(first, tool, output, reply), 2)
      assert(h.model.state.now().canSend)
      assert(!h.model.state.now().current.creating)
      assertEquals(h.model.state.now().current.resetContinuation, existing)
      assertEquals(h.model.state.now().current.draft, "next draft")
      assertEquals(h.ids, List(first.id, tool.id, output.id, reply.id))
      assertEquals(h.model.state.now().current.notice, "")
      assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
      assert(h.replies.isEmpty) // Recovered history must not replay auto-read speech.
      h.close()
    }

  for status <- List(TurnRecover.Result.Unknown(), TurnRecover.Result.Failed()) do
    test(s"unavailable or failed recovered status retains draft and requires explicit review: $status") {
      val h = new Harness(recoverable = true)
      h.baseline()
      h.send()
      h.model.disable()
      h.socket.client.close()
      h.flush()
      val init = h.socket.initialize(methods = h.methods, configured = Some(Chunk(assistant)))
      h.flush()
      h.model.configure(init.value.get.get)
      h.flush()
      h.socket.reply(h.request(TurnRecover.method), status: TurnRecover.Result)
      h.flush()
      h.baseline(List(first))
      assertEquals(h.model.state.now().current.draft, "captured prompt")
      assert(h.model.state.now().current.reviewRequired)
      assert(h.model.state.now().current.notice.nonEmpty)
      assert(!h.model.state.now().canSend)
      assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
      h.close()
    }

  test("server restart never treats a missing status as completion and never resends") {
    val h = new Harness(recoverable = true)
    h.baseline()
    h.send()
    h.model.disable()
    h.socket.client.close()
    h.flush()
    val init = h.socket.initialize(methods = h.methods, configured = Some(Chunk(assistant)))
    h.flush()
    h.model.configure(init.value.get.get.copy(serverInstanceId = "replacement"))
    h.flush()
    assert(h.model.state.now().pending.isEmpty)
    assert(h.model.state.now().current.reviewRequired)
    assertEquals(h.model.state.now().current.draft, "captured prompt")
    assertEquals(h.socket.sent.count(_.method == TurnRecover.method), 0)
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    h.close()
  }

  test("repeated disconnect cancels recovery polling and stale callbacks cannot restart it") {
    val h = new Harness(recoverable = true)
    h.baseline()
    h.send()
    h.model.disable()
    h.socket.client.close()
    h.flush()
    val init = h.socket.initialize(methods = h.methods, configured = Some(Chunk(assistant)))
    h.flush()
    h.model.configure(init.value.get.get)
    h.flush()
    h.socket.reply(h.request(TurnRecover.method), TurnRecover.Result.Running(): TurnRecover.Result)
    h.flush()
    h.model.disable()
    h.socket.client.close()
    h.flush()
    assert(h.cancelledRecoveryTimers.contains(0))
    val reads = h.socket.sent.count(_.method == TurnRecover.method)
    h.recoveryTimers.head()
    h.flush()
    assertEquals(h.socket.sent.count(_.method == TurnRecover.method), reads)
    assert(h.model.state.now().pending.exists(_.recovering))
    h.close()
  }

  test("hidden and old cancellation before baseline cannot overwrite a new active scope") {
    val h = new Harness
    val old = h.request(EventsSubscribe.method)
    val p = h.params[EventsSubscribe.Params](old)
    h.model.visibilityChanged(false)
    h.model.visibilityChanged(true)
    h.flush()
    h.baseline(List(first))
    val before = h.model.state.now()
    h.socket.reply(
      old,
      EventsSubscribe.Result("old", "stream", p.nonce, 0, Chunk.empty, Chunk.empty, Chunk.empty, p.scope)
    )
    h.flush()
    assertEquals(h.model.state.now(), before)
    assertEquals(h.params[EventsUnsubscribe.Params](h.request(EventsUnsubscribe.method)).subscriptionId, "old")
    h.close()
  }

  test("inventory reads, graph inventories and live info-only updates share date ordering and retain titles") {
    val h = new Harness
    val old = SessionSummary(
      h.target,
      1L,
      List(assistant),
      Some(SessionMetadata(updatedAt = Some(first.timestamp))),
      Some(SessionInfo(title = Some("Old")))
    )
    val recent = old.copy(
      id = SessionId.unsafe("z-recent"),
      meta = Some(SessionMetadata(createdAt = Some(first.timestamp.plusSeconds(1)))),
      info = Some(SessionInfo(title = Some("Recent")))
    )
    h.replyInventory(h.inventoryRequest, Chunk(old, recent))
    h.flush()
    assertEquals(h.model.state.now().sessions, List(recent, old))
    h.model.updateSummaries(List(old, recent))
    assertEquals(h.model.state.now().sessions, List(recent, old))
    h.baseline(List(first))
    val updated = EventSession(
      h.target,
      List(assistant),
      1L,
      Some(first.id),
      2L,
      meta = Some(SessionMetadata(updatedAt = Some(first.timestamp.plusSeconds(2)), revision = 1L)),
      info = Some(SessionInfo(title = Some("Updated")))
    )
    h.event(EventChange.Confirmed("info", Chunk.empty, Chunk(updated)))
    val summaries = h.model.state.now().sessions
    assertEquals(summaries.map(_.id), List(h.target, recent.id))
    assertEquals(summaries.head.meta, updated.meta)
    assertEquals(summaries.head.info, updated.info)
    h.close()
  }

  test("late aggregate inventory read preserves live session summaries and other sessions") {
    val h = new Harness
    val list = h.inventoryRequest
    h.baseline(List(first))
    h.confirm(List(first, tool), 2)
    h.replyInventory(
      list,
      Chunk(
        SessionSummary(h.target, 0L, Chunk.empty),
        SessionSummary(SessionId.unsafe("elsewhere"), 8L, Chunk.empty)
      )
    )
    h.flush()
    assertEquals(h.model.state.now().sessions.find(_.id == h.target).get.messageCount, 2L)
    assert(h.model.state.now().sessions.exists(_.id.value == "elsewhere"))
    h.close()
  }

  test("known rejection of a new turn restores captured text without a phantom persisted session") {
    val h = new Harness
    h.baseline()
    val turn = h.send()
    h.socket.sockets.last.events.message(JsonRpc.Failure(turn.id, JsonRpc.Error(-32602, "bad request")).toJson)
    h.flush()
    assertEquals(h.model.state.now().current.draft, "captured prompt")
    assertEquals(h.model.state.now().sessions, Nil)
    assert(h.model.state.now().current.reviewRequired)
    h.model.reload()
    h.flush()
    h.baseline()
    assert(h.model.state.now().canSend)
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    h.close()
  }

  test("read-only viewers subscribe independently of author capability") {
    val h = new Harness
    h.model.configure(h.info.copy(methods = Nil))
    h.model.resume(h.target.value)
    h.baseline(List(first))
    assertEquals(h.ids, List(first.id))
    assert(!h.model.state.now().enabled)
    h.close()
  }
}
