package fmgp.yallmo

import fmgp.yallmo.model.TurnId
import java.nio.file.{Files, Path}
import munit.ZSuite
import zio.*

final class LlmProviderPayloadDebugSuite extends ZSuite:
  test("redacts encrypted reasoning recursively without changing other payload fields") {
    val redacted = LlmProviderPayloadDebug.redact(
      ujson.read(
        """{"instructions":"keep","input":[{"encrypted_content":"secret"},{"nested":{"encryptedContent":"also-secret"}}]}"""
      )
    )

    assertEquals(
      ujson.write(redacted),
      """{"instructions":"keep","input":[{"encrypted_content":"<redacted>"},{"nested":{"encryptedContent":"<redacted>"}}]}"""
    )
  }

  test("raw JSON responses are objects rather than JSON-encoded strings") {
    val body = """{ "usage": {"input_tokens":8}, "encrypted_content":"private", "extra":true }"""
    val raw = LlmProviderPayloadDebug.responseBodyJson(body)
    assertEquals(raw, ujson.read(body))
    assertEquals(raw("encrypted_content").str, "private")
  }

  test("raw SSE retains ordered repeated events, multiline JSON, metadata and DONE") {
    val body = """: keepalive
      |event: response.created
      |id: event-1
      |retry: 1000
      |data: {"type":"response.created",
      |data: "response":{"id":"resp-1"}}
      |
      |event: response.created
      |data: {"type":"response.created","response":{"id":"resp-1"}}
      |
      |data: [DONE]
      |
      |""".stripMargin.replace("\n", "\r\n")
    val raw = LlmProviderPayloadDebug.responseBodyJson(body)
    val data = ujson.Obj("type" -> "response.created", "response" -> ujson.Obj("id" -> "resp-1"))
    assertEquals(
      raw,
      ujson.Arr(
        ujson.Obj(
          "event" -> "response.created",
          "id" -> "event-1",
          "retry" -> "1000",
          "data" -> data,
          "otherLines" -> ujson.Arr(": keepalive")
        ),
        ujson.Obj("event" -> "response.created", "data" -> data),
        ujson.Obj("data" -> "[DONE]")
      )
    )
  }

  test("raw capture retains malformed SSE data and non-JSON HTTP errors as text") {
    assertEquals(
      LlmProviderPayloadDebug.responseBodyJson("event: error\ndata: {broken-json\n\n"),
      ujson.Arr(ujson.Obj("event" -> "error", "data" -> "{broken-json"))
    )
    assertEquals(
      LlmProviderPayloadDebug.responseBodyJson("<html>Bad gateway</html>"),
      ujson.Str("<html>Bad gateway</html>")
    )
  }

  test("raw SSE data is not truncated") {
    val text = "x" * 25000
    val data = ujson.Obj("type" -> "response.output_text.delta", "delta" -> text)
    assertEquals(
      LlmProviderPayloadDebug.responseBodyJson(s"data: ${ujson.write(data)}\n\n"),
      ujson.Arr(ujson.Obj("data" -> data))
    )
  }

  testZ("refuses accidental inline audio capture without mutating the live HTTP payload")(ZIO.suspendSucceed {
    val live = ujson.Obj(
      "messages" -> ujson.Arr(
        ujson.Obj(
          "content" -> ujson.Arr(
            ujson.Obj(
              "type" -> "input_audio",
              "input_audio" -> ujson.Obj("data" -> "recording-sentinel", "format" -> "wav")
            ),
            ujson.Obj("type" -> "text", "text" -> "keep")
          )
        )
      )
    )
    val turnId = TurnId.fresh
    LlmProviderPayloadDebug
      .withRequestCapture(LlmProviderPayloadDebug.captureRequest(turnId, "test", "model", live))
      .map { case (_, captured) =>
        assertEquals(captured, None)
        assert(!Files.exists(Path.of("debug", s"$turnId-request.json")))
        assertEquals(live("messages")(0)("content")(0)("input_audio")("data").str, "recording-sentinel")
      }
  })

  testZ("request capture scopes retain only requests made within that scope")(ZIO.suspendSucceed {
    val turnId = TurnId.fresh
    val path = Path.of("debug", s"$turnId-request.json")
    ZIO.scoped {
      for {
        _ <- ZIO.addFinalizer(ZIO.attempt(Files.deleteIfExists(path)).orDie)
        (_, captured) <- LlmProviderPayloadDebug.withRequestCapture(
          LlmProviderPayloadDebug.captureRequest(turnId, "test", "test-model", ujson.Obj()).as("done")
        )
        (_, empty) <- LlmProviderPayloadDebug.withRequestCapture(ZIO.succeed("done"))
      } yield {
        assertEquals(captured, Some(path))
        assertEquals(empty, None)
      }
    }
  })

  testZ("request capture has only the structured payload with encrypted continuations redacted") {
    ZIO.scoped {
      for {
        directory <- ZIO.acquireRelease(ZIO.attempt(Files.createTempDirectory("original-request-")))(directory =>
          ZIO.attempt {
            val files = Files.list(directory)
            try files.forEach(path => { val _ = Files.deleteIfExists(path) })
            finally files.close()
            val _ = Files.deleteIfExists(directory)
          }.orDie
        )
        turnId = TurnId.fresh
        original = """{ "prompt_cache_key": "session-key", "input": [{"encrypted_content":"private-continuation"}] }"""
        payload = ujson.read(original)
        _ <- LlmDebugCapture.withDirectory(directory) {
          LlmProviderPayloadDebug.captureRequest(turnId, "test", "model", payload)
        }
        captured <- ZIO.attempt(ujson.read(Files.readString(directory.resolve(s"$turnId-request.json"))))
      } yield {
        assert(!captured.obj.contains("originalBody"))
        assert(!captured.obj.contains("raw"))
        assertEquals(captured("payload")("prompt_cache_key").str, "session-key")
        assertEquals(captured("payload")("input")(0)("encrypted_content").str, "<redacted>")
        assertEquals(payload("input")(0)("encrypted_content").str, "private-continuation")
      }
    }
  }

  testZ("failure capture is best-effort when the debug destination is not writable as a directory") {
    ZIO.scoped {
      for {
        file <- ZIO.acquireRelease(ZIO.attempt(Files.createTempFile("capture-not-directory-", ".tmp")))(path =>
          ZIO.attempt(Files.deleteIfExists(path)).orDie
        )
        _ <- LlmDebugCapture.withDirectory(file) {
          LlmProviderPayloadDebug.captureFailure(TurnId.fresh, "test", "model", "failed", ujson.Obj())
        }
      } yield assert(Files.isRegularFile(file))
    }
  }

  testZ("sensitive workflow suppresses request and response capture and restores capture afterwards")(
    ZIO.suspendSucceed {
      val privateId = TurnId.fresh
      val publicId = TurnId.fresh
      val publicPath = Path.of("debug", s"$publicId-request.json")
      val response = fmgp.yallmo.model.llm.AgentTurnResponse(
        Chunk(fmgp.yallmo.model.MessagePayload.Assistant("private")),
        fmgp.yallmo.model.llm.LlmStopReason.Stop
      )
      ZIO.scoped {
        for {
          _ <- ZIO.addFinalizer(ZIO.attempt(Files.deleteIfExists(publicPath)).orDie)
          (_, captured) <- LlmProviderPayloadDebug.withRequestCapture(
            LlmProviderPayloadDebug
              .withoutCapture(
                LlmProviderPayloadDebug
                  .captureRequest(privateId, "test", "model", ujson.Obj("private" -> "evidence")) *>
                  LlmProviderPayloadDebug.captureResponse(privateId, "test", "model", response) *>
                  LlmProviderPayloadDebug.captureFailure(privateId, "test", "model", "failed", ujson.Obj())
              )
              .fork
              .flatMap(_.join)
          )
          _ <- ZIO.succeed {
            assertEquals(captured, None)
            assert(!Files.exists(Path.of("debug", s"$privateId-request.json")))
            assert(!Files.exists(Path.of("debug", s"$privateId-response.json")))
            assert(!Files.exists(Path.of("debug", s"$privateId-failure.json")))
          }
          _ <- LlmProviderPayloadDebug.captureRequest(publicId, "test", "model", ujson.Obj())
        } yield assert(Files.exists(publicPath))
      }
    }
  )
