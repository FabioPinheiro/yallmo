package fmgp.yallmo.fabiopinheiro.web

import fmgp.yallmo.model.{MessageId, UserId}
import fmgp.yallmo.orchestration.{AgentTask, SessionId}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import org.scalajs.dom
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.scalajs.js
import scala.scalajs.js.timers.{SetTimeoutHandle, clearTimeout, setTimeout}
import scala.util.{Success, Failure, Try}
import zio.json.*
import zio.json.ast.Json

/** Complete confirmed transcript at a captured session head; errors never masquerade as saved messages. */
private[web] final case class SavedConversation(
    state: SessionState,
    messages: Vector[MessageSnapshot],
    failure: Option[String] = None
)

/** The fixed backend is reached through same-origin routes. Vite proxies local development to the HTTPS domain;
  * production must expose equivalent routes on the site's origin. Never send browser cookies across origins.
  */
private[web] object PortfolioBackend {
  val origin = "https://yallmo.fabiopinheiro.com"
  val sessionPath = "/auth/session"
  val loginPath = "/auth/login"
  def rpc: String = {
    val scheme = if dom.window.location.protocol == "https:" then "wss:" else "ws:"
    s"$scheme//${dom.window.location.host}/rpc"
  }
}

/** One authenticated connection for the mounted chat. Readiness requires a validated RPC handshake; session history
  * remains backend-owned. Failed connections require an explicit reconnect and never replay authoring requests.
  */
private[web] final class PortfolioConversation(id: SessionId, disconnected: Throwable => Unit)(using ExecutionContext) {
  private val abort = new dom.AbortController()
  private val opened = Promise[Unit]()
  private val initialized = Promise[Initialize.Result]()
  private var completed = Option.empty[Promise[SavedConversation]]
  private var started = false
  private var socket = Option.empty[dom.WebSocket]
  private var pending = Option.empty[(String, Promise[Json])]
  private var timer = Option.empty[SetTimeoutHandle]
  private var retired = false
  private var sequence = 0

  def restore(): Future[SavedConversation] = exchange { _ =>
    request[SessionsState.Params, SessionState](SessionsState.method, SessionsState.Params(id)).flatMap(readHistory(_))
  }

  /** New allocates only on first Send; Existing checks the last confirmed head before appending. */
  def submit(prompt: String, previous: Option[SessionState]): Future[SavedConversation] = exchange { info =>
    val actor = info.identity.websiteAgent.getOrElse(throw new RuntimeException("Website actor is unavailable."))
    val recipient =
      info.defaultAgentId.getOrElse(throw new RuntimeException("The portfolio account has no default agent."))
    val params = TurnSubmit.Params(
      previous.fold[TurnSubmit.Target](TurnSubmit.Target.New(Some(id)))(_ => TurnSubmit.Target.Existing(id)),
      recipient,
      AgentTask(prompt),
      actor,
      expectedHead = previous.flatMap(_.head)
    )
    request[TurnSubmit.Params, Json](TurnSubmit.method, params).flatMap(expandTerminal).flatMap { value =>
      decodeAs[TurnOutcome](value).flatMap {
        case TurnOutcome.Succeeded(state, _)           => readHistory(state)
        case TurnOutcome.Failed(_, Some(state), error) => readHistory(state, Some(error.message))
        case TurnOutcome.Failed(_, None, error) => Future.failed(new RuntimeException(s"Turn failed: ${error.message}"))
      }
    }
  }

  def close(): Unit = terminate(new RuntimeException("Conversation connection closed."))

  def isConnected: Boolean = !retired && initialized.isCompleted && socket.exists(_.readyState == dom.WebSocket.OPEN)

  /** Authenticate and validate the live socket without creating a session or submitting a message. */
  def open(): Future[Unit] = {
    if retired then return Future.failed(new RuntimeException("Backend connection is closed."))
    if started then return initialized.future.map(_ => ())
    started = true
    timer = Some(setTimeout(15000) {
      terminate(new RuntimeException("Backend connection timed out. Check network access and try again."))
    })
    val options = new dom.RequestInit {
      method = dom.HttpMethod.POST
      credentials = dom.RequestCredentials.`same-origin`
      headers = js.Dictionary("Content-Type" -> "application/json", "X-Yallmo-CSRF" -> "1")
      body = Map("username" -> "fabiopinheiro_portfolio", "password" -> "nopassword").toJson
      signal = abort.signal
    }
    val sessionOptions = new dom.RequestInit {
      credentials = dom.RequestCredentials.`same-origin`
      signal = abort.signal
    }
    def isPortfolio(text: String): Boolean =
      text.fromJson[Map[String, String]].toOption.flatMap(_.get("username")).contains("fabiopinheiro_portfolio")
    // Reuse the cookie rather than re-login on every turn/refresh (login is rate-limited and revokes older cookies).
    val authenticated = dom
      .fetch(PortfolioBackend.sessionPath, sessionOptions)
      .toFuture
      .flatMap { response =>
        if response.ok then response.text().toFuture.map(isPortfolio)
        else if response.status == 401 then Future.successful(false)
        else Future.failed(new RuntimeException("Unable to check login session. Reload to try again."))
      }
      .flatMap { valid =>
        if valid then Future.unit
        else
          dom.fetch(PortfolioBackend.loginPath, options).toFuture.flatMap { response =>
            if !response.ok then
              Future.failed(new RuntimeException("Sign in failed. Check the portfolio account and reload."))
            else
              response.text().toFuture.map { text =>
                if !isPortfolio(text) then throw new RuntimeException("Unexpected login identity.")
              }
          }
      }
    val operation = authenticated
      .flatMap { _ =>
        connect()
      }
      .flatMap { _ =>
        request[Initialize.Params, Initialize.Result](Initialize.method, Initialize.Params("fabiopinheiro-portfolio"))
      }
      .flatMap { info =>
        if info.identity.id != UserId("fabiopinheiro_portfolio") || info.identity.websiteAgent.isEmpty ||
          !Set(TurnSubmit.method, SessionsState.method, MessagesAncestors.method, MessagesRead.method).subsetOf(
            info.methods.toSet
          ) ||
          !info.defaultAgentId.exists(recipient => info.configuredAgentIds.exists(_.contains(recipient)))
        then
          Future.failed(
            new RuntimeException(
              "The server must authenticate the portfolio website actor and provide a configured defaultAgentId and conversation methods."
            )
          )
        else Future.successful(info)
      }
    operation.onComplete {
      case Success(info) if !retired =>
        clearDeadline()
        val _ = initialized.trySuccess(info)
      case Failure(error) => terminate(error)
      case _              => ()
    }
    initialized.future.map(_ => ())
  }

  private def exchange(work: Initialize.Result => Future[SavedConversation]): Future[SavedConversation] = {
    if retired || !initialized.isCompleted then return Future.failed(new RuntimeException("Backend is not connected."))
    if completed.nonEmpty then
      return Future.failed(new RuntimeException("A conversation request is already in progress."))
    val result = Promise[SavedConversation]()
    completed = Some(result)
    // Includes history hydration. Unknown execution must be reconciled, never replayed.
    timer = Some(setTimeout(30000) {
      terminate(
        new RuntimeException(
          "Conversation request timed out. Work may already be saved. Reconnect to read history; nothing was retried."
        )
      )
    })
    initialized.future.flatMap(work).onComplete {
      case Success(saved) if !retired =>
        clearDeadline()
        completed = None
        val _ = result.trySuccess(saved)
      case Failure(error) => terminate(error)
      case _              => ()
    }
    result.future
  }

  private def connect(): Future[Unit] = {
    if retired then return Future.failed(new RuntimeException("Conversation connection retired."))
    val ws = new dom.WebSocket(PortfolioBackend.rpc)
    socket = Some(ws)
    ws.onopen = _ => { val _ = opened.trySuccess(()) }
    ws.onmessage = event => {
      val parsed = for {
        text <- Try(event.data.asInstanceOf[String]).toEither.left.map(_ => "Invalid RPC response")
        _ <- Either.cond(text.length <= 1024 * 1024, (), "RPC response too large")
        json <- JsonRpc.parseDocument(text)
        fields <- json match {
          case Json.Obj(values) if values.size == values.toMap.size => Right(values.toMap)
          case _                                                    => Left("Invalid RPC response")
        }
        current <- pending.toRight("Unexpected RPC response")
        _ <- Either.cond(
          fields
            .get("jsonrpc")
            .contains(Json.Str(JsonRpc.Version)) && fields.get("id").contains(Json.Str(current._1)) &&
            (fields.keySet == Set("jsonrpc", "id", "result") || fields.keySet == Set("jsonrpc", "id", "error")),
          (),
          "Invalid or uncorrelated RPC response"
        )
      } yield (fields, current._2)
      parsed match {
        case Left(error)              => terminate(new RuntimeException(error))
        case Right((fields, promise)) =>
          pending = None
          fields.get("result") match {
            case Some(value) => val _ = promise.trySuccess(value)
            case None        =>
              val _ = promise.tryFailure(
                new RuntimeException(
                  "RPC request rejected. The session may have changed; reload its saved history before sending again."
                )
              )
          }
      }
    }
    ws.onerror = _ => terminate(new RuntimeException("RPC connection failed. Reload to read saved history."))
    ws.onclose = _ =>
      terminate(
        new RuntimeException("RPC connection closed before completion. Work may be saved; reload. Nothing was retried.")
      )
    opened.future
  }

  private def request[P: JsonCodec, A: JsonDecoder](method: String, params: P): Future[A] = {
    if retired then return Future.failed(new RuntimeException("Conversation connection retired."))
    sequence += 1
    val key = s"request-$sequence"
    val promise = Promise[Json]()
    pending = Some(key -> promise)
    Try(socket.get.send(JsonRpc.Request(Json.Str(key), method, params).toJson)) match {
      case Failure(_) =>
        terminate(new RuntimeException("Unable to send RPC request. Reload saved history before continuing."))
      case Success(_) => ()
    }
    promise.future.flatMap(decodeAs[A])
  }

  private def decodeAs[A: JsonDecoder](value: Json): Future[A] =
    value.as[A].fold(_ => Future.failed(new RuntimeException("Invalid server result.")), Future.successful)

  private def expandTerminal(value: Json): Future[Json] = value.as[RpcContinuation] match {
    case Left(_)          => Future.successful(value)
    case Right(reference) =>
      val body = new StringBuilder
      def next(total: Option[Int]): Future[Json] =
        request[EventsRead.Params, EventsRead.Result](
          EventsRead.method,
          EventsRead.Params(reference.continuation, body.length)
        ).flatMap { page =>
          if page.offset != body.length || total.exists(_ != page.total) || page.total > 32 * 1024 * 1024 ||
            !MessagesRead.valid(page.offset, page.text, page.total, page.eof)
          then Future.failed(new RuntimeException("Invalid terminal continuation."))
          else {
            body.append(page.text)
            if page.eof then
              body.toString
                .fromJson[Json]
                .fold(_ => Future.failed(new RuntimeException("Invalid terminal JSON.")), Future.successful)
            else next(Some(page.total))
          }
        }
      next(None)
  }

  private def readHistory(state: SessionState, failure: Option[String] = None): Future[SavedConversation] = {
    if state.id != id then return Future.failed(new RuntimeException("Unexpected conversation session."))
    def ancestors(
        head: MessageId,
        collected: Vector[MessageSnapshot],
        seen: Set[MessageId]
    ): Future[Vector[MessageSnapshot]] =
      request[MessagesAncestors.Params, MessagesAncestors.Result](
        MessagesAncestors.method,
        MessagesAncestors.Params(head)
      ).flatMap { page =>
        val messages = page.messages.toVector
        if messages.isEmpty || messages.last.id != head || messages.size > MessagesAncestors.MaxMessages ||
          messages.map(_.id).distinct.size != messages.size || messages.exists(m => seen.contains(m.id)) ||
          !messages.sliding(2).forall(p => p.size < 2 || p.last.parentId.contains(p.head.id)) ||
          page.next != messages.head.parentId || messages.size + collected.size > 10000
        then Future.failed(new RuntimeException("Invalid or oversized conversation ancestry."))
        else {
          val all = messages ++ collected
          page.next.fold(Future.successful(all))(next => ancestors(next, all, seen ++ messages.map(_.id)))
        }
      }
    def hydrate(message: MessageSnapshot): Future[MessageSnapshot] = message.content match {
      case Some(_) => Future.successful(message)
      case None    =>
        val body = new StringBuilder
        def next(total: Option[Int]): Future[MessageSnapshot] =
          request[MessagesRead.Params, MessagesRead.Result](
            MessagesRead.method,
            MessagesRead.Params(message.id, body.length)
          ).flatMap { page =>
            if page.header != message || page.offset != body.length || total.exists(_ != page.total) ||
              page.total > 32 * 1024 * 1024 || !MessagesRead.valid(page.offset, page.text, page.total, page.eof)
            then Future.failed(new RuntimeException("Invalid message content chunk."))
            else {
              body.append(page.text)
              if page.eof then Future.successful(message.copy(content = Some(body.toString)))
              else next(Some(page.total))
            }
          }
        next(None)
    }
    state.head.fold(Future.successful(Vector.empty[MessageSnapshot]))(ancestors(_, Vector.empty, Set.empty)).flatMap {
      headers =>
        if headers.size.toLong != state.messageCount then
          Future.failed(new RuntimeException("Conversation history is incomplete."))
        else
          headers
            .foldLeft(Future.successful(Vector.empty[MessageSnapshot])) { (previous, message) =>
              for { all <- previous; complete <- hydrate(message) } yield all :+ complete
            }
            .map(messages => SavedConversation(state, messages, failure))
    }
  }

  private def clearDeadline(): Unit = {
    timer.foreach(clearTimeout)
    timer = None
  }

  private def terminate(error: Throwable): Unit = {
    if !retired then {
      retired = true
      completed.foreach { promise =>
        val _ = promise.tryFailure(error)
      }
      completed = None
      val _ = initialized.tryFailure(error)
      val _ = opened.tryFailure(error)
      pending.foreach { case (_, promise) => val _ = promise.tryFailure(error) }
      pending = None
      clearDeadline()
      abort.abort()
      socket.foreach { ws =>
        ws.onopen = null; ws.onmessage = null; ws.onerror = null; ws.onclose = null
        ws.close()
      }
      socket = None
      disconnected(error)
    }
  }
}
