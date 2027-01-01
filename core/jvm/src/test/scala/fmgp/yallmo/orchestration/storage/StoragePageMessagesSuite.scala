package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.{SessionId, Storage}
import java.nio.file.Files
import java.time.Instant
import java.util.Comparator
import munit.FunSuite
import zio.*

final class StoragePageMessagesSuite extends FunSuite {
  private val author = AgentId("author")
  private val session = SessionId.unsafe("message-pages")
  private val timestamp = Instant.parse("2026-01-01T00:00:00Z")
  private val tiedTimestamp = timestamp.plusNanos(1)

  private val older = Message(MessageData(author, None, timestamp, Message.User("older")))
  private val attached = Message(MessageData(author, Some(older.id), tiedTimestamp, Message.User("attached")))
    .copy(inference = Some(InferenceMetadata(TurnId.fresh, ExecutionId.fresh, None, "test-model", None)))
  private val detached = Message(MessageData(author, Some(older.id), tiedTimestamp, Message.User("detached")))
  private val tied = Chunk(attached, detached).sortBy(message => MessageId.value(message.id)).reverse

  private def populate(storage: Storage): IO[YallmoError, Unit] =
    for {
      _ <- storage.createSession(session, Seq(author))
      _ <- storage.putMessagesAndUpdateSession(session, None, Chunk(older, attached))
      afterBatch <- storage.pageMessages(None, 2)
      _ <- storage.putMessage(detached)
      afterDetached <- storage.pageMessages(None, 3)
      _ <- storage.putMessage(attached.copy(inference = None))
      _ <- storage.compareAndSetSessionHead(session, Some(attached.id), None)
    } yield {
      assertEquals(afterBatch, Chunk(attached, older))
      assertEquals(afterDetached, tied :+ older)
    }

  private def checkPages(storage: Storage): IO[YallmoError, Unit] =
    for {
      first <- storage.pageMessages(None, 1)
      rest <- storage.pageMessages(Some(tied.head.timestamp -> tied.head.id), 2)
      exhausted <- storage.pageMessages(Some(older.timestamp -> older.id), 2)
      absentCursor <- storage.pageMessages(Some(timestamp.plusNanos(2) -> older.id), 33)
      emptyLimit <- storage.pageMessages(None, 0)
    } yield {
      assertEquals(first, tied.take(1))
      assertEquals(rest, tied.drop(1) :+ older)
      assertEquals(exhausted, Chunk.empty)
      assertEquals(absentCursor, tied :+ older)
      assertEquals(emptyLimit, Chunk.empty)
    }

  test("StorageInMemory pages timestamp ties and detached messages while retaining canonical envelopes") {
    run(StorageInMemory.make.flatMap(storage => populate(storage) *> checkPages(storage)))
  }

  test("StorageFS pages timestamp ties and detached messages before and after reopening") {
    val root = Files.createTempDirectory("yallmo-storage-page-messages-")
    try run {
      for {
        storage <- StorageFS.open(root)
        _ <- populate(storage)
        _ <- checkPages(storage)
        reopened <- StorageFS.open(root)
        _ <- checkPages(reopened)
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
