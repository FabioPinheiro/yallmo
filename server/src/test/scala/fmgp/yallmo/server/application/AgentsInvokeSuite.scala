package fmgp.yallmo.server.application

import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}
import fmgp.yallmo.orchestration.config.ConfigService

import fmgp.yallmo.tool.scalamode.{ScalamodeToolDefinition, ScalamodeTool, ScalaCodeExecutorServices, ScalamodeService}

import fmgp.yallmo.tool.{
  BashToolDefinition,
  FunctionCall,
  FunctionCallId,
  FunctionGenericOutput,
  FunctionKey,
  FunctionToolDefinition,
  ScalaModeOutput,
  ScalaModeResult
}

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.{
  AgentCapabilities,
  AgentConfig,
  Config,
  OAuthCredentialsConfig,
  ProviderConfig,
  ProviderId
}
import fmgp.yallmo.server.*
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Comparator
import munit.FunSuite
import scala.collection.immutable.VectorMap
import zio.{Config as _, *}
import zio.http.{Version as HttpVersion, *}
import zio.json.*
import zio.json.ast.Json
final class AgentsInvokeSuite extends FunSuite {
  override def munitTimeout =
    if sys.env.contains("YALLMO_TEST_BLOOD_LAUNCHER") then scala.concurrent.duration.Duration(6, "minutes")
    else super.munitTimeout

  private val human = AgentId("user-human")
  private val assistant = AgentId("assistant")
  private val providerId = ProviderId.unsafe("fake")
  private val input = Message(MessageData(human, None, Instant.EPOCH, Message.User("hello")))
  private val definition = AgentConfig(
    "OAIAgent",
    Seq(providerId),
    Json.Obj("model" -> Json.Str("test"), "systemPrompt" -> Json.Str("Configured instructions")),
    capabilities = AgentCapabilities(functions = Some(Set.empty))
  )
  private val config = Config(
    agents = Map(assistant -> definition),
    providers = Map(providerId -> ProviderConfig.OAI("http://fake.invalid/v1"))
  )
  private def answer =
    Response.text("""{"choices":[{"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}]}""")

  private val wav = Chunk.fromArray(
    java.util.Base64.getDecoder.decode("UklGRiYAAABXQVZFZm10IBAAAAABAAEAIi4AAERcAAACABAAZGF0YQIAAAAAAA==")
  )
  private val speechProvider = ProviderId.unsafe("speech")
  private val speechConfig = config.copy(
    providers = config.providers.updated(speechProvider, ProviderConfig.LocalTts("http://fake.invalid/v1", "kokoro")),
    tts = List(Config.Tts(speechProvider, "af_heart"))
  )

  test("stateless Read accepts unsaved literal text, denies viewers and never changes storage") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(Vector.empty[String])
        fixture <- make(
          request =>
            request.body.asString
              .flatMap(body => calls.update(_ :+ body))
              .as(Response(body = Body.fromChunk(wav)).addHeader("Content-Type", "audio/wav")),
          configuration = speechConfig
        )
        info <- initialize(fixture.rpc, fixture.connection, Some(human))
        options = decode[JsonRpc.Success[Initialize.Result]](info).result
        voice = options.speech.head.voiceId
        session <- seed(fixture.backend, human, None)
        _ <- fixture.live.append(session.id, human, Seq(Message.User("Unrelated saved text")))
        savedHead <- fixture.live.loadSession(session.id)
        before <- fixture.live.listMessages.zip(fixture.live.listBlobIds).zip(fixture.live.listSessions)
        viewer <- fixture.rpc.openConnection
        view <- initialize(fixture.rpc, viewer, None)
        denied <- call(fixture.rpc, viewer, SpeechSynthesize.method, SpeechSynthesize.Params(voice, "private"))
        _ <- fixture.rpc.disconnect(viewer)
        invalid <- ZIO.foreach(
          List(
            SpeechSynthesize.Params("stale", "hello"),
            SpeechSynthesize.Params(voice, " "),
            SpeechSynthesize.Params(voice, "x" * 501),
            SpeechSynthesize.Params(voice, "\uD800")
          )
        )(params => call(fixture.rpc, fixture.connection, SpeechSynthesize.method, params))
        replies <- ZIO.foreach(1 to 3)(_ =>
          call(
            fixture.rpc,
            fixture.connection,
            SpeechSynthesize.method,
            SpeechSynthesize.Params(voice, "Never saved. A second sentence.")
          )
        )
        sent <- calls.get
        after <- fixture.live.listMessages.zip(fixture.live.listBlobIds).zip(fixture.live.listSessions)
        agents <- fixture.live.listAgentIds
        afterHead <- fixture.live.loadSession(session.id)
      } yield {
        assertEquals(before, after)
        assertEquals(savedHead, afterHead)
        assert(!info.contains("fake.invalid"))
        assert(options.methods.contains(SpeechSynthesize.method))
        assertEquals(decode[JsonRpc.Success[Initialize.Result]](view).result.speech, Nil)
        assertEquals(decode[JsonRpc.Failure](denied).error.code, ErrorCode.Forbidden)
        invalid.foreach(raw => assertEquals(decode[JsonRpc.Failure](raw).error.code, ErrorCode.Rejected))
        assertEquals(sent.map(s => ujson.read(s)("input").str), Vector.fill(3)("Never saved. A second sentence."))
        replies.foreach(raw =>
          assertEquals(
            java.util.Base64.getDecoder
              .decode(decode[JsonRpc.Success[SpeechSynthesize.Result]](raw).result.wavBase64)
              .toSeq,
            wav.toSeq
          )
        )
        assert(!agents.exists(id => AgentId.value(id).startsWith("LocalSpeech")))
      }
    })
  }

  test("oversized WAV is a small retryable error; provider failures are sanitized; connection remains usable") {
    val bytes = wav.toArray
    val large = java.util.Arrays.copyOf(bytes, SpeechSynthesize.MaxWavBytes + 100)
    val header = java.nio.ByteBuffer.wrap(large).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    header.putInt(4, large.length - 8)
    header.putInt(40, large.length - 44)
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        fixture <- make(
          _ =>
            calls.getAndUpdate(_ + 1).map {
              case 0 => Response(body = Body.fromChunk(Chunk.fromArray(large))).addHeader("Content-Type", "audio/wav")
              case 1 => Response.text("private provider body").status(Status.InternalServerError)
              case _ => Response(body = Body.fromChunk(wav)).addHeader("Content-Type", "audio/wav")
            },
          configuration = speechConfig
        )
        info <- initialize(fixture.rpc, fixture.connection, Some(human))
        voice = decode[JsonRpc.Success[Initialize.Result]](info).result.speech.head.voiceId
        replies <- ZIO.foreach(1 to 3)(_ =>
          call(fixture.rpc, fixture.connection, SpeechSynthesize.method, SpeechSynthesize.Params(voice, "hello"))
        )
        messages <- fixture.live.listMessages
        blobs <- fixture.live.listBlobIds
      } yield {
        assertEquals(decode[JsonRpc.Failure](replies.head).error.code, SpeechSynthesize.AudioTooLarge)
        assert(replies.head.length < 512)
        assert(!replies(1).contains("private provider body"))
        assertEquals(
          decode[JsonRpc.Success[SpeechSynthesize.Result]](replies(2)).result.wavBase64,
          java.util.Base64.getEncoder.encodeToString(wav.toArray)
        )
        assertEquals(messages, Chunk.empty)
        assertEquals(blobs, Chunk.empty)
      }
    })
  }

  test("maximum inline WAV and batched synthesis stay within the unchanged full-envelope wire cap") {
    val bytes = java.util.Arrays.copyOf(wav.toArray, SpeechSynthesize.MaxWavBytes)
    val header = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    header.putInt(4, bytes.length - 8)
    header.putInt(40, bytes.length - 44)
    run(ZIO.scoped {
      for {
        fixture <- make(
          _ =>
            ZIO.succeed(
              Response(body = Body.fromChunk(Chunk.fromArray(bytes)))
                .addHeader("Content-Type", "audio/wav")
            ),
          configuration = speechConfig
        )
        info <- initialize(fixture.rpc, fixture.connection, Some(human))
        voice = decode[JsonRpc.Success[Initialize.Result]](info).result.speech.head.voiceId
        request = JsonRpc.Request(
          Json.Str(0.toChar.toString * 128),
          SpeechSynthesize.method,
          SpeechSynthesize.Params(voice, "whole text")
        )
        single <- fixture.rpc.handle(request.toJson, fixture.connection).someOrFailException
        small = JsonRpc.Request(Json.Str("list"), MessagesList.method, Empty())
        mixed <- fixture.rpc.handle(s"[${request.toJson},${small.toJson}]", fixture.connection).someOrFailException
        batch <- fixture.rpc.handle(s"[${request.toJson},${request.toJson}]", fixture.connection).someOrFailException
        next <- call(
          fixture.rpc,
          fixture.connection,
          SpeechSynthesize.method,
          SpeechSynthesize.Params(voice, "still usable")
        )
      } yield {
        assert(single.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 1024 * 1024)
        assertEquals(
          java.util.Base64.getDecoder
            .decode(decode[JsonRpc.Success[SpeechSynthesize.Result]](single).result.wavBase64)
            .toSeq,
          bytes.toSeq
        )
        assert(mixed.startsWith(s"[$single,"), "A batch that fits must preserve the full audio response")
        assert(batch.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 1024 * 1024)
        assertEquals(
          decode[Chunk[JsonRpc.Failure]](batch).map(_.error.code),
          Chunk.fill(2)(SpeechSynthesize.AudioTooLarge)
        )
        assertEquals(
          decode[JsonRpc.Success[SpeechSynthesize.Result]](next).result,
          decode[JsonRpc.Success[SpeechSynthesize.Result]](single).result
        )
      }
    })
  }

  test("Read concurrency is bounded and cancellation releases capacity without persisting artifacts") {
    run(ZIO.scoped {
      for {
        entered <- Ref.make(0)
        release <- Promise.make[Nothing, Unit]
        fixture <- make(
          _ =>
            entered.update(_ + 1) *> release.await.as(
              Response(body = Body.fromChunk(wav)).addHeader("Content-Type", "audio/wav")
            ),
          configuration = speechConfig
        )
        info <- initialize(fixture.rpc, fixture.connection, Some(human))
        voice = decode[JsonRpc.Success[Initialize.Result]](info).result.speech.head.voiceId
        request = call(
          fixture.rpc,
          fixture.connection,
          SpeechSynthesize.method,
          SpeechSynthesize.Params(voice, "temporary")
        )
        first <- request.fork
        _ <- entered.get.repeatUntil(_ == 1)
        second <- request.fork
        _ <- entered.get.repeatUntil(_ == 2)
        busy <- request
        _ <- first.interrupt
        replacement <- request.fork
        _ <- entered.get.repeatUntil(_ == 3)
        _ <- release.succeed(())
        completed <- second.join.zip(replacement.join)
        messages <- fixture.live.listMessages
        blobs <- fixture.live.listBlobIds
      } yield {
        assertEquals(decode[JsonRpc.Failure](busy).error.code, ErrorCode.Busy)
        assertEquals(
          decode[JsonRpc.Success[SpeechSynthesize.Result]](completed._1).result,
          decode[JsonRpc.Success[SpeechSynthesize.Result]](completed._2).result
        )
        assertEquals(messages, Chunk.empty)
        assertEquals(blobs, Chunk.empty)
      }
    })
  }

  test("configured TtsAgent persists full User and child AudioAttachment with no Read configuration") {
    val narrator = AgentId("narrator")
    val agentDefinition = decode[AgentConfig](
      """{"agentType":"TtsAgent","providerId":"speech","config":{"voice":"af_heart"},"capabilities":{"functions":[]}}"""
    )
    val settings = speechConfig.copy(agents = Map(narrator -> agentDefinition), tts = Nil)
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        calls <- Ref.make(Vector.empty[String])
        fixture <- make(
          request =>
            request.body.asString
              .flatMap(body => calls.update(_ :+ body))
              .as(Response(body = Body.fromChunk(wav)).addHeader("Content-Type", "audio/wav")),
          Some(root),
          settings
        )
        message = Message(input.data.copy(payload = Message.User("Hello. A second sentence.")))
        raw <- invoke(fixture, message, narrator)
        response = decode[JsonRpc.Success[Message]](raw).result
        audio = response.payload.asInstanceOf[MessagePayload.AudioAttachment]
        downloaded <- call(fixture.rpc, fixture.connection, BlobsRead.method, BlobsRead.Params(audio.blobId, 0, 100))
        rejected <- invoke(fixture, Message(input.data.copy(payload = Message.Assistant("not User"))), narrator)
        oversized <- invoke(fixture, Message(input.data.copy(payload = Message.User("x" * 501))), narrator)
        reopened <- OrchestratorLive.filesystem(root, fixture.runtime.catalog)
        stored <- reopened.listMessages
        blob <- reopened.readBlob(audio.blobId)
        sessions <- reopened.listSessions
        sent <- calls.get
        info <- initialize(fixture.rpc, fixture.connection, Some(human))
      } yield {
        assertEquals(decode[JsonRpc.Success[Initialize.Result]](info).result.speech, Nil)
        assertEquals(response.agentId, narrator)
        assertEquals(response.parentId, Some(message.id))
        assert(stored.exists(_.id == message.id))
        assert(stored.exists(_.id == response.id))
        assertEquals(audio.blobIds, Chunk(blob.id))
        assertEquals(blob.bytes, wav)
        assertEquals(audio.format, AudioFormat.Wav)
        assertEquals(
          response.payload.role,
          MessageRole.User
        ) // Authorship, not the global audio-input role, identifies narrator.
        assertEquals(MessageSnapshot.from(response).agentId, narrator)
        assertEquals(
          decode[JsonRpc.Success[BlobsRead.Result]](downloaded).result.dataBase64,
          java.util.Base64.getEncoder.encodeToString(wav.toArray)
        )
        assertEquals(sent.map(s => ujson.read(s)("input").str), Vector("Hello. A second sentence."))
        assertEquals(decode[JsonRpc.Failure](rejected).error.code, ErrorCode.Rejected)
        assertEquals(decode[JsonRpc.Failure](oversized).error.code, ErrorCode.Rejected)
        assertEquals(sessions, Chunk.empty)
      }
    })
  }

  for persisted <- List(false, true) do
    test(
      s"TtsAgent turn.submit ignores earlier history and persists WAV before publishing audio (filesystem=$persisted)"
    ) {
      val narrator = AgentId("narrator")
      val settings = speechConfig.copy(
        agents =
          Map(narrator -> AgentConfig("TtsAgent", Seq(speechProvider), Json.Obj("voice" -> Json.Str("af_heart")))),
        tts = Nil
      )
      run(ZIO.scoped {
        for {
          root <- if persisted then temporaryRoot.map(Some(_)) else ZIO.none
          calls <- Ref.make(Vector.empty[String])
          fixture <- make(
            request =>
              request.body.asString
                .flatMap(body => calls.update(_ :+ body))
                .as(Response(body = Body.fromChunk(wav)).addHeader("Content-Type", "audio/wav")),
            root,
            settings
          )
          session <- seed(fixture.backend, human, None)
          _ <- fixture.live.append(session.id, human, Seq(Message.User("Old text must not be read")))
          first <- call(
            fixture.rpc,
            fixture.connection,
            TurnSubmit.method,
            TurnSubmit.Params(
              TurnSubmit.Target.Existing(session.id),
              narrator,
              AgentTask("Read this. And this."),
              human
            )
          )
          second <- call(
            fixture.rpc,
            fixture.connection,
            TurnSubmit.method,
            TurnSubmit.Params(
              TurnSubmit.Target.Existing(session.id),
              narrator,
              AgentTask("Only the newest text."),
              human
            )
          )
          saved <- fixture.live.loadSession(session.id)
          audioMessages = saved.messages.filter(_.payload.isInstanceOf[MessagePayload.AudioAttachment])
          clips <- ZIO.foreach(audioMessages)(message => fixture.live.readBlob(message.payload.blobIds.head))
          reopened <- root.fold(ZIO.succeed(fixture.live))(path =>
            OrchestratorLive.filesystem(path, fixture.runtime.catalog)
          )
          reloaded <- reopened.loadSession(session.id)
          reloadedClips <- ZIO.foreach(audioMessages)(message => reopened.readBlob(message.payload.blobIds.head))
          sent <- calls.get
        } yield {
          assert(decode[JsonRpc.Success[TurnOutcome]](first).result.isInstanceOf[TurnOutcome.Succeeded], first)
          assert(decode[JsonRpc.Success[TurnOutcome]](second).result.isInstanceOf[TurnOutcome.Succeeded], second)
          assertEquals(
            sent.map(s => ujson.read(s)("input").str),
            Vector("Read this. And this.", "Only the newest text.")
          )
          assertEquals(saved.messages.size, 5)
          assertEquals(saved.messages.head.payload, Message.User("Old text must not be read"))
          assertEquals(audioMessages.map(_.agentId), Chunk(narrator, narrator))
          assertEquals(audioMessages.map(_.parentId), Chunk(Some(saved.messages(1).id), Some(saved.messages(3).id)))
          assertEquals(clips.map(_.bytes), Chunk(wav, wav))
          assertEquals(reloaded, saved)
          assertEquals(reloadedClips, clips)
        }
      })
    }

  test("TtsAgent turn failure retains accepted prompt but never publishes audio or an incomplete WAV") {
    val narrator = AgentId("narrator")
    val settings = speechConfig.copy(
      agents = Map(narrator -> AgentConfig("TtsAgent", Seq(speechProvider), Json.Obj("voice" -> Json.Str("af_heart")))),
      tts = Nil
    )
    run(ZIO.scoped {
      for {
        fixture <- make(
          _ => ZIO.succeed(Response(body = Body.fromChunk(wav.dropRight(1))).addHeader("Content-Type", "audio/wav")),
          configuration = settings
        )
        session <- seed(fixture.backend, human, None)
        outcome <- fixture.backend.submit(human, TurnSubmit.Target.Existing(session.id), narrator, "hello")
        saved <- fixture.live.loadSession(session.id)
        blobs <- fixture.live.listBlobIds
      } yield {
        assert(outcome.isInstanceOf[TurnOutcome.Failed])
        assertEquals(saved.messages.map(_.payload), Chunk(Message.User("hello")))
        assertEquals(blobs, Chunk.empty)
      }
    })
  }

  test("TtsAgent provider failure retains only accepted input, never a response or incomplete WAV") {
    val narrator = AgentId("narrator")
    val settings = speechConfig.copy(
      agents = Map(narrator -> AgentConfig("TtsAgent", Seq(speechProvider), Json.Obj("voice" -> Json.Str("af_heart")))),
      tts = Nil
    )
    run(ZIO.scoped {
      for {
        fixture <- make(
          _ =>
            ZIO.succeed(
              Response(body = Body.fromChunk(wav.dropRight(1)))
                .addHeader("Content-Type", "audio/wav")
            ),
          configuration = settings
        )
        raw <- invoke(fixture, input, narrator)
        messages <- fixture.live.listMessages
        blobs <- fixture.live.listBlobIds
      } yield {
        assertEquals(decode[JsonRpc.Failure](raw).error.code, ErrorCode.Rejected)
        assertEquals(messages.map(_.id), Chunk(input.id))
        assertEquals(blobs, Chunk.empty)
      }
    })
  }

  for (model, voice, rate, port) <- List(
      ("piper", "en_US-lessac-medium", 22050, 6016),
      ("kokoro", "af_heart", 24000, 6017)
    )
  do
    test(s"live stateless speech RPC: $model returns a complete WAV") {
      assume(sys.env.contains("YALLMO_TEST_TTS_HOST"), "Set YALLMO_TEST_TTS_HOST for live speech tests")
      val settings = speechConfig.copy(
        providers = config.providers.updated(
          speechProvider,
          ProviderConfig.LocalTts(s"http://${sys.env("YALLMO_TEST_TTS_HOST")}:$port/v1", model)
        ),
        tts = List(Config.Tts(speechProvider, voice))
      )
      run(ZIO.scoped {
        for {
          environment <- Client.default.build
          fixture <- make(
            _ => ZIO.dieMessage("Unexpected provider request"),
            configuration = settings,
            httpClient = Some(environment.get[Client])
          )
          info <- initialize(fixture.rpc, fixture.connection, Some(human))
          selection = decode[JsonRpc.Success[Initialize.Result]](info).result.speech.head
          raw <- call(
            fixture.rpc,
            fixture.connection,
            SpeechSynthesize.method,
            SpeechSynthesize.Params(selection.voiceId, "Hello from Yallmo.")
          )
        } yield {
          val audio =
            java.util.Base64.getDecoder.decode(decode[JsonRpc.Success[SpeechSynthesize.Result]](raw).result.wavBase64)
          assertEquals(java.nio.ByteBuffer.wrap(audio).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(24), rate)
        }
      })
    }

  for persisted <- List(false, true) do
    test(s"${
        if persisted then "filesystem" else "memory"
      }: ordinary Message request/result, exact author/hash, no session creation or inherited history") {
      run(ZIO.scoped {
        for {
          root <- if persisted then temporaryRoot.map(Some(_)) else ZIO.none
          seen <- Ref.make(Vector.empty[String])
          fixture <- make(request => request.body.asString.flatMap(body => seen.update(_ :+ body)).as(answer), root)
          existing <- seed(fixture.backend, human, Some(SessionId.unsafe("unrelated")))
          _ <- fixture.backend.submit(human, TurnSubmit.Target.Existing(existing.id), assistant, "earlier")
          before <- fixture.live.loadSession(existing.id)
          reply <- invoke(fixture)
          output = decode[JsonRpc.Success[Message]](reply).result
          after <- fixture.live.loadSession(existing.id)
          stored <- fixture.live.listMessages
          requests <- seen.get
          sessions <- fixture.live.listSessions
          reopened <- root.fold(fixture.live.listMessages)(path =>
            OrchestratorLive.filesystem(path, fixture.runtime.catalog).flatMap(_.listMessages)
          )
          info <- initialize(fixture.rpc, fixture.connection, Some(human))
        } yield {
          assertEquals(output.agentId, assistant)
          assertEquals(output.parentId, Some(input.id))
          assertEquals(output.payload, Message.Assistant("answer"))
          assertEquals(output.id, MessageId.from(output.data))
          assert(stored.contains(input))
          assert(stored.contains(output))
          assertEquals(before, after)
          assertEquals(sessions.map(_.id), Chunk(existing.id))
          assertEquals(reopened, stored)
          val sent =
            ujson.read(requests.last)("messages").arr.map(value => value("role").str -> value("content").str).toVector
          assertEquals(sent, Vector("user" -> "hello", "system" -> "Configured instructions"))
          assert(!reply.contains("sessionId"))
          assert(decode[JsonRpc.Success[Initialize.Result]](info).result.methods.contains(AgentsInvoke.method))
        }
      })
    }

  test(
    "only configured initialized operators may invoke; claimed message authors cannot override connection identity"
  ) {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        fixture <- make(_ => calls.update(_ + 1).as(answer))
        uninitialized <- fixture.rpc.openConnection
        unauthorized <- call(
          fixture.rpc,
          uninitialized,
          AgentsInvoke.method,
          AgentsInvoke.Params(assistant, input, human)
        )
        viewer <- fixture.rpc.openConnection
        info <- initialize(fixture.rpc, viewer, None)
        forbidden <- call(fixture.rpc, viewer, AgentsInvoke.method, AgentsInvoke.Params(assistant, input, human))
        spoof = Message(input.data.copy(agentId = assistant))
        spoofed <- invoke(fixture, spoof)
        _ <- fixture.rpc.disconnect(uninitialized) *> fixture.rpc.disconnect(viewer)
        count <- calls.get
        stored <- fixture.live.listMessages
      } yield {
        assertEquals(decode[JsonRpc.Failure](unauthorized).error.code, ErrorCode.Unauthorized)
        assertEquals(decode[JsonRpc.Failure](forbidden).error.code, ErrorCode.Forbidden)
        assertEquals(decode[JsonRpc.Failure](spoofed).error.code, ErrorCode.Forbidden)
        assert(!decode[JsonRpc.Success[Initialize.Result]](info).result.methods.contains(AgentsInvoke.method))
        assertEquals(count, 0)
        assertEquals(stored, Chunk.empty)
      }
    })
  }

  test(
    "invalid hashes, missing parents and unknown agents cannot save input or call a provider"
  ) {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        fixture <- make(_ => calls.update(_ + 1).as(answer))
        malformed <- invoke(fixture, input.copy(id = MessageId.sha256("wrong")))
        rejected <- ZIO.foreach(
          Chunk(
            Message(input.data.copy(parentId = Some(input.id)))
          )
        )(invoke(fixture, _))
        unknown <- invoke(fixture, recipient = AgentId("unknown"))
        stored <- fixture.live.listMessages
        count <- calls.get
      } yield {
        assertEquals(decode[JsonRpc.Failure](malformed).error, JsonRpc.Error.InvalidParams)
        rejected.foreach(value => assertEquals(decode[JsonRpc.Failure](value).error.code, ErrorCode.Rejected))
        assertEquals(decode[JsonRpc.Failure](unknown).error.code, ErrorCode.Rejected)
        assertEquals(stored, Chunk.empty)
        assertEquals(count, 0)
      }
    })
  }

  test("agent loading logs the configuration reason before returning a sanitized RPC error") {
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    val invalid = config.copy(agents =
      Map(
        assistant -> definition.copy(
          config = Json.Obj("systemPrompt" -> Json.Str("PRIVATE_PROMPT"))
        )
      )
    )
    run(ZIO.scoped {
      for {
        fixture <- make(_ => ZIO.dieMessage("Invalid settings must not invoke the provider"), configuration = invalid)
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        _ <- ZIO.succeed(assert(logs.isEmpty))
        reply <- invoke(fixture)
        stored <- fixture.live.listMessages
      } yield {
        assertEquals(
          decode[JsonRpc.Failure](reply).error,
          JsonRpc.Error(ErrorCode.Rejected, "Invalid author or assistant configuration")
        )
        assertEquals(logs.size(), 1)
        val line = logs.get(0)
        assert(line.contains("level=ERROR"))
        assert(line.contains("Unable to load agent 'assistant'"))
        assert(line.contains("Agent config.model is required"))
        assert(!line.contains("PRIVATE_PROMPT"))
        assert(!reply.contains("config.model"))
        assertEquals(stored, Chunk.empty)
      }
    })
  }

  test("independent invocations advertise configured capabilities but cannot start a tool loop") {
    run(ZIO.scoped {
      for {
        requests <- Ref.make(Vector.empty[String])
        executions <- Ref.make(0)
        tool = new AgentFunction[Any] {
          val definition = FunctionToolDefinition(FunctionKey.unsafe("echo"), "Echo")
          def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
            executions.update(_ + 1).as(ExternalFunctionResult("tool output"))
        }
        enabled = config.copy(agents =
          Map(
            assistant -> definition.copy(capabilities =
              AgentCapabilities(functions = Some(Set(FunctionKey.unsafe("echo"))))
            )
          )
        )
        fixture <- make(
          request =>
            request.body.asString.flatMap(body => requests.updateAndGet(_ :+ body)).map { seen =>
              if seen.size == 1 then
                Response.text(
                  """{"choices":[{"message":{"content":null,"tool_calls":[{"id":"call-1","function":{"name":"echo","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                )
              else answer
            },
          configuration = enabled,
          tools = Chunk(tool),
          toolDefinitions = ApplicationTools.ToolDefinitions :+ fmgp.yallmo.tool
            .ToolDefinition(fmgp.yallmo.tool.ToolKey.unsafe("echo"), Set(tool.definition))
        )
        reply <- invoke(fixture)
        sent <- requests.get
        count <- executions.get
        stored <- fixture.live.listMessages
      } yield {
        assertEquals(decode[JsonRpc.Failure](reply).error.code, ErrorCode.Rejected)
        assert(decode[JsonRpc.Failure](reply).error.message.contains("turn.submit"))
        assertEquals(count, 0)
        assertEquals(sent.size, 1)
        assertEquals(ujson.read(sent.head)("tools")(0)("function")("name").str, "echo")
        assertEquals(stored, Chunk(input))
      }
    })
  }

  test("BloodCode: native runs only on the configured target and a failed probe prevents startup") {
    import fmgp.yallmo.tool.bloodcode.BloodExecutionTarget
    val code = """namespace hello
      |pub fn main() needs { std.sys.Stdio } fails { std.sys.IoError } {
      |    std.sys.Stdio.write_out("native ok\n")?
      |}
      |""".stripMargin
    val args = ujson.write(ujson.Obj("code" -> code))
    val request =
      FunctionCall(FunctionCallId.unsafe("native"), FunctionKey.bloodcode, args, workspace = WorkspaceContext.Here)
    val agent = definition.copy(
      bloodcodeExecution = Some(BloodExecutionTarget.Native),
      capabilities = AgentCapabilities(functions = Some(Set(FunctionKey.bloodcode)))
    )
    def settings(path: String) =
      config.copy(bloodcode = Some(Config.BloodCodeSettings(path)), agents = Map(assistant -> agent))
    runWithTimeout(2.minutes)(ZIO.scoped {
      for {
        dir <- temporaryRoot
        invalid <- make(
          _ => ZIO.dieMessage("Unexpected provider request"),
          configuration = settings("/bin/false")
        ).either
        executable <- ZIO.attemptBlocking {
          sys.env.getOrElse(
            "YALLMO_TEST_BLOOD_LAUNCHER", {
              val file = Files.writeString(
                dir.resolve("fake-native"),
                """#!/bin/sh
              |set -eu
              |case "$1" in
              |  probe) test "$2" = native ;;
              |  native) grep -q '^namespace hello' && echo 'native ok' ;;
              |  *) exit 2 ;;
              |esac
              |""".stripMargin
              )
              assert(file.toFile.setExecutable(true))
              file.toString
            }
          )
        }
        fixture <- make(_ => ZIO.dieMessage("Unexpected provider request"), configuration = settings(executable))
        reply <- invoke(fixture, Message(input.data.copy(payload = Message.ToolCall(request))))
        response = decode[JsonRpc.Success[Message]](reply).result
      } yield {
        assert(invalid.left.exists(_.getMessage.contains("isolation probe failed")))
        assertEquals(response.payload.contentStr.linesIterator.take(2).toList, List("Native exit 0", "native ok"))
        assertEquals(MessageSnapshot.from(response).artifact, None)
        assert(response.payload.blobIds.isEmpty)
      }
    })
  }

  test("BloodCode: direct and session builds are immutable, viewer-readable and never supplied to a provider") {
    import fmgp.yallmo.tool.bloodcode.BloodExecutionTarget
    val code = scala.util.Using.resource(scala.io.Source.fromResource("BloodCodeSwitch.blood"))(_.mkString)
    val args = ujson.write(ujson.Obj("code" -> code))
    val request =
      FunctionCall(FunctionCallId.unsafe("direct-ui"), FunctionKey.bloodcode, args, workspace = WorkspaceContext.Here)
    val toolCall = Message(input.data.copy(payload = Message.ToolCall(request)))
    val reply =
      s"""{"choices":[{"message":{"content":null,"tool_calls":[{"id":"session-ui","type":"function","function":{"name":"bloodcode","arguments":${args.toJson}}}]},"finish_reason":"tool_calls"}]}"""
    runWithTimeout(if sys.env.contains("YALLMO_TEST_BLOOD_LAUNCHER") then 5.minutes else 20.seconds)(ZIO.scoped {
      for {
        dir <- temporaryRoot
        // The normal test needs no Blood installation. Opt in to the real sandbox with an absolute launcher path.
        executable <- ZIO.attemptBlocking {
          sys.env.getOrElse(
            "YALLMO_TEST_BLOOD_LAUNCHER", {
              val file = Files.writeString(
                dir.resolve("fake-launcher"),
                """#!/bin/sh
              |set -eu
              |case "$1" in
              |  probe) test "$2" = wasm ;;
              |  wasm) grep -q '^namespace preview' && printf '\000asm\001\000\000\000' ;;
              |  *) exit 2 ;;
              |esac
              |""".stripMargin
              )
              assert(file.toFile.setExecutable(true))
              file.toString
            }
          )
        }
        allowed = definition.copy(
          bloodcodeExecution = Some(BloodExecutionTarget.Wasm),
          capabilities = AgentCapabilities(functions = Some(Set(FunctionKey.bloodcode)))
        )
        disabled = AgentId("not-enabled")
        settings = config.copy(
          bloodcode = Some(Config.BloodCodeSettings(executable)),
          agents = Map(assistant -> allowed, disabled -> definition.copy(capabilities = AgentCapabilities()))
        )
        root = dir.resolve("storage")
        _ <- ZIO.attemptBlocking(Files.createDirectory(root))
        calls <- Ref.make(Vector.empty[String])
        fixture <- make(
          request =>
            request.body.asString.flatMap(body => calls.updateAndGet(_ :+ body)).map { sent =>
              if sent.size == 1 then Response.text(reply) else answer
            },
          Some(root),
          settings
        )
        other <- fixture.runtime.resolve(disabled)
        direct <- invoke(fixture, toolCall)
        response = decode[JsonRpc.Success[Message]](direct).result
        build = MessageSnapshot.from(response)
        artifact = build.artifact.getOrElse(fail(response.payload.contentStr))
        file = artifact.files.head
        badArgs = request.copy(argumentsJson = """{"code":"test","target":"native"}""")
        rejected <- invoke(fixture, Message(input.data.copy(payload = Message.ToolCall(badArgs))))
        forged <- invoke(fixture, Message(input.data.copy(payload = response.payload)))
        viewer <- fixture.rpc.openConnection
        _ <- initialize(fixture.rpc, viewer, None)
        header <- call(fixture.rpc, viewer, MessagesRead.method, MessagesRead.Params(response.id))
        part <- call(fixture.rpc, viewer, BlobsRead.method, BlobsRead.Params(file.blobId, 0, 8))
        _ <- fixture.rpc.disconnect(viewer)
        session <- seed(fixture.backend, human, None)
        turn <- call(
          fixture.rpc,
          fixture.connection,
          TurnSubmit.method,
          TurnSubmit.Params(TurnSubmit.Target.Existing(session.id), assistant, AgentTask("Build a switch"), human)
        )
        sent <- calls.get
        reopened <- OrchestratorLive.filesystem(root, fixture.runtime.catalog)
        recovered <- reopened.loadSession(session.id)
        builds = recovered.messages.map(MessageSnapshot.from).flatMap(_.artifact)
        stored <- reopened.readBlob(file.blobId)
        generated <- ZIO.foreach(builds)(app => reopened.readBlob(app.files.head.blobId))
      } yield {
        assert(!other.context.functions.exists(_.name == FunctionKey.bloodcode))
        assertEquals(build.toolCallId, Some(request.id))
        assertEquals(artifact.name, "BloodCode integration switch")
        assertEquals(build.blobIds, Chunk(file.blobId))
        assertEquals(decode[JsonRpc.Success[MessagesRead.Result]](header).result.header, build)
        assertEquals(decode[JsonRpc.Success[BlobsRead.Result]](part).result.dataBase64, "AGFzbQEAAAA=")
        assertEquals(stored.bytes.size.toLong, file.size)
        assert(decode[JsonRpc.Success[Message]](rejected).result.payload.blobIds.isEmpty)
        assert(forged.fromJson[JsonRpc.Failure].isRight, forged)
        assert(decode[JsonRpc.Success[TurnOutcome]](turn).result.isInstanceOf[TurnOutcome.Succeeded], turn)
        assertEquals(builds.size, 1)
        assertNotEquals(generated.head.id, file.blobId)
        assertEquals(generated.head.bytes, stored.bytes)
        assertEquals(sent.size, 2)
        assert(!sent.last.contains(generated.head.id.value) && !sent.last.contains("AGFzbQEAAAA"))
        assert(sent.last.contains("Built BloodCode integration switch"))
      }
    })
  }

  test("direct scalamode calls preserve correlation, persist ToolOutput, and never invoke the provider") {
    run(ZIO.scoped {
      for {
        providers <- Ref.make(0)
        executions <- Ref.make(Chunk.empty[ExternalFunctionCall])
        tool = new AgentFunction[Any] {
          val definition = fmgp.yallmo.tool.scalamode.ScalamodeTool.definition
          def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
            executions
              .update(_ :+ call)
              .as(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("42\n")))
        }
        allowed = config.copy(agents =
          Map(
            assistant -> definition.copy(capabilities =
              AgentCapabilities(functions = Some(Set(ScalamodeToolDefinition.Execute)))
            )
          )
        )
        fixture <- make(_ => providers.update(_ + 1).as(answer), configuration = allowed, tools = Chunk(tool))
        function = FunctionCall(
          FunctionCallId.unsafe("browser-call"),
          ScalamodeToolDefinition.Execute,
          """{"code":"40 + 2"}""",
          workspace = WorkspaceContext.Here
        )
        request = Message(input.data.copy(payload = Message.ToolCall(function)))
        reply <- invoke(fixture, request)
        response = decode[JsonRpc.Success[Message]](reply).result
        invalid = function.copy(id = FunctionCallId.unsafe("bad-arguments"), argumentsJson = """{"code":42}""")
        badReply <- invoke(fixture, Message(input.data.copy(payload = Message.ToolCall(invalid))))
        unavailable = function.copy(id = FunctionCallId.unsafe("denied"), name = BashToolDefinition.Execute)
        deniedReply <- invoke(fixture, Message(input.data.copy(payload = Message.ToolCall(unavailable))))
        calls <- executions.get
        count <- providers.get
        stored <- fixture.live.listMessages
        sessions <- fixture.live.listSessions
      } yield {
        assertEquals(response.agentId, assistant)
        assertEquals(response.parentId, Some(request.id))
        assertEquals(
          response.payload,
          Message.ToolOutput(
            ScalaModeOutput(function.id, ScalaModeResult.Executed("42\n"))
          )
        )
        assertEquals(calls, Chunk(ExternalFunctionCall(function.name, function.argumentsJson, Some(function.id))))
        assertEquals(count, 0)
        assert(stored.contains(request) && stored.contains(response))
        assertEquals(sessions, Chunk.empty)
        List(badReply, deniedReply).foreach { reply =>
          assert(decode[JsonRpc.Success[Message]](reply).result.payload.isInstanceOf[MessagePayload.ToolOutput])
          assert(reply.contains("error"))
        }
      }
    })
  }

  for (toolDefinition, arguments) <- List(
      fmgp.yallmo.tool.scalamode.ScalamodeTool.definition -> """{"code":"42"}""",
      fmgp.yallmo.tool.sdlc.SdlcTools.SetDefinition -> """{"tasksJson":[]}""",
      fmgp.yallmo.tool.sdlc.SdlcTools.ReadTaskDefinition -> """{"taskIds":[]}""",
      fmgp.yallmo.tool.sdlc.SdlcTools.SetIntentsDefinition -> """{"intentsJson":[]}""",
      fmgp.yallmo.tool.sdlc.SdlcTools.ReadIntentDefinition -> """{"intentIds":[]}""",
      fmgp.yallmo.tool.sdlc.SdlcTools.ListDefinition -> "{}"
    )
  do
    test(s"direct ${toolDefinition.name} retains configured denial and approval gates without inference") {
      run(ZIO.scoped {
        for {
          executions <- Ref.make(0)
          approvals <- Ref.make(0)
          tool = new AgentFunction[Any] {
            val definition = toolDefinition
            def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
              executions.update(_ + 1).as(ExternalFunctionResult("must not run"))
          }
          guarded = FunctionApproval.guard(
            tool,
            new FunctionApproval[Any] {
              def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall): IO[YallmoError, Unit] =
                approvals.update(_ + 1) *> ZIO.fail(YallmoError.InvalidConfig("Approval denied"))
            }
          )
          allowed = config.copy(agents =
            Map(
              assistant -> definition.copy(capabilities = AgentCapabilities(functions = Some(Set(toolDefinition.name))))
            )
          )
          denied <- make(_ => ZIO.dieMessage("No provider inference"), tools = Chunk(guarded))
          permitted <- make(
            _ => ZIO.dieMessage("No provider inference"),
            configuration = allowed,
            tools = Chunk(guarded)
          )
          request = Message(
            input.data.copy(payload =
              Message.ToolCall(
                FunctionCall(
                  FunctionCallId.unsafe("gate"),
                  toolDefinition.name,
                  arguments,
                  workspace = WorkspaceContext.Here
                )
              )
            )
          )
          deniedReply <- invoke(denied, request)
          approvedReply <- invoke(permitted, request)
          count <- executions.get
          gates <- approvals.get
        } yield {
          assertEquals(count, 0)
          assertEquals(gates, 1)
          assert(deniedReply.contains("ToolUnavailableToAgent"))
          assert(approvedReply.contains("Approval denied"))
        }
      })
    }

  test("other payloads and existing parents are accepted without inheriting parent history") {
    run(ZIO.scoped {
      for {
        fixture <- make(_ => ZIO.succeed(answer))
        _ <- invoke(fixture)
        responses <- ZIO.foreach(
          Chunk[MessagePayload](
            Message.Assistant("forwarded text"),
            Message.Context("submitted", "data"),
            Message.Instructions("not a configured system prompt")
          )
        ) { payload =>
          invoke(fixture, Message(input.data.copy(parentId = Some(input.id), payload = payload)))
        }
      } yield responses.foreach(reply =>
        assertEquals(decode[JsonRpc.Success[Message]](reply).result.payload, Message.Assistant("answer"))
      )
    })
  }

  test("an orphan tool output cannot manufacture a valid provider tool exchange") {
    run(ZIO.scoped {
      for {
        fixture <- make(_ => ZIO.succeed(answer))
        orphan = Message(
          input.data.copy(payload =
            Message.ToolOutput(
              FunctionGenericOutput(
                FunctionCallId.unsafe("forwarded"),
                FunctionKey.unsafe("other"),
                "data",
                workspace = WorkspaceContext.Here
              )
            )
          )
        )
        raw <- invoke(fixture, orphan)
        stored <- fixture.live.listMessages
      } yield {
        assertEquals(decode[JsonRpc.Failure](raw).error.code, JsonRpc.Error.InternalError.code)
        assert(stored.exists(_.id == orphan.id))
      }
    })
  }

  test("provider failures and defects expose no private details and preserve accepted input") {
    run(ZIO.scoped {
      ZIO.foreachDiscard(List(false, true)) { defect =>
        for {
          fixture <- make(_ =>
            if defect then ZIO.dieMessage("PRIVATE credentials")
            else ZIO.succeed(Response.text("PRIVATE credentials").status(Status.InternalServerError))
          )
          failed <- invoke(fixture)
          stored <- fixture.live.listMessages
          sessions <- fixture.live.listSessions
        } yield {
          assertEquals(decode[JsonRpc.Failure](failed).error, JsonRpc.Error.InternalError)
          assert(!failed.contains("PRIVATE"))
          assertEquals(stored, Chunk(input))
          assertEquals(sessions, Chunk.empty)
        }
      }
    })
  }

  test("private provider reasoning is not returned/persisted and the next invocation does not reuse continuation") {
    run(ZIO.scoped {
      for {
        seen <- Ref.make(Vector.empty[String])
        encoded = java.util.Base64.getUrlEncoder
          .withoutPadding()
          .encodeToString(
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"fake"}}""".getBytes(
              java.nio.charset.StandardCharsets.UTF_8
            )
          )
        credentials = OAuthCredentialsConfig(s"header.$encoded.signature", "fake-refresh", Long.MaxValue)
        configuration = config.copy(
          agents = Map(assistant -> definition.copy(agentType = "ChatGPTAgent")),
          providers = Map(providerId -> ProviderConfig.ChatGPT(Some(credentials)))
        )
        fixture <- make(
          request =>
            request.body.asString
              .flatMap(body => seen.update(_ :+ body))
              .as(
                Response.text(
                  """data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","encrypted_content":"PRIVATE-CONTINUATION","summary":[{"type":"summary_text","text":"summary"}]},{"type":"message","content":[{"type":"output_text","text":"answer"}]}]}}

"""
                )
              ),
          configuration = configuration
        )
        first <- invoke(fixture)
        second <- invoke(fixture, Message(input.data.copy(payload = Message.User("another"))))
        requests <- seen.get
        stored <- fixture.live.listMessages
      } yield {
        List(first, second).foreach { reply =>
          assertEquals(decode[JsonRpc.Success[Message]](reply).result.payload, Message.Assistant("answer"))
          assert(!reply.contains("PRIVATE-CONTINUATION"))
        }
        assert(requests.forall(body => !body.contains("PRIVATE-CONTINUATION")))
        assertEquals(stored.size, 4)
        assert(!stored.exists(_.payload.isInstanceOf[MessagePayload.Reasoning]))
      }
    })
  }

  test("unknown blob and upload abort fail without starting provider work") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        fixture <- make(_ => calls.update(_ + 1).as(answer))
        missing = Message(input.data.copy(payload = MessagePayload.AudioAttachment(BlobId.fresh(), AudioFormat.Wav)))
        unknown <- invoke(fixture, missing)
        id = BlobId.fresh()
        audio = Message(input.data.copy(payload = MessagePayload.AudioAttachment(id, AudioFormat.Wav)))
        handle <- fixture.live.beginBlobUpload(id, 1)
        running <- invoke(fixture, audio).fork
        _ <- fixture.live.listMessages.repeatUntil(_.exists(_.id == audio.id))
        _ <- suspended(running)
        _ <- handle.abort
        aborted <- running.join
        count <- calls.get
      } yield {
        assertEquals(decode[JsonRpc.Failure](unknown).error.code, ErrorCode.NotFound)
        assert(Set(ErrorCode.Rejected, ErrorCode.NotFound).contains(decode[JsonRpc.Failure](aborted).error.code))
        assertEquals(count, 0)
      }
    })
  }

  test("an admitted invocation belongs to the application, not the caller's interruptible wait") {
    run(ZIO.scoped {
      for {
        started <- Promise.make[Nothing, Unit]
        release <- Promise.make[Nothing, Unit]
        fixture <- make(_ => started.succeed(()) *> release.await.as(answer))
        pending <- invoke(fixture).fork
        _ <- started.await
        _ <- pending.interrupt
        _ <- fixture.rpc.disconnect(fixture.connection)
        _ <- release.succeed(())
        saved <- fixture.live.listMessages.repeatUntil(_.exists(_.parentId.contains(input.id)))
        sessions <- fixture.live.listSessions
      } yield {
        assertEquals(saved.size, 2)
        assertEquals(sessions, Chunk.empty)
      }
    })
  }

  test("audio input is rejected before persistence for a configured agent without audio capability") {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        configuration = config.copy(
          agents = Map(assistant -> definition.copy(agentType = "ChatGPTAgent")),
          providers =
            Map(providerId -> ProviderConfig.ChatGPT(Some(OAuthCredentialsConfig("unused", "unused", Long.MaxValue))))
        )
        fixture <- make(_ => calls.update(_ + 1).as(answer), configuration = configuration)
        audio = Message(input.data.copy(payload = MessagePayload.AudioAttachment(BlobId.fresh(), AudioFormat.Wav)))
        reply <- invoke(fixture, audio)
        stored <- fixture.live.listMessages
        count <- calls.get
      } yield {
        assertEquals(decode[JsonRpc.Failure](reply).error.code, ErrorCode.Rejected)
        assertEquals(stored, Chunk.empty)
        assertEquals(count, 0)
      }
    })
  }

  test(
    "same WebSocket accepts an invocation before upload completion, then correlates upload/read/invocation replies"
  ) {
    run(ZIO.scoped {
      for {
        calls <- Ref.make(0)
        sent <- Promise.make[Nothing, String]
        fixture <- make(request =>
          request.body.asString.flatMap(body => sent.succeed(body)) *> calls.update(_ + 1).as(answer)
        )
        port <- fmgp.yallmo.server.TestWebSession.start(fixture.backend)
        connected <- Promise.make[Nothing, WebSocketChannel]
        replies <- Queue.unbounded[String]
        socket = Handler.webSocket { channel =>
          channel.receiveAll {
            case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) =>
              connected.succeed(channel).unit
            case ChannelEvent.Read(WebSocketFrame.Text(value)) => replies.offer(value).unit
            case _                                             => ZIO.unit
          }
        }
        environment <- Client.default.build
        cookie <- TestWebSession.cookie(port, "human")
        _ <- socket
          .connect(
            s"ws://127.0.0.1:$port/rpc",
            Headers(Header.Custom("Cookie", cookie), Header.Custom("Origin", s"http://127.0.0.1:$port"))
          )
          .provideSomeEnvironment[Scope](_.add(environment.get[Client]))
        channel <- connected.await
        send = (id: String, method: String, params: Json) =>
          channel.send(
            ChannelEvent.Read(
              WebSocketFrame.Text(
                JsonRpc.Request(Json.Str(id), method, params).toJson
              )
            )
          )
        _ <- send(
          "init",
          Initialize.method,
          Initialize.Params("test", Some(UserId(AgentId.value(human).stripPrefix("user-")))).toJsonAST.toOption.get
        )
        _ <- replies.take
        blob = BlobId.fresh()
        _ <- send(
          "begin",
          BlobsUpload.method,
          (BlobsUpload.Params.Begin(blob, 3): BlobsUpload.Params).toJsonAST.toOption.get
        )
        begun <- replies.take
        _ = assertEquals(decode[JsonRpc.Success[BlobsUpload.Result]](begun).result, BlobsUpload.Result.Begun(blob))
        audio = Message(input.data.copy(payload = MessagePayload.AudioAttachment(blob, AudioFormat.Wav)))
        _ <- send("invoke", AgentsInvoke.method, AgentsInvoke.Params(assistant, audio, human).toJsonAST.toOption.get)
        _ <- fixture.live.listMessages.repeatUntil(_.exists(_.id == audio.id))
        before <- calls.get
        _ <- send("read", MessagesList.method, Empty().toJsonAST.toOption.get)
        read <- replies.take
        _ <- send(
          "append",
          BlobsUpload.method,
          (BlobsUpload.Params.Append(blob, 0, "AQID"): BlobsUpload.Params).toJsonAST.toOption.get
        )
        appended <- replies.take
        _ <- send(
          "complete",
          BlobsUpload.method,
          (BlobsUpload.Params.Complete(blob): BlobsUpload.Params).toJsonAST.toOption.get
        )
        finished <- replies.take.zip(replies.take)
        body <- sent.await
        count <- calls.get
        sessions <- fixture.live.listSessions
        _ <- channel.shutdown
      } yield {
        assertEquals(before, 0)
        assertEquals(count, 1)
        assertEquals(decode[JsonRpc.Success[Json]](read).id, Json.Str("read"))
        assertEquals(decode[JsonRpc.Success[BlobsUpload.Result]](appended).id, Json.Str("append"))
        val results = List(finished._1, finished._2).map(value => decode[JsonRpc.Success[Json]](value))
        assertEquals(results.map(_.id).toSet, Set[Json](Json.Str("complete"), Json.Str("invoke")))
        val result = results.find(_.id == Json.Str("invoke")).get.result.as[Message].fold(fail(_), identity)
        assertEquals(result.parentId, Some(audio.id))
        assertEquals(result.payload, Message.Assistant("answer"))
        val content = ujson.read(body)("messages")(0)("content")(0)
        assertEquals(content("input_audio")("data").str, "AQID")
        assertEquals(sessions, Chunk.empty)
      }
    })
  }

  private def scalaRequest(code: String = "42", arguments: Option[String] = None): Message =
    Message(
      input.data.copy(payload =
        Message.ToolCall(
          FunctionCall(
            FunctionCallId.unsafe("manual-scala"),
            FunctionKey.scalamode,
            arguments.getOrElse(ujson.write(ujson.Obj("code" -> code))),
            workspace = WorkspaceContext.Here
          )
        )
      )
    )

  private def pure(fixture: Fixture, message: Message): UIO[String] =
    call(
      fixture.rpc,
      fixture.connection,
      AgentsInvoke.method,
      AgentsInvoke.Params(assistant, message, human, Some(ScalaExecutionEnvironment.JsNode))
    )

  private def scalaConfiguration(serviceBound: Boolean, permitted: Boolean = true): Config = {
    val enabled =
      definition.copy(capabilities = AgentCapabilities(functions = Some(if permitted then Set(FunctionKey.scalamode)
      else Set.empty)))
    if !serviceBound then config.copy(agents = Map(assistant -> enabled))
    else {
      val encoded = java.util.Base64.getUrlEncoder
        .withoutPadding()
        .encodeToString(
          """{"https://api.openai.com/auth":{"chatgpt_account_id":"fake"}}""".getBytes(
            java.nio.charset.StandardCharsets.UTF_8
          )
        )
      config.copy(
        agents = Map(assistant -> enabled.copy(agentType = "ChatGPTAgent")),
        providers = Map(
          providerId -> ProviderConfig.ChatGPT(
            Some(OAuthCredentialsConfig(s"header.$encoded.signature", "fake-refresh", Long.MaxValue))
          )
        )
      )
    }
  }

  for serviceBound <- List(false, true) do
    test(
      s"configured unrestricted environment, checked JVM override and actual result metadata remain coherent (services=$serviceBound)"
    ) {
      run(ZIO.scoped {
        var approvals = Vector.empty[FunctionToolDefinition]
        var executed = Vector.empty[ScalaExecutionEnvironment]
        def engine(selected: ScalaExecutionEnvironment): ScalaExecutor =
          new ScalaExecutor with ScalaCodeExecutorServices {
            override val executionEnvironment = selected
            override def forEnvironment(value: ScalaExecutionEnvironment) =
              if value == ScalaExecutionEnvironment.JsNode then None else Some(engine(value))
            def isAvailable = ZIO.succeed(true)
            def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) = ZIO.succeed {
              assert(!serviceBound, "Service binding was stripped")
              executed :+= selected
              ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed(code))
            }
            def executeWithServices[R <: ScalamodeService](
                code: String,
                services: R,
                timeout: Duration,
                maxOutputBytes: Int,
                dependencies: Seq[String]
            ) = ZIO.succeed {
              assertEquals(services.inspections.map(_.parameter), List("hello"))
              executed :+= selected
              ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed(code))
            }
          }
        val executor = engine(ScalaExecutionEnvironment.Jvm)
        val bound = AgentFunction.provideEnvironment(new ScalamodeTool(), ZEnvironment[ScalaExecutor](executor))
        val guarded = FunctionApproval.guard(
          bound,
          new FunctionApproval[Any] {
            def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) = ZIO.succeed {
              approvals :+= definition
            }
          }
        )
        val base = scalaConfiguration(serviceBound)
        val configuration = base.copy(agents =
          base.agents
            .updated(
              assistant,
              base.agents(assistant).copy(scalamodeExecution = ScalaExecutionEnvironment.JvmUnrestricted)
            )
        )
        for {
          fixture <- make(
            _ => ZIO.dieMessage("No inference"),
            configuration = configuration,
            tools = Chunk(guarded),
            scalaExecutor = executor
          )
          binding <- fixture.runtime.resolve(assistant)
          overridden <- fixture.runtime.resolve(assistant, executor.forEnvironment(ScalaExecutionEnvironment.Jvm))
          normal <- invoke(fixture, scalaRequest("42"))
          checked <- call(
            fixture.rpc,
            fixture.connection,
            AgentsInvoke.method,
            AgentsInvoke.Params(assistant, scalaRequest("43"), human, Some(ScalaExecutionEnvironment.Jvm))
          )
          malformed <- invoke(fixture, scalaRequest(arguments = Some("{}")))
          again <- fixture.runtime.resolve(assistant)
        } yield {
          def output(json: String) = decode[JsonRpc.Success[Message]](json).result.payload
            .asInstanceOf[MessagePayload.ToolOutput]
            .output
            .asInstanceOf[ScalaModeOutput]
          assertEquals(output(normal).executionEnvironment, Some(ScalaExecutionEnvironment.JvmUnrestricted))
          assertEquals(output(checked).executionEnvironment, Some(ScalaExecutionEnvironment.Jvm))
          assertEquals(output(malformed).executionEnvironment, Some(ScalaExecutionEnvironment.JvmUnrestricted))
          assertEquals(executed, Vector(ScalaExecutionEnvironment.JvmUnrestricted, ScalaExecutionEnvironment.Jvm))
          assert(approvals.head.description.contains("real zio.*"))
          assert(approvals(1).description.startsWith("Checked JVM"))
          assert(binding eq again)
          assert(!(binding.adapter eq overridden.adapter))
          assert(overridden.functions.head.definition.description.startsWith("Checked JVM"))
          assert(binding.functions.head.definition.description.contains("real zio.*"))
        }
      })
    }

  for serviceBound <- List(false, true) do
    test(
      s"unavailable configured Node does not block explicit JVM overrides or change the default (services=$serviceBound)"
    ) {
      run(ZIO.scoped {
        var approvals = Vector.empty[FunctionToolDefinition]
        var executed = Vector.empty[ScalaExecutionEnvironment]
        val grants = Seq("reviewed::helper:1.0")
        def engine(selected: ScalaExecutionEnvironment): ScalaExecutor =
          new ScalaExecutor with ScalaCodeExecutorServices {
            override val executionEnvironment = selected
            override def forEnvironment(value: ScalaExecutionEnvironment) =
              if value == ScalaExecutionEnvironment.JsNode then None else Some(engine(value))
            def isAvailable = ZIO.succeed(true)
            private def result(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
              ZIO.succeed {
                assertEquals(timeout, 7.seconds)
                assertEquals(maxOutputBytes, 1234)
                assertEquals(dependencies, grants)
                assertEquals(approvals.size, executed.size + 1, "Approval must precede execution")
                executed :+= selected
                ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed(code))
              }
            def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) = {
              assert(!serviceBound, "Service binding was stripped")
              result(code, timeout, maxOutputBytes, dependencies)
            }
            def executeWithServices[R <: ScalamodeService](
                code: String,
                services: R,
                timeout: Duration,
                maxOutputBytes: Int,
                dependencies: Seq[String]
            ) = {
              assertEquals(services.inspections.map(_.parameter), List("hello"))
              result(code, timeout, maxOutputBytes, dependencies)
            }
          }
        val executor = engine(ScalaExecutionEnvironment.Jvm)
        val bound = AgentFunction.provideEnvironment(
          new ScalamodeTool(7.seconds, 1234, grants),
          ZEnvironment[ScalaExecutor](executor)
        )
        val guarded = FunctionApproval.guard(
          bound,
          new FunctionApproval[Any] {
            def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) = ZIO.succeed {
              approvals :+= definition
            }
          }
        )
        val base = scalaConfiguration(serviceBound)
        val configuration = base.copy(agents =
          base.agents
            .updated(assistant, base.agents(assistant).copy(scalamodeExecution = ScalaExecutionEnvironment.JsNode))
        )
        for {
          fixture <- make(
            _ => ZIO.dieMessage("No inference"),
            configuration = configuration,
            tools = Chunk(guarded),
            scalaExecutor = executor
          )
          before <- fixture.runtime.resolve(assistant).either
          omittedBefore <- invoke(fixture, scalaRequest("omitted before"))
          responses <- ZIO.foreach(List(ScalaExecutionEnvironment.Jvm, ScalaExecutionEnvironment.JvmUnrestricted)) {
            selected =>
              call(
                fixture.rpc,
                fixture.connection,
                AgentsInvoke.method,
                AgentsInvoke.Params(assistant, scalaRequest(selected.wire), human, Some(selected))
              )
          }
          after <- fixture.runtime.resolve(assistant).either
          omittedAfter <- invoke(fixture, scalaRequest("omitted after"))
          stored <- fixture.live.listMessages
        } yield {
          for failure <- List(before, after) do
            assert(
              failure.left.toOption.exists(
                _.getMessage.contains("Scalamode environment js-node is unavailable; no fallback")
              )
            )
          for failure <- List(omittedBefore, omittedAfter) do
            assertEquals(decode[JsonRpc.Failure](failure).error.code, ErrorCode.Rejected)
          for (response, selected) <- responses.zip(
              List(ScalaExecutionEnvironment.Jvm, ScalaExecutionEnvironment.JvmUnrestricted)
            )
          do {
            val message = decode[JsonRpc.Success[Message]](response).result
            assertEquals(message.agentId, assistant)
            assert(stored.contains(message), "Override response must persist with its resolved target author")
            val output = message.payload.asInstanceOf[MessagePayload.ToolOutput].output.asInstanceOf[ScalaModeOutput]
            assertEquals(output.executionEnvironment, Some(selected))
            assertEquals(output.output, selected.wire)
          }
          assertEquals(executed, Vector(ScalaExecutionEnvironment.Jvm, ScalaExecutionEnvironment.JvmUnrestricted))
          assertEquals(approvals.size, 2)
          assert(approvals.head.description.startsWith("Checked JVM"))
          assert(approvals.last.description.contains("real zio.*"))
          assert(approvals.forall(_.scalamode.get.services.nonEmpty == serviceBound))
          assert(!stored.exists(message => message.payload.contentStr.contains("omitted")))
        }
      })
    }

  test("manual selector rejects inapplicable and unconfigured requests before persistence, without inference") {
    run(ZIO.scoped(for {
      fixture <- make(_ => ZIO.dieMessage("No inference"))
      invalid <- ZIO.foreach(
        List(
          input,
          Message(
            input.data.copy(payload =
              Message.ToolCall(
                FunctionCall(
                  FunctionCallId.unsafe("other"),
                  FunctionKey.unsafe("other"),
                  "{}",
                  workspace = WorkspaceContext.Here
                )
              )
            )
          ),
          Message(input.data.copy(payload = Message.Assistant("answer")))
        )
      ) { message =>
        ZIO.foreach(ScalaExecutionEnvironment.values.toList)(mode =>
          call(
            fixture.rpc,
            fixture.connection,
            AgentsInvoke.method,
            AgentsInvoke.Params(assistant, message, human, Some(mode))
          )
        )
      }
      spoofed <- pure(fixture, Message(scalaRequest().data.copy(agentId = AgentId("spoofed"))))
      foreignActor <- call(
        fixture.rpc,
        fixture.connection,
        AgentsInvoke.method,
        AgentsInvoke.Params(assistant, scalaRequest(), AgentId("foreign"), Some(ScalaExecutionEnvironment.JsNode))
      )
      unconfigured <- pure(fixture, scalaRequest())
      capability <- call(fixture.rpc, fixture.connection, ScalamodeCapabilities.method, Empty())
      stored <- fixture.live.listMessages
      viewer <- fixture.rpc.openConnection
      _ <- initialize(fixture.rpc, viewer, None)
      forbidden <- call(
        fixture.rpc,
        viewer,
        AgentsInvoke.method,
        AgentsInvoke.Params(assistant, scalaRequest(), human, Some(ScalaExecutionEnvironment.JsNode))
      )
      _ <- fixture.rpc.disconnect(viewer)
    } yield {
      assert(invalid.flatten.forall(_.contains("explicit Scalamode ToolCall")))
      assertEquals(decode[JsonRpc.Failure](spoofed).error.code, ErrorCode.Forbidden)
      assertEquals(decode[JsonRpc.Failure](foreignActor).error.code, ErrorCode.Forbidden)
      assert(unconfigured.contains("not configured"))
      assert(!decode[JsonRpc.Success[ScalamodeCapabilities.Result]](capability).result.jsNodeAvailable)
      assertEquals(decode[JsonRpc.Failure](forbidden).error.code, ErrorCode.Forbidden)
      assertEquals(stored, Chunk.empty)
    }))
  }

  for serviceBound <- List(false, true) do
    test(
      s"backend-selected preserves selected-agent approval/schema/denial and JVM binding (default services=$serviceBound)"
    ) {
      run(ZIO.scoped(for {
        approvals <- Ref.make(0)
        pureCalls <- Ref.make(Vector.empty[String])
        jvmCalls <- Ref.make(0)
        deny <- Ref.make(false)
        jvm: fmgp.yallmo.tool.scalamode.execution.ScalaExecutor = new fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
          with fmgp.yallmo.tool.scalamode.ScalaCodeExecutorServices {
          def isAvailable = ZIO.succeed(true)
          def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
            jvmCalls.update(_ + 1).as(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("jvm")))
          override def executeWithServices[R <: fmgp.yallmo.tool.scalamode.ScalamodeService](
              code: String,
              service: R,
              timeout: Duration,
              maxOutputBytes: Int,
              dependencies: Seq[String]
          ) =
            jvmCalls.update(_ + 1).as(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("jvm-services")))
        }
        node: fmgp.yallmo.tool.scalamode.execution.ScalaExecutor =
          new fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
            with fmgp.yallmo.tool.scalamode.ScalaCodeExecutorServices {
            def isAvailable = ZIO.succeed(true)
            def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
              pureCalls.update(_ :+ code).as(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("42")))
            override def executeWithServices[R <: fmgp.yallmo.tool.scalamode.ScalamodeService](
                code: String,
                service: R,
                timeout: Duration,
                maxOutputBytes: Int,
                dependencies: Seq[String]
            ) = {
              assertEquals(service.inspections.map(_.parameter), List("hello"))
              execute(code, timeout, maxOutputBytes, dependencies)
            }
          }
        manual <- ScalaJsRuntime.checked(node)
        builtin = AgentFunction.provideEnvironment(
          new fmgp.yallmo.tool.scalamode.ScalamodeTool(),
          ZEnvironment(jvm)
        )
        guarded = FunctionApproval.guard(
          builtin,
          new FunctionApproval[Any] {
            def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) =
              approvals.update(_ + 1) *> deny.get
                .flatMap(value => ZIO.fail(YallmoError.InvalidConfig("Approval denied")).when(value))
                .unit
          }
        )
        fixture <- make(
          _ => ZIO.dieMessage("No inference"),
          configuration = scalaConfiguration(serviceBound),
          tools = Chunk(guarded),
          manualJs = manual,
          scalaExecutor = jvm
        )
        malformed <- pure(fixture, scalaRequest(arguments = Some("{}")))
        before <- approvals.get
        _ <- deny.set(true)
        rejected <- pure(fixture, scalaRequest())
        _ <- deny.set(false)
        request = scalaRequest()
        successful <- pure(fixture, request)
        normal <- invoke(fixture, scalaRequest("43"))
        binding <- fixture.runtime.resolve(assistant)
        denied <- make(
          _ => ZIO.dieMessage("No inference"),
          configuration = scalaConfiguration(serviceBound, false),
          tools = Chunk(guarded),
          manualJs = manual,
          scalaExecutor = jvm
        )
        notPermitted <- pure(denied, scalaRequest())
        count <- pureCalls.get
        normalCount <- jvmCalls.get
        gates <- approvals.get
        stored <- fixture.live.listMessages
        sessions <- fixture.live.listSessions
      } yield {
        assert(malformed.contains("InvalidToolArguments"))
        assertEquals(before, 0)
        assert(rejected.contains("Approval denied"))
        val response = decode[JsonRpc.Success[Message]](successful).result
        assertEquals(response.parentId, Some(request.id))
        assertEquals(response.agentId, assistant)
        assertEquals(
          response.payload.asInstanceOf[MessagePayload.ToolOutput].output.callId,
          FunctionCallId.unsafe("manual-scala")
        )
        assertEquals(count, Vector("42"))
        assertEquals(normalCount, 1)
        assertEquals(gates, 3)
        assert(normal.contains(if serviceBound then "jvm-services" else "jvm"))
        assert(notPermitted.contains("ToolUnavailableToAgent"))
        assertEquals(binding.functions.head.definition.scalamode.get.services.nonEmpty, serviceBound)
        assert(stored.contains(request) && stored.contains(response))
        assert(!request.toJson.contains("js-node"))
        assertEquals(sessions, Chunk.empty)
      }))
    }

  test("custom default-looking closures and opaque wrappers are never substituted") {
    run(ZIO.scoped(for {
      calls <- Ref.make(0)
      executor = new fmgp.yallmo.tool.scalamode.execution.ScalaExecutor {
        def isAvailable = ZIO.succeed(true)
        def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
          ZIO.dieMessage("No pure execution")
      }
      manual <- ScalaJsRuntime.checked(executor)
      custom = new AgentFunction[Any] {
        val definition = fmgp.yallmo.tool.scalamode.ScalamodeTool.definition
        def execute(call: ExternalFunctionCall) = calls.update(_ + 1).as(ExternalFunctionResult("custom JVM"))
      }
      _ <- ZIO.foreachDiscard(
        List(
          custom,
          new AgentFunction[Any] {
            val definition = custom.definition
            def execute(call: ExternalFunctionCall) = custom.execute(call)
          }
        )
      ) { function =>
        for {
          fixture <- make(
            _ => ZIO.dieMessage("No inference"),
            configuration = scalaConfiguration(true),
            tools = Chunk(function),
            manualJs = manual,
            scalaExecutor = executor
          )
          result <- pure(fixture, scalaRequest())
        } yield assert(result.contains("does not support execution environment selection"))
      }
      fixture <- make(
        _ => ZIO.dieMessage("No inference"),
        configuration = scalaConfiguration(true),
        tools = Chunk(custom)
      )
      jvm <- invoke(fixture, scalaRequest())
      count <- calls.get
    } yield {
      assert(jvm.contains("custom JVM"))
      assertEquals(count, 1)
    }))
  }

  test("backend-selected work is request-local, survives disconnect and is finalized by application shutdown") {
    run(ZIO.scoped(for {
      started <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      stopped <- Promise.make[Nothing, Unit]
      node = new fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
        with fmgp.yallmo.tool.scalamode.ScalaCodeExecutorServices {
        def isAvailable = ZIO.succeed(true)
        def executeWithServices[R <: fmgp.yallmo.tool.scalamode.ScalamodeService](
            code: String,
            service: R,
            timeout: Duration,
            maxOutputBytes: Int,
            dependencies: Seq[String]
        ) = execute(code, timeout, maxOutputBytes, dependencies)
        def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
          (started.succeed(()) *> release.await.as(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed(code))))
            .ensuring(stopped.succeed(()))
      }
      jvm: fmgp.yallmo.tool.scalamode.execution.ScalaExecutor = new fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
        with fmgp.yallmo.tool.scalamode.ScalaCodeExecutorServices {
        def isAvailable = ZIO.succeed(true)
        def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
          ZIO.succeed(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("jvm-" + code)))
        override def executeWithServices[R <: fmgp.yallmo.tool.scalamode.ScalamodeService](
            code: String,
            service: R,
            timeout: Duration,
            maxOutputBytes: Int,
            dependencies: Seq[String]
        ) =
          execute(code, timeout, maxOutputBytes, Seq.empty)
      }
      manual <- ScalaJsRuntime.checked(node)
      builtin = AgentFunction.provideEnvironment(
        new fmgp.yallmo.tool.scalamode.ScalamodeTool(),
        ZEnvironment(jvm)
      )
      fixture <- make(
        _ => ZIO.dieMessage("No inference"),
        configuration = scalaConfiguration(true),
        tools = Chunk(builtin),
        manualJs = manual,
        scalaExecutor = jvm
      )
      generation <- fixture.runtime.resolve(assistant)
      pending <- pure(fixture, scalaRequest()).fork
      _ <- started.await
      concurrent <- invoke(fixture, scalaRequest("43"))
      _ = assert(concurrent.contains("jvm-43"))
      _ <- pending.interrupt
      _ <- fixture.rpc.disconnect(fixture.connection)
      _ <- release.succeed(())
      _ <- stopped.await
      saved <- fixture.live.listMessages.repeatUntil(_.exists(_.parentId.contains(scalaRequest().id)))
      after <- fixture.runtime.resolve(assistant)
      _ = assert(generation eq after)
      _ = assertEquals(saved.size, 4)
      shutdown <- Scope.make
      entered <- Promise.make[Nothing, Unit]
      finalized <- Promise.make[Nothing, Unit]
      blocking = new fmgp.yallmo.tool.scalamode.execution.ScalaExecutor {
        def isAvailable = ZIO.succeed(true)
        def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
          (entered.succeed(()) *> ZIO.never).ensuring(finalized.succeed(()))
      }
      blockedManual <- ScalaJsRuntime.checked(blocking)
      blocked <- make(
        _ => ZIO.dieMessage("No inference"),
        configuration = scalaConfiguration(false),
        tools = Chunk(builtin),
        manualJs = blockedManual
      ).provideEnvironment(ZEnvironment(shutdown))
      waiter <- pure(blocked, scalaRequest()).fork
      _ <- entered.await
      _ <- shutdown.close(Exit.unit)
      _ <- finalized.await
      outcome <- waiter.join
    } yield {
      assertEquals(decode[JsonRpc.Failure](outcome).error, JsonRpc.Error.InternalError)
    }))
  }

  test("runtime failure is sanitized and never silently falls back to JVM") {
    run(ZIO.scoped(for {
      node = new fmgp.yallmo.tool.scalamode.execution.ScalaExecutor {
        def isAvailable = ZIO.succeed(true)
        def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
          ZIO.fail(new IllegalStateException("/private/artifacts credentials"))
      }
      manual <- ScalaJsRuntime.checked(node)
      builtin = AgentFunction.provideEnvironment(
        new fmgp.yallmo.tool.scalamode.ScalamodeTool(),
        ZEnvironment(node)
      )
      fixture <- make(
        _ => ZIO.dieMessage("No inference"),
        configuration = scalaConfiguration(false),
        tools = Chunk(builtin),
        manualJs = manual
      )
      result <- pure(fixture, scalaRequest())
    } yield {
      assert(result.contains("no JVM fallback"))
      assert(!result.contains("/private"))
      assert(!result.contains("credentials"))
    }))
  }

  test("provisioned live manual JVM and JS / Node execute without agent services") {
    assume(
      sys.env.contains("YALLMO_TEST_JS_ROOT"),
      "Set YALLMO_TEST_JS_ROOT to reviewed staged artifacts for live integration"
    )
    run(ZIO.scoped(for {
      manual <- ScalaJsRuntime.provision(Path.of(sys.env("YALLMO_TEST_JS_ROOT")))
      _ = assert(manual.capabilities.jsNodeAvailable, manual.capabilities.reason)
      jvm = fmgp.yallmo.tool.scalamode.execution.ScalaCodeExecutors.make()
      builtin = AgentFunction.provideEnvironment(
        new fmgp.yallmo.tool.scalamode.ScalamodeTool(),
        ZEnvironment(jvm)
      )
      fixture <- make(
        _ => ZIO.dieMessage("No inference"),
        configuration = scalaConfiguration(true),
        tools = Chunk(builtin),
        manualJs = manual,
        scalaExecutor = jvm
      )
      normal <- invoke(fixture, scalaRequest("40 + 2"))
      js <- pure(fixture, scalaRequest("ZIO.succeed(40 + 2)"))
      noHello <- pure(fixture, scalaRequest("hello.helloWorld"))
      noFs <- pure(fixture, scalaRequest("fs.list(\".\")"))
    } yield {
      for response <- List(normal, js) do {
        val output = decode[JsonRpc.Success[Message]](response).result.payload
          .asInstanceOf[MessagePayload.ToolOutput]
          .output
          .asInstanceOf[ScalaModeOutput]
        assertEquals(output.exitCode, 0)
        assert(output.output.contains("42"))
        assert(output.result.isInstanceOf[ScalaModeResult.Executed])
      }
      for response <- List(noHello, noFs) do {
        val output = decode[JsonRpc.Success[Message]](response).result.payload
          .asInstanceOf[MessagePayload.ToolOutput]
          .output
          .asInstanceOf[ScalaModeOutput]
        assert(output.result.isInstanceOf[ScalaModeResult.CompilationError])
      }
    }))
  }

  private final case class Fixture(
      runtime: ServerApplication,
      backend: ServerExecutionService,
      rpc: OrchestratorRpc,
      connection: OrchestratorRpc.Connection
  ) {
    def live: OrchestratorLive[Any] = backend.application.master
  }

  private def make(
      respond: Request => Task[Response],
      root: Option[Path] = None,
      configuration: Config = config,
      tools: Chunk[AgentFunction[Any]] = Chunk.empty,
      manualJs: ScalaJsRuntime = ScalaJsRuntime.disabled,
      scalaExecutor: fmgp.yallmo.tool.scalamode.execution.ScalaExecutor =
        fmgp.yallmo.tool.scalamode.execution.ScalaCodeExecutors.make(),
      toolDefinitions: Chunk[fmgp.yallmo.tool.ToolDefinition] = ApplicationTools.ToolDefinitions,
      httpClient: Option[Client] = None
  ): ZIO[Scope, YallmoError, Fixture] =
    for {
      runtime <- ServerApplication
        .make(
          ConfigService.fixed(configuration),
          Chunk.empty,
          root,
          tools,
          scalaCodeExecutor = scalaExecutor,
          manualJs = manualJs,
          toolDefinitions = toolDefinitions
        )
        .provide(ZLayer.succeed(httpClient.getOrElse(fakeClient(respond))))
      scope <- ZIO.service[Scope]
      continuations <- Ref.make(Map.empty[SessionId, (AgentId, Set[fmgp.yallmo.model.llm.ProviderContinuation])])
      captures <- Ref.make(VectorMap.empty[SessionId, Path])
      recovery <- TurnRecoveryRegistry.make()
      catalog <- ProviderCatalog.make(Path.of("unused-provider-config.json"))
      providers <- ProviderAdministration.make(
        catalog,
        fmgp.yallmo.provider.openai.OpenAiCodexAuth.oauthFlow(fakeClient(respond))
      )
      backend = new ServerExecutionService(
        runtime,
        Path.of("."),
        providers,
        scope,
        continuations,
        captures,
        recovery
      )
      rpc = new OrchestratorRpc(backend)
      connection <- rpc.openConnection
      _ <- initialize(rpc, connection, Some(human))
      _ <- ZIO.addFinalizer(rpc.disconnect(connection))
    } yield Fixture(runtime, backend, rpc, connection)

  private def invoke(fixture: Fixture, message: Message = input, recipient: AgentId = assistant): UIO[String] =
    call(fixture.rpc, fixture.connection, AgentsInvoke.method, AgentsInvoke.Params(recipient, message, human))

  private def initialize(
      rpc: OrchestratorRpc,
      connection: OrchestratorRpc.Connection,
      user: Option[AgentId]
  ): UIO[String] =
    call(
      rpc,
      connection,
      Initialize.method,
      Initialize.Params("test", user.map(id => UserId(AgentId.value(id).stripPrefix("user-"))))
    )

  private def call[A: JsonCodec](
      rpc: OrchestratorRpc,
      connection: OrchestratorRpc.Connection,
      method: String,
      params: A
  ): UIO[String] =
    rpc.handle(JsonRpc.Request(Json.Str("request"), method, params).toJson, connection).map(_.get)

  private def suspended[E, A](fiber: Fiber.Runtime[E, A]): UIO[Unit] =
    (ZIO.yieldNow *> fiber.status).repeatUntil(_.isInstanceOf[Fiber.Status.Suspended]).unit

  private def decode[A: JsonDecoder](value: String): A = value.fromJson[A].fold(fail(_), identity)

  private def temporaryRoot: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("yallmo-agents-invoke-"))) { root =>
      ZIO.attemptBlocking {
        val paths = Files.walk(root)
        try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
        finally paths.close()
      }.orDie
    }

  private def fakeClient(respond: Request => Task[Response]): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      def request(
          version: HttpVersion,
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
      def socket[Env1 <: Any](version: HttpVersion, url: URL, headers: Headers, app: WebSocketApp[Env1])(using
          Trace,
          Scope =:= Scope
      ): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("Unexpected provider WebSocket")
      }
    })

  private def run[A](effect: ZIO[Any, Any, A]): A = runWithTimeout(20.seconds)(effect)

  private def runWithTimeout[A](timeout: Duration)(effect: ZIO[Any, Any, A]): A = Unsafe.unsafe { unsafe ?=>
    Runtime.default.unsafe
      .run(effect.timeoutFail(new AssertionError("Invoke test timed out"))(timeout))
      .getOrThrowFiberFailure()
  }
  private def seed(
      backend: ServerExecutionService,
      author: AgentId,
      name: Option[SessionId]
  ): IO[YallmoError, SessionSnapshot] =
    for {
      _ <- backend.application.registerUser(author)
      session <- backend.application.master
        .createSession(name.getOrElse(SessionId.fresh()), Chunk(author))
    } yield SessionSnapshot.from(session)

}
