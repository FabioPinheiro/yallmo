package fmgp.yallmo.webharness

import fmgp.yallmo.model.*
import munit.FunSuite

final class UsageFooterSuite extends FunSuite {
  private val owner = MessageUsageFixtures.headers(1)
  private def field(value: UsageFooter.Presentation, label: String): UsageFooter.Field =
    value.fields.find(_.label == label).getOrElse(fail(s"Missing $label"))

  test("header-only footer uses model arithmetic and keeps exact counts alongside compact values") {
    val value = UsageFooter.present(List(owner))
    assertEquals(value.requests, BigInt(1))
    assertEquals(field(value, "↑ Uncached").compact, "12.2k")
    assert(field(value, "↑ Uncached").exact.startsWith("12188 tokens"))
    assertEquals(field(value, "↓ Output").compact, "500")
    assertEquals(field(value, "R Read").compact, "12.3k")
    assertEquals(field(value, "W Writes").compact, "100")
    assertEquals(field(value, "Last CH").compact, "50.0%")
    assertEquals(field(value, "Avg CH").compact, "50.0%")
    assertEquals(field(value, "Context").compact, "25.1k tokens")
    assertEquals(value.model, Some(MessageUsageFixtures.inference.model))
  }
  test("average weights paired input tokens, not request percentages or replayed turns") {
    val next = owner.copy(inference =
      owner.inference.map(
        _.copy(
          turnId = TurnId.fresh,
          usage = Some(ModelUsage(inputTokens = Some(8192), cachedInputTokens = Some(0)))
        )
      )
    )
    val value = UsageFooter.present(List(owner, owner, next))
    assertEquals(field(value, "Last CH").compact, "0.0%")
    assertEquals(field(value, "Avg CH").compact, "37.5%")
    assert(field(value, "Avg CH").exact.contains("12288/32768 input tokens"))
  }
  test("context uses only the last model and response, preferring reported total to inclusive input plus output") {
    def context(model: String, usage: Option[ModelUsage]) = {
      val next =
        owner.copy(inference = owner.inference.map(_.copy(turnId = TurnId.fresh, model = model, usage = usage)))
      field(UsageFooter.present(List(owner, next, MessageUsageFixtures.headers(2))), "Context")
    }
    val usage = ModelUsage(Some(15000), Some(14000), Some(776), Some(200))
    val astra = context("gpt-6.3-astra", Some(usage))
    assertEquals(astra.compact, "5.8%/272k")
    assertEquals(astra.exact, "15776 tokens (input + output); 272000 token window")
    val sol = context("gpt-6.1-sol", Some(usage.copy(reportedTotalTokens = Some(25000))))
    assertEquals(sol.compact, "5.0%/500k")
    assert(sol.exact.contains("25000 tokens (reported total)"))
    assertEquals(context("gpt-6.2-sol", None).compact, "?/1050k")
    assertEquals(context("gpt-6-luna", Some(ModelUsage(inputTokens = Some(12)))).compact, "?/1050k")
    assertEquals(context("unknown", None).compact, "N/A")
  }
  test("unreported writes use inclusive uncached wording, not invented ordinary input or writes") {
    val metadata = owner.inference.get
    val message =
      owner.copy(inference = Some(metadata.copy(usage = metadata.usage.map(_.copy(cacheWriteTokens = None)))))
    val value = UsageFooter.present(List(message))
    assertEquals(field(value, "↑ Uncached incl. writes").compact, "12.3k")
    assert(!value.fields.exists(_.label == "W Writes"))
  }
  test("last unmeasured inference clears CH; later non-owning messages do not clear it") {
    val unmeasured = MessageUsageFixtures.headers(3)
    val sibling = MessageUsageFixtures.headers(2)
    assertEquals(field(UsageFooter.present(List(owner, sibling)), "Last CH").compact, "50.0%")
    assertEquals(field(UsageFooter.present(List(owner, unmeasured, sibling)), "Last CH").compact, "N/A")
    val partial = UsageFooter.present(MessageUsageFixtures.headers)
    assertEquals(partial.requests, BigInt(3))
    assertEquals(field(partial, "Last CH").compact, "N/A")
    assertEquals(field(partial, "Avg CH").compact, "50.0% (partial)")
    assert(field(partial, "Avg CH").exact.contains("1/3 recorded requests"))
    assertEquals(field(partial, "R Read").compact, "12.3k (partial)")
    assert(field(partial, "R Read").exact.contains("2/3 recorded requests"))
  }
  test("measured zero differs from missing data and zero input has no percentage") {
    val metadata = owner.inference.get
    def value(input: Long) = UsageFooter.present(
      List(
        owner.copy(inference =
          Some(
            metadata.copy(
              usage = Some(ModelUsage(Some(input), Some(0), Some(0), Some(0)))
            )
          )
        )
      )
    )
    assertEquals(field(value(100), "Last CH").compact, "0.0%")
    assertEquals(field(value(0), "Last CH").compact, "N/A")
    assertEquals(field(value(100), "Avg CH").compact, "0.0%")
    assertEquals(field(value(0), "Avg CH").compact, "N/A")
    assertEquals(field(value(0), "↓ Output").compact, "0")
    val empty = UsageFooter.present(Nil)
    assertEquals(empty.requests, BigInt(0))
    assert(empty.fields.forall(_.compact == "N/A"))
  }
  test("copies and replay count once; conflicts remain qualified by the model") {
    val copy = owner.copy(id = MessageUsageFixtures.headers(2).id)
    val value = UsageFooter.present(List(owner, owner, copy))
    assertEquals(value.requests, BigInt(1))
    assertEquals(field(value, "↓ Output").compact, "500")
    val conflicting = copy.copy(inference = copy.inference.map(_.copy(model = "other")))
    assertEquals(UsageFooter.present(List(owner, conflicting)).conflicts, BigInt(1))
    assertEquals(UsageFooter.present(List(owner)).requests, UsageFooter.present(List(copy)).requests)
  }
  test("large counts retain exact model sums without conversion to floating point") {
    val first = owner.copy(inference =
      owner.inference.map(
        _.copy(
          usage = Some(ModelUsage(Some(Long.MaxValue), Some(0), Some(Long.MaxValue)))
        )
      )
    )
    val next = first.copy(inference = first.inference.map(_.copy(turnId = TurnId.fresh)))
    val value = UsageFooter.present(List(first, next))
    assert(field(value, "↓ Output").exact.startsWith((BigInt(Long.MaxValue) * 2).toString))
    assertEquals(field(value, "Last CH").compact, "0.0%")
  }
}
