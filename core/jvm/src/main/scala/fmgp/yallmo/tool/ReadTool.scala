package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.tool.FilesystemToolDefinition.ReadArguments
import zio.*

final class ReadTool extends WorkspaceFileTool[ReadArguments, String](FilesystemToolDefinition.read) {
  import ReadTool.*

  protected def run(args: ReadArguments): ZIO[WorkspaceFiles, YallmoError, String] =
    withFile(args.path)(page(_, args.offset.getOrElse(1), args.limit.getOrElse(MaxLines).min(MaxLines)))

  // LF is never part of a multibyte UTF-8 character. Skip without buffering and look ahead one byte to distinguish
  // a complete last page from a truncated page. Only decode complete lines when the byte cap cuts through a line.
  private def page(file: WorkspaceFiles.File, offset: Int, limit: Int): IO[FsError, String] = ZIO.suspendSucceed {
    var skip = offset - 1
    var lines = 0
    var more = false
    file.readBytes
      .dropWhile { byte =>
        val skipping = skip > 0
        if skipping && byte == '\n' then skip -= 1
        skipping
      }
      .take(MaxBytes + 1L)
      .takeUntil { byte =>
        more = lines == limit
        if !more && byte == '\n' then lines += 1
        more
      }
      .runCollect
      .flatMap { bytes =>
        if bytes.isEmpty && offset > 1 then ZIO.fail(FsError.InvalidArgument(s"offset $offset is beyond end of file"))
        else if !more && bytes.length <= MaxBytes then decode(bytes)
        else {
          val full = bytes.dropRight(1)
          val end = full.lastIndexOf('\n'.toByte) + 1
          if end == 0 then ZIO.fail(FsError.InvalidArgument(s"Line $offset exceeds the $MaxBytes byte read limit"))
          else decode(full.take(end)).map(_ + s"\n[Use offset=${offset.toLong + full.count(_ == '\n')} to continue.]")
        }
      }
  }
}

object ReadTool {
  private[tool] val MaxLines = 2000
  private[tool] val MaxBytes = 50 * 1024
}
