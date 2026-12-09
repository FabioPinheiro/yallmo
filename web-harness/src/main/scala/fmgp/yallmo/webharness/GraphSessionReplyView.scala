package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*

/** Session replies use Chat's captured submissions, canonical feed, drafts and recovery; never the branch endpoint. */
private[webharness] object GraphSessionReplyView {
  def apply(model: ChatModel, busy: Signal[Boolean], archives: ConversationArchiveModel): HtmlElement = {
    val state = model.state.signal
    val blocked = state.combineWith(busy).map { (state, busy) =>
      state.sendBlockedReason.orElse(Option.when(busy)("Wait for other work before sending."))
    }
    var externallyBusy = false
    def send(): Unit = if !externallyBusy then model.send()
    div(
      cls := "composer graph-composer",
      busy --> (value => externallyBusy = value),
      textArea(
        idAttr := "graph-composer",
        aria.label := "Reply message",
        rows := 3,
        value <-- state.map(_.current.draft),
        placeholder := "Message…",
        onInput.mapToValue --> model.draft,
        onKeyDown --> { event =>
          if !event.repeat && ChatView.shouldSend(
              event.key,
              event.shiftKey,
              event.ctrlKey,
              event.metaKey,
              event.altKey,
              event.isComposing || event.keyCode == 229
            )
          then {
            event.preventDefault()
            send()
          }
        }
      ),
      div(
        cls := "composer-actions",
        button(
          typ := "button",
          "Send reply",
          title <-- blocked.map(_.getOrElse("")),
          disabled <-- blocked.map(_.nonEmpty),
          onClick --> (_ => send())
        ),
        button(
          typ := "button",
          "Reload history",
          disabled <-- state.map(_.pending.nonEmpty),
          onClick --> (_ => model.reload())
        ),
        ConversationArchiveControl(model, archives)
      ),
      p(
        cls := "muted",
        role := "status",
        child.text <-- state.map { s =>
          if s.currentPending.exists(_.recovering) then "Recovering the original turn; no prompt will be resent…"
          else if s.currentPending.nonEmpty then "Generating…"
          else s.current.notice
        }
      )
    )
  }
}
