package fmgp.yallmo.skill

import fmgp.yallmo.model.{ResourceDiagnostic, YallmoError}
import zio.{IO, ZIO}

/** Server-owned, read-only snapshot of complete skills, immutable until restart. Loading a skill into this catalog does
  * not advertise or inject its instructions or sections into any agent context.
  */
trait SkillService {
  def catalog: Seq[Skill]
  def diagnostics: Seq[ResourceDiagnostic]

  /** Reads exactly the referenced main instructions or section from the snapshot, without filesystem I/O or injection.
    * The complete skill objects and section keys remain available through catalog.
    */
  def readSkill(ref: SkillRef): IO[YallmoError, SkillContent] =
    ZIO.fromOption(catalog.find(_.name == ref.name)).orElseFail(YallmoError.UnknownSkill(ref.name)).flatMap { skill =>
      ref.section match {
        case None          => ZIO.succeed(skill.instructions)
        case Some(section) =>
          ZIO
            .fromOption(skill.sections.get(section))
            .orElseFail(YallmoError.UnknownSkillSection(ref.name, section))
      }
    }
}

object SkillService {
  val empty: SkillService = new SkillService {
    override val catalog: Seq[Skill] = Seq.empty
    override val diagnostics: Seq[ResourceDiagnostic] = Seq.empty
  }
}
