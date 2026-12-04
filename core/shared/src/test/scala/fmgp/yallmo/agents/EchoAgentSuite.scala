package fmgp.yallmo.agents

import fmgp.yallmo.model.{AgentId, MessagePayload, YallmoError}
import fmgp.yallmo.model.llm.{AgentTurnRequest, LlmStopReason}
import munit.ZSuite

final class EchoAgentSuite extends ZSuite {
  private val id = AgentId("Echo")
  private val agent = new EchoAgent(id)

  for (label, text) <- Seq(
      "plain text" -> "Hello!",
      "empty text" -> "",
      "whitespace" -> "  \t\n",
      "Unicode and multiline text" -> "  Olá 👋\nsecond line\t "
    )
  do
    testZ(s"echoes $label exactly") {
      agent.turn(AgentTurnRequest(model = "", input = Seq(MessagePayload.User(text)))).map { response =>
        assertEquals(agent.id, id)
        assertEquals(response.output.to(Seq), Seq(MessagePayload.Assistant(s"ECHO: $text")))
        assertEquals(response.stopReason, LlmStopReason.Stop)
        assertEquals(response.responseId, None)
      }
    }

  testZ("selects the latest user text, ignoring history, context and trailing instructions") {
    agent
      .turn(
        AgentTurnRequest(
          model = "",
          input = Seq(
            MessagePayload.User("old user text"),
            MessagePayload.Assistant("previous answer"),
            MessagePayload.User("latest user text"),
            MessagePayload.Assistant("not user text"),
            MessagePayload.Context("context", "not user text either"),
            MessagePayload.Instructions("do not echo this")
          )
        )
      )
      .map(response => assertEquals(response.output.to(Seq), Seq(MessagePayload.Assistant("ECHO: latest user text"))))
  }

  for input <- Seq(
      Seq.empty[MessagePayload],
      Seq(MessagePayload.Assistant("previous answer"), MessagePayload.Instructions("not user text"))
    )
  do
    testZ(s"rejects requests without user text: $input") {
      agent.turn(AgentTurnRequest(model = "", input = input)).either.map { response =>
        assertEquals(response, Left(YallmoError.InvalidMessage("EchoAgent requires a user text message")))
      }
    }
}
