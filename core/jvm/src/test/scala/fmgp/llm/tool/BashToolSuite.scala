package fmgp.yallmo.tool

import fmgp.yallmo.model.{MachineId, WorkspaceContext, YallmoError}
import fmgp.yallmo.orchestration.ExternalFunctionCall
import munit.FunSuite
import zio.*

import java.nio.file.Path

final class BashToolSuite extends FunSuite {
  private val tool = new BashTool(workspace = Path.of("").toAbsolutePath.normalize)

  test("bash tool returns the command exit code and combined output") {
    val result = run(
      tool
        .execute(ExternalFunctionCall(BashToolDefinition.Execute, """{"command":"printf hello; printf error >&2"}"""))
        .provide(BashExecutor.live)
    )
    val output = ujson.read(result.text)

    assertEquals(output("exitCode").num.toInt, 0)
    assertEquals(output("timedOut").bool, false)
    assertEquals(output("output").str, "helloerror")
    assertEquals(output("truncated").bool, false)
  }

  test("bash tool rejects malformed arguments") {
    val result =
      run(tool.execute(ExternalFunctionCall(BashToolDefinition.Execute, "{}")).either.provide(BashExecutor.live))

    assert(result.isLeft)
  }

  test("local and captured SSH Bash apply timeout seconds per call without changing configured limits") {
    val configured = new BashTool(timeout = 7.seconds, maxOutputBytes = 123)
    val calls = run(Ref.make(Vector.empty[(String, String, Duration, Int)]))
    val local = new BashExecutor {
      def isAvailable = ZIO.succeed(true)
      def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int) =
        calls.update(_ :+ ("local", command, timeout, maxOutputBytes)).as(CommandOutput(0, false, "", false))
    }
    val ssh = new BashExecutor.Workspace {
      def execute(command: String, timeout: Duration, maxOutputBytes: Int) =
        calls.update(_ :+ ("ssh", command, timeout, maxOutputBytes)).as(CommandOutput(0, false, "", false))
    }
    val remote = CapturedWorkspace(WorkspaceContext.SSH(MachineId("fixture"), "/selected"), Some(ssh))
    for captured <- List(CapturedWorkspace(WorkspaceContext.Local("selected")), remote) do {
      val bound = configured.inWorkspace(captured)
      def invoke(json: String): Unit = {
        val call = ExternalFunctionCall(BashToolDefinition.Execute, json)
        run(bound.execute(call).provideEnvironment(ZEnvironment[BashExecutor](local)).unit)
      }
      invoke("""{"command":"fraction","timeout":0.125000001}""")
      invoke("""{"command":"longer","timeout":9}""")
      invoke("""{"command":"default"}""")
    }
    assertEquals(
      run(calls.get),
      Vector("local", "ssh").flatMap { destination =>
        Vector(
          (destination, "fraction", 125000001.nanos, 123),
          (destination, "longer", 9.seconds, 123),
          (destination, "default", 7.seconds, 123)
        )
      }
    )
  }

  test("invalid timeouts fail before local or captured SSH dispatch") {
    val local = new BashExecutor {
      def isAvailable = ZIO.succeed(true)
      def execute(command: String, workspace: Path, timeout: Duration, maxOutputBytes: Int) =
        ZIO.dieMessage("Unexpected local command")
    }
    val ssh = new BashExecutor.Workspace {
      def execute(command: String, timeout: Duration, maxOutputBytes: Int) = ZIO.dieMessage("Unexpected SSH command")
    }
    val remote = CapturedWorkspace(WorkspaceContext.SSH(MachineId("fixture"), "/selected"), Some(ssh))
    for {
      bound <- List(tool, tool.inWorkspace(remote))
      value <- List("0", "-0.1", "null", "false", "\"1\"", "1e309", "1e20", "NaN", "Infinity", "0,\"timeout\":1")
    } {
      val call = ExternalFunctionCall(BashToolDefinition.Execute, s"""{"command":"ignored","timeout":$value}""")
      val result = run(bound.execute(call).either.provideEnvironment(ZEnvironment[BashExecutor](local)))
      assert(result.left.exists(_.isInstanceOf[YallmoError.InvalidToolArguments]), clues(value, result))
    }
  }

  test("local command failures, output limits and timeouts retain the ordinary result shape") {
    val workspace = Path.of("").toAbsolutePath.normalize
    val result = run(
      new BashTool(workspace, maxOutputBytes = 4)
        .execute(ExternalFunctionCall(BashToolDefinition.Execute, """{"command":"printf abcdef; exit 9"}"""))
        .provide(BashExecutor.live)
    )
    val output = ujson.read(result.text)
    assertEquals(output("exitCode").num.toInt, 9)
    assertEquals(output("output").str, "abcd")
    assertEquals(output("truncated").bool, true)
    val timeout = run(
      new BashTool(workspace, timeout = 100.millis)
        .execute(ExternalFunctionCall(BashToolDefinition.Execute, """{"command":"printf started; exec sleep 20"}"""))
        .provide(BashExecutor.live)
    )
    assertEquals(ujson.read(timeout.text)("timedOut").bool, true)
  }

  test("captured local workspace binding shares ordinary parsing and rendering") {
    val result = run(
      ZIO
        .serviceWithZIO[BashExecutor] { executor =>
          val bound = tool.inWorkspace(BashExecutor.local(Path.of("/").toAbsolutePath, executor))
          for {
            output <- bound.execute(ExternalFunctionCall(BashToolDefinition.Execute, """{"command":"pwd"}"""))
            invalid <- bound.execute(ExternalFunctionCall(BashToolDefinition.Execute, "{}")).either
          } yield (output, invalid)
        }
        .provide(BashExecutor.live)
    )
    assertEquals(ujson.read(result._1.text)("output").str, "/\n")
    assert(result._2.isLeft)
  }

  private def run[E, A](effect: ZIO[Any, E, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe.run(effect).getOrThrowFiberFailure()
    }
}
