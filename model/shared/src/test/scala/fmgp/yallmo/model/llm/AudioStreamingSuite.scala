package fmgp.yallmo.model.llm

import munit.FunSuite
import zio.Chunk
import zio.json.*

final class AudioStreamingSuite extends FunSuite {
  test("recognition segment IDs are canonical opaque UUIDs with string codecs") {
    val id = AudioSegmentId.fresh()
    assertEquals(id.toJson.fromJson[AudioSegmentId], Right(id))
    assert(AudioSegmentId.from(id.value.toUpperCase).isLeft)
    List("1", "../recording", "00000000-0000-0000-0000-00000000000").foreach(value =>
      assert(AudioSegmentId.from(value).isLeft)
    )
  }
  test("PCM chunks require whole samples, explicit bounds and do not expose bytes in display") {
    assert(AudioChunk.from(Chunk.empty).isLeft)
    assert(AudioChunk.from(Chunk(1.toByte)).isLeft)
    assert(AudioChunk.from(Chunk.fill(6402)(0.toByte)).isLeft)
    val chunk = AudioChunk.from(Chunk.fill(6400)(0.toByte)).toOption.get
    assertEquals(chunk.bytes.size, 6400)
    assertEquals(chunk.toString, "AudioChunk(6400 bytes)")
  }
  test("configuration codecs reject arbitrary containers and unsupported languages") {
    val config = AudioStreamConfig(AudioLanguage.PortuguesePortugal)
    assertEquals(config.toJson.fromJson[AudioStreamConfig], Right(config))
    assert("\"wav\"".fromJson[AudioStreamFormat].isLeft)
    assert("\"xx\"".fromJson[AudioLanguage].isLeft)
    assertEquals("{}".fromJson[AudioStreamConfig], Right(AudioStreamConfig()))
  }
}
