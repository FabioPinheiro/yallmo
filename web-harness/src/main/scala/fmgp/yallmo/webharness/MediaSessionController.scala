package fmgp.yallmo.webharness

import scala.scalajs.js
import scala.scalajs.js.annotation.JSGlobal
import scala.util.control.NonFatal

/** Owns native media controls only while a player is active. No DOM subscription or silent audio is needed. */
private[webharness] final class MediaSessionController(platform: MediaSessionController.Platform) {
  import MediaSessionController.*

  private var current = Option.empty[Playback]
  private var registered = Map.empty[String, Boolean]
  private var generation = 0L
  private var metadata = Option.empty[Metadata]
  private var state = "none"

  /** Commands always consult the latest player, including after a segment or voice change. */
  def update(playback: Playback): Unit = {
    current = Some(playback)
    val actions = Map(
      "play" -> true,
      "pause" -> true,
      "stop" -> true,
      "previoustrack" -> playback.previous.nonEmpty,
      "nexttrack" -> playback.next.nonEmpty
    )
    actions.foreach { (action, enabled) =>
      if !registered.get(action).contains(enabled) then {
        val token = generation
        val handler = Option.when(enabled)(() => if token == generation then dispatch(action))
        safely(platform.setActionHandler(action, handler))
        registered += action -> enabled
      }
    }
    if !metadata.contains(playback.metadata) then {
      safely(platform.setMetadata(Some(playback.metadata)))
      metadata = Some(playback.metadata)
    }
    val nextState = if playback.playing then "playing" else "paused"
    if nextState != state then {
      safely(platform.setPlaybackState(nextState))
      state = nextState
    }
  }

  private def dispatch(action: String): Unit = current.foreach { player =>
    action match {
      case "play" if !player.playing => player.play()
      case "pause" if player.playing => player.pause()
      case "stop"                    => player.stop()
      case "previoustrack"           => player.previous.foreach(_())
      case "nexttrack"               => player.next.foreach(_())
      case _                         => ()
    }
  }

  /** Forget callbacks before removing browser handlers: already-queued actions must not revive stopped audio. */
  def clear(): Unit = {
    current = None
    generation += 1
    registered.keys.foreach(action => safely(platform.setActionHandler(action, None)))
    registered = Map.empty
    if metadata.nonEmpty then safely(platform.setMetadata(None))
    metadata = None
    if state != "none" then safely(platform.setPlaybackState("none"))
    state = "none"
  }

  // API/action support varies by browser. Native integration must never interrupt the ordinary player.
  private def safely(action: => Unit): Unit =
    try action
    catch { case NonFatal(_) => () }
}

private[webharness] object MediaSessionController {
  final case class Metadata(title: String, album: String)
  final case class Playback(
      metadata: Metadata,
      playing: Boolean,
      play: () => Unit,
      pause: () => Unit,
      stop: () => Unit,
      previous: Option[() => Unit],
      next: Option[() => Unit]
  )

  trait Platform {
    def setActionHandler(action: String, handler: Option[() => Unit]): Unit
    def setMetadata(metadata: Option[Metadata]): Unit
    def setPlaybackState(state: String): Unit
  }

  @js.native
  private trait Session extends js.Object {
    def setActionHandler(action: String, handler: js.Function0[Unit] | Null): Unit = js.native
    var metadata: js.Any = js.native
    var playbackState: String = js.native
  }

  @js.native
  @JSGlobal("MediaMetadata")
  private class BrowserMetadata(@scala.annotation.unused init: js.Object) extends js.Object

  /** Feature-detected boundary; no media-session support simply leaves the in-app controls in charge. */
  def browser: MediaSessionController = new MediaSessionController(new Platform {
    private lazy val session: Option[Session] =
      if js.typeOf(js.Dynamic.global.navigator) == "undefined" then None
      else {
        val value = js.Dynamic.global.navigator.mediaSession
        if js.isUndefined(value) || value == null then None else Some(value.asInstanceOf[Session])
      }

    def setActionHandler(action: String, handler: Option[() => Unit]): Unit = session.foreach { api =>
      val callback: js.Function0[Unit] | Null = handler match {
        case Some(run) => () => run()
        case None      => null
      }
      api.setActionHandler(action, callback)
    }

    def setMetadata(metadata: Option[Metadata]): Unit = session.foreach { api =>
      if metadata.isEmpty then api.metadata = null
      else if js.typeOf(js.Dynamic.global.MediaMetadata) == "function" then {
        val value = metadata.get
        api.metadata =
          new BrowserMetadata(js.Dynamic.literal(title = value.title, artist = "Yallmo", album = value.album))
      }
    }

    def setPlaybackState(state: String): Unit = session.foreach(_.playbackState = state)
  })
}
