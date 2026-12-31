package fmgp.yallmo.provider.oai

import fmgp.yallmo.model.WorkspaceContext

import fmgp.yallmo.tool.*

import fmgp.yallmo.model.{AssistantPhase, AudioFormat, MessagePayload}
import fmgp.yallmo.model.MessagePayload.AudioAttachment
import fmgp.yallmo.model.llm.ProviderGenerateOptions
import fmgp.yallmo.model.llm.*
import munit.FunSuite
import zio.Chunk
import zio.json.*

final class OAISuite extends FunSuite:
  test("raw Chat Completions mapping omits persisted workspace events") {
    val visible = Seq(MessagePayload.User("task"), MessagePayload.Instructions("system"))
    val hidden = MessagePayload.Workspace(WorkspaceContext.Local("/private-selection"))
    assertEquals(
      OAIChatCompletionsMapper.messages(visible.patch(1, Seq(hidden), 0)),
      OAIChatCompletionsMapper.messages(visible)
    )
    val request = AgentTurnRequest("test", visible.patch(1, Seq(hidden), 0))
    assertEquals(request.modelInput, visible)
  }

  test("Chat Completions neither sends nor invents assistant phase") {
    val messages =
      OAIChatCompletionsMapper.messages(Seq(MessagePayload.Assistant("prior", Some(AssistantPhase.FinalAnswer))))
    assert(!messages(0).obj.contains("phase"))
    val response = OAIChatCompletionsMapper
      .parseResponse(
        """{"choices":[{"message":{"content":"done","phase":"final_answer"},"finish_reason":"stop"}]}"""
      )
      .flatMap(OAIChatCompletionsMapper.agentTurnResponse)
    assertEquals(response.map(_.output), Right(Chunk(MessagePayload.Assistant("done"))))
  }

  test("bad accounting does not reject valid output or leak host correlation into request JSON") {
    for invalid <- List("9223372036854775808", "9007199254740992.1", "-1", "1e999") do {
      val parsed = OAIChatCompletionsMapper.parseResponse(
        s"""{"usage":{"prompt_tokens":$invalid,"completion_tokens":0},"choices":[{"message":{"content":"done"}}]}"""
      )
      assertEquals(parsed.map(_.content), Right(Some("done")), invalid)
      assertEquals(parsed.map(_.usage), Right(Some(fmgp.yallmo.model.ModelUsage(outputTokens = Some(0L)))))
    }
    val plain = AgentTurnRequest("test", Chunk(MessagePayload.Instructions("System")))
    val correlated = plain.copy(
      turnId = fmgp.yallmo.model.TurnId.fresh,
      executionId = Some(fmgp.yallmo.model.ExecutionId.fresh),
      providerId = Some(fmgp.yallmo.orchestration.config.ProviderId.unsafe("local"))
    )
    assertEquals(
      OAIChatCompletionsMapper.turnRequestBody("test", plain),
      OAIChatCompletionsMapper.turnRequestBody("test", correlated)
    )
  }

  test("builds an OpenAI-compatible chat-completions request") {
    val tool = LlmTool[Any](
      LlmToolDefinition(
        FunctionKey.unsafe("current_time"),
        "Get the current time",
        Chunk(LlmToolParameter("timezone", "IANA timezone", ToolSchemaType.String, required = true))
      ),
      _ => throw AssertionError("The request builder must not run tools")
    )
    val options = ProviderGenerateOptions(
      systemInstruction = Some("Return JSON."),
      temperature = Some(0.2),
      topP = Some(0.9),
      maxOutputTokens = Some(64),
      stopSequences = Chunk("END"),
      responseMimeType = Some("application/json"),
      seed = Some(42)
    )

    val body = OAIChatCompletionsMapper.requestBody(
      "ai/gemma4:E4B",
      OAIChatCompletionsMapper.initialMessages("What time is it?", options),
      Chunk(tool),
      options
    )

    assertEquals(body("model").str, "ai/gemma4:E4B")
    assertEquals(body("messages").arr.length, 2)
    assertEquals(body("response_format")("type").str, "json_object")
    assertEquals(body("tools")(0)("function")("name").str, "current_time")
    assertEquals(body("tools")(0)("function")("parameters")("required")(0).str, "timezone")
  }

  test("parses text and OpenAI tool calls") {
    val response = OAIChatCompletionsMapper.parseResponse(
      """{
        |  "id": "chatcmpl-1",
        |  "usage": {"prompt_tokens": 8, "completion_tokens": 3, "prompt_tokens_details": {"cached_tokens": 2}},
        |  "choices": [{
        |    "message": {
        |      "role": "assistant",
        |      "content": "working",
        |      "tool_calls": [{
        |        "id": "call-1",
        |        "type": "function",
        |        "function": {"name": "current_time", "arguments": "{}"}
        |      }]
        |    },
        |    "finish_reason": "tool_calls"
        |  }]
        |}""".stripMargin
    )

    assertEquals(response.map(_.usage), Right(Some(fmgp.yallmo.model.ModelUsage(Some(8L), Some(2L), Some(3L)))))
    assertEquals(response.map(_.content), Right(Some("working")))
    assertEquals(response.map(_.responseId), Right(Some("chatcmpl-1")))
    assertEquals(
      response.toOption.flatMap(OAIChatCompletionsMapper.agentTurnResponse(_).toOption.map(_.stopReason)),
      Some(LlmStopReason.ToolUse)
    )
    assertEquals(
      response.map(_.functionCalls),
      Right(Vector(OAIFunctionCall("call-1", FunctionKey.unsafe("current_time"), "{}")))
    )
  }

  test("provider tool names accept custom keys but reject blank identifiers") {
    for name <- List("custom_search", "", " ") do {
      val body = ujson.write(
        ujson.Obj(
          "choices" -> ujson.Arr(
            ujson.Obj(
              "message" -> ujson.Obj(
                "tool_calls" -> ujson.Arr(
                  ujson.Obj(
                    "id" -> "call-1",
                    "function" -> ujson.Obj("name" -> name, "arguments" -> "{}")
                  )
                )
              )
            )
          )
        )
      )
      val response = OAIChatCompletionsMapper.parseResponse(body)
      assertEquals(response.isRight, name.trim.nonEmpty)
      if name.trim.nonEmpty then assertEquals(response.map(_.functionCalls.head.name.value), Right(name))
    }
  }

  test("maps native calls, outputs, and schemas to chat completions") {
    val call =
      FunctionCall(
        FunctionCallId.unsafe("call-1"),
        FunctionKey.unsafe("current_time"),
        "{\"timezone\":\"UTC\"}",
        workspace = WorkspaceContext.Here
      )
    val output = FunctionGenericOutput(call.id, call.name, "12:00", workspace = WorkspaceContext.Here)
    val request = AgentTurnRequest(
      "test",
      Chunk(
        MessagePayload.Assistant("Checking."),
        MessagePayload.ToolCall(call),
        MessagePayload.ToolOutput(output),
        MessagePayload.Instructions("System")
      ),
      tools = Chunk(
        FunctionToolDefinition(
          FunctionKey.unsafe("current_time"),
          "Get time",
          JsonSchema.ObjectSchema(Map("timezone" -> JsonSchema.StringSchema()), required = Set("timezone"))
        )
      ),
      parallelToolCalls = true
    )

    val body = OAIChatCompletionsMapper.turnRequestBody("test", request)
    val messages = body("messages").arr
    assertEquals(messages(0)("role").str, "assistant")
    assertEquals(messages(0)("tool_calls")(0)("id").str, "call-1")
    assertEquals(messages(1)("role").str, "tool")
    assertEquals(messages(1)("tool_call_id").str, "call-1")
    assertEquals(messages(2)("role").str, "system")
    assert(!body.obj.contains("tool_choice"))
    assertEquals(body("parallel_tool_calls").bool, true)
    assertEquals(body("tools")(0)("function")("parameters")("required")(0).str, "timezone")
  }

  test("Chat Completions replays FileEdited as only the summary alongside the original call") {
    import FilesystemWriteToolDefinition.{Edit, EditArguments, Replacement}
    val path = "src/fixture.txt"
    val arguments =
      FilesystemWriteToolDefinition.edit.encode(EditArguments(path, Vector(Replacement("old", "🚀" * 10000))))
    val call = FunctionCall(FunctionCallId.unsafe("edit-cc"), Edit, arguments, workspace = WorkspaceContext.Here)
    val output: MessagePayload =
      MessagePayload.ToolOutput(FileEdited(call.id, path, Vector(AppliedEdit(1, 1)), call.workspace))
    val reloaded = output.toJson.fromJson[MessagePayload].fold(fail(_), identity)
    val request =
      AgentTurnRequest("test", Chunk(MessagePayload.ToolCall(call), reloaded, MessagePayload.Instructions("Edit")))
    val messages = OAIChatCompletionsMapper.turnRequestBody(request.model, request)("messages")
    val original = messages(0)("tool_calls")(0)
    assertEquals(original("id").str, "edit-cc")
    assertEquals(original("function")("arguments").str, arguments)
    assertEquals(messages(1), ujson.Obj("role" -> "tool", "tool_call_id" -> "edit-cc", "content" -> "Applied 1 edit."))
  }

  test("requests without functions omit tool definitions and disable parallel calls") {
    val request = AgentTurnRequest(
      "test",
      Chunk(MessagePayload.Instructions("Answer directly")),
      parallelToolCalls = true
    )
    val body = OAIChatCompletionsMapper.turnRequestBody(request.model, request)
    assert(!body.obj.contains("tools"))
    assert(!body.obj.contains("tool_choice"))
    assertEquals(body("parallel_tool_calls").bool, false)
  }

  test("maps audio in ordered shared turns without sending local metadata") {
    val audio = AudioAttachment(fmgp.yallmo.model.BlobId.fresh(), AudioFormat.Wav, Some("LOCAL_ONLY"))
    val request = AgentTurnRequest(
      "audio-model",
      Chunk(
        MessagePayload.User("Identify the sound"),
        audio,
        MessagePayload.Instructions("Describe it.")
      ),
    )
    val body = OAIChatCompletionsMapper.turnRequestBody(request.model, request, Map(audio.blobId -> "AQID"))
    val content = body("messages")(1)("content").arr

    assertEquals(body("model").str, "audio-model")
    assertEquals(body("messages")(0)("content").str, "Identify the sound")
    assertEquals(body("messages")(2)("content").str, "Describe it.")
    assert(!body.obj.contains("tool_choice"))
    val serialized = ujson.write(body)
    Seq("LOCAL_ONLY", "999", "12.5", "sizeBytes", "durationSeconds", "description").foreach(value =>
      assert(!serialized.contains(value))
    )
    assertEquals(content(0)("type").str, "input_audio")
    assertEquals(content(0)("input_audio")("format").str, "wav")
    assertEquals(content(0)("input_audio")("data").str, "AQID")
  }

  test("validates audio transcription input and response text") {
    val bytes = Chunk[Byte](1)
    assertEquals(OAILlmProvider.validateAudio(bytes), Right(bytes))
    assert(OAILlmProvider.validateAudio(Chunk.empty).isLeft)
    assert(
      OAILlmProvider
        .validateAudio(Chunk.fill(OAILlmProvider.MaxAudioBytes + 1)(1.toByte))
        .isLeft
    )
    assertEquals(
      OAIChatCompletionsMapper
        .parseResponse("""{"choices":[{"message":{"content":"Olá"}}]}""")
        .flatMap(_.content.toRight("OpenAI-compatible endpoint returned no transcription text")),
      Right("Olá")
    )
    assert(OAIChatCompletionsMapper.parseResponse("""{"choices":[]}""").isLeft)
    assert(
      OAIChatCompletionsMapper
        .parseResponse("""{"choices":[{"message":{"content":" "}}]}""")
        .flatMap(_.content.toRight("OpenAI-compatible endpoint returned no transcription text"))
        .isLeft
    )
  }

  test("normalizes a trailing slash in the configured endpoint") {
    assertEquals(
      OAIConfig.from("http://model-runner.docker.internal/v1/", " ai/gemma4:E4B "),
      Right(OAIConfig("http://model-runner.docker.internal/v1", "ai/gemma4:E4B"))
    )
  }
