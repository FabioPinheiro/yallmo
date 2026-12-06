package fmgp.yallmo.skill

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.config.Config.SkillSearchSettings
import fmgp.yallmo.rag.*
import zio.*
import java.nio.file.Path

/** Owns one application runtime and a bounded content-keyed LRU of immutable indexes. Queries/initialization are
  * serialized under one permit: concurrent first callers share successful initialization, cancellation/failure releases
  * the permit and never publishes partial state. Eviction removes the only retained index reference; vectors are GC
  * reclaimed, not synchronously freed. Cached tools retain contents, not retired indexes or conversation state.
  */
final class SkillSearchImp private (
    embedding: EmbeddingService,
    settings: SkillSearchSettings,
    indexes: Ref[Vector[(Vector[Skill], SkillSearchImp.Index)]],
    permit: Semaphore
) {
  import SkillSearchImp.*

  def tool(skills: Seq[Skill]): SkillSearchTool =
    SkillSearchTool(skills, query)

  private val query: SkillSearchTool.Query = (skills, excluded, args) =>
    permit
      .withPermit {
        for {
          index <- ready(skills.toVector).timeoutFail(failure)(settings.initializationTimeoutSeconds.seconds)
          excludedIds = index.references.collect { case (id, ref) if excluded.contains(ref) => id }.toSet
          documents <- index.rag
            .retrieve(
              args.query,
              RetrievalOptions(
                topK = args.limit,
                minScore = settings.minScore,
                // Skill search returns full selected passages, without the standalone RAG excerpt cap.
                maxContextCharacters = Int.MaxValue,
                excludedSourceIds = excludedIds
              )
            )
            .mapError(_ => failure)
            .timeoutFail(failure)(settings.queryTimeoutSeconds.seconds)
          hits <- ZIO.foreach(documents) { document =>
            for {
              ref <- ZIO.fromOption(index.references.get(document.source)).orElseFail(failure)
              chunk <- index.vector.chunk(document.id).someOrFail(failure)
              _ <- ZIO
                .fail(failure)
                .unless(
                  document.score.isFinite && chunk.sourceId == document.source &&
                    document.text.nonEmpty && chunk.text.startsWith(document.text) &&
                    document.truncated == (document.text.length < chunk.text.length) && !excluded.contains(ref)
                )
            } yield SkillSearchHit(
              ref.name,
              ref.section,
              document.id,
              document.score.max(-1d).min(1d),
              document.text,
              document.truncated
            )
          }
        } yield SkillSearchResult(hits, documents.exists(document => document.truncated || document.selectionTruncated))
      }
      .timeoutFail(failure)((settings.initializationTimeoutSeconds.toLong + settings.queryTimeoutSeconds).seconds)

  private def ready(skills: Vector[Skill]): IO[YallmoError, Index] =
    indexes.get.flatMap { cached =>
      cached.find(_._1 == skills) match {
        case Some(entry) => indexes.set(cached.filterNot(_._1 == skills) :+ entry).as(entry._2)
        case None        =>
          for {
            // Retire before building so the cache never owns more than maxResidentIndexes complete indexes.
            _ <- indexes.set(cached.takeRight(settings.maxResidentIndexes - 1))
            contents = skills.filterNot(_.disableModelInvocation).sortBy(_.name).flatMap { skill =>
              skill.contents.toVector.sortBy { case (ref, _) => (ref.name, ref.section) }.filter {
                case (ref, content) =>
                  content.value.trim.nonEmpty && ref.section.forall(
                    _.toLowerCase(java.util.Locale.ROOT).endsWith(".md")
                  )
              }
            }
            _ <- ZIO.fail(failure).when(contents.map(_._2.value.length.toLong).sum > settings.maxCorpusCharacters)
            _ <- ZIO.fail(failure).when(contents.map(_._1).distinct.size != contents.size)
            sources = Chunk.fromIterable(contents.zipWithIndex.map { case ((_, content), ordinal) =>
              RagSource(s"skill-source-$ordinal", content.value)
            })
            references = sources.zip(contents.map(_._1)).map { case (source, ref) => source.id -> ref }.toMap
            vector <- InMemoryVectorIndex.make
            rag = RagServiceLive.make(
              embedding,
              vector,
              RagConfig(
                ChunkingConfig(settings.chunkCharacters, settings.overlapCharacters),
                settings.embeddingBatchSize,
                maxChunks = settings.maxChunks
              )
            )
            _ <- rag.rebuild(sources).mapError(_ => failure)
            index = Index(rag, vector, references)
            _ <- indexes.update(_ :+ (skills -> index))
          } yield index
      }
    }
}

object SkillSearchImp {
  private final case class Index(rag: RagService, vector: InMemoryVectorIndex, references: Map[String, SkillRef])
  private def failure: YallmoError = SkillSearchTool.failure

  /** Offline seam uses the real tokenizer-aware ingestion/index/query path with deterministic embeddings. */
  def make(embedding: EmbeddingService, settings: SkillSearchSettings): IO[YallmoError, SkillSearchImp] =
    for {
      _ <- ZIO.fromEither(settings.validate)
      indexes <- Ref.make(Vector.empty[(Vector[Skill], Index)])
      permit <- Semaphore.make(1)
    } yield new SkillSearchImp(embedding, settings, indexes, permit)

  /** Disabled configurations perform no resource acquisition. No artifact downloads or inference at startup. */
  def open(settings: SkillSearchSettings): ZIO[Scope, YallmoError, Option[SkillSearchImp]] =
    ZIO.fromEither(settings.validate) *> (if !settings.enabled then ZIO.none
                                          else {
                                            val acquire = for {
                                              config <- ZIO
                                                .attempt(
                                                  OnnxEmbeddingConfig(
                                                    Path.of(settings.modelPath.get),
                                                    Path.of(settings.vocabularyPath.get),
                                                    settings.maxTokens,
                                                    settings.inferenceParallelism
                                                  )
                                                )
                                                .mapError(_ => failure)
                                              tokenizer <- WordPieceTokenizer
                                                .load(config.vocabularyPath)
                                                .mapError(_ => failure)
                                              embedding <- OnnxEmbeddingService
                                                .open(config, tokenizer)
                                                .mapError(_ => failure)
                                              implementation <- make(embedding, settings)
                                            } yield Some(implementation)
                                            acquire.timeoutFail(failure)(settings.initializationTimeoutSeconds.seconds)
                                          })
}
