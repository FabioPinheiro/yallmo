package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema
import fmgp.yallmo.skill.Skill

/** Skill activation is an in-memory read, not a filesystem capability.
  *
  * The description discourage repeated loads of the same skill!
  */
object SkillsToolDefinition extends ToolDefinition {
  val ReadSkill: FunctionKey = FunctionKey.unsafe("readSkill")
  val ReadSkillDefinition: FunctionToolDefinition = FunctionToolDefinition(
    ReadSkill,
    "Load an available skill's main instructions or one supporting Markdown file. " +
      "Omit section to load the main instructions. To load a supporting file, set section to its exact path relative to SKILL.md, " +
      "as referenced in the instructions or returned by searchSkills—for example, references/testing.md. " +
      "Reuse instructions already present in the current context; do not reload the same skill or section unless its contents are no longer available.",
    JsonSchema.ObjectSchema(
      Map(
        "name" -> JsonSchema.StringSchema(Some("Exact available skill name; must not be blank")),
        "section" -> JsonSchema.StringSchema(
          Some(
            "Optional supporting Markdown file path relative to SKILL.md, e.g. references/testing.md; not a heading name. " +
              "Use an exact key referenced by the skill or returned by searchSkills; must not be blank. Omit to load main instructions."
          )
        )
      ),
      required = Set("name"),
      additionalProperties = false
    )
  )
  val SearchSkills: FunctionKey = FunctionKey.unsafe("searchSkills")
  val SearchSkillsDefinition: FunctionToolDefinition = FunctionToolDefinition(
    SearchSkills,
    "Search permitted skill instructions and sections by meaning. Use readSkill to load complete guidance. Query must be nonblank; limit defaults to 5 (1–10).",
    JsonSchema.ObjectSchema(
      Map(
        "query" -> JsonSchema.StringSchema(Some("Natural-language query")),
        "limit" -> JsonSchema.IntegerSchema(Some("Maximum hits, 1–10; default 5"))
      ),
      required = Set("query"),
      additionalProperties = false
    )
  )
  val ProtectedFunctions: Set[FunctionKey] = Set(ReadSkill, SearchSkills)
  def isProtected(key: FunctionKey): Boolean = ProtectedFunctions.contains(key)

  override val name: ToolKey = ToolKey.Skills
  override val functions: Set[FunctionToolDefinition] = Set(ReadSkillDefinition, SearchSkillsDefinition)

  /** Only call after execution availability has been established by the runner/resolver. */
  def renderCatalog(skills: Iterable[Skill], definitions: Iterable[FunctionToolDefinition]): String = {
    val hasReader = definitions.exists(_ == ReadSkillDefinition)
    val hasSearch = hasReader && definitions.exists(_ == SearchSkillsDefinition)
    val catalog = if hasReader then Skill.renderCatalog(skills) else ""
    if catalog.nonEmpty then {
      val search = if hasSearch then s" $SearchGuidance" else ""
      s"$catalog\n\n$ActivationGuidance$search"
    } else if hasSearch && skills.exists(!_.disableModelInvocation) then SearchGuidance
    else ""
  }

  val ActivationGuidance: String =
    "When a task matches an available skill, follow its instructions. " +
      "If its main instructions are not already present in the current context, call readSkill with its name to load them. " +
      "Load additional supporting Markdown files only as needed, using their exact paths relative to SKILL.md " +
      "as referenced in the instructions. Main instructions and each supporting file are independent loads. " +
      "Reuse previously loaded instructions across turns; a new user message alone does not require reloading."

  private val SearchGuidance: String =
    "Search with searchSkills when the relevant skill or section is unclear. Search excerpts do not load skills; " +
      "use readSkill to load the main instructions before following newly discovered procedural guidance."
}
