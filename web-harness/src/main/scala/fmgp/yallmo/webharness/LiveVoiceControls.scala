package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.AgentId
import fmgp.yallmo.model.llm.AudioLanguage

/** Two presentations of the same root-owned recording: a quick action and a settings section. Neither view owns
  * capture. Hiding/closing settings cannot stop recording, clear preview or remount Chat.
  */
private[webharness] final class LiveVoiceControls(
    chat: ChatModel,
    voice: LiveVoiceModel,
    requestStart: () => Unit,
    visible: Signal[Boolean]
) {
  private val state = voice.state.signal
  val available: Signal[Boolean] = state.combineWith(visible).map((live, shown) => live.available && shown)

  private def toggle(id: String, compact: Boolean): HtmlElement = button(
    typ := "button",
    idAttr := id,
    cls := (if compact then "live-quick-toggle" else "live-settings-toggle"),
    aria.pressed <-- state.map(_.busy.toString),
    aria.label <-- state.map(s =>
      if s.phase == LiveVoicePhase.Listening then "Stop live dictation"
      else if s.phase == LiveVoicePhase.Connecting then "Cancel live dictation setup"
      else "Live dictation"
    ),
    title <-- state.map(s =>
      if s.agentId.isEmpty then "Choose a transcription agent in settings"
      else if !voice.supported then "Microphone capture requires HTTPS or localhost and AudioWorklet support"
      else if s.phase == LiveVoicePhase.Listening then "Stop recording and insert the completed transcript"
      else if s.phase == LiveVoicePhase.Connecting then "Cancel microphone setup"
      else if s.phase == LiveVoicePhase.Failed then "Recording failed; see settings for the retained preview"
      else "Start live dictation; preview and language are in settings"
    ),
    disabled <-- state.combineWith(chat.state.signal).map { (live, current) =>
      if live.busy then live.phase != LiveVoicePhase.Listening && live.phase != LiveVoicePhase.Connecting
      else
        !voice.supported || !live.available || live.agentId.isEmpty || !current.enabled || current.pending.nonEmpty || current.voiceBusy
    },
    span(aria.hidden := true, child.text <-- state.map(s => if s.busy then "■" else "🎙")),
    span(
      cls := (if compact then "sr-only" else "live-settings-toggle-label"),
      child.text <-- state.map(s =>
        if s.phase == LiveVoicePhase.Listening then "Stop live dictation"
        else if s.phase == LiveVoicePhase.Connecting then "Cancel microphone setup"
        else if s.busy then "Finishing dictation…"
        else "Start live dictation"
      )
    ),
    // Capture the Chat-owned selection without moving focus out of its composer first.
    onMouseDown.preventDefault --> (_ => ()),
    onClick --> { _ =>
      voice.state.now().phase match {
        case LiveVoicePhase.Listening  => voice.stop()
        case LiveVoicePhase.Connecting => voice.cancel()
        case _                         => requestStart()
      }
    }
  )

  def quick(): HtmlElement = toggle("live-dictation", compact = true)

  def view(): HtmlElement = sectionTag(
    cls := "settings-section live-voice-controls",
    hidden <-- available.map(!_),
    h2("Live dictation"),
    toggle("live-dictation-settings", compact = false),
    label(
      "Language",
      select(
        aria.label := "Live dictation language",
        disabled <-- state.map(_.busy),
        AudioLanguage.values.toSeq.map(language =>
          option(
            value := language.value,
            language match {
              case AudioLanguage.English            => "English"
              case AudioLanguage.PortuguesePortugal => "Portuguese (Portugal)"
              case AudioLanguage.Auto               => "Auto-detect"
            }
          )
        ),
        value <-- state.map(_.language.value),
        onChange.mapToValue --> (value =>
          AudioLanguage.from(value).foreach(language => voice.state.update(_.copy(language = language)))
        )
      )
    ),
    label(
      hidden <-- state.map(_.transcribers.size < 2),
      "Transcription agent",
      select(
        aria.label := "Live transcription agent",
        disabled <-- state.map(_.busy),
        children <-- state.map(s =>
          Seq(option(value := "", "Choose an agent")) ++ s.transcribers.map(agent =>
            option(value := AgentId.value(agent.agentId), AgentId.value(agent.agentId))
          )
        ),
        value <-- state.map(_.agentId.fold("")(AgentId.value)),
        onChange.mapToValue --> (value => voice.selectAgent(AgentId.from(value).toOption))
      )
    ),
    div(
      idAttr := "live-dictation-preview",
      cls := "live-voice-preview-panel",
      hidden <-- state.map(!_.previewVisible),
      role := "region",
      aria.label := "Live dictation preview",
      p(
        cls := "live-preview-heading",
        role := "status",
        aria.live := "polite",
        child.text <-- state.map(s =>
          s.phase match {
            case LiveVoicePhase.Connecting => "Connecting…"
            case LiveVoicePhase.Listening  => "Listening"
            case LiveVoicePhase.Finalizing => "Finishing…"
            case LiveVoicePhase.Persisting => "Saving recording…"
            case LiveVoicePhase.Failed     => "Recording failed"
            case LiveVoicePhase.Idle       => "Preview"
          }
        )
      ),
      div(
        cls := "live-voice-preview",
        child.text <-- state.map(s =>
          if s.preview.nonEmpty then s.preview
          else if s.phase == LiveVoicePhase.Failed then "No finalized text to recover."
          else "Your words will appear here as you speak…"
        )
      )
    ),
    p(
      cls := "live-preview-error error",
      role := "alert",
      hidden <-- state.map(_.error.isEmpty),
      child.text <-- state.map(_.error.getOrElse(""))
    ),
    p(cls := "muted", "Nothing is sent automatically."),
    button(
      typ := "button",
      hidden <-- state.map(!_.busy),
      child.text <-- state.map(s =>
        if s.phase == LiveVoicePhase.Persisting then "Discard result (audio may be retained)"
        else "Cancel live dictation"
      ),
      onClick --> (_ => voice.cancel())
    )
  )
}
