package fmgp.yallmo.orchestration

import fmgp.yallmo.model.{AgentId, Blob, BlobId, Message, MessageId, YallmoError}
import java.time.Instant
import scala.annotation.unused
import zio.{Chunk, IO, ZIO}

/** Lightweight session inventory, including optional descriptions and audit dates without loading history. */
final case class SessionSummary(
    id: SessionId,
    messageCount: Long,
    agentIds: Seq[AgentId],
    meta: Option[SessionMetadata] = None,
    info: Option[SessionInfo] = None
)

final case class SessionPointer(id: SessionId, head: Option[MessageId], title: Option[String], archived: Boolean)

/** Storage for immutable messages, conversation sessions and binary blobs.
  *
  * Storage records session membership as agent IDs only; it neither resolves nor executes agents. Application code must
  * access storage through [[Orchestrator]], which validates those IDs against its registered agents.
  */
private[orchestration] trait Storage extends BlobOps {
  def getMessage(id: MessageId): IO[YallmoError, Option[Message]]

  def listMessages: IO[YallmoError, Chunk[Message]]

  /** Up to `limit` persisted messages, including detached messages, newest first by timestamp and then ID (both
    * descending). `before` is an exclusive timestamp/ID boundary, whether or not that key exists.
    */
  def pageMessages(@unused before: Option[(Instant, MessageId)], @unused limit: Int): IO[YallmoError, Chunk[Message]] =
    ZIO.fail(
      YallmoError.StorageFailure("Message paging is not supported", new UnsupportedOperationException("pageMessages"))
    )

  /** Persisted direct children, including detached messages, with the same ordering and cursor as [[pageMessages]]. */
  def pageChildren(
      @unused parent: MessageId,
      @unused before: Option[(Instant, MessageId)],
      @unused limit: Int
  ): IO[YallmoError, Chunk[Message]] =
    ZIO.fail(
      YallmoError.StorageFailure("Child paging is not supported", new UnsupportedOperationException("pageChildren"))
    )

  /** Counts persisted direct children for each ID in input order. Missing IDs have zero children. */
  def childCounts(@unused ids: Chunk[MessageId]): IO[YallmoError, Chunk[Int]] =
    ZIO.fail(
      YallmoError.StorageFailure("Child counts are not supported", new UnsupportedOperationException("childCounts"))
    )

  /** Up to `perHead` session IDs and titles per message ID in input order. Each group is sorted by session ID. */
  def sessionHeads(
      @unused ids: Chunk[MessageId],
      @unused perHead: Int
  ): IO[YallmoError, Chunk[Chunk[(SessionId, Option[String])]]] =
    ZIO.fail(
      YallmoError.StorageFailure("Session heads are not supported", new UnsupportedOperationException("sessionHeads"))
    )

  /** Up to `limit` pointers, including empty and archived sessions, ascending by session ID. `after` is an exclusive
    * boundary, even if the ID does not exist.
    */
  def pageSessionPointers(@unused after: Option[SessionId], @unused limit: Int): IO[YallmoError, Chunk[SessionPointer]] =
    ZIO.fail(
      YallmoError.StorageFailure(
        "Session pointer paging is not supported",
        new UnsupportedOperationException("pageSessionPointers")
      )
    )

  /** Stores an immutable, content-addressed message without creating or advancing a session. Identical writes are
    * idempotent; the content address and any parent reference must be valid. The first stored outer envelope wins:
    * replaying content without inference (or with different inference) must not overwrite previously stored metadata.
    */
  def putMessage(message: Message): IO[YallmoError, Message]

  def listBlobIds: IO[YallmoError, Chunk[BlobId]]

  def listSessions: IO[YallmoError, Chunk[SessionSummary]]

  def createSession(id: SessionId, agentIds: Seq[AgentId]): IO[YallmoError, Session]

  /** Creates a session with optional descriptive info. Storage assigns metadata and validates any parent exists. */
  def createSession(id: SessionId, agentIds: Seq[AgentId], info: Option[SessionInfo]): IO[YallmoError, Session]

  /** Revision-checked whole-info replacement. None preserves existing info; Some replaces all fields. Parent lineage
    * cannot change. Legacy records start at revision 0; no-op updates do not advance it. Storage owns all timestamps.
    */
  def updateSessionInfo(id: SessionId, expectedRevision: Long, info: Option[SessionInfo]): IO[YallmoError, Session]

  /** Revision-checked organizational archive flag, independent of execution and the message head. Repeated archive
    * retains its original timestamp; unarchive clears it. Stale revisions fail even when the requested change is a
    * no-op.
    */
  def setSessionArchived(id: SessionId, expectedRevision: Long, archived: Boolean): IO[YallmoError, Session]

  def loadSession(id: SessionId): IO[YallmoError, Session]

  /** Registers another author without changing existing messages. Resolution belongs to the orchestrator. */
  def addSessionAgent(id: SessionId, agentId: AgentId): IO[YallmoError, Session]

  /** Stores a complete, preconstructed chain and advances the session only if its head equals `expectedHead`. Hashes
    * and the entire chain are validated before writing; stale heads fail without writes. Authors may differ within a
    * batch: author resolution and membership checks belong to the orchestrator. Concurrent participant additions are
    * retained. Implementations serialize publication, but need not provide rollback or crash recovery.
    */
  def putMessagesAndUpdateSession(
      id: SessionId,
      expectedHead: Option[MessageId],
      messages: Seq[Message]
  ): IO[YallmoError, Session]

  /** Replaces only an existing session pointer with validated, already stored ancestry. Atomic with session mutations;
    * retains latest participants. Never retries against a newly observed competing head.
    *
    * TODO RENAME to only setSessionHead
    */
  def compareAndSetSessionHead(
      id: SessionId,
      expectedHead: Option[MessageId], // option condition
      newHead: Option[MessageId]
  ): IO[YallmoError, Session]

  /** Stores a full blob independently of session/message appends. No producer or stream API. */
  def putBlob(blob: Blob): IO[YallmoError, Unit]

  def getBlob(blobId: BlobId): IO[YallmoError, Blob]

  /** Creates a new session sharing the complete stored ancestry ending at `at`, inclusively.
    *
    * The message need not belong to any session. Existing messages and sessions are unchanged; no source-session head
    * is checked. The target becomes visible with its selected history in one step. Its participants are the distinct
    * message authors in ancestry order. It starts fresh audit metadata with no descriptive info or inferred parent
    * session, since immutable history can be shared by multiple sessions.
    *
    * An existing target fails with SessionAlreadyExists. Missing or invalid ancestry fails with InvalidMessage. These
    * validation failures do not create the target. This operation creates a session; retrying execution in an existing
    * session is a separate concern.
    *
    * @param at
    *   stored message that becomes the new session's head; all of its ancestors are included without rewriting them
    * @param target
    *   unused identifier for the new session
    */
  def fork(at: MessageId, target: SessionId): IO[YallmoError, Session]

}
