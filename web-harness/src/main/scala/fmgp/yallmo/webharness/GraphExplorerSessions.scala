package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.SessionsPage

private[webharness] object GraphExplorerSessions {
  enum Status {
    case Waiting, Loading, More, Done, Failed, Unavailable
  }

  final case class State(
      rows: Vector[SessionsPage.Pointer] = Vector.empty,
      selected: Option[SessionId] = None,
      status: Status = Status.Waiting
  )
}

private[webharness] final class GraphExplorerSessions(closeSidebar: () => Unit) {
  import GraphExplorerSessions.*

  val state = Var(State())
  val more = new EventBus[Unit]
  val select = new EventBus[SessionId]

  def view(): HtmlElement = {
    val status = state.signal.map(_.status).distinct
    val notice = state.signal.map { value =>
      value.status match {
        case Status.Waiting                    => "Waiting for Graph Explorer…"
        case Status.Loading                    => "Loading sessions…"
        case Status.Failed                     => "Could not load sessions."
        case Status.Unavailable                => "Sessions are unavailable."
        case Status.Done if value.rows.isEmpty => "No sessions."
        case _                                 => ""
      }
    }.distinct
    div(
      cls := "conversations",
      div(cls := "conversation-heading", h2("Sessions")),
      p(cls := "muted", cls("sr-only") <-- notice.map(_.isEmpty), role := "status", child.text <-- notice),
      ul(
        cls := "session-list conversation-list",
        aria.label := "Sessions",
        children <-- state.signal.map(_.rows).distinct.split(_.id) { (id, _, row) =>
          val current = state.signal.map(_.selected.contains(id)).distinct
          val detail = row.map { pointer =>
            List(Option.when(pointer.archived)("Archived"), Option.when(pointer.head.isEmpty)("Empty"))
              .flatten.mkString(" · ")
          }.distinct
          li(
            button(
              typ := "button",
              cls := "session",
              cls("selected") <-- current,
              aria.current <-- current.map(if _ then "true" else "false"),
              disabled <-- row.map(_.head.isEmpty).distinct,
              title := id.value,
              span(cls := "session-name", child.text <-- row.map(_.title.filter(_.trim.nonEmpty).getOrElse(id.value))),
              span(cls := "muted", hidden <-- detail.map(_.isEmpty), child.text <-- detail),
              onClick --> (_ => { closeSidebar(); select.emit(id) })
            )
          )
        }
      ),
      button(
        typ := "button",
        hidden <-- state.signal.map { value =>
          value.status != Status.More && value.status != Status.Failed &&
          !(value.status == Status.Loading && value.rows.nonEmpty)
        }.distinct,
        disabled <-- status.map(_ == Status.Loading),
        child.text <-- status.map(value => if value == Status.Failed then "Retry sessions" else "More sessions"),
        onClick --> (_ => more.emit(()))
      )
    )
  }
}
