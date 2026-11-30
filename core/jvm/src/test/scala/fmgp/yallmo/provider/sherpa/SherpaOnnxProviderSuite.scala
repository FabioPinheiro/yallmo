package fmgp.yallmo.provider.sherpa

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.config.{Config as AppConfig, ProviderConfig}
import munit.FunSuite
import zio.*
import zio.http.*
import zio.json.*
import zio.stream.ZStream

final class SherpaOnnxProviderSuite extends FunSuite {
  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
  private val segment = AudioSegmentId.fresh()
  private val ready =
    """{"type":"ready","version":1,"model":"fake","language":"en","format":"pcm16le-mono-16000","maxChunkBytes":6400,"maxRecordingBytes":960000}"""
  private val chunk = AudioChunk.from(Chunk.fill(3200)(0.toByte)).toOption.get
  private def text(kind: String, sequence: Int): String =
    s"""{"type":"$kind","sequence":$sequence,"segmentId":"${segment.value}","text":"revised"}"""

  private def withPeer[A](respond: (WebSocketChannel, String) => Task[Unit])(
      use: SherpaOnnxProvider => ZIO[Any, YallmoError, A]
  ): A = run(ZIO.scoped {
    val socket = Handler
      .webSocket { channel =>
        channel
          .receiveAll {
            case ChannelEvent.Read(WebSocketFrame.Text(value)) => respond(channel, value)
            case ChannelEvent.Read(_: WebSocketFrame.Binary)   => ZIO.unit
            case ChannelEvent.Read(_: WebSocketFrame.Close)    => channel.shutdown
            case _                                             => ZIO.unit
          }
          .ensuring(channel.shutdown)
      }
      .withConfig(WebSocketConfig.default.forwardCloseFrames(true))
    for {
      env <- Server.defaultWith(_.binding("127.0.0.1", 0).gracefulShutdownTimeout(100.millis)).build
      port <- Server
        .install(Routes(Method.GET / "stream" -> handler { (_: Request) => socket.toResponse }))
        .provideEnvironment(env)
      client <- Client.default.build.map(_.get[Client])
      provider <- ZIO.fromEither(
        SherpaOnnxProvider.make(
          client,
          ProviderConfig.SherpaOnnx(s"ws://127.0.0.1:$port/stream", finalizationTimeoutSeconds = 1)
        )
      )
      result <- use(provider).timeoutFail(YallmoError.AudioStreamTimedOut("test"))(10.seconds)
    } yield result
  })
  private def send(channel: WebSocketChannel, value: String): Task[Unit] =
    channel.send(ChannelEvent.Read(WebSocketFrame.Text(value)))

  test("Ready, revised partials, final and explicit Completed stream without collecting input") {
    val events = withPeer { (channel, request) =>
      if request.contains("start") then send(channel, ready)
      else
        send(channel, text("partial", 1)) *> send(channel, text("partial", 2)) *>
          send(channel, text("final", 3)) *> send(channel, """{"type":"completed","sequence":4}""")
    }(_.inferenceWithAudioStream(AudioStreamConfig(), ZStream(chunk)).runCollect)
    assertEquals(
      events,
      Chunk(
        AudioStreamEvent.Started("fake"),
        AudioStreamEvent.TextPartial(segment, "revised"),
        AudioStreamEvent.TextPartial(segment, "revised"),
        AudioStreamEvent.TextFinal(segment, "revised"),
        AudioStreamEvent.Completed
      )
    )
  }
  test("socket closure is never synthesized as successful recording completion") {
    val result = withPeer((channel, request) =>
      if request.contains("start") then send(channel, ready) else channel.shutdown
    )(_.inferenceWithAudioStream(AudioStreamConfig(), ZStream(chunk)).runCollect.either)
    assert(result.isLeft)
  }
  test("Busy, authentication, invalid config and malformed replies are sanitized failures") {
    List("Busy", "Authentication", "InvalidConfig", "SECRET").foreach { code =>
      val result = withPeer((channel, _) => send(channel, s"""{"type":"error","code":"$code","text":"SECRET"}"""))(
        _.inferenceWithAudioStream(AudioStreamConfig(), ZStream.empty).runCollect.either
      )
      assert(result.isLeft)
      assert(!result.swap.toOption.get.getMessage.contains("SECRET"))
    }
    val malformed = withPeer((channel, _) => send(channel, "SECRET"))(
      _.inferenceWithAudioStream(AudioStreamConfig(), ZStream.empty).runCollect.either
    )
    assert(malformed.swap.toOption.get.isInstanceOf[YallmoError.ProtocolFailure])
  }
  test("normal input EOF requires completion within the finalization deadline") {
    val result = withPeer((channel, request) => if request.contains("start") then send(channel, ready) else ZIO.unit)(
      _.inferenceWithAudioStream(AudioStreamConfig(), ZStream.empty).runCollect.either
    )
    assert(result.swap.toOption.get.isInstanceOf[YallmoError.AudioStreamTimedOut])
  }
  test("input failure is not Finish or successful EOF") {
    val failure = YallmoError.AudioStreamFailed("source failed")
    val result = withPeer((channel, _) => send(channel, ready))(
      _.inferenceWithAudioStream(AudioStreamConfig(), ZStream.fail(failure)).runCollect.either
    )
    assertEquals(result, Left(failure))
  }
  test("a stalled result consumer fails out of band instead of blocking error delivery behind a full queue") {
    val result = withPeer { (channel, _) =>
      send(channel, ready) *> ZIO.foreachDiscard(1 to 40)(n => send(channel, text("partial", n)))
    } { provider =>
      ZIO.scoped {
        for {
          pull <- provider.inferenceWithAudioStream(AudioStreamConfig(), ZStream.never).toPull
          _ <- pull.mapError(_.getOrElse(YallmoError.ProtocolFailure("Unexpected test EOF")))
          _ <- ZIO.sleep(6.seconds)
          result <- pull.either
        } yield result
      }
    }
    assert(result.isLeft)
    assert(result.swap.toOption.flatten.exists(_.isInstanceOf[YallmoError.AudioStreamTimedOut]))
  }

  test("output interruption cancels input consumption and its finalizers") {
    withPeer((channel, _) => send(channel, ready)) { provider =>
      for {
        entered <- Promise.make[Nothing, Unit]
        released <- Promise.make[Nothing, Unit]
        source = ZStream.fromZIO(entered.succeed(()) *> ZIO.never).ensuring(released.succeed(()).unit)
        fiber <- provider.inferenceWithAudioStream(AudioStreamConfig(), source).runDrain.fork
        _ <- entered.await
        _ <- fiber.interrupt
        _ <- released.await
      } yield ()
    }
  }
  test("segment revisions, finalized identities and monotonic sequence are validated") {
    import SherpaOnnxProvider.{Response, Validation}
    val partial = Response("partial", segmentId = Some(segment), sequence = Some(1), text = Some("p"))
    val next = Validation().accept(partial).toOption.get._1
    assert(next.accept(partial).isLeft)
    assert(next.accept(partial.copy(sequence = Some(2), segmentId = Some(AudioSegmentId.fresh()))).isLeft)
    val finalized = next.accept(partial.copy(`type` = "final", sequence = Some(2))).toOption.get._1
    assert(finalized.accept(partial.copy(sequence = Some(3))).isLeft)
  }
  test("old config remains disabled; speech configuration round trips and display redacts credentials") {
    assertEquals("{}".fromJson[AppConfig].toOption.get.agents, Map.empty)
    val settings = ProviderConfig.SherpaOnnx("ws://127.0.0.1:6006/stream", Some("private"))
    val config: ProviderConfig = settings
    assertEquals(config.toJson.fromJson[ProviderConfig], Right(config))
    assert(!settings.toString.contains("private"))
  }
}
