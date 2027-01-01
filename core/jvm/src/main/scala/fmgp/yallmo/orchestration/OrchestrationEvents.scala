package fmgp.yallmo.orchestration

import fmgp.yallmo.model.{Message, YallmoError}
import fmgp.yallmo.tool.FunctionCallId
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID
import zio.*
import zio.json.*

/** One storage owner's ephemeral fan-out and session-admission authority. No history, authoring replay, or
  * cross-process filesystem watch. Admission changes publish atomically without holding a turn-length lock.
  */
final class OrchestrationEvents private (
    private[orchestration] val mutationGate: Semaphore,
    state: Ref.Synchronized[OrchestrationEvents.State],
    private[orchestration] val executionOrigin: FiberRef[Option[EventOrigin]]
) {
  import OrchestrationEvents.*

  val streamId: String = UUID.randomUUID().toString

  /** Register before reading inventory. History scopes retain pending writes begun before registration. */
  def subscribe: IO[String, Subscription] = subscribe(EventScope.All)

  def subscribe(scope: EventScope, includeActivity: Boolean = false): IO[String, Subscription] =
    for {
      queue <- Queue.dropping[(SequencedEventUpdate, Long)](MaxQueuedEvents)
      failed <- Promise.make[Nothing, String]
      bytes <- Ref.Synchronized.make(0L)
      bootstrap <- Ref.make(Chunk.empty[PendingObservation])
      subscription <- state.modifyZIO { current =>
        val includePending = scope match {
          case EventScope.All | EventScope.Session(_)                       => true
          case EventScope.Messages | EventScope.Graph | EventScope.Sessions => false
        }
        if current.subscribers.size >= MaxSubscribers || (includePending && current.untrackedPending > 0)
        then ZIO.fail("Event capacity exceeded; resubscribe")
        else {
          val pending =
            if includePending then Chunk.fromIterable(current.pending.values).filter(p => accepts(scope, p.origin))
            else Chunk.empty
          val id = UUID.randomUUID().toString
          val subscription =
            new Subscription(id, current.sequence, scope, includeActivity, bootstrap, queue, failed, bytes, this)
          bootstrap
            .set(pending)
            .as((subscription, current.copy(subscribers = current.subscribers.updated(id, subscription))))
        }
      }
    } yield subscription

  /** The admission set and its publication share one serialized state transition. No turn-length lock is held. Callers
    * must acquire/release uninterruptibly (normally via acquireReleaseWith).
    */
  def tryAcquireSessions(ids: Set[SessionId]): UIO[Boolean] =
    state.modifyZIO { current =>
      if ids.exists(current.running.contains) then ZIO.succeed((false, current))
      else activityTransition(current, ids, running = true).map(next => (true, next))
    }

  def releaseSessions(ids: Set[SessionId]): UIO[Unit] =
    state.updateZIO(current => activityTransition(current, ids, running = false))

  def runningSessions: UIO[Set[SessionId]] = state.get.map(_.running)

  /** Registered subscriptions buffer transitions before this read. Its own revision fences older buffered activity,
    * independently of the storage snapshot's pointer revision and the subscription-local delivery sequence.
    */
  def activitySnapshot(scope: EventScope): UIO[SessionActivitySnapshot] = state.get.map { current =>
    val selected = scope match {
      case EventScope.Session(id) => current.running.filter(_ == id)
      case _                      => current.running
    }
    SessionActivitySnapshot(current.sequence, selected.toSeq.sortBy(_.value))
  }

  private def activityTransition(current: State, ids: Set[SessionId], running: Boolean): UIO[State] = {
    val revision = current.sequence + 1
    val change = EventUpdate.Activity(ids.toSeq.sortBy(_.value), running, revision)
    broadcast(current, SequencedEventUpdate(revision, change)).as(
      current.copy(sequence = revision, running = if running then current.running ++ ids else current.running -- ids)
    )
  }

  private def remove(id: String): UIO[Unit] =
    state.update(current => current.copy(subscribers = current.subscribers - id))

  private[orchestration] def begin(
      messages: Seq[Message],
      origin: Option[EventOrigin] = None
  ): UIO[EventUpdate.Pending] =
    state.modify { current =>
      val pending = new EventUpdate.Pending(UUID.randomUUID().toString, messages.map(EventMessage.from))
      val size = publicBytes(pending.messages) + originBytes(origin)
      val overflow = current.pending.size >= MaxPendingEvents || current.pendingBytes + size > MaxPendingBytes
      val next = if overflow then current.copy(untrackedPending = current.untrackedPending + 1)
      else
        current.copy(
          pending = current.pending.updated(pending.operationId, PendingObservation(pending, origin)),
          pendingBytes = current.pendingBytes + size
        )
      (pending, next)
    }

  private[orchestration] def pending(value: EventUpdate.Pending, origin: Option[EventOrigin] = None): UIO[Unit] =
    publish(value, origin)

  private[orchestration] def complete(
      pending: EventUpdate.Pending,
      confirmed: Boolean,
      sessions: Chunk[Session],
      origin: Option[EventOrigin] = None,
      ancestors: Map[SessionId, Seq[EventMessage]] = Map.empty
  ): UIO[Unit] =
    state.updateZIO { current =>
      val sequence = current.sequence + 1
      val change =
        if confirmed then
          EventUpdate.Confirmed(pending.operationId, pending.messages, sessions.map(EventSession.from(_, sequence)))
        else EventUpdate.Uncertain(pending.operationId)
      broadcast(current, SequencedEventUpdate(sequence, change, origin), ancestors).as(
        current.copy(
          sequence = sequence,
          pending = current.pending - pending.operationId,
          pendingBytes = current.pendingBytes - current.pending
            .get(pending.operationId)
            .fold(0L)(p => publicBytes(p.change.messages) + originBytes(p.origin)),
          untrackedPending =
            current.untrackedPending - (if current.pending.contains(pending.operationId) then 0L else 1L)
        )
      )
    }

  private def publish(change: EventUpdate, origin: Option[EventOrigin]): UIO[Unit] =
    state.updateZIO { current =>
      val next = current.sequence + 1
      broadcast(current, SequencedEventUpdate(next, change, origin)).as(current.copy(sequence = next))
    }

  private def broadcast(
      current: State,
      event: SequencedEventUpdate,
      ancestors: Map[SessionId, Seq[EventMessage]] = Map.empty
  ): UIO[Unit] =
    ZIO.foreachDiscard(current.subscribers.values) { subscriber =>
      val selected = event.change match {
        case EventUpdate.Activity(ids, running, revision) =>
          val selectedIds = subscriber.scope match {
            case EventScope.Messages | EventScope.Graph => Seq.empty
            case EventScope.Session(id)                 => ids.filter(_ == id)
            case _                                      => ids
          }
          Option.when(subscriber.includeActivity && selectedIds.nonEmpty)(
            event.copy(change = EventUpdate.Activity(selectedIds, running, revision))
          )
        case _ =>
          subscriber.scope match {
            case EventScope.All      => Some(event)
            case EventScope.Messages =>
              event.change match {
                case EventUpdate.Confirmed(operation, messages, _) if messages.nonEmpty =>
                  Some(event.copy(change = EventUpdate.Confirmed(operation, messages, Chunk.empty)))
                case _: EventUpdate.Uncertain => Some(event)
                case _                        => None
              }
            case EventScope.Graph =>
              event.change match {
                case _: EventUpdate.Confirmed | _: EventUpdate.Uncertain => Some(event)
                case _                                                   => None
              }
            case EventScope.Sessions =>
              event.change match {
                case EventUpdate.Confirmed(operation, _, metadata) if metadata.nonEmpty =>
                  Some(event.copy(change = EventUpdate.Confirmed(operation, Chunk.empty, metadata)))
                case _: EventUpdate.Uncertain if event.origin.nonEmpty => Some(event)
                case _                                                 => None
              }
            case scope @ EventScope.Session(id) =>
              event.change match {
                case EventUpdate.Confirmed(operationId, messages, metadata) =>
                  val pointers = metadata.filter(_.id == id)
                  Option.when(accepts(scope, event.origin) || pointers.nonEmpty)(
                    event.copy(change =
                      EventUpdate.Confirmed(
                        operationId,
                        (messages.filter(_ => accepts(scope, event.origin)) ++ ancestors.getOrElse(id, Seq.empty))
                          .distinctBy(_.id),
                        pointers
                      )
                    )
                  )
                case _ => Option.when(accepts(scope, event.origin))(event)
              }
          }
      }
      ZIO.foreachDiscard(selected)(subscriber.offer)
    }

  /** Read snapshots under the same short mutation boundary, not under an agent-turn lock. A revision here dominates
    * buffered pointer events from before the snapshot; messages remain immutable and deduplicate by ID.
    */
  def snapshot[A](read: IO[YallmoError, A]): IO[YallmoError, (A, Long)] =
    mutationGate.withPermit(read.zip(state.get.map(_.sequence)))
}

object OrchestrationEvents {
  val MaxQueuedEvents = 128
  val MaxQueuedBytes: Long = 2L * 1024 * 1024
  val MaxSubscribers = 128
  val MaxPendingEvents = 128
  val MaxPendingBytes: Long = 2L * 1024 * 1024

  private final case class State(
      sequence: Long = 0L,
      pending: Map[String, PendingObservation] = Map.empty,
      pendingBytes: Long = 0L,
      untrackedPending: Long = 0L,
      subscribers: Map[String, Subscription] = Map.empty,
      running: Set[SessionId] = Set.empty
  )

  final case class PendingObservation(change: EventUpdate.Pending, origin: Option[EventOrigin])

  private def accepts(scope: EventScope, origin: Option[EventOrigin]): Boolean = scope match {
    case EventScope.All                                               => true
    case EventScope.Messages | EventScope.Graph | EventScope.Sessions => false
    case EventScope.Session(id)                                       => origin.exists(_.sessionId == id)
  }

  private def originBytes(origin: Option[EventOrigin]): Long =
    origin.fold(0L)(o =>
      256L + o.sessionId.value.getBytes(UTF_8).length.toLong * 6L +
        o.turnId.fold(0L)(_.getBytes(UTF_8).length.toLong * 6L)
    )

  private def eventBytes(event: SequencedEventUpdate): Long = originBytes(event.origin) + (event.change match {
    case EventUpdate.Pending(_, messages)             => publicBytes(messages)
    case EventUpdate.Confirmed(_, messages, sessions) =>
      publicBytes(messages) + sessions.foldLeft(0L)((n, s) =>
        n + 256L + s.id.value.getBytes(UTF_8).length.toLong * 6L + s.agentIds
          .map(_.toString.getBytes(UTF_8).length.toLong * 6L)
          .sum + s.meta.fold(0L)(_.toJson.getBytes(UTF_8).length.toLong) +
          s.info.fold(0L)(_.toJson.getBytes(UTF_8).length.toLong)
      )
    case _: EventUpdate.Uncertain        => 256L
    case EventUpdate.Activity(ids, _, _) => 256L + ids.map(_.value.getBytes(UTF_8).length.toLong * 6L).sum
  })

  private def publicBytes(messages: Seq[EventMessage]): Long =
    messages.foldLeft(256L) { (size, message) =>
      // Conservative JSON escaping allowance; private provider continuation payloads are never counted or encoded.
      size + 512L + message.content.fold(0L)(_.getBytes(UTF_8).length.toLong * 6L) +
        message.agentId.toString.getBytes(UTF_8).length.toLong * 6L + message.blobIds.size.toLong * 256L +
        message.toolName.fold(0L)(_.toString.getBytes(UTF_8).length.toLong * 6L) +
        message.toolCallId.fold(0L)(id => FunctionCallId.value(id).getBytes(UTF_8).length.toLong * 6L) +
        message.artifact.fold(0L)(_.toJson.getBytes(UTF_8).length.toLong) +
        message.appliedEdits.fold(0L)(_.toJson.length.toLong) // JSON keys and integer coordinates are ASCII.
    }

  final class Subscription private[OrchestrationEvents] (
      val id: String,
      val startSequence: Long,
      val scope: EventScope,
      val includeActivity: Boolean,
      bootstrap: Ref[Chunk[PendingObservation]],
      queue: Queue[(SequencedEventUpdate, Long)],
      failed: Promise[Nothing, String],
      bytes: Ref.Synchronized[Long],
      owner: OrchestrationEvents
  ) {

    private var sequence = startSequence

    /** Bootstrap observations are consumed once, not retained as a subscription-lifetime event journal. */
    def takePending: UIO[Chunk[EventUpdate.Pending]] = takePendingObservations.map(_.map(_.change))

    def takePendingObservations: UIO[Chunk[PendingObservation]] = bootstrap.getAndSet(Chunk.empty)

    private[OrchestrationEvents] def offer(event: SequencedEventUpdate): UIO[Unit] =
      bytes.updateZIO { current =>
        // Called under the owner's serialized state update; filtered-out events consume no local sequence.
        sequence += 1
        val selected = event.copy(sequence = sequence)
        val size = eventBytes(selected)
        if size > MaxQueuedBytes then overflow("event_too_large", selected, size, current).as(current)
        else if current + size > MaxQueuedBytes then overflow("queued_bytes_limit", selected, size, current).as(current)
        else
          queue.offer((selected, size)).flatMap {
            case true  => ZIO.succeed(current + size)
            case false => overflow("queued_events_limit", selected, size, current).as(current)
          }
      }

    /** Keep wire errors sanitized and stable; emit payload-free diagnostics only on the first failure. Byte counts are
      * conservative estimates, not encoded frame sizes. Queue depth is sampled while consumers may drain it.
      */
    private def overflow(
        cause: String,
        event: SequencedEventUpdate,
        eventSize: Long,
        queuedBytes: Long
    ): UIO[Unit] =
      for {
        first <- failed.succeed("Event buffer overflow; reconnect and resubscribe")
        _ <- ZIO.when(first) {
          val (eventType, messageCount, sessionCount) = event.change match {
            case EventUpdate.Pending(_, messages)             => ("pending", messages.size, 0)
            case EventUpdate.Confirmed(_, messages, sessions) => ("confirmed", messages.size, sessions.size)
            case _: EventUpdate.Uncertain                     => ("uncertain", 0, 0)
            case EventUpdate.Activity(ids, _, _)              => ("activity", 0, ids.size)
          }
          val (eventScope, sessionId) = scope match {
            case EventScope.All         => ("all", Option.empty[String])
            case EventScope.Messages    => ("messages", Option.empty[String])
            case EventScope.Graph       => ("graph", Option.empty[String])
            case EventScope.Sessions    => ("inventory", Option.empty[String])
            case EventScope.Session(id) => ("session", Some(id.value))
          }
          for {
            queuedEvents <- queue.size
            _ <- ZIO.logWarning(
              s"Event subscription buffer overflow cause=$cause subscriptionId=$id streamId=${owner.streamId} " +
                s"scope=$eventScope sessionId=${sessionId.toJson} sequence=${event.sequence} eventType=$eventType " +
                s"messageCount=$messageCount sessionCount=$sessionCount estimatedEventBytes=$eventSize " +
                s"estimatedQueuedBytes=$queuedBytes maxQueuedBytes=$MaxQueuedBytes " +
                s"sampledQueuedEvents=${queuedEvents.max(0)} maxQueuedEvents=$MaxQueuedEvents"
            )
          } yield ()
        }
      } yield ()

    def take: IO[String, SequencedEventUpdate] =
      failed.poll.flatMap {
        case Some(reason) => reason.flatMap(ZIO.fail(_))
        case None         =>
          queue.take
            .flatMap { (event, size) => bytes.update(_ - size).as(event) }
            .raceFirst(failed.await.flatMap(ZIO.fail(_)))
      }

    def check: IO[String, Unit] = failed.poll.flatMap {
      case Some(reason) => reason.flatMap(ZIO.fail(_))
      case None         => ZIO.unit
    }

    def close: UIO[Unit] =
      (owner.remove(id) *> failed.succeed("Subscription closed").unit *> bootstrap.set(
        Chunk.empty
      ) *> queue.takeAll.unit).uninterruptible
  }

  private[orchestration] def make: UIO[OrchestrationEvents] =
    for {
      gate <- Semaphore.make(1)
      state <- Ref.Synchronized.make(State())
      origin <- ZIO.scoped(FiberRef.make(Option.empty[EventOrigin]))
    } yield new OrchestrationEvents(gate, state, origin)
}
