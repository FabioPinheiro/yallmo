package fmgp.yallmo.webharness

import fmgp.yallmo.server.protocol.YallmoProtocol.SpeechSynthesize
import org.scalajs.dom
import java.nio.{ByteBuffer, ByteOrder}
import scala.collection.mutable
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array
import scala.scalajs.js.timers.{SetTimeoutHandle, clearTimeout, setTimeout}
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

private[webharness] object SpeechQueue {
  val LoadTimeoutMillis = 120000
  final case class Page(wav: Array[Byte], remaining: Int)
  final case class Progress(clip: Int, downloaded: Int, total: Int, started: Boolean, loading: Boolean)

  private val MaxClipSeconds = 90 // LocalWav's validated provider limit
  private val MaxPendingSeconds = 180
  private val MaxPendingBytes = MaxPendingSeconds * 48000 * 2 + 2 * 65536
  private val MaxPendingClips = 128

  /** speech.synthesize returns validated mono PCM16. Count sample frames, not container bytes: optional RIFF chunks can
    * precede the audio and odd-sized chunks have a padding byte. No browser decoder is needed for queued clips.
    */
  def durationMillis(bytes: Array[Byte]): Int = {
    require(bytes.length >= 12 && bytes.length <= SpeechSynthesize.MaxWavBytes)
    val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    def tag(at: Int, name: String): Boolean = name.indices.forall(i => bytes(at + i) == name.charAt(i))
    require(tag(0, "RIFF") && tag(8, "WAVE") && wav.getInt(4) == bytes.length - 8)
    var offset = 12
    var rate = 0
    var frames = 0
    while offset < bytes.length do {
      val start = offset + 8
      require(start <= bytes.length)
      val size = wav.getInt(offset + 4)
      require(size >= 0 && size <= bytes.length - start)
      if tag(offset, "fmt ") then {
        require(rate == 0 && size >= 16 && wav.getShort(start) == 1 && wav.getShort(start + 2) == 1)
        rate = wav.getInt(start + 4)
        require(rate > 0 && rate <= 48000 && wav.getInt(start + 8) == rate * 2)
        require(wav.getShort(start + 12) == 2 && wav.getShort(start + 14) == 16)
      } else if tag(offset, "data") then {
        require(rate > 0 && frames == 0 && size > 0 && size % 2 == 0)
        frames = size / 2
      }
      offset = start + size + size % 2
    }
    require(offset == bytes.length && frames > 0 && frames <= rate * MaxClipSeconds)
    // Round up so even sub-millisecond clips are charged, without floating-point drift at the boundary.
    (frames * 1000 + rate - 1) / rate
  }
}

/** One ordered producer per read. Playback takes ownership of the head before refilling, so the active clip is never
  * charged to the pending buffer. Only the active clip and the next one need browser media players.
  */
private[webharness] final class SpeechQueue(
    initialTotal: Int,
    load: (() => Boolean) => Future[SpeechQueue.Page],
    progress: (SpeechQueue.Progress, Option[() => Unit]) => Unit,
    finish: Option[String] => Unit
) {
  import SpeechQueue.*

  private var stopped = false
  private var current = Option.empty[Clip]
  private val pending = mutable.Queue.empty[Clip]
  private var downloaded = 0
  private var total = initialTotal
  private var failure = Option.empty[String]
  private var loading = Option.empty[SetTimeoutHandle]

  def start(): Unit = if !stopped && current.isEmpty && loading.isEmpty then advance()

  private def clearPending(): Unit = {
    pending.foreach(_.release())
    pending.clear()
  }

  private def clearLoading(): Unit = {
    loading.foreach(clearTimeout)
    loading = None
  }

  def stop(): Unit = {
    stopped = true
    clearLoading()
    current.foreach(_.release())
    current = None
    clearPending()
  }

  private def complete(error: Option[String]): Unit = {
    stop()
    finish(error)
  }

  private def report(resume: Option[() => Unit] = None): Unit = {
    val clip = current.fold(downloaded + 1)(_.number)
    progress(Progress(clip, downloaded, total, current.exists(_.started), loading.nonEmpty), resume)
  }

  // The single in-flight load (including any split retries) owns a worst-case reservation until it settles.
  private def refill(): Unit = if !stopped && current.forall(_.started) then {
    pending.headOption.foreach(_.prepare())
    if downloaded < total && loading.isEmpty && failure.isEmpty && pending.size < MaxPendingClips &&
      pending.iterator.map(_.millis).sum + MaxClipSeconds * 1000 <= MaxPendingSeconds * 1000 &&
      pending.iterator.map(_.byteCount).sum + SpeechSynthesize.MaxWavBytes <= MaxPendingBytes
    then pull()
    report()
  }

  private def pull(): Unit = {
    loading = Some(setTimeout(LoadTimeoutMillis) {
      loading = None
      failure = Some("Local speech timed out.")
      if current.isEmpty then advance() else if current.exists(_.started) then report()
    })
    def cancelled(): Boolean = stopped || failure.nonEmpty
    load(cancelled).onComplete { result =>
      if !cancelled() then {
        clearLoading()
        result match {
          case Success(page) =>
            try {
              pending.enqueue(new Clip(downloaded + 1, page.wav))
              downloaded += 1
              total = downloaded + page.remaining
            } catch { case NonFatal(_) => failure = Some("Could not prepare local audio.") }
          case Failure(error: OrchestratorWSClient.RpcException) => failure = Some(error.error.message)
          case Failure(_)                                        => failure = Some("Could not load local speech.")
        }
        if current.isEmpty then advance() else refill()
      }
    }
  }

  // Drain successful earlier clips before reporting a background synthesis failure.
  private def advance(): Unit = if !stopped then {
    if pending.nonEmpty then {
      val clip = pending.dequeue()
      current = Some(clip)
      clip.prepare()
      clip.play()
    } else if failure.nonEmpty || downloaded == total then complete(failure)
    else refill()
  }

  private final class Clip(val number: Int, bytes: Array[Byte]) {
    val millis = durationMillis(bytes)
    val byteCount = bytes.length
    private val url = {
      val data = new Uint8Array(bytes.length)
      bytes.indices.foreach(i => data(i) = (bytes(i) & 0xff).toShort)
      val blob = new dom.Blob(js.Array(data.buffer), new dom.BlobPropertyBag { `type` = "audio/wav" })
      dom.URL.createObjectURL(blob)
    }
    private lazy val audio = dom.document.createElement("audio").asInstanceOf[dom.HTMLAudioElement]
    private var prepared = false
    private var timer = Option.empty[SetTimeoutHandle]
    var started = false
    private def active = !stopped && current.contains(this)
    private val onError: js.Function1[dom.Event, Unit] = _ => invalidAudio()

    private def invalidAudio(): Unit = {
      val error = Some("Invalid local speech audio.")
      if active then complete(error)
      else if pending.headOption.contains(this) then {
        failure = error
        clearLoading()
        clearPending()
        report()
      }
    }

    def prepare(): Unit = if !prepared then
      try {
        audio.addEventListener("error", onError)
        prepared = true
        audio.onplaying = _ =>
          if active && !started then {
            started = true
            refill()
          }
        audio.onended = _ =>
          if active then {
            release()
            current = None
            advance() // Also handles very short clips that end without dispatching playing.
          }
        audio.preload = "auto"
        audio.src = url
      } catch { case NonFatal(_) => invalidAudio() }

    def play(): Unit = if active then {
      report()
      timer = Some(setTimeout(120000) { if active then complete(Some("Local playback timed out.")) })
      try
        audio
          .play()
          .foreach(_.toFuture.onComplete {
            case _ if !active => ()
            case Success(_)   => ()
            case Failure(js.JavaScriptException(e))
                if e != null && e.asInstanceOf[dom.DOMException].name == "NotAllowedError" =>
              timer.foreach(clearTimeout)
              report(Some(() => play()))
            case Failure(_) => complete(Some("Could not play local audio."))
          })
      catch { case NonFatal(_) => complete(Some("Could not play local audio.")) }
    }

    def release(): Unit = {
      timer.foreach(clearTimeout)
      timer = None
      if prepared then {
        audio.onended = null
        audio.onplaying = null
        audio.removeEventListener("error", onError)
        audio.pause()
        audio.removeAttribute("src")
        audio.load() // Reset the media resource as well as revoking the transient Blob URL.
      }
      dom.URL.revokeObjectURL(url)
    }
  }
}
