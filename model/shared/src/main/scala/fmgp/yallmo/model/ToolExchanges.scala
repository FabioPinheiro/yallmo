package fmgp.yallmo.model

import fmgp.yallmo.tool.{FunctionCall, FunctionCallId}
import scala.collection.mutable

/** Shared pairing rules for persisted ancestry and provider-bound payloads. */
private[yallmo] object ToolExchanges {
  sealed trait Inspection
  case object Complete extends Inspection
  case object Invalid extends Inspection
  final case class Missing(ids: Set[FunctionCallId], completePrefixSize: Int) extends Inspection

  def validate(
      messages: Seq[Message],
      requireTaskBoundaries: Boolean = true
  ): Either[YallmoError.InvalidMessage, Unit] =
    validatePayloads(messages.iterator.map(_.payload), requireTaskBoundaries)

  def validatePayloads(
      payloads: Iterator[MessagePayload],
      requireTaskBoundaries: Boolean = true
  ): Either[YallmoError.InvalidMessage, Unit] =
    inspect(payloads, requireTaskBoundaries) match {
      case Complete   => Right(())
      case Invalid    => Left(YallmoError.InvalidMessage("Invalid tool exchange"))
      case _: Missing =>
        Left(
          YallmoError.InvalidMessage(
            "A previous tool call has no recorded result. It may have changed external state. Return to a complete exchange before continuing."
          )
        )
    }

  /** A task boundary with pending calls is not sufficient evidence for recovery. Keep scanning: a late result across
    * that boundary makes the history invalid, not merely incomplete.
    */
  def inspect(payloads: Iterator[MessagePayload], requireTaskBoundaries: Boolean = true): Inspection = {
    val seen = mutable.Set.empty[FunctionCallId]
    val pending = mutable.Map.empty[FunctionCallId, (FunctionCall, Int)]
    var task = 0
    var size = 0
    var completePrefixSize = 0
    while payloads.hasNext do {
      payloads.next() match {
        case MessagePayload.ToolCall(call) =>
          if call.id.value.trim.isEmpty || call.validate.isLeft || !seen.add(call.id) then return Invalid
          pending.update(call.id, (call, task))
        case MessagePayload.ToolOutput(output) =>
          pending.remove(output.callId) match {
            case Some((call, started))
                if started == task && call.name == output.name &&
                  call.workspace == output.workspace && output.validate.isRight =>
              ()
            case _ => return Invalid
          }
        case payload if requireTaskBoundaries && payload.role == MessageRole.User => task += 1
        case _                                                                    => ()
      }
      size += 1
      if pending.isEmpty then completePrefixSize = size
    }
    if pending.isEmpty then Complete else Missing(pending.keySet.toSet, completePrefixSize)
  }
}
