package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.server.protocol.YallmoProtocol.{SessionsCreate, SessionsRename}
import org.scalajs.dom

/** One application-owned native modal shared by Chat forks and Graph message sessions. */
private[webharness] object SessionCreateDialog {
  def apply(model: GraphSessionCreateModel, closeSettings: () => Unit): HtmlElement = {
    val card = dialogTag(cls := "session-create-dialog", aria.labelledBy := "session-create-title")
    val dialog = card.ref.asInstanceOf[dom.HTMLDialogElement]
    val invalid = model.draft.signal.map(_.exists(d => !SessionsCreate.validTitle(d.title)))
    card.amend(
      h1(idAttr := "session-create-title", "Create Session"),
      p("Create a new session at this saved message. The original session and its messages will not change."),
      form(
        onSubmit.preventDefault --> (_ => if dialog.open then model.confirm()),
        label(
          "Session title",
          forId := "session-create-name"
        ),
        input(
          idAttr := "session-create-name",
          typ := "text",
          autoFocus := true,
          required := true,
          maxLength := SessionsRename.MaxTitleLength,
          aria.describedBy := "session-create-validation",
          aria.invalid <-- invalid.map(_.toString),
          value <-- model.draft.signal.map(_.fold("")(_.title)),
          onInput.mapToValue --> model.changeTitle
        ),
        p(
          idAttr := "session-create-validation",
          cls := "error",
          hidden <-- invalid.map(!_),
          s"Use a nonblank single-line title of at most ${SessionsRename.MaxTitleLength} characters."
        ),
        div(
          cls := "session-create-actions",
          button(typ := "button", "Cancel", onClick --> (_ => dialog.close())),
          button(
            typ := "submit",
            "Create Session",
            disabled <-- model.draft.signal.combineWith(model.enabled.signal, model.attempts.signal).map {
              case (draft, _, _) => draft.forall(d => !model.canCreate(d.head) || !SessionsCreate.validTitle(d.title))
            }
          )
        )
      ),
      new EventProp[dom.Event]("close") --> (_ => if !dialog.open then model.cancel()),
      model.draft.signal --> { draft =>
        if draft.nonEmpty && !dialog.open then {
          // Dismiss a mobile settings popover first so its focus restoration cannot compete with the modal.
          closeSettings()
          val _ = dom.window.requestAnimationFrame { _ =>
            if card.ref.isConnected && model.draft.now().nonEmpty && !dialog.open then dialog.showModal()
          }
        } else if draft.isEmpty && dialog.open then dialog.close()
      },
      onUnmountCallback(_ => dialog.close())
    )
  }
}
