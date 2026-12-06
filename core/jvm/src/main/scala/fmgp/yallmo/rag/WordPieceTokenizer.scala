package fmgp.yallmo.rag

import zio.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import scala.jdk.CollectionConverters.*

/** Minimal BERT WordPiece tokenizer for models distributed with a `vocab.txt` file.
  *
  * This deliberately supports the English MiniLM/BERT artifact selected for the first local RAG milestone. Models using
  * SentencePiece or a tokenizer with extra normalization rules must supply another [[Tokenizer]] implementation.
  */
final class WordPieceTokenizer private (vocabulary: Map[String, Long]) extends Tokenizer:
  private val clsId = vocabulary("[CLS]")
  private val sepId = vocabulary("[SEP]")
  private val padId = vocabulary("[PAD]")
  private val unknownId = vocabulary("[UNK]")

  override def encode(text: String, maxTokens: Int): IO[RagError, TokenizedInput] =
    validateLimit(maxTokens) *> ZIO
      .attempt {
        val content = contentIds(text).take(maxTokens - 2).toVector
        val ids = (Vector(clsId) ++ content ++ Vector(sepId)).padTo(maxTokens, padId)
        val mask = Vector.fill(content.size + 2)(1L).padTo(maxTokens, 0L)
        TokenizedInput(Chunk.fromIterable(ids), Chunk.fromIterable(mask), Chunk.fill(maxTokens)(0L))
      }
      .mapError(error => RagError.Tokenization("Unable to tokenize text", error))

  override def split(text: String, maxTokens: Int): IO[RagError, Chunk[String]] =
    split(text, maxTokens, Int.MaxValue)

  override def split(text: String, maxTokens: Int, maxPassages: Int): IO[RagError, Chunk[String]] =
    validateLimit(maxTokens) *> splitToFit(text, maxTokens - 2, maxPassages)

  private def validateLimit(maxTokens: Int): IO[RagError, Unit] =
    if maxTokens >= 3 then ZIO.unit
    else ZIO.fail(RagError.InvalidConfiguration("maxTokens must leave space for CLS, content and SEP tokens"))

  private def contentIds(text: String): Iterator[Long] = basicTokens(text).flatMap(wordPieces)

  private def splitToFit(text: String, contentBudget: Int, maxPassages: Int): IO[RagError, Chunk[String]] =
    ZIO.suspendSucceed {
      if maxPassages <= 0 then ZIO.fail(RagError.InvalidConfiguration("Chunk budget exceeded"))
      else
        ZIO
          .attempt(contentIds(text).take(contentBudget + 1).size)
          .mapError(error => RagError.Tokenization("Unable to tokenize passage", error))
          .flatMap { count =>
            if count <= contentBudget then ZIO.succeed(Chunk(text))
            else if text.codePointCount(0, text.length) <= 1 then
              ZIO.fail(
                RagError
                  .Tokenization("A single character exceeds the model token budget", new IllegalArgumentException(text))
              )
            else if maxPassages == 1 then ZIO.fail(RagError.InvalidConfiguration("Chunk budget exceeded"))
            else
              val midpoint = text.offsetByCodePoints(0, text.codePointCount(0, text.length) / 2)
              val whitespace = text.lastIndexWhere(_.isWhitespace, midpoint)
              val boundary =
                if whitespace >= text.length / 4 && whitespace + 1 <= text.length * 3 / 4 then whitespace + 1
                else midpoint
              // Re-tokenize both substrings: WordPiece counts can change at a split inside an identifier.
              for
                // Both nonempty halves need a passage: reserve one before descending into the left subtree.
                left <- splitToFit(text.substring(0, boundary), contentBudget, maxPassages - 1)
                right <- splitToFit(text.substring(boundary), contentBudget, maxPassages - left.size)
              yield left ++ right
          }
    }

  private def basicTokens(text: String): Iterator[String] =
    """[\p{L}\p{N}]+|[^\s\p{L}\p{N}]""".r
      .findAllIn(text.toLowerCase(Locale.ROOT))

  private def wordPieces(token: String): Vector[Long] =
    if token.length > 100 then Vector(unknownId)
    else
      val pieces = Vector.newBuilder[Long]
      var start = 0
      var matched = true
      while start < token.length && matched do
        var end = token.length
        var found: Option[(Int, Long)] = None
        while end > start && found.isEmpty do
          val candidate = (if start == 0 then "" else "##") + token.substring(start, end)
          vocabulary.get(candidate).foreach(id => found = Some(end -> id))
          end -= 1
        found match
          case Some((next, id)) =>
            pieces += id
            start = next
          case None => matched = false
      if matched then pieces.result() else Vector(unknownId)

object WordPieceTokenizer:
  val layer: ZLayer[OnnxEmbeddingConfig, RagError, Tokenizer] =
    ZLayer.fromZIO(ZIO.service[OnnxEmbeddingConfig].flatMap(config => load(config.vocabularyPath)))

  def load(path: java.nio.file.Path): IO[RagError, WordPieceTokenizer] =
    ZIO
      .attemptBlockingIO(Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector.map(_.trim))
      .mapError(error => RagError.Tokenization(s"Unable to read vocabulary '$path'", error))
      .flatMap { tokens =>
        val vocabulary = tokens.zipWithIndex.collect {
          case (token, index) if token.nonEmpty => token -> index.toLong
        }.toMap
        val required = Set("[CLS]", "[SEP]", "[PAD]", "[UNK]")
        if required.subsetOf(vocabulary.keySet) then ZIO.succeed(new WordPieceTokenizer(vocabulary))
        else
          ZIO.fail(
            RagError
              .InvalidConfiguration(s"Vocabulary '$path' is missing ${required.diff(vocabulary.keySet).mkString(", ")}")
          )
      }
