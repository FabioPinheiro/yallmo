package fmgp.yallmo.orchestration.config

import fmgp.yallmo.orchestration.config.ProviderConfig.{ChatGPT, ChatGPTAuth}
import munit.FunSuite
import zio.json.*

import java.nio.file.Path

final class ChatGPTConnectionConfigSuite extends FunSuite {
  private val id = ProviderId.unsafe("codex")
  private val endpoint = "https://gateway.example/inference/codex?version=1"
  private val custom = ChatGPT(endpoint = Some(endpoint), auth = Some(ChatGPTAuth.Anonymous))
  private val credentials = OAuthCredentialsConfig("synthetic-access", "synthetic-refresh", 123)

  test("YAML and JSON load custom ChatGPT auth and keep bearer secrets out of typed and raw config") {
    val yaml = s"""providers:
    |  codex:
    |    providerType: ChatGPT
    |    endpoint: $endpoint
    |    auth:
    |      type: Bearer
    |      tokenEnv: CODEX_TOKEN
    |""".stripMargin
    val json = s"""{"providers":{"codex":{"providerType":"ChatGPT","endpoint":"$endpoint",
      "auth":{"type":"Bearer","tokenEnv":"CODEX_TOKEN"}}}}"""
    val environment = Map("CODEX_TOKEN" -> "synthetic-gateway-token")
    for (name, text) <- List("config.yaml" -> yaml, "config.json" -> json) do {
      val parsed = ConfigDocument.parse(Path.of(name), text, environment).toOption.get
      assertEquals(parsed.config.providers(id), custom.copy(auth = Some(ChatGPTAuth.Bearer("CODEX_TOKEN"))))
      assert(!parsed.config.toJson.contains(environment("CODEX_TOKEN")))
      assert(!parsed.json.toJson.contains(environment("CODEX_TOKEN")))
      val missing = ConfigDocument.parse(Path.of(name), text, Map.empty).swap.toOption.get
      assert(missing.getMessage.contains("CODEX_TOKEN"))
    }
  }

  test("YAML and JSON accept access-only ChatGPT credentials with no expiry or refresh token") {
    val yaml = """providers:
    |  codex:
    |    providerType: ChatGPT
    |    credentials:
    |      accessToken: ${ROSA_ACCESS}
    |""".stripMargin
    val json = """{"providers":{"codex":{"providerType":"ChatGPT",
      "credentials":{"accessToken":"${ROSA_ACCESS}","chatgptAccountId":"rosa-account"}}}}"""
    val environment = Map("ROSA_ACCESS" -> "rosa-placeholder")
    for (name, text, account) <- List(("config.yaml", yaml, None), ("config.json", json, Some("rosa-account"))) do {
      val parsed = ConfigDocument.parse(Path.of(name), text, environment).toOption.get
      val expected = OAuthCredentialsConfig("rosa-placeholder", chatgptAccountId = account)
      assertEquals(parsed.config.providers(id), ChatGPT(Some(expected)))
    }
  }

  test("an explicit ChatGPT account header is only allowed with access-only credentials and must be safe") {
    val invalid = List(
      credentials.copy(chatgptAccountId = Some("rosa-account")),
      OAuthCredentialsConfig("rosa-placeholder", chatgptAccountId = Some("")),
      OAuthCredentialsConfig("rosa-placeholder", chatgptAccountId = Some("account\r\nAuthorization: injected"))
    )
    for value <- invalid do assert(ChatGPTConnectionConfig.resolveSubscription(ChatGPT(Some(value))).isLeft)
  }

  test("file validation rejects ambiguous or invalid ChatGPT endpoint and auth settings") {
    val invalid = List(
      custom.copy(auth = None),
      custom.copy(endpoint = None),
      custom.copy(endpoint = Some(ChatGPTConnectionConfig.SubscriptionEndpoint)),
      custom.copy(endpoint = Some("http://gateway.example/inference")),
      custom.copy(endpoint = Some("/inference")),
      custom.copy(endpoint = Some("https://user:private@gateway.example/inference")),
      custom.copy(endpoint = Some("https://gateway.example/inference#private")),
      custom.copy(endpoint = Some("https://gateway.example:65536/inference")),
      custom.copy(credentials = Some(credentials)),
      custom.copy(auth = None, credentials = Some(credentials)),
      custom.copy(auth = Some(ChatGPTAuth.Bearer("literal-private-token"))),
      custom.copy(auth = Some(ChatGPTAuth.Bearer("BAD_TOKEN"))),
      custom.copy(auth = Some(ChatGPTAuth.Bearer("ACCESS_SENTINEL"))),
      custom.copy(auth = Some(ChatGPTAuth.Bearer("REFRESH_SENTINEL")))
    )
    val environment = Map(
      "BAD_TOKEN" -> "private\r\nvalue",
      "ACCESS_SENTINEL" -> ChatGPTConnectionConfig.ProxyAccessToken,
      "REFRESH_SENTINEL" -> ChatGPTConnectionConfig.ProxyRefreshToken
    )
    for provider <- invalid do {
      val config = Config(providers = Map(id -> provider))
      val error = ConfigDocument.parse(Path.of("config.json"), config.toJson, environment).swap.toOption.get
      assert(!error.getMessage.contains("private"))
      assert(!error.getMessage.contains(credentials.accessToken))
    }
  }
}
