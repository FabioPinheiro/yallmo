package fmgp.yallmo.orchestration

import munit.FunSuite
import zio.durationInt

final class AgentBudgetSuite extends FunSuite {
  test("the default run budget allows 128 turns, 256 actions and ten minutes") {
    assertEquals(AgentBudget.default.timeout, 10.minutes)
    assertEquals(AgentBudget.default.maxTurns, 128)
    assertEquals(AgentBudget.default.maxActions, 256)
    assertEquals(AgentBudget.default.validate, Right(()))
  }
}
