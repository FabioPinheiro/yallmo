package fmgp.yallmo.server

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse}
import fmgp.yallmo.orchestration.SessionId
import java.nio.file.{Files, Path}
import java.util.Comparator
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import zio.json.*
import zio.json.ast.Json
import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import zio.*

final class OrchestratorServerLoggingSuite extends FunSuite {
  import MainServer.{Options, parse}

  test("live PCM, preview text, hints and engine credentials are excluded from RPC tracing") {
    val payloads = List(
      """{"jsonrpc":"2.0","method":"audio.append","params":{"dataBase64":"PRIVATE_LIVE"}}""",
      """{"jsonrpc":"2.0","method":"audio.update","params":{"update":{"TextPartial":{"text":"PRIVATE_LIVE"}}}}""",
      """{"jsonrpc":"2.0","method":"audio.update","params":{"update":{"Completed":{"transcript":"PRIVATE_LIVE"}}}}""",
      """{"result":{"authToken":"PRIVATE_LIVE","hotwords":["PRIVATE_LIVE"]}}"""
    )
    payloads.foreach(payload => assert(!RpcWire.tracePayload(payload).contains("PRIVATE_LIVE")))
  }

  test("startup defaults to INFO and accepts reordered/equal-syntax options") {
    assertEquals(
      parse(List("--config=config.json", "--storage", "sessions")),
      Right(Options(Path.of("sessions"), Path.of("config.json")))
    )
    assertEquals(
      parse(List("--config=config.json", "--log-level=DeBuG", "--port", "8081", "--storage=sessions")),
      Right(Options(Path.of("sessions"), Path.of("config.json"), 8081, LogLevel.Debug))
    )
    assertEquals(
      parse(List("--config=config.json", "--log-level", "trace", "--storage", "sessions")),
      Right(Options(Path.of("sessions"), Path.of("config.json"), 8080, LogLevel.Trace))
    )
  }

  test("all supported levels parse in either syntax, case-insensitively") {
    val levels = List(
      "trace" -> LogLevel.Trace,
      "debug" -> LogLevel.Debug,
      "info" -> LogLevel.Info,
      "warning" -> LogLevel.Warning,
      "error" -> LogLevel.Error,
      "fatal" -> LogLevel.Fatal,
      "off" -> LogLevel.None
    )
    levels.foreach { case (name, level) =>
      assertEquals(
        parse(List("--config=config.json", "--storage", "sessions", s"--log-level=$name")).map(_.logLevel),
        Right(level)
      )
      assertEquals(
        parse(
          List("--config=config.json", "--log-level", name.toUpperCase(java.util.Locale.ROOT), "--storage", "sessions")
        ).map(_.logLevel),
        Right(level)
      )
    }
  }

  test("invalid, duplicate, missing and unknown options are rejected") {
    List(
      List("--storage", "sessions", "--log-level", "nope"),
      List("--storage", "sessions", "--log-level"),
      List("--storage", "sessions", "--log-level="),
      List("--storage", "sessions", "--log-level=info", "--log-level=trace"),
      List("--storage", "sessions", "--port=0"),
      List("--storage", "sessions", "--port=65536"),
      List("--storage", "sessions", "--port=private-value"),
      List("--storage", "sessions", "--port"),
      List("--storage", "sessions", "--unknown=ignored"),
      List("--storage", "sessions", "--storage=other"),
      List("--storage="),
      List("--log-level=debug"),
      Nil
    ).foreach(args => assert(parse("--config=config.json" :: args).isLeft, args.toString))
  }

  test("minimum levels filter real severities rather than relabeling statements") {
    val messages = new CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { messages.add(line); () })
    run(ZIO.scoped {
      MainServer.configureLogging(LogLevel.Warning, capture).build *>
        (ZIO.logTrace("trace marker") *> ZIO.logDebug("debug marker") *> ZIO.logInfo("info marker") *>
          ZIO.logWarning("warning marker") *> ZIO.logError("error marker") *> ZIO.logFatal("fatal marker"))
    })
    val lines = messages.asScala.toVector
    assertEquals(lines.size, 3)
    assert(lines.exists(line => line.contains("level=WARN") && line.contains("warning marker")))
    assert(lines.exists(line => line.contains("level=ERROR") && line.contains("error marker")))
    assert(lines.exists(line => line.contains("level=FATAL") && line.contains("fatal marker")))
    run(ZIO.scoped {
      MainServer.configureLogging(LogLevel.None, capture).build *>
        (ZIO.logFatal("suppressed fatal") *> LogLevel.None(ZIO.log("suppressed OFF-severity statement")))
    })
    assertEquals(messages.size(), 3)
  }

  test("INFO records each established connection and disconnect with the same connection ID, without payloads") {
    val lines = exchange(LogLevel.Info)
    val connected = lines.filter(_.contains("WebSocket connected"))
    val disconnected = lines.filter(_.contains("WebSocket disconnected"))
    assertEquals(connected.size, 1)
    assertEquals(disconnected.size, 1)
    val id = "connectionId=([0-9a-f-]{36})".r
      .findFirstMatchIn(connected.head)
      .map(_.group(1))
      .getOrElse(fail("Missing connection ID"))
    assert(disconnected.head.contains(s"connectionId=$id"))
    assert(connected.head.contains("peer="))
    assert(!lines.exists(_.contains("RPC incoming")))
    assert(!lines.exists(_.contains("PRIVATE_TRANSCRIPT")))
  }

  test("DEBUG records message direction/byte counts but not full RPC data") {
    val lines = exchange(LogLevel.Debug)
    assert(lines.exists(_.contains("RPC incoming bytes=")))
    assert(lines.exists(_.contains("RPC outgoing bytes=")))
    assert(!lines.exists(_.contains("payload=")))
    assert(!lines.exists(_.contains("PRIVATE_TRANSCRIPT")))
    assert(!lines.exists(_.contains("AAH/")))
  }

  test("DEBUG subscription lifecycle identifies scopes, nonces and exact active counts per connection") {
    val logs = new CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    val (connectionId, inventoryId, sessionId) = run(ZIO.scoped(for {
      _ <- MainServer.configureLogging(LogLevel.Debug, capture).build
      backend <- application.TestServerApplication.make()
      rpc = new OrchestratorRpc(backend)
      connection <- rpc.openConnection
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
      _ <- rpc.handle(
        JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("audit")).toJson,
        connection
      )
      inventory <- rpc.handle(
        JsonRpc
          .Request(
            Json.Str("inventory"),
            EventsSubscribe.method,
            EventsSubscribe.Params("inventory-audit", SubscriptionScope.Sessions())
          )
          .toJson,
        connection
      )
      session <- rpc.handle(
        JsonRpc
          .Request(
            Json.Str("session"),
            EventsSubscribe.method,
            EventsSubscribe.Params("session-audit", SubscriptionScope.Session(SessionId.unsafe("waiting")))
          )
          .toJson,
        connection
      )
      inventoryId = inventory.get.fromJson[JsonRpc.Success[EventsSubscribe.Result]].toOption.get.result.subscriptionId
      sessionId = session.get.fromJson[JsonRpc.Success[EventsSubscribe.Result]].toOption.get.result.subscriptionId
      _ <- rpc.handle(
        JsonRpc.Request(Json.Str("stop"), EventsUnsubscribe.method, EventsUnsubscribe.Params(inventoryId)).toJson,
        connection
      )
      _ <- rpc.disconnect(connection)
    } yield (connection.id.toString, inventoryId, sessionId)))
    val registered = logs.asScala.filter(_.contains("Event subscription registered")).toVector
    val stopped = logs.asScala.filter(_.contains("Event subscription stopped")).toVector
    assertEquals(registered.size, 2)
    assertEquals(stopped.size, 2)
    assert(registered.head.contains(s"subscriptionId=$inventoryId"))
    assert(registered.head.contains("inventory-audit") && registered.head.contains("scope={\"kind\":\"inventory\"}"))
    assert(registered.head.contains("activeSubscriptions=1"))
    assert(registered.last.contains(s"subscriptionId=$sessionId"))
    assert(registered.last.contains("scope={\"kind\":\"session\",\"sessionId\":\"waiting\"}"))
    assert(registered.last.contains("activeSubscriptions=2"))
    assert(stopped.head.contains("activeSubscriptions=1"))
    assert(stopped.last.contains("activeSubscriptions=0"))
    assert((registered ++ stopped).forall(_.contains(s"connectionId=$connectionId")))
    assert(!logs.asScala.exists(_.contains("payload=")))
  }

  test("TRACE emits RPC directions without binary content, while OFF suppresses application logs") {
    val lines = exchange(LogLevel.Trace)
    assert(lines.exists(line => line.contains("RPC incoming payload=") && line.contains("sessions.get")))
    assert(lines.exists(line => line.contains("RPC outgoing payload=")))
    assert(!lines.exists(_.contains("PRIVATE_TRANSCRIPT")))
    assert(!lines.exists(_.contains("AAH/")))
    assert(lines.exists(_.contains("<redacted>")))
    assert(lines.filter(_.contains("payload=")).forall(_.contains("connectionId=")))
    assertEquals(exchange(LogLevel.None), Vector.empty)
  }

  test("TRACE redaction covers batch fields, escaped field names, responses and malformed JSON") {
    List(
      """[{"params":{"dataBase64":"PRIVATE_BINARY"}},{"result":{"dataBase64":"PRIVATE_BINARY"}}]""",
      """{"params":{"data\u0042ase64":"PRIVATE_BINARY"}}""",
      """{"params":{"dataBase64":"PRIVATE_BINARY""""
    ).foreach { payload => assert(!RpcWire.tracePayload(payload).contains("PRIVATE_BINARY")) }
  }

  test("TRACE redacts OAuth URLs, attempt IDs and tokens in batches and escaped keys") {
    List(
      """[{"params":{"redirectUrl":"PRIVATE_OAUTH"}},{"result":{"authorizationUrl":"PRIVATE_OAUTH","attemptId":"PRIVATE_OAUTH"}}]""",
      """{"params":{"redirect\u0055rl":"PRIVATE_OAUTH"}}""",
      """{"accessToken":"PRIVATE_OAUTH","refreshToken":"PRIVATE_OAUTH","codeVerifier":"PRIVATE_OAUTH"}""",
      """{"method":"providers.login.complete","params":{"wrongField":"PRIVATE_OAUTH"}}""",
      """{"params":{"redirectUrl":"PRIVATE_OAUTH""""
    ).foreach(payload => assert(!RpcWire.tracePayload(payload).contains("PRIVATE_OAUTH")))
  }

  test("missing session messages log the original storage cause while RPC replies remain sanitized") {
    val logs = new CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    val missing = MessageId.sha256("missing-message")
    run(ZIO.scoped {
      for {
        root <- ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("yallmo-rpc-logging-"))) { root =>
          ZIO.attemptBlocking {
            val paths = Files.walk(root)
            try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
            finally paths.close()
          }.orDie
        }
        author = AgentId("author")
        backend <- application.TestServerApplication.make(
          Chunk(new Agent[Any] {
            val id = author
            def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
              ZIO.dieMessage("Reading a broken session must not execute an agent")
          }),
          Some(root)
        )
        master = backend.application.master
        session = SessionId.unsafe("broken")
        _ <- master.createSession(session, Chunk(author))
        _ <- master.append(session, author, Chunk(MessagePayload.User("PRIVATE_TRANSCRIPT")))
        _ <- ZIO.attemptBlocking(
          Files.writeString(
            root.resolve("refs/sessions/broken.json"),
            s"""{"agentIds":["author"],"head":"${MessageId.value(missing)}"}"""
          )
        )
        rpc = new OrchestratorRpc(backend)
        connection <- rpc.openConnection
        _ <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("init"),
              Initialize.method,
              Initialize.Params("logging-test", None)
            )
            .toJson,
          connection
        )
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        listed <- rpc.handle(JsonRpc.Request(Json.Str("list"), SessionsList.method, Empty()).toJson, connection)
        loaded <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("get"),
              SessionsGet.method,
              SessionsGet.Params(session)
            )
            .toJson,
          connection
        )
        waiting <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("waiting"),
              EventsSubscribe.method,
              EventsSubscribe.Params("waiting", SubscriptionScope.Session(SessionId.unsafe("not-created")))
            )
            .toJson,
          connection
        )
        scoped <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("broken-feed"),
              EventsSubscribe.method,
              EventsSubscribe.Params("broken", SubscriptionScope.Session(session))
            )
            .toJson,
          connection
        )
        // Failed bootstrap closes only itself; the independent waiting subscription remains active.
        waitingId = waiting.get.fromJson[JsonRpc.Success[EventsSubscribe.Result]].toOption.get.result.subscriptionId
        _ <- rpc.handle(
          JsonRpc
            .Request(Json.Str("unsubscribe"), EventsUnsubscribe.method, EventsUnsubscribe.Params(waitingId))
            .toJson,
          connection
        )
        capacity <- ZIO.collectAll(List.fill(128)(master.events.subscribe))
        _ <- ZIO.foreachDiscard(capacity)(_.close)
        noCreation <- ZIO.attemptBlocking(!Files.exists(root.resolve("refs/sessions/not-created.json")))
        notFound <- rpc.handle(
          JsonRpc
            .Request(
              Json.Str("absent"),
              SessionsGet.method,
              SessionsGet.Params(SessionId.unsafe("absent"))
            )
            .toJson,
          connection
        )
      } yield {
        List(listed.get, loaded.get, scoped.get).foreach { reply =>
          assertEquals(reply.fromJson[JsonRpc.Failure].toOption.get.error, JsonRpc.Error.InternalError)
          assert(!reply.contains(MessageId.value(missing)))
          assert(!reply.contains("PRIVATE_TRANSCRIPT"))
        }
        assertEquals(notFound.get.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.NotFound)
        val baseline = waiting.get.fromJson[JsonRpc.Success[EventsSubscribe.Result]].toOption.get.result
        assert(baseline.messages.isEmpty && baseline.sessions.isEmpty && noCreation)
        val errors = logs.asScala.filter(_.contains("level=ERROR")).toVector
        assertEquals(errors.size, 3)
        assert(errors.forall(_.contains("session refers to missing message")))
        assert(errors.forall(_.contains(MessageId.value(missing))))
        assert(errors.exists(_.contains("rpcMethod=sessions.list")))
        assert(errors.exists(line => line.contains("rpcMethod=sessions.get") && line.contains("sessionId=broken")))
        assert(!logs.asScala.exists(_.contains("PRIVATE_TRANSCRIPT")))
      }
    })
  }

  private def exchange(level: LogLevel): Vector[String] = {
    val messages = new CopyOnWriteArrayList[String]()
    val disconnected = new CountDownLatch(1)
    val capture = ZLogger.default.map { line =>
      messages.add(line)
      if line.contains("WebSocket disconnected") then disconnected.countDown()
      ()
    }
    run(ZIO.scoped {
      for {
        _ <- MainServer.configureLogging(level, capture).build
        backend <- application.TestServerApplication.make(Chunk(new Agent[Any] {
          val id = AgentId("human")
          def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] = ZIO.dieMessage("No agent execution")
        }))
        master = backend.application.master
        session = SessionId.unsafe("logging-test")
        _ <- master.createSession(session, Chunk(AgentId("human")))
        _ <- master.append(session, AgentId("human"), Chunk(MessagePayload.User("PRIVATE_TRANSCRIPT")))
        blob = BlobId.fresh()
        _ <- master.appendWithBlobBytes(
          session,
          AgentId("human"),
          MessagePayload.AudioAttachment(blob, AudioFormat.Wav),
          Chunk[Byte](0, 1, -1)
        )
        port <- fmgp.yallmo.server.TestWebSession.start(backend)
        client <- fmgp.yallmo.server.TestWebSession.connect(s"ws://127.0.0.1:$port/rpc")
        _ <- client.loadSession(session)
        _ <- client.readBlob(blob)
        _ <- client.close
        _ <- ZIO.when(level != LogLevel.None) {
          ZIO
            .attemptBlocking(disconnected.await(3, TimeUnit.SECONDS))
            .flatMap(done => ZIO.fail(new AssertionError("No disconnection log")).unless(done))
        }
      } yield ()
    })
    val lines = messages.asScala.toVector
    assert(
      !lines.exists(_.contains(TestWebSession.password)),
      "HTTP login credentials must never enter logs, even at TRACE"
    )
    lines
  }

  private def run[A](effect: ZIO[Any, Any, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe
        .run(effect.timeoutFail(new AssertionError("Logging test timed out"))(10.seconds))
        .getOrThrowFiberFailure()
    }
}
