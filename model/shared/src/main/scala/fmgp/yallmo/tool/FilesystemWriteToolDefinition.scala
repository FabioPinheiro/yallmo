package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema
import fmgp.yallmo.orchestration.ExternalFunctionResult
import zio.json.JsonCodec

/** File mutations are a separate capability from workspace reads. */
object FilesystemWriteToolDefinition extends ToolDefinition {
  val Write: FunctionKey = FunctionKey.unsafe("write")
  val Edit: FunctionKey = FunctionKey.unsafe("edit")

  final case class WriteArguments(path: String, content: String) derives JsonCodec

  val WriteDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Write,
    description = "Create or overwrite a UTF-8 file in the selected workspace, creating missing parent directories.",
    inputSchema = JsonSchema.ObjectSchema(
      Map(
        "path" -> FilesystemToolDefinition.filePath,
        "content" -> JsonSchema.StringSchema(Some("Complete file contents"))
      ),
      required = Set("path", "content"),
      additionalProperties = false
    )
  )

  val write = FunctionContract.text[WriteArguments](
    WriteDefinition,
    args =>
      for {
        _ <- FunctionContract.validatePath(args.path)
        _ <- Either.cond(FunctionContract.validText(args.content), (), "content must be valid UTF-8")
      } yield ()
  )

  final case class Replacement(oldText: String, newText: String) derives JsonCodec
  final case class EditArguments(path: String, edits: Vector[Replacement]) derives JsonCodec
  val MaxArgumentChars = 1024 * 1024
  val MaxEdits = 128

  val EditDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Edit,
    description = "Apply exact text replacements to a UTF-8 file in the selected workspace. " +
      "Each oldText must match exactly once in the original file. Matches must not overlap.",
    inputSchema = JsonSchema.ObjectSchema(
      Map(
        "path" -> FilesystemToolDefinition.filePath,
        "edits" -> JsonSchema.ArraySchema(
          JsonSchema.ObjectSchema(
            Map(
              "oldText" -> JsonSchema.StringSchema(Some("Exact text to replace")),
              "newText" -> JsonSchema.StringSchema(Some("Replacement text"))
            ),
            required = Set("oldText", "newText"),
            additionalProperties = false
          ),
          Some("One or more replacements")
        )
      ),
      required = Set("path", "edits"),
      additionalProperties = false
    )
  )

  val edit = new FunctionContract[EditArguments, ExternalFunctionResult.FileEdited](
    EditDefinition,
    identity,
    args =>
      for {
        _ <- FunctionContract.validatePath(args.path)
        _ <- Either.cond(args.edits.nonEmpty && args.edits.size <= MaxEdits, (), s"Expected 1 to $MaxEdits edits")
        _ <- Either.cond(args.edits.forall(_.oldText.nonEmpty), (), "oldText must not be empty")
        _ <- Either.cond(
          args.edits.forall(e => FunctionContract.validText(e.oldText) && FunctionContract.validText(e.newText)),
          (),
          "Edit text must be valid UTF-8"
        )
      } yield (),
    maxArgumentChars = MaxArgumentChars
  )

  override val name: ToolKey = ToolKey.FilesystemWrite
  override val functions: Set[FunctionToolDefinition] = Set(WriteDefinition, EditDefinition)
}
