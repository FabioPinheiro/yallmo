package fmgp.yallmo.tool.scalamode

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.tool.*
import fmgp.yallmo.orchestration.*
import zio.*

/** One-shot restricted Scala evaluation through isolated Scala CLI compilation and a ZIOApp runner.
  *
  * @param dependencies
  *   Trusted host-supplied Scala CLI dependency coordinates. Replaces the defaults; an empty sequence keeps only the
  *   mandatory ZIO/ZIO JSON runner dependencies.
  */
final class ScalamodeTool(
    timeout: Duration = 45.seconds,
    maxOutputBytes: Int = 64 * 1024,
    dependencies: Seq[String] = ScalamodeTool.DefaultDependencies,
    selectedEnvironment: ScalaExecutionEnvironment = ScalaExecutionEnvironment.Jvm
) extends ScalamodeFunction[ScalaExecutor] {
  require(timeout > Duration.Zero, "timeout must be positive")
  require(maxOutputBytes > 0, "maxOutputBytes must be positive")

  private val plan = ScalamodePlan(
    ScalamodeFunction.Settings(timeout, maxOutputBytes, dependencies, selectedEnvironment)
  )

  override def executionEnvironment = Some(plan.settings.executionEnvironment)
  override val definition: FunctionToolDefinition = plan.definition

  override def withExecutionEnvironment(selected: ScalaExecutionEnvironment, executor: ScalaExecutor) =
    Some(plan.copy(settings = plan.settings.copy(executionEnvironment = selected)).function(executor))

  override def bindDefaultScalamode[R1 <: ScalaExecutor](binding: ScalamodeFunction.DefaultBinding[R1]) = Some(
    binding.bind(plan.settings)
  )

  override def withExecutor(executor: ScalaExecutor) = Some(plan.function(executor))

  override def execute(call: ExternalFunctionCall): ZIO[ScalaExecutor, YallmoError, ExternalFunctionResult] =
    ZIO.serviceWithZIO[ScalaExecutor](plan.function(_).execute(call))
}

object ScalamodeTool {

  val DefaultDependencies: Seq[String] = ScalaExecutor.DefaultDependencies

  /** Code-only binding: the service is a host descriptor, not an environment requirement or a model argument. */
  def withServices(
      service: ScalamodeService,
      timeout: Duration = 45.seconds,
      maxOutputBytes: Int = 64 * 1024,
      dependencies: Seq[String] = DefaultDependencies,
      selectedEnvironment: ScalaExecutionEnvironment = ScalaExecutionEnvironment.Jvm
  ): ScalamodeFunction[ScalaExecutor] = {
    require(timeout > Duration.Zero, "timeout must be positive")
    require(maxOutputBytes > 0, "maxOutputBytes must be positive")
    val plan = ScalamodePlan(
      ScalamodeFunction.Settings(timeout, maxOutputBytes, dependencies, selectedEnvironment),
      Some(service)
    )
    new ScalamodeFunction[ScalaExecutor] {
      override def executionEnvironment = Some(plan.settings.executionEnvironment)
      override val definition = plan.definition
      override def withExecutionEnvironment(selected: ScalaExecutionEnvironment, executor: ScalaExecutor) =
        Some(plan.copy(settings = plan.settings.copy(executionEnvironment = selected)).function(executor))
      override def withExecutor(executor: ScalaExecutor) = Some(plan.function(executor))
      override def execute(call: ExternalFunctionCall) =
        ZIO.serviceWithZIO[ScalaExecutor](plan.function(_).execute(call))
    }
  }

  /** Shared argument/error boundary for default and service-bound Scala tools, independent of their execution backend.
    */
  private[tool] def executeWith[R, A](
      call: ExternalFunctionCall,
      functionKey: FunctionKey,
      selectedEnvironment: ScalaExecutionEnvironment = ScalaExecutionEnvironment.Jvm
  )(
      execute: String => RIO[R, A]
  ): ZIO[R, YallmoError, A] =
    for {
      code <- ZIO
        .fromEither(
          scala.util
            .Try {
              val arguments = ujson.read(call.argumentsJson).obj
              require(arguments.keySet == Set("code"), "Expected only a code string")
              arguments("code").str
            }
            .toEither
            .left
            .map(_.getMessage)
        )
        .flatMap(value => ZIO.fromEither(validate(value, selectedEnvironment)).as(value))
        .mapError(YallmoError.InvalidToolArguments(call.functionKey, _))
      result <- execute(code)
        .mapError(error => YallmoError.ToolExecutionFailed(functionKey, error.getMessage, error))
    } yield result

  val definition: FunctionToolDefinition = ScalamodeToolDefinition.Default

  /** Directives and dependencies are host-owned even in unrestricted source. */
  private[scalamode] def validate(
      code: String,
      selected: ScalaExecutionEnvironment = ScalaExecutionEnvironment.Jvm
  ): Either[String, Unit] =
    if code.trim.isEmpty then Left("code must not be empty")
    else if code.length > 64 * 1024 then Left("code exceeds 65,536 characters")
    else if code.contains("//>") || "import\\s+\\$".r.findFirstIn(code).nonEmpty then
      Left("Scala CLI directives and dependency imports are not supported")
    else
      selected match {
        case ScalaExecutionEnvironment.Jvm | ScalaExecutionEnvironment.JsNode => safe.SafeProgram.validate(code)
        case ScalaExecutionEnvironment.JvmUnrestricted                        => Right(())
      }
}
