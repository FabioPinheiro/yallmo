package fmgp.yallmo.model.llm

import fmgp.yallmo.model.YallmoError
import java.util.UUID
import scala.util.Try
import zio.Chunk
import zio.json.JsonCodec
import zio.stream.ZStream

/** Recognition identity, stable across partial revisions and the final event. Never a stored BlobId. */
opaque type AudioSegmentId = String
object AudioSegmentId {
  def from(value: String): Either[String, AudioSegmentId] =
    Try(UUID.fromString(value)).toEither.left.map(_ => "segment id must be a canonical UUID").flatMap { uuid =>
      Either.cond(uuid.toString == value, value, "segment id must be a canonical lowercase UUID")
    }
  def fresh(): AudioSegmentId = UUID.randomUUID().toString
  extension (id: AudioSegmentId) def value: String = id
  given JsonCodec[AudioSegmentId] = JsonCodec.string.transformOrFail(from, _.value)
}

/** Explicit language selection; Auto does not promise mixed-language code switching. */
enum AudioLanguage(val value: String) {
  case English extends AudioLanguage("en")
  case PortuguesePortugal extends AudioLanguage("pt-PT")
  case Auto extends AudioLanguage("auto")
}
object AudioLanguage {
  def from(value: String): Either[String, AudioLanguage] =
    values.find(_.value == value).toRight("unsupported audio language")
  given JsonCodec[AudioLanguage] = JsonCodec.string.transformOrFail(from, _.value)
}

/** Raw signed little-endian PCM, not a media container. */
enum AudioStreamFormat(val value: String) {
  case Pcm16Mono16000 extends AudioStreamFormat("pcm16le-mono-16000")
}
object AudioStreamFormat {
  given JsonCodec[AudioStreamFormat] = JsonCodec.string.transformOrFail(
    value =>
      Either.cond(
        value == AudioStreamFormat.Pcm16Mono16000.value,
        AudioStreamFormat.Pcm16Mono16000,
        "unsupported audio format"
      ),
    _.value
  )
}

final case class AudioStreamConfig(
    language: AudioLanguage = AudioLanguage.English,
    format: AudioStreamFormat = AudioStreamFormat.Pcm16Mono16000
) derives JsonCodec

/** Bounded immutable audio bytes. Transport encoding and recording offsets belong to callers. */
final class AudioChunk private (val bytes: Chunk[Byte]) {
  override def toString: String = s"AudioChunk(${bytes.size} bytes)"
}
object AudioChunk {
  val MaxBytes: Int = 6400
  def from(bytes: Chunk[Byte]): Either[YallmoError, AudioChunk] =
    Either.cond(
      bytes.nonEmpty && bytes.size <= MaxBytes && bytes.size % 2 == 0,
      new AudioChunk(bytes),
      YallmoError.InvalidConfig("PCM16 chunk must contain 2–6400 bytes and whole samples")
    )
}

/** Partial replaces provisional text; final commits a segment once. Completed is not storage completion. */
enum AudioStreamEvent {
  case Started(model: String)
  case TextPartial(segmentId: AudioSegmentId, text: String)
  case TextFinal(segmentId: AudioSegmentId, text: String)
  case Completed
}

/** Independent audio-input capability; does not imply text generation.
  *
  * Normal input EOF means Finish. Input failure must remain failure; only explicit validated engine completion may emit
  * Completed. Interrupting output cancels input and releases transport. No replay, reconnect, translation, persistence
  * or implicit chat-message creation occurs. PCM16 mono 16 kHz is the only initial format.
  */
trait LlmProviderAudioStreaming {
  def inferenceWithAudioStream(
      config: AudioStreamConfig,
      audio: ZStream[Any, YallmoError, AudioChunk]
  ): ZStream[Any, YallmoError, AudioStreamEvent]
}
