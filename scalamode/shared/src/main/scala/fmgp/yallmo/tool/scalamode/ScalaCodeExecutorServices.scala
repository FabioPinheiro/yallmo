package fmgp.yallmo.tool.scalamode

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}

import fmgp.yallmo.orchestration.ExternalFunctionResult
import zio.*

/** API-only opt-in for executors accepting explicit host-authored service contexts. */
trait ScalaCodeExecutorServices { self: ScalaExecutor =>
  def executeWithServices[R <: ScalamodeService](
      code: String,
      services: R,
      timeout: Duration,
      maxOutputBytes: Int,
      dependencies: Seq[String] = ScalaExecutor.DefaultDependencies
  ): Task[ExternalFunctionResult.ScalaMode]
}

/** Base-only custom executors fail closed without invoking pure execution or service transport. */
extension (executor: ScalaExecutor)
  def executeWithServices[R <: ScalamodeService](
      code: String,
      services: R,
      timeout: Duration,
      maxOutputBytes: Int,
      dependencies: Seq[String] = ScalaExecutor.DefaultDependencies
  ): Task[ExternalFunctionResult.ScalaMode] =
    executor match {
      case capable: ScalaCodeExecutorServices =>
        capable.executeWithServices(code, services, timeout, maxOutputBytes, dependencies)
      case _ =>
        ZIO.fail(new UnsupportedOperationException("Service Scala execution is not enabled"))
    }
