package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema
import fmgp.yallmo.orchestration.ExternalFunctionResult.WorkspaceChanged
import zio.json.JsonCodec

/** Changing directories does not grant permission to select or access an SSH target. */
object WorkspaceToolDefinition extends ToolDefinition {
  val Cwd: FunctionKey = FunctionKey.unsafe("cwd")

  final case class CwdArguments(path: String) derives JsonCodec

  val CwdDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Cwd,
    description = "Validate and change this conversation's working directory in the selected local or SSH workspace. " +
      "Request dependent calls after this succeeds. Failure leaves the selection unchanged.",
    inputSchema = JsonSchema.ObjectSchema(
      Map("path" -> JsonSchema.StringSchema(Some("Relative or absolute directory path in the selected workspace"))),
      required = Set("path"),
      additionalProperties = false
    )
  )

  val cwd = new FunctionContract[CwdArguments, WorkspaceChanged](
    CwdDefinition,
    identity,
    args => FunctionContract.validatePath(args.path)
  )

  override val name: ToolKey = ToolKey.Workspace
  override val functions: Set[FunctionToolDefinition] = Set(CwdDefinition)
}
