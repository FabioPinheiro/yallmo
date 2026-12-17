package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import scala.scalajs.js
import scala.scalajs.js.annotation.JSGlobal
import scala.util.control.NonFatal

/** Mount-owned interop in an otherwise empty host. Vite returns sanitized Markdown and asynchronously enhances Mermaid
  * fences as isolated SVG documents. Unmount cancels late updates. A missing bridge falls back to text, never
  * unsanitized HTML.
  */
private[webharness] object MarkdownView {
  @js.native
  @JSGlobal("yallmoMarkdown")
  private object Browser extends js.Object {
    def render(source: String): dom.DocumentFragment = js.native
    def renderBlocks(source: String): dom.DocumentFragment = js.native
    def renderScala(source: String): dom.DocumentFragment = js.native
    def enhance(host: dom.Element): js.Function0[Unit] = js.native
  }

  def apply(source: String): HtmlElement = component(source, fencedOnly = false)

  /** Rewrites only caller-recognized links after sanitization, for catalog-local skill document navigation. */
  def withLinks(source: String, resolve: String => Option[String]): HtmlElement =
    component(source, fencedOnly = false, resolveLink = resolve)

  /** Render code fences but preserve all other tool/log output as literal, whitespace-preserving text. */
  def blocks(source: String): HtmlElement = component(source, fencedOnly = true)

  /** Render source directly: Markdown fences inside Scala strings/comments must remain part of the file. */
  def scalaCode(source: String): HtmlElement = component(source, fencedOnly = false, scalaCode = true)

  private def component(
      source: String,
      fencedOnly: Boolean,
      scalaCode: Boolean = false,
      resolveLink: String => Option[String] = _ => None
  ): HtmlElement = {
    var cancelEnhancement: js.Function0[Unit] = () => ()
    div(
      cls := "markdown-view",
      onMountCallback { context =>
        val host = context.thisNode.ref
        host.textContent = ""
        host.classList.remove("markdown-fallback")
        try {
          val fragment =
            if scalaCode then Browser.renderScala(source)
            else if fencedOnly then Browser.renderBlocks(source)
            else Browser.render(source)
          val anchors = fragment.querySelectorAll("a[href]")
          (0 until anchors.length).foreach { index =>
            val anchor = anchors(index)
            resolveLink(anchor.getAttribute("href")).foreach { href =>
              anchor.setAttribute("href", href)
              anchor.removeAttribute("target")
            }
          }
          val _ = host.appendChild(fragment)
          cancelEnhancement = Browser.enhance(host)
        } catch {
          case NonFatal(_) =>
            host.textContent = source
            host.classList.add("markdown-fallback")
        }
      },
      onUnmountCallback { _ => cancelEnhancement() }
    )
  }
}
