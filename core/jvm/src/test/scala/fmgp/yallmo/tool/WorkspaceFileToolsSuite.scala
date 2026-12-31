package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import fmgp.yallmo.model.{MachineId, WorkspaceContext, YallmoError}
import fmgp.yallmo.orchestration.{AgentFunction, ExternalFunctionCall, ExternalFunctionResult}
import java.nio.charset.StandardCharsets.UTF_8
import munit.FunSuite
import zio.*
import zio.stream.ZStream

final class WorkspaceFileToolsSuite extends FunSuite {
  private val remote = WorkspaceContext.SSH(MachineId("fixture"), "/selected")
  private val local = WorkspaceContext.Local("/selected")
  private val read = new ReadTool
  private val ls = new LsTool
  private val write = new WriteTool
  private val edit = new EditTool

  test("captured adapters receive paths unchanged on Local and SSH, including writes that create parents") {
    for context <- List(local, remote) do {
      val host = new Memory("host")
      val selected = new Memory("selected")
      val captured = CapturedWorkspace(context, files = Some(selected))
      def invoke(tool: WorkspaceFileTool[?, ?], json: String) = run(execute(tool.inWorkspace(captured), host, json))
      assertEquals(invoke(read, """{"path":"../file"}"""), "selected")
      assertEquals(invoke(write, """{"path":"/new/child/file","content":"π"}"""), "Wrote 2 bytes.")
      assertEquals(selected.content, "π")
      invoke(edit, edits("π" -> "α"))
      assertEquals(selected.content, "α")
      assertEquals(selected.paths, Vector("../file", "/new/child/file", "file"))
      assertEquals(selected.replacements, Vector(true, false))
      assertEquals(host.paths, Vector.empty)
    }
  }

  test("missing selected adapters fail before parsing; a rooted binding cannot be widened by capture") {
    val host = new Memory("rooted")
    val selected = new Memory("selected")
    for context <- List(local, remote); tool <- List(read, ls, write, edit) do {
      val result = run(execute(tool.inWorkspace(CapturedWorkspace(context)), host, "not JSON").either)
      assert(result.left.exists(_.isInstanceOf[YallmoError.ToolExecutionFailed]))
    }
    assertEquals(host.paths, Vector.empty)
    val bound = AgentFunction.provideEnvironment(read, ZEnvironment[WorkspaceFiles](host))
    val rooted = WorkspaceFunction.localOnly(bound)
    def invoke(context: WorkspaceContext) = rooted
      .inWorkspace(CapturedWorkspace(context, files = Some(selected)))
      .execute(ExternalFunctionCall(read.definition.name, """{"path":"file"}"""))
    assertEquals(run(invoke(local)).text, "rooted")
    assert(run(invoke(remote).either).isLeft)
    assertEquals(selected.paths, Vector.empty)
    assertEquals(host.paths, Vector("file"))
  }

  test("an uncertain SSH replacement fails once without replay or local fallback") {
    val host = new Memory("host")
    val selected = new Memory("before") {
      override def replace(bytes: Chunk[Byte], createParents: Boolean) =
        super.replace(bytes, createParents) *> ZIO.fail(FsError.IoFailure("file", "outcome unknown"))
    }
    val tool = edit.inWorkspace(CapturedWorkspace(remote, files = Some(selected)))
    val error = run(execute(tool, host, edits("before" -> "after")).either)
    assert(error.left.exists(_.getMessage.contains("outcome unknown")))
    assertEquals(selected.paths, Vector("file"))
    assertEquals(selected.replacements, Vector(false))
    assertEquals(host.paths, Vector.empty)
  }

  test("ls defaults to cwd, keeps the sorted prefix, includes dotfiles and bounds output by entries and UTF-8 bytes") {
    val fs = new Memory("") {
      override def foreachEntry(visit: (String, Boolean) => Unit) = ZIO.succeed {
        (1 to 600).reverse.foreach(i => visit(f"z$i%03d", false))
        visit("B", true)
        visit("a", false)
        visit(".hidden", false)
      }
    }
    val page = run(execute(ls, fs, "{}"))
    assert(page.startsWith(".hidden\na\nB/\nz001\n"))
    assert(page.contains("z497\n\n[Entry limit reached (500). Use limit=1000"))
    assertEquals(fs.paths, Vector("."))
    assert(run(execute(ls, fs, """{"limit":0}""")).startsWith(".hidden\n\n[Entry limit reached (1)"))
    assert(run(execute(ls, fs, """{"limit":2.9}""")).startsWith(".hidden\na\n\n[Entry limit reached (2)"))
    assert(run(execute(ls, fs, """{"path":"../src","limit":800}""")).endsWith("z600"))
    assertEquals(fs.paths.last, "../src")
    val large = new Memory("") {
      override def foreachEntry(visit: (String, Boolean) => Unit) = ZIO.succeed {
        (1 to 500).foreach(i => visit(s"$i" + "π" * 100, false))
      }
    }
    val text = run(execute(ls, large, "{}"))
    assert(text.endsWith("[50 KiB limit reached]") && !text.contains("�"))
    assert(text.takeWhile(_ != '[').trim.getBytes(UTF_8).length <= 50 * 1024)
    assertEquals(run(execute(ls, new Memory(""), "{}")), "(empty directory)")
  }

  test("ls rejects malformed input before using filesystem permissions") {
    val fs = new Memory("")
    for json <- List("""{"path":null}""", """{"limit":"5"}""", """{"limit":null}""", """{"cwd":"/"}""") do
      assert(run(execute(ls, fs, json).either).isLeft)
    assertEquals(fs.paths, Vector.empty)
  }

  test("read handles split UTF-8, blank lines, CRLF, exact EOF and a final unterminated line") {
    val fs = new Memory("skip\n🚀\r\n\nend") {
      override def readBytes = super.readBytes.rechunk(1)
    }
    val first = run(execute(read, fs, """{"path":"file","offset":2,"limit":2}"""))
    assert(first.startsWith("🚀\r\n\n"))
    assert(first.contains("offset=4"))
    assertEquals(run(execute(read, fs, """{"path":"file","offset":4,"limit":1}""")), "end")
    assert(run(execute(read, fs, """{"path":"file","offset":5}""").either).isLeft)
    assertEquals(run(execute(read, new Memory("a\n"), """{"path":"file","limit":1}""")), "a\n")
    assertEquals(run(execute(read, new Memory(""), """{"path":"file"}""")), "")
  }

  test("read limits both lines and bytes, terminates early and never returns a split character") {
    val lines = new Memory("x\n" * ReadTool.MaxLines + "x") {
      override def readBytes = super.readBytes ++ ZStream.dieMessage("read past lookahead")
    }
    val page = run(execute(read, lines, """{"path":"file","limit":99999}"""))
    assert(page.contains(s"offset=${ReadTool.MaxLines + 1}"))
    val prefix = "a" * (ReadTool.MaxBytes - 2) + "\n"
    val fs = new Memory(prefix + "🚀\n")
    val bounded = run(execute(read, fs, """{"path":"file"}"""))
    assert(bounded.startsWith(prefix) && bounded.contains("offset=2") && !bounded.contains('�'))
    assertEquals(run(execute(read, fs, """{"path":"file","offset":2}""")), "🚀\n")
    val giant = new Memory("a" * (ReadTool.MaxBytes + 1)) {
      override def readBytes = super.readBytes ++ ZStream.dieMessage("unbounded line read")
    }
    assert(run(execute(read, giant, """{"path":"file"}""").either).left.exists(_.getMessage.contains("Line 1")))
  }

  test("line bounds must be positive JSON integers; malformed calls fail before opening files") {
    val fs = new Memory("never opened")
    for field <- List("offset", "limit"); value <- List("0", "-1", "1.5", "2147483648", "null", "\"2\"", "true") do {
      val json = s"""{"path":"file","$field":$value}"""
      assert(run(execute(read, fs, json).either).left.exists(_.isInstanceOf[YallmoError.InvalidToolArguments]), json)
    }
    val invalid = List(
      read -> "{}",
      read -> "not json",
      read -> """{"path":42}""",
      read -> ujson.Obj("path" -> "bad\u0000path").render(),
      read -> """{"path":""}""",
      write -> """{"path":"file","content":42}""",
      edit -> edits(),
      edit -> edits("" -> "bad"),
      edit -> edits(Vector.fill(129)("a" -> "b")*),
      edit -> """{"path":"file","edits":[{"oldText":"old","newText":"new","extra":1}]}""",
      edit -> edits("x" -> ("a" * FilesystemWriteToolDefinition.MaxArgumentChars))
    )
    invalid.foreach { (tool, json) =>
      assert(run(execute(tool, fs, json).either).left.exists(_.isInstanceOf[YallmoError.InvalidToolArguments]))
    }
    assertEquals(fs.paths, Vector.empty)
  }

  test("edit validates all matches on the original, applies out of order adjacent edits, preserves BOM and CRLF") {
    val fs = new Memory("\ufeff🚀a\r\nb\r\ncde\r\n")
    val result = run(executeResult(edit, fs, edits("de" -> "", "a\nb\n" -> "c\nnew\n", "c" -> "ok")))
    assertEquals(fs.content, "\ufeff🚀c\r\nnew\r\nok\r\n")
    assertEquals(fs.replacements, Vector(false))
    assertEquals(
      result,
      ExternalFunctionResult.FileEdited("file", Vector(AppliedEdit(3, 2), AppliedEdit(1, 3), AppliedEdit(3, 1)))
    )
    assertEquals(result.text, "Applied 3 edits.")
  }

  test("a mixed-ending source matches literal regions and preserves the other line endings") {
    val fs = new Memory("same\r\nuntouched\nsame\n")
    val result = run(executeResult(edit, fs, edits("same\n" -> "new\n")))
    assertEquals(fs.content, "same\r\nuntouched\nnew\n")
    assertEquals(result, ExternalFunctionResult.FileEdited("file", Vector(AppliedEdit(3, 1))))
  }

  test("missing, ambiguous (including self-overlap), nested and overlapping edits never replace the file") {
    val fs = new Memory("aaa abcdef")
    val invalid = List(
      edits("abc" -> "created", "created" -> "bad"),
      edits("def" -> "last", "missing" -> "bad"),
      edits("aa" -> "ambiguous"),
      edits("abc" -> "one", "cde" -> "two"),
      edits("abcdef" -> "one", "bc" -> "two"),
      edits("def" -> "one", "def" -> "two")
    )
    invalid.foreach(json => assert(run(execute(edit, fs, json).either).isLeft))
    assertEquals(fs.content, "aaa abcdef")
    assertEquals(fs.replacements, Vector.empty)
  }

  test("invalid UTF-8 and oversized edit sources fail without replacement or unbounded collection") {
    val invalid = new Memory("before") {
      override def readBytes = super.readBytes ++ ZStream.succeed(0xff.toByte)
    }
    assert(run(execute(read, invalid, """{"path":"file"}""").either).isLeft)
    assert(run(execute(edit, invalid, edits("before" -> "after")).either).isLeft)
    assertEquals(invalid.replacements, Vector.empty)
    val large = new Memory("before" + "x" * EditTool.MaxFileBytes) {
      override def readBytes = super.readBytes ++ ZStream.dieMessage("read beyond edit bound")
    }
    assert(run(execute(edit, large, edits("before" -> "after")).either).left.exists(_.getMessage.contains("limit")))
    assertEquals(large.replacements, Vector.empty)
  }

  test("a large Unicode replacement returns only its location and the singular summary") {
    val fs = new Memory("\ufeffbefore")
    val after = "🚀" * 10000
    val result = run(executeResult(edit, fs, edits("before" -> after)))
    assertEquals(result, ExternalFunctionResult.FileEdited("file", Vector(AppliedEdit(1, 1))))
    assertEquals(result.text, "Applied 1 edit.")
    assertEquals(fs.content, "\ufeff" + after)
  }

  test("edit records all positions, including identical replacements, without changing later coordinates") {
    val lines = (1 to 12).map(i => s"[$i]").toVector
    val fs = new Memory(lines.mkString("\n"))
    val result =
      run(executeResult(edit, fs, edits(lines.reverse.map(line => line -> (if line == "[1]" then "a\nb" else line))*)))
    assertEquals(result, ExternalFunctionResult.FileEdited("file", (1 to 12).reverse.map(AppliedEdit(_, 1)).toVector))
    assertEquals(result.text, "Applied 12 edits.")
    assertEquals(fs.content, (Vector("a", "b") ++ lines.tail).mkString("\n"))
    assertEquals(fs.replacements, Vector(false))
  }

  test("concurrent edits from independent tool instances never overwrite each other's changes") {
    val ids = (1 to 12).toList
    val fs = new Memory(ids.map(i => s"[$i]").mkString) {
      override def readBytes = super.readBytes ++ ZStream.fromZIO(ZIO.yieldNow).drain
    }
    run(ZIO.foreachParDiscard(ids) { i => execute(new EditTool, fs, edits(s"[$i]" -> s"($i)")) })
    assertEquals(fs.content, ids.map(i => s"($i)").mkString)
    assertEquals(fs.replacements.size, ids.size)
  }

  test("write waits for an in-flight edit and acquires the permit when that edit is interrupted") {
    val result = run {
      for {
        started <- Promise.make[Nothing, Unit]
        fs = new Memory("before") {
          override def readBytes = ZStream.fromZIO(started.succeed(()) *> ZIO.never)
        }
        editing <- execute(edit, fs, edits("before" -> "after")).fork
        _ <- started.await
        writing <- execute(write, fs, """{"path":"file","content":"written"}""").fork
        _ <- writing.status.repeatUntil(status => status.isSuspended || status.isDone)
        openedBeforeInterrupt = fs.paths
        _ <- editing.interrupt
        _ <- writing.join
      } yield (openedBeforeInterrupt, fs.content, fs.replacements)
    }
    assertEquals(result, (Vector("file"), "written", Vector(true)))
  }

  private def edits(changes: (String, String)*): String = ujson.write(
    ujson.Obj(
      "path" -> "file",
      "edits" -> ujson.Arr.from(
        changes.map((old, replacement) => ujson.Obj("oldText" -> old, "newText" -> replacement))
      )
    )
  )

  private def execute(tool: AgentFunction[WorkspaceFiles], files: WorkspaceFiles, json: String) =
    executeResult(tool, files, json).map(_.text)

  private def executeResult(tool: AgentFunction[WorkspaceFiles], files: WorkspaceFiles, json: String) =
    tool.execute(ExternalFunctionCall(tool.definition.name, json)).provideEnvironment(ZEnvironment(files))

  private class Memory(initial: String) extends WorkspaceFiles with WorkspaceFiles.File {
    @volatile var content = initial
    @volatile var paths = Vector.empty[String]
    @volatile var replacements = Vector.empty[Boolean]
    def withFile[A](path: String)(use: WorkspaceFiles.File => IO[FsError, A]): IO[FsError, A] = ZIO.suspendSucceed {
      paths :+= path
      use(this)
    }
    def foreachEntry(visit: (String, Boolean) => Unit): IO[FsError, Unit] = ZIO.unit
    def readBytes: ZStream[Any, FsError, Byte] = ZStream.fromChunk(Chunk.fromArray(content.getBytes(UTF_8)))
    def replace(bytes: Chunk[Byte], createParents: Boolean): IO[FsError, Unit] = ZIO.succeed {
      replacements :+= createParents
      content = new String(bytes.toArray, UTF_8)
    }
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
