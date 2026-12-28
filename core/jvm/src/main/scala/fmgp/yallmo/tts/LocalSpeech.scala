package fmgp.yallmo.tts

import java.nio.charset.StandardCharsets.UTF_8
import zio.json.*

/** Use the same JSON encoder to plan and submit each request, including escaped model and voice IDs. */
private[tts] final class LocalSpeech(model: String, voice: String) {
  import LocalSpeech.*

  private def encode(input: String, speed: Double): Array[Byte] =
    RequestBody(model, voice, input, speed).toJson.getBytes(UTF_8)

  def body(segment: SpeechSegment): Either[TtsError, Array[Byte]] = {
    val text = segment.text
    if !(segment.speed >= 0.5 && segment.speed <= 2.0) || text.isBlank then Left(TtsError.InvalidInput)
    else if text.codePointCount(0, text.length) > MaxChars then Left(TtsError.RequestTooLarge)
    else if !UTF_8.newEncoder().canEncode(text) then Left(TtsError.InvalidInput)
    else {
      val bytes = encode(text, segment.speed)
      Either.cond(bytes.length <= MaxBytes, bytes, TtsError.RequestTooLarge)
    }
  }

  /** The continuation is a UTF-16 position in the original message, never inside a surrogate pair. */
  def next(text: String, offset: Int, speed: Double): Either[TtsError, (SpeechSegment, Option[Int])] = {
    def skipSpaces(from: Int): Int = {
      var pos = from
      while pos < text.length && text.charAt(pos).isWhitespace do pos += 1
      pos
    }
    if offset < 0 || offset >= text.length || text.charAt(offset).isLowSurrogate || !(speed >= 0.5 && speed <= 2.0)
    then return Left(TtsError.InvalidInput)
    val start = skipSpaces(offset)
    if start == text.length then return Left(TtsError.NoSpeech)

    var end = start
    var count = 0
    var sentence = false
    while end < text.length && count < MaxChars && !sentence do {
      val cp = text.codePointAt(end)
      end += Character.charCount(cp)
      count += 1
      sentence = (cp == '.' || cp == '!' || cp == '?') && (end == text.length || text.charAt(end).isWhitespace)
    }
    // Normally 500 characters fit easily. Large configured IDs can leave less room for text.
    if encode(text.substring(start, end), speed).length > MaxBytes then {
      var lo = 0
      var hi = count
      while lo + 1 < hi do {
        val mid = (lo + hi) / 2
        if encode(text.substring(start, text.offsetByCodePoints(start, mid)), speed).length <= MaxBytes then lo = mid
        else hi = mid
      }
      if lo == 0 then return Left(TtsError.RequestTooLarge)
      end = text.offsetByCodePoints(start, lo)
    }
    if end < text.length && !text.charAt(end).isWhitespace then {
      var word = end
      while word > start && !text.charAt(word - 1).isWhitespace do word -= 1
      if word > start then end = word
    }
    val next = skipSpaces(end)
    Right(SpeechSegment(text.substring(start, end).stripTrailing(), speed) -> Option.when(next < text.length)(next))
  }
}

private object LocalSpeech {
  val MaxChars = 500
  val MaxBytes = 8192
  final case class RequestBody(
      model: String,
      voice: String,
      input: String,
      speed: Double,
      response_format: String = "wav"
  ) derives JsonEncoder
}
