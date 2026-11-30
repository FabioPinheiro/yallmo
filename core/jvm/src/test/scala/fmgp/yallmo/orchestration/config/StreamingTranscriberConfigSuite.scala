package fmgp.yallmo.orchestration.config

import fmgp.yallmo.agents.StreamingTranscriberAgent
import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AudioLanguage, AudioStreamConfig, AudioChunk, AudioStreamEvent, LlmProviderAudioStreaming}
import java.nio.file.Path
import munit.FunSuite
import zio.{Config as _, *}
import zio.json.*
import zio.stream.ZStream

final class StreamingTranscriberConfigSuite extends FunSuite {
  private val providerId = ProviderId.unsafe("sherpa-onnx")
  private val id = AgentId("Transcriber-SherpaOnnx")
  private def definition(settings: StreamingTranscriberConfig = StreamingTranscriberConfig()) =
    AgentConfig(
      StreamingTranscriberConfig.AgentType,
      Seq(providerId),
      config = settings.toJsonAST.toOption.get.asInstanceOf[zio.json.ast.Json.Obj]
    )
  private def config(agent: AgentConfig) = Config(
    agents = Map(id -> agent),
    providers = Map(providerId -> ProviderConfig.SherpaOnnx("ws://127.0.0.1:6006/stream"))
  )
  private def run[A](effect: ZIO[Any, YallmoError, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }

  test("workflow settings round-trip inside the named agent, not at the configuration root") {
    val settings = StreamingTranscriberConfig(AudioLanguage.PortuguesePortugal, persistAudio = true)
    val original = config(definition(settings))
    val loaded = ConfigDocument.parse(Path.of("test.json"), original.toJson).toOption.get.config
    assertEquals(StreamingTranscriberConfig.decode(loaded.agents(id)), Right(settings))
    assertEquals(ConfigFile.validate(original), Right(()))
  }

  test("missing, multiple and non-streaming provider references fail pure configuration validation") {
    val base = config(definition())
    for candidate <- List(
        base.copy(providers = Map.empty),
        base.copy(providers = Map(providerId -> ProviderConfig.OAI("http://127.0.0.1:9999/v1"))),
        config(definition().copy(providerIds = Seq.empty)),
        config(definition().copy(providerIds = Seq(providerId, providerId)))
      )
    do assert(ConfigFile.validate(candidate).isLeft)
  }

  test("unknown, misspelled and malformed workflow settings are rejected") {
    for json <- List(
        "{\"language\":\"xx\"}",
        "{\"persistAudio\":\"yes\"}",
        "{\"providerId\":\"private-value\"}",
        "{\"persistAudio\":null}"
      )
    do {
      val agent = definition().copy(config = json.fromJson[zio.json.ast.Json.Obj].toOption.get)
      val result = StreamingTranscriberConfig.decode(agent)
      assert(result.isLeft)
      assert(!result.swap.toOption.get.getMessage.contains("private-value"))
    }
  }

  test("the agent applies its default language, honors explicit overrides and preserves PCM/completion") {
    val result = run(for {
      languages <- Ref.make(Vector.empty[AudioLanguage])
      input <- Ref.make(Vector.empty[Chunk[Byte]])
      provider = new LlmProviderAudioStreaming {
        def inferenceWithAudioStream(config: AudioStreamConfig, audio: ZStream[Any, YallmoError, AudioChunk]) =
          ZStream.fromZIO(languages.update(_ :+ config.language)).drain ++
            audio.mapZIO(chunk => input.update(_ :+ chunk.bytes)).drain ++ ZStream.succeed(AudioStreamEvent.Completed)
      }
      agent = new StreamingTranscriberAgent(
        id,
        provider,
        StreamingTranscriberConfig(AudioLanguage.PortuguesePortugal, true)
      )
      chunk <- ZIO.fromEither(AudioChunk.from(Chunk[Byte](0, 0)))
      first <- agent.transcribe(ZStream.succeed(chunk)).runCollect
      second <- agent.transcribe(ZStream.succeed(chunk), Some(AudioLanguage.English)).runCollect
      seen <- languages.get
      pcm <- input.get
    } yield (first, second, seen, pcm, agent.persistAudio))
    assertEquals(result._1, Chunk(AudioStreamEvent.Completed))
    assertEquals(result._2, Chunk(AudioStreamEvent.Completed))
    assertEquals(result._3, Vector(AudioLanguage.PortuguesePortugal, AudioLanguage.English))
    assertEquals(result._4, Vector.fill(2)(Chunk[Byte](0, 0)))
    assert(result._5)
  }
}
