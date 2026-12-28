package fmgp.yallmo.tts

import fmgp.yallmo.orchestration.config.ConfigService
import zio.*
import zio.http.Client
import zio.stream.ZStream

/** An offset refers to the same original message, not a byte position within the clip. */
final case class SpeechPage(clip: AudioClip, nextOffset: Option[Int])

/** Coordinates speech without owning the playback device. Each pull requests just one complete clip. */
final class TtsService private (provider: TtsProvider, speech: LocalSpeech) {

  /** Synthesize the complete supplied segment; never prepare, paginate or look up saved messages. */
  def synthesize(segment: SpeechSegment): IO[TtsError, AudioClip] = provider.synthesize(segment)

  def next(text: String, offset: Int = 0, speed: Double = 1.0): IO[TtsError, SpeechPage] =
    for {
      plan <- ZIO.fromEither(speech.next(text, offset, speed))
      (segment, continuation) = plan
      clip <- provider.synthesize(segment)
    } yield SpeechPage(clip, continuation)

  def clips(text: String, speed: Double = 1.0): ZStream[Any, TtsError, AudioClip] =
    ZStream.unfoldZIO(Option(0)) {
      case None         => ZIO.none
      case Some(offset) => next(text, offset, speed).map(page => Some(page.clip -> page.nextOffset))
    }
}

object TtsService {

  def make(client: Client, selection: ConfigService.ResolvedTts): Either[TtsError, TtsService] =
    LocalTtsProvider.make(client, selection).map(provider => new TtsService(provider, provider.speech))

  /** Resolve on demand so the absence of a local voice never prevents application startup. */
  val default: ZIO[ConfigService & Client, TtsError, TtsService] =
    for {
      config <- ZIO.service[ConfigService]
      client <- ZIO.service[Client]
      selection <- config.firstTts.mapError(_ => TtsError.InvalidConfiguration)
      selected <- ZIO.fromOption(selection).orElseFail(TtsError.NotConfigured)
      service <- ZIO.fromEither(make(client, selected))
    } yield service
}
