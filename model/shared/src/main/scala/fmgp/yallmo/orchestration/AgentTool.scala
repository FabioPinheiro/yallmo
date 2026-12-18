package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.scalamode.ScalamodeFunction
import fmgp.yallmo.model.{WorkspaceContext, YallmoError}
import fmgp.yallmo.tool.{ToolDefinition, FunctionToolDefinition}
import zio.*

/** A trusted external capability that an agent may request.
  *
  * The runner checks the advertised definition before invocation. Implementations must validate model-produced
  * `argumentsJson` at their own boundary.
  */
trait AgentFunction[-R] {
  def definition: FunctionToolDefinition

  def execute(call: ExternalFunctionCall): ZIO[R, YallmoError, ExternalFunctionResult]

  /** Pure routing policy applied to one accepted-history snapshot, never to speculative calls in a batch. */
  private[yallmo] def workspaceFor(current: WorkspaceContext): WorkspaceContext = {
    val _ = current
    WorkspaceContext.Here
  }

  /** A non-default location must be honored explicitly, never ignored by a host-bound implementation. */
  private[yallmo] def executeAt(
      call: ExternalFunctionCall,
      workspace: WorkspaceContext
  ): ZIO[R, YallmoError, ExternalFunctionResult] =
    if workspace == WorkspaceContext.Here then execute(call)
    else ZIO.fail(YallmoError.InvalidToolArguments(call.functionKey, "This tool cannot change workspace"))

  /** Let integrated functions preserve their invocation-time bindings when startup supplies their dependencies. */
  private[yallmo] def bindEnvironment[R1 <: R](environment: ZEnvironment[R1]): AgentFunction[Any] =
    new AgentFunction[Any] {
      val definition = AgentFunction.this.definition
      def execute(call: ExternalFunctionCall) = AgentFunction.this.execute(call).provideEnvironment(environment)
      override private[yallmo] def workspaceFor(current: WorkspaceContext) =
        AgentFunction.this.workspaceFor(current)
      override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) =
        AgentFunction.this.executeAt(call, workspace).provideEnvironment(environment)
    }
}

/** A tool binds implementations for its declared function keys. Each function retains its own execution boundary.
  * Resolution validates exact declaration/implementation agreement before exposing the tool to a wiring stage.
  */
final case class AgentTool[-R](definition: ToolDefinition, functions: Chunk[AgentFunction[R]]) {
  def name: fmgp.yallmo.tool.ToolKey = definition.name
}

/** A resolution-time transformation of the permitted tool catalog, composable inside Agent.toolWirings. */
type ToolWiring = Seq[AgentTool[RunContext]] => IO[YallmoError, Seq[AgentTool[RunContext]]]

object AgentTool {

  /** Bind the available implementations to memberships explicitly declared by tools. */
  def group[R](definitions: Chunk[ToolDefinition], functions: Chunk[AgentFunction[R]]): Chunk[AgentTool[R]] =
    ToolDefinition.available(definitions, functions.map(_.definition)).map { definition =>
      AgentTool(definition, functions.filter(function => definition.functions.contains(function.definition)))
    }
}

object AgentFunction {
  def provideEnvironment[R](tool: AgentFunction[R], environment: ZEnvironment[R]): AgentFunction[Any] =
    ScalamodeFunction.from(tool) match {
      case Some(integrated) => ScalamodeFunction.provideEnvironment(integrated, environment)
      case None             => tool.bindEnvironment(environment)
    }
}
