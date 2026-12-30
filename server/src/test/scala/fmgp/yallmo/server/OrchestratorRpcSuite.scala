package fmgp.yallmo.server

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse}
import fmgp.yallmo.orchestration.{SessionId, SessionSummary, SessionMetadata, SessionInfo}
import fmgp.yallmo.orchestration.config.{AgentConfig, Config, ProviderConfig, ProviderId}
import java.nio.file.Files
import scala.jdk.CollectionConverters.*
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import munit.ZSuite
import zio.{Config as _, *}
import zio.json.*
import zio.json.ast.Json

final class OrchestratorRpcSuite extends ZSuite {
  private val executable = AgentId("user-runtime-agent")
  private val alice = AgentId("user-alice")
  private val bob = AgentId("user-bob")

  private def backend = application.TestServerApplication.make(Chunk(new Agent[Any] {
    val id = executable
    def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
      ZIO.dieMessage("Viewer presence must never execute an agent")
  }))

  testZ(
    "initialize advertises only the connected user's configured default recipient without credentials or execution"
  ) {
    val sol = AgentId("sol")
    val fabio = UserId("fabio")
    val hash = "pbkdf2-sha256$600000$yallmo$a55328c40930bb6b784148df64e01cbcfdf4ed8c893457a61b574322eb854b97"
    val config = Config(
      agents = Map(sol -> AgentConfig("EchoAgent")),
      users = Map(
        fabio -> User(fabio, hash, Some(sol)),
        UserId("alice") -> User(UserId("alice"), hash)
      )
    )
    ZIO.scoped(for {
      configured <- application.TestServerApplication.make(config = config)
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openAuthenticatedConnection(fabio)
      other <- rpc.openAuthenticatedConnection(UserId("alice"))
      viewer <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection) *> rpc.disconnect(other) *> rpc.disconnect(viewer))
      initialized <- init(rpc, connection, None)
      otherInfo <- init(rpc, other, None)
      viewerInfo <- init(rpc, viewer, None)
      sessions <- configured.application.master.listSessions
    } yield {
      val info = success[Initialize.Result](initialized)
      assertEquals(info.defaultAgentId, Some(sol))
      assert(info.configuredAgentIds.exists(_.contains(sol)))
      assert(!info.identity.agentIds.contains(sol))
      assertEquals(success[Initialize.Result](otherInfo).defaultAgentId, None)
      assertEquals(success[Initialize.Result](viewerInfo).defaultAgentId, None)
      assert(!initialized.contains(hash))
      assert(!initialized.contains("secretHash"))
      assert(sessions.isEmpty)
    })
  }

  testZ("session activity is initialized read-only, scoped, payload-free and includes unpublished reservations") {
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      rpc = new OrchestratorRpc(configured)
      viewer <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(viewer))
      request = JsonRpc.Request(Json.Str("activity"), SessionsActivity.method, SessionsActivity.Params()).toJson
      denied <- rpc.handle(request, viewer)
      initialized <- init(rpc, viewer, None)
      id = SessionId.unsafe("unpublished-reservation")
      unrelated = SessionId.unsafe("unrelated")
      _ <- ZIO.acquireRelease(master.events.tryAcquireSessions(Set(id)))(_ => master.events.releaseSessions(Set(id)))
      result <- rpc.handle(request, viewer)
      filtered <- rpc.handle(
        JsonRpc
          .Request(
            Json.Str("filtered"),
            SessionsActivity.method,
            SessionsActivity.Params(SubscriptionScope.Session(unrelated))
          )
          .toJson,
        viewer
      )
      sessions <- master.listSessions
    } yield {
      assertEquals(error(denied.get).code, ErrorCode.Unauthorized)
      assert(success[Initialize.Result](initialized).methods.contains(SessionsActivity.method))
      val observed = success[SessionsActivity.Result](result.get)
      assertEquals(observed.streamId, master.events.streamId)
      assertEquals(observed.activity.running, Seq(id))
      assertEquals(success[SessionsActivity.Result](filtered.get).activity.running, Seq.empty)
      assert(sessions.isEmpty)
      assert(!result.get.contains("recoveryId"))
      assert(!result.get.contains("userId"))
    })
  }

  testZ("initialize maps defaultTTS to browser, an explicit voice or the first voice for the selected provider") {
    val fabio = UserId("fabio")
    val alice = UserId("alice")
    val hash = "pbkdf2-sha256$600000$yallmo$" + "0" * 64
    val first = ProviderId.unsafe("first-provider")
    val second = ProviderId.unsafe("second-provider")
    val provider = ProviderConfig.LocalTts("http://localhost:6016/v1", "piper")
    val preference = User.DefaultTTS(Some(second), Some("lessac"), autoRead = true)
    val config = Config(
      providers = Map(first -> provider, second -> provider),
      tts = List(Config.Tts(first, "lessac"), Config.Tts(second, "other"), Config.Tts(second, "lessac")),
      users = Map(
        fabio -> User(fabio, hash, defaultTTS = Some(preference)),
        alice -> User(alice, hash, defaultTTS = Some(User.DefaultTTS(autoRead = true)))
      )
    )
    ZIO.scoped(for {
      configured <- application.TestServerApplication.make(config = config)
      rpc = new OrchestratorRpc(configured)
      local <- rpc.openAuthenticatedConnection(fabio)
      browser <- rpc.openAuthenticatedConnection(alice)
      viewer <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(local) *> rpc.disconnect(browser) *> rpc.disconnect(viewer))
      initialized <- init(rpc, local, None)
      browserInfo <- init(rpc, browser, None)
      viewerInfo <- init(rpc, viewer, None)
    } yield {
      val info = success[Initialize.Result](initialized)
      assertEquals(info.defaultTTS, Some(SpeechDefault(Some(info.speech(2).voiceId), autoRead = true)))
      assertEquals(
        configured.application.speech.defaultFor(preference.copy(voice = None)),
        Some(SpeechDefault(Some(info.speech(1).voiceId), autoRead = true))
      )
      assertEquals(success[Initialize.Result](browserInfo).defaultTTS, Some(SpeechDefault(None, autoRead = true)))
      assertEquals(success[Initialize.Result](viewerInfo).defaultTTS, None)
      assert(!initialized.contains("second-provider"))
    })
  }

  testZ("turn.generate requires operator ownership and rejects stale continuation or unsafe stored context") {
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      id = SessionId.unsafe("generate-guard")
      _ <- master.createSession(id, Chunk(executable))
      saved <- master.append(
        id,
        executable,
        Chunk(MessagePayload.User("question"), MessagePayload.Assistant("progress", Some(AssistantPhase.Commentary)))
      )
      head = saved.messages.last.id
      rpc = new OrchestratorRpc(configured)
      operator <- rpc.openAuthenticatedConnection(UserId("alice"))
      viewer <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(operator) *> rpc.disconnect(viewer))
      request = TurnGenerate.Params(id, TurnGenerate.Mode.Regenerate(head), head, executable, alice)
      wire = (params: TurnGenerate.Params) => JsonRpc.Request(Json.Str("generate"), TurnGenerate.method, params).toJson
      unauthorized <- rpc.handle(wire(request), operator).map(_.get)
      initialized <- init(rpc, operator, None)
      viewerInfo <- init(rpc, viewer, None)
      forbidden <- rpc.handle(wire(request), viewer).map(_.get)
      spoofed <- rpc.handle(wire(request.copy(actingAgentId = bob)), operator).map(_.get)
      stale <- rpc
        .handle(wire(request.copy(mode = TurnGenerate.Mode.Continue, expectedHead = saved.messages.head.id)), operator)
        .map(_.get)
      commentary <- rpc.handle(wire(request), operator).map(_.get)
      foreign <- rpc
        .handle(wire(request.copy(mode = TurnGenerate.Mode.Regenerate(MessageId.sha256("other")))), operator)
        .map(_.get)
      invalid <- rpc.handle(wire(request.copy(recoveryId = Some("bad"))), operator).map(_.get)
      key = fmgp.yallmo.tool.FunctionKey.unsafe("probe")
      call = fmgp.yallmo.tool
        .FunctionCall(fmgp.yallmo.tool.FunctionCallId.unsafe("a"), key, "{}", workspace = WorkspaceContext.Here)
      partial <- master.append(
        id,
        executable,
        Chunk(
          MessagePayload.User("task"),
          MessagePayload.ToolCall(call),
          MessagePayload.ToolCall(call.copy(id = fmgp.yallmo.tool.FunctionCallId.unsafe("b"))),
          MessagePayload.ToolOutput(
            fmgp.yallmo.tool.FunctionGenericOutput(call.id, key, "result", workspace = WorkspaceContext.Here)
          )
        )
      )
      incomplete <- rpc
        .handle(
          wire(request.copy(mode = TurnGenerate.Mode.Continue, expectedHead = partial.messages.last.id)),
          operator
        )
        .map(_.get)
      inventory <- master.listSessions
      after <- master.loadSession(id)
    } yield {
      assertEquals(error(unauthorized).code, ErrorCode.Unauthorized)
      assert(success[Initialize.Result](initialized).methods.contains(TurnGenerate.method))
      assert(!success[Initialize.Result](viewerInfo).methods.contains(TurnGenerate.method))
      List(forbidden, spoofed).foreach(reply => assertEquals(error(reply).code, ErrorCode.Forbidden))
      assertEquals(error(stale).code, ErrorCode.Conflict)
      assertEquals(error(invalid), JsonRpc.Error.InvalidParams)
      List(commentary, foreign, incomplete).foreach(reply => assertEquals(error(reply).code, ErrorCode.Rejected))
      assert(!SessionState.from(after).canContinue)
      assertEquals(inventory.map(_.id), Chunk(id))
      assertEquals(after, partial)
    })
  }

  testZ("archive is operator-only, revision-checked, reversible and preserves history and info") {
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      id = SessionId.unsafe("archive-session")
      _ <- master.createSession(
        id,
        Chunk(executable),
        Some(fmgp.yallmo.orchestration.SessionInfo(title = Some("Keep me")))
      )
      original <- master.append(id, executable, Chunk(MessagePayload.Assistant("history")))
      rpc = new OrchestratorRpc(configured)
      operator <- rpc.openConnection
      viewer <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(operator) *> rpc.disconnect(viewer))
      wire = JsonRpc.Request(Json.Str("archive"), SessionsArchive.method, SessionsArchive.Params(id, 0L, true)).toJson
      unauthorized <- rpc.handle(wire, operator).map(_.get)
      initialized <- init(rpc, operator, Some(alice))
      viewerInfo <- init(rpc, viewer, None)
      forbidden <- rpc.handle(wire, viewer).map(_.get)
      archived <- rpc.handle(wire, operator).map(_.get)
      stale <- rpc.handle(wire, operator).map(_.get)
      inventory <- master.listSessions
      unarchived <- rpc
        .handle(
          JsonRpc.Request(Json.Str("unarchive"), SessionsArchive.method, SessionsArchive.Params(id, 1L, false)).toJson,
          operator
        )
        .map(_.get)
      invalid <- rpc
        .handle(
          JsonRpc.Request(Json.Str("invalid"), SessionsArchive.method, SessionsArchive.Params(id, -1L, true)).toJson,
          operator
        )
        .map(_.get)
      saved <- master.loadSession(id)
    } yield {
      assertEquals(error(unauthorized).code, ErrorCode.Unauthorized)
      assert(success[Initialize.Result](initialized).methods.contains(SessionsArchive.method))
      assert(!success[Initialize.Result](viewerInfo).methods.contains(SessionsArchive.method))
      assertEquals(error(forbidden).code, ErrorCode.Forbidden)
      val result = success[SessionState](archived)
      assert(result.meta.flatMap(_.archivedAt).nonEmpty)
      assertEquals(result.meta.map(_.revision), Some(1L))
      assertEquals(result.head, original.messages.lastOption.map(_.id))
      assertEquals(result.info, original.info)
      assert(inventory.find(_.id == id).get.meta.flatMap(_.archivedAt).nonEmpty)
      assertEquals(error(stale).code, ErrorCode.Conflict)
      assertEquals(error(invalid), JsonRpc.Error.InvalidParams)
      assertEquals(success[SessionState](unarchived).meta.flatMap(_.archivedAt), None)
      assertEquals(saved.meta.map(_.revision), Some(2L))
      assertEquals(saved.messages, original.messages)
      assertEquals(saved.agentIds, original.agentIds)
      assertEquals(saved.info, original.info)
    })
  }

  testZ("invalid params and registered-agent collisions never initialize or publish presence") {
    ZIO
      .scoped(for {
        configured <- backend
        rpc = new OrchestratorRpc(configured)
        observer <- rpc.openConnection
        _ <- init(rpc, observer, None)
        connection <- rpc.openConnection
        invalid <- rpc
          .handle(
            """{"jsonrpc":"2.0","id":"bad","method":"initialize","params":{"clientName":"test","userId":" "}}""",
            connection
          )
          .map(_.get)
        obsolete <- rpc
          .handle(
            """{"jsonrpc":"2.0","id":"obsolete","method":"initialize","params":{"clientName":"test","protocolVersion":1}}""",
            connection
          )
          .map(_.get)
        collision <- init(rpc, connection, Some(executable))
        unauthorized <- call(rpc, connection, AgentsList.method)
        ids <- agents(rpc, observer)
        _ <- rpc.disconnect(connection)
      } yield {
        assertEquals(error(invalid), JsonRpc.Error.InvalidParams)
        assertEquals(error(obsolete), JsonRpc.Error.InvalidParams)
        assertEquals(error(collision).code, ErrorCode.Conflict)
        assertEquals(error(unauthorized).code, ErrorCode.Unauthorized)
        assertEquals(ids, Chunk(executable))
      })
      .timeoutFail(new AssertionError("RPC test timed out"))(5.seconds)
  }

  testZ("initialized identity is stable across same, changed, removed and anonymous repeated initialize") {
    ZIO
      .scoped(for {
        configured <- backend
        rpc = new OrchestratorRpc(configured)
        connection <- rpc.openConnection
        first <- init(rpc, connection, Some(alice))
        same <- init(rpc, connection, Some(alice))
        changed <- init(rpc, connection, Some(bob))
        removed <- init(rpc, connection, None)
        ids <- agents(rpc, connection)
        anonymous <- rpc.openConnection
        anonFirst <- init(rpc, anonymous, None)
        anonAgain <- init(rpc, anonymous, None)
        added <- init(rpc, anonymous, Some(bob))
        _ <- rpc.disconnect(connection)
        _ <- rpc.disconnect(anonymous)
      } yield {
        val result = success[Initialize.Result](first)
        assertEquals(success[Initialize.Result](same), result)
        assertEquals(
          result.identity,
          Identity(
            UserId(AgentId.value(alice).stripPrefix("user-")),
            Role.Operator,
            Chunk(alice, UserId.websiteAgent(UserId(AgentId.value(alice).stripPrefix("user-"))))
          )
        )
        assertEquals(
          result.methods.toSet,
          Set(
            "initialize",
            "sessions.list",
            "sessions.get",
            "sessions.state",
            "sessions.activity",
            "sessions.rename",
            "sessions.archive",
            "sessions.moveHead",
            "sessions.create",
            "messages.read",
            "events.read",
            "messages.list",
            "messages.ancestors",
            "agents.list",
            "tools.list",
            "skills.list",
            "skills.read",
            "agents.skills",
            "agents.instructions",
            "skills.availability",
            "blobs.list",
            "blobs.read",
            "events.subscribe",
            "events.subscriptions",
            "events.unsubscribe",
            "turn.submit",
            "turn.generate",
            "turn.recover",
            "branches.submit",
            "diagnostics.request",
            "blobs.upload",
            "agents.invoke",
            "speech.synthesize",
            "scalamode.capabilities",
            "providers.list",
            "providers.login.start",
            "providers.login.complete",
            "providers.login.cancel"
          )
        )
        assertEquals(result.methods.size, 38)
        assertEquals(result.notifications, List(EventsUpdate.method))
        assertEquals(error(changed).code, ErrorCode.Conflict)
        assertEquals(error(removed).code, ErrorCode.Conflict)
        assertEquals(ids.toSet, Set(executable, alice, UserId.websiteAgent(UserId("alice"))))
        assertEquals(
          success[Initialize.Result](anonFirst).identity,
          Identity(UserId("local-viewer"), Role.Viewer, Chunk.empty)
        )
        assertEquals(success[Initialize.Result](anonAgain), success[Initialize.Result](anonFirst))
        assertEquals(error(added).code, ErrorCode.Conflict)
      })
      .timeoutFail(new AssertionError("RPC test timed out"))(5.seconds)
  }

  testZ("concurrent initialization binds one identity and disconnect cannot be followed by re-publication") {
    ZIO
      .scoped(for {
        configured <- backend
        live = configured.application.master
        rpc = new OrchestratorRpc(configured)
        observer <- rpc.openConnection
        _ <- init(rpc, observer, None)
        connection <- rpc.openConnection
        replies <- ZIO.foreachPar(List(alice, bob))(id => init(rpc, connection, Some(id)))
        bound <- agents(rpc, observer)
        _ <- rpc.disconnect(connection).zipPar(init(rpc, connection, Some(alice)))
        closed <- init(rpc, connection, Some(bob))
        after <- agents(rpc, observer)
        registered <- live.listAgentIds
        _ <- rpc.disconnect(observer)
      } yield {
        assertEquals(replies.count(_.fromJson[JsonRpc.Success[Initialize.Result]].isRight), 1)
        assertEquals(replies.count(_.fromJson[JsonRpc.Failure].toOption.exists(_.error.code == ErrorCode.Conflict)), 1)
        assertEquals(bound.size, 3)
        assertEquals(error(closed).code, ErrorCode.Unauthorized)
        assertEquals(after, Chunk(executable))
        assertEquals(registered, Chunk(executable))
      })
      .timeoutFail(new AssertionError("RPC test timed out"))(5.seconds)
  }

  testZ("subscription listing is read-only, initialized and isolated to the calling connection") {
    ZIO.scoped(for {
      configured <- backend
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      other <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection) *> rpc.disconnect(other))
      unauthorized <- call(rpc, connection, EventsSubscriptions.method)
      initialized <- init(rpc, connection, None)
      _ <- init(rpc, other, None)
      empty <- call(rpc, connection, EventsSubscriptions.method)
      invalid <- rpc
        .handle(
          """{"jsonrpc":"2.0","id":"bad","method":"events.subscriptions","params":{"subscriptionId":"other"}}""",
          connection
        )
        .map(_.get)
      baselines <- ZIO.foreach(
        List(
          SubscriptionScope.All(),
          SubscriptionScope.Sessions(),
          SubscriptionScope.Session(SessionId.unsafe("waiting"))
        )
      ) { scope =>
        rpc
          .handle(
            JsonRpc
              .Request(Json.Str("subscribe"), EventsSubscribe.method, EventsSubscribe.Params(scope.toJson, scope))
              .toJson,
            connection
          )
          .map(reply => success[EventsSubscribe.Result](reply.get))
      }
      listed <- call(rpc, connection, EventsSubscriptions.method)
      again <- call(rpc, connection, EventsSubscriptions.method)
      isolated <- call(rpc, other, EventsSubscriptions.method)
      _ <- rpc.handle(
        JsonRpc
          .Request(
            Json.Str("foreign"),
            EventsUnsubscribe.method,
            EventsUnsubscribe.Params(baselines.head.subscriptionId)
          )
          .toJson,
        other
      )
      afterForeign <- call(rpc, connection, EventsSubscriptions.method)
      _ <- rpc.handle(
        JsonRpc
          .Request(Json.Str("stop"), EventsUnsubscribe.method, EventsUnsubscribe.Params(baselines.head.subscriptionId))
          .toJson,
        connection
      )
      remaining <- call(rpc, connection, EventsSubscriptions.method)
      _ <- rpc.disconnect(connection)
      closed <- call(rpc, connection, EventsSubscriptions.method)
    } yield {
      val expected = Chunk.fromIterable(
        baselines
          .map { baseline =>
            EventsSubscriptions.Subscription(
              baseline.subscriptionId,
              baseline.streamId,
              baseline.nonce,
              baseline.scope,
              baseline.startSequence
            )
          }
          .sortBy(_.subscriptionId)
      )
      assertEquals(error(unauthorized).code, ErrorCode.Unauthorized)
      assert(success[Initialize.Result](initialized).methods.contains(EventsSubscriptions.method))
      assertEquals(success[EventsSubscriptions.Result](empty), Chunk.empty)
      assertEquals(error(invalid), JsonRpc.Error.InvalidParams)
      assertEquals(success[EventsSubscriptions.Result](listed), expected)
      assertEquals(success[EventsSubscriptions.Result](again), expected)
      assertEquals(success[EventsSubscriptions.Result](isolated), Chunk.empty)
      assertEquals(success[EventsSubscriptions.Result](afterForeign), expected)
      assertEquals(
        success[EventsSubscriptions.Result](remaining),
        expected.filterNot(_.subscriptionId == baselines.head.subscriptionId)
      )
      assertEquals(error(closed).code, ErrorCode.Unauthorized)
    })
  }

  testZ("graph reads require initialization; unsubscribe is scoped, idempotent and releases registry capacity") {
    ZIO
      .scoped(for {
        configured <- backend
        rpc = new OrchestratorRpc(configured)
        connection <- rpc.openConnection
        unauthorized <- rpc
          .handle(
            JsonRpc.Request(Json.Str("s"), EventsSubscribe.method, EventsSubscribe.Params("nonce")).toJson,
            connection
          )
          .map(_.get)
        _ <- init(rpc, connection, None)
        bad <- rpc
          .handle(
            """{"jsonrpc":"2.0","id":"bad","method":"events.subscribe","params":{"nonce":"n","all":true}}""",
            connection
          )
          .map(_.get)
        _ <- ZIO.foreachDiscard(1 to 140) { index =>
          for {
            reply <- rpc
              .handle(
                JsonRpc.Request(Json.Str("s"), EventsSubscribe.method, EventsSubscribe.Params(s"nonce-$index")).toJson,
                connection
              )
              .map(_.get)
            result = success[EventsSubscribe.Result](reply)
            activeId <- connection.eventSubscriptionId
            _ <- ZIO.succeed(assertEquals(activeId, Some(result.subscriptionId)))
            _ <- rpc.handle(
              JsonRpc
                .Request(Json.Str("u"), EventsUnsubscribe.method, EventsUnsubscribe.Params(result.subscriptionId))
                .toJson,
              connection
            )
            _ <- rpc.handle(
              JsonRpc
                .Request(Json.Str("u2"), EventsUnsubscribe.method, EventsUnsubscribe.Params(result.subscriptionId))
                .toJson,
              connection
            )
            stoppedId <- connection.eventSubscriptionId
            _ <- ZIO.succeed(assertEquals(stoppedId, None))
          } yield ()
        }
        _ <- rpc.disconnect(connection)
        closed <- rpc
          .handle(
            JsonRpc.Request(Json.Str("s"), EventsSubscribe.method, EventsSubscribe.Params("closed")).toJson,
            connection
          )
          .map(_.get)
      } yield {
        assertEquals(error(unauthorized).code, ErrorCode.Unauthorized)
        assertEquals(error(bad), JsonRpc.Error.InvalidParams)
        assertEquals(error(closed).code, ErrorCode.Unauthorized)
      })
      .timeoutFail(new AssertionError("RPC test timed out"))(5.seconds)
  }

  testZ("sessions.list is metadata-only even for large transcripts; sessions.get explicitly returns selected history") {
    val first = SessionId.unsafe("a-summary")
    val last = SessionId.unsafe("z-summary")
    val transcript = "PRIVATE_TRANSCRIPT" + "x" * 200000
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      _ <- master.createSession(last, Chunk(executable))
      _ <- master.createSession(first, Chunk(executable))
      saved <- master.append(last, executable, Chunk(MessagePayload.User(transcript)))
      _ <- master.append(first, executable, Chunk(MessagePayload.User("OTHER_TRANSCRIPT")))
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- init(rpc, connection, None)
      listed <- call(rpc, connection, SessionsList.method)
      subscription <- connection.eventSubscriptionId
      loaded <- rpc.handle(
        JsonRpc.Request(Json.Str("selected"), SessionsGet.method, SessionsGet.Params(last)).toJson,
        connection
      )
    } yield {
      val summaries = success[SessionsList.Result](listed)
      assertEquals(summaries.map(_.id), Chunk(first, last))
      assertEquals(summaries.map(_.messageCount), Chunk(1L, 1L))
      assert(summaries.forall(_.agentIds == Chunk(executable)))
      val allowedFields = Set("id", "messageCount", "agentIds", "meta", "info")
      success[Chunk[Json.Obj]](listed).foreach { summary =>
        assert(summary.fields.map(_._1).toSet.subsetOf(allowedFields))
      }
      assert(!listed.contains("\"messages\""))
      assert(!listed.contains("PRIVATE_TRANSCRIPT"))
      assert(!listed.contains("OTHER_TRANSCRIPT"))
      assert(!listed.contains(MessageId.value(saved.messages.head.id)))
      assert(listed.length < 4096) // Response size must not grow with transcript length.
      assertEquals(subscription, None) // Listing inventory does not implicitly subscribe to history.
      val selected = success[SessionsGet.Result](loaded.get)
      assertEquals(selected.id, last)
      assert(selected.messages.forall(_.content.isEmpty))
    })
  }

  testZ(
    "subscription capacity is per connection, independent unsubscribe releases only its slot, and disconnect releases all"
  ) {
    ZIO.scoped(for {
      configured <- backend
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- init(rpc, connection, None)
      replies <- ZIO.foreach(1 to OrchestratorRpc.MaxConnectionSubscriptions)(index =>
        rpc
          .handle(
            JsonRpc
              .Request(
                Json.Str(index.toString),
                EventsSubscribe.method,
                EventsSubscribe.Params(s"inventory-$index", SubscriptionScope.Sessions())
              )
              .toJson,
            connection
          )
          .map(_.get)
      )
      ids = replies.map(reply => success[EventsSubscribe.Result](reply).subscriptionId)
      rejected <- rpc
        .handle(
          JsonRpc
            .Request(
              Json.Str("overflow"),
              EventsSubscribe.method,
              EventsSubscribe.Params("overflow", SubscriptionScope.Sessions())
            )
            .toJson,
          connection
        )
        .map(_.get)
      _ <- rpc.handle(
        JsonRpc.Request(Json.Str("stop"), EventsUnsubscribe.method, EventsUnsubscribe.Params(ids.head)).toJson,
        connection
      )
      replacement <- rpc
        .handle(
          JsonRpc
            .Request(
              Json.Str("replacement"),
              EventsSubscribe.method,
              EventsSubscribe.Params("replacement", SubscriptionScope.Sessions())
            )
            .toJson,
          connection
        )
        .map(_.get)
      _ <- rpc.disconnect(connection)
      available <- ZIO.collectAll(List.fill(128)(configured.application.master.events.subscribe))
      _ <- ZIO.foreachDiscard(available)(_.close)
    } yield {
      assertEquals(ids.distinct.size, OrchestratorRpc.MaxConnectionSubscriptions)
      assertEquals(error(rejected).code, ErrorCode.Busy)
      assert(!ids.contains(success[EventsSubscribe.Result](replacement).subscriptionId))
    })
  }

  testZ("public content reads reject offsets inside surrogate pairs and preserve valid boundaries") {
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      id = SessionId.unsafe("unicode-offsets")
      _ <- master.createSession(id, Chunk(executable))
      saved <- master.append(id, executable, Chunk(MessagePayload.User("a🦆b")))
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- init(rpc, connection, None)
      rejected <- ZIO.foreach(List(-1, 2, 5))(offset =>
        rpc.handle(
          JsonRpc
            .Request(Json.Str("read"), MessagesRead.method, MessagesRead.Params(saved.messages.head.id, offset))
            .toJson,
          connection
        )
      )
      valid <- rpc.handle(
        JsonRpc.Request(Json.Str("read"), MessagesRead.method, MessagesRead.Params(saved.messages.head.id, 1)).toJson,
        connection
      )
      empty <- rpc.handle(
        JsonRpc.Request(Json.Str("read"), MessagesRead.method, MessagesRead.Params(saved.messages.head.id, 4)).toJson,
        connection
      )
    } yield {
      assert(rejected.forall(reply => error(reply.get) == JsonRpc.Error.InvalidParams))
      val chunk = success[MessagesRead.Result](valid.get)
      assertEquals(chunk.text, "🦆b")
      assertEquals(chunk.total, 4)
      assert(chunk.eof && chunk.header.content.isEmpty)
      val eof = success[MessagesRead.Result](empty.get)
      assertEquals(eof.text, "")
      assert(eof.eof)
    })
  }

  testZ("content reads measure encoded public-header frames at the actual WebSocket boundary") {
    import fmgp.yallmo.tool.{FunctionCall, FunctionCallId, FunctionKey}
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      id = SessionId.unsafe("header-boundary")
      _ <- master.createSession(id, Chunk(executable))
      smallName = "x" * (RpcWire.MaxMessageBytes - 4096)
      saved <- master.append(
        id,
        executable,
        Chunk(
          MessagePayload.ToolCall(
            FunctionCall(
              FunctionCallId.unsafe("fits"),
              FunctionKey.unsafe(smallName),
              "{}",
              workspace = WorkspaceContext.Here
            )
          ),
          MessagePayload.ToolCall(
            FunctionCall(
              FunctionCallId.unsafe("too-large"),
              FunctionKey.unsafe(smallName + "x" * 8192),
              "{}",
              workspace = WorkspaceContext.Here
            )
          )
        )
      )
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- init(rpc, connection, None)
      fits <- rpc.handle(
        JsonRpc
          .Request(Json.Str("\u0000" * 128), MessagesRead.method, MessagesRead.Params(saved.messages.head.id))
          .toJson,
        connection
      )
      tooLarge <- rpc.handle(
        JsonRpc.Request(Json.Str("read"), MessagesRead.method, MessagesRead.Params(saved.messages.last.id)).toJson,
        connection
      )
    } yield {
      val chunk = success[MessagesRead.Result](fits.get)
      assert(RpcWire.size(fits.get) < RpcWire.MaxMessageBytes)
      assertEquals(chunk.header.toolName.map(_.value.length), Some(smallName.length))
      assertEquals(chunk.text, "{}")
      assertEquals(error(tooLarge.get).code, ErrorCode.Rejected)
    })
  }

  testZ("header page membership stays fixed across concurrent and backdated detached appends") {
    val id = SessionId.unsafe("fixed-bootstrap")
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      _ <- master.createSession(id, Chunk(executable))
      captured <- master.append(id, executable, (1 to 300).map(i => MessagePayload.User(s"initial-$i")))
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- init(rpc, connection, None)
      reply <- rpc.handle(
        JsonRpc
          .Request(
            Json.Str("baseline"),
            EventsSubscribe.method,
            EventsSubscribe.Params("fixed", SubscriptionScope.All())
          )
          .toJson,
        connection
      )
      first = success[EventsSubscribe.Result](reply.get)
      _ = assert(first.next.nonEmpty && first.messages.size <= 128)
      // These objects are saved after membership capture. Rebase preserves old timestamps and creates a detached root.
      concurrent <- master.append(id, executable, Chunk(MessagePayload.User("newer"))).fork
      backdated <- master.rebase(captured.messages.head.id, captured.messages(1).id, None)
      _ <- concurrent.join
      complete <- {
        def readText(token: String, offset: Int, text: String): UIO[String] =
          rpc
            .handle(
              JsonRpc.Request(Json.Str("chunk"), EventsRead.method, EventsRead.Params(token, offset)).toJson,
              connection
            )
            .flatMap { reply =>
              val page = success[EventsRead.Result](reply.get)
              assert(RpcWire.size(reply.get) < RpcWire.MaxMessageBytes)
              if page.eof then ZIO.succeed(text + page.text)
              else readText(token, offset + page.text.length, text + page.text)
            }
        def readPages(value: EventsSubscribe.Result): UIO[EventsSubscribe.Result] = value.next match {
          case None        => ZIO.succeed(value)
          case Some(token) =>
            readText(token, 0, "").flatMap { text =>
              val page = text.fromJson[EventsSubscribe.Result].fold(fail(_), identity)
              assert(page.messages.size <= 128)
              readPages(appendEventPage(value, page).fold(fail(_), identity))
            }
        }
        readPages(first)
      }
      inventory <- master.listMessages
    } yield {
      assertEquals(complete.messages.map(_.id), captured.messages.map(_.id))
      assertEquals(complete.messages.map(_.id).distinct.size, 300)
      assert(complete.messages.forall(_.content.isEmpty))
      assertEquals(complete.sessions.head.head, captured.messages.lastOption.map(_.id))
      assertEquals(inventory.size, 302)
      assert(!complete.messages.exists(_.id == backdated.head.id))
      assert(
        backdated.head.timestamp.isBefore(captured.messages.last.timestamp) ||
          backdated.head.timestamp == captured.messages.last.timestamp
      )
    })
  }

  testZ("large bodies do not inflate header snapshots and detached branches remain present") {
    val id = SessionId.unsafe("large-graph")
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      _ <- master.createSession(id, Chunk(executable))
      _ <- ZIO.foreachDiscard(1 to 6)(index =>
        master.append(id, executable, Chunk(MessagePayload.User(s"graph-$index" + "x" * 200000)))
      )
      session <- master.loadSession(id)
      detached <- master.rebase(session.messages.head.id, session.messages.last.id, None)
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- init(rpc, connection, None)
      reply <- rpc
        .handle(
          JsonRpc
            .Request(
              Json.Str("graph"),
              EventsSubscribe.method,
              EventsSubscribe.Params("graph", SubscriptionScope.All())
            )
            .toJson,
          connection
        )
        .map(_.get)
      baseline = success[EventsSubscribe.Result](reply)
      _ <- master.append(id, executable, Chunk(MessagePayload.User("not in captured snapshot")))
    } yield {
      assert(!baseline.historyDeferred && baseline.next.isEmpty)
      assert(RpcWire.size(reply) < 16000)
      assertEquals(baseline.messages.map(_.id).toSet, (session.messages ++ detached).map(_.id).toSet)
      assertEquals(baseline.sessions.head.head, Some(session.messages.last.id))
      assert(baseline.messages.forall(_.content.isEmpty))
      assert(!reply.contains("graph-1"))
    })
  }

  testZ("ancestry pages are bounded and anchored to immutable IDs despite later session changes") {
    val id = SessionId.unsafe("paged")
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      _ <- master.createSession(id, Chunk(executable))
      one <- master.append(id, executable, Chunk(MessagePayload.User("one")))
      two <- master.append(id, executable, Chunk(MessagePayload.Assistant("two")))
      captured = two.messages.last.id
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- init(rpc, connection, None)
      _ <- master.append(id, executable, Chunk(MessagePayload.User("not part of captured history")))
      first <- rpc
        .handle(
          JsonRpc
            .Request(Json.Str("first"), MessagesAncestors.method, MessagesAncestors.Params(captured, maxMessages = 1))
            .toJson,
          connection
        )
        .map(_.get)
      page = success[MessagesAncestors.Result](first)
      second <- rpc
        .handle(
          JsonRpc
            .Request(
              Json.Str("second"),
              MessagesAncestors.method,
              MessagesAncestors.Params(page.next.get, maxMessages = 1)
            )
            .toJson,
          connection
        )
        .map(_.get)
      stopped <- rpc
        .handle(
          JsonRpc
            .Request(
              Json.Str("stopped"),
              MessagesAncestors.method,
              MessagesAncestors.Params(captured, stopBefore = Some(one.messages.head.id))
            )
            .toJson,
          connection
        )
        .map(_.get)
      invalid <- rpc
        .handle(
          JsonRpc
            .Request(Json.Str("invalid"), MessagesAncestors.method, MessagesAncestors.Params(captured, maxMessages = 0))
            .toJson,
          connection
        )
        .map(_.get)
      missing <- rpc
        .handle(
          JsonRpc
            .Request(
              Json.Str("missing"),
              MessagesAncestors.method,
              MessagesAncestors.Params(MessageId.sha256("missing"))
            )
            .toJson,
          connection
        )
        .map(_.get)
    } yield {
      assert(page.messages.forall(_.content.isEmpty))
      assertEquals(page.next, Some(one.messages.head.id))
      val oldest = success[MessagesAncestors.Result](second)
      assert(oldest.messages.forall(_.content.isEmpty))
      assertEquals(oldest.next, None)
      val delta = success[MessagesAncestors.Result](stopped)
      assertEquals(delta.messages, page.messages)
      assertEquals(delta.next, None)
      assert(first.length < MessagesAncestors.MaxBytes)
      assertEquals(error(invalid), JsonRpc.Error.InvalidParams)
      assertEquals(error(missing).code, ErrorCode.NotFound)
    })
  }

  testZ("session subscriptions can wait before creation and bootstrap only shared canonical ancestry") {
    val waiting = SessionId.unsafe("waiting")
    val unrelated = SessionId.unsafe("unrelated")
    val forked = SessionId.unsafe("forked")
    ZIO
      .scoped(for {
        configured <- backend
        live = configured.application.master
        rpc = new OrchestratorRpc(configured)
        connection <- rpc.openConnection
        _ <- init(rpc, connection, None)
        reply <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("subscribe"),
              EventsSubscribe.method,
              EventsSubscribe.Params("waiting-nonce", SubscriptionScope.Session(waiting))
            )
            .toJson,
          connection
        )
        baseline = success[EventsSubscribe.Result](reply.get)
        before <- live.listSessions
        _ <- live.createSession(unrelated, Chunk(executable))
        _ <- live.append(unrelated, executable, Chunk(MessagePayload.User("not-this-session")))
        _ <- live.createSession(waiting, Chunk(executable))
        first <- rpc.nextNotification(connection)
        second <- rpc.nextNotification(connection)
        accepted <- live.append(waiting, executable, Chunk(MessagePayload.User("canonical")))
        _ <- live.fork(accepted.messages.last.id, forked)
        _ <- live.append(waiting, executable, Chunk(MessagePayload.Assistant("not-in-fork")))
        forkReply <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("fork-subscribe"),
              EventsSubscribe.method,
              EventsSubscribe.Params("fork-nonce", SubscriptionScope.Session(forked))
            )
            .toJson,
          connection
        )
        forkBaseline = success[EventsSubscribe.Result](forkReply.get)
        _ <- rpc.disconnect(connection)
        all <- live.events.subscribe
        pending <- all.takePending
        _ <- all.close
      } yield {
        assertEquals(baseline.scope, SubscriptionScope.Session(waiting))
        assert(baseline.messages.isEmpty && baseline.sessions.isEmpty && baseline.pending.isEmpty)
        assert(before.isEmpty) // Subscribe is read-only, not premature acceptance or session creation.
        val initial =
          List(first, second).map(_.fromJson[JsonRpc.Notification[EventsUpdate.Params]].fold(fail(_), _.params))
        assertEquals(initial.map(_.sequence), List(baseline.startSequence + 1, baseline.startSequence + 2))
        assert(initial.forall(_.origin.exists(_.sessionId == waiting)))
        assertEquals(forkBaseline.messages, accepted.messages.map(MessageSnapshot.from))
        assertEquals(forkBaseline.sessions.map(_.id), Chunk(forked))
        assertEquals(forkBaseline.sessions.head.head, accepted.messages.lastOption.map(_.id))
        assert(pending.isEmpty)
      })
      .timeoutFail(new AssertionError("RPC test timed out"))(5.seconds)
  }

  test("eventSessionSnapshot retains unreadable inventory metadata with an unknown head and sanitized error") {
    val summary = SessionSummary(
      SessionId.unsafe("broken"),
      7L,
      Chunk(alice),
      meta = Some(SessionMetadata(revision = 3)),
      info = Some(SessionInfo(title = Some("retained")))
    )
    val snapshot = OrchestratorRpc.eventSessionSnapshot(
      summary,
      Left(YallmoError.InvalidConfig("PRIVATE /server/path credential")),
      42L
    )
    assertEquals(snapshot.id, summary.id)
    assertEquals(snapshot.agentIds, summary.agentIds)
    assertEquals(snapshot.messageCount, 7L)
    assertEquals(snapshot.revision, 42L)
    assertEquals(snapshot.head, None)
    assertEquals(snapshot.error, Some("Session history unavailable"))
    assertEquals(snapshot.meta, summary.meta)
    assertEquals(snapshot.info, summary.info)
  }

  testZ(
    "skill and instruction inspection expose cached content without inference, writes or skill filesystem rereads"
  ) {
    val id = AgentId("configured")
    val restricted = AgentId("restricted")
    val echo = AgentId("echo")
    val broken = AgentId("broken")
    val provider = ProviderId.unsafe("local")
    val config = Config(
      agents = Map(
        id -> AgentConfig(
          "OAIAgent",
          Seq(provider),
          config = Json.Obj(
            "model" -> Json.Str("model"),
            "systemPrompt" -> Json.Str("Full configured prompt <script>alert(1)</script>"),
            "guidelines" -> Json.Arr(Json.Str("Preserve complete guidance"))
          )
        ),
        restricted -> AgentConfig(
          "OAIAgent",
          Seq(provider),
          config = Json.Obj("model" -> Json.Str("model")),
          capabilities = fmgp.yallmo.orchestration.config.AgentCapabilities(functions = Some(Set.empty))
        ),
        echo -> AgentConfig("EchoAgent"),
        broken -> AgentConfig("PRIVATE_INVALID_TYPE")
      ),
      providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
    )
    ZIO.scoped(for {
      root <- ZIO.acquireRelease(ZIO.attempt(Files.createTempDirectory("skill-rpc-").toRealPath())) { root =>
        ZIO.attempt {
          val paths = Files.walk(root)
          try paths.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists(_))
          finally paths.close()
        }.orDie
      }
      _ <- ZIO.attempt {
        val directory = Files.createDirectories(root.resolve("skills/guide/references"))
        Files.writeString(root.resolve("skills/guide/SKILL.md"), "---\nname: guide\ndescription: A guide\n---\nMAIN")
        Files.writeString(directory.resolve("heat.md"), "HEAT")
        Files.writeString(root.resolve("skills/guide/SKILL.metadata.yaml"), "author: Ada\ncustom: [one, two]\n")
      }
      configured <- application.TestServerApplication.make(storageRoot = Some(root), config = config)
      _ <- ZIO.attempt {
        Files.delete(root.resolve("skills/guide/references/heat.md"))
        Files.delete(root.resolve("skills/guide/SKILL.md"))
        Files.delete(root.resolve("skills/guide/SKILL.metadata.yaml"))
      }
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openAuthenticatedConnection(UserId("alice"))
      _ <- init(rpc, connection, None)
      listed <- call(rpc, connection, SkillsList.method)
      main <- rpc
        .handle(JsonRpc.Request(Json.Str("read"), SkillsRead.method, SkillsRead.Params("guide")).toJson, connection)
        .map(_.get)
      section <- rpc
        .handle(
          JsonRpc
            .Request(Json.Str("section"), SkillsRead.method, SkillsRead.Params("guide", Some("references/heat.md")))
            .toJson,
          connection
        )
        .map(_.get)
      agents <- rpc
        .handle(JsonRpc.Request(Json.Str("agents"), AgentsSkills.method, AgentsSkills.Params(id)).toJson, connection)
        .map(_.get)
      instructionsFor = (agentId: AgentId) =>
        rpc
          .handle(
            JsonRpc
              .Request(Json.Str("instructions"), AgentsInstructions.method, AgentsInstructions.Params(agentId))
              .toJson,
            connection
          )
          .map(_.get)
      instructions <- instructionsFor(id)
      noReader <- instructionsFor(restricted)
      providerFree <- instructionsFor(echo)
      unknown <- instructionsFor(AgentId("unknown"))
      unavailable <- instructionsFor(broken)
      invalidInstructions <- rpc
        .handle(
          """{"jsonrpc":"2.0","id":"bad","method":"agents.instructions","params":{"agentId":"configured","extra":true}}""",
          connection
        )
        .map(_.get)
      expected <- configured.inspectInstructions(id, allowGitCommit = false)
      sessions <- configured.application.master.listSessions
      messages <- configured.application.master.listMessages
      availability <- rpc
        .handle(
          JsonRpc
            .Request(Json.Str("availability"), SkillsAvailability.method, SkillsAvailability.Params("guide"))
            .toJson,
          connection
        )
        .map(_.get)
      _ <- rpc.disconnect(connection)
    } yield {
      assertEquals(
        success[SkillsList.Result](listed).skills,
        Chunk(SkillSummary("guide", "A guide", false, 2, Some("Ada"), None))
      )
      assertEquals(success[SkillsRead.Result](main).content, "MAIN")
      assertEquals(
        success[SkillsRead.Result](main).metadata,
        Json.Obj("author" -> Json.Str("Ada"), "custom" -> Json.Arr(Json.Str("one"), Json.Str("two")))
      )
      assertEquals(success[SkillsRead.Result](section).content, "HEAT")
      assertEquals(success[AgentsSkills.Result](agents).skills, success[SkillsList.Result](listed).skills)
      assert(success[AgentsSkills.Result](agents).modelDiscoveryAvailable)
      assertEquals(
        success[SkillsAvailability.Result](availability).agents.find(_.agentId == id),
        Some(SkillAgentAvailability(id, true, None))
      )
      val full = success[AgentsInstructions.Result](instructions)
      assertEquals(full, expected)
      assert(
        full.instructions.startsWith(
          "Full configured prompt <script>alert(1)</script>\n\nGuidelines:\n- Preserve complete guidance"
        )
      )
      assert(full.instructions.contains("<available_skills>"))
      assert(full.instructions.contains("<name>guide</name>"))
      assert(full.instructions.contains(fmgp.yallmo.tool.SkillsToolDefinition.ActivationGuidance))
      assert(!full.instructions.contains("MAIN"))
      assert(full.tools.flatMap(_.functions).exists(_.name == fmgp.yallmo.tool.SkillsToolDefinition.ReadSkill))
      assert(!success[AgentsInstructions.Result](noReader).instructions.contains("<available_skills>"))
      assertEquals(success[AgentsInstructions.Result](noReader).tools, Chunk.empty)
      assertEquals(success[AgentsInstructions.Result](providerFree), AgentsInstructions.Result("", Chunk.empty))
      assertEquals(error(unknown).code, ErrorCode.NotFound)
      assertEquals(error(unavailable), JsonRpc.Error(ErrorCode.Rejected, "Agent instruction context unavailable"))
      assert(!unavailable.contains("PRIVATE_INVALID_TYPE"))
      assertEquals(error(invalidInstructions), JsonRpc.Error.InvalidParams)
      assert(sessions.isEmpty && messages.isEmpty)
      assert(!listed.contains(root.toString))
    })
  }

  testZ("skill endpoints require initialization and share existing viewer read access") {
    val methods = List(
      SkillsList.method,
      SkillsRead.method,
      AgentsSkills.method,
      AgentsInstructions.method,
      SkillsAvailability.method
    )
    ZIO.scoped(for {
      configured <- backend
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      denied <- ZIO.foreach(methods)(call(rpc, connection, _))
      initialized <- init(rpc, connection, None)
      listed <- call(rpc, connection, SkillsList.method)
      agent <- rpc
        .handle(
          JsonRpc.Request(Json.Str("agent"), AgentsSkills.method, AgentsSkills.Params(executable)).toJson,
          connection
        )
        .map(_.get)
      unknown <- rpc
        .handle(JsonRpc.Request(Json.Str("read"), SkillsRead.method, SkillsRead.Params("missing")).toJson, connection)
        .map(_.get)
      unavailable <- rpc
        .handle(
          JsonRpc
            .Request(Json.Str("availability"), SkillsAvailability.method, SkillsAvailability.Params("missing"))
            .toJson,
          connection
        )
        .map(_.get)
      invalid <- rpc
        .handle(
          """{"jsonrpc":"2.0","id":"bad","method":"skills.read","params":{"name":"guide","path":"/private"}}""",
          connection
        )
        .map(_.get)
      _ <- rpc.disconnect(connection)
      closed <- call(rpc, connection, SkillsList.method)
    } yield {
      assert(denied.forall(reply => error(reply).code == ErrorCode.Unauthorized))
      assert(methods.forall(success[Initialize.Result](initialized).methods.contains))
      assertEquals(success[SkillsList.Result](listed), SkillsList.Result(Chunk.empty, Chunk.empty))
      assertEquals(error(agent).code, ErrorCode.NotFound)
      assertEquals(error(unknown).code, ErrorCode.NotFound)
      assertEquals(error(unavailable).code, ErrorCode.NotFound)
      assertEquals(error(invalid), JsonRpc.Error.InvalidParams)
      assertEquals(error(closed).code, ErrorCode.Unauthorized)
    })
  }

  testZ("turn recovery requires initialized Operator identity and is not advertised to viewers") {
    ZIO.scoped(for {
      configured <- backend
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      request = JsonRpc
        .Request(
          Json.Str("status"),
          TurnRecover.method,
          TurnRecover.Params("00000000-0000-0000-0000-000000000001")
        )
        .toJson
      before <- rpc.handle(request, connection).map(_.get)
      initialized <- init(rpc, connection, None)
      denied <- rpc.handle(request, connection).map(_.get)
    } yield {
      assertEquals(error(before).code, ErrorCode.Unauthorized)
      assert(!success[Initialize.Result](initialized).methods.contains(TurnRecover.method))
      assertEquals(error(denied).code, ErrorCode.Forbidden)
    })
  }

  testZ(
    "session head moves require an operator and a captured head, preserve objects and reject stale/invalid targets"
  ) {
    ZIO.scoped(for {
      configured <- backend
      master = configured.application.master
      main = SessionId.unsafe("main")
      other = SessionId.unsafe("other")
      _ <- master.createSession(
        main,
        Chunk(executable),
        Some(fmgp.yallmo.orchestration.SessionInfo(title = Some("Keep title")))
      )
      original <- master.append(main, executable, Chunk(MessagePayload.Assistant("original")))
      _ <- master.createSession(other, Chunk(executable))
      alternate <- master.append(other, executable, Chunk(MessagePayload.Assistant("alternate")))
      before <- master.listMessages
      rpc = new OrchestratorRpc(configured)
      operator <- rpc.openConnection
      viewer <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(operator) *> rpc.disconnect(viewer))
      request = SessionsMoveHead.Params(main, original.messages.lastOption.map(_.id), alternate.messages.last.id)
      wire = JsonRpc.Request(Json.Str("move"), SessionsMoveHead.method, request).toJson
      unauthorized <- rpc.handle(wire, operator).map(_.get)
      initialized <- init(rpc, operator, Some(alice))
      viewerInfo <- init(rpc, viewer, None)
      denied <- rpc.handle(wire, viewer).map(_.get)
      missingGuard <- rpc
        .handle(wire.replace(s"\"expectedHead\":${request.expectedHead.get.toJson},", ""), operator)
        .map(_.get)
      invalid <- rpc
        .handle(
          JsonRpc
            .Request(Json.Str("invalid"), SessionsMoveHead.method, request.copy(head = MessageId.sha256("missing")))
            .toJson,
          operator
        )
        .map(_.get)
      moved <- rpc.handle(wire, operator).map(_.get)
      stale <- rpc.handle(wire, operator).map(_.get)
      saved <- master.loadSession(main)
      retained <- master.loadSession(other)
      after <- master.listMessages
      empty = SessionId.unsafe("empty")
      _ <- master.createSession(empty, Chunk(executable))
      fromEmpty <- rpc
        .handle(
          JsonRpc
            .Request(
              Json.Str("empty"),
              SessionsMoveHead.method,
              SessionsMoveHead.Params(empty, None, alternate.messages.last.id)
            )
            .toJson,
          operator
        )
        .map(_.get)
    } yield {
      assertEquals(error(unauthorized).code, ErrorCode.Unauthorized)
      assert(success[Initialize.Result](initialized).methods.contains(SessionsMoveHead.method))
      assert(!success[Initialize.Result](viewerInfo).methods.contains(SessionsMoveHead.method))
      assertEquals(error(denied).code, ErrorCode.Forbidden)
      assertEquals(error(missingGuard), JsonRpc.Error.InvalidParams)
      assertEquals(error(invalid).code, ErrorCode.Rejected)
      assertEquals(success[SessionState](moved).head, Some(request.head))
      assertEquals(error(stale).code, ErrorCode.Conflict)
      assertEquals(saved.messages, alternate.messages)
      assertEquals(saved.agentIds, original.agentIds)
      assertEquals(saved.info, original.info)
      assertEquals(saved.meta, original.meta)
      assertEquals(retained, alternate)
      assertEquals(after.toSet, before.toSet)
      assertEquals(success[SessionState](fromEmpty).head, Some(request.head))
    })
  }

  for title <- List(None, Some("  Editable fork title  ")) do
    testZ(s"creating a session at a stored message preserves its source and messages (title=$title)") {
      ZIO.scoped(for {
        configured <- backend
        master = configured.application.master
        source = SessionId.unsafe("source")
        target = SessionId.unsafe("from-message")
        _ <- master.createSession(source, Chunk(executable))
        original <- master.append(
          source,
          executable,
          Chunk(MessagePayload.Assistant("first"), MessagePayload.Assistant("second"))
        )
        head = original.messages.head.id
        before <- master.listMessages
        rpc = new OrchestratorRpc(configured)
        operator <- rpc.openConnection
        viewer <- rpc.openConnection
        _ <- ZIO.addFinalizer(rpc.disconnect(operator) *> rpc.disconnect(viewer))
        operatorInfo <- init(rpc, operator, Some(alice))
        viewerInfo <- init(rpc, viewer, None)
        wire = JsonRpc
          .Request(Json.Str("create"), SessionsCreate.method, SessionsCreate.Params(target, head, title))
          .toJson
        denied <- rpc.handle(wire, viewer).map(_.get)
        missing <- rpc
          .handle(
            JsonRpc
              .Request(
                Json.Str("missing"),
                SessionsCreate.method,
                SessionsCreate.Params(SessionId.unsafe("missing"), MessageId.sha256("missing"))
              )
              .toJson,
            operator
          )
          .map(_.get)
        invalid <- ZIO.foreach(List("", "  ", "x" * 257, "line\nbreak", "a\u2028b", "a\tb")) { value =>
          rpc
            .handle(
              JsonRpc
                .Request(
                  Json.Str("invalid-title"),
                  SessionsCreate.method,
                  SessionsCreate.Params(SessionId.unsafe("invalid-title"), head, Some(value))
                )
                .toJson,
              operator
            )
            .map(_.get)
        }
        created <- rpc.handle(wire, operator).map(_.get)
        duplicate <- rpc.handle(wire, operator).map(_.get)
        saved <- master.loadSession(target)
        retained <- master.loadSession(source)
        after <- master.listMessages
        summaries <- master.listSessions
      } yield {
        assert(success[Initialize.Result](operatorInfo).methods.contains(SessionsCreate.method))
        assert(!success[Initialize.Result](viewerInfo).methods.contains(SessionsCreate.method))
        assertEquals(error(denied).code, ErrorCode.Forbidden)
        assertEquals(error(missing).code, ErrorCode.NotFound)
        invalid.foreach(reply => assertEquals(error(reply), JsonRpc.Error.InvalidParams))
        assert(!summaries.exists(_.id.value == "invalid-title"))
        assertEquals(success[SessionState](created).head, Some(head))
        assertEquals(
          success[SessionState](created).info.flatMap(_.title),
          Some(title.fold(SessionsCreate.defaultTitle(head))(_.trim))
        )
        assertEquals(saved.info.flatMap(_.title), Some(title.fold(SessionsCreate.defaultTitle(head))(_.trim)))
        assertEquals(error(duplicate).code, ErrorCode.Conflict)
        assertEquals(saved.messages, original.messages.take(1))
        assertEquals(retained, original)
        assertEquals(after.toSet, before.toSet)
        assert(!summaries.exists(_.id.value == "missing"))
      })
    }

  testZ("gitCommit visibility and execution require the authenticated account grant and agent permission") {
    import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall, ExternalFunctionResult}
    import fmgp.yallmo.orchestration.config.AgentCapabilities
    import fmgp.yallmo.tool.{FunctionCall, FunctionCallId, RepositoryChangesToolDefinition as Git}

    val readOnly = AgentId("git-read-only")
    val provider = ProviderId.unsafe("git-permission-test")
    val agent = AgentConfig("ChatGPTAgent", Seq(provider), Json.Obj("model" -> Json.Str("test-model")))
    val aliceId = UserId("alice")
    val bobId = UserId("bob")
    val accounts = Map(
      aliceId -> TestWebSession.users(aliceId).copy(enableGitCommit = true),
      bobId -> TestWebSession.users(bobId).copy(admin = true)
    )
    val config = Config(
      agents = Map(
        executable -> agent,
        readOnly -> agent.copy(capabilities = AgentCapabilities(functions = Some(Set(Git.Inspect))))
      ),
      providers = Map(provider -> ProviderConfig.ChatGPT()),
      users = accounts
    )

    ZIO.scoped(for {
      writes <- Ref.make(0)
      commit = new AgentFunction[Any] {
        val definition = Git.CommitDefinition
        def execute(call: ExternalFunctionCall) = writes.update(_ + 1).as(ExternalFunctionResult("test signed"))
      }
      inspect = new AgentFunction[Any] {
        val definition = Git.InspectDefinition
        def execute(call: ExternalFunctionCall) = ZIO.succeed(ExternalFunctionResult("test status"))
      }
      configured <- application.TestServerApplication.make(config = config, availableFunctions = Chunk(inspect, commit))
      rpc = new OrchestratorRpc(configured)
      granted <- rpc.openAuthenticatedConnection(aliceId)
      denied <- rpc.openAuthenticatedConnection(bobId)
      claimed <- rpc.openConnection
      viewer <- rpc.openConnection
      _ <- ZIO.addFinalizer(ZIO.foreachDiscard(List(granted, denied, claimed, viewer))(rpc.disconnect))
      _ <- init(rpc, granted, None)
      _ <- init(rpc, denied, None)
      _ <- init(rpc, claimed, Some(alice))
      _ <- init(rpc, viewer, None)
      list = (connection: OrchestratorRpc.Connection, id: AgentId) =>
        rpc
          .handle(JsonRpc.Request(Json.Str("tools"), ToolsList.method, ToolsList.Params(id)).toJson, connection)
          .map(reply => success[ToolsList.Result](reply.get).flatMap(_.functions).map(_.name).toSet)
      preview = (connection: OrchestratorRpc.Connection, id: AgentId) =>
        rpc
          .handle(
            JsonRpc.Request(Json.Str("instructions"), AgentsInstructions.method, AgentsInstructions.Params(id)).toJson,
            connection
          )
          .map(reply => success[AgentsInstructions.Result](reply.get).tools.flatMap(_.functions).map(_.name).toSet)
      invokeCommit = (connection: OrchestratorRpc.Connection, id: AgentId, author: AgentId) => {
        val payload = MessagePayload.ToolCall(
          FunctionCall(
            FunctionCallId.unsafe("git"),
            Git.Commit,
            """{"message":"Run test"}""",
            workspace = WorkspaceContext.Here
          )
        )
        val input = Message(MessageData(author, None, java.time.Instant.EPOCH, payload))
        val request = AgentsInvoke.Params(id, input, author)
        rpc.handle(JsonRpc.Request(Json.Str("commit"), AgentsInvoke.method, request).toJson, connection).map(_.get)
      }
      visible <- list(granted, executable)
      restricted <- ZIO.foreach(List(denied, claimed, viewer))(list(_, executable))
      restrictedAgent <- list(granted, readOnly)
      previewVisible <- preview(granted, executable)
      previewRestricted <- ZIO.foreach(List(denied, claimed, viewer))(preview(_, executable))
      previewAgent <- preview(granted, readOnly)
      results <- ZIO.foreach(List((denied, executable, bob), (claimed, executable, alice), (granted, readOnly, alice)))(
        (connection, id, author) => invokeCommit(connection, id, author)
      )
      before <- writes.get
      result <- invokeCommit(granted, executable, alice)
      after <- writes.get
    } yield {
      assertEquals(previewVisible, visible)
      assertEquals(previewRestricted, restricted)
      assertEquals(previewAgent, restrictedAgent)
      assertEquals(visible, Set(Git.Inspect, Git.Commit))
      assertEquals(restricted, List.fill(3)(Set(Git.Inspect)))
      assertEquals(restrictedAgent, Set(Git.Inspect))
      assert(results.forall(!_.contains("test signed")))
      assertEquals(before, 0)
      assert(result.contains("test signed"))
      assertEquals(after, 1)
    })
  }

  private val restartUsers = Map(
    UserId("alice") -> TestWebSession.users(UserId("alice")).copy(admin = true),
    UserId("bob") -> TestWebSession.users(UserId("bob"))
  )

  testZ("restart requires authenticated configured admin and available support, never a claimed identity or flag") {
    ZIO.scoped(for {
      configured <- application.TestServerApplication.make(config = Config(users = restartUsers))
      calls <- Ref.make(0)
      control <- ServerRestartControl.make(calls.update(_ + 1))
      disabled = new OrchestratorRpc(configured)
      enabled = new OrchestratorRpc(configured, Some(control))
      off <- disabled.openAuthenticatedConnection(UserId("alice"))
      authenticated <- enabled.openAuthenticatedConnection(UserId("alice"))
      ordinary <- enabled.openAuthenticatedConnection(UserId("bob"))
      unknown <- enabled.openAuthenticatedConnection(UserId("unknown"))
      viewer <- enabled.openConnection
      local <- enabled.openConnection
      _ <- ZIO.addFinalizer(
        disabled.disconnect(off) *> ZIO.foreachDiscard(List(authenticated, ordinary, unknown, viewer, local))(
          enabled.disconnect
        )
      )
      beforeInit <- call(enabled, authenticated, ServerRestart.method)
      spoofed <- init(enabled, ordinary, Some(alice))
      offInfo <- init(disabled, off, None)
      onInfo <- init(enabled, authenticated, None)
      ordinaryInfo <- init(enabled, ordinary, None)
      unknownInfo <- init(enabled, unknown, None)
      viewerInfo <- init(enabled, viewer, None)
      localInfo <- init(enabled, local, Some(alice))
      offReply <- call(disabled, off, ServerRestart.method)
      denied <- ZIO.foreach(List(ordinary, unknown, viewer, local))(call(enabled, _, ServerRestart.method))
      clientFlag <- enabled
        .handle(
          JsonRpc
            .Request(
              Json.Str("spoof"),
              Initialize.method,
              Json.Obj("clientName" -> Json.Str("admin"), "admin" -> Json.Bool(true))
            )
            .toJson,
          ordinary
        )
        .map(_.get)
      invalid <- ZIO.foreach(List("command", "service", "path", "admin")) { field =>
        enabled
          .handle(
            JsonRpc.Request(Json.Str("bad"), ServerRestart.method, Json.Obj(field -> Json.Str("untrusted"))).toJson,
            authenticated
          )
          .map(_.get)
      }
      countBefore <- calls.get
      accepted <- call(enabled, authenticated, ServerRestart.method)
      secondAdmin <- enabled.openAuthenticatedConnection(UserId("alice"))
      _ <- ZIO.addFinalizer(enabled.disconnect(secondAdmin))
      _ <- init(enabled, secondAdmin, None)
      duplicate <- call(enabled, secondAdmin, ServerRestart.method)
      ordinaryAfter <- call(enabled, ordinary, ServerRestart.method)
      countAfter <- calls.get
    } yield {
      assertEquals(error(beforeInit).code, ErrorCode.Unauthorized)
      assertEquals(error(spoofed).code, ErrorCode.Forbidden)
      assert(success[Initialize.Result](offInfo).identity.admin)
      assert(!success[Initialize.Result](offInfo).methods.contains(ServerRestart.method))
      assert(success[Initialize.Result](onInfo).identity.admin)
      assert(success[Initialize.Result](onInfo).methods.contains(ServerRestart.method))
      List(ordinaryInfo, unknownInfo, viewerInfo, localInfo).foreach { reply =>
        val info = success[Initialize.Result](reply)
        assert(!info.identity.admin)
        assert(!info.methods.contains(ServerRestart.method))
      }
      // Restart is the only method difference for otherwise identical authenticated Operators.
      assertEquals(
        success[Initialize.Result](onInfo).methods.filterNot(_ == ServerRestart.method),
        success[Initialize.Result](ordinaryInfo).methods
      )
      assertEquals(success[Initialize.Result](viewerInfo).identity.role, Role.Viewer)
      assertEquals(success[Initialize.Result](localInfo).identity.role, Role.Operator)
      assertEquals(error(offReply), JsonRpc.Error.MethodNotFound)
      (denied :+ ordinaryAfter).foreach(reply => assertEquals(error(reply).code, ErrorCode.Forbidden))
      assertEquals(error(clientFlag), JsonRpc.Error.InvalidParams)
      invalid.foreach(reply => assertEquals(error(reply), JsonRpc.Error.InvalidParams))
      assertEquals(countBefore, 0)
      assertEquals(success[ServerRestart.Result](accepted), ServerRestart.Result(true))
      assertEquals(success[ServerRestart.Result](duplicate), ServerRestart.Result(true))
      assertEquals(countAfter, 1)
    })
  }

  testZ("effective web user overrides are used for both administrator identity and restart authorization") {
    ZIO.scoped(for {
      configured <- application.TestServerApplication.make(config = Config(users = restartUsers))
      calls <- Ref.make(0)
      control <- ServerRestartControl.make(calls.update(_ + 1))
      effective = restartUsers.view.mapValues(user => user.copy(admin = !user.admin)).toMap
      rpc = new OrchestratorRpc(configured, Some(control), Some(effective))
      aliceConnection <- rpc.openAuthenticatedConnection(UserId("alice"))
      bobConnection <- rpc.openAuthenticatedConnection(UserId("bob"))
      _ <- ZIO.addFinalizer(rpc.disconnect(aliceConnection) *> rpc.disconnect(bobConnection))
      aliceInfo <- init(rpc, aliceConnection, None)
      bobInfo <- init(rpc, bobConnection, None)
      denied <- call(rpc, aliceConnection, ServerRestart.method)
      accepted <- call(rpc, bobConnection, ServerRestart.method)
      count <- calls.get
    } yield {
      assert(!success[Initialize.Result](aliceInfo).identity.admin)
      assert(!success[Initialize.Result](aliceInfo).methods.contains(ServerRestart.method))
      assert(success[Initialize.Result](bobInfo).identity.admin)
      assert(success[Initialize.Result](bobInfo).methods.contains(ServerRestart.method))
      assertEquals(error(denied).code, ErrorCode.Forbidden)
      assertEquals(success[ServerRestart.Result](accepted), ServerRestart.Result(true))
      assertEquals(count, 1)
    })
  }

  testZ("restart submission failure is sanitized and cannot replay a failed command") {
    ZIO.scoped(for {
      configured <- application.TestServerApplication.make(config = Config(users = restartUsers))
      calls <- Ref.make(0)
      control <- ServerRestartControl.make(calls.update(_ + 1) *> ZIO.fail(new RuntimeException("PRIVATE_DETAIL")))
      rpc = new OrchestratorRpc(configured, Some(control))
      connection <- rpc.openAuthenticatedConnection(UserId("alice"))
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- init(rpc, connection, None)
      first <- call(rpc, connection, ServerRestart.method)
      second <- call(rpc, connection, ServerRestart.method)
      count <- calls.get
    } yield {
      assertEquals(error(first).code, JsonRpc.Error.InternalError.code)
      assert(!first.contains("PRIVATE_DETAIL"))
      assertEquals(error(first), error(second))
      assertEquals(count, 1)
    })
  }

  private def init(
      rpc: OrchestratorRpc,
      connection: OrchestratorRpc.Connection,
      human: Option[AgentId]
  ): UIO[String] =
    rpc
      .handle(
        JsonRpc
          .Request(
            Json.Str("init"),
            Initialize.method,
            Initialize.Params("test", human.map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
          )
          .toJson,
        connection
      )
      .map(_.get)

  private def call(rpc: OrchestratorRpc, connection: OrchestratorRpc.Connection, method: String): UIO[String] =
    rpc.handle(JsonRpc.Request(Json.Str("read"), method, Empty()).toJson, connection).map(_.get)

  private def agents(rpc: OrchestratorRpc, connection: OrchestratorRpc.Connection): UIO[Chunk[AgentId]] =
    call(rpc, connection, AgentsList.method).map(success[Chunk[AgentId]])

  private def error(reply: String): JsonRpc.Error = reply.fromJson[JsonRpc.Failure].fold(fail(_), _.error)
  private def success[A: JsonCodec](reply: String): A = reply.fromJson[JsonRpc.Success[A]].fold(fail(_), _.result)
}
