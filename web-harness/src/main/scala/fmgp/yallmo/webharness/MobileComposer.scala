package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import scala.scalajs.js

/** Chat-only sizing. Keep the same textarea mounted so selection, dictation and the software keyboard survive resizing.
  */
private[webharness] final class MobileComposer(row: dom.HTMLElement, input: dom.HTMLTextAreaElement) {
  private val media = dom.window.matchMedia("(max-width: 700px)")
  private val mobile = Var(media.matches)
  private val usage = UiSettings.mobileUsage
  private val changed: js.Function1[dom.Event, Unit] = _ => mobile.set(media.matches)
  def active: Boolean = media.matches
  val initialRows = mobile.signal.map(if _ then 1 else 3)
  val hideUsage = mobile.signal.combineWith(usage.signal).map((small, show) => small && !show)
  val hint = mobile.signal.map { small =>
    if small then "Write a message…" else "Write a message… (Enter to send · Shift+Enter for newline)"
  }

  // Older mobile browsers lack field-sizing. Measure only there, after Laminar has set the
  // draft (including voice insertions), and let the same CSS limits handle overflow.
  def autoFit(draft: Signal[String]): Seq[Modifier[HtmlElement]] =
    if dom.CSS.supports("field-sizing", "content") then Nil
    else {
      def fit(): Unit = if active && row.style.getPropertyValue("--chat-input-height").isEmpty then {
        row.style.setProperty("--chat-auto-height", "48px")
        val height = input.scrollHeight + input.offsetHeight - input.clientHeight
        row.style.setProperty("--chat-auto-height", s"${height}px")
      }
      Seq(
        draft.combineWith(mobile.signal) --> (_ => fit()),
        windowEvents(_.onResize) --> (_ => fit())
      )
    }

  private case class Drag(pointer: Double, y: Double, height: Double)
  private var drag = Option.empty[Drag]
  private var moved = false
  private val expanded = Var(false)
  private def resize(height: Double): Unit = {
    row.style.setProperty("--chat-input-height", s"${height.max(48)}px")
    expanded.set(height > 48)
  }
  def reset(): Unit = {
    row.style.removeProperty("--chat-input-height")
    drag = None
    expanded.set(false)
  }

  private def toggle(): Unit = if expanded.now() then resize(48) else resize(dom.window.innerHeight.toDouble)

  private val grip = button(
    typ := "button",
    cls := "composer-grip",
    aria.controls := "chat-composer",
    aria.label <-- expanded.signal.map(large => if large then "Collapse message box" else "Expand message box"),
    title := "Drag or use ↑ and ↓ to resize the message box",
    onPointerDown --> { event =>
      if event.isPrimary && event.button == 0 then {
        event.preventDefault()
        moved = false
        drag = Some(Drag(event.pointerId, event.clientY, input.getBoundingClientRect().height))
        event.currentTarget.asInstanceOf[dom.HTMLElement].setPointerCapture(event.pointerId)
      }
    },
    onPointerMove --> { event =>
      drag.filter(_.pointer == event.pointerId).foreach { start =>
        val delta = start.y - event.clientY
        if moved || delta.abs >= 4 then {
          moved = true
          resize(start.height + delta)
        }
      }
    },
    // Touch browsers can suppress the click immediately following a drag. Use pointerup
    // for pointer taps and keep native click activation for keyboard and assistive tech.
    onPointerUp --> { event =>
      if drag.exists(_.pointer == event.pointerId) && !moved then toggle()
    },
    lostPointerCapture --> { event =>
      if drag.exists(_.pointer == event.pointerId) then drag = None
    },
    onClick --> (event => if event.detail == 0 then toggle()),
    onKeyDown --> { event =>
      if event.key == "ArrowUp" || event.key == "ArrowDown" then {
        event.preventDefault()
        resize(input.getBoundingClientRect().height + (if event.key == "ArrowUp" then 24 else -24))
      }
    }
  )

  val controls: HtmlElement = div(
    cls := "composer-tools",
    onMountCallback { _ => media.addEventListener("change", changed); mobile.set(media.matches) },
    onUnmountCallback(_ => media.removeEventListener("change", changed)),
    grip,
    button(
      typ := "button",
      cls := "composer-usage",
      aria.controls := "chat-usage",
      aria.expanded <-- usage.signal,
      aria.label := "Token usage",
      title := "Token usage",
      span(aria.hidden := true, "ⓘ"),
      onMouseDown.preventDefault --> (_ => ()),
      onClick --> (_ => usage.update(!_))
    )
  )
}
