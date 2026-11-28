package fmgp.yallmo.tool.scalamode

/** Prepared source is data shared with the host driver, not an execution or policy interface. */
private[scalamode] final case class PreparedScalaSource(source: String, preambleLines: Int)

private[scalamode] object ScalamodeSources {
  def prepare(
      code: String,
      binding: Option[ScalamodeService.Binding],
      selected: ScalaExecutionEnvironment
  ): PreparedScalaSource = {
    val preamble = selected match {
      case ScalaExecutionEnvironment.Jvm | ScalaExecutionEnvironment.JsNode => safe.SafeProgram.preamble(binding)
      case ScalaExecutionEnvironment.JvmUnrestricted => unrestricted.UnrestrictedProgram.preamble(binding)
    }
    PreparedScalaSource(preamble + code + "\n  }\n}\n", preamble.count(_ == '\n'))
  }

  private[scalamode] def declarations(binding: Option[ScalamodeService.Binding]): String = binding match {
    case None         => "object ScalamodeSnippet {\ndef result(using zio.Trace) = {\n"
    case Some(config) =>
      s"import ${config.errorType}\n" +
        "object ScalamodeSnippet {\n" +
        s"def result(${config.parameter}: ${config.apiTypes.mkString(" & ")})(using zio.Trace, zio.CanFail[${config.errorType}]) = {\n" +
        config.constants.map { constant =>
          s"val ${constant.parameter}: ${constant.apiTypes.head} = ${constant.apiTypes.head.stripSuffix(".type")}\n"
        }.mkString
  }
}
