package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import fmgp.yallmo.tool.{AppliedEdit, FilesystemWriteToolDefinition, FunctionCallId, FunctionKey}
import fmgp.yallmo.tool.FilesystemWriteToolDefinition.{Edit, EditArguments, Replacement}
import java.time.Instant
import munit.FunSuite
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import zio.Chunk

final class FileEditedViewSuite extends FunSuite {
  private def id(n: Int) = MessageId.unsafe("sha256:" + f"$n%064x")
  private val replacements = Vector(Replacement("later", ""), Replacement("first", "new"), Replacement("next", "gone"))
  private val arguments = FilesystemWriteToolDefinition.edit.encode(EditArguments("file.txt", replacements))
  private val call = MessageSnapshot(
    id(1),
    AgentId("a"),
    None,
    Instant.EPOCH,
    "tool_call",
    None,
    Chunk.empty,
    toolName = Some(Edit),
    toolCallId = Some(FunctionCallId.unsafe("edit-1"))
  )
  private val intervening =
    call.copy(id = id(2), parentId = Some(call.id), toolCallId = Some(FunctionCallId.unsafe("other")))
  private val positions = Vector(AppliedEdit(4, 1), AppliedEdit(1, 2), AppliedEdit(1, 7))
  private val result =
    call.copy(id = id(3), parentId = Some(intervening.id), role = "tool_result", appliedEdits = Some(positions))
  private val unexpectedRead: MessageId => Future[MessageSnapshot] = _ => fail("must not hydrate this message")

  test("a saved or live header hydrates only the exact call, pairing arguments before sorting by position") {
    val reads = scala.collection.mutable.Buffer.empty[MessageId]
    val sibling = call.copy(id = id(4), content = Some("wrong branch"))
    val inventory = List(sibling, call, intervening).map(message => message.id -> message).toMap
    FileEditedView
      .diff(
        result,
        inventory,
        key => {
          reads += key
          Future.successful(call.copy(content = Some(arguments)))
        },
        () => false
      )
      .map { diff =>
        assertEquals(reads.toList, List(call.id))
        assertEquals(diff.map(_.path), Some("file.txt"))
        assertEquals(
          diff.map(_.hunks.map(h => h.position -> h.replacement)),
          Some(
            Vector(
              positions(1) -> replacements(1),
              positions(2) -> replacements(2),
              positions(0) -> replacements(0)
            )
          )
        )
      }
  }

  test("no diff is made from generic output, a different tool, an older exchange, or unmatched arguments") {
    val full = call.copy(content = Some(arguments))
    val known = Map(call.id -> full, intervening.id -> intervening)
    val oldOutput = intervening.copy(role = "tool_result", toolCallId = call.toolCallId)
    val user = intervening.copy(role = "user")
    val wrongTool = full.copy(toolName = Some(FunctionKey.bloodcode))
    for {
      legacy <- FileEditedView.diff(
        result.copy(appliedEdits = None, content = Some("legacy diff")),
        known,
        unexpectedRead,
        () => false
      )
      wrongName <- FileEditedView.diff(result, known.updated(call.id, wrongTool), unexpectedRead, () => false)
      old <- FileEditedView.diff(result, known.updated(intervening.id, oldOutput), unexpectedRead, () => false)
      earlierTurn <- FileEditedView.diff(result, known.updated(intervening.id, user), unexpectedRead, () => false)
      noParent <- FileEditedView.diff(result.copy(parentId = None), known, unexpectedRead, () => false)
      mismatch <- FileEditedView.diff(
        result.copy(appliedEdits = Some(positions.tail)),
        known,
        unexpectedRead,
        () => false
      )
      changed <- FileEditedView.diff(
        result,
        known.updated(call.id, call),
        _ => Future.successful(full.copy(parentId = Some(result.id))),
        () => false
      )
      cancelled <- FileEditedView.diff(result, Map.empty, unexpectedRead, () => true)
    } yield assert(List(legacy, wrongName, old, earlierTurn, noParent, mismatch, changed, cancelled).forall(_.isEmpty))
  }

  test("preview truncation avoids splitting UTF-16 and leaves original replacements available") {
    val long = "a" * 511 + "🚀" + "tail"
    assertEquals(FileEditedView.previewText("small\n"), "small\n")
    assertEquals(FileEditedView.previewText(long), "a" * 511 + "…")
    val full = call.copy(content =
      Some(
        FilesystemWriteToolDefinition.edit.encode(
          EditArguments(
            "file.txt",
            replacements.updated(0, replacements(0).copy(newText = long))
          )
        )
      )
    )
    FileEditedView.diff(result, Map(call.id -> full, intervening.id -> intervening), unexpectedRead, () => false).map {
      diff =>
        assertEquals(diff.map(_.hunks.last.replacement.newText), Some(long))
    }
  }
}
