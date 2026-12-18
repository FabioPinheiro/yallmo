package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema

/** Conversation controls only; commands continue to use ordinary Bash with its separate permission.
  *
  * TODO REVIEW Maybe consider renaming these to WorkspaceToolDefinition
  */
object RemoteToolDefinition extends ToolDefinition {
  override val name: ToolKey = ToolKey.unsafe("remote")
  val Connect: FunctionKey = FunctionKey.unsafe("remoteConnect")
  val Status: FunctionKey = FunctionKey.unsafe("remoteStatus")
  val Chdir: FunctionKey = FunctionKey.unsafe("remoteChdir")
  val Disconnect: FunctionKey = FunctionKey.unsafe("remoteDisconnect")

  def changesWorkspace(key: FunctionKey): Boolean = key == Connect || key == Chdir || key == Disconnect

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

  override val functions: Set[FunctionToolDefinition] = Set(
    control(
      Connect,
      "Connect a configured named SSH target, validate its directory, then select it for this conversation. Order workspace changes before dependent calls. Bash permission is separate; project file/Git functions are blocked remotely.",
      Some("target")
    ),
    control(Status, "Show this conversation's workspace routing and transport state without connecting."),
    control(
      Chdir,
      "Validate and select an absolute remote POSIX directory on the selected target. No tilde expansion. Leaves selection unchanged on failure.",
      Some("directory")
    ),
    control(
      Disconnect,
      "Return this conversation to local routing. Already-running calls finish on their captured workspace."
    )
  )
}
