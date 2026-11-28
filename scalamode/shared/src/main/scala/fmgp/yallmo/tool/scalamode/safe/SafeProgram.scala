package fmgp.yallmo.tool.scalamode.safe

import fmgp.yallmo.tool.scalamode.{ScalamodeService, ScalamodeSources}

/** Conservative lexical checks supplement the compiler's safe mode, including in literals/comments. */
private[scalamode] object SafeProgram {
  def validate(code: String): Either[String, Unit] =
    if code.contains("\\u") || code.contains('@') || code.contains('`') ||
      "\\b(language|unsafe|assumeSafe)\\b".r.findFirstIn(code).nonEmpty
    then Left("Annotations, Unicode escapes, backticks and compiler safety overrides are not supported")
    else Right(())

  def preamble(binding: Option[ScalamodeService.Binding]): String =
    "import scala.language.experimental.safe\n" +
      "import fmgp.yallmo.tool.scalamode.{ScalaToolApi as tool}\nimport tool.*\n" +
      ScalamodeSources.declarations(binding)
}
