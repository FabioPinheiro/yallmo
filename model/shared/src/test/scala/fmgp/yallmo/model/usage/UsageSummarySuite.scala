package fmgp.yallmo.model.usage

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.config.ProviderId
import munit.FunSuite
import zio.json.*

final class UsageSummarySuite extends FunSuite {
  private val execution = ExecutionId.fresh
  private def metadata(usage: Option[ModelUsage], model: String = "model"): InferenceMetadata =
    InferenceMetadata(TurnId.fresh, execution, Some(ProviderId.unsafe("local")), model, usage)
  private def record(value: InferenceMetadata, rank: Long): Message =
    Message(MessageData(AgentId("fixture"), None, java.time.Instant.EPOCH, MessagePayload.Assistant(rank.toString)))
      .copy(inference = Some(value))
  private def sum(value: UsageTotals, key: UsageMetric): BigInt = value.metric(key).knownSum

  test("reference request derives inclusive buckets without double adding subsets") {
    val totals = UsageSummary.measure(
      Some(ModelUsage(Some(24576), Some(12288), Some(500), Some(4096), reasoningOutputTokens = Some(100)))
    )
    assertEquals(sum(totals, UsageMetric.UncachedIncludingWrites), BigInt(12288))
    assertEquals(sum(totals, UsageMetric.OrdinaryUncached), BigInt(8192))
    assertEquals(sum(totals, UsageMetric.CalculatedTotal), BigInt(25076))
    assertEquals(totals.hitRatio, Some(CacheHitRatio(12288, 24576, 1, 1)))
  }
  test("aggregate reference is a weighted hit ratio and not a cache-miss estimate") {
    val summary =
      UsageSummary.fromMessages(Vector(record(metadata(Some(ModelUsage(Some(308792), Some(259072), Some(4539)))), 0)))
    val totals = summary.totals
    assertEquals(sum(totals, UsageMetric.UncachedIncludingWrites), BigInt(49720))
    assertEquals(sum(totals, UsageMetric.CalculatedTotal), BigInt(313331))
    assertEquals(totals.hitRatio.map(r => (r.cacheRead * 1000 / r.input).toInt), Some(838))
  }
  test("None and measured zero have independent coverage including usage=None requests") {
    val values = Vector(None, Some(ModelUsage(Some(0), Some(0))), Some(ModelUsage(outputTokens = Some(8))))
    val summary = UsageSummary.fromMessages(values.zipWithIndex.map((u, n) => record(metadata(u), n.toLong)))
    assertEquals(summary.totals.recordedRequests, BigInt(3))
    assertEquals(summary.totals.metric(UsageMetric.Input).reportedRequests, BigInt(1))
    assertEquals(summary.totals.metric(UsageMetric.Output), MetricTotal(UsageMetric.Output, 8, 1))
    assertEquals(summary.totals.metric(UsageMetric.CalculatedTotal).reportedRequests, BigInt(0))
    assertEquals(summary.totals.hitRatio, None)
    assertEquals(summary.totals.metric(UsageMetric.CacheWrite).reportedRequests, BigInt(0))
  }
  test("weighted cache ratio uses paired reporting cohort and is explicitly partial") {
    val values = Vector(
      ModelUsage(Some(100), Some(80)),
      ModelUsage(Some(900), Some(90)),
      ModelUsage(Some(10000)),
      ModelUsage(cachedInputTokens = Some(400))
    )
    val summary = UsageSummary.fromMessages(values.zipWithIndex.map((u, n) => record(metadata(Some(u)), n.toLong)))
    assertEquals(summary.totals.hitRatio, Some(CacheHitRatio(170, 1000, 2, 4)))
    assert(summary.totals.hitRatio.exists(_.partial))
    assertEquals(sum(summary.totals, UsageMetric.CacheRead), BigInt(570))
  }
  test("impossible subsets do not erase independent valid reports or create negative buckets") {
    val totals =
      UsageSummary.measure(Some(ModelUsage(Some(100), Some(200), Some(20), Some(10), reasoningOutputTokens = Some(50))))
    assertEquals(totals.metric(UsageMetric.CacheRead).reportedRequests, BigInt(0))
    assertEquals(totals.metric(UsageMetric.UncachedIncludingWrites).reportedRequests, BigInt(0))
    assertEquals(totals.metric(UsageMetric.Input), MetricTotal(UsageMetric.Input, 100, 1))
    assertEquals(totals.metric(UsageMetric.ReasoningOutput).reportedRequests, BigInt(0))
    val overlapping = UsageSummary.measure(Some(ModelUsage(Some(100), Some(80), cacheWriteTokens = Some(30))))
    assertEquals(overlapping.metric(UsageMetric.OrdinaryUncached).reportedRequests, BigInt(0))
    assertEquals(sum(overlapping, UsageMetric.UncachedIncludingWrites), BigInt(20))
  }
  test("write totals and tiers respect known uncached input while preserving independent valid reports") {
    val base = ModelUsage(Some(100), Some(80), Some(5), reportedTotalTokens = Some(999))
    val total = UsageSummary.measure(Some(base.copy(cacheWriteTokens = Some(30))))
    val tier = UsageSummary.measure(Some(base.copy(cacheWrite30mTokens = Some(30))))
    val combined = UsageSummary.measure(Some(base.copy(cacheWrite30mTokens = Some(15), cacheWrite12hTokens = Some(10))))
    assertEquals(total.metric(UsageMetric.CacheWrite).reportedRequests, BigInt(0))
    assertEquals(tier.metric(UsageMetric.CacheWrite30m).reportedRequests, BigInt(0))
    assertEquals(combined.metric(UsageMetric.CacheWrite30m).reportedRequests, BigInt(0))
    assertEquals(combined.metric(UsageMetric.CacheWrite12h).reportedRequests, BigInt(0))
    Seq(total, tier, combined).foreach { measured =>
      assertEquals(measured.metric(UsageMetric.Input), MetricTotal(UsageMetric.Input, 100, 1))
      assertEquals(measured.metric(UsageMetric.CacheRead), MetricTotal(UsageMetric.CacheRead, 80, 1))
      assertEquals(measured.metric(UsageMetric.Output), MetricTotal(UsageMetric.Output, 5, 1))
      assertEquals(measured.metric(UsageMetric.ReportedTotal), MetricTotal(UsageMetric.ReportedTotal, 999, 1))
      assertEquals(measured.metric(UsageMetric.OrdinaryUncached).reportedRequests, BigInt(0))
    }
    val valid = UsageSummary.measure(Some(base.copy(cacheWrite30mTokens = Some(12), cacheWrite12hTokens = Some(8))))
    assertEquals(valid.metric(UsageMetric.CacheWrite).reportedRequests, BigInt(0))
    assertEquals(valid.metric(UsageMetric.CacheWrite30m), MetricTotal(UsageMetric.CacheWrite30m, 12, 1))
    assertEquals(valid.metric(UsageMetric.CacheWrite12h), MetricTotal(UsageMetric.CacheWrite12h, 8, 1))
    assertEquals(valid.metric(UsageMetric.OrdinaryUncached).reportedRequests, BigInt(0))
  }

  test("calculated totals require a same-request input/output pair and exceed Long safely on JVM and JS") {
    val a = metadata(Some(ModelUsage(Some(Long.MaxValue), outputTokens = Some(Long.MaxValue))))
    val b = metadata(Some(ModelUsage(Some(Long.MaxValue))))
    val c = metadata(Some(ModelUsage(outputTokens = Some(Long.MaxValue))))
    val summary = UsageSummary.fromMessages(Vector(a, b, c).zipWithIndex.map((m, n) => record(m, n.toLong)))
    assertEquals(sum(summary.totals, UsageMetric.CalculatedTotal), BigInt(Long.MaxValue) * 2)
    assertEquals(sum(summary.totals, UsageMetric.Input), BigInt(Long.MaxValue) * 2)
    assertEquals(summary.toJson.fromJson[UsageSummary], Right(summary))
  }
  test("known zero cache read yields a real zero ratio rather than unavailable") {
    val totals = UsageSummary.measure(Some(ModelUsage(Some(10), Some(0), Some(0), Some(0))))
    assertEquals(totals.hitRatio, Some(CacheHitRatio(0, 10, 1, 1)))
    assertEquals(totals.metric(UsageMetric.Output), MetricTotal(UsageMetric.Output, 0, 1))
    assertEquals(totals.metric(UsageMetric.OrdinaryUncached), MetricTotal(UsageMetric.OrdinaryUncached, 10, 1))
  }
  test("tier sums respect the reported write total and cannot overflow Long intermediates") {
    val bounded = UsageSummary.measure(
      Some(ModelUsage(cacheWriteTokens = Some(10), cacheWrite30mTokens = Some(6), cacheWrite12hTokens = Some(5)))
    )
    val large = UsageSummary.measure(
      Some(
        ModelUsage(
          cacheWriteTokens = Some(Long.MaxValue),
          cacheWrite30mTokens = Some(Long.MaxValue),
          cacheWrite12hTokens = Some(Long.MaxValue)
        )
      )
    )
    Seq(bounded, large).foreach { totals =>
      assertEquals(totals.metric(UsageMetric.CacheWrite30m).reportedRequests, BigInt(0))
      assertEquals(totals.metric(UsageMetric.CacheWrite12h).reportedRequests, BigInt(0))
      assertEquals(totals.metric(UsageMetric.CacheWrite).reportedRequests, BigInt(1))
    }
  }
  test("configured provider identity and unknown provider are separate groups") {
    val a = metadata(None)
    val b = metadata(None).copy(providerId = Some(ProviderId.unsafe("other")))
    val c = metadata(None).copy(providerId = None)
    val d = a.copy(turnId = TurnId.fresh, model = "other-model")
    val summary = UsageSummary.fromMessages(Vector(a, b, c, d).zipWithIndex.map((m, n) => record(m, n.toLong)))
    assertEquals(summary.groups.size, 4)
    assertEquals(summary.groups.map(_.totals.recordedRequests), Vector.fill(4)(BigInt(1)))
    assertEquals(summary.groups.head.key.providerId, None)
  }
  test("copied requests dedup before grouping; conflicts select a whole content-address record in every permutation") {
    val a = metadata(None)
    val b = a.copy(model = "other", providerId = None, usage = Some(ModelUsage(Some(100))))
    val sources = Vector(record(a, 2), record(a, 5), record(a, 7)).sortBy(r => MessageId.value(r.id))
    val values = Vector(sources.head, sources(1), sources(2).copy(inference = Some(b)))
    val results = values.permutations.map(UsageSummary.fromMessages).toVector
    assert(results.forall(_ == results.head))
    val summary = results.head
    assertEquals(summary.totals.recordedRequests, BigInt(1))
    assertEquals(summary.totals.conflictingRequests, BigInt(1))
    assertEquals(summary.totals.metric(UsageMetric.Input).reportedRequests, BigInt(0))
    assertEquals(summary.groups.map(_.key), Vector(ProviderModelKey(a.providerId, a.model)))
    assertEquals(UsageSummary.fromMessages(sources).totals.conflictingRequests, BigInt(0))
  }
  test("same-address conflicting envelopes use metadata JSON as a stable whole-record tie-break") {
    val a = metadata(Some(ModelUsage(Some(7))))
    val b = a.copy(model = "other", usage = Some(ModelUsage(outputTokens = Some(19))))
    val first = record(a, 0)
    val copies = Vector(first, first.copy(inference = Some(b)))
    val chosen = Vector(a, b).minBy(_.toJson)
    val expected = UsageSummary.fromMessages(Vector(first.copy(inference = Some(chosen))))
    copies.permutations.foreach { messages =>
      val summary = UsageSummary.fromMessages(messages)
      assertEquals(summary.totals, expected.totals.copy(conflictingRequests = 1))
      assertEquals(summary.groups.map(_.key), expected.groups.map(_.key))
    }
  }
  test("only caller-selected messages with inference contribute; empty selection is not lifetime accounting") {
    val measured = record(metadata(Some(ModelUsage(Some(12)))), 0)
    val unknown = record(metadata(None), 1)
    val plain = measured.copy(inference = None)
    assertEquals(UsageSummary.fromMessages(Vector.empty), UsageSummary())
    assertEquals(UsageSummary.fromMessages(Vector(plain)), UsageSummary())
    assertEquals(UsageSummary.fromMessages(Vector(measured, plain)).totals.recordedRequests, BigInt(1))
    assertEquals(UsageSummary.fromMessages(Vector(unknown)).totals.recordedRequests, BigInt(1))
    assertEquals(
      UsageSummary.fromMessages(Vector(unknown)).totals.metric(UsageMetric.Input).reportedRequests,
      BigInt(0)
    )
  }
  test("content-free inference projections reuse message deduplication, conflict selection and coverage") {
    val a = metadata(Some(ModelUsage(Some(24576), Some(12288), Some(500))))
    val first = record(a, 0)
    val messages =
      Vector(first, record(a, 1), record(metadata(None), 2), first.copy(inference = Some(a.copy(model = "other"))))
    val expected = UsageSummary.fromMessages(messages)
    val records = messages.flatMap(message => message.inference.map(message.id -> _))
    records.permutations.foreach(values => assertEquals(UsageSummary.fromInferences(values), expected))
    assertEquals(expected.totals.recordedRequests, BigInt(2))
    assertEquals(expected.totals.conflictingRequests, BigInt(1))
    assertEquals(UsageSummary.fromInferences(Vector.empty), UsageSummary())
  }
  test("independent reports and negative counters never fabricate calculated coverage") {
    val a = metadata(Some(ModelUsage(inputTokens = Some(-1), outputTokens = Some(5), reportedTotalTokens = Some(9))))
    val b = metadata(Some(ModelUsage(inputTokens = Some(7), cachedInputTokens = Some(-1))))
    val summary = UsageSummary.fromMessages(Vector(record(a, 0), record(b, 1)))
    assertEquals(summary.totals.metric(UsageMetric.CalculatedTotal).reportedRequests, BigInt(0))
    assertEquals(summary.totals.metric(UsageMetric.ReportedTotal), MetricTotal(UsageMetric.ReportedTotal, 9, 1))
    assertEquals(summary.totals.metric(UsageMetric.CacheRead).reportedRequests, BigInt(0))
  }
}
