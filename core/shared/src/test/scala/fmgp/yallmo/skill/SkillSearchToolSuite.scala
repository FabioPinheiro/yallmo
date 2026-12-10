package fmgp.yallmo.skill

import fmgp.yallmo.model.{MessagePayload, YallmoError}
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.tool.{FunctionCallId, SkillLoaded, SkillsToolDefinition}
import munit.ZSuite
import zio.*
import zio.json.*

final class SkillSearchToolSuite extends ZSuite {
  private val skill = Skill("guide", "Guide", SkillContent("main"), sections = Map("a.md" -> SkillContent("section")))
  private val call = ExternalFunctionCall(SkillsToolDefinition.SearchSkills, """{"query":"hello"}""")
  private val main = SkillSearchHit("guide", chunkId = "1", score = 0.8, excerpt = "main")
  private def loaded(ref: SkillRef) = RunContext(
    Chunk(MessagePayload.ToolOutput(SkillLoaded(FunctionCallId.unsafe("load"), Map(ref -> SkillContent("loaded"))))),
    executionId = None
  )

  testZ("invalid calls do zero backend work; empty/disabled/non-Markdown corpus does no inference") {
    for {
      calls <- Ref.make(0)
      query: SkillSearchTool.Query = (_, _, _) => calls.update(_ + 1).as(SkillSearchResult.empty)
      tool = SkillSearchTool(Seq(skill), query)
      invalid <- ZIO.foreach(List("{}", " " * 8193, """{"query":"x","limit":null}""", """{"query":"x","extra":4}"""))(
        raw =>
          tool
            .execute(call.copy(argumentsJson = raw))
            .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
            .either
      )
      empty <- ZIO.foreach(
        List(
          Seq.empty[Skill],
          Seq(skill.copy(disableModelInvocation = true)),
          Seq(skill.copy(instructions = SkillContent(""), sections = Map("asset.txt" -> SkillContent("not Markdown"))))
        )
      )(catalog =>
        SkillSearchTool(catalog, query).execute(call).provideEnvironment(ZEnvironment(RunContext(executionId = None)))
      )
      count <- calls.get
    } yield {
      assert(invalid.forall(_.left.exists(_.isInstanceOf[YallmoError.InvalidToolArguments])))
      assert(empty.forall(_.text == SkillSearchResult.empty.toJson))
      assertEquals(count, 0)
    }
  }

  testZ("same cached tool reads exact loaded references per call and retains immutable content identity") {
    for {
      seen <- Ref.make(Vector.empty[(Seq[Skill], Set[SkillRef], SkillSearchArguments)])
      query: SkillSearchTool.Query = (catalog, excluded, args) =>
        seen.update(_ :+ (catalog, excluded, args)).as(SkillSearchResult.empty)
      tool = SkillSearchTool(Seq(skill), query)
      _ <- tool.execute(call).provideEnvironment(ZEnvironment(loaded(skill.ref)))
      _ <- tool.execute(call).provideEnvironment(ZEnvironment(loaded(SkillRef(skill.name, Some("a.md")))))
      _ <- tool
        .execute(call.copy(argumentsJson = """{"query":" trimmed ","limit":10}"""))
        .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
      changed <- tool
        .narrow(Seq(skill.copy(instructions = SkillContent("other"))))
        .execute(call)
        .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
      calls <- seen.get
    } yield {
      assertEquals(calls.map(_._2), Vector(Set(skill.ref), Set(SkillRef("guide", Some("a.md"))), Set.empty))
      assertEquals(calls.last._3, SkillSearchArguments("trimmed", 10))
      assertEquals(calls.map(_._1), Vector.fill(3)(Seq(skill)))
      assertEquals(changed.text, SkillSearchResult.empty.toJson)
    }
  }

  testZ("unknown attribution, invalid scores and backend failures fail closed with sanitized typed errors") {
    val bad = List(
      main.copy(name = "other"),
      main.copy(section = Some("missing.md")),
      main.copy(score = Double.NaN),
      main.copy(score = Double.PositiveInfinity)
    )
    for {
      results <- ZIO.foreach(bad)(hit =>
        SkillSearchTool(Seq(skill), (_, _, _) => ZIO.succeed(SkillSearchResult(Chunk(hit))))
          .execute(call)
          .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
          .either
      )
      failed <- SkillSearchTool(
        Seq(skill),
        (_, _, _) => ZIO.fail(YallmoError.InvalidConfig("/private/model query secret"))
      )
        .execute(call)
        .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
        .either
      interrupted <- SkillSearchTool(Seq(skill), (_, _, _) => ZIO.interrupt)
        .execute(call)
        .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
        .exit
    } yield {
      assert(results.forall(_.isLeft))
      assertEquals(failed.left.toOption.get.getMessage, "Tool 'searchSkills' failed: Skill search failed")
      assert(interrupted.isInterrupted)
    }
  }
}
