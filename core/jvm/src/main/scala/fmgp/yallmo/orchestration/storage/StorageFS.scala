package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{FileAlreadyExistsException, Files, LinkOption, NoSuchFileException, Path, StandardOpenOption}
import java.time.Instant
import scala.jdk.CollectionConverters.*
import zio.*

/** Filesystem-backed [[Storage]] implementation.
  *
  * Exactly one Storage service must own each root, with no other process writing to it. Its root-local semaphore
  * serializes session/object mutations and snapshot acquisition across fibers, not provider/tool execution or blob
  * producers. Published histories use immutable, append-only objects and can be traversed after releasing the permit.
  * This is not cross-process coordination, a crash transaction, or rollback on failure.
  *
  * Each blob is one raw-byte file at `blobs/<BlobId>`, with no metadata or framing. Publication links a fully written,
  * forced temporary file exclusively into place; failed writes never expose partial blobs. Blob files use
  * filesystem-default permissions; the object store initializes private root permissions.
  */
private[orchestration] final class StorageFS(
    val root: Path,
    store: StorageStore,
    lock: Semaphore,
    uploads: BlobOpsUtils.Registry
) extends Storage {
  // Read and publish only under the root lock. None means the next lookup must rebuild from disk.
  private var sessionHeadIndex: Option[SessionHeadIndex] = None

  override def readBlob(blobId: BlobId, awaitTimeout: Duration = Duration.Zero): IO[YallmoError, Blob] =
    BlobOpsUtils.read(this, uploads, blobId, awaitTimeout)

  override def beginBlobUpload(blobId: BlobId, totalBytes: Long): IO[YallmoError, BlobUploader] =
    BlobOpsUtils.begin(this, uploads, blobId, totalBytes)

  override def getMessage(id: MessageId): IO[YallmoError, Option[Message]] =
    store.get(id).map(_.map { case DecodedArtifact.Msg(stored) => Message(stored.id, stored.value, stored.inference) })

  override def listMessages: IO[YallmoError, Chunk[Message]] = lock.withPermit(store.listMessages)

  override def pageMessages(before: Option[(Instant, MessageId)], limit: Int): IO[YallmoError, Chunk[Message]] =
    lock.withPermit(store.pageMessages(before, limit))

  override def pageChildren(
      parent: MessageId,
      before: Option[(Instant, MessageId)],
      limit: Int
  ): IO[YallmoError, Chunk[Message]] =
    lock.withPermit(store.pageChildren(parent, before, limit))

  override def childCounts(ids: Chunk[MessageId]): IO[YallmoError, Chunk[Int]] =
    lock.withPermit(store.childCounts(ids))

  override def sessionHeads(
      ids: Chunk[MessageId],
      perHead: Int
  ): IO[YallmoError, Chunk[Chunk[(SessionId, Option[String])]]] =
    if ids.isEmpty || perHead <= 0 then ZIO.succeed(ids.map(_ => Chunk.empty))
    else lock.withPermit(loadSessionHeadIndex).map(_.lookup(ids, perHead))

  override def pageSessionPointers(after: Option[SessionId], limit: Int): IO[YallmoError, Chunk[SessionPointer]] =
    if limit <= 0 then ZIO.succeed(Chunk.empty)
    else lock.withPermit(loadSessionHeadIndex).map(_.page(after, limit))

  private def loadSessionHeadIndex: IO[YallmoError, SessionHeadIndex] = ZIO.suspendSucceed {
    sessionHeadIndex match {
      case Some(index) => ZIO.succeed(index)
      case None =>
        StorageFiles.list(root).flatMap { ids =>
          ZIO.foldLeft(ids)(SessionHeadIndex.empty) { (index, id) =>
            readState(id).map(index.updated(id, None, _))
          }.tap(index => ZIO.succeed { sessionHeadIndex = Some(index) })
        }
    }
  }

  override def putMessage(message: Message): IO[YallmoError, Message] =
    lock.withPermit {
      ZIO
        .fail(YallmoError.InvalidMessage("Message id does not match data"))
        .unless(message.id == MessageId.from(message.data)) *>
        store.put(message).map(stored => Message(stored.id, stored.value, stored.inference)).uninterruptible
    }

  override def listBlobIds: IO[YallmoError, Chunk[BlobId]] = lock.withPermit {
    ZIO
      .attemptBlocking {
        val files = Files.list(root.resolve("blobs"))
        try
          Chunk.fromIterable(
            files.iterator.asScala
              .filter(path => Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
              .flatMap(path => BlobId.from(path.getFileName.toString).toOption)
              .toList
              .sortBy(_.value)
          )
        finally files.close()
      }
      .mapError(error => YallmoError.StorageFailure("list blobs", error))
  }

  override def listSessions: IO[YallmoError, Chunk[SessionSummary]] =
    lock
      .withPermit {
        StorageFiles.list(root).flatMap(ids => ZIO.foreach(ids)(id => readState(id).map(id -> _)))
      }
      .flatMap { states =>
        ZIO.foreach(states) { case (id, state) =>
          messageCount(state.head).map(SessionSummary(id, _, state.agentIds, state.meta, state.info))
        }
      }

  override def createSession(id: SessionId, agentIds: Seq[AgentId]): IO[YallmoError, Session] =
    createSession(id, agentIds, None)

  override def createSession(
      id: SessionId,
      agentIds: Seq[AgentId],
      info: Option[SessionInfo]
  ): IO[YallmoError, Session] =
    lock.withPermit {
      for {
        _ <- validateAgentIds(id, agentIds)
        exists <- StorageFiles.exists(root, id)
        _ <- ZIO.fail(YallmoError.SessionAlreadyExists(id)).when(exists)
        _ <- ZIO.foreachDiscard(info.flatMap(_.parentSessionId)) { parent =>
          if parent == id then ZIO.fail(YallmoError.InvalidSessionInfo(id, "a session cannot be its own parent"))
          else StorageFiles.read(root, parent).unit
        }
        now <- Clock.instant
        state = SessionRecords.created(agentIds, info, now)
        _ <- writeState(id, None, state)
      } yield Session(id, state.agentIds, Seq.empty, state.meta, state.info)
    }

  override def updateSessionInfo(
      id: SessionId,
      expectedRevision: Long,
      info: Option[SessionInfo]
  ): IO[YallmoError, Session] =
    updateRecord(id)(state =>
      Clock.instant.flatMap(now => ZIO.fromEither(SessionRecords.updateInfo(id, state, expectedRevision, info, now)))
    )

  override def setSessionArchived(id: SessionId, expectedRevision: Long, archived: Boolean): IO[YallmoError, Session] =
    updateRecord(id)(state =>
      Clock.instant.flatMap(now =>
        ZIO.fromEither(SessionRecords.setArchived(id, state, expectedRevision, archived, now))
      )
    )

  private def updateRecord(id: SessionId)(change: SessionRef => IO[YallmoError, SessionRef]): IO[YallmoError, Session] =
    lock
      .withPermit {
        for {
          previous <- readState(id)
          updated <- change(previous)
          _ <- writeState(id, Some(previous), updated).unless(updated == previous)
        } yield updated
      }
      .flatMap(sessionFrom(id, _))

  override def loadSession(id: SessionId): IO[YallmoError, Session] =
    lock.withPermit(readState(id)).flatMap(sessionFrom(id, _))

  override def addSessionAgent(id: SessionId, agentId: AgentId): IO[YallmoError, Session] =
    lock
      .withPermit {
        for {
          state <- readState(id)
          updated = if state.agentIds.contains(agentId) then state else state.copy(agentIds = state.agentIds :+ agentId)
          _ <- writeState(id, Some(state), updated).unless(updated == state)
        } yield updated
      }
      .flatMap(sessionFrom(id, _))

  override def putMessagesAndUpdateSession(
      id: SessionId,
      expectedHead: Option[MessageId],
      messages: Seq[Message]
  ): IO[YallmoError, Session] =
    lock
      .withPermit {
        for {
          state <- readState(id)
          _ <- ZIO.fromEither(StoreageUtils.validateMessageBatch(id, expectedHead, state.head, messages))
          // Once object writes start, finish the batch and publish its head before honoring cancellation.
          // The permit covers validation and the entire batch. I/O failure may leave orphan objects;
          // masking is not rollback/crash recovery. Stale-head and invalid-chain rejections write nothing.
          updated <- (for {
            _ <- ZIO.foreachDiscard(messages)(message => store.put(message))
            next = state.copy(head = messages.lastOption.map(_.id))
            _ <- writeState(id, Some(state), next)
          } yield next).uninterruptible
        } yield updated
      }
      .flatMap(sessionFrom(id, _))

  override def compareAndSetSessionHead(
      id: SessionId,
      expectedHead: Option[MessageId],
      newHead: Option[MessageId]
  ): IO[YallmoError, Session] =
    lock
      .withPermit {
        for {
          state <- readState(id)
          _ <- ZIO
            .fail(YallmoError.SessionHeadConflict(id, expectedHead, state.head))
            .unless(state.head == expectedHead)
          inventory <- store.listMessages.map(_.map(m => m.id -> m).toMap)
          _ <- StoreageUtils.ancestry(inventory, newHead)
          next = state.copy(head = newHead)
          _ <- writeState(id, Some(state), next)
        } yield next
      }
      .flatMap(sessionFrom(id, _))

  private def blobPath(blobId: BlobId): Path = root.resolve("blobs").resolve(blobId.value)

  override def putBlob(blob: Blob): IO[YallmoError, Unit] = lock.withPermit {
    ZIO
      .attemptBlocking {
        val path = blobPath(blob.id)
        val staged = Files.createTempFile(root.resolve("blobs"), ".upload-", ".tmp")
        try {
          val channel = FileChannel.open(staged, StandardOpenOption.WRITE)
          try {
            val buffer = ByteBuffer.wrap(blob.bytes.toArray)
            while buffer.hasRemaining do channel.write(buffer)
            channel.force(true)
          } finally channel.close()
          // A hard link is an atomic exclusive publication, unlike ATOMIC_MOVE which may replace a target.
          Files.createLink(path, staged)
          try {
            val directory = FileChannel.open(path.getParent, StandardOpenOption.READ)
            try directory.force(true)
            finally directory.close()
          } catch {
            case error: java.io.IOException =>
              try Files.delete(path)
              catch { case cleanup: java.io.IOException => error.addSuppressed(cleanup) }
              throw error
          }
        } finally {
          // A cleanup failure after publication must not report an unsuccessful append of readable content.
          try { Files.deleteIfExists(staged); () }
          catch { case _: java.io.IOException => () }
        }
      }
      .mapError {
        case _: FileAlreadyExistsException => YallmoError.BlobAlreadyExists(blob.id)
        case error                         => YallmoError.StorageFailure("append blob", error)
      }
      .uninterruptible
  }

  override def getBlob(blobId: BlobId): IO[YallmoError, Blob] = lock.withPermit {
    ZIO
      .attemptBlocking(Blob(blobId, Chunk.fromArray(Files.readAllBytes(blobPath(blobId)))))
      .mapError {
        case _: NoSuchFileException => YallmoError.BlobMissing(blobId)
        case error                  => YallmoError.StorageFailure("read blob", error)
      }
  }

  override def fork(at: MessageId, target: SessionId): IO[YallmoError, Session] =
    lock.withPermit {
      for {
        exists <- StorageFiles.exists(root, target)
        _ <- ZIO.fail(YallmoError.SessionAlreadyExists(target)).when(exists)
        inventory <- store.listMessages.map(_.map(message => message.id -> message).toMap)
        messages <- StoreageUtils.ancestry(inventory, Some(at))
        now <- Clock.instant
        forked = SessionRecords.fork(target, messages, now)
        _ <- writeState(target, None, forked.ref)
      } yield forked
    }

  private def sessionFrom(id: SessionId, state: SessionRef): IO[YallmoError, Session] =
    messagesFrom(state.head).map(messages => Session(id, state.agentIds, messages, state.meta, state.info))

  private def readState(id: SessionId): IO[YallmoError, SessionRef] = StorageFiles.read(root, id)

  private def writeState(id: SessionId, previous: Option[SessionRef], next: SessionRef): IO[YallmoError, Unit] =
    ZIO.suspendSucceed {
      val cached = sessionHeadIndex
      sessionHeadIndex = None
      StorageFiles.write(root, id, next).map { _ =>
        sessionHeadIndex = cached.map(_.updated(id, previous, next))
      }
    }.uninterruptible

  private def messagesFrom(head: Option[MessageId]): IO[YallmoError, Chunk[Message]] =
    head.fold[IO[YallmoError, Chunk[Message]]](ZIO.succeed(Chunk.empty)) { messageId =>
      store.get(messageId).flatMap {
        case Some(DecodedArtifact.Msg(stored)) =>
          messagesFrom(stored.value.parentId).map(_ :+ Message(stored.id, stored.value, stored.inference))
        case None =>
          ZIO.fail(
            YallmoError.StorageFailure(
              s"session refers to missing message $messageId",
              new java.util.NoSuchElementException(MessageId.value(messageId))
            )
          )
      }
    }

  private def messageCount(head: Option[MessageId]): IO[YallmoError, Long] =
    messagesFrom(head).map(_.size.toLong)

  private def validateAgentIds(id: SessionId, agentIds: Seq[AgentId]): IO[YallmoError, Unit] =
    agentIds.headOption match
      case None    => ZIO.fail(YallmoError.EmptyAgentIds(id))
      case Some(_) =>
        agentIds
          .groupBy(identity)
          .collectFirst { case (agentId, values) if values.size > 1 => agentId }
          .fold[IO[YallmoError, Unit]](ZIO.unit)(agentId => ZIO.fail(YallmoError.DuplicateAgentId(id, agentId)))
}

private[orchestration] object StorageFS {
  def open(root: Path): IO[YallmoError, StorageFS] =
    for {
      lock <- Semaphore.make(1)
      uploads <- BlobOpsUtils.registry
      store <- StorageStore.open(root)
      _ <- StorageFiles.ensureDirectories(root)
      _ <- ZIO
        .attemptBlocking(Files.createDirectories(root.resolve("blobs")))
        .mapError(error => YallmoError.StorageFailure("create blob directory", error))
    } yield StorageFS(root, store, lock, uploads)
}
