package fmgp.yallmo.rag

import zio.*

/** Converts text to model-compatible normalized embeddings. */
trait EmbeddingService:
  /** Splits an indexed passage to fit this backend without dropping text. Generic backends keep character chunks. */
  def preparePassages(text: String): IO[RagError, Chunk[String]] = ZIO.succeed(Chunk(text))

  /** Remaining ingestion budget. Expansion-capable backends should enforce it during preparation; the compatible
    * default checks legacy/custom implementations after their own allocation contract has completed.
    */
  def preparePassages(text: String, maxPassages: Int): IO[RagError, Chunk[String]] =
    if maxPassages <= 0 then ZIO.fail(RagError.InvalidConfiguration("Chunk budget exceeded"))
    else
      preparePassages(text).flatMap { passages =>
        if passages.size <= maxPassages then ZIO.succeed(passages)
        else ZIO.fail(RagError.InvalidConfiguration("Chunk budget exceeded"))
      }

  def embed(texts: Chunk[String]): IO[RagError, Chunk[Embedding]]

/** Tokenizes text for the embedding model. */
trait Tokenizer:
  /** Encodes a bounded input; query text may be truncated to leave room for special tokens. */
  def encode(text: String, maxTokens: Int): IO[RagError, TokenizedInput]

  /** Produces ordered, complete substrings that encode without truncation, including special-token overhead. Custom
    * tokenizers must implement this before they can safely ingest passages through the ONNX backend.
    */
  def split(text: String, maxTokens: Int): IO[RagError, Chunk[String]] =
    ZIO.fail(
      RagError.InvalidConfiguration(
        s"This tokenizer cannot split a ${text.length}-character passage for token limit $maxTokens"
      )
    )

  /** Expansion-aware tokenizers enforce this remaining budget while splitting, before collecting all passages. Custom
    * tokenizers retain their existing allocation contract through this checked compatibility default.
    */
  def split(text: String, maxTokens: Int, maxPassages: Int): IO[RagError, Chunk[String]] =
    if maxPassages <= 0 then ZIO.fail(RagError.InvalidConfiguration("Chunk budget exceeded"))
    else
      split(text, maxTokens).flatMap { passages =>
        if passages.size <= maxPassages then ZIO.succeed(passages)
        else ZIO.fail(RagError.InvalidConfiguration("Chunk budget exceeded"))
      }

/** Replaces and searches an index of already embedded chunks. */
trait VectorIndex:
  def replace(entries: Chunk[IndexedChunk]): IO[RagError, Unit]
  def nearest(query: Embedding, options: RetrievalOptions): IO[RagError, Chunk[RetrievedDocument]]

/** Ingests source documents and serves bounded, source-attributed retrieval results. */
trait RagService:
  def rebuild(sources: Chunk[RagSource]): IO[RagError, IndexReport]
  def retrieve(query: String): IO[RagError, Chunk[RetrievedDocument]]
  def retrieve(query: String, options: RetrievalOptions): IO[RagError, Chunk[RetrievedDocument]]

final case class IndexedChunk(chunk: RagChunk, embedding: Embedding)
