package fmgp.yallmo.tts

import fmgp.yallmo.orchestration.config.ConfigService.ResolvedTts
import java.nio.charset.StandardCharsets.UTF_8
import zio.*
import zio.http.*
import zio.json.*

/** A single local speech connection. Neither discovery nor synthesis consults other providers. */
final class LocalTtsProvider private (client: Client, base: URL, selected: ResolvedTts)
    extends TtsProvider
    with TtsCatalog {
  import LocalTtsProvider.*

  private[tts] val speech = new LocalSpeech(selected.provider.model, selected.voice)

  override def models: IO[TtsError, Chunk[String]] =
    for {
      result <- catalog[Models](Request.get(base / "models"))
      ids = result.data.map(_.id)
      _ <- ZIO.fail(TtsError.InvalidCatalog).when(ids.exists(_.isBlank))
    } yield ids

  override def voices(model: String): IO[TtsError, Chunk[TtsVoice]] =
    for {
      _ <- ZIO.fail(TtsError.InvalidInput).when(model.isBlank)
      result <- catalog[Voices](Request.get(base / "voices").addQueryParam("model", model))
      _ <- ZIO.fail(TtsError.InvalidCatalog).when(result.data.exists(v => v.model != model || v.id.isBlank))
    } yield result.data

  override def synthesize(segment: SpeechSegment): IO[TtsError, AudioClip] =
    for {
      payload <- ZIO.fromEither(speech.body(segment))
      request = Request
        .post(base / "audio" / "speech", Body.fromChunk(Chunk.fromArray(payload)))
        .addHeader("Content-Type", "application/json")
      bytes <- send(request, "audio/wav", LocalWav.MaxBytes, TtsError.InvalidAudio)
      clip <- ZIO.fromEither(LocalWav.decode(bytes))
    } yield clip

  private def catalog[A: JsonDecoder](request: Request): IO[TtsError, A] =
    for {
      bytes <- send(request, "application/json", 256 * 1024, TtsError.InvalidCatalog)
      result <- ZIO.fromEither(new String(bytes.toArray, UTF_8).fromJson[A]).mapError(_ => TtsError.InvalidCatalog)
    } yield result

  private def send(request: Request, mimeType: String, limit: Int, invalid: TtsError): IO[TtsError, Chunk[Byte]] =
    ZIO
      .scoped {
        for {
          response <- Client.streaming(request.addHeader("Accept", mimeType)).mapError(_ => TtsError.Unavailable)
          status = response.status.code
          max = if status == 200 then limit else 8192
          bytes <- response.body.asStream.take(max.toLong + 1).runCollect.mapError(_ => TtsError.Unavailable)
          // A large error page is not oversized audio: never ask the caller to split and retry it.
          _ <- ZIO.fail(httpError(status, bytes)).unless(status == 200)
          _ <- ZIO.fail(TtsError.ResponseTooLarge).when(bytes.size > max)
          _ <- ZIO
            .fail(invalid)
            .unless(response.headers.get("Content-Type").exists(_.takeWhile(_ != ';').trim.equalsIgnoreCase(mimeType)))
        } yield bytes
      }
      .provideEnvironment(ZEnvironment(client))
      .timeoutFail(TtsError.TimedOut)(2.minutes)
}

object LocalTtsProvider {
  private final case class Model(id: String) derives JsonDecoder
  private final case class Models(data: Chunk[Model]) derives JsonDecoder
  private final case class Voices(data: Chunk[TtsVoice]) derives JsonDecoder
  private final case class Detail(param: Option[String]) derives JsonDecoder
  private final case class Failure(error: Detail) derives JsonDecoder

  def make(client: Client, selected: ResolvedTts): Either[TtsError, LocalTtsProvider] =
    for {
      _ <- Either.cond(!selected.voice.isBlank && !selected.provider.model.isBlank, (), TtsError.InvalidConfiguration)
      base <- URL.decode(selected.provider.endpoint).left.map(_ => TtsError.InvalidConfiguration)
    } yield new LocalTtsProvider(client, base, selected)

  private def httpError(status: Int, bytes: Chunk[Byte]): TtsError = status match {
    case 400 => TtsError.InvalidInput
    case 404 =>
      new String(bytes.toArray, UTF_8).fromJson[Failure].toOption.flatMap(_.error.param) match {
        case Some("model") => TtsError.ModelNotInstalled
        case Some("voice") => TtsError.VoiceNotInstalled
        case _             => TtsError.HttpFailure(status)
      }
    case 413 => TtsError.RequestTooLarge
    case 422 => TtsError.NoSpeech
    case 503 => TtsError.Busy
    case _   => TtsError.HttpFailure(status)
  }
}
