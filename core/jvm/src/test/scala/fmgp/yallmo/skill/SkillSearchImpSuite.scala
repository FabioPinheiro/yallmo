package fmgp.yallmo.skill

import fmgp.yallmo.model.MessagePayload
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.Config.SkillSearchSettings
import fmgp.yallmo.rag.*
import fmgp.yallmo.tool.{FunctionCallId, SkillLoaded, SkillsToolDefinition}
import munit.ZSuite
import zio.*
import zio.json.*

final class SkillSearchImpSuite extends ZSuite {
  private val settings = SkillSearchSettings(minScore = -1, overlapCharacters = 0)
  private val skill = Skill(
    "a",
    "A",
    SkillContent("main"),
    sections = Map("a.md" -> SkillContent("section"), "asset.txt" -> SkillContent("asset"))
  )
  private val other = Skill("b", "B", SkillContent("other"))
  private val call = ExternalFunctionCall(SkillsToolDefinition.SearchSkills, """{"query":"main","limit":1}""")
  private def execute(tool: SkillSearchTool, refs: Set[SkillRef] = Set.empty) = {
    val context = RunContext(
      refs.toVector.map(ref =>
        MessagePayload.ToolOutput(SkillLoaded(FunctionCallId.unsafe("load"), Map(ref -> SkillContent("loaded"))))
      ),
      executionId = None
    )
    tool
      .execute(call)
      .provideEnvironment(ZEnvironment(context))
      .flatMap(output => ZIO.fromEither(output.text.fromJson[SkillSearchResult]))
  }
  private def backend(calls: Ref[Vector[Chunk[String]]]): EmbeddingService = new EmbeddingService {
    def embed(texts: Chunk[String]) = calls.update(_ :+ texts) *> ZIO.foreach(texts) { text =>
      ZIO.fromEither(Embedding.normalized(if text == "main" then Chunk(1f, 0f) else Chunk(0.8f, 0.2f)))
    }
  }

  testZ("real RAG path lazily initializes once; exact loaded main excluded before topK does not starve sections") {
    for {
      calls <- Ref.make(Vector.empty[Chunk[String]])
      imp <- SkillSearchImp.make(backend(calls), settings)
      tool = imp.tool(Seq(skill, other, other.copy(name = "hidden", disableModelInvocation = true)))
      before <- calls.get
      first <- execute(tool)
      section <- execute(tool, Set(skill.ref))
      lower <- execute(tool, Set(skill.ref, SkillRef("a", Some("a.md"))))
      sessionB <- execute(tool)
      recorded <- calls.get
      disjoint <- execute(tool.narrow(Seq(other)))
      changed <- execute(tool.narrow(Seq(skill.copy(instructions = SkillContent("same name different contents")))))
    } yield {
      assert(before.isEmpty)
      assertEquals(first.results.head.ref, skill.ref)
      assertEquals(section.results.head.ref, SkillRef("a", Some("a.md")))
      assertEquals(lower.results.head.ref, other.ref)
      assertEquals(sessionB.results.head.ref, skill.ref)
      assertEquals(recorded.size, 5) // one corpus batch, four query batches
      assert(!recorded.flatten.contains("asset") && !recorded.flatten.contains("hidden"))
      assertEquals(disjoint.results.map(_.ref), Chunk(other.ref))
      assertEquals(changed, SkillSearchResult.empty)
    }
  }

  testZ("concurrent first queries share initialization and LRU retirement is bounded by full contents") {
    for {
      calls <- Ref.make(Vector.empty[Chunk[String]])
      imp <- SkillSearchImp.make(backend(calls), settings.copy(maxResidentIndexes = 1))
      tool = imp.tool(Seq(skill))
      _ <- ZIO.collectAllPar(Chunk.fill(8)(execute(tool)))
      first <- calls.get
      _ <- execute(imp.tool(Seq(other)))
      _ <- execute(tool)
      last <- calls.get
    } yield {
      assertEquals(first.size, 9)
      assertEquals(last.size, 13) // evicted corpus must initialize again, not stay retained by its tool
    }
  }

  testZ("failed and cancelled initialization release ownership and a later call retries cleanly") {
    for {
      attempts <- Ref.make(0)
      entered <- Promise.make[Nothing, Unit]
      mode <- Ref.make(0)
      embedding = new EmbeddingService {
        def embed(texts: Chunk[String]) = attempts.update(_ + 1) *> mode.get.flatMap {
          case 0 => ZIO.fail(RagError.InvalidModelOutput("private passage/model path"))
          case 1 => entered.succeed(()) *> ZIO.never
          case _ => ZIO.foreach(texts)(_ => ZIO.fromEither(Embedding.normalized(Chunk(1f, 0f))))
        }
      }
      imp <- SkillSearchImp.make(embedding, settings)
      tool = imp.tool(Seq(skill))
      failed <- execute(tool).either
      _ <- mode.set(1)
      fiber <- execute(tool).fork
      _ <- entered.await
      interrupted <- fiber.interrupt
      _ <- mode.set(2)
      retried <- execute(tool)
      count <- attempts.get
    } yield {
      assert(failed.isLeft)
      assert(!failed.left.toOption.get.toString.contains("private"))
      assert(interrupted.isInterrupted)
      assert(retried.results.nonEmpty)
      assertEquals(count, 4)
    }
  }

  testZ("corpus and chunk budgets still fail before embedding") {
    for {
      calls <- Ref.make(Vector.empty[Chunk[String]])
      corpus <- SkillSearchImp.make(backend(calls), settings.copy(maxCorpusCharacters = 1))
      over <- execute(corpus.tool(Seq(skill))).either
      chunks <- SkillSearchImp.make(backend(calls), settings.copy(maxChunks = 1))
      tooMany <- execute(chunks.tool(Seq(skill))).either
      before <- calls.get
    } yield {
      assert(over.isLeft && tooMany.isLeft)
      assert(before.isEmpty)
    }
  }

  testZ("search returns all selected passages without excerpt or serialized JSON caps") {
    val text = "\"\\\n\u0001x" * 2000
    val catalog = Seq(
      skill.copy(instructions = SkillContent(text), sections = Map.empty),
      other.copy(instructions = SkillContent(text))
    )
    for {
      calls <- Ref.make(Vector.empty[Chunk[String]])
      imp <- SkillSearchImp.make(backend(calls), settings.copy(chunkCharacters = 20000))
      output <- imp
        .tool(catalog)
        .execute(call.copy(argumentsJson = """{"query":"main","limit":2}"""))
        .provideEnvironment(ZEnvironment(RunContext(executionId = None)))
      result <- ZIO.fromEither(output.text.fromJson[SkillSearchResult])
    } yield {
      assert(output.text.length > 16384)
      assertEquals(result.results.map(_.excerpt), Chunk.fill(2)(text))
      assertEquals(result.results.map(_.ref).toSet, catalog.map(_.ref).toSet)
      assert(!result.truncated && result.results.forall(!_.truncated))
    }
  }

  testZ("disabled acquisition needs no model resources; enabled bad paths fail sanitized startup") {
    ZIO.scoped {
      for {
        disabled <- SkillSearchImp.open(settings)
        bad <- SkillSearchImp
          .open(
            settings.copy(
              enabled = true,
              modelPath = Some("/private/missing/model"),
              vocabularyPath = Some("/private/missing/vocab")
            )
          )
          .either
      } yield {
        assertEquals(disabled, None)
        assert(bad.isLeft)
        assertEquals(bad.left.toOption.get.getMessage, "Tool 'searchSkills' failed: Skill search failed")
      }
    }
  }
  testZ("initialization and query deadlines fail explicitly and release the permit") {
    for {
      mode <- Ref.make(0)
      backend = new EmbeddingService {
        def embed(texts: Chunk[String]) = mode.get.flatMap {
          case 0                           => ZIO.never
          case 1 if texts == Chunk("main") => ZIO.never
          case _ => ZIO.foreach(texts)(_ => ZIO.fromEither(Embedding.normalized(Chunk(1f, 0f))))
        }
      }
      imp <- SkillSearchImp.make(backend, settings.copy(initializationTimeoutSeconds = 1, queryTimeoutSeconds = 1))
      tool = imp.tool(Seq(skill))
      initialization <- execute(tool).either
      _ <- mode.set(1)
      query <- execute(tool).either
      _ <- mode.set(2)
      recovered <- execute(tool)
    } yield {
      assert(initialization.isLeft && query.isLeft)
      assert(recovered.results.nonEmpty)
    }
  }

}
