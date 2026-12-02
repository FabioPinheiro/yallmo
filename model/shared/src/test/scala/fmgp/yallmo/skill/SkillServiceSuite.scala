package fmgp.yallmo.skill

import fmgp.yallmo.model.YallmoError
import munit.ZSuite
import zio.ZIO

final class SkillServiceSuite extends ZSuite {
  private val guide = Skill(
    "guide",
    "Guidance",
    SkillContent("MAIN"),
    sections = Map("references/nested/a.md" -> SkillContent("SECTION"), "empty.md" -> SkillContent(""))
  )
  private val service = new SkillService {
    val catalog = Seq(guide)
    val diagnostics = Seq.empty
  }

  testZ("references select exactly the requested main instructions or section") {
    for {
      main <- service.readSkill(guide.ref)
      section <- service.readSkill(SkillRef.from("guide/references/nested/a.md").toOption.get)
      empty <- service.readSkill(SkillRef("guide", Some("empty.md")))
      missing <- service.readSkill(SkillRef("guide", Some("missing.md"))).either
      unknown <- service.readSkill(SkillRef("unknown", Some("empty.md"))).either
    } yield {
      assertEquals(main, SkillContent("MAIN"))
      assertEquals(section, SkillContent("SECTION"))
      assertEquals(empty, SkillContent(""))
      assertEquals(missing, Left(YallmoError.UnknownSkillSection("guide", "missing.md")))
      assertEquals(unknown, Left(YallmoError.UnknownSkill("unknown")))
    }
  }

  testZ("empty service has no catalog or diagnostics and fails every read with UnknownSkill") {
    val service = SkillService.empty
    for {
      results <- ZIO.foreach(Vector("grilling", "", "../grilling"))(name => service.readSkill(SkillRef(name)).either)
    } yield {
      assertEquals(service.catalog, Vector.empty)
      assertEquals(service.diagnostics, Vector.empty)
      assertEquals(
        results,
        Vector("grilling", "", "../grilling").map(name => Left(YallmoError.UnknownSkill(name)))
      )
    }
  }
}
