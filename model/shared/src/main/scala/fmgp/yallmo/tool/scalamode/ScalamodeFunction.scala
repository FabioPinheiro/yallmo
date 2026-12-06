package fmgp.yallmo.tool.scalamode

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}

import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall}
import zio.*

/** Explicit integration, never inferred from a tool's name or schema. Opaque custom functions remain opaque. */
trait ScalamodeFunction[-R] extends AgentFunction[R] {
  def executionEnvironment: Option[ScalaExecutionEnvironment] = None

  /** Replace only the execution engine, retaining this operation's definition, capabilities and guards. */
  def withExecutor(executor: ScalaExecutor): Option[ScalamodeFunction[R]] = None

  /** Explicit host selection, distinct from replacing the engine within a captured environment. */
  def withExecutionEnvironment(
      selected: ScalaExecutionEnvironment,
      executor: ScalaExecutor
  ): Option[ScalamodeFunction[R]] = None

  /** Opt-in for unbound defaults. The transformation receives the original trusted configuration. */
  def bindDefaultScalamode[R1 <: R](binding: ScalamodeFunction.DefaultBinding[R1]): Option[ScalamodeFunction[R1]] = None
}

object ScalamodeFunction {
  final case class Settings(
      timeout: Duration,
      maxOutputBytes: Int,
      dependencies: Seq[String],
      executionEnvironment: ScalaExecutionEnvironment = ScalaExecutionEnvironment.Jvm
  )
  trait DefaultBinding[-R] {
    def bind(settings: Settings): ScalamodeFunction[R]
  }

  /** Forward integration structurally; never reconstruct a function from its inspection metadata. */
  def provideEnvironment[R](tool: ScalamodeFunction[R], environment: ZEnvironment[R]): ScalamodeFunction[Any] =
    new ScalamodeFunction[Any] {
      val definition = tool.definition
      override def executionEnvironment = tool.executionEnvironment
      def execute(call: ExternalFunctionCall) = tool.execute(call).provideEnvironment(environment)
      override def withExecutor(executor: ScalaExecutor) =
        tool.withExecutor(executor).map(provideEnvironment(_, environment))
      override def withExecutionEnvironment(selected: ScalaExecutionEnvironment, executor: ScalaExecutor) =
        tool.withExecutionEnvironment(selected, executor).map(provideEnvironment(_, environment))
      override def bindDefaultScalamode[R1 <: Any](binding: DefaultBinding[R1]) =
        tool.bindDefaultScalamode[R & R1](binding).map(providePartialEnvironment[R, R1](_, environment))
    }

  /** Discharge only captured infrastructure; invocation-local requirements remain in the type. */
  private def providePartialEnvironment[R, R1](
      tool: ScalamodeFunction[R & R1],
      environment: ZEnvironment[R]
  ): ScalamodeFunction[R1] = new ScalamodeFunction[R1] {
    val definition = tool.definition
    override def executionEnvironment = tool.executionEnvironment
    def execute(call: ExternalFunctionCall) =
      tool.execute(call).provideSomeEnvironment[R1](_.unionAll(environment))
    override def withExecutor(executor: ScalaExecutor) =
      tool.withExecutor(executor).map(providePartialEnvironment[R, R1](_, environment))
    override def withExecutionEnvironment(selected: ScalaExecutionEnvironment, executor: ScalaExecutor) =
      tool.withExecutionEnvironment(selected, executor).map(providePartialEnvironment[R, R1](_, environment))
    override def bindDefaultScalamode[R2 <: R1](binding: DefaultBinding[R2]) =
      tool.bindDefaultScalamode[R & R2](binding).map(providePartialEnvironment[R, R2](_, environment))
  }

  def from[R](function: AgentFunction[R]): Option[ScalamodeFunction[R]] = function match {
    // R is erased, but both interfaces have the same environment requirement.
    case integrated: ScalamodeFunction[R] @unchecked => Some(integrated)
    case _                                           => None
  }
}
