package fmgp.yallmo.tts

import zio.*
import zio.json.*

final case class TtsVoice(model: String, id: String, name: String, language: String) derives JsonDecoder
final case class SpeechSegment(text: String, speed: Double = 1.0)

/** Temporary playback value. Local speech returns the complete WAV container, not bare PCM. */
final case class AudioClip(bytes: Chunk[Byte], sampleRateHz: Int)

/** Safe to report without including submitted text, server response bodies or credentials. */
enum TtsError extends Exception {
  case NotConfigured, InvalidConfiguration, InvalidInput, RequestTooLarge, NoSpeech
  case ModelNotInstalled, VoiceNotInstalled, Busy, Unavailable, TimedOut
  case InvalidCatalog, InvalidAudio, ResponseTooLarge
  case HttpFailure(status: Int)

  override def getMessage: String = this match {
    case HttpFailure(status) => s"Speech service returned HTTP $status"
    case _                   => productPrefix
  }
}

/** A configured model and voice. Synthesis does not trigger discovery or playback. */
trait TtsProvider {
  def synthesize(segment: SpeechSegment): IO[TtsError, AudioClip]
}

trait TtsCatalog {
  def models: IO[TtsError, Chunk[String]]
  def voices(model: String): IO[TtsError, Chunk[TtsVoice]]
}
