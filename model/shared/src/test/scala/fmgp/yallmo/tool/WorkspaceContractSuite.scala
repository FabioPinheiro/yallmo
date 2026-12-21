package fmgp.yallmo.tool

import fmgp.yallmo.model.MachineId
import munit.FunSuite
import zio.Duration
import zio.json.*

final class WorkspaceContractSuite extends FunSuite {
  private def roundTrip[A, B](contract: FunctionContract[A, B], args: A): Unit = {
    val json = contract.encode(args)
    assertEquals(FunctionToolDefinition.validateArgument(json, contract.definition.inputSchema), Right(()))
    assertEquals(contract.decode(json), Right(args))
  }

  test("typed arguments round-trip through the advertised schemas without any executor") {
    import FilesystemToolDefinition.*
    import FilesystemWriteToolDefinition.*
    roundTrip(read, ReadArguments("src/file"))
    roundTrip(read, ReadArguments("src/file", Some(2), Some(10)))
    roundTrip(ls, LsArguments())
    roundTrip(ls, LsArguments(Some(".."), Some(BigDecimal("2.5"))))
    roundTrip(write, WriteArguments("file", "hello 🚀\n"))
    roundTrip(edit, EditArguments("file", Vector(Replacement("hello", "world"))))
    roundTrip(BashToolDefinition.bash, BashToolDefinition.Arguments("pwd"))
    roundTrip(WorkspaceToolDefinition.cwd, WorkspaceToolDefinition.CwdArguments("../project"))
    roundTrip(RemoteToolDefinition.connect, RemoteToolDefinition.ConnectArguments(MachineId("fixture")))
    roundTrip(RemoteToolDefinition.status, RemoteToolDefinition.NoArguments())
    roundTrip(RemoteToolDefinition.disconnect, RemoteToolDefinition.NoArguments())
  }

  test("only omitted options get defaults; malformed and duplicate arguments are rejected") {
    import FilesystemToolDefinition.*
    assertEquals(ls.decode("{}").map(a => a.directory -> a.entryLimit), Right("." -> 500))
    assertEquals(ls.decode("""{"limit":2.9}""").map(_.entryLimit), Right(2))
    assertEquals(ls.decode("""{"limit":0}""").map(_.entryLimit), Right(1))
    assert(ls.decode("""{"limit":null}""").isLeft)
    assert(read.decode("""{"path":"file","limit":null}""").isLeft)
    assert(read.decode("""{"path":"file","offset":0}""").isLeft)
    assert(read.decode("""{"path":"a","path":"b"}""").isLeft)
    assert(read.decode("""{"path":"file","extra":true}""").isLeft)
    assert(WorkspaceToolDefinition.cwd.decode("""{"path":""}""").isLeft)
    assert(RemoteToolDefinition.connect.decode("""{"target":"not:a:name"}""").isLeft)
    assert(RemoteToolDefinition.status.decode("""{"target":"fixture"}""").isLeft)
    assert(RemoteToolDefinition.disconnect.decode("null").isLeft)
  }

  test("mutation validation rejects ambiguous input before file access") {
    import FilesystemWriteToolDefinition.*
    assert(write.decode("""{"path":"","content":"text"}""").isLeft)
    assert(write.decode(write.encode(WriteArguments("file", "\ud800"))).isLeft)
    assert(edit.decode("""{"path":"file","edits":[]}""").isLeft)
    assert(edit.decode("""{"path":"file","edits":[{"oldText":"","newText":"a"}]}""").isLeft)
    assert(edit.decode("""{"path":"file","edits":[{"oldText":"a","oldText":"b","newText":"c"}]}""").isLeft)
    val tooMany = EditArguments("file", Vector.fill(MaxEdits + 1)(Replacement("old", "new")))
    assert(edit.decode(edit.encode(tooMany)).isLeft)
  }

  test("Bash preserves fractional seconds and its four-field result without execution metadata") {
    import BashToolDefinition.*
    val default = Duration.fromSeconds(7)
    assertEquals(bash.decode("""{"command":"pwd"}""").map(_.durationOr(default)), Right(default))
    assertEquals(
      bash.decode("""{"command":"pwd","timeout":0.125000001}""").map(_.durationOr(default)),
      Right(Duration.fromNanos(125000001))
    )
    for value <- List("null", "0", "-1", "1e20", "\"1\"") do
      assert(bash.decode(s"""{"command":"pwd","timeout":$value}""").isLeft)
    val expected = Result(0, false, "ok", false)
    assertEquals(bash.result(expected).text.fromJson[Result], Right(expected))
  }
}
