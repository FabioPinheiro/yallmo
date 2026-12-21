package fmgp.yallmo.orchestration

import fmgp.yallmo.skill.{ReadSkillTool, SkillSearchTool}
import fmgp.yallmo.model.{AgentId, YallmoError}
import fmgp.yallmo.orchestration.config.AgentCapabilities
import fmgp.yallmo.tool.{
  FunctionToolDefinition,
  SkillsToolDefinition,
  RemoteToolDefinition,
  WorkspaceToolDefinition,
  ToolDefinition
}
import zio.*

/** The resolution boundary, shared by the catalog and focused offline composition tests. */
private[orchestration] object ToolWiringResolver {
  final case class Result(context: StaticContext[Any], functions: Chunk[AgentFunction[RunContext]])

  def resolve(
      id: AgentId,
      context: StaticContext[Any],
      functions: Chunk[AgentFunction[RunContext]],
      wiring: ToolWiring,
      policy: AgentCapabilities,
      declaredPolicies: Chunk[AgentCapabilities]
  ): IO[YallmoError, Result] = {
    val protectedPolicy = declaredPolicies.foldLeft(policy)((effective, declared) => effective.intersect(declared))

    // Trusted wiring additions remain unrestricted except for protected skill and workspace control permissions.
    def restrictProtected(current: StaticContext[Any]): StaticContext[Any] = {
      val permitted = current.functions.filter(function =>
        (!SkillsToolDefinition.isProtected(function.name) &&
          function.name != WorkspaceToolDefinition.Cwd &&
          !RemoteToolDefinition.functions.exists(_.name == function.name)) ||
          protectedPolicy.allowsFunction(function.name, current.tools)
      )
      current.copy(functions = permitted, tools = ToolDefinition.available(current.tools, permitted))
    }

    def asContext(tools: Seq[AgentTool[RunContext]]): StaticContext[Any] =
      context.copy(
        tools = Chunk.fromIterable(tools.map(_.definition)),
        functions = Chunk.fromIterable(tools.flatMap(_.functions.map(_.definition)))
      )

    for {
      _ <- ZIO.foreachDiscard(declaredPolicies :+ policy)(p => ZIO.fromEither(p.validateSkillSelection(id)))
      _ <- ZIO.fromEither(protectedPolicy.validateSkillSelection(id))
      _ <- ZIO.fromEither(validateCatalog(context.tools, functions.map(_.definition)))
      base = AgentTool.group(context.tools, functions)
      _ <- ZIO.fromEither(validateTools(base))
      filtered = restrictProtected(policy.restrict(asContext(base)))
      selected = base.flatMap(_.functions).filter(f => filtered.functions.contains(f.definition)).map {
        case reader: ReadSkillTool   => reader.narrow(protectedPolicy.restrict(filtered).skills)
        case search: SkillSearchTool => search.narrow(protectedPolicy.restrict(filtered).skills)
        case function                => function
      }
      readable = ReadSkillTool.executableContext(filtered, selected)
      input = AgentTool.group(
        readable.tools,
        selected.filter(f => readable.functions.contains(f.definition)).map {
          case search: SkillSearchTool => search.narrow(readable.skills)
          case function                => function
        }
      )
      output <- wiring(input)
      _ <- ZIO.fromEither(validateTools(output))
      // Remember denied base IDs for policy validation, never for wiring input.
      known = asContext(base)
      available = asContext(output).copy(skills = filtered.skills)
      accumulated = known.copy(
        tools = (known.tools ++ available.tools ++ context.tools.filter(_.name == SkillsToolDefinition.name))
          .distinctBy(_.name),
        functions = (known.functions ++ available.functions).distinctBy(_.name)
      )
      _ <- ZIO.foreachDiscard(declaredPolicies :+ policy)(p => ZIO.fromEither(p.validateIds(id, accumulated)))
      permitted = restrictProtected(available)
      bound = Chunk
        .fromIterable(output.flatMap(_.functions))
        .filter(f => permitted.functions.contains(f.definition))
        .map {
          case reader: ReadSkillTool   => reader.narrow(protectedPolicy.restrict(permitted).skills)
          case search: SkillSearchTool => search.narrow(protectedPolicy.restrict(permitted).skills)
          case function                => function
        }
      executable = ReadSkillTool.executableContext(permitted, bound)
    } yield Result(
      executable,
      bound.filter(f => executable.functions.contains(f.definition)).map {
        case search: SkillSearchTool => search.narrow(executable.skills)
        case function                => function
      }
    )
  }

  private def unique[A](kind: String, keys: Iterable[A]): Either[YallmoError, Unit] = {
    val duplicates = keys.groupBy(identity).collect { case (key, occurrences) if occurrences.size > 1 => key.toString }
    Either.cond(
      duplicates.isEmpty,
      (),
      YallmoError.InvalidConfig(
        s"Duplicate $kind keys in tool wiring catalog: ${duplicates.toList.sorted.mkString(", ")}"
      )
    )
  }

  /** Base schemas can be service-selected variants; ownership must still come from explicit declarations. */
  private def validateCatalog(
      definitions: Seq[ToolDefinition],
      functions: Seq[FunctionToolDefinition]
  ): Either[YallmoError, Unit] =
    for {
      _ <- unique("tool", definitions.map(_.name))
      _ <- unique("function", functions.map(_.name))
      _ <- unique("declared function", definitions.flatMap(_.functions.map(_.name)))
      _ <- Either.cond(
        functions.forall(f => definitions.exists(_.functions.exists(_.name == f.name))),
        (),
        YallmoError.InvalidConfig("Tool wiring function has no declared tool membership")
      )
    } yield ()

  private def validateTools(tools: Seq[AgentTool[RunContext]]): Either[YallmoError, Unit] =
    for {
      _ <- validateCatalog(tools.map(_.definition), tools.flatMap(_.functions.map(_.definition)))
      _ <- Either.cond(
        tools.forall(tool => tool.definition.functions == tool.functions.map(_.definition).toSet),
        (),
        YallmoError.InvalidConfig("Tool wiring declarations and bound function implementations do not match")
      )
    } yield ()
}
