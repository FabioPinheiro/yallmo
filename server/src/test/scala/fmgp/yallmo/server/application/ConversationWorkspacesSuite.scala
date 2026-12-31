package fmgp.yallmo.server.application

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.{
  AgentCapabilities,
  AgentConfig,
  Config,
  ConfigService,
  FileSystemConfig,
  ProviderConfig,
  ProviderId,
  RemoteTargetConfig
}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.tool.*
import fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
import java.nio.file.{Files, Path}
import java.util.Comparator
import munit.FunSuite
import zio.{Config as _, *}
import zio.http.{Version as HttpVersion, *}
import zio.json.*
import zio.json.ast.Json

final class ConversationWorkspacesSuite extends FunSuite {
  override val munitTimeout = scala.concurrent.duration.Duration(90, "seconds")
  private val enabled = AgentId("remote-enabled")
  private val inherited = AgentId("sol")
  private val localOnly = AgentId("local-only")
  private val controlsOnly = AgentId("controls-only")
  private val workOnly = AgentId("remote-without-controls")
  private val projectFunctions = Set(
    FilesystemToolDefinition.Read,
    FilesystemWriteToolDefinition.Write,
    FilesystemWriteToolDefinition.Edit,
    RepositoryChangesToolDefinition.Inspect
  )
  private val codingTools = Set(ToolKey.Filesystem, ToolKey.FilesystemWrite, ToolKey.Workspace, ToolKey.Bash)
  private val remotePolicy =
    AgentCapabilities(tools = Some(codingTools + ToolKey.RemoteWorkspace + ToolKey.RepositoryChanges))
  private val provider = ProviderId.unsafe("fixture")
  private val human = AgentId("user-fixture")
  private val definition = AgentConfig("OAIAgent", Seq(provider), Json.Obj("model" -> Json.Str("fixture")))
  private def config(targets: Map[MachineId, RemoteTargetConfig]) = Config(
    remotes = targets,
    agents = Map(
      enabled -> definition.copy(capabilities = remotePolicy),
      workOnly -> definition.copy(capabilities =
        remotePolicy.copy(functions = Some(projectFunctions + BashToolDefinition.Execute))
      ),
      inherited -> definition,
      localOnly -> definition.copy(capabilities = AgentCapabilities(tools = Some(Set(ToolKey.Bash)))),
      controlsOnly -> definition.copy(capabilities = AgentCapabilities(tools = Some(Set(RemoteToolDefinition.name))))
    ),
    providers = Map(provider -> ProviderConfig.OAI("http://fixture.invalid/v1"))
  )

  private val withTarget = config(
    Map(
      MachineId("fixture") -> RemoteTargetConfig(
        host = "example.invalid",
        user = "runner",
        directory = "/workspace",
        privateKey = Some("key"),
        knownHosts = Some("hosts")
      )
    )
  )

  test("without targets, inherited tools and the conversation prompt stay local") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        settings = config(Map.empty).copy(agents = Map(inherited -> definition))
        app <- ServerApplication
          .workspace(ConfigService.fixed(settings), Chunk.empty, None, root, tools)
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))))
        bound <- app.resolve(inherited).flatMap(agent => app.bindAccepted(agent, WorkspaceContext.Here))
      } yield {
        assert(bound.systemPrompt.contains(s"Workspace: local, cwd=$root"))
        assert(bound.context.tools.exists(_.name == ToolKey.Workspace))
        assert(!bound.context.tools.exists(_.name == RemoteToolDefinition.name))
        assert(!app.availability.availableTools.exists(_._1 == RemoteToolDefinition.name))
      }
    })
  }

  test("retired stock allowlists explain migration without banning explicitly declared custom functions") {
    val catalog =
      StaticContext[Any]("system", functions = ApplicationTools.Definitions, tools = ApplicationTools.ToolDefinitions)
    val oldGroup = AgentCapabilities(tools = Some(Set(ToolKey.unsafe("remote"))))
    assert(oldGroup.validateIds(inherited, catalog).left.exists(_.getMessage.contains("remoteWorkspace")))
    for (name, hint) <- List("readFile" -> "[read]", "listFiles" -> "[ls]", "remoteChdir" -> "[cwd]") do {
      val key = FunctionKey.unsafe(name)
      val policy = AgentCapabilities(functions = Some(Set(key)))
      assert(policy.validateIds(inherited, catalog).left.exists(_.getMessage.contains(hint)))
      val custom = StaticContext[Any]("system", functions = Chunk(FunctionToolDefinition(key, "custom")))
      assert(policy.validateIds(inherited, custom).isRight)
    }
  }

  test("remoteWorkspace is inherited unless excluded; controls require accepted binding and do not grant Bash") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        app <- ServerApplication
          .workspace(ConfigService.fixed(withTarget), Chunk.empty, None, root, tools)
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))))
        ordinary <- app.resolve(localOnly)
        defaultAgent <- app.resolve(inherited).flatMap(agent => app.bindAccepted(agent, WorkspaceContext.Here))
        bound <- app.bindAccepted(ordinary, WorkspaceContext.Here)
        narrowed <- app.resolve(workOnly).flatMap(agent => app.bindAccepted(agent, WorkspaceContext.Here))
        control <- app.resolve(controlsOnly)
        direct <- invoke(control, RemoteToolDefinition.Status).either
        conversation <- app.bindAccepted(control, WorkspaceContext.Here)
        status <- invoke(conversation, RemoteToolDefinition.Status)
        malformed <- invoke(conversation, RemoteToolDefinition.Connect, "target" -> "not:a-machine").either
        unknown <- invoke(conversation, RemoteToolDefinition.Connect, "target" -> "unknown").either
        after <- invoke(conversation, RemoteToolDefinition.Status)
      } yield {
        assert(defaultAgent.systemPrompt.contains("Remote targets: fixture"))
        assert(defaultAgent.context.tools.exists(_.name == RemoteToolDefinition.name))
        assertEquals(bound.context, ordinary.context)
        assert(!bound.systemPrompt.contains("Workspace:"))
        assert(!bound.context.tools.exists(_.name == RemoteToolDefinition.name))
        assert(!bound.functions.exists(f => RemoteToolDefinition.functions.contains(f.definition)))
        assert(!narrowed.context.tools.exists(_.name == RemoteToolDefinition.name))
        assert(narrowed.systemPrompt.contains("Workspace: local"))
        assertEquals(narrowed.functions.map(_.definition.name).toSet, projectFunctions + BashToolDefinition.Execute)
        assert(!control.functions.exists(_.definition.name == BashToolDefinition.Execute))
        assert(direct.isLeft)
        assert(status.text.contains("Workspace: local"))
        assert(malformed.left.exists(_.isInstanceOf[YallmoError.InvalidToolArguments]))
        assert(unknown.isLeft)
        assertEquals(after, status)
      }
    })
  }

  for configured <- List(false, true) do
    test(s"saved missing SSH target fails closed even when remotes configured=$configured; opt-out stays fixed local") {
      run(ZIO.scoped {
        for {
          root <- temporaryRoot
          settings = config(if configured then withTarget.remotes else Map.empty)
            .copy(agents =
              Map(
                inherited -> definition,
                localOnly -> definition.copy(capabilities = AgentCapabilities(tools = Some(Set(ToolKey.Bash))))
              )
            )
          app <- ServerApplication
            .workspace(ConfigService.fixed(settings), Chunk.empty, None, root, tools)
            .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))))
          saved = WorkspaceContext.SSH(MachineId("removed"), "/saved")
          authorized <- app.resolve(inherited).flatMap(agent => app.bindAccepted(agent, saved))
          restricted <- app.resolve(localOnly).flatMap(agent => app.bindAccepted(agent, saved))
          failed <- invokeAt(authorized, saved, BashToolDefinition.Execute, "command" -> "touch wrong-host").either
          local <- invokeAt(
            restricted,
            WorkspaceContext.Local(root.toString),
            BashToolDefinition.Execute,
            "command" -> "pwd"
          )
          legacy <- invokeAt(authorized, WorkspaceContext.Here, BashToolDefinition.Execute, "command" -> "pwd")
        } yield {
          assert(failed.isLeft)
          assert(!Files.exists(root.resolve("wrong-host")))
          assert(authorized.systemPrompt.contains("target=removed, cwd=/saved, transport=Unavailable"))
          assert(!restricted.systemPrompt.contains("Workspace:"))
          assertEquals(
            authorized.functions.find(_.definition.name == BashToolDefinition.Execute).get.workspaceFor(saved),
            saved
          )
          assertEquals(
            restricted.functions.find(_.definition.name == BashToolDefinition.Execute).get.workspaceFor(saved),
            WorkspaceContext.Local(root.toString)
          )
          assert(local.text.contains(root.toString))
          assert(legacy.text.contains(root.toString))
        }
      })
    }

  test("embedded startup applies private roots to publicly environment-bound stock file operations") {
    run(ZIO.scoped {
      for {
        parent <- temporaryRoot
        root <- ZIO.attempt(Files.createDirectory(parent.resolve("private")))
        _ <- ZIO.attempt(Files.writeString(parent.resolve("outside.txt"), "outside"))
        _ <- ZIO.attempt(Files.writeString(root.resolve("inside.txt"), "inside"))
        environment = ZEnvironment(LocalWorkspaceFiles.at(parent))
        files = Chunk(new ReadTool, new WriteTool, new EditTool).map(AgentFunction.provideEnvironment(_, environment))
        initial = config(Map.empty)
        configured = initial.copy(agents =
          Map(
            inherited -> definition.copy(
              filesystem = Some(FileSystemConfig(root.toString))
            )
          )
        )
        app <- ServerApplication
          .make(ConfigService.fixed(configured), Chunk.empty, availableFunctions = files)
          .provideLayer(ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))))
        binding <- app.resolve(inherited)
        blocked <- invoke(binding, FilesystemToolDefinition.Read, "path" -> "outside.txt").either
        allowed <- invoke(binding, FilesystemToolDefinition.Read, "path" -> "inside.txt")
        _ <- invoke(binding, FilesystemWriteToolDefinition.Write, "path" -> "written.txt", "content" -> "private")
      } yield {
        assert(blocked.isLeft)
        assertEquals(allowed.text, "inside")
        assertEquals(Files.readString(root.resolve("written.txt")), "private")
        assert(!Files.exists(parent.resolve("written.txt")))
      }
    })
  }

  test("legacy filesystem-only grants require an explicit choice of read scope") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        legacy = definition.copy(capabilities = AgentCapabilities(tools = Some(Set(ToolKey.Filesystem))))
        settings = config(Map.empty).copy(agents = Map(inherited -> legacy))
        result <- ServerApplication
          .workspace(ConfigService.fixed(settings), Chunk.empty, None, root, tools)
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))))
          .either
      } yield assert(
        result.left.exists(error =>
          error.getMessage.contains("filesystem.root") && error.getMessage.contains("capabilities.functions")
        )
      )
    })
  }

  test("local files follow selection and allow absolute and parent paths unless explicitly rooted") {
    run(ZIO.scoped {
      for {
        parent <- temporaryRoot
        root <- ZIO.attempt(Files.createDirectory(parent.resolve("project")))
        _ <- ZIO.attempt(Files.writeString(parent.resolve("outside.txt"), "outside"))
        _ <- ZIO.attempt(Files.writeString(root.resolve("inside.txt"), "inside"))
        initial = withTarget
        rooted = AgentId("rooted")
        configured = initial.copy(agents =
          initial.agents.updated(
            rooted,
            definition.copy(
              capabilities = remotePolicy,
              filesystem = Some(FileSystemConfig(root.toString))
            )
          )
        )
        app <- ServerApplication
          .workspace(ConfigService.fixed(configured), Chunk.empty, None, root, tools)
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))))
        ordinary <- app.resolve(inherited).flatMap(agent => app.bindAccepted(agent, WorkspaceContext.Here))
        selection = WorkspaceContext.Local(parent.toString)
        local <- app.resolve(enabled).flatMap(agent => app.bindAccepted(agent, selection))
        privateAgent <- app.resolve(rooted).flatMap(agent => app.bindAccepted(agent, selection))
        selected <- invoke(local, FilesystemToolDefinition.Read, "path" -> "outside.txt")
        outside <- invoke(ordinary, FilesystemToolDefinition.Read, "path" -> "../outside.txt")
        absolute <- invoke(ordinary, FilesystemToolDefinition.Read, "path" -> parent.resolve("outside.txt").toString)
        inside <- invoke(privateAgent, FilesystemToolDefinition.Read, "path" -> "inside.txt")
        blocked <- invoke(privateAgent, FilesystemToolDefinition.Read, "path" -> "../outside.txt").either
        privateAbsolute <- invoke(
          privateAgent,
          FilesystemToolDefinition.Read,
          "path" -> root.resolve("inside.txt").toString
        ).either
        escaped <- invoke(
          privateAgent,
          FilesystemWriteToolDefinition.Write,
          "path" -> "../outside.txt",
          "content" -> "bad"
        ).either
        moved <- invoke(ordinary, WorkspaceToolDefinition.Cwd, "path" -> parent.toString)
        unusual <- ZIO.attempt(Files.createDirectory(root.resolve("one\ntwo")))
        changed <- invoke(ordinary, WorkspaceToolDefinition.Cwd, "path" -> unusual.toString)
        resumed <- app
          .resolve(inherited)
          .flatMap(agent => app.bindAccepted(agent, WorkspaceContext.Local(unusual.toString)))
        invalid <- ZIO.foreach(List("inside.txt", "missing"))(path =>
          invoke(ordinary, WorkspaceToolDefinition.Cwd, "path" -> path).either
        )
        legacy <- invoke(ordinary, WorkspaceToolDefinition.Cwd, "directory" -> parent.toString).either
      } yield {
        assert(local.systemPrompt.contains(s"Workspace: local, cwd=$parent"))
        assertEquals(moved.asInstanceOf[ExternalFunctionResult.WorkspaceChanged].workspace, selection)
        assertEquals(
          changed.asInstanceOf[ExternalFunctionResult.WorkspaceChanged].workspace,
          WorkspaceContext.Local(unusual.toString)
        )
        assert(!changed.text.contains("one\ntwo") && !resumed.systemPrompt.contains("one\ntwo"))
        assert(invalid.forall(_.isLeft) && legacy.left.exists(_.isInstanceOf[YallmoError.InvalidToolArguments]))
        assertEquals(List(selected.text, outside.text, absolute.text), List.fill(3)("outside"))
        assertEquals(inside.text, "inside")
        assert(blocked.isLeft && privateAbsolute.isLeft && escaped.isLeft)
        assertEquals(Files.readString(parent.resolve("outside.txt")), "outside")
      }
    })
  }

  private def direct(
      service: ServerExecutionService,
      agent: AgentId,
      key: FunctionKey,
      args: String,
      workspace: WorkspaceContext
  ) = {
    val id = FunctionCallId.unsafe(java.util.UUID.randomUUID().toString)
    val call = FunctionCall(id, key, args, workspace = workspace)
    val input = Message(MessageData(human, None, java.time.Instant.EPOCH, MessagePayload.ToolCall(call)))
    service.invoke(human, agent, input).map { message =>
      val result = message.payload.asInstanceOf[MessagePayload.ToolOutput].output
      assertEquals(result.callId, id)
      assertEquals(result.workspace, workspace)
      result.output
    }
  }

  private val writeNote = FilesystemWriteToolDefinition.Write -> """{"path":"note","content":"first\nbefore"}"""
  private val editNote =
    FilesystemWriteToolDefinition.Edit -> """{"path":"note","edits":[{"oldText":"before","newText":"after"}]}"""
  private val readNote = FilesystemToolDefinition.Read -> """{"path":"note","offset":2,"limit":1}"""
  private val pwd = BashToolDefinition.Execute -> """{"command":"pwd","timeout":5}"""
  private val operations = List(writeNote, editNote, readNote, pwd)

  private def directOperations(service: ServerExecutionService, agent: AgentId, workspace: WorkspaceContext) =
    ZIO.foreach(operations) { case (key, arguments) => direct(service, agent, key, arguments, workspace) }

  private def assertOperations(outputs: List[String], directory: Path): Unit = {
    assert(outputs.head.startsWith("Wrote "), outputs.toString)
    assertEquals(outputs(1), "Applied 1 edit.")
    assertEquals(outputs(2), "after")
    assertEquals(ujson.read(outputs(3))("output").str.trim, directory.toString)
    assertEquals(Files.readString(directory.resolve("note")), "first\nafter")
  }

  test("direct files and Bash share local cwd, preserve private roots and fail closed for missing SSH targets") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        cwd <- ZIO.attempt(Files.createDirectory(root.resolve("other")))
        privateRoot <- ZIO.attempt(Files.createDirectory(root.resolve("private")))
        rooted = AgentId("rooted")
        settings = withTarget.copy(agents =
          withTarget.agents.updated(rooted, definition.copy(filesystem = Some(FileSystemConfig(privateRoot.toString))))
        )
        _ <- ZIO.attempt(Files.writeString(root.resolve("note"), "from-root"))
        path <- ZIO.attempt(Files.writeString(root.resolve("config.json"), settings.toJson))
        service <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](
            ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))) ++ tools
          )
        location = WorkspaceContext.Local(cwd.toString)
        local <- directOperations(service, enabled, location)
        privateFiles <- directOperations(service, rooted, location)
        ssh = WorkspaceContext.SSH(MachineId("removed"), "/workspace")
        blocked <- directOperations(service, enabled, ssh)
        denied <- directOperations(service, workOnly, ssh)
        noTools <- directOperations(service, controlsOnly, location)
        unbound <- direct(service, enabled, WorkspaceToolDefinition.Cwd, """{"path":".."}""", location)
      } yield {
        assertOperations(local, cwd)
        assertEquals(privateFiles, local)
        assertEquals(Files.readString(privateRoot.resolve("note")), "first\nafter")
        assertEquals(Files.readString(root.resolve("note")), "from-root")
        assert(blocked.forall(_.contains("Unknown or unavailable remote target")))
        assert(denied.forall(_.contains("Remote connect permission required")))
        assert(noTools.forall(_.contains("ToolUnavailableToAgent")))
        assertEquals(ujson.read(unbound)("error")("kind").str, "InvalidToolArguments")
      }
    })
  }

  for ssh <- List(false, true) do
    test(s"cwd records only validated changes and captures subsequent files and Bash on ${
        if ssh then "loopback SSH" else "local without remotes"
      }") {
      run(ZIO.scoped {
        for {
          root <- temporaryRoot
          base <- if ssh then temporaryRoot else ZIO.succeed(root)
          child <- ZIO.attempt(Files.createDirectory(base.resolve("child")))
          machine = MachineId("fixture")
          targets <-
            if ssh then
              for {
                link <- ZIO.attempt(Files.createSymbolicLink(root.resolve("alias"), child))
                target <- loopbackTarget(link.resolve(".."))
              } yield Map(machine -> target)
            else ZIO.succeed(Map.empty[MachineId, RemoteTargetConfig])
          agent = if ssh then enabled else localOnly
          settings = config(targets).copy(agents =
            Map(
              agent -> definition.copy(capabilities =
                if ssh then remotePolicy else AgentCapabilities(tools = Some(codingTools))
              )
            )
          )
          path <- ZIO.attempt(Files.writeString(root.resolve("config.json"), settings.toJson))
          connect = Option.when(ssh)(toolResponse(RemoteToolDefinition.Connect -> """{"target":"fixture"}""")).toList
          responses <- Ref.make(
            connect ++ List(
              toolResponse(WorkspaceToolDefinition.Cwd -> """{"path":"missing"}""", writeNote),
              toolResponse(WorkspaceToolDefinition.Cwd -> """{"path":"child"}""", writeNote),
              toolResponse(operations*),
              answer
            )
          )
          service <- ServerApplication
            .open(root, path, Some(root))
            .provideSomeLayer[Scope](
              ZLayer.succeed(fakeClient(_ => responses.modify(xs => (xs.head, xs.tail)))) ++ tools
            )
          id = SessionId.unsafe("cwd-history")
          outcome <- service.submit(human, TurnSubmit.Target.New(Some(id)), agent, "work in child")
          history <- service.application.master.loadSession(id)
        } yield {
          val payloads = history.messages.map(_.payload)
          val calls = payloads.collect { case MessagePayload.ToolCall(call) => call }
          val results = payloads.collect { case MessagePayload.ToolOutput(output) => output }
          val initial =
            if ssh then WorkspaceContext.SSH(machine, base.toString) else WorkspaceContext.Local(root.toString)
          val moved =
            if ssh then WorkspaceContext.SSH(machine, child.toString) else WorkspaceContext.Local(child.toString)
          assert(outcome.isInstanceOf[TurnOutcome.Succeeded], results.toString)
          assertEquals(
            payloads.collect { case MessagePayload.Workspace(context) => context }.toList,
            Option.when(ssh)(initial).toList :+ moved
          )
          assertEquals(WorkspaceContext.fromHistory(payloads), moved)
          assertEquals(
            calls.map(_.workspace).toList,
            Option.when(ssh)(WorkspaceContext.Local(root.toString)).toList ++ List.fill(4)(initial) ++ List.fill(4)(
              moved
            )
          )
          assertEquals(results.map(o => (o.callId, o.workspace)), calls.map(c => (c.id, c.workspace)))
          val editCall = calls.takeRight(4)(1)
          assertEquals(results.takeRight(4)(1), FileEdited(editCall.id, "note", Vector(AppliedEdit(2, 1)), moved))
          assertEquals(results.count(_.output.contains("Skipped after attempted workspace change")), 2)
          assert(!Files.exists(root.resolve("note")) && !Files.exists(base.resolve("note")))
          assertOperations(results.takeRight(4).map(_.output).toList, child)
        }
      })
    }

  test("direct SSH needs connect and non-default cwd grants; rooted files and opted-out agents stay local") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        base <- temporaryRoot
        child <- ZIO.attempt(Files.createDirectory(base.resolve("child")))
        remote <- loopbackTarget(base)
        machine = MachineId("fixture")
        initial = WorkspaceContext.SSH(machine, base.toString)
        moved = WorkspaceContext.SSH(machine, child.toString)
        noCwd = AgentId("no-cwd")
        rooted = AgentId("private-files")
        reader = AgentId("read-only")
        original = config(Map(machine -> remote))
        settings = original.copy(agents =
          original.agents ++ Map(
            noCwd -> definition.copy(capabilities =
              AgentCapabilities(functions = Some(operations.map(_._1).toSet + RemoteToolDefinition.Connect))
            ),
            rooted -> definition.copy(filesystem = Some(FileSystemConfig(root.toString))),
            reader -> definition.copy(capabilities =
              AgentCapabilities(tools = Some(Set(ToolKey.Filesystem, ToolKey.RemoteWorkspace, ToolKey.Workspace)))
            ),
            localOnly -> definition.copy(capabilities = AgentCapabilities(tools = Some(codingTools)))
          )
        )
        path <- ZIO.attempt(Files.writeString(root.resolve("config.json"), settings.toJson))
        _ <- ZIO.attempt(Files.writeString(root.resolve("note"), "local"))
        service <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](
            ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))) ++ tools
          )
        denied <- directOperations(service, workOnly, initial)
        deniedMove <- directOperations(service, noCwd, moved)
        privateFiles <- ZIO.foreach(operations.take(3)) { case (key, arguments) =>
          direct(service, rooted, key, arguments, moved)
        }
        _ <- ZIO.succeed {
          assert(denied.forall(_.contains("Remote connect permission required")))
          assert(deniedMove.forall(_.contains("Changing remote directory is not permitted")))
          assert(privateFiles.forall(_.contains("unavailable in an SSH workspace")))
          assert(!Files.exists(base.resolve("note")) && !Files.exists(child.resolve("note")))
        }
        allowed <- directOperations(service, noCwd, initial)
        results <- directOperations(service, enabled, moved)
        readOnly <- directOperations(service, reader, moved)
        _ <- ZIO.attempt(Files.writeString(base.resolve(".hidden"), ""))
        remoteList <- direct(service, reader, FilesystemToolDefinition.Ls, "{}", initial)
        remoteChild <- direct(service, reader, FilesystemToolDefinition.Ls, """{"path":"child"}""", initial)
        remoteMoved <- direct(service, reader, FilesystemToolDefinition.Ls, "{}", moved)
        localList <- direct(service, reader, FilesystemToolDefinition.Ls, """{"limit":1}""", WorkspaceContext.Here)
        restricted <- direct(service, rooted, FilesystemToolDefinition.Ls, "{}", moved)
        missingList <- direct(service, reader, FilesystemToolDefinition.Ls, """{"path":"absent"}""", moved)
        app = service.application
        local <- app.resolve(localOnly).flatMap(agent => app.bindAccepted(agent, moved))
        localText <- invoke(local, FilesystemToolDefinition.Read, "path" -> "note")
        change <- invoke(local, WorkspaceToolDefinition.Cwd, "path" -> "..").either
        remoteAgent <- app.resolve(workOnly).flatMap(agent => app.bindAccepted(agent, moved))
        _ <- invokeAt(
          remoteAgent,
          initial,
          FilesystemWriteToolDefinition.Write,
          "path" -> "captured",
          "content" -> "original cwd"
        )
        captured <- invokeAt(remoteAgent, initial, FilesystemToolDefinition.Read, "path" -> "captured")
        git <- invokeAt(remoteAgent, moved, RepositoryChangesToolDefinition.Inspect).either
        missing <- direct(service, enabled, FilesystemToolDefinition.Read, """{"path":"config.json"}""", moved)
      } yield {
        assertOperations(allowed, base)
        assertOperations(results, child)
        assertEquals(readOnly(2), "after")
        assertEquals(remoteList, ".hidden\nchild/\nnote")
        assertEquals(remoteChild, "note")
        assertEquals(remoteMoved, "note")
        assert(localList.contains("limit=2") && !localList.contains(".hidden"), localList)
        assert(restricted.contains("unavailable in an SSH workspace"), restricted)
        assert(missingList.contains("NotFound"), missingList)
        assertEquals(readOnly.count(_.contains("ToolUnavailableToAgent")), 3)
        assertEquals(localText.text, "local")
        assert(change.left.exists(_.getMessage.contains("without remote permission")))
        assert(!local.systemPrompt.contains("target=fixture"))
        assertEquals(captured.text, "original cwd")
        assertEquals(Files.readString(base.resolve("captured")), "original cwd")
        assert(!Files.exists(child.resolve("captured")))
        assert(git.left.exists(_.getMessage.contains("unavailable in an SSH workspace")))
        assert(missing.contains("NotFound"), missing)
        assertEquals(Files.readString(root.resolve("note")), "local")
      }
    })
  }

  // Disposable loopback only. No user SSH configuration, credentials or external target is needed.
  private def loopbackTarget(directory: Path): ZIO[Scope, Throwable, RemoteTargetConfig] = {
    import org.apache.sshd.common.config.keys.PublicKeyEntry
    import org.apache.sshd.common.keyprovider.KeyPairProvider
    import org.apache.sshd.server.SshServer
    import org.apache.sshd.server.shell.ProcessShellFactory
    import org.apache.sshd.sftp.server.SftpSubsystemFactory
    for {
      keys <- temporaryRoot
      server <- ZIO.acquireRelease(ZIO.attempt(SshServer.setUpDefaultServer()))(s =>
        ZIO.attemptBlocking(s.stop(true)).orDie
      )
      target <- ZIO.attemptBlocking {
        val generator = java.security.KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val host = generator.generateKeyPair()
        val client = generator.generateKeyPair()
        server.setHost("127.0.0.1")
        server.setPort(0)
        server.setKeyPairProvider(KeyPairProvider.wrap(host))
        server.setPublickeyAuthenticator((user, key, _) => user == "fixture" && key == client.getPublic)
        server.setSubsystemFactories(java.util.List.of(new SftpSubsystemFactory()))
        server.setCommandFactory((channel, command) =>
          new ProcessShellFactory("/bin/sh", "/bin/sh", "-c", command).createShell(channel)
        )
        server.start()
        val encoded = java.util.Base64.getMimeEncoder(64, "\n".getBytes).encodeToString(client.getPrivate.getEncoded)
        val identity = Files.writeString(
          keys.resolve("identity"),
          s"-----BEGIN PRIVATE KEY-----\n$encoded\n-----END PRIVATE KEY-----\n"
        )
        Files.setPosixFilePermissions(identity, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        val hosts = Files.writeString(
          keys.resolve("known_hosts"),
          s"[127.0.0.1]:${server.getPort} ${PublicKeyEntry.toString(host.getPublic)}\n"
        )
        RemoteTargetConfig(
          host = "127.0.0.1",
          user = "fixture",
          directory = directory.toString,
          privateKey = Some(identity.toString),
          knownHosts = Some(hosts.toString),
          port = server.getPort
        )
      }
    } yield target
  }

  test("failed remote selection skips dependent Bash in the same batch, not the next batch") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        path <- ZIO.attempt(Files.writeString(root.resolve("config.json"), withTarget.toJson))
        responses <- Ref.make(
          List(
            toolResponse(
              RemoteToolDefinition.Connect -> """{"target":"unknown"}""",
              BashToolDefinition.Execute -> """{"command":"touch wrong-host"}"""
            ),
            toolResponse(RemoteToolDefinition.Status -> "{}"),
            answer
          )
        )
        client = fakeClient(_ => responses.modify(xs => (xs.head, xs.tail)))
        service <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(client) ++ tools)
        id = SessionId.unsafe("failed-switch")
        outcome <- service.submit(human, TurnSubmit.Target.New(Some(id)), enabled, "fixture turn")
        history <- service.application.master.loadSession(id)
      } yield {
        assert(outcome.isInstanceOf[TurnOutcome.Succeeded])
        assert(!Files.exists(root.resolve("wrong-host")))
        val text = history.messages.map(_.payload.contentStr).mkString("\n")
        assert(text.contains("Unknown remote target"))
        assert(text.contains("Skipped after attempted workspace change"))
        assert(text.contains("Workspace: local"))
      }
    })
  }

  private val dockerTarget = sys.env.get("YALLMO_TEST_DOCKER_SSH_TARGET")
  private def target: RemoteTargetConfig = {
    val value = Files.readString(Path.of(dockerTarget.get)).fromJson[RemoteTargetConfig].toOption.get
    require(value.host == "127.0.0.1" && value.user == "runner" && value.directory == "/workspace")
    value
  }

  test("Docker OpenSSH: direct Bash and a batch of workspace changes use and record the requested machine and cwd") {
    assume(dockerTarget.nonEmpty, "Opt-in disposable Docker fixture not configured")
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        machine = MachineId("fixture")
        path <- ZIO.attempt(Files.writeString(root.resolve("config.json"), config(Map(machine -> target)).toJson))
        responses <- Ref.make(
          List(
            toolResponse(
              BashToolDefinition.Execute -> """{"command":"pwd"}""",
              RemoteToolDefinition.Connect -> """{"target":"fixture"}""",
              BashToolDefinition.Execute -> """{"command":"touch /workspace/must-be-skipped"}"""
            ),
            toolResponse(
              BashToolDefinition.Execute -> """{"command":"pwd"}""",
              WorkspaceToolDefinition.Cwd -> """{"path":"/tmp"}"""
            ),
            toolResponse(
              BashToolDefinition.Execute -> """{"command":"pwd"}""",
              FilesystemToolDefinition.Read -> """{"path":"config.json"}""",
              RemoteToolDefinition.Disconnect -> "{}"
            ),
            toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""),
            answer
          )
        )
        service <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(fakeClient(_ => responses.modify(xs => (xs.head, xs.tail)))) ++ tools)
        remote = WorkspaceContext.SSH(machine, "/tmp")
        standalone <- direct(service, inherited, BashToolDefinition.Execute, """{"command":"pwd"}""", remote)
        id = SessionId.unsafe("workspace-history")
        outcome <- service.submit(human, TurnSubmit.Target.New(Some(id)), inherited, "execute batch")
        history <- service.application.master.loadSession(id)
      } yield {
        assertEquals(ujson.read(standalone)("output").str.trim, "/tmp")
        assert(outcome.isInstanceOf[TurnOutcome.Succeeded])
        val calls = history.messages.map(_.payload).collect { case MessagePayload.ToolCall(call) => call }
        val results = history.messages.map(_.payload).collect { case MessagePayload.ToolOutput(output) => output }
        val local = WorkspaceContext.Local(root.toString)
        assertEquals(
          calls.map(_.workspace).toList,
          List(
            local,
            local,
            local,
            WorkspaceContext.SSH(machine, "/workspace"),
            WorkspaceContext.SSH(machine, "/workspace"),
            remote,
            remote,
            remote,
            local
          )
        )
        assertEquals(results.map(o => (o.callId, o.workspace)), calls.map(c => (c.id, c.workspace)))
        assertEquals(
          results
            .filter(o => o.name == BashToolDefinition.Execute && !o.output.contains("error"))
            .map(o => ujson.read(o.output)("output").str.trim)
            .toList,
          List(root.toString, "/workspace", "/tmp", root.toString)
        )
        assert(results(2).output.contains("fresh tool batch"))
        assert(results(6).output.contains("NotFound"), results(6).output)
        assertEquals(history.messages.count(_.payload.isInstanceOf[MessagePayload.Workspace]), 3)
      }
    })
  }

  test("Docker OpenSSH: selection survives messages, isolates conversations, and excludes non-enabled agents") {
    assume(dockerTarget.nonEmpty, "Opt-in disposable Docker fixture not configured")
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        responses <- Ref.make(List.empty[Response])
        requests <- Ref.make(Vector.empty[String])
        client = fakeClient(request =>
          request.body.asString.flatMap(body => requests.update(_ :+ body)) *>
            responses.modify {
              case head :: tail => (head, tail)
              case Nil          => throw new AssertionError("Unexpected provider request")
            }
        )
        path <- ZIO.attempt(
          Files.writeString(root.resolve("config.json"), config(Map(MachineId("fixture") -> target)).toJson)
        )
        service <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](ZLayer.succeed(client) ++ tools)
        first = SessionId.unsafe("first")
        second = SessionId.unsafe("second")
        submit = (id: SessionId, agent: AgentId, fresh: Boolean, key: FunctionKey, arguments: String) =>
          responses.set(List(toolResponse(key -> arguments), answer)) *>
            service.submit(
              human,
              if fresh then TurnSubmit.Target.New(Some(id)) else TurnSubmit.Target.Existing(id),
              agent,
              "fixture turn"
            )
        connected <- submit(first, inherited, true, RemoteToolDefinition.Connect, """{"target":"fixture"}""")
        remote <- submit(first, enabled, false, BashToolDefinition.Execute, """{"command":"printf remote:; pwd"}""")
        isolated <- submit(second, enabled, true, RemoteToolDefinition.Status, "{}")
        local <- submit(first, localOnly, false, BashToolDefinition.Execute, """{"command":"printf local:; pwd"}""")
        remoteAgain <- submit(
          first,
          workOnly,
          false,
          BashToolDefinition.Execute,
          """{"command":"printf still-remote:; pwd"}"""
        )
        history <- service.application.master.loadSession(first)
        isolatedHistory <- service.application.master.loadSession(second)
        captured <- requests.get
      } yield {
        List(connected, remote, isolated, local, remoteAgain).foreach(value =>
          assert(value.isInstanceOf[TurnOutcome.Succeeded])
        )
        val text = history.messages.map(_.payload.contentStr).mkString("\n")
        val routed = history.messages.map(_.payload).collect {
          case MessagePayload.ToolCall(call) if call.name == BashToolDefinition.Execute => call.workspace
        }
        val expected = WorkspaceContext.SSH(MachineId("fixture"), "/workspace")
        assertEquals(routed.toList, List(expected, WorkspaceContext.Local(root.toString), expected))
        assert(text.contains("remote:/workspace"))
        assert(text.contains("local:" + root.toString))
        assert(text.contains("still-remote:/workspace"))
        assert(isolatedHistory.messages.exists(_.payload.contentStr.contains("Workspace: local")))
        assert(captured(0).contains("Workspace: local"))
        assert(captured(2).contains("target=fixture, cwd=/workspace, transport=Ready"))
        assert(
          !ujson
            .read(captured(6))("messages")
            .arr
            .filter(_("role").str == "system")
            .exists(_("content").str.contains("Workspace:")),
          "Non-enabled agent must not receive remote snapshot"
        )
        assert(
          ujson
            .read(captured(8))("messages")
            .arr
            .exists(message =>
              message("role").str == "system" && message("content").str.contains("target=fixture, cwd=/workspace")
            )
        )
        assert(!captured.mkString.contains(target.privateKey.getOrElse("")))
        assert(!captured.mkString.contains(target.knownHosts.getOrElse("")))
      }
    })
  }

  for retainTarget <- List(true, false) do
    test(s"Docker OpenSSH: full shutdown/reopen restores history without connect; retain target=$retainTarget") {
      assume(dockerTarget.nonEmpty, "Opt-in disposable Docker fixture not configured")
      run(ZIO.scoped {
        for {
          root <- temporaryRoot
          path <- ZIO.attempt(
            Files.writeString(root.resolve("config.json"), config(Map(MachineId("fixture") -> target)).toJson)
          )
          id = SessionId.unsafe("restart")
          saved <- ZIO.scoped {
            for {
              responses <- Ref.make(
                List(toolResponse(RemoteToolDefinition.Connect -> """{"target":"fixture"}"""), answer)
              )
              service <- ServerApplication
                .open(root, path, Some(root))
                .provideSomeLayer[Scope](
                  ZLayer.succeed(fakeClient(_ => responses.modify(xs => (xs.head, xs.tail)))) ++ tools
                )
              outcome <- service.submit(human, TurnSubmit.Target.New(Some(id)), inherited, "select")
              _ <- ZIO.succeed(assert(outcome.isInstanceOf[TurnOutcome.Succeeded]))
              history <- service.application.master.loadSession(id)
            } yield history
          }
          // The first complete application, storage lease, cache and execution scope are now closed.
          _ <- ZIO.when(!retainTarget)(
            ZIO.attempt(
              Files.writeString(
                path,
                config(Map.empty)
                  .copy(agents =
                    Map(
                      inherited -> definition,
                      localOnly -> definition.copy(capabilities = AgentCapabilities(tools = Some(Set(ToolKey.Bash))))
                    )
                  )
                  .toJson
              )
            )
          )
          responses <- Ref.make(List.empty[Response])
          requests <- Ref.make(Vector.empty[String])
          client = fakeClient(request =>
            request.body.asString.flatMap(body => requests.update(_ :+ body)) *>
              responses.modify(xs => (xs.head, xs.tail))
          )
          service <- ServerApplication
            .open(root, path, Some(root))
            .provideSomeLayer[Scope](ZLayer.succeed(client) ++ tools)
          _ <- responses.set(List(toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""), answer))
          outcome <- service.submit(human, TurnSubmit.Target.Existing(id), inherited, "resume without connect")
          restored <- service.application.master.loadSession(id)
          captured <- requests.get
          _ <- ZIO.succeed {
            assert(outcome.isInstanceOf[TurnOutcome.Succeeded])
            val result = restored.messages.collect {
              case Message(_, MessageData(_, _, _, MessagePayload.ToolOutput(output)), _)
                  if output.name == BashToolDefinition.Execute =>
                output
            }.last
            assertEquals(result.workspace, WorkspaceContext.SSH(MachineId("fixture"), "/workspace"))
            if retainTarget then assertEquals(ujson.read(result.output)("output").str.trim, "/workspace")
            else assert(result.output.contains("Unknown or unavailable remote target"))
            assertEquals(restored.messages.count(_.payload.isInstanceOf[MessagePayload.Workspace]), 1)
            assert(captured.head.contains("target=fixture, cwd=/workspace, transport=" + (if retainTarget then
                                                                                            "Disconnected"
                                                                                          else "Unavailable")))
            assert(!captured.mkString.contains("workspace_changed"))
          }
          // A branch resolves its own persisted ancestry, not a session routing map.
          _ <- responses.set(List(toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""), answer))
          branch <- service.submitBranch(human, saved.ref.head.get, inherited, "branch")
          branchMessages <- ZIO.foreach(branch.asInstanceOf[BranchOutcome.Succeeded].newMessages)(message =>
            service.application.master.getMessage(message.id).map(_.get.payload)
          )
          _ <- ZIO.succeed {
            assertEquals(
              branchMessages.collect { case MessagePayload.ToolCall(call) => call.workspace }.last,
              WorkspaceContext.SSH(MachineId("fixture"), "/workspace")
            )
          }
          _ <- responses.set(
            List(
              toolResponse(
                RemoteToolDefinition.Disconnect -> "{}",
                BashToolDefinition.Execute -> """{"command":"pwd"}"""
              ),
              toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""),
              answer
            )
          )
          // Controls are available in branch-only executions too (when configured).
          _ <- ZIO.when(retainTarget)(for {
            changedBranch <- service.submitBranch(human, saved.ref.head.get, inherited, "branch disconnect")
            messages <- ZIO.foreach(changedBranch.asInstanceOf[BranchOutcome.Succeeded].newMessages)(message =>
              service.application.master.getMessage(message.id).map(_.get.payload)
            )
            _ <- ZIO.succeed {
              assertEquals(
                messages.collect { case MessagePayload.ToolCall(call) => call.workspace }.last,
                WorkspaceContext.Local(root.toString)
              )
              assertEquals(messages.count(_.isInstanceOf[MessagePayload.Workspace]), 1)
            }
          } yield ())
          forkId = SessionId.unsafe("fork")
          forked <- service.application.master.fork(saved.ref.head.get, forkId)
          _ <- service.application.master.append(forkId, human, Chunk(MessagePayload.User("continue fork")))
          pending <- service.application.master.loadSession(forkId)
          _ <- responses.set(List(toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""), answer))
          generated <- service.generate(forkId, TurnGenerate.Mode.Continue, pending.ref.head.get, inherited)
          generatedHistory <- service.application.master.loadSession(
            generated.asInstanceOf[GenerationOutcome.Succeeded].session.id
          )
          _ <- ZIO.succeed(
            assertEquals(
              generatedHistory.messages
                .map(_.payload)
                .collect { case MessagePayload.ToolCall(call) => call.workspace }
                .last,
              WorkspaceContext.SSH(MachineId("fixture"), "/workspace")
            )
          )
          _ <- responses.set(List(toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""), answer))
          regenerated <- service.generate(
            forkId,
            TurnGenerate.Mode.Regenerate(generatedHistory.ref.head.get),
            generatedHistory.ref.head.get,
            inherited
          )
          regeneratedHistory <- service.application.master.loadSession(
            regenerated.asInstanceOf[GenerationOutcome.Succeeded].session.id
          )
          _ <- ZIO.succeed(
            assertEquals(
              regeneratedHistory.messages
                .map(_.payload)
                .collect { case MessagePayload.ToolCall(call) => call.workspace }
                .last,
              WorkspaceContext.SSH(MachineId("fixture"), "/workspace")
            )
          )
          // Rebase a suffix with recorded SSH calls onto ancestry without a selection event.
          rebased <- service.application.master
            .rebase(saved.ref.head.get, restored.ref.head.get, Some(saved.messages.head.id))
          rebasedId = SessionId.unsafe("rebased")
          _ <- service.application.master.fork(rebased.last.id, rebasedId)
          _ <- responses.set(List(toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""), answer))
          rebasedTurn <- service.submit(human, TurnSubmit.Target.Existing(rebasedId), inherited, "after rebase")
          rebasedHistory <- service.application.master.loadSession(
            rebasedTurn.asInstanceOf[TurnOutcome.Succeeded].session.id
          )
          _ <- ZIO.succeed(
            assertEquals(
              rebasedHistory.messages
                .map(_.payload)
                .collect { case MessagePayload.ToolCall(call) => call.workspace }
                .last,
              WorkspaceContext.Local(root.toString)
            )
          )
          // Move back before selection; orphaned persisted events must no longer affect calls.
          _ <- service.application.master.moveSessionHead(id, restored.ref.head, saved.messages.head.id)
          _ <- responses.set(List(toolResponse(BashToolDefinition.Execute -> """{"command":"pwd"}"""), answer))
          moved <- service.submit(human, TurnSubmit.Target.Existing(id), inherited, "before selection")
          local <- service.application.master.loadSession(id)
        } yield {
          assert(moved.isInstanceOf[TurnOutcome.Succeeded])
          val output = local.messages.collect {
            case Message(_, MessageData(_, _, _, MessagePayload.ToolOutput(output)), _) => output
          }.last
          assertEquals(output.workspace, WorkspaceContext.Local(root.toString))
          assertEquals(ujson.read(output.output)("output").str.trim, root.toString)
          assertEquals(
            WorkspaceContext.fromHistory(forked.messages.map(_.payload)),
            WorkspaceContext.SSH(MachineId("fixture"), "/workspace")
          )
        }
      })
    }

  test("Docker OpenSSH: transactional controls, fail-closed routing, captured calls and scoped cleanup") {
    assume(dockerTarget.nonEmpty, "Opt-in disposable Docker fixture not configured")
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        lifetime <- ZIO.acquireRelease(Scope.make)(_.close(Exit.unit))
        settings = config(Map(MachineId("fixture") -> target, MachineId("unavailable") -> target.copy(port = 1)))
        chatGPT = settings.copy(
          agents = settings.agents.map((id, config) => id -> config.copy(agentType = "ChatGPTAgent")),
          providers = Map(provider -> ProviderConfig.ChatGPT())
        )
        app <- ServerApplication
          .workspace(
            ConfigService.fixed(chatGPT),
            Chunk.empty,
            None,
            root,
            tools
          )
          .provideEnvironment(
            ZEnvironment[Scope, Client](lifetime, fakeClient(_ => ZIO.dieMessage("Unexpected provider request")))
          )
        base <- app.resolve(inherited)
        initial <- app.bindAccepted(base, WorkspaceContext.Here)
        connected <- invoke(initial, RemoteToolDefinition.Connect, "target" -> "fixture")
        remote = connected.asInstanceOf[ExternalFunctionResult.WorkspaceChanged].workspace
        selected <- app.bindAccepted(base, remote)
        _ <- invokeAt(
          selected,
          remote,
          BashToolDefinition.Execute,
          "command" -> "mkdir -p '/workspace/second quoted'; rm -f /workspace/captured-started"
        )
        previous <- invokeAt(selected, remote, RemoteToolDefinition.Status)
        failedTarget <- invokeAt(selected, remote, RemoteToolDefinition.Connect, "target" -> "unknown").either
        failedDirectory <- invokeAt(
          selected,
          remote,
          WorkspaceToolDefinition.Cwd,
          "path" -> "/absent-directory"
        ).either
        unavailable <- invokeAt(selected, remote, RemoteToolDefinition.Connect, "target" -> "unavailable").either
        unchanged <- invokeAt(selected, remote, RemoteToolDefinition.Status)
        narrowed <- app.resolve(workOnly).flatMap(agent => app.bindAccepted(agent, remote))
        blocked <- invokeAt(narrowed, remote, RepositoryChangesToolDefinition.Inspect).either
        _ <- invokeAt(
          narrowed,
          remote,
          FilesystemWriteToolDefinition.Write,
          "path" -> "captured-note",
          "content" -> "old directory"
        )
        running <- invokeAt(
          selected,
          remote,
          BashToolDefinition.Execute,
          "command" -> "touch /workspace/captured-started; sleep 1; printf captured:; pwd"
        ).fork
        _ <- invokeAt(
          selected,
          remote,
          BashToolDefinition.Execute,
          "command" -> "test -f /workspace/captured-started && printf started"
        )
          .repeat(Schedule.spaced(20.millis).whileInput[ExternalFunctionResult](!_.text.contains("started")))
        changed <- invokeAt(selected, remote, WorkspaceToolDefinition.Cwd, "path" -> "/workspace/second quoted")
        next = changed.asInstanceOf[ExternalFunctionResult.WorkspaceChanged].workspace
        // The recorded destination stays valid even after another call selects a new directory.
        recorded <- invokeAt(selected, remote, BashToolDefinition.Execute, "command" -> "pwd")
        current <- invokeAt(selected, next, BashToolDefinition.Execute, "command" -> "pwd")
        capturedFile <- invokeAt(selected, remote, FilesystemToolDefinition.Read, "path" -> "captured-note")
        disconnected <- invokeAt(selected, next, RemoteToolDefinition.Disconnect)
        completed <- running.join
        local <- invokeAt(
          selected,
          disconnected.asInstanceOf[ExternalFunctionResult.WorkspaceChanged].workspace,
          BashToolDefinition.Execute,
          "command" -> "pwd"
        )
        fresh <- app.bindAccepted(base, WorkspaceContext.Here)
        _ <- lifetime.close(Exit.unit)
        closed <- invokeAt(
          selected,
          remote,
          BashToolDefinition.Execute,
          "command" -> "printf must-not-run-locally"
        ).either
        closedStatus <- invokeAt(selected, remote, RemoteToolDefinition.Status)
      } yield {
        assert(failedTarget.isLeft && failedDirectory.isLeft && unavailable.isLeft)
        assert(closed.isLeft, "Closed remote workspace must not fall back locally")
        assert(closedStatus.text.contains("transport=Closed"))
        assertEquals(unchanged, previous)
        assert(blocked.left.exists(_.getMessage.contains("unavailable in an SSH workspace")))
        assertEquals(capturedFile.text, "old directory")
        assert(recorded.text.contains("/workspace"))
        assert(changed.text.contains("cwd=/workspace/second quoted"))
        assert(current.text.contains("/workspace/second quoted"))
        assert(completed.text.contains("captured:/workspace"))
        assert(disconnected.text.contains("Workspace: local"))
        assert(local.text.contains(root.toString))
        assert(fresh.systemPrompt.contains("Workspace: local"))
      }
    })
  }

  private def invokeAt(
      agent: ResolvedAgent,
      workspace: WorkspaceContext,
      key: FunctionKey,
      arguments: (String, String)*
  ): IO[YallmoError, ExternalFunctionResult] =
    agent.functions
      .find(_.definition.name == key)
      .get
      .executeAt(
        ExternalFunctionCall(key, ujson.Obj.from(arguments.map((key, value) => key -> ujson.Str(value))).render()),
        workspace
      )
      .provideEnvironment(ZEnvironment(RunContext(Chunk.empty, executionId = None)))

  private def invoke(
      agent: ResolvedAgent,
      key: FunctionKey,
      arguments: (String, String)*
  ): IO[YallmoError, ExternalFunctionResult] =
    agent.functions
      .find(_.definition.name == key)
      .get
      .execute(
        ExternalFunctionCall(key, ujson.Obj.from(arguments.map((key, value) => key -> ujson.Str(value))).render())
      )
      .provideEnvironment(ZEnvironment(RunContext(Chunk.empty, executionId = None)))

  private def toolResponse(calls: (FunctionKey, String)*): Response = Response.text(
    ujson
      .Obj(
        "choices" -> ujson.Arr(
          ujson.Obj(
            "message" -> ujson.Obj(
              "role" -> "assistant",
              "tool_calls" -> ujson.Arr.from(calls.map { case (key, arguments) =>
                ujson.Obj(
                  "id" -> java.util.UUID.randomUUID().toString,
                  "type" -> "function",
                  "function" -> ujson.Obj("name" -> key.value, "arguments" -> arguments)
                )
              })
            ),
            "finish_reason" -> "tool_calls"
          )
        )
      )
      .render()
  )
  private def answer: Response =
    Response.text("""{"choices":[{"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}]}""")

  private val tools: ULayer[ApplicationTools.Environment] = {
    val git = new GitClient {
      def isAvailable = ZIO.succeed(true)
      def isWorkTree(workspace: Path) = ZIO.succeed(true)
      def status(workspace: Path) = ZIO.dieMessage("Must not run Git")
      def unstagedDiff(workspace: Path, path: Option[GitDiffPath]) = ZIO.dieMessage("Must not run Git")
      def stagedDiff(workspace: Path, path: Option[GitDiffPath]) = ZIO.dieMessage("Must not run Git")
      def commitSigned(workspace: Path, message: String) = ZIO.dieMessage("Unexpected Git commit")
    }
    val scala = new ScalaExecutor {
      def isAvailable = ZIO.succeed(false)
      def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
        ZIO.dieMessage("Must not run Scala")
    }
    BashExecutor.live ++ ZLayer.succeed[GitClient](git) ++ ZLayer.succeed[ScalaExecutor](scala)
  }
  private def temporaryRoot: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attempt(Files.createTempDirectory("yallmo-conversation-workspaces-").toRealPath())) { root =>
      ZIO.attempt {
        val paths = Files.walk(root)
        try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
        finally paths.close()
      }.orDie
    }
  private def fakeClient(respond: Request => Task[Response]): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      def request(
          version: HttpVersion,
          method: Method,
          url: URL,
          headers: Headers,
          body: Body,
          sslConfig: Option[ClientSSLConfig],
          proxy: Option[Proxy]
      )(using Trace): Task[Response] = {
        val _ = (sslConfig, proxy)
        respond(Request(version = version, method = method, url = url, headers = headers, body = body))
      }
      def socket[Env1 <: Any](version: HttpVersion, url: URL, headers: Headers, app: WebSocketApp[Env1])(using
          Trace,
          Scope =:= Scope
      ): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("Unexpected WebSocket")
      }
    })
  private def run[A](effect: ZIO[Any, Any, A]): A = Unsafe.unsafe { unsafe ?=>
    Runtime.default.unsafe
      .run(effect.timeoutFail(new AssertionError("Workspace test timed out"))(60.seconds))
      .getOrThrowFiberFailure()
  }
}
