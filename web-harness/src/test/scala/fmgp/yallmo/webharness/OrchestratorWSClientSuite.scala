package fmgp.yallmo.webharness

import fmgp.yallmo.model.WorkspaceContext

import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment

import fmgp.yallmo.model.UserId
import fmgp.yallmo.model.{AgentId, BlobId, Message, MessageData, MessageId}
import java.time.Instant
import fmgp.yallmo.orchestration.{AgentTask, SessionId}
import zio.Chunk
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import munit.FunSuite
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js.timers.setTimeout
import zio.json.*
import zio.json.ast.Json

final class OrchestratorWSClientSuite extends FunSuite {
  import OrchestratorWSClientSuite.*
  private val blob = BlobId.from("00000000-0000-0000-0000-000000000001").fold(fail(_), identity)

  test("restart submits exactly one typed empty request and decodes acceptance") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      restarting = h.client.restartServer()
      request <- h.awaitRequest(ServerRestart.method)
      _ = assertEquals(request.params.toJson, "{}")
      _ = h.reply(request, ServerRestart.Result(true))
      result <- restarting
    } yield {
      assertEquals(result, ServerRestart.Result(true))
      assertEquals(h.sent.count(_.method == ServerRestart.method), 1)
      h.client.close()
    }
  }

  test("mount initialization gates queries and repeated connect reuses one socket") {
    val h = new Harness()
    val sessions = h.client.sessions()
    assertEquals(h.sockets.size, 0)
    for {
      _ <- h.initialize()
      request <- h.awaitRequest(SessionsList.method)
      _ = h.reply(request, Json.Arr())
      result <- sessions
      _ <- h.client.connect()
    } yield {
      assertEquals(result, Nil)
      assertEquals(h.sockets.size, 1)
      assertEquals(h.sent.head.method, Initialize.method)
      h.client.close()
    }
  }

  test("skill inspection adapters use typed read-only requests and decode all inspection results") {
    val h = new Harness()
    val summary = SkillSummary("scala-developer", "Scala work", false, 1, None, None)
    val catalog = SkillsList.Result(Chunk(summary), Chunk.empty)
    val detail = SkillsRead.Result(
      summary,
      "Instructions",
      Chunk("references/intro.md"),
      Json.Obj("custom" -> Json.Str("retained"))
    )
    val effective = AgentsSkills.Result(Chunk(summary), true)
    val availability = SkillsAvailability.Result(Chunk(SkillAgentAvailability(AgentId("agent1"), true, None)))
    for {
      _ <- h.initialize()
      listing = h.client.skills()
      listRequest <- h.awaitRequest(SkillsList.method)
      _ = h.reply(listRequest, catalog.toJsonAST.fold(fail(_), identity))
      listed <- listing
      reading = h.client.skill(summary.name, Some("references/intro.md"))
      readRequest <- h.awaitRequest(SkillsRead.method)
      _ = assertEquals(
        readRequest.params.toJson.fromJson[SkillsRead.Params],
        Right(SkillsRead.Params(summary.name, Some("references/intro.md")))
      )
      _ = h.reply(readRequest, detail.toJsonAST.fold(fail(_), identity))
      read <- reading
      filtering = h.client.agentSkills(AgentId("agent1"))
      agentRequest <- h.awaitRequest(AgentsSkills.method)
      _ = h.reply(agentRequest, effective.toJsonAST.fold(fail(_), identity))
      filtered <- filtering
      checking = h.client.skillAvailability(summary.name)
      availabilityRequest <- h.awaitRequest(SkillsAvailability.method)
      _ = h.reply(availabilityRequest, availability.toJsonAST.fold(fail(_), identity))
      checked <- checking
    } yield {
      assertEquals(listed, catalog)
      assertEquals(read, detail)
      assertEquals(filtered, effective)
      assertEquals(checked, availability)
      assertEquals(
        h.sent.map(_.method).toList,
        List(Initialize.method, SkillsList.method, SkillsRead.method, AgentsSkills.method, SkillsAvailability.method)
      )
      h.client.close()
    }
  }

  test("instruction inspection sends one typed read-only request and preserves the complete result") {
    val h = new Harness()
    val id = AgentId("agent1")
    val expected = AgentsInstructions.Result("System\n\n<available_skills>…</available_skills>\nGuidance", Chunk.empty)
    for {
      _ <- h.initialize()
      inspecting = h.client.agentInstructions(id)
      request <- h.awaitRequest(AgentsInstructions.method)
      _ = assertEquals(request.params.toJson.fromJson[AgentsInstructions.Params], Right(AgentsInstructions.Params(id)))
      _ = h.reply(request, expected.toJsonAST.fold(fail(_), identity))
      result <- inspecting
    } yield {
      assertEquals(result, expected)
      assertEquals(h.sent.map(_.method).toList, List(Initialize.method, AgentsInstructions.method))
      h.client.close()
    }
  }

  test("connection attempts have a deadline even before the socket opens") {
    val h = new Harness(timeout = 30)
    h.client.connect().failed.map { error =>
      assertEquals(error.getMessage, "Connection timed out")
      assert(h.sockets.last.closed)
      assertEquals(h.sent.size, 0)
      h.client.close()
    }
  }

  test("concurrent replies correlate by ID even when arriving in reverse order") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      sessions = h.client.sessions()
      agents = h.client.agents()
      sessionRequest <- h.awaitRequest(SessionsList.method)
      agentRequest <- h.awaitRequest(AgentsList.method)
      _ = h.reply(agentRequest, Json.Arr(Json.Str("agent1")))
      _ = h.reply(sessionRequest, Json.Arr())
      result <- sessions.zip(agents)
    } yield {
      assertEquals(result, (Nil, List("agent1")))
      h.client.close()
    }
  }

  test("close fails pending requests; explicit reconnect does not replay old queries") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      old = h.client.sessions()
      oldRequest <- h.awaitRequest(SessionsList.method)
      oldSocket = h.sockets.head
      _ = h.client.close()
      error <- old.failed
      _ <- h.initialize()
      _ = oldSocket.events.message(JsonRpc.Success(oldRequest.id, Json.Arr()).toJson)
      agents = h.client.agents()
      request <- h.awaitRequest(AgentsList.method)
      _ = h.reply(request, Json.Arr())
      result <- agents
    } yield {
      assert(error.getMessage.contains("closed"))
      assertEquals(h.sent.count(_.method == SessionsList.method), 1)
      assertEquals(h.sockets.size, 2)
      assertEquals(result, Nil)
      h.client.close()
    }
  }

  test("remote close preserves code, reason and clean status in pending-request failures") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      pending = h.client.sessions()
      _ <- h.awaitRequest(SessionsList.method)
      closed = new OrchestratorWSClient.SocketClosed(1013, "Event sender stalled; reconnect and resubscribe", false)
      _ = h.sockets.last.events.closed(closed)
      error <- pending.failed
    } yield {
      assertEquals(error, closed)
      assert(error.getMessage.contains("code=1013"))
      assert(error.getMessage.contains("clean=false"))
      assert(error.getMessage.contains("Event sender stalled"))
      assert(h.sockets.last.closed)
      val bounded = new OrchestratorWSClient.SocketClosed(1008, "reason\n" + "x" * 500, true)
      assert(!bounded.getMessage.contains("\n"))
      assert(bounded.getMessage.length < 230)
      h.client.close()
    }
  }

  test("timeouts discard pending entries and late replies do not interfere with later queries") {
    val h = new Harness(timeout = 30)
    for {
      _ <- h.initialize()
      timed = h.client.sessions()
      request <- h.awaitRequest(SessionsList.method)
      error <- timed.failed
      _ = h.reply(request, Json.Arr())
      agents = h.client.agents()
      next <- h.awaitRequest(AgentsList.method)
      _ = h.reply(next, Json.Arr(Json.Str("alive")))
      result <- agents
    } yield {
      assertEquals(error.getMessage, "Request timed out")
      assertEquals(result, List("alive"))
      h.client.close()
    }
  }

  test("speech synthesis can outlast the ordinary read deadline") {
    val h = new Harness(timeout = 30)
    for {
      _ <- h.initialize()
      speech = h.client.synthesizeSpeech(SpeechSynthesize.Params("voice", "Hello"))
      request <- h.awaitRequest(SpeechSynthesize.method)
      _ <- h.client.sessions().failed
      _ = assert(!speech.isCompleted)
      _ = h.reply(request, SpeechSynthesize.Result("AAE="))
      bytes <- speech
    } yield {
      assertEquals(bytes.toList, List[Byte](0, 1))
      h.client.close()
    }
  }

  test("remote errors become display errors; malformed envelopes close and fail pending queries") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      rejected = h.client.sessions()
      request <- h.awaitRequest(SessionsList.method)
      _ = h.sockets.last.events.message(JsonRpc.Failure(request.id, JsonRpc.Error(-32004, "Not found")).toJson)
      remote <- rejected.failed
      pending = h.client.agents()
      _ <- h.awaitRequest(AgentsList.method)
      _ = h.sockets.last.events.message("{} {}")
      malformed <- pending.failed
    } yield {
      assertEquals(remote.getMessage, "Not found")
      assert(malformed.getMessage.nonEmpty)
      assert(h.sockets.last.closed)
      h.client.close()
    }
  }

  test("blob downloads reconstruct bytes from bounded chunks using consistent offsets") {
    val h = new Harness(chunkSize = 2)
    for {
      _ <- h.initialize()
      _ = h.onRequest = request => {
        val params = decode[BlobsRead.Params](request.params.toJson)
        h.reply(
          request,
          if params.offset == 0 then BlobsRead.Result(blob, 0, "AAE=", 3, false)
          else BlobsRead.Result(blob, 2, "/w==", 3, true)
        )
      }
      bytes <- h.client.readDownload(blob)
    } yield {
      assertEquals(bytes.toList, List[Byte](0, 1, -1))
      val params =
        h.sent.filter(_.method == BlobsRead.method).map(request => decode[BlobsRead.Params](request.params.toJson))
      assertEquals(params.map(_.offset).toList, List(0L, 2L))
      assert(params.forall(_.maxBytes == 2))
      h.client.close()
    }
  }

  test("invalid/oversized partial transfers fail instead of looping or collecting unbounded bytes") {
    val invalid = List(
      BlobsRead.Result(blob, 1, "AAE=", 3, false),
      BlobsRead.Result(blob, 0, "", 3, false),
      BlobsRead.Result(blob, 0, "AAE=", 3, true),
      BlobsRead.Result(blob, 0, "invalid-base64!", 3, true),
      BlobsRead.Result(blob, 0, "AAE=", 1025, false)
    )
    invalid.foldLeft(Future.successful(())) { (previous, chunk) =>
      previous.flatMap { _ =>
        val h = new Harness(maxBytes = 1024)
        for {
          _ <- h.initialize()
          _ = h.onRequest = request => h.reply(request, chunk)
          error <- h.client.readDownload(blob).failed
        } yield {
          assert(error.getMessage.nonEmpty)
          assertEquals(h.sent.count(_.method == BlobsRead.method), 1)
          h.client.close()
        }
      }
    }
  }

  test("closing during a partial transfer prevents subsequent chunk requests") {
    val h = new Harness(chunkSize = 2)
    for {
      _ <- h.initialize()
      _ = h.onRequest = request => {
        h.reply(request, BlobsRead.Result(blob, 0, "AAE=", 3, false))
        h.client.close()
      }
      error <- h.client.readDownload(blob).failed
    } yield {
      assert(error.getMessage.contains("interrupted"))
      assertEquals(h.sent.count(_.method == BlobsRead.method), 1)
    }
  }

  test(
    "claimed identity, advertised capabilities, submit and diagnostic share protocol DTOs; turn has no read deadline"
  ) {
    val h = new Harness(timeout = 40)
    val user = OrchestratorWSClient.claimedUser(" Alice ")
    val sessionId = SessionId.unsafe("chat")
    val snapshot = SessionSnapshot(sessionId, Chunk.empty, Chunk.empty)
    for {
      info <- h.initialize(user, List(TurnSubmit.method), Some(Chunk(AgentId("assistant"))))
      _ = assertEquals(decode[Initialize.Params](h.sent.head.params.toJson).userId, user)
      _ = assert(OrchestratorWSClient.canChat(info))
      _ <- h.client.connect(OrchestratorWSClient.claimedUser("Ignored until reconnect"))
      diagnostic = h.client.diagnostic(sessionId)
      diagnosticRequest <- h.awaitRequest(DiagnosticsRequest.method)
      _ = h.reply(diagnosticRequest, DiagnosticsRequest.Result(None))
      _ <- diagnostic
      turn = h.client.submitTurn(
        TurnSubmit.Params(
          TurnSubmit.Target.Existing(sessionId),
          AgentId("assistant"),
          AgentTask("hello"),
          AgentId("user-Alice")
        )
      )
      turnRequest <- h.awaitRequest(TurnSubmit.method)
      read = h.client.agents()
      _ <- h.awaitRequest(AgentsList.method)
      _ <- read.failed
      _ = assert(!turn.isCompleted, "turn must remain pending beyond a read timeout")
      _ = h.reply(
        turnRequest,
        TurnOutcome.Failed(
          PromptAcceptance.NotAccepted,
          Some(snapshot).map(SessionState.from),
          ApplicationError("test", "test")
        ): TurnOutcome
      )
      _ <- turn
    } yield {
      assertEquals(h.sent.count(_.method == Initialize.method), 1)
      assertEquals(info.configuredAgentIds, Some(Chunk(AgentId("assistant"))))
      assertEquals(OrchestratorWSClient.claimedUser("  "), None)
      h.client.close()
    }
  }

  test("turn.generate has no read deadline and assembles the terminal continuation exactly once") {
    val h = new Harness(timeout = 40)
    val head = MessageId.sha256("latest")
    val answer = MessageId.sha256("historical")
    val agent = AgentId("alternate")
    val params = TurnGenerate.Params(
      SessionId.unsafe("source"),
      TurnGenerate.Mode.Regenerate(answer),
      head,
      agent,
      AgentId("web-user-viewer")
    )
    val destination = SessionState(SessionId.unsafe("destination"), List(agent), 1, Some(head))
    val outcome: GenerationOutcome =
      GenerationOutcome.Failed(Some(destination), ApplicationError("execution_failed", "Failed"))
    val text = outcome.toJson
    for {
      _ <- h.initialize(methods = List(TurnGenerate.method))
      turn = h.client.generateTurn(params)
      request <- h.awaitRequest(TurnGenerate.method)
      _ = assertEquals(decode[TurnGenerate.Params](request.params.toJson), params)
      read = h.client.agents()
      _ <- h.awaitRequest(AgentsList.method)
      _ <- read.failed
      _ = assert(!turn.isCompleted)
      _ = h.reply(request, RpcContinuation("generation"))
      page <- h.awaitRequest(EventsRead.method)
      _ = h.reply(page, EventsRead.Result(0, text, text.length, true))
      result <- turn
    } yield {
      assertEquals(result, outcome)
      assertEquals(h.sent.count(_.method == TurnGenerate.method), 1)
      assert(!h.sent.exists(_.method == TurnSubmit.method))
      h.client.close()
    }
  }

  test("branches.submit uses strict sessionless DTOs and no short read deadline") {
    val h = new Harness(timeout = 30)
    val parent = MessageId.sha256("branch-parent")
    val params =
      BranchesSubmit.Params(parent, AgentId("assistant"), BranchesSubmit.Task("branch"), AgentId("web-user-viewer"))
    for {
      _ <- h.initialize(methods = List(BranchesSubmit.method))
      branch = h.client.submitBranch(params)
      request <- h.awaitRequest(BranchesSubmit.method)
      _ = assertEquals(decode[BranchesSubmit.Params](request.params.toJson), params)
      read = h.client.agents()
      _ <- h.awaitRequest(AgentsList.method)
      _ <- read.failed
      _ = assert(!branch.isCompleted)
      _ = h.reply(
        request,
        BranchOutcome.Failed(
          parent,
          PromptAcceptance.Unknown,
          None,
          None,
          Chunk.empty,
          ApplicationError("unknown", "Inspect saved messages")
        ): BranchOutcome
      )
      result <- branch
    } yield {
      assert(result.isInstanceOf[BranchOutcome.Failed])
      assertEquals(h.sent.count(_.method == BranchesSubmit.method), 1)
      h.client.close()
    }
  }

  test("manual JS capability and invocation envelope never modify the code-only Message") {
    val h = new Harness()
    val input = Message(
      MessageData(
        AgentId("web-user-human"),
        None,
        Instant.EPOCH,
        Message.ToolCall(
          fmgp.yallmo.tool.FunctionCall(
            fmgp.yallmo.tool.FunctionCallId.unsafe("pure"),
            fmgp.yallmo.tool.FunctionKey.scalamode,
            """{"code":"42"}""",
            workspace = WorkspaceContext.Here
          )
        )
      )
    )
    for {
      _ <- h.initialize()
      discovery = h.client.scalamodeCapabilities()
      capability <- h.awaitRequest(ScalamodeCapabilities.method)
      _ = assertEquals(capability.params.toJson, "{}")
      _ = h.reply(capability, ScalamodeCapabilities.Result(true, "pure only"))
      available <- discovery
      invoked = h.client.invokeAgent(
        AgentsInvoke.Params(AgentId("assistant"), input, input.agentId, Some(ScalaExecutionEnvironment.JsNode))
      )
      request <- h.awaitRequest(AgentsInvoke.method)
      _ = assertEquals(decode[AgentsInvoke.Params](request.params.toJson).input, input)
      _ = assertEquals(
        decode[AgentsInvoke.Params](request.params.toJson).scalamodeExecution,
        Some(ScalaExecutionEnvironment.JsNode)
      )
      _ = h.client.close()
      _ <- invoked.failed
    } yield assert(available.jsNodeAvailable)
  }

  test("agents.invoke uses Message codecs without a read deadline, while generic upload commands remain bounded") {
    val h = new Harness(timeout = 30)
    val input = Message(MessageData(AgentId("human"), None, Instant.EPOCH, Message.User("hello")))
    val output =
      Message(
        MessageData(AgentId("Transcriber-Gemma4"), Some(input.id), Instant.EPOCH, Message.Assistant("transcript"))
      )
    val blobId = BlobId.fresh()
    for {
      _ <- h.initialize()
      begun = h.client.uploadBlob(BlobsUpload.Params.Begin(blobId, 46))
      uploadRequest <- h.awaitRequest(BlobsUpload.method)
      _ = h.reply(uploadRequest, BlobsUpload.Result.Begun(blobId): BlobsUpload.Result)
      _ <- begun
      invocation = h.client.invokeAgent(AgentsInvoke.Params(AgentId("Transcriber-Gemma4"), input, input.agentId))
      request <- h.awaitRequest(AgentsInvoke.method)
      _ = assertEquals(decode[AgentsInvoke.Params](request.params.toJson).input, input)
      read = h.client.agents()
      _ <- h.awaitRequest(AgentsList.method)
      _ <- read.failed
      _ = assert(!invocation.isCompleted)
      _ = h.reply(request, output)
      result <- invocation
    } yield { assertEquals(result, output); h.client.close() }
  }

  test("a request queued before disconnect is not sent over a replacement socket") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      old = h.client.agents()
      _ = h.client.close()
      _ <- h.initialize()
      _ <- old.failed
    } yield {
      assertEquals(h.sent.count(_.method == AgentsList.method), 0)
      h.client.close()
    }
  }

  test("provider administration uses the existing socket and typed login methods") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      listed = h.client.providers()
      listRequest <- h.awaitRequest(ProvidersList.method)
      _ = h.reply(
        listRequest,
        Chunk(ProviderSummary("account", ProviderKind.ChatGPT, ProviderCredentialStatus.LoggedOut))
      )
      entries <- listed
      start = h.client.startProviderLogin(ProvidersLoginStart.Params("account"))
      startRequest <- h.awaitRequest(ProvidersLoginStart.method)
      _ = assertEquals(
        decode[ProvidersLoginStart.Params](startRequest.params.toJson),
        ProvidersLoginStart.Params("account")
      )
      _ = h.reply(
        startRequest,
        ProvidersLoginStart.Result("attempt", "https://auth.openai.com/oauth/authorize?state=synthetic", 1000L)
      )
      attempt <- start
      complete = h.client.completeProviderLogin(ProvidersLoginComplete.Params(attempt.attemptId, "private-callback"))
      completeRequest <- h.awaitRequest(ProvidersLoginComplete.method)
      _ = h.reply(completeRequest, ProvidersLoginComplete.Result(true))
      result <- complete
      cancelled = h.client.cancelProviderLogin(ProvidersLoginCancel.Params("attempt"))
      cancelRequest <- h.awaitRequest(ProvidersLoginCancel.method)
      _ = h.reply(cancelRequest, Empty())
      _ <- cancelled
    } yield {
      assertEquals(entries.head.id, "account")
      assert(result.restartRequired)
      assertEquals(h.sockets.size, 1)
      h.client.close()
    }
  }

  test("token exchange does not use the short read timeout and close never replays it") {
    val h = new Harness(timeout = 30)
    for {
      _ <- h.initialize()
      completed = h.client.completeProviderLogin(ProvidersLoginComplete.Params("attempt", "private-callback"))
      _ <- h.awaitRequest(ProvidersLoginComplete.method)
      _ <- { val p = Promise[Unit](); setTimeout(60)(p.success(())); p.future }
      _ = assert(!completed.isCompleted)
      _ = h.client.close()
      _ <- completed.failed
      _ <- h.initialize()
    } yield {
      assertEquals(h.sent.count(_.method == ProvidersLoginComplete.method), 1)
      h.client.close()
    }
  }

  test("event notification before response is routed without consuming interleaved RPC IDs; retired nonce is ignored") {
    val h = new Harness()
    val observed = mutable.ArrayBuffer.empty[EventsUpdate.Params]
    val delivered = Promise[Unit]()
    for {
      _ <- h.initialize()
      feed = h.client.subscribeEvents(value => { observed += value; delivered.trySuccess(()); () })
      request <- h.awaitRequest(EventsSubscribe.method)
      nonce = request.params.toJson.fromJson[EventsSubscribe.Params].toOption.get.nonce
      agents = h.client.agents()
      agentRequest <- h.awaitRequest(AgentsList.method)
      event = EventsUpdate.Params("sub", "stream", nonce, 1, EventChange.Pending("op", Chunk.empty))
      _ = h.sockets.last.events.message(JsonRpc.Notification(EventsUpdate.method, event).toJson)
      _ <- delivered.future
      _ = assertEquals(observed.toList, List(event))
      _ = h.reply(agentRequest, Json.Arr())
      _ <- agents
      _ = h.reply(request, EventsSubscribe.Result("sub", "stream", nonce, 0, Chunk.empty, Chunk.empty, Chunk.empty))
      _ <- feed.result
      _ = feed.cancel()
      unsubscribe <- h.awaitRequest(EventsUnsubscribe.method)
      _ = h.reply(unsubscribe, Empty())
      _ = h.sockets.last.events.message(JsonRpc.Notification(EventsUpdate.method, event.copy(sequence = 2)).toJson)
    } yield {
      assertEquals(observed.size, 1)
      assert(!h.sockets.last.closed)
      h.client.close()
    }
  }

  test("oversized terminal results assemble exactly once before confirmed headers are observed") {
    val h = new Harness()
    val id = MessageId.sha256("terminal")
    val author = AgentId("author")
    val header = MessageSnapshot(id, author, None, Instant.EPOCH, "assistant", None, Chunk.empty)
    val outcome: BranchOutcome = BranchOutcome.Succeeded(
      id,
      id,
      id,
      fmgp.yallmo.orchestration.AgentResult(author, "🦆\"\n" * 220000),
      Chunk(header)
    )
    val text = outcome.toJson
    val observed = mutable.ArrayBuffer.empty[MessageSnapshot]
    h.client.observeMessages((_, messages) => observed ++= messages)
    def serve(index: Int): Future[Unit] = h.awaitRequest(EventsRead.method, index).flatMap { request =>
      val params = decode[EventsRead.Params](request.params.toJson)
      val end = MessagesRead.end(text, params.offset)
      assert(observed.isEmpty)
      h.reply(
        request,
        EventsRead.Result(params.offset, text.substring(params.offset, end), text.length, end == text.length)
      )
      if end == text.length then Future.unit else serve(index + 1)
    }
    for {
      _ <- h.initialize()
      result = h.client.submitBranch(BranchesSubmit.Params(id, author, BranchesSubmit.Task("prompt"), author))
      request <- h.awaitRequest(BranchesSubmit.method)
      _ = h.reply(request, RpcContinuation("terminal"))
      _ <- serve(0)
      complete <- result
    } yield {
      assertEquals(complete, outcome)
      assertEquals(observed.toList, List(header))
      assertEquals(h.sent.count(_.method == BranchesSubmit.method), 1)
      h.client.close()
    }
  }

  test("disconnect during a terminal continuation fails without replaying the mutation") {
    val h = new Harness()
    val id = MessageId.sha256("terminal")
    val author = AgentId("author")
    for {
      _ <- h.initialize()
      result = h.client.submitBranch(BranchesSubmit.Params(id, author, BranchesSubmit.Task("prompt"), author))
      request <- h.awaitRequest(BranchesSubmit.method)
      _ = h.reply(request, RpcContinuation("terminal"))
      page <- h.awaitRequest(EventsRead.method)
      _ = h.reply(page, EventsRead.Result(0, "partial", 100, false))
      _ <- h.awaitRequest(EventsRead.method, 1)
      _ = h.client.close()
      _ <- result.failed
      _ <- h.initialize()
    } yield {
      assertEquals(h.sent.count(_.method == BranchesSubmit.method), 1)
      h.client.close()
    }
  }

  test("expired terminal continuations are unknown outcomes, not known safe mutation rejections") {
    val h = new Harness()
    val id = MessageId.sha256("expired-terminal")
    val author = AgentId("author")
    for {
      _ <- h.initialize()
      result = h.client.submitBranch(BranchesSubmit.Params(id, author, BranchesSubmit.Task("prompt"), author))
      request <- h.awaitRequest(BranchesSubmit.method)
      _ = h.reply(request, RpcContinuation("expired"))
      page <- h.awaitRequest(EventsRead.method)
      _ = h.sockets.last.events.message(JsonRpc.Failure(page.id, JsonRpc.Error.InvalidParams).toJson)
      error <- result.failed
    } yield {
      assert(!error.isInstanceOf[OrchestratorWSClient.RpcException])
      assert(error.getMessage.contains("outcome unknown"))
      assertEquals(h.sent.count(_.method == BranchesSubmit.method), 1)
      h.client.close()
    }
  }

  test("retiring a body read ignores its late chunk and never requests the remaining content") {
    val h = new Harness()
    val id = MessageId.sha256("retired-body")
    val header = MessageSnapshot(id, AgentId("author"), None, Instant.EPOCH, "user", None, Chunk.empty)
    var cancelled = false
    for {
      _ <- h.initialize()
      result = h.client.readMessage(id, () => cancelled)
      request <- h.awaitRequest(MessagesRead.method)
      _ = cancelled = true
      _ = h.reply(request, MessagesRead.Result(header, 0, "partial", 100, false))
      _ <- result.failed
    } yield {
      assertEquals(h.sent.count(_.method == MessagesRead.method), 1)
      h.client.close()
    }
  }

  test("messagePage accepts descending headers but never passively observes them") {
    val h = new Harness()
    val ids = List(MessageId.sha256("page-a"), MessageId.sha256("page-b")).sortBy(MessageId.value)
    val tied = MessageSnapshot(ids.head, AgentId("author"), None, Instant.EPOCH, "user", None, Chunk.empty)
    val older = tied.copy(id = ids.last, timestamp = Instant.EPOCH.minusNanos(1))
    val before = MessagesPage.Cursor(tied.timestamp, ids.last)
    val params = MessagesPage.Params(Some(before), limit = 2)
    val page = MessagesPage.Result(Chunk(tied, older), Some(MessagesPage.Cursor(older.timestamp, older.id)))
    val observed = mutable.ArrayBuffer.empty[MessageSnapshot]
    for {
      _ <- h.initialize()
      remove = h.client.observeMessages((_, messages) => observed ++= messages)
      reading = h.client.messagePage(params, () => false)
      request <- h.awaitRequest(MessagesPage.method)
      _ = assertEquals(decode[MessagesPage.Params](request.params.toJson), params)
      _ = h.reply(request, page)
      result <- reading
    } yield {
      assertEquals(result, page)
      assert(observed.isEmpty)
      remove()
      h.client.close()
    }
  }

  test("messagePage rejects invalid content, bounds, order, duplicates and cursors") {
    val h = new Harness()
    val ids = List(MessageId.sha256("page-a"), MessageId.sha256("page-b")).sortBy(MessageId.value)
    val first = MessageSnapshot(ids.last, AgentId("author"), None, Instant.EPOCH, "user", None, Chunk.empty)
    val second = first.copy(id = ids.head)
    val older = second.copy(id = MessageId.sha256("page-older"), timestamp = Instant.EPOCH.minusNanos(1))
    val params = MessagesPage.Params(Some(MessagesPage.Cursor(first.timestamp.plusNanos(1), first.id)), limit = 2)
    val cursor = MessagesPage.Cursor(first.timestamp, first.id)
    val invalid = List(
      MessagesPage.Result(Chunk(first.copy(content = Some(""))), None),
      MessagesPage.Result(Chunk(first, second, older), None),
      MessagesPage.Result(Chunk(older, first), None),
      MessagesPage.Result(Chunk(second, first), None),
      MessagesPage.Result(Chunk(first, older.copy(id = first.id)), None),
      MessagesPage.Result(Chunk(first.copy(timestamp = params.before.get.timestamp)), None),
      MessagesPage.Result(Chunk(first, second), Some(cursor)),
      MessagesPage.Result(Chunk.empty, Some(cursor))
    )
    for {
      _ <- h.initialize()
      _ <- invalid.zipWithIndex.foldLeft(Future.successful(())) { case (done, (page, index)) =>
        done.flatMap { _ =>
          val reading = h.client.messagePage(params, () => false)
          h.awaitRequest(MessagesPage.method, index).flatMap { request =>
            h.reply(request, page)
            reading.failed.map(error => assertEquals(error.getMessage, "Invalid message page"))
          }
        }
      }
    } yield h.client.close()
  }

  test("messagePage validates graph details, head ancestry, and direct-child cursors") {
    val h = new Harness()
    val parentId = MessageId.sha256("graph-parent")
    val headId = MessageId.sha256("graph-head")
    val olderId = MessageId.sha256("graph-older")
    val parent =
      MessageSnapshot(parentId, AgentId("author"), None, Instant.EPOCH.plusSeconds(1), "user", None, Chunk.empty)
    val head = parent.copy(id = headId, parentId = Some(parentId), timestamp = Instant.EPOCH)
    val older = head.copy(id = olderId, timestamp = Instant.EPOCH.minusSeconds(1))
    val pointer = MessagesPage.Pointer(SessionId.unsafe("review"), Some("Review"))
    val parentDetail = MessagesPage.Detail(parentId, 2, Chunk.empty, false, false)
    val headDetail = MessagesPage.Detail(headId, 0, Chunk(pointer), false, false)
    val olderDetail = headDetail.copy(id = olderId, sessions = Chunk.empty)
    val headParams = MessagesPage.Params(graph = true, head = Some(headId))
    val headPage = MessagesPage.Result(Chunk(head, parent), None, Some(Chunk(headDetail, parentDetail)))
    val headCursor = MessagesPage.Cursor(head.timestamp, headId)
    val olderCursor = MessagesPage.Cursor(older.timestamp, olderId)
    val childParams = MessagesPage.Params(before = Some(headCursor), graph = true, parent = Some(parentId))
    val childPage = MessagesPage.Result(Chunk(older), Some(olderCursor), Some(Chunk(olderDetail)))
    val invalid = List(
      headParams -> headPage.copy(graph = None),
      headParams -> headPage.copy(graph = Some(Chunk(headDetail))),
      headParams -> headPage.copy(graph = Some(Chunk(parentDetail, headDetail))),
      headParams -> headPage.copy(graph = Some(Chunk(headDetail.copy(childCount = -1), parentDetail))),
      headParams -> headPage.copy(graph = Some(Chunk(headDetail.copy(sessions = Chunk(pointer, pointer)), parentDetail))),
      headParams -> headPage.copy(graph = Some(Chunk(headDetail.copy(moreSessions = true), parentDetail))),
      headParams -> headPage.copy(messages = Chunk(parent, head), graph = Some(Chunk(parentDetail, headDetail))),
      headParams -> headPage.copy(messages = Chunk(head.copy(parentId = None), parent)),
      headParams -> headPage.copy(messages = Chunk(head, parent.copy(parentId = Some(headId)))),
      headParams -> headPage.copy(next = Some(headCursor)),
      childParams -> childPage.copy(messages = Chunk(older.copy(parentId = Some(headId)))),
      childParams -> childPage.copy(messages = Chunk(head), graph = Some(Chunk(headDetail))),
      childParams -> childPage.copy(next = Some(headCursor))
    )
    val valid = List(
      headParams -> headPage,
      childParams -> childPage,
      headParams -> headPage.copy(messages = Chunk(head), graph = Some(Chunk(headDetail)))
    )
    for {
      _ <- h.initialize()
      _ <- (valid ++ invalid).zipWithIndex.foldLeft(Future.successful(())) { case (done, ((params, page), index)) =>
        done.flatMap { _ =>
          val reading = h.client.messagePage(params, () => false)
          h.awaitRequest(MessagesPage.method, index).flatMap { request =>
            assertEquals(decode[MessagesPage.Params](request.params.toJson), params)
            h.reply(request, page)
            if index < valid.size then reading.map(assertEquals(_, page))
            else reading.failed.map(error => assertEquals(error.getMessage, "Invalid message page"))
          }
        }
      }
    } yield h.client.close()
  }

  test("messagePage guards send and completion against route cancellation and connection retirement") {
    val callbacks = mutable.Queue.empty[Runnable]
    val queued = new ExecutionContext {
      def execute(value: Runnable): Unit = callbacks.enqueue(value)
      def reportFailure(error: Throwable): Unit = throw error
    }
    def drain(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    val h = new Harness()(using queued)
    h.initialize()
    drain()
    var cancelled = true
    def read() = h.client.messagePage(MessagesPage.Params(), () => cancelled)
    val page = MessagesPage.Result(Chunk.empty, None)

    assert(read().value.get.isFailure)
    cancelled = false
    val queuedBeforeSend = read()
    cancelled = true
    drain()
    assert(queuedBeforeSend.value.get.isFailure)
    assertEquals(h.sent.count(_.method == MessagesPage.method), 0)

    cancelled = false
    val cancelledAfterReply = read()
    drain()
    h.reply(h.sent.last, page)
    cancelled = true
    drain()
    assert(cancelledAfterReply.value.get.isFailure)

    cancelled = false
    val retiredAfterReply = read()
    drain()
    h.reply(h.sent.last, page)
    h.client.close()
    drain()
    assert(retiredAfterReply.value.get.isFailure)
  }

  test("queued terminal callbacks cannot publish old headers into a replacement connection generation") {
    val callbacks = mutable.Queue.empty[Runnable]
    val queued = new ExecutionContext {
      def execute(value: Runnable): Unit = callbacks.enqueue(value)
      def reportFailure(error: Throwable): Unit = throw error
    }
    def drain(): Unit = while callbacks.nonEmpty do callbacks.dequeue().run()
    val h = new Harness()(using queued)
    val initialized = h.initialize()
    drain()
    assert(initialized.value.get.isSuccess)
    val observed = mutable.ArrayBuffer.empty[(Long, Chunk[MessageSnapshot])]
    val remove = h.client.observeMessages((version, messages) => observed += ((version, messages)))
    val id = MessageId.sha256("retired-terminal")
    val author = AgentId("author")
    val header = MessageSnapshot(id, author, None, Instant.EPOCH, "user", None, Chunk.empty)
    val outcome = h.client.submitBranch(BranchesSubmit.Params(id, author, BranchesSubmit.Task("prompt"), author))
    drain()
    val request = h.sent.last
    h.reply(
      request,
      BranchOutcome.Failed(
        id,
        PromptAcceptance.Accepted,
        Some(id),
        Some(id),
        Chunk(header),
        ApplicationError("failed", "saved header")
      ): BranchOutcome
    )
    h.client.close()
    val reconnected = h.initialize()
    drain()
    assert(reconnected.value.get.isSuccess)
    assert(outcome.value.get.isFailure)
    assert(observed.forall(_._2.isEmpty), "no stale headers may be tagged with the current source generation")
    remove()
    h.client.close()
  }

  test("referenced browser deltas publish only complete changes and preserve subsequent event order") {
    val h = new Harness()
    val observed = mutable.ArrayBuffer.empty[EventsUpdate.Params]
    val delivered = Promise[Unit]()
    for {
      _ <- h.initialize()
      feed = h.client.subscribeEvents(event => {
        observed += event; if observed.size == 2 then delivered.trySuccess(()); ()
      })
      subscribe <- h.awaitRequest(EventsSubscribe.method)
      nonce = decode[EventsSubscribe.Params](subscribe.params.toJson).nonce
      _ = h.reply(subscribe, EventsSubscribe.Result("sub", "stream", nonce, 0L, Nil, Nil, Chunk.empty))
      _ <- feed.result
      change = EventChange.Confirmed("complete", Nil, Nil): EventChange
      text = change.toJson
      _ = h.sockets.last.events.message(
        JsonRpc
          .Notification(
            EventsUpdate.method,
            EventsUpdate.Params("sub", "stream", nonce, 1L, EventChange.Referenced("ref"))
          )
          .toJson
      )
      _ = h.sockets.last.events.message(
        JsonRpc
          .Notification(
            EventsUpdate.method,
            EventsUpdate.Params("sub", "stream", nonce, 2L, EventChange.Pending("later", Nil))
          )
          .toJson
      )
      first <- h.awaitRequest(EventsRead.method)
      _ = assert(observed.isEmpty)
      _ = h.reply(first, EventsRead.Result(0, text.take(5), text.length, false))
      second <- h.awaitRequest(EventsRead.method, 1)
      _ = assert(observed.isEmpty)
      _ = h.reply(second, EventsRead.Result(5, text.drop(5), text.length, true))
      _ <- delivered.future
    } yield {
      assertEquals(observed.map(_.sequence).toList, List(1L, 2L))
      assertEquals(observed.head.change, change)
      h.client.close()
    }
  }

  test("header pages render incrementally before bootstrap completes, with no body reads") {
    val h = new Harness()
    val root = MessageSnapshot.from(Message(MessageData(AgentId("author"), None, Instant.EPOCH, Message.User("root"))))
    val head = root.copy(id = MessageId.sha256("head"), parentId = Some(root.id))
    val previews = mutable.ArrayBuffer.empty[EventsSubscribe.Result]
    for {
      _ <- h.initialize()
      feed = h.client.subscribeEvents(_ => ())
      _ = feed.onPage(page => { previews += page; () })
      subscribe <- h.awaitRequest(EventsSubscribe.method)
      params = decode[EventsSubscribe.Params](subscribe.params.toJson)
      first = EventsSubscribe.Result(
        "sub",
        "stream",
        params.nonce,
        0L,
        List(root),
        Nil,
        Chunk.empty,
        next = Some("page")
      )
      _ = h.reply(subscribe, first)
      request <- h.awaitRequest(EventsRead.method)
      _ = assertEquals(previews.head.messages, List(root))
      _ = assert(!feed.result.isCompleted)
      text = first.copy(messages = List(head), next = None).toJson
      _ = h.reply(request, EventsRead.Result(0, text, text.length, true))
      result <- feed.result
    } yield {
      assertEquals(result.messages, List(root, head))
      assertEquals(previews.size, 2)
      assertEquals(h.sent.count(_.method == MessagesRead.method), 0)
      h.client.close()
    }
  }

  test("fixed graph pages include disconnected branches and preserve early notifications") {
    val h = new Harness()
    val root = MessageSnapshot.from(Message(MessageData(AgentId("author"), None, Instant.EPOCH, Message.User("root"))))
    val detached = root.copy(id = MessageId.sha256("detached"))
    val observed = mutable.ArrayBuffer.empty[EventsUpdate.Params]
    for {
      _ <- h.initialize()
      feed = h.client.subscribeEvents(event => { observed += event; () })
      subscribe <- h.awaitRequest(EventsSubscribe.method)
      params = decode[EventsSubscribe.Params](subscribe.params.toJson)
      first = EventsSubscribe.Result(
        "sub",
        "stream",
        params.nonce,
        0L,
        List(root),
        Nil,
        Chunk.empty,
        next = Some("page")
      )
      _ = h.reply(subscribe, first)
      request <- h.awaitRequest(EventsRead.method)
      event = EventsUpdate.Params("sub", "stream", params.nonce, 1L, EventChange.Confirmed("metadata", Nil, Nil))
      _ = h.sockets.last.events.message(JsonRpc.Notification(EventsUpdate.method, event).toJson)
      text = first.copy(messages = List(detached), next = None).toJson
      _ = h.reply(request, EventsRead.Result(0, text, text.length, true))
      result <- feed.result
    } yield {
      assertEquals(result.messages, List(root, detached))
      assertEquals(observed.toList, List(event))
      h.client.close()
    }
  }

  test("cancelling while header chunks load unsubscribes and ignores late replies") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      feed = h.client.subscribeEvents(_ => fail("retired callback"))
      subscribe <- h.awaitRequest(EventsSubscribe.method)
      params = decode[EventsSubscribe.Params](subscribe.params.toJson)
      initial = EventsSubscribe.Result("sub", "stream", params.nonce, 0L, Nil, Nil, Chunk.empty, next = Some("page"))
      _ = h.reply(subscribe, initial)
      page <- h.awaitRequest(EventsRead.method)
      _ = feed.cancel()
      unsubscribe <- h.awaitRequest(EventsUnsubscribe.method)
      _ = h.reply(unsubscribe, Empty())
      _ = h.reply(page, EventsRead.Result(0, "partial", 100, false))
      _ <- feed.result.failed
    } yield {
      assertEquals(h.sent.count(_.method == EventsRead.method), 1)
      assertEquals(h.sent.count(_.method == EventsUnsubscribe.method), 1)
      assert(!h.sockets.last.closed)
      h.client.close()
    }
  }

  test("cancel during bootstrap unsubscribes the late result without publishing notifications") {
    val h = new Harness()
    for {
      _ <- h.initialize()
      feed = h.client.subscribeEvents(_ => fail("cancelled listener called"))
      request <- h.awaitRequest(EventsSubscribe.method)
      nonce = request.params.toJson.fromJson[EventsSubscribe.Params].toOption.get.nonce
      _ = feed.cancel()
      _ = h.sockets.last.events.message(
        JsonRpc
          .Notification(
            EventsUpdate.method,
            EventsUpdate.Params("sub", "stream", nonce, 1, EventChange.Uncertain("op"))
          )
          .toJson
      )
      _ = h.reply(request, EventsSubscribe.Result("sub", "stream", nonce, 0, Chunk.empty, Chunk.empty, Chunk.empty))
      _ <- feed.result
      unsubscribe <- h.awaitRequest(EventsUnsubscribe.method)
    } yield {
      assertEquals(unsubscribe.params.toJson.fromJson[EventsUnsubscribe.Params].toOption.get.subscriptionId, "sub")
      h.client.close()
    }
  }

  for cancelledBeforeTimeout <- List(false, true) do
    test(
      s"subscribe timeout closes the socket and ignores late success without replay: cancelled=$cancelledBeforeTimeout"
    ) {
      val h = new Harness(timeout = 30)
      for {
        _ <- h.initialize()
        feed = h.client.subscribeEvents(_ => fail("retired listener called"))
        request <- h.awaitRequest(EventsSubscribe.method)
        nonce = decode[EventsSubscribe.Params](request.params.toJson).nonce
        oldSocket = h.sockets.last
        _ = if cancelledBeforeTimeout then feed.cancel()
        error <- feed.result.failed
        _ = assert(oldSocket.closed)
        _ = feed.cancel()
        _ = oldSocket.events.message(
          JsonRpc
            .Success(
              request.id,
              EventsSubscribe.Result("late", "stream", nonce, 0, Chunk.empty, Chunk.empty, Chunk.empty)
            )
            .toJson
        )
        _ = oldSocket.events.message(
          JsonRpc
            .Notification(
              EventsUpdate.method,
              EventsUpdate.Params("late", "stream", nonce, 1, EventChange.Uncertain("late"))
            )
            .toJson
        )
      } yield {
        assertEquals(error.getMessage, "Request timed out")
        assertEquals(h.sockets.size, 1)
        assertEquals(h.sent.count(_.method == EventsSubscribe.method), 1)
        assertEquals(h.sent.count(_.method == EventsUnsubscribe.method), 0)
        h.client.close()
      }
    }

  for (
    document <- List(
      """{"jsonrpc":"2.0","method":"unknown","params":{}}""",
      """{"jsonrpc":"2.0","method":"events.update","params":{},"id":"1"}""",
      """{"jsonrpc":"2.0","method":"events.update","params":{},"result":{}}""",
      """{"jsonrpc":"2.0","method":"events.update","params":{"nonce":"events-999","sequence":1,"subscriptionId":"s","streamId":"s","change":{"kind":"uncertain","operationId":"op"}}}""",
      """{"jsonrpc":"2.0","method":"events.update","method":"events.update","params":{}}"""
    )
  ) test(s"strict notification demux rejects $document") {
    val h = new Harness()
    h.initialize().map { _ =>
      h.sockets.last.events.message(document)
      assert(h.sockets.last.closed)
      h.client.close()
    }
  }

  private def decode[A: JsonDecoder](text: String): A = text.fromJson[A].fold(fail(_), identity)
}

private[webharness] object OrchestratorWSClientSuite {
  final class FakeSocket(val events: OrchestratorWSClient.Events, sent: String => Unit)
      extends OrchestratorWSClient.Socket {
    var closed = false
    def send(text: String): Unit = sent(text)
    def close(): Unit = { closed = true; events.closed(new OrchestratorWSClient.SocketClosed(1000, "", true)) }
  }

  final class Harness(timeout: Int = 1000, maxBytes: Long = 1024, chunkSize: Int = MaxBlobChunkBytes)(using
      context: ExecutionContext
  ) {
    val sockets = mutable.ArrayBuffer.empty[FakeSocket]
    val sent = mutable.ArrayBuffer.empty[JsonRpc.Request[Json.Obj]]
    private val awaited = mutable.Map.empty[(String, Int), Promise[JsonRpc.Request[Json.Obj]]]
    var onRequest: JsonRpc.Request[Json.Obj] => Unit = _ => ()
    val client = new OrchestratorWSClient(
      "ws://test/rpc",
      (_, events) => {
        val socket = new FakeSocket(
          events,
          text => {
            val request = decode[JsonRpc.Request[Json.Obj]](text)
            sent += request
            val occurrence = sent.count(_.method == request.method) - 1
            awaited.remove((request.method, occurrence)).foreach(_.trySuccess(request))
            onRequest(request)
          }
        )
        sockets += socket
        socket
      },
      timeout,
      maxBytes
    )(using context)

    def initialize(
        userId: Option[UserId] = None,
        methods: List[String] = Nil,
        configured: Option[Chunk[AgentId]] = None
    ): Future[Initialize.Result] = {
      val connected = client.connect(userId)
      sockets.last.events.opened()
      reply(
        sent.last,
        Initialize.Result(
          "test",
          Identity(UserId("viewer"), Role.Viewer, Chunk(AgentId("user-viewer"), AgentId("web-user-viewer"))),
          methods,
          Nil,
          chunkSize,
          configured
        )
      )
      connected
    }

    def reply[A: JsonCodec](request: JsonRpc.Request[Json.Obj], result: A): Unit =
      sockets.last.events.message(JsonRpc.Success(request.id, result).toJson)

    def awaitRequest(method: String, skip: Int = 0): Future[JsonRpc.Request[Json.Obj]] =
      sent.filter(_.method == method).drop(skip).headOption match {
        case Some(request) => Future.successful(request)
        case None          => awaited.getOrElseUpdate((method, skip), Promise[JsonRpc.Request[Json.Obj]]()).future
      }
  }

  private def decode[A: JsonDecoder](text: String): A =
    text.fromJson[A].fold(error => throw new AssertionError(error), identity)
}
