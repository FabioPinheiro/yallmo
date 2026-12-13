package fmgp.yallmo.fabiopinheiro.web

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.{AssistantPhase, MessageId}
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.SessionState
import java.util.UUID
import org.scalajs.dom
import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js
import scala.util.{Failure, Success}

/** Agent-first portfolio with a live, validated connection gating the composer. History remains backend-owned. */
object App {
  private case class Entry(id: String, author: String, text: String)
  private enum Connection {
    case Connecting, Connected
    case Disconnected(reason: String)
  }

  def main(args: Array[String]): Unit = {
    val _ = args
    val draft = Var("")
    val history = Var(Vector.empty[Entry])
    val sending = Var(false)
    val notice = Var("")
    val blocked = Var(true)
    val connection = Var[Connection](Connection.Connecting)
    val canEdit =
      connection.signal.combineWith(blocked.signal).map((state, paused) => state == Connection.Connected && !paused)
    var active = Option.empty[PortfolioConversation]
    var mounted = false
    var generation = 0
    var session = Option.empty[SessionState]
    val existing = dom.window.location.hash.stripPrefix("#conversation=")
    val sessionId = if existing.isEmpty then Right(SessionId.unsafe(s"portfolio-${UUID.randomUUID()}"))
    else SessionId.from(existing)

    def accept(saved: SavedConversation): Unit = {
      session = Some(saved.state)
      // Keep the full saved head for continuation, but show only the visitor-facing conversation.
      // Skill/tool results and assistant lookup commentary are background context, not chat bubbles.
      history.set(saved.messages.collect {
        case message
            if message.role == "user" ||
              (message.role == "assistant" && !message.phase.contains(AssistantPhase.Commentary)) =>
          Entry(
            MessageId.value(message.id),
            if message.role == "user" then "You" else message.agentId.toString,
            message.content.getOrElse("")
          )
      })
      blocked.set(false)
      notice.set(
        saved.failure.fold("Assistant replied.")(message => s"Turn failed: $message Saved history has been loaded.")
      )
    }

    def run(restore: Boolean, text: String = ""): Unit = active.foreach { client =>
      val current = generation
      sending.set(true)
      val operation = if restore then client.restore() else client.submit(text, session)
      operation.onComplete {
        case result if mounted && current == generation =>
          sending.set(false)
          result match {
            case Success(saved) =>
              accept(saved)
              if restore then notice.set("Conversation restored. Continue the conversation.")
            case Failure(error) =>
              blocked.set(true)
              notice.set(
                s"${error.getMessage} Sending is paused; retry the connection to read saved history. Nothing was retried automatically."
              )
          }
        case _ => ()
      }
    }

    def connectBackend(): Unit = {
      if connection.now() == Connection.Connecting && active.nonEmpty then return
      generation += 1
      val current = generation
      // Retire old callbacks before closing their resources.
      active.foreach(_.close())
      active = None
      blocked.set(true)
      connection.set(Connection.Connecting)
      notice.set("")
      sessionId match {
        case Left(_) =>
          connection.set(
            Connection.Disconnected("Invalid conversation URL. Remove the fragment and reload to start fresh.")
          )
          notice.set("Messaging is locked because the conversation URL is invalid.")
        case Right(_) if !dom.window.navigator.onLine =>
          connection.set(Connection.Disconnected("Your browser is offline. Reconnect to the network, then retry."))
          notice.set("")
        case Right(id) =>
          val client = new PortfolioConversation(
            id,
            error => {
              if mounted && current == generation then {
                connection.set(Connection.Disconnected(Option(error.getMessage).getOrElse("Connection failed.")))
                blocked.set(true)
                if !sending.now() then notice.set("")
              }
            }
          )
          active = Some(client)
          client.open().onComplete {
            case Success(_) if mounted && current == generation && client.isConnected =>
              connection.set(Connection.Connected)
              if dom.window.location.hash.startsWith("#conversation=") then {
                notice.set("Restoring conversation…")
                run(restore = true)
              } else {
                blocked.set(false)
                notice.set("Connected. Ask about Fábio’s work.")
              }
            case Failure(_) => () // The connection's failure callback owns the disconnected state.
            case _          => ()
          }
      }
    }

    def sendMessage(): Unit = {
      val text = draft.now().trim
      if !sending.now() && !blocked.now() && connection.now() == Connection.Connected then {
        if text.isEmpty then notice.set("Write a message before sending.")
        else {
          sessionId.foreach { id =>
            // Save before sending so even a lost first reply can be inspected after reconnect/reload.
            dom.window.history.replaceState(null, "", s"#conversation=${id.value}")
          }
          history.update(_ :+ Entry("pending", "You (unconfirmed)", text))
          draft.set("")
          notice.set("Waiting for a reply…")
          run(restore = false, text = text)
        }
      }
    }

    val offline: js.Function1[dom.Event, Unit] = _ => {
      if mounted then {
        active.foreach(_.close())
        connection.set(Connection.Disconnected("Your browser is offline. Reconnect to the network, then retry."))
        blocked.set(true)
        notice.set("")
      }
    }

    renderOnDomContentLoaded(
      dom.document.getElementById("app"),
      PortfolioPage.render(
        mainTag(
          cls := "chat",
          headerTag(
            cls := "chat-header",
            div(
              cls := "agent-identity",
              span(cls := "agent-mark", aria.hidden := true, "✳"),
              div(
                p(cls := "agent-title", "Portfolio agent"),
                p(cls := "subtitle", "Fábio Pinheiro · Conversational portfolio")
              )
            ),
            span(
              cls <-- connection.signal.map {
                case Connection.Connected => "agent-badge connected"
                case _                    => "agent-badge"
              },
              child.text <-- connection.signal.map {
                case Connection.Connecting      => "Connecting…"
                case Connection.Connected       => "Connected"
                case Connection.Disconnected(_) => "Not connected"
              }
            )
          ),
          div(
            cls := "conversation",
            role := "log",
            aria.label := "Conversation history",
            aria.live := "polite",
            aria.relevant := "additions",
            tabIndex := 0,
            child.maybe <-- history.signal.map(entries =>
              Option.when(entries.isEmpty)(PortfolioPage.welcome(canEdit) { question =>
                if connection.now() == Connection.Connected && !blocked.now() then {
                  draft.set(question)
                  Option(dom.document.getElementById("message")).foreach(_.asInstanceOf[dom.HTMLElement].focus())
                }
              })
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
            cls := "composer-form",
            onSubmit.preventDefault --> { _ =>
              connection.now() match {
                case Connection.Disconnected(_) => connectBackend()
                case Connection.Connected       => sendMessage()
                case Connection.Connecting      => ()
              }
            },
            p(
              idAttr := "connection-status",
              cls := "visually-hidden",
              aria.live := "polite",
              child.text <-- connection.signal.map {
                case Connection.Connecting      => "Connecting to the backend…"
                case Connection.Connected       => s"Backend ${PortfolioBackend.origin} connected."
                case Connection.Disconnected(_) => s"Backend ${PortfolioBackend.origin} not connected."
              }
            ),
            label(forId := "message", "Message"),
            div(
              cls <-- canEdit.map(enabled => if enabled then "composer" else "composer locked"),
              input(
                idAttr := "message",
                nameAttr := "message",
                typ := "text",
                disabled <-- canEdit.map(!_),
                placeholder <-- canEdit.map(enabled =>
                  if enabled then "What would you like to ask?…"
                  else s"Backend ${PortfolioBackend.origin} not connected."
                ),
                autoComplete := "off",
                aria.describedBy := "connection-status chat-status",
                value <-- draft.signal,
                onInput.mapToValue --> draft.writer
              ),
              button(
                idAttr := "connection-action",
                typ := "submit",
                disabled <-- connection.signal
                  .combineWith(sending.signal, blocked.signal)
                  .map((state, busy, paused) =>
                    busy || state == Connection.Connecting || (state == Connection.Connected && paused)
                  ),
                child.text <-- connection.signal.map {
                  case Connection.Connecting      => "Connecting…"
                  case Connection.Connected       => "Send"
                  case Connection.Disconnected(_) => "Retry connection"
                }
              )
            )
          ),
          p(idAttr := "chat-status", cls := "status", role := "status", child.text <-- notice.signal),
          onMountCallback { _ =>
            mounted = true
            dom.window.addEventListener("offline", offline)
            connectBackend()
          },
          onUnmountCallback { _ =>
            mounted = false
            dom.window.removeEventListener("offline", offline)
            active.foreach(_.close())
            active = None
          }
        )
      )
    )
  }

}
