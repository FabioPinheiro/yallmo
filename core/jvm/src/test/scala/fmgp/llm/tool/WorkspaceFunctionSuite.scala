package fmgp.yallmo.tool

import fmgp.yallmo.model.{MachineId, WorkspaceContext}
import fmgp.yallmo.orchestration.*
import java.nio.file.Path
import munit.FunSuite
import zio.*

final class WorkspaceFunctionSuite extends FunSuite {
  private val remote = WorkspaceContext.SSH(MachineId("fixture"), "/selected")

  test("captured Bash retains the original settings and environment binding without local fallback") {
    val result = run {
      for {
        calls <- Ref.make(Vector.empty[(String, Duration, Int)])
        local = new BashExecutor {
          def isAvailable = ZIO.succeed(true)
          def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int) =
            ZIO.dieMessage("Must not run on the host")
        }
        operations = new BashExecutor.Workspace {
          def execute(command: String, timeout: Duration, maxOutputBytes: Int) =
            calls.update(_ :+ ((command, timeout, maxOutputBytes))).as(CommandOutput(0, false, "captured", false))
        }
        bound = AgentFunction.provideEnvironment(
          new BashTool(timeout = 7.seconds, maxOutputBytes = 123),
          ZEnvironment[BashExecutor](local)
        )
        aware = bound.asInstanceOf[WorkspaceFunction[Any]]
        output <- aware.inWorkspace(CapturedWorkspace(remote, Some(operations))).execute(bashCall)
        unavailable <- aware.inWorkspace(CapturedWorkspace(remote)).execute(bashCall).either
        recorded <- calls.get
      } yield (output.text, unavailable, recorded)
    }
    assertEquals(ujson.read(result._1)("output").str, "captured")
    assert(result._2.isLeft)
    assertEquals(result._3, Vector(("fixture command", 7.seconds, 123)))
  }

  test("Here preserves the configured directory while Local overrides it for Bash and Git") {
    val original = Path.of("configured-local").toAbsolutePath.normalize
    val here = CapturedWorkspace(WorkspaceContext.Here)
    val directory = Path.of("captured-local").toAbsolutePath.normalize
    val captured = CapturedWorkspace(WorkspaceContext.Local(directory.toString))
    val recorded = run {
      for {
        calls <- Ref.make(Vector.empty[Path])
        bash = new BashExecutor {
          def isAvailable = ZIO.succeed(true)
          def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int) =
            calls.update(_ :+ workspace).as(CommandOutput(0, false, "", false))
        }
        git = new GitClient {
          def isAvailable = ZIO.succeed(true)
          def isWorkTree(workspace: Path) = ZIO.succeed(true)
          def status(workspace: Path) = calls.update(_ :+ workspace).as(CommandOutput(0, false, "", false))
          def unstagedDiff(workspace: Path, path: Option[GitDiffPath]) = status(workspace)
          def stagedDiff(workspace: Path, path: Option[GitDiffPath]) = status(workspace)
          def commitSigned(workspace: Path, message: String) = status(workspace)
        }
        _ <- ZIO.foreachDiscard(List(here, captured)) { workspace =>
          new BashTool(original)
            .inWorkspace(workspace)
            .execute(bashCall)
            .provideEnvironment(ZEnvironment[BashExecutor](bash)) *>
            new RepositoryChangesTool(original)
              .inWorkspace(workspace)
              .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Inspect, """{"view":"status"}"""))
              .provideEnvironment(ZEnvironment[GitClient](git)) *>
            new GitCommitTool(original)
              .inWorkspace(workspace)
              .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Commit, """{"message":"a message"}"""))
              .provideEnvironment(ZEnvironment[GitClient](git))
        }
        recorded <- calls.get
      } yield recorded
    }
    assertEquals(recorded, Vector(original, original, original, directory, directory, directory))
  }

  test("the common seam blocks unsupported Git and rooted reads before parsing or touching local capabilities") {
    val workspace = CapturedWorkspace(remote)
    val fs = new fmgp.yallmo.fs.FsRead {
      def readBytes(path: String) = zio.stream.ZStream.dieMessage("Must not read host files")
      def list(path: String) = ZIO.dieMessage("Must not list host files")
    }
    val git = new GitClient {
      def isAvailable = ZIO.dieMessage("Must not probe host Git")
      def isWorkTree(workspace: Path) = ZIO.dieMessage("Must not probe host Git")
      def status(workspace: Path) = ZIO.dieMessage("Must not run host Git")
      def unstagedDiff(workspace: Path, path: Option[GitDiffPath]) = ZIO.dieMessage("Must not run host Git")
      def stagedDiff(workspace: Path, path: Option[GitDiffPath]) = ZIO.dieMessage("Must not run host Git")
      def commitSigned(workspace: Path, message: String) = ZIO.dieMessage("Must not run host Git")
    }
    val effects = List(
      new ReadFileTool()
        .inWorkspace(workspace)
        .execute(ExternalFunctionCall(FilesystemToolDefinition.ReadFile, "{}"))
        .provideEnvironment(ZEnvironment[fmgp.yallmo.fs.FsRead](fs)),
      new ListFilesTool()
        .inWorkspace(workspace)
        .execute(ExternalFunctionCall(FilesystemToolDefinition.ListFiles, "{}"))
        .provideEnvironment(ZEnvironment[fmgp.yallmo.fs.FsRead](fs)),
      new RepositoryChangesTool()
        .inWorkspace(workspace)
        .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Inspect, "{}"))
        .provideEnvironment(ZEnvironment[GitClient](git)),
      new GitCommitTool(Path.of("configured-local"))
        .inWorkspace(workspace)
        .execute(ExternalFunctionCall(RepositoryChangesToolDefinition.Commit, "{}"))
        .provideEnvironment(ZEnvironment[GitClient](git))
    )
    effects.foreach { effect =>
      assert(run(effect.either).left.exists(_.getMessage.contains("unavailable in an SSH workspace")))
    }
  }

  test("environment-bound file tools keep their injected capability for Local and reject SSH before local I/O") {
    val result = run {
      for {
        calls <- Ref.make(Vector.empty[String])
        fs = new fmgp.yallmo.fs.FsRead {
          def readBytes(path: String) = zio.stream.ZStream.fromZIO(calls.update(_ :+ s"read:$path")).drain ++
            zio.stream.ZStream.fromIterable("bound".getBytes(java.nio.charset.StandardCharsets.UTF_8))
          def list(path: String) = calls.update(_ :+ s"list:$path").as(Chunk("bound.txt"))
        }
        functions = Chunk(new ReadFileTool, new ListFilesTool).map { tool =>
          val bound = AgentFunction.provideEnvironment(tool, ZEnvironment[fmgp.yallmo.fs.FsRead](fs))
          AgentFunction.provideEnvironment(bound, ZEnvironment.empty)
        }
        local <- ZIO.foreach(functions) { tool =>
          val call = ExternalFunctionCall(tool.definition.name, """{"path":"relative/path"}""")
          tool.executeAt(call, WorkspaceContext.Local("not\u0000a-host-path"))
        }
        rejected <- ZIO.foreach(functions) { tool =>
          tool.executeAt(ExternalFunctionCall(tool.definition.name, "not json"), remote).either
        }
        recorded <- calls.get
      } yield (local.map(_.text), rejected, recorded)
    }
    assertEquals(result._1, Chunk("bound", "bound.txt"))
    assert(result._2.forall(_.left.exists(_.getMessage.contains("unavailable in an SSH workspace"))))
    assertEquals(result._3, Vector("read:relative/path", "list:relative/path"))
  }

  test("custom local-only implementations retain their guards, never becoming unrestricted remote Bash") {
    val custom = new AgentFunction[Any] {
      val definition = BashTool.definition
      def execute(call: ExternalFunctionCall) = ZIO.succeed(ExternalFunctionResult("trusted guard"))
    }
    val aware = WorkspaceFunction.localOnly(custom)
    val local = CapturedWorkspace(WorkspaceContext.Local("/start"))
    assertEquals(run(aware.inWorkspace(local).execute(bashCall)).text, "trusted guard")
    assert(run(aware.inWorkspace(CapturedWorkspace(remote)).execute(bashCall).either).isLeft)
  }

  private def bashCall = ExternalFunctionCall(BashToolDefinition.Execute, """{"command":"fixture command"}""")
  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
