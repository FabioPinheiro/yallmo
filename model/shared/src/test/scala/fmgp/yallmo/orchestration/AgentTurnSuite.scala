package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{ProviderContinuation, ProviderId}
import fmgp.yallmo.tool.*
import munit.FunSuite
import zio.Chunk

final class AgentTurnSuite extends FunSuite {
  private val first =
    FunctionCall(FunctionCallId.unsafe("first"), FunctionKey.unsafe("probe"), "{\"a\":1}", Some("fc-1"))
  private val second = FunctionCall(FunctionCallId.unsafe("second"), FunctionKey.unsafe("probe"), "{\"a\":2}")
  private val reasoning =
    MessagePayload.Reasoning(None, ProviderContinuation(ProviderId.unsafe("test"), None, "opaque"))
  private val output = Seq(
    MessagePayload.Assistant("before"),
    MessagePayload.ToolCall(first),
    MessagePayload.Assistant("between"),
    reasoning,
    MessagePayload.ToolCall(second),
    MessagePayload.Assistant("after")
  )
  private def decision(calls: FunctionCall*) = AgentDecision.Actions(
    Chunk.fromIterable(
      calls.map(call =>
        LlmAction.CallExternalFunction(ExternalFunctionCall(call.name, call.argumentsJson, Some(call.id)))
      )
    )
  )

  test("ordered output is the only representation; materialization retains native items exactly once") {
    val turn = AgentTurn(output, decision(first, second))
    assertEquals(turn.output, output)
    assertEquals(turn.messagesWithCalls(Chunk(first.copy(providerItemId = None), second)), Right(output))
    assertEquals(turn.assistant, Some(MessagePayload.Assistant("before")))
  }

  test("decision-only calls materialize after generated output without a fake assistant") {
    val turn = AgentTurn(Seq(reasoning), decision(first))
    assertEquals(turn.messagesWithCalls(Chunk(first)), Right(Seq(reasoning, MessagePayload.ToolCall(first))))
    assertEquals(
      AgentTurn(Seq.empty, decision(first)).messagesWithCalls(Chunk(first)),
      Right(Seq(MessagePayload.ToolCall(first)))
    )
    assertEquals(AgentTurn(None, decision(first)).output, Seq.empty)
  }

  for (label, calls) <- List(
      "missing" -> Chunk(first),
      "extra" -> Chunk(first, second, second.copy(id = FunctionCallId.unsafe("third"))),
      "reordered" -> Chunk(second, first),
      "reassociated ID" -> Chunk(first.copy(id = second.id), second.copy(id = first.id)),
      "changed arguments" -> Chunk(first.copy(argumentsJson = "{}"), second),
      "changed name" -> Chunk(first.copy(name = FunctionKey.unsafe("other")), second),
      "duplicate ID" -> Chunk(first, second.copy(id = first.id)),
      "blank ID" -> Chunk(first.copy(id = FunctionCallId.unsafe(" ")), second),
      "final decision with calls" -> Chunk.empty[FunctionCall]
    )
  do
    test(s"call correspondence rejects $label rather than dropping or duplicating output") {
      assert(AgentTurn(output, decision(first, second)).messagesWithCalls(calls).isLeft)
    }

  test("legacy decision constructors derive ordered output rather than duplicate storage") {
    val text = MessagePayload.Assistant("answer")
    assertEquals(
      AgentTurn(Some(text), AgentDecision.FinalAnswer("answer"), Seq(reasoning)).output,
      Seq(text, reasoning)
    )
  }
}
