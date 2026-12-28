package fmgp.yallmo.webharness

import fmgp.yallmo.model.{SpeechSegments, SpeechText}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/** One read, with only transient text and WAV buffers. The queue owns progress and one-clip lookahead. */
private[webharness] final class LocalSpeechPlayback(
    client: OrchestratorWSClient,
    settings: SpeechSettings,
    visibleText: String,
    progress: (Boolean, Option[() => Unit]) => Unit,
    finish: Option[String] => Unit
) {
  // Prepare once, not once per segment/retry (and never again on the server).
  private var text = SpeechText.prepare(visibleText)
  private val queue = new SpeechQueue(load, progress, error => { text = ""; finish(error) })
  def start(): Unit = queue.start()
  def stop(): Unit = { queue.stop(); text = "" }

  private def load(offset: Int, cancelled: () => Boolean): Future[SpeechQueue.Page] = {
    def attempt(max: Int): Future[SpeechQueue.Page] =
      if cancelled() then Future.failed(new RuntimeException("Speech cancelled"))
      else
        SpeechSegments.next(text, offset, max) match {
          case None          => Future.failed(new RuntimeException("No readable speech"))
          case Some(segment) =>
            val codePoints = segment.text.count(ch => !ch.isLowSurrogate)
            client
              .synthesizeSpeech(SpeechSynthesize.Params(settings.voiceId, segment.text))
              .map { bytes =>
                if cancelled() then throw new RuntimeException("Speech cancelled")
                SpeechQueue.Page(bytes, segment.nextOffset)
              }
              .recoverWith {
                // Retry only this unplayed segment. Halving is finite down to one complete Unicode code point.
                case error: OrchestratorWSClient.RpcException
                    if error.error.code == SpeechSynthesize.AudioTooLarge && !cancelled() =>
                  if codePoints > 1 then attempt(math.max(1, codePoints / 2))
                  else
                    Future.failed(
                      new OrchestratorWSClient.RpcException(
                        error.error.copy(
                          message = "Local speech audio is too large even for one character; playback stopped."
                        )
                      )
                    )
              }
        }
    attempt(SpeechSegments.DefaultMaxCodePoints)
  }
}
