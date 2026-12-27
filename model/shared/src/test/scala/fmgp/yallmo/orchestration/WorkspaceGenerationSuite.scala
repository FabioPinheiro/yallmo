package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.tool.*
import java.time.Instant
import munit.FunSuite
import zio.Chunk

final class WorkspaceGenerationSuite extends FunSuite {
  private val id = AgentId("workspace-generation")
  private val local = WorkspaceContext.Local("/project")
  private val remote = WorkspaceContext.SSH(MachineId("fixture"), "/project")
  private val call =
    FunctionCall(FunctionCallId.unsafe("control"), RemoteToolDefinition.Disconnect, "{}", workspace = remote)
  private val result = FunctionGenericOutput(call.id, call.name, "disconnected", workspace = remote)
  private def messages(payloads: MessagePayload*): Chunk[Message] =
    payloads.foldLeft(Chunk.empty[Message]) { (chain, payload) =>
      chain :+ Message(MessageData(id, chain.lastOption.map(_.id), Instant.EPOCH, payload))
    }
  private def session(history: Seq[Message]) = Session(SessionId.unsafe("workspace-generation"), Seq(id), history)

  test("continue accepts a hidden selection event after completed tool results but not an unfinished call") {
    val history = messages(
      MessagePayload.User("task"),
      MessagePayload.ToolCall(call),
      MessagePayload.ToolOutput(result),
      MessagePayload.Workspace(local)
    )
    assertEquals(
      GenerationContext.continueFrom(session(history)),
      Right(GenerationContext(history.head.id, AgentTask("task")))
    )
    assert(
      GenerationContext
        .continueFrom(
          session(
            history.take(2) :+ Message(
              MessageData(id, Some(history(1).id), Instant.EPOCH, MessagePayload.Workspace(local))
            )
          )
        )
        .isLeft
    )
  }

  test("recovery keeps hidden workspace state but drops the entire partial batch and later prompts") {
    val a = call.copy(id = FunctionCallId.unsafe("a"))
    val b = call.copy(id = FunctionCallId.unsafe("b"))
    val history = messages(
      MessagePayload.User("task"),
      MessagePayload.ToolCall(call),
      MessagePayload.ToolOutput(result),
      MessagePayload.Workspace(local),
      MessagePayload.Assistant("working", Some(AssistantPhase.Commentary)),
      MessagePayload.ToolCall(a),
      MessagePayload.ToolCall(b),
      MessagePayload.ToolOutput(result.copy(callId = a.id)),
      MessagePayload.User("later"),
      MessagePayload.User("latest")
    )
    assertEquals(
      GenerationContext.recoveryPoint(session(history)),
      Some(GenerationContext.RecoveryPoint(history.last.id, history(3).id, history(2).id, Set(b.id), 6))
    )
    assertEquals(GenerationContext.recoveryPoint(session(history.take(4))), None)
    assertEquals(GenerationContext.recoveryPoint(session(history.tail)), None)
    assertEquals(GenerationContext.recoveryPoint(session(messages(MessagePayload.ToolCall(a)))), None)
  }

  test("stored history and provider requests reject the same invalid exchanges; only missing results allow rewind") {
    val prompt = MessagePayload.User("task")
    val request = MessagePayload.ToolCall(call)
    val output = MessagePayload.ToolOutput(result)
    def validate(payloads: Seq[MessagePayload]) = fmgp.yallmo.model.llm
      .AgentTurnRequest(
        "test",
        payloads :+ MessagePayload.Instructions("test")
      )
      .validate
    assert(validate(Seq(prompt, request, output)).isRight)
    assert(validate(Seq(prompt, request)).isLeft)
    assert(GenerationContext.recoveryPoint(session(messages(prompt, request))).nonEmpty)
    val finalAnswer = MessagePayload.Assistant("done", Some(AssistantPhase.FinalAnswer))
    assertEquals(GenerationContext.recoveryPoint(session(messages(prompt, finalAnswer, request))), None)
    Seq(
      Seq(output),
      Seq(request, request),
      Seq(request, output, output),
      Seq(request, MessagePayload.ToolOutput(result.copy(workspace = local))),
      Seq(request, MessagePayload.ToolOutput(result.copy(name = FunctionKey.unsafe("other")))),
      Seq(request, prompt, output),
      Seq(request, prompt, request)
    ).foreach { suffix =>
      val history = messages((prompt +: suffix)*)
      assert(ToolExchanges.validate(history).isLeft)
      assert(validate(history.map(_.payload)).isLeft)
      assertEquals(GenerationContext.recoveryPoint(session(history)), None)
    }
    assert(ToolExchanges.validate(messages(prompt, request, prompt, output), requireTaskBoundaries = false).isRight)
  }

  test("hidden selection metadata is transparent to regeneration eligibility") {
    val history = messages(
      MessagePayload.User("task"),
      MessagePayload.ToolCall(call),
      MessagePayload.ToolOutput(result),
      MessagePayload.Workspace(local),
      MessagePayload.Assistant("done"),
      MessagePayload.Workspace(remote)
    )
    val answer = history(4)
    assertEquals(
      GenerationContext.forAnswer(session(history), answer.id),
      Right(GenerationContext(history.head.id, AgentTask("task")))
    )
    val segments = history.iterator.map(message =>
      GenerationContext.Segment(
        message.id,
        message.payload.role.wireName,
        None,
        Some(message.payload.contentStr),
        false
      )
    )
    assertEquals(GenerationContext.regeneratableAnswers(segments), Set(answer.id))
    assert(GenerationContext.continueFrom(session(history)).isLeft)
  }

  test("a result cannot be paired with the same ID and name at a different workspace") {
    val history = messages(
      MessagePayload.User("task"),
      MessagePayload.ToolCall(call),
      MessagePayload.ToolOutput(result.copy(workspace = local)),
      MessagePayload.Workspace(local)
    )
    assert(ToolExchanges.validate(history).isLeft)
    assert(GenerationContext.continueFrom(session(history)).isLeft)
  }
}
