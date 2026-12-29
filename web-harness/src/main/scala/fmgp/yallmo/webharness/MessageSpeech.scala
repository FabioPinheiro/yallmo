package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.{MessageId, SpeechSegments, UserId}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import org.scalajs.dom
import scala.scalajs.js
import scala.scalajs.js.annotation.JSGlobal
import scala.scalajs.js.timers.{SetTimeoutHandle, clearTimeout, setTimeout}
import scala.util.control.NonFatal

/** Application-owned playback. Local reads send transient visible text only after manual Read or voice-scoped opt-in.
  */
private[webharness] final class MessageSpeech(
    playback: MessageSpeech.Playback,
    notify: UiNotice => Unit,
    startTimeoutMillis: Int = 4500,
    completionTimeoutMillis: String => Double = text => math.max(120000.0, text.length.toDouble * 200),
    initialAutoRead: Boolean = false,
    saveAutoRead: Boolean => Unit = _ => (),
    mediaSession: MediaSessionController = MediaSessionController.browser
) {
  import MessageSpeech.Reading
  private[webharness] val active = Var(Option.empty[Reading])

  // Publish from the application-owned player, not a mounted settings panel: media keys work with the drawer closed.
  private def report(reading: Reading): Unit = {
    active.set(Some(reading))
    val clips = reading.clips
    mediaSession.update(
      MediaSessionController.Playback(
        MediaSessionController.Metadata(reading.caption, s"Read aloud · Clip ${clips.clip} of ${clips.total}"),
        playing = clips.started && !clips.paused && !clips.blocked,
        play = () => if clips.paused || clips.blocked then reading.togglePause(),
        pause = () => if clips.started && !clips.paused && !clips.blocked then reading.togglePause(),
        stop = () => stop(),
        previous = Option.when(clips.clip > 1)(() => reading.move(-1)),
        next = Option.when(clips.clip < clips.total)(() => reading.move(1))
      )
    )
  }
  // Retain a restart action, not the finished player's callbacks, timers or media elements.
  private final case class Replay(owner: AnyRef, caption: String, start: () => Unit)
  private val replay = Var(Option.empty[Replay])
  private val captureActive = Var(false)
  private var savedBrowserAutoRead = initialAutoRead && playback.available
  private var browserAutoRead = savedBrowserAutoRead
  private var initializedFor = Option.empty[(UserId, Option[SpeechDefault])]
  val autoReadEnabled = Var(browserAutoRead)

  private val voices = Var(List.empty[SpeechSettings])
  private val defaultVoiceId = Var(Option.empty[String])
  private val selected = Var(Option.empty[SpeechSettings])
  private val useLocal = selected.signal.map(_.isDefined)
  private val local =
    selected.signal.combineWith(voices.signal).map((choice, available) => choice.filter(available.contains))
  private var connection = Option.empty[OrchestratorWSClient]
  private var localCache = Option.empty[LocalSpeechCache]

  /** Leave the current message context. Ordinary Stop keeps completed clips available for replay. */
  def reset(): Unit = {
    dismiss()
    localCache.foreach(_.clear())
    localCache = None
  }

  def configure(client: OrchestratorWSClient, info: Initialize.Result): Unit = {
    disconnect()
    val operator = info.identity.role == Role.Operator
    val available = if operator && info.methods.contains(SpeechSynthesize.method) then info.speech else Nil
    val preference = info.defaultTTS.filter(_ => operator)
    val voiceId = preference.flatMap(_.voiceId)
    val choice = available.find(s => voiceId.contains(s.voiceId))
    connection = Option.when(available.nonEmpty)(client)
    defaultVoiceId.set(choice.map(_.voiceId))
    voices.set(available)

    // Seed once, not on transport retries: a reconnect must not undo a manual choice or renew local consent.
    val key = info.identity.id -> preference
    if !initializedFor.contains(key) then {
      initializedFor = Some(key)
      browserAutoRead =
        preference.filter(_.voiceId.isEmpty).fold(savedBrowserAutoRead)(_.autoRead && playback.available)
      selected.set(choice)
      autoReadEnabled.set(if voiceId.isEmpty then browserAutoRead else choice.nonEmpty && preference.exists(_.autoRead))
    }
  }

  def disconnect(): Unit = {
    reset()
    connection = None
    voices.set(Nil)
    autoReadEnabled.set(selected.now().isEmpty && browserAutoRead)
  }

  private def optionId(settings: SpeechSettings): String =
    s"local-${settings.voiceId}"

  private def selectVoice(id: String): Unit = {
    val next = if id == "browser" then Some(None) else voices.now().find(s => optionId(s) == id).map(Some(_))
    next.filter(_ != selected.now()).foreach { choice =>
      reset()
      selected.set(choice)
      // Local consent is never restored, including when returning to a previously selected voice.
      autoReadEnabled.set(choice.isEmpty && browserAutoRead)
    }
  }

  /** This preference only affects future completed replies; enabling it never replays history. */
  def setAutoRead(enabled: Boolean): Unit = {
    val available = selected.now().fold(playback.available)(s => connection.nonEmpty && voices.now().contains(s))
    val next = enabled && available
    autoReadEnabled.set(next)
    if !next then dismiss()
    if selected.now().isEmpty then {
      browserAutoRead = next
      savedBrowserAutoRead = next
      try saveAutoRead(next)
      catch { case NonFatal(_) => () } // Storage may be blocked; the in-memory preference still works.
    }
  }

  def controls(): HtmlElement = {
    val autoRead = button(
      typ := "button",
      idAttr := "auto-read",
      cls := "auto-read",
      aria.label := "Auto-read new assistant replies aloud",
      aria.pressed <-- autoReadEnabled.signal.map(_.toString),
      "🔊 Auto-read",
      disabled <-- useLocal
        .combineWith(local)
        .map((chosen, settings) => if chosen then settings.isEmpty else !playback.available),
      title := "Read only new completed replies in the visible active chat. Turning off stops playback.",
      onClick --> (_ => setAutoRead(!autoReadEnabled.now()))
    )
    val voice = select(
      aria.label := "Assistant voice",
      hidden <-- voices.signal.combineWith(useLocal).map((s, chosen) => s.isEmpty && !chosen),
      option(value := "browser", child.text <-- defaultVoiceId.signal.map(_.fold("Browser default")(_ => "Browser"))),
      children <-- voices.signal.combineWith(defaultVoiceId.signal).map { (available, defaultId) =>
        available.map { s =>
          val suffix = if defaultId.contains(s.voiceId) then " (default)" else ""
          option(value := optionId(s), s"Local · ${s.model.capitalize} · ${s.voice}$suffix")
        }
      },
      option(value := "unavailable", disabled := true, hidden := true, "Local voice unavailable"),
      controlled(
        value <-- selected.signal.combineWith(voices.signal).map { (choice, available) =>
          choice.fold("browser")(s => if available.contains(s) then optionId(s) else "unavailable")
        },
        onChange.mapToValue --> selectVoice
      )
    )
    val clips = active.signal.map(_.map(_.clips))
    def control(label: Signal[String], path: Signal[String], enabled: Signal[Boolean])(action: => Unit) = button(
      typ := "button",
      aria.label <-- label,
      disabled <-- enabled.map(!_),
      svg.svg(svg.viewBox := "0 0 24 24", aria.hidden := true, svg.path(svg.d <-- path)),
      onClick --> (_ => action)
    )
    val playLabel = clips.map {
      case None                 => "Play from beginning"
      case Some(p) if p.blocked => "Play"
      case Some(p) if p.paused  => "Resume reading aloud"
      case _                    => "Pause reading aloud"
    }
    val play = control(
      playLabel,
      clips.map(p => if p.forall(c => c.paused || c.blocked) then "M7 4v16l13-8z" else "M5 5h5v14H5zM14 5h5v14h-5z"),
      clips
        .combineWith(captureActive.signal)
        .map((p, recording) => !recording && p.forall(c => c.started || c.paused || c.blocked))
    ) {
      active.now() match {
        case Some(reading) => reading.togglePause()
        case None          => replay.now().foreach(_.start())
      }
    }
    val transport = div(
      cls := "speech-transport",
      role := "group",
      aria.label := "Read aloud playback",
      control(Val("Previous clip"), Val("M5 5h3v14H5zM19 5v14L8 12z"), clips.map(_.exists(_.clip > 1))) {
        active.now().foreach(_.move(-1))
      },
      play,
      control(Val("Next clip"), Val("M16 5h3v14h-3zM5 5v14l11-7z"), clips.map(_.exists(p => p.clip < p.total))) {
        active.now().foreach(_.move(1))
      },
      control(Val("Stop reading aloud"), Val("M5 5h14v14H5z"), clips.map(_.nonEmpty)) {
        stop()
        play.ref.focus()
      }
    )
    sectionTag(
      cls := "settings-section read-aloud",
      h2("Read aloud"),
      voice,
      autoRead,
      div(
        cls := "read-aloud-status",
        replay.signal --> { current =>
          val focused = dom.document.activeElement
          if current.isEmpty && transport.ref.contains(focused) then
            if autoRead.ref.disabled then voice.ref.focus() else autoRead.ref.focus()
        },
        hidden <-- replay.signal.map(_.isEmpty),
        span(
          child.text <-- active.signal.map(_.fold("Stopped")(_.status)).distinct,
          title <-- active.signal
            .combineWith(replay.signal)
            .map((current, target) => current.map(_.description).orElse(target.map(_.caption)).getOrElse(""))
        ),
        transport
      )
    )
  }

  /** Call only for a new successful submission in the visible, active chat, never from transcript rendering. */
  def readReply(reply: CompletedChatReply): Unit =
    if autoReadEnabled.now() && !captureActive.now() && reply.text.trim.nonEmpty then
      if selected.now().nonEmpty then startLocal(new Object, reply.head, reply.text, "New reply", Some(reply))
      else toggle(new Object, MessageText.forSpeech(reply.text), "New reply", Some(reply))

  /** Avoid recording synthesized speech as microphone input; playback remains independent of agent availability. */
  def setCaptureActive(recording: Boolean): Unit = {
    if recording && !captureActive.now() then stop()
    captureActive.set(recording)
  }
  private var generation = 0L
  private var cancel: () => Unit = () => ()
  private var timer = Option.empty[SetTimeoutHandle]

  /** Each mounted control owns its playback, even when the same message appears in several views. */
  def forCard(
      message: Signal[MessageSnapshot],
      pending: Signal[Boolean],
      conversation: Signal[String]
  ): MessageSpeech.Card = {
    val owner = new Object
    val target = useLocal.combineWith(local)
    val current = active.signal
      .combineWith(message, pending, conversation)
      .map { (current, row, provisional, chat) =>
        current.filter(r => r.owner == owner || (!provisional && r.reply.exists(_.matches(chat, row))))
      }
    val reading = current.map(_.isDefined).distinct
    val control = button(
      typ := "button",
      cls := "message-read",
      child.text <-- reading.map(if _ then "■ Stop" else "🔊 Read"),
      aria.label <-- reading.map(if _ then "Stop reading message" else "Read message aloud"),
      title <-- reading.combineWith(captureActive.signal, target).map {
        case (running, recording, (useLocal, settings)) =>
          if recording then "Finish or discard recording before reading aloud"
          else if running then "Stop reading this message"
          else if useLocal && settings.isEmpty then "Local voice unavailable"
          else if useLocal then "Read this text using the server’s local voice without saving audio"
          else if !playback.available then "Read aloud is not supported by this browser."
          else "Read this message using the browser's default voice"
      },
      disabled <-- message.combineWith(captureActive.signal, target, reading).map {
        case (row, recording, (useLocal, settings), running) =>
          !running && (recording || row.content.forall(_.trim.isEmpty) ||
            (if useLocal then settings.isEmpty else !playback.available))
      },
      onClick.compose(_.withCurrentValueOf(reading, message, target)) --> { case (_, running, row, (useLocal, _)) =>
        if running then stop()
        else if useLocal then
          startLocal(owner, Some(row.id), row.content.getOrElse(""), MessageText.formatTimestamp(row.timestamp))
        else
          row.content.foreach(text =>
            toggle(owner, MessageText.forSpeech(text), MessageText.formatTimestamp(row.timestamp))
          )
      },
      onUnmountCallback(_ => stop(owner))
    )
    MessageSpeech.Card(control, current)
  }

  private def startLocal(
      owner: AnyRef,
      message: Option[MessageId],
      text: String,
      caption: String,
      reply: Option[CompletedChatReply] = None
  ): Unit = for {
    client <- connection
    settings <- selected.now()
    if voices.now().contains(settings) && !captureActive.now()
  } {
    stop()
    val sameOwner = replay.now().exists(_.owner == owner)
    replay.set(Some(Replay(owner, caption, () => startLocal(owner, message, text, caption, reply))))
    val cache = localCache
      .filter(c =>
        (message.nonEmpty || sameOwner) && c.message == message && c.visibleText == text && c.voiceId == settings.voiceId
      )
      .getOrElse {
        localCache.foreach(_.clear())
        val next = new LocalSpeechCache(message, text, settings.voiceId)
        localCache = Some(next)
        next
      }
    val current = generation
    lazy val queue: LocalSpeechPlayback = new LocalSpeechPlayback(
      client,
      cache,
      clips =>
        if generation == current then {
          val sentence = cache(clips.clip - 1).sentence
          report(Reading(owner, caption, reply, clips, sentence, queue.move, queue.togglePause))
        },
      error =>
        if generation == current then {
          if error.isDefined || cache.size == 0 then dismiss() else stop()
          error.foreach(reason => notify(UiNotice(reason, "error")))
        }
    )
    cancel = () => queue.stop()
    queue.start()
  }

  private[webharness] def toggle(
      owner: AnyRef,
      text: String,
      caption: String = "Message",
      reply: Option[CompletedChatReply] = None
  ): Unit =
    if active.now().exists(_.owner == owner) || captureActive.now() || !playback.available then stop()
    else {
      val parts = MessageSpeech.segments(text).toVector
      if parts.isEmpty then dismiss()
      else {
        val read = new BrowserRead(owner, caption, reply, parts)
        replay.set(Some(Replay(owner, caption, () => read.play(0, paused = false))))
        read.play(0, paused = false)
      }
    }

  /** A browser utterance is one clip. Invalidate its callbacks on each move without clearing the sidebar or owner. */
  private final class BrowserRead(
      owner: AnyRef,
      caption: String,
      reply: Option[CompletedChatReply],
      parts: Vector[MessageSpeech.Segment]
  ) {
    def play(index: Int, paused: Boolean): Unit = {
      cancelPlayback()
      val current = generation
      val part = parts(index).text
      var clips = SpeechQueue.Progress(index + 1, parts.size, started = false, paused = paused)
      def report(): Unit =
        MessageSpeech.this.report(Reading(owner, caption, reply, clips, parts(index).sentence, move, togglePause))
      def move(delta: Int): Unit =
        if generation == current && parts.indices.contains(index + delta) then play(index + delta, clips.paused)
      def fail(message: String): Unit = if generation == current then {
        dismiss()
        MessageSpeech.this.notify(UiNotice(message, "error"))
      }
      def watchCompletion(): Unit = {
        timer.foreach(clearTimeout)
        timer = Some(setTimeout(completionTimeoutMillis(part)) {
          fail("Browser speech timed out. Click Read to try again.")
        })
      }
      def togglePause(): Unit = if generation == current then {
        if !clips.started && clips.paused then play(index, paused = false)
        else if clips.started then
          try {
            if clips.paused then playback.resume() else playback.pause()
            if generation == current then {
              clips = clips.copy(paused = !clips.paused)
              if clips.paused then {
                timer.foreach(clearTimeout)
                timer = None
              } else watchCompletion()
              report()
            }
          } catch { case NonFatal(_) => fail("Browser speech could not pause or resume.") }
      }
      report()
      if !paused then {
        timer = Some(setTimeout(startTimeoutMillis) {
          fail("Browser speech did not start. Focus this tab and click Read to try again.")
        })
        try {
          val handle = playback.speak(
            part,
            () =>
              if generation == current && !clips.started then {
                clips = clips.copy(started = true)
                watchCompletion()
                report()
              },
            () =>
              if generation == current then {
                if index + 1 < parts.size then move(1) else stop()
              },
            () => fail("Browser speech failed. Focus this tab and click Read to try again.")
          )
          // Some browser implementations can report failure synchronously inside speak.
          if generation == current then cancel = handle else handle()
        } catch {
          case NonFatal(_) => fail("Browser speech is unavailable. Click Read to try again.")
        }
      }
    }
  }

  private[webharness] def stop(owner: AnyRef): Unit =
    if replay.now().exists(_.owner == owner) then dismiss()

  private def dismiss(): Unit = {
    replay.set(None)
    stop()
  }

  def stop(): Unit = {
    mediaSession.clear()
    cancelPlayback()
    active.set(None)
  }

  private def cancelPlayback(): Unit = {
    generation += 1
    timer.foreach(clearTimeout)
    timer = None
    val previous = cancel
    cancel = () => ()
    try previous()
    catch { case NonFatal(_) => notify(UiNotice("The browser could not stop speech playback.", "error")) }
  }
}

private[webharness] object MessageSpeech {
  final case class Card(button: HtmlElement, current: Signal[Option[Reading]])
  final case class Sentence(texts: Vector[String], index: Int)
  // Keep clip identity for the local audio cache, even when two clips contain identical text.
  final class Segment(val text: String, val sentence: Sentence)

  /** Use the same boundaries as playback, but keep a whole sentence highlighted across length limits and retries. */
  def segments(text: String): Iterator[Segment] = {
    def split(source: String, limit: Int): Iterator[String] = Iterator.unfold(Option(0)) { offset =>
      offset.flatMap(i => SpeechSegments.next(source, i, limit)).map(s => (s.text, s.nextOffset))
    }
    val sentences = split(text, Int.MaxValue).toVector
    sentences.iterator.zipWithIndex.flatMap { (text, index) =>
      val sentence = Sentence(sentences, index)
      split(text, SpeechSegments.DefaultMaxCodePoints).map(new Segment(_, sentence))
    }
  }

  final case class Reading(
      owner: AnyRef,
      caption: String,
      reply: Option[CompletedChatReply],
      clips: SpeechQueue.Progress,
      sentence: Sentence,
      move: Int => Unit,
      togglePause: () => Unit
  ) {
    def started: Boolean = clips.started
    def status: String = clips.downloaded match {
      case _ if clips.blocked  => s"Ready · $caption"
      case _ if clips.paused   => s"Paused ${clips.clip} of ${clips.total}"
      case Some(_) if !started => s"Preparing ${clips.clip}"
      case Some(downloaded)    =>
        val preparing = if clips.loading then s"\nPreparing ${downloaded + 1}" else ""
        s"Reading ${clips.clip} of $downloaded (${clips.total})$preparing"
      case None =>
        val state = if started then "Reading" else "Preparing"
        if clips.total == 1 then s"$state · $caption" else s"$state ${clips.clip} of ${clips.total}"
    }

    def description: String = s"$caption · Clip ${clips.clip} of ${clips.total}"
  }

  private val autoReadKey = "yallmo.chat.autoRead"

  def browserAutoRead: Boolean =
    try org.scalajs.dom.window.localStorage.getItem(autoReadKey) == "true"
    catch { case NonFatal(_) => false }

  def saveBrowserAutoRead(enabled: Boolean): Unit =
    org.scalajs.dom.window.localStorage.setItem(autoReadKey, enabled.toString)

  /** A cancellable retained utterance; callbacks describe browser events, not proof of audible sound. */
  trait Playback {
    def available: Boolean
    def pause(): Unit
    def resume(): Unit
    def speak(text: String, started: () => Unit, ended: () => Unit, failed: () => Unit): () => Unit
  }

  // scalajs-dom does not expose these speech APIs; keep native interop at this boundary.
  @js.native
  @JSGlobal("SpeechSynthesisUtterance")
  private class Utterance(@scala.annotation.unused text: String) extends js.Object {
    var onstart: js.Function1[js.Any, Unit] = js.native
    var onend: js.Function1[js.Any, Unit] = js.native
    var onerror: js.Function1[js.Any, Unit] = js.native
  }

  @js.native
  private trait Synthesis extends js.Object {
    def cancel(): Unit = js.native
    def pause(): Unit = js.native
    def resume(): Unit = js.native
    val paused: js.UndefOr[Boolean] = js.native
    def speak(utterance: Utterance): Unit = js.native
  }

  def browserPlayback: Playback = new Playback {
    private def synthesis = js.Dynamic.global.speechSynthesis.asInstanceOf[Synthesis]
    def pause(): Unit = synthesis.pause()
    def resume(): Unit = synthesis.resume()
    def available: Boolean =
      js.typeOf(js.Dynamic.global.speechSynthesis) != "undefined" &&
        js.typeOf(js.Dynamic.global.SpeechSynthesisUtterance) == "function"

    def speak(text: String, started: () => Unit, ended: () => Unit, failed: () => Unit): () => Unit = {
      synthesis.cancel()
      val utterance = new Utterance(text)
      utterance.onstart = _ => started()
      utterance.onend = _ => ended()
      utterance.onerror = _ => failed()
      // This closure retains the utterance until completion/cancellation and detaches before cancel events.
      val cancel = () => {
        utterance.onstart = null
        utterance.onend = null
        utterance.onerror = null
        synthesis.cancel()
        // cancel() clears utterances, but does not reset the browser's global pause state.
        if synthesis.paused.contains(true) then synthesis.resume()
      }
      try synthesis.speak(utterance)
      catch {
        case NonFatal(error) => cancel(); throw error
      }
      cancel
    }
  }
}
