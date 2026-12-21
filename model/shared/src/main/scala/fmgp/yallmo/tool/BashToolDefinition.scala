package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema
import fmgp.yallmo.orchestration.ExternalFunctionResult
import zio.Duration
import zio.json.*

/** Stable callable identifiers and membership declared by this tool, independent of its runtime bindings. */
object BashToolDefinition extends ToolDefinition {
  val Execute: FunctionKey = FunctionKey.unsafe("bash")

  final case class Arguments(command: String, timeout: Option[BigDecimal] = None) derives JsonCodec {
    def durationOr(default: Duration): Duration =
      timeout.fold(default)(seconds => Duration.fromNanos(seconds.bigDecimal.movePointRight(9).longValue.max(1L)))
  }
  final case class Result(exitCode: Int, timedOut: Boolean, output: String, truncated: Boolean) derives JsonCodec

  val ExecuteDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Execute,
    description = "Run a Bash command in the workspace and return its exit code, combined output, and timeout status.",
    inputSchema = JsonSchema.ObjectSchema(
      Map(
        "command" -> JsonSchema.StringSchema(Some("Bash command to execute in the workspace")),
        "timeout" -> JsonSchema.NumberSchema(Some("Positive, finite timeout in seconds; fractions are allowed"))
      ),
      required = Set("command"),
      additionalProperties = false
    )
  )

  // ZIO reserves Long.MaxValue nanoseconds for infinity. The default timeout belongs to the executor.
  private val MaxTimeoutSeconds = BigDecimal(Long.MaxValue - 1, 9)
  val bash = new FunctionContract[Arguments, Result](
    ExecuteDefinition,
    result => ExternalFunctionResult(result.toJson),
    args =>
      Either.cond(
        args.timeout.forall(n => n.signum > 0 && n <= MaxTimeoutSeconds),
        (),
        "timeout must be a positive, finite number of seconds within the supported duration range"
      )
  )

  override val name: ToolKey = ToolKey.Bash
  override val functions: Set[FunctionToolDefinition] = Set(ExecuteDefinition)
}
