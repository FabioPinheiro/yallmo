package fmgp.yallmo.provider.openai

import fmgp.yallmo.tool.*

import fmgp.yallmo.model.MessagePayload.AudioAttachment
import fmgp.yallmo.model.*
import fmgp.yallmo.model.llm.*
import munit.FunSuite
import zio.*
import zio.json.*

import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.compiletime.testing.typeCheckErrors
final class OpenAiCodexSuite extends FunSuite:
  test("raw Responses mapping omits persisted workspace events") {
    val visible = Seq(MessagePayload.User("task"), MessagePayload.Instructions("system"))
    val hidden = MessagePayload.Workspace(WorkspaceContext.Local("/private-selection"))
    assertEquals(OpenAiCodexTurnMapper.input(visible.patch(1, Seq(hidden), 0)), OpenAiCodexTurnMapper.input(visible))
  }

  test("assistant phase round-trips independently of status; unrecognized phases stay absent on replay") {
    val phases = List(
      Some(ujson.Str("commentary")) -> Some(AssistantPhase.Commentary),
      Some(ujson.Str("final_answer")) -> Some(AssistantPhase.FinalAnswer),
      Some(ujson.Str("other")) -> None,
      Some(ujson.Null) -> None,
      None -> None
    )
    phases.foreach { case (wire, expected) =>
      val item = ujson.Obj(
        "type" -> "message",
        "role" -> "assistant",
        "status" -> "completed",
        "content" -> ujson.Arr(ujson.Obj("type" -> "output_text", "text" -> "text"))
      )
      wire.foreach(value => item("phase") = value)
      val response =
        OpenAiCodexClient.parseResponse(ujson.write(ujson.Obj("status" -> "completed", "output" -> ujson.Arr(item))))
      val turn = response.flatMap(OpenAiCodexTurnMapper.response).toOption.get
      assertEquals(turn.output, Chunk(MessagePayload.Assistant("text", expected)))
      assertEquals(turn.stopReason, LlmStopReason.Stop)
      val replay = OpenAiCodexTurnMapper.input(turn.output).toOption.get(0)
      assertEquals(replay.obj.get("phase"), wire.filter(_ => expected.isDefined))
      assertEquals(replay("status").str, "completed")
    }
  }

  test("a final_answer marker cannot turn an explicit user role into assistant output") {
    val item =
      """{"type":"message","role":"user","phase":"final_answer","content":[{"type":"output_text","text":"untrusted"}]}"""
    assert(OpenAiCodexClient.parseResponse(s"""{"output":[$item]}""").isLeft)
    val response = OpenAiCodexResponse(Vector(ujson.read(item)), Vector.empty, None)
    assert(OpenAiCodexTurnMapper.response(response).isLeft)
  }

  test("incomplete terminal or item status wins over final_answer and tool calls") {
    val text =
      """{"type":"message","phase":"final_answer","status":"completed","content":[{"type":"output_text","text":"partial"}]}"""
    val call = """{"type":"function_call","status":"completed","call_id":"probe","name":"clock","arguments":"{}"}"""
    List(
      s"""{"type":"response.incomplete","response":{"status":"completed","output":[$text,$call]}}""",
      s"""{"type":"response.completed","response":{"status":"incomplete","output":[$text]}}""",
      s"""{"type":"response.completed","response":{"output":[${text.replace("completed", "incomplete")}]}}""",
      s"""{"type":"response.completed","response":{"output":[$text,${call.replace("completed", "incomplete")}]}}"""
    ).foreach { frame =>
      val turn = OpenAiCodexClient.parseSseResponse(sse(frame)).flatMap(OpenAiCodexTurnMapper.response)
      assertEquals(turn.map(_.stopReason), Right(LlmStopReason.Length))
      assertEquals(turn.map(_.output.head), Right(Message.Assistant("partial", Some(AssistantPhase.FinalAnswer))))
    }
  }

  test("delta text filling an empty message preserves its phase and cannot become legacy final text") {
    val response = OpenAiCodexClient.parseSseResponse(
      sse(
        """{"type":"response.output_text.delta","output_index":0,"delta":"working"}""",
        """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","phase":"commentary","content":[]}}""",
        """{"type":"response.completed","response":{}}"""
      )
    )
    assertEquals(response.map(_.text), Right(None))
    assertEquals(
      response.flatMap(OpenAiCodexTurnMapper.response).map(_.output),
      Right(Chunk(Message.Assistant("working", Some(AssistantPhase.Commentary))))
    )
  }

  test("terminal usage is retained once without changing incomplete output or provider request bodies") {
    val terminal =
      """data: {"type":"response.incomplete","response":{"status":"incomplete","usage":{"input_tokens":24576,"input_tokens_details":{"cached_tokens":12288},"output_tokens":500},"output":[{"type":"function_call","call_id":"call-1","name":"clock","arguments":"{}"}]}}
      |
      |""".stripMargin
    val parsed = OpenAiCodexClient.parseSseResponse(terminal + terminal)
    assertEquals(parsed.map(_.usage), Right(Some(fmgp.yallmo.model.ModelUsage(Some(24576L), Some(12288L), Some(500L)))))
    assertEquals(parsed.map(_.functionCalls.size), Right(1))
    val plain = AgentTurnRequest("test", Chunk(MessagePayload.Instructions("System")))
    val correlated = plain.copy(
      turnId = fmgp.yallmo.model.TurnId.fresh,
      executionId = Some(fmgp.yallmo.model.ExecutionId.fresh),
      providerId = Some(fmgp.yallmo.orchestration.config.ProviderId.unsafe("account"))
    )
    assertEquals(OpenAiCodexTurnMapper.requestBody(plain), OpenAiCodexTurnMapper.requestBody(correlated))
  }

  test("provider connections are not agents and expose no turn method") {
    val noTurn = typeCheckErrors("""
      def call(
          provider: fmgp.yallmo.provider.openai.OpenAiCodexClient,
          request: fmgp.yallmo.model.llm.AgentTurnRequest
      ) = provider.turn(request)
    """)
    assertEquals(noTurn.size, 1)
    assert(noTurn.head.message.contains("turn"))
    val notAnAgent = typeCheckErrors("""
      def agent(provider: fmgp.yallmo.provider.openai.OpenAiCodexClient): fmgp.yallmo.model.Agent[Any] = provider
    """)
    assertEquals(notAnAgent.size, 1)
  }

  test("native requests send the exact optional cache key without retention fields or prompt injection") {
    val key = fmgp.yallmo.model.CacheKey.from("session-" + "x" * 100).toOption.get
    val request = AgentTurnRequest("gpt-5.4", Chunk(MessagePayload.User("hello"), MessagePayload.Instructions("Test")))
    val plain = OpenAiCodexTurnMapper.requestBody(request).toOption.get
    val keyed = OpenAiCodexTurnMapper.requestBody(request.copy(cacheKey = Some(key))).toOption.get
    assertEquals(keyed("prompt_cache_key").str, key.value)
    assert(!plain.obj.contains("prompt_cache_key"))
    assert(!keyed.obj.contains("prompt_cache_retention"))
    assert(!keyed.obj.contains("prompt_cache_options"))
    keyed.obj.remove("prompt_cache_key")
    assertEquals(keyed, plain)
  }

  test("native request validation rejects audio before authentication or wire submission") {
    val request = AgentTurnRequest(
      "gpt-5.4",
      Chunk(
        AudioAttachment(fmgp.yallmo.model.BlobId.fresh(), AudioFormat.Wav),
        MessagePayload.Instructions("Describe")
      )
    )
    assertEquals(OpenAiCodexTurnMapper.requestBody(request), Left("OpenAI Codex does not support audio input"))
  }

  test("direct input mapping returns an error for audio instead of throwing or returning partial input") {
    val audio = AudioAttachment(fmgp.yallmo.model.BlobId.fresh(), AudioFormat.Wav, Some("private description"))
    Seq(audio, audio.copy(blobId = fmgp.yallmo.model.BlobId.fresh())).foreach { input =>
      Seq(
        List[MessagePayload](input),
        Vector(MessagePayload.User("before"), input, MessagePayload.Assistant("after"))
      ).foreach { items =>
        assertEquals(OpenAiCodexTurnMapper.input(items), Left("OpenAI Codex does not support audio input"))
      }
    }
    assertEquals(OpenAiCodexTurnMapper.input(Chunk.empty), Right(ujson.Arr()))
  }

  test("parses a Codex response with text and a function call") {
    val response = OpenAiCodexClient.parseResponse(
      """{
        |  "id":"response-1",
        |  "status":"completed",
        |  "usage":{"input_tokens":10,"output_tokens":4,"input_tokens_details":{"cached_tokens":3}},
        |  "output": [
        |    {"type":"function_call","call_id":"call-1","name":"current_time","arguments":"{}"},
        |    {"type":"message","content":[{"type":"output_text","text":"done"}]}
        |  ]
        |}""".stripMargin
    )

    assertEquals(response.map(_.text), Right(Some("done")))
    assertEquals(response.map(_.functionCalls.map(_.name.value)), Right(Vector("current_time")))
    assertEquals(response.map(_.responseId), Right(Some("response-1")))
  }

  test("maps native Responses items while preserving call IDs and OpenAI continuations") {
    val call =
      FunctionCall(
        FunctionCallId.unsafe("call-1"),
        FunctionKey.unsafe("read"),
        "{\"path\":\"README.md\"}",
        Some("fc-1"),
        workspace = WorkspaceContext.Here
      )
    val response = OpenAiCodexResponse(
      output = Vector(
        ujson.read(
          """{"type":"reasoning","id":"rs-1","encrypted_content":"encrypted","summary":[{"type":"summary_text","text":"Inspecting files"}]}"""
        ),
        ujson.read(
          """{"type":"function_call","id":"fc-1","call_id":"call-1","name":"read","arguments":"{\"path\":\"README.md\"}"}"""
        )
      ),
      functionCalls = Vector.empty,
      text = None
    )

    val turn = OpenAiCodexTurnMapper.response(response)
    assertEquals(
      turn.map(_.output.collect { case MessagePayload.ToolCall(value) => value }),
      Right(Chunk(call))
    )
    assertEquals(turn.map(_.stopReason), Right(LlmStopReason.ToolUse))
    assertEquals(
      turn.map(_.output.collect { case MessagePayload.Reasoning(summary, continuation) => summary -> continuation }),
      Right(
        Chunk(
          Some("Inspecting files") -> ProviderContinuation(OpenAiCodexTurnMapper.providerId, Some("rs-1"), "encrypted")
        )
      )
    )

    val input = OpenAiCodexTurnMapper
      .input(
        Chunk(
          MessagePayload.ToolCall(call),
          MessagePayload.ToolOutput(
            FunctionGenericOutput(call.id, call.name, "contents", workspace = WorkspaceContext.Here)
          )
        )
      )
      .toOption
      .get
    assertEquals(
      input.value.map(value => ujson.write(value)).toVector,
      Vector(
        """{"type":"function_call","call_id":"call-1","name":"read","arguments":"{\"path\":\"README.md\"}","id":"fc-1"}""",
        """{"type":"function_call_output","call_id":"call-1","output":"contents"}"""
      )
    )
  }

  test("parses a completed Codex response from an SSE stream") {
    val response = OpenAiCodexClient.parseSseResponse(
      """data: {"type":"response.created","response":{"output":[]}}
        |
        |data: {"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":"done"}]}]}}
        |
        |data: [DONE]
        |""".stripMargin
    )

    assertEquals(response.map(_.text), Right(Some("done")))
  }

  test("uses text deltas when the terminal SSE response omits output") {
    val response = OpenAiCodexClient.parseSseResponse(
      """data: {"type":"response.output_text.delta","delta":"streamed"}
        |
        |data: {"type":"response.output_text.delta","delta":" text"}
        |
        |data: {"type":"response.completed","response":{"id":"response-1"}}
        |
        |data: [DONE]
        |""".stripMargin
    )

    assertEquals(response.map(_.text), Right(Some("streamed text")))
    assertEquals(
      response.flatMap(OpenAiCodexTurnMapper.response).map(_.output),
      Right(Chunk(MessagePayload.Assistant("streamed text")))
    )
  }

  test("accepts nonblank model overrides and uses the configured subscription default") {
    assertEquals(OpenAiCodexConfig.Model, "gpt-6.1-sol")
    assertEquals(OpenAiCodexClient.validateModel(Some("other-model")), Right(()))
    assertEquals(OpenAiCodexClient.validateModel(None), Right(()))
    assertEquals(OpenAiCodexClient.validateModel(Some(OpenAiCodexConfig.Model)), Right(()))
    Seq("", " ", "\n\t").foreach(model => assert(OpenAiCodexClient.validateModel(Some(model)).isLeft))
  }

  test("native request lifts only the final instructions and preserves earlier developer messages in order") {
    val request = AgentTurnRequest(
      model = "selected-model",
      input = Chunk(
        MessagePayload.User("first"),
        MessagePayload.Instructions("earlier instructions"),
        MessagePayload.Assistant("previous answer"),
        MessagePayload.Instructions("current instructions")
      ),
      options = ProviderGenerateOptions(systemInstruction = Some("must not replace canonical instructions"))
    )
    assert(request.validate.isRight)
    val body = OpenAiCodexTurnMapper.requestBody(request).toOption.get
    assertEquals(body("model").str, "selected-model")
    assertEquals(body("instructions").str, "current instructions")
    assertSubscriptionBody(body)
    assertEquals(body("input").arr.map(_("role").str).toVector, Vector("user", "developer", "assistant"))
    assertEquals(body("input")(1)("content")(0)("text").str, "earlier instructions")
    assertEquals(body("parallel_tool_calls").bool, false)
    assert(!body.obj.contains("tool_choice"))
    assert(
      OpenAiCodexTurnMapper.requestBody(request.copy(input = Chunk(MessagePayload.User("no instructions")))).isLeft
    )
    assert(OpenAiCodexTurnMapper.requestBody(request.copy(input = Chunk(MessagePayload.Instructions(" ")))).isLeft)
    assert(OpenAiCodexTurnMapper.requestBody(request.copy(model = " ")).isLeft)
  }

  test("native requests without functions omit tool definitions and disable parallel calls") {
    val request = AgentTurnRequest(
      model = "selected-model",
      input = Chunk(MessagePayload.Instructions("Answer directly")),
      parallelToolCalls = true
    )
    val body = OpenAiCodexTurnMapper.requestBody(request).toOption.get
    assert(!body.obj.contains("tools"))
    assert(!body.obj.contains("tool_choice"))
    assertEquals(body("parallel_tool_calls").bool, false)
  }

  test("native request preserves tool calls, results and only same-provider encrypted reasoning") {
    val call = FunctionCall(
      FunctionCallId.unsafe("call-1"),
      FunctionKey.unsafe("read"),
      "{}",
      Some("fc-1"),
      workspace = WorkspaceContext.Here
    )
    val continuation = ProviderContinuation(OpenAiCodexTurnMapper.providerId, Some("rs-1"), "encrypted")
    val definition = FunctionToolDefinition(
      FunctionKey.unsafe("read"),
      "Read a file",
      JsonSchema.ObjectSchema(Map("path" -> JsonSchema.StringSchema()), Set("path"), false)
    )
    val request = AgentTurnRequest(
      model = "selected-model",
      input = Chunk(
        MessagePayload.User("read"),
        MessagePayload.Reasoning(Some("summary"), continuation),
        MessagePayload.Reasoning(None, continuation.copy(provider = ProviderId.unsafe("other-provider"))),
        MessagePayload.ToolCall(call),
        MessagePayload.ToolOutput(
          FunctionGenericOutput(call.id, call.name, "file contents", workspace = WorkspaceContext.Here)
        ),
        MessagePayload.Instructions("Use the tools")
      ),
      tools = Chunk(definition),
      parallelToolCalls = true
    )
    val body = OpenAiCodexTurnMapper.requestBody(request).toOption.get
    val input = body("input").arr.toVector
    assertEquals(input.size, 4)
    assertEquals(input(1)("type").str, "reasoning")
    assertEquals(input(1)("id").str, "rs-1")
    assertEquals(input(1)("encrypted_content").str, "encrypted")
    assertEquals(input(1)("summary"), ujson.Arr(ujson.Obj("type" -> "summary_text", "text" -> "summary")))
    val withoutSummary = OpenAiCodexTurnMapper.input(Chunk(MessagePayload.Reasoning(None, continuation))).toOption.get
    assertEquals(withoutSummary(0)("summary"), ujson.Arr())
    assertEquals(input(2)("call_id").str, "call-1")
    assertEquals(input(2)("id").str, "fc-1")
    assertEquals(input(3)("type").str, "function_call_output")
    assertEquals(input(3)("call_id").str, "call-1")
    assertEquals(input(3)("output").str, "file contents")
    assertEquals(body("tools")(0)("name").str, "read")
    assertEquals(body("tools")(0)("parameters")("required")(0).str, "path")
    assert(!body.obj.contains("tool_choice"))
    assert(body("parallel_tool_calls").bool)

  }

  test("Codex replays FileEdited as only the summary alongside the original call") {
    import FilesystemWriteToolDefinition.{Edit, EditArguments, Replacement}
    val path = "src/fixture.txt"
    val edits = Vector(Replacement("second", "🚀" * 10000), Replacement("first", ""))
    val arguments = FilesystemWriteToolDefinition.edit.encode(EditArguments(path, edits))
    val call =
      FunctionCall(FunctionCallId.unsafe("edit-codex"), Edit, arguments, Some("fc-edit"), WorkspaceContext.Here)
    val output: MessagePayload =
      MessagePayload.ToolOutput(FileEdited(call.id, path, Vector(AppliedEdit(2, 1), AppliedEdit(1, 1)), call.workspace))
    val reloaded = output.toJson.fromJson[MessagePayload].fold(fail(_), identity)
    val request =
      AgentTurnRequest("test", Chunk(MessagePayload.ToolCall(call), reloaded, MessagePayload.Instructions("Edit")))
    val items = OpenAiCodexTurnMapper.requestBody(request).fold(error => fail(error.toString), identity)("input")
    assertEquals(items(0)("call_id").str, "edit-codex")
    assertEquals(items(0)("arguments").str, arguments)
    assertEquals(
      items(1),
      ujson.Obj("type" -> "function_call_output", "call_id" -> "edit-codex", "output" -> "Applied 2 edits.")
    )
  }

  test("legacy request honors explicit models and always includes nonblank instructions and reasoning replay") {
    val history = ujson.Arr(ujson.Obj("role" -> "user", "content" -> "hello"))
    Seq(None, Some(""), Some(" ")).foreach { instructions =>
      val body =
        OpenAiCodexClient.requestBody(history, Chunk.empty, ProviderGenerateOptions(systemInstruction = instructions))
      assertEquals(body("model").str, OpenAiCodexConfig.Model)
      assertSubscriptionBody(body)
    }
    val body = OpenAiCodexClient.requestBody(
      history,
      Chunk.empty,
      ProviderGenerateOptions(systemInstruction = Some("Legacy instructions")),
      "legacy-selected-model"
    )
    assertEquals(body("model").str, "legacy-selected-model")
    assertEquals(body("instructions").str, "Legacy instructions")
    assertEquals(body("input"), history)
    assertEquals(OpenAiCodexClient.CodexResponsesUrl, "https://chatgpt.com/backend-api/codex/responses")
  }

  test("thinking efforts are lowercase in both request paths and Minimal maps to low") {
    Seq(
      ThinkingLevel.Minimal -> "low",
      ThinkingLevel.Low -> "low",
      ThinkingLevel.Medium -> "medium",
      ThinkingLevel.High -> "high"
    ).foreach { case (level, expected) =>
      val options = ProviderGenerateOptions(thinkingLevel = Some(level))
      val native = OpenAiCodexTurnMapper
        .requestBody(
          AgentTurnRequest("model", Chunk(MessagePayload.Instructions("instructions")), options = options)
        )
        .toOption
        .get
      val legacy = OpenAiCodexClient.requestBody(ujson.Arr(), Chunk.empty, options)
      assertEquals(native("reasoning")("effort").str, expected)
      assertEquals(legacy("reasoning")("effort").str, expected)
    }
  }

  test("account ID extraction rejects missing, malformed and blank claims without exposing token data") {
    def token(claims: ujson.Value): String =
      "header." + Base64.getUrlEncoder.withoutPadding.encodeToString(
        ujson.write(claims).getBytes(StandardCharsets.UTF_8)
      ) + ".signature"
    def claims(account: String): ujson.Value =
      ujson.Obj("https://api.openai.com/auth" -> ujson.Obj("chatgpt_account_id" -> account))
    assertEquals(OpenAiCodexClient.accountId(token(claims("account-1"))), Right("account-1"))
    Seq(token(claims("")), token(claims(" ")), token(ujson.Obj()), "sensitive-invalid-token").foreach { value =>
      val error = OpenAiCodexClient.accountId(value).swap.toOption.get
      assertEquals(error, "OpenAI Codex access token does not contain a ChatGPT account id")
      assert(!error.contains("sensitive"))
    }
  }

  test("normalizes done, completed and incomplete SSE terminal variants with CRLF and multiline data") {
    Seq(
      "response.done" -> LlmStopReason.Stop,
      "response.completed" -> LlmStopReason.Stop,
      "response.incomplete" -> LlmStopReason.Length
    ).foreach { case (eventType, stopReason) =>
      val stream = s""": keepalive
          |event: $eventType
          |data: {"type":"$eventType",
          |data: "response":{"id":"response-1","output":[{"type":"message","content":[{"type":"output_text","text":"done"}]}]}}
          |
          |data: [DONE]
          |""".stripMargin.replace("\n", "\r\n")
      val response = OpenAiCodexClient.parseSseResponse(stream)
      assertEquals(response.map(_.text), Right(Some("done")))
      assertEquals(response.flatMap(OpenAiCodexTurnMapper.response).map(_.stopReason), Right(stopReason))
    }
  }

  test("terminal output is authoritative over stale item events and text deltas, without duplication") {
    val stream = sse(
      """{"type":"response.output_text.delta","output_index":0,"delta":"provisional"}""",
      """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","content":[{"type":"output_text","text":"stale"}]}}""",
      """{"type":"response.done","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"final"}]}]}}"""
    )
    val response = OpenAiCodexClient.parseSseResponse(stream)
    assertEquals(response.map(_.text), Right(Some("final")))
    assertEquals(
      response.flatMap(OpenAiCodexTurnMapper.response).map(_.output),
      Right(Chunk(MessagePayload.Assistant("final")))
    )
    val empty = OpenAiCodexClient.parseSseResponse(
      sse(
        """{"type":"response.output_text.delta","delta":"stale"}""",
        """{"type":"response.completed","response":{"output":[]}}"""
      )
    )
    assertEquals(empty.map(_.output), Right(Vector.empty))
  }

  test("delta-only structured responses retain ordered reasoning, tool items and assistant text") {
    val response = OpenAiCodexClient.parseSseResponse(
      sse(
        """{"type":"response.output_item.done","output_index":2,"item":{"type":"function_call","id":"fc-1","call_id":"call-1","name":"read","arguments":"{}"}}""",
        """{"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs-1","encrypted_content":"encrypted"}}""",
        """{"type":"response.output_text.delta","output_index":1,"delta":"streamed"}""",
        """{"type":"response.output_text.delta","output_index":1,"delta":" text"}""",
        """{"type":"response.completed","response":{"id":"response-1"}}"""
      )
    )
    val turn = response.flatMap(OpenAiCodexTurnMapper.response)
    assertEquals(response.map(_.text), Right(Some("streamed text")))
    assertEquals(
      turn.map(_.output),
      Right(
        Chunk(
          MessagePayload
            .Reasoning(None, ProviderContinuation(OpenAiCodexTurnMapper.providerId, Some("rs-1"), "encrypted")),
          MessagePayload.Assistant("streamed text"),
          MessagePayload.ToolCall(
            FunctionCall(
              FunctionCallId.unsafe("call-1"),
              FunctionKey.unsafe("read"),
              "{}",
              Some("fc-1"),
              workspace = WorkspaceContext.Here
            )
          )
        )
      )
    )
    assertEquals(turn.map(_.stopReason), Right(LlmStopReason.ToolUse))
  }

  test("item snapshots suppress matching deltas when terminal output is absent") {
    val response = OpenAiCodexClient.parseSseResponse(
      sse(
        """{"type":"response.output_text.delta","output_index":0,"delta":"done"}""",
        """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","content":[{"type":"output_text","text":"done"}]}}""",
        """{"type":"response.completed","response":{}}"""
      )
    )
    assertEquals(
      response.flatMap(OpenAiCodexTurnMapper.response).map(_.output),
      Right(Chunk(MessagePayload.Assistant("done")))
    )
  }

  test("rejects malformed, truncated and failed SSE without leaking provider error bodies") {
    val terminal = """{"type":"response.completed","response":{}}"""
    val invalid = Seq(
      "",
      "data: [DONE]\n\n",
      sse("""{"type":"response.output_text.delta","delta":"partial"}"""),
      sse("""{"type":"response.completed","response": """),
      sse("""{"type":"response.completed"}"""),
      sse("""{"type":"response.output_text.delta","delta":42}""", terminal),
      sse("""{"type":"response.completed","response":{"output":{}}}"""),
      sse("""{"type":"response.completed","response":{"output":[{}]}}"""),
      sse("""{"type":"response.completed","response":{"output":[{"type":"message"}]}}"""),
      sse(
        """{"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":42}]}]}}"""
      ),
      sse("""{"type":"response.output_item.done","item":{}}""", terminal),
      sse(
        """{"type":"response.completed","response":{"output":[{"type":"function_call","call_id":" ","name":"read"}]}}"""
      ),
      sse(
        """{"type":"response.completed","response":{"output":[{"type":"function_call","call_id":"call-1","name":"read","arguments":42}]}}"""
      ),
      sse("""{"type":"error","message":"SENSITIVE provider body"}"""),
      sse("""{"type":"response.failed","response":{"error":{"message":"SENSITIVE provider body"}}}"""),
      sse("""{"type":"response.done","response":{"status":"failed","error":{"message":"SENSITIVE provider body"}}}"""),
      sse("""{"type":"response.completed","response":{"status":"cancelled"}}"""),
      sse("""{"type":"response.incomplete","response":{"status":"in_progress"}}"""),
      sse("""{"SENSITIVE":"invalid event"}""", terminal)
    )
    invalid.foreach { stream =>
      val result = OpenAiCodexClient.parseSseResponse(stream)
      assert(result.isLeft, s"Expected failure for synthetic stream: $stream")
      assertEquals(result.swap.toOption.get, "Invalid or failed OpenAI Codex response stream")
    }
    assert(OpenAiCodexClient.parseResponse("""{"status":"failed","output":[]}""").isLeft)
  }

  private def sse(events: String*): String = events.map(event => s"data: $event\n\n").mkString

  private def assertSubscriptionBody(body: ujson.Value): Unit = {
    assertEquals(body("store").bool, false)
    assertEquals(body("stream").bool, true)
    assertEquals(body("include"), ujson.Arr("reasoning.encrypted_content"))
    assert(body("instructions").str.trim.nonEmpty)
  }

  test("accepts only a browser redirect with the matching OAuth state") {
    val login = OpenAiCodexBrowserLogin("https://auth.openai.com", "expected-state", "verifier")

    assertEquals(
      OpenAiCodexAuth
        .parseBrowserRedirect(login, "http://localhost:1455/auth/callback?code=code-123&state=expected-state"),
      Right(OpenAiCodexAuthorization("code-123", "verifier"))
    )
    assert(
      OpenAiCodexAuth
        .parseBrowserRedirect(login, "http://localhost:1455/auth/callback?code=code-123&state=wrong")
        .isLeft
    )
  }

  test("parses token responses") {
    val credentials = OpenAiCodexAuth.parseCredentials(
      """{"access_token":"access","refresh_token":"refresh","expires_in":3600}"""
    )
    assertEquals(credentials.map(_.accessToken), Right("access"))
    assertEquals(credentials.map(_.refreshToken), Right(Some("refresh")))
  }
