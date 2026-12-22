package fmgp.yallmo.server.application

import fmgp.yallmo.skill.SkillContent

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}
import fmgp.yallmo.tool.scalamode.{ScalamodeToolDefinition}

import fmgp.yallmo.tool.*
import fmgp.yallmo.tool.utpc.UTPCToolDefinition

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.{SessionId, ExternalFunctionCall, ExternalFunctionResult}
import fmgp.yallmo.orchestration.config.{
  AgentCapabilities,
  AgentConfig,
  Config,
  ConfigService,
  FileSystemConfig,
  ProviderConfig,
  ProviderId
}
import fmgp.yallmo.server.TestWebSession
import fmgp.yallmo.server.{OrchestratorRpc, MainServer}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.skill.Skill
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import munit.FunSuite
import zio.{Config as _, *}
import zio.http.Client
import zio.json.*
import zio.json.ast.Json

final class ServerApplicationSuite extends FunSuite {
  private val first = AgentId("first")
  private val second = AgentId("second")
  private val provider = ProviderId.unsafe("local")
  private val config = Config(
    // Deliberately unresolvable: startup/listing must not select configured agents.
    agents = Map(first -> AgentConfig("Unsupported"), second -> AgentConfig("Unsupported"))
  )

  test("workspace startup binds the immutable UTPC catalog to the selected runner and validates explicit allowlists") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        file <- ZIO.attemptBlocking {
          val directory = Files.createDirectories(root.resolve("utpc/manual"))
          Files.writeString(
            directory.resolve("weather.json"),
            """{"utcp_version":"1.0.0","manual_version":"1","description":"Local weather manual","tools":[{"name":"weather","description":"Weather","inputs":{"type":"object"},"outputs":true,"tool_transport":{"transport_type":"http","name":"weather","url":"https://example.test/weather"}}]}"""
          )
        }
        services <- probes()
        configured = config.copy(
          agents =
            Map(
              first -> AgentConfig(
                "OAIAgent",
                Seq(provider),
                Json.Obj("model" -> Json.Str("test-model")),
                capabilities = AgentCapabilities(
                  tools = Some(Set(UTPCToolDefinition.name)),
                  functions = Some(Set(UTPCToolDefinition.Execute))
                )
              ),
              second -> AgentConfig(
                "OAIAgent",
                Seq(provider),
                Json.Obj("model" -> Json.Str("test-model")),
                capabilities = AgentCapabilities(tools = Some(Set.empty))
              )
            ),
          providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
        )
        application <- ServerApplication
          .workspace(ConfigService.fixed(configured), Chunk.empty, Some(root), root, services.tools)
          .provideSomeLayer[Scope](Client.default)
        _ <- ZIO.attemptBlocking(Files.delete(file))
        selected <- application.resolve(first)
        denied <- application.resolve(second)
        output <- application.invoke(utpcMessage(first), selected)
        blocked <- application.invoke(utpcMessage(second), denied)
        missing <- ServerApplication
          .workspace(ConfigService.fixed(configured), Chunk.empty, Some(root), root, services.tools)
          .provideSomeLayer[Scope](Client.default)
          .either
      } yield {
        val advertised = UTPCToolDefinition.Definition.copy(
          description = UTPCToolDefinition.Definition.description + "\nAvailable manuals: \"weather\""
        )
        assertEquals(selected.context.functions, Chunk(advertised))
        assertEquals(selected.functions.map(_.definition), selected.context.functions)
        assertEquals(selected.tools.map(_.name), Chunk(UTPCToolDefinition.name))
        assert(application.availability.availableFunctions.contains(UTPCToolDefinition.Execute))
        assert(output.payload.contentStr.contains("weather"))
        assert(output.payload.contentStr.contains("Local weather manual"))
        assert(!output.payload.contentStr.contains("example.test"))
        assert(denied.functions.isEmpty)
        assert(blocked.payload.contentStr.contains("not allowed"))
        assert(!blocked.payload.contentStr.contains("Local weather manual"))
        assert(missing.swap.toOption.get.getMessage.contains("capabilities.tools contains unknown IDs: utpc"))
      }
    })
  }

  private def utpcMessage(author: AgentId): Message = Message(
    MessageData(
      author,
      None,
      java.time.Instant.EPOCH,
      MessagePayload.ToolCall(
        FunctionCall(
          FunctionCallId.unsafe("utpc-list"),
          UTPCToolDefinition.Execute,
          "{}",
          workspace = WorkspaceContext.Here
        )
      )
    )
  )

  test("startup requires config and accepts reordered/equal syntax") {
    import MainServer.{Options, parse}
    assert(parse(List("--storage", "sessions")).isLeft)
    assertEquals(
      parse(List("--workspace=work", "--log-level", "debug", "--config", "private.json", "--storage=sessions")),
      Right(Options(Path.of("sessions"), Path.of("private.json"), 8080, LogLevel.Debug, Some(Path.of("work"))))
    )
    assertEquals(
      parse(List("--storage=sessions", "--config=private.json")).map(_.workspace),
      Right(None)
    )
  }

  test("invalid, missing and duplicate configured options fail without echoing their values") {
    List(
      List("--storage=sessions", "--workspace=PRIVATE"),
      List("--storage=sessions", "--config"),
      List("--storage=sessions", "--config="),
      List("--storage=sessions", "--config=PRIVATE", "--config=OTHER"),
      List("--storage=sessions", "--config=PRIVATE", "--workspace"),
      List("--storage=sessions", "--config=PRIVATE", "--workspace=one", "--workspace=two"),
      List("--storage=sessions", "--config=PRIVATE\u0000")
    ).foreach { args =>
      val result = MainServer.parse(args)
      assert(result.isLeft)
      assert(!result.swap.toOption.get.contains("PRIVATE"))
    }
  }

  test("embedded startup shares fixed configuration with its catalog and advertises no skills") {
    run {
      for {
        application <- ServerApplication.make(ConfigService.fixed(config), Chunk.empty).provideLayer(Client.default)
        agents <- application.configuration.agents
      } yield {
        assert(application.configuration eq application.catalog.configuration)
        assertEquals(agents, config.agents)
        assertEquals(application.skillService.catalog, Vector.empty)
        assert(application.context(None).skills.isEmpty)
      }
    }
  }

  test("configured startup snapshots the complete skill catalog before validation") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        skillFile <- ZIO.attemptBlocking {
          val directory = Files.createDirectories(root.resolve("skills/grilling"))
          Files.writeString(directory.resolve("safety.md"), "PRIVATE SECTION\n")
          val hidden = Files.createDirectories(root.resolve("skills/hidden"))
          Files.writeString(
            hidden.resolve("SKILL.md"),
            "---\nname: hidden\ndescription: PRIVATE HIDDEN\ndisable-model-invocation: true\n---\nPRIVATE HIDDEN BODY\n"
          )
          val denied = Files.createDirectories(root.resolve("skills/denied"))
          Files.writeString(
            denied.resolve("SKILL.md"),
            "---\nname: denied\ndescription: PRIVATE DENIED\n---\nPRIVATE DENIED BODY\n"
          )
          Files.writeString(
            directory.resolve("SKILL.md"),
            "---\nname: grilling\ndescription: Grill safely & carefully\n---\nPRIVATE SKILL BODY\n"
          )
        }
        path <- writeConfig(
          root,
          config.copy(
            agents = config.agents.updated(
              first,
              AgentConfig(
                "OAIAgent",
                Seq(provider),
                config = Json.Obj("model" -> Json.Str("local-model")),
                capabilities = AgentCapabilities(skills = Some(Set("grilling", "hidden")))
              )
            ),
            providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
          )
        )
        services <- probes()
        application <- ServerApplication.open(root, path).provideSomeLayer[Scope](services.layer)
        ids <- application.application.master.listAgentIds
        session <- application.application.master.createSession(SessionId.unsafe("shared"), Chunk(first))
        loaded <- application.application.master.loadSession(session.id)
        _ <- application.application.master.append(session.id, first, Chunk(MessagePayload.User("local author")))
        calls <- services.calls.get
        _ <- ZIO.attemptBlocking(
          Files.writeString(skillFile, "---\nname: grilling\ndescription: Changed\n---\nFRESH BODY\n")
        )
        loadedSkill <- application.application.skillService.readSkill(fmgp.yallmo.skill.SkillRef("grilling")).either
        selection <- application.application.resolve(first)
        boundReader = selection.functions.find(_.definition.name == SkillsToolDefinition.ReadSkill).get
        mainRead <- boundReader
          .execute(ExternalFunctionCall(SkillsToolDefinition.ReadSkill, """{"name":"grilling"}"""))
          .provideEnvironment(ZEnvironment(fmgp.yallmo.orchestration.RunContext(executionId = None)))
        sectionRead <- application.application.invoke(
          Message(
            MessageData(
              first,
              None,
              java.time.Instant.EPOCH,
              MessagePayload.ToolCall(
                FunctionCall(
                  FunctionCallId.unsafe("skill-section"),
                  SkillsToolDefinition.ReadSkill,
                  """{"name":"grilling","section":"safety.md"}""",
                  workspace = WorkspaceContext.Here
                )
              )
            )
          ),
          selection
        )
        deniedRead <- boundReader
          .execute(ExternalFunctionCall(SkillsToolDefinition.ReadSkill, """{"name":"denied","section":"safety.md"}"""))
          .provideEnvironment(ZEnvironment(fmgp.yallmo.orchestration.RunContext(executionId = None)))
          .either
        unknown <- ServerApplication
          .make(
            ConfigService.fixed(
              config.copy(agents =
                Map(second -> AgentConfig("Unsupported", capabilities = AgentCapabilities(skills = Some(Set("typo")))))
              )
            ),
            Chunk.empty,
            Some(root)
          )
          .provideLayer(Client.default)
          .either
      } yield {
        assertEquals(application.application.skillService.catalog.map(_.name), Vector("denied", "grilling", "hidden"))
        assertEquals(loadedSkill, Right(SkillContent("PRIVATE SKILL BODY\n")))
        assertEquals(
          application.application.context(None).skills,
          Chunk.fromIterable(application.application.skillService.catalog)
        )
        assertEquals(selection.context.skills.map(_.name), Chunk("grilling", "hidden"))
        assert(selection.context.functions.contains(SkillsToolDefinition.ReadSkillDefinition))
        assert(selection.tools.exists(_.name == ToolKey.Skills))
        assert(application.application.availability.availableFunctions.contains(SkillsToolDefinition.ReadSkill))
        assert(mainRead.text.contains("PRIVATE SKILL BODY") && !mainRead.text.contains("PRIVATE SECTION"))
        assert(
          sectionRead.payload.contentStr.contains("PRIVATE SECTION") && !sectionRead.payload.contentStr.contains(
            "PRIVATE SKILL BODY"
          )
        )
        assertEquals(deniedRead, Left(YallmoError.UnknownSkill("denied")))
        assertEquals(selection.context.skills.head.instructions, loadedSkill.toOption.get)
        val advertisement = Skill.renderCatalog(selection.context.skills)
        assert(advertisement.contains("<name>grilling</name>"))
        assert(advertisement.contains("<description>Grill safely &amp; carefully</description>"))
        assert(!advertisement.contains("PRIVATE"))
        assert(!advertisement.contains("safety.md"))
        assert(unknown.swap.toOption.get.getMessage.contains("capabilities.skills contains unknown IDs: typo"))
        assertEquals(ids.toSet, Set(first, second))
        assertEquals(application.workspace, Path.of("").toRealPath())
        assertEquals(loaded, session)
        assertEquals(application.application.context(None).systemPrompt, ServerApplication.DefaultSystemPrompt)
        assertEquals(
          application.application.context(None).functions.map(_.name).toSet,
          Set(
            FilesystemToolDefinition.Read,
            FilesystemToolDefinition.Ls,
            FilesystemWriteToolDefinition.Write,
            FilesystemWriteToolDefinition.Edit,
            WorkspaceToolDefinition.Cwd,
            BashToolDefinition.Execute,
            RepositoryChangesToolDefinition.Inspect,
            RepositoryChangesToolDefinition.Commit,
            ScalamodeToolDefinition.Execute,
            SdlcToolDefinition.SetTasks,
            SdlcToolDefinition.ReadTask,
            SdlcToolDefinition.SetIntents,
            SdlcToolDefinition.ReadIntent,
            SdlcToolDefinition.List,
            SkillsToolDefinition.ReadSkill
          )
        )
        assertEquals(
          calls,
          Vector(
            "bash.available",
            "git.available",
            s"git.worktree:${application.workspace}",
            "scala.available"
          )
        )
      }
    })
  }

  test("discovered disabled skills remain subject to the transcription empty-skills guard") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        _ <- ZIO.attemptBlocking {
          val directory = Files.createDirectories(root.resolve("skills/hidden"))
          Files.writeString(
            directory.resolve("SKILL.md"),
            "---\nname: hidden\ndescription: Hidden\ndisable-model-invocation: true\n---\nPRIVATE BODY\n"
          )
        }
        voice = AgentConfig(
          "OAIAgent",
          Seq(provider),
          config = Json.Obj("model" -> Json.Str("audio-model"), "systemPrompt" -> Json.Str("Transcribe exactly")),
          capabilities = AgentCapabilities(tools = Some(Set.empty))
        )
        inherited <- ServerApplication
          .make(
            ConfigService.fixed(
              Config(
                agents = Map(first -> voice),
                providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
              )
            ),
            Chunk.empty,
            Some(root)
          )
          .provideLayer(Client.default)
        rejected <- inherited.resolveTranscriber(first, inherited.context(None)).either
        explicit <- ServerApplication
          .make(
            ConfigService.fixed(
              Config(
                agents = Map(first -> voice.copy(capabilities = voice.capabilities.copy(skills = Some(Set.empty)))),
                providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
              )
            ),
            Chunk.empty,
            Some(root)
          )
          .provideLayer(Client.default)
        accepted <- explicit.resolveTranscriber(first, explicit.context(None))
      } yield {
        assertEquals(Skill.renderCatalog(inherited.context(None).skills), "")
        assert(rejected.swap.toOption.get.getMessage.contains("effectively empty capabilities.tools/skills"))
        assertEquals(accepted._1.id, first)
      }
    })
  }

  test("explicit canonical workspace roots probes; unavailable tools are omitted") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        workspace <- ZIO.attemptBlocking(Files.createDirectory(root.resolve("workspace")))
        path <- writeConfig(root, config)
        services <- probes(bash = false, git = false, scala = false)
        application <- ServerApplication
          .open(root, path, Some(workspace.resolve("..").resolve("workspace")))
          .provideSomeLayer[Scope](services.layer)
        calls <- services.calls.get
      } yield {
        assertEquals(application.workspace, workspace.toRealPath())
        assertEquals(
          application.application.context(None).functions.map(_.name).toSet,
          Set(
            FilesystemToolDefinition.Read,
            FilesystemToolDefinition.Ls,
            FilesystemWriteToolDefinition.Write,
            FilesystemWriteToolDefinition.Edit,
            WorkspaceToolDefinition.Cwd,
            SdlcToolDefinition.SetTasks,
            SdlcToolDefinition.ReadTask,
            SdlcToolDefinition.SetIntents,
            SdlcToolDefinition.ReadIntent,
            SdlcToolDefinition.List
          )
        )
        assertEquals(
          calls,
          Vector("bash.available", "git.available", "scala.available")
        )
      }
    })
  }

  test("git outside a worktree does not enter the catalog") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        path <- writeConfig(root, config)
        services <- probes(worktree = false)
        application <- ServerApplication.open(root, path, Some(root)).provideSomeLayer[Scope](services.layer)
      } yield assertEquals(
        application.application.context(None).functions.map(_.name).toSet,
        Set(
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
    })
  }

  test("workspace does not rewrite configured cwd-relative agent filesystem roots") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        workspace <- ZIO.attemptBlocking(Files.createDirectories(root.resolve("tools/a/b/c/d/e/f/g/h")))
        agentRoot <- ZIO.attemptBlocking(Files.createDirectory(root.resolve("agent")))
        relative = Path.of("").toRealPath().relativize(agentRoot.toRealPath()).toString
        path <- writeConfig(
          root,
          config.copy(agents = Map(first -> AgentConfig("EchoAgent", filesystem = Some(FileSystemConfig(relative)))))
        )
        services <- probes()
        _ <- (for {
          application <- ServerApplication.open(root, path, Some(workspace))
          binding <- application.application.resolve(first)
        } yield {
          assertEquals(binding.adapter.id, first)
          assertEquals(application.workspace, workspace.toRealPath())
          assert(!Files.exists(workspace.resolve(relative).normalize()))
        }).provideSomeLayer[Scope](services.layer)
      } yield ()
    })
  }

  test("missing config is privately initialized without selecting agents") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        path = root.resolve("private/config.json")
        services <- probes()
        application <- ServerApplication.open(root, path).provideSomeLayer[Scope](services.layer)
        ids <- application.application.master.listAgentIds
      } yield {
        assertEquals(ids, Chunk.empty)
        assert(Files.readString(path).fromJson[Config].isRight)
        if Files.getFileStore(path).supportsFileAttributeView("posix") then
          assertEquals(Files.getPosixFilePermissions(path), PosixFilePermissions.fromString("rw-------"))
      }
    })
  }

  test("invalid config and workspace fail safely and immediately release ownership") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        services <- probes()
        _ <- (for {
          path <- ZIO.attemptBlocking(Files.writeString(root.resolve("config.json"), "PRIVATE_SECRET invalid json"))
          invalid <- ServerApplication.open(root, path).either
          _ = assertSafeFailure(invalid)
          _ <- writeConfig(root, config)
          absent <- ServerApplication.open(root, path, Some(root.resolve("PRIVATE_SECRET-missing"))).either
          file <- ServerApplication.open(root, path, Some(path)).either
          missingStorage <- ServerApplication.open(root.resolve("PRIVATE_SECRET-missing"), path).either
          _ = List(absent, file, missingStorage).foreach(assertSafeFailure)
          // All failed opens above occurred in this same still-open outer scope.
          recovered <- ServerApplication.open(root, path)
          ids <- recovered.application.master.listAgentIds
        } yield assertEquals(ids.toSet, Set(first, second))).provideSomeLayer[Scope](services.layer)
      } yield ()
    })
  }

  test("unavailable IDs on an unselected agent fail before orchestration storage opens") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        restricted = config.copy(agents =
          config.agents.updated(
            second,
            AgentConfig(
              "Unsupported",
              capabilities = AgentCapabilities(functions = Some(Set(ScalamodeToolDefinition.Execute)))
            )
          )
        )
        path <- writeConfig(root, restricted)
        services <- probes(scala = false)
        rejected <- ServerApplication.open(root, path).either.provideSomeLayer[Scope](services.layer)
      } yield {
        val error = rejected.swap.toOption.get
        assert(error.isInstanceOf[IllegalStateException])
        assert(error.getCause.isInstanceOf[YallmoError.InvalidConfig])
        assert(error.getCause.getMessage.contains("capabilities.functions contains unknown IDs: scala"))
        assert(error.getCause.getMessage.contains("Agent 'second'"))
        assert(!Files.exists(root.resolve("objects.jsonl")))
      }
    })
  }

  test("startup retains exact storage validation causes without exposing message content") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        path <- writeConfig(root, config)
        services <- probes()
        original = MessageData(
          first,
          None,
          java.time.Instant.parse("2026-01-01T00:00:00Z"),
          MessagePayload.User("original")
        )
        storedId = MessageId.from(original)
        changed = original.copy(payload = MessagePayload.User("PRIVATE_SECRET"))
        contents = s"""{"id":"${MessageId.value(storedId)}","kind":"msg","value":${changed.toJson}}\n"""
        objects = root.resolve("objects.jsonl")
        _ <- ZIO.attemptBlocking(Files.writeString(objects, contents))
        rejected <- ServerApplication
          .open(root, path)
          .either
          .provideSomeLayer[Scope](services.layer)
        _ = {
          val error = rejected.swap.toOption.get
          assert(error.isInstanceOf[IllegalStateException])
          assert(error.getCause.isInstanceOf[YallmoError.StorageFailure])
          val details = error.getCause.getMessage
          assert(details.contains("objects.jsonl record 1"))
          assert(details.contains(s"stored ID ${MessageId.value(storedId)}"))
          assert(details.contains(s"computed ID ${MessageId.value(MessageId.from(changed))}"))
          assert(details.contains("hash mismatch"))
          assert(!error.toString.contains("PRIVATE_SECRET"))
          assert(!error.getCause.toString.contains("PRIVATE_SECRET"))
          assert(!error.getCause.getCause.toString.contains("PRIVATE_SECRET"))
          assertEquals(Files.readString(objects), contents)
        }
        // A failed open must release the standalone lease even when the caller retains its outer scope.
        _ <- ZIO.attemptBlocking(Files.writeString(objects, ""))
        reopened <- ServerApplication.open(root, path).provideSomeLayer[Scope](services.layer)
        messages <- reopened.application.master.listMessages
      } yield assertEquals(messages, Chunk.empty)
    })
  }

  test("anonymous connections advertise read methods and cannot execute") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        path <- writeConfig(root, config)
        services <- probes()
        application <- ServerApplication.open(root, path).provideSomeLayer[Scope](services.layer)
        rpc = new OrchestratorRpc(application)
        connection <- rpc.openConnection
        _ <- ZIO.addFinalizer(rpc.disconnect(connection))
        response <- rpc.handle(
          JsonRpc.Request(Json.Str("init"), Initialize.method, Initialize.Params("test")).toJson,
          connection
        )
        result = response.get.fromJson[JsonRpc.Success[Initialize.Result]].toOption.get.result
        failures <- ZIO.foreach(
          List(
            "sessions.create" -> ErrorCode.Forbidden,
            "runs.cancel" -> JsonRpc.Error.MethodNotFound.code,
            "commands.get" -> JsonRpc.Error.MethodNotFound.code
          )
        ) { case (method, expected) =>
          rpc.handle(JsonRpc.Request(Json.Str(method), method, Empty()).toJson, connection).map(_ -> expected)
        }
        sessions <- application.application.master.listSessions
        messages <- application.application.master.listMessages
        calls <- services.calls.get
      } yield {
        assertEquals(
          result.methods.toSet,
          Set(
            "initialize",
            "sessions.list",
            "sessions.get",
            "sessions.state",
            "messages.list",
            "messages.read",
            "events.read",
            "events.subscriptions",
            "messages.ancestors",
            "agents.list",
            "tools.list",
            "skills.list",
            "skills.read",
            "agents.skills",
            "agents.instructions",
            "skills.availability",
            "blobs.list",
            "blobs.read",
            "events.subscribe",
            "events.unsubscribe"
          )
        )
        assertEquals(result.methods.size, 20)
        assertEquals(result.notifications, List(EventsUpdate.method))
        assertEquals(result.identity.role, Role.Viewer)
        failures.foreach { case (reply, expected) =>
          assertEquals(reply.get.fromJson[JsonRpc.Failure].toOption.get.error.code, expected)
        }
        assertEquals(sessions, Chunk.empty)
        assertEquals(messages, Chunk.empty)
        assert(!calls.exists(_.contains("execute")))
      }
    })
  }

  test("claimed viewers cannot collide with any configured agent, including unresolved lazy definitions") {
    run(
      ZIO
        .scoped {
          for {
            root <- temporaryRoot
            path <- writeConfig(
              root,
              config.copy(agents = config.agents.map { case (id, definition) =>
                AgentId("user-" + AgentId.value(id)) -> definition
              })
            )
            services <- probes()
            application <- ServerApplication.open(root, path).provideSomeLayer[Scope](services.layer)
            port <- fmgp.yallmo.server.TestWebSession.start(application)
            endpoint = s"ws://127.0.0.1:$port/rpc"
            failures <- ZIO.foreach(List(first, second))(id =>
              fmgp.yallmo.server.TestWebSession
                .connect(endpoint, userId = Some(UserId(AgentId.value(id).stripPrefix("user-"))))
                .either
            )
            observer <- fmgp.yallmo.server.TestWebSession.connect(endpoint)
            ids <- observer.listAgentIds
            registered <- application.application.master.listAgentIds
            calls <- services.calls.get
          } yield {
            failures.foreach(result =>
              assertEquals(
                result,
                Left(
                  fmgp.yallmo.server.OrchestratorClient.Error.Remote(
                    JsonRpc.Error(ErrorCode.Conflict, "Owned actor conflicts with a runtime agent")
                  )
                )
              )
            )
            assertEquals(ids.toSet, Set(AgentId("user-first"), AgentId("user-second")) ++ TestWebSession.observerActors)
            assertEquals(registered.toSet, ids.toSet -- TestWebSession.observerActors)
            assert(!calls.exists(_.contains("execute")))
          }
        }
        .mapError(error => new AssertionError(error.toString))
    )
  }

  test("client and tool service layers remain live through registry and listener use, then close with the host") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        path <- writeConfig(
          root,
          config.copy(
            agents = Map(first -> AgentConfig("OAIAgent", Seq(provider), Json.Obj("model" -> Json.Str("test-model")))),
            providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
          )
        )
        alive <- Ref.make(false)
        toolsAlive <- Ref.make(false)
        hostClosedWithServices <- Ref.make(false)
        services <- probes()
        client = ZLayer.scopedEnvironment {
          ZIO.acquireRelease(alive.set(true))(_ => alive.set(false)) *> Client.default.build
        }
        toolLayer = ZLayer.scopedEnvironment {
          ZIO.acquireRelease(toolsAlive.set(true))(_ => toolsAlive.set(false)) *> services.tools.build
        }
        _ <- ZIO
          .scoped {
            for {
              // Registered before the host, so this runs after listener/lease cleanup but before service release.
              _ <- ZIO.addFinalizer(alive.get.zip(toolsAlive.get).flatMap { case (http, tools) =>
                hostClosedWithServices.set(http && tools)
              })
              application <- ServerApplication.open(root, path)
              port <- fmgp.yallmo.server.TestWebSession.start(application)
              // Resolve lazily after open, without contacting the configured endpoint.
              _ <- application.application.resolve(first)
              connection <- fmgp.yallmo.server.TestWebSession
                .connect(s"ws://127.0.0.1:$port/rpc")
                .mapError(error => new AssertionError(error.toString))
              ids <- connection.listAgentIds.mapError(error => new AssertionError(error.toString))
              live <- alive.get
              liveTools <- toolsAlive.get
              tools <- ZIO.serviceWithZIO[BashExecutor](_.isAvailable)
            } yield {
              assert(live)
              assert(liveTools)
              assert(tools)
              assertEquals(ids.toSet, Set(first) ++ TestWebSession.observerActors)
            }
          }
          .provideLayer(client ++ toolLayer)
        closed <- alive.get
        toolsClosed <- toolsAlive.get
        servicesOutlivedHost <- hostClosedWithServices.get
      } yield {
        assert(!closed)
        assert(!toolsClosed)
        assert(servicesOutlivedHost)
      }
    })
  }

  test("lease rejects overlapping standalone owners nonblockingly, preserves the inode and permits reacquisition") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        services <- probes()
        _ <- (for {
          _ <- ZIO.scoped {
            for {
              _ <- ServerApplication.lease(root)
              _ <- ZIO.scoped {
                ServerApplication.lease(root).either.map(result => assert(result.isLeft))
              }
            } yield ()
          }
          _ = assert(Files.exists(root.resolve(".yallmo-server.lock")))
          inode <- ZIO.attemptBlocking(
            Files
              .readAttributes(root.resolve(".yallmo-server.lock"), classOf[java.nio.file.attribute.BasicFileAttributes])
              .fileKey()
          )
          _ <- ZIO.scoped(ServerApplication.lease(root))
          after <- ZIO.attemptBlocking(
            Files
              .readAttributes(root.resolve(".yallmo-server.lock"), classOf[java.nio.file.attribute.BasicFileAttributes])
              .fileKey()
          )
        } yield assertEquals(after, inode)).provideSomeLayer[Scope](services.layer)
      } yield ()
    })
  }

  test("lease observes an existing FileChannel lock and cleans up after startup interruption") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        services <- probes()
        _ <- (for {
          _ <- ZIO.scoped {
            for {
              channel <- ZIO.acquireRelease(
                ZIO.attemptBlocking(
                  FileChannel
                    .open(root.resolve(".yallmo-server.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                )
              )(c => ZIO.attemptBlocking(c.close()).orDie)
              _ <- ZIO.acquireRelease(ZIO.attemptBlocking(channel.lock()))(l => ZIO.attemptBlocking(l.release()).orDie)
              denied <- ServerApplication.lease(root).either
            } yield assert(denied.isLeft)
          }
          path <- writeConfig(root, config)
          started <- Promise.make[Nothing, Unit]
          blocking <- probes(beforeBash = started.succeed(()).unit *> ZIO.never)
          // Interrupt inside startup, after ownership but before application composition, in this same parent scope.
          fiber <- ServerApplication.open(root, path).provideSomeLayer[Scope](blocking.layer).fork
          _ <- started.await
          _ <- fiber.interrupt
          _ <- ZIO.scoped(ServerApplication.lease(root))
        } yield ()).provideSomeLayer[Scope](services.layer)
      } yield ()
    })
  }

  test("symlink root aliases contend on the same lease and workspace resolves canonically when supported") {
    run(ZIO.scoped {
      for {
        parent <- temporaryRoot
        root <- ZIO.attemptBlocking(Files.createDirectory(parent.resolve("root")))
        alias <- symlink(parent.resolve("alias"), root)
        services <- probes()
        _ <- ZIO.foreachDiscard(alias) { link =>
          (for {
            path <- writeConfig(root, config)
            _ <- ZIO.scoped {
              for {
                _ <- ServerApplication.lease(root)
                denied <- ServerApplication.lease(link.toRealPath()).either
              } yield assert(denied.isLeft)
            }
            _ <- ZIO.scoped {
              ServerApplication
                .open(link, path, Some(link))
                .map(application => assertEquals(application.workspace, root.toRealPath()))
            }
          } yield ()).provideSomeLayer[Scope](services.layer)
        }
      } yield ()
    })
  }

  test("symlink lock files are rejected without following or removing them when supported") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        target <- ZIO.attemptBlocking(Files.writeString(root.resolve("target"), "untouched"))
        link <- symlink(root.resolve(".yallmo-server.lock"), target)
        services <- probes()
        _ <- ZIO.foreachDiscard(link) { lock =>
          ServerApplication.lease(root).either.provideSomeLayer[Scope](services.layer).map { denied =>
            assert(denied.isLeft)
            assert(Files.isSymbolicLink(lock))
            assertEquals(Files.readString(target), "untouched")
          }
        }
      } yield ()
    })
  }

  private final case class Probes(calls: Ref[Vector[String]], tools: ULayer[ServerApplication.ToolEnvironment]) {
    val layer: ZLayer[Any, Throwable, ServerApplication.Environment] = Client.default ++ tools
  }

  private def probes(
      bash: Boolean = true,
      git: Boolean = true,
      worktree: Boolean = true,
      scala: Boolean = true,
      beforeBash: UIO[Unit] = ZIO.unit
  ): UIO[Probes] = Ref.make(Vector.empty[String]).map { calls =>
    def record(value: String): UIO[Unit] = calls.update(_ :+ value)
    def unexpected[A]: UIO[A] = ZIO.dieMessage("Startup must not execute tools")

    val shell = new BashExecutor {
      def isAvailable: UIO[Boolean] = (record("bash.available") *> beforeBash).as(bash)
      def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] =
        unexpected
    }
    val repository = new GitClient {
      def isAvailable: UIO[Boolean] = record("git.available").as(git)
      def isWorkTree(workspace: Path): UIO[Boolean] = record(s"git.worktree:$workspace").as(worktree)
      def status(workspace: Path): IO[GitError, CommandOutput] = unexpected
      def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] = unexpected
      def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] = unexpected
      def commitSigned(workspace: Path, message: String) = ZIO.dieMessage("Unexpected Git commit")
    }
    val compiler = new ScalaExecutor {
      def isAvailable: UIO[Boolean] = record("scala.available").as(scala)
      def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String])
          : Task[ExternalFunctionResult.ScalaMode] = unexpected
    }
    Probes(
      calls,
      ZLayer.succeed[BashExecutor](shell) ++
        ZLayer.succeed[GitClient](repository) ++ ZLayer.succeed[ScalaExecutor](compiler)
    )
  }

  private def assertSafeFailure(result: Either[Throwable, ServerExecutionService]): Unit = {
    assert(result.isLeft)
    assert(!result.swap.toOption.get.toString.contains("PRIVATE_SECRET"))
    assertEquals(result.swap.toOption.get.getCause, null)
  }

  private def writeConfig(root: Path, value: Config): Task[Path] =
    ZIO.attemptBlocking(Files.writeString(root.resolve("config.json"), value.toJson))

  private def symlink(link: Path, target: Path): Task[Option[Path]] =
    ZIO.attemptBlocking(Some(Files.createSymbolicLink(link, target))).catchSome {
      case _: UnsupportedOperationException     => ZIO.none
      case _: java.nio.file.FileSystemException => ZIO.none
    }

  private def temporaryRoot: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("yallmo-server-application-"))) { root =>
      ZIO.attemptBlocking {
        val paths = Files.walk(root)
        try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
        finally paths.close()
      }.orDie
    }

  private def run[A](effect: ZIO[Any, Throwable, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe
        .run(effect.timeoutFail(new AssertionError("Server application test timed out"))(20.seconds))
        .getOrThrowFiberFailure()
    }
}
