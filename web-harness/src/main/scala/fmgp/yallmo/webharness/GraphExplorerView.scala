package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.orchestration.{EventSession, SessionId}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.tool.FunctionCallId
import java.nio.charset.StandardCharsets.UTF_8
import org.scalajs.dom
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.annotation.JSGlobal
import scala.util.{Failure, Success}
import zio.json.*

private[webharness] object GraphExplorerView {
  import GraphExplorerSessions.Status as SessionsStatus

  @js.native
  private trait LiveGraph extends js.Object {
    def append(headers: js.Array[js.Dynamic], sessions: js.Array[js.Dynamic]): Unit = js.native
    def jump(id: String): Unit = js.native
    def state(status: String): Unit = js.native
    def dispose(): Unit = js.native
  }

  @js.native
  @JSGlobal("yallmoGraphExplorer")
  private object Browser extends js.Object {
    def mount(
        host: dom.Element,
        readBody: js.Function1[String, js.Promise[String]],
        loadAll: js.Function0[Unit],
        retry: js.Function0[Unit],
        onCapacity: js.Function0[Unit],
        loadRegion: js.Function2[String, String, js.Promise[Unit]]
    ): LiveGraph = js.native
  }

  private val AutomaticLimit = 512

  private enum Status(val wire: String) {
    case Loading extends Status("loading")
    case More extends Status("more")
    case All extends Status("all")
    case Done extends Status("done")
    case Empty extends Status("empty")
    case Capacity extends Status("capacity")
    case Error extends Status("error")
  }

  def apply(
      connected: Signal[Boolean],
      refreshes: EventStream[Unit],
      currentVersion: () => Option[Long],
      client: OrchestratorWSClient,
      loadPage: (Long, MessagesPage.Params, () => Boolean) => Future[MessagesPage.Result],
      getMessage: MessageId => Future[MessageSnapshot],
      sessions: GraphExplorerSessions,
      notify: UiNotice => Unit
  )(using ExecutionContext): HtmlElement = {
    var connection = Option.empty[Connection]
    def stop(): Unit = {
      connection.foreach(_.dispose())
      connection = None
    }

    div(
      idAttr := "graph-explorer",
      cls := "gx-live-host",
      width := "100%",
      height := "100%",
      minHeight := "0",
      onMountBind { context =>
        connected.distinct --> { online =>
          if !online then stop()
          else
            currentVersion().foreach { version =>
              if !connection.exists(_.version == version) then {
                stop()
                val live =
                  new Connection(context.thisNode.ref, version, currentVersion, client, loadPage, getMessage, sessions, notify)
                connection = Some(live)
                live.start()
              }
            }
        }
      },
      onUnmountCallback(_ => stop()),
      refreshes --> (_ => connection.foreach(_.refresh())),
      sessions.more.events --> (_ => connection.foreach(_.loadSessions())),
      sessions.select.events --> (id => connection.foreach(_.selectSession(id)))
    )
  }

  private final class Connection(
      host: dom.Element,
      val version: Long,
      currentVersion: () => Option[Long],
      client: OrchestratorWSClient,
      loadPage: (Long, MessagesPage.Params, () => Boolean) => Future[MessagesPage.Result],
      getMessage: MessageId => Future[MessageSnapshot],
      sessions: GraphExplorerSessions,
      notify: UiNotice => Unit
  )(using ExecutionContext) {
    private val ids = mutable.Set.empty[MessageId]
    private val branchCursors = mutable.Map.empty[MessageId, MessagesPage.Cursor]
    private val scope = SubscriptionScope.Graph()
    private var disposed = false
    private var status = Status.Loading
    private var loadEverything = false
    private var before = Option.empty[MessagesPage.Cursor]
    private var historyExhausted = false
    private var historyLoaded = 0
    private var reconcile = false
    private var pageEpoch = 0L
    private var paging = false
    private var eventEpoch = 0L
    private var subscription = Option.empty[EventSubscription]
    private var subscribed = false
    private var early = Vector.empty[EventsUpdate.Params]
    private var earlyBytes = 0L
    private var sessionAfter = Option.empty[SessionId]
    private var sessionPageUpdates = Option.empty[mutable.Map[SessionId, SessionsPage.Pointer]]
    private final class SessionJump(val session: SessionId, val head: MessageId)
    private var pendingJump = Option.empty[SessionJump]

    private val graph = Browser.mount(
      host,
      id => readBody(id),
      () => loadAll(),
      () => retry(),
      () => capacity(),
      (kind, id) => loadRegion(kind, id)
    )

    def start(): Unit = {
      graph.state(Status.Loading.wire)
      subscribe()
    }

    def dispose(): Unit = {
      disposed = true
      stopSubscription()
      sessions.state.set(GraphExplorerSessions.State())
      ids.clear()
      branchCursors.clear()
      graph.dispose()
    }

    private def active(): Boolean = !disposed && currentVersion().contains(version)

    private def show(next: Status): Unit = if status != next then {
      status = next
      graph.state(next.wire)
    }

    private def readBody(id: String): js.Promise[String] = {
      def stale = new IllegalStateException("Graph Explorer is no longer active")
      val body = if !active() then Future.failed(stale)
      else
        MessageId.from(id).toOption.filter(ids.contains) match {
          case Some(messageId) =>
            getMessage(messageId).map { snapshot =>
              if !active() then throw stale
              snapshot.content.getOrElse("")
            }
          case None => Future.failed(new IllegalArgumentException("Message is not loaded in Graph Explorer"))
        }
      body.toJSPromise
    }

    private def append(
        messages: Iterator[MessageSnapshot],
        details: Map[MessageId, MessagesPage.Detail] = Map.empty,
        sessions: Seq[EventSession] = Seq.empty
    ): Unit = {
      val headers = new js.Array[js.Dynamic]()
      messages.foreach { header =>
        val detail = details.get(header.id)
        if ids.add(header.id) || detail.nonEmpty then {
          val record = js.Dynamic.literal(
            id = MessageId.value(header.id),
            parentId = header.parentId.map(MessageId.value).orNull,
            agentId = AgentId.value(header.agentId),
            timestamp = header.timestamp.toString,
            role = header.role,
            toolName = header.toolName.map(_.value).orNull,
            toolCallId = header.toolCallId.map(FunctionCallId.value).orNull
          )
          detail.foreach { metadata =>
            record.updateDynamic("childCount")(metadata.childCount)
            record.updateDynamic("sessions")(
              metadata.sessions.iterator
                .map(pointer => js.Dynamic.literal(id = pointer.id.value, title = pointer.title.orNull))
                .toJSArray
            )
            record.updateDynamic("moreSessions")(metadata.moreSessions)
            record.updateDynamic("pairedWithParent")(metadata.pairedWithParent)
          }
          headers.push(record)
        }
      }
      val moves = sessions.iterator.map[js.Dynamic] { session =>
        js.Dynamic.literal(
          id = session.id.value,
          title = session.info.flatMap(_.title).orNull,
          head = session.head.map(MessageId.value).orNull
        )
      }.toJSArray
      if headers.nonEmpty || moves.nonEmpty then graph.append(headers, moves)
    }

    private def appendPage(page: MessagesPage.Result, messages: Iterator[MessageSnapshot]): Unit =
      append(messages, page.graph.iterator.flatten.map(detail => detail.id -> detail).toMap)

    private def activeSessions(): Boolean = active() && subscribed && status != Status.Capacity

    private def upsertSessionRows(
        rows: Vector[SessionsPage.Pointer],
        pointers: scala.collection.Map[SessionId, SessionsPage.Pointer]
    ): Vector[SessionsPage.Pointer] =
      if pointers.isEmpty then rows
      else {
        val incoming = pointers.valuesIterator.toVector.sortBy(_.id.value).iterator.buffered
        val merged = Vector.newBuilder[SessionsPage.Pointer]
        rows.foreach { row =>
          while incoming.hasNext && incoming.head.id.value < row.id.value do merged += incoming.next()
          merged += (if incoming.hasNext && incoming.head.id == row.id then incoming.next() else row)
        }
        merged ++= incoming
        merged.result()
      }

    def loadSessions(): Unit =
      if activeSessions() && sessionPageUpdates.isEmpty && sessions.state.now().status != SessionsStatus.Done then {
        val updates = mutable.Map.empty[SessionId, SessionsPage.Pointer]
        sessionPageUpdates = Some(updates)
        def current(): Boolean = activeSessions() && sessionPageUpdates.exists(_ eq updates)
        sessions.state.update(_.copy(status = SessionsStatus.Loading))
        val params = SessionsPage.Params(after = sessionAfter, limit = 32)
        client.sessionPage(params, () => !current()).onComplete {
          case Success(page) if current() =>
            sessionPageUpdates = None
            sessionAfter = page.next
            val pointers = mutable.Map.from(page.sessions.iterator.map(pointer => pointer.id -> pointer))
            pointers ++= updates.iterator.filter { case (id, _) => sessionAfter.forall(id.value <= _.value) }
            sessions.state.update(s =>
              s.copy(
                rows = upsertSessionRows(s.rows, pointers),
                status = if sessionAfter.nonEmpty then SessionsStatus.More else SessionsStatus.Done
              )
            )
          case Failure(_) if current() =>
            sessionPageUpdates = None
            sessions.state.update(_.copy(status = SessionsStatus.Failed))
          case _ => ()
        }
      }

    private def updateSessions(changes: Seq[EventSession]): Unit = if changes.nonEmpty then {
      val pointers = changes.iterator.map { session =>
        session.id -> SessionsPage.Pointer(
          session.id,
          session.head,
          session.info.flatMap(_.title),
          session.meta.exists(_.archivedAt.nonEmpty)
        )
      }.toMap
      // An in-flight page may cover more IDs than the current cursor.
      sessionPageUpdates.foreach(_ ++= pointers)
      if pendingJump.exists(jump => pointers.get(jump.session).exists(_.head != Some(jump.head))) then pendingJump = None
      sessions.state.update { s =>
        val covered = if s.status == SessionsStatus.Done then pointers
        else pointers.filter { case (id, _) => sessionAfter.exists(id.value <= _.value) }
        s.copy(rows = upsertSessionRows(s.rows, covered))
      }
    }

    def selectSession(id: SessionId): Unit = if activeSessions() then {
      sessions.state.now().rows.find(_.id == id).flatMap(_.head).foreach { head =>
        val request = new SessionJump(id, head)
        pendingJump = Some(request)
        def current(): Boolean = activeSessions() && pendingJump.contains(request)
        def jump(): Unit = {
          pendingJump = None
          graph.jump(MessageId.value(head))
          sessions.state.update(_.copy(selected = Some(id)))
        }
        if ids.contains(head) then jump()
        else loadPage(version, MessagesPage.Params(graph = true, head = Some(head)), current).onComplete {
          case Success(page) if current() =>
            appendPage(page, page.messages.iterator)
            if current() then jump()
          case Failure(_) if current() =>
            pendingJump = None
            notify(UiNotice("Could not jump to the session head. Select the session to retry.", "warn"))
          case _ => ()
        }
      }
    }

    private def loadRegion(kind: String, rawId: String): js.Promise[Unit] = {
      def activeRegion(): Boolean = active() && status != Status.Capacity
      def retired = new IllegalStateException("Graph Explorer region is no longer active")
      val result = if !activeRegion() then Future.failed(retired)
      else
        MessageId.from(rawId).flatMap { id =>
          kind match {
            case "head"   => Right(MessagesPage.Params(graph = true, head = Some(id)))
            case "parent" => Right(MessagesPage.Params(before = branchCursors.get(id), graph = true, parent = Some(id)))
            case _        => Left("Unknown Graph Explorer region")
          }
        }.fold(
          reason => Future.failed(new IllegalArgumentException(reason)),
          params => loadPage(version, params, activeRegion).map { page =>
            if !activeRegion() then throw retired
            appendPage(page, page.messages.iterator)
            params.parent.foreach { parent =>
              page.next match {
                case Some(cursor) => branchCursors.update(parent, cursor)
                case None         => branchCursors.remove(parent)
              }
            }
          }
        )
      result.toJSPromise
    }

    private def refreshLiveMetadata(messages: Seq[MessageSnapshot], activeRead: () => Boolean): Unit =
      if messages.exists { header =>
        header.role match {
          case "tool_call" | "tool_result" | "reasoning" => true
          case _                                         => false
        }
      } then {
        val limit = math.min(MessagesPage.MaxMessages, messages.size + 1)
        val params = MessagesPage.Params(limit = limit, graph = true, head = Some(messages.last.id))
        loadPage(version, params, activeRead).foreach { page =>
          if activeRead() then appendPage(page, page.messages.iterator.filter(header => ids.contains(header.id)))
        }
      }

    private def loadingStatus: Status = if loadEverything then Status.All else Status.Loading

    private def loadAll(): Unit = if active() && status == Status.More then {
      loadEverything = true
      advance()
    }

    private def retry(): Unit = if active() && status == Status.Error then {
      show(loadingStatus)
      if subscription.isEmpty then subscribe() else advance()
    }

    private def capacity(): Unit = if active() && status != Status.Capacity then {
      stopSubscription()
      show(Status.Capacity)
    }

    def refresh(): Unit = if active() && status != Status.Capacity then {
      reconcile = true
      pageEpoch += 1
      if status == Status.Error then retry() else advance()
    }

    private def advance(): Unit =
      if active() && subscribed && !paging && status != Status.Error && status != Status.Capacity then {
        if !reconcile && historyExhausted then show(if ids.isEmpty then Status.Empty else Status.Done)
        else if !reconcile && !loadEverything && historyLoaded >= AutomaticLimit then show(Status.More)
        else {
          val reconciling = reconcile && historyLoaded > 0
          val epoch = pageEpoch
          def activePage(): Boolean = active() && subscribed && pageEpoch == epoch
          paging = true
          show(loadingStatus)
          val params = MessagesPage.Params(before = if reconcile then None else before, graph = true)
          loadPage(version, params, activePage).onComplete { result =>
            paging = false
            if activePage() then
              result match {
                case Success(page) =>
                  reconcile = false
                  if reconciling then appendPage(page, page.messages.iterator)
                  else {
                    val accepted = if loadEverything then page.messages else page.messages.take(AutomaticLimit - historyLoaded)
                    appendPage(page, accepted.iterator)
                    historyLoaded += accepted.size
                    // If the automatic limit split this page, resume after the last admitted header.
                    before = if accepted.size == page.messages.size then page.next
                    else accepted.lastOption.map(header => MessagesPage.Cursor(header.timestamp, header.id))
                    historyExhausted = before.isEmpty
                  }
                case Failure(_) => show(Status.Error)
              }
            advance()
          }
        }
      }

    private def stopSubscription(): Unit = {
      eventEpoch += 1
      subscribed = false
      subscription.foreach(_.cancel())
      subscription = None
      early = Vector.empty
      earlyBytes = 0L
      sessionAfter = None
      sessionPageUpdates = None
      pendingJump = None
      if !disposed then sessions.state.update(_.copy(rows = Vector.empty, status = SessionsStatus.Unavailable))
    }

    private def subscribe(): Unit = {
      val epoch = eventEpoch
      def valid: Boolean = active() && eventEpoch == epoch
      var baseline = Option.empty[EventsSubscribe.Result]
      var sequence = 0L

      def fail(): Unit = if valid then {
        stopSubscription()
        reconcile = true
        pageEpoch += 1
        show(Status.Error)
      }

      def applyEvent(event: EventsUpdate.Params, initial: EventsSubscribe.Result): Unit = if valid then {
        if event.subscriptionId != initial.subscriptionId || event.nonce != initial.nonce || event.streamId != initial.streamId ||
          event.sequence != sequence + 1
        then fail()
        else {
          sequence = event.sequence
          event.change match {
            case EventChange.Confirmed(_, messages, sessionChanges) =>
              updateSessions(sessionChanges)
              append(messages.iterator, sessions = sessionChanges)
              refreshLiveMetadata(messages, () => valid && status != Status.Capacity)
              if status == Status.Empty && ids.nonEmpty then show(Status.Done)
            case _: EventChange.Pending   => ()
            case _: EventChange.Uncertain =>
              reconcile = true
              pageEpoch += 1
              advance()
            case _ => fail()
          }
        }
      }

      val handle = client.subscribeEvents(
        event =>
          if valid then
            baseline match {
              case Some(initial) => applyEvent(event, initial)
              case None          =>
                earlyBytes += event.toJson.getBytes(UTF_8).length.toLong
                if early.size >= EventSubscription.MaxBufferedEvents || earlyBytes > EventSubscription.MaxBufferedBytes
                then fail()
                else early :+= event
            },
        scope
      )
      if valid then subscription = Some(handle) else handle.cancel()
      handle.result.onComplete {
        case Success(initial) if valid =>
          if initial.scope != scope || initial.subscriptionId.isEmpty || initial.nonce.isEmpty || initial.streamId.isEmpty ||
            initial.startSequence < 0 || initial.messages.nonEmpty || initial.sessions.nonEmpty || initial.pending.nonEmpty ||
            initial.historyDeferred || initial.historyHeads.nonEmpty || initial.next.nonEmpty || initial.activity.nonEmpty
          then fail()
          else {
            baseline = Some(initial)
            sequence = initial.startSequence
            early.foreach(applyEvent(_, initial))
            early = Vector.empty
            earlyBytes = 0L
            if valid then {
              subscribed = true
              advance()
              loadSessions()
            }
          }
        case Failure(_) => fail()
        case _          => ()
      }
    }
  }
}
