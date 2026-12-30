package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.{InferenceMetadata, MessageId}
import fmgp.yallmo.model.usage.*
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot

/** Read-only presentation of the displayed transcript and server-pending messages. All token arithmetic and request
  * deduplication belong to the shared model; no body hydration, accounting cache or requests are needed here.
  */
private[webharness] object UsageFooter {
  final case class Field(label: String, compact: String, exact: String)
  final case class Presentation(fields: List[Field], requests: BigInt, conflicts: BigInt, model: Option[String])

  private def compactCount(value: BigInt): String = {
    val units = List(BigInt(1000000000) -> "b", BigInt(1000000) -> "m", BigInt(1000) -> "k")
    units.find((scale, _) => value >= scale).fold(value.toString) { (scale, suffix) =>
      val tenths = (value * 10 + scale / 2) / scale
      s"${tenths / 10}.${tenths % 10}$suffix"
    }
  }

  private def metric(totals: UsageTotals, key: UsageMetric, label: String): Field = {
    val value = totals.metric(key)
    val coverage = s"${value.reportedRequests}/${totals.recordedRequests} recorded requests"
    if value.reportedRequests == 0 then Field(label, "N/A", s"Unknown; $coverage")
    else {
      val partial = if value.reportedRequests < totals.recordedRequests then " (partial)" else ""
      Field(label, compactCount(value.knownSum) + partial, s"${value.knownSum} tokens$partial; $coverage")
    }
  }

  // Exact model IDs from docker/yallmo-sandbox/kit-pi/templates/models.json. Inference headers don't carry limits.
  private val contextWindows: Map[String, BigInt] = Map(
    "gpt-6.3-astra" -> 272000,
    "gpt-6.1-sol" -> 500000,
    "gpt-6.2-sol" -> 1050000,
    "gpt-6-luna" -> 1050000
  )

  private def percentage(used: BigInt, total: BigInt): String = {
    val tenths = (used * 1000 + total / 2) / total
    s"${tenths / 10}.${tenths % 10}%"
  }

  private def cacheHit(label: String, totals: UsageTotals): Field = totals.hitRatio match {
    case None        => Field(label, "N/A", "Unknown: no paired cache reads and positive input")
    case Some(ratio) =>
      val percent = percentage(ratio.cacheRead, ratio.input)
      val partial = if ratio.partial then " (partial)" else ""
      val coverage = s"${ratio.coveredRequests}/${ratio.eligibleRequests} recorded requests"
      Field(label, percent + partial, s"$percent (${ratio.cacheRead}/${ratio.input} input tokens); $coverage")
  }

  private def context(last: UsageTotals, window: Option[BigInt]): Field = {
    // Like Pi, prefer the provider total; normalized input already includes cache reads and writes.
    val reported = last.metric(UsageMetric.ReportedTotal)
    val calculated = last.metric(UsageMetric.CalculatedTotal)
    val (total, source) =
      if reported.knownSum > 0 || calculated.reportedRequests == 0 then (reported, "reported total")
      else (calculated, "input + output")
    val tokens = Option.when(total.reportedRequests > 0)(total.knownSum)
    val compact = window match {
      case Some(size) =>
        val percent = tokens.fold("?")(percentage(_, size))
        s"$percent/${size / 1000}k"
      case None => tokens.fold("N/A")(used => s"${compactCount(used)} tokens")
    }
    val used = tokens.fold("Unknown usage")(n => s"$n tokens ($source)")
    val limit = window.fold("unknown window")(n => s"$n token window")
    Field("Context", compact, s"$used; $limit")
  }

  /** Last means the final inference-bearing message in caller-supplied transcript order, not latest dispatch time. An
    * unmeasured last inference deliberately clears a previous hit percentage.
    */
  def present(messages: List[MessageSnapshot]): Presentation =
    presentRecords(messages.flatMap(message => message.inference.map(message.id -> _)))

  private def presentRecords(records: List[(MessageId, InferenceMetadata)]): Presentation = {
    val totals = UsageSummary.fromInferences(records).totals
    val last = records.lastOption.map(_._2)
    val ordinary = totals.metric(UsageMetric.OrdinaryUncached)
    val input =
      if ordinary.reportedRequests > 0 && ordinary.reportedRequests == totals.recordedRequests then
        metric(totals, UsageMetric.OrdinaryUncached, "↑ Uncached")
      else metric(totals, UsageMetric.UncachedIncludingWrites, "↑ Uncached incl. writes")
    val writes = Option.when(totals.metric(UsageMetric.CacheWrite).reportedRequests > 0)(
      metric(totals, UsageMetric.CacheWrite, "W Writes")
    )
    val lastUsage = UsageSummary.measure(last.flatMap(_.usage))
    Presentation(
      List(input, metric(totals, UsageMetric.Output, "↓ Output"), metric(totals, UsageMetric.CacheRead, "R Read")) ++
        writes.toList ++ List(
          cacheHit("Last CH", lastUsage),
          cacheHit("Avg CH", totals),
          context(lastUsage, last.flatMap(value => contextWindows.get(value.model)))
        ),
      totals.recordedRequests,
      totals.conflictingRequests,
      last.map(_.model)
    )
  }

  def apply(
      messages: Signal[List[MessageSnapshot]],
      freshness: Signal[String],
      hideUsage: Signal[Boolean],
      progress: Signal[Option[HtmlElement]]
  ): HtmlElement = {
    // Body hydration/draft edits must not recalculate usage; only IDs and inference metadata matter.
    val data = messages.map(_.flatMap(message => message.inference.map(message.id -> _))).distinct.map(presentRecords)
    footerTag(
      cls := "usage-footer",
      cls("usage-footer-progress-only") <-- hideUsage,
      hidden <-- hideUsage.combineWith(progress).map((hide, turn) => hide && turn.isEmpty),
      aria.label := "Conversation progress and recorded usage",
      div(
        cls := "usage-footer-line",
        children <-- data.map(
          _.fields.map(field =>
            span(
              cls := "usage-metric",
              hidden <-- hideUsage,
              s"${field.label} ${field.compact}"
            )
          )
        ),
        span(
          cls := "usage-model",
          hidden <-- hideUsage,
          child.text <-- data.map(_.model.fold("")(value => s"Last model: $value"))
        ),
        child.maybe <-- progress
      ),
      detailsTag(
        hidden <-- hideUsage.combineWith(UiSettings.DEBUG.signal).map((hide, debug) => hide || !debug),
        summaryTag(
          child.text <-- data.combineWith(freshness).map { (value, status) =>
            val conflicts = if value.conflicts > 0 then s" · ${value.conflicts} conflicting records" else ""
            s"Transcript + pending · ${value.requests} recorded requests$status$conflicts"
          }
        ),
        p(
          "Loaded transcript plus server-pending messages, including inherited history. Not session-lifetime spending or a complete bill."
        ),
        p(
          "Last CH is the cache-hit percentage of the last recorded inference in transcript order. Avg CH divides total cache reads by total input across requests reporting both counters."
        ),
        p(
          "Context shows the last inference’s token count relative to its model’s window, not cumulative usage. Later messages are not estimated. Missing counters are unknown, not zero."
        ),
        p(
          "When uncached input includes writes, W is a reported subset, not extra input to add. Partial values sum only requests that reported the required counters."
        ),
        dl(children <-- data.map(_.fields.map(field => div(dt(field.label), dd(field.exact)))))
      )
    )
  }
}
