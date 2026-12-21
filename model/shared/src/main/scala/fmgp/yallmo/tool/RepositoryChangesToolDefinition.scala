package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema
import zio.Chunk

/** Stable callable identifiers and membership declared by this tool, independent of its runtime bindings. */
object RepositoryChangesToolDefinition extends ToolDefinition {
  val Inspect: FunctionKey = FunctionKey.unsafe("repositoryChanges")

  val InspectDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Inspect,
    description = "Inspect Git status or fetch a unified patch without modifying the repository. " +
      "For a particular file, pass its path with staged or unstaged. To show a patch to the user, " +
      "put output in a Markdown diff code block and say if truncated is true.",
    inputSchema = JsonSchema.ObjectSchema(
      Map(
        "view" -> JsonSchema.StringSchema(
          Some("Repository view: status, unstaged (working tree), or staged (index ready to commit)"),
          Chunk("status", "unstaged", "staged")
        ),
        "path" -> JsonSchema.StringSchema(
          Some("Optional literal path relative to the workspace directory, for staged or unstaged only; no globs")
        )
      ),
      required = Set("view"),
      additionalProperties = false
    )
  )

  val Commit: FunctionKey = FunctionKey.unsafe("gitCommit")

  val CommitDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Commit,
    description =
      "Create a signed Git commit from the current index. Does not stage changes, amend, or push. Fails if Git cannot sign.",
    inputSchema = JsonSchema.ObjectSchema(
      Map("message" -> JsonSchema.StringSchema(Some("Non-blank commit message; may contain multiple lines"))),
      required = Set("message"),
      additionalProperties = false
    )
  )

  override val name: ToolKey = ToolKey.RepositoryChanges
  override val functions: Set[FunctionToolDefinition] = Set(InspectDefinition, CommitDefinition)
}
