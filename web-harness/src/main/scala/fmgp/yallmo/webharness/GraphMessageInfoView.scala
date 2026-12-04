package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot

private[webharness] object GraphMessageInfoView {

  /** Only direct children, with nanosecond-accurate timestamp ordering and a stable ID tie-breaker. */
  def children(parent: MessageId, inventory: Map[MessageId, MessageSnapshot]): List[MessageSnapshot] =
    inventory.valuesIterator.filter(_.parentId.contains(parent)).toList.sortWith { (a, b) =>
      val order = a.timestamp.compareTo(b.timestamp)
      if order != 0 then order > 0 else MessageId.value(a.id) < MessageId.value(b.id)
    }

  /** Session pointers at this exact message, not sessions whose histories merely contain it. */
  def sessionsAt(head: MessageId, sessions: List[GraphSessionNode]): List[GraphSessionNode] =
    sessions.filter(session => session.error.isEmpty && session.head.contains(MessageId.value(head))).sortBy(_.id)

  def messageLink(id: MessageId, navigate: MessageId => Unit): HtmlElement =
    button(
      typ := "button",
      cls := "graph-message-link",
      code(MessageId.value(id)),
      onClick --> (_ => navigate(id))
    )

  def identityLink(value: String, navigate: () => Unit): HtmlElement =
    a(
      href := ViewRoute.Graph.href,
      cls := "graph-message-link",
      code(value),
      onClick --> { event =>
        if event.button == 0 && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey then {
          event.preventDefault()
          navigate()
        }
      }
    )

  def apply(
      message: MessageSnapshot,
      messages: Signal[Map[MessageId, MessageSnapshot]],
      navigate: MessageId => Unit,
      sessions: Signal[List[GraphSessionNode]],
      navigateSession: String => Unit,
      creations: GraphSessionCreateModel,
      busy: Signal[Boolean],
      confirmed: Signal[Boolean]
  ): HtmlElement =
    div(
      cls := "graph-message-info",
      dl(
        dt("Message ID"),
        dd(identityLink(MessageId.value(message.id), () => navigate(message.id))),
        dt("Parent"),
        dd(message.parentId.fold[HtmlElement](span("(root)"))(id => messageLink(id, navigate))),
        dt("Author"),
        dd(AgentId.value(message.agentId)),
        dt("Role"),
        dd(message.role),
        dt("Timestamp (UTC)"),
        dd(message.timestamp.toString),
        dt("Attachments"),
        dd(message.blobIds.size.toString)
      ),
      div(
        cls := "graph-relations-heading",
        h3("Children & Sessions"),
        button(
          typ := "button",
          "New Session",
          disabled <-- creations.enabled.signal
            .combineWith(creations.attempts.signal, busy, confirmed)
            .map { (enabled, attempts, busy, confirmed) =>
              !enabled || busy || !confirmed || attempts.values.exists(_.saving) ||
              attempts.get(message.id).exists(_.reviewRequired)
            },
          onClick --> (_ => creations.createAt(message.id))
        )
      ),
      child <-- messages.map { inventory =>
        val descendants = children(message.id, inventory)
        if descendants.isEmpty then emptyNode
        else
          ul(
            cls := "graph-message-children",
            descendants.map(child => li(messageLink(child.id, navigate)))
          )
      },
      child <-- sessions.map { inventory =>
        val matches = sessionsAt(message.id, inventory)
        if matches.isEmpty then emptyNode
        else
          ul(
            cls := "graph-message-sessions",
            matches.map(session =>
              li(
                a(
                  href := ViewRoute.Graph.href,
                  SessionPresentation.displayName(session.id, session.info),
                  onClick --> { event =>
                    if event.button == 0 && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey then {
                      event.preventDefault()
                      navigateSession(session.id)
                    }
                  }
                )
              )
            )
          )
      },
      p(
        role := "status",
        hidden <-- creations.attempts.signal.map(_.get(message.id).forall(a => !a.saving && a.notice.isEmpty)),
        child.text <-- creations.attempts.signal
          .map(_.get(message.id).fold("")(a => if a.saving then "Creating session…" else a.notice))
      ),
      button(
        typ := "button",
        "I reviewed sessions; allow another creation",
        hidden <-- creations.attempts.signal.map(_.get(message.id).forall(!_.reviewRequired)),
        onClick --> (_ => creations.reviewed(message.id))
      ),
      GraphLoadedSkillsView(messages.map(GraphLoadedSkillsView.loadedSkills(message, _)))
    )
}
