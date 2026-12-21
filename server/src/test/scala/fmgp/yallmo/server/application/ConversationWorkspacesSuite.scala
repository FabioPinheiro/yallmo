package fmgp.yallmo.server.application

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.{
  AgentCapabilities,
  AgentConfig,
  Config,
  ConfigService,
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
    FilesystemToolDefinition.ReadFile,
    FilesystemToolDefinition.ListFiles,
    RepositoryChangesToolDefinition.Inspect
  )
  private val remotePolicy = AgentCapabilities(tools =
    Some(Set(RemoteToolDefinition.name, ToolKey.Bash, ToolKey.Filesystem, ToolKey.RepositoryChanges))
  )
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
    Map(MachineId("fixture") -> RemoteTargetConfig("example.invalid", "runner", "key", "hosts", "/workspace"))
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
        assert(!bound.systemPrompt.contains("Workspace:"))
        assert(!bound.context.tools.exists(_.name == RemoteToolDefinition.name))
        assert(!app.availability.availableTools.exists(_._1 == RemoteToolDefinition.name))
      }
    })
  }

  test("remote is inherited unless excluded; controls require accepted binding and do not grant Bash") {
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

  test("embedded startup applies private roots to publicly environment-bound stock reads and listings") {
    run(ZIO.scoped {
      for {
        parent <- temporaryRoot
        root <- ZIO.attempt(Files.createDirectory(parent.resolve("private")))
        _ <- ZIO.attempt(Files.writeString(parent.resolve("outside.txt"), "outside"))
        _ <- ZIO.attempt(Files.writeString(root.resolve("inside.txt"), "inside"))
        broad <- fmgp.yallmo.fs.FileSystem.open(parent.toString)
        environment = ZEnvironment[fmgp.yallmo.fs.FsRead](broad)
        reads = Chunk(
          AgentFunction.provideEnvironment(new ReadFileTool, environment),
          AgentFunction.provideEnvironment(new ListFilesTool, environment)
        )
        initial = config(Map.empty)
        configured = initial.copy(agents =
          Map(
            inherited -> definition.copy(
              filesystem = Some(fmgp.yallmo.orchestration.config.FileSystemConfig(root.toString))
            )
          )
        )
        app <- ServerApplication
          .make(ConfigService.fixed(configured), Chunk.empty, availableFunctions = reads)
          .provideLayer(ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))))
        binding <- app.resolve(inherited)
        blocked <- invoke(binding, FilesystemToolDefinition.ReadFile, "path" -> "outside.txt").either
        allowed <- invoke(binding, FilesystemToolDefinition.ReadFile, "path" -> "inside.txt")
        listing <- invoke(binding, FilesystemToolDefinition.ListFiles, "path" -> ".")
      } yield {
        assert(blocked.isLeft)
        assertEquals(allowed.text, "inside")
        assertEquals(listing.text, "inside.txt")
      }
    })
  }

  test("live local selection retains startup and explicit per-agent filesystem roots") {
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
              filesystem = Some(fmgp.yallmo.orchestration.config.FileSystemConfig(root.toString))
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
        outside <- invoke(local, FilesystemToolDefinition.ReadFile, "path" -> "../outside.txt").either
        defaultLocal <- invoke(
          ordinary,
          FilesystemToolDefinition.ReadFile,
          "path" -> parent.resolve("outside.txt").toString
        ).either
        inside <- invoke(privateAgent, FilesystemToolDefinition.ReadFile, "path" -> "inside.txt")
        blocked <- invoke(privateAgent, FilesystemToolDefinition.ReadFile, "path" -> "../outside.txt").either
        absolute <- invoke(
          privateAgent,
          FilesystemToolDefinition.ReadFile,
          "path" -> root.resolve("inside.txt").toString
        ).either
        listing <- invoke(local, FilesystemToolDefinition.ListFiles, "path" -> "..").either
        absoluteList <- invoke(local, FilesystemToolDefinition.ListFiles, "path" -> parent.toString).either
        _ <- ZIO.attempt(Files.createDirectory(root.resolve("subdir")))
        valid <- invoke(local, FilesystemToolDefinition.ReadFile, "path" -> "inside.txt")
        validList <- invoke(local, FilesystemToolDefinition.ListFiles, "path" -> ".")
        _ <- ZIO.foreachDiscard(List("missing", "inside.txt", "subdir")) { prefix =>
          for {
            read <- invoke(local, FilesystemToolDefinition.ReadFile, "path" -> s"$prefix/../inside.txt").either
            list <- invoke(local, FilesystemToolDefinition.ListFiles, "path" -> s"$prefix/..").either
          } yield assert(read.isLeft && list.isLeft, s"Must reject parent traversal after $prefix")
        }
      } yield {
        assert(local.systemPrompt.contains(s"Bash cwd=$parent"))
        assert(local.systemPrompt.contains("readFile/listFiles retain their configured local roots"))
        assertEquals(valid.text, "inside")
        assert(validList.text.contains("inside.txt"))
        assert(outside.isLeft)
        assert(defaultLocal.isLeft)
        assertEquals(inside.text, "inside")
        assert(blocked.isLeft && absolute.isLeft)
        assert(listing.isLeft && absoluteList.isLeft)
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

  test("direct calls honor local Bash cwd but retain filesystem roots, and SSH never falls back locally") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        cwd <- ZIO.attempt(Files.createDirectory(root.resolve("other")))
        _ <- ZIO.attempt(Files.writeString(cwd.resolve("note"), "from-other"))
        _ <- ZIO.attempt(Files.writeString(root.resolve("note"), "from-root"))
        path <- ZIO.attempt(Files.writeString(root.resolve("config.json"), withTarget.toJson))
        service <- ServerApplication
          .open(root, path, Some(root))
          .provideSomeLayer[Scope](
            ZLayer.succeed(fakeClient(_ => ZIO.dieMessage("Unexpected provider request"))) ++ tools
          )
        location = WorkspaceContext.Local(cwd.toString)
        pwd <- direct(service, enabled, BashToolDefinition.Execute, """{"command":"pwd"}""", location)
        read <- direct(service, enabled, FilesystemToolDefinition.ReadFile, """{"path":"note"}""", location)
        list <- direct(service, enabled, FilesystemToolDefinition.ListFiles, """{"path":"."}""", location)
        ssh = WorkspaceContext.SSH(MachineId("fixture"), "/workspace")
        denied <- ZIO.foreach(List(localOnly, workOnly))(agent =>
          direct(service, agent, BashToolDefinition.Execute, """{"command":"touch wrong-host"}""", ssh)
        )
        blocked <- direct(service, enabled, FilesystemToolDefinition.ReadFile, """{"path":"note"}""", ssh)
        blockedList <- direct(service, enabled, FilesystemToolDefinition.ListFiles, """{"path":"."}""", ssh)
      } yield {
        assertEquals(ujson.read(pwd)("output").str.trim, cwd.toString)
        assertEquals(read, "from-root")
        assert(list.contains("note") && list.contains("other") && list.contains("config.json"))
        assert(denied.forall(_.contains("error")))
        assert(!Files.exists(root.resolve("wrong-host")))
        assert(blocked.contains("unavailable in an SSH workspace"))
        assert(blockedList.contains("unavailable in an SSH workspace"))
      }
    })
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
              RemoteToolDefinition.Chdir -> """{"directory":"/tmp"}"""
            ),
            toolResponse(
              BashToolDefinition.Execute -> """{"command":"pwd"}""",
              FilesystemToolDefinition.ReadFile -> """{"path":"config.json"}""",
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
        assert(results(6).output.contains("unavailable in an SSH workspace"))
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
        assert(!captured.mkString.contains(target.privateKey))
        assert(!captured.mkString.contains(target.knownHosts))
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
          RemoteToolDefinition.Chdir,
          "directory" -> "/absent-directory"
        ).either
        unavailable <- invokeAt(selected, remote, RemoteToolDefinition.Connect, "target" -> "unavailable").either
        unchanged <- invokeAt(selected, remote, RemoteToolDefinition.Status)
        narrowed <- app.resolve(workOnly).flatMap(agent => app.bindAccepted(agent, remote))
        blocked <- ZIO.foreach(projectFunctions.toList)(key => invokeAt(narrowed, remote, key).either)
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
        changed <- invokeAt(selected, remote, RemoteToolDefinition.Chdir, "directory" -> "/workspace/second quoted")
        next = changed.asInstanceOf[ExternalFunctionResult.WorkspaceChanged].workspace
        // The recorded destination stays valid even after another call selects a new directory.
        recorded <- invokeAt(selected, remote, BashToolDefinition.Execute, "command" -> "pwd")
        current <- invokeAt(selected, next, BashToolDefinition.Execute, "command" -> "pwd")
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
        assert(blocked.forall(_.left.exists(_.getMessage.contains("unavailable in an SSH workspace"))))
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
    ZIO.acquireRelease(ZIO.attempt(Files.createTempDirectory("yallmo-conversation-workspaces-"))) { root =>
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
