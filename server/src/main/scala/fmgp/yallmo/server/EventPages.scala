package fmgp.yallmo.server

import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import java.util.UUID
import zio.*
import zio.json.*

/** Connection-owned, fixed-membership continuations for public headers and explicit terminal results. EOF and
  * unsubscribe release entries; disconnect releases the owner. Capacity failure invalidates rather than truncates.
  */
private[server] final class EventPages private (state: Ref.Synchronized[EventPages.State]) {
  import EventPages.*

  def register(subscriptionId: String): UIO[Unit] = state.update(s => s.copy(owners = s.owners + subscriptionId))
  def remove(subscriptionId: String): UIO[Unit] = state.update(s =>
    s.copy(entries = s.entries.filterNot(_._2.subscriptionId == subscriptionId), owners = s.owners - subscriptionId)
  )
  def close: UIO[Unit] = state.set(State(closed = true))
  def expire: UIO[Unit] = Clock.currentTime(java.util.concurrent.TimeUnit.MILLISECONDS).flatMap { now =>
    state.update(s => s.copy(entries = s.entries.filter(_._2.expires > now)))
  }

  /** Reserve one of the connection's eight terminal-result slots before authoring. Failure to retain an
    * already-completed result is deliberately InternalError (unknown outcome), never Rejected/Busy which would
    * incorrectly authorize a safe retry.
    */
  def terminal(effect: IO[JsonRpc.Error, zio.json.ast.Json]): IO[JsonRpc.Error, zio.json.ast.Json] =
    ZIO.acquireReleaseWith(reserveTerminal)(releaseTerminal)(reservation =>
      effect.flatMap(value => completeTerminal(reservation, value))
    )

  private[server] def reserveTerminal: IO[JsonRpc.Error, String] = expire *> state.modifyZIO { current =>
    if current.closed || current.resultReservations.size + current.entries.values.count(
        _.subscriptionId == ResultOwner
      ) >= MaxTerminalResults ||
      current.entries.size + current.resultReservations.size >= MaxEntries
    then ZIO.fail(JsonRpc.Error(ErrorCode.Busy, "Terminal result capacity busy"))
    else {
      val reservation = UUID.randomUUID().toString
      ZIO.succeed((reservation, current.copy(resultReservations = current.resultReservations + reservation)))
    }
  }

  private[server] def releaseTerminal(reservation: String): UIO[Unit] =
    state.update(s => s.copy(resultReservations = s.resultReservations - reservation))

  private[server] def completeTerminal(
      reservation: String,
      value: zio.json.ast.Json
  ): IO[JsonRpc.Error, zio.json.ast.Json] = {
    val text = value.toJson
    if RpcWire.size(text) <= MaxPageBytes then ZIO.succeed(value)
    else if RpcWire.size(text.toJson).toLong > MaxResultBytes then ZIO.fail(JsonRpc.Error.InternalError)
    else
      reference(ResultOwner, text, Some(reservation))
        .mapError(_ => JsonRpc.Error.InternalError)
        .flatMap(token => ZIO.fromEither(RpcContinuation(token).toJsonAST).mapError(_ => JsonRpc.Error.InternalError))
  }

  private def put(entries: Map[String, Entry], reservation: Option[String] = None): IO[JsonRpc.Error, Unit] =
    state.updateZIO { current =>
      val next = current.entries ++ entries
      val validOwners = entries.values.forall(e =>
        current.owners.contains(e.subscriptionId) ||
          (e.subscriptionId == ResultOwner && reservation.exists(current.resultReservations.contains))
      )
      val remaining = current.resultReservations -- reservation
      if current.closed || !validOwners || next.size + remaining.size > MaxEntries ||
        next.valuesIterator.filter(_.subscriptionId != ResultOwner).map(_.bytes).sum > MaxBytes
      then ZIO.fail(JsonRpc.Error(ErrorCode.Busy, "Event continuation capacity exceeded; resubscribe"))
      else ZIO.succeed(current.copy(entries = next, resultReservations = remaining))
    }

  def reference(subscriptionId: String, text: String): IO[JsonRpc.Error, String] = reference(subscriptionId, text, None)

  private def reference(
      subscriptionId: String,
      text: String,
      reservation: Option[String]
  ): IO[JsonRpc.Error, String] = {
    val token = UUID.randomUUID().toString
    Clock
      .currentTime(java.util.concurrent.TimeUnit.MILLISECONDS)
      .flatMap(now =>
        put(
          Map(token -> Entry(subscriptionId, text, RpcWire.size(text.toJson).toLong, expires = now + LifetimeMillis)),
          reservation
        ).as(token)
      )
  }

  def baseline(value: EventsSubscribe.Result): IO[JsonRpc.Error, EventsSubscribe.Result] = {
    val empty = value.copy(
      messages = Seq.empty,
      sessions = Seq.empty,
      pending = Chunk.empty,
      next = None,
      activity = value.activity.map(_.copy(running = Seq.empty))
    )
    val items = value.messages.map(m => empty.copy(messages = Seq(m))) ++
      value.sessions.map(s => empty.copy(sessions = Seq(s))) ++ value.pending.flatMap { p =>
        if p.messages.isEmpty then Seq(empty.copy(pending = Chunk(p)))
        else p.messages.map(m => empty.copy(pending = Chunk(p.copy(messages = Seq(m)))))
      } ++ value.activity.toSeq.flatMap(snapshot =>
        snapshot.running.map(id => empty.copy(activity = Some(snapshot.copy(running = Seq(id)))))
      )
    val pages = scala.collection.mutable.ArrayBuffer.empty[EventsSubscribe.Result]
    var page = empty
    var count = 0
    items.foreach { item =>
      val candidate = append(page, item)
      if count > 0 && (count >= MaxPageItems || RpcWire.size(candidate.toJson) > MaxPageBytes) then {
        pages += page
        page = item
        count = 1
      } else {
        page = candidate
        count += 1
      }
    }
    pages += page
    // Reserve room for JSON-RPC envelope, request ID and continuation token. Oversized individual metadata is
    // delivered through the same complete JSON chunk contract, never partially published as a canonical object.
    val inline = RpcWire.size(pages.head.toJson) <= MaxPageBytes
    val retained = if inline then pages.drop(1) else pages
    val tokens = retained.map(_ => UUID.randomUUID().toString).toVector
    val entries = retained.zipWithIndex.map { (p, index) =>
      val text = p.copy(next = tokens.lift(index + 1)).toJson
      tokens(index) -> Entry(value.subscriptionId, text, RpcWire.size(text.toJson).toLong)
    }.toMap
    Clock
      .currentTime(java.util.concurrent.TimeUnit.MILLISECONDS)
      .flatMap(now =>
        put(entries.view.mapValues(_.copy(expires = now + LifetimeMillis)).toMap)
          .as((if inline then pages.head else empty).copy(next = tokens.headOption))
      )
  }

  def read(request: EventsRead.Params): IO[JsonRpc.Error, EventsRead.Result] =
    expire *> state.modifyZIO { current =>
      current.entries.get(request.token) match {
        case Some(entry) if request.offset == entry.offset =>
          val end = MessagesRead.end(entry.text, request.offset)
          val eof = end == entry.text.length
          val result =
            EventsRead.Result(request.offset, entry.text.substring(request.offset, end), entry.text.length, eof)
          val next = if eof then current.entries - request.token
          else current.entries.updated(request.token, entry.copy(offset = end))
          ZIO.succeed((result, current.copy(entries = next)))
        case _ => ZIO.fail(JsonRpc.Error.InvalidParams)
      }
    }
}

private[server] object EventPages {
  private val MaxPageItems = 128
  private val MaxPageBytes = 256 * 1024
  private val MaxEntries = 4096
  private val MaxBytes = 32L * 1024 * 1024
  private val MaxTerminalResults = OrchestratorWSServer.MaxConnectionWorkers
  private val MaxResultBytes = 32L * 1024 * 1024
  private val LifetimeMillis = 5L * 60 * 1000
  private val ResultOwner = "terminal-result"
  private final case class Entry(subscriptionId: String, text: String, bytes: Long, offset: Int = 0, expires: Long = 0L)
  private final case class State(
      entries: Map[String, Entry] = Map.empty,
      owners: Set[String] = Set.empty,
      resultReservations: Set[String] = Set.empty,
      closed: Boolean = false
  )

  def make: UIO[EventPages] = Ref.Synchronized.make(State()).map(new EventPages(_))

  private def append(a: EventsSubscribe.Result, b: EventsSubscribe.Result): EventsSubscribe.Result =
    a.copy(
      messages = a.messages ++ b.messages,
      sessions = a.sessions ++ b.sessions,
      pending =
        Chunk.fromIterable((a.pending ++ b.pending).groupBy(p => (p.operationId, p.origin)).values.map { group =>
          group.head.copy(messages = group.flatMap(_.messages))
        }),
      activity =
        a.activity.map(snapshot => snapshot.copy(running = snapshot.running ++ b.activity.toSeq.flatMap(_.running)))
    )
}
