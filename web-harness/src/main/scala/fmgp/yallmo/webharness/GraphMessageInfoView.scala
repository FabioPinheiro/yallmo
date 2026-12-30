package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.{children as childNodes, *}
import com.raquo.laminar.codecs.StringAsIsCodec
import com.raquo.laminar.keys.HtmlAttr
import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.{MessageSnapshot, TurnGenerate}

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
      confirmed: Signal[Boolean],
      chat: ChatModel,
      generationActions: Signal[List[ChatGeneration]],
      headDrafts: Signal[Map[SessionId, GraphSessionHeadDraft]]
  ): HtmlElement = {
    // Navigation resumes the selected Chat feed synchronously, outside the reactive click transaction.
    var followDestination = Option(navigateSession)
    val requested = Var(Option.empty[ChatGeneration])
    val source = Var("")
    val choices = generationActions
      .combineWith(chat.state.signal)
      .map { (actions, state) =>
        if state.enabled && state.generationEnabled then actions else Nil
      }
      .distinct
    val selected = choices
      .combineWith(source.signal)
      .map {
        case (List(only), _) => Some(only)
        case (actions, id)   => actions.find(_.source.value == id)
      }
      .distinct
    val available = selected
      .combineWith(chat.state.signal, busy, creations.attempts.signal, headDrafts)
      .map { (action, state, busy, creations, heads) =>
        action.filter(a =>
          !busy && state.canGenerateFromGraph(a) && !creations.values.exists(_.saving) &&
            !heads.values.exists(_.saving) && !heads.get(a.source).exists(_.needsRefresh)
        )
      }
      .distinct
    div(
      cls := "graph-message-info",
      onUnmountCallback(_ => followDestination = None),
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
        dd(message.blobIds.size.toString),
        childNodes <-- choices.map {
          case Nil        => Nil
          case List(only) => List(dt("Source session"), dd(code(only.source.value)))
          case actions    =>
            List(
              dt("Source session"),
              dd(
                select(
                  aria.label := "Source session",
                  option(value := "", "Choose a session"),
                  actions.map(a => option(value := a.source.value, a.source.value)),
                  value <-- source.signal,
                  onChange.mapToValue --> source.writer
                )
              )
            )
        }
      ),
      child <-- requested.signal.map {
        case None         => emptyNode
        case Some(action) =>
          ChatView.generationDialog(chat, action, available.map(_.contains(action)), () => requested.set(None)) {
            agent =>
              chat.generateFromGraph(action, agent, id => followDestination.foreach(_(id)))
          }
      },
      div(
        cls := "graph-relations-heading",
        h3("Children & Sessions"),
        div(
          cls := "graph-message-actions",
          child <-- choices.map(_.headOption).distinct.map {
            case None         => emptyNode
            case Some(action) =>
              button(
                typ := "button",
                new HtmlAttr("aria-haspopup", StringAsIsCodec) := "dialog",
                title := ChatView.generationCaption(action),
                span(aria.hidden := true, "↻"),
                s" ${action.label}",
                disabled <-- available.map(_.isEmpty),
                onClick.compose(_.withCurrentValueOf(available).map(_._2)) --> requested.writer
              )
          },
          button(
            typ := "button",
            "New Session",
            new HtmlAttr("aria-haspopup", StringAsIsCodec) := "dialog",
            disabled <-- creations.enabled.signal
              .combineWith(creations.attempts.signal, busy, confirmed)
              .map { (enabled, attempts, busy, confirmed) =>
                !enabled || busy || !confirmed || attempts.values.exists(_.saving) ||
                attempts.get(message.id).exists(_.reviewRequired)
              },
            onClick --> (_ => creations.begin(message.id))
          )
        )
      ),
      child <-- selected
        .combineWith(chat.state.signal)
        .map { (choice, state) =>
          val pending = state.pending.values.find(turn =>
            turn.graphDestination.nonEmpty && (turn.request match {
              case request: TurnGenerate.Params =>
                choice.forall(_.source == request.source) && (request.mode match {
                  case TurnGenerate.Mode.Continue             => request.expectedHead == message.id
                  case TurnGenerate.Mode.Regenerate(answerId) => answerId == message.id
                })
              case _ => false
            })
          )
          val notice = pending
            .map { turn =>
              if turn.recovering then "Checking the original turn’s status; no request will be replayed."
              else s"${TurnProgress.working(turn.agent)} from session ${turn.conversation}"
            }
            .orElse(
              choice
                .filter(a => state.running.contains(a.source.value))
                .map(a => s"Session ${a.source.value} is running on the server.")
            )
            .orElse(Option.when(state.activitySupported && !state.activityReady)(if state.activityError.nonEmpty then
              state.activityError
            else "Synchronizing server activity…"))
            .orElse(choice.flatMap(a => state.conversations.get(a.source.value)).filter(_.reviewRequired).map(_.notice))
          (notice, pending.map(_.startedAtNanos))
        }
        .distinct
        .map {
          case (Some(notice), started) => p(span(role := "status", notice), TurnProgress.optionalTimer(started))
          case (None, _)               => emptyNode
        },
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
}
