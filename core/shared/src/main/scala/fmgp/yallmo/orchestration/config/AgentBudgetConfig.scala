package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.AgentBudget
import zio.Duration
import zio.json.*
import zio.json.ast.Json

/** Per-agent run guardrails, separate from model generation settings and individual tool/provider deadlines. Missing
  * fields inherit the application defaults. Seconds use a positive Int so the resulting duration is finite and
  * representable in nanoseconds.
  */
@jsonNoExtraFields
final case class AgentBudgetConfig(
    maxTurns: Int = AgentBudget.default.maxTurns,
    maxActions: Int = AgentBudget.default.maxActions,
    timeoutSeconds: Int = AgentBudget.default.timeout.toSeconds.toInt
) {
  def toBudget: Either[YallmoError.InvalidConfig, AgentBudget] =
    if maxTurns <= 0 || maxActions <= 0 || timeoutSeconds <= 0 then
      Left(
        YallmoError.InvalidConfig(
          "Agent budget.maxTurns, budget.maxActions and budget.timeoutSeconds must be positive integers"
        )
      )
    else Right(AgentBudget(maxTurns, maxActions, Duration.fromSeconds(timeoutSeconds.toLong)))
}

object AgentBudgetConfig {
  private val derived = DeriveJsonCodec.gen[AgentBudgetConfig]
  given JsonCodec[AgentBudgetConfig] = JsonCodec(
    derived.encoder,
    JsonDecoder[Json].mapOrFail {
      case value: Json.Obj if value.fields.exists { case (_, field) => !field.isInstanceOf[Json.Num] } =>
        Left("Agent budget fields must be positive integers")
      case value =>
        derived.decoder.fromJsonAST(value).flatMap(config => config.toBudget.left.map(_.getMessage).map(_ => config))
    }
  )
}
