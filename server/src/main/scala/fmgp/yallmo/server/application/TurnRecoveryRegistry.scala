package fmgp.yallmo.server.application

import fmgp.yallmo.model.UserId
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.{ErrorCode, GenerationOutcome, TurnOutcome, TurnRecover}
import zio.*

/** Bounded process-local status, not a result ledger or idempotency/replay service. Active records never expire or
  * evict; when full, tracked submissions are rejected before execution. Terminal records expire after 15 minutes. Only
  * status, authenticated owner and an optional generation destination are retained, never prompts or provider data.
  */
private[application] final class TurnRecoveryRegistry private (
    entries: Ref[Map[(UserId, String), TurnRecoveryRegistry.Entry]],
    capacity: Int,
    retention: Duration
) {
  import TurnRecoveryRegistry.*

  def track[A <: TurnOutcome | GenerationOutcome](owner: UserId, id: String)(
      effect: IO[JsonRpc.Error, A]
  ): IO[JsonRpc.Error, A] =
    ZIO.uninterruptibleMask { restore =>
      for {
        _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(TurnRecover.validId(id))
        now <- Clock.instant
        admitted <- entries.modify { previous =>
          val live = previous.filter { case (_, entry) => entry.expires.forall(_.isAfter(now)) }
          if live.contains((owner, id)) then
            (Left(JsonRpc.Error(ErrorCode.Conflict, "Recovery ID already used; inspect the original submission")), live)
          else if live.size >= capacity then
            (Left(JsonRpc.Error(ErrorCode.Busy, "Turn recovery capacity reached; try later")), live)
          else (Right(()), live.updated((owner, id), Entry(TurnRecover.Result.Running(), None)))
        }
        _ <- ZIO.fromEither(admitted)
        exit <- restore(effect).exit
        status = exit match {
          case Exit.Success(GenerationOutcome.Succeeded(session, _)) => TurnRecover.Result.Succeeded(Some(session.id))
          case Exit.Success(GenerationOutcome.Failed(session, _))    => TurnRecover.Result.Failed(session.map(_.id))
          case Exit.Success(_: TurnOutcome.Succeeded)                => TurnRecover.Result.Succeeded()
          case Exit.Success(_: TurnOutcome.Failed)                   => TurnRecover.Result.Failed()
          case Exit.Failure(cause) if cause.defects.isEmpty && !cause.isInterrupted => TurnRecover.Result.Failed()
          case _                                                                    => TurnRecover.Result.Unknown()
        }
        completed <- Clock.instant
        _ <- entries.update(_.updated((owner, id), Entry(status, Some(completed.plusNanos(retention.toNanos)))))
        result <- ZIO.suspendSucceed(exit)
      } yield result
    }

  def get(owner: UserId, id: String): IO[JsonRpc.Error, TurnRecover.Result] =
    for {
      _ <- ZIO.fail(JsonRpc.Error.InvalidParams).unless(TurnRecover.validId(id))
      now <- Clock.instant
      result <- entries.modify { previous =>
        val live = previous.filter { case (_, entry) => entry.expires.forall(_.isAfter(now)) }
        (live.get((owner, id)).fold[TurnRecover.Result](TurnRecover.Result.Unknown())(_.status), live)
      }
    } yield result
}

private[application] object TurnRecoveryRegistry {
  private final case class Entry(status: TurnRecover.Result, expires: Option[java.time.Instant])

  def make(capacity: Int = 256, retention: Duration = 15.minutes): UIO[TurnRecoveryRegistry] =
    Ref.make(Map.empty[(UserId, String), Entry]).map(new TurnRecoveryRegistry(_, capacity, retention))
}
