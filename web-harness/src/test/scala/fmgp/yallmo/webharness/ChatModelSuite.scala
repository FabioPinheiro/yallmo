package fmgp.yallmo.webharness

import com.raquo.airstream.ownership.ManualOwner
import fmgp.yallmo.model.{AgentId, AssistantPhase, BlobId, MessageId}
import fmgp.yallmo.orchestration.{
  AgentResult,
  EventOrigin,
  EventSession,
  SessionId,
  SessionActivitySnapshot,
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
  private val alternate = AgentId("alternate")
  private val first = message('a', None, "user")
  private val tool = message('b', Some(first.id), "tool_call")
  private val output = message('c', Some(tool.id), "tool_result")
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

  private class Harness(
      recoverable: Boolean = false,
      defaultAgentId: Option[AgentId] = None,
      generation: Boolean = false,
      observeActivity: Boolean = false
  ) {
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
    val methods = List(TurnSubmit.method) ++ Option.when(recoverable)(TurnRecover.method) ++ Option.when(generation)(
      TurnGenerate.method
    ) ++ (if observeActivity then List(SessionsActivity.method, EventsSubscribe.method) else Nil)
    def initialize(): Initialize.Result = {
      val agents = if generation then Chunk(assistant, alternate) else Chunk(assistant)
      val initialization = socket.initialize(methods = methods, configured = Some(agents))
      flush()
      val result = initialization.value.get.get
      result.copy(defaultAgentId = defaultAgentId, identity = result.identity.copy(role = Role.Operator))
    }
    val info = initialize()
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
      .find(request =>
        params[EventsSubscribe.Params](request).scope == SubscriptionScope.Sessions() &&
          params[EventsSubscribe.Params](request).activity.isEmpty
      )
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
    private var activitySequence = 0L
    def activityBaseline(running: Seq[SessionId], revision: Long = 1L): Unit = {
      val request = socket.sent
        .filter(_.method == EventsSubscribe.method)
        .find(r => params[EventsSubscribe.Params](r).activity.contains(true))
        .get
      val p = params[EventsSubscribe.Params](request)
      socket.reply(
        request,
        EventsSubscribe.Result(
          "activity",
          "stream",
          p.nonce,
          0L,
          Nil,
          Nil,
          Chunk.empty,
          p.scope,
          activity = Some(SessionActivitySnapshot(revision, running))
        )
      )
      flush()
    }
    def activityEvent(ids: Seq[SessionId], running: Boolean, revision: Long): Unit = {
      activitySequence += 1
      val request = socket.sent
        .filter(_.method == EventsSubscribe.method)
        .find(r => params[EventsSubscribe.Params](r).activity.contains(true))
        .get
      val p = params[EventsSubscribe.Params](request)
      socket.sockets.last.events.message(
        JsonRpc
          .Notification(
            EventsUpdate.method,
            EventsUpdate
              .Params("activity", "stream", p.nonce, activitySequence, EventChange.Activity(ids, running, revision))
          )
          .toJson
      )
      flush()
    }
    def baseline(messages: List[MessageSnapshot] = Nil, revision: Long = 1L, canContinue: Boolean = false): Unit = {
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
          else
            Chunk(
              EventSession(
                target,
                Chunk(assistant),
                messages.size.toLong,
                Some(messages.last.id),
                revision,
                canContinue = canContinue
              )
            )
          ,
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

  for newFirst <- List(false, true); newSecond <- List(false, true); firstFinishesFirst <- List(false, true) do
    test(s"independent turns retain drafts and navigation (new=$newFirst/$newSecond, first=$firstFinishesFirst)") {
      val h = new Harness
      if newFirst then h.model.newConversation("one") else h.model.resume("one")
      h.baseline(if newFirst then Nil else List(first))
      val one = h.send()
      h.model.draft("next one")
      h.model.send() // Same-session double submission must not reach the server.
      h.flush()
      assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
      assert(h.model.state.now().currentPending.nonEmpty)
      if newSecond then h.model.newConversation("two") else h.model.resume("two")
      h.baseline(if newSecond then Nil else List(first))
      val two = h.send()
      h.model.draft("next two")
      assertEquals(h.model.state.now().pending.keySet, Set("one", "two"))
      val expectedTarget = if newSecond then TurnSubmit.Target.New(Some(SessionId.unsafe("two")))
      else TurnSubmit.Target.Existing(SessionId.unsafe("two"))
      assertEquals(h.params[TurnSubmit.Params](two).target, expectedTarget)
      h.model.resume("three")
      h.baseline(List(first))
      h.model.selectAgent("assistant")
      h.model.draft("untouched three")
      assertEquals(h.model.state.now().sendBlockedReason, None)
      assert(h.model.state.now().currentPending.isEmpty)
      val subscriptions = h.subscribeCount
      val (earlier, later, remaining) = if firstFinishesFirst then (one, two, "two") else (two, one, "one")
      h.finish(earlier, List(first, tool, output, reply))
      assertEquals(h.model.state.now().pending.keySet, Set(remaining))
      h.finish(later, List(first, tool, output, reply))
      assert(h.model.state.now().pending.isEmpty)
      assertEquals(h.model.state.now().active, "three")
      assertEquals(h.model.state.now().current.draft, "untouched three")
      assertEquals(h.model.state.now().conversations("one").draft, "next one")
      assertEquals(h.model.state.now().conversations("two").draft, "next two")
      assertEquals(h.subscribeCount, subscriptions)
      assertEquals(h.replies.map(_.conversation).toSet, Set("one", "two"))
      h.model.resume("one")
      h.baseline(List(first, tool, output, reply), 2)
      assertEquals(h.model.state.now().sendBlockedReason, None)
      h.close()
    }

  test("independent client activity gates only affected sessions without claiming pending/recovery or completion") {
    val source = SessionId.unsafe("shared")
    val destination = SessionId.unsafe("regeneration-destination")
    val h = new Harness(defaultAgentId = Some(assistant), generation = true, observeActivity = true)
    h.model.resume(source.value)
    h.baseline(List(first, reply.copy(parentId = Some(first.id))))
    h.model.draft("retained observer draft")
    assert(!h.model.state.now().canSend) // Admission status is unknown before its own baseline.
    h.activityBaseline(Seq(source, destination))
    val observed = h.model.state.now()
    assert(observed.currentRunning)
    assert(observed.pending.isEmpty)
    assert(!observed.canSend && !observed.canGenerate)
    val action = ChatGeneration(source, reply.id, TurnGenerate.Mode.Regenerate(reply.id), Some(assistant))
    assert(!observed.canGenerateFromGraph(action))
    assert(observed.sessionBusy(destination.value))
    assert(!observed.sessionBusy("independent"))
    h.model.send()
    h.model.generateFromGraph(action, assistant, _ => fail("Observer cannot navigate on external completion"))
    h.flush()
    assert(
      h.socket.sent.forall(r =>
        r.method != TurnSubmit.method && r.method != TurnGenerate.method && r.method != TurnRecover.method
      )
    )
    h.model.resume("")
    h.baseline()
    h.model.draft("new conversation remains usable")
    assert(h.model.state.now().canSend)
    // Activity remains application-owned while a view is retired/Graph Live is paused.
    h.model.leave()
    h.activityEvent(Seq(source, destination), running = false, revision = 2L)
    assert(h.model.state.now().running.isEmpty)
    assert(h.model.state.now().pending.isEmpty)
    assert(h.replies.isEmpty)
    h.model.enter()
    h.model.resume(source.value)
    h.baseline(List(first, reply.copy(parentId = Some(first.id))))
    assertEquals(h.model.state.now().current.draft, "retained observer draft")
    assert(h.model.state.now().canSend)
    assert(h.model.state.now().canGenerateFromGraph(action))
    h.model.disable()
    assert(!h.model.state.now().activityReady)
    assert(h.model.state.now().running.isEmpty)
  }

  test("a named New composer cannot overwrite a turn already running under that stable session key") {
    val h = new Harness
    h.model.newConversation("one")
    h.baseline()
    h.send()
    val original = h.model.state.now().pending("one")
    h.model.newConversation("one")
    h.baseline()
    h.model.draft("different prompt")
    assertEquals(h.model.state.now().currentPending, Some(original))
    h.model.send()
    h.flush()
    assertEquals(h.model.state.now().pending("one"), original)
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    assertEquals(h.model.state.now().current.draft, "different prompt")
    h.close()
  }

  test("Graph generations and Chat submissions own separate destinations, errors and pending entries") {
    val h = new Harness(generation = true)
    val a = ChatGeneration(SessionId.unsafe("one"), reply.id, TurnGenerate.Mode.Regenerate(reply.id), Some(assistant))
    val b = a.copy(source = SessionId.unsafe("two"))
    val destinations = mutable.ListBuffer.empty[String]
    h.model.generateFromGraph(a, assistant, id => { destinations += s"one:$id"; () })
    h.model.generateFromGraph(a, assistant, _ => fail("duplicate source was admitted"))
    h.flush()
    val one = h.request(TurnGenerate.method)
    h.model.generateFromGraph(b, alternate, id => { destinations += s"two:$id"; () })
    h.flush()
    val two = h.request(TurnGenerate.method)
    assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 2)
    h.model.resume("three")
    h.baseline(List(first), canContinue = true)
    assert(h.model.state.now().canGenerate)
    val three = h.send()
    h.model.draft("next three")
    h.socket.reply(
      two,
      GenerationOutcome.Succeeded(
        SessionState(destination, List(alternate), 2, Some(reply.id)),
        AgentResult(alternate, "two done")
      ): GenerationOutcome
    )
    h.flush()
    assertEquals(destinations.toList, List(s"two:${destination.value}"))
    assertEquals(h.model.state.now().pending.keySet, Set("one", "three"))
    h.socket.sockets.last.events.message(JsonRpc.Failure(one.id, JsonRpc.Error(ErrorCode.Conflict, "changed")).toJson)
    h.flush()
    assert(h.model.state.now().conversations("one").reviewRequired)
    assertEquals(h.model.state.now().pending.keySet, Set("three"))
    h.confirm(List(first, tool, output, reply), 2)
    h.finish(three, List(first, tool, output, reply))
    assert(h.model.state.now().pending.isEmpty)
    assertEquals(h.model.state.now().active, "three")
    assertEquals(h.model.state.now().current.draft, "next three")
    assert(!h.model.state.now().current.reviewRequired)
    h.close()
  }

  test("each interrupted turn recovers independently; one completion cannot cancel another's polling or a new turn") {
    val h = new Harness(recoverable = true)
    h.model.resume("one")
    h.baseline(List(first))
    val one = h.send()
    h.model.draft("next one")
    h.model.resume("two")
    h.baseline(List(first))
    val two = h.send()
    h.model.draft("next two")
    val tokenOne = h.params[TurnSubmit.Params](one).recoveryId.get
    val tokenTwo = h.params[TurnSubmit.Params](two).recoveryId.get
    h.model.disable()
    h.socket.client.close()
    h.flush()
    assert(h.model.state.now().pending.values.forall(_.recovering))
    h.model.configure(h.initialize())
    h.baseline(List(first))
    def lookup(token: String): JsonRpc.Request[Json.Obj] = h.socket.sent
      .filter(_.method == TurnRecover.method)
      .findLast(r => h.params[TurnRecover.Params](r).recoveryId == token)
      .get
    assertEquals(h.socket.sent.count(_.method == TurnRecover.method), 2)
    h.socket.reply(lookup(tokenOne), TurnRecover.Result.Running(): TurnRecover.Result)
    h.flush()
    val timer = h.recoveryTimers.size - 1
    h.socket.reply(lookup(tokenTwo), TurnRecover.Result.Succeeded(): TurnRecover.Result)
    h.flush()
    assertEquals(h.model.state.now().pending.keySet, Set("one"))
    assert(!h.cancelledRecoveryTimers.contains(timer))
    h.model.newConversation("three")
    h.baseline()
    val three = h.send()
    h.model.draft("next three")
    h.recoveryTimers(timer)()
    h.flush()
    assertEquals(h.socket.sent.count(_.method == TurnRecover.method), 3)
    h.socket.reply(lookup(tokenOne), TurnRecover.Result.Failed(): TurnRecover.Result)
    h.flush()
    assertEquals(h.model.state.now().pending.keySet, Set("three"))
    assert(h.model.state.now().conversations("one").reviewRequired)
    assertEquals(h.model.state.now().conversations("one").draft, "next one")
    assertEquals(h.model.state.now().conversations("two").draft, "next two")
    assertEquals(h.model.state.now().active, "three")
    h.confirm(List(first, tool, output, reply), 2)
    h.finish(three, List(first, tool, output, reply))
    assert(h.model.state.now().pending.isEmpty)
    assertEquals(h.model.state.now().current.draft, "next three")
    assertEquals(h.replies.map(_.conversation).toList, List("three"))
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 3) // No authoring replay.
    h.close()
  }

  test("disconnect retires all recovery timers and a replacement server requires review for every pending source") {
    val h = new Harness(recoverable = true)
    for id <- List("one", "two") do {
      h.model.resume(id)
      h.baseline(List(first))
      h.send()
    }
    h.model.disable()
    h.socket.client.close()
    h.flush()
    h.model.configure(h.initialize())
    h.flush()
    val lookups = h.socket.sent.filter(_.method == TurnRecover.method).toList
    assertEquals(lookups.size, 2)
    lookups.foreach(r => h.socket.reply(r, TurnRecover.Result.Running(): TurnRecover.Result))
    h.flush()
    assertEquals(h.recoveryTimers.size, 2)
    h.model.disable()
    h.socket.client.close()
    h.flush()
    assertEquals(h.cancelledRecoveryTimers.toSet, Set(0, 1))
    h.model.configure(h.initialize().copy(serverInstanceId = "replacement"))
    h.recoveryTimers.foreach(_()) // Even forcibly invoked stale timers are harmless.
    h.flush()
    assert(h.model.state.now().pending.isEmpty)
    assert(List("one", "two").forall(id => h.model.state.now().conversations(id).reviewRequired))
    assertEquals(h.socket.sent.count(_.method == TurnRecover.method), 2)
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 2)
    h.close()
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

  test("historical recovery discards stale state reads and confirmations, including shared heads") {
    val h = new Harness(generation = true, defaultAgentId = Some(assistant))
    h.model.configure(h.info.copy(methods = h.methods ++ List(SessionsState.method, SessionsMoveHead.method)))
    h.model.resume("broken")
    h.baseline(List(first, tool))
    val id = h.target
    val point = ToolRecovery.Rewind(tool.id, first.id, first.id, Nil, 1)
    val broken = SessionState(id, List(assistant), 2, Some(tool.id), toolRecovery = Some(point))
    val earlier = h.request(SessionsState.method)
    h.model.draft("retain")
    h.model.send()
    assert(!h.socket.sent.exists(_.method == TurnSubmit.method))
    h.confirm(List(first, tool, output), 2L)
    h.socket.reply(
      h.request(SessionsState.method),
      broken.copy(head = Some(output.id), messageCount = 3, toolRecovery = None)
    )
    h.socket.reply(earlier, broken)
    h.flush()
    assert(h.model.state.now().toolRecovery.isEmpty)
    assert(h.model.state.now().canSend)
    h.model.reload()
    h.baseline(List(first, tool))
    h.socket.reply(
      h.request(SessionsState.method),
      broken.copy(toolRecovery = Some(point.copy(observedHead = output.id)))
    )
    h.flush()
    assertEquals(h.model.state.now().current.toolCheck, ToolCheck.Failed)
    assert(!h.model.state.now().canSend)
    h.model.reload()
    h.baseline(List(first, tool))
    h.socket.reply(h.request(SessionsState.method), broken)
    h.flush()
    assertEquals(h.model.state.now().rewind, Some(point))
    assert(!h.model.state.now().canSend)
    assert(!h.model.state.now().canGenerate)
    h.model.resume("other")
    h.baseline(List(first, tool))
    h.socket.reply(h.request(SessionsState.method), broken.copy(id = h.target))
    h.flush()
    h.model.confirmRewind(id, point)
    h.confirm(List(first, tool, output), 2L)
    h.model.confirmRewind(h.target, point)
    h.flush()
    assert(!h.socket.sent.exists(_.method == SessionsMoveHead.method))
    assertEquals(h.model.state.now().conversations(id.value).draft, "retain")
    h.close()
  }

  test("a pending, uncertain or unreviewed submission cannot offer a historical rewind") {
    val id = SessionId.unsafe("broken")
    val point = ToolRecovery.Rewind(tool.id, first.id, first.id, Nil, 1)
    val snapshot = SessionSnapshot(id, List(assistant), List(first, tool), toolRecovery = Some(point))
    val conversation = ChatConversation(Some(snapshot), creating = false, feedReady = true)
    val state =
      ChatState(active = id.value, conversations = Map(id.value -> conversation), enabled = true, rewindEnabled = true)
    assertEquals(state.rewind, Some(point))
    val request = TurnGenerate.Params(id, TurnGenerate.Mode.Continue, tool.id, assistant, assistant, None)
    val pending = ChatPendingTurn(id.value, request, "server", recovering = true)
    assertEquals(state.copy(pending = Map(id.value -> pending)).rewind, None)
    for blocked <- List(
        conversation.copy(reviewRequired = true),
        conversation.copy(serverPending = List(output)),
        conversation.copy(publicationPending = true),
        conversation.copy(loading = true)
      )
    do assertEquals(state.copy(conversations = Map(id.value -> blocked)).rewind, None)
  }

  test("conversation state retains message-owned usage from wire baselines and live pending through reload") {
    val h = new Harness
    val fixture = MessageUsageFixtures
    // This server advertises no sessions.state; a live feed alone cannot identify tool recovery.
    val expected = fixture.history.copy(agentIds = List(assistant), toolRecovery = None)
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

  test("turn.submit serializes the complete web chat rendering snapshot for new and existing conversations") {
    for existing <- List(false, true) do {
      val h = new Harness
      val target = h.target
      if existing then {
        h.model.resume(target.value)
        h.baseline(List(first))
      } else h.baseline()
      val turn = h.send()
      val expectedTarget = if existing then TurnSubmit.Target.Existing(target) else TurnSubmit.Target.New(Some(target))
      assertEquals(h.params[TurnSubmit.Params](turn).target, expectedTarget)
      val capabilities = turn.params.fields.toMap.get("clientCapabilities").collect { case value: Json.Obj =>
        value.fields.toMap
      }
      assertEquals(
        capabilities,
        Some(
          Map[String, Json](
            "markdown" -> Json.Bool(true),
            "mermaid" -> Json.Bool(true),
            "latex" -> Json.Bool(false),
            "images" -> Json.Bool(false),
            "video" -> Json.Bool(false),
            "audio" -> Json.Bool(false),
            "interactiveHtml" -> Json.Bool(false)
          )
        )
      )
      h.close()
    }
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
    assertEquals(h.model.state.now().pending.keySet, Set("main"))
    assertEquals(h.params[TurnSubmit.Params](turn), params)
    h.close()
  }

  test("an auto-read control matches only the same saved assistant reply in its own conversation") {
    val row = reply.copy(content = Some("done"))
    val event = CompletedChatReply("chat", "done", Some(row.id))
    assert(event.matches("chat", row))
    assert(!event.matches("other", row))
    assert(!event.matches("chat", row.copy(id = first.id)))
    assert(!event.matches("chat", row.copy(role = "reasoning")))
    assert(!event.matches("chat", row.copy(content = Some("different"))))
    assert(!event.copy(head = None).matches("chat", row))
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
    assertEquals(h.replies.toList, List(CompletedChatReply(h.target.value, "done", Some(reasoning.id))))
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
    assertEquals(h.model.state.now().pending.keySet, Set(intended.value))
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
      assert(h.model.state.now().pending.values.exists(_.recovering))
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
    assert(h.model.state.now().pending.values.exists(_.recovering))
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

  private val finalAnswer = reply.copy(phase = Some(AssistantPhase.FinalAnswer))
  private val savedFailure = ApplicationError("execution_failed", "Provider failed")
  private val destination = SessionId.unsafe("regenerated")

  test("Regenerate uses only terminal assistant text in the canonical feed, even with header-only history") {
    def actions(messages: MessageSnapshot*) = {
      val source = SessionId.unsafe("source")
      val snapshot = SessionSnapshot(source, List(assistant), messages)
      ChatState(
        active = source.value,
        conversations = Map(source.value -> ChatConversation(snapshot = Some(snapshot))),
        enabled = true,
        generationEnabled = true
      ).generationActions.keySet
    }
    val phased = finalAnswer.copy(parentId = Some(first.id))
    val commentary = phased.copy(phase = Some(AssistantPhase.Commentary))
    val legacy = phased.copy(phase = None)
    val trailing = message('e', Some(reply.id), "reasoning").copy(phase = Some(AssistantPhase.FinalAnswer))
    val markedCall = tool.copy(phase = Some(AssistantPhase.FinalAnswer))
    val markedOutput = output.copy(phase = Some(AssistantPhase.FinalAnswer))
    assertEquals(actions(first.copy(content = None), legacy.copy(content = None), trailing), Set(reply.id))
    assertEquals(actions(first, markedCall, markedOutput, finalAnswer), Set(reply.id))
    assertEquals(
      actions(first, tool.copy(role = "assistant", phase = phased.phase), output.copy(role = "assistant"), reply),
      Set(reply.id)
    )
    assert(actions(first.copy(phase = phased.phase)).isEmpty)
    assert(actions(phased.copy(parentId = None)).isEmpty)
    assert(actions(first.copy(content = Some("  ")), phased).isEmpty)
    assert(actions(first.copy(blobIds = Chunk(BlobId.fresh())), phased).isEmpty)
    assert(actions(first, legacy.copy(content = Some(" "))).isEmpty)
    assert(actions(first, commentary, trailing).isEmpty)
    assert(actions(first, markedCall, markedOutput).isEmpty)
    assert(actions(first, markedCall, finalAnswer.copy(parentId = Some(tool.id))).isEmpty)
    assert(actions(first, phased, tool.copy(parentId = Some(reply.id)), output).isEmpty)
  }

  test("accepted failure refreshes the scoped feed and Retry generates once with a different agent and no new prompt") {
    val h = new Harness(generation = true)
    h.baseline()
    val turn = h.send()
    val session = SessionState(h.target, List(assistant), 1, Some(first.id), canContinue = true)
    h.socket.reply(turn, TurnOutcome.Failed(PromptAcceptance.Accepted, Some(session), savedFailure): TurnOutcome)
    h.flush()
    assertEquals(h.model.state.now().current.draft, "")
    assert(!h.model.state.now().canGenerate)
    assertEquals(h.target, session.id)
    h.baseline(List(first), canContinue = true)
    val failed = h.model.state.now()
    assert(failed.canGenerate)
    assertEquals(failed.current.notice, savedFailure.message)
    val retry = failed.generationActions(first.id)
    assertEquals(retry.label, "Retry")
    assertEquals(retry.originalAgent, Some(assistant))
    h.model.draft("unrelated draft")
    h.model.generate(retry, alternate)
    h.model.generate(retry, alternate)
    h.model.send()
    h.flush()
    assertEquals(h.model.state.now().current.notice, "")
    assertEquals(h.model.state.now().current.draft, "unrelated draft")
    val request = h.request(TurnGenerate.method)
    assertEquals(
      h.params[TurnGenerate.Params](request),
      TurnGenerate.Params(session.id, TurnGenerate.Mode.Continue, first.id, alternate, h.info.identity.chatAgent.get)
    )
    assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
    assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 1)
    h.socket.reply(
      request,
      GenerationOutcome.Succeeded(
        session.copy(head = Some(reply.id), canContinue = false),
        AgentResult(alternate, "done")
      ): GenerationOutcome
    )
    h.flush()
    assert(!h.model.state.now().canGenerate)
    h.baseline(List(first, tool, output, finalAnswer.copy(agentId = alternate)))
    assertEquals(h.ids, List(first.id, tool.id, output.id, reply.id))
    assertEquals(h.model.state.now().current.draft, "unrelated draft")
    assertEquals(h.model.state.now().generationActions.keySet, Set(reply.id))
    assertEquals(h.replies.toList, List(CompletedChatReply(session.id.value, "done", Some(reply.id))))
    h.close()
  }

  test("Continue requires an eligible canonical head; a failed execution tracks only its latest saved tool results") {
    val h = new Harness(generation = true)
    h.model.resume("source")
    h.baseline(List(first, tool))
    assertEquals(h.model.state.now().generationActions.size, 0)
    h.event(
      EventChange.Confirmed(
        "op",
        Chunk(output),
        Chunk(EventSession(h.target, List(assistant), 3, Some(output.id), 2, canContinue = true))
      )
    )
    val action = h.model.state.now().generationActions(output.id)
    assertEquals(action.label, "Continue")
    assertEquals(action.originalAgent, Some(assistant))
    h.model.generate(action, AgentId("missing"))
    h.model.setVoiceBusy(true)
    h.model.generate(action, assistant)
    h.model.setVoiceBusy(false)
    h.event(EventChange.Pending("writing", Chunk(finalAnswer)))
    assert(!h.model.state.now().generationActions.contains(finalAnswer.id))
    h.model.generate(action, assistant)
    h.model.reload()
    h.model.generate(action, assistant)
    h.flush()
    assert(!h.socket.sent.exists(_.method == TurnGenerate.method))
    h.baseline(List(first, tool, output), canContinue = true)
    h.model.generate(action, alternate)
    h.flush()
    val request = h.request(TurnGenerate.method)
    val session = SessionState(h.target, List(assistant), 3, Some(output.id), canContinue = true)
    h.socket.reply(request, GenerationOutcome.Failed(Some(session), savedFailure): GenerationOutcome)
    h.flush()
    h.baseline(List(first, tool, output), canContinue = true)
    val retry = h.model.state.now().generationActions(output.id)
    assertEquals(retry.label, "Retry")
    assertEquals(retry.originalAgent, Some(alternate))
    h.confirm(List(first, tool, output, finalAnswer), 3)
    h.model.generate(retry, alternate)
    h.flush()
    assertEquals(h.model.state.now().current.notice, "")
    assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 1)
    assert(!h.socket.sent.exists(_.method == TurnSubmit.method))
    h.close()
  }

  for failed <- List(false, true) do
    test(
      s"Regenerate targets a phased historical answer with the latest head and follows the fresh destination (failed=$failed)"
    ) {
      val h = new Harness(generation = true)
      h.model.resume("source")
      val partial = tool.copy(role = "assistant")
      val trailing = message('e', Some(reply.id), "reasoning")
      val later = message('f', Some(trailing.id), "user")
      val latest = message('0', Some(later.id), "assistant")
      val history = List(first, partial, output.copy(role = "reasoning"), finalAnswer, trailing, later, latest)
      h.baseline(history)
      h.model.draft("source draft")
      val source = h.model.state.now()
      assertEquals(source.generationActions.keySet, Set(reply.id, latest.id))
      val action = source.generationActions(reply.id)
      assertEquals(action.originalAgent, Some(assistant))
      h.model.generate(action, alternate)
      h.flush()
      val request = h.request(TurnGenerate.method)
      assertEquals(
        h.params[TurnGenerate.Params](request),
        TurnGenerate.Params(
          h.target,
          TurnGenerate.Mode.Regenerate(reply.id),
          latest.id,
          alternate,
          h.info.identity.chatAgent.get
        )
      )
      val fresh = finalAnswer.copy(parentId = Some(first.id), id = MessageId.sha256("new answer"), agentId = alternate)
      val session = SessionState(
        destination,
        List(alternate),
        if failed then 1 else 2,
        Some(if failed then first.id else fresh.id),
        canContinue = failed
      )
      val outcome: GenerationOutcome = if failed then GenerationOutcome.Failed(Some(session), savedFailure)
      else GenerationOutcome.Succeeded(session, AgentResult(alternate, "new answer"))
      h.socket.reply(request, outcome)
      h.flush()
      assertEquals(h.target, destination)
      assertEquals(h.model.state.now().active, destination.value)
      assert(!h.model.state.now().canGenerate)
      assertEquals(h.ids, Nil)
      h.baseline(if failed then List(first) else List(first, fresh), canContinue = failed)
      val state = h.model.state.now()
      assertEquals(state.current.agent, Some(alternate))
      assertEquals(state.current.draft, "")
      assertEquals(state.conversations("source").draft, "source draft")
      assertEquals(state.conversations("source").snapshot, source.current.snapshot)
      assertEquals(state.conversations("source").notice, "")
      assertEquals(state.current.notice, if failed then savedFailure.message else "")
      if failed then assertEquals(state.generationActions(first.id).label, "Retry")
      h.model.generate(action, alternate)
      h.flush()
      assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 1)
      assert(!h.socket.sent.exists(_.method == TurnSubmit.method))
      h.close()
    }

  test("background regeneration cannot replace another active conversation, draft or subscription") {
    val h = new Harness(generation = true)
    h.model.resume("source")
    h.baseline(List(first, tool, output, finalAnswer))
    h.model.generate(h.model.state.now().generationActions(reply.id), assistant)
    h.model.resume("other")
    h.baseline(List(first))
    h.model.draft("keep")
    val count = h.subscribeCount
    val session = SessionState(destination, List(assistant), 1, Some(first.id), canContinue = true)
    h.socket.reply(
      h.request(TurnGenerate.method),
      GenerationOutcome.Failed(Some(session), savedFailure): GenerationOutcome
    )
    h.flush()
    assertEquals(h.model.state.now().active, "other")
    assertEquals(h.model.state.now().current.draft, "keep")
    assertEquals(h.model.state.now().current.notice, "")
    assertEquals(h.subscribeCount, count)
    h.model.resume(destination.value)
    h.baseline(List(first), canContinue = true)
    assertEquals(h.model.state.now().current.notice, savedFailure.message)
    assertEquals(h.model.state.now().generationActions(first.id).label, "Retry")
    h.close()
  }

  for status <- List(
      TurnRecover.Result.Succeeded(Some(destination)),
      TurnRecover.Result.Failed(Some(destination)),
      TurnRecover.Result.Unknown()
    )
  do
    test(s"interrupted generation polls status without replay and follows only a confirmed destination: $status") {
      val h = new Harness(generation = true, recoverable = true)
      h.model.resume("source")
      h.baseline(List(first, tool, output, finalAnswer))
      val action = h.model.state.now().generationActions(reply.id)
      h.model.generate(action, alternate)
      h.flush()
      val token = h.params[TurnGenerate.Params](h.request(TurnGenerate.method)).recoveryId.get
      h.model.disable()
      h.socket.client.close()
      h.flush()
      assert(h.model.state.now().pending.values.exists(_.recovering))
      h.model.configure(h.initialize())
      h.baseline(List(first, tool, output, finalAnswer))
      val lookup = h.request(TurnRecover.method)
      assertEquals(h.params[TurnRecover.Params](lookup).recoveryId, token)
      h.socket.reply(lookup, status: TurnRecover.Result)
      h.flush()
      assert(!h.model.state.now().canGenerate)
      if status == TurnRecover.Result.Unknown() then {
        assertEquals(h.model.state.now().active, "source")
        assert(h.model.state.now().current.reviewRequired)
        h.model.generate(action, assistant)
      } else {
        assertEquals(h.target, destination)
        val failed = status.isInstanceOf[TurnRecover.Result.Failed]
        h.baseline(if failed then List(first) else List(first, tool, output, finalAnswer), canContinue = failed)
        if failed then assertEquals(h.model.state.now().generationActions(first.id).label, "Retry")
      }
      h.flush()
      assert(h.replies.isEmpty)
      assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 1)
      assert(!h.socket.sent.exists(_.method == TurnSubmit.method))
      h.close()
    }

  for recoverable <- List(true, false) do
    test(
      s"interrupted submit never pre-fills a possibly accepted prompt or marks the old head as Retry (recovery=$recoverable)"
    ) {
      val h = new Harness(generation = true, recoverable = recoverable)
      h.model.resume("source")
      h.baseline(List(first), canContinue = true)
      h.send()
      h.model.disable()
      h.socket.client.close()
      h.flush()
      h.model.configure(h.initialize())
      h.flush()
      if recoverable then {
        h.socket.reply(h.request(TurnRecover.method), TurnRecover.Result.Failed(): TurnRecover.Result)
        h.flush()
      }
      h.baseline(List(first), canContinue = true)
      assertEquals(h.model.state.now().current.draft, "")
      assert(h.model.state.now().current.reviewRequired)
      assert(!h.model.state.now().canGenerate)
      h.model.reload()
      h.baseline(List(first), canContinue = true)
      assertEquals(h.model.state.now().generationActions(first.id).label, "Continue")
      assertEquals(h.socket.sent.count(_.method == TurnSubmit.method), 1)
      assert(!h.socket.sent.exists(_.method == TurnGenerate.method))
      h.close()
    }

  test("detached Graph generation recovers once, preserves Chat drafts and cannot follow after navigation") {
    val h = new Harness(generation = true, recoverable = true)
    h.model.draft("unrelated draft")
    h.model.leave()
    val source = SessionId.unsafe("graph-source")
    val action = ChatGeneration(source, reply.id, TurnGenerate.Mode.Regenerate(reply.id), Some(assistant))
    var result = Option.empty[String]
    def generate(): Unit = h.model.generateFromGraph(action, alternate, id => result = Some(id))
    h.model.setVoiceBusy(true)
    generate()
    h.model.setVoiceBusy(false)
    h.flush()
    assert(!h.socket.sent.exists(_.method == TurnGenerate.method))
    generate()
    generate()
    h.flush()
    assertEquals(h.model.state.now().active, "")
    assertEquals(h.model.state.now().current.draft, "unrelated draft")
    assertEquals(h.model.state.now().pending.keySet, Set(source.value))
    h.model.disable()
    h.socket.client.close()
    h.flush()
    h.model.resume(source.value)
    h.model.draft("later source draft")
    h.model.enter()
    h.model.configure(h.initialize())
    h.baseline(List(first, tool, output, reply))
    h.socket.reply(h.request(TurnRecover.method), TurnRecover.Result.Succeeded(Some(destination)): TurnRecover.Result)
    h.flush()
    assertEquals(result, Some(destination.value))
    assertEquals(h.model.state.now().active, source.value)
    assertEquals(h.model.state.now().current.draft, "later source draft")
    assertEquals(h.model.state.now().conversations("").draft, "unrelated draft")
    assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 1)
    assertEquals(h.socket.sent.count(_.method == TurnRecover.method), 1)
    h.close()
  }

  test("Graph cannot bypass the source review guard after an unknown result") {
    val h = new Harness(generation = true)
    h.model.leave()
    val source = SessionId.unsafe("graph-source")
    val action = ChatGeneration(source, first.id, TurnGenerate.Mode.Continue, None)
    def generate(): Unit = h.model.generateFromGraph(action, alternate, _ => fail("unconfirmed destination"))
    generate()
    h.flush()
    h.model.disable()
    h.socket.client.close()
    h.flush()
    h.model.configure(h.initialize(), refreshSessions = false)
    assert(h.model.state.now().conversations(source.value).reviewRequired)
    generate()
    h.flush()
    assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 1)
    h.close()
  }

  test("generation requires advertised operator capability and an explicit reload after stale-head rejection") {
    val h = new Harness(generation = true)
    h.model.resume("source")
    h.baseline(List(first), canContinue = true)
    val action = h.model.state.now().generationActions(first.id)
    h.model.generate(action, assistant)
    h.flush()
    val request = h.request(TurnGenerate.method)
    h.socket.sockets.last.events
      .message(JsonRpc.Failure(request.id, JsonRpc.Error(ErrorCode.Conflict, "changed")).toJson)
    h.flush()
    assert(h.model.state.now().current.reviewRequired)
    h.model.generate(action, assistant)
    h.model.reload()
    h.baseline(List(first, tool, output, reply))
    assertEquals(h.model.state.now().generationActions.keySet, Set(reply.id))
    for info <- List(
        h.info.copy(methods = List(TurnSubmit.method)),
        h.info.copy(identity = h.info.identity.copy(role = Role.Viewer))
      )
    do {
      h.model.configure(info)
      h.baseline(List(first), canContinue = true)
      assert(h.model.state.now().generationActions.isEmpty)
      h.model.generate(action, assistant)
      h.flush()
    }
    assertEquals(h.socket.sent.count(_.method == TurnGenerate.method), 1)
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
