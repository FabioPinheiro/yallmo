package fmgp.yallmo.webharness

import org.scalajs.dom
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array
import scala.scalajs.js.timers.{SetTimeoutHandle, clearTimeout, setTimeout}
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

private[webharness] object SpeechQueue {
  val LoadTimeoutMillis = 120000
  final case class Page(wav: Array[Byte], nextOffset: Option[Int])
}

/** One read. Only the first `playing` event for a clip starts the next request. Only `ended` hands over the device,
  * whether the next clip was ready early or still needs to finish loading.
  */
private[webharness] final class SpeechQueue(
    load: (Int, () => Boolean) => Future[SpeechQueue.Page],
    progress: (Boolean, Option[() => Unit]) => Unit,
    finish: Option[String] => Unit
) {
  private var stopped = false
  private var current = Option.empty[Clip]
  private var ready = Option.empty[Clip]
  private var failure = Option.empty[String]
  private var loading = Option.empty[SetTimeoutHandle]

  def start(): Unit = if !stopped && current.isEmpty && loading.isEmpty then {
    progress(false, None)
    pull(0)
  }

  def stop(): Unit = {
    stopped = true
    loading.foreach(clearTimeout)
    loading = None
    current.foreach(_.release())
    ready.foreach(_.release())
    current = None
    ready = None
  }

  private def complete(error: Option[String]): Unit = {
    stop()
    finish(error)
  }

  private def pull(offset: Int): Unit = if !stopped then {
    loading = Some(setTimeout(SpeechQueue.LoadTimeoutMillis) { complete(Some("Local speech timed out.")) })
    load(offset, () => stopped).onComplete { result =>
      if !stopped then {
        loading.foreach(clearTimeout)
        loading = None
        result match {
          case Success(page) =>
            try {
              val clip = new Clip(page.nextOffset)
              ready = Some(clip)
              clip.prepare(page.wav)
            } catch { case NonFatal(_) => failure = Some("Could not prepare local audio.") }
          case Failure(error: OrchestratorWSClient.RpcException) => failure = Some(error.error.message)
          case Failure(_)                                        => failure = Some("Could not load local speech.")
        }
        if current.isEmpty then advance()
      }
    }
  }

  // A prefetch failure must not cut off the sentence already being spoken.
  private def advance(): Unit = if !stopped then {
    if failure.nonEmpty then complete(failure)
    else
      ready match {
        case Some(clip) =>
          ready = None
          current = Some(clip)
          clip.play()
        case None => progress(false, None)
      }
  }

  private final class Clip(next: Option[Int]) {
    private val audio = dom.document.createElement("audio").asInstanceOf[dom.HTMLAudioElement]
    private var url = Option.empty[String]
    private var timer = Option.empty[SetTimeoutHandle]
    private var started = false
    private def active = !stopped && current.contains(this)
    private val onError: js.Function1[dom.Event, Unit] = _ => {
      val error = Some("Invalid local speech audio.")
      if active then complete(error) else if ready.contains(this) then failure = error
    }

    def prepare(bytes: Array[Byte]): Unit = {
      val data = new Uint8Array(bytes.length)
      bytes.indices.foreach(i => data(i) = (bytes(i) & 0xff).toShort)
      val blob = new dom.Blob(js.Array(data.buffer), new dom.BlobPropertyBag { `type` = "audio/wav" })
      url = Some(dom.URL.createObjectURL(blob))
      audio.addEventListener("error", onError)
      audio.onplaying = _ =>
        if active && !started then {
          started = true
          progress(true, None)
          next.foreach(pull)
        }
      audio.onended = _ =>
        if active then {
          release()
          current = None
          if next.isEmpty then complete(None)
          else {
            // Some devices can finish a very short clip without dispatching playing.
            if !started then next.foreach(pull)
            advance()
          }
        }
      audio.preload = "auto"
      audio.src = url.get
    }

    def play(): Unit = if active then {
      progress(false, None)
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
              progress(false, Some(() => play()))
            case Failure(_) => complete(Some("Could not play local audio."))
          })
      catch { case NonFatal(_) => complete(Some("Could not play local audio.")) }
    }

    def release(): Unit = {
      timer.foreach(clearTimeout)
      timer = None
      audio.onended = null
      audio.onplaying = null
      audio.removeEventListener("error", onError)
      audio.pause()
      audio.removeAttribute("src")
      audio.load() // Reset the media resource as well as revoking the transient Blob URL.
      url.foreach(dom.URL.revokeObjectURL(_))
      url = None
    }
  }
}
