package fmgp.yallmo.tool

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.{ExternalFunctionCall}
import munit.FunSuite
import zio.*

import java.nio.file.Path
import scala.collection.mutable.ArrayBuffer

final class RepositoryChangesToolSuite extends FunSuite {
  private val workspace = Path.of("/workspace")

  test("repository changes selects only the requested read-only Git view") {
    val calls = ArrayBuffer.empty[String]
    val tool = new RepositoryChangesTool(workspace)
    val git = recordingGitClient(calls)

    val unstaged = run(execute(tool, "unstaged", git))
    val staged = run(execute(tool, "staged", git))
    val status = run(execute(tool, "status", git))

    assertEquals(calls.toList, List("unstaged", "staged", "status"))
    assertEquals(ujson.read(unstaged.text)("output").str, "unstaged output")
    assertEquals(ujson.read(staged.text)("view").str, "staged")
    assertEquals(ujson.read(status.text)("view").str, "status")
  }

  test("repository changes rejects invalid paths and status filters before running Git") {
    val calls = ArrayBuffer.empty[String]
    val tool = new RepositoryChangesTool(workspace)
    val git = recordingGitClient(calls)
    val invalid = List("", " ", "/etc/passwd", "../other", "src/../other", "src//file", ".", "a\u0000b")
      .map(path => ujson.Obj("view" -> "unstaged", "path" -> path)) ++ List(
      ujson.Obj("view" -> "status", "path" -> "note.txt"),
      ujson.Obj("view" -> "staged", "path" -> 42),
      ujson.Obj("view" -> "staged", "path" -> ujson.Null),
      ujson.Obj("view" -> "staged", "other" -> "note.txt")
    )
    invalid.foreach { args =>
      val result = run(
        tool
          .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Inspect, ujson.write(args)))
          .provide(ZLayer.succeed(git))
          .either
      )
      assert(result.left.exists(_.isInstanceOf[YallmoError.InvalidToolArguments]), clues(args, result))
    }
    assert(calls.isEmpty)
  }

  test("repository changes reports a missing Git executable as unavailable") {
    val tool = new RepositoryChangesTool(workspace)
    val unavailable = new GitClient {
      override val isAvailable: UIO[Boolean] = ZIO.succeed(false)
      override def isWorkTree(_workspace: Path): UIO[Boolean] = ZIO.succeed(false)
      override def status(_workspace: Path): IO[GitError, CommandOutput] =
        ZIO.fail(GitError.Unavailable(new RuntimeException("git missing")))
      override def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
        ZIO.fail(GitError.Unavailable(new RuntimeException("git missing")))
      override def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
        ZIO.fail(GitError.Unavailable(new RuntimeException("git missing")))
      def commitSigned(workspace: Path, message: String) = ZIO.dieMessage("Unexpected Git commit")
    }

    val result = run(execute(tool, "status", unavailable).either)

    assertEquals(result.left.toOption.map(_.getClass), Some(classOf[YallmoError.ToolUnavailable]))
  }

  private def execute(
      tool: RepositoryChangesTool,
      view: String,
      git: GitClient
  ): ZIO[Any, YallmoError, fmgp.yallmo.orchestration.ExternalFunctionResult] =
    tool
      .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Inspect, s"""{"view":"$view"}"""))
      .provide(ZLayer.succeed(git))

  private def recordingGitClient(calls: ArrayBuffer[String]): GitClient = new GitClient {
    override val isAvailable: UIO[Boolean] = ZIO.succeed(true)
    override def isWorkTree(_workspace: Path): UIO[Boolean] = ZIO.succeed(true)
    override def status(_workspace: Path): IO[GitError, CommandOutput] = result("status", calls)
    override def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
      result("unstaged", calls)
    override def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
      result("staged", calls)
    def commitSigned(workspace: Path, message: String) = ZIO.dieMessage("Unexpected Git commit")

    private def result(view: String, calls: ArrayBuffer[String]): IO[GitError, CommandOutput] =
      ZIO.succeed {
        calls += view
        CommandOutput(0, timedOut = false, s"$view output", truncated = false)
      }
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }
}
