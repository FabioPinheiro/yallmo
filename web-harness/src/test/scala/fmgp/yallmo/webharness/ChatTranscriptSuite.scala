package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import java.time.Instant
import munit.FunSuite
import zio.Chunk

final class ChatTranscriptSuite extends FunSuite {
  private def messages(roles: String*): List[MessageSnapshot] = roles.zipWithIndex.map { (role, index) =>
    MessageSnapshot(
      MessageId.unsafe("sha256:" + f"$index%064x"),
      AgentId("test"),
      None,
      Instant.EPOCH,
      role,
      None,
      Chunk.empty
    )
  }.toList

  test("off preserves all individual cards and order") {
    val history = messages("user", "reasoning", "tool_call", "tool_result", "assistant")
    val entries = ChatTranscript.entries(history, compact = false)
    assertEquals(entries.map(_.messages), history.map(List(_)))
    assert(entries.forall(!_.grouped))
  }

  test("compact groups only consecutive intermediate roles without losing messages") {
    val history = messages("system", "user", "reasoning", "tool_call", "tool_result", "assistant", "user", "reasoning")
    val entries = ChatTranscript.entries(history, compact = true)
    assertEquals(entries.map(_.messages.size), List(1, 1, 3, 1, 1, 1))
    assertEquals(entries.flatMap(_.messages), history)
    assertEquals(entries.filter(_.grouped).map(_.active), List(false, true))
  }

  test("live group grows with a stable key then closes on a newer assistant") {
    val history = messages("user", "reasoning", "tool_call", "tool_result", "assistant")
    val first = ChatTranscript.entries(history.take(2), compact = true).last
    val growing = ChatTranscript.entries(history.take(4), compact = true).last
    val finished = ChatTranscript.entries(history, compact = true)(1)
    assert(first.active && growing.active)
    assertEquals(growing.id, first.id)
    assertEquals(finished.id, first.id)
    assert(!finished.active)
  }

  test("user and unknown roles form boundaries but do not complete an assistant response") {
    val history = messages("reasoning", "user", "tool_call", "notice", "tool_result")
    val entries = ChatTranscript.entries(history, compact = true)
    assertEquals(entries.map(_.messages.size), List.fill(5)(1))
    assert(entries.filter(_.grouped).forall(_.active))
    assertEquals(ChatTranscript.entries(Nil, compact = true), Nil)
  }
}
