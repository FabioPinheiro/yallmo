package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.{SessionId, Storage}
import java.nio.file.Files
import java.time.Instant
import java.util.Comparator
import munit.FunSuite
import zio.*

final class StorageChildrenSuite extends FunSuite {
  private val author = AgentId("author")
  private val session = SessionId.unsafe("child-pages")
  private val timestamp = Instant.parse("2026-01-01T00:00:00Z")
  private val tiedTimestamp = timestamp.plusNanos(2)

  private val rootMessage = Message(MessageData(author, None, timestamp, Message.User("root")))
  private val attached = Message(MessageData(author, Some(rootMessage.id), tiedTimestamp, Message.User("attached")))
    .copy(inference = Some(InferenceMetadata(TurnId.fresh, ExecutionId.fresh, None, "test-model", None)))
  private val detached = Message(MessageData(author, Some(rootMessage.id), tiedTimestamp, Message.User("detached")))
  private val older = Message(MessageData(author, Some(rootMessage.id), timestamp, Message.User("older child")))
  private val grandchild = Message(MessageData(author, Some(attached.id), tiedTimestamp, Message.User("grandchild")))
  private val missing = MessageId.sha256("missing parent")
  private val tied = Chunk(attached, detached).sortBy(message => MessageId.value(message.id)).reverse

  private def populate(storage: Storage): IO[YallmoError, Unit] =
    for {
      _ <- storage.createSession(session, Seq(author))
      _ <- storage.putMessagesAndUpdateSession(session, None, Chunk(rootMessage, attached))
      batchPage <- storage.pageChildren(rootMessage.id, None, 10)
      batchCounts <- storage.childCounts(Chunk(rootMessage.id, attached.id))
      _ <- storage.putMessage(detached)
      _ <- storage.putMessage(older)
      _ <- storage.putMessage(grandchild)
      _ <- storage.putMessage(attached.copy(inference = None))
      _ <- storage.compareAndSetSessionHead(session, Some(attached.id), None)
    } yield {
      assertEquals(batchPage, Chunk(attached))
      assertEquals(batchCounts, Chunk(1, 0))
    }

  private def checkChildren(storage: Storage): IO[YallmoError, Unit] =
    for {
      first <- storage.pageChildren(rootMessage.id, None, 1)
      rest <- storage.pageChildren(rootMessage.id, Some(tied.head.timestamp -> tied.head.id), 2)
      gap <- storage.pageChildren(rootMessage.id, Some(timestamp.plusNanos(1) -> missing), 10)
      exhausted <- storage.pageChildren(rootMessage.id, Some(older.timestamp -> older.id), 10)
      zeroLimit <- storage.pageChildren(rootMessage.id, None, 0)
      missingPage <- storage.pageChildren(missing, None, 10)
      grandchildPage <- storage.pageChildren(attached.id, None, 10)
      counts <- storage.childCounts(Chunk(detached.id, rootMessage.id, missing, attached.id, rootMessage.id))
      emptyCounts <- storage.childCounts(Chunk.empty)
    } yield {
      assertEquals(first, tied.take(1))
      assertEquals(rest, tied.drop(1) :+ older)
      assertEquals(gap, Chunk(older))
      assertEquals(exhausted, Chunk.empty)
      assertEquals(zeroLimit, Chunk.empty)
      assertEquals(missingPage, Chunk.empty)
      assertEquals(grandchildPage, Chunk(grandchild))
      assertEquals(counts, Chunk(0, 3, 0, 1, 3))
      assertEquals(emptyCounts, Chunk.empty)
    }

  test("StorageInMemory pages and counts direct children after batch, detached, and replayed writes") {
    run(StorageInMemory.make.flatMap(storage => populate(storage) *> checkChildren(storage)))
  }

  test("StorageFS pages and counts direct children before and after reopening") {
    val root = Files.createTempDirectory("yallmo-storage-children-")
    try run {
      for {
        storage <- StorageFS.open(root)
        _ <- populate(storage)
        _ <- checkChildren(storage)
        reopened <- StorageFS.open(root)
        _ <- checkChildren(reopened)
      } yield ()
    }
    finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }

  private def run[A](effect: IO[YallmoError, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
