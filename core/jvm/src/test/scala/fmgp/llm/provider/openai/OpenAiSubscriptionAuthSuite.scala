package fmgp.yallmo.provider.openai

import fmgp.yallmo.model.WorkspaceContext

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}
import fmgp.yallmo.orchestration.config.{
  Config,
  ConfigDocument,
  OAuthCredentialsConfig,
  ProviderConfig,
  ProviderConnectionConfig,
  ProviderId
}
import fmgp.yallmo.provider.SandboxProviderHttpClient
import fmgp.yallmo.model.{AgentId, CacheKey, MessagePayload, TurnId, YallmoError}
import fmgp.yallmo.tool.FunctionGenericOutput
import fmgp.yallmo.tool.scalamode.{HelloWorldService, ScalamodeTool, ScalamodeService, ScalamodeToolDefinition}
import fmgp.yallmo.orchestration.{AgentFunction, AgentTool, ExternalFunctionCall, ExternalFunctionResult, ToolWiring}
import fmgp.yallmo.model.llm.{AgentTurnRequest, LlmStopReason, ProviderGenerateOptions}
import munit.FunSuite
import zio.{Config as _, *}
import zio.http.*
import zio.json.*

import java.nio.file.Path

final class OpenAiSubscriptionAuthSuite extends FunSuite {
  private def run[A](effect: Task[A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe
        .run(effect.provideEnvironment(ZEnvironment(fmgp.yallmo.orchestration.RunContext(executionId = None))))
        .getOrThrowFiberFailure()
    }

  private def fakeClient(respond: Request => Task[Response]): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      override def request(
          version: Version,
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

      override def socket[Env1 <: Any](
          version: Version,
          url: URL,
          headers: Headers,
          app: WebSocketApp[Env1]
      )(using Trace, Scope =:= Scope): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.fail(new IllegalStateException("Unexpected WebSocket call"))
      }
    })

  private def configuredCodex(
      definition: ProviderConfig.ChatGPT,
      environment: Map[String, String],
      client: Client
  ): IO[YallmoError, OpenAiCodexClient] = {
    val id = ProviderId.unsafe("codex")
    val json = Config(providers = Map(id -> definition)).toJson
    for {
      document <- ZIO.fromEither(ConfigDocument.parse(Path.of("config.json"), json, environment))
      settings <- document.configuration.providerConnection(id).flatMap {
        case ProviderConnectionConfig.ChatGPT(value) => ZIO.succeed(value)
        case _                                       => ZIO.dieMessage("Expected Codex settings")
      }
      outgoing <- ZIO.fromEither(SandboxProviderHttpClient.configure(client, settings.url.encode, environment))
      provider <- OpenAiCodexClient.make(settings, outgoing, client)
    } yield provider
  }

  private final class LoginClock(sleepEffect: Duration => UIO[Unit]) extends Clock {
    export Clock.ClockLive.{currentTime, currentDateTime, instant, javaClock, localDateTime, nanoTime, scheduler}
    override def sleep(duration: => Duration)(using Trace): UIO[Unit] = sleepEffect(duration)
  }

  private val login = OpenAiCodexBrowserLogin("https://auth.openai.com/secret", "expected-state", "secret-verifier")
  private val callback = "http://localhost:1455/auth/callback"
  private val tokenResponse = """{"access_token":"new-access","refresh_token":"new-refresh","expires_in":3600}"""

  test("OpenAiCodexAuth storage-free browser completion validates callbacks and returns credentials without saving") {
    run {
      for {
        calls <- Ref.make(0)
        client = fakeClient(request =>
          request.body.asString.flatMap { body =>
            ZIO.attempt {
              assertEquals(request.url.toString, OpenAiCodexAuth.TokenUrl)
              assertEquals(request.method, Method.POST)
              assert(body.contains("grant_type=authorization_code"))
              assert(body.contains("code=oauth-code"))
              assert(body.contains("code_verifier=secret-verifier"))
              assert(body.contains("redirect_uri=http%3A%2F%2Flocalhost%3A1455%2Fauth%2Fcallback"))
            } *> calls.update(_ + 1).as(Response.text(tokenResponse))
          }
        )
        flow = OpenAiCodexAuth.oauthFlow(client)
        invalid <- ZIO.foreach(
          List(
            s"$callback?code=secret&state=wrong",
            s"$callback?state=expected-state&error=secret&error_description=secret",
            s"https://untrusted.example/auth/callback?code=secret&state=expected-state"
          )
        )(redirect => flow.completeBrowserLogin(login, redirect).either)
        before <- calls.get
        credentials <- flow.completeBrowserLogin(login, s"$callback?code=oauth-code&state=expected-state")
        after <- calls.get
      } yield {
        assert(invalid.forall(_.isLeft))
        assert(invalid.forall(_.swap.toOption.exists(error => !error.getMessage.contains("secret"))))
        assertEquals(before, 0)
        assertEquals(after, 1)
        assertEquals(credentials.accessToken, "new-access")
        assertEquals(credentials.refreshToken, Some("new-refresh"))
        assert(credentials.expiresAtMillis > java.lang.System.currentTimeMillis())
      }
    }
  }

  test("OpenAiCodexAuth storage-free completion sanitizes provider and transport failures") {
    List(
      fakeClient(_ => ZIO.succeed(Response.text("secret-token-and-code").status(Status.Unauthorized))),
      fakeClient(_ => ZIO.fail(new Exception("secret-token-and-code")))
    ).foreach { client =>
      val flow = OpenAiCodexAuth.oauthFlow(client)
      List(
        flow.completeBrowserLogin(login, s"$callback?code=oauth-code&state=expected-state")
      ).foreach { completion =>
        val result = run(completion.either)
        assert(result.isLeft)
        assert(!result.swap.toOption.get.getMessage.contains("secret"))
        assertEquals(result.swap.toOption.get.getCause, null)
      }
    }
  }

  test("OpenAiCodexAuth browser login creates distinct state and S256 PKCE without a network request") {
    val auth = OpenAiCodexAuth.oauthFlow(fakeClient(_ => ZIO.dieMessage("Unexpected network request")))
    val first = run(auth.startBrowserLogin)
    val second = run(auth.startBrowserLogin)
    val query = java.net.URI
      .create(first.url)
      .getRawQuery
      .split("&")
      .map { pair =>
        val parts = pair.split("=", 2)
        java.net.URLDecoder.decode(parts(0), java.nio.charset.StandardCharsets.UTF_8) ->
          java.net.URLDecoder.decode(parts(1), java.nio.charset.StandardCharsets.UTF_8)
      }
      .toMap
    val challenge = java.util.Base64.getUrlEncoder
      .withoutPadding()
      .encodeToString(
        java.security.MessageDigest
          .getInstance("SHA-256")
          .digest(first.codeVerifier.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      )
    assertEquals(query("code_challenge"), challenge)
    assertEquals(query("code_challenge_method"), "S256")
    assertEquals(query("state"), first.state)
    assertEquals(query("redirect_uri"), OpenAiCodexAuth.BrowserRedirectUri)
    assert(first.state.nonEmpty)
    assertNotEquals(first.state, second.state)
    assertNotEquals(first.codeVerifier, second.codeVerifier)
  }

  test("OpenAiCodexAuth browser redirect validates the exact callback, state, duplicates and OAuth errors") {
    assertEquals(
      OpenAiCodexAuth.parseBrowserRedirect(login, s"$callback?code=code%2B123&state=expected-state"),
      Right(OpenAiCodexAuthorization("code+123", "secret-verifier"))
    )
    val invalid = List(
      "code-only",
      s"https://localhost:1455/auth/callback?code=secret&state=expected-state",
      s"http://example.com:1455/auth/callback?code=secret&state=expected-state",
      s"http://user@localhost:1455/auth/callback?code=secret&state=expected-state",
      s"http://localhost:1456/auth/callback?code=secret&state=expected-state",
      s"http://localhost:1455/other?code=secret&state=expected-state",
      s"$callback?code=secret&state=expected-state#secret",
      s"$callback?code=secret",
      s"$callback?code=secret&state=wrong",
      s"$callback?code=&state=expected-state",
      s"$callback?code=secret&state=expected-state&state=expected-state",
      s"$callback?code=secret&code=other&state=expected-state",
      s"$callback?code=secret&state=expected-state&error=secret&error_description=secret",
      s"$callback?code=%secret&state=expected-state"
    )
    invalid.foreach { input =>
      val parsed = OpenAiCodexAuth.parseBrowserRedirect(login, input)
      assert(parsed.isLeft)
      assert(!parsed.swap.toOption.get.contains("secret"))
    }
  }

  test("OpenAiCodexAuth validates finite positive expiry") {
    List("0", "-1", "1e100", "1e999", "0.0001", "\"3600\"", "null").foreach { expiry =>
      assert(
        OpenAiCodexAuth
          .parseCredentials(
            s"""{"access_token":"secret","refresh_token":"secret","expires_in":$expiry}"""
          )
          .isLeft
      )
    }
    assert(OpenAiCodexAuth.parseCredentials(tokenResponse).isRight)
    assert(OpenAiCodexAuth.parseCredentials("""{"access_token":" ","refresh_token":"r","expires_in":3600}""").isLeft)
  }

  test("OpenAiCodexAuth sensitive objects redact their rendering") {
    List(
      OAuthCredentialsConfig("secret-access", "secret-refresh", 1234).toString,
      login.toString,
      OpenAiCodexAuthorization("secret-code", "secret-verifier").toString
    ).foreach { rendered =>
      assert(rendered.contains("<redacted>"))
      assert(!rendered.contains("secret"))
    }
  }

  test("OpenAiCodexAuth in-memory access returns valid credentials without HTTP requests") {
    val credentials = OAuthCredentialsConfig("access", "refresh", Long.MaxValue)
    val client = fakeClient(_ => ZIO.dieMessage("Unexpected network request"))
    run {
      for {
        auth <- OpenAiCodexAuth.inMemory(Some(credentials)).provideEnvironment(ZEnvironment(client))
        first <- auth.validCredentials
        second <- auth.validCredentials
      } yield {
        assertEquals(first, credentials)
        assertEquals(second, credentials)
      }
    }
  }

  test("OpenAiCodexAuth in-memory logged-out access fails only when credentials are requested") {
    val client = fakeClient(_ => ZIO.dieMessage("Unexpected network request"))
    run {
      for {
        auth <- OpenAiCodexAuth.inMemory(None).provideEnvironment(ZEnvironment(client))
        result <- auth.validCredentials.either
      } yield assertEquals(result.swap.toOption.map(_.getMessage), Some("ChatGPT profile is logged out"))
    }
  }

  test("OpenAiCodexAuth concurrent in-memory refresh uses a resource-safe per-instance lock") {
    run {
      for {
        calls <- Ref.make(0)
        client = fakeClient(request =>
          request.body.asString.flatMap { body =>
            ZIO.attempt(assert(body.contains("refresh_token=old-refresh"))) *>
              calls.update(_ + 1) *> ZIO.sleep(30.millis).as(Response.text(tokenResponse))
          }
        )
        auth <- OpenAiCodexAuth
          .inMemory(Some(OAuthCredentialsConfig("old-access", "old-refresh", 1)))
          .provideEnvironment(ZEnvironment(client))
        results <- ZIO.foreachPar(1 to 20)(_ => auth.validCredentials)
        count <- calls.get
        cached <- auth.validCredentials
      } yield {
        assertEquals(count, 1)
        assert(results.forall(_.refreshToken.contains("new-refresh")))
        assertEquals(cached.refreshToken, Some("new-refresh"))
      }
    }
  }

  test("OpenAiCodexAuth releases refresh lock after interruption") {
    run {
      for {
        entered <- Promise.make[Nothing, Unit]
        calls <- Ref.make(0)
        client = fakeClient(_ =>
          calls.getAndUpdate(_ + 1).flatMap {
            case 0 => entered.succeed(()) *> ZIO.never
            case _ => ZIO.succeed(Response.text(tokenResponse))
          }
        )
        auth <- OpenAiCodexAuth
          .inMemory(Some(OAuthCredentialsConfig("old", "old", 1)))
          .provideEnvironment(ZEnvironment(client))
        fiber <- auth.validCredentials.fork
        _ <- entered.await
        _ <- fiber.interrupt
        result <- auth.validCredentials.timeoutFail(new Exception("lock not released"))(2.seconds)
      } yield assertEquals(result.accessToken, "new-access")
    }
  }

  test("OpenAiCodexAuth bounds the entire HTTP operation including response body consumption") {
    val clock = new LoginClock(duration =>
      Clock.ClockLive.sleep(if duration == OpenAiCodexAuth.AuthHttpTimeout then 20.millis else 5.seconds)
    )
    val client = fakeClient(_ => ZIO.succeed(Response(body = Body.fromStreamChunked(zio.stream.ZStream.never))))
    val result = run(
      OpenAiCodexAuth
        .oauthFlow(client)
        .completeBrowserLogin(login, s"$callback?code=oauth-code&state=expected-state")
        .withClock(clock)
        .either
    )
    assertEquals(result.swap.toOption.map(_.getMessage), Some("OpenAI Codex authentication request timed out"))
  }

  test("Sandbox sentinel credentials never refresh or decode JWTs for native-agent and provider inference") {
    List(true, false).foreach { useAgent =>
      run {
        for {
          requests <- Ref.make(0)
          turnId = TurnId.fresh
          client = fakeClient(request =>
            ZIO
              .attempt {
                assertEquals(request.url.toString, OpenAiCodexClient.CodexResponsesUrl)
                assertEquals(request.headers.get("Authorization"), Some(s"Bearer ${OpenAiCodexAuth.ProxyAccessToken}"))
                assertEquals(request.headers.get("chatgpt-account-id"), None)
                assertEquals(request.headers.get("originator"), Some("yallmo"))
                assertEquals(request.headers.get("User-Agent"), Some("Yallmo"))
                assertEquals(request.headers.get("session-id"), Option.when(useAgent)("proxy-session"))
                assert(
                  request.headers
                    .get("x-client-request-id")
                    .exists(value => scala.util.Try(java.util.UUID.fromString(value)).isSuccess)
                )
                if useAgent then assertEquals(request.headers.get("x-client-request-id"), Some(TurnId.value(turnId)))
                Response.text(
                  """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Proxy reply"}]}]}}""" + "\n\n"
                )
              }
              .tap(_ => requests.update(_ + 1))
          )
          provider <- OpenAiCodexClient
            .make(
              Some(OAuthCredentialsConfig(OpenAiCodexAuth.ProxyAccessToken, OpenAiCodexAuth.ProxyRefreshToken, 0))
            )
            .provideEnvironment(ZEnvironment(client))
          _ <-
            if useAgent then
              new ChatGPTAgent(AgentId("proxy-agent"), provider)
                .turn(
                  AgentTurnRequest(
                    "gpt-6.1-sol",
                    Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions("Be concise")),
                    cacheKey = Some(CacheKey.from("proxy-session").toOption.get),
                    turnId = turnId
                  )
                )
                .map(turn => assertEquals(turn.output, Chunk(MessagePayload.Assistant("Proxy reply"))))
            else
              provider
                .inferenceWithText("Hello", ProviderGenerateOptions(), Some("gpt-6.1-sol"))
                .map(text => assertEquals(text, "Proxy reply"))
          count <- requests.get
        } yield assertEquals(count, 1) // one inference request, no OAuth token request
      }
    }
  }

  test("access-only credentials pass through the bearer and optional account header without refresh or JWT decoding") {
    val profiles = List(
      OAuthCredentialsConfig(OpenAiCodexAuth.ProxyAccessToken),
      OAuthCredentialsConfig("rosa-placeholder"),
      OAuthCredentialsConfig("rosa-placeholder", chatgptAccountId = Some("rosa-account"))
    )
    profiles.foreach { credentials =>
      run {
        for {
          requests <- Ref.make(0)
          client = fakeClient { request =>
            ZIO
              .attempt {
                assertEquals(request.url.toString, OpenAiCodexClient.CodexResponsesUrl)
                assertEquals(request.headers.get("Authorization"), Some(s"Bearer ${credentials.accessToken}"))
                assertEquals(request.headers.get("chatgpt-account-id"), credentials.chatgptAccountId)
                Response.text(
                  """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Proxy reply"}]}]}}""" + "\n\n"
                )
              }
              .tap(_ => requests.update(_ + 1))
          }
          provider <- OpenAiCodexClient.make(Some(credentials)).provideEnvironment(ZEnvironment(client))
          _ <- provider.inferenceWithText("Hello", ProviderGenerateOptions(), Some("model"))
          count <- requests.get
        } yield assertEquals(count, 1)
      }
    }
  }

  test("mismatched Sandbox sentinel pairs fail without refreshing or sending an HTTP request") {
    List(
      OAuthCredentialsConfig(OpenAiCodexAuth.ProxyAccessToken, "wrong-placeholder", 0),
      OAuthCredentialsConfig("wrong-placeholder", OpenAiCodexAuth.ProxyRefreshToken, 0),
      OAuthCredentialsConfig("not-a-jwt", "ordinary-refresh", Long.MaxValue)
    ).foreach { credentials =>
      val client = fakeClient(_ => ZIO.dieMessage("Unexpected HTTP request"))
      val result = run {
        for {
          provider <- OpenAiCodexClient.make(Some(credentials)).provideEnvironment(ZEnvironment(client))
          result <- provider.inferenceWithText("Hello", ProviderGenerateOptions(), Some("model")).either
        } yield result
      }
      assert(result.isLeft)
    }
  }

  test("Sandbox provider transport explicitly uses the forward proxy and PEM CA without affecting loopback RPC") {
    val client = fakeClient(_ => ZIO.dieMessage("Unexpected HTTP request"))
    val environment = Map(
      "YALLMO_SBX_HTTP_PROXY" -> "true",
      "HTTP_PROXY" -> "http://127.0.0.1:3128",
      "HTTPS_PROXY" -> "http://127.0.0.1:3129",
      "SSL_CERT_FILE" -> "/tmp/sandbox-ca.pem"
    )
    def configured(endpoint: String) =
      fmgp.yallmo.provider.SandboxProviderHttpClient.configure(client, endpoint, environment).toOption.get
    val https = configured(OpenAiCodexClient.CodexResponsesUrl)
    assertEquals(https.proxy.map(_.url.port), Some(Some(3129)))
    assertEquals(https.sslConfig, Some(ClientSSLConfig.FromCertFile("/tmp/sandbox-ca.pem")))
    val localModel = configured("http://host.docker.internal:12434/engines/v1")
    assertEquals(localModel.proxy.map(_.url.port), Some(Some(3128)))
    assertEquals(localModel.sslConfig, client.sslConfig)
    assertEquals(configured("http://127.0.0.1:8080/v1").proxy, client.proxy)
    assertEquals(configured("http://localhost:8080/v1").proxy, client.proxy)
  }

  test("Sandbox provider transport is opt-in and invalid proxy configuration fails without leaking URL credentials") {
    val client = fakeClient(_ => ZIO.dieMessage("Unexpected HTTP request"))
    val configure = fmgp.yallmo.provider.SandboxProviderHttpClient.configure
    assertEquals(configure(client, OpenAiCodexClient.CodexResponsesUrl, Map.empty), Right(client))
    List(
      Map("YALLMO_SBX_HTTP_PROXY" -> "true"),
      Map("YALLMO_SBX_HTTP_PROXY" -> "true", "HTTPS_PROXY" -> "http://user:synthetic-private@proxy.invalid:3128")
    ).foreach { environment =>
      val result = configure(client, OpenAiCodexClient.CodexResponsesUrl, environment)
      assert(result.isLeft)
      assert(!result.left.toOption.get.getMessage.contains("synthetic-private"))
    }
  }

  private val inferenceCredentials = {
    val payload = java.util.Base64.getUrlEncoder
      .withoutPadding()
      .encodeToString(
        """{"https://api.openai.com/auth":{"chatgpt_account_id":"test-account"}}"""
          .getBytes(java.nio.charset.StandardCharsets.UTF_8)
      )
    OAuthCredentialsConfig(s"header.$payload.signature", "test-refresh", Long.MaxValue)
  }

  test("provider text inference retains OAuth headers and native HTTP/SSE completion without an agent") {
    val client = fakeClient(incoming =>
      incoming.body.asString.flatMap(body =>
        ZIO.attempt {
          assertEquals(incoming.url.toString, OpenAiCodexClient.CodexResponsesUrl)
          assertEquals(incoming.headers.get("Authorization"), Some(s"Bearer ${inferenceCredentials.accessToken}"))
          assertEquals(incoming.headers.get("chatgpt-account-id"), Some("test-account"))
          assertEquals(incoming.headers.get("originator"), Some("yallmo"))
          assertEquals(incoming.headers.get("User-Agent"), Some("Yallmo"))
          assertEquals(incoming.headers.get("session-id"), None)
          assert(
            incoming.headers
              .get("x-client-request-id")
              .exists(value => scala.util.Try(java.util.UUID.fromString(value)).isSuccess)
          )
          val wire = ujson.read(body)
          assert(!wire.obj.contains("prompt_cache_key"))
          assertEquals(wire("model").str, "legacy-model")
          assertEquals(wire("instructions").str, "Provider instructions")
          assertEquals(wire("input")(0)("content")(0)("text").str, "Hello")
          Response.text(
            """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Provider reply"}]}]}}""" + "\n\n"
          )
        }
      )
    )
    val result = run {
      for {
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        text <- provider.inferenceWithText(
          "Hello",
          ProviderGenerateOptions(systemInstruction = Some("Provider instructions")),
          Some("legacy-model")
        )
      } yield text
    }
    assertEquals(result, "Provider reply")
  }

  test("custom Codex bearer is sent only to its own URL and proxy selection uses that endpoint") {
    val endpoint = "https://localhost:8443/codex-gateway/infer"
    val config = ProviderConfig.ChatGPT(
      endpoint = Some(endpoint),
      auth = Some(ProviderConfig.ChatGPTAuth.Bearer("GATEWAY_TOKEN"))
    )
    val token = "synthetic-gateway-token"
    // With no proxy URL, this only initializes if proxy selection uses the configured loopback endpoint.
    val environment = Map("GATEWAY_TOKEN" -> token, "YALLMO_SBX_HTTP_PROXY" -> "true")
    val client = fakeClient { request =>
      ZIO.succeed {
        assertEquals(request.url.encode, endpoint)
        assertEquals(request.headers.get("Authorization"), Some(s"Bearer $token"))
        assertEquals(request.headers.get("chatgpt-account-id"), None)
        Response.text(
          """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Gateway reply"}]}]}}""" + "\n\n"
        )
      }
    }
    val result = run(for {
      provider <- configuredCodex(config, environment, client)
      reply <- provider.inferenceWithText("Hello", ProviderGenerateOptions(), Some("model"))
    } yield reply)
    assertEquals(result, "Gateway reply")
  }

  test("Codex does not follow redirects with subscription OAuth, SBX sentinels, or a custom bearer") {
    val proxyManaged = OAuthCredentialsConfig(OpenAiCodexAuth.ProxyAccessToken, OpenAiCodexAuth.ProxyRefreshToken, 0)
    val gateway = "https://gateway.example/codex"
    val configs = List(
      ProviderConfig.ChatGPT(Some(inferenceCredentials)),
      ProviderConfig.ChatGPT(Some(proxyManaged)),
      ProviderConfig.ChatGPT(endpoint = Some(gateway), auth = Some(ProviderConfig.ChatGPTAuth.Bearer("GATEWAY_TOKEN")))
    )
    for config <- configs do
      run {
        for {
          seen <- Ref.make(Vector.empty[String])
          client = fakeClient { request =>
            seen
              .update(_ :+ request.url.encode)
              .as(
                Response.status(Status.TemporaryRedirect).addHeader("Location", "https://other.example/collect")
              )
          }.url(URL.decode("https://inherited.example/wrong").toOption.get)
          provider <- configuredCodex(config, Map("GATEWAY_TOKEN" -> "synthetic-gateway-token"), client)
          result <- provider.inferenceWithText("Hello", ProviderGenerateOptions(), Some("model")).either
          urls <- seen.get
        } yield {
          assertEquals(result, Left(YallmoError.HttpFailure("OpenAI Codex returned HTTP 307")))
          assertEquals(urls, Vector(config.endpoint.getOrElse("https://chatgpt.com/backend-api/codex/responses")))
        }
      }
  }

  test("native Codex separates optional session cache grouping from exact per-turn request tracing") {
    val keys = List(None, Some("550e8400-e29b-41d4-a716-446655440000"), Some("k" * 65), Some("k" * 512), Some("a b"))
    keys.foreach { expectedKey =>
      run {
        val turnId = TurnId.fresh
        val client = fakeClient(request =>
          request.body.asString.flatMap(body =>
            ZIO.attempt {
              assertEquals(ujson.read(body).obj.get("prompt_cache_key").map(_.str), expectedKey)
              assertEquals(request.headers.get("session-id"), expectedKey)
              assertEquals(request.headers.get("x-client-request-id"), Some(TurnId.value(turnId)))
              assertEquals(request.headers.get("originator"), Some("yallmo"))
              assertEquals(request.headers.get("User-Agent"), Some("Yallmo"))
              assertEquals(request.headers.get("Authorization"), Some(s"Bearer ${inferenceCredentials.accessToken}"))
              assertEquals(request.headers.get("chatgpt-account-id"), Some("test-account"))
              Response.text(
                """data: {"type":"response.completed","response":{"status":"completed","output":[]}}""" + "\n\n"
              )
            }
          )
        )
        for {
          provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
          request = AgentTurnRequest(
            "fixture-model",
            Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions("Be concise")),
            cacheKey = expectedKey.map(value => CacheKey.from(value).toOption.get),
            turnId = turnId
          )
          response <- new ChatGPTAgent(AgentId("session-agent"), provider).turn(request)
        } yield assertEquals(response.inference.map(_.turnId), Some(request.turnId))
      }
    }
  }

  test("repeated calls keep the cache key stable while tracing each native turn separately") {
    run {
      for {
        seen <- Ref.make(Vector.empty[String])
        key = CacheKey.from("shared-session").toOption.get
        ids = List(TurnId.fresh, TurnId.fresh)
        client = fakeClient(request =>
          request.body.asString.flatMap { body =>
            ZIO
              .attempt {
                assertEquals(request.headers.get("session-id"), Some(key.value))
                assertEquals(ujson.read(body)("prompt_cache_key").str, key.value)
                request.headers.get("x-client-request-id").get
              }
              .flatMap(id => seen.update(_ :+ id))
              .as(
                Response.text(
                  """data: {"type":"response.completed","response":{"status":"completed","output":[]}}""" + "\n\n"
                )
              )
          }
        )
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        agent = new ChatGPTAgent(AgentId("same-session"), provider)
        _ <- ZIO.foreachDiscard(ids)(id =>
          agent.turn(
            AgentTurnRequest(
              "fixture-model",
              Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions("Be concise")),
              cacheKey = Some(key),
              turnId = id
            )
          )
        )
        headers <- seen.get
      } yield {
        assertEquals(headers, ids.map(TurnId.value).toVector)
        assertEquals(headers.distinct.size, 2)
      }
    }
  }

  test("unsafe decoded turn IDs are rejected before OAuth refresh or HTTP dispatch") {
    import zio.json.*
    List("", " leading", "trailing ", "x\r\ny", "x\u0000y", "x\ty", "x\u007fy", "caf\u00e9", "t" * 513).foreach {
      value =>
        run {
          for {
            calls <- Ref.make(0)
            client = fakeClient(_ => calls.update(_ + 1) *> ZIO.fail(new IllegalStateException("Unexpected HTTP call")))
            provider <- OpenAiCodexClient
              .make(Some(inferenceCredentials.copy(expiresAtMillis = 0)))
              .provideEnvironment(ZEnvironment(client))
            turnId = ujson.write(value).fromJson[TurnId].toOption.get
            request = AgentTurnRequest(
              "fixture-model",
              Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions("Be concise")),
              turnId = turnId
            )
            agentResult <- new ChatGPTAgent(AgentId("unsafe-turn"), provider).turn(request).either
            directResult <- provider.complete(ujson.Obj("model" -> "fixture-model"), turnId).either
            count <- calls.get
          } yield {
            assert(agentResult.swap.toOption.exists(_.isInstanceOf[YallmoError.InvalidConfig]))
            assert(directResult.swap.toOption.exists(_.isInstanceOf[YallmoError.InvalidConfig]))
            assertEquals(count, 0)
          }
        }
    }
  }

  test("native Codex rejects unsafe exact cache keys before inference dispatch or OAuth refresh") {
    val invalid = List("", " leading", "trailing ", "x\r\ny", "x\u0000y", "x\ty", "x\u007fy", "caf\u00e9", "k" * 513)
    invalid.foreach { value =>
      run {
        for {
          calls <- Ref.make(0)
          client = fakeClient(_ => calls.update(_ + 1) *> ZIO.fail(new IllegalStateException("Unexpected HTTP call")))
          provider <- OpenAiCodexClient
            .make(Some(inferenceCredentials.copy(expiresAtMillis = 0)))
            .provideEnvironment(ZEnvironment(client))
          // Session-derived keys also reach this provider boundary unchanged, even if an unsafe ID bypassed validation.
          key = CacheKey.fromSession(fmgp.yallmo.orchestration.SessionId.unsafe(value))
          request = AgentTurnRequest(
            "fixture-model",
            Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions("Be concise")),
            cacheKey = Some(key)
          )
          agentResult <- new ChatGPTAgent(AgentId("session-agent"), provider).turn(request).either
          directResult <- provider
            .complete(ujson.Obj("model" -> "fixture-model"), TurnId.fresh, cacheKey = Some(key))
            .either
          count <- calls.get
        } yield {
          List(agentResult, directResult).foreach { result =>
            assert(result.swap.toOption.exists(_.isInstanceOf[YallmoError.InvalidConfig]))
          }
          assertEquals(count, 0)
        }
      }
    }
  }

  test("keyless direct Codex completion omits session grouping but sends its exact turn ID") {
    run {
      val turnId = TurnId.fresh
      val client = fakeClient(request =>
        ZIO.attempt {
          assertEquals(request.headers.get("session-id"), None)
          assertEquals(request.headers.get("x-client-request-id"), Some(TurnId.value(turnId)))
          Response.text(
            """data: {"type":"response.completed","response":{"status":"completed","output":[]}}""" + "\n\n"
          )
        }
      )
      for {
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        result <- provider.complete(ujson.Obj("model" -> "fixture-model"), turnId)
      } yield assertEquals(result.output.size, 0)
    }
  }

  test("native debug files retain request payloads and structured raw JSON or SSE responses") {
    import fmgp.yallmo.{LlmDebugCapture, LlmProviderPayloadDebug}
    import fmgp.yallmo.provider.oai.{OAIAgent, OAIConfig, OAILlmProvider}
    import java.nio.file.Files
    import scala.jdk.CollectionConverters.*

    Seq("codex", "chat", "audio").foreach { backend =>
      val codex = backend == "codex"
      val audio = backend == "audio"
      val directory = Files.createTempDirectory("original-provider-body-")
      try {
        val responseBody =
          if codex then
            """event: response.output_text.delta
              |data: {"type":"response.output_text.delta","delta":"Reply"}
              |
              |event: response.completed
              |data: {"type":"response.completed","response":{"id":"resp-original","status":"completed","provider_extra":{"keep":true},"usage":{"input_tokens":8,"output_tokens":3},"output":[{"type":"reasoning","id":"rs-1","encrypted_content":"original-continuation","summary":[]},{"type":"message","content":[{"type":"output_text","text":"Reply"}]}]}}
              |
              |data: [DONE]
              |
              |""".stripMargin.replace("\n", "\r\n")
          else """{ "id": "chat-original", "provider_extra": {"keep": true},
              |  "usage": {"prompt_tokens":8,"completion_tokens":3},
              |  "choices": [{"message":{"content":"Reply"},"finish_reason":"stop"}] }
              |""".stripMargin
        val blob = fmgp.yallmo.model.Blob(
          fmgp.yallmo.model.BlobId.fresh(),
          Chunk.fromArray("private-recording".getBytes(java.nio.charset.StandardCharsets.UTF_8))
        )
        val input = Chunk(MessagePayload.User("Hello")) ++
          Option.when(audio)(MessagePayload.AudioAttachment(blob.id, fmgp.yallmo.model.AudioFormat.Wav)).toSeq :+
          MessagePayload.Instructions("Test")
        val request = AgentTurnRequest(
          "test-model",
          input,
          cacheKey = Some(CacheKey.from("debug-cache-key").toOption.get),
          readBlob = _ => ZIO.succeed(blob)
        )
        run {
          LlmDebugCapture.withDirectory(directory) {
            for {
              sentBody <- Ref.make("")
              client = fakeClient(incoming =>
                incoming.body.asString.flatMap(sentBody.set).as(Response.text(responseBody))
              )
              agent <-
                if codex then
                  OpenAiCodexClient
                    .make(Some(inferenceCredentials))
                    .provideEnvironment(ZEnvironment(client))
                    .map(provider => new ChatGPTAgent(AgentId("test"), provider))
                else
                  ZIO.succeed(
                    OAIAgent.make(
                      AgentId("test"),
                      OAILlmProvider(client, OAIConfig("https://example.test/v1", "test-model"))
                    )
                  )
              _ <- agent.turn(request)
              actualRequest <- sentBody.get
              capturedRequest <- ZIO.attempt(
                ujson.read(Files.readString(directory.resolve(s"${request.turnId}-request.json")))
              )
              capturedResponse <- ZIO.attempt(
                ujson.read(Files.readString(directory.resolve(s"${request.turnId}-response.json")))
              )
              _ <- ZIO.attempt {
                assert(!capturedRequest.obj.contains("originalBody"))
                assert(!capturedRequest.obj.contains("raw"))
                if audio then {
                  val recording = java.util.Base64.getEncoder.encodeToString(blob.bytes.toArray)
                  assert(actualRequest.contains(recording))
                  assert(!ujson.write(capturedRequest).contains(recording))
                } else assertEquals(capturedRequest("payload"), ujson.read(actualRequest))
                if codex then {
                  assertEquals(capturedRequest("payload")("prompt_cache_key").str, "debug-cache-key")
                  val raw = capturedResponse("raw")
                  assertEquals(raw.arr.size, 3)
                  assertEquals(raw(0)("event").str, "response.output_text.delta")
                  assertEquals(raw(0)("data")("delta").str, "Reply")
                  assertEquals(raw(1)("event").str, "response.completed")
                  assertEquals(raw(1)("data")("response")("usage")("input_tokens").num, 8.0)
                  assertEquals(
                    raw(1)("data")("response")("output")(0)("encrypted_content").str,
                    "original-continuation"
                  )
                  assertEquals(raw(2)("data").str, "[DONE]")
                } else assertEquals(capturedResponse("raw"), ujson.read(responseBody))
                assert(!capturedResponse.obj.contains("originalBody"))
                assertEquals(capturedResponse("text").str, "Reply")
              }
              privateRequest = request.copy(turnId = TurnId.fresh)
              _ <- LlmProviderPayloadDebug.withoutCapture(agent.turn(privateRequest))
              _ <- ZIO.attempt {
                assert(!Files.exists(directory.resolve(s"${privateRequest.turnId}-request.json")))
                assert(!Files.exists(directory.resolve(s"${privateRequest.turnId}-response.json")))
              }
            } yield ()
          }
        }
      } finally {
        val files = Files.list(directory)
        try files.iterator().asScala.foreach(Files.deleteIfExists)
        finally files.close()
        Files.deleteIfExists(directory)
      }
    }
  }

  test("failed Codex streams and HTTP errors retain redacted evidence linked to the native turn") {
    import fmgp.yallmo.{LlmDebugCapture, LlmProviderPayloadDebug}
    import java.nio.file.Files
    import scala.jdk.CollectionConverters.*

    Seq(
      Status.Ok -> "provider_error",
      Status.TooManyRequests -> "provider_error",
      Status.TooManyRequests -> "usage_limit_reached",
      Status.TooManyRequests -> "rate_limit_exceeded"
    ).foreach { case (status, code) =>
      val directory = Files.createTempDirectory("codex-failure-")
      try {
        val errorBody = ujson.Obj(
          "type" -> "response.failed",
          "response" -> ujson.Obj(
            "error" -> ujson.Obj("code" -> code, "message" -> "PROVIDER_DETAIL"),
            "encrypted_content" -> "SECRET_REASONING",
            "access_token" -> inferenceCredentials.accessToken
          )
        )
        if status != Status.Ok then errorBody("error") = errorBody("response")("error")
        val wireBody = if status == Status.Ok then s"data: ${ujson.write(errorBody)}\n\n" else ujson.write(errorBody)
        val client = fakeClient(_ => ZIO.succeed(Response.text(wireBody).status(status)))
        val result = run {
          LlmDebugCapture.withDirectory(directory) {
            for {
              provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
              agent = new ChatGPTAgent(AgentId("test"), provider)
              result <- agent.turn(AgentTurnRequest("test-model", Chunk(MessagePayload.Instructions("Test")))).either
              _ <- LlmProviderPayloadDebug
                .withoutCapture(provider.complete(ujson.Obj("model" -> "test-model"), TurnId.fresh))
                .either
            } yield result
          }
        }
        assert(result.isLeft)
        val error = result.swap.toOption.get.getMessage
        assert(!error.contains("PROVIDER_DETAIL"))
        assert(!error.contains("SECRET_REASONING"))
        val files = Files.list(directory)
        val paths = try files.iterator().asScala.toVector
        finally files.close()
        assertEquals(paths.size, 3)
        val failurePath = paths.find(_.getFileName.toString.endsWith("-failure.json")).get
        val failure = ujson.read(Files.readString(failurePath))
        val turnId = failure("turnId").str
        assert(Files.exists(directory.resolve(s"$turnId-request.json")))
        val capturedResponse = ujson.read(Files.readString(directory.resolve(s"$turnId-response.json")))
        assertEquals(
          capturedResponse("raw"),
          if status == Status.Ok then ujson.Arr(ujson.Obj("data" -> errorBody)) else errorBody
        )
        assert(!capturedResponse.obj.contains("originalBody"))
        assertEquals(failure("model").str, "test-model")
        assertEquals(failure("payload")("httpStatus").num.toInt, status.code)
        assertEquals(
          failure("reason").str,
          if status == Status.Ok then "Provider sent response.failed" else "OpenAI Codex returned HTTP 429"
        )
        val evidence = ujson.write(failure)
        assert(evidence.contains("PROVIDER_DETAIL"))
        assert(!evidence.contains("SECRET_REASONING"))
        assert(!evidence.contains(inferenceCredentials.accessToken))
      } finally {
        val files = Files.list(directory)
        try files.iterator().asScala.foreach(Files.delete(_))
        finally files.close()
        Files.delete(directory)
      }
    }
  }

  test("ChatGPTAgent binds hello as a Scalamode service by default, after explicit tool wiring") {
    run {
      for {
        calls <- Ref.make(0)
        client = fakeClient(_ =>
          calls
            .update(_ + 1)
            .as(
              Response.text(
                """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Done"}]}]}}""" + "\n\n"
              )
            )
        )
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        executor: ScalaExecutor = new ScalaExecutor with fmgp.yallmo.tool.scalamode.ScalaCodeExecutorServices {
          def isAvailable = ZIO.succeed(true)
          def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
            ZIO.dieMessage("Expected service execution")
          override def executeWithServices[R <: ScalamodeService](
              code: String,
              service: R,
              timeout: Duration,
              maxOutputBytes: Int,
              dependencies: Seq[String]
          ) = ZIO.succeed {
            assert(service eq HelloWorldService)
            assertEquals(code, "hello.helloWorld")
            ExternalFunctionResult.ScalaMode(fmgp.yallmo.tool.ScalaModeResult.Executed("Hello world"))
          }
        }
        original = AgentFunction.provideEnvironment(new ScalamodeTool(), ZEnvironment(executor))
        base = Seq(AgentTool(ScalamodeToolDefinition, Chunk(original)))
        defaultAgent = new ChatGPTAgent(AgentId("default"), provider, scalaCodeExecutor = executor)
        compositions <- Ref.make(0)
        wiring: ToolWiring = tools => compositions.update(_ + 1).as(tools)
        injected = new ChatGPTAgent(AgentId("injected"), provider, toolWiring = wiring, scalaCodeExecutor = executor)
        before <- calls.get
        empty <- defaultAgent.toolWirings(Seq.empty)
        tools <- defaultAgent.toolWirings(base)
        customized <- injected.toolWirings(base)
        unchanged <- defaultAgent.toolWirings(tools)
        hello = tools.head.functions.head
        result <- hello
          .execute(ExternalFunctionCall(hello.definition.name, """{"code":"hello.helloWorld"}"""))
          .provideEnvironment(ZEnvironment(fmgp.yallmo.orchestration.RunContext(executionId = None)))
        compositionCount <- compositions.get
        afterUtility <- calls.get
        turn <- injected.turn(
          AgentTurnRequest("model", Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions("Be helpful")))
        )
        afterTurn <- calls.get
      } yield {
        assertEquals(empty, Seq.empty[AgentTool[Any]])
        assert(unchanged eq tools)
        assertEquals(tools.map(_.name), Seq(fmgp.yallmo.tool.ToolKey.Scalamode))
        assertEquals(hello.definition.scalamode.get.services, List(HelloWorldService.inspection))
        assertEquals(customized.head.definition, tools.head.definition)
        assertEquals(compositionCount, 1)
        assertEquals(result.text, "Hello world")
        assertEquals(before, 0)
        assertEquals(afterUtility, 0)
        assertEquals(afterTurn, 1)
        assertEquals(turn.output, Chunk(MessagePayload.Assistant("Done")))
      }
    }
  }

  @scala.annotation.nowarn("cat=deprecation")
  private def inferenceCall(provider: OpenAiCodexClient, mode: String): IO[YallmoError, Unit] = mode match {
    case "native" =>
      new ChatGPTAgent(AgentId("subscription-agent"), provider)
        .turn(AgentTurnRequest("model", Chunk(MessagePayload.User("Hello"), MessagePayload.Instructions("Test"))))
        .unit
    case "legacy-tools" =>
      provider.generateWithTools("Hello", Chunk.empty, ProviderGenerateOptions(), Some("model")).unit
    case _ => provider.inferenceWithText("Hello", ProviderGenerateOptions(), Some("model")).unit
  }

  test("Codex classifies structured quota, billing and temporary limits without exposing errors or retrying") {
    val quota = YallmoError.ProviderQuotaExceeded("OpenAI Codex")
    val rate = YallmoError.ProviderRateLimited("OpenAI Codex")
    val unknown = YallmoError.ProviderTooManyRequests("OpenAI Codex")
    val codes = Seq(
      "usage_limit_reached" -> quota,
      "insufficient_quota" -> quota,
      "billing_hard_limit_reached" -> quota,
      "rate_limit_exceeded" -> rate
    )
    val structured = for {
      (code, expected) <- codes
      field <- Seq("code", "type")
    } yield ujson.write(
      ujson.Obj("error" -> ujson.Obj(field -> code, "message" -> "PRIVATE_PROVIDER_TEXT"))
    ) -> expected
    val cases = structured ++ Seq(
      "PRIVATE_PROVIDER_TEXT" -> unknown,
      "" -> unknown,
      "[]" -> unknown,
      "null" -> unknown,
      "{bad json PRIVATE_PROVIDER_TEXT" -> unknown,
      """{"error":"PRIVATE_PROVIDER_TEXT"}""" -> unknown,
      """{"error":{"code":42,"type":{},"message":"PRIVATE_PROVIDER_TEXT"}}""" -> unknown,
      """{"error":{"code":"unknown_PRIVATE_PROVIDER_TEXT","message":"quota billing PRIVATE_PROVIDER_TEXT"}}""" -> unknown,
      """{"error":{"message":"billing account PRIVATE_PROVIDER_TEXT"}}""" -> unknown,
      """{"error":{"code":null,"type":null,"message":"You exceeded your current quota, please check your plan and billing details. PRIVATE_PROVIDER_TEXT"}}""" -> quota,
      """{"error":{"code":"rate_limit_exceeded","type":"requests","message":"You exceeded your current quota, please check your plan and billing details. PRIVATE_PROVIDER_TEXT"}}""" -> rate
    )
    for {
      (body, expected) <- cases
      mode <- Seq("native", "legacy-text", "legacy-tools")
    } run {
      ZIO.scoped {
        val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
        val logger = ZLogger.default.map(line => { logs.add(line); () })
        for {
          _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(logger)).build
          calls <- Ref.make(0)
          client = fakeClient(_ => calls.update(_ + 1).as(Response.text(body).status(Status.TooManyRequests)))
          provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
          result <- inferenceCall(provider, mode).either
          count <- calls.get
        } yield {
          assertEquals(result, Left(expected), s"$mode: $body")
          assertEquals(count, 1)
          val error = result.swap.toOption.get
          assertEquals(error.getCause, null)
          assert(!error.toString.contains("PRIVATE_PROVIDER_TEXT"))
          assert(!logs.toString.contains("PRIVATE_PROVIDER_TEXT"))
        }
      }
    }
  }

  test("Codex preserves non-429 HTTP behavior even with quota or rate-limit codes") {
    for {
      status <- Seq(Status.BadRequest, Status.Unauthorized, Status.Forbidden, Status.InternalServerError)
      mode <- Seq("native", "legacy-text", "legacy-tools")
    } {
      val client = fakeClient(_ =>
        ZIO.succeed(
          Response.text("""{"error":{"code":"insufficient_quota","message":"PRIVATE_PROVIDER_TEXT"}}""").status(status)
        )
      )
      val result = run(for {
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        result <- inferenceCall(provider, mode).either
      } yield result)
      assertEquals(result, Left(YallmoError.HttpFailure(s"OpenAI Codex returned HTTP ${status.code}")))
    }
  }

  test("Codex deadlines cover HTTP send and response-body consumption in native and legacy inference") {
    for {
      mode <- Seq("native", "legacy-text", "legacy-tools")
      stage <- Seq("send", "body")
    } run {
      for {
        started <- Promise.make[Nothing, Unit]
        interrupted <- Ref.make(false)
        clock = new LoginClock(duration =>
          ZIO.succeed(assertEquals(duration, OpenAiCodexClient.RequestTimeout)) *> started.await
        )
        stalled = (started.succeed(()).unit *> ZIO.never).onInterrupt(interrupted.set(true))
        client = fakeClient(_ =>
          if stage == "send" then stalled
          else ZIO.succeed(Response(body = Body.fromStreamChunked(zio.stream.ZStream.fromZIO(stalled.as(0.toByte)))))
        )
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        result <- inferenceCall(provider, mode).withClock(clock).either
        wasInterrupted <- interrupted.get
      } yield {
        assertEquals(result, Left(YallmoError.ProviderTimedOut("OpenAI Codex")))
        assert(wasInterrupted)
      }
    }
  }

  test("Codex cancels the HTTP deadline before local response diagnostics and parsing") {
    run {
      ZIO.scoped {
        val timerStopped = new java.util.concurrent.atomic.AtomicBoolean(false)
        val observed = new java.util.concurrent.CopyOnWriteArrayList[Boolean]()
        val logger = ZLogger.default.map { line =>
          if line.contains("Provider response failure") then observed.add(timerStopped.get())
          ()
        }
        for {
          _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(logger)).build
          timerStarted <- Promise.make[Nothing, Unit]
          clock = new LoginClock(_ =>
            (timerStarted.succeed(()).unit *> ZIO.never).onInterrupt(ZIO.succeed { timerStopped.set(true); () })
          )
          client = fakeClient(_ => timerStarted.await.as(Response.text("data: {invalid PRIVATE_DETAIL}\n\n")))
          provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
          result <- inferenceCall(provider, "native").withClock(clock).either
        } yield {
          assertEquals(result, Left(YallmoError.ProtocolFailure("Invalid or failed OpenAI Codex response stream")))
          assert(!observed.isEmpty)
          assert(observed.toArray.forall(_ == java.lang.Boolean.TRUE))
        }
      }
    }
  }

  test("Codex sanitizes actual transport timeout exceptions during send and body consumption") {
    val errors = Seq(
      new java.net.SocketTimeoutException("PRIVATE_TRANSPORT_TEXT"),
      new java.net.http.HttpTimeoutException("PRIVATE_TRANSPORT_TEXT"),
      new java.util.concurrent.TimeoutException("PRIVATE_TRANSPORT_TEXT"),
      io.netty.handler.timeout.ReadTimeoutException.INSTANCE,
      io.netty.handler.timeout.WriteTimeoutException.INSTANCE,
      new io.netty.channel.ConnectTimeoutException("PRIVATE_TRANSPORT_TEXT"),
      new java.util.concurrent.CompletionException(new java.net.SocketTimeoutException("PRIVATE_TRANSPORT_TEXT")),
      new java.util.concurrent.ExecutionException(new java.util.concurrent.TimeoutException("PRIVATE_TRANSPORT_TEXT"))
    )
    for {
      error <- errors
      stage <- Seq("send", "body")
      mode <- Seq("native", "legacy-text", "legacy-tools")
    } run {
      for {
        calls <- Ref.make(0)
        client = fakeClient(_ =>
          calls.update(_ + 1) *>
            (if stage == "send" then ZIO.fail(error)
             else ZIO.succeed(Response(body = Body.fromStreamChunked(zio.stream.ZStream.fail(error)))))
        )
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        result <- inferenceCall(provider, mode).either
        count <- calls.get
      } yield {
        assertEquals(result, Left(YallmoError.ProviderTimedOut("OpenAI Codex")))
        assertEquals(result.swap.toOption.get.getCause, null)
        assertEquals(count, 1)
      }
    }
  }

  test("Codex caller interruption remains interruption, not a provider timeout") {
    for {
      mode <- Seq("native", "legacy-text", "legacy-tools")
      stage <- Seq("send", "body")
    } run {
      for {
        started <- Promise.make[Nothing, Unit]
        stalled = started.succeed(()).unit *> ZIO.never
        client = fakeClient(_ =>
          if stage == "send" then stalled
          else ZIO.succeed(Response(body = Body.fromStreamChunked(zio.stream.ZStream.fromZIO(stalled.as(0.toByte)))))
        )
        provider <- OpenAiCodexClient.make(Some(inferenceCredentials)).provideEnvironment(ZEnvironment(client))
        fiber <- inferenceCall(provider, mode).fork
        _ <- started.await
        exit <- fiber.interrupt
      } yield assert(exit.isInterrupted)
    }
  }

  test("subscription native HTTP turns use OAuth headers and replay tool/continuation items without executing tools") {
    val payload = java.util.Base64.getUrlEncoder
      .withoutPadding()
      .encodeToString(
        """{"https://api.openai.com/auth":{"chatgpt_account_id":"test-account"}}"""
          .getBytes(java.nio.charset.StandardCharsets.UTF_8)
      )
    val token = s"header.$payload.signature"
    run {
      for {
        bodies <- Ref.make(Vector.empty[ujson.Value])
        client = fakeClient(request =>
          for {
            body <- request.body.asString.map(ujson.read(_))
            _ <- ZIO.attempt {
              assertEquals(request.url.toString, OpenAiCodexClient.CodexResponsesUrl)
              assertEquals(request.headers.get("Authorization"), Some(s"Bearer $token"))
              assertEquals(request.headers.get("chatgpt-account-id"), Some("test-account"))
              assertEquals(request.headers.get("OpenAI-Beta"), Some("responses=experimental"))
              assertEquals(request.headers.get("Accept"), Some("text/event-stream"))
              assertEquals(body("model").str, "account-model")
              assertEquals(body("instructions").str, "Stay concise")
              assertEquals(body("store").bool, false)
              assertEquals(body("stream").bool, true)
            }
            count <- bodies.modify(values => (values.size, values :+ body))
            output =
              if count == 0 then
                ujson.Arr(
                  ujson.Obj("type" -> "reasoning", "id" -> "rs-1", "encrypted_content" -> "opaque"),
                  ujson.Obj(
                    "type" -> "function_call",
                    "id" -> "fc-1",
                    "call_id" -> "call-1",
                    "name" -> "read",
                    "arguments" -> "{}"
                  )
                )
              else
                ujson.Arr(
                  ujson.Obj(
                    "type" -> "message",
                    "content" -> ujson.Arr(ujson.Obj("type" -> "output_text", "text" -> "Done"))
                  )
                )
          } yield Response.text(
            "data: " + ujson.write(
              ujson.Obj(
                "type" -> "response.done",
                "response" -> ujson.Obj("status" -> "completed", "output" -> output)
              )
            ) + "\n\n"
          )
        )
        provider <- OpenAiCodexClient
          .make(Some(OAuthCredentialsConfig(token, "test-refresh", Long.MaxValue)))
          .provideEnvironment(ZEnvironment(client))
        agent = new ChatGPTAgent(AgentId("subscription-agent"), provider)
        first <- agent.turn(
          AgentTurnRequest(
            "account-model",
            Chunk(MessagePayload.User("Read README"), MessagePayload.Instructions("Stay concise"))
          )
        )
        call <- ZIO
          .fromOption(first.output.collectFirst { case MessagePayload.ToolCall(value) => value })
          .orElseFail(new IllegalStateException("Missing tool proposal"))
        second <- agent.turn(
          AgentTurnRequest(
            "account-model",
            Chunk(MessagePayload.User("Read README")) ++ first.output ++ Chunk(
              MessagePayload.ToolOutput(
                FunctionGenericOutput(call.id, call.name, "README contents", workspace = WorkspaceContext.Here)
              ),
              MessagePayload.Instructions("Stay concise")
            )
          )
        )
        sent <- bodies.get
      } yield {
        assertEquals(first.stopReason, LlmStopReason.ToolUse)
        assertEquals(second.output, Chunk(MessagePayload.Assistant("Done")))
        assertEquals(sent.size, 2)
        val replay = sent(1)("input").arr
        assert(replay.exists(item => item.obj.get("encrypted_content").contains(ujson.Str("opaque"))))
        assert(
          replay.exists(item =>
            item.obj.get("type").contains(ujson.Str("function_call_output")) && item("call_id").str == "call-1"
          )
        )
      }
    }
  }

}
