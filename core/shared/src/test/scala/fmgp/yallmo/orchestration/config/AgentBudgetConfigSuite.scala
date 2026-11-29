package fmgp.yallmo.orchestration.config

import fmgp.yallmo.orchestration.AgentBudget
import munit.FunSuite
import zio.durationInt
import zio.json.*

final class AgentBudgetConfigSuite extends FunSuite {
  test("omitted budgets and empty budgets retain all application defaults") {
    for json <- Seq("""{"agentType":"OAIAgent"}""", """{"agentType":"OAIAgent","budget":{}}""") do {
      val config = json.fromJson[AgentConfig].toOption.get
      assertEquals(config.budget.toBudget, Right(AgentBudget.default))
    }
  }

  test("each budget field can be overridden independently") {
    val examples = Seq(
      """{"maxTurns":7}""" -> AgentBudget.default.copy(maxTurns = 7),
      """{"maxActions":9}""" -> AgentBudget.default.copy(maxActions = 9),
      """{"timeoutSeconds":15}""" -> AgentBudget.default.copy(timeout = 15.seconds)
    )
    for (json, expected) <- examples do
      assertEquals(json.fromJson[AgentBudgetConfig].toOption.get.toBudget, Right(expected))
  }

  test("explicit budgets round-trip and support the largest representable integer settings") {
    val config = AgentConfig("OAIAgent", budget = AgentBudgetConfig(7, 9, 15))
    assertEquals(config.toJson.fromJson[AgentConfig], Right(config))
    assertEquals(config.budget.toBudget, Right(AgentBudget(7, 9, 15.seconds)))
    assert(AgentBudgetConfig(Int.MaxValue, Int.MaxValue, Int.MaxValue).toBudget.isRight)
  }

  test("malformed, unknown, null and nonpositive budget settings are rejected") {
    for field <- Seq("maxTurns", "maxActions", "timeoutSeconds") do
      for value <- Seq("0", "-1", "null", "1.5", "2147483648", "\"600\"", "true", "[]", "{}") do
        assert(s"""{"$field":$value}""".fromJson[AgentBudgetConfig].isLeft, s"$field: $value")
    assert("""{"timeOutSeconds":600}""".fromJson[AgentBudgetConfig].isLeft)
    for value <- Seq("null", "[]", "1", "\"600\"") do
      assert(s"""{"agentType":"OAIAgent","budget":$value}""".fromJson[AgentConfig].isLeft)
  }
}
