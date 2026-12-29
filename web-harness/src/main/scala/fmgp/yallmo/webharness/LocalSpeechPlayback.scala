package fmgp.yallmo.webharness

import fmgp.yallmo.model.{MessageId, SpeechSegments, SpeechText}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.webharness.MessageSpeech.Segment
import scala.collection.mutable
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/** One message and voice. Keep successful audio and the split plan across reads, but no players or object URLs. */
private[webharness] final class LocalSpeechCache(
    val message: Option[MessageId],
    val visibleText: String,
    val voiceId: String
) {
  private val segments = mutable.ArrayBuffer.from(MessageSpeech.segments(SpeechText.prepare(visibleText)))
  private val clips = mutable.LinkedHashMap.empty[Segment, SpeechQueue.Audio]
  private var bytes = 0

  def size: Int = segments.size
  def apply(index: Int): Segment = segments(index)

  def split(index: Int): Boolean = {
    val text = segments(index).text
    val half = text.count(ch => !ch.isLowSurrogate) / 2
    SpeechSegments.next(text, 0, math.max(1, half)) match {
      case Some(SpeechSegments.Segment(first, Some(next))) =>
        val sentence = segments(index).sentence
        segments(index) = new Segment(first, sentence)
        segments.insert(index + 1, new Segment(text.substring(next), sentence))
        true
      case _ => false
    }
  }

  def get(segment: Segment): Option[SpeechQueue.Audio] = clips.remove(segment).map { audio =>
    clips.update(segment, audio)
    audio
  }

  def remember(segment: Segment, audio: SpeechQueue.Audio): Unit = {
    clips.remove(segment).foreach(old => bytes -= old.byteCount)
    clips.update(segment, audio)
    bytes += audio.byteCount
    // Separate from the three-minute lookahead limit. Only unusually long messages evict older clips.
    while bytes > 64 * 1024 * 1024 || clips.size > 1024 do {
      val (key, oldest) = clips.head
      clips.remove(key)
      bytes -= oldest.byteCount
    }
  }

  def clear(): Unit = {
    segments.clear()
    clips.clear()
    bytes = 0
  }
}

/** Each read owns the playback queue. Cache hits can play immediately, even during a slow prefetch. */
private[webharness] final class LocalSpeechPlayback(
    client: OrchestratorWSClient,
    cache: LocalSpeechCache,
    progress: SpeechQueue.Progress => Unit,
    finish: Option[String] => Unit
) {
  private var stopped = false
  private var inFlight = Option.empty[Future[SpeechQueue.Audio]]
  private val queue = new SpeechQueue(cache.size, load, progress, finish)
  def start(): Unit = queue.start()
  def stop(): Unit = { stopped = true; queue.stop() }
  def move(delta: Int): Unit = queue.move(delta)
  def togglePause(): Unit = queue.togglePause()

  private def synthesize(segment: Segment): Future[SpeechQueue.Audio] = {
    val request = client
      .synthesizeSpeech(SpeechSynthesize.Params(cache.voiceId, segment.text))
      .map { bytes =>
        if stopped then throw new RuntimeException("Speech cancelled")
        val audio = SpeechQueue.Audio.fromWav(bytes)
        cache.remember(segment, audio)
        audio
      }
      .andThen { case _ => inFlight = None }
    inFlight = Some(request)
    request
  }

  private def load(index: Int, cancelled: () => Boolean): Future[SpeechQueue.Page] = {
    def page(audio: SpeechQueue.Audio) = SpeechQueue.Page(audio, cache.size)
    if cancelled() then Future.failed(new RuntimeException("Speech cancelled"))
    else {
      val segment = cache(index)
      cache.get(segment) match {
        case Some(audio) => Future.successful(page(audio))
        case None        =>
          inFlight match {
            // Navigation can supersede a load. Wait only on a miss, then check the cache again.
            case Some(request) => request.transformWith(_ => load(index, cancelled))
            case None          =>
              synthesize(segment).map(page).recoverWith {
                case error: OrchestratorWSClient.RpcException
                    if error.error.code == SpeechSynthesize.AudioTooLarge && !cancelled() =>
                  if cache.split(index) then load(index, cancelled)
                  else
                    Future.failed(
                      new OrchestratorWSClient.RpcException(
                        error.error
                          .copy(message = "Local speech audio is too large even for one character; playback stopped.")
                      )
                    )
              }
          }
      }
    }
  }
}
