package fmgp.yallmo.orchestration

import fmgp.yallmo.model.{Message, MessagePayload}
import fmgp.yallmo.tool.{FunctionCallId, FunctionKey}

/** Only log bounded identifiers, never the call, result, request, exception or message body. Provider IDs are
  * untrusted.
  */
private[yallmo] object ToolExchangeLog {
  private def token(value: String): String =
    if value.length <= 128 && value.matches("[a-zA-Z0-9._:-]+") then value else "[redacted]"

  def call(id: FunctionCallId, name: FunctionKey): String = s"${token(FunctionCallId.value(id))}:${token(name.value)}"

  def history(messages: Seq[Message], missing: Option[Set[FunctionCallId]]): String = {
    val calls = messages.iterator.flatMap { message =>
      message.payload match {
        case MessagePayload.ToolCall(c) if missing.forall(_.contains(c.id)) => Some(call(c.id, c.name))
        case MessagePayload.ToolOutput(o) if missing.isEmpty                => Some(call(o.callId, o.name))
        case _                                                              => None
      }
    }
    calls.distinct.take(32).mkString(",")
  }
}
