package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import scala.scalajs.js.timers.{clearTimeout, setTimeout}

private[webharness] final case class UiNotice(message: String, level: String = "info")

/** Temporary feedback owned by the application; recovery instructions stay in the conversation. */
private[webharness] final class UiNotifications {
  private val events = new EventBus[UiNotice]
  def publish(notice: UiNotice): Unit = events.emit(notice)

  def view(): HtmlElement = {
    val visible = Var(List.empty[(Long, UiNotice)])
    var nextId = 0L
    div(
      cls := "toasts",
      role := "region",
      aria.live := "polite",
      aria.label := "Notifications",
      events.events --> { notice =>
        notice.level match {
          case "error" => dom.console.error(notice.message)
          case "warn"  => dom.console.warn(notice.message)
          case _       => dom.console.info(notice.message)
        }
        nextId += 1
        visible.update(items => (items :+ (nextId -> notice)).takeRight(3))
      },
      children <-- visible.signal.split(_._1) { (id, initial, _) =>
        val messageId = s"toast-message-$id"
        var timer = Option.empty[scala.scalajs.js.timers.SetTimeoutHandle]
        var returnFocus = Option.empty[dom.HTMLElement]
        def dismiss(): Unit = visible.update(_.filterNot(_._1 == id))
        def stopTimer(): Unit = { timer.foreach(clearTimeout); timer = None }
        def startTimer(): Unit = timer = Some(setTimeout(5000)(dismiss()))
        div(
          cls := s"toast toast-${initial._2.level}",
          span(idAttr := messageId, role := "status", initial._2.message),
          button(
            typ := "button",
            cls := "toast-dismiss",
            aria.label := "Dismiss notification",
            aria.describedBy := messageId,
            span(aria.hidden := true, "×"),
            onMouseDown.preventDefault --> (_ => ()), // Keep the composer focused on pointer dismissal.
            onFocus --> { event =>
              stopTimer()
              returnFocus = Option(event.relatedTarget).collect { case element: dom.HTMLElement => element }
            },
            onBlur --> { _ => returnFocus = None; startTimer() },
            onClick --> { _ =>
              returnFocus.filter(_.isConnected).foreach(_.focus(new dom.FocusOptions { preventScroll = true }))
              dismiss()
            }
          ),
          onMountCallback(_ => startTimer()),
          onUnmountCallback(_ => stopTimer())
        )
      }
    )
  }
}
