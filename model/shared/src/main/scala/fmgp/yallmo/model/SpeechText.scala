package fmgp.yallmo.model

/** Plain speech projection shared by the browser and the server. Never changes the stored message. Block announcements
  * end in punctuation for a natural pause and a local synthesis boundary.
  */
object SpeechText {
  private val prefix = """^(?:>\s*)*(?:#{1,6}\s+|[-*+]\s+|\d+[.)]\s+)?""".r
  private val link = """!?\[([^\[\]]*)\]\([^()]*\)""".r
  private val tag = """</?[A-Za-z][A-Za-z0-9-]*(?:\s[^<>]*)?/?>""".r
  private val emphasis = """(^|\s)([*_])([^*_]+)\2(?=\s|[.,!?:;]|$)""".r
  private val separator = """:?-+:?""".r
  private val rule = """(?:-{3,}|\*{3,}|_{3,})""".r
  private val fence = """(`{3,}|~{3,})(.*)""".r

  private def clean(line: String): String = {
    val plain = tag.replaceAllIn(prefix.replaceFirstIn(line, ""), "")
    val labels = link
      .replaceAllIn(plain, "$1")
      .replace("**", "")
      .replace("__", "")
      .replace("~~", "")
      .replace("`", "")
    emphasis.replaceAllIn(labels, "$1$3").trim
  }

  private def cells(line: String): Array[String] =
    line.stripPrefix("|").stripSuffix("|").split("\\|", -1).map(_.trim)

  private def table(header: String, divider: String): Boolean =
    header.contains('|') && divider.contains('|') && {
      val columns = cells(divider)
      columns.forall(separator.matches) && columns.length == cells(header).length
    }

  def prepare(text: String): String = {
    val lines = text.linesIterator.map(_.trim).buffered
    val result = new StringBuilder
    def append(value: String): Unit = if value.nonEmpty then {
      if result.nonEmpty then result.append('\n')
      result.append(value)
    }
    def announce(label: String): Unit = {
      if result.nonEmpty && !".!?".contains(result.last) then result.append('.')
      append(label + ".")
    }
    while lines.hasNext do {
      lines.next() match {
        case fence(marker, info) =>
          val language = info.trim.takeWhile(c => !c.isWhitespace)
          announce(if language.equalsIgnoreCase("mermaid") then "Diagram" else "Code block")
          while lines.hasNext && !(lines.head.startsWith(marker) && lines.head.forall(_ == marker.head)) do lines.next()
          if lines.hasNext then lines.next()
        case line if lines.hasNext && table(line, lines.head) =>
          val title = clean(cells(line).head)
          announce(if title.isEmpty then "Table" else s"$title table")
          lines.next()
          while lines.hasNext && lines.head.contains('|') do lines.next()
        case line if !rule.matches(line) => append(clean(line))
        case _                           => ()
      }
    }
    result.result()
  }
}
