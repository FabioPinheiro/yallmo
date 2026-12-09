package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import com.raquo.laminar.keys.EventProp
import com.raquo.laminar.codecs.StringAsIsCodec
import org.scalajs.dom
import scala.scalajs.js

/** An always-overlay settings drawer. Native modality leaves routed views (including graph details) mounted. Closing
  * presentation never cancels recording or discards application state.
  */
private[webharness] final class SettingsDrawer(open: Var[Boolean], closeNavigation: () => Unit) {
  private var mounted = false
  private var pressedOutside = false
  private def dialog: dom.HTMLDialogElement = panel.ref.asInstanceOf[dom.HTMLDialogElement]
  private def outside(event: dom.PointerEvent): Boolean = {
    val rect = panel.ref.getBoundingClientRect()
    event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom
  }
  private val nativeDismiss =
    js.Dynamic.global.HTMLDialogElement.prototype.hasOwnProperty("closedBy").asInstanceOf[Boolean]
  private val panel: HtmlElement = dialogTag(
    idAttr := "settings-drawer",
    cls := "settings-drawer",
    aria.labelledBy := "settings-title",
    htmlAttr("closedby", StringAsIsCodec) := "any",
    onPointerDown --> { event =>
      val backdrop = outside(event)
      // Do not let a backdrop gesture move focus into the page after native dismissal.
      // Firefox touch otherwise restores the invoker, then focuses the underlying main.
      if backdrop then event.preventDefault()
      if !nativeDismiss then pressedOutside = backdrop
    },
    onPointerCancel --> (_ => pressedOutside = false),
    onPointerUp --> { event =>
      if !nativeDismiss && pressedOutside && outside(event) then close()
      pressedOutside = false
    },
    new EventProp[dom.Event]("close") --> { _ =>
      // A stale queued close event must not undo a subsequent reopen.
      if !dialog.open then open.set(false)
    },
    open.signal --> { expanded =>
      if mounted then
        if expanded && !dialog.open then {
          closeNavigation()
          pressedOutside = false
          dialog.showModal()
          panel.ref.scrollTop = 0
        } else if !expanded && dialog.open then dialog.close()
    },
    onMountCallback(_ => mounted = true),
    onUnmountCallback { _ => mounted = false; if dialog.open then dialog.close() }
  )

  def show(): Unit = open.set(true)
  def close(): Unit = open.set(false)

  /** Keyboard commands reveal their settings target before focusing it. */
  def reveal(selector: String): Unit = {
    show()
    val _ = dom.window.requestAnimationFrame(_ => if mounted && dialog.open then WebKeyboard.focus(selector))
  }

  def trigger(): HtmlElement = button(
    typ := "button",
    idAttr := "open-settings",
    cls := "settings-trigger",
    aria.label := "Open controls and settings",
    aria.controls := "settings-drawer",
    aria.expanded <-- open.signal,
    title := "Controls & settings",
    span(aria.hidden := true, "⚙"),
    span(cls := "settings-trigger-label", "Settings"),
    onClick --> { event =>
      // Touch activation need not focus buttons (notably Firefox/Safari). Make the
      // invoker explicit before showModal so native focus restoration returns here.
      event.currentTarget.asInstanceOf[dom.HTMLElement].focus(new dom.FocusOptions { preventScroll = true })
      show()
    }
  )

  def view(content: Seq[HtmlElement]): HtmlElement = {
    panel.amend(
      MobileViewport.watch(panel, List(panel))(_ => ()),
      div(
        cls := "settings-heading",
        h1(idAttr := "settings-title", "Controls & settings"),
        button(
          typ := "button",
          cls := "settings-close",
          aria.label := "Close settings",
          autoFocus := true,
          "✕",
          onClick --> (_ => close())
        )
      ),
      content
    )
  }
}
