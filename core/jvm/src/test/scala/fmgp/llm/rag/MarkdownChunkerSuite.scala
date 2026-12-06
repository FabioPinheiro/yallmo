package fmgp.yallmo.rag

import munit.FunSuite

final class MarkdownChunkerSuite extends FunSuite:
  test("incremental chunking can stop within a source with near-total overlap and long-word expansion") {
    for (large, prefix) <- List(
        ("a" * 1000000, "a" * 1000),
        (("a\n\n" * 100000) + "a", ("a\n\n" * 1000) + "a")
      )
    do {
      val config = ChunkingConfig(8, 7)
      val source = RagSource("bounded", large, Map("file" -> "guide.md"))
      val chunks = MarkdownChunker.iterator(source, config).take(4).toVector
      assertEquals(chunks, MarkdownChunker.chunk(source.copy(text = prefix), config).take(4).toVector)
      assertEquals(chunks.map(_.id), Vector("bounded#1", "bounded#2", "bounded#3", "bounded#4"))
      assert(chunks.forall(chunk => chunk.text.length <= 8 && chunk.attributes == source.attributes))
    }
  }

  test("MarkdownChunker includes separators in its overlap budget") {
    val chunks = MarkdownChunker.chunk(RagSource("paragraphs", "a" * 15 + "\n\n" + "b" * 15), ChunkingConfig(20, 5))
    assertEquals(chunks.map(_.text.length).toList, List(15, 20))
    assert(chunks(1).text.startsWith("aaa\n\n"))
  }

  test("MarkdownChunker bounds unbroken text, tiny configurations, zero overlap and prose/code boundaries") {
    val texts = List(
      "abcdefghijklmnopqrstuvwxyz0123456789",
      "first prose paragraph\n\n```scala\nval denseIdentifier = alpha.beta()\n```\n\nlast paragraph",
      "a" * 15 + "\n\n" + "b" * 15
    )
    for
      text <- texts
      maximum <- List(1, 2, 3, 5, 20, 100)
      overlap <- List(0, maximum - 1).distinct
    do
      val source = RagSource("source", text, Map("file" -> "source.md"))
      val config = ChunkingConfig(maximum, overlap)
      val chunks = MarkdownChunker.chunk(source, config)
      assert(chunks.nonEmpty)
      assert(chunks.forall(chunk => chunk.text.nonEmpty && chunk.text.length <= maximum), s"$config: $chunks")
      assert(chunks.forall(chunk => chunk.sourceId == source.id && chunk.attributes == source.attributes))
      assertEquals(chunks.map(_.id).distinct.size, chunks.size)
      assertEquals(MarkdownChunker.chunk(source, config), chunks)
      val content = text.filterNot(_.isWhitespace)
      val indexed = chunks.map(_.text).mkString.filterNot(_.isWhitespace).iterator
      assert(content.forall(character => indexed.find(_ == character).isDefined), s"Missing content: $config")
  }
