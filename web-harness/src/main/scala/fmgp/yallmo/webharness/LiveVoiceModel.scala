package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.Var
import fmgp.yallmo.model.AgentId
import fmgp.yallmo.model.llm.{AudioLanguage, AudioSegmentId}
import fmgp.yallmo.server.protocol.AudioRecordingId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

private[webharness] enum LiveVoicePhase {
  case Idle, Connecting, Listening, Finalizing, Persisting, Failed
}
private[webharness] final case class LiveVoiceState(
    available: Boolean = false,
    agentId: Option[AgentId] = None,
    transcribers: Vector[StreamingTranscriberSettings] = Vector.empty,
    phase: LiveVoicePhase = LiveVoicePhase.Idle,
    language: AudioLanguage = AudioLanguage.English,
    finals: Vector[(AudioSegmentId, String)] = Vector.empty,
    partial: Option[(AudioSegmentId, String)] = None,
    error: Option[String] = None
) {
  def busy: Boolean = phase != LiveVoicePhase.Idle && phase != LiveVoicePhase.Failed
  def finalizedText: String = finals.map(_._2).filter(_.nonEmpty).mkString(" ")
  def preview: String = (finals.map(_._2) ++ partial.map(_._2)).filter(_.nonEmpty).mkString(" ")

  /** Idle, empty previews take no sidebar space; active capture and recovery content stay visible. */
  def previewVisible: Boolean = busy || phase == LiveVoicePhase.Failed || preview.nonEmpty || error.nonEmpty
}

/** Live preview is transient. Only a successful terminal event uses ChatModel's originating-draft insertion rules. */
private[webharness] final class LiveVoiceModel(
    chat: ChatModel,
    recorder: LiveVoiceRecorder,
    client: LiveAudioClient,
    beforeRecord: () => Unit,
    notify: UiNotice => Unit
)(using ExecutionContext) {
  import LiveVoicePhase.*
  val state = Var(LiveVoiceState())
  def supported: Boolean = recorder.available
  private var generation = 0L
  private var job = Option.empty[client.Job]
  private var capture = Option.empty[VoiceRecorder.Handle]
  private var target = Option.empty[VoiceDraftTarget]
  private var recording = Option.empty[AudioRecordingId]
  private var updateSequence = 0L
  private var captureStarted = false

  def configure(info: Initialize.Result): Unit = {
    cancel()
    val enabled = info.identity.role == Role.Operator && List(
      AudioStart.method,
      AudioAppend.method,
      AudioFinish.method,
      AudioCancel.method
    ).forall(info.methods.contains)
    val agents = info.streamingTranscribers.toVector
    val selected = state
      .now()
      .agentId
      .flatMap(id => agents.find(_.agentId == id))
      .orElse(Option.when(agents.size == 1)(agents.head))
    state.update(
      _.copy(
        available = enabled && agents.nonEmpty,
        transcribers = agents,
        agentId = selected.map(_.agentId),
        language = selected.fold(AudioLanguage.English)(_.language)
      )
    )
  }
  def selectAgent(id: Option[AgentId]): Unit = if !state.now().busy then {
    val selected = id.flatMap(value => state.now().transcribers.find(_.agentId == value))
    state.update(_.copy(agentId = selected.map(_.agentId), language = selected.fold(AudioLanguage.English)(_.language)))
  }
  def disable(): Unit = { cancel(); state.update(_.copy(available = false)) }
  def start(draft: VoiceDraftTarget): Unit = {
    if state.now().available && state.now().agentId.nonEmpty && supported && !state.now().busy && !chat.state
        .now()
        .voiceBusy && chat.state.now().currentPending.isEmpty
    then {
      generation += 1
      val current = generation
      def live: Boolean = current == generation
      target = Some(draft)
      recording = None
      updateSequence = 0
      captureStarted = false
      state.update(s => s.copy(phase = Connecting, finals = Vector.empty, partial = None, error = None))
      chat.setVoiceBusy(true)
      try {
        beforeRecord()
        val running = client.start(
          state.now().agentId.get,
          s"audio-$current",
          state.now().language,
          event => if live then receive(event)
        )
        job = Some(running)
        running.started.onComplete {
          case Success(value) if live =>
            if recording.exists(_ != value.recordingId) then fail() else recording = Some(value.recordingId)
          case Failure(_) if live => fail()
          case _                  => ()
        }
        val handle = recorder.start(
          () =>
            if live then {
              captureStarted = true
              if recording.nonEmpty then state.update(_.copy(phase = Listening))
            },
          bytes =>
            if live then running.append(bytes) else Future.failed(new IllegalStateException("Recording cancelled")),
          () =>
            if live then {
              capture = None
              state.update(_.copy(phase = Finalizing))
              running.finish().failed.foreach(_ => if live then fail())
            },
          _ => if live then fail()
        )
        if live then capture = Some(handle) else handle.cancel()
      } catch { case NonFatal(_) => if live then fail() }
    }
  }
  def stop(): Unit = if state.now().phase == Listening then {
    state.update(_.copy(phase = Finalizing))
    capture.foreach(_.stop())
  }
  def cancel(): Unit = {
    val owned = state.now().busy
    generation += 1
    capture.foreach(_.cancel()); capture = None
    job.foreach(_.cancel()); job = None
    target = None; recording = None
    state.update(_.copy(phase = Idle, partial = None))
    if owned then chat.setVoiceBusy(false)
  }
  private def fail(): Unit = {
    cancel()
    state.update(
      _.copy(
        phase = Failed,
        error =
          Some("Live dictation failed. Finalized preview below is available for manual recovery; nothing was sent.")
      )
    )
  }
  private def receive(event: AudioUpdated.Params): Unit = {
    if !state.now().busy || event.sequence <= updateSequence || recording.exists(_ != event.recordingId) then return
    if event.sequence != updateSequence + 1 then { fail(); return }
    recording = Some(event.recordingId)
    updateSequence = event.sequence
    event.update match {
      case AudioUpdate.Started(_)            => if captureStarted then state.update(_.copy(phase = Listening))
      case AudioUpdate.TextPartial(id, text) =>
        val current = state.now()
        if current.finals.exists(_._1 == id) || current.partial.exists(_._1 != id) then fail()
        else state.update(_.copy(partial = Some(id -> text)))
      case AudioUpdate.TextFinal(id, text) =>
        val current = state.now()
        if current.finals.exists(_._1 == id) || current.partial.exists(_._1 != id) then fail()
        else state.update(s => s.copy(finals = s.finals :+ (id -> text), partial = None))
      case AudioUpdate.Persisting               => state.update(_.copy(phase = Persisting))
      case AudioUpdate.Completed(text, storage) =>
        val insertion = target
        capture.foreach(_.cancel()); capture = None
        job.foreach(_.close()); job = None
        generation += 1
        target = None
        state.update(_.copy(phase = Idle, partial = None))
        chat.setVoiceBusy(false)
        insertion.foreach(chat.insertTranscript(_, text))
        notify(UiNotice(if storage.isInstanceOf[AudioStorageResult.Uncertain] then
          "Transcript inserted; audio publication is uncertain and may finish later. Do not retry retention. Nothing was sent."
        else if storage == AudioStorageResult.Failed then
          "Transcript inserted; recording could not be saved. Nothing was sent."
        else "Live transcript inserted into the draft. Nothing was sent."))
      case AudioUpdate.Cancelled    => cancel()
      case AudioUpdate.Failed(_, _) => fail()
    }
  }
}
