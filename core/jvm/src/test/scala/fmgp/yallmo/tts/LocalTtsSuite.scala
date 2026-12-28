package fmgp.yallmo.tts

import fmgp.yallmo.orchestration.config.{Config, ConfigService, ProviderConfig, ProviderId}
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets.US_ASCII
import munit.ZSuite
import zio.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json

final class LocalTtsSuite extends ZSuite {
  private def wav(rate: Int, frames: Int = 2): Chunk[Byte] = {
    val size = frames * 2
    val buf = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
    buf.put("RIFF".getBytes(US_ASCII)).putInt(36 + size).put("WAVEfmt ".getBytes(US_ASCII)).putInt(16)
    buf.putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    buf.put("data".getBytes(US_ASCII)).putInt(size)
    Chunk.fromArray(buf.array())
  }

  private final case class Call(path: String, query: Map[String, Chunk[String]], body: String, auth: Option[String])

  private def withServer[A](run: (Client, String, Ref[Vector[Call]]) => Task[A]): Task[A] = ZIO.scoped {
    for {
      calls <- Ref.make(Vector.empty[Call])
      routes = Routes(Method.ANY / trailing -> handler { (_: Path, request: Request) =>
        for {
          body <- request.body.asString.orDie
          url = request.url.path.encode
          _ <- calls.update(_ :+ Call(url, request.url.queryParams.map, body, request.headers.get("Authorization")))
        } yield (request.method, url) match {
          case (Method.GET, "/us/v1/models") =>
            Response.json("""{"object":"list","data":[{"id":"piper","object":"model"}]}""")
          case (Method.GET, "/us/v1/voices") =>
            Response.json(
              """{"data":[{"id":"lessac","model":"piper","name":"Lessac","language":"en-US","object":"voice"}]}"""
            )
          case (Method.POST, "/us/v1/audio/speech") if body.contains("missing") =>
            val param = if body.contains("missing model") then "model" else "voice"
            Response.json(s"""{"error":{"param":"$param","message":"private text"}}""").status(Status.NotFound)
          case (Method.POST, "/us/v1/audio/speech") if body.contains("busy") =>
            // An oversized proxy error must still signal Busy, not a splittable audio response.
            Response.text("x" * 9000).status(Status.ServiceUnavailable)
          case (Method.POST, "/us/v1/audio/speech") if body.contains("broken") => audio(wav(22050).dropRight(1))
          case (Method.POST, "/us/v1/audio/speech")                            => audio(wav(22050))
          case (Method.POST, "/uk/v1/audio/speech")                            => audio(wav(24000))
          case _                                                               => Response.status(Status.NotFound)
        }
      })
      server <- Server.defaultWith(_.binding("127.0.0.1", 0).gracefulShutdownTimeout(100.millis)).build
      port <- Server.install(routes).provideEnvironment(server)
      environment <- Client.default.build
      result <- run(environment.get[Client], s"http://127.0.0.1:$port", calls)
    } yield result
  }

  private def audio(data: Chunk[Byte]): Response =
    Response(body = Body.fromChunk(data)).addHeader("Content-Type", "audio/wav")

  private val us = ProviderId.unsafe("first")
  private val uk = ProviderId.unsafe("second")

  private def config(base: String, id: ProviderId, voice: String): ConfigService = ConfigService.fixed(
    Config(
      providers = Map(
        us -> ProviderConfig.LocalTts(s"$base/us/v1/", "piper"),
        uk -> ProviderConfig.LocalTts(s"$base/uk/v1", "kokoro")
      ),
      tts = List(Config.Tts(id, voice))
    )
  )

  private def service(client: Client, config: ConfigService) =
    TtsService.default.provideEnvironment(ZEnvironment(config, client))

  private def failureOf[A](effect: IO[TtsError, A]): Task[TtsError] =
    effect.flip.orElseFail(new AssertionError("Expected synthesis to fail"))

  testZ("resolves only the selected engine and preserves complete WAV bytes and header rates") {
    withServer { (client, base, calls) =>
      ZIO.foreachDiscard(
        List((us, "us", "piper", "en_US-lessac-medium", 22050), (uk, "uk", "kokoro", "bf_emma", 24000))
      ) { case (id, path, model, voice, rate) =>
        for {
          tts <- service(client, config(base, id, voice))
          clip <- tts.next("Hello!", speed = 1.25)
          seen <- calls.getAndSet(Vector.empty)
        } yield {
          assertEquals(clip, SpeechPage(AudioClip(wav(rate), rate), None))
          assertEquals(seen.map(_.path), Vector(s"/$path/v1/audio/speech"))
          assertEquals(seen.head.auth, None)
          val expected =
            s"""{"model":"$model","voice":"$voice","input":"Hello!","speed":1.25,"response_format":"wav"}"""
          assertEquals(seen.head.body.fromJson[Json], expected.fromJson[Json])
        }
      }
    }
  }

  testZ("whole-segment synthesis sends every sentence literally once and rejects oversized input") {
    withServer { (client, base, calls) =>
      for {
        tts <- service(client, config(base, uk, "af_heart"))
        clip <- tts.synthesize(SpeechSegment("**Hello.** A second sentence."))
        oversized <- failureOf(tts.synthesize(SpeechSegment("x" * 501)))
        invalid <- failureOf(tts.synthesize(SpeechSegment("\uD800")))
        seen <- calls.get
      } yield {
        assertEquals(clip, AudioClip(wav(24000), 24000))
        assertEquals(oversized, TtsError.RequestTooLarge)
        assertEquals(invalid, TtsError.InvalidInput)
        assertEquals(seen.size, 1)
        assertEquals(
          seen.head.body.fromJson[Json.Obj].toOption.get.fields.toMap.apply("input"),
          Json.Str("**Hello.** A second sentence.")
        )
      }
    }
  }

  testZ("explicit discovery uses the selected base and model filter") {
    withServer { (client, base, calls) =>
      for {
        selected <- config(base, us, "lessac").firstTts.someOrFail(TtsError.NotConfigured)
        provider <- ZIO.fromEither(LocalTtsProvider.make(client, selected))
        models <- provider.models
        voices <- provider.voices("piper")
        seen <- calls.get
      } yield {
        assertEquals(models, Chunk("piper"))
        assertEquals(voices, Chunk(TtsVoice("piper", "lessac", "Lessac", "en-US")))
        assertEquals(seen.map(_.path), Vector("/us/v1/models", "/us/v1/voices"))
        assertEquals(seen.last.query, Map("model" -> Chunk("piper")))
      }
    }
  }

  testZ("no default, invalid speed, blank input or invalid cursor never contacts an engine") {
    withServer { (client, base, calls) =>
      for {
        missing <- failureOf(service(client, ConfigService.fixed(Config())))
        tts <- service(client, config(base, us, "lessac"))
        badSpeed <- failureOf(tts.next("Hello", speed = Double.NaN))
        empty <- failureOf(tts.next("  "))
        cursor <- failureOf(tts.next("😀!", 1))
        seen <- calls.get
      } yield {
        assertEquals(missing, TtsError.NotConfigured)
        assertEquals(badSpeed, TtsError.InvalidInput)
        assertEquals(empty, TtsError.NoSpeech)
        assertEquals(cursor, TtsError.InvalidInput)
        assertEquals(seen.size, 0)
      }
    }
  }

  testZ("pulls one sentence at a time; cancellation and errors stop later requests, without fallback") {
    withServer { (client, base, calls) =>
      for {
        tts <- service(client, config(base, us, "lessac"))
        _ <- tts.clips("One. Two!").take(1).runDrain
        failure <- failureOf(tts.clips("First. busy. Never.").runDrain)
        voice <- failureOf(tts.next("missing voice"))
        model <- failureOf(tts.next("missing model"))
        broken <- failureOf(tts.next("broken"))
        seen <- calls.get
      } yield {
        assertEquals(failure, TtsError.Busy)
        assertEquals(voice, TtsError.VoiceNotInstalled)
        assertEquals(model, TtsError.ModelNotInstalled)
        assertEquals(broken, TtsError.InvalidAudio)
        assert(seen.forall(_.path == "/us/v1/audio/speech"))
        val inputs = seen.map(_.body.fromJson[Json.Obj].toOption.get.fields.toMap.apply("input"))
        assertEquals(
          inputs,
          Vector("One.", "First.", "busy.", "missing voice", "missing model", "broken").map(Json.Str(_))
        )
      }
    }
  }

  test("prefer whole words, resume at the next sentence and skip separator whitespace") {
    val speech = new LocalSpeech("custom", "voice")
    val word = "a" * 495
    val input = s"  $word  hello!   Next.  "
    val (first, secondOffset) = speech.next(input, 0, 0.75).toOption.get
    val (second, lastOffset) = speech.next(input, secondOffset.get, 0.75).toOption.get
    assertEquals(first, SpeechSegment(word, 0.75))
    assertEquals(second, SpeechSegment("hello!", 0.75))
    assertEquals(speech.next(input, lastOffset.get, 0.75), Right((SpeechSegment("Next.", 0.75), None)))
  }

  test("split by code point and by actual UTF-8 JSON bytes, without losing text") {
    val normal = new LocalSpeech("custom", "voice")
    val input = "😀" * 501
    val (segment, next) = normal.next(input, 0, 1.0).toOption.get
    assertEquals(segment.text, "😀" * 500)
    assertEquals(next, Some(1000))
    assertEquals(normal.body(SpeechSegment(input)), Left(TtsError.RequestTooLarge))
    val large = new LocalSpeech("custom", "v" * 7800)
    val escaped = "\"\\😀" * 100
    val (first, rest) = large.next(escaped, 0, 1.0).toOption.get
    assert(large.body(first).exists(_.length <= 8192))
    assertEquals(first.text + escaped.substring(rest.get), escaped)
    assertEquals(new LocalSpeech("custom", "v" * 8200).next("a", 0, 1.0), Left(TtsError.RequestTooLarge))
  }

  test("reject malformed WAV sizes, channels, encoding, bit depth, frame alignment and duration") {
    val valid = wav(24000)
    List(0, 4, 16, 20, 22, 28, 32, 34, 40).foreach { index =>
      assertEquals(LocalWav.decode(valid.updated(index, 3.toByte)), Left(TtsError.InvalidAudio))
    }
    assertEquals(LocalWav.decode(wav(8000, 8000 * 90 + 1)), Left(TtsError.InvalidAudio))
    assertEquals(LocalWav.decode(Chunk.fill(LocalWav.MaxBytes + 1)(0.toByte)), Left(TtsError.ResponseTooLarge))
  }
}
