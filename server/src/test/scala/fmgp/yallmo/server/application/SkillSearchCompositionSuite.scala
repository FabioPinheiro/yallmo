package fmgp.yallmo.server.application

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.AgentTurnRequest
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.{
  AgentCapabilities,
  AgentConfig,
  Config,
  ConfigService,
  ProviderConfig,
  ProviderId
}
import fmgp.yallmo.rag.*
import fmgp.yallmo.skill.*
import fmgp.yallmo.tool.*
import munit.ZSuite
import zio.{Config as _, *}
import zio.http.Client
import zio.json.*
import zio.json.ast.Json

final class SkillSearchCompositionSuite extends ZSuite {
  private val id = AgentId("search-composition")
  private val provider = ProviderId.unsafe("local")
  private val skill = Skill(
    "guide",
    "Guide",
    SkillContent("MAIN GUIDANCE"),
    sections = Map("a.md" -> SkillContent("SECTION")),
    hideFromCatalog = true
  )
  private val skills = new SkillService {
    val catalog = Seq(skill)
    val diagnostics = Seq.empty
  }
  private val config = Config(
    agents = Map(
      id -> AgentConfig(
        "OAIAgent",
        Seq(provider),
        capabilities = AgentCapabilities(functions = Some(SkillsToolDefinition.ProtectedFunctions)),
        config = Json.Obj("model" -> Json.Str("offline"))
      )
    ),
    providers = Map(provider -> ProviderConfig.OAI("http://127.0.0.1:1/v1"))
  )
  private val embedding = new EmbeddingService {
    def embed(texts: Chunk[String]) = ZIO.foreach(texts)(_ => ZIO.fromEither(Embedding.normalized(Chunk(1f, 0f))))
  }
  private def message(key: FunctionKey, args: String, callId: String): Message = Message(
    MessageData(
      id,
      None,
      java.time.Instant.EPOCH,
      MessagePayload.ToolCall(FunctionCall(FunctionCallId.unsafe(callId), key, args, workspace = WorkspaceContext.Here))
    )
  )

  testZ("disabled embedded startup keeps read executable and accepts paired selection without model files") {
    (for {
      application <- ServerApplication.make(ConfigService.fixed(config), Chunk.empty, skillService = Some(skills))
      resolved <- application.resolve(id)
      output <- application.invoke(message(SkillsToolDefinition.ReadSkill, """{"name":"guide"}""", "read"), resolved)
    } yield {
      assertEquals(resolved.functions.map(_.definition.name), Chunk(SkillsToolDefinition.ReadSkill))
      assert(output.payload.contentStr.contains("MAIN GUIDANCE"))
      assert(!application.availability.availableFunctions.contains(SkillsToolDefinition.SearchSkills))
      assert(application.availability.unavailableFunctions.exists(_._1 == SkillsToolDefinition.SearchSkills))
    }).provideLayer(Client.default)
  }

  testZ(
    "prepared search finds a skill omitted from the prompt catalog and readSkill loads it"
  ) {
    (for {
      imp <- SkillSearchImp.make(embedding, Config.SkillSearchSettings())
      file = new AgentFunction[Any] {
        val definition = FilesystemToolDefinition.ReadFileDefinition
        def execute(call: ExternalFunctionCall) = ZIO.dieMessage("no filesystem access needed")
      }
      application <- ServerApplication.make(
        ConfigService.fixed(config),
        Chunk.empty,
        availableFunctions = Chunk(file),
        selectedFunctions = _ => Chunk(file),
        skillService = Some(skills),
        skillSearch = Some(imp)
      )
      resolved <- application.resolve(id)
      cached <- application.resolve(id)
      found <- application.invoke(
        message(SkillsToolDefinition.SearchSkills, """{"query":"guidance","limit":1}""", "find"),
        resolved
      )
      result <- ZIO.fromEither(found.payload.contentStr.fromJson[SkillSearchResult])
      hit = result.results.head
      args = Json.Obj("name" -> Json.Str(hit.name))
      read <- application.invoke(message(SkillsToolDefinition.ReadSkill, args.toJson, "load"), resolved)
    } yield {
      assert(resolved eq cached)
      assertEquals(resolved.functions.map(_.definition.name).toSet, SkillsToolDefinition.ProtectedFunctions)
      assertEquals(application.availability.availableFunctions.count(_ == SkillsToolDefinition.SearchSkills), 1)
      val request = AgentTurnRequest(
        "offline",
        Seq(MessagePayload.Instructions("System")),
        tools = resolved.context.functions,
        skills = resolved.context.skills
      )
      val instructions = request.modelInput.last.contentStr
      assert(instructions.contains("searchSkills"))
      assert(!instructions.contains("<available_skills>"))
      assert(!instructions.contains(skill.description))
      assertEquals(hit.name, skill.name)
      assert(found.payload match {
        case MessagePayload.ToolOutput(output: FunctionGenericOutput) => output.callId.value == "find"
        case _                                                        => false
      })
      assert(read.payload match {
        case MessagePayload.ToolOutput(output: SkillLoaded) =>
          output.callId.value == "load" && output.skills(skill.ref) == skill.instructions
        case _ => false
      })
    }).provideLayer(Client.default)
  }

  testZ("partial grants, duplicate IDs and enabled embedded startup without scoped runtime fail eagerly") {
    (for {
      partial <- ServerApplication
        .make(
          ConfigService.fixed(
            config.copy(agents =
              config.agents.view
                .mapValues(
                  _.copy(capabilities = AgentCapabilities(functions = Some(Set(SkillsToolDefinition.ReadSkill))))
                )
                .toMap
            )
          ),
          Chunk.empty,
          skillService = Some(skills)
        )
        .either
      reader = ReadSkillTool(Seq(skill))
      duplicate <- ServerApplication
        .make(
          ConfigService.fixed(config),
          Chunk.empty,
          availableFunctions = Chunk(reader, reader),
          skillService = Some(skills)
        )
        .either
      enabled <- ServerApplication
        .make(
          ConfigService.fixed(
            config.copy(skillSearch =
              Config.SkillSearchSettings(
                enabled = true,
                modelPath = Some("provisioned"),
                vocabularyPath = Some("provisioned")
              )
            )
          ),
          Chunk.empty,
          skillService = Some(skills)
        )
        .either
    } yield {
      assert(partial.left.exists(_.getMessage.contains("both readSkill and searchSkills")))
      assert(duplicate.left.exists(_.getMessage.contains("Duplicate function")))
      assert(enabled.left.exists(_.getMessage.contains("prepared scoped runtime")))
    }).provideLayer(Client.default)
  }
  testZ("declared paired permission remains valid with an empty skill execution catalog") {
    (for {
      application <- ServerApplication.make(
        ConfigService.fixed(config),
        Chunk.empty,
        skillService = Some(SkillService.empty)
      )
      resolved <- application.resolve(id)
    } yield {
      assert(resolved.context.functions.isEmpty && resolved.functions.isEmpty)
      assert(!application.availability.availableFunctions.contains(SkillsToolDefinition.SearchSkills))
    }).provideLayer(Client.default)
  }

  testZ("a prepared backend without an executable reader never advertises search") {
    (for {
      imp <- SkillSearchImp.make(embedding, Config.SkillSearchSettings())
      application <- ServerApplication.make(
        ConfigService.fixed(config),
        Chunk.empty,
        skillService = Some(SkillService.empty),
        skillSearch = Some(imp)
      )
      resolved <- application.resolve(id)
    } yield {
      assert(resolved.functions.isEmpty && application.context(None).functions.isEmpty)
      assert(!application.availability.availableFunctions.contains(SkillsToolDefinition.SearchSkills))
    }).provideLayer(Client.default)
  }

  testZ("prepared settings take precedence without fake paths, but tool/content denials still win") {
    (for {
      calls <- Ref.make(0)
      backend = new EmbeddingService {
        def embed(texts: Chunk[String]) = calls.update(_ + 1) *> embedding.embed(texts)
      }
      imp <- SkillSearchImp.make(backend, Config.SkillSearchSettings())
      policies = List(
        AgentCapabilities(tools = Some(Set.empty), functions = Some(SkillsToolDefinition.ProtectedFunctions)),
        AgentCapabilities(skills = Some(Set.empty), functions = Some(SkillsToolDefinition.ProtectedFunctions))
      )
      results <- ZIO.foreach(policies) { policy =>
        val definition = config.copy(
          skillSearch = Config.SkillSearchSettings(enabled = true),
          agents = config.agents.view.mapValues(_.copy(capabilities = policy)).toMap
        )
        for {
          application <- ServerApplication.make(
            ConfigService.fixed(definition),
            Chunk.empty,
            skillService = Some(skills),
            skillSearch = Some(imp)
          )
          resolved <- application.resolve(id)
          result <- application.invoke(
            message(SkillsToolDefinition.SearchSkills, """{"query":"guidance"}""", "denied"),
            resolved
          )
        } yield result.payload.contentStr
      }
      count <- calls.get
    } yield {
      assert(results.head.contains("ToolUnavailableToAgent"))
      assertEquals(results(1), """{"results":[],"truncated":false}""")
      assertEquals(count, 0)
    }).provideLayer(Client.default)
  }

}
