package fmgp.yallmo.skill

import munit.FunSuite
import zio.json.*

final class SkillRefSuite extends FunSuite {
  test("main references and nested section keys round-trip without normalization") {
    val examples = Seq(
      "guide" -> SkillRef("guide"),
      "guide/section/1/a/x" -> SkillRef("guide", Some("section/1/a/x")),
      "guide/references/heat.md" -> SkillRef("guide", Some("references/heat.md"))
    )
    examples.foreach { case (text, ref) =>
      assertEquals(SkillRef.from(text), Right(ref))
      assertEquals(ref.value, text)
      assertEquals(ref.toJson, text.toJson)
      assertEquals(ref.toJson.fromJson[SkillRef], Right(ref))
    }
  }

  test("malformed references are rejected rather than silently normalized") {
    Seq("", " ", "/section", "guide/", "guide//a", "guide/a/", "guide/./a", "guide/a/../b", "guide/\n")
      .foreach { text =>
        assert(SkillRef.from(text).isLeft, clues(text))
        assert(text.toJson.fromJson[SkillRef].isLeft, clues(text))
      }
  }

  test("reference-keyed contents encode as a JSON object with string values") {
    val contents = Map(SkillRef("guide", Some("a/b.md")) -> SkillContent("Text \"quoted\"\n🌍"))
    val json = contents.toJson
    assertEquals(json, """{"guide/a/b.md":"Text \"quoted\"\n🌍"}""")
    assertEquals(json.fromJson[Map[SkillRef, SkillContent]], Right(contents))
    assert("""{"guide/":"invalid reference"}""".fromJson[Map[SkillRef, SkillContent]].isLeft)
    assert("""{"guide":null}""".fromJson[Map[SkillRef, SkillContent]].isLeft)
  }

  test("SkillContent remains distinct from an arbitrary String") {
    assertEquals(SkillContent("").value, "")
    assert(!scala.compiletime.testing.typeChecks("""val content: fmgp.yallmo.skill.SkillContent = "raw""""))
  }
}
