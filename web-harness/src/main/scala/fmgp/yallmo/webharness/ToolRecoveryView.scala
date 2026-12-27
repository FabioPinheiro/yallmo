package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import com.raquo.laminar.keys.EventProp
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import org.scalajs.dom
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/** Session-bound controls shared by Chat and the Graph session inspector. A bare message is not a session selection. */
private[webharness] final class ToolRecoveryView(
    model: ChatModel,
    getMessage: MessageId => Future[MessageSnapshot],
    available: Signal[Boolean] = Val(true)
) {
  private val state = model.state.signal
  private val eligible = state
    .combineWith(available)
    .map { (s, enabled) =>
      if enabled then s.rewind.map(point => s.active -> point) else None
    }
    .distinct
  private val missing = state
    .map(_.toolRecovery)
    .distinct
    .map {
      case Some(r: ToolRecovery.Rewind)  => r.missing
      case Some(r: ToolRecovery.NoPoint) => r.missing
      case _                             => Nil
    }
    .map(_.map(_.messageId).toSet)
    .distinct

  // Do not bury either the warning or the action inside a closed compact group.
  val marked = missing.combineWith(eligible).map { (ids, point) => ids ++ point.map(_._2.visibleMessage) }.distinct

  def controls(message: MessageSnapshot): Modifier[HtmlElement] = Seq(
    child <-- missing.map(_.contains(message.id)).distinct.map { unmatched =>
      if unmatched then strong(cls := "tool-missing", "No result recorded — command may have run") else emptyNode
    },
    child <-- eligible.map(_.filter(_._2.visibleMessage == message.id)).distinct.map {
      case None               => emptyNode
      case Some((key, point)) =>
        val open = Var(false)
        span(
          button(
            typ := "button",
            cls := "tool-rewind",
            "Recover from here…",
            onClick.mapTo(true) --> open.writer
          ),
          child <-- open.signal.distinct.map { show =>
            val s = model.state.now()
            if show && s.active == key && s.rewind.contains(point) then
              s.current.snapshot.fold[HtmlElement](span())(snapshot => dialog(snapshot, point, () => open.set(false)))
            else emptyNode
          }
        )
    }
  )

  /** Stay in the session inspector: a graph message alone could belong to several different sessions. */
  def continueAfterMove(): HtmlElement = {
    val action = state
      .combineWith(available)
      .map { (s, enabled) =>
        s.current.recoveredHead.filter(_ => enabled && s.canGenerate).flatMap { head =>
          s.generationActions.values.find(a => a.head == head && a.mode == TurnGenerate.Mode.Continue)
        }
      }
      .distinct
    val requested = Var(Option.empty[ChatGeneration])
    div(
      child <-- action.map {
        case None    => emptyNode
        case Some(a) => button(typ := "button", a.label, onClick.mapTo(Some(a)) --> requested.writer)
      },
      child <-- requested.signal.map {
        case None    => emptyNode
        case Some(a) =>
          ChatView.generationDialog(model, a, action.map(_.contains(a)), () => requested.set(None))(
            model.generate(a, _)
          )
      }
    )
  }

  private def preview(message: MessageSnapshot, target: Boolean = false): HtmlElement = {
    def excerpt(text: String): String = if text.length <= 180 then text else text.take(180) + "…"
    val label = message.role match {
      case "user"              => "User prompt"
      case "workspace_changed" => "Hidden workspace record"
      case other               => other.replace('_', ' ') + message.toolName.fold("")(name => s" · ${name.value}")
    }
    span(
      if message.role == "user" then strong(label) else span(label),
      " — ",
      if message.role == "workspace_changed" then code(MessageId.value(message.id))
      else
        message.content match {
          case Some(text)                               => span(excerpt(text))
          case None if message.role == "user" || target =>
            span(
              child.text <-- EventStream
                .fromFuture(
                  getMessage(message.id)
                    .map(m => excerpt(m.content.getOrElse("")))
                    .recover { case _ => "Preview unavailable" }
                )
                .startWith("Loading preview…")
            )
          case None => span(MessageText.formatTimestamp(message.timestamp))
        }
    )
  }

  private def dialog(snapshot: SessionSnapshot, point: ToolRecovery.Rewind, dismiss: () => Unit): HtmlElement = {
    val excluded = snapshot.messages.dropWhile(_.id != point.targetHead).drop(1)
    val heading = "rewind-" + MessageId.value(point.visibleMessage)
    val card = dialogTag(cls := "tool-review", aria.labelledBy := heading)
    val modal = card.ref.asInstanceOf[dom.HTMLDialogElement]
    card.amend(
      onKeyDown --> (_.stopPropagation()),
      h1(idAttr := heading, "Move conversation back?"),
      p("Recovery point: ", snapshot.messages.find(_.id == point.visibleMessage).map(m => preview(m, target = true))),
      if point.visibleMessage != point.targetHead then p("Keeps the following hidden workspace selection.")
      else emptyNode,
      code("Target: ", MessageId.value(point.targetHead)),
      p(
        s"${point.excludedCount} later records will leave the active conversation. They remain stored on the old branch."
      ),
      ol(
        tabIndex := 0,
        aria.label := "Excluded messages",
        excluded.map { m =>
          li(
            preview(m),
            point.missing.find(_.messageId == m.id).map(call => strong(s" · ${call.name.value}: no result recorded"))
          )
        }
      ),
      p(
        cls := "tool-missing",
        "The tool may have run. Moving back does not undo external changes, including changes by other tools."
      ),
      p(
        "Nothing will run automatically. Check external state before continuing. Continue starts fresh inference and may request similar tools."
      ),
      div(
        cls := "composer-actions",
        button(typ := "button", autoFocus := true, "Cancel", onClick --> (_ => modal.close())),
        button(
          typ := "button",
          "Move back",
          disabled := excluded.size != point.excludedCount,
          onClick --> { _ =>
            if modal.open then {
              modal.close()
              model.confirmRewind(snapshot.id, point)
            }
          }
        )
      ),
      new EventProp[dom.Event]("close") --> (_ => dismiss()),
      onMountCallback(_ => modal.showModal()),
      onUnmountCallback(_ => modal.close())
    )
  }
}
