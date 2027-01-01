package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.{
  AgentCatalog,
  OrchestratorLive,
  SessionId,
  SessionInfo,
  SessionPointer,
  SessionRef,
  Storage
}
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Comparator
import munit.FunSuite
import zio.*

final class StorageSessionHeadsSuite extends FunSuite {
  private val author = AgentId("author")
  private val main = SessionId.unsafe("z-main")
  private val fork = SessionId.unsafe("a-fork")
  private val timestamp = Instant.parse("2026-01-01T00:00:00Z")
  private val rootMessage = Message(MessageData(author, None, timestamp, Message.User("root")))
  private val child = Message(MessageData(author, Some(rootMessage.id), timestamp, Message.User("child")))
  private val missing = MessageId.sha256("missing head")

  private def exercise(storage: Storage): IO[YallmoError, Unit] =
    for {
      _ <- storage.createSession(main, Seq(author), Some(SessionInfo(title = Some("Original"))))
      empty <- storage.sessionHeads(Chunk(rootMessage.id), 1)
      _ <- storage.putMessagesAndUpdateSession(main, None, Chunk(rootMessage))
      _ <- storage.fork(rootMessage.id, fork)
      ids = Chunk(missing, rootMessage.id, rootMessage.id)
      shared <- storage.sessionHeads(ids, 2)
      capped <- storage.sessionHeads(ids, 1)
      zeroLimit <- storage.sessionHeads(ids, 0)
      emptyInput <- storage.sessionHeads(Chunk.empty, 2)
      _ <- storage.putMessagesAndUpdateSession(main, Some(rootMessage.id), Chunk(child))
      _ <- storage.updateSessionInfo(main, 0L, Some(SessionInfo(title = Some("Renamed"))))
      split <- storage.sessionHeads(Chunk(child.id, rootMessage.id), 2)
      _ <- storage.compareAndSetSessionHead(fork, Some(rootMessage.id), None)
      cleared <- storage.sessionHeads(Chunk(rootMessage.id), 2)
      _ <- storage.compareAndSetSessionHead(fork, None, Some(child.id))
      _ <- storage.updateSessionInfo(main, 1L, Some(SessionInfo()))
      stale <- storage.compareAndSetSessionHead(fork, None, Some(rootMessage.id)).either
      _ <- checkFinalHeads(storage)
    } yield {
      val both = Chunk(fork -> None, main -> Some("Original"))
      assertEquals(empty, Chunk(Chunk.empty))
      assertEquals(shared, Chunk(Chunk.empty, both, both))
      assertEquals(capped, Chunk(Chunk.empty, both.take(1), both.take(1)))
      assertEquals(zeroLimit, Chunk(Chunk.empty, Chunk.empty, Chunk.empty))
      assertEquals(emptyInput, Chunk.empty)
      assertEquals(split, Chunk(Chunk(main -> Some("Renamed")), Chunk(fork -> None)))
      assertEquals(cleared, Chunk(Chunk.empty))
      assertEquals(stale.left.toOption, Some(YallmoError.SessionHeadConflict(fork, None, Some(child.id))))
    }

  private def checkFinalHeads(storage: Storage): IO[YallmoError, Unit] =
    storage.sessionHeads(Chunk(rootMessage.id, child.id), 2).map { heads =>
      assertEquals(heads, Chunk(Chunk.empty, Chunk(fork -> None, main -> None)))
    }

  test("StorageInMemory sessionHeads follows appends, forks, titles and head CAS") {
    run(StorageInMemory.make.flatMap(exercise))
  }

  test("StorageFS sessionHeads follows writes and rebuilds on reopen") {
    withRoot { root =>
      run {
        for {
          storage <- StorageFS.open(root)
          _ <- exercise(storage)
          reopened <- StorageFS.open(root)
          _ <- checkFinalHeads(reopened)
        } yield ()
      }
    }
  }

  private val finalPointers = Chunk(
    SessionPointer(fork, None, Some("Empty fork"), archived = true),
    SessionPointer(main, Some(rootMessage.id), Some("Renamed"), archived = false)
  )

  private def exercisePointers(storage: Storage): IO[YallmoError, Unit] =
    for {
      initial <- storage.pageSessionPointers(None, 1)
      _ <- storage.createSession(main, Seq(author))
      empty <- storage.pageSessionPointers(None, 1)
      _ <- storage.putMessagesAndUpdateSession(main, None, Chunk(rootMessage))
      _ <- storage.fork(rootMessage.id, fork)
      shared <- storage.pageSessionPointers(None, 3)
      _ <- storage.putMessagesAndUpdateSession(main, Some(rootMessage.id), Chunk(child))
      appended <- storage.pageSessionPointers(Some(fork), 1)
      _ <- storage.updateSessionInfo(main, 0L, Some(SessionInfo(title = Some("Renamed"))))
      _ <- storage.setSessionArchived(main, 1L, archived = true)
      archivedHead <- storage.pageSessionPointers(Some(fork), 1)
      _ <- storage.setSessionArchived(main, 2L, archived = false)
      _ <- storage.compareAndSetSessionHead(main, Some(child.id), Some(rootMessage.id))
      _ <- storage.compareAndSetSessionHead(fork, Some(rootMessage.id), None)
      _ <- storage.updateSessionInfo(fork, 0L, Some(SessionInfo(title = Some("Empty fork"))))
      renamedEmpty <- storage.pageSessionPointers(None, 1)
      _ <- storage.setSessionArchived(fork, 1L, archived = true)
      _ <- storage.setSessionArchived(fork, 2L, archived = true)
      _ <- storage.compareAndSetSessionHead(fork, None, None)
      first <- storage.pageSessionPointers(None, 1)
      rest <- storage.pageSessionPointers(Some(fork), 1)
      between <- storage.pageSessionPointers(Some(SessionId.unsafe("m-absent")), 2)
      exhausted <- storage.pageSessionPointers(Some(main), 2)
      zeroLimit <- storage.pageSessionPointers(None, 0)
      negativeLimit <- storage.pageSessionPointers(Some(fork), -1)
    } yield {
      assertEquals(initial, Chunk.empty)
      assertEquals(empty, Chunk(SessionPointer(main, None, None, archived = false)))
      assertEquals(
        shared,
        Chunk(
          SessionPointer(fork, Some(rootMessage.id), None, archived = false),
          SessionPointer(main, Some(rootMessage.id), None, archived = false)
        )
      )
      assertEquals(appended, Chunk(SessionPointer(main, Some(child.id), None, archived = false)))
      assertEquals(archivedHead, Chunk(SessionPointer(main, Some(child.id), Some("Renamed"), archived = true)))
      assertEquals(renamedEmpty, Chunk(finalPointers.head.copy(archived = false)))
      assertEquals(first, finalPointers.take(1))
      assertEquals(rest, finalPointers.drop(1))
      assertEquals(between, rest)
      assertEquals(exhausted, Chunk.empty)
      assertEquals(zeroLimit, Chunk.empty)
      assertEquals(negativeLimit, Chunk.empty)
    }

  test("StorageInMemory pageSessionPointers uses exclusive ID cursors and follows session mutations") {
    run(StorageInMemory.make.flatMap(exercisePointers))
  }

  test("StorageFS pageSessionPointers follows session mutations and rebuilds on reopen through OrchestratorLive") {
    withRoot { root =>
      run {
        for {
          storage <- StorageFS.open(root)
          _ <- exercisePointers(storage)
          catalog <- AgentCatalog.fromAgents(Chunk.empty[Agent[Any]])
          reopened <- OrchestratorLive.filesystem(root, catalog)
          pointers <- reopened.pageSessionPointers(None, 3)
        } yield assertEquals(pointers, finalPointers)
      }
    }
  }

  test("StorageFS sessionHeads and pageSessionPointers share a retryable rebuild without reading message history") {
    withRoot { root =>
      run {
        for {
          _ <- StorageFiles.ensureDirectories(root)
          _ <- ZIO.succeed(Files.writeString(root.resolve("refs/sessions/z-main.json"), "not JSON"))
          storage <- StorageFS.open(root)
          _ <- storage.createSession(fork, Seq(author))
          failed <- storage.sessionHeads(Chunk(missing), 1).either
          _ <- StorageFiles.write(root, main, SessionRef(Seq(author), Some(missing)))
          pointers <- storage.pageSessionPointers(None, 2)
          history <- storage.loadSession(main).either
          // A warm query must not revisit the refs on disk.
          _ <- ZIO.succeed(Files.writeString(root.resolve("refs/sessions/z-main.json"), "not JSON again"))
          heads <- storage.sessionHeads(Chunk(missing), 1)
          cached <- storage.pageSessionPointers(Some(fork), 1)
        } yield {
          assert(failed.isLeft)
          assertEquals(
            pointers,
            Chunk(
              SessionPointer(fork, None, None, archived = false),
              SessionPointer(main, Some(missing), None, archived = false)
            )
          )
          assert(history.isLeft)
          assertEquals(heads, Chunk(Chunk(main -> None)))
          assertEquals(cached, pointers.drop(1))
        }
      }
    }
  }

  test("StorageFS sessionHeads rebuilds after a failed ref write") {
    withRoot { root =>
      run {
        for {
          storage <- StorageFS.open(root)
          ref = SessionRef(Seq(author), Some(missing))
          _ <- StorageFiles.write(root, main, ref)
          before <- storage.sessionHeads(Chunk(missing), 1)
          // Change a ref out of band so the next lookup can distinguish a rebuild from a cache hit.
          _ <- StorageFiles.write(root, main, ref.copy(info = Some(SessionInfo(title = Some("On disk")))))
          _ <- ZIO.succeed(Files.createDirectory(root.resolve("refs/sessions/a-fork.json")))
          failed <- storage.createSession(fork, Seq(author)).either
          after <- storage.sessionHeads(Chunk(missing), 1)
        } yield {
          assertEquals(before, Chunk(Chunk(main -> None)))
          assert(failed.isLeft)
          assertEquals(after, Chunk(Chunk(main -> Some("On disk"))))
        }
      }
    }
  }

  private def withRoot[A](use: Path => A): A = {
    val root = Files.createTempDirectory("yallmo-storage-heads-")
    try use(root)
    finally {
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
      finally paths.close()
    }
  }

  private def run[A](effect: IO[YallmoError, A]): A =
    Unsafe.unsafe { unsafe ?=> Runtime.default.unsafe.run(effect).getOrThrowFiberFailure() }
}
