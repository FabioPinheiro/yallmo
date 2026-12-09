package fmgp.yallmo.provider.openai

import munit.FunSuite

final class OpenAiCodexDiagnosticsSuite extends FunSuite {
  test("diagnostic reasons distinguish provider errors, malformed events and truncated streams without payloads") {
    Seq(
      "" -> "Missing terminal response (empty or truncated stream)",
      "data: [DONE]\n\n" -> "Missing terminal response (empty or truncated stream)",
      "data: not-json-SENSITIVE\n\n" -> "Malformed SSE event JSON",
      "data: {}\n\n" -> "Missing or invalid SSE event type",
      "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"SENSITIVE\"}}}\n\n" ->
        "Provider sent response.failed",
      "data: {\"type\":\"error\",\"message\":\"SENSITIVE\"}\n\n" -> "Provider sent error event",
      "data: {\"type\":\"response.done\",\"response\":{\"status\":\"failed\"}}\n\n" ->
        "Unsuccessful terminal response status"
    ).foreach { case (body, reason) =>
      assertEquals(OpenAiCodexClient.parseSseResponseDetailed(body), Left(reason))
      assertEquals(OpenAiCodexClient.parseSseResponse(body), Left("Invalid or failed OpenAI Codex response stream"))
    }
  }

  test("retains provider error details while redacting encrypted reasoning and credentials recursively") {
    val body =
      """data: {"type":"response.failed","response":{"id":"resp-1","error":{"code":"context_length_exceeded","message":"Too many tokens echoed-access"},"output":[{"encrypted_content":"secret-reasoning"}],"access_token":"secret-access","nested":{"Authorization":"secret-auth","apiKey":"secret-key","encryptedContent":"secret-camel"}}}
      |
      |data: [DONE]
      |""".stripMargin.replace("\n", "\r\n")
    val preview = OpenAiCodexDiagnostics.preview(body, Seq("echoed-access"))
    val text = preview("bodyPreview").str
    assertEquals(preview("bodyChars").num.toInt, body.length)
    assert(!preview("truncated").bool)
    assert(text.contains("context_length_exceeded"))
    assert(text.contains("Too many tokens"))
    assert(text.contains("resp-1"))
    assert(text.contains("[DONE]"))
    assert(!text.contains("secret-"))
    assert(!text.contains("echoed-access"))
  }

  test("bounds response evidence and retains the terminal error at the end") {
    val body = "data: " + ujson.write(ujson.Obj("type" -> "response.output_text.delta", "delta" -> ("x" * 40000))) +
      "\n\ndata: {\"type\":\"error\",\"code\":\"terminal-error\"}\n\n"
    val preview = OpenAiCodexDiagnostics.preview(body)
    val text = preview("bodyPreview").str
    assert(preview("truncated").bool)
    assert(text.length <= OpenAiCodexDiagnostics.MaxPreviewChars)
    assert(text.startsWith("{\"type\":\"response.output_text.delta\""))
    assert(text.contains("terminal-error"))
    assert(text.contains("<response preview truncated>"))
  }

  test("malformed SSE and non-JSON responses cannot leak unredactable payloads") {
    Seq("data: {\"access_token\":\"SENSITIVE", "<html>SENSITIVE</html>", "").foreach { body =>
      val preview = OpenAiCodexDiagnostics.preview(body)
      assert(preview("bodyPreview").str.contains("unparseable payload omitted"))
      assert(!ujson.write(preview).contains("SENSITIVE"))
    }
    val json = OpenAiCodexDiagnostics.preview("""{"error":{"code":"rate_limit"},"refresh_token":"SENSITIVE"}""")
    assert(json("bodyPreview").str.contains("rate_limit"))
    assert(!ujson.write(json).contains("SENSITIVE"))
  }
}
