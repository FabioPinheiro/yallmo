package fmgp.yallmo.tool

import fmgp.yallmo.model.{WorkspaceContext, YallmoError}
import fmgp.yallmo.orchestration.*
import zio.*

/** One invocation's captured selection. Its owner holds any transport lease until the invocation finishes. Missing SSH
  * operations must fail closed, never use a local binding.
  */
final case class CapturedWorkspace(
    context: WorkspaceContext,
    bash: Option[BashExecutor.Workspace] = None,
    files: Option[WorkspaceFiles] = None
) {

  /** Local-only tools keep their original binding for Here and must never execute on the host for SSH. */
  private[tool] def localOnly[R](tool: AgentFunction[R])(at: String => AgentFunction[R]): AgentFunction[R] =
    context match {
      case WorkspaceContext.Here       => tool
      case WorkspaceContext.Local(cwd) => at(cwd)
      case WorkspaceContext.SSH(_, _)  =>
        new AgentFunction[R] {
          val definition = tool.definition
          def execute(call: ExternalFunctionCall) = {
            val message =
              "This project operation is unavailable in an SSH workspace; use authorized Bash or disconnect explicitly"
            ZIO.fail(YallmoError.ToolExecutionFailed(call.functionKey, message, new IllegalStateException(message)))
          }
        }
    }
}

/** Common invocation seam for workspace-aware tools, including independently rooted local capabilities. Bindings must
  * preserve this seam rather than replacing an implementation at conversation-selection time.
  */
trait WorkspaceFunction[-R] extends AgentFunction[R] {
  override private[yallmo] def workspaceFor(current: WorkspaceContext): WorkspaceContext = current

  def inWorkspace(workspace: CapturedWorkspace): AgentFunction[R]

  /** Local cwd applies only to supporting tools; rooted reads retain their binding. Unauthorized SSH fails closed. */
  override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) =
    ZIO
      .attempt(inWorkspace(CapturedWorkspace(workspace)))
      .mapError(_ => YallmoError.InvalidToolArguments(call.functionKey, "Invalid workspace directory"))
      .flatMap(_.execute(call))

  override private[yallmo] def bindEnvironment[R1 <: R](environment: ZEnvironment[R1]): WorkspaceFunction[Any] =
    new WorkspaceFunction.Bound(this, environment)
}

object WorkspaceFunction {

  /** Keep the implementation, not just its name, so private roots can be applied to stock reads without substituting a
    * custom tool or losing its guards. Nested environment bindings preserve the same original.
    */
  private[yallmo] final class Bound[R](tool: WorkspaceFunction[R], environment: ZEnvironment[R])
      extends WorkspaceFunction[Any] {
    val definition = tool.definition
    val original: WorkspaceFunction[?] = tool match {
      case bound: Bound[?] => bound.original
      case _               => tool
    }
    override private[yallmo] def workspaceFor(current: WorkspaceContext) = tool.workspaceFor(current)
    def execute(call: ExternalFunctionCall) = tool.execute(call).provideEnvironment(environment)
    def inWorkspace(workspace: CapturedWorkspace): AgentFunction[Any] =
      AgentFunction.provideEnvironment(tool.inWorkspace(workspace), environment)
  }

  /** Preserve a trusted/custom local implementation unchanged; selection cannot silently run it on the host. */
  def localOnly[R](tool: AgentFunction[R]): WorkspaceFunction[R] = new WorkspaceFunction[R] {
    val definition = tool.definition
    def execute(call: ExternalFunctionCall) = tool.execute(call)
    def inWorkspace(workspace: CapturedWorkspace): AgentFunction[R] = workspace.localOnly(tool)(_ => tool)
  }
}
