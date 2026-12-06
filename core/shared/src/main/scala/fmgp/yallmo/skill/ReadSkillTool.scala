package fmgp.yallmo.skill

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.{
  AgentFunction,
  ExternalFunctionCall,
  ExternalFunctionResult,
  RunContext,
  StaticContext
}
import fmgp.yallmo.tool.{FunctionToolDefinition, SkillsToolDefinition, ToolDefinition}
import zio.*
import zio.json.*

/** Captures only the selected agent's authorized immutable catalog. Narrowing never grants new names or contents. */
final class ReadSkillTool private (catalog: Seq[Skill]) extends AgentFunction[Any] {
  val definition: FunctionToolDefinition = SkillsToolDefinition.ReadSkillDefinition

  private[yallmo] def readableSkills(skills: Seq[Skill]): Seq[Skill] = skills.filter(catalog.contains)

  def narrow(skills: Seq[Skill]): ReadSkillTool =
    new ReadSkillTool(readableSkills(skills))

  def execute(call: ExternalFunctionCall): IO[YallmoError, ExternalFunctionResult] =
    for {
      _ <- ZIO
        .fromEither(FunctionToolDefinition.validateArgument(call.argumentsJson, definition.inputSchema))
        .mapError(YallmoError.InvalidToolArguments(definition.name, _))
      args <- ZIO
        .fromEither(call.argumentsJson.fromJson[ReadSkillTool.Arguments])
        .mapError(YallmoError.InvalidToolArguments(definition.name, _))
      _ <- ZIO
        .fail(YallmoError.InvalidToolArguments(definition.name, "name and section must not be blank"))
        .when(args.name.trim.isEmpty || args.section.exists(_.trim.isEmpty))
      skill <- ZIO.fromOption(catalog.find(_.name == args.name)).orElseFail(YallmoError.UnknownSkill(args.name))
      ref = SkillRef(args.name, args.section)
      content <- ZIO
        .fromOption(skill.content(ref))
        .orElseFail(
          args.section
            .fold[YallmoError](YallmoError.UnknownSkill(args.name))(YallmoError.UnknownSkillSection(args.name, _))
        )
    } yield ExternalFunctionResult.SkillsLoaded(Map(ref -> content))
}

object ReadSkillTool {
  @jsonNoExtraFields
  private final case class Arguments(name: String, section: Option[String] = None) derives JsonCodec

  def apply(authorizedSkills: Seq[Skill]): ReadSkillTool = new ReadSkillTool(authorizedSkills)

  /** A definition alone is insufficient to advertise activation. Preserve skill IDs for separate policy validation. */
  private[yallmo] def executableContext[R](
      context: StaticContext[R],
      functions: Iterable[AgentFunction[R & RunContext]]
  ): StaticContext[R] = {
    val reader = functions.collectFirst { case reader: ReadSkillTool => reader }
    reader match {
      case Some(value) =>
        val skills = value.readableSkills(context.skills)
        val permitted = context.functions.filter(f =>
          f.name != SkillsToolDefinition.SearchSkills || functions.exists(_.isInstanceOf[SkillSearchTool])
        )
        context.copy(
          skills = Chunk.fromIterable(skills),
          functions = permitted,
          tools = ToolDefinition.available(context.tools, permitted)
        )
      case None =>
        val permitted = context.functions.filterNot(f => SkillsToolDefinition.isProtected(f.name))
        context.copy(functions = permitted, tools = ToolDefinition.available(context.tools, permitted))
    }
  }
}
