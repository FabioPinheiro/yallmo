package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.UserId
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
    saveAutoRead: Boolean => Unit = _ => ()
) {
  import MessageSpeech.Reading
  private[webharness] val active = Var(Option.empty[Reading])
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
    stop()
    connection = None
    voices.set(Nil)
    autoReadEnabled.set(selected.now().isEmpty && browserAutoRead)
  }

  private def optionId(settings: SpeechSettings): String =
    s"local-${settings.voiceId}"

  private def selectVoice(id: String): Unit = {
    val next = if id == "browser" then Some(None) else voices.now().find(s => optionId(s) == id).map(Some(_))
    next.filter(_ != selected.now()).foreach { choice =>
      stop()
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
    if !next then stop()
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
    val playButton = button(
      typ := "button",
      "Play",
      hidden <-- active.signal.map(_.flatMap(_.resume).isEmpty),
      onClick --> (_ => active.now().flatMap(_.resume).foreach(_()))
    )
    val stopButton = button(
      typ := "button",
      "Stop",
      aria.label := "Stop reading aloud",
      onClick --> (_ => stop())
    )
    sectionTag(
      cls := "settings-section read-aloud",
      h2("Read aloud"),
      voice,
      autoRead,
      div(
        cls := "read-aloud-status",
        active.signal --> { current =>
          val focused = dom.document.activeElement
          if (current.isEmpty && focused == stopButton.ref) ||
            (current.flatMap(_.resume).isEmpty && focused == playButton.ref)
          then if autoRead.ref.disabled then voice.ref.focus() else autoRead.ref.focus()
        },
        hidden <-- active.signal.map(_.isEmpty),
        span(
          child.text <-- active.signal.map(_.fold("")(_.status)).distinct,
          title <-- active.signal.map(_.fold("")(_.description))
        ),
        playButton,
        stopButton
      )
    )
  }

  /** Call only for a new successful submission in the visible, active chat, never from transcript rendering. */
  def readReply(reply: CompletedChatReply): Unit =
    if autoReadEnabled.now() && !captureActive.now() && reply.text.trim.nonEmpty then
      if selected.now().nonEmpty then startLocal(new Object, reply.text, "New reply", Some(reply))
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
  def buttonFor(
      message: Signal[MessageSnapshot],
      pending: Signal[Boolean],
      conversation: Signal[String]
  ): HtmlElement = {
    val owner = new Object
    val target = useLocal.combineWith(local)
    val reading = active.signal
      .combineWith(message, pending, conversation)
      .map { (current, row, provisional, chat) =>
        current.exists(r => r.owner == owner || (!provisional && r.reply.exists(_.matches(chat, row))))
      }
      .distinct
    button(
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
        else if useLocal then startLocal(owner, row.content.getOrElse(""), MessageText.formatTimestamp(row.timestamp))
        else
          row.content.foreach(text =>
            toggle(owner, MessageText.forSpeech(text), MessageText.formatTimestamp(row.timestamp))
          )
      },
      onUnmountCallback(_ => stop(owner))
    )
  }

  private def startLocal(
      owner: AnyRef,
      text: String,
      caption: String,
      reply: Option[CompletedChatReply] = None
  ): Unit = for {
    client <- connection
    settings <- selected.now()
    if voices.now().contains(settings) && !captureActive.now()
  } {
    stop()
    val current = generation
    val queue = new LocalSpeechPlayback(
      client,
      settings,
      text,
      (clips, resume) =>
        if generation == current then
          active.set(Some(Reading(owner, caption, reply, clips.started, resume, Some(clips)))),
      error =>
        if generation == current then {
          stop()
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
    if active.now().exists(_.owner == owner) then stop()
    else {
      stop()
      if !captureActive.now() && playback.available && text.trim.nonEmpty then {
        val current = generation
        val reading = Reading(owner, caption, reply, started = false)
        active.set(Some(reading))
        def finish(error: Option[String]): Unit =
          if generation == current then {
            stop()
            error.foreach(message => notify(UiNotice(message, "error")))
          }
        timer = Some(setTimeout(startTimeoutMillis) {
          finish(Some("Browser speech did not start. Focus this tab and click Read to try again."))
        })
        try {
          val handle = playback.speak(
            text,
            () =>
              if generation == current && active.now().contains(reading) then {
                active.set(Some(reading.copy(started = true)))
                timer.foreach(clearTimeout)
                timer = Some(setTimeout(completionTimeoutMillis(text)) {
                  finish(Some("Browser speech timed out. Click Read to try again."))
                })
              },
            () => finish(None),
            () => finish(Some("Browser speech failed. Focus this tab and click Read to try again."))
          )
          // Some browser implementations can report failure synchronously inside speak.
          if generation == current then cancel = handle else handle()
        } catch {
          case NonFatal(_) => finish(Some("Browser speech is unavailable. Click Read to try again."))
        }
      }
    }

  private[webharness] def stop(owner: AnyRef): Unit =
    if active.now().exists(_.owner == owner) then stop()

  def stop(): Unit = {
    generation += 1
    timer.foreach(clearTimeout)
    timer = None
    val previous = cancel
    cancel = () => ()
    active.set(None)
    try previous()
    catch { case NonFatal(_) => notify(UiNotice("The browser could not stop speech playback.", "error")) }
  }
}

private[webharness] object MessageSpeech {
  final case class Reading(
      owner: AnyRef,
      caption: String,
      reply: Option[CompletedChatReply],
      started: Boolean,
      resume: Option[() => Unit] = None,
      clips: Option[SpeechQueue.Progress] = None
  ) {
    def status: String = clips match {
      case _ if resume.nonEmpty => s"Ready · $caption"
      case Some(p) if !started  => s"Preparing ${p.clip}"
      case Some(p)              =>
        val preparing = if p.loading then s"\nPreparing ${p.downloaded + 1}" else ""
        s"Reading ${p.clip} of ${p.downloaded} (${p.total})$preparing"
      case None => (if started then "Reading" else "Preparing") + " · " + caption
    }

    def description: String =
      clips.fold(caption)(p => s"$caption · Clip ${p.clip} · ${p.downloaded} of ${p.total} clips downloaded")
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
    def speak(utterance: Utterance): Unit = js.native
  }

  def browserPlayback: Playback = new Playback {
    def available: Boolean =
      js.typeOf(js.Dynamic.global.speechSynthesis) != "undefined" &&
        js.typeOf(js.Dynamic.global.SpeechSynthesisUtterance) == "function"

    def speak(text: String, started: () => Unit, ended: () => Unit, failed: () => Unit): () => Unit = {
      val synthesis = js.Dynamic.global.speechSynthesis.asInstanceOf[Synthesis]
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
      }
      try synthesis.speak(utterance)
      catch {
        case NonFatal(error) => cancel(); throw error
      }
      cancel
    }
  }
}
