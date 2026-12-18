package fmgp.yallmo.tool

import fmgp.yallmo.model.WorkspaceContext

import fmgp.yallmo.model.{AgentId, Message, MessageData, MessagePayload}
import fmgp.yallmo.skill.{SkillContent, SkillRef}
import java.time.Instant
import munit.FunSuite
import zio.json.*

final class SkillLoadedSuite extends FunSuite {
  private val callId = FunctionCallId.unsafe("skill-read")
  private val contents = Map(
    SkillRef("guide") -> SkillContent("MAIN"),
    SkillRef("guide", Some("references/nested/a.md")) -> SkillContent("SECTION \"quoted\"\n🌍")
  )
  private val loaded = SkillLoaded(callId, contents)

  test("typed skill loads persist references and contents, without duplicated rendered output") {
    val output: FunctionCallOutput = loaded
    val json = output.toJson
    assertEquals(json.fromJson[SkillLoaded], Right(loaded))
    assertEquals(json.fromJson[FunctionCallOutput], Right(output))
    assertEquals(loaded.name, SkillsToolDefinition.ReadSkill)
    assert(json.contains("\"name\":\"readSkill\""))
    assert(!json.contains("\"output\"") && !json.contains("contentHash") && !json.contains("SkillLoaded"))
    assertEquals(loaded.output, loaded.renderForLlm)
    assertEquals(loaded.renderForLlm.fromJson[Map[SkillRef, SkillContent]], Right(contents))
  }

  test("rendering and content-addressed messages are stable regardless of map insertion order") {
    val entries = (1 to 12).map(index => SkillRef(s"guide-$index") -> SkillContent(s"BODY $index"))
    val first = loaded.copy(skills = scala.collection.immutable.ListMap.from(entries))
    val second = loaded.copy(skills = scala.collection.immutable.ListMap.from(entries.reverse))
    assertEquals(first.renderForLlm, second.renderForLlm)
    assertEquals(first.toJson, second.toJson)
    val message = Message(MessageData(AgentId("reader"), None, Instant.EPOCH, MessagePayload.ToolOutput(first)))
    assertEquals(message.toJson.fromJson[Message], Right(message))
    assertEquals(
      message.copy(data = message.data.copy(payload = MessagePayload.ToolOutput(second))).toJson,
      message.toJson
    )
  }

  test("empty content and an empty collection round-trip without inventing loaded references") {
    Seq(Map.empty[SkillRef, SkillContent], Map(SkillRef("empty") -> SkillContent(""))).foreach { skills =>
      val value: FunctionCallOutput = SkillLoaded(callId, skills)
      assertEquals(value.toJson.fromJson[FunctionCallOutput], Right(value))
    }
  }

  test("legacy generic reads and read failures remain generic, not inferred skill loads") {
    Seq("""{"name":"guide","content":"MAIN","availableSections":[]}""", """{"error":{"kind":"UnknownSkill"}}""")
      .foreach { text =>
        val legacy: FunctionCallOutput =
          FunctionGenericOutput(callId, SkillsToolDefinition.ReadSkill, text, workspace = WorkspaceContext.Here)
        assertEquals(legacy.toJson.fromJson[FunctionCallOutput], Right(legacy))
      }
  }

  test("invalid typed records fail closed rather than falling back to generic output") {
    val json = loaded.toJson
    Seq(
      json.replace("\"skills\":{", "\"skills\":null,\"unused\":{"),
      """{"callId":"skill-read","name":"readSkill","skills":{"guide/":"bad"},"output":"fallback"}""",
      """{"callId":"skill-read","name":"readSkill","skills":{"guide":42},"output":"fallback"}"""
    ).foreach(value => assert(value.fromJson[FunctionCallOutput].isLeft, clues(value)))
    assert(json.replace("readSkill", "other").fromJson[SkillLoaded].isLeft)
  }
}
