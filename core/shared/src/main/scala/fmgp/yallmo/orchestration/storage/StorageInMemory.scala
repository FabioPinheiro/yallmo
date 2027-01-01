package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.*
import java.time.Instant
import zio.*

/** Process-local [[Storage]] implementation for callers that do not need durable filesystem state.
  *
  * A short publication gate keeps session commits and their message indexes consistent for readers.
  */
private[orchestration] final class StorageInMemory private (
    sessions: Ref[StorageInMemory.SessionInventory],
    standalone: Ref[StorageInMemory.MessageInventory],
    blobs: Ref[Map[BlobId, Blob]],
    uploads: BlobOpsUtils.Registry,
    publication: Semaphore
) extends Storage {
  override def readBlob(blobId: BlobId, awaitTimeout: Duration = Duration.Zero): IO[YallmoError, Blob] =
    BlobOpsUtils.read(this, uploads, blobId, awaitTimeout)

  override def beginBlobUpload(blobId: BlobId, totalBytes: Long): IO[YallmoError, BlobUploader] =
    BlobOpsUtils.begin(this, uploads, blobId, totalBytes)

  override def getMessage(id: MessageId): IO[YallmoError, Option[Message]] =
    publication.withPermit(standalone.get.map(_.byId.get(id)))

  override def listMessages: IO[YallmoError, Chunk[Message]] =
    publication.withPermit(standalone.get).map { inventory =>
      Chunk
        .fromIterable(inventory.byId.values)
        .sortBy(message => (message.timestamp.getEpochSecond, message.timestamp.getNano, MessageId.value(message.id)))
    }

  override def pageMessages(before: Option[(Instant, MessageId)], limit: Int): IO[YallmoError, Chunk[Message]] =
    publication.withPermit(standalone.get).map(_.pages.page(before, limit))

  override def pageChildren(
      parent: MessageId,
      before: Option[(Instant, MessageId)],
      limit: Int
  ): IO[YallmoError, Chunk[Message]] =
    publication.withPermit(standalone.get).map(_.pages.pageChildren(parent, before, limit))

  override def childCounts(ids: Chunk[MessageId]): IO[YallmoError, Chunk[Int]] =
    publication.withPermit(standalone.get).map(_.pages.childCounts(ids))

  override def sessionHeads(
      ids: Chunk[MessageId],
      perHead: Int
  ): IO[YallmoError, Chunk[Chunk[(SessionId, Option[String])]]] =
    publication.withPermit(sessions.get).map(_.heads.lookup(ids, perHead))

  override def pageSessionPointers(after: Option[SessionId], limit: Int): IO[YallmoError, Chunk[SessionPointer]] =
    publication.withPermit(sessions.get).map(_.heads.page(after, limit))

  override def putMessage(message: Message): IO[YallmoError, Message] = publication.withPermit {
    for {
      _ <- ZIO
        .fail(YallmoError.InvalidMessage("Message id does not match data"))
        .unless(message.id == MessageId.from(message.data))
      // Messages are append-only: a validated parent cannot disappear while publishing this child.
      inventory <- standalone.get
      _ <- ZIO
        .fail(YallmoError.InvalidMessage("Message parent is missing"))
        .unless(message.parentId.forall(inventory.byId.contains))
      canonical = inventory.byId.getOrElse(message.id, message)
      _ <- ZIO.fail(YallmoError.InvalidMessage("Conflicting message id")).when(canonical.data != message.data)
      _ <- InferenceMetadata.logUnstored(message.inference.filterNot(canonical.inference.contains))
      _ <- standalone.set(inventory.insert(canonical))
    } yield canonical
  }

  override def listBlobIds: IO[YallmoError, Chunk[BlobId]] =
    blobs.get.map(values => Chunk.fromIterable(values.keys.toList.sortBy(_.value)))

  override def listSessions: IO[YallmoError, Chunk[SessionSummary]] =
    publication.withPermit(sessions.get).map { inventory =>
      Chunk.fromIterable(
        inventory.byId.values.toList
          .sortBy(_.id.value)
          .map(session =>
            SessionSummary(session.id, session.messages.size, session.agentIds, session.meta, session.info)
          )
      )
    }

  override def createSession(id: SessionId, agentIds: Seq[AgentId]): IO[YallmoError, Session] =
    createSession(id, agentIds, None)

  override def createSession(
      id: SessionId,
      agentIds: Seq[AgentId],
      info: Option[SessionInfo]
  ): IO[YallmoError, Session] =
    for {
      _ <- ZIO.fromEither(validateAgentIds(id, agentIds))
      now <- Clock.instant
      saved <- sessions
        .modify { current =>
          val result = for {
            _ <- Either.cond(!current.byId.contains(id), (), YallmoError.SessionAlreadyExists(id))
            _ <- info.flatMap(_.parentSessionId) match {
              case Some(parent) if parent == id =>
                Left(YallmoError.InvalidSessionInfo(id, "a session cannot be its own parent"))
              case Some(parent) if !current.byId.contains(parent) => Left(YallmoError.SessionNotFound(parent))
              case _                                              => Right(())
            }
          } yield {
            val ref = SessionRecords.created(agentIds, info, now)
            Session(id, ref.agentIds, Seq.empty, ref.meta, ref.info)
          }
          (result, result.fold(_ => current, current.updated))
        }
        .flatMap(ZIO.fromEither)
    } yield saved

  override def updateSessionInfo(
      id: SessionId,
      expectedRevision: Long,
      info: Option[SessionInfo]
  ): IO[YallmoError, Session] =
    Clock.instant.flatMap(now => updateRecord(id)(SessionRecords.updateInfo(id, _, expectedRevision, info, now)))

  override def setSessionArchived(id: SessionId, expectedRevision: Long, archived: Boolean): IO[YallmoError, Session] =
    Clock.instant.flatMap(now => updateRecord(id)(SessionRecords.setArchived(id, _, expectedRevision, archived, now)))

  private def updateRecord(
      id: SessionId
  )(change: SessionRef => Either[YallmoError, SessionRef]): IO[YallmoError, Session] =
    sessions
      .modify { current =>
        val result = current.byId.get(id).toRight(YallmoError.SessionNotFound(id)).flatMap { session =>
          change(session.ref).map(ref => session.copy(meta = ref.meta, info = ref.info))
        }
        (result, result.fold(_ => current, current.updated))
      }
      .flatMap(ZIO.fromEither)

  override def loadSession(id: SessionId): IO[YallmoError, Session] =
    publication
      .withPermit(sessions.get)
      .flatMap(inventory => ZIO.fromOption(inventory.byId.get(id)).orElseFail(YallmoError.SessionNotFound(id)))

  override def addSessionAgent(id: SessionId, agentId: AgentId): IO[YallmoError, Session] =
    sessions
      .modify { current =>
        current.byId.get(id) match {
          case None          => (Left(YallmoError.SessionNotFound(id)), current)
          case Some(session) =>
            val updated = if session.agentIds.contains(agentId) then session
            else session.copy(agentIds = session.agentIds :+ agentId)
            (Right(updated), current.updated(updated))
        }
      }
      .flatMap(ZIO.fromEither)

  override def putMessagesAndUpdateSession(
      id: SessionId,
      expectedHead: Option[MessageId],
      messages: Seq[Message]
  ): IO[YallmoError, Session] =
    publication.withPermit(
      (standalone.get.flatMap { inventory =>
        sessions
          .modify { current =>
            current.byId.get(id).toRight(YallmoError.SessionNotFound(id)).flatMap { session =>
              StoreageUtils
                .validateMessageBatch(id, expectedHead, session.messages.lastOption.map(_.id), messages)
                .map { _ =>
                  session.copy(messages = session.messages ++ messages.map(m => inventory.byId.getOrElse(m.id, m)))
                }
            } match
              case Left(error)    => (Left(error), current)
              case Right(updated) => (Right(updated), current.updated(updated))
          }
          .flatMap(ZIO.fromEither)
          .tap(_ => standalone.set(messages.foldLeft(inventory)(_.insert(_))))
      }).uninterruptible
    )

  override def compareAndSetSessionHead(
      id: SessionId,
      expectedHead: Option[MessageId],
      newHead: Option[MessageId]
  ): IO[YallmoError, Session] =
    for {
      _ <- loadSession(id)
      // Appends already retain every message independently of the session head.
      inventory <- publication.withPermit(standalone.get)
      chain <- StoreageUtils.ancestry(inventory.byId, newHead)
      saved <- sessions
        .modify { current =>
          current.byId.get(id).toRight(YallmoError.SessionNotFound(id)).flatMap { session =>
            val actual = session.messages.lastOption.map(_.id)
            if actual != expectedHead then Left(YallmoError.SessionHeadConflict(id, expectedHead, actual))
            else Right(session.copy(messages = chain))
          } match {
            case Left(error)    => (Left(error), current)
            case Right(updated) => (Right(updated), current.updated(updated))
          }
        }
        .flatMap(ZIO.fromEither)
    } yield saved

  override def putBlob(blob: Blob): IO[YallmoError, Unit] =
    blobs
      .modify { current =>
        if current.contains(blob.id) then (false, current)
        else (true, current.updated(blob.id, blob))
      }
      .flatMap(inserted => ZIO.fail(YallmoError.BlobAlreadyExists(blob.id)).unless(inserted).unit)

  override def getBlob(blobId: BlobId): IO[YallmoError, Blob] =
    blobs.get.flatMap(current => ZIO.fromOption(current.get(blobId)).orElseFail(YallmoError.BlobMissing(blobId)))

  override def fork(at: MessageId, target: SessionId): IO[YallmoError, Session] =
    publication.withPermit {
      for {
        exists <- sessions.get.map(_.byId.contains(target))
        _ <- ZIO.fail(YallmoError.SessionAlreadyExists(target)).when(exists)
        inventory <- standalone.get
        messages <- StoreageUtils.ancestry(inventory.byId, Some(at))
        now <- Clock.instant
        forked = SessionRecords.fork(target, messages, now)
        saved <- sessions
          .modify { current =>
            if current.byId.contains(target) then (Left(YallmoError.SessionAlreadyExists(target)), current)
            else (Right(forked), current.updated(forked))
          }
          .flatMap(ZIO.fromEither)
      } yield saved
    }

  private def validateAgentIds(id: SessionId, agentIds: Seq[AgentId]): Either[YallmoError, Unit] =
    agentIds.headOption match
      case None    => Left(YallmoError.EmptyAgentIds(id))
      case Some(_) =>
        agentIds
          .groupBy(identity)
          .collectFirst { case (agentId, values) if values.size > 1 => agentId }
          .fold[Either[YallmoError, Unit]](Right(()))(agentId => Left(YallmoError.DuplicateAgentId(id, agentId)))
}

object StorageInMemory {
  private final case class SessionInventory(byId: Map[SessionId, Session], heads: SessionHeadIndex) {
    def updated(session: Session): SessionInventory =
      SessionInventory(
        byId.updated(session.id, session),
        heads.updated(session.id, byId.get(session.id).map(_.ref), session.ref)
      )
  }

  private final case class MessageInventory(byId: Map[MessageId, Message], pages: MessagePageIndex) {
    def insert(message: Message): MessageInventory =
      if byId.contains(message.id) then this
      else MessageInventory(byId.updated(message.id, message), pages.updated(message))
  }

  def make: UIO[StorageInMemory] = for {
    sessions <- Ref.make(SessionInventory(Map.empty, SessionHeadIndex.empty))
    standalone <- Ref.make(MessageInventory(Map.empty, MessagePageIndex.empty))
    blobs <- Ref.make(Map.empty[BlobId, Blob])
    uploads <- BlobOpsUtils.registry
    publication <- Semaphore.make(1)
  } yield new StorageInMemory(sessions, standalone, blobs, uploads, publication)
}
