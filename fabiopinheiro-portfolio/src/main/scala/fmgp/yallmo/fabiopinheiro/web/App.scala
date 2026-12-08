package fmgp.yallmo.fabiopinheiro.web

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.SessionState
import java.util.UUID
import org.scalajs.dom
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

/** Session-backed chat: the backend owns ancestry and context; the URL retains the session across reloads. */
object App {
  private case class Entry(id: String, author: String, text: String)

  def main(args: Array[String]): Unit = {
    val _ = args
    val draft = Var("")
    val history = Var(Vector.empty[Entry])
    val sending = Var(false)
    val notice = Var("Send a message to Echo.")
    val blocked = Var(false)
    var active = Option.empty[PortfolioConversation]
    var mounted = false
    var session = Option.empty[SessionState]
    val existing = dom.window.location.hash.stripPrefix("#conversation=")
    val sessionId = if existing.isEmpty then Right(SessionId.unsafe(s"portfolio-${UUID.randomUUID()}"))
    else SessionId.from(existing)

    def accept(saved: SavedConversation): Unit = {
      session = Some(saved.state)
      history.set(saved.messages.map { message =>
        Entry(
          MessageId.value(message.id),
          if message.role == "user" then "You" else if message.agentId.toString == "Echo" then "Echo" else message.role,
          message.content.getOrElse("")
        )
      })
      notice.set(
        saved.failure.fold("Echo replied.")(message => s"Turn failed: $message Saved history has been loaded.")
      )
    }

    def run(restore: Boolean, text: String = ""): Unit = sessionId match {
      case Left(_) =>
        blocked.set(true)
        notice.set("Invalid conversation URL. Remove the fragment to start a new conversation.")
      case Right(id) =>
        val connection = new PortfolioConversation(id)
        active = Some(connection)
        sending.set(true)
        val operation = if restore then connection.restore() else connection.submit(text, session)
        operation.onComplete {
          case result if mounted =>
            active = None
            sending.set(false)
            result match {
              case Success(saved) =>
                accept(saved)
                if restore then notice.set("Conversation restored. Continue with Echo.")
              case Failure(error) =>
                blocked.set(true)
                notice.set(
                  s"${error.getMessage} Sending is paused; reload to read saved history. Nothing was retried automatically."
                )
            }
          case _ => ()
        }
    }

    def sendMessage(): Unit = {
      val text = draft.now().trim
      if !sending.now() && !blocked.now() then {
        if text.isEmpty then notice.set("Write a message before sending.")
        else {
          sessionId.foreach { id =>
            // Save before sending so even a lost first reply can be inspected after reload.
            dom.window.history.replaceState(null, "", s"#conversation=${id.value}")
          }
          history.update(_ :+ Entry("pending", "You (unconfirmed)", text))
          draft.set("")
          notice.set("Waiting for Echo…")
          run(restore = false, text = text)
        }
      }
    }

    renderOnDomContentLoaded(
      dom.document.getElementById("app"),
      mainTag(
        cls := "chat",
        headerTag(h1("Fábio Pinheiro"), p(cls := "subtitle", "Chat with Echo")),
        div(
          cls := "conversation",
          role := "log",
          aria.label := "Conversation history",
          aria.live := "polite",
          aria.relevant := "additions",
          tabIndex := 0,
          child.maybe <-- history.signal.map(entries =>
            Option.when(entries.isEmpty)(p(cls := "empty", "Your conversation will appear here."))
          ),
          children <-- history.signal.split(_.id) { (_, entry, _) =>
            div(
              cls := (if entry.author.startsWith("You") then "message sent" else "message received"),
              span(cls := "author", entry.author),
              p(entry.text),
              onMountCallback(ctx => ctx.thisNode.ref.scrollIntoView(false))
            )
          }
        ),
        form(
          onSubmit.preventDefault --> { _ => sendMessage() },
          label(forId := "message", "Message"),
          div(
            cls := "composer",
            input(
              idAttr := "message",
              nameAttr := "message",
              typ := "text",
              placeholder := "Type a message…",
              autoComplete := "off",
              aria.describedBy := "chat-status",
              value <-- draft.signal,
              onInput.mapToValue --> draft.writer
            ),
            button(
              typ := "submit",
              disabled <-- sending.signal.combineWith(blocked.signal).map((busy, paused) => busy || paused),
              "Send"
            )
          )
        ),
        p(idAttr := "chat-status", cls := "status", role := "status", child.text <-- notice.signal),
        onMountCallback { _ =>
          mounted = true
          if existing.nonEmpty then {
            notice.set("Restoring conversation…")
            run(restore = true)
          }
        },
        onUnmountCallback { _ =>
          mounted = false
          active.foreach(_.close())
          active = None
        }
      )
    )
  }
}
