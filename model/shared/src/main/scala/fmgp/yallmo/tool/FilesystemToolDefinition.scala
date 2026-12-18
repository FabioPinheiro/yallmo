package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema

/** Stable callable identifiers and membership declared by this tool, independent of its runtime bindings. */
object FilesystemToolDefinition extends ToolDefinition {
  val ReadFile: FunctionKey = FunctionKey.unsafe("readFile")
  val ListFiles: FunctionKey = FunctionKey.unsafe("listFiles")

  val pathSchema: JsonSchema.ObjectSchema = JsonSchema.ObjectSchema(
    Map(
      "path" -> JsonSchema.StringSchema(
        Some(
          "Path relative to the configured local filesystem root; . denotes that root. Empty paths, absolute paths, parent traversal (..) and symlinks are forbidden. Local workspace selection does not relocate this root; SSH file access is unavailable."
        )
      )
    ),
    required = Set("path"),
    additionalProperties = false
  )

  val ReadFileDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = ReadFile,
    description =
      "Read a UTF-8 file relative to the configured local filesystem root. Absolute paths, parent traversal and symlinks are forbidden. Local workspace selection does not relocate the root. Unavailable when SSH is selected.",
    inputSchema = pathSchema
  )

  val ListFilesDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = ListFiles,
    description =
      "List sorted direct entries relative to the configured local filesystem root; use . for that root. Absolute paths, parent traversal and symlinks are forbidden. Local workspace selection does not relocate the root. Unavailable when SSH is selected.",
    inputSchema = pathSchema
  )

  override val name: ToolKey = ToolKey.Filesystem
  override val functions: Set[FunctionToolDefinition] = Set(ReadFileDefinition, ListFilesDefinition)
}
