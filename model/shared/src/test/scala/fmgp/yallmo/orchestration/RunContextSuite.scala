package fmgp.yallmo.orchestration

import fmgp.yallmo.model.WorkspaceContext

import fmgp.yallmo.model.{ExecutionId, MessagePayload}
import fmgp.yallmo.skill.{SkillContent, SkillRef}
import fmgp.yallmo.tool.{FunctionCall, FunctionCallId, FunctionGenericOutput, SkillLoaded, SkillsToolDefinition}
import munit.FunSuite
import scala.compiletime.testing.typeCheckErrors

final class RunContextSuite extends FunSuite {
  private val main = SkillRef("guide")
  private val section = SkillRef("guide", Some("references/nested/a.md"))
  private val other = SkillRef("another")
  private val callId = FunctionCallId.unsafe("skill-read")

  private def loaded(refs: SkillRef*): MessagePayload =
    MessagePayload.ToolOutput(SkillLoaded(callId, refs.map(_ -> SkillContent("CONTENT")).toMap))

  test("empty contexts and empty load results contain no loaded references") {
    assertEquals(RunContext(executionId = None).loadedSkills, Seq.empty[SkillRef])
    assertEquals(RunContext(List(loaded()), executionId = None).loadedSkills, Seq.empty[SkillRef])
  }

  test("main instructions and sections are independent loaded references") {
    assertEquals(RunContext(List(loaded(main)), executionId = None).loadedSkills, Seq(main))
    assertEquals(RunContext(List(loaded(section)), executionId = None).loadedSkills, Seq(section))
    assertEquals(RunContext(List(loaded(main), loaded(section)), executionId = None).loadedSkills, Seq(main, section))
  }

  test("all entries are collected with deterministic ordering independent of map and message order") {
    val entries = Seq(section, other, main).map(_ -> SkillContent("CONTENT"))
    val forward = SkillLoaded(callId, scala.collection.immutable.ListMap.from(entries))
    val reverse = SkillLoaded(callId, scala.collection.immutable.ListMap.from(entries.reverse))
    val expected = Seq(other, main, section)
    assertEquals(RunContext(List(MessagePayload.ToolOutput(forward)), executionId = None).loadedSkills, expected)
    assertEquals(RunContext(List(MessagePayload.ToolOutput(reverse)), executionId = None).loadedSkills, expected)
    assertEquals(
      RunContext(List(loaded(section), loaded(main), loaded(other)), executionId = None).loadedSkills,
      expected
    )
  }

  test("repeated reads and changed content produce one reference without removing occurrences") {
    val changed = MessagePayload.ToolOutput(SkillLoaded(callId, Map(main -> SkillContent("CHANGED"))))
    val context = RunContext(List(loaded(main), loaded(main), changed), executionId = None)
    assertEquals(context.loadedSkills, Seq(main))
    assertEquals(context.messages.size, 3)
  }

  test("calls, failures and text mentioning a skill are not successful loads") {
    val context = RunContext(
      List(
        MessagePayload.User("guide/references/nested/a.md"),
        MessagePayload.Assistant("I loaded guide"),
        MessagePayload.Context("available skills", "guide"),
        MessagePayload.ToolCall(
          FunctionCall(
            callId,
            SkillsToolDefinition.ReadSkill,
            """{"name":"guide"}""",
            workspace = WorkspaceContext.Here
          )
        ),
        MessagePayload.ToolOutput(
          FunctionGenericOutput(
            callId,
            SkillsToolDefinition.ReadSkill,
            """{"error":"failed"}""",
            workspace = WorkspaceContext.Here
          )
        )
      ),
      executionId = None
    )
    assertEquals(context.loadedSkills, Seq.empty[SkillRef])
  }

  test("the inventory follows the snapshot after append or history replacement without mutable state") {
    val original = RunContext(List(loaded(main)), executionId = None)
    val extended = original.append(loaded(section)).appendAll(List(loaded(other)))
    val replaced = extended.copy(messages = List(loaded(section)))
    assertEquals(original.loadedSkills, Seq(main))
    assertEquals(extended.loadedSkills, Seq(other, main, section))
    assertEquals(replaced.loadedSkills, Seq(section))
  }

  test("construction requires an explicit executionId even when messages are supplied") {
    val empty = typeCheckErrors("""
      import fmgp.yallmo.orchestration.RunContext
      RunContext()
    """)
    val messagesOnly = typeCheckErrors("""
      import fmgp.yallmo.orchestration.RunContext
      import fmgp.yallmo.model.MessagePayload
      RunContext(messages = Seq(MessagePayload.User("hello")))
    """)
    val constructor = typeCheckErrors("""
      import fmgp.yallmo.orchestration.RunContext
      new RunContext()
    """)
    val explicit = typeCheckErrors("""
      import fmgp.yallmo.orchestration.RunContext
      import fmgp.yallmo.model.{ExecutionId, MessagePayload}
      RunContext(executionId = None)
      RunContext(executionId = Some(ExecutionId.fresh))
      RunContext(Seq(MessagePayload.User("hello")), None)
      new RunContext(executionId = None)
    """)
    for errors <- Seq(empty, messagesOnly, constructor) do assert(errors.exists(_.message.contains("executionId")))
    assertEquals(explicit, Nil)
  }

  for executionId <- Seq(None, Some(ExecutionId.fresh)) do
    test(s"default messages, copies and append helpers retain execution identity $executionId") {
      val current = RunContext(executionId = executionId)
      val first = MessagePayload.User("first")
      val second = MessagePayload.Assistant("second")
      assertEquals(current.messages, Vector.empty[MessagePayload])
      val appended = current.append(first).appendAll(Seq(second))
      assertEquals(appended.messages, Seq(first, second))
      assertEquals(appended.executionId, executionId)
      assertEquals(appended.copy(messages = Seq(second)).executionId, executionId)
      assertEquals(current.messages, Vector.empty[MessagePayload])
    }
}
