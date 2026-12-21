package fmgp.yallmo.skill

import fmgp.yallmo.tool.SkillsToolDefinition
import munit.FunSuite
import zio.Chunk
import zio.json.*

final class SkillSearchSuite extends FunSuite {
  test("SkillSearchArguments rejects invalid calls and normalizes valid bounded input") {
    for raw <- List(
        "{}",
        "null",
        "[]",
        "{",
        " " * 8193,
        """{"query":null}""",
        """{"query":4}""",
        """{"query":" "}""",
        """{"query":"x","limit":null}""",
        """{"query":"x","limit":1.2}""",
        """{"query":"x","limit":0}""",
        """{"query":"x","limit":11}""",
        """{"query":"x","extra":true}""",
        """{"query":"x","query":"y"}""",
        s"""{"query":"${"x" * 1025}"}"""
      )
    do assert(SkillSearchArguments.decode(raw).isLeft, raw.take(100))
    assertEquals(SkillSearchArguments.decode("""{"query":"  hello  "}"""), Right(SkillSearchArguments("hello")))
    for limit <- List(1, 10) do
      assertEquals(
        SkillSearchArguments.decode(s"""{"query":"x","limit":$limit}"""),
        Right(SkillSearchArguments("x", limit))
      )
    assert(SkillSearchArguments.decode(s"""{"query":"${"x" * 1024}"}""").isRight)
  }

  test("SkillSearchResult omits absent section and round trips complete escaped excerpts without output caps") {
    val main = SkillSearchHit("guide", chunkId = "1", score = 0.7, excerpt = "hello")
    val section = main.copy(section = Some("references/nested/a.md"))
    assert(!main.toJson.contains("section"))
    assertEquals(section.toJson.fromJson[SkillSearchHit], Right(section))
    assertEquals(SkillSearchResult.empty.toJson, """{"results":[],"truncated":false}""")
    val result = SkillSearchResult(Chunk.fill(10)(main.copy(excerpt = "\"\\\n\u0001" * 2000)))
    val encoded = result.toJson
    assert(encoded.length > 16384)
    assert(result.results.map(_.excerpt.length).sum > 5000)
    assertEquals(encoded.fromJson[SkillSearchResult], Right(result))
    assert(!result.truncated && result.results.forall(!_.truncated))
  }

  test("search membership never implies executable search guidance") {
    val skills = Seq(Skill("guide", "Guide", SkillContent("body")))
    assertEquals(SkillsToolDefinition.functions.map(_.name), SkillsToolDefinition.ProtectedFunctions)
    val reader = SkillsToolDefinition.renderCatalog(skills, Seq(SkillsToolDefinition.ReadSkillDefinition))
    assert(!reader.contains("searchSkills"))
    val both = SkillsToolDefinition.renderCatalog(skills, SkillsToolDefinition.functions)
    assert(both.contains("searchSkills") && both.contains("readSkill"))
  }

  test("search-only skills get guidance without a catalog only when the reader and search are executable") {
    val skill = Skill("guide", "Guide", SkillContent("body"), hideFromCatalog = true)
    val both = SkillsToolDefinition.functions
    val guidance = SkillsToolDefinition.renderCatalog(Seq(skill), both)
    assert(guidance.contains("searchSkills") && guidance.contains("readSkill"))
    assert(!guidance.contains("<available_skills>"))
    for unavailable <- both do assertEquals(SkillsToolDefinition.renderCatalog(Seq(skill), both - unavailable), "")
    assertEquals(SkillsToolDefinition.renderCatalog(Seq(skill.copy(disableModelInvocation = true)), both), "")
  }
}
