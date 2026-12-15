package fmgp.yallmo.webharness

import fmgp.yallmo.model.AgentId
import fmgp.yallmo.model.llm.{AudioSegmentId, AudioLanguage}
import zio.Chunk
import fmgp.yallmo.server.protocol.AudioRecordingId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.jsonrpc.JsonRpc
import munit.FunSuite
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import zio.json.*

final class LiveVoiceSuite extends FunSuite {
  import OrchestratorWSClientSuite.Harness

  test("preview is hidden only when idle and empty, never during capture or recovery") {
    assert(!LiveVoiceState().previewVisible)
    LiveVoicePhase.values.filter(_ != LiveVoicePhase.Idle).foreach { phase =>
      assert(LiveVoiceState(phase = phase).previewVisible, phase.toString)
    }
    val segment = AudioSegmentId.fresh()
    assert(LiveVoiceState(finals = Vector(segment -> "Retained transcript")).previewVisible)
    assert(LiveVoiceState(partial = Some(segment -> "Partial transcript")).previewVisible)
    assert(LiveVoiceState(error = Some("Recording failed")).previewVisible)
    assert(!LiveVoiceState(finals = Vector(segment -> "")).previewVisible)
  }
  private val transcribers = Chunk(
    StreamingTranscriberSettings(AgentId("test-streaming"), AudioLanguage.English, false)
  )
  private val methods = List(AudioStart.method, AudioAppend.method, AudioFinish.method, AudioCancel.method)
  private class Recorder extends LiveVoiceRecorder {
    var stopped = false
    var cancelled = false
    var calls = 0
    var started: () => Unit = () => ()
    var complete: () => Unit = () => ()
    var chunk: Array[Byte] => Future[Unit] = _ => Future.successful(())
    def available = true
    def start(
        onStarted: () => Unit,
        onChunk: Array[Byte] => Future[Unit],
        onComplete: () => Unit,
        failed: String => Unit
    ): VoiceRecorder.Handle = {
      calls += 1; started = onStarted; chunk = onChunk; complete = onComplete
      new VoiceRecorder.Handle {
        def stop(): Unit = stopped = true
        def cancel(): Unit = cancelled = true
      }
    }
  }
  private def event(h: Harness, id: AudioRecordingId, nonce: String, sequence: Long, update: AudioUpdate): Unit =
    h.sockets.last.events
      .message(JsonRpc.Notification(AudioUpdated.method, AudioUpdated.Params(id, nonce, sequence, update)).toJson)

  for (edited <- List(false, true); uncertain <- List(false, true))
    test(
      s"live preview replaces revisions; completion inserts safely without sending (edited=$edited, uncertain=$uncertain)"
    ) {
      val h = new Harness()
      val chat = new ChatModel(h.client)
      val recorder = new Recorder
      val voice = new LiveVoiceModel(chat, recorder, new LiveAudioClient(h.client), () => (), _ => ())
      val id = AudioRecordingId.fresh()
      val segment = AudioSegmentId.fresh()
      for {
        initialized <- h.initialize()
        _ = chat.state.update(_.copy(enabled = true))
        _ = chat.draft("hello world")
        _ = voice.configure(
          initialized.copy(
            identity = initialized.identity.copy(role = Role.Operator),
            methods = methods,
            streamingTranscribers = transcribers
          )
        )
        _ = voice.start(chat.voiceTarget(Some((6, 6))))
        start <- h.awaitRequest(AudioStart.method)
        _ = assertEquals(start.params.as[AudioStart.Params].toOption.get.agentId, AgentId("test-streaming"))
        nonce = start.params.as[AudioStart.Params].toOption.get.nonce
        // Listener exists before Start responds; revisions and final share identity.
        _ = event(h, id, nonce, 1, AudioUpdate.Started("fake"))
        _ = event(h, id, nonce, 2, AudioUpdate.TextPartial(segment, "old"))
        _ = event(h, id, nonce, 3, AudioUpdate.TextPartial(segment, "new"))
        _ = assertEquals(voice.state.now().preview, "new")
        _ = event(h, id, nonce, 4, AudioUpdate.TextFinal(segment, "new"))
        _ = event(h, id, nonce, 3, AudioUpdate.TextPartial(segment, "duplicate"))
        _ = assertEquals(voice.state.now().preview, "new")
        _ = h.reply(start, AudioStart.Result(id))
        _ = recorder.started()
        append = recorder.chunk(Array[Byte](0, 0))
        request <- h.awaitRequest(AudioAppend.method)
        _ = assertEquals(request.params.as[AudioAppend.Params].toOption.get.sequence, 0L)
        _ = h.reply(request, AudioAppend.Result(1))
        _ <- append
        _ = voice.stop()
        _ = assert(recorder.stopped)
        _ = recorder.complete()
        finish <- h.awaitRequest(AudioFinish.method)
        _ = assertEquals(finish.params.as[AudioFinish.Params].toOption.get.finalSequence, 0L)
        _ = if edited then chat.draft("user edit")
        _ = h.reply(finish, Empty())
        _ = event(
          h,
          id,
          nonce,
          5,
          AudioUpdate.Completed(
            "new",
            if uncertain then AudioStorageResult.Uncertain(fmgp.yallmo.model.BlobId.fresh())
            else AudioStorageResult.NotRequested
          )
        )
      } yield {
        assertEquals(chat.state.now().current.draft, if edited then "user edit new" else "hello newworld")
        assert(!voice.state.now().busy)
        assert(!chat.state.now().voiceBusy)
        assert(!h.sent.exists(_.method == TurnSubmit.method))
        h.client.close()
      }
    }
  test("failure retains finalized recovery text; stale and cancelled callbacks cannot insert or Finish") {
    val h = new Harness()
    val chat = new ChatModel(h.client)
    val recorder = new Recorder
    val voice = new LiveVoiceModel(chat, recorder, new LiveAudioClient(h.client), () => (), _ => ())
    val id = AudioRecordingId.fresh()
    val segment = AudioSegmentId.fresh()
    for {
      initialized <- h.initialize()
      _ = chat.state.update(_.copy(enabled = true))
      _ = chat.draft("keep")
      _ = voice.configure(
        initialized.copy(
          identity = initialized.identity.copy(role = Role.Operator),
          methods = methods,
          streamingTranscribers = transcribers
        )
      )
      _ = voice.start(chat.voiceTarget(None))
      start <- h.awaitRequest(AudioStart.method)
      nonce = start.params.as[AudioStart.Params].toOption.get.nonce
      _ = h.reply(start, AudioStart.Result(id))
      _ = event(h, id, nonce, 1, AudioUpdate.Started("fake"))
      _ = event(h, id, nonce, 2, AudioUpdate.TextFinal(segment, "recover"))
      _ = event(h, id, nonce, 3, AudioUpdate.Failed("safe", "safe"))
      _ = event(h, id, nonce, 4, AudioUpdate.Completed("stale", AudioStorageResult.NotRequested))
      _ = recorder.complete()
      _ <- recorder.chunk(Array[Byte](0, 0)).failed
    } yield {
      assertEquals(voice.state.now().phase, LiveVoicePhase.Failed)
      assertEquals(voice.state.now().finalizedText, "recover")
      assertEquals(chat.state.now().current.draft, "keep")
      assert(recorder.cancelled)
      assert(!h.sent.exists(_.method == AudioFinish.method))
      h.client.close()
    }
  }
  test("multiple transcription agents require selection and apply the selected agent's language default") {
    val h = new Harness()
    val chat = new ChatModel(h.client)
    val recorder = new Recorder
    val voice = new LiveVoiceModel(chat, recorder, new LiveAudioClient(h.client), () => (), _ => ())
    h.initialize().flatMap { info =>
      val second = StreamingTranscriberSettings(AgentId("other-transcriber"), AudioLanguage.PortuguesePortugal, true)
      val configured = info.copy(
        identity = info.identity.copy(role = Role.Operator),
        methods = methods,
        streamingTranscribers = transcribers :+ second
      )
      chat.state.update(_.copy(enabled = true))
      voice.configure(configured)
      voice.start(chat.voiceTarget(None))
      assertEquals(recorder.calls, 0)
      assertEquals(voice.state.now().agentId, None)
      voice.selectAgent(Some(second.agentId))
      assertEquals(voice.state.now().language, AudioLanguage.PortuguesePortugal)
      voice.start(chat.voiceTarget(None))
      h.awaitRequest(AudioStart.method).map { request =>
        val params = request.params.as[AudioStart.Params].toOption.get
        assertEquals(params.agentId, second.agentId)
        assertEquals(params.language, Some(AudioLanguage.PortuguesePortugal))
        voice.cancel()
        h.client.close()
      }
    }
  }
  test("audio methods without a configured transcription agent never enable microphone capture") {
    val h = new Harness()
    val chat = new ChatModel(h.client)
    val recorder = new Recorder
    val voice = new LiveVoiceModel(chat, recorder, new LiveAudioClient(h.client), () => (), _ => ())
    h.initialize().map { info =>
      voice.configure(info.copy(identity = info.identity.copy(role = Role.Operator), methods = methods))
      assert(!voice.state.now().available)
      voice.start(chat.voiceTarget(None))
      assertEquals(recorder.calls, 0)
      h.client.close()
    }
  }

  test("live microphone is mutually exclusive with existing batch capture and Operator-gated") {
    val h = new Harness()
    val chat = new ChatModel(h.client)
    val recorder = new Recorder
    val voice = new LiveVoiceModel(chat, recorder, new LiveAudioClient(h.client), () => (), _ => ())
    h.initialize().map { info =>
      chat.state.update(_.copy(enabled = true, voiceBusy = true))
      voice.configure(
        info.copy(
          identity = info.identity.copy(role = Role.Operator),
          methods = methods,
          streamingTranscribers = transcribers
        )
      )
      voice.start(chat.voiceTarget(None))
      assertEquals(recorder.calls, 0)
      voice.configure(info.copy(methods = methods, streamingTranscribers = transcribers))
      assert(!voice.state.now().available)
      h.client.close()
    }
  }
}
