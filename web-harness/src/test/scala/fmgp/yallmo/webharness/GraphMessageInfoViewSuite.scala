package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.skill.SkillRef
import java.time.Instant
import munit.FunSuite
import zio.Chunk

final class GraphMessageInfoViewSuite extends FunSuite {
  private def message(name: String, parent: Option[MessageSnapshot] = None, refs: String*): MessageSnapshot =
    MessageSnapshot(
      MessageId.sha256(name),
      AgentId("test"),
      parent.map(_.id),
      Instant.EPOCH,
      "tool_result",
      None,
      Chunk.empty,
      loadedSkills = Chunk.fromIterable(refs.map(SkillRef(_)))
    )

  test("loaded skills are distinct, sorted and restricted to the selected ancestry") {
    val root = message("root", None, "z", "guide")
    val selected = message("selected", Some(root), "guide", "a")
    val sibling = message("sibling", Some(root), "unrelated")
    val inventory = List(root, selected, sibling).map(m => m.id -> m).toMap
    assertEquals(
      GraphLoadedSkillsView.loadedSkills(selected, inventory),
      (List("a", "guide", "z").map(SkillRef(_)), true)
    )
  }

  test("sections stay distinct and missing ancestry is not presented as an empty complete list") {
    val root = message("root", None, "guide")
    val selected = message("selected", Some(root)).copy(loadedSkills = Chunk(SkillRef("guide", Some("details.md"))))
    assertEquals(
      GraphLoadedSkillsView.loadedSkills(selected, Map(root.id -> root)),
      (List(SkillRef("guide"), SkillRef("guide", Some("details.md"))), true)
    )
    assertEquals(
      GraphLoadedSkillsView.loadedSkills(selected, Map.empty),
      (List(SkillRef("guide", Some("details.md"))), false)
    )
    assertEquals(GraphLoadedSkillsView.loadedSkills(message("empty"), Map.empty), (Nil, true))
  }

  test("session summaries follow only the current head and remove skills from a branch that is no longer selected") {
    val root = message("root", None, "guide")
    val first = message("first", Some(root), "first-only", "guide")
    val other = message("other", Some(root), "other-only")
    val inventory = List(root, first, other).map(m => m.id -> m).toMap
    assertEquals(
      GraphLoadedSkillsView.forHead(Some(first.id), inventory),
      (List("first-only", "guide").map(SkillRef(_)), true)
    )
    assertEquals(
      GraphLoadedSkillsView.forHead(Some(other.id), inventory),
      (List("guide", "other-only").map(SkillRef(_)), true)
    )
    assertEquals(GraphLoadedSkillsView.forHead(Some(root.id), inventory), (List(SkillRef("guide")), true))
  }

  test("an empty session has no loaded skills, whereas a missing head has incomplete ancestry") {
    val loaded = message("loaded", None, "guide")
    val inventory = Map(loaded.id -> loaded)
    assertEquals(GraphLoadedSkillsView.forHead(None, inventory), (Nil, true))
    assertEquals(GraphLoadedSkillsView.forHead(Some(MessageId.sha256("missing")), inventory), (Nil, false))
  }

  test("direct children are newest first with precise timestamps, independent of descendants or inventory order") {
    val root = message("root")
    val older = message("older", Some(root)).copy(timestamp = Instant.parse("2026-12-03T16:55:29Z"))
    val newer = message("newer", Some(root)).copy(timestamp = Instant.parse("2026-12-03T16:55:29.000000001Z"))
    val grandchild = message("grandchild", Some(newer)).copy(timestamp = Instant.parse("2026-12-04T00:00:00Z"))
    val unrelated = message("unrelated")
    val inventory = List(root, newer, grandchild, older, unrelated).map(m => m.id -> m).toMap
    assertEquals(GraphMessageInfoView.children(root.id, inventory).map(_.id), List(newer.id, older.id))
    assertEquals(GraphMessageInfoView.children(older.id, inventory), Nil)
    val sameTime = older.copy(id = MessageId.sha256("tie"))
    val tied = Map(older.id -> older, sameTime.id -> sameTime)
    assertEquals(GraphMessageInfoView.children(root.id, tied).map(_.id), tied.keys.toList.sortBy(MessageId.value))
  }

  test("session links include only pointers at the selected message, sorted by session ID") {
    val root = message("root")
    val child = message("child", Some(root))
    val a = GraphSessionNode("a", Some(MessageId.value(root.id)))
    val z = GraphSessionNode("z", a.head)
    val other = GraphSessionNode("other", Some(MessageId.value(child.id)))
    val missing = GraphSessionNode("missing", a.head, Some("unavailable"))
    assertEquals(GraphMessageInfoView.sessionsAt(root.id, List(z, other, missing, a)), List(a, z))
  }

  test("cyclic ancestry terminates and is marked incomplete") {
    val root = message("cycle", None, "guide")
    val cyclic = root.copy(parentId = Some(root.id))
    assertEquals(GraphLoadedSkillsView.loadedSkills(cyclic, Map(cyclic.id -> cyclic)), (List(SkillRef("guide")), false))
  }
}
