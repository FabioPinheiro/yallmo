package fmgp.yallmo.tool

import fmgp.yallmo.model.llm.JsonSchema
import fmgp.yallmo.skill.Skill

/** Skill activation is an in-memory read, not a filesystem capability. */
object SkillsToolDefinition extends ToolDefinition {
  val ReadSkill: FunctionKey = FunctionKey.unsafe("readSkill")
  val ReadSkillDefinition: FunctionToolDefinition = FunctionToolDefinition(
    ReadSkill,
    "Load skill's main instructions, or a specific section.",
    JsonSchema.ObjectSchema(
      Map(
        "name" -> JsonSchema.StringSchema(Some("Exact available skill name; must not be blank")),
        "section" -> JsonSchema.StringSchema(Some("Optional exact skill-relative section key; must not be blank"))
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
    val catalog = if definitions.exists(_ == ReadSkillDefinition) then Skill.renderCatalog(skills) else ""
    if catalog.isEmpty then ""
    else {
      val search = if definitions.exists(_ == SearchSkillsDefinition) then
        " Search with searchSkills when the relevant skill or section is unclear. Search excerpts do not load skills; read the main instructions before following newly discovered procedural guidance."
      else ""
      s"$catalog\n\n$ActivationGuidance$search"
    }
  }

  val ActivationGuidance: String =
    "When a task matches an available skill, call readSkill with its name to load its instructions. Load sections as needed using their exact section keys."
}
