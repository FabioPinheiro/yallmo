package fmgp.yallmo.orchestration

import fmgp.yallmo.model.*
import fmgp.yallmo.model.MessagePayload.Directive
import fmgp.yallmo.tool.{BloodCodeOutput, FileEdited}
import fmgp.yallmo.tool.scalamode.execution.ScalaExecutor
import fmgp.yallmo.model.llm.{AgentTurnRequest, AgentTurnResponse}
import fmgp.yallmo.orchestration.storage.{StorageFS, StorageEvents, StorageInMemory, StoreageUtils}
import java.nio.file.Path
import java.time.Instant
import zio.*

/** Default [[Orchestrator]] implementation backed by an internal [[Storage]]. */
final class OrchestratorLive[-R] private[orchestration] (
    val storage: Storage,
    val catalog: AgentCatalog[R],
    val events: OrchestrationEvents
) extends Orchestrator[R] {

  override def getAgent(id: AgentId): IO[YallmoError, Agent[R]] =
    catalog.getAgent(id)

  def listAgentIds: IO[YallmoError, Chunk[AgentId]] =
    catalog.listAgentIds

  override def getMessage(id: MessageId): IO[YallmoError, Option[Message]] =
    storage.getMessage(id).mapError(YallmoError.StorageFailed.apply)

  def listMessages: IO[YallmoError, Chunk[Message]] =
    storage.listMessages.mapError(YallmoError.StorageFailed.apply)

  def pageMessages(before: Option[(Instant, MessageId)], limit: Int): IO[YallmoError, Chunk[Message]] =
    storage.pageMessages(before, limit).mapError(YallmoError.StorageFailed.apply)

  def pageChildren(parent: MessageId, before: Option[(Instant, MessageId)], limit: Int): IO[YallmoError, Chunk[Message]] =
    storage.pageChildren(parent, before, limit).mapError(YallmoError.StorageFailed.apply)

  def childCounts(ids: Chunk[MessageId]): IO[YallmoError, Chunk[Int]] =
    storage.childCounts(ids).mapError(YallmoError.StorageFailed.apply)

  def sessionHeads(
      ids: Chunk[MessageId],
      perHead: Int
  ): IO[YallmoError, Chunk[Chunk[(SessionId, Option[String])]]] =
    storage.sessionHeads(ids, perHead).mapError(YallmoError.StorageFailed.apply)

  def pageSessionPointers(after: Option[SessionId], limit: Int): IO[YallmoError, Chunk[SessionPointer]] =
    storage.pageSessionPointers(after, limit).mapError(YallmoError.StorageFailed.apply)

  def listBlobIds: IO[YallmoError, Chunk[BlobId]] =
    storage.listBlobIds.mapError(YallmoError.StorageFailed.apply)

  override def listSessions: IO[YallmoError, Chunk[SessionSummary]] =
    storage.listSessions.mapError(YallmoError.StorageFailed.apply)

  @deprecated("Use submit for session-aware agent execution and persistence.", "2.0.0")
  override def turn(id: AgentId, request: AgentTurnRequest): ZIO[R, YallmoError, AgentTurnResponse] =
    ZIO.foreachDiscard(request.input)(AgentRunner.rejectExternalToolResult) *>
      getAgent(id).flatMap(
        _.turn(
          request.copy(
            input = request.input.filterNot(_.isInstanceOf[MessagePayload.Workspace]),
            readBlob = id => readBlob(id)
          )
        )
      )

  private def withTurnLogs(origin: EventOrigin) =
    ZIO.logAnnotate(
      LogAnnotation("sessionId", origin.sessionId.value),
      LogAnnotation("turnId", origin.turnId.getOrElse("unknown"))
    )

  override def submit[R1](
      id: SessionId,
      userId: AgentId,
      task: AgentTask,
      execution: AgentExecution[R1],
      clientCapabilities: Option[ClientCapabilities] = None
  ): ZIO[R1, SessionSubmitFailure, SessionTurn] =
    ZIO.suspendSucceed {
      val origin = EventOrigin(id, Some(java.util.UUID.randomUUID().toString))
      events.executionOrigin.locally(Some(origin))(
        for {
          // Await the whole acceptance batch before execution; Storage owns interruption safety for its writes.
          acceptedBatch <- (for {
            _ <- getAgent(execution.agentId)
            _ <- addSessionAgent(id, userId)
            _ <- catalog.validateAuthor(userId)
            batch <- appendToLatestSession(
              id,
              userId,
              session =>
                ZIO
                  .fromEither(ToolExchanges.validate(session.messages))
                  .tapError { _ =>
                    val point = GenerationContext.recoveryPoint(session)
                    val calls = ToolExchangeLog.history(session.messages, point.map(_.missing))
                    ZIO.logError(
                      s"Tool exchange rejected outcome=blocked session=${id.value} turn=${origin.turnId} " +
                        s"head=${session.ref.head} ancestor=${point.map(_.targetHead)} " +
                        s"excluded=${point.map(_.excludedCount)} calls=$calls"
                    )
                  }
                  .map { _ =>
                    val rendering = clientCapabilities
                      .filterNot(snapshot =>
                        Directive
                          .latestClientCapabilities(session.messages.reverseIterator.map(_.payload))
                          .contains(snapshot)
                      )
                      .map(Directive.fromClientCapabilities)
                    Chunk.fromIterable(rendering) :+ MessagePayload.User(task.prompt)
                  }
            ).mapError {
              case invalid: YallmoError.InvalidMessage => invalid
              case error                               => YallmoError.StorageFailed(error)
            }
          } yield batch).mapError(SessionSubmitFailure(_, None))
          (accepted, inputs) = acceptedBatch
          submitted <- withTurnLogs(origin) {
            managedSubmit(accepted.messages, Some(accepted), task, execution)
              .mapError(failure => SessionSubmitFailure(failure.error, failure.session))
          }
        } yield SessionTurn(
          submitted.session.getOrElse(accepted),
          submitted.result,
          inputs ++ submitted.appended.map(_.payload)
        )
      )
    }

  override def generate[R1](
      session: SessionId,
      execution: AgentExecution[R1]
  ): ZIO[R1, SessionSubmitFailure, SessionTurn] = ZIO.suspendSucceed {
    val origin = EventOrigin(session, Some(java.util.UUID.randomUUID().toString))
    events.executionOrigin.locally(Some(origin))(
      for {
        accepted <- (for {
          _ <- getAgent(execution.agentId)
          saved <- loadSession(session)
          context <- ZIO.fromEither(GenerationContext.continueFrom(saved))
        } yield (saved, context)).mapError(SessionSubmitFailure(_, None))
        (saved, context) = accepted
        submitted <- withTurnLogs(origin) {
          managedSubmit(saved.messages, Some(saved), context.task, execution)
            .mapError(failure => SessionSubmitFailure(failure.error, failure.session))
        }
      } yield SessionTurn(submitted.session.getOrElse(saved), submitted.result, submitted.appended.map(_.payload))
    )
  }

  override def submitBranch[R1](
      parentId: MessageId,
      authorId: AgentId,
      task: AgentTask,
      execution: AgentExecution[R1]
  ): ZIO[R1, BranchSubmitFailure, BranchTurn] =
    events.executionOrigin.locally(None)(for {
      source <- (for {
        _ <- ZIO.fail(YallmoError.InvalidMessage("Prompt must not be blank")).when(task.prompt.trim.isEmpty)
        _ <- getAgent(execution.agentId)
        _ <- catalog.validateAuthor(authorId)
        inventory <- storage.listMessages.mapError(YallmoError.StorageFailed.apply)
        history <- StoreageUtils.ancestry(inventory.map(message => message.id -> message).toMap, Some(parentId))
        _ <- validateToolExchanges(history)
      } yield history).mapError(error => BranchSubmitFailure(error, BranchAcceptance.NotAccepted))
      timestamp <- Clock.instant
      prompt = Message(MessageData(authorId, Some(parentId), timestamp, MessagePayload.User(task.prompt)))
      _ <- persistMessage(prompt).mapError(error =>
        BranchSubmitFailure(error, BranchAcceptance.Unknown, Some(prompt.id))
      )
      result <- managedSubmit(source :+ prompt, None, task, execution).foldZIO(
        failure => verifyBranch(source, prompt, failure.messages, failure.appended, Left(failure.error)),
        turn => verifyBranch(source, prompt, turn.messages, turn.appended, Right(turn.result))
      )
    } yield result)

  private def verifyBranch(
      source: Chunk[Message],
      prompt: Message,
      active: Chunk[Message],
      audit: Chunk[Message],
      outcome: Either[YallmoError, AgentResult]
  ): IO[BranchSubmitFailure, BranchTurn] = {
    val knownFailure = (error: YallmoError) =>
      BranchSubmitFailure(error, BranchAcceptance.Accepted, Some(prompt.id), Some(prompt.id), Chunk(prompt))
    for {
      inventory <- storage.listMessages.mapError(error => knownFailure(YallmoError.StorageFailed(error)))
      objects = inventory.map(message => message.id -> message).toMap
      sourceIds = source.map(_.id).toSet
      candidates = (Chunk(prompt) ++ audit ++ active.filterNot(message => sourceIds(message.id))).distinctBy(_.id)
      saved = candidates.filter(message => objects.get(message.id).contains(message))
      head = active
        .takeWhile(message => objects.get(message.id).contains(message))
        .lastOption
        .map(_.id)
        .getOrElse(prompt.id)
      result <- outcome match {
        case Left(error) =>
          ZIO.fail(BranchSubmitFailure(error, BranchAcceptance.Accepted, Some(prompt.id), Some(head), saved))
        case Right(_) if saved.size != candidates.size =>
          ZIO.fail(
            BranchSubmitFailure(
              YallmoError.InvalidMessage("Branch transcript was not fully persisted"),
              BranchAcceptance.Accepted,
              Some(prompt.id),
              Some(head),
              saved
            )
          )
        case Right(result) => ZIO.succeed(BranchTurn(prompt.parentId.get, prompt.id, head, result, saved))
      }
    } yield result
  }

  private final case class ManagedTurn(
      session: Option[Session],
      result: AgentResult,
      messages: Chunk[Message],
      appended: Chunk[Message]
  )
  private final case class ManagedFailure(
      error: YallmoError,
      session: Option[Session],
      messages: Chunk[Message],
      appended: Chunk[Message]
  )

  private def managedSubmit[R1](
      initial: Seq[Message],
      publication: Option[Session],
      task: AgentTask,
      execution: AgentExecution[R1]
  ): ZIO[R1, ManagedFailure, ManagedTurn] = {
    // Keep indexed Chunk snapshots inside the private journal; callers only need an immutable Seq.
    val initialSnapshot = Chunk.fromIterable(initial)
    val label = publication.fold("Unnamed branch")(session => s"Session ${session.id.value}")
    ZIO.scoped {
      for {
        active <- Ref.make(initialSnapshot)
        closed <- Ref.make(false)
        gate <- Semaphore.make(1)
        // This journal NEVER changes prefixes, even when active context is replaced.
        journal <- Ref.make(initialSnapshot)
        audit <- Ref.make(Chunk.empty[Message])
        storedCount <- Ref.make(initial.size)
        published <- Ref.make(publication)
        attemptedPublication <- Ref.make(initialSnapshot)
        acknowledgedPublication <- Ref.make(Option.empty[Chunk[Message]])
        queue <- Queue.unbounded[Option[UIO[Unit]]]
        persistObjects =
          for {
            all <- journal.get
            count <- storedCount.get
            _ <- ZIO.foreachDiscard(all.drop(count))(message => persistMessage(message) *> storedCount.update(_ + 1))
          } yield ()
        publish = (next: Chunk[Message]) =>
          publication match {
            case None           => ZIO.unit
            case Some(accepted) =>
              val id = accepted.id
              val target = next.lastOption.map(_.id)
              for {
                // Recovery reads can recognize a persisted target, but only a successful CAS acknowledges this work.
                _ <- acknowledgedPublication.set(None)
                pending <- attemptedPublication.get
                _ <- storage.loadSession(id).exit.flatMap {
                  case Exit.Success(saved) if saved.messages == pending => published.set(Some(saved))
                  case _                                                => ZIO.unit
                }
                previous <- published.get.map(_.getOrElse(accepted))
                expected = previous.messages.lastOption.map(_.id)
                _ <- attemptedPublication.set(next)
                // Existing participants already own their stored messages. Historical user registrations may have
                // expired across a restart; only new authors need enrollment for this publication.
                missing = next.map(_.agentId).distinct.filterNot(previous.agentIds.contains)
                _ <- (ZIO.foreachDiscard(missing)(addSessionAgent(id, _)) *>
                  storage
                    .compareAndSetSessionHead(id, expected, target)
                    .flatMap(saved =>
                      published.set(Some(saved)) *> acknowledgedPublication.set(Some(next)) *> ZIO
                        .logDebug(s"Session pointer published session=${id.value} old=$expected new=$target")
                    )).catchAllCause { _ =>
                  // A ref may have succeeded before its acknowledgement failed. Recognize ONLY the exact target;
                  // never adopt a competing head as the next expected parent.
                  ZIO.logError(s"Session pointer publication failed session=${id.value} old=$expected new=$target") *>
                    storage.loadSession(id).exit.flatMap {
                      case Exit.Success(saved) if saved.messages == next => published.set(Some(saved))
                      case _                                             => ZIO.unit
                    }
                }
              } yield ()
          }
        checkpoint = (next: Chunk[Message], finalCheckpoint: Boolean) =>
          (persistObjects *> acknowledgedPublication.get.flatMap {
            // Only the finalizer may skip acknowledged work. Ordinary queued publications preserve A -> B -> A.
            case Some(saved) if finalCheckpoint && saved == next => ZIO.unit
            case _                                               => publish(next)
          }).catchAllCause(cause => ZIO.logErrorCause(s"$label checkpoint persistence failed", cause))
        writer <- queue.take
          .flatMap {
            case Some(work) => work.as(true)
            case None       => ZIO.succeed(false)
          }
          .repeatWhile(identity)
          .forkScoped
        history = new ManagedHistory {
          override def messages: UIO[Chunk[Message]] = active.get
          override def initialMessages: UIO[Chunk[Message]] = ZIO.succeed(initialSnapshot)
          override private[orchestration] def snapshot: UIO[Chunk[Message]] = active.get
          private def ensureOpen: IO[YallmoError, Unit] = closed.get.flatMap(value =>
            ZIO.fail(YallmoError.InvalidAgentDecision("Managed history submission is closed")).when(value).unit
          )
          private def allocate(
              payloads: Seq[MessagePayload],
              parent: Option[MessageId],
              inference: Option[InferenceMetadata]
          ): UIO[Chunk[Message]] =
            ZIO.foldLeft(payloads)(Chunk.empty[Message]) { (batch, payload) =>
              Clock.instant.map(timestamp =>
                batch :+ Message(
                  MessageData(execution.agentId, batch.lastOption.map(_.id).orElse(parent), timestamp, payload)
                ).copy(inference = if batch.isEmpty then inference else None)
              )
            }
          private def appendLocked(
              payloads: Seq[MessagePayload],
              inference: Option[InferenceMetadata] = None
          ): IO[YallmoError, Option[MessageId]] = for {
            _ <- ensureOpen
            current <- active.get
            batch <- allocate(payloads, current.lastOption.map(_.id), inference)
            next = current ++ batch
            _ <- journal.update(_ ++ batch)
            _ <- audit.update(_ ++ batch)
            _ <- active.set(next)
            _ <- queue.offer(Some(checkpoint(next, false)))
          } yield next.lastOption.map(_.id)
          override private[orchestration] def append(payloads: Seq[MessagePayload]): IO[YallmoError, Unit] =
            gate.withPermit(appendLocked(payloads).unit.uninterruptible)
          override private[orchestration] def appendAt(
              payloads: Seq[MessagePayload],
              expectedParent: Option[MessageId]
          ): IO[YallmoError, Option[MessageId]] = appendInferenceAt(payloads, expectedParent, None)
          override private[orchestration] def appendInferenceAt(
              payloads: Seq[MessagePayload],
              expectedParent: Option[MessageId],
              inference: Option[InferenceMetadata]
          ): IO[YallmoError, Option[MessageId]] = gate.withPermit {
            (for {
              _ <- ensureOpen
              current <- active.get
              head <-
                if current.lastOption.map(_.id) == expectedParent then appendLocked(payloads, inference)
                else
                  for {
                    // Preserve actual stale execution under the parent it used; never attach it to a new context.
                    batch <- allocate(payloads, expectedParent, inference)
                    _ <- journal.update(_ ++ batch)
                    _ <- audit.update(_ ++ batch)
                    _ <- queue.offer(Some(checkpoint(current, false)))
                    _ <- ZIO.fail(
                      YallmoError.InvalidAgentDecision(
                        "History changed during work; stale execution retained, continuation stopped"
                      )
                    )
                  } yield current.lastOption.map(_.id)
            } yield head).uninterruptible
          }
          override private[orchestration] def appendGeneratedAt(
              payloads: Seq[MessagePayload],
              expectedParent: Option[MessageId],
              inference: Option[InferenceMetadata],
              blobs: Chunk[Blob]
          ): IO[YallmoError, Option[MessageId]] =
            for {
              _ <- ensureOpen
              _ <- storeGeneratedBlobs(payloads, blobs)
              head <- appendInferenceAt(payloads, expectedParent, inference)
            } yield head

          override def rebase(
              base: MessageId,
              head: MessageId,
              onto: Option[MessageId]
          ): IO[YallmoError, Chunk[Message]] =
            gate.withPermit(rebaseLocked(base, head, onto))

          private def rebaseLocked(
              base: MessageId,
              head: MessageId,
              onto: Option[MessageId]
          ): IO[YallmoError, Chunk[Message]] =
            for {
              _ <- ensureOpen
              current <- active.get
              _ <- ZIO
                .fail(YallmoError.InvalidMessage("Managed rebase must end at the current local head"))
                .unless(current.lastOption.exists(_.id == head) && current.exists(_.id == base))
              barrier <- Promise.make[YallmoError, Unit]
              _ <- queue.offer(Some(persistObjects.exit.flatMap(barrier.done).unit))
              _ <- barrier.await
              inventory <- storage.listMessages
              objects = inventory.map(m => m.id -> m).toMap
              source <- StoreageUtils.ancestry(objects, Some(head))
              destination <- StoreageUtils.ancestry(objects, onto)
              _ <- ZIO.foreachDiscard(source ++ destination)(m => catalog.validateAuthor(m.agentId))
              originals = source.drop(source.indexWhere(_.id == base) + 1)
              changed = destination ++ originals != current
              // Each side of the cut must stand alone; never repair or re-pair an exchange across a cut.
              _ <- ZIO.when(changed) {
                for {
                  _ <- validateToolExchanges(destination)
                  _ <- validateToolExchanges(originals)
                  _ <- validateOriginalToolPairs(source, originals)
                } yield ()
              }
              retainedDestination = if changed then destination.filterNot(isReasoning) else destination
              retainedSource = if changed then originals.filterNot(isReasoning) else originals
              next = if changed then replayMessages(retainedDestination ++ retainedSource) else current
              rewritten = next.drop(retainedDestination.size)
              _ <- validateToolExchanges(next).when(changed)
              _ <- ZIO.foreachDiscard(next)(persistMessage)
              removed = if changed then (destination ++ originals).filter(isReasoning).map(_.id) else Chunk.empty
              mappings = (retainedDestination ++ retainedSource).map(_.id).zip(next.map(_.id))
              // Short interruption-safe activation/enqueue; all object I/O above remains interruptible.
              _ <- (active.set(next) *>
                queue.offer(Some(publish(next))) *>
                ZIO.logInfo(
                  s"Managed rebase target=$label base=$base head=$head onto=$onto old=${current.lastOption.map(_.id)} new=${next.lastOption.map(_.id)} copies=$mappings removedReasoning=$removed"
                )).uninterruptible
            } yield rewritten
        }
        // Close under the same local gate: a retained capability cannot enqueue into a dead writer.
        finish = gate.withPermit(
          closed.set(true) *> active.get.flatMap(next => queue.offer(Some(checkpoint(next, true))))
        ) *>
          queue.offer(None) *> writer.join *> journal.get.zip(storedCount.get).flatMap { case (all, count) =>
            ZIO
              .when(count < all.size) {
                ZIO.logWarning(s"$label submission has ${all.size - count} generated message(s) not stored") *>
                  // An earlier write can fail before the metadata-bearing message is even attempted.
                  ZIO.foreachDiscard(all.drop(count))(message => InferenceMetadata.logUnstored(message.inference))
              }
              .unit
          }
        turn <- (for {
          turn <- execution.run(task, history, publication.map(session => CacheKey.fromSession(session.id)))
          _ <- ZIO
            .fail(YallmoError.InvalidAgentDecision("Agent execution must preserve its agent ID"))
            .unless(turn.result.agentId == execution.agentId)
        } yield turn)
          .ensuring(finish)
          .catchAllCause { cause =>
            val typed = cause.failureOption.filter(_ => cause.defects.isEmpty && !cause.isInterrupted)
            val error = typed.orElse(
              Option.when(publication.isEmpty)(
                YallmoError.InvalidAgentDecision("Branch execution interrupted or failed unexpectedly")
              )
            )
            error match {
              case Some(value) =>
                (ZIO.logErrorCause("Branch execution failed unexpectedly", cause).when(typed.isEmpty) *>
                  (for {
                    saved <- published.get
                    messages <- active.get
                    appended <- audit.get
                    failed <- ZIO.fail(ManagedFailure(value, saved, messages, appended))
                  } yield failed))
              case None => ZIO.refailCause(cause.stripFailures)
            }
          }
        saved <- published.get
        response <- audit.get
        messages <- active.get
      } yield ManagedTurn(saved, turn.result, messages, response)

    }
  }

  private def persistMessage(message: Message): IO[YallmoError, Message] = persistMessage(message, None)

  private def persistMessage(
      message: Message,
      scalamodeOverride: Option[ScalaExecutor]
  ): IO[YallmoError, Message] =
    catalog.validateAuthor(message.agentId, scalamodeOverride) *>
      storage
        .putMessage(message)
        .tapError(_ => InferenceMetadata.logUnstored(message.inference))
        .mapError(YallmoError.StorageFailed.apply)

  private def isReasoning(message: Message): Boolean = message.payload.isInstanceOf[MessagePayload.Reasoning]

  private def replayMessages(originals: Chunk[Message]): Chunk[Message] =
    originals.foldLeft(Chunk.empty[Message]) { (chain, original) =>
      chain :+ Message(original.data.copy(parentId = chain.lastOption.map(_.id))).copy(inference = original.inference)
    }

  private def validateToolExchanges(messages: Chunk[Message]): IO[YallmoError, Unit] =
    ZIO.fromEither(ToolExchanges.validate(messages, requireTaskBoundaries = false))

  // A retained output must still refer to its unique original call, not a later same-ID replacement.
  private def validateOriginalToolPairs(source: Chunk[Message], retained: Chunk[Message]): IO[YallmoError, Unit] =
    ZIO.foreachDiscard(retained) { message =>
      message.payload match {
        case MessagePayload.ToolOutput(output) =>
          val preceding = source.takeWhile(_.id != message.id).filter {
            _.payload match {
              case MessagePayload.ToolCall(call) => call.id == output.callId
              case _                             => false
            }
          }
          ZIO
            .fail(YallmoError.InvalidMessage("Ambiguous original tool pairing in managed rebase"))
            .unless(preceding.size == 1 && retained.exists(_.id == preceding.head.id))
            .unit
        case _ => ZIO.unit
      }
    }

  override def rebase(
      base: MessageId,
      head: MessageId,
      onto: Option[MessageId]
  ): IO[YallmoError, Chunk[Message]] =
    for {
      // Immutable objects only grow. Snapshot once; never infer ancestry from list/timestamp/session order.
      stored <- storage.listMessages.mapError(YallmoError.StorageFailed.apply)
      messages = stored.map(message => message.id -> message).toMap
      checked = (id: MessageId) =>
        for {
          message <- ZIO
            .fromOption(messages.get(id))
            .orElseFail(YallmoError.InvalidMessage(s"Rebase message ${MessageId.value(id)} is missing"))
          _ <- ZIO
            .fail(YallmoError.InvalidMessage(s"Rebase message ${MessageId.value(id)} has an invalid hash"))
            .unless(message.id == MessageId.from(message.data))
          _ <- catalog.validateAuthor(message.agentId)
        } yield message
      ancestry = (id: MessageId) => {
        def loop(
            current: Option[MessageId],
            seen: Set[MessageId],
            chain: List[Message]
        ): IO[YallmoError, Chunk[Message]] = ZIO.suspendSucceed {
          current match {
            case None                              => ZIO.succeed(Chunk.fromIterable(chain))
            case Some(next) if seen.contains(next) =>
              ZIO.fail(YallmoError.InvalidMessage("Rebase ancestry contains a cycle"))
            case Some(next) =>
              checked(next).flatMap(message => loop(message.parentId, seen + next, message :: chain))
          }
        }
        loop(Some(id), Set.empty, Nil)
      }
      _ <- checked(base)
      source <- ancestry(head)
      baseIndex = source.indexWhere(_.id == base)
      _ <- ZIO
        .fail(YallmoError.InvalidMessage("Rebase base is not an ancestor of head"))
        .when(baseIndex < 0)
      _ <- ZIO.foreachDiscard(onto)(ancestry)
      // All validation precedes the first put. A failed/interrupted put may leave a saved prefix, never a ref change.
      rewritten <- ZIO.foldLeft(source.drop(baseIndex + 1))(Chunk.empty[Message]) { (saved, original) =>
        val parent = saved.lastOption.map(_.id).orElse(onto)
        val message = Message(original.data.copy(parentId = parent)).copy(inference = original.inference)
        storage
          .putMessage(message)
          .tapError(_ => InferenceMetadata.logUnstored(message.inference))
          .mapError(YallmoError.StorageFailed.apply)
          .as(saved :+ message)
      }
    } yield rewritten

  private def storeGeneratedBlobs(payloads: Seq[MessagePayload], blobs: Chunk[Blob]): IO[YallmoError, Unit] = {
    val builds = payloads.collect { case MessagePayload.ToolOutput(output: BloodCodeOutput) => output }
    val sizes = blobs.map(blob => blob.id -> blob.bytes.size.toLong).toMap
    for {
      _ <- ZIO.foreachDiscard(builds)(output =>
        ZIO.fromEither(output.validate.left.map(YallmoError.InvalidMessage.apply))
      )
      _ <- ZIO
        .fail(YallmoError.InvalidMessage("Unreferenced or duplicate generated blobs"))
        .unless(sizes.size == blobs.size && blobs.forall(blob => payloads.exists(_.blobIds.contains(blob.id))))
      // A build cannot claim an existing uploaded blob; each declared file needs exact bytes from this result.
      _ <- ZIO.when(builds.nonEmpty) {
        val expected = builds.flatMap(_.artifact.toSeq.flatMap(_.files))
        ZIO
          .fail(YallmoError.InvalidMessage("Generated blobs do not match the Blood build manifest"))
          .unless(expected.size == sizes.size && expected.map(file => file.blobId -> file.size).toMap == sizes)
      }
      _ <- ZIO.foreachDiscard(blobs)(storage.putBlob)
    } yield ()
  }

  private def validateInvocationOutput(input: MessagePayload, output: MessagePayload): IO[YallmoError, Unit] =
    (input, output) match {
      case (MessagePayload.ToolCall(call), MessagePayload.ToolOutput(result: FileEdited))
          if call.name == result.name && call.id == result.callId && call.workspace == result.workspace =>
        ZIO.fromEither(result.validate.left.map(YallmoError.InvalidMessage.apply)).unit
      case (MessagePayload.ToolCall(call), MessagePayload.ToolOutput(result: BloodCodeOutput))
          if call.name == result.name && call.id == result.callId && call.workspace == result.workspace =>
        ZIO.unit
      case _ => AgentRunner.validateExternalPayload(output)
    }

  override def invoke[R1](input: Message, execution: AgentInvocation[R1]): ZIO[R1, YallmoError, Message] =
    invoke(input, execution, None)

  /** A trusted manual selection applies only to the target and its response author, never to the input author. */
  def invoke[R1](
      input: Message,
      execution: AgentInvocation[R1],
      scalamodeOverride: Option[ScalaExecutor]
  ): ZIO[R1, YallmoError, Message] =
    events.executionOrigin.locally(None)(for {
      _ <- ZIO
        .fail(YallmoError.InvalidMessage("Message id does not match data"))
        .unless(input.id == MessageId.from(input.data))
      _ <- AgentRunner.validateExternalPayload(input.payload)
      _ <- catalog.getAgent(execution.agentId, scalamodeOverride)
      // Incoming content is not authority to manufacture an inference record. Storage replay keeps trusted originals.
      accepted <- persistMessage(input.copy(inference = None))
      _ <- ZIO.foreachDiscard(accepted.payload.blobIds.distinct)(id => readBlob(id, BlobUploadLimits.AwaitTimeout))
      output <- execution.invoke(accepted.payload)
      _ <- validateInvocationOutput(accepted.payload, output.payload)
      _ <- storeGeneratedBlobs(Seq(output.payload), output.blobs)
      timestamp <- Clock.instant
      response <- persistMessage(
        Message(
          MessageData(
            execution.agentId,
            Some(accepted.id),
            timestamp,
            output.payload
          )
        ).copy(inference = output.inference),
        scalamodeOverride
      )
    } yield response)

  override def createSession(id: SessionId, agentIds: Seq[AgentId]): IO[YallmoError, Session] =
    validateAuthors(agentIds) *> storage.createSession(id, agentIds).mapError(YallmoError.StorageFailed.apply)

  override def createSession(
      id: SessionId,
      agentIds: Seq[AgentId],
      info: Option[SessionInfo]
  ): IO[YallmoError, Session] =
    validateAuthors(agentIds) *> storage.createSession(id, agentIds, info).mapError(YallmoError.StorageFailed.apply)

  override def updateSessionInfo(
      id: SessionId,
      expectedRevision: Long,
      info: Option[SessionInfo]
  ): IO[YallmoError, Session] =
    storage.updateSessionInfo(id, expectedRevision, info).mapError(YallmoError.StorageFailed.apply)

  override def setSessionArchived(id: SessionId, expectedRevision: Long, archived: Boolean): IO[YallmoError, Session] =
    storage.setSessionArchived(id, expectedRevision, archived).mapError(YallmoError.StorageFailed.apply)

  override def moveSessionHead(
      id: SessionId,
      expectedHead: Option[MessageId],
      head: MessageId
  ): IO[YallmoError, Session] =
    storage.compareAndSetSessionHead(id, expectedHead, Some(head)).mapError(YallmoError.StorageFailed.apply)

  override def loadSession(id: SessionId): IO[YallmoError, Session] =
    storage.loadSession(id).mapError(YallmoError.StorageFailed.apply)

  override def addSessionAgent(id: SessionId, agentId: AgentId): IO[YallmoError, Session] =
    catalog.validateAuthor(agentId) *> storage.addSessionAgent(id, agentId).mapError(YallmoError.StorageFailed.apply)

  override def append(
      id: SessionId,
      agentId: AgentId,
      messages: Seq[MessagePayload]
  ): IO[YallmoError, Session] =
    ZIO.foreachDiscard(messages)(AgentRunner.validateExternalPayload) *>
      catalog.validateAuthor(agentId) *>
      (if messages.isEmpty then ZIO.fail(YallmoError.EmptyAppend(id))
       else appendToLatestSession(id, agentId, _ => ZIO.succeed(messages)).map(_._1))
        .mapError(YallmoError.StorageFailed.apply)

  private def appendToLatestSession(
      id: SessionId,
      agentId: AgentId,
      selectPayloads: Session => IO[YallmoError, Seq[MessagePayload]]
  ): IO[YallmoError, (Session, Chunk[MessagePayload])] =
    (for {
      session <- storage.loadSession(id)
      _ <- ZIO.fail(YallmoError.AgentNotInSession(id, agentId)).unless(session.agentIds.contains(agentId))
      expectedHead = session.messages.lastOption.map(_.id)
      payloads <- selectPayloads(session)
      messages <- ZIO.foldLeft(payloads)(Chunk.empty[Message]) { (batch, payload) =>
        Clock.instant.map { timestamp =>
          val parent = batch.lastOption.map(_.id).orElse(expectedHead)
          batch :+ Message(MessageData(agentId, parent, timestamp, payload))
        }
      }
      saved <- storage.putMessagesAndUpdateSession(id, expectedHead, messages)
    } yield (saved, messages.map(_.payload))).catchSome {
      // Only this pre-write rejection is safe to retry. Reselect payloads and rebuild IDs from the latest ancestry.
      case _: YallmoError.SessionHeadConflict => ZIO.yieldNow *> appendToLatestSession(id, agentId, selectPayloads)
    }

  override def readBlob(blobId: BlobId, awaitTimeout: Duration = Duration.Zero): IO[YallmoError, Blob] =
    storage.readBlob(blobId, awaitTimeout)

  override def beginBlobUpload(blobId: BlobId, totalBytes: Long): IO[YallmoError, BlobUploader] =
    storage.beginBlobUpload(blobId, totalBytes)

  override def appendWithBlobWriter[R1](
      id: SessionId,
      agentId: AgentId,
      message: MessagePayload,
      produce: (Chunk[Byte] => IO[YallmoError, Unit]) => ZIO[R1, YallmoError, Unit]
  ): ZIO[R1, YallmoError, Session] =
    for {
      _ <- catalog.validateAuthor(agentId)
      session <- loadSession(id)
      _ <- ZIO.fail(YallmoError.AgentNotInSession(id, agentId)).unless(session.agentIds.contains(agentId))
      blobId <- message.blobIds.toList match {
        case blobId :: Nil => ZIO.succeed(blobId)
        case _             => ZIO.fail(YallmoError.InvalidConfig("Blob append requires exactly one blob ID"))
      }
      result <- ZIO.uninterruptibleMask { restore =>
        for {
          // Only a persisted message may trigger production and blob submission.
          appended <- append(id, agentId, Chunk(message))
          // A closed buffer also closes the scoped writer. Each write and close is atomic.
          buffer <- Ref.make[Option[Chunk[Byte]]](Some(Chunk.empty))
          write = (bytes: Chunk[Byte]) =>
            buffer
              .modify {
                case Some(current) => (Right(()), Some(current ++ bytes))
                case None          => (Left(YallmoError.BlobWriterClosed(blobId)), None)
              }
              .flatMap(ZIO.fromEither)
          exit <- restore(ZIO.suspendSucceed(produce(write))).exit
          bytes <- buffer.getAndSet(None).map(_.getOrElse(Chunk.empty))
          _ <- storage.putBlob(Blob(blobId, bytes))
          _ <- exit
        } yield appended
      }
    } yield result

  override def fork(at: MessageId, target: SessionId): IO[YallmoError, Session] =
    storage.fork(at, target).mapError(YallmoError.StorageFailed.apply)

  private def validateAuthors(agentIds: Seq[AgentId]): IO[YallmoError, Unit] =
    ZIO.foreachDiscard(agentIds)(catalog.validateAuthor)
}

object OrchestratorLive {

  private[orchestration] def make[R](storage: Storage, catalog: AgentCatalog[R]): UIO[OrchestratorLive[R]] =
    OrchestrationEvents.make.map(updates => new OrchestratorLive(new StorageEvents(storage, updates), catalog, updates))

  /** Creates an orchestrator using a shared registry and ephemeral, process-local storage. */
  def inMemory[R](
      catalog: AgentCatalog[R]
  ): UIO[OrchestratorLive[R]] =
    for {
      storage <- StorageInMemory.make
      orchestrator <- make(storage, catalog)
    } yield orchestrator

  /** Opens filesystem storage using a shared registry. */
  def filesystem[R](
      root: Path,
      catalog: AgentCatalog[R]
  ): IO[YallmoError, OrchestratorLive[R]] =
    for {
      storage <- StorageFS.open(root)
      orchestrator <- make(storage, catalog)
    } yield orchestrator

}
