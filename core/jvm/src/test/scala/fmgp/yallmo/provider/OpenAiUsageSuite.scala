package fmgp.yallmo.provider

import fmgp.yallmo.model.ModelUsage
import munit.FunSuite

final class OpenAiUsageSuite extends FunSuite {
  private def responses(usage: String) = OpenAiUsage.responses(s"""{"usage":$usage}""")

  test("Responses and Chat Completions preserve inclusive input, reads and output identically") {
    val expected = Some(ModelUsage(Some(24576L), Some(12288L), Some(500L)))
    assertEquals(
      responses("""{"input_tokens":24576,"input_tokens_details":{"cached_tokens":12288},"output_tokens":500}""").usage,
      expected
    )
    assertEquals(
      OpenAiUsage
        .chat(
          """{"usage":{"prompt_tokens":24576,"prompt_tokens_details":{"cached_tokens":12288},"completion_tokens":500}}"""
        )
        .usage,
      expected
    )
  }

  test("missing, null, empty and unknown-only usage remain unknown; measured zero is retained") {
    for body <- List("{}", "null", "{\"future_counter\":9}") do assertEquals(responses(body).usage, None)
    assertEquals(OpenAiUsage.responses("{}").usage, None)
    val zero = responses("""{"input_tokens":0,"output_tokens":null,"input_tokens_details":null}""")
    assertEquals(zero.usage, Some(ModelUsage(inputTokens = Some(0L))))
    assertEquals(zero.diagnostics, Vector.empty)
  }

  test("numeric validation is lossless at Long and Double boundaries") {
    for number <- List("-1", "1.5", "9223372036854775808", "9223372036854775807.1", "9007199254740992.1", "1e100") do {
      val parsed = responses(s"""{"input_tokens":$number,"output_tokens":500}""")
      assertEquals(parsed.usage, Some(ModelUsage(outputTokens = Some(500L))), number)
      assertEquals(parsed.diagnostics, Vector("input_tokens"))
    }
    for number <- List("9223372036854775807", "9.223372036854775807e18") do
      assertEquals(responses(s"""{"input_tokens":$number}""").usage.flatMap(_.inputTokens), Some(Long.MaxValue))
    assertEquals(
      responses("""{"input_tokens":9007199254740993}""").usage.flatMap(_.inputTokens),
      Some(9007199254740993L)
    )
  }

  test("malformed counters never erase independent valid measurements or expose values in diagnostics") {
    for bad <- List("\"SECRET\"", "true", "[]", "{}") do {
      val parsed = responses(s"""{"input_tokens":$bad,"output_tokens":2}""")
      assertEquals(parsed.usage, Some(ModelUsage(outputTokens = Some(2L))))
      assertEquals(parsed.diagnostics, Vector("input_tokens"))
    }
    assertEquals(responses("\"SECRET\"").diagnostics, Vector("usage"))
  }

  test("write tiers, reasoning subsets and reported total are facts, not added totals") {
    val parsed = responses(
      """{"input_tokens":24576,"input_tokens_details":{"cached_tokens":12288,"cache_write_tokens":4096,"cache_write_tokens_details":{"ttl_30m_tokens":4096,"ttl_12h_tokens":0}},"output_tokens":500,"output_tokens_details":{"reasoning_tokens":200},"total_tokens":25076,"unknown":99}"""
    )
    assertEquals(
      parsed.usage,
      Some(
        ModelUsage(Some(24576L), Some(12288L), Some(500L), Some(4096L), Some(4096L), Some(0L), Some(200L), Some(25076L))
      )
    )
    assertEquals(parsed.diagnostics, Vector.empty)
    assertEquals(
      responses("""{"output_tokens_details":{"reasoning_tokens":0}}""").usage,
      Some(ModelUsage(reasoningOutputTokens = Some(0L)))
    )
  }

  test("invalid subsets are omitted, independent counters and inconsistent reported totals survive") {
    val parsed = responses(
      """{"input_tokens":10,"input_tokens_details":{"cached_tokens":11,"cache_write_tokens":12},"output_tokens":2,"output_tokens_details":{"reasoning_tokens":3},"total_tokens":99}"""
    )
    assertEquals(
      parsed.usage,
      Some(ModelUsage(inputTokens = Some(10L), outputTokens = Some(2L), reportedTotalTokens = Some(99L)))
    )
    assertEquals(parsed.diagnostics.size, 4)
    val tiers = responses(
      """{"input_tokens":10,"input_tokens_details":{"cached_tokens":5,"cache_write_tokens":5,"cache_write_tokens_details":{"ttl_30m_tokens":4,"ttl_12h_tokens":4}}}"""
    )
    assertEquals(tiers.usage, Some(ModelUsage(Some(10L), Some(5L), cacheWriteTokens = Some(5L))))
  }

  test("SSE selects only the last terminal snapshot, including failed status before output validation") {
    val stream = """data: {"type":"response.output_text.delta","delta":"SECRET","usage":{"input_tokens":999}}
      |
      |data: {"type":"response.completed","response":{"usage":{"input_tokens":1}}}
      |
      |data: {"type":"response.failed","response":{"status":"failed","output":"SECRET","usage":{"input_tokens":24576,"input_tokens_details":{"cached_tokens":12288},"output_tokens":500}}}
      |
      |data: [DONE]
      |
      |""".stripMargin
    assertEquals(OpenAiUsage.sse(stream).usage, Some(ModelUsage(Some(24576L), Some(12288L), Some(500L))))
    assertEquals(OpenAiUsage.sse(stream + stream).usage, OpenAiUsage.sse(stream).usage)
    assertEquals(OpenAiUsage.sse("data: {\"type\":\"response.output_text.delta\",\"delta\":\"text\"}\n\n").usage, None)
  }
}
