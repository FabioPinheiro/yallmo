package fmgp.yallmo.webharness

import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import scala.collection.mutable
import zio.*

/** An event-fed, read-through cache of confirmed immutable public messages. One instance belongs to the signed-in
  * application, not a route. Headers and complete messages use the same snapshot type in private indexes; pending
  * observations and partial content are never promoted to complete cached messages. Session membership and graph
  * selection remain separate concerns.
  */
private[webharness] trait MessageRepository {
  import MessageRepository.*

  def getHeader(id: MessageId): UIO[Option[MessageSnapshot]]
  def cached(id: MessageId): UIO[Option[MessageSnapshot]]
  def knownIds: UIO[Chunk[MessageId]]
  def revision: UIO[Long]

  /** Merge confirmed messages from the current source context; conflicting identities reject the whole batch. */
  def remember(batch: Chunk[MessageSnapshot]): IO[Error, Unit]

  /** Admit a validated page only while its connection version and requesting route are current. */
  def rememberPage(version: Long, batch: Chunk[MessageSnapshot], active: () => Boolean): IO[Error, Unit]

  /** Return a cached message or share a store-owned RPC read. Different IDs load sequentially. Interrupting one caller
    * does not cancel other callers' shared work; failures are not cached and may be explicitly retried.
    */
  def get(id: MessageId): IO[Error, MessageSnapshot]

  /** Subscribe before reading revision and initial values. Ignore notifications at/below that baseline; a revision gap
    * requires rereading relevant entries. This bounded, ID-only sliding feed is not a replay log.
    */
  def subscribe: ZIO[Scope, Nothing, Dequeue[Change]]

  /** Retire pending loads and clear the local cache, without deleting anything on the server. */
  def clear: UIO[Unit]
}

private[webharness] object MessageRepository {
  enum Error {
    case NotFound(id: MessageId)
    case ReadFailed(message: String)
    case ConflictingMessage(id: MessageId)
    case UnexpectedMessage(expected: MessageId, received: MessageId)
    case Busy
    case Invalidated
    case Closed
  }

  /** A batch observed on one RPC connection generation. An empty batch can signal a context change. */
  final case class Observation(version: Long, messages: Chunk[MessageSnapshot])

  trait Source {

    /** Local context token, not a network request. It must change whenever cached data must no longer be reused. */
    def version: UIO[Long]
    def get(id: MessageId): IO[Error, MessageSnapshot]
    def observe: ZIO[Scope, Nothing, Dequeue[Observation]]
  }

  final case class Change(revision: Long, messageIds: Chunk[MessageId], cleared: Boolean = false)
  private val MaxPendingLoads = 128
  private final case class Pending(result: Promise[Error, MessageSnapshot])

  val live: ZLayer[Source, Nothing, MessageRepository] = ZLayer.scoped {
    for {
      source <- ZIO.service[Source]
      repository <- make(source)
    } yield repository
  }

  def make(source: Source): ZIO[Scope, Nothing, MessageRepository] =
    for {
      scope <- ZIO.scope
      lock <- Semaphore.make(1)
      reads <- Semaphore.make(1)
      changes <- Hub.sliding[Change](64)
      version <- source.version
      observed <- source.observe
      repository <- ZIO.succeed(new Live(source, scope, lock, reads, changes, version))
      _ <- ZIO.addFinalizer(repository.close)
      _ <- observed.take.flatMap(repository.observe).forever.interruptible.forkIn(scope)
    } yield repository

  private final class Live(
      source: Source,
      scope: Scope,
      lock: Semaphore,
      reads: Semaphore,
      changes: Hub[Change],
      initialVersion: Long
  ) extends MessageRepository {
    // All access, including lookup and context checks, is serialized by lock. Mutable collections never escape.
    private val headersById = mutable.HashMap.empty[MessageId, MessageSnapshot]
    private val messagesById = mutable.HashMap.empty[MessageId, MessageSnapshot]
    private val pending = mutable.HashMap.empty[MessageId, Pending]
    private var currentRevision = 0L
    private var currentVersion = initialVersion
    private var closed = false

    private def synchronize: UIO[Unit] = (for {
      version <- source.version
      _ <- ZIO.when(!closed && version != currentVersion) {
        currentVersion = version
        retire(Error.Invalidated)
      }
    } yield ()).uninterruptible

    def getHeader(id: MessageId): UIO[Option[MessageSnapshot]] =
      lock.withPermit(synchronize *> ZIO.succeed(headersById.get(id)))
    def cached(id: MessageId): UIO[Option[MessageSnapshot]] =
      lock.withPermit(synchronize *> ZIO.succeed(messagesById.get(id)))
    def knownIds: UIO[Chunk[MessageId]] =
      lock.withPermit(synchronize *> ZIO.succeed(Chunk.fromIterable(headersById.keys)))
    def revision: UIO[Long] = lock.withPermit(synchronize *> ZIO.succeed(currentRevision))
    def subscribe: ZIO[Scope, Nothing, Dequeue[Change]] = changes.subscribe

    private def ensureOpen: IO[Error, Unit] = ZIO.fail(Error.Closed).when(closed).unit

    private def publish(ids: Chunk[MessageId], cleared: Boolean = false): UIO[Unit] =
      ZIO
        .when(cleared || ids.nonEmpty) {
          currentRevision += 1
          changes.publish(Change(currentRevision, ids, cleared)).unit
        }
        .unit

    // Keep admission, validation and commit in one synchronous step with lock held.
    private def merge(batch: Chunk[MessageSnapshot], admitted: => Boolean = true): IO[Error, Unit] =
      for {
        added <- ZIO.fromEither {
          if !admitted then Left(Error.Invalidated)
          else if closed then Left(Error.Closed)
          else {
            val seen = mutable.HashMap.empty[MessageId, MessageSnapshot]
            val validation = batch.foldLeft[Either[Error, Unit]](Right(())) { (result, value) =>
              result.flatMap { _ =>
                val previous = seen.get(value.id).orElse(messagesById.get(value.id)).orElse(headersById.get(value.id))
                if previous.exists(p =>
                    p.copy(content = None) != value.copy(content = None) ||
                      (p.content.nonEmpty && value.content.nonEmpty && p.content != value.content)
                  )
                then Left(Error.ConflictingMessage(value.id))
                else {
                  seen.update(value.id, if value.content.isEmpty then previous.getOrElse(value) else value)
                  Right(())
                }
              }
            }
            validation.map { _ =>
              batch
                .distinctBy(_.id)
                .map(value => seen(value.id))
                .filter { value =>
                  val changed =
                    !headersById.contains(value.id) || (value.content.nonEmpty && !messagesById.contains(value.id))
                  headersById.update(value.id, value.copy(content = None))
                  if value.content.nonEmpty then messagesById.update(value.id, value)
                  changed
                }
                .map(_.id)
            }
          }
        }
        _ <- publish(added)
        _ <- ZIO.foreachDiscard(batch.filter(_.content.nonEmpty)) { value =>
          ZIO.succeed(pending.remove(value.id)).flatMap(entry => ZIO.foreachDiscard(entry)(_.result.succeed(value)))
        }
      } yield ()

    def remember(batch: Chunk[MessageSnapshot]): IO[Error, Unit] =
      lock.withPermit(synchronize *> merge(batch)).uninterruptible

    def rememberPage(version: Long, batch: Chunk[MessageSnapshot], active: () => Boolean): IO[Error, Unit] =
      lock.withPermit(synchronize *> merge(batch, version == currentVersion && active())).uninterruptible

    def observe(value: Observation): UIO[Unit] =
      lock
        .withPermit {
          synchronize *> ZIO.when(!closed && value.version == currentVersion)(merge(value.messages))
        }
        .catchAll {
          case Error.ConflictingMessage(id) =>
            ZIO.logWarning(s"Rejected conflicting RPC message ${MessageId.value(id)}")
          case _ => ZIO.unit
        }
        .unit
        .uninterruptible

    def get(id: MessageId): IO[Error, MessageSnapshot] = ZIO.uninterruptibleMask { restore =>
      for {
        promise <- Promise.make[Error, MessageSnapshot]
        admission <- lock.withPermit {
          for {
            _ <- synchronize
            _ <- ensureOpen
            value <- ZIO.suspendSucceed {
              messagesById.get(id) match {
                case Some(message) => ZIO.succeed(Left(message))
                case None          =>
                  pending.get(id) match {
                    case Some(entry)                             => ZIO.succeed(Right((entry, false)))
                    case None if pending.size >= MaxPendingLoads => ZIO.fail(Error.Busy)
                    case None                                    =>
                      val entry = Pending(promise)
                      pending.update(id, entry)
                      ZIO.succeed(Right((entry, true)))
                  }
              }
            }
          } yield value
        }
        value <- admission match {
          case Left(message)         => ZIO.succeed(message)
          case Right((entry, owner)) =>
            for {
              _ <- ZIO.when(owner)(fetch(id, entry).interruptible.forkIn(scope))
              message <- restore(entry.result.await)
            } yield message
        }
      } yield value
    }

    private def fetch(id: MessageId, entry: Pending): UIO[Unit] = ZIO.uninterruptibleMask { restore =>
      val read = reads.withPermit(source.get(id)).flatMap { value =>
        ZIO.fail(Error.UnexpectedMessage(id, value.id)).unless(value.id == id) *>
          ZIO.fail(Error.ReadFailed("Incomplete message body")).when(value.content.isEmpty).as(value)
      }
      for {
        outcome <- restore(read.raceFirst(entry.result.await)).exit
        _ <- lock.withPermit {
          synchronize *> ZIO.suspendSucceed {
            if !pending.get(id).contains(entry) then ZIO.unit
            else
              outcome match {
                case Exit.Success(value) =>
                  merge(Chunk(value)).exit.flatMap {
                    case Exit.Success(_)     => ZIO.unit
                    case Exit.Failure(cause) => ZIO.succeed(pending.remove(id)) *> entry.result.failCause(cause).unit
                  }
                case failure => ZIO.succeed(pending.remove(id)) *> entry.result.done(failure).unit
              }
          }
        }
      } yield ()
    }

    private def retire(error: Error): UIO[Unit] =
      for {
        entries <- ZIO.succeed {
          val entries = pending.values.toList
          pending.clear()
          messagesById.clear()
          headersById.clear()
          entries
        }
        _ <- ZIO.foreachDiscard(entries)(_.result.fail(error))
        _ <- publish(Chunk.empty, cleared = true)
      } yield ()

    def clear: UIO[Unit] = lock.withPermit(ZIO.unless(closed)(retire(Error.Invalidated)).unit).uninterruptible

    def close: UIO[Unit] = lock.withPermit {
      ZIO
        .unless(closed) {
          closed = true
          retire(Error.Closed) *> changes.shutdown
        }
        .unit
    }.uninterruptible
  }
}
