package fmgp.yallmo.tool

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
