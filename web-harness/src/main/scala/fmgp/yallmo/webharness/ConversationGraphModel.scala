package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.Var
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.orchestration.{EventSession as PublishedSession, SessionInfo, SessionMetadata, SessionSummary}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success}
import zio.json.*

private[webharness] final case class GraphSessionNode(
    id: String,
    head: Option[String],
    error: Option[String] = None,
    info: Option[SessionInfo] = None,
    meta: Option[SessionMetadata] = None
)
private[webharness] final case class GraphSnapshot(
    messages: List[MessageSnapshot],
    sessions: List[GraphSessionNode],
    confirmedMessageIds: Set[MessageId] = Set.empty
)

/** Inventory previews may be incomplete. Only displaySnapshot is safe for allocating graph positions: it retains the
  * previous completed baseline during pagination and follows accepted live updates after bootstrap.
  */
private[webharness] final case class GraphLoadState(
    snapshot: Option[GraphSnapshot] = None,
    loading: Boolean = false,
    error: Option[String] = None,
    displaySnapshot: Option[GraphSnapshot] = None
)

/** One generation owns bootstrap, bounded early notifications and live deltas. Recovery only repeats reads. */
private[webharness] final class ConversationGraphModel(
    subscribe: (EventsUpdate.Params => Unit) => EventSubscription,
    connectionVersion: () => Long,
    connected: () => Boolean = () => true,
    visible: () => Boolean = () => true,
    updateSummaries: List[SessionSummary] => Unit = _ => ()
)(using ExecutionContext) {
  import EventSubscription.{MaxBufferedBytes, MaxBufferedEvents}
  val state = Var(GraphLoadState())
  private var enabled = false
  private var live = true
  private var epoch = 0L
  private var subscription = Option.empty[EventSubscription]
  private var confirmed = Map.empty[MessageId, MessageSnapshot]
  private var pending = Map.empty[String, EventPending]
  private var baselineConnection = Option.empty[Long]
  private var sessions = Map.empty[String, PublishedSession]
  // Own acknowledged metadata can merge while Live is paused, without changing event revisions or session heads.
  private var titleOverrides = Map.empty[String, SessionSummary]

  def acceptTitleInfo(snapshot: SessionState): Unit = if enabled then {
    val id = snapshot.id.value
    if titleOverrides.get(id).forall(_.meta.fold(0L)(_.revision) <= snapshot.meta.fold(0L)(_.revision)) then
      titleOverrides += id -> SessionSummary(
        snapshot.id,
        snapshot.messageCount,
        snapshot.agentIds,
        snapshot.meta,
        snapshot.info
      )
    if state.now().snapshot.nonEmpty then publish()
  }

  /** Apply our acknowledged pointer edit even while Live is paused. Stream revisions remain stream-owned. */
  def acceptSessionHead(snapshot: SessionState): Unit = if enabled then {
    sessions.get(snapshot.id.value).foreach { session =>
      sessions += snapshot.id.value -> session.copy(
        head = snapshot.head,
        messageCount = snapshot.messageCount,
        agentIds = snapshot.agentIds,
        canContinue = snapshot.canContinue,
        error = None
      )
      acceptTitleInfo(snapshot)
    }
  }

  /** A locally acknowledged creation can appear while Live is paused. Never overwrite a newer stream observation. */
  def acceptCreatedSession(snapshot: SessionState): Unit = if enabled then {
    if !sessions.contains(snapshot.id.value) then {
      sessions += snapshot.id.value -> PublishedSession(
        snapshot.id,
        snapshot.agentIds,
        snapshot.messageCount,
        snapshot.head,
        0L,
        meta = snapshot.meta,
        info = snapshot.info,
        canContinue = snapshot.canContinue
      )
      publish()
    }
  }

  /** Reuse Chat's canonical feed for local session replies, even while the all-session graph feed is paused. */
  def acceptSessionSnapshot(snapshot: SessionSnapshot, revision: Long): Unit = if enabled then {
    confirmed ++= snapshot.messages.map(message => message.id -> message)
    if sessions.get(snapshot.id.value).forall(_.revision <= revision) then
      sessions += snapshot.id.value -> PublishedSession(
        snapshot.id,
        snapshot.agentIds,
        snapshot.messages.size.toLong,
        snapshot.messages.lastOption.map(_.id),
        revision,
        meta = snapshot.meta,
        info = snapshot.info,
        canContinue = snapshot.canContinue
      )
    publish()
  }

  private def eligible: Boolean = enabled && live && connected() && visible()

  /** A paused, completed baseline is usable on its original connection. Previews and optimistic artifacts are not
    * evidence of a session path. The server checks tool identities and revalidates the saved context at admission.
    */
  def generationActions(id: MessageId, branchMessages: List[MessageSnapshot] = Nil): List[ChatGeneration] = {
    if !enabled || !connected() || !visible() || !baselineConnection.contains(connectionVersion()) then Nil
    else {
      val inventory = confirmed ++ branchMessages.iterator.map(m => m.id -> m)
      inventory.get(id).toList.flatMap { message =>
        sessions.valuesIterator
          .filter(s => message.role == "assistant" || (s.canContinue && s.head.contains(id)))
          .filterNot(s => pending.valuesIterator.exists(_.origin.exists(_.sessionId == s.id)))
          .flatMap(ChatSessionFeed.snapshot(_, inventory))
          .filter(_.messages.exists(_.id == id))
          .flatMap(session => ChatGeneration.actions(session, None).get(id))
          .toList
          .sortBy(_.source.value)
      }
    }
  }

  def isConfirmed(id: MessageId): Boolean = confirmed.contains(id)
  def enable(): Unit = enabled = true
  def disable(): Unit = { enabled = false; stop() }
  private def stop(): Unit = {
    epoch += 1
    subscription.foreach(_.cancel())
    subscription = None
    state.update(_.copy(loading = false))
  }
  def setLive(value: Boolean): Unit = if live != value then {
    live = value
    eligibilityChanged()
  }
  def eligibilityChanged(): Unit = if eligible then {
    if subscription.isEmpty then refresh()
  } else stop()
  def refresh(): Unit = if eligible then start(recoveries = 1)

  private def publish(loading: Boolean = state.now().loading, updateDisplay: Boolean = true): Unit = {
    val values = sessions.values.toList.sortBy(_.id.value).map { session =>
      titleOverrides.get(session.id.value) match {
        case Some(own) if own.meta.fold(0L)(_.revision) > session.meta.fold(0L)(_.revision) =>
          session.copy(meta = own.meta, info = own.info)
        case Some(_) =>
          titleOverrides -= session.id.value
          session
        case None => session
      }
    }
    val snapshot = GraphSnapshot(
      (confirmed.values.toList ++ pending.valuesIterator.flatMap(_.messages))
        .distinctBy(_.id)
        .sortBy(m => (m.timestamp.toString, MessageId.value(m.id))),
      values.map(s => GraphSessionNode(s.id.value, s.head.map(MessageId.value), s.error, s.info, s.meta)),
      confirmed.keySet
    )
    state.set(
      GraphLoadState(
        Some(snapshot),
        loading = loading,
        displaySnapshot = if loading || !updateDisplay then state.now().displaySnapshot else Some(snapshot)
      )
    )
    updateSummaries(values.map(s => SessionSummary(s.id, s.messageCount, s.agentIds, s.meta, s.info)))
  }

  private def start(recoveries: Int): Unit = {
    stop()
    baselineConnection = None
    val current = epoch
    val connection = connectionVersion()
    def valid: Boolean = eligible && current == epoch && connection == connectionVersion()
    var baseline = Option.empty[EventsSubscribe.Result]
    var early = Vector.empty[EventsUpdate.Params]
    var earlyBytes = 0L
    var sequence = 0L
    def invalid(reason: String): Unit = if valid then {
      baselineConnection = None
      stop()
      // Optimistic observations are not confirmed inventory. Remove ghosts even if recovery fails.
      pending = Map.empty
      if state.now().snapshot.nonEmpty then publish(updateDisplay = state.now().displaySnapshot.nonEmpty)
      state.update(_.copy(error = Some(reason)))
      if recoveries > 0 && eligible then start(recoveries - 1)
    }
    def applyEvent(event: EventsUpdate.Params): Unit = if valid then
      baseline.foreach { initial =>
        if event.subscriptionId != initial.subscriptionId || event.streamId != initial.streamId || event.nonce != initial.nonce
        then invalid("Graph stream changed. Refresh to recover.")
        else if event.sequence > sequence then {
          if event.sequence != sequence + 1 then invalid("Graph event gap. Refresh to recover.")
          else {
            sequence = event.sequence
            event.change match {
              case EventChange.Pending(id, messages) =>
                val observations = messages.toList.filterNot(m => confirmed.contains(m.id))
                if observations.nonEmpty then pending += id -> EventPending(id, observations, event.origin)
                else pending -= id
                if pending.size > MaxBufferedEvents || pending.valuesIterator.map { operation =>
                    operation.toJson.getBytes(UTF_8).length.toLong
                  }.sum > MaxBufferedBytes
                then invalid("Graph pending buffer overflow. Refresh to recover.")
                else publish()
              case EventChange.Confirmed(id, messages, changes) =>
                pending -= id
                confirmed ++= messages.map(m => m.id -> m)
                changes.foreach { value =>
                  if sessions.get(value.id.value).forall(_.revision < value.revision) then
                    sessions += value.id.value -> value
                }
                publish()
              case _: EventChange.Activity   => invalid("Unexpected activity in transcript-only subscription.")
              case _: EventChange.Referenced => invalid("Unresolved graph event reference.")
              case EventChange.Uncertain(_)  => invalid("Graph outcome uncertain. Refresh to recover.")
            }
          }
        }
      }
    state.update(_.copy(loading = true, error = None))
    val handle = subscribe { event =>
      if valid then
        baseline match {
          case Some(_) => applyEvent(event)
          case None    =>
            earlyBytes += event.toJson.getBytes(UTF_8).length.toLong
            if early.size >= MaxBufferedEvents || earlyBytes > MaxBufferedBytes then
              invalid("Graph bootstrap buffer overflow. Refresh to recover.")
            else early :+= event
        }
    }
    if valid then subscription = Some(handle) else handle.cancel()
    val previousSessions = sessions
    var incomingSessions = Map.empty[String, PublishedSession]
    handle.onPage { page =>
      if valid then {
        confirmed ++= page.messages.map(m => m.id -> m)
        incomingSessions ++= page.sessions.map(s => s.id.value -> s)
        sessions = previousSessions ++ incomingSessions
        // Progressive pages are inventory previews, not a complete graph layout baseline.
        publish(loading = true)
      }
    }
    handle.result.onComplete {
      case Success(initial)
          if valid && (initial.subscriptionId.isEmpty || initial.streamId.isEmpty || initial.startSequence < 0 || initial.pending.size > MaxBufferedEvents) =>
        invalid("Invalid graph baseline. Refresh to recover.")
      case Success(initial) if valid =>
        baseline = Some(initial)
        sequence = initial.startSequence
        // Retain confirmed disconnected branches; only the optimistic overlay is replaceable.
        confirmed ++= initial.messages.map(m => m.id -> m)
        pending = initial.pending
          .map(p => p.operationId -> p.copy(messages = p.messages.filterNot(m => confirmed.contains(m.id))))
          .toMap
        baselineConnection = Some(connection)
        sessions = initial.sessions.map(s => s.id.value -> s).toMap
        publish(loading = false)
        early.foreach(applyEvent)
        early = Vector.empty
      case Failure(error) if valid =>
        stop()
        state.update(_.copy(error = Some(Option(error.getMessage).getOrElse("Graph subscription failed"))))
      case _ => ()
    }
  }
}
