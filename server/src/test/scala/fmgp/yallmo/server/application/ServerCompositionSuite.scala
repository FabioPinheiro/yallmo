package fmgp.yallmo.server.application

import fmgp.yallmo.skill.SkillContent

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}
import fmgp.yallmo.orchestration.config.ConfigService

import fmgp.yallmo.skill.Skill
import fmgp.yallmo.tool.scalamode.{
  HelloWorldService,
  FilesystemRuntime,
  ScalamodeTool,
  ScalamodeService,
  ScalamodeToolDefinition
}

import fmgp.yallmo.tool.*

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse, LlmProvider, ProviderGenerateOptions}
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.{
  AgentCapabilities,
  AgentConfig,
  Config,
  ConfigDocument,
  FileSystemConfig,
  HasAgentCapabilities,
  OAuthCredentialsConfig,
  ProviderConfig,
  ProviderId
}
import java.nio.file.{Files, Path}
import java.util.Comparator
import munit.FunSuite
import scala.concurrent.Future
import zio.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json
final class ServerCompositionSuite extends FunSuite {
  private val human = new Agent[Any] {
    override val id: AgentId = AgentId("operator")
    override def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
      ZIO.dieMessage("Runtime assembly must not invoke agents")
  }
  private val first = AgentId("first")
  private val second = AgentId("second")
  private val provider = ProviderId.unsafe("local")
  private def definition(prompt: Option[String] = None): AgentConfig =
    AgentConfig(
      "OAIAgent",
      Seq(provider),
      Json.Obj(
        Chunk("model" -> Json.Str("test-model")) ++ Chunk.fromIterable(prompt.map("systemPrompt" -> Json.Str(_)))
      )
    )
  private val config = Config(
    agents = Map(first -> definition(Some("First prompt")), second -> definition()),
    providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
  )

  test("workspace captures a changing configuration source once for runtime choice and owned configuration") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        events <- Ref.make(Vector.empty[String])
        alive <- Ref.make(false)
        reads <- Ref.make(0)
        initial = config.copy(browserAudioPort = 6190)
        changed = Config(
          browserAudioPort = 7190,
          skillSearch = Config.SkillSearchSettings(enabled = true)
        )
        source = new ConfigService {
          def snapshot = reads.updateAndGet(_ + 1).map(count => if count == 1 then initial else changed)
        }
        runtime <- ServerApplication.workspace(source, Chunk.empty, None, root, toolServices(events, alive))
        owned <- runtime.configuration.snapshot
        repeated <- runtime.configuration.snapshot
        resolved <- runtime.resolve(first)
        count <- reads.get
      } yield {
        assertEquals(count, 1)
        assertEquals(owned, initial)
        assertEquals(repeated, initial)
        assertEquals(runtime.browserAudioPort, initial.browserAudioPort)
        assertEquals(resolved.id, first)
        assert(!runtime.availability.availableFunctions.contains(SkillsToolDefinition.SearchSkills))
      }
    })
  }

  test("workspace keeps the OAI bearer resolved at config load through lazy provider initialization") {
    val environmentName = "YALLMO_TEST_OAI_BEARER"
    val token = "synthetic-configured-bearer"
    val json = config
      .copy(providers =
        Map(
          provider -> ProviderConfig.OAI("https://localhost/v1", Some(environmentName))
        )
      )
      .toJson
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        events <- Ref.make(Vector.empty[String])
        alive <- Ref.make(false)
        requests <- Ref.make(0)
        document <- ZIO.fromEither(ConfigDocument.parse(Path.of("test.json"), json, Map(environmentName -> token)))
        client = responseClient(requests, expectedBearer = Some(token))
        runtime <- ServerApplication
          .workspace(document.configuration, Chunk.empty, None, root, toolServices(events, alive))
          .provideSomeEnvironment[Scope](_.add(client))
        loaded <- runtime.catalog.getProvider(provider)
        before <- requests.get
        reply <- loaded match {
          case llm: LlmProvider => llm.inferenceWithText("Hello", ProviderGenerateOptions(), Some("test-model"))
          case _                => ZIO.dieMessage("Expected OAI provider")
        }
        after <- requests.get
      } yield {
        assertEquals(before, 0)
        assertEquals(after, 1)
        assertEquals(reply, "local answer")
      }
    })
  }

  test("workspace composition registers the restricted Scala tool without executing snippets") {
    run {
      ZIO.scoped {
        for {
          root <- temporaryRoot
          events <- Ref.make(Vector.empty[String])
          alive <- Ref.make(false)
          executor = new ScalaExecutor {
            def isAvailable: UIO[Boolean] = ZIO.succeed(true)
            def execute(
                code: String,
                timeout: Duration,
                maxOutputBytes: Int,
                dependencies: Seq[String]
            ): Task[ExternalFunctionResult.ScalaMode] =
              ZIO.dieMessage("Assembly must not execute snippets")
          }
          services = toolServices(events, alive).map(_.add[ScalaExecutor](executor))
          runtime <- ServerApplication.workspace(ConfigService.fixed(Config()), Chunk.empty, None, root, services)
        } yield {
          val definition = runtime.context(None).functions.find(_.name == ScalamodeToolDefinition.Execute).get
          assertEquals(definition, ScalamodeTool.definition)
          assert(runtime.availability.availableFunctions.contains(ScalamodeToolDefinition.Execute))
        }
      }
    }
  }

  test("configured ChatGPT sol binds the hello Scalamode service using the workspace executor") {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        events <- Ref.make(Vector.empty[String])
        alive <- Ref.make(false)
        executions <- Ref.make(0)
        executor: ScalaExecutor = new ScalaExecutor with fmgp.yallmo.tool.scalamode.ScalaCodeExecutorServices {
          def isAvailable = ZIO.succeed(true)
          def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
            ZIO.dieMessage("Expected the bound hello service")
          override def executeWithServices[R <: ScalamodeService](
              code: String,
              service: R,
              timeout: Duration,
              maxOutputBytes: Int,
              dependencies: Seq[String]
          ) = {
            assert(service eq HelloWorldService)
            assertEquals(code, "hello.helloWorld")
            executions.update(_ + 1).as(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("Hello world")))
          }
        }
        sol = AgentId("sol")
        runtime <- ServerApplication.workspace(
          ConfigService.fixed(
            Config(
              agents = Map(
                sol -> AgentConfig(
                  "ChatGPTAgent",
                  Seq(provider),
                  Json.Obj("model" -> Json.Str("test-model")),
                  capabilities = AgentCapabilities(tools = Some(Set(ToolKey.Scalamode)))
                )
              ),
              providers = Map(provider -> ProviderConfig.ChatGPT())
            )
          ),
          Chunk(human),
          None,
          root,
          toolServices(events, alive).map(_.add[ScalaExecutor](executor))
        )
        resolved <- runtime.resolve(sol)
        again <- runtime.resolve(sol)
        before <- executions.get
        bound = resolved.functions.head
        result <- runtime.invoke(
          Message(
            MessageData(
              human.id,
              None,
              java.time.Instant.EPOCH,
              MessagePayload.ToolCall(
                FunctionCall(
                  FunctionCallId.unsafe("hello"),
                  bound.definition.name,
                  """{"code":"hello.helloWorld"}""",
                  workspace = WorkspaceContext.Here
                )
              )
            )
          ),
          resolved
        )
        after <- executions.get
      } yield {
        assert(resolved eq again)
        assertEquals(before, 0)
        assertEquals(after, 1)
        assertEquals(resolved.context.tools.map(_.name), Chunk(ToolKey.Scalamode))
        assertEquals(resolved.context.functions.map(_.name), Chunk(ScalamodeToolDefinition.Execute))
        assertEquals(bound.definition.scalamode.get.services, List(HelloWorldService.inspection))
        assertEquals(runtime.context(Some(resolved)).functions, resolved.functions.map(_.definition))
        assertEquals(result.payload.contentStr, "Hello world")
      }
    })
  }

  test("ChatGPT defaults expose hello and filesystem with private-root isolation and capability filtering") {
    run(ZIO.scoped(for {
      root <- temporaryRoot
      oneRoot <- ZIO.attempt(Files.createDirectory(root.resolve("one")))
      twoRoot <- ZIO.attempt(Files.createDirectory(root.resolve("two")))
      _ <- ZIO.attempt {
        Files.writeString(root.resolve("note.txt"), "workspace")
        Files.writeString(oneRoot.resolve("note.txt"), "one")
        Files.writeString(twoRoot.resolve("note.txt"), "two")
      }
      events <- Ref.make(Vector.empty[String])
      alive <- Ref.make(false)
      executions <- Ref.make(0)
      executor: ScalaExecutor = new ScalaExecutor with fmgp.yallmo.tool.scalamode.ScalaCodeExecutorServices {
        def isAvailable = ZIO.succeed(true)
        def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
          ZIO.dieMessage("Expected default services")
        override def executeWithServices[R <: ScalamodeService](
            code: String,
            service: R,
            timeout: Duration,
            maxOutputBytes: Int,
            dependencies: Seq[String]
        ) = {
          assertEquals(service.inspections.map(_.parameter), List("fs", "hello"))
          assert(service.rpcBinding.isEmpty)
          val dispatcher = service.localRpcBinding.get
          val fs = FilesystemRuntime.contract.client(new fmgp.rpc.RpcConnection {
            def call(serviceId: String, version: Int, method: String, arguments: Chunk[Json]) =
              dispatcher.dispatch(serviceId, version, method, arguments)
            def close = ZIO.unit
          })
          (for {
            _ <- executions.update(_ + 1)
            _ <- fs.writeUtf8("via-scala.txt", "written", fmgp.yallmo.fs.WriteMode.Replace)
            text <- fs.readUtf8("note.txt")
          } yield ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed(text)))
            .mapError(error => new Exception(error.toString))
        }
      }
      fallback = AgentId("workspace-defaults")
      partial = AgentId("partial-defaults")
      disabled = AgentId("disabled-defaults")
      chat = AgentConfig("ChatGPTAgent", Seq(provider), Json.Obj("model" -> Json.Str("test-model")))
      runtime <- ServerApplication.workspace(
        ConfigService.fixed(
          Config(
            agents = Map(
              first -> chat.copy(filesystem = Some(FileSystemConfig(oneRoot.toString))),
              second -> chat.copy(filesystem = Some(FileSystemConfig(twoRoot.toString))),
              fallback -> chat,
              partial -> chat.copy(capabilities =
                AgentCapabilities(functions =
                  Some(Set(FilesystemToolDefinition.ReadFile, ScalamodeToolDefinition.Execute))
                )
              ),
              disabled -> chat.copy(capabilities = AgentCapabilities(tools = Some(Set(ToolKey.Filesystem))))
            ),
            providers = Map(provider -> ProviderConfig.ChatGPT())
          )
        ),
        Chunk(human),
        None,
        root,
        toolServices(events, alive).map(_.add[ScalaExecutor](executor))
      )
      bindings <- ZIO.foreach(List(first, second, fallback))(runtime.resolve)
      before <- executions.get
      values <- ZIO.foreach(bindings) { binding =>
        val function = binding.functions.find(_.definition.name == ScalamodeToolDefinition.Execute).get
        assertEquals(function.definition.scalamode.get.services.map(_.parameter), List("fs", "hello"))
        function
          .execute(
            ExternalFunctionCall(ScalamodeToolDefinition.Execute, """{"code":"fs.readUtf8(\"note.txt\")"}""")
          )
          .provideEnvironment(ZEnvironment(fmgp.yallmo.orchestration.RunContext(executionId = None)))
      }
      narrowed <- runtime.resolve(partial)
      noScala <- runtime.resolve(disabled)
      again <- runtime.resolve(first)
    } yield {
      assertEquals(before, 0)
      assertEquals(values.map(_.text), List("one", "two", "workspace"))
      assertEquals(
        narrowed.functions
          .find(_.definition.name == ScalamodeToolDefinition.Execute)
          .get
          .definition
          .scalamode
          .get
          .services,
        List(HelloWorldService.inspection)
      )
      assert(!noScala.functions.exists(_.definition.name == ScalamodeToolDefinition.Execute))
      assert(bindings.head eq again)
      for directory <- List(root, oneRoot, twoRoot) do
        assertEquals(Files.readString(directory.resolve("via-scala.txt")), "written")
    }))
  }

  test(
    "workspace composition keeps private native read roots and code-only Scala separate in direct and session calls"
  ) {
    run(ZIO.scoped {
      for {
        root <- temporaryRoot
        oneRoot <- ZIO.attempt(Files.createDirectory(root.resolve("one")))
        twoRoot <- ZIO.attempt(Files.createDirectory(root.resolve("two")))
        _ <- ZIO.attempt {
          Files.writeString(root.resolve("notes.txt"), "workspace")
          Files.writeString(oneRoot.resolve("notes.txt"), "one")
          Files.writeString(twoRoot.resolve("notes.txt"), "two")
          Files.writeString(root.resolve("workspace-only.txt"), "workspace")
          Files.writeString(oneRoot.resolve("one-only.txt"), "one")
          Files.writeString(twoRoot.resolve("two-only.txt"), "two")
        }
        events <- Ref.make(Vector.empty[String])
        alive <- Ref.make(false)
        executor = new ScalaExecutor {
          def isAvailable: UIO[Boolean] = ZIO.succeed(true)
          def execute(
              code: String,
              timeout: Duration,
              maxOutputBytes: Int,
              dependencies: Seq[String]
          ): Task[ExternalFunctionResult.ScalaMode] =
            ZIO.attempt {
              assertEquals(code, "1 + 1")
              ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("2"))
            }
        }
        coachId = AgentId("coach-private")
        fallback = AgentId("workspace")
        invalid = AgentId("invalid")
        runtime <- ServerApplication
          .workspace(
            ConfigService.fixed(
              config.copy(agents =
                Map(
                  first -> definition().copy(filesystem = Some(FileSystemConfig(oneRoot.toString))),
                  second -> definition().copy(filesystem = Some(FileSystemConfig(twoRoot.toString))),
                  fallback -> definition(),
                  coachId -> definition()
                    .copy(agentType = "CoachAgent", filesystem = Some(FileSystemConfig(oneRoot.toString))),
                  invalid -> definition().copy(filesystem = Some(FileSystemConfig(root.resolve("absent").toString)))
                )
              )
            ),
            Chunk(human),
            Some(root),
            root,
            toolServices(events, alive).map(_.add[ScalaExecutor](executor))
          )
          .provideSomeEnvironment[Scope](_.add[Client](selectedFilesystemClient))
        one <- runtime.resolve(first)
        two <- runtime.resolve(second)
        workspace <- runtime.resolve(fallback)
        again <- runtime.resolve(first)
        failed <- runtime.resolve(invalid).either
        setRequest = Message(
          MessageData(
            human.id,
            None,
            java.time.Instant.EPOCH,
            MessagePayload.ToolCall(
              FunctionCall(
                FunctionCallId.unsafe("shared-plan-set"),
                SdlcToolDefinition.SetTasks,
                """{"tasksJson":[{"id":"","title":"Shared by both agents"}]}""",
                workspace = WorkspaceContext.Here
              )
            )
          )
        )
        savedPlan <- runtime.invoke(setRequest, one)
        readRequest = Message(
          MessageData(
            human.id,
            None,
            java.time.Instant.EPOCH,
            MessagePayload.ToolCall(
              FunctionCall(
                FunctionCallId.unsafe("shared-plan-read"),
                SdlcToolDefinition.ReadTask,
                """{"taskIds":["T-1"]}""",
                workspace = WorkspaceContext.Here
              )
            )
          )
        )
        sharedPlan <- runtime.invoke(readRequest, two)
        results <- ZIO.foreachPar(List(one -> "one", two -> "two", workspace -> "workspace")) { (binding, expected) =>
          def input(key: FunctionKey, arguments: String): Message = Message(
            MessageData(
              human.id,
              None,
              java.time.Instant.EPOCH,
              MessagePayload.ToolCall(
                FunctionCall(
                  FunctionCallId.unsafe(s"direct-$expected-${key.value}"),
                  key,
                  arguments,
                  workspace = WorkspaceContext.Here
                )
              )
            )
          )
          for {
            read <- runtime.invoke(input(FilesystemToolDefinition.ReadFile, """{"path":"notes.txt"}"""), binding)
            listing <- runtime.invoke(input(FilesystemToolDefinition.ListFiles, """{"path":"."}"""), binding)
            escaped <- runtime
              .invoke(input(FilesystemToolDefinition.ReadFile, """{"path":"../notes.txt"}"""), binding)
            missing <-
              if expected == "workspace" then ZIO.none
              else
                runtime
                  .invoke(input(FilesystemToolDefinition.ReadFile, """{"path":"workspace-only.txt"}"""), binding)
                  .asSome
            computed <- runtime.invoke(input(ScalamodeToolDefinition.Execute, """{"code":"1 + 1"}"""), binding)
            session <- runtime.master.createSession(SessionId.unsafe(s"private-$expected"), Chunk(human.id, binding.id))
            turn <- runtime.master.submit(session.id, human.id, AgentTask("read"), AgentRunner.execution(binding))
          } yield {
            assertEquals(read.payload.contentStr, expected)
            assert(listing.payload.contentStr.contains(s"$expected-only.txt"))
            if expected != "workspace" then assert(!listing.payload.contentStr.contains("workspace-only.txt"))
            assertEquals(ujson.read(escaped.payload.contentStr)("error")("kind").str, "ToolExecutionFailed")
            missing.foreach(message =>
              assertEquals(ujson.read(message.payload.contentStr)("error")("kind").str, "ToolExecutionFailed")
            )
            assertEquals(computed.payload.contentStr, "2")
            assertEquals(turn.result, AgentResult(binding.id, expected))
          }
        }
        coach <- runtime.resolve(coachId)
      } yield {
        assert(!coach.adapter.asInstanceOf[HasAgentCapabilities].capabilities.allowsTool(ToolKey.Scalamode))
        assertEquals(results.size, 3)
        assertEquals(sharedPlan.payload.contentStr, savedPlan.payload.contentStr)
        assert(sharedPlan.payload.contentStr.contains("Shared by both agents"))
        assert(Files.exists(root.resolve("sdlc/tasks.jsonl")))
        assert(!Files.exists(oneRoot.resolve("sdlc")))
        assert(!Files.exists(twoRoot.resolve("sdlc")))
        assert(failed.isLeft, "An invalid explicit private root must not fall back to workspace")
        assert(one eq again, "Complete executable selection, not just its adapter or filesystem, is cached")
        assert(one.filesystem.get eq again.filesystem.get)
        val keys = runtime.context(Some(one)).functions.map(_.name)
        assertEquals(keys.distinct, keys)
        assertEquals(
          runtime.context(Some(one)).functions.find(_.name == ScalamodeToolDefinition.Execute).get,
          ScalamodeTool.definition
        )
      }
    })
  }

  test("coach submits with scoped notebook tools and persists drafts without exposing other roots") {
    run {
      ZIO.scoped {
        for {
          root <- temporaryRoot
          _ <- ZIO.attempt {
            Files.createDirectories(root.resolve("experiences"))
            Files.writeString(root.resolve("experiences/project.md"), "User-reported Scala experience")
          }
          requests <- Ref.make(0)
          coach = definition().copy(
            agentType = "CoachAgent",
            filesystem = Some(FileSystemConfig(root.toString)),
            capabilities = AgentCapabilities(
              tools = Some(Set(ToolKey.Coach)),
              functions = Some(fmgp.yallmo.agents.CoachApplicationTools.Definitions.map(_.name).toSet)
            )
          )
          otherRoot <- ZIO.attempt(Files.createDirectory(root.resolve("other-coach")))
          runtime <- ServerApplication
            .make(
              ConfigService.fixed(
                config.copy(agents =
                  Map(first -> coach, second -> coach.copy(filesystem = Some(FileSystemConfig(otherRoot.toString))))
                )
              ),
              Chunk(human)
            )
            .provideEnvironment(
              ZEnvironment(
                responseClient(
                  requests,
                  Some(
                    """{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"save-call","type":"function","function":{"name":"coach_save_application","arguments":"{\"expectedRevision\":0,\"application\":{\"id\":\"acme-scala\",\"company\":\"Acme\",\"role\":\"Scala engineer\",\"stage\":\"interviewing\",\"replyDraft\":\"Tuesday works.\"}}"}}]},"finish_reason":"tool_calls"}]}"""
                  )
                )
              )
            )
          binding <- runtime.resolve(first)
          cached <- runtime.resolve(first)
          before <- requests.get
          submission = runtime.submission(human.id, Some(binding))
          session <- submission.create(Some("coach-session"))
          result <- submission.submit(Some(session.id.value), "Help me plan my next career move")
          after <- requests.get
          other <- runtime.resolve(second)
          otherNotebook <- runtime.invoke(
            Message(
              MessageData(
                human.id,
                None,
                java.time.Instant.EPOCH,
                MessagePayload.ToolCall(
                  FunctionCall(
                    FunctionCallId.unsafe("other-notebook"),
                    fmgp.yallmo.agents.CoachApplicationTools.ListKey,
                    "{}",
                    workspace = WorkspaceContext.Here
                  )
                )
              )
            ),
            other
          )
        } yield {
          assert(binding eq cached, "Private wiring belongs to the cached resolved generation")
          assertEquals(otherNotebook.payload.contentStr, "[]")
          assert(binding.settings.nonEmpty)
          assertEquals(before, 0)
          assertEquals(after, 2)
          assertEquals(result.result.agentId, first)
          assertEquals(
            binding.adapter.asInstanceOf[HasAgentCapabilities].capabilities.tools,
            Some(Set(ToolKey.Coach))
          )
          assert(Files.readString(root.resolve("applications.jsonl")).contains("Tuesday works."))
          assert(runtime.context(None).functions.isEmpty)
          assertEquals(
            runtime.context(Some(binding)).functions.map(_.name).toSet,
            fmgp.yallmo.agents.CoachApplicationTools.Definitions.map(_.name).toSet
          )
        }
      }
    }
  }

  test("coach can omit model and inherit the ChatGPT provider default without inference or authentication") {
    run {
      ZIO.scoped {
        for {
          root <- temporaryRoot
          requests <- Ref.make(0)
          coach = AgentConfig("CoachAgent", Seq(provider), filesystem = Some(FileSystemConfig(root.toString)))
          runtime <- ServerApplication
            .make(
              ConfigService.fixed(
                config.copy(agents = Map(first -> coach), providers = Map(provider -> ProviderConfig.ChatGPT()))
              ),
              Chunk.empty
            )
            .provideEnvironment(ZEnvironment(responseClient(requests)))
          selected <- runtime.resolve(first)
          explicitRuntime <- ServerApplication
            .make(
              ConfigService.fixed(
                config.copy(
                  agents = Map(first -> coach.copy(config = Json.Obj("model" -> Json.Str("explicit-model")))),
                  providers = Map(provider -> ProviderConfig.ChatGPT())
                )
              ),
              Chunk.empty
            )
            .provideEnvironment(ZEnvironment(responseClient(requests)))
          explicit <- explicitRuntime.resolve(first)
          oaiRuntime <- ServerApplication.make(
            ConfigService.fixed(config.copy(agents = Map(first -> coach))),
            Chunk.empty
          )
          missing <- oaiRuntime.resolve(first).either
          summaries <- runtime.agentSummaries
          calls <- requests.get
        } yield {
          def model(binding: ResolvedAgent): String = binding.settings.get.model
          assertEquals(model(selected), fmgp.yallmo.provider.openai.OpenAiCodexConfig.Model)
          assertEquals(model(explicit), "explicit-model")
          assertEquals(summaries.head.model, None)
          assert(missing.swap.toOption.get.getMessage.contains("provider has no default model"))
          assertEquals(calls, 0)
        }
      }
    }
  }

  test("selection logs failures once with single-line diagnostics and leaves successful loading silent") {
    val logs = new java.util.concurrent.CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    run(ZIO.scoped {
      for {
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        runtime <- ServerApplication.make(ConfigService.fixed(config), Chunk(human))
        _ <- runtime.resolve(first)
        _ <- runtime.resolve(first)
        _ <- ZIO.succeed(assert(logs.isEmpty))
        unknown = AgentId("missing\nforged\u2028entry")
        failure <- runtime.resolve(unknown).either
      } yield {
        assertEquals(failure, Left(YallmoError.UnknownAgent(unknown)))
        assertEquals(logs.size(), 1)
        val line = logs.get(0)
        assert(line.contains("level=ERROR"))
        assert(line.contains("Unable to load agent 'missing?forged?entry'"))
        assert(line.contains("No agent is registered with id 'missing?forged?entry'"))
        assert(!line.contains("\n"))
        assert(!line.contains("\u2028"))
      }
    })
  }

  test("selection reuses one lazy registry and opened storage without changing existing bindings") {
    run {
      for {
        runtime <- ServerApplication.make(
          ConfigService.fixed(
            config.copy(agents = config.agents.updated(AgentId("unrelated"), AgentConfig("Unsupported")))
          ),
          Chunk(human)
        )
        one <- runtime.resolve(first)
        saved <- runtime.master.createSession(SessionId.unsafe("shared"), Chunk(human.id, first))
        two <- runtime.resolve(second)
        again <- runtime.resolve(first)
        loaded <- runtime.master.loadSession(saved.id)
        unknown <- runtime.resolve(AgentId("missing")).either
      } yield {
        assert(one.adapter eq again.adapter)
        assert(one.adapter.id != two.adapter.id)
        assertEquals(runtime.context(Some(one)).systemPrompt, "First prompt")
        assertEquals(runtime.context(Some(two)).systemPrompt, ServerApplication.DefaultSystemPrompt)
        assertEquals(runtime.context(None).systemPrompt, ServerApplication.DefaultSystemPrompt)
        assertEquals(loaded, saved)
        assertEquals(unknown, Left(YallmoError.UnknownAgent(AgentId("missing"))))
      }
    }
  }

  test("startup rejects unknown capability IDs on unselected configured agents before inference") {
    run {
      for {
        requests <- Ref.make(0)
        unselected = definition().copy(
          capabilities = AgentCapabilities(functions = Some(Set(FunctionKey.unsafe("unselected_typo"))))
        )
        outcome <- ServerApplication
          .make(ConfigService.fixed(config.copy(agents = config.agents.updated(second, unselected))), Chunk(human))
          .provideEnvironment(ZEnvironment(responseClient(requests)))
          .either
        calls <- requests.get
      } yield {
        val error = outcome.swap.toOption.get
        assert(error.isInstanceOf[YallmoError.InvalidConfig])
        assert(error.getMessage.contains("Agent 'second' capabilities.functions contains unknown IDs: unselected_typo"))
        assertEquals(calls, 0, "Startup validation must not invoke a provider or require agent selection")
      }
    }
  }

  test("capability validation precedes filesystem creation; valid composition opens the configured root") {
    run {
      ZIO.scoped {
        for {
          root <- temporaryRoot
          target = root.resolve("runtime")
          restricted = config.copy(agents =
            Map(
              first -> definition().copy(
                capabilities = AgentCapabilities(functions = Some(Set(FunctionKey.unsafe("unavailable"))))
              )
            )
          )
          rejected <- ServerApplication.make(ConfigService.fixed(restricted), Chunk(human), Some(target)).either
          _ = {
            assert(rejected.isLeft)
            assert(!Files.exists(target), "Invalid capability configuration must not create storage")
          }
          opened <- ServerApplication.make(ConfigService.fixed(config), Chunk(human), Some(target))
          session <- opened.master.createSession(SessionId.unsafe("persisted"), Chunk(human.id))
        } yield {
          assertEquals(session.id, SessionId.unsafe("persisted"))
          assert(Files.exists(target.resolve("objects.jsonl")))
        }
      }
    }
  }

  test("server factory owns default workspace storage while explicit storage APIs remain independent") {
    run {
      ZIO.scoped {
        for {
          root <- temporaryRoot
          storage = root.resolve("storage")
          overrideStorage = root.resolve("override")
          path = root.resolve("server.json")
          _ <- ZIO.attempt(Files.writeString(path, Config().toJson))
          first <- ServerApplication.workspace(ConfigService.fixed(Config()), Chunk(human), None, root)
          _ <- first.master.createSession(SessionId.unsafe("memory"), Chunk(human.id))
          reopened <- ServerApplication.workspace(ConfigService.fixed(Config()), Chunk(human), None, root)
          empty <- reopened.master.listSessions
          persisted <- ServerApplication.workspace(ConfigService.fixed(Config()), Chunk(human), Some(storage), root)
          _ <- persisted.master.createSession(SessionId.unsafe("persisted"), Chunk(human.id))
          again <- ServerApplication.workspace(ConfigService.fixed(Config()), Chunk(human), Some(storage), root)
          saved <- again.master.loadSession(SessionId.unsafe("persisted"))
          explicit <- ServerApplication.workspace(
            ConfigService.fixed(Config()),
            Chunk(human),
            Some(overrideStorage),
            root
          )
          separate <- explicit.master.listSessions
        } yield {
          assertEquals(empty, Chunk.empty)
          assertEquals(saved.id, SessionId.unsafe("persisted"))
          assertEquals(separate, Chunk.empty)
          assert(Files.exists(storage.resolve("objects.jsonl")))
          assert(Files.exists(overrideStorage.resolve("objects.jsonl")))
          assert(!Files.exists(root.resolve("objects.jsonl")))
        }
      }
    }
  }

  test("workspace tools stay alive for environment-free submissions and selections, then close with the application") {
    run {
      for {
        events <- Ref.make(Vector.empty[String])
        alive <- Ref.make(false)
        requests <- Ref.make(0)
        _ <- ZIO.scoped {
          for {
            root <- temporaryRoot
            workspace <- ZIO.attempt(Files.createDirectory(root.resolve("workspace")))
            _ <- ZIO.attempt(Files.createDirectory(root.resolve("storage")))
            _ <- ZIO.attempt(Files.writeString(workspace.resolve("notes.txt"), "fake content"))
            client = toolClient(requests)
            runtime <- ServerApplication
              .workspace(
                ConfigService.fixed(config),
                Chunk(human),
                Some(root.resolve("storage")),
                workspace,
                toolServices(events, alive)
              )
              .provideSomeEnvironment[Scope](_.add[Client](client))
            availability = runtime.availability
            one <- runtime.resolve(first)
            selected = runtime.submission(human.id, Some(one))
            session <- selected.create(Some("shared-tools"))
            // No tool services are present at either submission call site.
            firstSubmission: IO[SessionSubmitFailure, SessionTurn] =
              selected.submit(Some(session.id.value), "read once")
            firstTurn <- firstSubmission
            two <- runtime.resolve(second)
            switched = runtime.submission(human.id, Some(two))
            secondSubmission: IO[SessionSubmitFailure, SessionTurn] =
              switched.submit(Some(session.id.value), "read again")
            secondTurn <- secondSubmission
            stored <- selected.load(session.id.value)
            running <- alive.get
            calls <- events.get
            requestCount <- requests.get
          } yield {
            assert(running, "Tool services must remain open after workspace startup and both submissions")
            assertEquals(
              availability.availableFunctions,
              Chunk(
                FilesystemToolDefinition.ReadFile,
                FilesystemToolDefinition.ListFiles,
                SdlcToolDefinition.SetTasks,
                SdlcToolDefinition.ReadTask,
                SdlcToolDefinition.SetIntents,
                SdlcToolDefinition.ReadIntent,
                SdlcToolDefinition.List
              )
            )
            assertEquals(
              runtime.context(None).functions,
              Chunk(ReadFileTool.definition, ListFilesTool.definition) ++ fmgp.yallmo.tool.sdlc.SdlcTools.Definitions
            )
            assertEquals(firstTurn.result, AgentResult(first, "read successfully"))
            assertEquals(secondTurn.result, AgentResult(second, "read successfully"))
            assertEquals(firstTurn.session.id, secondTurn.session.id)
            assertEquals(stored, secondTurn.session)
            assertEquals(stored.agentIds, Chunk(human.id, first, second))
            assertEquals(requestCount, 4)
            assertEquals(
              calls,
              Vector(
                "acquire",
                "bash.available",
                "git.available",
                "scala.available"
              )
            )
          }
        }
        running <- alive.get
        calls <- events.get
      } yield {
        assert(!running)
        assertEquals(calls.last, "release")
        assertEquals(calls.count(_ == "acquire"), 1)
        assertEquals(calls.count(_ == "release"), 1)
      }
    }
  }

  test("server loader accepts terminal-free config, returns safe summaries and persists the supplied local author") {
    run {
      ZIO.scoped {
        for {
          root <- temporaryRoot
          requests <- Ref.make(0)
          account = ProviderId.unsafe("account")
          echo = AgentId("echo")
          privateConfig = config.copy(
            agents = config.agents ++ Map(
              AgentId("account-agent") -> AgentConfig("ChatGPTAgent", Seq(account)),
              echo -> AgentConfig("EchoAgent", filesystem = Some(FileSystemConfig("PRIVATE_ROOT")))
            ),
            providers = config.providers.updated(
              account,
              ProviderConfig.ChatGPT(Some(OAuthCredentialsConfig("PRIVATE_ACCESS", "PRIVATE_REFRESH", 0)))
            ),
            browserAudioPort = 5123
          )
          path <- ZIO.attemptBlocking(Files.writeString(root.resolve("yallmo.json"), privateConfig.toJson))
          startup <- ServerApplication
            .load(Chunk(human), path, Some(root.resolve("storage")))
            .provideEnvironment(ZEnvironment(responseClient(requests)))
          (runtime, catalog) = startup
          ids <- runtime.catalog.listAgentIds
          registered <- runtime.catalog.getAgent(human.id)
          entries <- catalog.list
          summaries <- runtime.agentSummaries
          binding <- runtime.resolve(first)
          before <- requests.get
          submission = runtime.submission(human.id, Some(binding))
          session <- submission.create(Some("local-author"))
          turn <- submission.submit(Some(session.id.value), "supplied author")
          // Reopen the durable store to prove authorship is not just an in-memory UI value.
          reloaded <- OrchestratorLive.filesystem(root.resolve("storage"), runtime.catalog)
          stored <- reloaded.loadSession(session.id)
          after <- requests.get
        } yield {
          assertEquals(before, 0, "Loading, listing, resolving and opening must not invoke providers or authentication")
          assertEquals(after, 1)
          assert(registered eq human)
          assert(ids.contains(human.id))
          assertEquals(runtime.browserAudioPort, 5123)
          assertEquals(ServerApplication.DefaultConfigPath, Path.of("yallmo.json"))
          assertEquals(summaries.map(_.id), Vector(AgentId("account-agent"), echo, first, second))
          assertEquals(
            summaries.find(_.id == first).get,
            ServerApplication.AgentSummary(first, "OAIAgent", Vector("local"), Some("test-model"))
          )
          assertEquals(summaries.find(_.id == echo).get.model, None)
          val display = summaries.toString + entries.toString
          List("PRIVATE_ACCESS", "PRIVATE_REFRESH", "PRIVATE_ROOT", "First prompt").foreach(value =>
            assert(!display.contains(value))
          )
          assertEquals(stored, turn.session)
          assertEquals(stored.messages.map(_.agentId), Chunk(human.id, first))
          assertEquals(
            stored.messages.map(_.payload),
            Chunk(MessagePayload.User("supplied author"), MessagePayload.Assistant("local answer"))
          )
        }
      }
    }
  }

  test("server loader initializes an empty catalog without defaults and rejects registered ID collisions") {
    run {
      ZIO.scoped {
        for {
          root <- temporaryRoot
          path = root.resolve("yallmo.json")
          startup <- ServerApplication.load(Chunk(human), path)
          (runtime, _) = startup
          ids <- runtime.catalog.listAgentIds
          summaries <- runtime.agentSummaries
          initialized <- ZIO.attemptBlocking(Files.readString(path).fromJson[Config].toOption.get)
          rejected <- runtime.submission(human.id, None).submit(None, "no fallback").either
          sessions <- runtime.master.listSessions
          duplicate <- ServerApplication.load(Chunk(human, human), path).either
          _ <- ZIO.attemptBlocking(Files.writeString(path, config.copy(agents = Map(human.id -> definition())).toJson))
          collision <- ServerApplication.load(Chunk(human), path).either
        } yield {
          assertEquals(initialized, Config())
          assertEquals(Files.readString(path).fromJson[Config].toOption.get.agents.keySet, Set(human.id))
          assertEquals(ids, Chunk(human.id))
          assertEquals(summaries, Vector.empty)
          assert(rejected.isLeft)
          assertEquals(sessions, Chunk.empty)
          assert(duplicate.isLeft)
          assert(collision.isLeft)
        }
      }
    }
  }

  test("agent summaries sanitize display fields and project only the model from opaque agent settings") {
    run {
      val configured = config.copy(agents =
        Map(
          first -> definition().copy(
            agentType = "OAIAgent\u001b\u202e",
            config = Json.Obj("model" -> Json.Str("display\nmodel"), "secret" -> Json.Str("PRIVATE_SETTING"))
          )
        )
      )
      ServerApplication.make(ConfigService.fixed(configured), Chunk.empty).flatMap(_.agentSummaries).map { summaries =>
        assertEquals(
          summaries,
          Vector(ServerApplication.AgentSummary(first, "OAIAgent??", Vector("local"), Some("display?model")))
        )
        assert(!summaries.toString.contains("PRIVATE_SETTING"))
      }
    }
  }

  test("summary models are optional configuration metadata independent of agent type and validity") {
    run {
      val cases = List(
        ("missing", Json.Obj(), None),
        ("blank", Json.Obj("model" -> Json.Str("  ")), None),
        ("null", Json.Obj("model" -> Json.Null), None),
        ("number", Json.Obj("model" -> Json.Num(42)), None),
        ("explicit", Json.Obj("model" -> Json.Str(" configured-model ")), Some("configured-model"))
      )
      val definitions = for {
        kind <- List("OAIAgent", "ChatGPTAgent", "CoachAgent", "EchoAgent", "UnknownAgent")
        (label, settings, expected) <- cases
      } yield (AgentId(s"$kind-$label"), AgentConfig(kind, config = settings), expected)
      for {
        requests <- Ref.make(0)
        runtime <- ServerApplication
          .make(
            ConfigService.fixed(
              Config(agents = definitions.map { case (id, definition, _) => id -> definition }.toMap)
            ),
            Chunk.empty
          )
          .provideEnvironment(ZEnvironment(responseClient(requests)))
        summaries <- runtime.agentSummaries.map(_.map(summary => summary.id -> summary.model).toMap)
        calls <- requests.get
      } yield {
        definitions.foreach { case (id, _, expected) => assertEquals(summaries(id), expected) }
        assertEquals(calls, 0)
      }
    }
  }

  private val voiceId = AgentId("voice")
  private val voiceDefinition = definition(Some("Transcribe exactly")).copy(
    capabilities = AgentCapabilities(tools = Some(Set.empty), skills = Some(Set.empty), functions = Some(Set.empty))
  )

  test("explicit transcriber validation returns a local audio adapter without provider or authentication calls") {
    run {
      for {
        requests <- Ref.make(0)
        runtime <- ServerApplication
          .make(ConfigService.fixed(config.copy(agents = Map(voiceId -> voiceDefinition))), Chunk(human))
          .provideEnvironment(ZEnvironment(responseClient(requests)))
        selected <- runtime.resolveTranscriber(voiceId, StaticContext[Any]("chat"))
        calls <- requests.get
      } yield {
        assertEquals(selected._1.id, voiceId)
        assertEquals(selected._2.model, "test-model")
        assertEquals(selected._2.systemPrompt, "Transcribe exactly")
        assertEquals(calls, 0)
      }
    }
  }

  test("transcriber validation rejects missing IDs, invalid settings and non-audio adapters with sanitized errors") {
    run {
      val unsafeId = AgentId("selected\u001b\u202e")
      val invalid = List(
        voiceDefinition.copy(config = Json.Obj()),
        voiceDefinition.copy(config = Json.Obj("model" -> Json.Str("audio"))),
        voiceDefinition.copy(config = Json.Obj("model" -> Json.Str(" "), "systemPrompt" -> Json.Str("voice"))),
        voiceDefinition.copy(agentType = "ChatGPTAgent"),
        voiceDefinition.copy(
          agentType = "EchoAgent",
          providerIds = Seq.empty,
          filesystem = Some(FileSystemConfig("PRIVATE_MISSING_ROOT"))
        )
      )
      for {
        requests <- Ref.make(0)
        errors <- ZIO.foreach(invalid) { definition =>
          for {
            runtime <- ServerApplication
              .make(ConfigService.fixed(config.copy(agents = Map(unsafeId -> definition))), Chunk.empty)
              .provideEnvironment(ZEnvironment(responseClient(requests)))
            result <- runtime.resolveTranscriber(unsafeId, StaticContext[Any]("chat")).either
          } yield result.swap.toOption.get.getMessage
        }
        runtime <- ServerApplication.make(ConfigService.fixed(config), Chunk(human))
        missing <- runtime.resolveTranscriber(AgentId("missing"), StaticContext[Any]("chat")).either
        registeredOnly <- runtime.resolveTranscriber(human.id, StaticContext[Any]("chat")).either
        calls <- requests.get
      } yield {
        errors.foreach { message =>
          assert(message.startsWith("Transcriber 'selected??':"))
          List("\u001b", "\u202e", "PRIVATE_MISSING_ROOT").foreach(value => assert(!message.contains(value)))
        }
        assert(missing.isLeft)
        assert(registeredOnly.isLeft, "A registered local human is not a configured transcriber")
        assertEquals(calls, 0)
      }
    }
  }

  test("transcriber policy checks effective tool and skill catalogs including partial inheritance") {
    run {
      val tool = StaticContext[Any](
        "chat",
        functions = Chunk(FunctionToolDefinition(FunctionKey.unsafe("shell"), "commands"))
      )
      val skill = StaticContext[Any]("chat", skills = Chunk(Skill("brief", "brief", SkillContent("be brief"))))
      def check(policy: AgentCapabilities, context: StaticContext[Any]) =
        ServerApplication
          .make(
            ConfigService.fixed(config.copy(agents = Map(voiceId -> voiceDefinition.copy(capabilities = policy)))),
            Chunk.empty
          )
          .flatMap(_.resolveTranscriber(voiceId, context))
          .either
      for {
        inherited <- ZIO.foreach(List(tool, skill))(check(AgentCapabilities(), _))
        partial <- check(AgentCapabilities(functions = Some(Set.empty)), skill)
        allowed <- check(AgentCapabilities(functions = Some(Set(FunctionKey.unsafe("shell")))), tool)
        unknown <- check(AgentCapabilities(functions = Some(Set(FunctionKey.unsafe("unknown")))), tool)
        empty <- check(AgentCapabilities(functions = Some(Set.empty)), tool)
        noCatalog <- check(AgentCapabilities(), StaticContext[Any]("chat"))
      } yield {
        assert(inherited.forall(_.isLeft))
        assert(partial.isLeft)
        assert(allowed.isLeft)
        assert(unknown.swap.toOption.get.getMessage.contains("unknown"))
        assert(empty.isRight)
        assert(noCatalog.isRight)
      }
    }
  }

  extension (application: ServerApplication)
    private def submission(author: AgentId, selection: Option[ResolvedAgent]): TestSubmission =
      new TestSubmission(application, author, selection)

  private final class TestSubmission(application: ServerApplication, author: AgentId, selected: Option[ResolvedAgent]) {
    def create(name: Option[String]): IO[YallmoError, Session] =
      application.master.createSession(
        SessionId.unsafe(name.get),
        Chunk(author) ++ Chunk.fromIterable(selected.map(_.id))
      )
    def load(id: String): IO[YallmoError, Session] = application.master.loadSession(SessionId.unsafe(id))
    def submit(previous: Option[String], prompt: String): IO[SessionSubmitFailure, SessionTurn] = selected match {
      case None        => ZIO.fail(SessionSubmitFailure(YallmoError.InvalidConfig("No agent selected"), None))
      case Some(agent) =>
        application.master.submit(
          SessionId.unsafe(previous.get),
          author,
          AgentTask(prompt),
          AgentRunner.execution(agent)
        )
    }
  }

  private def responseClient(
      requests: Ref[Int],
      firstReply: Option[String] = None,
      expectedBearer: Option[String] = None
  ): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      override def request(
          version: Version,
          method: Method,
          url: URL,
          headers: Headers,
          body: Body,
          sslConfig: Option[ClientSSLConfig],
          proxy: Option[Proxy]
      )(using Trace): Task[Response] = {
        val _ = (version, method, body, sslConfig, proxy)
        requests.updateAndGet(_ + 1).map { count =>
          expectedBearer.foreach { token =>
            assertEquals(url.encode, "https://localhost/v1/chat/completions")
            assertEquals(headers.get("Authorization"), Some(s"Bearer $token"))
          }
          Response.text(
            if count == 1 && firstReply.nonEmpty then firstReply.get
            else """{"choices":[{"message":{"role":"assistant","content":"local answer"},"finish_reason":"stop"}]}"""
          )
        }
      }
      override def socket[Env1 <: Any](version: Version, url: URL, headers: Headers, app: WebSocketApp[Env1])(using
          Trace,
          Scope =:= Scope
      ): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("Unexpected WebSocket request")
      }
    })

  private def selectedFilesystemClient: Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      override def request(
          version: Version,
          method: Method,
          url: URL,
          headers: Headers,
          body: Body,
          sslConfig: Option[ClientSSLConfig],
          proxy: Option[Proxy]
      )(using Trace): Task[Response] = {
        val _ = (version, method, url, headers, sslConfig, proxy)
        body.asString.map { text =>
          val request = ujson.read(text)
          val messages = request("messages").arr
          val outputs = messages.filter(_("role").str == "tool").map(_("content").str)
          val response = if outputs.nonEmpty then {
            assertEquals(outputs.size, 2)
            val read = outputs(0)
            assert(outputs(1).contains("notes.txt"))
            ujson.Obj("role" -> "assistant", "content" -> read)
          } else {
            val calls = List(
              ("readFile", ujson.Obj("path" -> "notes.txt")),
              ("listFiles", ujson.Obj("path" -> "."))
            ).zipWithIndex.map { case ((name, arguments), index) =>
              ujson.Obj(
                "id" -> s"call-$index",
                "type" -> "function",
                "function" -> ujson.Obj("name" -> name, "arguments" -> ujson.write(arguments))
              )
            }
            ujson.Obj("role" -> "assistant", "tool_calls" -> ujson.Arr.from(calls))
          }
          Response.text(
            ujson.write(
              ujson.Obj(
                "choices" -> ujson.Arr(
                  ujson.Obj(
                    "message" -> response,
                    "finish_reason" -> (if outputs.nonEmpty then "stop" else "tool_calls")
                  )
                )
              )
            )
          )
        }
      }
      override def socket[Env1 <: Any](version: Version, url: URL, headers: Headers, app: WebSocketApp[Env1])(using
          Trace,
          Scope =:= Scope
      ): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("Unexpected WebSocket request")
      }
    })

  private def toolServices(events: Ref[Vector[String]], alive: Ref[Boolean]): ULayer[ApplicationTools.Environment] = {
    def record(event: String): UIO[Unit] = events.update(_ :+ event)
    val bash = new BashExecutor {
      def isAvailable: UIO[Boolean] = record("bash.available").as(false)
      def execute(command: String, path: Path, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] =
        ZIO.dieMessage(s"Unexpected shell: $command $path $timeout $maxOutputBytes")
    }
    val git = new GitClient {
      def isAvailable: UIO[Boolean] = record("git.available").as(false)
      def isWorkTree(path: Path): UIO[Boolean] = ZIO.dieMessage(s"Unexpected git probe: $path")
      def status(path: Path): IO[GitError, CommandOutput] = ZIO.dieMessage(s"Unexpected git status: $path")
      def unstagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
        ZIO.dieMessage(s"Unexpected git diff: $workspace")
      def stagedDiff(workspace: Path, path: Option[GitDiffPath]): IO[GitError, CommandOutput] =
        ZIO.dieMessage(s"Unexpected git diff: $workspace")
      def commitSigned(path: Path, message: String) = ZIO.dieMessage("Unexpected Git commit")
    }
    val scala = new ScalaExecutor {
      def isAvailable: UIO[Boolean] = record("scala.available").as(false)
      def execute(
          code: String,
          timeout: Duration,
          maxOutputBytes: Int,
          dependencies: Seq[String]
      ): Task[ExternalFunctionResult.ScalaMode] =
        ZIO.dieMessage(s"Unexpected Scala: $code $timeout $maxOutputBytes")
    }
    val bashLayer: ULayer[BashExecutor] = ZLayer.scoped(
      ZIO.acquireRelease(record("acquire") *> alive.set(true).as(bash))(_ => alive.set(false) *> record("release"))
    )
    bashLayer ++ ZLayer.succeed(git) ++ ZLayer.succeed(scala)
  }

  private def toolClient(requests: Ref[Int]): Client =
    Client.fromDriver(new ZClient.Driver[Any, Scope, Throwable] {
      override def request(
          version: Version,
          method: Method,
          url: URL,
          headers: Headers,
          body: Body,
          sslConfig: Option[ClientSSLConfig],
          proxy: Option[Proxy]
      )(using Trace): Task[Response] = {
        val _ = (version, method, url, headers, sslConfig, proxy)
        body.asString.flatMap { text =>
          requests.update(_ + 1) *> ZIO.attempt {
            val request = ujson.read(text)
            assertEquals(
              request("tools").arr.map(_("function")("name").str).toSet,
              Set(
                "readFile",
                "listFiles",
                "sdlc_set",
                "sdlc_read_task",
                "sdlc_set_intents",
                "sdlc_read_intent",
                "sdlc_list"
              )
            )
            val messages = request("messages").arr.filterNot(_("role").str == "system")
            if messages.last("role").str == "tool" then {
              assertEquals(messages.last("content").str, "fake content")
              Response.text(
                """{"choices":[{"message":{"role":"assistant","content":"read successfully"},"finish_reason":"stop"}]}"""
              )
            } else
              Response.text(
                raw"""{"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"read-call-${java.util.UUID
                    .randomUUID()}","type":"function","function":{"name":"readFile","arguments":"{\"path\":\"notes.txt\"}"}}]},"finish_reason":"tool_calls"}]}"""
              )
          }
        }
      }
      override def socket[Env1 <: Any](
          version: Version,
          url: URL,
          headers: Headers,
          app: WebSocketApp[Env1]
      )(using Trace, Scope =:= Scope): ZIO[Env1, Throwable, Response] = {
        val _ = (version, url, headers, app)
        ZIO.dieMessage("Unexpected WebSocket request")
      }
    })

  private def temporaryRoot: ZIO[Scope, Throwable, Path] =
    ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("yallmo-application-runtime-"))) { root =>
      ZIO.attemptBlocking {
        val paths = Files.walk(root)
        try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
        finally paths.close()
      }.orDie
    }

  private def run[E, A](effect: ZIO[Client, E, A]): Future[A] =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe.runToFuture(
        effect.provideLayer(Client.default).mapError(error => FiberFailure(Cause.fail(error)))
      )
    }
}
