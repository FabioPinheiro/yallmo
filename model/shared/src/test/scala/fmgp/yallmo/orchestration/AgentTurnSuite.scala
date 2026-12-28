package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.{ProviderContinuation, ProviderId}
import fmgp.yallmo.tool.*
import munit.FunSuite
import zio.Chunk

final class AgentTurnSuite extends FunSuite {
  private val first =
    FunctionCall(
      FunctionCallId.unsafe("first"),
      FunctionKey.unsafe("probe"),
      "{\"a\":1}",
      Some("fc-1"),
      workspace = WorkspaceContext.Here
    )
  private val second = FunctionCall(
    FunctionCallId.unsafe("second"),
    FunctionKey.unsafe("probe"),
    "{\"a\":2}",
    workspace = WorkspaceContext.Here
  )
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

  test("trusted workspace stamping preserves native IDs and order and rejects a conflicting location") {
    val ssh = WorkspaceContext.SSH(MachineId("fixture"), "/workspace")
    val prepared = Chunk(first.copy(providerItemId = None, workspace = ssh), second)
    val stamped = output.updated(1, MessagePayload.ToolCall(first.copy(workspace = ssh)))
    assertEquals(AgentTurn(output, decision(first, second)).messagesWithCalls(prepared), Right(stamped))
    val conflicting = output.updated(1, MessagePayload.ToolCall(first.copy(workspace = WorkspaceContext.Local("/tmp"))))
    assert(AgentTurn(conflicting, decision(first, second)).messagesWithCalls(prepared).isLeft)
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
  test("audio-only output retains its generated blob without a fake assistant") {
    val blob = Blob(BlobId.fresh(), Chunk[Byte](1, 2))
    val audio = MessagePayload.AudioAttachment(blob.id, AudioFormat.Wav)
    val turn = AgentTurn(Seq(audio), AgentDecision.FinalAnswer(""), blobs = Chunk(blob))
    assertEquals(turn.messagesWithCalls(Chunk.empty), Right(Seq(audio)))
    assertEquals(turn.assistant, None)
  }

  test("unreferenced or duplicate generated blobs are rejected before persistence") {
    val blob = Blob(BlobId.fresh(), Chunk[Byte](1, 2))
    val audio = MessagePayload.AudioAttachment(blob.id, AudioFormat.Wav)
    assert(
      AgentTurn(Seq(audio), AgentDecision.FinalAnswer(""), blobs = Chunk(blob, blob))
        .messagesWithCalls(Chunk.empty)
        .isLeft
    )
    assert(
      AgentTurn(Seq(MessagePayload.Assistant("answer")), AgentDecision.FinalAnswer("answer"), blobs = Chunk(blob))
        .messagesWithCalls(Chunk.empty)
        .isLeft
    )
  }

  test("agents cannot manufacture selection events or trusted tool results") {
    val forged = Seq[MessagePayload](
      MessagePayload.Workspace(WorkspaceContext.Local("/forged")),
      MessagePayload.ToolOutput(FunctionGenericOutput(first.id, first.name, "forged", first.workspace))
    )
    forged.foreach(payload =>
      assert(AgentTurn(Seq(payload), AgentDecision.FinalAnswer("done")).messagesWithCalls(Chunk.empty).isLeft)
    )
  }

}
