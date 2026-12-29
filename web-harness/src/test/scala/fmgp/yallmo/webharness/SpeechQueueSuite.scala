package fmgp.yallmo.webharness

import java.nio.{ByteBuffer, ByteOrder}
import munit.FunSuite

final class SpeechQueueSuite extends FunSuite {
  private def wav(rate: Int, frames: Int): Array[Byte] = {
    val bytes = new Array[Byte](54 + frames * 2)
    val out = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    def tag(name: String): Unit = name.foreach(c => out.put(c.toByte))
    tag("RIFF")
    out.putInt(bytes.length - 8)
    tag("WAVE")
    tag("fmt ")
    out.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    tag("JUNK")
    out.putInt(1).put(42.toByte).put(0.toByte) // Metadata and its alignment byte are not samples.
    tag("data")
    out.putInt(frames * 2)
    bytes
  }

  test("pending duration counts PCM frames, skips padded metadata and rounds up") {
    assertEquals(SpeechQueue.durationMillis(wav(24000, 12000)), 500)
    assertEquals(SpeechQueue.durationMillis(wav(24000, 12001)), 501)
    assertEquals(SpeechQueue.durationMillis(wav(48000, 1)), 1)
  }

  test("message cache keeps repeated clips distinct and survives earlier splits") {
    val cache = new LocalSpeechCache(None, "One two. Repeat. Repeat.", "test")
    val audio = SpeechQueue.Audio.fromWav(wav(24000, 120))
    cache.remember(cache(2), audio)
    assertEquals(cache.get(cache(1)), None)
    assert(cache.split(0))
    assertEquals(cache(0).sentence, cache(1).sentence)
    assertEquals(cache(2).sentence.index, 1)
    assertEquals(cache(3).sentence.index, 2)
    assertEquals(cache.get(cache(3)), Some(audio))
    cache.clear()
    assertEquals(cache.size, 0)
  }

  test("clips split at the length limit keep the entire spoken sentence") {
    val long = "Long sentence " * 12 + "ends here."
    val clips = MessageSpeech.segments(s"$long Next!").toVector
    assertEquals(clips.map(_.sentence.index), Vector(0, 0, 1))
    assertEquals(clips.head.sentence.texts, Vector(long, "Next!"))
    assertEquals(clips.map(_.text).mkString(" "), s"$long Next!")
  }

  test("message cache evicts least recently used clips at the item and byte limits") {
    val cache = new LocalSpeechCache(None, "Repeat. " * 1025, "test")
    val audio = SpeechQueue.Audio.fromWav(wav(24000, 120))
    (0 until 1024).foreach(i => cache.remember(cache(i), audio))
    assert(cache.get(cache(0)).isDefined)
    cache.remember(cache(1024), audio)
    assertEquals(cache.get(cache(1)), None)
    assert(cache.get(cache(0)).isDefined)
    val large = audio.copy(byteCount = 512 * 1024)
    (0 until 129).foreach(i => cache.remember(cache(i), large))
    assertEquals(cache.get(cache(0)), None)
    assertEquals(cache.get(cache(1)), Some(large))
  }

  test("a response cannot exceed the 90-second reservation") {
    assertEquals(SpeechQueue.durationMillis(wav(2000, 180000)), 90000)
    intercept[IllegalArgumentException](SpeechQueue.durationMillis(wav(2000, 180001)))
  }

  test("reject empty, invalid-rate and truncated WAVs instead of undercounting them") {
    intercept[IllegalArgumentException](SpeechQueue.durationMillis(wav(24000, 0)))
    intercept[IllegalArgumentException](SpeechQueue.durationMillis(wav(0, 1)))
    intercept[IllegalArgumentException](SpeechQueue.durationMillis(wav(24000, 100).dropRight(1)))
  }
}
