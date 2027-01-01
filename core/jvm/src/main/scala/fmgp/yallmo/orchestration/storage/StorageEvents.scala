package fmgp.yallmo.orchestration.storage

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.*
import java.time.Instant
import zio.*

/** All orchestration mutation paths share this decoration, including CAS and acknowledgement recovery. */
private[orchestration] final class StorageEvents(base: Storage, updates: OrchestrationEvents) extends Storage {
  private val RecoveryTimeout = 2.seconds
  private def dispatch[A](
      messages: Seq[Message],
      sessionId: Option[SessionId],
      successSessions: A => Chunk[Session],
      previousAncestry: Option[Seq[Message]] = None
  )(storage: IO[YallmoError, A]): IO[YallmoError, A] =
    ZIO.uninterruptibleMask { restore =>
      for {
        context <- updates.executionOrigin.get
        origin = sessionId.fold(context)(id => Some(context.filter(_.sessionId == id).getOrElse(EventOrigin(id))))
        observation <- updates.begin(messages, origin)
        // Intentionally parallel: pending live delivery is not persistence. Replace zipPar with zip to sequence
        // these handlers; keep the Exit/terminal reconciliation, including failures and interruption.
        delivery <- restore(storage.exit.zipPar(updates.pending(observation, origin))).exit
        exit: Exit[YallmoError, A] = delivery match {
          case Exit.Success(value) => value
          case Exit.Failure(cause) => Exit.failCause(cause)
        }
        // Recovery is read-only and bounded. Cancellation must not wait for another storage read or imply rollback.
        recovery <- (exit match {
          case Exit.Success(value)     => ZIO.succeed(Some((true, successSessions(value))))
          case _ if exit.isInterrupted => ZIO.succeed(None)
          case Exit.Failure(_)         =>
            (for {
              sessions <- ZIO.foreach(sessionId)(base.loadSession(_))
              saved <-
                if messages.nonEmpty then base.listMessages.map(inventory => messages.forall(inventory.contains))
                else ZIO.succeed(sessionId.nonEmpty)
            } yield (saved, Chunk.fromIterable(sessions))).interruptible.timeout(RecoveryTimeout).orElseSucceed(None)
        }).exit
        canonical = recovery.toEither.toOption.flatten
        _ <- updates.complete(
          observation,
          canonical.exists(_._1),
          canonical.fold(Chunk.empty[Session])(_._2),
          origin,
          // Compute once per mutation, not once per subscriber. No subscription-lifetime seen-ID cache.
          previousAncestry.fold(Map.empty[SessionId, Seq[EventMessage]]) { previous =>
            val known = previous.iterator.map(_.id).toSet
            canonical
              .fold(Chunk.empty[Session])(_._2)
              .map { session =>
                session.id -> session.messages.filterNot(m => known.contains(m.id)).map(EventMessage.from)
              }
              .toMap
          }
        )
        result <- exit
      } yield result
    }

  private def session(id: SessionId)(effect: IO[YallmoError, Session]): IO[YallmoError, Session] =
    updates.mutationGate.withPermit(dispatch[Session](Chunk.empty, Some(id), saved => Chunk(saved))(effect))

  override def getMessage(id: MessageId) = base.getMessage(id)
  override def listMessages = base.listMessages
  override def pageMessages(before: Option[(Instant, MessageId)], limit: Int): IO[YallmoError, Chunk[Message]] =
    base.pageMessages(before, limit)
  override def pageChildren(
      parent: MessageId,
      before: Option[(Instant, MessageId)],
      limit: Int
  ): IO[YallmoError, Chunk[Message]] =
    base.pageChildren(parent, before, limit)
  override def childCounts(ids: Chunk[MessageId]): IO[YallmoError, Chunk[Int]] = base.childCounts(ids)
  override def sessionHeads(
      ids: Chunk[MessageId],
      perHead: Int
  ): IO[YallmoError, Chunk[Chunk[(SessionId, Option[String])]]] =
    base.sessionHeads(ids, perHead)
  override def pageSessionPointers(after: Option[SessionId], limit: Int): IO[YallmoError, Chunk[SessionPointer]] =
    base.pageSessionPointers(after, limit)
  override def listBlobIds = base.listBlobIds
  override def listSessions = base.listSessions
  override def loadSession(id: SessionId) = base.loadSession(id)

  // Metadata is outside the content address; replay observations must retain the first stored envelope too.
  private def canonicalMessage(message: Message, inventory: Seq[Message]): Message =
    inventory.find(stored => stored.id == message.id && stored.data == message.data).getOrElse(message)

  override def putMessage(message: Message): IO[YallmoError, Message] =
    for {
      inventory <- base.listMessages
      _ <- ZIO
        .fail(YallmoError.InvalidMessage("Invalid immutable message"))
        .unless(
          message.id == MessageId.from(message.data) && message.parentId.forall(id => inventory.exists(_.id == id)) &&
            !inventory.exists(stored => stored.id == message.id && stored.data != message.data)
        )
      canonical = canonicalMessage(message, inventory)
      saved <- dispatch[Message](Chunk(canonical), None, _ => Chunk.empty)(base.putMessage(message))
    } yield saved

  override def createSession(id: SessionId, agentIds: Seq[AgentId]) = session(id)(base.createSession(id, agentIds))
  override def createSession(id: SessionId, agentIds: Seq[AgentId], info: Option[SessionInfo]) =
    session(id)(base.createSession(id, agentIds, info))
  override def updateSessionInfo(id: SessionId, expectedRevision: Long, info: Option[SessionInfo]) =
    session(id)(base.updateSessionInfo(id, expectedRevision, info))
  override def setSessionArchived(id: SessionId, expectedRevision: Long, archived: Boolean) =
    session(id)(base.setSessionArchived(id, expectedRevision, archived))
  override def addSessionAgent(id: SessionId, agentId: AgentId) = updates.mutationGate.withPermit {
    for {
      previous <- base.loadSession(id)
      // Keep backend validation/errors, but an already-enrolled participant is not a new observation.
      saved <-
        if previous.agentIds.contains(agentId) then base.addSessionAgent(id, agentId)
        else dispatch[Session](Chunk.empty, Some(id), saved => Chunk(saved))(base.addSessionAgent(id, agentId))
    } yield saved
  }
  override def compareAndSetSessionHead(id: SessionId, expectedHead: Option[MessageId], newHead: Option[MessageId]) =
    updates.mutationGate.withPermit {
      for {
        previous <- base.loadSession(id)
        saved <- dispatch[Session](Chunk.empty, Some(id), saved => Chunk(saved), Some(previous.messages))(
          base.compareAndSetSessionHead(id, expectedHead, newHead)
        )
      } yield saved
    }
  override def fork(at: MessageId, target: SessionId) = updates.mutationGate.withPermit {
    dispatch[Session](Chunk.empty, Some(target), saved => Chunk(saved), Some(Seq.empty))(base.fork(at, target))
  }

  override def putMessagesAndUpdateSession(
      id: SessionId,
      expectedHead: Option[MessageId],
      messages: Seq[Message]
  ): IO[YallmoError, Session] = updates.mutationGate.withPermit {
    for {
      previous <- base.loadSession(id)
      _ <- ZIO.fromEither(
        StoreageUtils.validateMessageBatch(id, expectedHead, previous.messages.lastOption.map(_.id), messages)
      )
      inventory <- base.listMessages
      canonical = messages.map(message => canonicalMessage(message, inventory))
      saved <- dispatch[Session](canonical, Some(id), saved => Chunk(saved), Some(previous.messages))(
        base.putMessagesAndUpdateSession(id, expectedHead, messages)
      )
    } yield saved
  }

  override def putBlob(blob: Blob) = base.putBlob(blob)
  override def getBlob(blobId: BlobId) = base.getBlob(blobId)
  override def readBlob(blobId: BlobId, awaitTimeout: Duration = Duration.Zero) = base.readBlob(blobId, awaitTimeout)
  override def beginBlobUpload(blobId: BlobId, totalBytes: Long) = base.beginBlobUpload(blobId, totalBytes)
}
