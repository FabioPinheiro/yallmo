package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot

private[webharness] object GraphSessionInfoView {
  def apply(
      id: String,
      session: Signal[Option[GraphSessionNode]],
      messages: Signal[Map[MessageId, MessageSnapshot]],
      titles: ConversationTitleModel,
      heads: GraphSessionHeadModel,
      busy: Signal[Boolean],
      navigate: MessageId => Unit,
      navigateSession: String => Unit
  ): HtmlElement = {
    val sessionId = SessionId.unsafe(id)
    val draft = heads.drafts.signal.map(_.get(sessionId))
    val unavailable = session.combineWith(heads.enabled.signal, draft, busy).map { (target, enabled, draft, busy) =>
      !enabled || busy || target.forall(_.error.nonEmpty) || draft.exists(_.saving)
    }
    var current = Option.empty[GraphSessionNode]
    div(
      cls := "graph-session-details",
      session --> (value => current = value),
      ConversationTitleEditor(
        titles,
        session.map(
          _.map(s => ConversationTitleTarget(sessionId, s.info.flatMap(_.title), s.meta.fold(0L)(_.revision)))
        ),
        session.map(_.forall(_.error.nonEmpty)),
        headingPrefix = "Session: ",
        emptyTitle = s"Session: $id"
      ),
      dl(
        cls := "graph-session-metadata",
        dt("Session ID"),
        dd(GraphMessageInfoView.identityLink(id, () => navigateSession(id))),
        dt("Current head"),
        dd(child <-- session.map { value =>
          value
            .flatMap(_.head)
            .flatMap(MessageId.from(_).toOption)
            .fold[HtmlElement](
              span(if value.exists(_.error.nonEmpty) then "Unknown" else "(empty)")
            )(head => GraphMessageInfoView.messageLink(head, navigate))
        })
      ),
      p(
        cls := "error",
        hidden <-- session.map(_.flatMap(_.error).isEmpty),
        child.text <-- session.map(_.flatMap(_.error).getOrElse(""))
      ),
      GraphLoadedSkillsView(session.combineWith(messages).map { (value, inventory) =>
        value match {
          case Some(target) if target.error.isEmpty =>
            target.head match {
              case None      => GraphLoadedSkillsView.forHead(None, inventory)
              case Some(raw) =>
                MessageId
                  .from(raw)
                  .fold(_ => (Nil, false), head => GraphLoadedSkillsView.forHead(Some(head), inventory))
            }
          case _ => (Nil, false)
        }
      }),
      div(
        cls := "graph-session-head-editor",
        hidden <-- heads.enabled.signal.map(!_),
        h3("Update session head"),
        select(
          aria.label := "Session head target message",
          disabled <-- unavailable,
          children <-- messages.map { inventory =>
            option(value := "", "Choose a message…") :: inventory.values.toList
              .sortWith { (a, b) =>
                val order = a.timestamp.compareTo(b.timestamp)
                if order != 0 then order > 0 else MessageId.value(a.id) < MessageId.value(b.id)
              }
              .map(message =>
                option(
                  value := MessageId.value(message.id),
                  s"${message.timestamp} · ${message.role} · ${MessageId.value(message.id)}"
                )
              )
          },
          value <-- draft.combineWith(messages).map((draft, _) => draft.fold("")(_.head)),
          onChange.mapToValue --> { head =>
            current
              .filter(_.error.isEmpty)
              .foreach(s => heads.change(sessionId, s.head.flatMap(MessageId.from(_).toOption), head))
          }
        ),
        div(
          cls := "graph-session-head-actions",
          button(
            typ := "button",
            "Update head",
            disabled <-- unavailable.combineWith(draft, messages).map { (blocked, draft, inventory) =>
              blocked || draft.forall(d =>
                d.needsRefresh || MessageId
                  .from(d.head)
                  .toOption
                  .forall(head => d.expectedHead.contains(head) || !inventory.contains(head))
              )
            },
            onClick --> (_ => heads.save(sessionId))
          ),
          button(
            typ := "button",
            "Reload current head",
            hidden <-- draft.map(_.forall(d => !d.needsRefresh)),
            disabled <-- unavailable,
            onClick --> (_ => heads.refresh(sessionId))
          )
        ),
        p(
          role := "status",
          hidden <-- draft.map(_.forall(d => !d.saving && d.notice.isEmpty)),
          child.text <-- draft.map(_.fold("")(d => if d.saving then "Updating…" else d.notice))
        )
      )
    )
  }
}
