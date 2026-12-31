package fmgp.yallmo.tool

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.tool.FilesystemWriteToolDefinition.WriteArguments
import java.nio.charset.StandardCharsets.UTF_8
import zio.*

final class WriteTool extends WorkspaceFileTool[WriteArguments, String](FilesystemWriteToolDefinition.write) {
  protected def run(args: WriteArguments): ZIO[WorkspaceFiles, YallmoError, String] = {
    val bytes = Chunk.fromArray(args.content.getBytes(UTF_8))
    withFile(args.path, mutate = true)(_.replace(bytes, createParents = true).as(s"Wrote ${bytes.size} bytes."))
  }
}
