package fmgp.yallmo.agents

import fmgp.yallmo.model.{Agent, AgentId, MessagePayload, YallmoError}
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse, LlmStopReason}
import zio.*

/** Stateless, provider-free agent that prefixes the latest user text with "ECHO: ".
  *
  * Preserves text exactly, including empty input and whitespace. Other payloads are ignored; a request without a user
  * text message fails rather than echoing instructions, context or a previous assistant answer.
  */
final class EchoAgent(val id: AgentId) extends Agent[Any] {
  override def turn(request: AgentTurnRequest): IO[YallmoError, AgentTurnResponse] =
    for {
      text <- ZIO
        .fromOption(request.input.reverseIterator.collectFirst { case MessagePayload.User(value) => value })
        .orElseFail(YallmoError.InvalidMessage("EchoAgent requires a user text message"))
      output = Seq(MessagePayload.Assistant(s"ECHO: $text"))
    } yield AgentTurnResponse(Chunk.fromIterable(output), LlmStopReason.Stop)
}
