package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.llm.AudioLanguage
import org.scalajs.dom

/** Toolbar-owned presentation; the mounted Chat view captures the draft/cursor when Start is requested. */
private[webharness] object LiveVoiceControls {
  def apply(
      chat: ChatModel,
      voice: LiveVoiceModel,
      requestStart: () => Unit,
      visible: Signal[Boolean]
  ): HtmlElement = {
    val state = voice.state.signal
    val open = Var(false)
    var trigger = Option.empty[dom.HTMLButtonElement]
    val expanded = open.signal.combineWith(state, visible).map { (show, live, shown) =>
      show && live.available && shown
    }
    def hidePreview(): Unit = {
      open.set(false)
      trigger.foreach(_.focus())
    }
    div(
      cls := "live-voice-controls",
      hidden <-- state.combineWith(visible).map((live, shown) => !live.available || !shown),
      visible.changes --> (shown => if !shown then open.set(false)),
      state.map(_.available).distinct.changes --> (available => if !available then open.set(false)),
      state.map(_.phase).distinct.changes --> { phase =>
        if phase == LiveVoicePhase.Connecting || phase == LiveVoicePhase.Failed then open.set(true)
      },
      label(
        cls := "live-language-control",
        title <-- state.map(s =>
          s.language match {
            case AudioLanguage.English            => "Dictation language: English"
            case AudioLanguage.PortuguesePortugal => "Dictation language: Portuguese (Portugal)"
            case AudioLanguage.Auto               => "Dictation language: auto-detect"
          }
        ),
        span(aria.hidden := true, "🌐"),
        select(
          aria.label := "Live dictation language",
          disabled <-- state.map(_.busy),
          AudioLanguage.values.toSeq.map(language =>
            option(
              value := language.value,
              language match {
                case AudioLanguage.English            => "EN"
                case AudioLanguage.PortuguesePortugal => "PT-PT"
                case AudioLanguage.Auto               => "AUTO"
              }
            )
          ),
          value <-- state.map(_.language.value),
          onChange.mapToValue --> (value =>
            AudioLanguage.from(value).foreach(language => voice.state.update(_.copy(language = language)))
          )
        )
      ),
      div(
        cls := "live-voice-anchor",
        div(
          cls := "live-voice-trigger",
          button(
            typ := "button",
            idAttr := "live-dictation",
            cls := "live-dictation-toggle",
            aria.pressed <-- state.map(_.busy.toString),
            aria.expanded <-- expanded,
            aria.controls := "live-dictation-preview",
            aria.label <-- state.map(s =>
              if s.phase == LiveVoicePhase.Listening then "Stop live dictation"
              else if s.phase == LiveVoicePhase.Connecting then "Cancel live dictation setup"
              else "Live dictation"
            ),
            title <-- state.map(s =>
              if s.available && s.agentId.isEmpty then "Choose a transcription agent using the preview caret"
              else if !voice.supported then "Microphone capture requires HTTPS or localhost and AudioWorklet support"
              else if s.phase == LiveVoicePhase.Listening then "Stop recording and insert the completed transcript"
              else if s.phase == LiveVoicePhase.Connecting then "Cancel microphone setup"
              else "Start live dictation; text appears in the preview below"
            ),
            disabled <-- state.combineWith(chat.state.signal).map { (live, current) =>
              if live.busy then live.phase != LiveVoicePhase.Listening && live.phase != LiveVoicePhase.Connecting
              else
                !voice.supported || !live.available || live.agentId.isEmpty || !current.enabled || current.pending.nonEmpty || current.voiceBusy
            },
            span(cls := "live-recording-indicator", aria.hidden := true, "●"),
            span("Live dictation"),
            // Keep the composer's selection intact while the Chat-owned handler captures it.
            onMouseDown.preventDefault --> (_ => ()),
            onMountCallback(context => trigger = Some(context.thisNode.ref)),
            onUnmountCallback(_ => trigger = None),
            onClick --> { _ =>
              open.set(true)
              voice.state.now().phase match {
                case LiveVoicePhase.Listening  => voice.stop()
                case LiveVoicePhase.Connecting => voice.cancel()
                case _                         => requestStart()
              }
            }
          ),
          button(
            typ := "button",
            cls := "live-preview-toggle",
            aria.label := "Toggle live dictation preview",
            aria.controls := "live-dictation-preview",
            aria.expanded <-- expanded,
            title <-- expanded.map(if _ then "Hide preview without stopping recording" else "Show dictation preview"),
            child.text <-- expanded.map(if _ then "▴" else "▾"),
            onMouseDown.preventDefault --> (_ => ()),
            onClick --> (_ => open.update(!_))
          )
        ),
        div(
          idAttr := "live-dictation-preview",
          cls := "live-voice-preview-panel",
          role := "region",
          aria.label := "Live dictation preview",
          hidden <-- expanded.map(!_),
          div(
            cls := "live-preview-heading",
            span(
              role := "status",
              aria.live := "polite",
              child.text <-- state.map(s =>
                s.phase match {
                  case LiveVoicePhase.Connecting => "Connecting…"
                  case LiveVoicePhase.Listening  => "Listening"
                  case LiveVoicePhase.Finalizing => "Finishing…"
                  case LiveVoicePhase.Persisting => "Saving recording…"
                  case LiveVoicePhase.Failed     => "Recording failed"
                  case LiveVoicePhase.Idle       => "Dictation preview"
                }
              )
            ),
            button(
              typ := "button",
              cls := "live-preview-close",
              aria.label := "Hide live dictation preview",
              title := "Hide preview without stopping the microphone",
              "×",
              onClick --> (_ => hidePreview())
            )
          ),
          label(
            hidden <-- state.map(_.transcribers.size < 2),
            "Transcription agent ",
            select(
              aria.label := "Live transcription agent",
              disabled <-- state.map(_.busy),
              children <-- state.map(s =>
                Seq(option(value := "", "Choose an agent")) ++ s.transcribers.map(agent =>
                  option(
                    value := fmgp.yallmo.model.AgentId.value(agent.agentId),
                    fmgp.yallmo.model.AgentId.value(agent.agentId)
                  )
                )
              ),
              value <-- state.map(_.agentId.fold("")(fmgp.yallmo.model.AgentId.value)),
              onChange.mapToValue --> (value => voice.selectAgent(fmgp.yallmo.model.AgentId.from(value).toOption))
            )
          ),
          div(
            cls := "live-voice-preview",
            tabIndex := 0,
            child.text <-- state.map(s =>
              if s.preview.nonEmpty then s.preview
              else if s.phase == LiveVoicePhase.Failed then "No finalized text to recover."
              else "Your words will appear here as you speak…"
            )
          ),
          p(
            cls := "live-preview-error",
            role := "alert",
            hidden <-- state.map(_.error.isEmpty),
            child.text <-- state.map(_.error.getOrElse(""))
          ),
          div(
            cls := "live-preview-footer",
            span(
              cls := "muted",
              child.text <-- state.map(s =>
                if s.busy then "Nothing is sent automatically."
                else if s.phase == LiveVoicePhase.Failed then "Finalized text above is available for recovery."
                else "Nothing was sent automatically."
              )
            ),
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
        )
      )
    )
  }
}
