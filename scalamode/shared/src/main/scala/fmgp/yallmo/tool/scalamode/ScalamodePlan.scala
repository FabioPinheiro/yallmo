package fmgp.yallmo.tool.scalamode

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}

import fmgp.yallmo.orchestration.ExternalFunctionCall

/** Immutable trusted operation. Backend substitution never reconstructs or widens a captured service descriptor. */
private[scalamode] final case class ScalamodePlan(
    settings: ScalamodeFunction.Settings,
    service: Option[ScalamodeService] = None
) {
  val definition =
    ScalamodeToolDefinition.forEnvironment(settings.executionEnvironment, service.toSeq.flatMap(_.inspections))

  def function(executor: ScalaExecutor): ScalamodeFunction[Any] = new ScalamodeFunction[Any] {
    val definition = ScalamodePlan.this.definition
    override def executionEnvironment = Some(settings.executionEnvironment)
    override def withExecutionEnvironment(selected: ScalaExecutionEnvironment, replacement: ScalaExecutor) =
      Some(copy(settings = settings.copy(executionEnvironment = selected)).function(replacement))
    override def withExecutor(replacement: ScalaExecutor) = Some(function(replacement))
    def execute(call: ExternalFunctionCall) =
      ScalamodeTool.executeWith(call, definition.name, settings.executionEnvironment) { code =>
        val selected = executor.forEnvironment(settings.executionEnvironment)
        zio.ZIO
          .fromOption(selected)
          .orElseFail(
            new UnsupportedOperationException(
              s"Scala execution environment ${settings.executionEnvironment.wire} is unavailable; no fallback"
            )
          )
          .flatMap { engine =>
            service match {
              case None        => engine.execute(code, settings.timeout, settings.maxOutputBytes, settings.dependencies)
              case Some(value) =>
                engine.executeWithServices(
                  code,
                  value,
                  settings.timeout,
                  settings.maxOutputBytes,
                  settings.dependencies
                )
            }
          }
          .map(_.copy(executionEnvironment = Some(settings.executionEnvironment)))
      }
  }
}
