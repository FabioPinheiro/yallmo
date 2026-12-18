package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import fmgp.yallmo.orchestration.config.AgentCapabilities
import fmgp.yallmo.skill.*
import fmgp.yallmo.tool.*
import munit.ZSuite
import zio.*
import RunnerTestSupport.*

final class SkillSearchRunnerSuite extends ZSuite {
  private val id = AgentId("search-runner")
  private val skill =
    Skill("guide", "Guide", SkillContent("MAIN"), sections = Map("refs/a.md" -> SkillContent("SECTION")))
  private def call(key: FunctionKey, args: String, id: String) =
    FunctionCall(FunctionCallId.unsafe(id), key, args, workspace = WorkspaceContext.Here)
  private val search = call(SkillsToolDefinition.SearchSkills, """{"query":"find guidance"}""", "search")
  private val main = call(SkillsToolDefinition.ReadSkill, """{"name":"guide"}""", "main")
  private val section = call(SkillsToolDefinition.ReadSkill, """{"name":"guide","section":"refs/a.md"}""", "section")

  testZ(
    "fresh per-action snapshots see SAME BATCH loads; cached function/session/direct invocation contexts do not leak"
  ) {
    for {
      seen <- Ref.make(Vector.empty[Set[SkillRef]])
      tool = SkillSearchTool(Seq(skill), (_, excluded, _) => seen.update(_ :+ excluded).as(SkillSearchResult.empty))
      reader = ReadSkillTool(Seq(skill))
      adapter = new Agent[Any] {
        val id = SkillSearchRunnerSuite.this.id
        def turn(request: AgentTurnRequest) = ZIO.succeed {
          if request.input.exists(_.isInstanceOf[MessagePayload.ToolOutput]) then
            AgentTurnResponse(Chunk(MessagePayload.Assistant("done")), LlmStopReason.Stop)
          else
            AgentTurnResponse(
              Chunk(
                search,
                main,
                search.copy(id = FunctionCallId.unsafe("after-main")),
                section,
                search.copy(id = FunctionCallId.unsafe("after-section"))
              ).map(MessagePayload.ToolCall.apply),
              LlmStopReason.ToolUse
            )
        }
      }
      program = NativeFunctionAgent[Agent[Any]](id, "model").bind[Any](adapter)
      context = StaticContext[Any](
        "system",
        functions = Chunk(reader.definition, tool.definition),
        skills = Chunk(skill),
        tools = Chunk(SkillsToolDefinition)
      )
      resolved = ResolvedAgent(program, context, Chunk(reader, tool), adapter, None, None, None)
      runner = new AgentRunner[Any](resolved.functions.map(f => f.definition.name -> f).toMap)
      a <- runner.runWithContext(program, AgentTask("A"), context, RunContext(executionId = None))
      b <- runner.runWithContext(program, AgentTask("B"), context, RunContext(executionId = None))
      direct <- AgentRunner.invocation(resolved).invoke(MessagePayload.ToolCall(search))
      observed <- seen.get
    } yield {
      val expected =
        Vector(Set.empty[SkillRef], Set(skill.ref), Set(skill.ref, SkillRef(skill.name, Some("refs/a.md"))))
      assertEquals(observed, expected ++ expected :+ Set.empty[SkillRef])
      for result <- List(a, b) do {
        val outputs = result.runContext.messages.collect { case MessagePayload.ToolOutput(output) => output }
        assertEquals(outputs.map(_.callId.value), Seq("search", "main", "after-main", "section", "after-section"))
        assertEquals(outputs.count(_.isInstanceOf[SkillLoaded]), 2)
        assertEquals(outputs.count(_.isInstanceOf[FunctionGenericOutput]), 3)
      }
      assertEquals(
        direct.payload,
        MessagePayload.ToolOutput(
          FunctionGenericOutput(
            search.id,
            search.name,
            """{"results":[],"truncated":false}""",
            workspace = WorkspaceContext.Here
          )
        )
      )
    }
  }

  testZ("pre/post trusted wiring cannot widen either protected function or substitute same-name content") {
    val changed = skill.copy(instructions = SkillContent("UNAUTHORIZED"))
    val reader = ReadSkillTool(Seq(skill))
    val search = SkillSearchTool(Seq(changed), (_, _, _) => ZIO.dieMessage("disjoint catalog must not query"))
    val context = StaticContext[Any](
      "system",
      functions = Chunk(reader.definition),
      skills = Chunk(skill),
      tools = Chunk(SkillsToolDefinition)
    )
    val added = AgentTool(
      ToolDefinition(SkillsToolDefinition.name, Set(reader.definition, search.definition)),
      Chunk(reader, search)
    )
    for {
      denied <- ToolWiringResolver.resolve(
        id,
        context,
        Chunk(reader),
        _ => ZIO.succeed(Seq(added)),
        AgentCapabilities(tools = Some(Set.empty)),
        Chunk.empty
      )
      allowed <- ToolWiringResolver.resolve(
        id,
        context,
        Chunk(reader),
        _ => ZIO.succeed(Seq(added)),
        AgentCapabilities(),
        Chunk.empty
      )
      output <- allowed.functions
        .find(_.definition.name == SkillsToolDefinition.SearchSkills)
        .get
        .execute(ExternalFunctionCall(SkillsToolDefinition.SearchSkills, """{"query":"hello"}"""))
        .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
    } yield {
      assert(denied.functions.isEmpty && denied.context.functions.isEmpty)
      assertEquals(output.text, """{"results":[],"truncated":false}""")
    }
  }

  testZ("reader-only availability accepts paired grants and rejects partial program/adapter policies before wiring") {
    val reader = ReadSkillTool(Seq(skill))
    val context = StaticContext[Any](
      "system",
      functions = Chunk(reader.definition),
      skills = Chunk(skill),
      tools = Chunk(SkillsToolDefinition)
    )
    for {
      ran <- Ref.make(0)
      both = AgentCapabilities(functions = Some(SkillsToolDefinition.ProtectedFunctions))
      valid <- ToolWiringResolver.resolve(
        id,
        context,
        Chunk(reader),
        tools => ran.update(_ + 1).as(tools),
        both,
        Chunk.empty
      )
      invalid <- ZIO.foreach(SkillsToolDefinition.ProtectedFunctions.toVector) { key =>
        ToolWiringResolver
          .resolve(
            id,
            context,
            Chunk(reader),
            tools => ran.update(_ + 1).as(tools),
            AgentCapabilities(functions = Some(Set.empty)),
            Chunk(AgentCapabilities(functions = Some(Set(key))))
          )
          .either
      }
      count <- ran.get
    } yield {
      assertEquals(valid.context.functions, Chunk(reader.definition))
      assert(invalid.forall(_.left.exists(_.getMessage.contains("both readSkill and searchSkills"))))
      assertEquals(count, 1)
    }
  }
  testZ("before trusted wiring search is already intersected with the concrete reader's full contents") {
    val changed = skill.copy(instructions = SkillContent("other content under same name"))
    val reader = ReadSkillTool(Seq(changed))
    val search = SkillSearchTool(Seq(skill), (_, _, _) => ZIO.dieMessage("disjoint reader catalog must not query"))
    val context = StaticContext[Any](
      "system",
      functions = Chunk(reader.definition, search.definition),
      skills = Chunk(skill),
      tools = Chunk(SkillsToolDefinition)
    )
    for {
      wired <- ToolWiringResolver.resolve(
        id,
        context,
        Chunk(reader, search),
        tools =>
          tools
            .flatMap(_.functions)
            .find(_.definition.name == SkillsToolDefinition.SearchSkills)
            .get
            .execute(ExternalFunctionCall(SkillsToolDefinition.SearchSkills, """{"query":"hello"}"""))
            .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
            .map { result =>
              assertEquals(result.text, """{"results":[],"truncated":false}""")
              tools
            },
        AgentCapabilities(),
        Chunk.empty
      )
    } yield assert(wired.context.skills.isEmpty)
  }

  testZ("trusted re-ownership cannot bypass an explicit skills-group denial") {
    val reader = ReadSkillTool(Seq(skill))
    val search = SkillSearchTool(Seq(skill), (_, _, _) => ZIO.dieMessage("denied"))
    val other = ToolKey.unsafe("trusted-other")
    val reowned = AgentTool(ToolDefinition(other, Set(reader.definition, search.definition)), Chunk(reader, search))
    ToolWiringResolver
      .resolve(
        id,
        StaticContext[Any](
          "system",
          functions = Chunk(reader.definition),
          skills = Chunk(skill),
          tools = Chunk(SkillsToolDefinition)
        ),
        Chunk(reader),
        _ => ZIO.succeed(Seq(reowned)),
        AgentCapabilities(tools = Some(Set(other)), functions = Some(SkillsToolDefinition.ProtectedFunctions)),
        Chunk.empty
      )
      .map(result => assert(result.functions.isEmpty && result.context.functions.isEmpty))
  }

}
