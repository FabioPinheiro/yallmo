package fmgp.yallmo.rag

import zio.Chunk
import scala.util.matching.Regex

/** Deterministically splits Markdown-like text at paragraph boundaries, with a bounded character overlap. */
object MarkdownChunker:
  def chunk(source: RagSource, config: ChunkingConfig): Chunk[RagChunk] =
    Chunk.fromIterator(iterator(source, config))

  /** Preparation consumes this iterator only while its remaining passage budget permits. Neither paragraph splitting
    * nor long-word expansion materializes the rest of a source ahead of that consumer.
    */
  private[rag] def iterator(source: RagSource, config: ChunkingConfig): Iterator[RagChunk] =
    val paragraphs = segments(source.text.replace("\r\n", "\n"), "\\n\\s*\\n".r)
      .flatMap(paragraph => splitLongParagraph(paragraph.trim, config.maxCharacters - config.overlapCharacters))
      .filter(_.nonEmpty)
      .buffered

    Iterator
      .unfold(Option.empty[String]) { pending =>
        if pending.isEmpty && !paragraphs.hasNext then None
        else
          val current = new StringBuilder(pending.getOrElse(paragraphs.next()))
          while paragraphs.hasNext && current.length + 2 + paragraphs.head.length <= config.maxCharacters do
            current.append("\n\n").append(paragraphs.next())
          val text = current.toString
          val next = if paragraphs.hasNext then
            val paragraph = paragraphs.next()
            Some(s"${overlap(text, config.overlapCharacters, config.maxCharacters - paragraph.length)}$paragraph")
          else None
          Some(text -> next)
      }
      .zipWithIndex
      .map { case (text, index) => RagChunk(s"${source.id}#${index + 1}", source.id, text, source.attributes) }

  private def splitLongParagraph(paragraph: String, maxCharacters: Int): Iterator[String] =
    if paragraph.length <= maxCharacters then Iterator.single(paragraph)
    else
      val words = segments(paragraph, "(?<=\\s)".r).flatMap(_.grouped(maxCharacters)).buffered
      Iterator.unfold(()) { _ =>
        if !words.hasNext then None
        else
          val part = new StringBuilder(words.next())
          while words.hasNext && part.length + words.head.length <= maxCharacters do part.append(words.next())
          Some(part.toString.trim -> ())
      }

  private def segments(text: String, separator: Regex): Iterator[String] = new Iterator[String] {
    private val boundaries = separator.findAllMatchIn(text)
    private var start = 0
    private var finished = false
    def hasNext: Boolean = !finished
    def next(): String =
      if finished then throw new NoSuchElementException("No more text segments")
      else if boundaries.hasNext then
        val boundary = boundaries.next()
        val segment = text.substring(start, boundary.start)
        start = boundary.end
        segment
      else
        finished = true
        text.substring(start)
  }

  private def overlap(text: String, overlapCharacters: Int, availableCharacters: Int): String =
    val separator = if availableCharacters >= 3 then "\n\n" else ""
    val suffixBudget = math.min(overlapCharacters, availableCharacters - separator.length)
    if suffixBudget <= 0 then ""
    else
      val start = math.max(0, text.length - suffixBudget)
      val raw = text.substring(start)
      val boundary = raw.indexWhere(_.isWhitespace)
      val suffix = if boundary >= 0 then raw.substring(boundary + 1) else raw
      if suffix.isEmpty then "" else s"$suffix$separator"
