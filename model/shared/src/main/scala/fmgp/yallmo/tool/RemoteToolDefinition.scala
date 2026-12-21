package fmgp.yallmo.tool

import fmgp.yallmo.model.MachineId
import fmgp.yallmo.model.llm.JsonSchema
import fmgp.yallmo.orchestration.ExternalFunctionResult
import zio.json.JsonCodec

/** SSH routing controls only; directory changes, file operations and Bash have separate permissions. */
object RemoteToolDefinition extends ToolDefinition {
  override val name: ToolKey = ToolKey.RemoteWorkspace
  val Connect: FunctionKey = FunctionKey.unsafe("remoteConnect")
  val Status: FunctionKey = FunctionKey.unsafe("remoteStatus")
  val Disconnect: FunctionKey = FunctionKey.unsafe("remoteDisconnect")

  final case class ConnectArguments(target: MachineId) derives JsonCodec
  final case class NoArguments() derives JsonCodec

  def changesWorkspace(key: FunctionKey): Boolean =
    key == Connect || key == WorkspaceToolDefinition.Cwd || key == Disconnect

  private def control(key: FunctionKey, description: String, argument: Option[String] = None) =
    FunctionToolDefinition(
      key,
      description,
      JsonSchema.ObjectSchema(
        argument.map(_ -> JsonSchema.StringSchema()).toMap,
        required = argument.toSet,
        additionalProperties = false
      )
    )

  val connect = new FunctionContract[ConnectArguments, ExternalFunctionResult.WorkspaceChanged](
    control(
      Connect,
      "Connect a configured named SSH target, validate its directory, then select it for this conversation. Order workspace changes before dependent calls. Bash and file permissions are separate; Git functions are blocked remotely.",
      Some("target")
    ),
    identity,
    args => Either.cond(FunctionContract.validText(MachineId.value(args.target)), (), "Invalid UTF-8 target")
  )
  val status = new FunctionContract[NoArguments, String](
    control(Status, "Show this conversation's workspace routing and transport state without connecting."),
    ExternalFunctionResult(_)
  )
  val disconnect = new FunctionContract[NoArguments, ExternalFunctionResult.WorkspaceChanged](
    control(
      Disconnect,
      "Return this conversation to local routing. Already-running calls finish on their captured workspace."
    ),
    identity
  )

  override val functions: Set[FunctionToolDefinition] =
    Set(connect.definition, status.definition, disconnect.definition)
}
