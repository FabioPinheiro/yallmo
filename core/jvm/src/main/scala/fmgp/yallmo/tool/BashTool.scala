package fmgp.yallmo.tool

import fmgp.yallmo.model.{WorkspaceContext, YallmoError}
import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall}
import fmgp.yallmo.tool.BashToolDefinition.{Arguments, Result}
import zio.*

import java.nio.file.Path

/** Executes a Bash command in one configured workspace directory.
  *
  * This is an intentionally powerful capability: callers should advertise it only to agents allowed to execute local
  * commands. Standard error is merged with standard output, and returned output is bounded before it is sent back to
  * the model.
  */
final class BashTool(
    workspace: Path = Path.of("").toAbsolutePath.normalize,
    timeout: Duration = 30.seconds,
    maxOutputBytes: Int = BashTool.DefaultMaxOutputBytes
) extends TypedAgentFunction[BashExecutor, Arguments, Result]
    with WorkspaceFunction[BashExecutor] {
  require(timeout > Duration.Zero, "timeout must be positive")
  require(maxOutputBytes > 0, "maxOutputBytes must be positive")

  val contract = BashToolDefinition.bash

  /** Bind the ordinary Bash function to a captured workspace; parsing and rendering remain identical. */
  def inWorkspace(operations: BashExecutor.Workspace): AgentFunction[Any] =
    new TypedAgentFunction[Any, Arguments, Result] {
      val contract = BashToolDefinition.bash
      protected def run(args: Arguments) = executeWith(args)(operations.execute)
    }

  override def inWorkspace(captured: CapturedWorkspace): AgentFunction[BashExecutor] =
    captured.context match {
      case WorkspaceContext.Here       => this
      case WorkspaceContext.Local(cwd) => new BashTool(Path.of(cwd), timeout, maxOutputBytes)
      case WorkspaceContext.SSH(_, _)  =>
        captured.bash match {
          case Some(operations) => inWorkspace(operations)
          case None             =>
            new AgentFunction[Any] {
              val definition = BashTool.definition
              def execute(call: ExternalFunctionCall) =
                ZIO.fail(
                  YallmoError.ToolExecutionFailed(
                    call.functionKey,
                    "SSH Bash is unavailable",
                    new IllegalStateException("No captured SSH executor")
                  )
                )
            }
        }
    }

  protected def run(args: Arguments): ZIO[BashExecutor, YallmoError, Result] =
    executeWith(args)((command, duration, limit) => BashExecutor.execute(command, workspace, duration, limit))

  private def executeWith[R](args: Arguments)(
      execute: (String, Duration, Int) => ZIO[R, Throwable, CommandOutput]
  ): ZIO[R, YallmoError, Result] =
    execute(args.command, args.durationOr(timeout), maxOutputBytes)
      .mapError(error => YallmoError.ToolExecutionFailed(definition.name, error.getMessage, error))
      .map(out => Result(out.exitCode, out.timedOut, out.output, out.truncated))
}

object BashTool {
  val DefaultMaxOutputBytes: Int = 64 * 1024
  val definition: FunctionToolDefinition = BashToolDefinition.ExecuteDefinition
}
