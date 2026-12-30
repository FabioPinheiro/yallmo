package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.AgentId

/** Client elapsed time since submission, not provider compute time. Only the mounted timer ticks; navigation, throttled
  * background tabs and recovery do not restart the clock or update the transcript.
  */
private[webharness] object TurnProgress {
  def working(agent: AgentId): String = s"${AgentId.value(agent)} is working"

  def duration(seconds: Long): String =
    if seconds < 60 then s"${seconds}s"
    else if seconds < 3600 then s"${seconds / 60}m ${seconds % 60}s"
    else s"${seconds / 3600}h ${seconds / 60 % 60}m ${seconds % 60}s"

  def optionalTimer(startedAtNanos: Option[Long]) = startedAtNanos match {
    case Some(started) => timer(started)
    case None          => emptyNode
  }

  def timer(startedAtNanos: Long): HtmlElement = {
    def elapsed = duration((System.nanoTime() - startedAtNanos) / 1000000000L)
    span(
      cls := "turn-elapsed",
      role := "timer",
      aria.live := "off",
      aria.label := "Elapsed time since submission",
      " · ",
      child.text <-- EventStream.periodic(1000).map(_ => elapsed).startWith(elapsed).distinct
    )
  }
}
