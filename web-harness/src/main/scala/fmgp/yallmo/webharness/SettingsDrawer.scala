package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import com.raquo.laminar.keys.EventProp
import org.scalajs.dom
import scala.scalajs.js

/** Always-visible desktop sidebar; modal mobile popover. The same settings remain mounted across breakpoints,
  * preserving drafts, recording and Graph state. Only the mobile presentation can be dismissed.
  */
private[webharness] final class SettingsDrawer(open: Var[Boolean], closeNavigation: () => Unit) {
  private val media = dom.window.matchMedia("(max-width: 700px)")
  private val mobile = Var(media.matches)
  private var mounted = false
  private var returnFocus = Option.empty[dom.HTMLElement]
  private def popover = panel.ref.asInstanceOf[SettingsPopover]
  private def showing: Boolean = mobile.now() && panel.ref.matches(":popover-open")
  private def backgroundInert(value: Boolean): Unit = {
    val root = panel.ref.closest(".app")
    if root != null then {
      val nodes = root.querySelectorAll(":scope > .main-column, :scope > .app-sidebar, :scope > .skip-link")
      (0 until nodes.length).foreach { index =>
        val element = nodes(index).asInstanceOf[dom.HTMLElement]
        if value then element.setAttribute("inert", "") else element.removeAttribute("inert")
      }
    }
  }
  private def syncOpen(expanded: Boolean): Unit = if mounted && mobile.now() then {
    if expanded && !showing then {
      closeNavigation()
      returnFocus = Option(dom.document.activeElement).collect { case element: dom.HTMLElement => element }
      popover.showPopover()
      panel.ref.setAttribute("aria-modal", "true")
      backgroundInert(true)
      panel.ref.scrollTop = 0
      closeButton.ref.focus(new dom.FocusOptions { preventScroll = true })
    } else if !expanded && showing then {
      popover.hidePopover()
      finishClose()
    }
  }
  private def finishClose(): Unit = {
    panel.ref.removeAttribute("aria-modal")
    backgroundInert(false)
    open.set(false)
    returnFocus.filter(_.isConnected).foreach(_.focus(new dom.FocusOptions { preventScroll = true }))
    returnFocus = None
  }
  private def syncMedia(): Unit = {
    // Remove modality before switching to an ordinary desktop layout column.
    val focusedInside = panel.ref.contains(dom.document.activeElement)
    if showing then popover.hidePopover()
    backgroundInert(false)
    panel.ref.removeAttribute("aria-modal")
    mobile.set(media.matches)
    open.set(false)
    returnFocus = None
    if media.matches then {
      panel.ref.setAttribute("popover", "auto")
      panel.ref.setAttribute("role", "dialog")
      if focusedInside then
        Option(dom.document.getElementById("open-settings")).foreach {
          case element: dom.HTMLElement => element.focus(new dom.FocusOptions { preventScroll = true })
          case _                        => ()
        }
    } else {
      panel.ref.removeAttribute("popover")
      panel.ref.removeAttribute("role")
      if focusedInside then panel.ref.focus(new dom.FocusOptions { preventScroll = true })
    }
  }
  private val resized: js.Function1[dom.Event, Unit] = _ => syncMedia()
  private val closeButton = button(
    typ := "button",
    cls := "settings-close",
    aria.label := "Close settings",
    "✕",
    onClick --> (_ => close())
  )
  private val panel: HtmlElement = div(
    idAttr := "settings-drawer",
    cls := "settings-drawer",
    tabIndex := -1,
    aria.labelledBy := "settings-title",
    new EventProp[dom.Event]("toggle") --> { _ =>
      if mounted && mobile.now() && !showing && panel.ref.hasAttribute("aria-modal") then finishClose()
    },
    onKeyDown --> { event =>
      if showing && !event.defaultPrevented then {
        if event.key == "Escape" then {
          event.preventDefault()
          event.stopPropagation()
          close()
        } else if event.key == "Tab" then {
          val nodes = panel.ref.querySelectorAll("a[href], button, input, select, textarea, [tabindex]")
          val controls = (0 until nodes.length).map(i => nodes(i).asInstanceOf[dom.HTMLElement]).filter { element =>
            element.tabIndex >= 0 && !element.hasAttribute("disabled") && element.getClientRects().length > 0
          }
          if controls.nonEmpty then {
            if event.shiftKey && dom.document.activeElement == controls.head then {
              event.preventDefault(); controls.last.focus()
            } else if !event.shiftKey && dom.document.activeElement == controls.last then {
              event.preventDefault(); controls.head.focus()
            }
          }
        }
      }
    },
    open.signal --> syncOpen,
    onMountCallback { _ =>
      mounted = true
      syncMedia()
      media.addEventListener("change", resized)
    },
    onUnmountCallback { _ =>
      mounted = false
      media.removeEventListener("change", resized)
      if showing then popover.hidePopover()
      backgroundInert(false)
    }
  )

  def show(): Unit = if mobile.now() then open.set(true)
  def close(): Unit = open.set(false)

  /** Keyboard commands reveal their settings target without opening a desktop overlay. */
  def reveal(selector: String): Unit = {
    show()
    val _ =
      dom.window.requestAnimationFrame(_ => if mounted && (!mobile.now() || showing) then WebKeyboard.focus(selector))
  }

  def trigger(): HtmlElement = button(
    typ := "button",
    idAttr := "open-settings",
    cls := "settings-trigger",
    hidden <-- mobile.signal.map(!_),
    aria.label := "Open controls and settings",
    aria.controls := "settings-drawer",
    aria.expanded <-- open.signal,
    title := "Controls & settings",
    span(aria.hidden := true, "⋮"),
    span(cls := "settings-trigger-label", "Settings"),
    onClick --> { event =>
      event.currentTarget.asInstanceOf[dom.HTMLElement].focus(new dom.FocusOptions { preventScroll = true })
      show()
    }
  )

  def view(content: Seq[HtmlElement], pageTitle: Signal[Option[String]], pageControls: HtmlElement): HtmlElement =
    asideTag(
      cls := "settings-host",
      aria.label := "Controls & settings",
      panel.amend(
        MobileViewport.watch(panel, List(panel))(_ => ()),
        div(
          cls := "settings-heading",
          h1(idAttr := "settings-title", child.text <-- pageTitle.map(_.getOrElse("Controls & settings"))),
          closeButton
        ),
        pageControls,
        hr(cls := "settings-page-separator", hidden <-- pageTitle.map(_.isEmpty)),
        h2(cls := "settings-general-title", hidden <-- pageTitle.map(_.isEmpty), "Controls & settings"),
        content
      )
    )
}

@js.native
private trait SettingsPopover extends js.Object {
  def showPopover(): Unit = js.native
  def hidePopover(): Unit = js.native
}
