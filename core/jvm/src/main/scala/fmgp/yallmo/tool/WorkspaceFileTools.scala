package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import fmgp.yallmo.model.{WorkspaceContext, YallmoError}
import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import zio.*

/** Direct calls use the configured adapter. A selected destination must supply its own captured adapter. Wrap an
  * independently rooted binding in WorkspaceFunction.localOnly to retain its root instead of following selection.
  *
  * @tparam A
  *   The tool's argument type (e.g. `ReadArguments`). The contract decodes and validates the JSON before passing an
  *   instance of `A` to `run`.
  */
abstract class WorkspaceFileTool[A] private[tool] (val contract: FunctionContract[A, String])
    extends TypedAgentFunction[WorkspaceFiles, A, String]
    with WorkspaceFunction[WorkspaceFiles] {
  final def inWorkspace(captured: CapturedWorkspace): AgentFunction[WorkspaceFiles] = captured.files match {
    case Some(files) => AgentFunction.provideEnvironment(this, ZEnvironment(files))
    case None if captured.context == WorkspaceContext.Here => this
    case None                                              =>
      new AgentFunction[Any] {
        val definition = WorkspaceFileTool.this.definition
        def execute(call: ExternalFunctionCall) =
          ZIO.fail(
            WorkspaceFileTool.failure(call.functionKey, FsError.InvalidArgument("Workspace files are unavailable"))
          )
      }
  }

  protected final def withFile(path: String, mutate: Boolean = false)(
      use: WorkspaceFiles.File => IO[FsError, String]
  ): ZIO[WorkspaceFiles, YallmoError, String] =
    ZIO.serviceWithZIO[WorkspaceFiles] { files =>
      val operation = ZIO.suspendSucceed(files.withFile(path)(use))
      (if mutate then WorkspaceFileTool.mutations.withPermit(operation) else operation)
        .mapError(WorkspaceFileTool.failure(definition.name, _))
    }

  protected final def decode(bytes: Chunk[Byte]): IO[FsError, String] =
    ZIO
      .attempt(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toArray)).toString)
      .mapError(_ => FsError.InvalidArgument("File is not valid UTF-8"))
}

private object WorkspaceFileTool {
  def failure(key: FunctionKey, error: FsError): YallmoError =
    YallmoError.ToolExecutionFailed(key, error.toString, new java.io.IOException(error.toString))

  // Aliases and independent captures can address the same file. Serialize the entire read/validate/replace transaction
  // across write and edit instances, not just the final replacement or one spelling of a path.
  private val mutations = Unsafe.unsafe { unsafe ?=> Semaphore.unsafe.make(1) }
}
