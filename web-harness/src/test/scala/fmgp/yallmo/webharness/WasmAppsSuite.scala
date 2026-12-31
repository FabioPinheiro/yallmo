package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, BlobId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.tool.{FunctionCallId, FunctionKey, WasmArtifact, WasmFile}
import java.time.Instant
import munit.FunSuite
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import zio.Chunk

final class WasmAppsSuite extends FunSuite {
  private def id(n: Int) = MessageId.unsafe("sha256:" + f"$n%064x")
  private val file = WasmFile("surface.wasm", "application/wasm", 8192, BlobId.fresh())
  private val app = WasmArtifact("Switches", "blood", "blood-ui-v1", file.name, List(file))
  private val call = MessageSnapshot(
    id(1),
    AgentId("a"),
    None,
    Instant.EPOCH,
    "tool_call",
    None,
    Chunk.empty,
    toolName = Some(FunctionKey.bloodcode),
    toolCallId = Some(FunctionCallId.unsafe("build"))
  )
  private val result = call.copy(
    id = id(2),
    parentId = Some(call.id),
    role = "tool_result",
    blobIds = Chunk(file.blobId),
    artifact = Some(app)
  )
  private val build = WasmAppsModel.confirmedBuild(result).get

  test("compact Chat keeps artifacts visible but pending messages and arbitrary attachments are not runnable") {
    assert(!ChatTranscript.entries(List(call, result), compact = true).last.grouped)
    assertEquals(WasmAppsModel.confirmedBuild(result, pending = true), None)
    assertEquals(WasmAppsModel.confirmedBuild(result.copy(artifact = None)), None)
    assertEquals(WasmAppsModel.confirmedBuild(call.copy(artifact = Some(app))), None)
    assert(build.copy(artifact = app.copy(runtime = "future-v2")).runnableFile.isLeft)
  }

  test("identically named builds keep distinct links and use branch order, not timestamps") {
    val next = result.copy(id = id(3), timestamp = Instant.EPOCH.minusSeconds(1))
    assertEquals(WasmAppsModel.branchBuilds(List(result, next)).map(_.id), List(next.id, result.id))
    assertEquals(WasmTarget.parse(WasmTarget.href(next.id)), WasmTarget.Build(next.id))
    assertEquals(WasmTarget.parse("#/wasm/not-a-message"), WasmTarget.Invalid)
    assertEquals(ViewRoute.parse(WasmTarget.href(next.id)), ViewRoute.Wasm)
  }

  test("Source follows the recorded call rather than an unrelated intervening invocation") {
    val other = call.copy(id = id(4), parentId = Some(call.id), toolCallId = Some(FunctionCallId.unsafe("other")))
    val selected = build.copy(result = result.copy(parentId = Some(other.id)))
    WasmAppsModel
      .source(
        selected,
        Map(other.id -> other, call.id -> call),
        key => {
          assertEquals(key, call.id)
          Future.successful(call.copy(content = Some("""{"code":"namespace preview"}""")))
        },
        () => false
      )
      .map(value => assertEquals(value, Right("namespace preview")))
  }

  test("Source refuses mismatched tool names and stale lookups") {
    val wrong = call.copy(toolName = Some(FunctionKey.scalamode))
    val fetch: MessageId => Future[MessageSnapshot] = _ => fail("must not hydrate this call")
    for {
      mismatch <- WasmAppsModel.source(build, Map(call.id -> wrong), fetch, () => false)
      stale <- WasmAppsModel.source(build, Map.empty, fetch, () => true)
    } yield assert(mismatch.isLeft && stale.isLeft)
  }
}
