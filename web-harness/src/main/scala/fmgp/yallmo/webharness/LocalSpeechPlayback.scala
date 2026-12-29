package fmgp.yallmo.webharness

import fmgp.yallmo.model.{SpeechSegments, SpeechText}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.collection.mutable
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/** One read, with only transient text and WAV buffers. The queue owns progress and bounded lookahead. */
private[webharness] final class LocalSpeechPlayback(
    client: OrchestratorWSClient,
    settings: SpeechSettings,
    visibleText: String,
    progress: (SpeechQueue.Progress, Option[() => Unit]) => Unit,
    finish: Option[String] => Unit
) {
  // Plan the text once so the first playing clip already has a total. Only synthesize on demand.
  private val segments = {
    val text = SpeechText.prepare(visibleText)
    mutable.ArrayDeque.from(Iterator.unfold(Option(0)) { offset =>
      offset.flatMap(i => SpeechSegments.next(text, i)).map(s => (s.text, s.nextOffset))
    })
  }
  private val queue = new SpeechQueue(segments.size, load, progress, error => { segments.clear(); finish(error) })
  def start(): Unit = queue.start()
  def stop(): Unit = { queue.stop(); segments.clear() }

  private def load(cancelled: () => Boolean): Future[SpeechQueue.Page] = {
    def attempt(): Future[SpeechQueue.Page] =
      if cancelled() then Future.failed(new RuntimeException("Speech cancelled"))
      else if segments.isEmpty then Future.failed(new RuntimeException("No readable speech"))
      else {
        val text = segments.removeHead()
        client
          .synthesizeSpeech(SpeechSynthesize.Params(settings.voiceId, text))
          .map { bytes =>
            if cancelled() then throw new RuntimeException("Speech cancelled")
            SpeechQueue.Page(bytes, segments.size)
          }
          .recoverWith {
            case error: OrchestratorWSClient.RpcException
                if error.error.code == SpeechSynthesize.AudioTooLarge && !cancelled() =>
              // Replace only the rejected clip. A retry isn't a download; its extra part increases the total.
              val half = text.count(ch => !ch.isLowSurrogate) / 2
              SpeechSegments.next(text, 0, math.max(1, half)) match {
                case Some(SpeechSegments.Segment(first, Some(next))) =>
                  segments.prepend(text.substring(next))
                  segments.prepend(first)
                  attempt()
                case _ =>
                  Future.failed(
                    new OrchestratorWSClient.RpcException(
                      error.error
                        .copy(message = "Local speech audio is too large even for one character; playback stopped.")
                    )
                  )
              }
          }
      }
    attempt()
  }
}
