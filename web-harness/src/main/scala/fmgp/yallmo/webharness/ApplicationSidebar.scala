package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import scala.scalajs.js

/** Desktop navigation becomes a light-dismissible, viewport-height drawer on phones. The application owns
  * selection/open state; this component owns only browser presentation and focus.
  */
private[webharness] object ApplicationSidebar {
  def apply(open: Var[Boolean], content: HtmlElement, topHidden: Boolean => Unit): HtmlElement = {
    val mobile = Var(false)
    val barVisible = Var(true)
    var mounted = false
    val media = dom.window.matchMedia("(max-width: 700px)")

    def close(): Unit = open.set(false)
    val bar = button(
      typ := "button",
      cls := "sidebar-bar",
      span("YALLMO"),
      aria.label := "Open navigation and conversations",
      aria.expanded <-- open.signal,
      aria.controls := "sidebar-content",
      onClick --> (_ => open.set(true))
    )
    val floating = button(
      typ := "button",
      cls := "sidebar-floating-toggle",
      span(aria.hidden := true, "☰"),
      aria.label := "Open navigation and conversations",
      aria.expanded <-- open.signal,
      aria.controls := "sidebar-content",
      hidden <-- mobile.signal.combineWith(barVisible.signal, open.signal).map { (phone, visible, expanded) =>
        !phone || visible || expanded
      },
      onClick --> (_ => open.set(true))
    )
    val closeButton = button(
      typ := "button",
      cls := "sidebar-close",
      span("YALLMO"),
      aria.label := "YALLMO — Close navigation and conversations",
      aria.controls := "sidebar-content",
      aria.expanded <-- open.signal,
      onClick --> (_ => close())
    )
    val panel = div(
      idAttr := "sidebar-content",
      cls := "sidebar-content",
      closeButton,
      content,
      onKeyDown --> { event =>
        if mobile.now() && open.now() then {
          if event.key == "Escape" then {
            event.preventDefault()
            event.stopPropagation()
            close()
          } else if event.key == "Tab" then {
            // Popovers are not modal by themselves. Keep keyboard focus in this drawer,
            // alongside making the rest of the application inert while it is open.
            val controls = panelControls(event.currentTarget.asInstanceOf[dom.HTMLElement])
            if controls.nonEmpty then {
              val first = controls.head
              val last = controls.last
              if event.shiftKey && dom.document.activeElement == first then {
                event.preventDefault()
                last.focus()
              } else if !event.shiftKey && dom.document.activeElement == last then {
                event.preventDefault()
                first.focus()
              }
            }
          }
        }
      }
    )

    def setBackgroundInert(value: Boolean): Unit = {
      val root = panel.ref.closest(".app")
      if root != null then {
        val elements = root.querySelectorAll(".main-column, .skip-link, .sidebar-brand")
        (0 until elements.length).foreach { index =>
          val element = elements(index).asInstanceOf[dom.HTMLElement]
          if value then element.setAttribute("inert", "") else element.removeAttribute("inert")
        }
      }
    }
    def restoreFocus(): Unit = {
      val trigger = if barVisible.now() then bar else floating
      trigger.ref.focus(new dom.FocusOptions { preventScroll = true })
    }
    val popover = panel.ref.asInstanceOf[BrowserPopover]
    def syncOpen(expanded: Boolean): Unit = if mounted && mobile.now() then {
      val showing = panel.ref.matches(":popover-open")
      if expanded && !showing then {
        popover.showPopover()
        panel.ref.setAttribute("aria-modal", "true")
        setBackgroundInert(true)
        panel.ref.scrollTop = 0
        closeButton.ref.focus(new dom.FocusOptions { preventScroll = true })
      } else if !expanded && showing then {
        popover.hidePopover()
        panel.ref.removeAttribute("aria-modal")
        setBackgroundInert(false)
        restoreFocus()
      }
    }
    val toggled: js.Function1[dom.Event, Unit] = _ => {
      // Native light dismiss also covers taps outside on Safari; no document click interception.
      if mounted && mobile.now() && !panel.ref.matches(":popover-open") then {
        panel.ref.removeAttribute("aria-modal")
        setBackgroundInert(false)
        close()
        restoreFocus()
      }
    }
    def syncMedia(): Unit = {
      close()
      setBackgroundInert(false)
      panel.ref.removeAttribute("aria-modal")
      if panel.ref.matches(":popover-open") then popover.hidePopover()
      mobile.set(media.matches)
      if media.matches then {
        panel.ref.setAttribute("popover", "auto")
        panel.ref.setAttribute("role", "dialog")
        panel.ref.setAttribute("aria-label", "Navigation and conversations")
      } else {
        panel.ref.removeAttribute("popover")
        panel.ref.removeAttribute("role")
        panel.ref.removeAttribute("aria-label")
      }
    }
    val resized: js.Function1[dom.Event, Unit] = _ => syncMedia()
    asideTag(
      cls := "app-sidebar",
      div(cls := "sidebar-brand", h1("YALLMO"), bar),
      floating,
      panel,
      MobileViewport.watch(bar, List(floating, panel)) { offscreen =>
        barVisible.set(!offscreen)
        topHidden(offscreen)
      },
      onMountCallback { _ =>
        mounted = true
        syncMedia()
        panel.ref.addEventListener("toggle", toggled)
        media.addEventListener("change", resized)
      },
      open.signal --> syncOpen,
      onUnmountCallback { _ =>
        mounted = false
        media.removeEventListener("change", resized)
        panel.ref.removeEventListener("toggle", toggled)
        setBackgroundInert(false)
      }
    )
  }

  @js.native
  private trait BrowserPopover extends js.Object {
    def showPopover(): Unit = js.native
    def hidePopover(): Unit = js.native
  }

  private def panelControls(panel: dom.HTMLElement): List[dom.HTMLElement] = {
    val elements = panel.querySelectorAll("a[href], button, input, select, textarea, [tabindex]")
    (0 until elements.length)
      .map(index => elements(index).asInstanceOf[dom.HTMLElement])
      .filter { element =>
        element.tabIndex >= 0 && !element.hasAttribute("disabled") && element.getClientRects().length > 0
      }
      .toList
  }
}
