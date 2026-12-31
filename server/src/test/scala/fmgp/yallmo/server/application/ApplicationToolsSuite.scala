package fmgp.yallmo.server.application

import fmgp.yallmo.model.{MachineId, WorkspaceContext}
import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}
import fmgp.yallmo.tool.scalamode.{ScalamodeTool, ScalamodeToolDefinition}

import fmgp.yallmo.tool.*

import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall, ExternalFunctionResult, RunContext}
import java.nio.file.{Files, Path}
import java.util.Comparator
import munit.FunSuite
import zio.*

final class ApplicationToolsSuite extends FunSuite {
  private val searchUnavailable =
    SkillsToolDefinition.SearchSkills -> Chunk("Skill search requires an enabled scoped application runtime")
  private val ownership =
    ApplicationTools.ToolDefinitions.flatMap(tool => tool.functions.map(function => function.name -> tool.name)).toMap
  private val allKeys = Chunk(
    FilesystemToolDefinition.Read,
    FilesystemToolDefinition.Ls,
    FilesystemWriteToolDefinition.Write,
    FilesystemWriteToolDefinition.Edit,
    WorkspaceToolDefinition.Cwd,
    BashToolDefinition.Execute,
    RepositoryChangesToolDefinition.Inspect,
    ScalamodeToolDefinition.Execute,
    SdlcToolDefinition.SetTasks,
    SdlcToolDefinition.ReadTask,
    SdlcToolDefinition.SetIntents,
    SdlcToolDefinition.ReadIntent,
    SdlcToolDefinition.List
  )

  test("startup selects only tools whose requirements pass without executing tools") {
    withWorkspace { workspace =>
      val (tools, calls) = run {
        for {
          services <- probes(git = false)
          tools <- ApplicationTools.evaluate(workspace, Some(workspace)).provideLayer(services.layer)
          calls <- services.calls.get
        } yield (tools, calls)
      }
      val expected = Chunk(
        FilesystemToolDefinition.Read,
        FilesystemToolDefinition.Ls,
        FilesystemWriteToolDefinition.Write,
        FilesystemWriteToolDefinition.Edit,
        WorkspaceToolDefinition.Cwd,
        BashToolDefinition.Execute,
        ScalamodeToolDefinition.Execute,
        SdlcToolDefinition.SetTasks,
        SdlcToolDefinition.ReadTask,
        SdlcToolDefinition.SetIntents,
        SdlcToolDefinition.ReadIntent,
        SdlcToolDefinition.List
      )
      assertEquals(tools.functions.map(_.definition.name), expected)
      assertEquals(
        tools.tools.map(_.name),
        Chunk(
          ToolKey.Filesystem,
          ToolKey.FilesystemWrite,
          ToolKey.Workspace,
          ToolKey.Bash,
          ToolKey.Scalamode,
          ToolKey.Sdlc
        )
      )
      assertEquals(tools.tools.find(_.name == ToolKey.Sdlc).get.functions.size, 5)
      assertEquals(
        tools.availability.availableTools.find(_._1 == ToolKey.Filesystem).get._2,
        Chunk(FilesystemToolDefinition.Read, FilesystemToolDefinition.Ls)
      )
      assertEquals(
        tools.availability.availableTools.toMap.apply(ToolKey.FilesystemWrite),
        Chunk(FilesystemWriteToolDefinition.Write, FilesystemWriteToolDefinition.Edit)
      )
      assertEquals(
        tools.availability,
        ToolAvailability(
          expected,
          Chunk(RepositoryChangesToolDefinition.Inspect -> Chunk("git is not available on PATH"), searchUnavailable),
          ownership
        )
      )
      assertEquals(calls, Vector("bash.available", "git.available", "scala.available"))
      assert(
        !Files.exists(workspace.resolve(fmgp.yallmo.tool.sdlc.PlanTaskStorage.Directory)),
        "Startup must not create planning storage"
      )
    }
  }

  test("signed commit candidate shares repositoryChanges Git availability and ownership") {
    withWorkspace { workspace =>
      val (enabled, unavailable) = run {
        for {
          usable <- probes()
          missing <- probes(git = false)
          enabled <- ApplicationTools.evaluate(workspace, None, includeGitCommit = true).provideLayer(usable.layer)
          unavailable <- ApplicationTools.evaluate(workspace, None, includeGitCommit = true).provideLayer(missing.layer)
        } yield (enabled, unavailable)
      }
      val commit = RepositoryChangesToolDefinition.Commit
      assertEquals(
        enabled.availability.availableTools.toMap.apply(ToolKey.RepositoryChanges),
        Chunk(RepositoryChangesToolDefinition.Inspect, commit)
      )
      assert(!unavailable.availability.availableFunctions.contains(commit))
      assertEquals(
        unavailable.availability.unavailableFunctions.toMap.apply(commit),
        Chunk("git is not available on PATH")
      )
    }
  }

  test("partial tool availability preserves per-function diagnostics and explicit ownership") {
    val reasons = Chunk("editing is disabled")
    val availability = ToolAvailability.from(
      Chunk(FilesystemWriteToolDefinition.WriteDefinition),
      Chunk(FilesystemWriteToolDefinition.Edit -> reasons),
      Chunk(FilesystemWriteToolDefinition)
    )
    assertEquals(
      availability.availableTools,
      Chunk(ToolKey.FilesystemWrite -> Chunk(FilesystemWriteToolDefinition.Write))
    )
    assertEquals(availability.unavailableFunctions, Chunk(FilesystemWriteToolDefinition.Edit -> reasons))
    assertEquals(availability.ownership(FilesystemWriteToolDefinition.Edit), ToolKey.FilesystemWrite)
  }

  test("explicit workspaces reach work-tree probes in startup order") {
    withWorkspace { workspace =>
      withWorkspace { otherWorkspace =>
        val (first, second, calls) = run {
          for {
            services <- probes()
            first <- ApplicationTools.evaluate(workspace, Some(workspace)).provideLayer(services.layer)
            second <- ApplicationTools.evaluate(otherWorkspace, Some(otherWorkspace)).provideLayer(services.layer)
            calls <- services.calls.get
          } yield (first, second, calls)
        }
        assertEquals(first.availability, ToolAvailability(allKeys, Chunk(searchUnavailable), ownership))
        assertEquals(second.availability, first.availability)
        assertEquals(
          calls,
          Vector(workspace, otherWorkspace).flatMap(path =>
            Vector("bash.available", "git.available", s"git.worktree:$path", "scala.available")
          )
        )
      }
    }
  }

  test("invalid roots disable only filesystem tools and retain ordered availability reasons") {
    withWorkspace { workspace =>
      Files.createSymbolicLink(workspace.resolve("link"), workspace)
      for invalid <- List(
          workspace.resolve("missing"),
          workspace.resolve("notes.txt"),
          workspace.resolve("link"),
          workspace.resolve("link/src")
        )
      do {
        val tools = run {
          for {
            services <- probes(bash = false, git = false, scala = false)
            tools <- ApplicationTools.evaluate(invalid, Some(workspace)).provideLayer(services.layer)
          } yield tools
        }
        assertEquals(
          tools.functions.map(_.definition.name),
          Chunk(
            WorkspaceToolDefinition.Cwd,
            SdlcToolDefinition.SetTasks,
            SdlcToolDefinition.ReadTask,
            SdlcToolDefinition.SetIntents,
            SdlcToolDefinition.ReadIntent,
            SdlcToolDefinition.List
          )
        )
        assertEquals(
          tools.availability.unavailableFunctions,
          Chunk(
            FilesystemToolDefinition.Read -> Chunk("workspace is not an accessible directory"),
            FilesystemToolDefinition.Ls -> Chunk("workspace is not an accessible directory"),
            FilesystemWriteToolDefinition.Write -> Chunk("workspace is not an accessible directory"),
            FilesystemWriteToolDefinition.Edit -> Chunk("workspace is not an accessible directory"),
            BashToolDefinition.Execute -> Chunk("bash is not available on PATH"),
            RepositoryChangesToolDefinition.Inspect -> Chunk("git is not available on PATH"),
            ScalamodeToolDefinition.Execute -> Chunk("Scala CLI (scala-cli) is not available on PATH"),
            searchUnavailable
          )
        )
      }
    }
  }

  test("installed git outside a work tree is omitted with its specific reason") {
    withWorkspace { workspace =>
      val tools = run {
        for {
          services <- probes(worktree = false)
          tools <- ApplicationTools.evaluate(workspace, Some(workspace)).provideLayer(services.layer)
        } yield tools
      }
      assertEquals(
        tools.functions.map(_.definition.name),
        Chunk(
          FilesystemToolDefinition.Read,
          FilesystemToolDefinition.Ls,
          FilesystemWriteToolDefinition.Write,
          FilesystemWriteToolDefinition.Edit,
          WorkspaceToolDefinition.Cwd,
          BashToolDefinition.Execute,
          ScalamodeToolDefinition.Execute,
          SdlcToolDefinition.SetTasks,
          SdlcToolDefinition.ReadTask,
          SdlcToolDefinition.SetIntents,
          SdlcToolDefinition.ReadIntent,
          SdlcToolDefinition.List
        )
      )
      assertEquals(
        tools.availability.unavailableFunctions,
        Chunk(RepositoryChangesToolDefinition.Inspect -> Chunk("workspace is not a Git work tree"), searchUnavailable)
      )
    }
  }

  test("constructed tools use their bound workspace and keep other service routing unchanged") {
    withWorkspace { workspace =>
      val (results, calls) = run {
        for {
          services <- probes(allowExecution = true)
          tools <- ApplicationTools.evaluate(workspace, Some(workspace)).provideLayer(services.layer)
          _ <- services.calls.set(Vector.empty)
          results <- ZIO
            .foreach(
              Chunk(
                ExternalFunctionCall(FilesystemToolDefinition.Read, """{"path":"notes.txt"}"""),
                ExternalFunctionCall(
                  FilesystemWriteToolDefinition.Write,
                  """{"path":"src/example.txt","content":"first"}"""
                ),
                ExternalFunctionCall(
                  FilesystemWriteToolDefinition.Edit,
                  """{"path":"src/example.txt","edits":[{"oldText":"first","newText":"second"}]}"""
                ),
                readCall("src/example.txt"),
                ExternalFunctionCall(BashToolDefinition.Execute, """{"command":"echo fake"}"""),
                ExternalFunctionCall(RepositoryChangesToolDefinition.Inspect, """{"view":"status"}""")
              )
            )(call => tools.functions.find(_.definition.name == call.functionKey).get.execute(call))
            .provideLayer(services.layer)
          calls <- services.calls.get
        } yield (results, calls)
      }
      assertEquals(results(0).text, "workspace content")
      assertEquals(results(1).text, "Wrote 5 bytes.")
      assertEquals(results(2), ExternalFunctionResult.FileEdited("src/example.txt", Vector(AppliedEdit(1, 1))))
      assertEquals(results(2).text, "Applied 1 edit.")
      assertEquals(results(3).text, "second")
      assertEquals(calls, Vector(s"bash:$workspace", s"git.status:$workspace"))
    }
  }

  test("separate startup tool sets keep separate filesystem roots") {
    withWorkspace { first =>
      withWorkspace { second =>
        Files.writeString(second.resolve("notes.txt"), "second workspace")
        val results = run {
          for {
            services <- probes()
            one <- ApplicationTools.evaluate(first, Some(first)).provideLayer(services.layer)
            two <- ApplicationTools.evaluate(second, Some(second)).provideLayer(services.layer)
            results <- ZIO.foreach(Chunk(one, two)) { tools =>
              tools.functions
                .find(_.definition.name == FilesystemToolDefinition.Read)
                .get
                .execute(ExternalFunctionCall(FilesystemToolDefinition.Read, """{"path":"notes.txt"}"""))
                .provideLayer(services.layer)
            }
          } yield results.map(_.text)
        }
        assertEquals(results, Chunk("workspace content", "second workspace"))
      }
    }
  }

  test("startup files follow captured Local directories without relocating private roots or host Scalamode") {
    withWorkspace { parent =>
      val project = Files.createDirectory(parent.resolve("project"))
      Files.writeString(project.resolve("inside.txt"), "inside")
      Files.writeString(parent.resolve("inside.txt"), "selected")
      val privateDirectory = Files.createDirectory(parent.resolve("private"))
      Files.writeString(privateDirectory.resolve("inside.txt"), "private")
      val sibling = Files.writeString(parent.resolve("outside.txt"), "outside")
      val results = run(
        ZIO
          .scoped {
            for {
              services <- probes()
              environment <- services.layer.build
              startup <- ApplicationTools.evaluate(project, None).provideEnvironment(environment)
              functions = startup.functions.map(AgentFunction.provideEnvironment(_, environment))
              privateRoot <- fmgp.yallmo.fs.FileSystem.open(privateDirectory.toString)
              results <- ZIO.foreach(Chunk(None, Some(privateRoot))) { root =>
                val selected = ApplicationTools.selected(functions, root)
                val read = selected
                  .find(_.definition.name == FilesystemToolDefinition.Read)
                  .get
                  .asInstanceOf[WorkspaceFunction[RunContext]]
                val here = read.inWorkspace(CapturedWorkspace(WorkspaceContext.Here))
                val local = read.inWorkspace(
                  CapturedWorkspace(
                    WorkspaceContext.Local(parent.toString),
                    files = Some(LocalWorkspaceFiles.at(parent))
                  )
                )
                for {
                  initial <- here.execute(readCall("inside.txt"))
                  moved <- local.execute(readCall("inside.txt"))
                  outside <- here.execute(readCall("../outside.txt")).either
                  absolute <- local.execute(readCall(sibling.toString)).either
                } yield (initial.text, moved.text, outside.map(_.text).toOption, absolute.map(_.text).toOption)
              }
              scalamodeRoot <- startup.filesystem.get.readUtf8("../outside.txt").either
            } yield (results, scalamodeRoot)
          }
          .provideEnvironment(ZEnvironment(RunContext(Chunk.empty, executionId = None)))
      )
      assertEquals(results._1(0), ("inside", "selected", Some("outside"), Some("outside")))
      assertEquals(results._1(1), ("private", "private", None, None))
      assert(results._2.isLeft, "Startup FsRead remains rooted for host Scalamode too")

      val custom = new AgentFunction[Any] {
        val definition = FilesystemToolDefinition.ReadDefinition
        def execute(call: ExternalFunctionCall) = ZIO.succeed(ExternalFunctionResult("custom permission"))
      }
      val fs = run(fmgp.yallmo.fs.FileSystem.open(project.toString))
      val retained = ApplicationTools.selected(Chunk(custom), Some(fs)).head
      assertEquals(
        run(
          retained
            .execute(readCall("anything"))
            .provideEnvironment(ZEnvironment(RunContext(Chunk.empty, executionId = None)))
        ).text,
        "custom permission"
      )
      val remote = CapturedWorkspace(WorkspaceContext.SSH(MachineId("fixture"), "/project"))
      assert(
        run(
          retained.asInstanceOf[WorkspaceFunction[Any]].inWorkspace(remote).execute(readCall("anything")).either
        ).isLeft
      )
    }
  }

  private def readCall(path: String): ExternalFunctionCall =
    ExternalFunctionCall(FilesystemToolDefinition.Read, ujson.Obj("path" -> path).render())

  test("startup registers and executes restricted Scala") {
    withWorkspace { workspace =>
      val (definition, result, calls) = run {
        for {
          services <- probes(allowExecution = true)
          tools <- ApplicationTools.evaluate(workspace, Some(workspace)).provideLayer(services.layer)
          scala = tools.functions.find(_.definition.name == ScalamodeToolDefinition.Execute).get
          result <- scala
            .execute(ExternalFunctionCall(ScalamodeToolDefinition.Execute, """{"code":"(1 to 10).sum"}"""))
            .provideLayer(services.layer)
          calls <- services.calls.get
        } yield (scala.definition, result, calls)
      }
      assertEquals(definition, ScalamodeTool.definition)
      assertEquals(result.text, "fake output")
      assert(calls.contains("scala:(1 to 10).sum"))
    }
  }

  test("SDLC tools are available without process dependencies and execute with their captured server storage") {
    withWorkspace { workspace =>
      val (created, read, calls) = run {
        for {
          services <- probes(bash = false, git = false, scala = false)
          tools <- ApplicationTools.evaluate(workspace, Some(workspace)).provideLayer(services.layer)
          created <- tools.functions
            .find(_.definition.name == SdlcToolDefinition.SetTasks)
            .get
            .execute(
              ExternalFunctionCall(
                SdlcToolDefinition.SetTasks,
                """{"tasksJson":[{"id":"","title":"Plan the change"}]}"""
              )
            )
            .provideLayer(services.layer)
          read <- tools.functions
            .find(_.definition.name == SdlcToolDefinition.ReadTask)
            .get
            .execute(ExternalFunctionCall(SdlcToolDefinition.ReadTask, """{"taskIds":["T-1"]}"""))
            .provideLayer(services.layer)
          calls <- services.calls.get
        } yield (created, read, calls)
      }
      assertEquals(ujson.read(created.text)(0)("id").str, "T-1")
      assertEquals(read, created)
      assert(Files.exists(workspace.resolve(fmgp.yallmo.tool.sdlc.PlanTaskStorage.JournalPath)))
      assertEquals(calls, Vector("bash.available", "git.available", "scala.available"))
    }
  }

  test("separate server storage roots keep separate SDLC journals") {
    withWorkspace { first =>
      withWorkspace { second =>
        val (read, isolated) = run {
          for {
            services <- probes()
            one <- ApplicationTools.evaluate(first, Some(first)).provideLayer(services.layer)
            _ <- one.functions
              .find(_.definition.name == SdlcToolDefinition.SetTasks)
              .get
              .execute(
                ExternalFunctionCall(
                  SdlcToolDefinition.SetTasks,
                  """{"tasksJson":[{"id":"","title":"First workspace"}]}"""
                )
              )
              .provideLayer(services.layer)
            reopened <- ApplicationTools.evaluate(first, Some(first)).provideLayer(services.layer)
            two <- ApplicationTools.evaluate(second, Some(second)).provideLayer(services.layer)
            read <- reopened.functions
              .find(_.definition.name == SdlcToolDefinition.ReadTask)
              .get
              .execute(ExternalFunctionCall(SdlcToolDefinition.ReadTask, """{"taskIds":["T-1"]}"""))
              .provideLayer(services.layer)
            isolated <- two.functions
              .find(_.definition.name == SdlcToolDefinition.ReadTask)
              .get
              .execute(ExternalFunctionCall(SdlcToolDefinition.ReadTask, """{"taskIds":["T-1"]}"""))
              .provideLayer(services.layer)
              .either
          } yield (read, isolated)
        }
        assertEquals(ujson.read(read.text)(0)("title").str, "First workspace")
        assert(isolated.isLeft)
        assert(!Files.exists(second.resolve(fmgp.yallmo.tool.sdlc.PlanTaskStorage.Directory)))
      }
    }
  }

  test("SDLC follows shared server storage across workspace changes") {
    withWorkspace { storage =>
      withWorkspace { firstWorkspace =>
        withWorkspace { secondWorkspace =>
          val read = run {
            for {
              services <- probes()
              first <- ApplicationTools.evaluate(firstWorkspace, Some(storage)).provideLayer(services.layer)
              _ <- first.functions
                .find(_.definition.name == SdlcToolDefinition.SetTasks)
                .get
                .execute(
                  ExternalFunctionCall(
                    SdlcToolDefinition.SetTasks,
                    """{"tasksJson":[{"id":"","title":"Shared plan"}]}"""
                  )
                )
                .provideLayer(services.layer)
              // The earlier owner is no longer used; reopening uses the same journal with a different workspace.
              second <- ApplicationTools.evaluate(secondWorkspace, Some(storage)).provideLayer(services.layer)
              read <- second.functions
                .find(_.definition.name == SdlcToolDefinition.ReadTask)
                .get
                .execute(ExternalFunctionCall(SdlcToolDefinition.ReadTask, """{"taskIds":["T-1"]}"""))
                .provideLayer(services.layer)
            } yield read
          }
          assertEquals(ujson.read(read.text)(0)("title").str, "Shared plan")
          assert(Files.exists(storage.resolve("sdlc/tasks.jsonl")))
          assert(!Files.exists(firstWorkspace.resolve("sdlc")))
          assert(!Files.exists(secondWorkspace.resolve("sdlc")))
        }
      }
    }
  }

  test("missing or inaccessible server storage disables only SDLC tools") {
    withWorkspace { workspace =>
      Files.createSymbolicLink(workspace.resolve("storage-link"), workspace)
      List(
        None,
        Some(workspace.resolve("missing")),
        Some(workspace.resolve("notes.txt")),
        Some(workspace.resolve("storage-link"))
      )
        .foreach { storageRoot =>
          val tools = run {
            for {
              services <- probes()
              tools <- ApplicationTools.evaluate(workspace, storageRoot).provideLayer(services.layer)
            } yield tools
          }
          assertEquals(
            tools.functions.map(_.definition.name),
            allKeys.filterNot(key =>
              fmgp.yallmo.tool.sdlc.SdlcTools.Definitions.exists(_.name == key) || key == SkillsToolDefinition.ReadSkill
            )
          )
          assertEquals(
            tools.availability.unavailableFunctions.map(_._1),
            Chunk(
              SkillsToolDefinition.SearchSkills,
              SdlcToolDefinition.SetTasks,
              SdlcToolDefinition.ReadTask,
              SdlcToolDefinition.SetIntents,
              SdlcToolDefinition.ReadIntent,
              SdlcToolDefinition.List
            )
          )
        }
    }
  }

  private def withWorkspace(test: Path => Unit): Unit = {
    val root = Files.createTempDirectory("yallmo-startup-tools-").toRealPath()
    Files.writeString(root.resolve("notes.txt"), "workspace content")
    Files.createDirectory(root.resolve("src"))
    Files.createFile(root.resolve("src/example.txt"))
    try test(root)
    finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }

  private final case class Probes(calls: Ref[Vector[String]], layer: ULayer[ApplicationTools.Environment])

  private def probes(
      bash: Boolean = true,
      git: Boolean = true,
      worktree: Boolean = true,
      scala: Boolean = true,
      allowExecution: Boolean = false
  ): UIO[Probes] = Ref.make(Vector.empty[String]).map { calls =>
    def record(value: String): UIO[Unit] = calls.update(_ :+ value)
    def execution(value: String): UIO[CommandOutput] =
      if allowExecution then record(value).as(CommandOutput(0, false, "fake output", false))
      else ZIO.dieMessage(s"Tool discovery must not execute $value")

    val shell = new BashExecutor {
      def isAvailable: UIO[Boolean] = record("bash.available").as(bash)
      def execute(command: String, path: Path, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] = {
        val _ = (command, timeout, maxOutputBytes)
        execution(s"bash:$path")
      }
    }
    val repository = new GitClient {
      def isAvailable: UIO[Boolean] = record("git.available").as(git)
      def isWorkTree(path: Path): UIO[Boolean] = record(s"git.worktree:$path").as(worktree)
      def status(path: Path): IO[GitError, CommandOutput] = execution(s"git.status:$path")
      def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
        execution(s"git.unstaged:$workspace")
      def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
        execution(s"git.staged:$workspace")
      def commitSigned(path: Path, message: String) = execution(s"git.commit:$path")
    }
    val compiler = new ScalaExecutor {
      def isAvailable: UIO[Boolean] = record("scala.available").as(scala)
      def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String])
          : Task[ExternalFunctionResult.ScalaMode] = {
        val _ = (code, timeout, maxOutputBytes)
        execution(s"scala:$code")
          .map(command => ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed(command.output)))
      }
    }
    Probes(
      calls,
      ZLayer.succeed(shell) ++ ZLayer.succeed(repository) ++ ZLayer.succeed(compiler)
    )
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
