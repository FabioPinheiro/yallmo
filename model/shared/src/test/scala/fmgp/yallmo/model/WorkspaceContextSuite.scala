package fmgp.yallmo.model

import fmgp.yallmo.model.WorkspaceContext.*
import munit.FunSuite
import zio.json.*

final class WorkspaceContextSuite extends FunSuite {
  private case class Call(workspace: WorkspaceContext) derives JsonCodec

  test("machine IDs use the same validated strings as values and object keys") {
    val id = MachineId("docker-ssh")
    assertEquals(id.toJson, "\"docker-ssh\"")
    assertEquals(Map(id -> 1).toJson, """{"docker-ssh":1}""")
    assertEquals(id.toJson.fromJson[MachineId], Right(id))
    assert("\"bad:name\"".fromJson[MachineId].isLeft)
    assert("""{"bad:name":1}""".fromJson[Map[MachineId, Int]].isLeft)
  }

  test("Here is a missing field, never an explicit null") {
    assertEquals(Call(Here).toJson, "{}")
    assertEquals(Call(Here).toJsonAST, Right(ast.Json.Obj()))
    assertEquals("{}".fromJson[Call], Right(Call(Here)))
    assertEquals(ast.Json.Obj().as[Call], Right(Call(Here)))
    assert("""{"workspace":null}""".fromJson[Call].isLeft)
    assert("null".fromJson[WorkspaceContext].isLeft)
    intercept[IllegalArgumentException]((Here: WorkspaceContext).toJson)
  }

  test("compact workspace strings preserve every colon in the path") {
    for (context, text) <- List[(WorkspaceContext, String)](
        Local("path/to/folder") -> "CWD:path/to/folder",
        Local("C:\\work") -> "CWD:C:\\work",
        SSH(MachineId("buildbox"), "remote/path") -> "SSH:buildbox:remote/path",
        SSH(MachineId("docker-ssh"), "/srv/a:b:c") -> "SSH:docker-ssh:/srv/a:b:c"
      )
    do {
      assertEquals(context.toJson, text.toJson)
      assertEquals(text.toJson.fromJson[WorkspaceContext], Right(context))
      assertEquals(Call(context).toJson, s"""{"workspace":${text.toJson}}""")
      assertEquals(Call(context).toJson.fromJson[Call], Right(Call(context)))
      assertEquals(Call(context).toJsonAST.flatMap(_.as[Call]), Right(Call(context)))
    }
  }

  test("invalid markers, missing paths and ambiguous remote IDs are rejected") {
    for text <- List("", "CWD:", "SSH:", "SSH:host", "SSH:host:", "SSH::/tmp", "SSH: host:/tmp", "other:path") do
      assert(text.toJson.fromJson[WorkspaceContext].isLeft, text)
    assert("""{"cwd":"/tmp"}""".fromJson[WorkspaceContext].isLeft)
    intercept[IllegalArgumentException](MachineId("build:box"))
  }
  test("Workspace preserves its persisted tag and only chronological accepted events select a workspace") {
    val remote = SSH(MachineId("fixture"), "/recorded")
    val event: MessagePayload = MessagePayload.Workspace(remote)
    val persisted = """{"WorkspaceChanged":{"workspace":"SSH:fixture:/recorded"}}"""
    assertEquals(event.toJson, persisted)
    assertEquals(persisted.fromJson[MessagePayload], Right(event))
    val data = s"""{"agentId":"fixture","timestamp":"1970-01-01T00:00:00Z","payload":$persisted}"""
    val id = MessageId.sha256(data)
    val record = s"""{"id":"${MessageId.value(id)}","data":$data}"""
    assertEquals(record.fromJson[Message].map(_.id), Right(id))
    assertEquals(event.role, MessageRole.Workspace)
    assertEquals(event.role.wireName, "workspace_changed")
    val here: MessagePayload = MessagePayload.Workspace(Here)
    assertEquals(here.toJson.fromJson[MessagePayload], Right(here))
    assertEquals(WorkspaceContext.fromHistory(Seq.empty), Here)
    val call = fmgp.yallmo.tool.FunctionCall(
      fmgp.yallmo.tool.FunctionCallId.unsafe("call"),
      fmgp.yallmo.tool.FunctionKey.unsafe("probe"),
      "{}",
      workspace = Local("/not-selection")
    )
    val history = Seq(event, MessagePayload.ToolCall(call), MessagePayload.Context("workspace", "fake"))
    assertEquals(WorkspaceContext.fromHistory(history), remote)
    assertEquals(WorkspaceContext.fromHistory(history :+ here), Here)
    assertEquals(WorkspaceContext.fromHistory(history.take(0)), Here)
  }

}
