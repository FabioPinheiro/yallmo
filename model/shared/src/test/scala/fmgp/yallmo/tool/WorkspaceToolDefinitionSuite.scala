package fmgp.yallmo.tool

import munit.FunSuite
import zio.Chunk

final class WorkspaceToolDefinitionSuite extends FunSuite {
  private def checkSchema(definition: FunctionToolDefinition, valid: List[String], invalid: List[String]): Unit = {
    assertEquals(definition.validate, Right(definition))
    assert(!definition.inputSchema.additionalProperties)
    valid.foreach(json =>
      assertEquals(FunctionToolDefinition.validateArgument(json, definition.inputSchema), Right(()))
    )
    invalid.foreach(json => assert(FunctionToolDefinition.validateArgument(json, definition.inputSchema).isLeft, json))
  }

  test("read, mutations, Bash, cwd and SSH controls have distinct permission groups") {
    val groups = List(
      FilesystemToolDefinition,
      FilesystemWriteToolDefinition,
      BashToolDefinition,
      WorkspaceToolDefinition,
      RemoteToolDefinition
    )
    assertEquals(
      groups.map(tool => tool.name.value -> tool.functions.map(_.name.value)).toMap,
      Map(
        "filesystem" -> Set("read", "ls"),
        "filesystemWrite" -> Set("write", "edit"),
        "bash" -> Set("bash"),
        "workspace" -> Set("cwd"),
        "remoteWorkspace" -> Set("remoteConnect", "remoteStatus", "remoteDisconnect")
      )
    )
    assertEquals(
      ToolDefinition.available(Chunk.fromIterable(groups), Chunk(WorkspaceToolDefinition.CwdDefinition)),
      Chunk[ToolDefinition](WorkspaceToolDefinition)
    )
    val keys = groups.flatMap(_.functions.map(_.name))
    assertEquals(
      keys.filter(RemoteToolDefinition.changesWorkspace).toSet,
      Set(WorkspaceToolDefinition.Cwd, RemoteToolDefinition.Connect, RemoteToolDefinition.Disconnect)
    )
  }

  test("read requires path and accepts independent optional integer offset and limit") {
    checkSchema(
      FilesystemToolDefinition.ReadDefinition,
      valid = List(
        """{"path":"file"}""",
        """{"path":"../file","offset":2}""",
        """{"path":"/tmp/file","limit":5}""",
        """{"path":"file","offset":1,"limit":3}"""
      ),
      invalid = List(
        "{}",
        """{"path":1}""",
        """{"path":"file","offset":1.5}""",
        """{"path":"file","limit":1.5}""",
        """{"path":"file","limit":null}""",
        """{"path":"file","target":"other"}"""
      )
    )
  }

  test("ls accepts optional path and numeric limit, without routing arguments") {
    checkSchema(
      FilesystemToolDefinition.LsDefinition,
      valid = List("{}", """{"path":"../src"}""", """{"limit":5}""", """{"path":"/tmp","limit":2.5}"""),
      invalid = List("""{"path":1}""", """{"limit":null}""", """{"target":"other"}""")
    )
  }

  test("write requires string path and content") {
    checkSchema(
      FilesystemWriteToolDefinition.WriteDefinition,
      valid = List("""{"path":"file","content":""}"""),
      invalid = List("""{"path":"file"}""", """{"content":"text"}""", """{"path":"file","content":false}""")
    )
  }

  test("edit requires path and an array of closed oldText/newText pairs") {
    checkSchema(
      FilesystemWriteToolDefinition.EditDefinition,
      valid = List("""{"path":"file","edits":[{"oldText":"a","newText":"b"},{"oldText":"c","newText":""}]}"""),
      invalid = List(
        """{"path":"file"}""",
        """{"edits":[{"oldText":"a","newText":"b"}]}""",
        """{"path":"file","edits":{"oldText":"a","newText":"b"}}""",
        """{"path":"file","edits":[{"oldText":"a"}]}""",
        """{"path":"file","edits":[{"newText":"b"}]}""",
        """{"path":"file","edits":[{"oldText":"a","newText":"b"},{"oldText":"c","newText":1}]}""",
        """{"path":"file","edits":[{"oldText":"a","newText":"b","extra":true}]}"""
      )
    )
  }

  test("bash accepts optional numeric timeout in seconds and no destination override") {
    checkSchema(
      BashToolDefinition.ExecuteDefinition,
      valid = List("""{"command":"pwd"}""", """{"command":"pwd","timeout":0.5}"""),
      invalid = List(
        """{"timeout":10}""",
        """{"command":"pwd","timeout":"10"}""",
        """{"command":"pwd","timeout":null}""",
        """{"command":"pwd","cwd":"/tmp"}"""
      )
    )
  }

  test("cwd takes only path, not the legacy directory or a target") {
    checkSchema(
      WorkspaceToolDefinition.CwdDefinition,
      valid = List("""{"path":".."}""", """{"path":"/tmp"}"""),
      invalid = List("{}", """{"path":null}""", """{"directory":"/tmp"}""", """{"path":"/tmp","target":"other"}""")
    )
  }
}
