package fmgp.yallmo.model

import munit.FunSuite

final class SpeechSegmentsSuite extends FunSuite {
  private def segments(text: String, max: Int): List[String] = {
    def loop(offset: Int): List[String] = SpeechSegments.next(text, offset, max).toList.flatMap { segment =>
      assert(segment.text.nonEmpty)
      assert(!segment.text.head.isLowSurrogate)
      assert(!segment.text.last.isHighSurrogate)
      assert(segment.text.count(ch => !ch.isLowSurrogate) <= max)
      segment.text :: segment.nextOffset.toList.flatMap { next =>
        assert(next > offset)
        loop(next)
      }
    }
    loop(0)
  }

  test("ordered sentences and word boundaries cover the full prepared selection") {
    val prepared =
      SpeechText.prepare("**First sentence.** A second sentence! And a third?\n```scala\n42\n```\nFinal words.")
    val result = segments(prepared, 20)
    assertEquals(result.head, "First sentence.")
    assertEquals(result.mkString(" ").split("\\s+").toList, prepared.split("\\s+").toList)
  }

  test("long unbroken words and supplementary Unicode are never dropped or split inside a pair") {
    val word = "🚀" * 600
    assertEquals(segments(word, 120).mkString, word)
    assertEquals(segments(word, 1).mkString, word)
    assertEquals(segments("hello " + word + " world", 7).mkString.replace(" ", ""), "hello" + word + "world")
  }

  test("empty prepared text and exhausted offsets have no segment") {
    assertEquals(SpeechSegments.next("  ", 0), None)
    assertEquals(SpeechSegments.next("hello", 5), None)
    intercept[IllegalArgumentException](SpeechSegments.next("🚀", 1))
  }
}
