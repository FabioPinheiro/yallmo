package fmgp.yallmo.webharness

import munit.FunSuite
import scala.collection.mutable

private[webharness] final class StubMediaSession extends MediaSessionController.Platform {
  val handlers = mutable.Map.empty[String, () => Unit]
  val registrations = mutable.ListBuffer.empty[String]
  var metadata = Option.empty[MediaSessionController.Metadata]
  var state = "none"
  var rejectedActions = Set.empty[String]
  var rejectMetadata = false
  var rejectState = false

  def setActionHandler(action: String, handler: Option[() => Unit]): Unit = {
    registrations += action
    if rejectedActions.contains(action) then throw new UnsupportedOperationException(action)
    handler match {
      case Some(run) => handlers(action) = run
      case None      => handlers.remove(action); ()
    }
  }
  def setMetadata(value: Option[MediaSessionController.Metadata]): Unit = {
    if rejectMetadata then throw new UnsupportedOperationException("metadata")
    metadata = value
  }
  def setPlaybackState(value: String): Unit = {
    if rejectState then throw new UnsupportedOperationException("state")
    state = value
  }
  def press(action: String): Unit = handlers.get(action).foreach(_())
}

final class MediaSessionControllerSuite extends FunSuite {
  import MediaSessionController.*

  test("actions target the latest player; play and pause are idempotent and segment boundaries disable navigation") {
    val platform = new StubMediaSession
    val controller = new MediaSessionController(platform)
    val calls = mutable.ListBuffer.empty[String]
    def player(name: String, playing: Boolean, previous: Boolean, next: Boolean) = Playback(
      Metadata(name, "Clip"),
      playing,
      () => { calls += s"$name:play"; () },
      () => { calls += s"$name:pause"; () },
      () => { calls += s"$name:stop"; () },
      Option.when(previous)(() => { calls += s"$name:previous"; () }),
      Option.when(next)(() => { calls += s"$name:next"; () })
    )
    controller.update(player("first", playing = true, previous = false, next = true))
    assertEquals(platform.state, "playing")
    assertEquals(platform.metadata.map(_.title), Some("first"))
    assert(!platform.handlers.contains("previoustrack"))
    platform.press("play")
    platform.press("pause")
    platform.press("nexttrack")
    val originalPause = platform.handlers("pause")
    controller.update(player("second", playing = false, previous = true, next = false))
    assertEquals(platform.state, "paused")
    assertEquals(platform.metadata.map(_.title), Some("second"))
    assert(!platform.handlers.contains("nexttrack"))
    originalPause()
    platform.press("play")
    platform.press("previoustrack")
    platform.press("stop")
    assertEquals(calls.toList, List("first:pause", "first:next", "second:play", "second:previous", "second:stop"))
    // Unchanged actions are not re-registered on every progress report.
    assertEquals(platform.registrations.count(_ == "play"), 1)
    controller.clear()
    assert(platform.handlers.isEmpty)
    assertEquals(platform.state, "none")
    assertEquals(platform.metadata, None)
    controller.update(player("third", playing = true, previous = false, next = true))
    originalPause() // An event already queued before clear must not affect a subsequent read.
    assertEquals(calls.size, 5)
    controller.clear()
  }

  test("unsupported actions, metadata and playback state cannot break other actions or cleanup") {
    val platform = new StubMediaSession
    platform.rejectedActions = Set("previoustrack", "nexttrack")
    platform.rejectMetadata = true
    platform.rejectState = true
    val controller = new MediaSessionController(platform)
    var stopped = false
    controller.update(
      Playback(Metadata("Read", "Clip"), true, () => (), () => (), () => stopped = true, Some(() => ()), Some(() => ()))
    )
    platform.press("stop")
    assert(stopped)
    controller.clear()
    assert(platform.handlers.isEmpty)
  }

  test("feature detection is safe when no browser media session exists") {
    val controller = MediaSessionController.browser
    controller.update(Playback(Metadata("Read", "Clip"), true, () => (), () => (), () => (), None, None))
    controller.clear()
  }
}
