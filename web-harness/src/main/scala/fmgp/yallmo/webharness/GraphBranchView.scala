package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.AgentId

private[webharness] object GraphBranchView {
  def apply(model: GraphBranchModel, agent: Signal[Option[AgentId]], busy: Signal[Boolean]): HtmlElement = {
    val blocked = model.state.signal.combineWith(agent, busy).map(_ => model.blockedReason)
    div(
      cls := "composer graph-composer",
      hidden <-- model.state.signal.map(s =>
        s.parent.isEmpty && s.pending.isEmpty && !s.reviewRequired && s.notice.isEmpty
      ),
      textArea(
        idAttr := "graph-composer",
        aria.label := "Reply message",
        placeholder := "Message…",
        rows := 3,
        value <-- model.state.signal.map(_.draft),
        onInput.mapToValue --> model.draft,
        ChatView.sendOnEnter(() => model.send())
      ),
      div(
        cls := "composer-actions",
        div(
          cls := "composer-buttons",
          button(
            typ := "button",
            "Send reply",
            title <-- blocked.map(_.getOrElse("")),
            disabled <-- blocked.map(_.nonEmpty),
            onClick --> (_ => model.send())
          )
        )
      ),
      p(
        cls := "muted",
        hidden <-- model.state.signal.map(s => s.pending.isEmpty && s.notice.isEmpty),
        span(
          role := "status",
          child.text <-- model.state.signal
            .map(s => s.pending.fold(s.notice)(turn => TurnProgress.working(turn.agent)))
            .distinct
        ),
        child <-- model.state.signal
          .map(s => s.pending.filter(turn => s.parent.contains(turn.parent)).map(_.startedAtNanos))
          .distinct
          .map(TurnProgress.optionalTimer)
      ),
      button(
        typ := "button",
        "I reviewed saved messages; allow a new submission",
        hidden <-- model.state.signal.map(!_.reviewRequired),
        onClick --> (_ => model.reviewed())
      )
    )
  }
}
