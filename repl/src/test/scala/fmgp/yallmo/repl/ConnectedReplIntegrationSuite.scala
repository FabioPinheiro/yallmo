package fmgp.yallmo.repl

import fmgp.yallmo.model.*
import fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.server.{OrchestratorWSClient, OrchestratorWSServer}
import fmgp.yallmo.repl.terminal.TerminalRepl
import fmgp.yallmo.orchestration.config.{AgentCapabilities, AgentConfig, Config, ProviderConfig, ProviderId}
import fmgp.yallmo.server.application.{ServerApplication, ServerExecutionService}
import fmgp.yallmo.tool.*
import java.nio.file.{Files, Path}
import java.util.Comparator
import zio.http.{Version as HttpVersion, *}
import zio.json.*
import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import org.jline.terminal.impl.DumbTerminal
import munit.FunSuite
import zio.{Config as _, *}

final class ConnectedReplIntegrationSuite extends FunSuite {
  // Precomputed random-salt PBKDF2-HMAC-SHA256 for test-only-password (600000 iterations, 256 bits).
  private val secretHash =
    "pbkdf2-sha256$600000$5e4cc277bd4608c3d6156f176056cab9$7db75a63d7d1f3b7378107b336b0aaed7014d26f883abf6e2c3d602831b68a37"
  private val agentId = AgentId("server-agent")
  private val human = AgentId("user-claimed-human")
  private val id = SessionId.unsafe("server-session")
  private def backend = configured(
    _ => ZIO.dieMessage("Read requests must not call providers"),
    configuration =>
      configuration.copy(agents = configuration.agents.map { case (_, definition) => agentId -> definition })
  )

  test("actual launch reads a separate WS master freshly, publishes human metadata and cleans presence on scope exit") {
    run(ZIO.scoped {
      for {
        configured <- backend
        service = configured.application.master
        _ <- service.createSession(id, Chunk(agentId))
        _ <- service.append(id, agentId, Chunk(MessagePayload.Assistant("before")))
        removed <- Promise.make[Nothing, Unit]
        runtime <- ZIO.runtime[Any]
        _ <- Runtime
          .addLogger(ZLogger.default.map { line =>
            if line.contains("Viewer identity removed") then
              Unsafe.unsafe { u ?=>
                runtime.unsafe.run(removed.succeed(())).getOrThrowFiberFailure()
              }
            ()
          })
          .build
        port <- new OrchestratorWSServer(configured).start(0)
        options <- ZIO
          .fromEither(
            ReplLaunchOptions.parse(
              Chunk(
                "--user-name",
                "claimed-human",
                "--server",
                s"ws://127.0.0.1:$port/rpc",
                "--log-level",
                "debug"
              )
            )
          )
          .mapError(new IllegalArgumentException(_))
        _ <- ZIO.scoped {
          launchAuthenticated(
            options,
            app =>
              for {
                _ <- ZIO.succeed {
                  assert(app.canSubmit)
                  assert(app.agentChoices.exists(_.id == agentId))
                  assert(!app.agentChoices.exists(_.id == human))
                  assertEquals(app.userId, human)
                  assertEquals(app.initialState.logLevel, LogLevel.Debug)
                }
                selected <- app.selectAgent(agentId)
                resumed <- selected.submit(selected.initialState, "/session resume server-session")
                _ <- service.append(id, agentId, Chunk(MessagePayload.Assistant("after")))
                refreshed <- selected.submit(resumed.state, "/history")
                _ <- ZIO.succeed {
                  val snapshot = refreshed.events.head.asInstanceOf[ReplEvent.SnapshotTranscript]
                  assertEquals(snapshot.messages.map(_.content.get), Chunk("before", "after"))
                  assertEquals(selected.initialState.logLevel, LogLevel.Debug)
                  assertEquals(refreshed.state.logLevel, LogLevel.Debug)
                }
              } yield ()
          )
        }
        _ <- removed.await
        _ <- ZIO.sleep(210.millis) // Login admission also applies to reconnects.
        observer <- OrchestratorWSClient
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            userId = Some(UserId("observer")),
            password = Some("test-only-password")
          )
          .mapError(error => new Exception(error.toString))
        ids <- observer.listAgentIds.mapError(error => new Exception(error.toString))
      } yield assertEquals(ids.toSet, Set(agentId, AgentId("user-observer"), AgentId("web-user-observer")))
    })
  }

  test("unavailable server exits with a fixed error without starting the terminal") {
    val socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress)
    val port = socket.getLocalPort
    socket.close()
    run(ZIO.scoped {
      launchAuthenticated(
        ReplLaunchOptions("human", server = s"ws://127.0.0.1:$port/rpc"),
        _ => ZIO.dieMessage("terminal must not start")
      ).either
        .map { result =>
          assertEquals(
            result.left.toOption.map(_.getMessage),
            Some("Connected REPL connection failed; no local fallback.")
          )
        }
    })
  }

  test("unavailable default server fails without retry or terminal startup") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        result <- launchAuthenticated(
          ReplLaunchOptions("human"),
          _ => ZIO.dieMessage("terminal must not start"),
          connect = (endpoint, user) => {
            assertEquals(endpoint, "ws://127.0.0.1:8080/rpc")
            assertEquals(user, UserId("human"))
            calls.update(_ + 1) *> ZIO.fail(fmgp.yallmo.server.OrchestratorClient.Error.Disconnected)
          }
        ).either
        attempts <- calls.get
      } yield {
        assertEquals(attempts, 1)
        assertEquals(
          result.left.toOption.map(_.getMessage),
          Some("Connected REPL connection failed; no local fallback.")
        )
      }
    })
  }

  test("invalid direct username is rejected before connecting") {
    for name <- List("", " ", "\t\n") do
      run(ZIO.scoped {
        launchAuthenticated(
          ReplLaunchOptions(name, server = "not-an-endpoint"),
          _ => ZIO.dieMessage("terminal must not start")
        ).either
          .map(result => assertEquals(result.left.toOption.map(_.getMessage), Some("Invalid --user-name.")))
      })
  }

  test("absent --server connects to the default server rather than bootstrapping locally") {
    run(ZIO.scoped {
      for {
        configured <- backend
        port <- new OrchestratorWSServer(configured).start(0)
        options <- ZIO
          .fromEither(ReplLaunchOptions.parse(Chunk("--user-name=claimed-human")))
          .mapError(new IllegalArgumentException(_))
        entered <- Ref.make(false)
        _ <- launchAuthenticated(
          options,
          app =>
            ZIO.succeed {
              assert(app.canSubmit)
              assertEquals(app.userId, human)
            } *> entered.set(true),
          connect = (endpoint, user) => {
            assertEquals(endpoint, "ws://127.0.0.1:8080/rpc")
            OrchestratorWSClient.connect(
              s"ws://127.0.0.1:$port/rpc",
              userId = Some(user),
              clientName = "yallmo-repl",
              password = Some("test-only-password")
            )
          }
        )
        connected <- entered.get
      } yield assert(connected)
    })
  }

  test("connected launch drives the existing terminal byte seam with no recorder, browser or provider login") {
    run(ZIO.scoped {
      for {
        configured <- backend
        port <- new OrchestratorWSServer(configured).start(0)
        output = new ByteArrayOutputStream
        terminal <- ZIO.acquireRelease(ZIO.attempt {
          val terminal = new DumbTerminal(
            "connected-test",
            "xterm",
            new ByteArrayInputStream("i/help\n/session list\n/exit\n".getBytes(UTF_8)),
            output,
            UTF_8
          )
          terminal.setSize(new org.jline.terminal.Size(120, 35))
          terminal
        })(terminal => ZIO.attempt(terminal.close()).ignore)
        _ <- launchAuthenticated(
          ReplLaunchOptions("human", server = s"ws://127.0.0.1:$port/rpc"),
          app => TerminalRepl.runConnectedWithTerminal(app, terminal)
        )
      } yield {
        assert(!output.toString(UTF_8).contains("Browser audio setup"))
        assert(output.toString(UTF_8).contains("/session list"))
        assert(output.toString(UTF_8).contains("/exit"))
      }
    })
  }

  test("configured launch submits terminal prompt to separate server storage without local bootstrap or voice") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        app <- configured(_ => calls.update(_ + 1).as(providerAnswer))
        port <- new OrchestratorWSServer(app).start(0)
        output = new ByteArrayOutputStream
        terminal <- ZIO.acquireRelease(ZIO.attempt {
          val terminal = new DumbTerminal(
            "operator-test",
            "xterm",
            new ByteArrayInputStream("ihello\n/debug request\n/history\n/exit\n".getBytes(UTF_8)),
            output,
            UTF_8
          )
          terminal.setSize(new org.jline.terminal.Size(120, 35))
          terminal
        })(terminal => ZIO.attempt(terminal.close()).ignore)
        _ <- launchAuthenticated(
          ReplLaunchOptions(
            "claimed-human",
            agentId = Some(AgentId("bob")),
            server = s"ws://127.0.0.1:$port/rpc",
            logLevel = LogLevel.Debug
          ),
          connected => {
            assert(connected.canSubmit)
            assert(connected.canReadRequests)
            assertEquals(connected.agentChoices.map(_.id), Vector(AgentId("bob")));
            assertEquals(connected.initialState.logLevel, LogLevel.Debug)
            TerminalRepl.runConnectedWithTerminal(connected, terminal)
          }
        )
        sessions <- app.application.master.listSessions
        stored <- app.application.master.loadSession(sessions.head.id)
        count <- calls.get
      } yield {
        assertEquals(count, 1); assertEquals(sessions.size, 1)
        assertEquals(stored.messages.map(_.agentId), Chunk(human, AgentId("bob")))
        assertEquals(
          stored.messages.map(_.payload),
          Chunk(MessagePayload.User("hello"), MessagePayload.Assistant("server answer"))
        )
        assert(!output.toString(UTF_8).contains("Browser audio setup"))
      }
    })
  }

  test(
    "first-submit wait loss recovers the session from the list; same socket reads work; reconnect history sees detached completion"
  ) {
    run(ZIO.scoped {
      for {
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        calls <- Ref.make(0)
        app <- configured(_ => calls.update(_ + 1) *> entered.succeed(()) *> release.await.as(providerAnswer))
        port <- new OrchestratorWSServer(app).start(0)
        client <- OrchestratorWSClient
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            userId = Some(UserId(AgentId.value(human).stripPrefix("user-"))),
            password = Some("test-only-password")
          )
          .mapError(error => new Exception(error.toString))
        connected <- ConnectedReplApplication.make(client, human, Some(AgentId("bob")))
        created <- connected.submit(connected.initialState, "/new detached")
        wait <- connected.submit(created.state, "keep running").fork
        _ <- entered.await
        resumedDuring <- connected.submit(created.state, "/session resume detached")
        during <- connected.submit(resumedDuring.state, "/history")
        list <- connected.submit(created.state, "/session list")
        busy <- connected.submit(during.state, "must not append")
        _ <- client.close
        lost <- wait.join
        _ <- release.succeed(())
        _ <- ZIO.sleep(210.millis) // Login admission also applies to reconnects.
        observer <- OrchestratorWSClient
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            userId = Some(UserId(AgentId.value(human).stripPrefix("user-"))),
            password = Some("test-only-password")
          )
          .mapError(error => new Exception(error.toString))
        reconnected <- ConnectedReplApplication.make(observer, human, Some(AgentId("bob")))
        resumed <- reconnected.submit(reconnected.initialState, "/session resume detached")
        complete <- (ZIO.yieldNow *> reconnected.submit(resumed.state, "/history"))
          .repeatUntil(_.events.head.asInstanceOf[ReplEvent.SnapshotTranscript].messages.size == 2)
        forbidden <- ZIO.foreach(List("/tools", "/debug print", "/voice", "/tts"))(
          reconnected.submit(complete.state, _)
        )
        count <- calls.get
      } yield {
        assertEquals(lost.state.sessionId, None); assert(lost.state.remoteSubmissionUncertain);
        assert(lost.events.toString.contains("unknown"))
        assertEquals(
          during.events.head.asInstanceOf[ReplEvent.SnapshotTranscript].messages.map(_.content.get),
          Chunk("keep running")
        )
        assert(list.events.head.isInstanceOf[ReplEvent.SessionList])
        assertEquals(busy.state, during.state); assert(busy.events.toString.contains("busy"))
        assertEquals(count, 1)
        assertEquals(
          complete.events.head.asInstanceOf[ReplEvent.SnapshotTranscript].messages.map(_.content.get),
          Chunk("keep running", "server answer")
        );
        assert(complete.state.remoteResetContinuation)
        assert(complete.state.remoteHeadMessageId.nonEmpty)
        assert(forbidden.forall(_.state == complete.state))
        assert(
          forbidden.forall(
            _.events.forall(event =>
              event.isInstanceOf[ReplEvent.Unavailable] || event.isInstanceOf[ReplEvent.InputRejected]
            )
          )
        )
      }
    })
  }

  test("connected provider login uses the same real WebSocket and activates a cached logged-out agent") {
    val account = ProviderId.unsafe("account")
    val payload = java.util.Base64.getUrlEncoder.withoutPadding
      .encodeToString("""{"https://api.openai.com/auth":{"chatgpt_account_id":"synthetic-account"}}""".getBytes(UTF_8))
    val access = s"header.$payload.signature"
    run(ZIO.scoped {
      for {
        exchanges <- Ref.make(0)
        generations <- Ref.make(Vector.empty[String])
        entered <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        app <- configured(
          request =>
            if request.url.toString == "https://auth.openai.com/oauth/token" then
              request.body.asString.flatMap(body =>
                exchanges.update(_ + 1) *>
                  (if body.contains("code=deadline-test") then entered.succeed(()) *> release.await else ZIO.unit).as(
                    Response.text(
                      ujson.write(
                        ujson
                          .Obj("access_token" -> access, "refresh_token" -> "server-only-refresh", "expires_in" -> 3600)
                      )
                    )
                  )
              )
            else
              generations
                .update(_ :+ request.headers.get("Authorization").getOrElse(""))
                .as(
                  Response.text(
                    "data: " + ujson.write(
                      ujson.Obj(
                        "type" -> "response.done",
                        "response" -> ujson.Obj(
                          "status" -> "completed",
                          "output" -> ujson.Arr(
                            ujson.Obj(
                              "type" -> "message",
                              "content" -> ujson.Arr(ujson.Obj("type" -> "output_text", "text" -> "logged in"))
                            )
                          )
                        )
                      )
                    ) + "\n\n"
                  )
                )
          ,
          _ =>
            Config(
              agents = Map(
                AgentId("bob") -> AgentConfig(
                  "ChatGPTAgent",
                  Seq(account),
                  zio.json.ast.Json.Obj("model" -> zio.json.ast.Json.Str("test")),
                  capabilities = AgentCapabilities(functions = Some(Set.empty))
                )
              ),
              providers = Map(account -> ProviderConfig.ChatGPT())
            )
        )
        cached <- app.application.resolve(AgentId("bob"))
        port <- new OrchestratorWSServer(app).start(0)
        client <- OrchestratorWSClient
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            userId = Some(UserId(AgentId.value(human).stripPrefix("user-"))),
            password = Some("test-only-password")
          )
          .mapError(error => new Exception(error.toString))
        connected <- ConnectedReplApplication.make(client, human, Some(AgentId("bob")))
        providers = connected.connectedProviders.get
        before <- providers.list.mapError(_ => new Exception("Provider list failed"))
        url <- Ref.make("")
        interaction = new LoginInteraction {
          def show(message: String): Task[Unit] =
            if message.startsWith("Open this OpenAI login URL") then url.set(message.linesIterator.drop(1).mkString)
            else ZIO.unit
          def readRedirect: Task[Option[String]] = url.get.map(value => Some(callback(value, "private-callback-code")))
          def awaitCancellation: Task[Unit] = ZIO.never
        }
        result <- providers.run(account, LoginMethod.Browser, interaction)
        sessionsBeforePrompt <- app.application.master.listSessions
        after <- providers.list.mapError(_ => new Exception("Provider list failed"))
        turn <- connected.submit(connected.initialState, "hello after login")
        active <- app.application.resolve(AgentId("bob"))
        sent <- generations.get
        next <- client
          .startProviderLogin(fmgp.yallmo.server.protocol.YallmoProtocol.ProvidersLoginStart.Params("account"))
          .mapError(error => new Exception(error.toString))
        noReadDeadline = new Clock {
          export Clock.ClockLive.{currentTime, currentDateTime, instant, javaClock, localDateTime, nanoTime, scheduler}
          def sleep(duration: => Duration)(using Trace): UIO[Unit] =
            if duration == 15.seconds then
              ZIO.dieMessage("Login completion must not use the short client read deadline")
            else Clock.ClockLive.sleep(duration)
        }
        completion <- client
          .completeProviderLogin(
            fmgp.yallmo.server.protocol.YallmoProtocol.ProvidersLoginComplete
              .Params(next.attemptId, callback(next.authorizationUrl, "deadline-test"))
          )
          .withClock(noReadDeadline)
          .fork
        _ <- entered.await
        waiting <- completion.poll
        _ <- release.succeed(())
        completed <- completion.join.mapError(error => new Exception(error.toString))
        count <- exchanges.get
        _ <- client
          .cancelProviderLogin(fmgp.yallmo.server.protocol.YallmoProtocol.ProvidersLoginCancel.Params(next.attemptId))
          .mapError(error => new Exception(error.toString))
      } yield {
        assertEquals(result, ProviderLoginService.Result.Activated)
        assertEquals(before.head.credentials, fmgp.yallmo.server.application.ProviderCatalog.CredentialStatus.LoggedOut)
        assertEquals(after.head.credentials, fmgp.yallmo.server.application.ProviderCatalog.CredentialStatus.Configured)
        assertEquals(sessionsBeforePrompt, Chunk.empty)
        assertEquals(
          turn.events.collect { case ReplEvent.SnapshotDelta(messages) => messages.map(_.content.get) }.flatten,
          Chunk("hello after login", "logged in")
        )
        assertEquals(sent, Vector(s"Bearer $access"))
        assert(!(cached.adapter eq active.adapter))
        assertEquals(connected.selectedAgentId, Some(AgentId("bob")))
        assertEquals(waiting, None)
        assert(!completed.restartRequired)
        assertEquals(count, 2)
        assertEquals(connected.providerCatalog, None)
        assertEquals(connected.providerLogin, None)
      }
    })
  }

  private def callback(url: String, code: String): String = {
    val state = java.net.URI.create(url).getRawQuery.split("&").find(_.startsWith("state=")).get.stripPrefix("state=")
    s"http://localhost:1455/auth/callback?code=$code&state=$state"
  }

  private def launchAuthenticated(
      options: ReplLaunchOptions,
      terminal: ConnectedReplApplication => Task[Unit],
      connect: (String, UserId) => ZIO[
        Scope,
        fmgp.yallmo.server.OrchestratorClient.Error,
        fmgp.yallmo.server.OrchestratorClient
      ] = (endpoint, user) =>
        OrchestratorWSClient.connect(endpoint, userId = Some(user), password = Some("test-only-password"))
  ): ZIO[Scope, Throwable, Unit] = ReplMain.launch(options, terminal, connect)

  private def providerAnswer =
    Response.text("""{"choices":[{"message":{"role":"assistant","content":"server answer"},"finish_reason":"stop"}]}""")

  private def configured(
      respond: Request => Task[Response],
      configuration: Config => Config = identity
  ): ZIO[Scope, Throwable, ServerExecutionService] =
    for {
      root <- ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("yallmo-repl-server-"))) { root =>
        ZIO.attemptBlocking {
          val paths = Files.walk(root)
          try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
          finally paths.close()
        }.orDie
      }
      provider = ProviderId.unsafe("fake")
      config = Config(
        agents = Map(
          AgentId("bob") -> AgentConfig(
            "OAIAgent",
            Seq(provider),
            zio.json.ast.Json.Obj("model" -> zio.json.ast.Json.Str("fake-model")),
            capabilities = AgentCapabilities(functions = Some(Set.empty))
          )
        ),
        providers = Map(provider -> ProviderConfig.OAI("http://fake.invalid/v1"))
      )
      path <- ZIO.attemptBlocking(
        Files.writeString(
          root.resolve("private-config.json"),
          configuration(config)
            .copy(users =
              Map(
                UserId("claimed-human") -> User(UserId("claimed-human"), secretHash),
                UserId("human") -> User(UserId("human"), secretHash),
                UserId("observer") -> User(UserId("observer"), secretHash)
              )
            )
            .toJson
        )
      )
      service <- ServerApplication
        .open(root, path, Some(root))
        .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(respond)) ++ tools)
    } yield service

  private val tools: ULayer[ServerApplication.ToolEnvironment] = {
    def unexpected[A]: UIO[A] = ZIO.dieMessage("connected test executed a local tool")

    val bash = new BashExecutor {
      def isAvailable: UIO[Boolean] = ZIO.succeed(false)
      def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] =
        unexpected
    }
    val git = new GitClient {
      def isAvailable: UIO[Boolean] = ZIO.succeed(false)
      def isWorkTree(workspace: Path): UIO[Boolean] = unexpected
      def status(workspace: Path): IO[GitError, CommandOutput] = unexpected
      def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] = unexpected
      def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] = unexpected
      def commitSigned(workspace: Path, message: String) = ZIO.dieMessage("Unexpected Git commit")
    }
    val scala = new ScalaExecutor {
      def isAvailable: UIO[Boolean] = ZIO.succeed(false)
      def execute(
          code: String,
          timeout: Duration,
          maxOutputBytes: Int,
          dependencies: Seq[String]
      ): Task[ExternalFunctionResult.ScalaMode] = unexpected
    }
    ZLayer.succeed[BashExecutor](bash) ++
      ZLayer.succeed[GitClient](git) ++ ZLayer.succeed[ScalaExecutor](scala)
  }

  private def fakeClient(respond: Request => Task[Response]): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      def request(
          version: HttpVersion,
          method: Method,
          url: URL,
          headers: Headers,
          body: Body,
          sslConfig: Option[ClientSSLConfig],
          proxy: Option[Proxy]
      )(using Trace): Task[Response] = {
        val _ = (sslConfig, proxy)
        respond(Request(version = version, method = method, url = url, headers = headers, body = body))
      }
      def socket[Env1 <: Any](version: HttpVersion, url: URL, headers: Headers, app: WebSocketApp[Env1])(using
          Trace,
          Scope =:= Scope
      ): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("unexpected provider socket")
      }
    })

  private def run[A](effect: Task[A]): A = Unsafe.unsafe { unsafe ?=>
    Runtime.default.unsafe.run(effect.timeoutFail(new Exception("test timeout"))(15.seconds)).getOrThrowFiberFailure()
  }
}
