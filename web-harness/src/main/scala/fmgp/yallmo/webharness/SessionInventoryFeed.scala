package fmgp.yallmo.webharness

import fmgp.yallmo.orchestration.{EventSession, SessionActivitySnapshot, SessionId}
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success}
import zio.json.*

/** Metadata-only live inventory. Owns registration-before-baseline buffering, ordering and read-only recovery. */
private[webharness] final class SessionInventoryFeed(
    subscribe: (EventsUpdate.Params => Unit) => EventSubscription,
    publish: List[EventSession] => Unit,
    failed: String => Unit,
    activity: Option[SessionActivitySnapshot => Unit] = None
)(using ExecutionContext) {
  private var epoch = 0L
  private var handle = Option.empty[EventSubscription]

  def stop(): Unit = {
    epoch += 1
    handle.foreach(_.cancel())
    handle = None
  }

  def start(): Unit = start(1)
  private def start(recoveries: Int): Unit = {
    stop()
    val generation = epoch
    def valid = generation == epoch
    var baseline = Option.empty[EventsSubscribe.Result]
    var early = Vector.empty[EventsUpdate.Params]
    var earlyBytes = 0L
    var sequence = 0L
    var sessions = Map.empty[SessionId, EventSession]
    var observedActivity = SessionActivitySnapshot(0L, Nil)
    def invalid(reason: String): Unit = if valid then {
      stop()
      failed(reason)
      if recoveries > 0 then start(recoveries - 1)
    }
    def applyEvent(event: EventsUpdate.Params): Unit = if valid then
      baseline.foreach { initial =>
        if event.subscriptionId != initial.subscriptionId || event.streamId != initial.streamId || event.nonce != initial.nonce ||
          event.sequence != sequence + 1
        then invalid("Session inventory stream changed. Refresh to recover.")
        else {
          sequence = event.sequence
          event.change match {
            case EventChange.Confirmed(_, messages, updates) if messages.isEmpty =>
              updates.foreach { update =>
                if sessions.get(update.id).forall(_.revision < update.revision) then sessions += update.id -> update
              }
              publish(sessions.values.toList)
            case EventChange.Activity(ids, running, revision) if activity.nonEmpty && revision >= 0 =>
              if revision > observedActivity.revision then {
                val previous = observedActivity.running.toSet
                observedActivity = SessionActivitySnapshot(
                  revision,
                  (if running then previous ++ ids else previous -- ids).toSeq.sortBy(_.value)
                )
                activity.foreach(_(observedActivity))
              }
            case _ => invalid("Invalid metadata-only inventory update.")
          }
        }
      }
    val subscription = subscribe { event =>
      if valid then
        baseline match {
          case Some(_) => applyEvent(event)
          case None    =>
            earlyBytes += event.toJson.getBytes(UTF_8).length.toLong
            if early.size >= EventSubscription.MaxBufferedEvents || earlyBytes > EventSubscription.MaxBufferedBytes then
              invalid("Session inventory bootstrap overflow.")
            else early :+= event
        }
    }
    if valid then handle = Some(subscription) else subscription.cancel()
    subscription.result.onComplete {
      case Success(initial) if valid =>
        if initial.scope != SubscriptionScope.Sessions() || initial.messages.nonEmpty || initial.pending.nonEmpty ||
          initial.historyDeferred || initial.subscriptionId.isEmpty || initial.streamId.isEmpty || initial.startSequence < 0 ||
          (activity.nonEmpty && initial.activity.forall(_.revision < 0))
        then invalid("Invalid session inventory baseline.")
        else {
          baseline = Some(initial)
          sequence = initial.startSequence
          sessions = initial.sessions.map(s => s.id -> s).toMap
          initial.activity.foreach { snapshot =>
            observedActivity = snapshot
            activity.foreach(_(snapshot))
          }
          publish(sessions.values.toList)
          early.foreach(applyEvent)
          early = Vector.empty
        }
      case Failure(error) if valid =>
        invalid(Option(error.getMessage).getOrElse("Session inventory unavailable."))
      case _ => ()
    }
  }
}
