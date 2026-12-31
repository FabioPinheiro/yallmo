package fmgp.yallmo.tool

import fmgp.yallmo.model.{AgentId, BlobId, Message, MessageData, MessagePayload, WorkspaceContext}
import java.time.Instant
import munit.FunSuite
import zio.Chunk
import zio.json.*

final class WasmArtifactSuite extends FunSuite {
  private val callId = FunctionCallId.unsafe("call-blood")
  private val blobId = BlobId.from("00000000-0000-0000-0000-000000000001").fold(fail(_), identity)
  private val file = WasmFile("surface.wasm", "application/wasm", WasmArtifact.MaxFileBytes, blobId)
  private val artifact = WasmArtifact("Switches", "blood", "blood-ui-v1", "surface.wasm", Seq(file))
  private val success = BloodCodeOutput(callId, "Build succeeded", WorkspaceContext.Local("/project"), Some(artifact))
  private val failure = BloodCodeOutput(callId, "Compilation failed", WorkspaceContext.Here, None)

  test("Wasm metadata round-trips the single-file Blood UI contract at the byte limit") {
    assertEquals(file.toJson.fromJson[WasmFile], Right(file))
    assertEquals(artifact.validate, Right(artifact))
    assertEquals(artifact.toJson.fromJson[WasmArtifact], Right(artifact))
    val future = artifact.copy(producer = "another-tool", runtime = "unknown-v2")
    assertEquals(future.toJson.fromJson[WasmArtifact], Right(future))
    assert(success.copy(artifact = Some(future)).validate.isLeft)
    assert(success.copy(artifact = Some(future)).toJson.fromJson[FunctionCallOutput].isLeft)
  }

  test("Wasm metadata rejects invalid names, provenance, entry point and file metadata") {
    val nested = file.copy(name = "../surface.wasm")
    for invalid <- Seq(
        artifact.copy(name = "  "),
        artifact.copy(name = "a" * (WasmArtifact.MaxNameLength + 1)),
        artifact.copy(name = "Switches\n"),
        artifact.copy(runtime = ""),
        artifact.copy(producer = "another-tool"),
        artifact.copy(entryPoint = "other.wasm", files = Seq(file.copy(name = "other.wasm"))),
        artifact.copy(entryPoint = nested.name, files = Seq(nested)),
        artifact.copy(files = Seq.empty),
        artifact.copy(files = Seq(file, file)),
        artifact.copy(files = Seq(file.copy(name = "other.wasm"))),
        artifact.copy(files = Seq(file.copy(mediaType = "application/octet-stream"))),
        artifact.copy(files = Seq(file.copy(size = 0L))),
        artifact.copy(files = Seq(file.copy(size = WasmArtifact.MaxFileBytes + 1L)))
      )
    do {
      assert(invalid.validate.isLeft, clues(invalid))
      assert(invalid.toJson.fromJson[WasmArtifact].isLeft, clues(invalid))
      assert(success.copy(artifact = Some(invalid)).toJson.fromJson[FunctionCallOutput].isLeft, clues(invalid))
    }
    assert(file.copy(name = "https://example.test/surface.wasm").toJson.fromJson[WasmFile].isLeft)
    assert(file.toJson.replace(blobId.value, "not-a-blob-id").fromJson[WasmFile].isLeft)
    assert((file.toJson.dropRight(1) + ""","bytes":[0,97,115,109]}""").fromJson[WasmFile].isLeft)
  }

  test("BloodCodeOutput persists typed successes and failures but provider text has no artifact metadata") {
    for output <- Seq(success, failure) do {
      val asOutput: FunctionCallOutput = output
      val json = asOutput.toJson
      assertEquals(asOutput.name, FunctionKey.bloodcode)
      assertEquals(json, output.toJson)
      assertEquals(json.fromJson[FunctionCallOutput], Right(output))
      assertEquals(json.fromJson[BloodCodeOutput], Right(output))
      assertEquals(output.validate, Right(output))
      val payload = MessagePayload.ToolOutput(output)
      assertEquals(payload.blobIds, if output == success then Chunk(blobId) else Chunk.empty)
      assertEquals(payload.contentStr, output.output)
      val message = Message(MessageData(AgentId("compiler"), None, Instant.EPOCH, payload))
      assertEquals(message.toJson.fromJson[Message], Right(message))
    }
    assertEquals(
      failure.toJson,
      """{"callId":"call-blood","name":"bloodcode","output":"Compilation failed","artifact":null}"""
    )
    assert(!success.toJson.contains("\"bytes\""))
    assert(success.toJson.replace("\"name\":\"bloodcode\"", "\"name\":\"other\"").fromJson[BloodCodeOutput].isLeft)
    assert((failure.toJson.dropRight(5) + "{}}").fromJson[FunctionCallOutput].isLeft)
  }

  test("legacy generic bloodcode output without artifact retains its exact message representation and ID") {
    val storedData =
      """{"agentId":"compiler","timestamp":"1970-01-01T00:00:00Z","payload":{"ToolOutput":{"output":{"callId":"call-blood","name":"bloodcode","output":"legacy result"}}}}"""
    val legacy = FunctionGenericOutput(callId, FunctionKey.bloodcode, "legacy result", WorkspaceContext.Here)
    val storedMessage =
      s"""{"id":"sha256:f5df530f76a4a5b0c90ca404537415357e4bf606744babd90aca9000b54407e8","data":$storedData}"""
    val message = Message(MessageData(AgentId("compiler"), None, Instant.EPOCH, MessagePayload.ToolOutput(legacy)))
    assertEquals(message.toJson, storedMessage)
    assertEquals(storedMessage.fromJson[Message], Right(message))
    assertEquals(legacy.artifact, None)
  }
}
