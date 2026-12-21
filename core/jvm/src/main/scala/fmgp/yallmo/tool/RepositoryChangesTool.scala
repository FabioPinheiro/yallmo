package fmgp.yallmo.tool

import fmgp.yallmo.model.YallmoError

import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall, ExternalFunctionResult}
import zio.*
import zio.json.*
import zio.json.ast.Json

import java.nio.file.Path

/** Inspects a Git work tree without accepting arbitrary Git arguments or mutating repository state. */
final class RepositoryChangesTool(workspace: Path = Path.of("").toAbsolutePath.normalize)
    extends WorkspaceFunction[GitClient] {
  import RepositoryChangesTool.*

  override val definition: FunctionToolDefinition = RepositoryChangesTool.definition

  override def execute(call: ExternalFunctionCall): ZIO[GitClient, YallmoError, ExternalFunctionResult] =
    for {
      request <- ZIO
        .fromEither(decode(call.argumentsJson))
        .mapError(YallmoError.InvalidToolArguments(call.functionKey, _))
      (view, path) = request
      result <- ZIO
        .serviceWithZIO[GitClient] { git =>
          view match {
            case View.Status   => git.status(workspace)
            case View.Unstaged => git.unstagedDiff(workspace, path)
            case View.Staged   => git.stagedDiff(workspace, path)
          }
        }
        .mapError(error => GitError.toToolError(definition.name, error))
    } yield ExternalFunctionResult(render(view, result))

  def inWorkspace(captured: CapturedWorkspace): AgentFunction[GitClient] =
    captured.localOnly(this)(cwd => new RepositoryChangesTool(Path.of(cwd)))
}

object RepositoryChangesTool {
  @jsonNoExtraFields
  private final case class Arguments(view: String, path: Option[String] = None) derives JsonCodec

  private def decode(json: String): Either[String, (View, Option[GitDiffPath])] =
    for {
      fields <- json.fromJson[Json.Obj]
      _ <- Either.cond(!fields.fields.contains("path" -> Json.Null), (), "path must be a string when provided")
      arguments <- fields.as[Arguments]
      view <- View.parse(arguments.view)
      _ <- Either.cond(
        view != View.Status || arguments.path.isEmpty,
        (),
        "path is only supported for staged or unstaged"
      )
      path <- arguments.path match {
        case None        => Right(None)
        case Some(value) => GitDiffPath.parse(value).map(Some(_))
      }
    } yield (view, path)

  enum View(val value: String) {
    case Status extends View("status")
    case Unstaged extends View("unstaged")
    case Staged extends View("staged")
  }

  object View {
    def parse(value: String): Either[String, View] =
      View.values.find(_.value == value).toRight(s"view must be one of ${View.values.map(_.value).mkString(", ")}")
  }

  val definition: FunctionToolDefinition = RepositoryChangesToolDefinition.InspectDefinition

  private[tool] def render(view: View, result: CommandOutput): String =
    ujson.write(
      ujson.Obj(
        "view" -> ujson.Str(view.value),
        "exitCode" -> ujson.Num(result.exitCode),
        "output" -> ujson.Str(result.output),
        "truncated" -> ujson.Bool(result.truncated)
      )
    )

}
