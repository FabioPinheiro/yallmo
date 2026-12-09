package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import scala.scalajs.js
import scala.language.adhocExtensions

/** Mount-owned visual-viewport tracking shared by mobile navigation and toolbar actions. Positioned elements inherit
  * viewport CSS variables; the callback reports a mobile anchor that is not fully visible. Keyboard panning is
  * independent of document scrolling. Window bounds are the fallback on older browsers.
  */
private[webharness] object MobileViewport {
  def watch(anchor: HtmlElement, positioned: List[HtmlElement])(
      offscreen: Boolean => Unit
  ): Seq[Modifier[HtmlElement]] = {
    val viewport = dom.window.asInstanceOf[BrowserViewportWindow].visualViewport.toOption.flatMap(Option(_))
    val media = dom.window.matchMedia("(max-width: 700px)")
    var mounted = false
    var observer = Option.empty[dom.IntersectionObserver]
    def sync(): Unit = if mounted then {
      val top = viewport.fold(0.0)(_.offsetTop)
      val left = viewport.fold(0.0)(_.offsetLeft)
      val width = viewport.fold(dom.window.innerWidth.toDouble)(_.width)
      val height = viewport.fold(dom.window.innerHeight.toDouble)(_.height)
      positioned.foreach { element =>
        element.ref.style.setProperty("--mobile-viewport-top", s"${top}px")
        element.ref.style.setProperty("--mobile-viewport-left", s"${left}px")
        element.ref.style.setProperty("--mobile-viewport-width", s"${width}px")
        element.ref.style.setProperty("--mobile-viewport-height", s"${height}px")
      }
      val rect = anchor.ref.getBoundingClientRect()
      val visible = rect.top >= top && rect.bottom <= top + height && rect.left >= left && rect.right <= left + width
      // Hidden/unavailable actions have no anchor box and must not reserve a floating slot.
      offscreen(media.matches && rect.width > 0 && rect.height > 0 && !visible)
    }
    val changed: js.Function1[dom.Event, Unit] = _ => sync()
    Seq(
      onMountCallback { _ =>
        mounted = true
        viewport.foreach { visible =>
          visible.addEventListener("resize", changed)
          visible.addEventListener("scroll", changed)
        }
        dom.window.addEventListener("resize", changed)
        dom.window.addEventListener("scroll", changed)
        media.addEventListener("change", changed)
        val visibility = new dom.IntersectionObserver(
          (_, _) => sync(),
          new dom.IntersectionObserverInit { threshold = js.Array(0.0, 1.0) }
        )
        visibility.observe(anchor.ref)
        observer = Some(visibility)
        sync()
      },
      onUnmountCallback { _ =>
        mounted = false
        observer.foreach(_.disconnect())
        observer = None
        viewport.foreach { visible =>
          visible.removeEventListener("resize", changed)
          visible.removeEventListener("scroll", changed)
        }
        dom.window.removeEventListener("resize", changed)
        dom.window.removeEventListener("scroll", changed)
        media.removeEventListener("change", changed)
      }
    )
  }
}

// These browser APIs are not yet exposed by the project's Scala.js DOM version.
@js.native
private trait BrowserViewportWindow extends js.Object {
  val visualViewport: js.UndefOr[BrowserVisualViewport] = js.native
}

@js.native
private trait BrowserVisualViewport extends dom.EventTarget {
  val offsetTop: Double = js.native
  val offsetLeft: Double = js.native
  val width: Double = js.native
  val height: Double = js.native
}
