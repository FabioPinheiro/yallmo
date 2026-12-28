package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.AgentId
import fmgp.yallmo.orchestration.config.ProviderConfig.LocalTts
import java.nio.file.Path
import munit.FunSuite
import zio.{Runtime, Unsafe}
import zio.json.*

final class LocalTtsConfigSuite extends FunSuite {
  private val providers =
    """providers:
      |  first:
      |    providerType: LocalTts
      |    endpoint: http://127.0.0.1:6016/v1/
      |    model: piper
      |  second:
      |    providerType: LocalTts
      |    endpoint: https://example.org/speech/v1
      |    model: kokoro
      |  chat:
      |    providerType: OAI
      |    endpoint: http://127.0.0.1:12434/v1
      |""".stripMargin

  private def parse(yaml: String) = ConfigDocument.parse(Path.of("yallmo.yaml"), yaml, Map.empty)

  private def withDefault(id: String, voice: String): String =
    providers + s"""tts:
                   |  - providerId: "$id"
                   |    voice: "$voice"
                   |""".stripMargin

  private def selected(yaml: String) = {
    val document = parse(yaml).fold(error => fail(error.getMessage), identity)
    assertEquals(document.config.toJson.fromJson[Config], Right(document.config))
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe.run(document.configuration.firstTts).getOrThrowFiberFailure()
    }
  }

  test("preserves service-defined model IDs without an engine allowlist") {
    val yaml = withDefault("first", "test-voice").replace("model: piper", "model: Custom/Speech-v2")
    assertEquals(selected(yaml).map(_.provider.model), Some("Custom/Speech-v2"))
  }

  test("resolves the selected provider and voice together offline and normalizes the base URL") {
    val piper = LocalTts("http://127.0.0.1:6016/v1", "piper")
    val kokoro = LocalTts("https://example.org/speech/v1", "kokoro")
    assertEquals(
      selected(withDefault("first", "en_US-lessac-medium")),
      Some(ConfigService.ResolvedTts(ProviderId.unsafe("first"), piper, "en_US-lessac-medium"))
    )
    assertEquals(
      selected(withDefault("second", "af_heart")),
      Some(ConfigService.ResolvedTts(ProviderId.unsafe("second"), kokoro, "af_heart"))
    )
    assertEquals(selected(providers), None)
    assertEquals(selected(providers + "tts: []"), None)
    assertEquals(selected("{}"), None)
  }

  test("tts preserves order, permits several voices per provider and rejects repeated pairs") {
    val yaml = withDefault("second", "af_heart") +
      "  - {providerId: first, voice: lessac}\n  - {providerId: second, voice: am_adam}\n"
    assertEquals(selected(yaml).map(_.provider.model), Some("kokoro"))
    assertEquals(parse(yaml).toOption.get.config.tts.map(_.voice), List("af_heart", "lessac", "am_adam"))
    assert(parse(yaml.replace("am_adam", "af_heart")).isLeft)
    assert(parse(yaml.replace("am_adam", "' '")).isLeft)
    assert(parse(yaml.replace("providerId: first", "providerId: chat")).isLeft)
  }

  test("missing and non-speech selections fail instead of picking another engine") {
    for id <- List("missing", "chat") do assert(parse(withDefault(id, "af_heart")).isLeft)
  }

  test("each tts entry requires both a provider ID and a nonblank voice") {
    assert(parse(providers + "tts: [{providerId: first}]").isLeft)
    assert(parse(providers + "tts: [{voice: af_heart}]").isLeft)
    for voice <- List("", "   ") do assert(parse(withDefault("first", voice)).isLeft)
  }

  test("rejects blank model IDs and invalid endpoints even on unselected services") {
    assert(parse(providers.replace("model: piper", "model: '   '")).isLeft)
    for endpoint <- List(
        "ws://host/v1",
        "http://host:0/v1",
        "https://host/v1/audio/speech",
        "http://user:secret@host/v1",
        "https://host/v1?key=secret",
        "http://host/v1#path"
      )
    do {
      val result = parse(providers.replace("https://example.org/speech/v1", endpoint))
      assert(result.isLeft)
      assert(!result.swap.toOption.get.getMessage.contains("secret"))
    }
  }

  test("singular TtsAgent providerId YAML works offline independently of Read choices") {
    val agent = """agents:
      |  narrator:
      |    agentType: TtsAgent
      |    providerId: "second"
      |    config:
      |      voice: "af_heart"
      |""".stripMargin
    val yaml = providers + "tts: []\n" + agent
    val definition = parse(yaml).toOption.get.config.agents(AgentId("narrator"))
    assertEquals(definition.providerIds, Seq(ProviderId.unsafe("second")))
    assertEquals(TtsAgentConfig.decode(definition), Right(TtsAgentConfig("af_heart")))
    assertEquals(
      parse(yaml.replace("providerId: \"second\"", "providerIds: [second]")).toOption.get.config
        .agents(AgentId("narrator")),
      definition
    )
    for invalid <- List(
        yaml.replace("providerId: \"second\"", "providerId: second\n    providerIds: [second]"),
        yaml.replace("providerId: \"second\"", "providerIds: [first, second]"),
        yaml.replace("providerId: \"second\"", "providerId: chat"),
        yaml.replace("providerId: \"second\"", "providerIds: []"),
        yaml.replace("voice: \"af_heart\"", "voice: ' '"),
        yaml.replace("voice: \"af_heart\"", "other: value")
      )
    do assert(parse(invalid).isLeft)
  }

  test("speech output cannot be used as an agent inference provider") {
    val config = parse(providers).toOption.get.config
    val agent = AgentConfig("OAI", Seq(ProviderId.unsafe("first")))
    assert(ConfigFile.validate(config.copy(agents = Map(AgentId("chat") -> agent))).isLeft)
  }
}
