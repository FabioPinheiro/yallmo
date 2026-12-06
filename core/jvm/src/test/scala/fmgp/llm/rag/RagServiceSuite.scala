package fmgp.yallmo.rag

import munit.ZSuite
import zio.*

final class RagServiceSuite extends ZSuite:
  test("Markdown chunking preserves source attribution and configured bounds") {
    val source = RagSource("lore", "one two three four five six seven eight nine ten eleven twelve")
    val chunks = MarkdownChunker.chunk(source, ChunkingConfig(maxCharacters = 20, overlapCharacters = 5))

    assert(chunks.nonEmpty)
    assert(chunks.forall(_.sourceId == "lore"))
    assert(chunks.forall(_.text.length <= 20))
    assertEquals(chunks.map(_.id), Chunk.fromIterable(chunks.indices.map(index => s"lore#${index + 1}")))
  }

  testZ("exact vector index ranks cosine matches and applies context budget") {
    for
      index <- InMemoryVectorIndex.make
      east <- embedding(1f, 0f)
      north <- embedding(0f, 1f)
      _ <- index.replace(
        Chunk(
          IndexedChunk(RagChunk("east", "source-a", "e" * 20, Map.empty), east),
          IndexedChunk(RagChunk("north", "source-b", "north", Map.empty), north)
        )
      )
      found <- index.nearest(east, RetrievalOptions(topK = 2, minScore = -1d, maxContextCharacters = 10))
    yield {
      assertEquals(found.map(_.id), Chunk("east"))
      assertEquals(found.head.text, "e" * 10)
    }
  }

  testZ("RAG service embeds source chunks and retrieves the closest source") {
    for
      index <- InMemoryVectorIndex.make
      rag = RagServiceLive.make(new KeywordEmbeddingService, index, RagConfig(ChunkingConfig(200, 0)))
      report <- rag.rebuild(
        Chunk(
          RagSource("norse", "Odin's ravens bring warnings across the northern sky."),
          RagSource("ocean", "Warm beaches and salt water surround the harbour.")
        )
      )
      found <- rag.retrieve("ravens and Odin", RetrievalOptions(topK = 1, minScore = -1d, maxContextCharacters = 200))
    yield {
      assertEquals(report.sourceCount, 2)
      assertEquals(report.dimensions, 2)
      assertEquals(found.map(_.source), Chunk("norse"))
    }
  }

  for unexpectedSize <- List(1, 3) do
    testZ(s"RagServiceLive rejects a batch of $unexpectedSize instead of 2 before attribution can shift") {
      for
        index <- InMemoryVectorIndex.make
        east <- embedding(1f, 0f)
        north <- embedding(0f, 1f)
        old = IndexedChunk(RagChunk("old#1", "old", "previous index", Map.empty), east)
        _ <- index.replace(Chunk(old))
        calls <- Ref.make(0)
        backend = new EmbeddingService:
          override def embed(texts: Chunk[String]): IO[RagError, Chunk[Embedding]] =
            calls.updateAndGet(_ + 1).map {
              case 1 => Chunk(east, north)
              case 2 => Chunk.fill(unexpectedSize)(north)
              // A compensating third batch would hide the mismatch if only total cardinality were checked.
              case _ => Chunk.fill(4 - unexpectedSize)(east)
            }
        rag = RagServiceLive.make(backend, index, RagConfig(ChunkingConfig(100, 0), embeddingBatchSize = 2))
        result <- rag.rebuild(Chunk.fromIterable((1 to 6).map(i => RagSource(s"source-$i", s"passage $i")))).either
        count <- calls.get
        found <- index.nearest(east, RetrievalOptions(minScore = -1d))
      yield {
        assert(result.left.exists(_.isInstanceOf[RagError.InvalidModelOutput]))
        assertEquals(count, 2)
        assertEquals(found.map(_.id), Chunk("old#1"))
        assertEquals(found.map(_.text), Chunk("previous index"))
      }
    }

  testZ("RagServiceLive keeps vector attribution across valid batches") {
    for
      index <- InMemoryVectorIndex.make
      rag = RagServiceLive.make(new KeywordEmbeddingService, index, RagConfig(ChunkingConfig(100, 0), 2))
      _ <- rag.rebuild(Chunk(RagSource("north", "odin"), RagSource("sea", "ocean"), RagSource("bird", "ravens")))
      found <- rag.retrieve("ocean", RetrievalOptions(topK = 3, minScore = -1d))
    yield assertEquals(found.map(_.source), Chunk("sea", "north", "bird"))
  }

  testZ(
    "source exclusions happen before ranking/topK and context budgets; empty exclusions preserve stable eligible ties"
  ) {
    for {
      vector <- InMemoryVectorIndex.make
      east <- embedding(1f, 0f)
      north <- embedding(0f, 1f)
      _ <- vector.replace(
        Chunk(
          IndexedChunk(RagChunk("loaded#1", "loaded", "already loaded", Map.empty), east),
          IndexedChunk(RagChunk("eligible#1", "eligible", "eligible passage", Map.empty), north),
          IndexedChunk(RagChunk("later#1", "later", "later passage", Map.empty), north)
        )
      )
      all <- vector.nearest(east, RetrievalOptions(3, -1, 100))
      excluded <- vector.nearest(east, RetrievalOptions(1, -1, 3, Set("loaded")))
      repeated <- vector.nearest(east, RetrievalOptions(3, -1, 100, Set.empty))
    } yield {
      assertEquals(all, repeated)
      assertEquals(all.map(_.source), Chunk("loaded", "eligible", "later"))
      assertEquals(excluded.map(_.source), Chunk("eligible"))
      assertEquals(excluded.head.text, "eli")
      assert(excluded.head.truncated)
      assert(!excluded.head.selectionTruncated) // topK itself is not output truncation
    }
  }

  testZ("single-source character expansion stops preparing at the chunk budget without publishing or embedding") {
    for {
      index <- InMemoryVectorIndex.make
      east <- embedding(1f, 0f)
      old = IndexedChunk(RagChunk("old#1", "old", "previous index", Map.empty), east)
      _ <- index.replace(Chunk(old))
      prepared <- Ref.make(Vector.empty[Int])
      embedded <- Ref.make(0)
      backend = new EmbeddingService {
        override def preparePassages(text: String, maxPassages: Int) =
          prepared.update(_ :+ maxPassages).as(Chunk(text))
        def embed(texts: Chunk[String]) = embedded.update(_ + 1).as(Chunk.fill(texts.size)(east))
      }
      rag = RagServiceLive.make(backend, index, RagConfig(ChunkingConfig(8, 7), maxChunks = 3))
      failed <- rag.rebuild(Chunk(RagSource("expanded", "a" * 1000000))).either
      budgets <- prepared.get
      calls <- embedded.get
      preserved <- index.nearest(east, RetrievalOptions(minScore = -1d))
    } yield {
      assert(failed.left.exists(_.isInstanceOf[RagError.InvalidConfiguration]))
      assertEquals(budgets, Vector(3, 2, 1))
      assertEquals(calls, 0)
      assertEquals(preserved.map(_.id), Chunk("old#1"))
      assertEquals(preserved.map(_.text), Chunk("previous index"))
    }
  }

  testZ("legacy preparation hooks remain compatible and oversized custom expansion cannot publish a partial corpus") {
    for {
      index <- InMemoryVectorIndex.make
      east <- embedding(1f, 0f)
      _ <- index.replace(Chunk(IndexedChunk(RagChunk("old#1", "old", "previous index", Map.empty), east)))
      prepared <- Ref.make(Vector.empty[String])
      embedded <- Ref.make(0)
      backend = new EmbeddingService {
        override def preparePassages(text: String) = prepared.update(_ :+ text).as(Chunk(text, text))
        def embed(texts: Chunk[String]) = embedded.update(_ + 1).as(Chunk.fill(texts.size)(east))
      }
      rag = RagServiceLive.make(backend, index, RagConfig(ChunkingConfig(100, 0), maxChunks = 3))
      failed <- rag.rebuild(Chunk(RagSource("one", "one"), RagSource("two", "two"), RagSource("three", "three"))).either
      preparation <- prepared.get
      calls <- embedded.get
      preserved <- index.nearest(east, RetrievalOptions(minScore = -1d))
    } yield {
      assert(failed.isLeft)
      assertEquals(preparation, Vector("one", "two"))
      assertEquals(calls, 0)
      assertEquals(preserved.map(_.id), Chunk("old#1"))
    }
  }

  private def embedding(values: Float*): IO[RagError, Embedding] =
    ZIO.fromEither(Embedding.normalized(Chunk.fromIterable(values)))

  private final class KeywordEmbeddingService extends EmbeddingService:
    override def embed(texts: Chunk[String]): IO[RagError, Chunk[Embedding]] =
      ZIO.foreach(texts) { text =>
        val lower = text.toLowerCase
        val myth = if lower.contains("odin") || lower.contains("raven") then 1f else 0f
        val coast = if lower.contains("beach") || lower.contains("ocean") || lower.contains("harbour") then 1f else 0f
        embedding(myth, coast)
      }
