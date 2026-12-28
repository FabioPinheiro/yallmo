package fmgp.yallmo.server.application

import fmgp.yallmo.orchestration.config.ConfigService
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.{ErrorCode, SpeechSettings, SpeechSynthesize}
import fmgp.yallmo.tts.*
import java.util.{Base64, UUID}
import zio.*
import zio.http.Client

/** Application-owned transient synthesis. No access to messages, sessions, blobs, or agent invocation. */
final class SpeechSynthesis private (
    val voices: List[SpeechSettings],
    synthesize: Map[String, SpeechSegment => IO[TtsError, AudioClip]],
    active: Ref[Int]
) {
  import SpeechSynthesis.tooLarge

  def apply(request: SpeechSynthesize.Params): IO[JsonRpc.Error, SpeechSynthesize.Result] = {
    val work = for {
      provider <- ZIO
        .fromOption(synthesize.get(request.voiceId))
        .orElseFail(JsonRpc.Error(ErrorCode.Rejected, "Unknown speech voice; reconnect to refresh choices"))
      _ <- ZIO
        .fail(JsonRpc.Error(ErrorCode.Rejected, "Invalid speech input"))
        .when(
          request.text.isBlank || request.text
            .codePointCount(0, request.text.length) > SpeechSynthesize.MaxTextCodePoints
        )
      clip <- provider(SpeechSegment(request.text)).mapError {
        case TtsError.ResponseTooLarge  => tooLarge
        case TtsError.Busy              => JsonRpc.Error(ErrorCode.Busy, "Speech service busy")
        case TtsError.TimedOut          => JsonRpc.Error(ErrorCode.TimedOut, "Speech service timed out")
        case TtsError.ModelNotInstalled => JsonRpc.Error(ErrorCode.Rejected, "Speech model not installed")
        case TtsError.VoiceNotInstalled => JsonRpc.Error(ErrorCode.Rejected, "Speech voice not installed")
        case TtsError.InvalidAudio      => JsonRpc.Error(ErrorCode.Rejected, "Invalid speech audio")
        case TtsError.InvalidInput | TtsError.RequestTooLarge | TtsError.NoSpeech =>
          JsonRpc.Error(ErrorCode.Rejected, "Invalid speech input")
        case _ => JsonRpc.Error(ErrorCode.Rejected, "Speech service unavailable")
      }
      _ <- ZIO.fail(tooLarge).when(clip.bytes.size > SpeechSynthesize.MaxWavBytes)
    } yield SpeechSynthesize.Result(Base64.getEncoder.encodeToString(clip.bytes.toArray))

    ZIO.uninterruptibleMask { restore =>
      active.modify(n => if n < 2 then (true, n + 1) else (false, n)).flatMap {
        case false => ZIO.fail(JsonRpc.Error(ErrorCode.Busy, "Speech service busy"))
        case true  =>
          restore(work.timeoutFail(JsonRpc.Error(ErrorCode.TimedOut, "Speech service timed out"))(2.minutes))
            .ensuring(active.update(_ - 1))
      }
    }
  }
}

object SpeechSynthesis {
  private[server] val tooLarge =
    JsonRpc.Error(SpeechSynthesize.AudioTooLarge, "Speech audio too large; split this segment")

  def make(client: Client, selections: List[ConfigService.ResolvedTts]): UIO[SpeechSynthesis] = {
    val entries = selections.map { selection =>
      val id = UUID.randomUUID().toString
      val service = ZIO.fromEither(TtsService.make(client, selection))
      (
        SpeechSettings(id, selection.provider.model, selection.voice),
        (segment: SpeechSegment) => service.flatMap(_.synthesize(segment))
      )
    }
    Ref
      .make(0)
      .map(active => new SpeechSynthesis(entries.map(_._1), entries.map((s, f) => s.voiceId -> f).toMap, active))
  }
}
