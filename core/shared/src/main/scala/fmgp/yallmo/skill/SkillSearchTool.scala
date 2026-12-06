package fmgp.yallmo.skill

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall, ExternalFunctionResult, RunContext}
import fmgp.yallmo.tool.SkillsToolDefinition
import zio.*
import zio.json.*

/** Searches an immutable, authorized skill catalog without loading its instructions into the conversation.
  * [[RunContext]] is read for every call, never captured by a cached tool or its query operation.
  *
  * @param catalog
  *   Complete authorized skill snapshots, including main instructions and supporting sections. Narrowing compares full
  *   [[Skill]] values, not just names; skills with disabled model invocation are excluded from search.
  * @param query
  *   Injected retrieval operation receiving the permitted searchable skills, exact already-loaded references to exclude
  *   before top-K selection, and validated search arguments. It must index only the supplied skills and must not retain
  *   invocation-local context or exclusions between calls.
  */
final class SkillSearchTool private (
    catalog: Seq[Skill],
    query: SkillSearchTool.Query
) extends AgentFunction[RunContext] {
  val definition = SkillsToolDefinition.SearchSkillsDefinition

  def narrow(skills: Seq[Skill]): SkillSearchTool =
    new SkillSearchTool(skills.filter(catalog.contains), query)

  def execute(call: ExternalFunctionCall): ZIO[RunContext, YallmoError, ExternalFunctionResult] =
    for {
      args <- ZIO
        .fromEither(SkillSearchArguments.decode(call.argumentsJson))
        .mapError(YallmoError.InvalidToolArguments(definition.name, _))
      current <- ZIO.service[RunContext]
      searchable = catalog.filterNot(_.disableModelInvocation)
      excluded = current.loadedSkills.toSet
      result <-
        if searchable.forall(_.contents.forall { case (ref, content) =>
            content.value.trim.isEmpty || ref.section.exists(!_.toLowerCase(java.util.Locale.ROOT).endsWith(".md"))
          })
        then ZIO.succeed(SkillSearchResult.empty)
        else query(searchable, excluded, args).mapError(_ => SkillSearchTool.failure)
      _ <- ZIO
        .fail(SkillSearchTool.failure)
        .unless(result.results.size <= args.limit && result.results.forall { hit =>
          hit.score.isFinite && hit.score >= -1 && hit.score <= 1 &&
          !excluded.contains(hit.ref) && hit.chunkId.nonEmpty && hit.excerpt.nonEmpty &&
          hit.section.forall(_.toLowerCase(java.util.Locale.ROOT).endsWith(".md")) &&
          searchable.exists(skill => skill.content(hit.ref).exists(_.value.trim.nonEmpty))
        })
    } yield ExternalFunctionResult(result.toJson)
}

object SkillSearchTool {

  /** Retrieval over supplied authorized skills, excluding exact loaded references before selecting ranked hits. The
    * arguments are already validated; the operation returns attributed excerpts without activating skills.
    */
  type Query = (Seq[Skill], Set[SkillRef], SkillSearchArguments) => IO[YallmoError, SkillSearchResult]

  private[yallmo] def failure: YallmoError = YallmoError.ToolExecutionFailed(
    SkillsToolDefinition.SearchSkills,
    "Skill search failed",
    new IllegalStateException("Skill search failed")
  )

  /** Creates a tool with a stable catalog snapshot and invocation-local loaded-skill filtering.
    *
    * @param catalog
    *   Complete authorized skills, copied into an immutable vector; no filesystem discovery is performed here.
    * @param query
    *   Retrieval operation restricted to the supplied searchable catalog and already-loaded reference exclusions.
    */
  def apply(
      catalog: Seq[Skill],
      query: Query
  ): SkillSearchTool =
    new SkillSearchTool(catalog.toVector, query)
}
