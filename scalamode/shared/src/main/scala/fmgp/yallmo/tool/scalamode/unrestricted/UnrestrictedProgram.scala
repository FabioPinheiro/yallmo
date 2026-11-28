package fmgp.yallmo.tool.scalamode.unrestricted

import fmgp.yallmo.tool.scalamode.{ScalamodeService, ScalamodeSources}

/** Ordinary JVM Scala: deliberately no safe import or restricted facade. */
private[scalamode] object UnrestrictedProgram {
  // Reviewed safe-compatible service signatures are experimental; this annotation enables their use, not safe mode.
  def preamble(binding: Option[ScalamodeService.Binding]): String =
    "import zio.*\n" + ScalamodeSources
      .declarations(binding)
      .replace(
        "object ScalamodeSnippet",
        "@scala.annotation.experimental\nobject ScalamodeSnippet"
      )
}
