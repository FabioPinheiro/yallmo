package fmgp.yallmo.tts

import fmgp.yallmo.orchestration.config.{Config, ConfigService, ProviderConfig, ProviderId}
import zio.*
import zio.http.Client

/** Opt-in check against both Docker services. No user messages, audio files or playback devices involved. */
object LocalTtsSmoke extends ZIOAppDefault {
  override def run = getArgs.flatMap {
    case Chunk(piperUrl, kokoroUrl) =>
      (check(piperUrl, "piper", "en_US-lessac-medium", 22050) *>
        check(kokoroUrl, "kokoro", "af_heart", 24000)).provide(Client.default)
    case _ => ZIO.fail(new IllegalArgumentException("Expected Piper and Kokoro base URLs including /v1"))
  }

  private def check(endpoint: String, model: String, voice: String, rate: Int): RIO[Client, Unit] = {
    val id = ProviderId.unsafe("speech")
    val config = ConfigService.fixed(
      Config(
        providers = Map(id -> ProviderConfig.LocalTts(endpoint, model)),
        tts = List(Config.Tts(id, voice))
      )
    )
    for {
      client <- ZIO.service[Client]
      selected <- config.firstTts.someOrFail(TtsError.NotConfigured)
      provider <- ZIO.fromEither(LocalTtsProvider.make(client, selected))
      models <- provider.models
      _ <- ZIO.fail(TtsError.ModelNotInstalled).unless(models.contains(model))
      voices <- provider.voices(model)
      _ <- ZIO.fail(TtsError.VoiceNotInstalled).unless(voices.exists(_.id == voice))
      service <- TtsService.default.provideEnvironment(ZEnvironment(config, client))
      page <- service.next("Hello from Yallmo.")
      _ <- ZIO.fail(TtsError.InvalidAudio).unless(page.clip.sampleRateHz == rate && page.nextOffset.isEmpty)
      _ <- Console.printLine(s"$model: ${voices.size} voices, $voice: ${page.clip.bytes.size} WAV bytes at $rate Hz")
    } yield ()
  }
}
