package fmgp.yallmo.rag

import munit.ZSuite
import zio.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files

final class WordPieceTokenizerSuite extends ZSuite:
  private val vocabulary =
    Vector("[PAD]", "[UNK]", "[CLS]", "[SEP]") ++
      ('a' to 'z').flatMap(character => Vector(character.toString, s"##$character")) ++
      Vector("_", ".", "(", ")", "=", "`", ";")

  private def withTokenizer[A](use: WordPieceTokenizer => IO[RagError, A]): IO[RagError, A] =
    ZIO.scoped {
      for
        path <- ZIO.acquireRelease(
          ZIO
            .attemptBlocking {
              val path = Files.createTempFile("rag-vocabulary-", ".txt")
              Files.writeString(path, vocabulary.mkString("\n"), StandardCharsets.UTF_8)
              path
            }
            .mapError(error => RagError.Tokenization("Unable to create test vocabulary", error))
        )(path => ZIO.attemptBlocking(Files.deleteIfExists(path)).orDie)
        tokenizer <- WordPieceTokenizer.load(path)
        result <- use(tokenizer)
      yield result
    }

  testZ("WordPieceTokenizer splits prose and dense code into complete, bounded model inputs during ingestion") {
    withTokenizer { tokenizer =>
      val maxTokens = 9
      val text = "alpha beta gamma delta\n```scala\nval " + "a" * 80 + "_" + "b" * 80 +
        " = alpha.beta();\n```\nlast tail"
      val source = RagSource("code", text, Map("file" -> "code.md"))
      for
        seen <- Ref.make(Chunk.empty[(String, TokenizedInput)])
        indexed <- Ref.make(Chunk.empty[IndexedChunk])
        vector <- ZIO.fromEither(Embedding.normalized(Chunk(1f, 0f)))
        backend = new EmbeddingService:
          override def preparePassages(text: String): IO[RagError, Chunk[String]] = tokenizer.split(text, maxTokens)
          override def embed(texts: Chunk[String]): IO[RagError, Chunk[Embedding]] =
            ZIO.foreach(texts) { passage =>
              tokenizer.encode(passage, maxTokens).flatMap(input => seen.update(_ :+ (passage -> input))).as(vector)
            }
        index = new VectorIndex:
          override def replace(entries: Chunk[IndexedChunk]): IO[RagError, Unit] = indexed.set(entries)
          override def nearest(query: Embedding, options: RetrievalOptions): IO[RagError, Chunk[RetrievedDocument]] =
            ZIO.succeed(Chunk.empty)
        rag <- ZIO
          .service[RagService]
          .provideLayer(
            (ZLayer.succeed[EmbeddingService](backend) ++ ZLayer.succeed[VectorIndex](index) ++
              ZLayer.succeed(RagConfig(ChunkingConfig(1000, 0), embeddingBatchSize = 3))) >>> RagServiceLive.layer
          )
        report <- rag.rebuild(Chunk(source))
        entries <- indexed.get
        inputs <- seen.get
        unbounded <- ZIO.foreach(inputs) { case (passage, _) => tokenizer.encode(passage, 1000) }
        repeated <- tokenizer.split(text, maxTokens)
      yield {
        val passages = entries.map(_.chunk.text)
        assert(report.chunkCount > 3)
        assertEquals(passages.mkString, text)
        assertEquals(passages, repeated)
        assertEquals(inputs.map(_._1), passages)
        assert(
          entries.forall(entry => entry.chunk.sourceId == source.id && entry.chunk.attributes == source.attributes)
        )
        assertEquals(entries.map(_.chunk.id), Chunk.fromIterable(entries.indices.map(i => s"code#${i + 1}")))
        assert(passages.forall(passage => passage.nonEmpty && passage.length <= 1000))
        assert(inputs.forall { case (_, input) => input.inputIds.size == maxTokens })
        assert(unbounded.forall(_.attentionMask.sum <= maxTokens.toLong))
        assertEquals(inputs.map(_._2.attentionMask.sum), unbounded.map(_.attentionMask.sum))
        assertEquals(
          inputs.map(_._2.inputIds.takeWhile(_ != 0L)),
          unbounded.map(_.inputIds.takeWhile(_ != 0L))
        )
      }
    }
  }

  testZ("WordPieceTokenizer rejects invalid limits and unsplittable characters as typed failures") {
    withTokenizer { tokenizer =>
      for
        invalid <- ZIO.foreach(List(-1, 0, 1, 2)) { limit =>
          for
            encoded <- tokenizer.encode("abc", limit).either
            split <- tokenizer.split("abc", limit).either
          yield encoded.left.exists(_.isInstanceOf[RagError.InvalidConfiguration]) &&
            split.left.exists(_.isInstanceOf[RagError.InvalidConfiguration])
        }
        // Lowercasing U+0130 produces 'i' plus a combining dot: two basic tokens for one source character.
        unsplittable <- tokenizer.split("\u0130", 3).either
        tiny <- tokenizer.split("aaaa", 3)
        longIdentifier <- tokenizer.split("a" * 150, 3)
      yield {
        assert(invalid.forall(identity))
        assert(unsplittable.left.exists(_.isInstanceOf[RagError.Tokenization]))
        assertEquals(tiny, Chunk("a", "a", "a", "a"))
        // Standard WordPiece maps overlong basic tokens to UNK, but does not truncate any source substring.
        assertEquals(longIdentifier.mkString, "a" * 150)
      }
    }
  }
