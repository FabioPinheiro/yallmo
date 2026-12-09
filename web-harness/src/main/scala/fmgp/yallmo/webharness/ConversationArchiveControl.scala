package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.server.protocol.YallmoProtocol.SessionState

/** Shared Chat/Graph action adjacent to Reload history. Archiving never navigates away or discards drafts. */
private[webharness] object ConversationArchiveControl {
  def apply(chat: ChatModel, model: ConversationArchiveModel): HtmlElement = {
    val target = chat.state.signal.map(s =>
      Option.unless(s.current.creating)(s.current.snapshot).flatten.map { snapshot =>
        SessionState(
          snapshot.id,
          snapshot.agentIds,
          snapshot.messages.size.toLong,
          snapshot.messages.lastOption.map(_.id),
          snapshot.meta,
          snapshot.info
        )
      }
    )
    val attempt = target.combineWith(model.attempts.signal).map((s, attempts) => s.flatMap(s => attempts.get(s.id)))
    var current = Option.empty[SessionState]
    span(
      cls := "conversation-archive",
      hidden <-- model.enabled.signal.map(!_),
      target --> (value => current = value),
      button(
        typ := "button",
        child.text <-- target.map(s =>
          if s.exists(_.meta.flatMap(_.archivedAt).nonEmpty) then "Unarchive" else "Archive"
        ),
        disabled <-- target.combineWith(attempt).map((s, a) => s.isEmpty || a.exists(a => a.saving || a.needsRefresh)),
        onClick --> (_ => current.foreach(s => model.set(s, s.meta.flatMap(_.archivedAt).isEmpty)))
      ),
      button(
        typ := "button",
        "Reload archive status",
        hidden <-- attempt.map(_.forall(a => !a.needsRefresh)),
        disabled <-- attempt.map(_.exists(_.saving)),
        onClick --> (_ => current.foreach(s => model.refresh(s.id)))
      ),
      span(
        role := "status",
        cls := "error",
        hidden <-- attempt.map(_.forall(_.error.isEmpty)),
        child.text <-- attempt.map(_.fold("")(_.error))
      )
    )
  }
}
