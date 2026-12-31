package fmgp.yallmo.tool

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.tool.FilesystemToolDefinition.LsArguments
import java.nio.charset.StandardCharsets.UTF_8
import zio.*

final class LsTool extends WorkspaceFileTool[LsArguments, String](FilesystemToolDefinition.ls) {
  protected def run(args: LsArguments): ZIO[WorkspaceFiles, YallmoError, String] =
    withFile(args.directory) { file =>
      val listing = new LsTool.Listing(args.entryLimit)
      file.foreachEntry(listing.visit).as(listing.render)
    }
}

object LsTool {
  // Directory iteration order is arbitrary. Keep only the alphabetically first entries that could fit in a page.
  private final class Listing(limit: Int) {
    private val capacity = limit.min(ReadTool.MaxBytes / 2 + 1)
    private given Ordering[(String, Boolean)] {
      def compare(a: (String, Boolean), b: (String, Boolean)): Int = {
        val insensitive = a._1.compareToIgnoreCase(b._1)
        if insensitive == 0 then a._1.compareTo(b._1) else insensitive
      }
    }
    private val first = scala.collection.mutable.PriorityQueue.empty[(String, Boolean)]
    private var more = false

    def visit(name: String, directory: Boolean): Unit = {
      first.enqueue((name, directory))
      if first.size > capacity then {
        first.dequeue()
        more = true
      }
    }

    def render: String = {
      if first.isEmpty then return "(empty directory)"
      val output = new StringBuilder
      var remaining = ReadTool.MaxBytes
      for (name, directory) <- first.dequeueAll.reverseIterator.takeWhile(_ => remaining >= 0) do {
        val line = if directory then name + "/" else name
        remaining -= line.getBytes(UTF_8).length + (if output.nonEmpty then 1 else 0)
        if remaining >= 0 then {
          if output.nonEmpty then output.append('\n')
          output.append(line)
        }
      }
      if remaining < 0 then output.append("\n\n[50 KiB limit reached]")
      else if more then output.append(s"\n\n[Entry limit reached ($limit). Use limit=${limit.toLong * 2} for more]")
      output.result()
    }
  }
}
