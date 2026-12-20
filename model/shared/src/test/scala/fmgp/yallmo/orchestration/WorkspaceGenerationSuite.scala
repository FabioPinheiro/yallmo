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
