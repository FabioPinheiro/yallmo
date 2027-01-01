package fmgp.yallmo.server.jsonrpc

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{JsonSchema, ProviderContinuation, ProviderId}
import fmgp.yallmo.orchestration.{
  AgentResult,
  AgentTask,
  EventMessage,
  EventSession,
  Session,
  SessionActivitySnapshot,
  SessionId,
  SessionInfo,
  SessionMetadata,
  SessionSummary
}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import fmgp.yallmo.tool.{
  AppliedEdit,
  BloodCodeOutput,
  FileEdited,
  FilesystemWriteToolDefinition,
  FunctionCall,
  FunctionCallId,
  FunctionGenericOutput,
  FunctionKey,
  FunctionToolDefinition,
  ScalamodeApi,
  ScalamodeServiceApi,
  ToolDefinition,
  ToolKey,
  WasmArtifact,
  WasmFile
}
import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment

import java.time.Instant

import munit.FunSuite
import zio.Chunk
import zio.json.*
import zio.json.ast.Json

/** Golden wire examples: the same envelopes will be used by both transport adapters. */
final class YallmoProtocolSuite extends FunSuite {
  private val sessionId = SessionId.unsafe("s1")
  private val agentId = AgentId("agent1")
  private val head = MessageId.unsafe("sha256:" + "a" * 64)
  private val blobId = BlobId.from("00000000-0000-0000-0000-000000000001").fold(fail(_), identity)

  test("MessageSnapshot carries Blood UI artifact metadata and exact call IDs without eagerly exposing bodies") {
    val callId = FunctionCallId.unsafe("blood-build-1")
    val call = FunctionCall(callId, FunctionKey.bloodcode, "PRIVATE_SOURCE", workspace = WorkspaceContext.Here)
    val input = Message(MessageData(agentId, None, Instant.EPOCH, MessagePayload.ToolCall(call)))
    val sibling = Message(input.data.copy(parentId = Some(input.id), payload = MessagePayload.User("sibling")))
    val file = WasmFile("surface.wasm", "application/wasm", 1024L, blobId)
    val artifact = WasmArtifact("Switches", "blood", "blood-ui-v1", "surface.wasm", Seq(file))
    val output = BloodCodeOutput(callId, "Compiled UI", call.workspace, Some(artifact))
    val result = Message(sibling.data.copy(parentId = Some(sibling.id), payload = MessagePayload.ToolOutput(output)))
    val failure = Message(result.data.copy(payload = MessagePayload.ToolOutput(output.copy(artifact = None))))

    for (message, expectedArtifact) <- Seq(input -> None, result -> Some(artifact), failure -> None) do {
      val event = EventMessage.from(message)
      assertEquals(event.toolCallId, Some(callId))
      assertEquals(event.artifact, expectedArtifact)
      val snapshot = MessageSnapshot.from(event)
      assertEquals(snapshot, MessageSnapshot.from(message))
      assertEquals(snapshot.blobIds, if message == result then Chunk(blobId) else Chunk.empty)
      assertEquals(snapshot.toolCallId, Some(callId))
      assertEquals(snapshot.artifact, expectedArtifact)
      assertEquals(snapshot.content, None)
      assertEquals(snapshot.toJson.fromJson[MessageSnapshot], Right(snapshot))
      assert(!snapshot.toJson.contains("PRIVATE_SOURCE"))
    }
    assertEquals(MessageSnapshot.complete(input).content, Some("PRIVATE_SOURCE"))
    assertEquals(MessageSnapshot.complete(result).content, Some("Compiled UI"))
    val old = MessageSnapshot.from(sibling)
    assert(!old.toJson.contains("artifact") && !old.toJson.contains("toolCallId"))
    assertEquals(old.toJson.fromJson[MessageSnapshot], Right(old))
  }

  test("FileEdited projects ordered positions in event and saved headers, without a second copy of path or text") {
    val positions = (FilesystemWriteToolDefinition.MaxEdits to 1 by -1).map(AppliedEdit(_, 1)).toVector
    val result = FileEdited(FunctionCallId.unsafe("edit-1"), "not-in-header.txt", positions, WorkspaceContext.Here)
    val saved = Message(MessageData(agentId, None, Instant.EPOCH, MessagePayload.ToolOutput(result)))
    val event = EventMessage.from(saved)
    val header = MessageSnapshot.from(event)
    assertEquals(event.appliedEdits, Some(positions))
    assertEquals(header, MessageSnapshot.from(saved))
    assertEquals(header.appliedEdits, Some(positions))
    assertEquals(header.toolCallId, Some(result.callId))
    assertEquals(header.content, None)
    assert(!header.toJson.contains(result.path) && !header.toJson.contains(result.output))
    assertEquals(header.toJson.fromJson[MessageSnapshot], Right(header))
    assertEquals(MessageSnapshot.complete(saved), header.copy(content = Some("Applied 128 edits.")))

    val legacy = FunctionGenericOutput(result.callId, result.name, "historical preview", result.workspace)
    val old = Message(saved.data.copy(payload = MessagePayload.ToolOutput(legacy)))
    assertEquals(MessageSnapshot.complete(old).content, Some(legacy.output))
    val oldHeader = MessageSnapshot.from(old)
    assert(!oldHeader.toJson.contains("appliedEdits"))
    assertEquals(oldHeader.toJson.fromJson[MessageSnapshot], Right(oldHeader))

    val oversized = result.copy(edits = positions :+ AppliedEdit(1, 2))
    assertEquals(
      EventMessage.from(Message(saved.data.copy(payload = MessagePayload.ToolOutput(oversized)))).appliedEdits,
      None
    )
  }

  test("session activity is an explicit opt-in with backward-compatible absent wire fields") {
    val legacy = EventsSubscribe.Params("legacy", SubscriptionScope.Sessions())
    assert(!legacy.toJson.contains("activity"))
    val opted = legacy.copy(activity = Some(true))
    assertEquals(opted.toJson.fromJson[EventsSubscribe.Params], Right(opted))
    val baseline = EventsSubscribe.Result("sub", "stream", "nonce", 0L, Nil, Nil, Chunk.empty)
    assert(!baseline.toJson.contains("activity"))
    val running = baseline.copy(activity = Some(SessionActivitySnapshot(42L, Seq(sessionId))))
    assertEquals(running.toJson.fromJson[EventsSubscribe.Result], Right(running))
    val event: EventChange = EventChange.Activity(Seq(sessionId), running = false, revision = 43L)
    assertEquals(event.toJson.fromJson[EventChange], Right(event))
    assertEquals(SessionsActivity.Params().toJson.fromJson[SessionsActivity.Params], Right(SessionsActivity.Params()))
    assertEquals(SessionsActivity.method, "sessions.activity")
  }

  test("session creation keeps legacy requests and carries optional display titles") {
    val legacy = s"""{"name":"s1","head":"${MessageId.value(head)}"}"""
    assertEquals(legacy.fromJson[SessionsCreate.Params], Right(SessionsCreate.Params(sessionId, head)))
    val titled = SessionsCreate.Params(sessionId, head, Some("Fork title"))
    assertEquals(titled.toJson.fromJson[SessionsCreate.Params], Right(titled))
    assert((legacy.dropRight(1) + ",\"untrusted\":true}").fromJson[SessionsCreate.Params].isLeft)
    assertEquals(SessionsCreate.defaultTitle(head), s"fork-${MessageId.value(head)}")
    assert(SessionsCreate.validTitle("x" * SessionsRename.MaxTitleLength))
    assert(!SessionsCreate.validTitle("x" * (SessionsRename.MaxTitleLength + 1)))
  }

  test("restart parameters are strictly empty and acknowledgment is not completion") {
    assertEquals(ServerRestart.Params().toJson, "{}")
    assertEquals("{}".fromJson[ServerRestart.Params], Right(ServerRestart.Params()))
    List("command", "service", "path").foreach { field =>
      assert(s"""{"$field":"untrusted"}""".fromJson[ServerRestart.Params].isLeft)
    }
    assertEquals(ServerRestart.Result(true).toJson, """{"accepted":true}""")
    assertEquals("""{"accepted":true}""".fromJson[ServerRestart.Result], Right(ServerRestart.Result(true)))
  }

  test("message event and snapshot projections retain normalized inference without private output") {
    val metadata = InferenceMetadata(
      TurnId.fresh,
      ExecutionId.fresh,
      Some(fmgp.yallmo.orchestration.config.ProviderId.unsafe("local")),
      "fixture",
      Some(
        ModelUsage(
          inputTokens = Some(24576L),
          cachedInputTokens = Some(12288L),
          outputTokens = Some(500L),
          cacheWriteTokens = Some(100L),
          cacheWrite30mTokens = Some(60L),
          cacheWrite12hTokens = Some(40L),
          reasoningOutputTokens = Some(120L),
          reportedTotalTokens = Some(25076L)
        )
      )
    )
    val message = Message(
      MessageData(
        agentId,
        None,
        Instant.EPOCH,
        MessagePayload.Reasoning(None, ProviderContinuation(ProviderId.unsafe("dialect"), None, "PRIVATE_REASONING"))
      )
    )
      .copy(inference = Some(metadata))
    assertEquals(EventMessage.from(message).inference, Some(metadata))
    val snapshot = MessageSnapshot.from(message)
    assertEquals(snapshot.inference, Some(metadata))
    assertEquals(snapshot.toJson.fromJson[MessageSnapshot], Right(snapshot))
    assert(!snapshot.toJson.contains("PRIVATE_REASONING"))
    assertEquals(snapshot.copy(inference = None).toJson.fromJson[MessageSnapshot].map(_.inference), Right(None))

    val variants = List(
      None,
      Some(metadata.copy(usage = None)),
      Some(metadata.copy(usage = Some(ModelUsage(inputTokens = Some(0L))))),
      Some(metadata.copy(usage = Some(ModelUsage(cachedInputTokens = Some(0L), outputTokens = Some(0L))))),
      Some(metadata)
    )
    for inference <- variants do {
      val owner = message.copy(inference = inference)
      val domain = Session(sessionId, List(agentId), List(owner))
      val history = SessionSnapshot.from(domain)
      assertEquals(history.toJson.fromJson[SessionsGet.Result].map(_.messages.head.inference), Right(inference))
      val projected = MessageSnapshot.from(EventMessage.from(owner))
      assertEquals(projected, history.messages.head)
      val baseline = EventsSubscribe.Result(
        "sub",
        "stream",
        "nonce",
        0L,
        List(projected),
        List(EventSession.from(domain, 1L)),
        Chunk(EventPending("pending", List(projected))),
        SubscriptionScope.Session(sessionId)
      )
      val decoded = baseline.toJson.fromJson[EventsSubscribe.Result].fold(fail(_), identity)
      assertEquals(decoded.messages.head.inference, inference)
      assertEquals(decoded.pending.head.messages.head.inference, inference)
      for change <- List[EventChange](
          EventChange.Pending("pending", List(projected)),
          EventChange.Confirmed("confirmed", List(projected), List(EventSession.from(domain, 2L)))
        )
      do assertEquals(change.toJson.fromJson[EventChange], Right(change))
      val complete = MessageSnapshot.complete(owner)
      val body = complete.content.get
      val read = MessagesRead.Result(projected, 0, body, body.length, true)
      assertEquals(read.toJson.fromJson[MessagesRead.Result].map(_.header.inference), Right(inference))
      assertEquals(complete.inference, inference)
      assertEquals(owner.id, message.id)
      for wire <- List(history.toJson, baseline.toJson, read.toJson, complete.toJson) do {
        assert(!wire.contains("PRIVATE_REASONING"))
        assert(!wire.contains("continuation"))
        assert(!wire.contains("rawUsage"))
      }
    }
  }

  test("archive params require a boolean and revision and reject extra fields") {
    for archived <- List(true, false) do {
      val params = SessionsArchive.Params(sessionId, 7L, archived)
      assertEquals(params.toJson.fromJson[SessionsArchive.Params], Right(params))
    }
    for json <- List(
        """{"sessionId":"s1","expectedRevision":0}""",
        """{"sessionId":"s1","archived":true}""",
        """{"sessionId":"s1","expectedRevision":0,"archived":"true"}""",
        """{"sessionId":"s1","expectedRevision":0,"archived":true,"status":"archived"}"""
      )
    do assert(json.fromJson[SessionsArchive.Params].isLeft)
  }

  test("message headers expose loaded skill references without skill contents, including live events") {
    import fmgp.yallmo.skill.{SkillContent, SkillRef}
    import fmgp.yallmo.tool.{FunctionCallId, SkillLoaded}
    val refs = Map(
      SkillRef("guide") -> SkillContent("private instructions"),
      SkillRef("guide", Some("details.md")) -> SkillContent("section contents")
    )
    val message = Message(
      MessageData(agentId, None, Instant.EPOCH, Message.ToolOutput(SkillLoaded(FunctionCallId.unsafe("load"), refs)))
    )
    val header = MessageSnapshot.from(message)
    assertEquals(header.loadedSkills.toList, refs.keys.toList.sortBy(_.value))
    assertEquals(header.content, None)
    assert(!header.toJson.contains("private instructions"))
    assert(!header.toJson.contains("section contents"))
    assertEquals(MessageSnapshot.from(EventMessage.from(message)), header)
    assertEquals(MessageSnapshot.complete(message).loadedSkills, header.loadedSkills)
    assertEquals(header.toJson.fromJson[MessageSnapshot], Right(header))
    assertEquals(header.loadedSkills.toJson, """["guide","guide/details.md"]""")
    assertEquals(header.copy(loadedSkills = Vector(SkillRef("guide"))).loadedSkills.toJson, """["guide"]""")
    val empty = header.copy(loadedSkills = Seq.empty)
    val legacy = empty.toJson.replace(",\"loadedSkills\":[]", "")
    assertEquals(legacy.fromJson[MessageSnapshot], Right(empty))
  }

  test("session head moves carry an explicit compare-and-set guard and reject extra fields") {
    val params = SessionsMoveHead.Params(sessionId, None, head)
    assertWire(params, s"""{"sessionId":${sessionId.toJson},"expectedHead":null,"head":${head.toJson}}""")
    assertEquals(
      params.copy(expectedHead = Some(head)).toJson.fromJson[SessionsMoveHead.Params],
      Right(params.copy(expectedHead = Some(head)))
    )
    assert(
      s"""{"sessionId":${sessionId.toJson},"expectedHead":null,"head":${head.toJson},"force":true}"""
        .fromJson[SessionsMoveHead.Params]
        .isLeft
    )
    assert(
      s"""{"sessionId":${sessionId.toJson},"expectedHead":null,"head":"invalid"}"""
        .fromJson[SessionsMoveHead.Params]
        .isLeft
    )
    assertEquals(SessionsMoveHead.method, "sessions.moveHead")
  }

  test("session creation carries a stable name and exact message reference, rejecting malformed or extra fields") {
    val params = SessionsCreate.Params(sessionId, head)
    assertWire(params, s"""{"name":${sessionId.toJson},"head":${head.toJson}}""")
    assert(s"""{"name":"../unsafe","head":${head.toJson}}""".fromJson[SessionsCreate.Params].isLeft)
    assert(s"""{"name":${sessionId.toJson},"head":"invalid"}""".fromJson[SessionsCreate.Params].isLeft)
    assert(
      s"""{"name":${sessionId.toJson},"head":${head.toJson},"force":true}""".fromJson[SessionsCreate.Params].isLeft
    )
    assertEquals(SessionsCreate.method, "sessions.create")
  }

  test("turn recovery is an additive status-only contract with bounded canonical identities") {
    val id = "00000000-0000-0000-0000-000000000001"
    val params = TurnSubmit.Params(TurnSubmit.Target.New(Some(sessionId)), agentId, AgentTask("hello"), agentId)
    assertEquals(params.toJson.fromJson[TurnSubmit.Params], Right(params))
    assertEquals(
      params.copy(recoveryId = Some(id)).toJson.fromJson[TurnSubmit.Params],
      Right(params.copy(recoveryId = Some(id)))
    )
    assert(TurnRecover.validId(id))
    for invalid <- List("", "../test", id.toUpperCase.replace('0', 'A'), id + "x") do
      assert(!TurnRecover.validId(invalid))
    val statuses: List[TurnRecover.Result] = List(
      TurnRecover.Result.Running(),
      TurnRecover.Result.Succeeded(),
      TurnRecover.Result.Failed(),
      TurnRecover.Result.Unknown()
    )
    for status <- statuses do assertEquals(status.toJson.fromJson[TurnRecover.Result], Right(status))
    assertEquals((TurnRecover.Result.Running(): TurnRecover.Result).toJson, "{\"status\":\"running\"}")
  }

  test("uncertain audio publication carries a stable blob identity without claiming successful storage") {
    val outcome: AudioStorageResult = AudioStorageResult.Uncertain(blobId)
    assertEquals(outcome.toJson.fromJson[AudioStorageResult], Right(outcome))
    assertEquals(outcome.toJson, s"""{"Uncertain":{"blobId":${blobId.toJson}}}""")
    assertEquals(ErrorCode.TimedOut, -32008)
  }

  test("audio recording identities, segment identities and stored blobs remain distinct validated strings") {
    import fmgp.yallmo.server.protocol.AudioRecordingId
    import fmgp.yallmo.model.llm.{AudioLanguage, AudioSegmentId}
    val recording = AudioRecordingId.fresh()
    val segment = AudioSegmentId.fresh()
    assertEquals(recording.toJson.fromJson[AudioRecordingId], Right(recording))
    assert(AudioRecordingId.from("1").isLeft)
    assert(AudioRecordingId.from(recording.value.toUpperCase).isLeft)
    val start = AudioStart.Params(AgentId("test-streaming"), "audio-1", Some(AudioLanguage.PortuguesePortugal))
    assertEquals(start.toJson.fromJson[AudioStart.Params], Right(start))
    assert("{\"agentId\":\"test-streaming\",\"nonce\":\"a\",\"language\":\"xx\"}".fromJson[AudioStart.Params].isLeft)
    assert(
      "{\"agentId\":\"test-streaming\",\"nonce\":\"a\",\"language\":\"en\",\"authToken\":\"private\"}"
        .fromJson[AudioStart.Params]
        .isLeft
    )
    val update = AudioUpdated.Params(recording, "audio-1", 2, AudioUpdate.TextPartial(segment, "revised"))
    assertEquals(update.toJson.fromJson[AudioUpdated.Params], Right(update))
    val terminal =
      AudioUpdated.Params(recording, "audio-1", 3, AudioUpdate.Completed("done", AudioStorageResult.Saved(blobId)))
    assertEquals(terminal.toJson.fromJson[AudioUpdated.Params], Right(terminal))
    assert(!update.toString.contains("revised"))
    assertEquals(AudioUpdated.method, "audio.update")
  }

  test("skill inspection wire contract preserves metadata and uses strict named parameters") {
    val summary = SkillSummary("guide", "A guide", true, 2, Some("Ada"), Some("1.2"))
    assertWire(
      summary,
      """{"name":"guide","description":"A guide","disableModelInvocation":true,"documentCount":2,"author":"Ada","version":"1.2"}"""
    )
    assertEquals(SkillsList.method, "skills.list")
    assertEquals(SkillsRead.method, "skills.read")
    assertEquals(AgentsSkills.method, "agents.skills")
    assertEquals(SkillsAvailability.method, "skills.availability")
    assertEquals("""{"name":"guide"}""".fromJson[SkillsRead.Params], Right(SkillsRead.Params("guide")))
    assertWire(
      SkillsRead.Params("guide", Some("references/heat.md")),
      """{"name":"guide","section":"references/heat.md"}"""
    )
    assertWire(AgentsSkills.Params(agentId), s"""{"agentId":${agentId.toJson}}""")
    assertWire(SkillsAvailability.Params("guide"), """{"name":"guide"}""")
    assert("""{"name":"guide","path":"secret"}""".fromJson[SkillsRead.Params].isLeft)
    assert("""{"name":"guide","section":42}""".fromJson[SkillsRead.Params].isLeft)
    assert(s"""{"agentId":${agentId.toJson},"extra":true}""".fromJson[AgentsSkills.Params].isLeft)
    assert("""{"name":"guide","extra":true}""".fromJson[SkillsAvailability.Params].isLeft)
    val metadata = Json.Obj("unknown" -> Json.Arr(Json.Str("text"), Json.Bool(true), Json.Null))
    val read = SkillsRead.Result(summary, "INSTRUCTIONS", Chunk("references/heat.md"), metadata)
    assertEquals(read.toJson.fromJson[SkillsRead.Result], Right(read))
    val listed = SkillsList.Result(Chunk(summary), Chunk(SkillDiagnostic("bad", "Invalid metadata")))
    assertEquals(listed.toJson.fromJson[SkillsList.Result], Right(listed))
    val agents = AgentsSkills.Result(Chunk(summary), false)
    assertEquals(agents.toJson.fromJson[AgentsSkills.Result], Right(agents))
    val availability = SkillsAvailability.Result(Chunk(SkillAgentAvailability(agentId, false, Some("Unavailable"))))
    assertEquals(availability.toJson.fromJson[SkillsAvailability.Result], Right(availability))
  }

  test("instruction inspection uses strict agent parameters and preserves complete prompt and schemas") {
    assertEquals(AgentsInstructions.method, "agents.instructions")
    assertWire(AgentsInstructions.Params(agentId), s"""{"agentId":${agentId.toJson}}""")
    assert("{}".fromJson[AgentsInstructions.Params].isLeft)
    assert(s"""{"agentId":${agentId.toJson},"extra":true}""".fromJson[AgentsInstructions.Params].isLeft)
    assert("""{"agentId":" "}""".fromJson[AgentsInstructions.Params].isLeft)
    val result = AgentsInstructions.Result("<available_skills>\n" + "guidance 📝\n" * 1000, Chunk.empty)
    assertEquals(result.toJson.fromJson[AgentsInstructions.Result], Right(result))
  }

  test("manual Scalamode selector is optional, strict and outside persisted code-only input") {
    val message = Message(
      MessageData(
        agentId,
        None,
        Instant.EPOCH,
        Message.ToolCall(
          fmgp.yallmo.tool
            .FunctionCall(
              fmgp.yallmo.tool.FunctionCallId.unsafe("manual"),
              FunctionKey.scalamode,
              """{"code":"42"}""",
              workspace = WorkspaceContext.Here
            )
        )
      )
    )
    val legacy = AgentsInvoke.Params(agentId, message, agentId)
    val expected = s"""{"agentId":${agentId.toJson},"input":${message.toJson},"actingAgentId":${agentId.toJson}}"""
    assertEquals(legacy.toJson, expected)
    assertEquals(expected.fromJson[AgentsInvoke.Params], Right(legacy))
    assertEquals(ScalaExecutionEnvironment.JsNode.toJson, "\"js-node\"")
    assertEquals(ScalaExecutionEnvironment.Jvm.toJson, "\"jvm\"")
    for value <- List("js", "js-pure", "js-browser") do
      assert(
        value.toJson.fromJson[ScalaExecutionEnvironment].left.toOption.get.contains("jvm, js-node or jvm-unrestricted")
      )
    for mode <- ScalaExecutionEnvironment.values do {
      val params = legacy.copy(scalamodeExecution = Some(mode))
      assertEquals(params.toJson.fromJson[AgentsInvoke.Params], Right(params))
      assertEquals(params.toJson.fromJson[AgentsInvoke.Params].toOption.get.input, message)
    }
    for value <- List("\"js\"", "\"js-browser\"", "\"js-pure\"", "\"unknown\"", "{}", "42", "null") do
      assert((expected.dropRight(1) + s""", "scalamodeExecution":$value}""").fromJson[AgentsInvoke.Params].isLeft)
    assert(
      (expected.dropRight(1) + """, "scalamodeExecution":null}""")
        .fromJson[AgentsInvoke.Params]
        .left
        .toOption
        .get
        .contains("jvm, js-node or jvm-unrestricted")
    )
    assert((expected.dropRight(1) + """, "extra":true}""").fromJson[AgentsInvoke.Params].isLeft)
    assertEquals(
      ScalamodeCapabilities.Result(false, "not configured").toJson.fromJson[ScalamodeCapabilities.Result],
      Right(ScalamodeCapabilities.Result(false, "not configured"))
    )
    assertEquals(
      ScalamodeCapabilities.Result(true, "services preserved").toJson,
      """{"jsNodeAvailable":true,"reason":"services preserved"}"""
    )
    assert("""{"jsPureAvailable":true,"reason":"legacy"}""".fromJson[ScalamodeCapabilities.Result].isLeft)
  }

  test("event scopes are strict, default to all and carry observation provenance without message ownership") {
    val id = SessionId.unsafe("waiting")
    val params = EventsSubscribe.Params("nonce", SubscriptionScope.Session(id))
    assertWire(params, """{"nonce":"nonce","scope":{"kind":"session","sessionId":"waiting"}}""")
    assertEquals("""{"nonce":"old"}""".fromJson[EventsSubscribe.Params], Right(EventsSubscribe.Params("old")))
    List(
      """{"kind":"all","sessionId":"waiting"}""",
      """{"kind":"session"}""",
      """{"kind":"session","sessionId":"../private"}""",
      """{"kind":"session","sessionId":"waiting","extra":true}""",
      """{"kind":"other"}"""
    ).foreach(value => assert(value.fromJson[SubscriptionScope].isLeft))
    val origin = fmgp.yallmo.orchestration.EventOrigin(id, Some("turn"))
    val update = EventsUpdate.Params("s", "stream", "nonce", 1L, EventChange.Uncertain("op"), Some(origin))
    assertEquals(update.toJson.fromJson[EventsUpdate.Params], Right(update))
    val pending = EventPending("op", Chunk.empty, Some(origin))
    assertEquals(pending.toJson.fromJson[EventPending], Right(pending))
  }

  test("subscription listing codecs contain only descriptors and reject nonempty params") {
    assertWire(EventsSubscriptions.Params(), "{}")
    assert("""{"subscriptionId":"s"}""".fromJson[EventsSubscriptions.Params].isLeft)
    assert(Json.Obj("subscriptionId" -> Json.Str("s")).as[EventsSubscriptions.Params].isLeft)
    assertEquals(Json.Obj().as[EventsSubscriptions.Params], Right(EventsSubscriptions.Params()))
    val listed: EventsSubscriptions.Result = Chunk(
      EventsSubscriptions.Subscription("s", "stream", "nonce", SubscriptionScope.Session(sessionId), 42L)
    )
    assertWire(
      listed,
      s"""[{"subscriptionId":"s","streamId":"stream","nonce":"nonce","scope":{"kind":"session","sessionId":${sessionId.toJson}},"startSequence":42}]"""
    )
    assertEquals("[]".fromJson[EventsSubscriptions.Result], Right(Chunk.empty))
  }

  test("event subscription codecs preserve nonce, pending versus confirmed, revisions and strict params") {
    val session = EventSession(sessionId, Chunk(agentId), 1L, Some(head), 42L)
    val message = Message(MessageData(agentId, None, Instant.EPOCH, MessagePayload.User("hello")))
    val snapshot = MessageSnapshot.from(message)
    assertEquals(MessageSnapshot.from(EventMessage.from(message)), snapshot)
    val pending = EventPending("op", Chunk(snapshot))
    val baseline =
      EventsSubscribe.Result("subscription", "stream", "nonce", 40L, Chunk(snapshot), Chunk(session), Chunk(pending))
    assertEquals(baseline.toJson.fromJson[EventsSubscribe.Result], Right(baseline))
    val deferred = baseline.copy(messages = Seq.empty, historyDeferred = true, historyHeads = Seq(head))
    assertEquals(deferred.toJson.fromJson[EventsSubscribe.Result], Right(deferred))
    assertEquals(
      baseline.toJson.replace(",\"historyHeads\":[]", "").fromJson[EventsSubscribe.Result],
      Right(baseline)
    )
    assertWire(EventsSubscribe.Params("nonce"), """{"nonce":"nonce","scope":{"kind":"inventory"}}""")
    assertWire(EventsUnsubscribe.Params("subscription"), """{"subscriptionId":"subscription"}""")
    assert("""{"nonce":"n","history":[]}""".fromJson[EventsSubscribe.Params].isLeft)
    assert("""{"subscriptionId":"s","all":true}""".fromJson[EventsUnsubscribe.Params].isLeft)
    val changes = List[EventChange](
      EventChange.Pending("op", Chunk(snapshot)),
      EventChange.Confirmed("op", Chunk(snapshot), Chunk(session)),
      EventChange.Uncertain("op")
    )
    changes.zipWithIndex.foreach { (change, index) =>
      val params = EventsUpdate.Params("subscription", "stream", "nonce", 41L + index, change)
      val notification = JsonRpc.Notification(EventsUpdate.method, params)
      assertEquals(notification.toJson.fromJson[JsonRpc.Notification[EventsUpdate.Params]], Right(notification))
      assert(notification.toJson.contains("\"kind\""))
      assert(!notification.toJson.contains("\"id\":\"subscription\""))
    }
    assert("""{"kind":"stored","operationId":"op"}""".fromJson[EventChange].isLeft)
    assertEquals(EventsSubscribe.method, "events.subscribe")
    assertEquals(EventsUnsubscribe.method, "events.unsubscribe")
    assertEquals(EventsUpdate.method, "events.update")
    val unreadable = session.copy(head = None, error = Some("Session history unavailable"))
    assertEquals(unreadable.toJson.fromJson[EventSession], Right(unreadable))
  }

  test("branches.submit is strict, sessionless and round-trips distinct terminal outcomes") {
    val params = BranchesSubmit.Params(head, agentId, BranchesSubmit.Task("hello"), agentId)
    assertEquals(params.toJson.fromJson[BranchesSubmit.Params], Right(params))
    assertEquals(BranchesSubmit.method, "branches.submit")
    assert(!params.toJson.contains("session"))
    val extra = params.toJson.dropRight(1) + ",\"history\":[]}"
    assert(extra.fromJson[BranchesSubmit.Params].isLeft)
    assert(
      params.toJson
        .replace("\"prompt\":\"hello\"", "\"prompt\":\"hello\",\"executable\":true")
        .fromJson[BranchesSubmit.Params]
        .isLeft
    )
    assert(params.toJson.replace(MessageId.value(head), "bad-id").fromJson[BranchesSubmit.Params].isLeft)
    val success: BranchOutcome = BranchOutcome.Succeeded(head, head, head, AgentResult(agentId, "done"), Chunk.empty)
    val failure: BranchOutcome = BranchOutcome.Failed(
      head,
      PromptAcceptance.Unknown,
      Some(head),
      None,
      Chunk.empty,
      ApplicationError("execution_unknown", "Inspect saved messages")
    )
    List(success, failure).foreach(value => assertEquals(value.toJson.fromJson[BranchOutcome], Right(value)))
    assert(!success.toJson.contains("session"))
    assert(!failure.toJson.contains("session"))
  }

  test("provider login uses named parameters and exposes no credential fields") {
    assertWire(ProvidersLoginStart.Params("account"), """{"providerId":"account"}""")
    assertWire(
      ProvidersLoginComplete.Params("attempt", "private-callback"),
      """{"attemptId":"attempt","redirectUrl":"private-callback"}"""
    )
    assertWire(ProvidersLoginCancel.Params("attempt"), """{"attemptId":"attempt"}""")
    assertWire(ProvidersLoginComplete.Result(true), """{"restartRequired":true}""")
    assertWire(
      ProviderSummary("account", ProviderKind.ChatGPT, ProviderCredentialStatus.LoggedOut),
      """{"id":"account","providerType":"ChatGPT","credentials":"logged-out"}"""
    )
    assert(!ProvidersLoginComplete.Params("attempt", "private-callback").toString.contains("private-callback"))
    assert(!ProvidersLoginStart.Result("attempt", "private-url", 1L).toString.contains("private-url"))
    assert("{}".fromJson[ProvidersLoginComplete.Params].isLeft)
  }

  test("blobs.upload explicit command/result goldens and round trips") {
    val commands: List[(BlobsUpload.Params, String)] = List(
      BlobsUpload.Params.Begin(blobId, 3) -> s"""{"command":"begin","blobId":"${blobId.value}","totalBytes":3}""",
      BlobsUpload.Params.Append(
        blobId,
        0,
        "AQID"
      ) -> s"""{"command":"append","blobId":"${blobId.value}","offset":0,"dataBase64":"AQID"}""",
      BlobsUpload.Params.Complete(blobId) -> s"""{"command":"complete","blobId":"${blobId.value}"}""",
      BlobsUpload.Params.Abort(blobId) -> s"""{"command":"abort","blobId":"${blobId.value}"}"""
    )
    commands.foreach { case (value, json) => assertWire[BlobsUpload.Params](value, json) }
    val results: List[(BlobsUpload.Result, String)] = List(
      BlobsUpload.Result.Begun(blobId) -> s"""{"status":"begun","blobId":"${blobId.value}"}""",
      BlobsUpload.Result
        .Appended(blobId, 3) -> s"""{"status":"appended","blobId":"${blobId.value}","nextOffset":3}""",
      BlobsUpload.Result.Completed(blobId) -> s"""{"status":"completed","blobId":"${blobId.value}"}""",
      BlobsUpload.Result.Aborted(blobId) -> s"""{"status":"aborted","blobId":"${blobId.value}"}"""
    )
    results.foreach { case (value, json) => assertWire[BlobsUpload.Result](value, json) }
    assert(!commands(1)._1.toString.contains("AQID"))
  }

  test("blobs.upload rejects missing/unknown discriminator, malformed blob IDs and incomplete shapes") {
    List(
      """{}""",
      """{"command":"unknown"}""",
      """{"command":"begin","blobId":"bad","totalBytes":3}""",
      s"""{"command":"begin","blobId":"${blobId.value}"}""",
      """{"command":"append","blobId":"BAD","offset":0,"dataBase64":"AQID"}""",
      s"""{"command":"append","blobId":"${blobId.value}","offset":0}""",
      """{"command":"complete","blobId":null}""",
      """{"command":"abort"}"""
    ).foreach(json => assert(json.fromJson[BlobsUpload.Params].isLeft, json))
  }

  test("initialize is an ordinary JSON-RPC request with typed named params") {
    val request = JsonRpc.Request(Json.Str("r1"), Initialize.method, Initialize.Params("repl"))
    assertWire(
      request,
      """{"id":"r1","method":"initialize","params":{"clientName":"repl"},"jsonrpc":"2.0"}"""
    )
  }

  test("initialize optional human label roundtrips and absent/null fields preserve anonymous clients") {
    assertWire(
      Initialize.Params("repl", Some(agentId).map(id => UserId(AgentId.value(id).stripPrefix("user-")))),
      """{"clientName":"repl","userId":"agent1"}"""
    )
    assertEquals(
      """{"clientName":"browser"}""".fromJson[Initialize.Params],
      Right(Initialize.Params("browser"))
    )
    assertEquals(
      """{"clientName":"browser","userId":null}""".fromJson[Initialize.Params],
      Right(Initialize.Params("browser"))
    )
    assert("""{"clientName":"repl","userId":" "}""".fromJson[Initialize.Params].isLeft)
  }

  test(
    "Sessions retains the inventory wire kind as the safe default scope and metadata replies cannot contain transcripts"
  ) {
    assertWire[SubscriptionScope](SubscriptionScope.Sessions(), """{"kind":"inventory"}""")
    assertEquals(SubscriptionScope.Sessions().domain, fmgp.yallmo.orchestration.EventScope.Sessions)
    assertEquals(
      """{"nonce":"default"}""".fromJson[EventsSubscribe.Params],
      Right(EventsSubscribe.Params("default", SubscriptionScope.Sessions()))
    )
    assertWire(EventsSubscribe.Params("inventory"), """{"nonce":"inventory","scope":{"kind":"inventory"}}""")
    assertWire(EventsSubscribe.Params("graph", SubscriptionScope.All()), """{"nonce":"graph","scope":{"kind":"all"}}""")
    assert("""{"kind":"inventory","sessionId":"s1"}""".fromJson[SubscriptionScope].isLeft)
    val state = SessionState(sessionId, List(agentId), 10000L, Some(head))
    assertWire(
      state,
      s"""{"id":"s1","agentIds":["agent1"],"messageCount":10000,"head":"${MessageId.value(
          head
        )}","canContinue":false}"""
    )
    assert(!state.toJson.contains("messages"))
    assertWire(SessionsState.Params(sessionId), """{"sessionId":"s1"}""")
    val page = MessagesAncestors.Result(Chunk.empty, Some(head))
    assertEquals(page.toJson.fromJson[MessagesAncestors.Result], Right(page))
    assert("""{"head":"bad","all":true}""".fromJson[MessagesAncestors.Params].isLeft)
  }

  test("parameterless queries use an empty object, not an invented tagged command") {
    val request = JsonRpc.Request(Json.Str("r2"), SessionsList.method, Empty())
    assertWire(request, """{"id":"r2","method":"sessions.list","params":{},"jsonrpc":"2.0"}""")
    assert(!request.toJson.contains("SessionsList"))
  }

  test("agents.invoke reuses full Message input/output without session fields") {
    val input = Message(MessageData(AgentId("human"), None, Instant.EPOCH, Message.User("hello")))
    val output = Message(MessageData(agentId, Some(input.id), Instant.EPOCH, Message.Assistant("answer")))
    val params = AgentsInvoke.Params(agentId, input, input.agentId)
    assertWire(
      JsonRpc.Request(Json.Str("invoke"), AgentsInvoke.method, params),
      s"""{"id":"invoke","method":"agents.invoke","params":{"agentId":"agent1","input":${input.toJson},"actingAgentId":"human"},"jsonrpc":"2.0"}"""
    )
    assertWire(
      JsonRpc.Success[AgentsInvoke.Result](Json.Str("invoke"), output),
      s"""{"id":"invoke","result":${output.toJson},"jsonrpc":"2.0"}"""
    )
    val audio = Message(input.data.copy(payload = MessagePayload.AudioAttachment(blobId, AudioFormat.Wav)))
    assertEquals(
      AgentsInvoke.Params(agentId, audio, audio.agentId).toJson.fromJson[AgentsInvoke.Params],
      Right(AgentsInvoke.Params(agentId, audio, audio.agentId))
    )
    assert(!params.toJson.contains("sessionId"))
  }

  test("agents.invoke rejects legacy/session controls, missing input and mismatched message hashes") {
    val input = Message(MessageData(AgentId("human"), None, Instant.EPOCH, Message.User("hello")))
    val params = AgentsInvoke.Params(agentId, input, input.agentId)
    List("\"sessionId\":\"s1\"", "\"expectedHead\":null", "\"resetContinuation\":false").foreach { extra =>
      val json = params.toJson.dropRight(1) + "," + extra + "}"
      assert(json.fromJson[AgentsInvoke.Params].isLeft)
    }
    assert("""{"agentId":"agent1"}""".fromJson[AgentsInvoke.Params].isLeft)
    assert(params.copy(input = input.copy(id = head)).toJson.fromJson[AgentsInvoke.Params].isLeft)
  }

  test("turn.generate is strict about stored context, selection and server allocation") {
    val params = TurnGenerate.Params(sessionId, TurnGenerate.Mode.Continue, head, agentId, AgentId("user-human"))
    assertWire(
      JsonRpc.Request(Json.Str("g"), TurnGenerate.method, params),
      s"""{"id":"g","method":"turn.generate","params":{"source":"s1","mode":{"kind":"continue"},"expectedHead":"${MessageId
          .value(head)}","agentId":"agent1","actingAgentId":"user-human"},"jsonrpc":"2.0"}"""
    )
    val regenerate =
      params.copy(mode = TurnGenerate.Mode.Regenerate(head), recoveryId = Some("00000000-0000-0000-0000-000000000001"))
    assertEquals(regenerate.toJson.fromJson[TurnGenerate.Params], Right(regenerate))
    assert(regenerate.toJson.contains(s""""mode":{"kind":"regenerate","answerId":"${MessageId.value(head)}"}"""))
    for invalid <- List(
        params.toJson.replace("expectedHead", "stale"),
        params.toJson.replace("continue", "regenerate"),
        params.toJson.replace("continue", "retry"),
        regenerate.toJson.replace("regenerate", "continue"),
        regenerate.toJson.replace("\"kind\"", "\"destination\":\"named\",\"kind\""),
        params.toJson.replace("\"source\"", "\"prompt\":\"untrusted\",\"source\"")
      )
    do assert(invalid.fromJson[TurnGenerate.Params].isLeft, invalid)
    val state = SessionState(sessionId, List(agentId), 1L, Some(head))
    val outcomes: List[GenerationOutcome] = List(
      GenerationOutcome.Succeeded(state, AgentResult(agentId, "answer")),
      GenerationOutcome.Failed(Some(state), ApplicationError("execution_failed", "Generation failed"))
    )
    for outcome <- outcomes do {
      assertEquals(outcome.toJson.fromJson[GenerationOutcome], Right(outcome))
      assert(!outcome.toJson.contains("acceptance"))
    }
    assertWire[TurnRecover.Result](
      TurnRecover.Result.Failed(Some(sessionId)),
      """{"status":"failed","sessionId":"s1"}"""
    )
    assertWire[TurnRecover.Result](TurnRecover.Result.Succeeded(), """{"status":"succeeded"}""")
  }

  test(
    "stored-context eligibility and optional assistant phases survive snapshots and events, defaulting safe for legacy data"
  ) {
    val prompt = Message(MessageData(agentId, None, Instant.EPOCH, MessagePayload.User("question")))
    val session = Session(sessionId, List(agentId), List(prompt))
    val snapshot = SessionSnapshot.from(session)
    val event = EventSession.from(session, 1L)
    assert(snapshot.canContinue && event.canContinue && SessionState.from(session).canContinue)
    assertEquals(SessionState.from(snapshot), SessionState.from(session))
    assertEquals(event.toJson.fromJson[EventSession], Right(event))
    assertEquals(
      event.toJson.replace(",\"canContinue\":true", "").fromJson[EventSession].map(_.canContinue),
      Right(false)
    )
    assertEquals(
      snapshot.toJson.replace(",\"canContinue\":true", "").fromJson[SessionSnapshot].map(_.canContinue),
      Right(false)
    )
    val answer = Message(MessageData(agentId, Some(prompt.id), Instant.EPOCH, MessagePayload.Assistant("answer")))
    val legacy = MessageSnapshot.from(answer)
    assert(!legacy.toJson.contains("phase"))
    assertEquals(legacy.toJson.fromJson[MessageSnapshot].map(_.phase), Right(None))
    AssistantPhase.values.foreach { phase =>
      val phased = Message(answer.data.copy(payload = MessagePayload.Assistant("answer", Some(phase))))
      val header = MessageSnapshot.from(EventMessage.from(phased))
      assertEquals(header.phase, Some(phase))
      assertEquals(phase.toJson, s"\"$phase\"")
      assertEquals(header, MessageSnapshot.from(phased))
      assertEquals(header.toJson.fromJson[MessageSnapshot], Right(header))
      assertEquals(MessageSnapshot.from(EventMessage.from(prompt).copy(phase = Some(phase))).phase, None)
      assert(!EventSession.from(session.copy(messages = List(prompt, phased)), 2L).canContinue)
    }
  }

  test("tool recovery is head-bound, safe for deferred history and distinguishes blocked paths") {
    import fmgp.yallmo.tool.{FunctionCall, FunctionCallId}
    val call = FunctionCall(
      FunctionCallId.unsafe("gap"),
      FunctionKey.unsafe("bash"),
      "PRIVATE",
      workspace = WorkspaceContext.Here
    )
    def history(payloads: MessagePayload*) = Session(
      sessionId,
      List(agentId),
      payloads.foldLeft(List.empty[Message]) { (messages, payload) =>
        messages :+ Message(MessageData(agentId, messages.lastOption.map(_.id), Instant.EPOCH, payload))
      }
    )
    val request = MessagePayload.ToolCall(call)
    val prompt = MessagePayload.User("PRIVATE prompt")
    val session = history(prompt, MessagePayload.Workspace(WorkspaceContext.Local("/project")), request, prompt)
    val messages = session.messages
    val observed = messages.last.id
    val snapshot = SessionSnapshot.from(session)
    val missing = MissingToolCall(messages(2).id, call.id, call.name)
    val rewind = ToolRecovery.Rewind(observed, messages(1).id, messages.head.id, Seq(missing), 2)
    assertEquals(snapshot.toolRecovery, Some(rewind))
    assert(!snapshot.canContinue)
    val deferred = snapshot.copy(messages = Seq.empty, historyHead = Some(observed))
    assert(!deferred.toJson.contains("PRIVATE"))
    assertEquals(deferred.toJson.fromJson[SessionSnapshot], Right(deferred))
    assertEquals(SessionState.from(snapshot), SessionState.from(session))
    val confirm = SessionsMoveHead.Params(sessionId, Some(observed), rewind.targetHead, Some(true))
    assertEquals(confirm.toJson.fromJson[SessionsMoveHead.Params], Right(confirm))
    val noPoint = SessionState.from(history(request))
    val invalid = SessionState.from(history(prompt, request, request))
    val active = SessionState.from(session, active = true)
    assert(noPoint.toolRecovery.exists(_.isInstanceOf[ToolRecovery.NoPoint]))
    assertEquals(invalid.toolRecovery, Some(ToolRecovery.Invalid(invalid.head.get)))
    assertEquals(active.toolRecovery, Some(ToolRecovery.Active(observed)))
    List(noPoint, invalid, active, SessionState.from(session)).foreach { state =>
      assertEquals(state.toJson.fromJson[SessionState], Right(state))
      assert(!state.toJson.contains("PRIVATE"))
    }
  }

  test("turn.submit uses an optional expected-head message ID") {
    val params =
      TurnSubmit.Params(TurnSubmit.Target.Existing(sessionId), agentId, AgentTask("Hello"), AgentId("user-human"))
    assertWire(
      JsonRpc.Request(Json.Str("r3"), TurnSubmit.method, params),
      """{"id":"r3","method":"turn.submit","params":{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human","resetContinuation":false},"jsonrpc":"2.0"}"""
    )
    assertWire(
      params.copy(expectedHead = Some(head)),
      s"""{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human","expectedHead":"${MessageId
          .value(head)}","resetContinuation":false}"""
    )
    assertEquals(
      """{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human"}"""
        .fromJson[TurnSubmit.Params],
      Right(params)
    )
    assertEquals(
      """{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human","expectedHead":null}"""
        .fromJson[TurnSubmit.Params],
      Right(params)
    )
  }

  test("turn.submit resetContinuation is an explicit boolean defaulting to false") {
    assertWire(
      TurnSubmit.Params(
        TurnSubmit.Target.Existing(sessionId),
        agentId,
        AgentTask("Hello"),
        AgentId("user-human"),
        resetContinuation = true
      ),
      """{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human","resetContinuation":true}"""
    )
  }

  test("sessions.fork uses the same optional head precondition and only names a source session") {
    assertWire(SessionsFork.Params(sessionId), """{"sourceSessionId":"s1"}""")
    assertWire(
      SessionsFork.Params(sessionId, Some(SessionId.unsafe("fork")), Some(head)),
      s"""{"sourceSessionId":"s1","name":"fork","expectedHead":"${MessageId.value(head)}"}"""
    )
    assertEquals(
      """{"sourceSessionId":"s1","expectedHead":null}""".fromJson[SessionsFork.Params],
      Right(SessionsFork.Params(sessionId))
    )
  }

  test("notifications have no ID and use the same concrete derived envelope") {
    assertWire(
      JsonRpc.Notification(TurnStarted.method, TurnStarted.Params(Json.Str("r3"), "c1", "run1", sessionId)),
      """{"method":"turn.started","params":{"turnId":"r3","commandId":"c1","runId":"run1","sessionId":"s1"},"jsonrpc":"2.0"}"""
    )
    assertWire(
      JsonRpc.Notification(TurnProgress.method, TurnProgress.Params("run1", "Working")),
      """{"method":"turn.progress","params":{"runId":"run1","text":"Working"},"jsonrpc":"2.0"}"""
    )
  }

  test("successful turn outcomes have an explicit application discriminator inside result only") {
    val message =
      Message(MessageData(agentId, Some(head), Instant.parse("2026-10-23T12:00:00Z"), MessagePayload.Assistant("Hi")))
    val outcome: TurnOutcome = TurnOutcome.Succeeded(
      SessionState.from(SessionSnapshot(sessionId, Chunk(agentId), Chunk(MessageSnapshot.from(message)))),
      AgentResult(agentId, "Hi")
    )
    val encoded = JsonRpc.Success(Json.Str("r3"), outcome).toJson
    val decoded = encoded.fromJson[JsonRpc.Success[TurnOutcome]].fold(fail(_), identity)
    assertEquals(decoded.result, outcome)
    assert(encoded.contains("\"status\":\"succeeded\""))
    assert(!encoded.contains("Succeeded"))
    assert(!encoded.contains("\"error\":"))
    assertEquals(
      encoded,
      s"""{"id":"r3","result":{"status":"succeeded","session":{"id":"s1","agentIds":["agent1"],"messageCount":1,"head":"${MessageId
          .value(message.id)}","canContinue":false},"result":{"agentId":"agent1","text":"Hi"}},"jsonrpc":"2.0"}"""
    )
    assert(!encoded.contains("\"messages\""))
    assert(!encoded.contains("newMessages"))
    assert(!encoded.contains("runId"))
    assert(!encoded.contains("commandId"))
  }

  test("terminal failures encode sanitized acceptance and omit absent snapshots") {
    List(
      PromptAcceptance.NotAccepted -> "notAccepted",
      PromptAcceptance.Accepted -> "accepted",
      PromptAcceptance.Unknown -> "unknown"
    ).foreach { case (acceptance, wireValue) =>
      val outcome: TurnOutcome = TurnOutcome.Failed(
        acceptance,
        None,
        ApplicationError("execution_failed", "Execution failed")
      )
      assertWire(
        outcome,
        s"""{"status":"failed","acceptance":"$wireValue","error":{"code":"execution_failed","message":"Execution failed"}}"""
      )
      val withSnapshot: TurnOutcome = TurnOutcome.Failed(
        acceptance,
        Some(SessionSnapshot(sessionId, Chunk(agentId), Chunk.empty)).map(SessionState.from),
        ApplicationError("execution_failed", "Execution failed")
      )
      assertEquals(withSnapshot.toJson.fromJson[TurnOutcome], Right(withSnapshot))
    }
  }

  test("pre-execution rejection uses a JSON-RPC error, not TurnOutcome") {
    assertWire(
      JsonRpc.Failure(Json.Null, JsonRpc.Error.ParseError),
      """{"id":null,"error":{"code":-32700,"message":"Parse error"},"jsonrpc":"2.0"}"""
    )
    val details = ApplicationError("head_conflict", "Session head changed").toJsonAST.fold(fail(_), identity)
    assertWire(
      JsonRpc.Failure(Json.Str("r3"), JsonRpc.Error(ErrorCode.Conflict, "Conflict", Some(details))),
      """{"id":"r3","error":{"code":-32005,"message":"Conflict","data":{"code":"head_conflict","message":"Session head changed"}},"jsonrpc":"2.0"}"""
    )
    val expired = ApplicationError("command_details_expired", "Use commands.get for the retained run ID").toJsonAST
      .fold(fail(_), identity)
    assertWire(
      JsonRpc.Failure(Json.Str("r5"), JsonRpc.Error(ErrorCode.Conflict, "Conflict", Some(expired))),
      """{"id":"r5","error":{"code":-32005,"message":"Conflict","data":{"code":"command_details_expired","message":"Use commands.get for the retained run ID"}},"jsonrpc":"2.0"}"""
    )
  }

  test("explicit null results and null/numeric IDs survive derived codecs") {
    assertWire(
      JsonRpc.Success(Json.Null, Json.Null),
      """{"id":null,"result":null,"jsonrpc":"2.0"}"""
    )
    assertWire(
      JsonRpc.Success(Json.Num(BigDecimal("12345678901234567890").bigDecimal), Json.Null),
      """{"id":12345678901234567890,"result":null,"jsonrpc":"2.0"}"""
    )
    assertWire(
      JsonRpc.Success[Option[String]](Json.Str("r1"), None),
      """{"id":"r1","result":null,"jsonrpc":"2.0"}"""
    )
  }

  test("read and administrative operation params are concrete derived DTOs") {
    assertWire(SessionsGet.Params(sessionId), """{"sessionId":"s1"}""")
    assertWire(
      SessionsFork.Params(sessionId, Some(SessionId.unsafe("fork"))),
      """{"sourceSessionId":"s1","name":"fork"}"""
    )
    assertWire(ToolsList.Params(agentId), """{"agentId":"agent1"}""")
    assertWire(RunsGet.Params("run1"), """{"runId":"run1"}""")
    assertWire(RunsCancel.Result("run1", true), """{"runId":"run1","requested":true}""")
    assertWire(RunsCancel.Result("run1", false), """{"runId":"run1","requested":false}""")
    assertWire(
      DiagnosticsMessage.Params(sessionId, head),
      s"""{"sessionId":"s1","messageId":"${MessageId.value(head)}"}"""
    )
    val session = Session(sessionId, Chunk(AgentId("human")), Chunk.empty)
    assertWire(SessionSnapshot.from(session), """{"id":"s1","agentIds":["human"],"messages":[],"canContinue":false}""")
  }

  test("public session snapshots and canonical events preserve optional metadata and info") {
    val now = Instant.parse("2026-01-02T03:04:05Z")
    val session = Session(
      sessionId,
      Seq(agentId),
      Seq.empty,
      Some(SessionMetadata(createdAt = Some(now), updatedAt = Some(now), revision = 3L)),
      Some(
        SessionInfo(
          title = Some("Title"),
          parentSessionId = Some(SessionId.unsafe("parent")),
          goals = Some("Goals"),
          status = Some("Ready")
        )
      )
    )
    val snapshot = SessionSnapshot.from(session)
    assertEquals(snapshot.meta, session.meta)
    assertEquals(snapshot.info, session.info)
    assertEquals(snapshot.toJson.fromJson[SessionSnapshot], Right(snapshot))
    val event = EventSession.from(session, 42L)
    assertEquals(event.meta, session.meta)
    assertEquals(event.info, session.info)
    assertEquals(event.revision, 42L)
    assertEquals(event.meta.map(_.revision), Some(3L))
    assertEquals(event.toJson.fromJson[EventSession], Right(event))
    assertEquals("""{"id":"s1","agentIds":[],"messages":[]}""".fromJson[SessionSnapshot].map(_.meta), Right(None))
  }

  test("diagnostics.request accepts a session ID and returns an optional document, never a file path") {
    assertWire(
      JsonRpc.Request(Json.Str("debug"), DiagnosticsRequest.method, DiagnosticsRequest.Params(sessionId)),
      """{"id":"debug","method":"diagnostics.request","params":{"sessionId":"s1"},"jsonrpc":"2.0"}"""
    )
    assertWire(DiagnosticsRequest.Result(None), "{}")
    assertWire(
      DiagnosticsRequest.Result(Some(Json.Obj("turnId" -> Json.Str("turn"), "payload" -> Json.Obj()))),
      """{"providerRequest":{"turnId":"turn","payload":{}}}"""
    )
    assert("""{"sessionId":"../file"}""".fromJson[DiagnosticsRequest.Params].isLeft)
    assert("{}".fromJson[DiagnosticsRequest.Params].isLeft)
  }

  test("blob reads are bounded named requests and base64 chunk results") {
    assertWire(
      BlobsRead.Params(blobId, 0),
      s"""{"blobId":"${blobId.value}","offset":0,"maxBytes":65536}"""
    )
    assertWire(
      BlobsRead.Result(blobId, 0, "AAH/", 3, true),
      s"""{"blobId":"${blobId.value}","offset":0,"dataBase64":"AAH/","totalBytes":3,"eof":true}"""
    )
  }

  test("roles, disabled run states and supported methods are plain JSON values") {
    assertWire[Role](Role.Viewer, "\"viewer\"")
    assertWire[Role](Role.Operator, "\"operator\"")
    assertWire[RunStatus](RunStatus.Running, "\"running\"")
    assertWire(
      Initialize.Result(
        "instance1",
        Identity(UserId("human"), Role.Operator, Chunk(AgentId("human"), UserId.websiteAgent(UserId("human")))),
        List(SessionsList.method),
        Nil,
        MaxBlobChunkBytes
      ),
      """{"serverInstanceId":"instance1","identity":{"id":"human","role":"operator","agentIds":["human","web-user-human"],"admin":false},"methods":["sessions.list"],"notifications":[],"maxBlobChunkBytes":65536,"streamingTranscribers":[],"speech":[]}"""
    )
  }

  test("Identity legacy codecs default admin to false and retain backend-derived admin true") {
    val legacy = """{"id":"Alice","role":"operator","agentIds":[]}"""
    val ordinary = Identity(UserId("Alice"), Role.Operator, Chunk.empty)
    assertEquals(legacy.fromJson[Identity], Right(ordinary))
    assertEquals(legacy.fromJson[Json].flatMap(_.as[Identity]), Right(ordinary))
    assert(!ordinary.admin)
    assertWire(ordinary.copy(admin = true), """{"id":"Alice","role":"operator","agentIds":[],"admin":true}""")
  }

  test("initialize advertises configured assistant IDs without exposing private config") {
    val viewer = Initialize.Result(
      "instance1",
      Identity(
        UserId(AgentId.value(agentId).stripPrefix("user-")),
        Role.Viewer,
        Chunk(agentId, UserId.websiteAgent(UserId(AgentId.value(agentId).stripPrefix("user-"))))
      ),
      Nil,
      Nil,
      MaxBlobChunkBytes
    )
    assert(!viewer.toJson.contains("configuredAgentIds"))
    val capable = viewer.copy(configuredAgentIds = Some(Chunk(agentId)))
    assertWire(
      capable,
      """{"serverInstanceId":"instance1","identity":{"id":"agent1","role":"viewer","agentIds":["agent1","web-user-agent1"],"admin":false},"methods":[],"notifications":[],"maxBlobChunkBytes":65536,"configuredAgentIds":["agent1"],"streamingTranscribers":[],"speech":[]}"""
    )
    assertEquals(viewer.toJson.fromJson[Initialize.Result], Right(viewer))
    assertEquals(viewer.defaultAgentId, None)
    assertEquals(viewer.defaultTTS, None)
    assertWire(SpeechDefault(None, autoRead = true), """{"autoRead":true}""")
    assertWire(SpeechDefault(Some("local"), autoRead = false), """{"voiceId":"local","autoRead":false}""")
    val preferred = capable.copy(defaultAgentId = Some(agentId))
    assertEquals(preferred.toJson.fromJson[Initialize.Result], Right(preferred))
    assert(preferred.toJson.contains(s"\"defaultAgentId\":\"${AgentId.value(agentId)}\""))
  }

  test("disabled commands.get draft retains codec compatibility but is not activated") {
    assertWire(
      JsonRpc.Request(Json.Str("r4"), CommandsGet.method, CommandsGet.Params("c1")),
      """{"id":"r4","method":"commands.get","params":{"commandId":"c1"},"jsonrpc":"2.0"}"""
    )
    val running = RunsGet.Result("run1", "c1", sessionId, agentId, RunStatus.Running, None)
    assertWire(
      JsonRpc.Success(Json.Str("r4"), CommandsGet.Result("run1", Some(running))),
      """{"id":"r4","result":{"runId":"run1","run":{"runId":"run1","commandId":"c1","sessionId":"s1","agentId":"agent1","status":"running"}},"jsonrpc":"2.0"}"""
    )
    assertWire(
      JsonRpc.Success(Json.Str("r4"), CommandsGet.Result("run1", None)),
      """{"id":"r4","result":{"runId":"run1"},"jsonrpc":"2.0"}"""
    )
    val outcome: TurnOutcome =
      TurnOutcome.Failed(PromptAcceptance.Unknown, None, ApplicationError("execution_unknown", "Unknown"))
    val terminal = running.copy(status = RunStatus.Cancelled, outcome = Some(outcome))
    val result = CommandsGet.Result("run1", Some(terminal))
    assertEquals(result.toJson.fromJson[CommandsGet.Result], Right(result))
  }

  test("heterogeneous batches use ordinary JSON arrays without another document abstraction") {
    val first = JsonRpc.Request(Json.Str("r1"), SessionsList.method, Empty()).toJsonAST.fold(fail(_), identity)
    val second = JsonRpc.Request(Json.Str("r2"), AgentsList.method, Empty()).toJsonAST.fold(fail(_), identity)
    assertWire(List(first, second), s"[${first.toJson},${second.toJson}]")
  }

  test("session summaries round-trip metadata and info while accepting legacy inventory") {
    val summary = SessionSummary(
      sessionId,
      2L,
      List(agentId),
      Some(SessionMetadata(createdAt = Some(Instant.EPOCH), updatedAt = Some(Instant.EPOCH.plusSeconds(1)))),
      Some(SessionInfo(title = Some("Research")))
    )
    assertEquals(summary.toJson.fromJson[SessionSummary], Right(summary))
    assertEquals(
      """{"id":"s1","messageCount":2,"agentIds":["agent1"]}""".fromJson[SessionSummary],
      Right(SessionSummary(sessionId, 2L, List(agentId)))
    )
  }

  test("session summaries, agent IDs, blob IDs, tasks and results reuse domain types and codecs") {
    val sessions: SessionsList.Result = Chunk(SessionSummary(sessionId, 2, Chunk(agentId)))
    val agents: AgentsList.Result = Chunk(agentId)
    val blobs: BlobsList.Result = Chunk(blobId)
    assertWire(sessions, """[{"id":"s1","messageCount":2,"agentIds":["agent1"]}]""")
    assertWire(agents, """["agent1"]""")
    assertWire(blobs, s"""["${blobId.value}"]""")
    assertWire(AgentTask("Hello"), """{"prompt":"Hello"}""")
    assertWire(AgentResult(agentId, "Hi"), """{"agentId":"agent1","text":"Hi"}""")
  }

  test("tool groups retain keys and reuse FunctionToolDefinition and its existing JsonSchema model") {
    val tools: ToolsList.Result = Chunk(
      ToolsList.Tool(
        ToolKey.unsafe("files"),
        Chunk(
          FunctionToolDefinition(
            FunctionKey.unsafe("inspect"),
            "Read",
            JsonSchema.ObjectSchema(
              Map("path" -> JsonSchema.StringSchema()),
              Set("path")
            )
          )
        )
      )
    )
    assertWire(
      tools,
      """[{"name":"files","functions":[{"name":"inspect","description":"Read","inputSchema":{"properties":{"path":{"StringSchema":{"allowedValues":[]}}},"required":["path"],"additionalProperties":false}}]}]"""
    )
    val schema: JsonSchema = JsonSchema.ArraySchema(JsonSchema.IntegerSchema(Some("index")))
    assertEquals(schema.toJson.fromJson[JsonSchema], Right(schema))
  }

  test("tool inspection round-trips optional Scalamode APIs without changing ordinary function JSON") {
    val source = "trait Reads { def readFile(path: String): zio.IO[ReadToolError, String] }"
    val api = ScalamodeApi(
      "def api: Unit",
      List(
        ScalamodeServiceApi("reads", List("example.Reads"), "Selected reads", Some(source)),
        ScalamodeServiceApi("math", List("example.Math", "example.Text"), "Custom helpers")
      )
    )
    val definition = FunctionToolDefinition(FunctionKey.scalamode, "Scala", scalamode = Some(api))
    val tools: ToolsList.Result = Chunk(ToolsList.Tool(ToolKey.Scalamode, Chunk(definition)))
    assertEquals(tools.toJson.fromJson[ToolsList.Result], Right(tools))
    assertEquals(
      tools.toJson.fromJson[ToolsList.Result].map(_.head.functions.head.scalamode.get.services.size),
      Right(2)
    )
    assert(definition.toJson.contains("scalamode"))
    assert(!definition.copy(scalamode = None).toJson.contains("\"scalamode\":"))
  }

  test("tool inspection keeps declared membership and sorts tool and function keys") {
    val first = FunctionToolDefinition(FunctionKey.unsafe("a"), "First")
    val last = FunctionToolDefinition(FunctionKey.unsafe("z"), "Last")
    val tools = ToolsList.from(
      Chunk(
        ToolDefinition(ToolKey.unsafe("z-tool"), Set(first)),
        ToolDefinition(ToolKey.unsafe("a-tool"), Set(last, first))
      )
    )
    assertEquals(tools.map(_.name.value), Chunk("a-tool", "z-tool"))
    assertEquals(tools.head.functions.map(_.name.value), Chunk("a", "z"))
    assertEquals(tools.last.functions, Chunk(first))
    assertEquals(tools.toJson.fromJson[ToolsList.Result], Right(tools))
  }

  test("domain ID validation applies to protocol params without duplicate validation logic") {
    assert("""{"sessionId":"../private"}""".fromJson[SessionsGet.Params].isLeft)
    assert("""{"agentId":" "}""".fromJson[ToolsList.Params].isLeft)
    assert("""{"blobId":"not-a-uuid","offset":0}""".fromJson[BlobsRead.Params].isLeft)
    assert("""{"sessionId":"s1","messageId":"sha256:bad"}""".fromJson[DiagnosticsMessage.Params].isLeft)
    assert("""{"kind":"new","name":"../private"}""".fromJson[TurnSubmit.Target].isLeft)
    assert("""{"sourceSessionId":"s1","expectedHead":"sha256:bad"}""".fromJson[SessionsFork.Params].isLeft)
    assert("""{"sourceSessionId":"s1","expectedHead":{"kind":"empty"}}""".fromJson[SessionsFork.Params].isLeft)
    assert(
      """{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human","expectedHead":"sha256:bad"}"""
        .fromJson[TurnSubmit.Params]
        .isLeft
    )
    assert(
      """{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human","expectedHead":{"kind":"empty"}}"""
        .fromJson[TurnSubmit.Params]
        .isLeft
    )
    assert("\"maybe\"".fromJson[PromptAcceptance].isLeft)
    assert(
      """{"agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human"}"""
        .fromJson[TurnSubmit.Params]
        .isLeft
    )
  }

  test("messages.page codecs preserve nanosecond cursors and unloaded parent IDs in headers") {
    val timestamp = Instant.parse("2026-10-23T12:00:00.123456789Z")
    val message = Message(MessageData(agentId, Some(head), timestamp, MessagePayload.User("not delivered")))
    val header = MessageSnapshot.from(message)
    val cursor = MessagesPage.Cursor(timestamp, message.id)
    val params = MessagesPage.Params(before = Some(cursor), limit = 1)
    val result = MessagesPage.Result(Chunk(header), Some(cursor))

    assertEquals("{}".fromJson[MessagesPage.Params], Right(MessagesPage.Params(None, 32)))
    assertEquals(params.toJson.fromJson[MessagesPage.Params], Right(params))
    assertEquals(result.toJson.fromJson[MessagesPage.Result], Right(result))
    assertEquals(header.parentId, Some(head))
    assertEquals(header.content, None)
    assert(!result.toJson.contains("\"content\""))
  }

  test("header omission is distinct from a loaded empty public body; content chunks are not snapshots") {
    val message = Message(MessageData(agentId, None, Instant.EPOCH, MessagePayload.User("")))
    val header = MessageSnapshot.from(message)
    val empty = MessageSnapshot.complete(message)
    assertEquals(header.content, None)
    assertEquals(empty.content, Some(""))
    assert(!header.toJson.contains("\"content\""))
    assert(empty.toJson.contains("\"content\":\"\""))
    assertEquals(header.toJson.fromJson[MessageSnapshot], Right(header))
    assertEquals(empty.toJson.fromJson[MessageSnapshot], Right(empty))
    assert(MessagesRead.valid(0, "", 0, true))
    assert(!MessagesRead.valid(0, "", 1, false))
    assert(!MessagesRead.valid(-1, "x", 1, true))
    val unicode = "x" * (MessagesRead.MaxChunkChars - 1) + "🦆"
    assertEquals(MessagesRead.end(unicode, 0), MessagesRead.MaxChunkChars - 1)
  }

  test("message/session snapshots retain domain IDs but never expose provider continuations") {
    val continuation = ProviderContinuation(ProviderId.unsafe("provider"), Some("private-item"), "private-ciphertext")
    val message = Message(
      MessageData(
        agentId,
        Some(head),
        Instant.parse("2026-10-23T12:00:00Z"),
        MessagePayload.Reasoning(Some("Public summary"), continuation)
      )
    )
    val session = Session(sessionId, Chunk(agentId), Chunk(message))
    val snapshot = SessionSnapshot.from(session)
    val encoded = snapshot.toJson
    assertEquals(encoded.fromJson[SessionSnapshot], Right(snapshot))
    assertEquals(snapshot.messages.head.id, message.id)
    assertEquals(snapshot.messages.head.content, None)
    assertEquals(MessageSnapshot.complete(message).content, Some("Public summary"))
    assertEquals(snapshot.messages.head.role, "reasoning")
    assert(!encoded.contains("continuation"))
    assert(!encoded.contains("private-item"))
    assert(!encoded.contains("private-ciphertext"))
    assertEquals(session.messages.head.payload, MessagePayload.Reasoning(Some("Public summary"), continuation))
  }

  test("authoring requests require an explicit acting agent and conversation target") {
    assert("{}".fromJson[TurnSubmit.Params].isLeft)
    assert(
      """{"target":{"kind":"existing","sessionId":"s1"},"agentId":"agent1","task":{"prompt":"Hello"}}"""
        .fromJson[TurnSubmit.Params]
        .isLeft
    )
    val input = Message(MessageData(AgentId("user-human"), None, Instant.EPOCH, Message.User("hello")))
    assert(s"""{"agentId":"agent1","input":${input.toJson}}""".fromJson[AgentsInvoke.Params].isLeft)
    assert("""{"actingAgentId":" "}""".fromJson[TurnSubmit.Params].isLeft)
  }

  test("submit targets distinguish explicit new conversations from existing sessions") {
    assertWire[TurnSubmit.Target](TurnSubmit.Target.New(), """{"kind":"new"}""")
    assertWire[TurnSubmit.Target](TurnSubmit.Target.New(Some(sessionId)), """{"kind":"new","name":"s1"}""")
    assertWire[TurnSubmit.Target](TurnSubmit.Target.Existing(sessionId), """{"kind":"existing","sessionId":"s1"}""")
    List("{}", """{"kind":"other"}""", """{"kind":"existing"}""", """{"kind":"new","sessionId":"s1"}""").foreach(json =>
      assert(json.fromJson[TurnSubmit.Target].isLeft)
    )
    assert(
      """{"sessionId":"s1","agentId":"agent1","task":{"prompt":"Hello"},"actingAgentId":"user-human"}"""
        .fromJson[TurnSubmit.Params]
        .isLeft
    )
  }

  test("initialize has one strict current contract, without application version fields") {
    val params = Initialize.Params("client", Some(UserId("fabio")))
    assertEquals(params.toJson, """{"clientName":"client","userId":"fabio"}""")
    assert("""{"clientName":"client","protocolVersion":1}""".fromJson[Initialize.Params].isLeft)
    assert("{}".fromJson[Initialize.Params].isLeft)
    val result =
      Initialize.Result("server", Identity(UserId("fabio"), Role.Viewer, Chunk.empty), Nil, Nil, MaxBlobChunkBytes)
    assertEquals(result.toJson.fromJson[Initialize.Result], Right(result))
    assert((result.toJson.dropRight(1) + ",\"protocolVersion\":1}").fromJson[Initialize.Result].isLeft)
    assert(!result.toJson.contains("protocolVersion"))
  }

  private def assertWire[A: JsonCodec](value: A, expected: String): Unit = {
    assertEquals(value.toJson, expected)
    assertEquals(expected.fromJson[A], Right(value))
  }
}
