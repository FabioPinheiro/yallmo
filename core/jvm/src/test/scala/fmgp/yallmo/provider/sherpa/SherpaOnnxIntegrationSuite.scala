package fmgp.yallmo.provider.sherpa

import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.config.ProviderConfig
import java.nio.file.Path
import javax.sound.sampled.AudioSystem
import munit.FunSuite
import zio.*
import zio.http.Client
import zio.stream.ZStream

/** Opt-in actual engine test. Environment identifies native vs container topology; this suite does not build images. */
final class SherpaOnnxIntegrationSuite extends FunSuite {
  override val munitTimeout = scala.concurrent.duration.Duration(2, "minutes")
  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }

  for (
    (language, variable) <- List(
      AudioLanguage.English -> "SHERPA_TEST_EN_WAV",
      AudioLanguage.PortuguesePortugal -> "SHERPA_TEST_PT_WAV"
    )
  )
    test(s"actual engine transcribes ${language.value} with model-specific previews and explicit completion") {
      val endpoint = sys.env.get("SHERPA_TEST_ENDPOINT")
      val fixture = sys.env.get(variable)
      assume(
        endpoint.nonEmpty && fixture.nonEmpty,
        "Set SHERPA_TEST_ENDPOINT and English/Portuguese PCM16 mono 16 kHz fixture variables"
      )
      run(ZIO.scoped {
        for {
          client <- Client.default.build.map(_.get[Client])
          provider <- ZIO.fromEither(
            SherpaOnnxProvider
              .make(client, ProviderConfig.SherpaOnnx(endpoint.get, authToken = sys.env.get("SHERPA_TEST_AUTH_TOKEN")))
          )
          bytes <- ZIO.attemptBlocking {
            val input = AudioSystem.getAudioInputStream(Path.of(fixture.get).toFile)
            try {
              val format = input.getFormat
              require(
                format.getSampleRate == 16000 && format.getChannels == 1 && format.getSampleSizeInBits == 16 && !format.isBigEndian
              )
              Chunk.fromArray(input.readAllBytes())
            } finally input.close()
          }
          model <- Ref.make("")
          ended <- Ref.make(false)
          livePartials <- Ref.make(0)
          finals <- Ref.make(0)
          done <- Ref.make(false)
          started <- Clock.nanoTime
          audio = ZStream
            .fromIterable(bytes.grouped(3200).toList)
            .mapZIO(value => ZIO.fromEither(AudioChunk.from(value)))
            .tap(_ => ZIO.sleep(100.millis)) ++ ZStream.fromZIO(ended.set(true)).drain
          _ <- provider.inferenceWithAudioStream(AudioStreamConfig(language), audio).runForeach {
            case AudioStreamEvent.Started(name)     => model.set(name)
            case AudioStreamEvent.TextPartial(_, _) =>
              ended.get.flatMap(value => if value then ZIO.unit else livePartials.update(_ + 1))
            case AudioStreamEvent.TextFinal(_, _) => finals.update(_ + 1)
            case AudioStreamEvent.Completed       => done.set(true)
          }
          name <- model.get
          partialCount <- livePartials.get
          finalCount <- finals.get
          completed <- done.get
          end <- Clock.nanoTime
          _ <- ZIO.succeed {
            assert(name.nonEmpty)
            if name.startsWith("pisar-nemotron-unified-") then {
              assertEquals(partialCount, 0)
              assertEquals(finalCount, 1)
            } else {
              assert(partialCount > 0)
              assert(finalCount > 0)
            }
            assert(completed)
            println(
              s"Engine integration language=${language.value} pcmBytes=${bytes.size} pacedMs=100 partialsBeforeEOF=$partialCount finals=$finalCount totalMs=${(end - started) / 1000000}"
            )
          }
        } yield ()
      })
    }
}
