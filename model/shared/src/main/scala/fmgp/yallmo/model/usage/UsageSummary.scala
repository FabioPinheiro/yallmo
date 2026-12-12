package fmgp.yallmo.model.usage

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.config.ProviderId
import zio.json.*

final case class ProviderModelKey(providerId: Option[ProviderId], model: String) derives JsonCodec

enum UsageMetric derives JsonCodec {
  case Input, CacheRead, Output, CacheWrite, CacheWrite30m, CacheWrite12h, ReasoningOutput, ReportedTotal
  case UncachedIncludingWrites, OrdinaryUncached, CalculatedTotal
}

/** A measured zero has coverage; an absent counter does not. Sums never use fixed-width intermediates. */
final case class MetricTotal(metric: UsageMetric, knownSum: BigInt = 0, reportedRequests: BigInt = 0) derives JsonCodec

/** Exact weighted ratio over the matching reporting cohort, never over all reported input. */
final case class CacheHitRatio(cacheRead: BigInt, input: BigInt, coveredRequests: BigInt, eligibleRequests: BigInt)
    derives JsonCodec {
  def partial: Boolean = coveredRequests != eligibleRequests
}

final case class UsageTotals(
    recordedRequests: BigInt = 0,
    metrics: Vector[MetricTotal] = Vector.empty,
    cacheReportedInput: BigInt = 0,
    cacheReportedRead: BigInt = 0,
    inputAndCacheRequests: BigInt = 0,
    conflictingRequests: BigInt = 0
) derives JsonCodec {
  def metric(value: UsageMetric): MetricTotal = metrics.find(_.metric == value).getOrElse(MetricTotal(value))
  def hitRatio: Option[CacheHitRatio] = Option.when(cacheReportedInput > 0)(
    CacheHitRatio(cacheReportedRead, cacheReportedInput, inputAndCacheRequests, recordedRequests)
  )
  private[usage] def combine(other: UsageTotals): UsageTotals = UsageTotals(
    recordedRequests + other.recordedRequests,
    UsageMetric.values.toVector.map { key =>
      val a = metric(key)
      val b = other.metric(key)
      MetricTotal(key, a.knownSum + b.knownSum, a.reportedRequests + b.reportedRequests)
    },
    cacheReportedInput + other.cacheReportedInput,
    cacheReportedRead + other.cacheReportedRead,
    inputAndCacheRequests + other.inputAndCacheRequests,
    conflictingRequests + other.conflictingRequests
  )
}

final case class ProviderModelUsage(key: ProviderModelKey, totals: UsageTotals) derives JsonCodec

/** Recorded usage over caller-selected loaded messages, not a complete bill or a session-lifetime total. */
final case class UsageSummary(
    totals: UsageTotals = UsageTotals(),
    groups: Vector[ProviderModelUsage] = Vector.empty
) derives JsonCodec

object UsageSummary {

  /** Deduplicate turn IDs before grouping. Conflicts select one whole record by message content address, then metadata
    * JSON, independent of input order. This deterministic tie-break does not establish which report is true;
    * conflictingRequests qualifies the result. Messages without inference do not contribute a recorded request.
    */
  def fromMessages(messages: Iterable[Message]): UsageSummary =
    fromInferences(messages.flatMap(message => message.inference.map(message.id -> _)))

  /** The same calculation over content-free message projections. Callers need only the owning message ID and inference
    * metadata, not message bodies. IDs retain the deterministic conflict selection used by [[fromMessages]].
    */
  def fromInferences(inferences: Iterable[(MessageId, InferenceMetadata)]): UsageSummary = {
    val records = inferences.toVector
      .groupBy(_._2.turnId)
      .valuesIterator
      .map { copies =>
        val selected = copies.minBy((id, metadata) => (MessageId.value(id), metadata.toJson))._2
        (selected, copies.exists(_._2 != selected))
      }
      .toVector
    def totalsFor(values: Iterable[(InferenceMetadata, Boolean)]): UsageTotals =
      values.foldLeft(UsageTotals()) { case (total, (metadata, conflicting)) =>
        total.combine(measure(metadata.usage).copy(conflictingRequests = if conflicting then 1 else 0))
      }
    val groups = records
      .groupBy((metadata, _) => ProviderModelKey(metadata.providerId, metadata.model))
      .iterator
      .map((key, values) => ProviderModelUsage(key, totalsFor(values)))
      .toVector
      .sortBy(group => (group.key.providerId.map(_.toString), group.key.model))
    UsageSummary(totalsFor(records), groups)
  }

  /** Reject invalid relationships only where needed; retain independent valid counters. */
  def measure(usage: Option[ModelUsage]): UsageTotals = {
    def valid(value: Option[Long]): Option[BigInt] = value.filter(_ >= 0).map(BigInt(_))
    val u = usage.getOrElse(ModelUsage())
    val i = valid(u.inputTokens)
    val c = valid(u.cachedInputTokens).filter(value => i.forall(value <= _))
    val o = valid(u.outputTokens)
    val writeBound = i.map(input => c.fold(input)(input - _))
    val w = valid(u.cacheWriteTokens).filter(value => writeBound.forall(value <= _))
    val tier30 = valid(u.cacheWrite30mTokens).filter(value => w.forall(value <= _) && writeBound.forall(value <= _))
    val tier12 = valid(u.cacheWrite12hTokens).filter(value => w.forall(value <= _) && writeBound.forall(value <= _))
    val tiersFit =
      (for { a <- tier30; b <- tier12 } yield w.forall(a + b <= _) && writeBound.forall(a + b <= _)).getOrElse(true)
    val w30 = tier30.filter(_ => tiersFit)
    val w12 = tier12.filter(_ => tiersFit)
    val r = valid(u.reasoningOutputTokens).filter(value => o.forall(value <= _))
    val paired = for { input <- i; cache <- c } yield (input, cache)
    val ordinary = for { input <- i; cache <- c; write <- w if cache + write <= input } yield input - cache - write
    val values = Vector(
      UsageMetric.Input -> i,
      UsageMetric.CacheRead -> c,
      UsageMetric.Output -> o,
      UsageMetric.CacheWrite -> w,
      UsageMetric.CacheWrite30m -> w30,
      UsageMetric.CacheWrite12h -> w12,
      UsageMetric.ReasoningOutput -> r,
      UsageMetric.ReportedTotal -> valid(u.reportedTotalTokens),
      UsageMetric.UncachedIncludingWrites -> paired.map((input, cache) => input - cache),
      UsageMetric.OrdinaryUncached -> ordinary,
      UsageMetric.CalculatedTotal -> (for { input <- i; output <- o } yield input + output)
    )
    UsageTotals(
      recordedRequests = 1,
      metrics =
        values.map { (key, value) => MetricTotal(key, value.getOrElse(BigInt(0)), if value.isDefined then 1 else 0) },
      cacheReportedInput = paired.fold(BigInt(0))(_._1),
      cacheReportedRead = paired.fold(BigInt(0))(_._2),
      inputAndCacheRequests = if paired.isDefined then 1 else 0
    )
  }
}
