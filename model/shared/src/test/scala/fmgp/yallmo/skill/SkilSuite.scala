package fmgp.yallmo.skill

import fmgp.yallmo.orchestration.StaticContext
import munit.FunSuite
import zio.Chunk
import zio.json.ast.Json

final class SkilSuite extends FunSuite {
  test("renderCatalogEntry escapes XML metadata once and never serializes skill contents") {
    val skill = Skill(
      "grill&<>\"'",
      "Use <heat> & \"care\"; it's &amp; safe",
      SkillContent("PRIVATE BODY"),
      sections = Map("private/path.md" -> SkillContent("PRIVATE SECTION")),
      metadata = SkillMetadata(Json.Obj("author" -> Json.Str("PRIVATE AUTHOR")))
    )
    assertEquals(
      skill.renderCatalogEntry,
      """<skill>
        |  <name>grill&amp;&lt;&gt;&quot;&apos;</name>
        |  <description>Use &lt;heat&gt; &amp; &quot;care&quot;; it&apos;s &amp;amp; safe</description>
        |</skill>""".stripMargin
    )
  }

  test("renderCatalog preserves order and omits search-only and disabled skills") {
    val last = Skill("z", "Last alphabetically", SkillContent("PRIVATE BODY"))
    val first = Skill("a", "First alphabetically", SkillContent("PRIVATE BODY"))
    val disabled = Skill("hidden", "PRIVATE METADATA", SkillContent("PRIVATE BODY"), disableModelInvocation = true)
    val searchOnly = Skill("search-only", "NOT ADVERTISED", SkillContent("BODY"), hideFromCatalog = true)
    assertEquals(
      Skill.renderCatalog(Seq(last, disabled, searchOnly, first)),
      """<available_skills>
        |  <skill>
        |    <name>z</name>
        |    <description>Last alphabetically</description>
        |  </skill>
        |  <skill>
        |    <name>a</name>
        |    <description>First alphabetically</description>
        |  </skill>
        |</available_skills>""".stripMargin
    )
    assertEquals(Skill.renderCatalog(Seq.empty), "")
    assertEquals(Skill.renderCatalog(Seq(disabled, searchOnly)), "")
  }

  test("canonical references identify exactly one main body or supporting section") {
    val main = SkillContent("MAIN")
    val section = SkillContent("SECTION")
    val skill = Skill("guide", "Guidance", main, sections = Map("a/b.md" -> section))
    assertEquals(skill.ref, SkillRef("guide"))
    assertEquals(skill.contents, Map(SkillRef("guide") -> main, SkillRef("guide", Some("a/b.md")) -> section))
    assertEquals(skill.content(skill.ref), Some(main))
    assertEquals(skill.content(SkillRef("guide", Some("a/b.md"))), Some(section))
    assertEquals(skill.content(SkillRef("other", Some("a/b.md"))), None)
    assertEquals(skill.content(SkillRef("guide", Some("missing"))), None)
  }

  test("one skill model retains instructions, invocation policy and relative sections") {
    val skill = Skill(
      name = "grilling",
      description = "Grill safely",
      instructions = SkillContent("# Grill\nUse heat.\n"),
      disableModelInvocation = true,
      sections = Map("references/temperature.md" -> SkillContent("Use a thermometer."))
    )
    val context = StaticContext[Any]("system", skills = Chunk(skill))

    assertEquals(skill.copy(name = "renamed").name, "renamed")
    assertEquals(context.skills.head, skill)
    assertEquals(
      skill.productElementNames.toVector,
      Vector("name", "description", "instructions", "disableModelInvocation", "sections", "metadata", "hideFromCatalog")
    )
    assertEquals(Skill("brief", "Be brief", SkillContent("Use few words")).sections, Map.empty[String, SkillContent])
    assert(!Skill("brief", "Be brief", SkillContent("Use few words")).disableModelInvocation)
  }
}
