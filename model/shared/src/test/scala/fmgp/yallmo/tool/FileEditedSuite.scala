package fmgp.yallmo.tool

import fmgp.yallmo.model.{AgentId, MachineId, Message, MessageData, MessagePayload, WorkspaceContext}
import fmgp.yallmo.orchestration.ExternalFunctionResult
import java.time.Instant
import munit.FunSuite
import zio.json.*
import zio.json.ast.Json

final class FileEditedSuite extends FunSuite {
  private val callId = FunctionCallId.unsafe("edit-1")
  private val positions = Vector(AppliedEdit(2, 1), AppliedEdit(1, 3))
  private val edited = FileEdited(callId, "../src/π.txt", positions, WorkspaceContext.Local("/project"))

  private def message(output: FunctionCallOutput): Message =
    Message(MessageData(AgentId("editor"), None, Instant.EPOCH, MessagePayload.ToolOutput(output)))

  test("typed FileEdited persists only identity, requested path, original positions and workspace") {
    for workspace <- List(WorkspaceContext.Here, edited.workspace, WorkspaceContext.SSH(MachineId("fixture"), "/src"))
    do {
      val result = edited.copy(workspace = workspace)
      val json = (result: FunctionCallOutput).toJson
      assertEquals(json.fromJson[FileEdited], Right(result))
      assertEquals(json.fromJson[FunctionCallOutput], Right(result))
      val required = Set("callId", "name", "path", "edits")
      val fields = if workspace == WorkspaceContext.Here then required else required + "workspace"
      assertEquals(json.fromJson[Json.Obj].map(_.fields.map(_._1).toSet), Right(fields))
      val saved = message(result)
      assertEquals(saved.toJson.fromJson[Message], Right(saved))
      assertEquals(saved.payload.contentStr, "Applied 2 edits.")
    }
    val single = edited.copy(edits = positions.take(1))
    assertEquals(single.output, "Applied 1 edit.")
    assertEquals(ExternalFunctionResult.FileEdited(single.path, single.edits).text, single.output)
    assertEquals(ExternalFunctionResult.FileEdited(edited.path, edited.edits).text, edited.output)
  }

  test("historical edit previews and generic failures replay with their original text and identity") {
    for text <- List(
        "Applied 1 edit(s).\n@@ line 1 @@\n- before\n+ after",
        """{"error":{"kind":"ToolExecutionFailed"}}"""
      )
    do {
      val legacy = FunctionGenericOutput(callId, FilesystemWriteToolDefinition.Edit, text, edited.workspace)
      val original = message(legacy)
      val reloaded = original.toJson.fromJson[Message].fold(fail(_), identity)
      assertEquals(reloaded, original)
      assertEquals(reloaded.id, original.id)
      assertEquals(reloaded.payload.contentStr, text)
    }
  }

  test("edit decoding prefers a valid typed result, falls back to a valid generic result, or fails") {
    val json = edited.toJson
    val legacy = FunctionGenericOutput(callId, FilesystemWriteToolDefinition.Edit, "legacy fallback", edited.workspace)
    val genericOutput = s"\"output\":${legacy.output.toJson}"
    def addOutput(json: String, field: String = genericOutput): String = json.dropRight(1) + s",$field}"

    assertEquals(addOutput(json).fromJson[FunctionCallOutput], Right(edited))
    for bad <- List(
        edited.copy(path = "").toJson,
        edited.copy(path = "bad\u0000path").toJson,
        edited.copy(edits = Vector.empty).toJson,
        edited.copy(edits = Vector.fill(FilesystemWriteToolDefinition.MaxEdits + 1)(AppliedEdit(1, 1))).toJson,
        edited.copy(edits = Vector(AppliedEdit(0, 1))).toJson,
        edited.copy(edits = Vector(AppliedEdit(1, -1))).toJson,
        json.replace("\"startColumn\":1", "\"startColumn\":\"one\""),
        json.replace("\"startLine\":2,", "")
      )
    do {
      assert(bad.fromJson[FileEdited].isLeft, bad)
      assert(bad.fromJson[FunctionCallOutput].isLeft, bad)
      assertEquals(addOutput(bad).fromJson[FunctionCallOutput], Right(legacy))
      assert(addOutput(bad, "\"output\":99").fromJson[FunctionCallOutput].isLeft, bad)
    }
    val wrongName = json.replace("\"name\":\"edit\"", "\"name\":\"write\"")
    assert(wrongName.fromJson[FileEdited].isLeft)
    assert(wrongName.fromJson[FunctionCallOutput].isLeft)
  }
}
