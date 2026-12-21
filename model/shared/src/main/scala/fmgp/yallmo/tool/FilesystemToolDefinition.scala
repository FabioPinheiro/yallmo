package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema
import zio.json.JsonCodec

/** Stable callable identifiers and membership declared by this tool, independent of its runtime bindings. */
object FilesystemToolDefinition extends ToolDefinition {
  val Read: FunctionKey = FunctionKey.unsafe("read")

  val Ls: FunctionKey = FunctionKey.unsafe("ls")

  private[tool] val filePath = JsonSchema.StringSchema(
    Some(
      "A path relative to the workspace cwd (including ../) or an absolute path. " +
        "Explicitly rooted tools accept only paths relative to their root, without .. or symlinks."
    )
  )

  final case class ReadArguments(path: String, offset: Option[Int] = None, limit: Option[Int] = None) derives JsonCodec

  val ReadDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Read,
    description = "Read a UTF-8 file in the selected workspace. Use offset and limit to read a range of lines.",
    inputSchema = JsonSchema.ObjectSchema(
      Map(
        "path" -> filePath,
        "offset" -> JsonSchema.IntegerSchema(Some("First line to read, starting at 1")),
        "limit" -> JsonSchema.IntegerSchema(Some("Maximum number of lines to read (positive)"))
      ),
      required = Set("path"),
      additionalProperties = false
    )
  )

  val read = FunctionContract.text[ReadArguments](
    ReadDefinition,
    args =>
      for {
        _ <- FunctionContract.validatePath(args.path)
        _ <- Either.cond(args.offset.forall(_ > 0), (), "offset must be a positive integer")
        _ <- Either.cond(args.limit.forall(_ > 0), (), "limit must be a positive integer")
      } yield ()
  )

  final case class LsArguments(path: Option[String] = None, limit: Option[BigDecimal] = None) derives JsonCodec {
    def directory: String = path.filter(_.nonEmpty).getOrElse(".")
    // Pi floors fractional limits and treats values below one as one.
    def entryLimit: Int = limit.fold(500)(_.toDouble.toInt.max(1))
  }

  val LsDefinition: FunctionToolDefinition = FunctionToolDefinition(
    name = Ls,
    description =
      "List directory contents alphabetically, including dotfiles. Directories end with /. Output is limited to 50 KiB.",
    inputSchema = JsonSchema.ObjectSchema(
      Map(
        "path" -> JsonSchema.StringSchema(Some("Directory to list (default: current directory)")),
        "limit" -> JsonSchema.NumberSchema(Some("Maximum number of entries to return (default: 500)"))
      ),
      required = Set.empty,
      additionalProperties = false
    )
  )

  val ls = FunctionContract.text[LsArguments](LsDefinition, args => FunctionContract.validatePath(args.directory))

  override val name: ToolKey = ToolKey.Filesystem
  override val functions: Set[FunctionToolDefinition] = Set(ReadDefinition, LsDefinition)

  // Explicit native Scalamode bindings only; these are not members of the workspace tool catalog.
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
}
