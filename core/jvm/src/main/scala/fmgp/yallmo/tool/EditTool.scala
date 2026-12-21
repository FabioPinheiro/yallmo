package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.tool.FilesystemWriteToolDefinition.{EditArguments, Replacement}
import java.nio.charset.StandardCharsets.UTF_8
import zio.*

final class EditTool extends WorkspaceFileTool[EditArguments](FilesystemWriteToolDefinition.edit) {
  import EditTool.*

  protected def run(args: EditArguments): ZIO[WorkspaceFiles, YallmoError, String] =
    withFile(args.path, mutate = true) { file =>
      for {
        bytes <- file.readBytes.take(MaxFileBytes + 1L).runCollect
        _ <- ZIO
          .fail(FsError.InvalidArgument(s"File exceeds the $MaxFileBytes byte edit limit"))
          .when(bytes.size > MaxFileBytes)
        original <- decode(bytes)
        change <- plan(original, args.edits)
        _ <- file.replace(Chunk.fromArray(change.content.getBytes(UTF_8)), createParents = false)
      } yield change.diff
    }
}

object EditTool {
  private[tool] val MaxFileBytes = 4 * 1024 * 1024

  private final case class Region(start: Int, end: Int, replacement: String)
  private final case class Change(content: String, diff: String)

  private def plan(original: String, edits: Vector[Replacement]): IO[FsError, Change] = {
    val start = if original.startsWith("\ufeff") then 1 else 0
    // Translate pasted newlines only for files with a single convention. In mixed files, use literal regions so
    // normalizing a requested LF cannot silently select a different CRLF occurrence.
    val crlf = original.contains("\r\n")
    val lf = original.replace("\r\n", "").contains('\n')
    def adapt(text: String): String =
      if crlf && !lf then text.replace("\r\n", "\n").replace("\n", "\r\n")
      else if lf && !crlf then text.replace("\r\n", "\n")
      else text
    for {
      regions <- ZIO.foreach(edits.zipWithIndex) { (edit, index) =>
        val old = adapt(edit.oldText)
        val at = original.indexOf(old, start)
        if at < 0 then ZIO.fail(FsError.InvalidArgument(s"Edit ${index + 1}: oldText not found in original file"))
        else if original.indexOf(old, at + 1) >= 0 then
          ZIO.fail(FsError.InvalidArgument(s"Edit ${index + 1}: oldText matches more than once"))
        else ZIO.succeed(Region(at, at + old.length, adapt(edit.newText)))
      }
      sorted = regions.sortBy(_.start)
      _ <- ZIO
        .fail(FsError.InvalidArgument("Edit regions overlap in original file"))
        .when(sorted.zip(sorted.tail).exists((a, b) => a.end > b.start))
    } yield render(original, sorted)
  }

  private def render(original: String, sorted: Vector[Region]): Change = {
    val output = new java.lang.StringBuilder
    val diff = new StringBuilder(s"Applied ${sorted.size} edit(s).")
    var cursor = 0
    var line = 1
    for (region, i) <- sorted.zipWithIndex do {
      output.append(original, cursor, region.start).append(region.replacement)
      if i < 8 then {
        line += original.substring(cursor, region.start).count(_ == '\n')
        val removed = original.substring(region.start, region.end)
        diff.append(s"\n@@ line $line @@\n${preview('-', removed)}\n${preview('+', region.replacement)}")
        line += removed.count(_ == '\n')
      }
      cursor = region.end
    }
    if sorted.size > 8 then diff.append("\n[Diff truncated.]")
    Change(output.append(original, cursor, original.length).toString, diff.result())
  }

  private def preview(sign: Char, text: String): String = {
    val prefix = s"$sign "
    val snippet =
      if text.length <= 256 then text else text.substring(0, if text(255).isHighSurrogate then 255 else 256) + "…"
    prefix + snippet.replace("\r\n", "\n").replace("\n", s"\n$prefix")
  }
}
