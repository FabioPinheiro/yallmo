package fmgp.yallmo.server

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.orchestration.config.{
  Config as AppConfig,
  AgentConfig,
  StreamingTranscriberConfig,
  ProviderConfig,
  ProviderId
}
import fmgp.yallmo.server.application.TestServerApplication
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import java.util.Base64
import munit.ZSuite
import zio.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json

final class AudioRpcSuite extends ZSuite {
  private val actor = AgentId("test-agent")
  private val agent = new Agent[Any] {
    val id = actor
    def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
      ZIO.dieMessage("Live dictation must not invoke a chat agent")
  }
  private def result[A: JsonCodec](text: String): A = text.fromJson[JsonRpc.Success[A]].fold(fail(_), _.result)
  private def call[A: JsonCodec](
      rpc: OrchestratorRpc,
      connection: OrchestratorRpc.Connection,
      method: String,
      params: A
  ): UIO[String] =
    rpc.handle(JsonRpc.Request(Json.Str("request"), method, params).toJson, connection).map(_.get)

  testZ("audio expected failures project exact sanitized categories without changing legacy mapping") {
    ZIO.scoped(for {
      configured <- TestServerApplication.make()
      rpc = new OrchestratorRpc(configured)
      results <- ZIO.foreach(
        List[(YallmoError, Int)](
          YallmoError.AudioStreamBusy -> ErrorCode.Busy,
          YallmoError.InvalidConfig("PRIVATE engine config") -> ErrorCode.Rejected,
          YallmoError.ProtocolFailure("PRIVATE foreign recording or sequence gap") -> ErrorCode.Rejected,
          YallmoError.AudioStreamTimedOut("PRIVATE stage") -> ErrorCode.TimedOut,
          YallmoError.AudioStreamFailed("PRIVATE engine detail") -> ErrorCode.Rejected,
          YallmoError.Unexpected(new RuntimeException("PRIVATE")) -> JsonRpc.Error.InternalError.code
        )
      ) { (failure, expected) => rpc.audioDomain(ZIO.fail(failure)).either.map((_, expected)) }
    } yield results.foreach { (actual, expected) =>
      assertEquals(actual.swap.toOption.get.code, expected)
      assert(!actual.swap.toOption.get.message.contains("PRIVATE"))
    })
  }

  testZ("audio and orchestration notifications coexist on the initialized connection without creating a chat turn") {
    ZIO
      .scoped {
        val segment = AudioSegmentId.fresh()
        def send(channel: WebSocketChannel, text: String) = channel.send(ChannelEvent.Read(WebSocketFrame.Text(text)))
        val socket = Handler
          .webSocket { channel =>
            channel
              .receiveAll {
                case ChannelEvent.Read(WebSocketFrame.Text(value)) if value.contains("start") =>
                  send(
                    channel,
                    """{"type":"ready","version":1,"model":"fake","language":"en","format":"pcm16le-mono-16000","maxChunkBytes":6400,"maxRecordingBytes":960000}"""
                  )
                case ChannelEvent.Read(_: WebSocketFrame.Binary) =>
                  send(channel, s"""{"type":"partial","sequence":1,"segmentId":"${segment.value}","text":"preview"}""")
                case ChannelEvent.Read(WebSocketFrame.Text(_)) =>
                  send(
                    channel,
                    s"""{"type":"final","sequence":2,"segmentId":"${segment.value}","text":"transcript"}"""
                  ) *>
                    send(channel, """{"type":"completed","sequence":3}""")
                case ChannelEvent.Read(_: WebSocketFrame.Close) => channel.shutdown
                case _                                          => ZIO.unit
              }
              .ensuring(channel.shutdown)
          }
          .withConfig(WebSocketConfig.default.forwardCloseFrames(true))
        for {
          env <- Server.defaultWith(_.binding("127.0.0.1", 0).gracefulShutdownTimeout(100.millis)).build
          port <- Server
            .install(Routes(Method.GET / "stream" -> handler { (_: Request) => socket.toResponse }))
            .provideEnvironment(env)
          id = ProviderId.unsafe("speech")
          configured <- TestServerApplication.make(
            Chunk(agent),
            config = AppConfig(
              providers = Map(id -> ProviderConfig.SherpaOnnx(s"ws://127.0.0.1:$port/stream")),
              agents = Map(AgentId("test-streaming") -> AgentConfig(StreamingTranscriberConfig.AgentType, Seq(id)))
            )
          )
          rpc = new OrchestratorRpc(configured)
          connection <- rpc.openAuthenticatedConnection(UserId("audio-user"))
          initialized <- call(rpc, connection, Initialize.method, Initialize.Params("test"))
          _ <- call(
            rpc,
            connection,
            EventsSubscribe.method,
            EventsSubscribe.Params("events-test", SubscriptionScope.All())
          )
          rejectedTargets <- ZIO.foreach(List(actor, AgentId("missing-transcriber"))) { id =>
            call(rpc, connection, AudioStart.method, AudioStart.Params(id, "invalid-target"))
          }
          _ <- ZIO.succeed(
            assert(rejectedTargets.forall(_.fromJson[JsonRpc.Failure].toOption.get.error.code == ErrorCode.Rejected))
          )
          start <- call(
            rpc,
            connection,
            AudioStart.method,
            AudioStart.Params(AgentId("test-streaming"), "audio-test", Some(AudioLanguage.English))
          )
          recording = result[AudioStart.Result](start).recordingId
          started <- rpc.nextNotification(connection)
          duplicate <- call(
            rpc,
            connection,
            AudioStart.method,
            AudioStart.Params(AgentId("test-streaming"), "duplicate", Some(AudioLanguage.English))
          )
          foreign <- call(
            rpc,
            connection,
            AudioAppend.method,
            AudioAppend.Params(fmgp.yallmo.server.protocol.AudioRecordingId.fresh(), 0, "AAA=")
          )
          _ <- ZIO.succeed {
            assertEquals(duplicate.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.Busy)
            assertEquals(foreign.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.Rejected)
          }
          _ <- call(
            rpc,
            connection,
            AudioAppend.method,
            AudioAppend.Params(recording, 0, Base64.getEncoder.encodeToString(Array[Byte](0, 0)))
          )
            .zipPar(configured.application.master.createSession(SessionId.unsafe("audio-coexist"), Chunk(actor)))
          mixed <- ZIO.collectAll(List.fill(3)(rpc.nextNotification(connection)))
          listed <- call(rpc, connection, SessionsList.method, Empty())
          _ <- call(rpc, connection, AudioFinish.method, AudioFinish.Params(recording, 0))
          finalText <- rpc.nextNotification(connection)
          terminal <- rpc.nextNotification(connection)
          other <- rpc.openAuthenticatedConnection(UserId("other-audio-user"))
          _ <- call(rpc, other, Initialize.method, Initialize.Params("other-test"))
          foreignRecording <- call(rpc, other, AudioAppend.method, AudioAppend.Params(recording, 0, "AAA="))
          otherStart <- call(
            rpc,
            other,
            AudioStart.method,
            AudioStart.Params(AgentId("test-streaming"), "sequence-test", Some(AudioLanguage.English))
          )
          gap <- call(
            rpc,
            other,
            AudioAppend.method,
            AudioAppend.Params(result[AudioStart.Result](otherStart).recordingId, 1, "AAA=")
          )
          _ <- ZIO.succeed {
            assertEquals(foreignRecording.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.Rejected)
            assertEquals(gap.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.Rejected)
          }
          _ <- rpc.disconnect(other)
          _ <- rpc.disconnect(connection)
        } yield {
          val info = result[Initialize.Result](initialized)
          assert(info.methods.contains(AudioStart.method))
          assertEquals(info.streamingTranscribers.map(_.agentId), Chunk(AgentId("test-streaming")))
          assert(started.contains(AudioUpdated.method))
          assertEquals(mixed.count(_.contains(EventsUpdate.method)), 2)
          assertEquals(mixed.count(_.contains(AudioUpdated.method)), 1)
          assertEquals(result[SessionsList.Result](listed).size, 1)
          assert(finalText.contains("TextFinal"))
          assert(terminal.contains("Completed"))
          assert(!terminal.contains("Saved"))
        }
      }
      .timeoutFail(new AssertionError("Audio RPC test timed out"))(10.seconds)
  }

  testZ("start readiness timeout and disabled configuration have explicit RPC categories") {
    ZIO.scoped {
      val socket = Handler.webSocket(channel => channel.receiveAll { case _ => ZIO.unit }.ensuring(channel.shutdown))
      for {
        env <- Server.defaultWith(_.binding("127.0.0.1", 0).gracefulShutdownTimeout(100.millis)).build
        port <- Server
          .install(Routes(Method.GET / "stream" -> handler { (_: Request) => socket.toResponse }))
          .provideEnvironment(env)
        id = ProviderId.unsafe("silent-speech")
        configured <- TestServerApplication.make(config =
          AppConfig(
            providers =
              Map(id -> ProviderConfig.SherpaOnnx(s"ws://127.0.0.1:$port/stream", connectionTimeoutSeconds = 1)),
            agents = Map(AgentId("test-streaming") -> AgentConfig(StreamingTranscriberConfig.AgentType, Seq(id)))
          )
        )
        rpc = new OrchestratorRpc(configured)
        connection <- rpc.openAuthenticatedConnection(UserId("timeout-user"))
        _ <- call(rpc, connection, Initialize.method, Initialize.Params("timeout-test"))
        timedOut <- call(
          rpc,
          connection,
          AudioStart.method,
          AudioStart.Params(AgentId("test-streaming"), "timeout", Some(AudioLanguage.English))
        )
        _ <- rpc.disconnect(connection)
        disabled <- TestServerApplication.make()
        disabledRpc = new OrchestratorRpc(disabled)
        rejected <- disabledRpc.openAuthenticatedConnection(UserId("disabled-user"))
        _ <- call(disabledRpc, rejected, Initialize.method, Initialize.Params("config-test"))
        invalid <- call(
          disabledRpc,
          rejected,
          AudioStart.method,
          AudioStart.Params(AgentId("test-streaming"), "disabled", Some(AudioLanguage.English))
        )
        _ <- disabledRpc.disconnect(rejected)
      } yield {
        assertEquals(timedOut.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.TimedOut)
        assertEquals(invalid.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.Rejected)
      }
    }
  }

  testZ("all audio methods require initialization and Operator permission and stay unadvertised when disabled") {
    ZIO.scoped(for {
      configured <- TestServerApplication.make()
      rpc = new OrchestratorRpc(configured)
      connection <- rpc.openConnection
      denied <- call(
        rpc,
        connection,
        AudioStart.method,
        AudioStart.Params(AgentId("test-streaming"), "audio-1", Some(AudioLanguage.English))
      )
      initialized <- call(rpc, connection, Initialize.method, Initialize.Params("viewer"))
      forbidden <- ZIO.foreach(List(AudioStart.method, AudioAppend.method, AudioFinish.method, AudioCancel.method))(
        method => call(rpc, connection, method, Empty())
      )
      _ <- rpc.disconnect(connection)
    } yield {
      assertEquals(denied.fromJson[JsonRpc.Failure].toOption.get.error.code, ErrorCode.Unauthorized)
      assert(forbidden.forall(_.fromJson[JsonRpc.Failure].toOption.get.error.code == ErrorCode.Forbidden))
      assert(!result[Initialize.Result](initialized).methods.contains(AudioStart.method))
    })
  }
}
