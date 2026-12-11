package fmgp.yallmo.model

import zio.json.*
import fmgp.yallmo.orchestration.config.ProviderId
import zio.{UIO, ZIO}
import java.util.UUID

/** Provider-reported counters for one response. Input includes cache reads/writes; reasoning is a subset of output.
  * None means unknown, never zero. No derived totals or raw provider data are retained.
  */
final case class ModelUsage(
    inputTokens: Option[Long] = None,
    cachedInputTokens: Option[Long] = None,
    outputTokens: Option[Long] = None,
    cacheWriteTokens: Option[Long] = None,
    cacheWrite30mTokens: Option[Long] = None,
    cacheWrite12hTokens: Option[Long] = None,
    reasoningOutputTokens: Option[Long] = None,
    reportedTotalTokens: Option[Long] = None
) derives JsonCodec

/** Host identity for one model turn, shared by its request, inference metadata and debug captures. */
opaque type TurnId = String
object TurnId {
  def fresh: TurnId = UUID.randomUUID().toString
  def value(id: TurnId): String = id
  given JsonCodec[TurnId] = JsonCodec.string.transform(identity, value)
}

opaque type ExecutionId = String
object ExecutionId {
  def fresh: ExecutionId = UUID.randomUUID().toString
  def value(id: ExecutionId): String = id
  given JsonCodec[ExecutionId] = JsonCodec.string.transform(identity, value)
}

/** Best-effort recorded-response correlation, outside the message's content address and provider-visible payload. */
final case class InferenceMetadata(
    turnId: TurnId,
    executionId: ExecutionId,
    providerId: Option[ProviderId],
    model: String,
    usage: Option[ModelUsage]
) derives JsonCodec

object InferenceMetadata {

  /** Only typed correlation and normalized counts: never log output, raw usage, prompts or credentials here. */
  def logUnstored(inference: Option[InferenceMetadata]): UIO[Unit] =
    ZIO.foreachDiscard(inference)(value =>
      ZIO.logWarning(
        s"Model response not stored turnId=${TurnId.value(value.turnId)} executionId=${ExecutionId.value(value.executionId)} usage=${value.usage.toJson}"
      )
    )
}
