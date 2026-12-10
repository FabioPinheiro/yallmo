package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*

/** Keeps the real toolbar control mounted once, floating only when the shared page-top signal is active. A measured
  * slot preserves layout while its content floats, avoiding observer feedback loops and lost focus/state.
  */
private[webharness] object FloatingToolbarControl {
  def apply(
      name: String,
      content: HtmlElement,
      topHidden: Signal[Boolean],
      visible: Signal[Boolean] = Val(true)
  ): HtmlElement = {
    val floating = Var(false)
    val action = div(cls := "floating-toolbar-action", content)
    val anchor = div(
      cls <-- floating.signal.map(active => s"floating-toolbar-anchor $name" + (if active then " is-floating" else "")),
      hidden <-- visible.map(!_),
      action
    )
    anchor.amend(
      MobileViewport.watch(anchor, List(action))(_ => ()),
      topHidden.combineWith(visible).map(_ && _).distinct --> { offscreen =>
        if offscreen != floating.now() then {
          if offscreen then {
            val rect = anchor.ref.getBoundingClientRect()
            anchor.ref.style.width = s"${rect.width}px"
            anchor.ref.style.height = s"${rect.height}px"
          } else {
            anchor.ref.style.removeProperty("width")
            anchor.ref.style.removeProperty("height")
          }
          floating.set(offscreen)
        }
      }
    )
  }
}
