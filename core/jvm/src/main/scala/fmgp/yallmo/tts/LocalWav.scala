package fmgp.yallmo.tts

import java.nio.{ByteBuffer, ByteOrder}
import zio.Chunk

/** Validate RIFF chunk boundaries before reading fields. Skip optional chunks, including their alignment byte. */
private[tts] object LocalWav {
  // 90 seconds at up to 48 kHz mono PCM16, plus room for container metadata.
  val MaxBytes = 90 * 48000 * 2 + 65536

  def decode(bytes: Chunk[Byte]): Either[TtsError, AudioClip] = {
    val invalid = Left(TtsError.InvalidAudio)
    if bytes.length > MaxBytes then return Left(TtsError.ResponseTooLarge)
    val wav = ByteBuffer.wrap(bytes.toArray).order(ByteOrder.LITTLE_ENDIAN)
    def int(offset: Int): Int = wav.getInt(offset)
    def short(offset: Int): Int = wav.getShort(offset).toInt
    def tag(offset: Int, name: String): Boolean = name.indices.forall(i => wav.get(offset + i) == name.charAt(i))

    if bytes.length < 12 || !tag(0, "RIFF") || int(4) != bytes.length - 8 || !tag(8, "WAVE") then return invalid
    var offset = 12
    var rate = 0
    var frames = 0
    while offset < bytes.length do {
      if bytes.length - offset < 8 then return invalid
      val size = int(offset + 4)
      val start = offset + 8
      if size < 0 || size > bytes.length - start then return invalid
      if tag(offset, "fmt ") then {
        if rate != 0 || size < 16 || short(start) != 1 || short(start + 2) != 1 then return invalid
        rate = int(start + 4)
        if rate <= 0 || rate > 48000 || int(start + 8) != rate * 2 || short(start + 12) != 2 || short(start + 14) != 16
        then return invalid
      } else if tag(offset, "data") then {
        if rate == 0 || frames != 0 || size == 0 || size % 2 != 0 then return invalid
        frames = size / 2
        if frames > rate * 90 then return invalid
      }
      offset = start + size + size % 2
    }
    Either.cond(offset == bytes.length && frames > 0, AudioClip(bytes, rate), TtsError.InvalidAudio)
  }
}
