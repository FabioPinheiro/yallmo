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
