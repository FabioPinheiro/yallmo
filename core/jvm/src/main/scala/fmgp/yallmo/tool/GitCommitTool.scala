package fmgp.yallmo.tool

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall, ExternalFunctionResult}
import zio.*
import zio.json.*

import java.nio.file.Path

/** Commits the current index using Git's configured signer. Never retries without signing. */
final class GitCommitTool(workspace: Path) extends WorkspaceFunction[GitClient] {
  import GitCommitTool.*

  override val definition: FunctionToolDefinition = RepositoryChangesToolDefinition.CommitDefinition

  override def execute(call: ExternalFunctionCall): ZIO[GitClient, YallmoError, ExternalFunctionResult] =
    for {
      arguments <- ZIO
        .fromEither(call.argumentsJson.fromJson[Arguments])
        .mapError(YallmoError.InvalidToolArguments(call.functionKey, _))
      _ <- ZIO
        .fail(YallmoError.InvalidToolArguments(call.functionKey, "message must be non-blank and contain no NUL"))
        .when(arguments.message.isBlank || arguments.message.contains('\u0000'))
      result <- ZIO
        .serviceWithZIO[GitClient](_.commitSigned(workspace, arguments.message))
        .mapError(GitError.toToolError(definition.name, _))
    } yield ExternalFunctionResult(
      ujson.write(ujson.Obj("output" -> result.output, "truncated" -> result.truncated))
    )

  override def inWorkspace(captured: CapturedWorkspace): AgentFunction[GitClient] =
    captured.localOnly(this)(cwd => new GitCommitTool(Path.of(cwd)))
}

object GitCommitTool {
  @jsonNoExtraFields
  private final case class Arguments(message: String) derives JsonCodec
}
