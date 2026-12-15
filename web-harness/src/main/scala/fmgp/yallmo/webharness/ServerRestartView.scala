package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import org.scalajs.dom

/** Native modal confirmation; ordinary controls remain outside the modal's focus scope. */
private[webharness] final class ServerRestartView(model: ServerRestartModel) {
  import ServerRestartPhase.*

  val controls: HtmlElement = sectionTag(
    cls := "settings-section server-restart",
    hidden <-- model.available.signal
      .combineWith(model.phase.signal)
      .map((available, phase) => !available && phase == Idle),
    h2("Development"),
    button(
      typ := "button",
      idAttr := "server-restart",
      "Rebuild & restart",
      disabled <-- model.available.signal
        .combineWith(model.phase.signal)
        .map((available, phase) => !available || (phase != Idle && phase != Confirming)),
      onClick --> (_ => model.begin())
    ),
    p(
      role := "status",
      aria.live := "polite",
      hidden <-- model.phase.signal.map(phase => phase == Idle || phase == Confirming),
      child.text <-- model.phase.signal.map {
        case Requesting => "Requesting rebuild and restart… Do not submit another restart."
        case Waiting    => "Rebuilding and restarting… This page will reload for sign-in when the server returns."
        case Uncertain  =>
          "Restart acknowledgment was lost or could not be confirmed. Checking for the server to return; no request will be resent."
        case Failed =>
          "Restart was not permitted. No request was retried. Reload the page to refresh available controls."
        case TimedOut =>
          "The server has not returned within 20 minutes. Inspect journalctl --user -u yallmo-dev.service, then reload this page. No restart was retried."
        case _ => ""
      }
    )
  )

  val confirmation: HtmlElement = {
    val card = dialogTag(cls := "server-restart-dialog", aria.label := "Rebuild and restart Yallmo?")
    val dialog = card.ref.asInstanceOf[dom.HTMLDialogElement]
    card.amend(
      h1("Rebuild and restart Yallmo?"),
      p(
        "This stops Yallmo for every connected user, interrupts active work, and rebuilds the frontend. You will need to sign in again. Save any unsent drafts before continuing."
      ),
      div(
        cls := "server-restart-actions",
        button(typ := "button", "Cancel", autoFocus := true, onClick --> (_ => dialog.close())),
        button(
          typ := "button",
          "Rebuild & restart",
          disabled <-- model.available.signal.map(!_),
          onClick --> { _ =>
            if dialog.open then {
              model.confirm()
              dialog.close()
            }
          }
        )
      ),
      new EventProp[dom.Event]("close") --> (_ => model.cancelConfirmation()),
      model.phase.signal --> { phase =>
        if phase == Confirming && !dialog.open then dialog.showModal()
        else if phase != Confirming && dialog.open then dialog.close()
      },
      onUnmountCallback(_ => dialog.close())
    )
  }
}
