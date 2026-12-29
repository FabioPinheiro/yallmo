package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*

/** Browser-session presentation settings shared by every view; never sent to the server or persisted. */
private[webharness] object UiSettings {
  val mobileUsage: Var[Boolean] = Var(false)
  val DEBUG: Var[Boolean] = Var(false)
}
