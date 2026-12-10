package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}
import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.tool.*
import fmgp.yallmo.tool.scalamode.{
  ScalaExecutionEnvironment,
  AgentToolWirings,
  HelloWorldService,
  ScalaCodeExecutorServices,
  ScalamodeFunction,
  ScalamodeService,
  ScalamodeTool
}
import munit.FunSuite
import zio.*

final class ScalamodeRebindingSuite extends FunSuite {
  private def run[A](effect: ZIO[fmgp.yallmo.orchestration.RunContext, Any, A]): A =
    Unsafe.unsafe { unsafe ?=>
      Runtime.default.unsafe
        .run(effect.provideEnvironment(ZEnvironment(fmgp.yallmo.orchestration.RunContext(executionId = None))))
        .getOrThrowFiberFailure()
    }
  private val executor = new ScalaExecutor {
    def isAvailable = ZIO.succeed(true)
    def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
      ZIO.dieMessage("Approval must prevent execution")
  }
  private def tool(key: ToolKey, function: AgentFunction[Any]) =
    AgentTool(ToolDefinition(key, Set(function.definition)), Chunk(function))
  test("explicit environment selection reaches approval with the effective definition before any effects") {
    val selected = ScalaExecutionEnvironment.JvmUnrestricted
    var observed: Option[FunctionToolDefinition] = None
    val approval = new FunctionApproval[ScalaExecutor] {
      def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) = ZIO.suspendSucceed {
        observed = Some(definition)
        ZIO.fail(YallmoError.InvalidToolArguments(call.functionKey, "denied before compiler or service"))
      }
    }
    val original = FunctionApproval.guard(ScalamodeTool.withServices(HelloWorldService), approval)
    val provided =
      ScalamodeFunction.provideEnvironment(ScalamodeFunction.from(original).get, ZEnvironment[ScalaExecutor](executor))
    val overrideFunction = provided.withExecutionEnvironment(selected, executor).get
    val result = run(overrideFunction.execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}""")).either)
    assert(result.isLeft)
    assertEquals(observed, Some(overrideFunction.definition))
    assert(observed.get.description.contains("real zio.*"))
    assertEquals(overrideFunction.executionEnvironment, Some(selected))
    assertEquals(overrideFunction.definition.scalamode.get.services, HelloWorldService.inspections)
    assertEquals(provided.executionEnvironment, Some(ScalaExecutionEnvironment.Jvm))
  }

  test("default wiring retains approval around a built-in after rebinding") {
    val approval = new FunctionApproval[ScalaExecutor] {
      def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) =
        ZIO.fail(YallmoError.InvalidToolArguments(call.functionKey, "approval denied"))
    }
    val guarded = FunctionApproval.guard(new ScalamodeTool(), approval)
    val bound = AgentFunction.provideEnvironment(guarded, ZEnvironment(executor))
    val wired = run(AgentToolWirings.withDefaults(executor)(Seq(tool(ToolKey.Scalamode, bound))))
    assertEquals(wired.head.functions.head.definition.scalamode.get.services, List(HelloWorldService.inspection))
    val result =
      run(wired.head.functions.head.execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}""")).either)
    assert(result.left.toOption.exists(_.getMessage.contains("approval denied")))
    val manualResult = run(
      ScalamodeFunction
        .from(wired.head.functions.head)
        .get
        .withExecutor(executor)
        .get
        .execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}"""))
        .either
    )
    assert(manualResult.left.toOption.exists(_.getMessage.contains("approval denied")))
  }

  test("approval outside an environment wrapper survives rebinding on both execution paths") {
    val bound = AgentFunction.provideEnvironment(new ScalamodeTool(), ZEnvironment(executor))
    val approval = new FunctionApproval[Any] {
      def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) =
        ZIO.fail(YallmoError.InvalidToolArguments(call.functionKey, "approval denied"))
    }
    val guarded = FunctionApproval.guard(bound, approval)
    val wired = run(AgentToolWirings.withDefaults(executor)(Seq(tool(ToolKey.Scalamode, guarded))))
    val function = wired.head.functions.head
    val call = ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}""")
    val normal = run(function.execute(call).either)
    val manual = run(ScalamodeFunction.from(function).get.withExecutor(executor).get.execute(call).either)
    assert(normal.left.toOption.exists(_.getMessage.contains("approval denied")))
    assert(manual.left.toOption.exists(_.getMessage.contains("approval denied")))
    assert(run(AgentToolWirings.withDefaults(executor)(wired)) eq wired)
  }

  test("approved service-bound execution is guarded exactly once after repeated executor and environment rebinding") {
    var approvals = 0
    var executions = 0
    val capable = new ScalaExecutor with ScalaCodeExecutorServices {
      def isAvailable = ZIO.succeed(true)
      def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
        ZIO.dieMessage("No service stripping")
      def executeWithServices[R <: ScalamodeService](
          code: String,
          service: R,
          timeout: Duration,
          maxOutputBytes: Int,
          dependencies: Seq[String]
      ) = ZIO.succeed {
        assert(service eq HelloWorldService)
        executions += 1
        ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed(code))
      }
    }
    val approval = new FunctionApproval[ScalaExecutor] {
      def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) = ZIO.succeed { approvals += 1 }
    }
    val guarded = FunctionApproval.guard(ScalamodeTool.withServices(HelloWorldService), approval)
    val provided = AgentFunction.provideEnvironment(guarded, ZEnvironment[ScalaExecutor](capable))
    val rebound = ScalamodeFunction.from(provided).get.withExecutor(capable).get.withExecutor(capable).get
    run(rebound.execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"hello.helloWorld"}""")))
    assertEquals(rebound.definition, provided.definition)
    assertEquals(approvals, 1)
    assertEquals(executions, 1)
  }

  test("approval does not promote an opaque function to integrated Scalamode") {
    val opaque = new AgentFunction[Any] {
      val definition = ScalamodeTool.definition
      def execute(call: ExternalFunctionCall) = ZIO.succeed(ExternalFunctionResult("custom"))
    }
    val approval = new FunctionApproval[Any] {
      def approve(definition: FunctionToolDefinition, call: ExternalFunctionCall) = ZIO.unit
    }
    val guarded = FunctionApproval.guard(opaque, approval)
    val input = Seq(tool(ToolKey.Scalamode, guarded))
    assertEquals(ScalamodeFunction.from(guarded), None)
    assert(run(AgentToolWirings.withDefaults(executor)(input)) eq input)
    assertEquals(run(guarded.execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}"""))).text, "custom")
  }

  test("default filesystem execution and rebinding retain original limits, dependency grants and service identity") {
    val fs = run(fmgp.yallmo.fs.FileSystem.open("."))
    val builtin =
      AgentFunction.provideEnvironment(new ScalamodeTool(7.seconds, 1234, Seq.empty), ZEnvironment(executor))
    val read = new AgentFunction[Any] {
      val definition = FilesystemToolDefinition.ReadFileDefinition
      def execute(call: ExternalFunctionCall) = ZIO.dieMessage("No service execution")
    }
    val list = new AgentFunction[Any] {
      val definition = FilesystemToolDefinition.ListFilesDefinition
      def execute(call: ExternalFunctionCall) = ZIO.dieMessage("No service execution")
    }
    val input = Seq(
      tool(ToolKey.Scalamode, builtin),
      AgentTool(ToolDefinition(ToolKey.Filesystem, Set(read.definition, list.definition)), Chunk(read, list))
    )
    var original: Option[ScalamodeService] = None
    val alternate = new ScalaExecutor with ScalaCodeExecutorServices {
      def isAvailable = ZIO.succeed(true)
      def execute(code: String, timeout: Duration, maxOutputBytes: Int, dependencies: Seq[String]) =
        ZIO.dieMessage("Services must not be stripped")
      def executeWithServices[R <: ScalamodeService](
          code: String,
          service: R,
          timeout: Duration,
          maxOutputBytes: Int,
          dependencies: Seq[String]
      ) = {
        assertEquals(code, "42")
        assertEquals(timeout, 7.seconds)
        assertEquals(maxOutputBytes, 1234)
        assertEquals(dependencies, Seq.empty[String])
        original.foreach(value => assert(value eq service))
        original = Some(service)
        ZIO.succeed(ExternalFunctionResult.ScalaMode(ScalaModeResult.Executed("42")))
      }
    }
    val wired = run(AgentToolWirings.withDefaults(alternate, Some(fs), Some(fs))(input)).head.functions.head
    assertEquals(wired.definition.scalamode.get.services.map(_.parameter), List("fs", "hello"))
    run(wired.execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}""")))
    val rebound = ScalamodeFunction.from(wired).get.withExecutor(alternate).get
    val result = run(rebound.execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}""")))
    assertEquals(rebound.definition, wired.definition)
    run(rebound.withExecutor(alternate).get.execute(ExternalFunctionCall(FunctionKey.scalamode, """{"code":"42"}""")))
    assertEquals(result.text, "42")
  }
}
