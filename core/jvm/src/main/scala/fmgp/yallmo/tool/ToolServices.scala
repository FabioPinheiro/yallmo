package fmgp.yallmo.tool

import fmgp.yallmo.model.YallmoError
import zio.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit

/** Bounded result of a command invocation. */
final case class CommandOutput(
    exitCode: Int,
    timedOut: Boolean,
    output: String,
    truncated: Boolean,
    logs: Seq[String] = Seq.empty
)

/** Executes a Bash command in a workspace. */
trait BashExecutor {
  def isAvailable: UIO[Boolean]
  def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput]
}

object BashExecutor {

  /** Captured workspace operations: remote directories never pass through a host-side Path. */
  trait Workspace {
    def execute(command: String, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput]
  }

  def local(workspace: Path, executor: BashExecutor): Workspace = new Workspace {
    override def execute(command: String, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] =
      executor.execute(command, workspace, timeout, maxOutputBytes)
  }

  def execute(
      command: String,
      workspace: Path,
      timeout: Duration,
      maxOutputBytes: Int
  ): ZIO[BashExecutor, Throwable, CommandOutput] =
    ZIO.serviceWithZIO(_.execute(command, workspace, timeout, maxOutputBytes))

  val live: ULayer[BashExecutor] = ZLayer.succeed(new BashExecutor {
    override val isAvailable: UIO[Boolean] = LocalProcess.isAvailable("bash")

    override def execute(
        command: String,
        workspace: Path,
        timeout: Duration,
        maxOutputBytes: Int
    ): Task[CommandOutput] =
      LocalProcess.run(Seq("bash", "-c", command), workspace, timeout, maxOutputBytes)
  })
}

sealed trait GitError extends RuntimeException
object GitError {
  final case class Unavailable(cause: Throwable)
      extends RuntimeException(s"Could not start git: ${cause.getMessage}", cause)
      with GitError

  final case class CommandFailed(message: String) extends RuntimeException(message) with GitError

  private[tool] def toToolError(functionKey: FunctionKey, error: GitError): YallmoError = error match {
    case Unavailable(_)   => YallmoError.ToolUnavailable(functionKey, error.getMessage)
    case CommandFailed(_) => YallmoError.ToolExecutionFailed(functionKey, error.getMessage, error)
  }
}

/** A literal slash-separated Git path relative to the captured workspace. */
final class GitDiffPath private (val value: String)
object GitDiffPath {
  def parse(value: String): Either[String, GitDiffPath] =
    Either.cond(
      !value.isBlank && !value.contains('\u0000') &&
        value.split("/", -1).forall(part => part.nonEmpty && part != "." && part != "..") &&
        (java.io.File.separatorChar != '\\' || !value.contains('\\')) &&
        scala.util.Try(Path.of(value)).toOption.exists(_.getRoot == null),
      new GitDiffPath(value),
      "path must be a non-blank relative Git path without empty, '.' or '..' components"
    )
}

/** Fixed Git operations used by repository tools. */
trait GitClient {
  def isAvailable: UIO[Boolean]
  def isWorkTree(workspace: Path): UIO[Boolean]
  def status(workspace: Path): IO[GitError, CommandOutput]
  def unstagedDiff(workspace: Path, path: Option[GitDiffPath] = None): IO[GitError, CommandOutput]
  def stagedDiff(workspace: Path, path: Option[GitDiffPath] = None): IO[GitError, CommandOutput]
  def commitSigned(workspace: Path, message: String): IO[GitError, CommandOutput]
}

object GitClient {
  val live: ULayer[GitClient] = ZLayer.succeed(new GitClient {
    private val timeout = 30.seconds
    private val maxOutputBytes = 64 * 1024

    override val isAvailable: UIO[Boolean] = LocalProcess.isAvailable("git")

    override def isWorkTree(workspace: Path): UIO[Boolean] =
      LocalProcess
        .run(Seq("git", "-C", workspace.toString, "rev-parse", "--is-inside-work-tree"), workspace, timeout, 1024)
        .map(result => result.exitCode == 0 && !result.timedOut && result.output.trim == "true")
        .catchAll(_ => ZIO.succeed(false))

    override def status(workspace: Path): IO[GitError, CommandOutput] =
      runGit(Seq("status", "--short", "--branch"), workspace)

    override def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
      diff(workspace, path, Seq.empty)

    override def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
      diff(workspace, path, Seq("--staged"))

    private def diff(workspace: Path, path: Option[GitDiffPath], scope: Seq[String]): IO[GitError, CommandOutput] =
      runGit(
        Seq("--literal-pathspecs", "diff", "--patch", "--no-color", "--no-ext-diff", "--no-textconv") ++ scope ++
          Seq("--") ++ path.map(_.value),
        workspace
      )

    override def commitSigned(workspace: Path, message: String): IO[GitError, CommandOutput] =
      runGit(Seq("commit", "--gpg-sign", s"--message=$message"), workspace)

    private def runGit(arguments: Seq[String], workspace: Path): IO[GitError, CommandOutput] =
      LocalProcess
        .run(Seq("git", "-C", workspace.toString, "--no-pager") ++ arguments, workspace, timeout, maxOutputBytes)
        .mapError(GitError.Unavailable.apply)
        .flatMap { result =>
          if result.timedOut then ZIO.fail(GitError.CommandFailed("git command timed out"))
          else if result.exitCode != 0 then
            ZIO.fail(GitError.CommandFailed(s"git command exited with ${result.exitCode}: ${result.output}"))
          else ZIO.succeed(result)
        }
  })
}

private[tool] object LocalProcess {
  def isAvailable(command: String): UIO[Boolean] =
    run(Seq(command, "--version"), Path.of("").toAbsolutePath.normalize, 2.seconds, 1024)
      .map(result => result.exitCode == 0 && !result.timedOut)
      .catchAll(_ => ZIO.succeed(false))

  def run(arguments: Seq[String], workspace: Path, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] =
    ZIO.attemptBlockingInterrupt {
      val outputFile = Files.createTempFile("yallmo-command-", ".log")
      var process: Option[Process] = None

      try {
        val started = new ProcessBuilder(arguments*)
          .directory(workspace.toFile)
          .redirectErrorStream(true)
          .redirectOutput(outputFile.toFile)
          .start()
        process = Some(started)

        val completed = started.waitFor(TimeUnit.NANOSECONDS.convert(timeout), TimeUnit.NANOSECONDS)
        if !completed then {
          started.destroyForcibly()
          started.waitFor()
        }

        val (output, truncated) = readOutput(outputFile, maxOutputBytes)
        CommandOutput(started.exitValue(), timedOut = !completed, output, truncated)
      } finally {
        process.filter(_.isAlive).foreach(_.destroyForcibly())
        Files.deleteIfExists(outputFile)
      }
    }

  private def readOutput(outputFile: Path, maxOutputBytes: Int): (String, Boolean) = {
    val input = Files.newInputStream(outputFile)
    try {
      val bytes = input.readNBytes(maxOutputBytes + 1)
      val truncated = bytes.length > maxOutputBytes
      (new String(bytes.take(maxOutputBytes), UTF_8), truncated)
    } finally input.close()
  }
}
