package fmgp.yallmo.webharness

import fmgp.yallmo.model.{ExecutionId, ModelUsage, TurnId}
import munit.FunSuite

final class MessageInferenceViewSuite extends FunSuite {
  test("turn identity uses Turn ID while execution identity stays unchanged") {
    val inference = MessageUsageFixtures.inference
    val fields = MessageInferenceView.fields(inference).toMap
    assertEquals(fields("Turn ID"), TurnId.value(inference.turnId))
    assertEquals(fields("Execution ID"), ExecutionId.value(inference.executionId))
    assert(!fields.contains("Request ID"))
  }

  test("fields retain turn identity, configured provider and all eight exact reported counters") {
    val inference = MessageUsageFixtures.inference
    assertEquals(
      MessageInferenceView.fields(inference),
      List(
        "Turn ID" -> TurnId.value(inference.turnId),
        "Execution ID" -> ExecutionId.value(inference.executionId),
        "Configured provider ID" -> "configured-local",
        "Model" -> "fixture-model",
        "Usage" -> "Reported",
        "inputTokens" -> "24576",
        "cachedInputTokens" -> "12288",
        "outputTokens" -> "500",
        "cacheWriteTokens" -> "100",
        "cacheWrite30mTokens" -> "60",
        "cacheWrite12hTokens" -> "40",
        "reasoningOutputTokens" -> "120",
        "reportedTotalTokens" -> "25076"
      )
    )
  }

  test("missing provider and unreported usage are explicit, not zero counters") {
    val fields = MessageInferenceView.fields(MessageUsageFixtures.inference.copy(providerId = None, usage = None))
    assertEquals(fields.toMap.apply("Configured provider ID"), "Unavailable")
    assertEquals(fields.last, "Usage" -> "Not reported")
    assertEquals(fields.length, 5)
  }

  test("reported zero stays zero while each missing optional counter stays unknown") {
    val fields = MessageInferenceView
      .fields(
        MessageUsageFixtures.inference
          .copy(usage = Some(ModelUsage(cachedInputTokens = Some(0L), outputTokens = Some(0L))))
      )
      .toMap
    assertEquals(fields("cachedInputTokens"), "0")
    assertEquals(fields("outputTokens"), "0")
    List(
      "inputTokens",
      "cacheWriteTokens",
      "cacheWrite30mTokens",
      "cacheWrite12hTokens",
      "reasoningOutputTokens",
      "reportedTotalTokens"
    )
      .foreach(label => assertEquals(fields(label), "Unknown"))
    assertEquals(fields("Usage"), "Reported")
  }
}
