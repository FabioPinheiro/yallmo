package fmgp.yallmo.provider.sherpa

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.config.ProviderConfig
import java.net.URI
import scala.util.Try
import zio.*
import zio.http.*
import zio.json.*
import zio.stream.{Take, ZStream}

/** One scoped engine socket per recording. Construction validates configuration but never contacts the engine. */
final class SherpaOnnxProvider private (client: Client, settings: ProviderConfig.SherpaOnnx)
    extends LlmProviderAudioStreaming {
  import SherpaOnnxProvider.*

  override def inferenceWithAudioStream(
      config: AudioStreamConfig,
      audio: ZStream[Any, YallmoError, AudioChunk]
  ): ZStream[Any, YallmoError, AudioStreamEvent] = ZStream.unwrapScoped {
    for {
      output <- ZIO.acquireRelease(Queue.bounded[Take[YallmoError, AudioStreamEvent]](16))(_.shutdown)
      ready <- Promise.make[YallmoError, Unit]
      terminalFailure <- Promise.make[YallmoError, Nothing]
      opened <- Promise.make[YallmoError, WebSocketChannel]
      finished <- Promise.make[Nothing, Unit]
      completed <- Promise.make[Nothing, Unit]
      validation <- Ref.make(Validation())
      publish = (event: AudioStreamEvent) =>
        output
          .offer(Take.single(event))
          .timeoutFail(
            YallmoError.AudioStreamTimedOut("consumer")
          )(5.seconds)
          .unit
      fail = (error: YallmoError) => ready.fail(error).unit *> terminalFailure.fail(error).unit
      app = Handler
        .webSocket { channel =>
          channel
            .receiveAll {
              case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) =>
                opened.succeed(channel).unit *>
                  channel.send(ChannelEvent.Read(WebSocketFrame.Text(Start(config = config).toJson)))
              case ChannelEvent.Read(frame: WebSocketFrame.Text) =>
                val text = frame.text
                (for {
                  _ <- ZIO.fail(protocol).when(!frame.isFinal || text.length > 16384)
                  wire <- ZIO.fromEither(text.fromJson[Response].left.map(_ => protocol))
                  _ <- wire.`type` match {
                    case "error" => ZIO.fail(engineError(wire.code))
                    case "ready" =>
                      for {
                        previous <- ready.isDone
                        _ <- ZIO.fail(protocol).when(previous)
                        _ <- ZIO
                          .fail(protocol)
                          .unless(
                            wire.version.contains(1) && wire.language.contains(config.language.value) &&
                              wire.format.contains(config.format.value) && wire.model.exists(_.nonEmpty) &&
                              wire.maxChunkBytes.contains(AudioChunk.MaxBytes) && wire.maxRecordingBytes
                                .contains(960000)
                          )
                        _ <- publish(AudioStreamEvent.Started(wire.model.getOrElse("")))
                        _ <- ready.succeed(())
                      } yield ()
                    case "partial" | "final" =>
                      for {
                        accepted <- ready.isDone
                        _ <- ZIO.fail(protocol).unless(accepted)
                        event <- validation.modify { previous =>
                          previous.accept(wire) match {
                            case Left(error)          => (Left(error), previous)
                            case Right((next, event)) => (Right(event), next)
                          }
                        }.absolve
                        _ <- publish(event)
                      } yield ()
                    case "completed" =>
                      for {
                        sent <- finished.isDone
                        state <- validation.get
                        _ <- ZIO
                          .fail(protocol)
                          .unless(sent && state.current.isEmpty && wire.sequence.contains(state.sequence + 1))
                        _ <- publish(AudioStreamEvent.Completed)
                        _ <- completed.succeed(())
                        _ <- output.offer(Take.end)
                      } yield ()
                    case _ => ZIO.fail(protocol)
                  }
                } yield ()).catchAll(error => fail(error) *> channel.shutdown)
              case ChannelEvent.Read(WebSocketFrame.Ping)     => channel.send(ChannelEvent.Read(WebSocketFrame.Pong))
              case ChannelEvent.Read(WebSocketFrame.Pong)     => ZIO.unit
              case ChannelEvent.Read(_: WebSocketFrame.Close) => channel.shutdown
              case ChannelEvent.Read(_)                       => fail(protocol) *> channel.shutdown
              case ChannelEvent.ExceptionCaught(_)            => channel.shutdown
              case _                                          => ZIO.unit
            }
            .ensuring(
              completed.isDone.flatMap(done =>
                ZIO.unless(done)(fail(YallmoError.AudioStreamFailed("Engine connection closed before completion")))
              ) *> channel.shutdown
            )
        }
        .withConfig(
          WebSocketConfig.default
            .forwardCloseFrames(true)
            .forceCloseTimeout(1.second)
            .decoderConfig(SocketDecoder.default.maxFramePayloadLength(16384))
        )
      socketClient = settings.authToken.fold(client)(token => client.addHeader("Authorization", s"Bearer $token"))
      _ <- socketClient
        .uri(URI.create(settings.endpoint))
        .socket(app)
        .mapError(_ => YallmoError.AudioStreamFailed("Engine connection failed"))
        .timeoutFail(YallmoError.AudioStreamTimedOut("connection"))(
          Duration.fromSeconds(settings.connectionTimeoutSeconds)
        )
      channel <- opened.await.timeoutFail(YallmoError.AudioStreamTimedOut("handshake"))(
        Duration.fromSeconds(settings.connectionTimeoutSeconds)
      )
      _ <- ZIO.addFinalizer(channel.shutdown)
      _ <- ready.await.timeoutFail(YallmoError.AudioStreamTimedOut("ready"))(
        Duration.fromSeconds(settings.connectionTimeoutSeconds)
      )
      _ <- (audio.runForeach(chunk =>
        channel
          .send(ChannelEvent.Read(WebSocketFrame.Binary(chunk.bytes)))
          .mapError(_ => YallmoError.AudioStreamFailed("Engine audio send failed"))
      ) *>
        finished.succeed(()) *>
        channel
          .send(ChannelEvent.Read(WebSocketFrame.Text("{\"type\":\"finish\"}")))
          .mapError(_ => YallmoError.AudioStreamFailed("Engine finish failed")) *>
        completed.await.timeoutFail(YallmoError.AudioStreamTimedOut("finalization"))(
          Duration.fromSeconds(settings.finalizationTimeoutSeconds)
        ))
        .catchAll(error => fail(error) *> channel.shutdown)
        .forkScoped
    } yield ZStream.fromQueue(output).flattenTake.interruptWhen(terminalFailure.await)
  }
}

object SherpaOnnxProvider {
  private val protocol = YallmoError.ProtocolFailure("Invalid audio engine response")
  def make(client: Client, settings: ProviderConfig.SherpaOnnx): Either[YallmoError, SherpaOnnxProvider] =
    Either.cond(
      Try(URI.create(settings.endpoint)).toOption.exists(uri =>
        Set("ws", "wss").contains(uri.getScheme) && uri.getHost != null && uri.getUserInfo == null &&
          uri.getQuery == null && uri.getFragment == null && uri.getPath == "/stream"
      ) && settings.authToken.forall(token => token.nonEmpty && !token.exists(_.isWhitespace)) &&
        settings.connectionTimeoutSeconds >= 1 && settings.connectionTimeoutSeconds <= 60 &&
        settings.finalizationTimeoutSeconds >= 1 && settings.finalizationTimeoutSeconds <= 60,
      new SherpaOnnxProvider(client, settings),
      YallmoError.InvalidConfig("Invalid Sherpa endpoint, credentials or timeouts")
    )

  private case class Start(`type`: String = "start", version: Int = 1, config: AudioStreamConfig) derives JsonCodec
  private[sherpa] case class Response(
      `type`: String,
      version: Option[Int] = None,
      model: Option[String] = None,
      language: Option[String] = None,
      format: Option[String] = None,
      maxChunkBytes: Option[Int] = None,
      maxRecordingBytes: Option[Int] = None,
      segmentId: Option[AudioSegmentId] = None,
      sequence: Option[Long] = None,
      text: Option[String] = None,
      code: Option[String] = None
  ) derives JsonCodec

  private[sherpa] case class Validation(
      sequence: Long = 0,
      current: Option[AudioSegmentId] = None,
      finals: Set[AudioSegmentId] = Set.empty
  ) {
    def accept(wire: Response): Either[YallmoError, (Validation, AudioStreamEvent)] = for {
      id <- wire.segmentId.toRight(protocol)
      text <- wire.text.filter(_.length <= 8192).toRight(protocol)
      _ <- Either.cond(
        wire.sequence.contains(sequence + 1) && !finals.contains(id) &&
          current.forall(_ == id) && finals.size < 300,
        (),
        protocol
      )
      isFinal = wire.`type` == "final"
      next = copy(
        sequence = sequence + 1,
        current = if isFinal then None else Some(id),
        finals = if isFinal then finals + id else finals
      )
      event = if isFinal then AudioStreamEvent.TextFinal(id, text) else AudioStreamEvent.TextPartial(id, text)
    } yield (next, event)
  }

  private def engineError(code: Option[String]): YallmoError = code match {
    case Some("Busy")           => YallmoError.AudioStreamBusy
    case Some("Authentication") => YallmoError.AuthenticationFailure("Audio engine rejected authentication")
    case Some("InvalidConfig")  => YallmoError.InvalidConfig("Audio engine rejected configuration")
    case Some("Timeout")        => YallmoError.AudioStreamTimedOut("engine")
    case _                      => YallmoError.AudioStreamFailed("Audio engine failed")
  }
}
