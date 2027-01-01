package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, BlobId, Message, MessageId, UserId}
import fmgp.yallmo.orchestration.{SessionId, SessionSummary}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.protocol.YallmoProtocol.given
import fmgp.yallmo.tool.WasmFile
import java.nio.charset.StandardCharsets.UTF_8
import org.scalajs.dom
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array
import scala.scalajs.js.timers.{SetTimeoutHandle, clearTimeout, setTimeout}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import zio.json.*
import zio.json.ast.Json

/** Browser adapter for the same JSON-RPC contract as the JVM client. One instance belongs to the application root:
  * connect on mount, close on unmount. The application owns reconnect policy; requests are never replayed.
  *
  * FIXME this is not an Orchestrator. It was much more ATM... TODO RENAME
  */
final class OrchestratorWSClient private[webharness] (
    endpoint: String,
    openSocket: (String, OrchestratorWSClient.Events) => OrchestratorWSClient.Socket =
      OrchestratorWSClient.browserSocket,
    timeoutMillis: Int = 15000,
    maxDownloadBytes: Long = 64L * 1024 * 1024,
    onDisconnect: Throwable => Unit = _ => ()
)(using ExecutionContext) {
  import OrchestratorWSClient.*

  private final case class Pending(result: Promise[Json], timer: Option[SetTimeoutHandle], observe: Json => Unit)
  private val pending = mutable.Map.empty[String, Pending]
  private val objectUrls = mutable.Map.empty[String, SetTimeoutHandle]
  private var socket = Option.empty[Socket]
  private var ready = Promise[Initialize.Result]()
  private var generation = 0L
  private var nextId = 0L
  private var chunkBytes = MaxBlobChunkBytes
  private var eventCounter = 0L
  private val eventListeners = mutable.Map.empty[String, EventsUpdate.Params => Unit]
  private val audioListeners = mutable.Map.empty[String, AudioUpdated.Params => Unit]
  private val eventDelivery = mutable.Map.empty[String, Future[Unit]]
  private var queuedEventDeliveries = 0
  private val messageObservers = mutable.Set.empty[(Long, zio.Chunk[MessageSnapshot]) => Unit]

  /** Passive observation of confirmed data on this socket; never creates another server event subscription. */
  private[webharness] def observeMessages(observer: (Long, zio.Chunk[MessageSnapshot]) => Unit): () => Unit = {
    messageObservers += observer
    () => { messageObservers -= observer; () }
  }

  private def publishMessages(messages: zio.Chunk[MessageSnapshot]): Unit =
    messageObservers.toList.foreach(_(generation, messages))
  private var openingTimer = Option.empty[SetTimeoutHandle]

  /** Completes after initialization. Calling this again while connected reuses the same connection. */
  def connect(userId: Option[UserId] = None): Future[Initialize.Result] = {
    if socket.isEmpty then {
      if ready.isCompleted then ready = Promise[Initialize.Result]()
      generation += 1
      publishMessages(zio.Chunk.empty)
      val current = generation
      val handshake = ready
      val events = Events(
        opened = () => {
          if current == generation then {
            openingTimer.foreach(clearTimeout)
            openingTimer = None
            send[Initialize.Params, Initialize.Result](
              Initialize.method,
              Initialize.Params("web-harness", userId)
            )
              .onComplete {
                case Success(info) if current == generation =>
                  if info.maxBlobChunkBytes <= 0 || info.maxBlobChunkBytes > MaxBlobChunkBytes
                  then terminate(new RuntimeException("Invalid server initialization"))
                  else {
                    chunkBytes = info.maxBlobChunkBytes
                    handshake.trySuccess(info)
                  }
                case Failure(error) if current == generation => terminate(error)
                case _                                       => ()
              }
          }
        },
        message = text => if current == generation then receive(text),
        closed = error => if current == generation then terminate(error)
      )
      openingTimer = Some(setTimeout(timeoutMillis) {
        if current == generation then terminate(new ConnectionTimeout)
      })
      try socket = Some(openSocket(endpoint, events))
      catch { case NonFatal(error) => terminate(error) }
    }
    ready.future
  }

  def sessions(): Future[List[SessionSummary]] =
    request[Empty, SessionsList.Result](SessionsList.method, Empty()).map(_.toList)

  private[webharness] def sessionPage(
      params: SessionsPage.Params,
      cancelled: () => Boolean
  ): Future[SessionsPage.Result] = {
    val context = generation
    def active = !cancelled() && context == generation
    def ascending(left: SessionId, right: SessionId): Boolean = left.value.compareTo(right.value) < 0

    if !active then Future.failed(new RuntimeException("Session page retired"))
    else
      request[SessionsPage.Params, SessionsPage.Result](SessionsPage.method, params, () => active).transform { result =>
        if !active then Failure(new RuntimeException("Session page retired"))
        else result.flatMap { page =>
          val ids = page.sessions.map(_.id)
          val valid = ids.size <= math.min(params.limit, SessionsPage.MaxSessions) &&
            params.after.forall(after => ids.headOption.forall(ascending(after, _))) &&
            ids.zip(ids.drop(1)).forall(ascending) && page.next.forall(ids.lastOption.contains)
          if valid then Success(page) else Failure(new RuntimeException("Invalid session page"))
        }
      }
  }

  def session(id: String): Future[SessionSnapshot] =
    Future
      .fromTry(Try(SessionId.from(id).fold(reason => throw new IllegalArgumentException(reason), identity)))
      .flatMap(id => request[SessionsGet.Params, SessionSnapshot](SessionsGet.method, SessionsGet.Params(id)))
      .flatMap(snapshot =>
        snapshot.historyHead.fold(Future.successful(snapshot))(head =>
          history(head).map(messages => snapshot.copy(messages = messages, historyHead = None))
        )
      )

  /** Assemble complete public content; chunks never enter the message observation cache. */
  private[webharness] def readMessage(
      id: MessageId,
      cancelled: () => Boolean = () => false
  ): Future[MessageSnapshot] = {
    val context = generation
    val body = new StringBuilder
    def read(offset: Int, header: Option[MessageSnapshot], total: Option[Int]): Future[MessageSnapshot] =
      if cancelled() || context != generation then Future.failed(new RuntimeException("Message read retired"))
      else
        request[MessagesRead.Params, MessagesRead.Result](MessagesRead.method, MessagesRead.Params(id, offset))
          .flatMap { page =>
            if cancelled() || context != generation || page.header.id != id || page.header.content.nonEmpty ||
              header.exists(_ != page.header) || total.exists(_ != page.total) || page.offset != offset ||
              !MessagesRead.valid(offset, page.text, page.total, page.eof)
            then Future.failed(new RuntimeException("Invalid message content chunk"))
            else {
              body.append(page.text)
              if page.eof then Future.successful(page.header.copy(content = Some(body.toString)))
              else read(body.length, Some(page.header), Some(page.total))
            }
          }
    read(0, None, None)
  }

  /** Read public headers without publishing them: only the requesting route can admit the page. */
  private[webharness] def messagePage(
      params: MessagesPage.Params,
      cancelled: () => Boolean
  ): Future[MessagesPage.Result] = {
    val context = generation
    def active = !cancelled() && context == generation
    def older(left: MessagesPage.Cursor, right: MessagesPage.Cursor): Boolean = {
      val time = left.timestamp.compareTo(right.timestamp)
      time < 0 || (time == 0 && MessageId.value(left.id).compareTo(MessageId.value(right.id)) < 0)
    }

    if !active then Future.failed(new RuntimeException("Message page retired"))
    else
      request[MessagesPage.Params, MessagesPage.Result](MessagesPage.method, params, () => active).transform { result =>
        if !active then Failure(new RuntimeException("Message page retired"))
        else result.flatMap { page =>
          val messages = page.messages
          val ids = messages.map(_.id)
          def validOrder = params.head match {
            case Some(head) =>
              params.before.isEmpty && params.parent.isEmpty && ids.headOption.contains(head) && page.next.isEmpty &&
              messages.zip(messages.drop(1)).forall { case (child, parent) => child.parentId.contains(parent.id) } &&
              messages.lastOption.flatMap(_.parentId).forall(id => !ids.contains(id))
            case None =>
              val keys = messages.map(message => MessagesPage.Cursor(message.timestamp, message.id))
              params.parent.forall(parent => messages.forall(m => m.id != parent && m.parentId.contains(parent))) &&
              params.before.forall(before => keys.headOption.forall(older(_, before))) &&
              keys.zip(keys.drop(1)).forall { case (newer, previous) => older(previous, newer) } &&
              page.next.forall(keys.lastOption.contains)
          }
          def validGraph = if params.graph then
            page.graph.exists { details =>
              val pointers = details.flatMap(_.sessions).map(_.id)
              val maxPointersPerHead = 8
              details.map(_.id) == ids && pointers.distinct.size == pointers.size && details.forall { detail =>
                detail.childCount >= 0 && detail.sessions.size <= maxPointersPerHead &&
                (!detail.moreSessions || detail.sessions.size == maxPointersPerHead)
              }
            }
          else page.graph.isEmpty
          val valid = messages.size <= math.min(params.limit, MessagesPage.MaxMessages) &&
            messages.forall(_.content.isEmpty) && ids.distinct.size == ids.size && validOrder && validGraph
          if valid then Success(page) else Failure(new RuntimeException("Invalid message page"))
        }
      }
  }

  private def readEventText(token: String, cancelled: () => Boolean): Future[String] = {
    val context = generation
    val text = new StringBuilder
    def read(offset: Int, total: Option[Int]): Future[String] =
      if cancelled() || context != generation then Future.failed(new RuntimeException("Event read cancelled"))
      else
        request[EventsRead.Params, EventsRead.Result](EventsRead.method, EventsRead.Params(token, offset))
          .flatMap { page =>
            if cancelled() || context != generation || page.offset != offset || total.exists(_ != page.total) ||
              page.total > 32 * 1024 * 1024 || !MessagesRead.valid(offset, page.text, page.total, page.eof)
            then Future.failed(new RuntimeException("Invalid event continuation chunk"))
            else {
              text.append(page.text)
              if page.eof then Future.successful(text.toString) else read(text.length, Some(page.total))
            }
          }
    read(0, None)
  }

  def sessionState(id: SessionId): Future[SessionState] = request(SessionsState.method, SessionsState.Params(id))
  def setSessionArchived(params: SessionsArchive.Params): Future[SessionState] = request(SessionsArchive.method, params)

  def renameSession(params: SessionsRename.Params): Future[SessionState] = request(SessionsRename.method, params)
  def moveSessionHead(params: SessionsMoveHead.Params): Future[SessionState] = request(SessionsMoveHead.method, params)
  def createSession(params: SessionsCreate.Params): Future[SessionState] = request(SessionsCreate.method, params)

  /** Read immutable pages from one captured head; later session pointer changes cannot mix snapshots. */
  private def history(head: MessageId, cancelled: () => Boolean = () => false): Future[Seq[MessageSnapshot]] = {
    def read(next: MessageId, accumulated: List[MessageSnapshot], seen: Set[MessageId]): Future[Seq[MessageSnapshot]] =
      if cancelled() then Future.failed(new RuntimeException("History read cancelled"))
      else if seen.contains(next) then Future.failed(new RuntimeException("Cyclic message ancestry"))
      else
        request[MessagesAncestors.Params, MessagesAncestors.Result](
          MessagesAncestors.method,
          MessagesAncestors.Params(next)
        )
          .flatMap { page =>
            val messages = page.messages.toList
            val valid = messages.nonEmpty && messages.size <= MessagesAncestors.MaxMessages &&
              messages.map(_.id).distinct.size == messages.size && messages.forall(m =>
                !seen.contains(m.id)
              ) && page.toJson.getBytes(UTF_8).length <= MessagesAncestors.MaxBytes && messages.last.id == next &&
              messages.sliding(2).forall(pair => pair.size < 2 || pair.last.parentId.contains(pair.head.id)) &&
              page.next == messages.head.parentId
            if !valid then Future.failed(new RuntimeException("Invalid ancestry page"))
            else {
              val collected = messages ::: accumulated
              page.next.fold(Future.successful[Seq[MessageSnapshot]](collected))(id =>
                read(id, collected, seen ++ messages.map(_.id))
              )
            }
          }
    read(head, Nil, Set.empty)
  }
  def submitTurn(params: TurnSubmit.Params): Future[TurnOutcome] = request(TurnSubmit.method, params)
  def generateTurn(params: TurnGenerate.Params): Future[GenerationOutcome] = request(TurnGenerate.method, params)
  private[webharness] def recoverTurn(id: String): Future[TurnRecover.Result] =
    request(TurnRecover.method, TurnRecover.Params(id))
  def submitBranch(params: BranchesSubmit.Params): Future[BranchOutcome] = request(BranchesSubmit.method, params)
  def restartServer(): Future[ServerRestart.Result] = request(ServerRestart.method, ServerRestart.Params())
  def scalamodeCapabilities(): Future[ScalamodeCapabilities.Result] =
    request(ScalamodeCapabilities.method, Empty())

  def invokeAgent(params: AgentsInvoke.Params): Future[Message] = request(AgentsInvoke.method, params)

  def synthesizeSpeech(params: SpeechSynthesize.Params): Future[Array[Byte]] =
    request[SpeechSynthesize.Params, SpeechSynthesize.Result](SpeechSynthesize.method, params).map { result =>
      if result.wavBase64.length > ((SpeechSynthesize.MaxWavBytes + 2) / 3) * 4 then
        throw new RuntimeException("Oversized speech audio")
      val bytes = decodeBase64(result.wavBase64)
      if bytes.isEmpty || bytes.length > SpeechSynthesize.MaxWavBytes then
        throw new RuntimeException("Invalid speech audio")
      bytes
    }
  def uploadBlob(params: BlobsUpload.Params): Future[BlobsUpload.Result] = request(BlobsUpload.method, params)
  def providers(): Future[ProvidersList.Result] = request(ProvidersList.method, Empty())
  def startProviderLogin(params: ProvidersLoginStart.Params): Future[ProvidersLoginStart.Result] =
    request(ProvidersLoginStart.method, params)
  def completeProviderLogin(params: ProvidersLoginComplete.Params): Future[ProvidersLoginComplete.Result] =
    request(ProvidersLoginComplete.method, params)
  def cancelProviderLogin(params: ProvidersLoginCancel.Params): Future[Empty] =
    request(ProvidersLoginCancel.method, params)
  private[webharness] def connectionVersion: Long = generation
  private[webharness] def blobChunkBytes: Int = chunkBytes

  /** Install before sending: server events may precede the bootstrap response. */
  private[webharness] def subscribeEvents(
      listener: EventsUpdate.Params => Unit,
      scope: SubscriptionScope = SubscriptionScope.All(),
      activity: Boolean = false
  ): EventSubscription = {
    if eventListeners.size >= 8 then
      return EventSubscription(Future.failed(new RuntimeException("Too many event subscriptions")), () => ())
    eventCounter += 1
    val nonce = s"events-$eventCounter"
    val connection = generation
    eventListeners(nonce) = listener
    var cancelled = false
    var preview: EventsSubscribe.Result => Unit = _ => ()
    var subscriptionId = Option.empty[String]
    var unsubscribed = false
    def unsubscribe(id: String): Unit = if connection == generation && !unsubscribed then {
      unsubscribed = true
      val _ = request[EventsUnsubscribe.Params, Empty](EventsUnsubscribe.method, EventsUnsubscribe.Params(id))
    }
    val result =
      request[EventsSubscribe.Params, EventsSubscribe.Result](
        EventsSubscribe.method,
        EventsSubscribe.Params(nonce, scope, Option.when(activity)(true))
      )
        .flatMap { value =>
          if value.nonce != nonce || value.scope != scope || value.subscriptionId.isEmpty || value.streamId.isEmpty || value.startSequence < 0
          then {
            val error = new RuntimeException("Invalid event subscription identity or scope")
            terminate(error)
            Future.failed(error)
          } else {
            subscriptionId = Some(value.subscriptionId)
            if cancelled then unsubscribe(value.subscriptionId)
            def pages(accumulated: EventsSubscribe.Result, seen: Set[String]): Future[EventsSubscribe.Result] = {
              if !cancelled && connection == generation then {
                publishMessages(zio.Chunk.fromIterable(accumulated.messages))
                preview(accumulated)
              }
              accumulated.next match {
                case None                                => Future.successful(accumulated)
                case Some(token) if seen.contains(token) => Future.failed(new RuntimeException("Cyclic event pages"))
                case Some(token)                         =>
                  readEventText(token, () => cancelled).flatMap { text =>
                    Future
                      .fromTry(
                        Try(
                          text
                            .fromJson[EventsSubscribe.Result]
                            .fold(reason => throw new RuntimeException(reason), identity)
                        )
                      )
                      .flatMap { page =>
                        appendEventPage(accumulated, page) match {
                          case Left(reason)  => Future.failed(new RuntimeException(reason))
                          case Right(merged) => pages(merged, seen + token)
                        }
                      }
                  }
              }
            }
            pages(value, Set.empty)
          }
        }
        .andThen {
          case Failure(_) if connection == generation => eventListeners -= nonce; subscriptionId.foreach(unsubscribe)
          case _                                      => ()
        }
    EventSubscription(
      result,
      () => {
        cancelled = true
        eventListeners -= nonce
        subscriptionId.foreach(unsubscribe)
      },
      callback => preview = callback
    )
  }

  /** Register before audio.start; notifications may arrive before its response. */
  private[webharness] def listenAudio(nonce: String, listener: AudioUpdated.Params => Unit): () => Unit = {
    audioListeners(nonce) = listener
    () => { audioListeners -= nonce; () }
  }
  private[webharness] def startAudio(params: AudioStart.Params): Future[AudioStart.Result] =
    request(AudioStart.method, params)
  private[webharness] def appendAudio(params: AudioAppend.Params): Future[AudioAppend.Result] =
    request(AudioAppend.method, params)
  private[webharness] def finishAudio(params: AudioFinish.Params): Future[Empty] = request(AudioFinish.method, params)
  private[webharness] def cancelAudio(params: AudioCancel.Params): Future[Empty] = request(AudioCancel.method, params)

  def diagnostic(id: SessionId): Future[DiagnosticsRequest.Result] =
    request(DiagnosticsRequest.method, DiagnosticsRequest.Params(id))

  def messages(): Future[List[MessageSnapshot]] =
    request[Empty, MessagesList.Result](MessagesList.method, Empty()).map(_.toList)
  def agents(): Future[List[String]] =
    request[Empty, AgentsList.Result](AgentsList.method, Empty()).map(_.map(AgentId.value).toList)
  def tools(id: AgentId): Future[ToolsList.Result] = request(ToolsList.method, ToolsList.Params(id))
  def skills(): Future[SkillsList.Result] = request(SkillsList.method, Empty())
  def skill(name: String, section: Option[String] = None): Future[SkillsRead.Result] =
    request(SkillsRead.method, SkillsRead.Params(name, section))
  def agentSkills(id: AgentId): Future[AgentsSkills.Result] = request(AgentsSkills.method, AgentsSkills.Params(id))
  def agentInstructions(id: AgentId): Future[AgentsInstructions.Result] =
    request(AgentsInstructions.method, AgentsInstructions.Params(id))
  def skillAvailability(name: String): Future[SkillsAvailability.Result] =
    request(SkillsAvailability.method, SkillsAvailability.Params(name))
  def blobs(): Future[List[BlobId]] = request[Empty, BlobsList.Result](BlobsList.method, Empty()).map(_.toList)

  def close(): Unit = {
    terminate(new RuntimeException("Connection closed"))
    objectUrls.foreach { case (url, timer) =>
      clearTimeout(timer)
      dom.URL.revokeObjectURL(url)
    }
    objectUrls.clear()
  }

  private[webharness] def readDownload(id: BlobId): Future[Array[Byte]] =
    readBlob(id, None, () => false)

  private[webharness] def readWasmFile(file: WasmFile, cancelled: () => Boolean): Future[Array[Byte]] =
    file.validate match {
      case Left(reason) => Future.failed(new IllegalArgumentException(reason))
      case Right(value) => readBlob(value.blobId, Some(value.size), cancelled)
    }

  /** Sequential chunks share the connection. A stopped read drains at most its outstanding response. */
  private def readBlob(id: BlobId, size: Option[Long], cancelled: () => Boolean): Future[Array[Byte]] = {
    val transferGeneration = generation
    def retired: Boolean = cancelled() || transferGeneration != generation
    def interrupted = new RuntimeException("Attachment transfer interrupted")
    def invalid = new RuntimeException("Invalid or oversized attachment transfer")
    ready.future.flatMap { _ =>
      val bytes = mutable.ArrayBuilder.make[Byte]
      def next(offset: Long, expectedTotal: Option[Long]): Future[Array[Byte]] =
        if retired then Future.failed(interrupted)
        else {
          val limit = size.fold(chunkBytes)(total => math.min(chunkBytes.toLong, total - offset).toInt)
          request[BlobsRead.Params, BlobsRead.Result](BlobsRead.method, BlobsRead.Params(id, offset, limit))
            .flatMap { chunk =>
              if retired then Future.failed(interrupted)
              else if chunk.blobId != id || chunk.offset != offset || chunk.totalBytes < 0 ||
                chunk.totalBytes > maxDownloadBytes || expectedTotal.exists(_ != chunk.totalBytes) ||
                chunk.dataBase64.length > 4 * ((limit + 2) / 3)
              then Future.failed(invalid)
              else
                Future.fromTry(Try(decodeBase64(chunk.dataBase64))).flatMap { decoded =>
                  val end = offset + decoded.length
                  if decoded.length > limit || end > chunk.totalBytes ||
                    chunk.eof != (end == chunk.totalBytes) || (!chunk.eof && decoded.isEmpty)
                  then Future.failed(invalid)
                  else {
                    bytes ++= decoded
                    if chunk.eof then Future.successful(bytes.result()) else next(end, Some(chunk.totalBytes))
                  }
                }
            }
        }
      if size.exists(_ > maxDownloadBytes) then Future.failed(invalid) else next(0L, size)
    }
  }

  def download(id: BlobId): Future[Unit] = ready.future.flatMap { _ =>
    val transferGeneration = generation
    readDownload(id).map { bytes =>
      if transferGeneration != generation then throw new RuntimeException("Attachment transfer interrupted")
      val data = new Uint8Array(bytes.length)
      bytes.indices.foreach(index => data(index) = (bytes(index) & 0xff).toShort)
      val blob = new dom.Blob(js.Array(data.buffer), new dom.BlobPropertyBag { `type` = "application/octet-stream" })
      val url = dom.URL.createObjectURL(blob)
      val anchor = dom.document.createElement("a").asInstanceOf[dom.HTMLAnchorElement]
      anchor.href = url
      anchor.download = id.value
      dom.document.body.appendChild(anchor)
      anchor.click()
      anchor.remove()
      objectUrls(url) = setTimeout(1000) {
        dom.URL.revokeObjectURL(url)
        objectUrls -= url
      }
      ()
    }
  }

  private def request[P: JsonCodec, A: JsonDecoder](
      method: String,
      params: P,
      active: () => Boolean = () => true
  ): Future[A] = {
    val handshake = ready
    handshake.future.flatMap { _ =>
      if handshake ne ready then Future.failed(new RuntimeException("Connection changed"))
      else if !active() then Future.failed(new RuntimeException("Request retired"))
      else send[P, A](method, params)
    }
  }

  private def send[P: JsonCodec, A: JsonDecoder](method: String, params: P): Future[A] = socket match {
    case None => Future.failed(new RuntimeException("Connection closed. Click Refresh to reconnect."))
    case Some(_) if pending.size >= 128 => Future.failed(new RuntimeException("Too many pending requests"))
    case Some(connection)               =>
      val context = generation
      val terminal = method == TurnSubmit.method || method == TurnGenerate.method || method == BranchesSubmit.method
      nextId += 1
      val id = nextId.toString
      val result = Promise[Json]()
      // Execution is terminal-response only and may legitimately outlast a read deadline.
      val deadline = if method == SpeechSynthesize.method then SpeechQueue.LoadTimeoutMillis else timeoutMillis
      val timer = Option.when(
        !terminal && method != AgentsInvoke.method && method != ProvidersLoginComplete.method
      )(setTimeout(deadline) {
        pending.get(id).foreach { entry =>
          val error = new RequestTimeout(method)
          // A late subscribe result has an unknown remote ID; close so server scope cleanup cannot be lost.
          if method == EventsSubscribe.method then terminate(error)
          else {
            pending -= id
            entry.result.tryFailure(error)
          }
        }
      })
      val observationParams = if method == MessagesAncestors.method then params.toJsonAST.toOption else None
      pending(id) = Pending(
        result,
        timer,
        value => if !terminal then observeReply(method, observationParams, value)
      )
      try connection.send(JsonRpc.Request(Json.Str(id), method, params).toJson)
      catch { case NonFatal(error) => terminate(error) }
      result.future
        .flatMap { value =>
          if terminal && context != generation then
            Future.failed(new RuntimeException("Terminal result context retired"))
          else if terminal then
            value.as[RpcContinuation] match {
              case Right(reference) =>
                readEventText(reference.continuation, () => context != generation)
                  .flatMap { text =>
                    Future.fromTry(
                      Try(text.fromJson[Json].fold(reason => throw new RuntimeException(reason), identity))
                    )
                  }
                  .recoverWith { case error: RpcException =>
                    Future.failed(new RuntimeException("Terminal result unavailable; outcome unknown", error))
                  }
              case Left(_) => Future.successful(value)
            }
          else Future.successful(value)
        }
        .map { value =>
          if terminal && context != generation then throw new RuntimeException("Terminal result context retired")
          val decoded = value.as[A].fold(_ => throw new RuntimeException("Invalid server result"), identity)
          // Continuations are not observed until the terminal domain value is completely decoded.
          if terminal then observeReply(method, observationParams, value)
          decoded
        }
  }

  private def receive(text: String): Unit = {
    val decoded = for {
      _ <- Either.cond(text.getBytes(UTF_8).length <= 1024 * 1024, (), "Server message too large")
      json <- JsonRpc.parseDocument(text)
      fields <- json match {
        case Json.Obj(values) if values.size == values.toMap.size => Right(values.toMap)
        case _                                                    => Left("Invalid server response")
      }
      _ <- Either.cond(fields.get("jsonrpc").contains(Json.Str(JsonRpc.Version)), (), "Invalid server response")
    } yield fields
    decoded match {
      case Left(error) => terminate(new RuntimeException(error))
      case Right(fields) if fields.get("method").contains(Json.Str(AudioUpdated.method)) =>
        val event = for {
          _ <- Either.cond(fields.keySet == Set("jsonrpc", "method", "params"), (), "Invalid audio notification")
          params <- fields("params").as[AudioUpdated.Params]
          _ <- Either.cond(params.sequence > 0, (), "Invalid audio notification sequence")
        } yield params
        event match {
          case Left(_)       => terminate(new RuntimeException("Invalid audio notification"))
          case Right(params) => audioListeners.get(params.nonce).foreach(_(params))
        }
      case Right(fields) if fields.contains("method") =>
        val notification = for {
          _ <- Either.cond(
            fields.keySet == Set("jsonrpc", "method", "params") && fields
              .get("method")
              .contains(Json.Str(EventsUpdate.method)),
            (),
            "Invalid server notification"
          )
          params <- fields("params").as[EventsUpdate.Params]
          _ <- Either.cond(
            params.subscriptionId.nonEmpty && params.streamId.nonEmpty && params.sequence > 0,
            (),
            "Invalid event event"
          )
          index <- params.nonce.stripPrefix("events-").toLongOption.toRight("Unknown event nonce")
          _ <- Either.cond(
            params.nonce == s"events-$index" && index > 0 && index <= eventCounter,
            (),
            "Unknown event nonce"
          )
        } yield params
        notification match {
          case Left(error) => terminate(new RuntimeException(error))
          // Issued, retired nonces are safe to ignore without an ever-growing retired set.
          case Right(params) =>
            if eventListeners.contains(params.nonce) then {
              val context = generation
              queuedEventDeliveries += 1
              if queuedEventDeliveries > EventSubscription.MaxBufferedEvents then
                terminate(new RuntimeException("Event delivery buffer overflow"))
              else {
                val previous = eventDelivery.getOrElse(params.nonce, Future.successful(()))
                val delivery = previous
                  .flatMap { _ =>
                    params.change match {
                      case EventChange.Referenced(token) =>
                        readEventText(token, () => !eventListeners.contains(params.nonce)).flatMap { text =>
                          Future
                            .fromTry(
                              Try(
                                text.fromJson[EventChange].fold(reason => throw new RuntimeException(reason), identity)
                              )
                            )
                            .map(change => params.copy(change = change))
                        }
                      case _ => Future.successful(params)
                    }
                  }
                  .map { event =>
                    if context == generation then
                      eventListeners.get(event.nonce).foreach { listener =>
                        event.change match {
                          case EventChange.Confirmed(_, messages, _) =>
                            publishMessages(zio.Chunk.fromIterable(messages))
                          case _: EventChange.Referenced => throw new RuntimeException("Nested event reference")
                          case _                         => ()
                        }
                        listener(event)
                      }
                  }
                eventDelivery(params.nonce) = delivery
                delivery.onComplete { outcome =>
                  if context == generation then {
                    queuedEventDeliveries -= 1
                    if eventDelivery.get(params.nonce).contains(delivery) then eventDelivery -= params.nonce
                    if eventListeners.contains(params.nonce) then outcome.failed.foreach(terminate)
                  }
                }
              }
            }
        }
      case Right(fields) =>
        val response = for {
          _ <- Either.cond(!fields.contains("params"), (), "Invalid server response")
          id <- fields.get("id").collect { case Json.Str(value) => value }.toRight("Invalid response ID")
          outcome <- (fields.get("result"), fields.get("error")) match {
            case (Some(value), None) => Right(Right(value))
            case (None, Some(error)) => error.as[JsonRpc.Error].map(value => Left(new RpcException(value)))
            case _                   => Left("Invalid result/error response")
          }
        } yield (id, outcome)
        response match {
          case Left(error)          => terminate(new RuntimeException(error))
          case Right((id, outcome)) =>
            pending.remove(id).foreach { entry =>
              entry.timer.foreach(clearTimeout)
              outcome.foreach(entry.observe)
              entry.result.tryComplete(outcome.toTry)
            }
        }
    }
  }

  private def observeReply(method: String, params: Option[Json], value: Json): Unit = if messageObservers.nonEmpty
  then {
    val snapshots: Option[zio.Chunk[MessageSnapshot]] = method match {
      case MessagesList.method => value.as[MessagesList.Result].toOption
      case SessionsGet.method  =>
        value.as[SessionSnapshot].toOption.map(result => zio.Chunk.fromIterable(result.messages))
      case EventsSubscribe.method =>
        value
          .as[EventsSubscribe.Result]
          .toOption
          .map(result => zio.Chunk.fromIterable(result.messages)) // Never the pending overlay.
      case MessagesAncestors.method =>
        for {
          request <- params.flatMap(_.as[MessagesAncestors.Params].toOption)
          page <- value.as[MessagesAncestors.Result].toOption
          messages = page.messages
          if messages.nonEmpty && messages.size <= request.maxMessages && messages
            .map(_.id)
            .distinct
            .size == messages.size &&
            messages.last.id == request.head && page.toJson.getBytes(UTF_8).length <= request.maxBytes &&
            messages.sliding(2).forall(pair => pair.size < 2 || pair.last.parentId.contains(pair.head.id)) &&
            page.next == messages.head.parentId.filterNot(request.stopBefore.contains)
        } yield messages
      case BranchesSubmit.method =>
        value.as[BranchOutcome].toOption.map {
          case result: BranchOutcome.Succeeded => result.newMessages
          case result: BranchOutcome.Failed    => result.newMessages
        }
      case AgentsInvoke.method =>
        value.as[Message].toOption.map(message => zio.Chunk(MessageSnapshot.complete(message)))
      case _ => None
    }
    snapshots.filter(_.nonEmpty).foreach(publishMessages)
  }

  private def terminate(error: Throwable): Unit = {
    generation += 1
    publishMessages(zio.Chunk.empty)
    openingTimer.foreach(clearTimeout)
    openingTimer = None
    val previous = socket
    socket = None
    ready.tryFailure(error)
    pending.values.foreach { entry =>
      entry.timer.foreach(clearTimeout)
      entry.result.tryFailure(error)
    }
    pending.clear()
    eventListeners.clear()
    eventDelivery.clear()
    queuedEventDeliveries = 0
    audioListeners.clear()
    previous.foreach(_.close())
    onDisconnect(error)
  }
}

private[webharness] final case class EventSubscription(
    result: Future[EventsSubscribe.Result],
    cancel: () => Unit,
    onPage: (EventsSubscribe.Result => Unit) => Unit = _ => ()
)

private[webharness] object EventSubscription {
  // Browser-side bounds for buffered bootstrap events and provisional publication operations.
  val MaxBufferedEvents = 128
  val MaxBufferedBytes = 2L * 1024 * 1024
}

object OrchestratorWSClient {
  final class RpcException(val error: JsonRpc.Error) extends RuntimeException(error.message)

  def canChat(info: Initialize.Result): Boolean =
    info.methods.contains(TurnSubmit.method)

  def claimedUser(name: String): Option[UserId] =
    Option.when(name.trim.nonEmpty)(UserId(name.trim))

  private[webharness] trait Socket {
    def send(text: String): Unit
    def close(): Unit
  }

  /** Browser close metadata. The reason is bounded, single-line text, never interpreted as HTML. */
  final class SocketClosed(val code: Int, reason: String, val wasClean: Boolean)
      extends RuntimeException(
        s"WebSocket /rpc closed (code=$code, clean=$wasClean): ${reason.filterNot(_.isControl).take(160) match {
            case ""    => "No close reason supplied"
            case value => value
          }}"
      )
  final class ConnectionTimeout extends RuntimeException("Connection timed out")
  final class RequestTimeout(val method: String) extends RuntimeException("Request timed out")

  private[webharness] def retryable(error: Throwable): Boolean = error match {
    case closed: SocketClosed    => Set(1000, 1001, 1005, 1006, 1011, 1012, 1013).contains(closed.code)
    case _: ConnectionTimeout    => true
    case timeout: RequestTimeout => timeout.method == Initialize.method
    case _                       => false
  }

  private[webharness] final case class Events(
      opened: () => Unit,
      message: String => Unit,
      closed: SocketClosed => Unit
  )

  private[webharness] def browserSocket(endpoint: String, events: Events): Socket = {
    val socket = new dom.WebSocket(endpoint)
    socket.onopen = _ => events.opened()
    socket.onmessage = event =>
      if js.typeOf(event.data.asInstanceOf[js.Any]) == "string" then events.message(event.data.asInstanceOf[String])
      else events.closed(new SocketClosed(1003, "Unexpected binary server message", false))
    socket.onclose = event => events.closed(new SocketClosed(event.code, event.reason, event.wasClean))
    // ErrorEvent has no close metadata. Wait for onclose instead of destroying its more useful diagnosis.
    socket.onerror = _ => dom.console.warn("[web-harness] WebSocket /rpc transport error; awaiting close details.")
    new Socket {
      def send(text: String): Unit = socket.send(text)
      def close(): Unit = socket.close()
    }
  }

  def defaultEndpoint: String =
    s"${if dom.window.location.protocol == "https:" then "wss" else "ws"}://${dom.window.location.host}/rpc"

  private def decodeBase64(value: String): Array[Byte] = {
    val binary = js.Dynamic.global.atob(value).asInstanceOf[String]
    Array.tabulate(binary.length)(index => binary.charAt(index).toByte)
  }
}
