package fmgp.yallmo.skill

/** A complete in-memory skill. Keeping it in the catalog does not load it into an LLM's context.
  *
  * @param instructions
  *   The body of SKILL.md, without YAML frontmatter.
  * @param disableModelInvocation
  *   Whether automatic model invocation should be disabled; explicit invocation can still use the skill.
  * @param sections
  *   Supporting Markdown contents keyed by file path relative to SKILL.md, for section-by-section context loading.
  * @param metadata
  *   Application-only structured data from SKILL.metadata.yaml, empty when absent. Never included in model-facing
  *   catalogs or readSkill results; it does not affect instructions, invocation policy or permissions.
  * @param hideFromCatalog
  *   Whether to omit the skill from the model's available-skills list without affecting search or reads.
  */
final case class Skill(
    name: String,
    description: String,
    instructions: SkillContent,
    disableModelInvocation: Boolean = false,
    sections: Map[String, SkillContent] = Map.empty,
    metadata: SkillMetadata = SkillMetadata.empty,
    hideFromCatalog: Boolean = false
) {

  /** Canonical reference for the main instructions. */
  def ref: SkillRef = SkillRef(name)

  /** Complete contents keyed by canonical read references. Constructing this view does not load them into context. */
  def contents: Map[SkillRef, SkillContent] =
    sections.map { case (section, content) => SkillRef(name, Some(section)) -> content } + (ref -> instructions)

  /** Reads only an exact reference belonging to this skill. */
  def content(ref: SkillRef): Option[SkillContent] =
    if ref.name != name then None
    else ref.section.fold(Option(instructions))(sections.get)

  /** Name/description-only XML advertisement; instructions, sections and application metadata are excluded. */
  def renderCatalogEntry: String =
    s"<skill>\n  <name>${Skill.escapeXml(name)}</name>\n  <description>${Skill.escapeXml(description)}</description>\n</skill>"
}

object Skill {

  /** Advertise visible skills in supplied order, without an empty wrapper when none can be advertised. */
  def renderCatalog(skills: Iterable[Skill]): String = {
    val entries =
      skills.iterator.filterNot(s => s.disableModelInvocation || s.hideFromCatalog).map(_.renderCatalogEntry).toVector
    if entries.isEmpty then ""
    else
      entries
        .map(_.linesIterator.map("  " + _).mkString("\n"))
        .mkString("<available_skills>\n", "\n", "\n</available_skills>")
  }

  private def escapeXml(value: String): String = value.flatMap {
    case '&'  => "&amp;"
    case '<'  => "&lt;"
    case '>'  => "&gt;"
    case '"'  => "&quot;"
    case '\'' => "&apos;"
    case char => char.toString
  }
}
