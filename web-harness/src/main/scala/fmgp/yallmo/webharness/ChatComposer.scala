package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import scala.scalajs.js

private[webharness] object ChatComposer {
  lazy val media = dom.window.matchMedia("(max-width: 700px)")
}

/** Chat-only sizing. Keep the same textarea mounted so selection, dictation and the software keyboard survive resizing.
  */
private[webharness] final class ChatComposer(row: dom.HTMLElement, input: dom.HTMLTextAreaElement) {
  import ChatComposer.media
  private val mobile = Var(media.matches)
  private val usage = UiSettings.mobileUsage
  private val nativeAutoFit = dom.CSS.supports("field-sizing", "content")
  private val changed: js.Function1[dom.Event, Unit] = _ => {
    reset()
    mobile.set(media.matches)
  }
  private def minHeight: Double =
    dom.window.getComputedStyle(input).minHeight.stripSuffix("px").toDoubleOption.getOrElse(48.0)
  val initialRows = mobile.signal.map(if _ then 1 else 3)
  val hideUsage = mobile.signal.combineWith(usage.signal).map((small, show) => small && !show)
  val hint = mobile.signal.map { small =>
    if small then "Write a message…" else "Write a message… (Enter to send · Shift+Enter for newline)"
  }

  // Measure only in older browsers, after Laminar has updated the draft (including voice insertions).
  private def fit(): Unit = if !nativeAutoFit && row.style.getPropertyValue("--chat-input-height").isEmpty then {
    row.style.setProperty("--chat-auto-height", s"${minHeight}px")
    val height = input.scrollHeight + input.offsetHeight - input.clientHeight
    row.style.setProperty("--chat-auto-height", s"${height}px")
  }

  def autoFit(draft: Signal[String]): Seq[Modifier[HtmlElement]] =
    if nativeAutoFit then Nil
    else Seq(draft.combineWith(mobile.signal) --> (_ => fit()), windowEvents(_.onResize) --> (_ => fit()))

  private case class Drag(pointer: Double, x: Double, y: Double, height: Double)
  private var drag = Option.empty[Drag]
  private var moved = false
  private val expanded = Var(false)
  val isExpanded = expanded.signal
  private def resize(height: Double): Unit = {
    val minimum = minHeight
    row.style.setProperty("--chat-input-height", s"${height.max(minimum)}px")
    expanded.set(height > minimum)
  }
  def reset(): Unit = {
    row.style.removeProperty("--chat-input-height")
    drag = None
    expanded.set(false)
    fit()
  }

  private def activateGrip(): Unit =
    if mobile.now() then usage.update(!_)
    else if expanded.now() then resize(minHeight)
    else resize(dom.window.innerHeight.toDouble)

  val grip: HtmlElement = button(
    typ := "button",
    cls := "composer-grip",
    onMountCallback { _ => media.addEventListener("change", changed); mobile.set(media.matches) },
    onUnmountCallback(_ => media.removeEventListener("change", changed)),
    aria.controls <-- mobile.signal.map(if _ then "chat-usage" else "chat-composer"),
    aria.expanded <-- mobile.signal
      .combineWith(usage.signal, expanded.signal)
      .map((small, show, large) => if small then show else large),
    aria.label <-- mobile.signal.combineWith(expanded.signal).map { (small, large) =>
      if small then "Token usage" else if large then "Collapse message box" else "Expand message box"
    },
    title <-- mobile.signal.map { small =>
      if small then "Swipe up to show token usage, down to hide, or tap to toggle"
      else "Drag or use ↑ and ↓ to resize the message box"
    },
    onPointerDown --> { event =>
      if event.isPrimary && event.button == 0 then {
        event.preventDefault()
        moved = false
        drag = Some(Drag(event.pointerId, event.clientX, event.clientY, input.getBoundingClientRect().height))
        event.currentTarget.asInstanceOf[dom.HTMLElement].setPointerCapture(event.pointerId)
      }
    },
    onPointerMove --> { event =>
      drag.filter(_.pointer == event.pointerId).foreach { start =>
        val delta = start.y - event.clientY
        val horizontal = (start.x - event.clientX).abs
        val small = mobile.now()
        moved = moved || delta.abs >= 4 || (small && horizontal >= 4)
        if moved && (!small || delta.abs >= horizontal) then resize(start.height + delta)
      }
    },
    // Touch browsers can suppress the click immediately following a drag. Use pointerup
    // for pointer taps and keep native click activation for keyboard and assistive tech.
    onPointerUp --> { event =>
      drag.filter(_.pointer == event.pointerId).foreach { start =>
        val delta = start.y - event.clientY
        // Change footer height only after the swipe so the grip follows the finger while resizing.
        if mobile.now() && delta.abs >= 24 && delta.abs > (start.x - event.clientX).abs then usage.set(delta > 0)
        else if !moved then activateGrip()
      }
    },
    lostPointerCapture --> { event =>
      if drag.exists(_.pointer == event.pointerId) then drag = None
    },
    onClick --> (event => if event.detail == 0 then activateGrip()),
    onKeyDown --> { event =>
      if event.key == "ArrowUp" || event.key == "ArrowDown" then {
        event.preventDefault()
        resize(input.getBoundingClientRect().height + (if event.key == "ArrowUp" then 24 else -24))
      }
    }
  )

}
