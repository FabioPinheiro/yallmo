package fmgp.yallmo.webharness

import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot

/** Display-only grouping: saved history, pending observations and usage accounting remain untouched. */
private[webharness] object ChatTranscript {

  /** Every entry has at least one message; its first ID stays stable as a live group grows. */
  final case class Entry private[ChatTranscript] (
      messages: List[MessageSnapshot],
      grouped: Boolean,
      active: Boolean = false
  ) {
    def id: MessageId = messages.head.id
  }

  /** Only the three intermediate roles collapse. A newer assistant message closes an active disclosure. */
  def entries(
      messages: List[MessageSnapshot],
      compact: Boolean,
      keepVisible: Set[MessageId] = Set.empty
  ): List[Entry] = {
    def intermediate(message: MessageSnapshot): Boolean =
      message.artifact.isEmpty && !keepVisible(message.id) && Set("reasoning", "tool_call", "tool_result").contains(
        message.role
      )

    val latestAssistant = messages.lastIndexWhere(_.role == "assistant")
    @annotation.tailrec
    def loop(remaining: List[MessageSnapshot], offset: Int, result: List[Entry]): List[Entry] =
      remaining match {
        case Nil                                             => result.reverse
        case head :: tail if !compact || !intermediate(head) =>
          loop(tail, offset + 1, Entry(List(head), grouped = false) :: result)
        case _ =>
          val (group, tail) = remaining.span(intermediate)
          loop(tail, offset + group.size, Entry(group, grouped = true, active = offset > latestAssistant) :: result)
      }
    loop(messages, 0, Nil)
  }
}
