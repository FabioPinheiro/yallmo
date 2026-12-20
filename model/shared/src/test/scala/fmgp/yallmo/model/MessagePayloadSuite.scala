package fmgp.yallmo.model

import fmgp.yallmo.skill.{SkillContent, SkillRef}
import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment
import fmgp.yallmo.tool.{
  BashToolDefinition,
  FunctionCall,
  FunctionCallId,
  FunctionCallOutput,
  FunctionGenericOutput,
  FunctionKey,
  ScalaModeOutput,
  ScalaModeResult,
  SkillLoaded
}

import fmgp.yallmo.model.llm.{ProviderContinuation, ProviderId}
import munit.FunSuite
import zio.Chunk
import zio.json.{DecoderOps, EncoderOps}

import java.time.Instant
final class MessagePayloadSuite extends FunSuite {
  private val callId = FunctionCallId.unsafe("call-1")
  private val fixtures: Seq[(MessagePayload, String)] = Seq(
    MessagePayload.User("hello") -> """{"User":{"text":"hello"}}""",
    MessagePayload.Assistant("answer") -> """{"Assistant":{"text":"answer"}}""",
    MessagePayload.Context("label", "context") -> """{"Context":{"label":"label","text":"context"}}""",
    (MessagePayload.RagResult("docs", Chunk(RagDocument("id", "source", "text"))): @scala.annotation.nowarn(
      "cat=deprecation"
    )) ->
      """{"RagResult":{"retrieverKey":"docs","documents":[{"id":"id","source":"source","text":"text"}]}}""",
    MessagePayload.Reasoning(Some("summary"), ProviderContinuation(ProviderId.unsafe("provider"), None, "opaque")) ->
      """{"Reasoning":{"summary":"summary","continuation":{"provider":"provider","encryptedContent":"opaque"}}}""",
    MessagePayload.ToolCall(
      FunctionCall(callId, FunctionKey.unsafe("tool"), "{}", workspace = WorkspaceContext.Here)
    ) ->
      """{"ToolCall":{"call":{"id":"call-1","name":"tool","argumentsJson":"{}"}}}""",
    MessagePayload.ToolOutput(
      FunctionGenericOutput(callId, FunctionKey.unsafe("tool"), "result", workspace = WorkspaceContext.Here)
    ) ->
      """{"ToolOutput":{"output":{"callId":"call-1","name":"tool","output":"result"}}}""",
    MessagePayload.Directive("guidance") -> """{"Directive":{"text":"guidance"}}""",
    MessagePayload.Instructions("system") -> """{"Instructions":{"text":"system"}}"""
  )

  test("tool message exports retain their roles and content projections") {
    val call = FunctionCall(callId, FunctionKey.unsafe("tool"), "{}", workspace = WorkspaceContext.Here)
    val output = FunctionGenericOutput(callId, FunctionKey.unsafe("tool"), "result", workspace = WorkspaceContext.Here)
    assertEquals(Message.ToolCall(call), MessagePayload.ToolCall(call))
    assertEquals(Message.ToolOutput(output), MessagePayload.ToolOutput(output))
    assertEquals(Message.ToolCall(call).role, MessageRole.ToolCall)
    assertEquals(Message.ToolCall(call).contentStr, "{}")
    assertEquals(Message.ToolOutput(output).role, MessageRole.ToolResult)
    assertEquals(Message.ToolOutput(output).contentStr, "result")
  }

  test("message roles keep public labels separate from provider placements") {
    import MessageRole.*
    import MessageRole.Placement.*

    assertEquals(fromWireName("tool_result"), Some(ToolResult))
    assertEquals(fromWireName("tool"), None)
    assertEquals(openAiChatCompletions(Developer), MessageEntry("developer"))
    assertEquals(openAiChatCompletions(ToolResult), MessageEntry("tool"))
    assertEquals(bedrockConverse(Developer), SystemField)
    assertEquals(bedrockConverse(ToolResult), ContentBlock("user", "toolResult"))
    assertEquals(deepSeek(Developer), MessageEntry("system"))
    assertEquals(deepSeek(Context), LatestReminderWhenApplicable)
  }

  test("client capabilities produce a developer directive listing only supported formats") {
    val capabilities = ClientCapabilities(
      markdown = true,
      mermaid = false,
      latex = false,
      images = true,
      video = false,
      audio = true,
      interactiveHtml = false
    )
    val directive = MessagePayload.Directive.fromClientCapabilities(capabilities)
    assertEquals(directive.role, MessageRole.Developer)
    assertEquals(directive.clientCapabilities, Some(capabilities))
    val prefix = "Use only these rendering formats for replies in this conversation: "
    val suffix = " Plain text may include these snippet types: diff, git-patch, scala."
    assertEquals(directive.text, s"${prefix}Text; Audio; Images; Markdown.$suffix")
    val mermaid = MessagePayload.Directive.fromClientCapabilities(capabilities.copy(mermaid = true))
    assertEquals(mermaid.text, s"${prefix}Text; Audio; Images; Markdown; Mermaid.$suffix")
    val plain = MessagePayload.Directive.fromClientCapabilities(
      capabilities.copy(markdown = false, images = false, audio = false)
    )
    assertEquals(plain.text, s"${prefix}Text.$suffix")
    val message = Message(MessageData(AgentId("agent"), None, Instant.EPOCH, directive))
    assertEquals(message.toJson.fromJson[Message], Right(message))
  }

  test("calls and workspace-capable outputs preserve workspace metadata without changing provider text") {
    for (workspace, encoded) <- List[(WorkspaceContext, String)](
        WorkspaceContext.Local("/project") -> "CWD:/project",
        WorkspaceContext.SSH(MachineId("buildbox"), "/srv/a:b") -> "SSH:buildbox:/srv/a:b"
      )
    do {
      val call = FunctionCall(callId, BashToolDefinition.Execute, "{}", Some("item-1"), workspace)
      val outputs = List[FunctionCallOutput](
        FunctionGenericOutput(callId, call.name, "result", workspace),
        ScalaModeOutput(callId, ScalaModeResult.Executed("42"), workspace = workspace)
      )
      assertEquals(call.toJson.fromJson[FunctionCall], Right(call))
      assertEquals(MessagePayload.ToolCall(call).contentStr, "{}")
      for output <- outputs do {
        assertEquals(output.workspace, workspace)
        assertEquals(output.toJson.fromJson[FunctionCallOutput], Right(output))
        assertEquals(MessagePayload.ToolOutput(output).contentStr, output.output)
      }
      for payload <- MessagePayload.ToolCall(call) +: outputs.map(MessagePayload.ToolOutput.apply) do {
        val json = (payload: MessagePayload).toJson
        assert(json.contains(s""""workspace":"$encoded""""))
        assertEquals(json.fromJson[MessagePayload], Right(payload))
      }
    }
  }

  test("loaded skills are always host-bound") {
    val skill = SkillLoaded(callId, Map(SkillRef("guide") -> SkillContent("body")))
    assertEquals(skill.workspace, WorkspaceContext.Here)
    assert((skill.toJson.dropRight(1) + ""","workspace":"CWD:/project"}""").fromJson[FunctionCallOutput].isLeft)
  }

  test("legacy calls and outputs omit Here; explicit null is not a missing workspace") {
    val call = FunctionCall(callId, BashToolDefinition.Execute, "{}", workspace = WorkspaceContext.Here)
    assertEquals(call.toJson.fromJson[FunctionCall].map(_.workspace), Right(WorkspaceContext.Here))
    assert(!call.toJson.contains("workspace"))
    assert((call.toJson.dropRight(1) + ",\"workspace\":null}").fromJson[FunctionCall].isLeft)
    for output <- List[FunctionCallOutput](
        FunctionGenericOutput(callId, call.name, "result", workspace = WorkspaceContext.Here),
        SkillLoaded(callId, Map(SkillRef("guide") -> SkillContent("body"))),
        ScalaModeOutput(callId, ScalaModeResult.Executed("42"))
      )
    do {
      val json = output.toJson
      assert(!json.contains("workspace"))
      assertEquals(json.fromJson[FunctionCallOutput].map(_.workspace), Right(WorkspaceContext.Here))
      assert((json.dropRight(1) + ",\"workspace\":null}").fromJson[FunctionCallOutput].isLeft)
    }
  }

  test("ScalaModeOutput round-trips flat JSON with a fixed key and no duplicated output") {
    val output = ScalaModeOutput(
      callId,
      ScalaModeResult.Executed("42"),
      Seq("connected", "disconnected"),
      compilationTime = 1200L,
      executionTime = 250L,
      totalTime = 1500L,
      executionSetupTime = Some(100L),
      executionEnvironment = Some(ScalaExecutionEnvironment.JvmUnrestricted)
    )
    val json = output.toJson
    assertEquals(json.fromJson[ScalaModeOutput], Right(output))
    assertEquals(json.fromJson[FunctionCallOutput], Right(output))
    assertEquals((output: FunctionCallOutput).toJson, json)
    assertEquals(Message.ToolOutput(output).contentStr, "42")
    assert(json.contains("\"name\":\"scalamode\""))
    assert(json.contains("\"compilationTime\":1200"))
    assert(json.contains("\"executionTime\":250"))
    assert(json.contains("\"totalTime\":1500"))
    assert(json.contains("\"executionSetupTime\":100"))
    assert(json.contains("\"executionEnvironment\":\"jvm-unrestricted\""))
    assert(!json.contains("\"output\""))
    assert(!json.contains("ScalaModeOutput"))
    assertEquals(
      (Message.ToolOutput(output): MessagePayload).toJson.fromJson[MessagePayload],
      Right(Message.ToolOutput(output))
    )
  }

  test("Scala outputs without timing fields decode with zero defaults and no setup measurement") {
    val json = """{"callId":"call-1","name":"scalamode","result":{"Executed":{"value":"42"}}}"""
    assertEquals(
      json.fromJson[FunctionCallOutput],
      Right(ScalaModeOutput(callId, ScalaModeResult.Executed("42")))
    )
    assertEquals(json.fromJson[ScalaModeOutput].toOption.get.executionSetupTime, None)
    assertEquals(json.fromJson[ScalaModeOutput].toOption.get.executionEnvironment, None)
    assert(!ScalaModeOutput(callId, ScalaModeResult.Executed("42")).toJson.contains("executionSetupTime"))
  }

  test("name exclusively dispatches subtypes and malformed scalamode never falls back") {
    val generic = FunctionGenericOutput(callId, BashToolDefinition.Execute, "42", workspace = WorkspaceContext.Here)
    assertEquals(generic.toJson.fromJson[FunctionCallOutput], Right(generic))
    assert(!generic.toJson.contains("logs"))
    val reserved = """{"callId":"call-1","name":"scalamode","output":"42"}"""
    assert(reserved.fromJson[FunctionCallOutput].isLeft)
    assert(reserved.fromJson[FunctionGenericOutput].isLeft)
    val wrongKey = ScalaModeOutput(callId, ScalaModeResult.Executed("42")).toJson.replace("scalamode", "other")
    assert(wrongKey.fromJson[ScalaModeOutput].isLeft)
    assert(wrongKey.fromJson[FunctionCallOutput].isLeft)
    for result <- List("null", "{}", "42", "{\"Executed\":{}}", "{\"TimedOut\":{}}") do
      assert(
        s"""{"callId":"call-1","name":"scalamode","output":"fallback","result":$result}"""
          .fromJson[FunctionCallOutput]
          .isLeft
      )
  }

  test("Scala timeout metadata round-trips and the reserved name is not a constructor argument") {
    val output = ScalaModeOutput(
      callId,
      ScalaModeResult.TimedOut("deadline exceeded"),
      exitCode = 137,
      compilationTime = 120L,
      executionTime = 300L,
      totalTime = 450L,
      executionSetupTime = Some(200L)
    )
    assertEquals(output.output, "deadline exceeded")
    assertEquals(Message.ToolOutput(output).contentStr, "deadline exceeded")
    assert(output.toJson.contains("\"TimedOut\":{\"diagnostics\":\"deadline exceeded\"}"))
    assert(!output.toJson.contains("\"timedOut\""))
    assert(scala.compiletime.testing.typeChecks("""fmgp.yallmo.tool.ScalaModeOutput(
      fmgp.yallmo.tool.FunctionCallId.unsafe("call"), fmgp.yallmo.tool.ScalaModeResult.Executed("42"))"""))
    assert(!scala.compiletime.testing.typeChecks("""fmgp.yallmo.tool.ScalaModeOutput(
      fmgp.yallmo.tool.FunctionCallId.unsafe("call"), fmgp.yallmo.tool.ScalaModeResult.Executed("42"),
      timedOut = true)"""))
    assertEquals(output.toJson.fromJson[FunctionCallOutput], Right(output))
    assertEquals(output.toJson.fromJson[ScalaModeOutput], Right(output))
    assert(!scala.compiletime.testing.typeChecks("""fmgp.yallmo.tool.ScalaModeOutput(
      fmgp.yallmo.tool.FunctionCallId.unsafe("call"), fmgp.yallmo.tool.ScalaModeResult.Executed("42"),
      name = fmgp.yallmo.tool.BashToolDefinition.Execute)"""))
  }

  test("saved timeout flags decode into the typed result but are never emitted") {
    for timedOut <- List(true, false) do {
      val json =
        s"""{"callId":"call-1","name":"scalamode","result":{"Executed":{"value":"deadline exceeded"}},"timedOut":$timedOut}"""
      val result = if timedOut then ScalaModeResult.TimedOut("deadline exceeded")
      else ScalaModeResult.Executed("deadline exceeded")
      val expected = ScalaModeOutput(callId, result)
      assertEquals(json.fromJson[FunctionCallOutput], Right(expected))
      assert(!expected.toJson.contains("\"timedOut\""))
    }
  }

  test("compilation diagnostics are the complete provider-facing output") {
    val diagnostics = "[E006] Not Found Error: Snippet.scala:6:1\nNot found: missing\nCompilation failed"
    val output = ScalaModeOutput(callId, ScalaModeResult.CompilationError(diagnostics), exitCode = 1, truncated = true)
    assertEquals(output.output, diagnostics)
    assertEquals(Message.ToolOutput(output).contentStr, diagnostics)
    assertEquals(output.toJson.fromJson[FunctionCallOutput], Right(output))
    assert(output.validate.isRight)
    assert(
      FunctionGenericOutput(callId, FunctionKey.unsafe(" "), "", workspace = WorkspaceContext.Here).validate.isLeft
    )
  }

  test("removed ToolResult JSON is rejected rather than silently reinterpreted") {
    assert("""{"ToolResult":{"functionKey":"tool","text":"result"}}""".fromJson[MessagePayload].isLeft)
  }

  fixtures.foreach { case (payload, json) =>
    test(s"${payload.getClass.getSimpleName} matches expected JSON and round-trips") {
      assertEquals(payload.toJson, json)
      assertEquals(json.fromJson[MessagePayload], Right(payload))
      val data = MessageData(AgentId("agent"), None, Instant.parse("2026-01-01T00:00:00Z"), payload)
      val storedJson = s"""{"agentId":"agent","timestamp":"2026-01-01T00:00:00Z","payload":$json}"""
      assertEquals(data.toJson, storedJson)
      assertEquals(storedJson.fromJson[MessageData], Right(data))
      val message = Message(data)
      assertEquals(message.id, MessageId.sha256(storedJson))
      assertEquals(message.toJson.fromJson[Message], Right(message))
    }
  }
}
