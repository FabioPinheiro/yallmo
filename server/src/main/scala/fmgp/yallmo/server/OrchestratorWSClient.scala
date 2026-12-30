package fmgp.yallmo.server

import fmgp.yallmo.model.{AgentId, BlobId, MessageId, UserId}
import fmgp.yallmo.orchestration.{SessionId, SessionSummary}
import fmgp.yallmo.server.OrchestratorClient.Error
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import java.net.URI
import scala.util.Try
import zio.*
import zio.http.{Body, ChannelEvent, Client, Handler, Request, Status, URL, WebSocketChannel, WebSocketFrame}
import zio.json.*
import zio.json.ast.Json

/** JVM WebSocket client. Use connect inside a Scope; no provider/tool/storage services are constructed here. One
  * connection correlates concurrent requests. There is no automatic reconnect or request replay.
  */
final class OrchestratorWSClient private (
    val endpoint: String,
    channel: WebSocketChannel,
    state: Ref[OrchestratorWSClient.State],
    writes: Semaphore,
    timeout: Duration,
    userId: Option[UserId],
    negotiated: Ref[Option[Initialize.Result]]
) extends OrchestratorClient {
  import OrchestratorWSClient.*

  override def initialize(clientName: String): IO[Error, Initialize.Result] =
    for {
      result <- request[Initialize.Params, Initialize.Result](
        Initialize.method,
        Initialize.Params(clientName, userId)
      )
      _ <- ZIO
        .fail(Error.InvalidResponse)
        .unless(
          result.maxBlobChunkBytes > 0 && result.maxBlobChunkBytes <= MaxBlobChunkBytes &&
            userId.fold(result.identity.role == Role.Viewer)(id =>
              result.identity.id == id && (result.identity.role == Role.Viewer ||
                (result.identity.role == Role.Operator &&
                  result.methods.contains(TurnSubmit.method)))
            )
        )
      _ <- negotiated.set(Some(result))
    } yield result
  override def capabilities: UIO[Option[Initialize.Result]] = negotiated.get
  override def submitTurn(
      target: TurnSubmit.Target,
      agentId: AgentId,
      task: fmgp.yallmo.orchestration.AgentTask,
      actingAgentId: AgentId,
      expectedHead: Option[fmgp.yallmo.model.MessageId],
      resetContinuation: Boolean
  ): IO[Error, TurnOutcome] =
    request(
      TurnSubmit.method,
      TurnSubmit.Params(target, agentId, task, actingAgentId, expectedHead, resetContinuation)
    )

  override def generateTurn(params: TurnGenerate.Params): IO[Error, GenerationOutcome] =
    request(TurnGenerate.method, params)

  override def recoverTurn(id: String): IO[Error, TurnRecover.Result] =
    request(TurnRecover.method, TurnRecover.Params(id))

  override def setSessionArchived(params: SessionsArchive.Params): IO[Error, SessionState] =
    request(SessionsArchive.method, params)

  override def renameSession(params: SessionsRename.Params): IO[Error, SessionState] =
    request(SessionsRename.method, params)

  override def moveSessionHead(params: SessionsMoveHead.Params): IO[Error, SessionState] =
    request(SessionsMoveHead.method, params)

  override def createSession(params: SessionsCreate.Params): IO[Error, SessionState] =
    request(SessionsCreate.method, params)

  override def submitBranch(params: BranchesSubmit.Params): IO[Error, BranchOutcome] =
    request(BranchesSubmit.method, params)

  /** Select an owned actor per invocation, independently of the recipient. */
  def invokeAgent(params: AgentsInvoke.Params): IO[Error, fmgp.yallmo.model.Message] =
    request(AgentsInvoke.method, params)

  /** Ephemeral synthesis: the complete bounded WAV is returned inline, never registered as a blob. */
  def synthesizeSpeech(params: SpeechSynthesize.Params): IO[Error, SpeechSynthesize.Result] =
    request(SpeechSynthesize.method, params)

  override def providerRequest(sessionId: SessionId): IO[Error, DiagnosticsRequest.Result] =
    request(DiagnosticsRequest.method, DiagnosticsRequest.Params(sessionId))
  override def listProviders: IO[Error, ProvidersList.Result] = request(ProvidersList.method, Empty())
  override def startProviderLogin(params: ProvidersLoginStart.Params): IO[Error, ProvidersLoginStart.Result] =
    request(ProvidersLoginStart.method, params)
  override def completeProviderLogin(params: ProvidersLoginComplete.Params): IO[Error, ProvidersLoginComplete.Result] =
    request(ProvidersLoginComplete.method, params)
  override def cancelProviderLogin(params: ProvidersLoginCancel.Params): IO[Error, Empty] =
    request(ProvidersLoginCancel.method, params)
  override def listSessions: IO[Error, Chunk[SessionSummary]] = request(SessionsList.method, Empty())
  override def sessionState(id: SessionId): IO[Error, SessionState] =
    request(SessionsState.method, SessionsState.Params(id))
  override def loadSession(id: SessionId): IO[Error, SessionSnapshot] =
    request[SessionsGet.Params, SessionSnapshot](SessionsGet.method, SessionsGet.Params(id)).flatMap(snapshot =>
      snapshot.historyHead.fold[IO[Error, SessionSnapshot]](
        ZIO.foreach(snapshot.messages)(m => readMessage(m.id)).map(messages => snapshot.copy(messages = messages))
      )(head => readHistory(head).map(messages => snapshot.copy(messages = messages, historyHead = None)))
    )

  override def readHistory(head: MessageId, stopBefore: Option[MessageId] = None): IO[Error, Chunk[MessageSnapshot]] = {
    def read(
        next: MessageId,
        accumulated: List[MessageSnapshot],
        seen: Set[MessageId]
    ): IO[Error, Chunk[MessageSnapshot]] =
      if stopBefore.contains(next) then ZIO.succeed(Chunk.fromIterable(accumulated))
      else if seen.contains(next) then ZIO.fail(Error.InvalidResponse)
      else
        request[MessagesAncestors.Params, MessagesAncestors.Result](
          MessagesAncestors.method,
          MessagesAncestors.Params(next, stopBefore)
        )
          .flatMap { page =>
            val messages = page.messages.toList
            val valid = messages.nonEmpty && messages.size <= MessagesAncestors.MaxMessages &&
              messages.map(_.id).distinct.size == messages.size && messages.forall(m => !seen.contains(m.id)) && RpcWire
                .size(page.toJson) <= MessagesAncestors.MaxBytes && messages.last.id == next &&
              messages.sliding(2).forall(pair => pair.size < 2 || pair.last.parentId.contains(pair.head.id)) &&
              page.next == messages.head.parentId.filterNot(stopBefore.contains)
            if !valid then ZIO.fail(Error.InvalidResponse)
            else
              page.next.fold[IO[Error, Chunk[MessageSnapshot]]](
                ZIO.succeed(Chunk.fromIterable(messages ::: accumulated))
              )(id => read(id, messages ::: accumulated, seen ++ messages.map(_.id)))
          }
    read(head, Nil, Set.empty).flatMap(messages => ZIO.foreach(messages)(m => readMessage(m.id)))
  }

  override def readMessage(id: MessageId): IO[Error, MessageSnapshot] = ZIO.suspendSucceed {
    val body = new StringBuilder
    def read(offset: Int, header: Option[MessageSnapshot], total: Option[Int]): IO[Error, MessageSnapshot] =
      request[MessagesRead.Params, MessagesRead.Result](MessagesRead.method, MessagesRead.Params(id, offset)).flatMap {
        page =>
          if page.header.id != id || page.header.content.nonEmpty || header.exists(_ != page.header) ||
            total.exists(_ != page.total) || page.offset != offset || !MessagesRead.valid(
              offset,
              page.text,
              page.total,
              page.eof
            )
          then ZIO.fail(Error.InvalidResponse)
          else {
            body.append(page.text)
            if page.eof then ZIO.succeed(page.header.copy(content = Some(body.toString)))
            else read(body.length, Some(page.header), Some(page.total))
          }
      }
    read(0, None, None)
  }

  private def readEventText(token: String): IO[Error, String] = ZIO.suspendSucceed {
    val text = new StringBuilder
    def read(offset: Int, total: Option[Int]): IO[Error, String] =
      request[EventsRead.Params, EventsRead.Result](EventsRead.method, EventsRead.Params(token, offset)).flatMap {
        page =>
          if page.offset != offset || total.exists(_ != page.total) || page.total > 32 * 1024 * 1024 ||
            !MessagesRead.valid(offset, page.text, page.total, page.eof)
          then ZIO.fail(Error.InvalidResponse)
          else {
            text.append(page.text)
            if page.eof then ZIO.succeed(text.toString) else read(text.length, Some(page.total))
          }
      }
    read(0, None)
  }

  private def resolveEvent(event: EventsUpdate.Params): IO[Error, EventsUpdate.Params] = event.change match {
    case EventChange.Referenced(token) =>
      readEventText(token)
        .flatMap(text => ZIO.fromEither(text.fromJson[EventChange]).mapError(_ => Error.InvalidResponse))
        .flatMap {
          case _: EventChange.Referenced => ZIO.fail(Error.InvalidResponse)
          case change                    => ZIO.succeed(event.copy(change = change))
        }
    case _ => ZIO.succeed(event)
  }

  private def takeEvent(inbox: EventInbox): IO[Error, EventsUpdate.Params] =
    inbox.take(resolveEvent, close)

  override def listMessages: IO[Error, Chunk[MessageSnapshot]] = request(MessagesList.method, Empty())
  override def listAgentIds: IO[Error, Chunk[AgentId]] = request(AgentsList.method, Empty())
  def listSkills: IO[Error, SkillsList.Result] = request(SkillsList.method, Empty())
  def readSkill(params: SkillsRead.Params): IO[Error, SkillsRead.Result] = request(SkillsRead.method, params)
  def agentSkills(agentId: AgentId): IO[Error, AgentsSkills.Result] =
    request(AgentsSkills.method, AgentsSkills.Params(agentId))
  def agentInstructions(agentId: AgentId): IO[Error, AgentsInstructions.Result] =
    request(AgentsInstructions.method, AgentsInstructions.Params(agentId))
  def skillAvailability(name: String): IO[Error, SkillsAvailability.Result] =
    request(SkillsAvailability.method, SkillsAvailability.Params(name))
  override def listBlobIds: IO[Error, Chunk[BlobId]] = request(BlobsList.method, Empty())
  override def readBlob(id: BlobId, offset: Long, maxBytes: Int): IO[Error, BlobsRead.Result] =
    request(BlobsRead.method, BlobsRead.Params(id, offset, maxBytes))

  /** Registers local demultiplexing before sending, so notification-before-response is safe. Up to eight independently
    * ordered feeds per socket.
    */
  def subscribeEvents(
      nonce: String,
      scope: SubscriptionScope = SubscriptionScope.All(),
      activity: Boolean = false
  ): IO[Error, EventsSubscribe.Result] =
    ZIO.uninterruptibleMask { restore =>
      for {
        inbox <- EventInbox.make(nonce)
        _ <- state
          .modify { current =>
            if current.closed then (Left(Error.Disconnected), current)
            else if current.events.size >= MaxSubscriptions || current.events.contains(nonce) || current.retiredNonces
                .contains(nonce)
            then (Left(Error.TooManyPendingRequests), current)
            else (Right(()), current.copy(events = current.events.updated(nonce, inbox)))
          }
          .flatMap(ZIO.fromEither)
        result <- restore(for {
          initial <- request[EventsSubscribe.Params, EventsSubscribe.Result](
            EventsSubscribe.method,
            EventsSubscribe.Params(nonce, scope, Option.when(activity)(true))
          )
          result <- {
            def pages(value: EventsSubscribe.Result, seen: Set[String]): IO[Error, EventsSubscribe.Result] =
              value.next match {
                case None                                => ZIO.succeed(value)
                case Some(token) if seen.contains(token) => ZIO.fail(Error.InvalidResponse)
                case Some(token)                         =>
                  for {
                    text <- readEventText(token)
                    page <- ZIO.fromEither(text.fromJson[EventsSubscribe.Result]).mapError(_ => Error.InvalidResponse)
                    merged <- ZIO.fromEither(appendEventPage(value, page)).mapError(_ => Error.InvalidResponse)
                    result <- pages(merged, seen + token)
                  } yield result
              }
            pages(initial, Set.empty)
          }
          _ <- ZIO
            .fail(Error.InvalidResponse)
            .unless(
              result.scope == scope && result.nonce == nonce && result.subscriptionId.nonEmpty && result.streamId.nonEmpty && result.startSequence >= 0
            )
          _ <- inbox.baseline.set(Some(result))
          _ <- inbox.lastSequence.set(result.startSequence)
        } yield result).onError(_ => close)
      } yield result
    }

  /** A sequence gap, wrong subscription/stream, or local overflow invalidates this client rather than silently
    * dropping.
    */
  def nextEventUpdate: IO[Error, EventsUpdate.Params] =
    state.get
      .flatMap { current =>
        if current.events.isEmpty then ZIO.fail(Error.Disconnected)
        else if current.events.size != 1 then ZIO.fail(Error.InvalidResponse)
        else takeEvent(current.events.values.head)
      }
      .tapError { case Error.InvalidResponse => close; case _ => ZIO.unit }

  def nextEventUpdate(subscriptionId: String): IO[Error, EventsUpdate.Params] =
    for {
      inboxes <- state.get.map(_.events.values.toList)
      matches <- ZIO.filter(inboxes)(_.baseline.get.map(_.exists(_.subscriptionId == subscriptionId)))
      inbox <- ZIO.fromOption(matches.headOption).orElseFail(Error.Disconnected)
      event <- takeEvent(inbox).tapError { case Error.InvalidResponse => close; case _ => ZIO.unit }
    } yield event

  /** Query the server's connection-owned registry without changing local event inboxes or consuming events. */
  def listEventSubscriptions: IO[Error, EventsSubscriptions.Result] =
    request(EventsSubscriptions.method, EventsSubscriptions.Params())

  def unsubscribeEvents(subscriptionId: String): IO[Error, Unit] =
    ZIO.uninterruptibleMask { restore =>
      for {
        inboxes <- state.get.map(_.events.values.toList)
        matching <- ZIO.filter(inboxes)(_.baseline.get.map(_.exists(_.subscriptionId == subscriptionId)))
        previous <- state.modify { current =>
          val removed = matching.filter(inbox => current.events.get(inbox.nonce).contains(inbox))
          (
            removed,
            current.copy(
              events = current.events -- removed.map(_.nonce),
              retiredNonces = (removed.map(_.nonce) ++ current.retiredNonces).take(MaxRetiredNonces)
            )
          )
        }
        _ <- ZIO.foreachDiscard(previous)(_.fail(Error.Disconnected))
        _ <- restore(
          request[EventsUnsubscribe.Params, Empty](EventsUnsubscribe.method, EventsUnsubscribe.Params(subscriptionId))
        )
          .onError(_ => close)
      } yield ()
    }

  override def close: UIO[Unit] =
    ZIO.uninterruptibleMask { restore =>
      disconnect(state, Error.Disconnected).flatMap { wasOpen =>
        ZIO
          .when(wasOpen) {
            restore(writes.withPermit(channel.send(ChannelEvent.Read(WebSocketFrame.Close(1000, None)))))
              .timeout(1.second)
              .ignore
              .ensuring(channel.shutdown *> channel.awaitShutdown)
          }
          .unit
      }
    }

  private def request[P: JsonCodec, A: JsonDecoder](method: String, params: P): IO[Error, A] =
    ZIO.uninterruptibleMask { restore =>
      for {
        promise <- Promise.make[Error, Json]
        id <- state
          .modify { current =>
            if current.closed then (Left(Error.Disconnected), current)
            else if current.pending.size >= MaxPendingRequests then (Left(Error.TooManyPendingRequests), current)
            else {
              val id = current.nextId.toString
              (Right(id), current.copy(nextId = current.nextId + 1, pending = current.pending.updated(id, promise)))
            }
          }
          .flatMap(ZIO.fromEither)
        result <- restore {
          for {
            output <- ZIO.attempt(JsonRpc.Request(Json.Str(id), method, params).toJson).mapError(Error.Transport.apply)
            _ <- ZIO.fail(Error.InvalidResponse).when(RpcWire.size(output) > RpcWire.MaxMessageBytes)
            wait =
              for {
                _ <- writes
                  .withPermit(channel.send(ChannelEvent.Read(WebSocketFrame.Text(output))))
                  .mapError(Error.Transport.apply)
                  .tapError(_ => (disconnect(state, Error.Disconnected) *> channel.shutdown).uninterruptible)
                value <- promise.await
              } yield value
            terminal = method == TurnSubmit.method || method == TurnGenerate.method || method == BranchesSubmit.method
            value <-
              if terminal || method == ProvidersLoginComplete.method
              then wait
              else wait.timeoutFail(Error.RequestTimedOut)(timeout)
            assembled <-
              if terminal then
                value.as[RpcContinuation] match {
                  case Right(reference) =>
                    readEventText(reference.continuation)
                      .mapError {
                        case Error.Remote(_) => Error.InvalidResponse // Completed mutation; never a safe rejection.
                        case error           => error
                      }
                      .flatMap(text => ZIO.fromEither(text.fromJson[Json]).mapError(_ => Error.InvalidResponse))
                  case Left(_) => ZIO.succeed(value)
                }
              else ZIO.succeed(value)
            decoded <- ZIO.fromEither(assembled.as[A]).mapError(_ => Error.InvalidResponse)
          } yield decoded
        }.ensuring(state.update(current => current.copy(pending = current.pending - id)))
      } yield result
    }
}

object OrchestratorWSClient {
  private val MaxSubscriptions = 8
  private val MaxPendingRequests = 128
  private val MaxRetiredNonces = 128
  private val MaxEventUpdates = 128
  private val MaxEventBytes = 2L * 1024 * 1024

  private final class EventInbox(
      val nonce: String,
      queue: Queue[(EventsUpdate.Params, Long)],
      bytes: Ref.Synchronized[Long],
      failed: Promise[Error, Nothing],
      val baseline: Ref[Option[EventsSubscribe.Result]],
      val lastSequence: Ref[Long]
  ) {
    def offer(event: EventsUpdate.Params, size: Long): IO[Error, Unit] =
      bytes.modifyZIO { current =>
        if current + size > MaxEventBytes then ZIO.fail(Error.InvalidResponse)
        else
          queue.offer((event, size)).flatMap { accepted =>
            if accepted then ZIO.succeed(((), current + size)) else ZIO.fail(Error.InvalidResponse)
          }
      }

    def take(
        deliver: EventsUpdate.Params => IO[Error, EventsUpdate.Params],
        invalidate: UIO[Unit]
    ): IO[Error, EventsUpdate.Params] =
      ZIO
        .uninterruptibleMask { restore =>
          // Race only the idle wait: invalidation must not overwrite a consumed event's original failure.
          restore(queue.take.raceFirst(failed.await)).flatMap { (event, size) =>
            // Install invalidation before restoring interruption after dequeue. An idle queue wait remains cancellable.
            restore(for {
              _ <- bytes.update(_ - size)
              initial <- baseline.get.flatMap(value => ZIO.fromOption(value).orElseFail(Error.InvalidResponse))
              ordered <- lastSequence.modify(previous => (event.sequence == previous + 1, event.sequence))
              _ <- ZIO
                .fail(Error.InvalidResponse)
                .unless(
                  ordered && event.subscriptionId == initial.subscriptionId &&
                    event.streamId == initial.streamId && event.nonce == initial.nonce
                )
              complete <- deliver(event)
            } yield complete).onExit {
              case Exit.Success(_) => ZIO.unit
              case _               => invalidate
            }
          }
        }

    def fail(error: Error): UIO[Unit] = failed.fail(error).unit *> queue.takeAll.unit
  }

  private object EventInbox {
    def make(nonce: String): UIO[EventInbox] = for {
      queue <- Queue.dropping[(EventsUpdate.Params, Long)](MaxEventUpdates)
      bytes <- Ref.Synchronized.make(0L)
      failed <- Promise.make[Error, Nothing]
      baseline <- Ref.make(Option.empty[EventsSubscribe.Result])
      sequence <- Ref.make(0L)
    } yield new EventInbox(nonce, queue, bytes, failed, baseline, sequence)
  }
  private final case class State(
      nextId: Long = 1L,
      pending: Map[String, Promise[Error, Json]] = Map.empty,
      closed: Boolean = false,
      events: Map[String, EventInbox] = Map.empty,
      retiredNonces: List[String] = Nil
  )

  /** Opens and initializes one connection. Scope exit closes it and fails all pending requests. A deadline abandons the
    * local wait only; it never cancels server execution. Turn waits have no read deadline. When password is supplied,
    * log in over HTTP first; the returned cookie and password are never persisted. Otherwise custom/mock endpoints may
    * handle authentication externally; the standalone host rejects unauthenticated upgrades.
    */
  def connect(
      endpoint: String,
      requestTimeout: Duration = 15.seconds,
      userId: Option[UserId] = None,
      clientName: String = "yallmo-jvm",
      password: Option[String] = None
  ): ZIO[Scope, Error, OrchestratorWSClient] =
    ZIO.acquireRelease(Scope.make)(_.close(Exit.unit)).flatMap { scope =>
      connectInScope(endpoint, requestTimeout, userId, clientName, password)
        .provideEnvironment(ZEnvironment(scope))
        .onError(_ => scope.close(Exit.unit))
    }

  private def connectInScope(
      endpoint: String,
      requestTimeout: Duration,
      userId: Option[UserId],
      clientName: String,
      password: Option[String]
  ): ZIO[Scope, Error, OrchestratorWSClient] =
    for {
      _ <- ZIO.fail(Error.InvalidEndpoint).unless(validEndpoint(endpoint) && requestTimeout > Duration.Zero)
      state <- Ref.make(State())
      writes <- Semaphore.make(1)
      ready <- Promise.make[Error, WebSocketChannel]
      _ <- ZIO.addFinalizer(disconnect(state, Error.Disconnected))
      http <- OrchestratorWSClientTransport.layer.build.map(_.get[zio.http.Client]).mapError(Error.Transport.apply)
      uri = URI.create(endpoint)
      origin = s"${if uri.getScheme == "wss" then "https" else "http"}://${uri.getRawAuthority}"
      cookie <- ZIO
        .foreach(password) { secret =>
          for {
            user <- ZIO.fromOption(userId).orElseFail(Error.InvalidEndpoint)
            url <- ZIO.fromEither(URL.decode(s"$origin/auth/login")).orElseFail(Error.InvalidEndpoint)
            response <- Client
              .batched(
                Request
                  .post(url, Body.fromString(Map("username" -> UserId.value(user), "password" -> secret).toJson))
                  .addHeader("Content-Type", "application/json")
                  .addHeader("Origin", origin)
                  .addHeader("X-Yallmo-CSRF", "1")
              )
              .provideEnvironment(ZEnvironment(http))
              .orElseFail(Error.InvalidResponse)
            _ <- ZIO
              .fail(Error.Remote(JsonRpc.Error(ErrorCode.Unauthorized, s"Login failed (HTTP ${response.status.code})")))
              .unless(response.status == Status.Ok)
            cookie <- ZIO
              .fromOption(
                response.headers.iterator
                  .find(_.headerName.equalsIgnoreCase("Set-Cookie"))
                  .map(_.renderedValue.takeWhile(_ != ';'))
              )
              .orElseFail(Error.InvalidResponse)
          } yield cookie
        }
        .timeoutFail(Error.RequestTimedOut)(requestTimeout)
      socketClient = cookie.fold(http)(value => http.addHeader("Cookie", value).addHeader("Origin", origin))
      app = Handler
        .webSocket { channel =>
          val reject = (code: Int, reason: String) =>
            disconnect(state, Error.InvalidResponse) *>
              writes
                .withPermit(channel.send(ChannelEvent.Read(WebSocketFrame.Close(code, Some(reason)))))
                .timeout(1.second)
                .ignore *> channel.shutdown
          WebSocketText.make
            .flatMap { text =>
              channel.receiveAll {
                case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) =>
                  ready.succeed(channel).unit
                case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeTimeout) =>
                  ready.fail(Error.RequestTimedOut).unit *> channel.shutdown
                // Netty answers pings (with their original payload) and drops pongs automatically.
                case ChannelEvent.Read(WebSocketFrame.Ping | WebSocketFrame.Pong) => ZIO.unit
                case ChannelEvent.Read(_: WebSocketFrame.Close)                   =>
                  disconnect(state, Error.Disconnected) *> channel.shutdown
                case ChannelEvent.Read(frame) =>
                  text
                    .accept(frame)
                    .foldZIO(
                      failure => reject(failure.code, failure.reason),
                      message => ZIO.foreachDiscard(message)(receive(_, state, channel))
                    )
                case ChannelEvent.ExceptionCaught(error) =>
                  val failure = OrchestratorWSClientTransport.error(error)
                  ready.fail(failure).unit *> disconnect(state, failure) *> channel.shutdown
                case _ => ZIO.unit
              }
            }
            .catchAllCause { cause =>
              val failure = if cause.isInterruptedOnly then Error.Disconnected else Error.Transport(cause.squash)
              ready.fail(failure).unit *> disconnect(state, failure)
            }
            .ensuring(
              ready.fail(Error.Disconnected).unit *> disconnect(state, Error.Disconnected) *> channel.shutdown
            )
        }
        .withConfig(RpcWire.webSocketConfig.handshakeTimeout(Duration.fromMillis(requestTimeout.toMillis.max(1L))))
      channel <- (for {
        response <- socketClient.uri(URI.create(endpoint)).socket(app).mapError(Error.Transport.apply)
        _ <- ZIO.fail(Error.InvalidResponse).unless(response.status == Status.SwitchingProtocols)
        // socket returns the HTTP response before Netty has necessarily validated the upgrade.
        channel <- ready.await
      } yield channel).timeoutFail(Error.RequestTimedOut)(requestTimeout)
      negotiated <- Ref.make(Option.empty[Initialize.Result])
      client = new OrchestratorWSClient(endpoint, channel, state, writes, requestTimeout, userId, negotiated)
      _ <- ZIO.addFinalizer(client.close)
      _ <- client.initialize(clientName)
    } yield client

  private def validEndpoint(endpoint: String): Boolean =
    Try(URI.create(endpoint)).toOption.exists(uri =>
      Set("ws", "wss").contains(uri.getScheme) && uri.getHost != null &&
        uri.getUserInfo == null && uri.getFragment == null
    )

  private def disconnect(state: Ref[State], error: Error): UIO[Boolean] =
    state
      .modify(current =>
        (
          (current.pending.values.toList, !current.closed, current.events.values.toList),
          current.copy(pending = Map.empty, closed = true, events = Map.empty)
        )
      )
      .flatMap { (pending, wasOpen, events) =>
        (ZIO.foreachDiscard(pending)(_.fail(error)) *> ZIO.foreachDiscard(events)(_.fail(error))).as(wasOpen)
      }
      .uninterruptible

  private def uniqueKeys(value: Json): Boolean = value match {
    case Json.Obj(fields) => fields.size == fields.toMap.size && fields.forall(pair => uniqueKeys(pair._2))
    case Json.Arr(values) => values.forall(uniqueKeys)
    case _                => true
  }

  private def receive(input: String, state: Ref[State], channel: WebSocketChannel): UIO[Unit] = {
    val notification = RpcWire.parse(input).flatMap {
      case Json.Obj(entries) if entries.exists(_._1 == "method") =>
        val fields = entries.toMap
        for {
          _ <- Either.cond(
            uniqueKeys(Json.Obj(entries)) && fields.keySet == Set("jsonrpc", "method", "params") &&
              fields.get("jsonrpc").contains(Json.Str(JsonRpc.Version)) &&
              fields.get("method").contains(Json.Str(EventsUpdate.method)),
            (),
            "Invalid notification"
          )
          params <- fields("params").as[EventsUpdate.Params]
          _ <- Either.cond(
            params.sequence > 0 && params.subscriptionId.nonEmpty && params.streamId.nonEmpty &&
              params.nonce.nonEmpty,
            (),
            "Invalid event metadata"
          )
        } yield Some(params)
      case _ => Right(None)
    }
    notification match {
      case Left(_)            => disconnect(state, Error.InvalidResponse) *> channel.shutdown
      case Right(Some(event)) =>
        state.get
          .flatMap { current =>
            current.events.get(event.nonce) match {
              case Some(inbox)                                         => inbox.offer(event, RpcWire.size(input).toLong)
              case None if current.retiredNonces.contains(event.nonce) => ZIO.unit
              case None                                                => ZIO.fail(Error.InvalidResponse)
            }
          }
          .catchAll(error => disconnect(state, error) *> channel.shutdown)
      case Right(None) => receiveResponse(input, state, channel)
    }
  }

  private def receiveResponse(input: String, state: Ref[State], channel: WebSocketChannel): UIO[Unit] = {
    val decoded = for {
      json <- RpcWire.parse(input)
      fields <- json match {
        case Json.Obj(entries) if entries.size == entries.toMap.size => Right(entries.toMap)
        case _                                                       => Left("Expected response object")
      }
      _ <- Either.cond(
        fields.get("jsonrpc").contains(Json.Str(JsonRpc.Version)) && !fields.contains("method"),
        (),
        "Invalid response"
      )
      id <- fields.get("id").collect { case Json.Str(value) => value }.toRight("Expected string response ID")
      outcome <- (fields.get("result"), fields.get("error")) match {
        case (Some(result), None) => Right(Right(result))
        case (None, Some(error))  => error.as[JsonRpc.Error].map(value => Left(Error.Remote(value)))
        case _                    => Left("Expected exactly one result/error")
      }
    } yield (id, outcome)
    decoded match {
      case Left(_)              => disconnect(state, Error.InvalidResponse) *> channel.shutdown
      case Right((id, outcome)) =>
        state
          .modify(current => (current.pending.get(id), current.copy(pending = current.pending - id)))
          .flatMap(pending => ZIO.foreachDiscard(pending)(_.done(Exit.fromEither(outcome))))
          .uninterruptible
    }
  }
}
