package fmgp.yallmo.orchestration

import fmgp.yallmo.tool.{
  AppliedEdit,
  BloodCodeOutput,
  FileEdited,
  FilesystemWriteToolDefinition,
  FunctionCall,
  FunctionCallId,
  FunctionGenericOutput,
  FunctionKey,
  WasmArtifact,
  WasmFile
}

import fmgp.yallmo.model.*
import fmgp.yallmo.orchestration.storage.{StorageEvents, StorageInMemory}
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*
import munit.FunSuite
import zio.*
final class OrchestrationEventsSuite extends FunSuite {
  private val author = AgentId("graph-author")
  private val id = SessionId.unsafe("graph-session")
  private val root = Message(MessageData(author, None, Instant.EPOCH, MessagePayload.User("root")))
  private val child = Message(
    MessageData(author, Some(root.id), Instant.ofEpochSecond(1), MessagePayload.Assistant("child"))
  )
  private val problem = YallmoError.InvalidConfig("private synthetic storage failure")

  test("admission and activity publication are atomic, scoped, opt-in and independent of storage") {
    run(for {
      events <- OrchestrationEvents.make
      other = SessionId.unsafe("activity-other")
      future = SessionId.unsafe("not-created-yet")
      inventory <- events.subscribe(EventScope.Sessions, includeActivity = true)
      scoped <- events.subscribe(EventScope.Session(id), includeActivity = true)
      legacy <- events.subscribe(EventScope.Sessions)
      admitted <- events.tryAcquireSessions(Set(id, future))
      start <- inventory.take
      scopedStart <- scoped.take
      rejected <- events.tryAcquireSessions(Set(id, other))
      during <- events.activitySnapshot(EventScope.Sessions)
      filtered <- events.activitySnapshot(EventScope.Session(other))
      independent <- events.tryAcquireSessions(Set(other))
      otherStart <- inventory.take
      _ <- events.releaseSessions(Set(id, future))
      end <- inventory.take
      scopedEnd <- scoped.take
      remaining <- events.runningSessions
      legacyEvent <- legacy.take.timeout(20.millis)
      fresh <- OrchestrationEvents.make
      restarted <- fresh.activitySnapshot(EventScope.Sessions)
      _ <- ZIO.foreachDiscard(List(inventory, scoped, legacy))(_.close)
    } yield {
      assert(admitted && independent && !rejected)
      val begin = start.change.asInstanceOf[EventUpdate.Activity]
      assertEquals(begin.sessionIds.toSet, Set(id, future))
      assert(begin.running)
      assertEquals(scopedStart.change, EventUpdate.Activity(Seq(id), true, begin.revision))
      assertEquals(during.running.toSet, Set(id, future))
      assertEquals(during.revision, begin.revision)
      assertEquals(filtered.running, Seq.empty)
      assertEquals(remaining, Set(other))
      assertEquals(end.sequence, otherStart.sequence + 1)
      // Unrelated activity consumes no scoped delivery sequence.
      assertEquals(scopedEnd.sequence, scopedStart.sequence + 1)
      assert(!end.change.asInstanceOf[EventUpdate.Activity].running)
      assertEquals(legacyEvent, None)
      assertEquals(restarted, SessionActivitySnapshot(0L, Seq.empty))
      assert(events.streamId != fresh.streamId)
    })
  }

  test("StorageEvents starts storage and live delivery in parallel with one immutable identity") {
    run(for {
      base <- StorageInMemory.make
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      entered <- Promise.make[Nothing, Message]
      release <- Promise.make[Nothing, Unit]
      storage = new StorageProbe(base) {
        override def putMessage(message: Message) =
          entered.succeed(message) *> release.await *> base.putMessage(message)
      }
      writer <- new StorageEvents(storage, updates).putMessage(root).fork
      received <- subscriber.take
      actual <- entered.await
      before <- base.listMessages
      _ <- release.succeed(())
      result <- writer.join
      terminal <- subscriber.take
      _ <- subscriber.close
    } yield {
      assertEquals(received.change, EventUpdate.Pending(operationId(received), Chunk(EventMessage.from(root))))
      assertEquals(actual, root)
      assertEquals(before, Chunk.empty)
      assertEquals(result, root)
      assertEquals(
        terminal.change,
        EventUpdate.Confirmed(operationId(received), Chunk(EventMessage.from(root)), Chunk.empty)
      )
      assertEquals(terminal.sequence, received.sequence + 1)
    })
  }

  for batch <- List(false, true); omitInference <- List(false, true) do
    test(s"StorageEvents observes the first stored inference envelope on replay: batch=$batch omitted=$omitInference") {
      run(for {
        base <- StorageInMemory.make
        _ <- base.createSession(id, Seq(author))
        metadata = InferenceMetadata(
          TurnId.fresh,
          ExecutionId.fresh,
          None,
          "fixture",
          Some(ModelUsage(Some(24576L), Some(12288L), Some(500L)))
        )
        original = child.copy(inference = Some(metadata))
        incoming = original.copy(inference = if omitInference then None
        else Some(metadata.copy(turnId = TurnId.fresh)))
        _ <- base.putMessage(root)
        _ <- base.putMessage(original)
        updates <- OrchestrationEvents.make
        subscriber <- updates.subscribe
        storage = new StorageEvents(base, updates)
        saved <-
          if batch then storage.putMessagesAndUpdateSession(id, None, Seq(root, incoming)).map(_.messages.last)
          else storage.putMessage(incoming)
        pending <- subscriber.take
        terminal <- subscriber.take
        retained <- base.getMessage(original.id)
        _ <- subscriber.close
      } yield {
        val canonical = if batch then Seq(root, original).map(EventMessage.from) else Seq(EventMessage.from(original))
        assertEquals(saved, original)
        assertEquals(retained, Some(original))
        assertEquals(pending.change, EventUpdate.Pending(operationId(pending), canonical))
        terminal.change match {
          case EventUpdate.Confirmed(operation, messages, _) =>
            assertEquals(operation, operationId(pending))
            assertEquals(messages, canonical)
          case other => fail(s"Expected a confirmed canonical replay, received $other")
        }
      })
    }

  for afterWrite <- List(false, true) do
    test(s"StorageEvents preserves failed acknowledgement and reconciles exact stored state: afterWrite=$afterWrite") {
      run(for {
        base <- StorageInMemory.make
        updates <- OrchestrationEvents.make
        subscriber <- updates.subscribe
        storage = new StorageProbe(base) {
          override def putMessage(message: Message) =
            base.putMessage(message).when(afterWrite) *> ZIO.fail(problem)
        }
        result <- new StorageEvents(storage, updates).putMessage(root).either
        pending <- subscriber.take
        terminal <- subscriber.take
        _ <- subscriber.close
      } yield {
        assertEquals(result, Left(problem))
        if afterWrite then
          assertEquals(
            terminal.change,
            EventUpdate.Confirmed(operationId(pending), Chunk(EventMessage.from(root)), Chunk.empty)
          )
        else assertEquals(terminal.change, EventUpdate.Uncertain(operationId(pending)))
      })
    }

  test("pre-registration pending writes absent from the baseline are retained until their terminal outcome") {
    run(for {
      base <- StorageInMemory.make
      updates <- OrchestrationEvents.make
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      storage = new StorageProbe(base) {
        override def putMessage(message: Message) = entered.succeed(()) *> release.await *> base.putMessage(message)
      }
      writer <- new StorageEvents(storage, updates).putMessage(root).fork
      _ <- entered.await
      subscription <- updates.subscribe
      bootstrap <- subscription.takePending
      missing <- base.listMessages
      canonical <- updates.snapshot(base.listMessages)
      _ <- release.succeed(())
      _ <- writer.join
      // Pending delivery may have happened before registration or be buffered afterward. Terminal must remain.
      first <- subscription.take
      terminal <- first.change match {
        case _: EventUpdate.Pending => subscription.take
        case _                      => ZIO.succeed(first)
      }
      _ <- subscription.close
    } yield {
      assertEquals(missing, Chunk.empty)
      assertEquals(bootstrap.map(_.messages), Chunk(Chunk(EventMessage.from(root))))
      assertEquals(canonical._1, Chunk.empty)
      assert(terminal.change.isInstanceOf[EventUpdate.Confirmed])
      assert(canonical._2 < terminal.sequence)
    })
  }

  test("interrupted storage produces an uncertain terminal, releases the gate and never reports success") {
    run(for {
      base <- StorageInMemory.make
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      entered <- Promise.make[Nothing, Unit]
      storage = new StorageProbe(base) {
        override def putMessage(message: Message) = { val _ = message; entered.succeed(()) *> ZIO.never }
      }
      writer <- new StorageEvents(storage, updates).putMessage(root).fork
      _ <- entered.await
      pending <- subscriber.take
      exit <- writer.interrupt
      terminal <- subscriber.take
      baseline <- updates.snapshot(base.listMessages)
      _ <- subscriber.close
    } yield {
      assert(exit.isInterrupted)
      assertEquals(terminal.change, EventUpdate.Uncertain(operationId(pending)))
      assertEquals(baseline._1, Chunk.empty)
    })
  }

  test("canonical CAS revisions preserve concurrent conflict and A to B to A without publishing intent") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      _ <- base.putMessagesAndUpdateSession(id, None, Chunk(root, child))
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      storage = new StorageEvents(base, updates)
      results <- storage
        .compareAndSetSessionHead(id, Some(child.id), Some(root.id))
        .either
        .zipPar(storage.compareAndSetSessionHead(id, Some(child.id), None).either)
      canonical <- base.loadSession(id)
      _ <- storage.compareAndSetSessionHead(id, canonical.messages.lastOption.map(_.id), Some(child.id))
      events <- ZIO.collectAll(List.fill(6)(subscriber.take))
      _ <- subscriber.close
    } yield {
      assertEquals(List(results._1, results._2).count(_.isRight), 1)
      val confirmed = events.collect { case SequencedEventUpdate(_, EventUpdate.Confirmed(_, _, sessions), _) =>
        sessions.head
      }
      assertEquals(confirmed.size, 3)
      assert(confirmed.map(_.revision).sliding(2).forall(pair => pair.head < pair.last))
      assertEquals(confirmed(0).head, confirmed(1).head) // Conflict reports only the winner's canonical state.
      assertEquals(confirmed.last.head, Some(child.id))
      assert(
        events
          .collect { case SequencedEventUpdate(_, EventUpdate.Pending(_, messages), _) => messages }
          .forall(_.isEmpty)
      )
    })
  }

  test("a slow subscriber overflows explicitly while healthy delivery and reliable storage continue") {
    run(for {
      base <- StorageInMemory.make
      updates <- OrchestrationEvents.make
      slow <- updates.subscribe
      healthy <- updates.subscribe
      storage = new StorageEvents(base, updates)
      _ <- ZIO.foreachDiscard(1 to OrchestrationEvents.MaxQueuedEvents) { _ =>
        storage.putMessage(root) *> healthy.take *> healthy.take
      }
      failure <- slow.check.either
      saved <- base.listMessages
      _ <- slow.close *> healthy.close
      replacement <- updates.subscribe
      remaining <- replacement.takePending
      _ <- replacement.close
    } yield {
      assert(failure.left.exists(_.contains("overflow")))
      assertEquals(saved, Chunk(root))
      assert(remaining.isEmpty)
    })
  }

  test("a missing, mismatched or unwritable build never publishes an artifact result") {
    val call =
      FunctionCall(FunctionCallId.unsafe("build"), FunctionKey.bloodcode, "{}", workspace = WorkspaceContext.Here)
    val request = Message(root.data.copy(payload = MessagePayload.ToolCall(call)))
    val file = WasmFile("surface.wasm", "application/wasm", 8, BlobId.fresh())
    val artifact = WasmArtifact("Preview", "blood", "blood-ui-v1", file.name, List(file))
    val output = MessagePayload.ToolOutput(BloodCodeOutput(call.id, "Compiled", call.workspace, Some(artifact)))
    def invocation(blobs: Chunk[Blob]) = new AgentInvocation[Any] {
      val agentId = author
      private[orchestration] def invoke(input: MessagePayload) = ZIO.succeed(InvocationOutput(output, blobs = blobs))
    }
    run(for {
      base <- StorageInMemory.make
      attempts <- Ref.make(0)
      storage = new StorageProbe(base) {
        override def putBlob(blob: Blob) = attempts.update(_ + 1) *> ZIO.fail(problem)
      }
      registry <- AgentCatalog.fromAgents(Chunk(new Agent[Any] {
        val id = author
        def turn(request: fmgp.yallmo.model.llm.AgentTurnRequest) = ZIO.dieMessage("Unexpected provider call")
      }))
      live <- OrchestratorLive.make(storage, registry)
      missing <- live.invoke(request, invocation(Chunk.empty)).either
      mismatch <- live.invoke(request, invocation(Chunk(Blob(file.blobId, Chunk[Byte](1))))).either
      failed <- live
        .invoke(request, invocation(Chunk(Blob(file.blobId, Chunk[Byte](0, 97, 115, 109, 1, 0, 0, 0)))))
        .either
      writes <- attempts.get
      saved <- live.listMessages
    } yield {
      assert(missing.isLeft && mismatch.isLeft)
      assertEquals(failed, Left(problem))
      assertEquals(writes, 1)
      assertEquals(saved, Chunk(request))
    })
  }

  test("Wasm header budgets count the encoded manifest, not the referenced blob's byte length") {
    val file = WasmFile("surface.wasm", "application/wasm", WasmArtifact.MaxFileBytes, BlobId.fresh())
    val artifact = WasmArtifact("\"" * WasmArtifact.MaxNameLength, "blood", "blood-ui-v1", "surface.wasm", Seq(file))
    val output = BloodCodeOutput(FunctionCallId.unsafe("call"), "Compiled", WorkspaceContext.Here, Some(artifact))
    val result = Message(root.data.copy(payload = MessagePayload.ToolOutput(output)))
    val header = EventMessage.from(result)
    run(for {
      events <- OrchestrationEvents.make
      subscriber <- events.subscribe
      single <- events.begin(Seq(result))
      _ <- events.pending(single)
      delivered <- subscriber.take
      _ <- events.complete(single, confirmed = false, Chunk.empty)
      _ <- subscriber.take
      batch <- events.begin(Seq.fill(1840)(result))
      bootstrap <- events.subscribe.either
      // Same IDs and blob references, without the manifest, still fit the event budget.
      _ <- events.pending(batch.copy(messages = Seq.fill(batch.messages.size)(header.copy(artifact = None))))
      control <- subscriber.take
      _ <- events.pending(batch)
      failure <- subscriber.check.either
      _ <- events.complete(batch, confirmed = false, Chunk.empty)
      recovery <- events.subscribe
      _ <- subscriber.close *> recovery.close
    } yield {
      assertEquals(delivered.change, single)
      assertEquals(header.artifact, Some(artifact))
      assert(bootstrap.left.exists(_.contains("capacity")))
      assert(control.change.isInstanceOf[EventUpdate.Pending])
      assert(failure.left.exists(_.contains("overflow")))
    })
  }

  test("FileEdited positions count toward both pending and subscriber byte budgets") {
    val positions = Vector.tabulate(FilesystemWriteToolDefinition.MaxEdits)(i => AppliedEdit(Int.MaxValue - i, 1))
    val output = FileEdited(FunctionCallId.unsafe("edit-1"), "file", positions, WorkspaceContext.Here)
    val result = Message(root.data.copy(payload = MessagePayload.ToolOutput(output)))
    val header = EventMessage.from(result)
    run(for {
      events <- OrchestrationEvents.make
      subscriber <- events.subscribe
      single <- events.begin(Seq(result))
      _ <- events.pending(single)
      delivered <- subscriber.take
      _ <- events.complete(single, confirmed = false, Chunk.empty)
      _ <- subscriber.take
      batch <- events.begin(Seq.fill(512)(result))
      bootstrap <- events.subscribe.either
      _ <- events.pending(batch.copy(messages = Seq.fill(batch.messages.size)(header.copy(appliedEdits = None))))
      control <- subscriber.take
      _ <- events.pending(batch)
      failure <- subscriber.check.either
      _ <- events.complete(batch, confirmed = false, Chunk.empty)
      _ <- subscriber.close
    } yield {
      assertEquals(delivered.change, single)
      assertEquals(header.appliedEdits, Some(positions))
      assert(bootstrap.left.exists(_.contains("capacity")))
      assert(control.change.isInstanceOf[EventUpdate.Pending])
      assert(failure.left.exists(_.contains("overflow")))
    })
  }

  test("tool call IDs are included in pending and queued event header budgets") {
    val call =
      FunctionCall(FunctionCallId.unsafe("\"" * 400000), FunctionKey.bloodcode, "{}", workspace = WorkspaceContext.Here)
    val message = Message(root.data.copy(payload = MessagePayload.ToolCall(call)))
    run(for {
      events <- OrchestrationEvents.make
      subscriber <- events.subscribe
      pending <- events.begin(Seq(message))
      bootstrap <- events.subscribe.either
      _ <- events.pending(pending)
      failure <- subscriber.check.either
      _ <- events.complete(pending, confirmed = false, Chunk.empty)
      _ <- subscriber.close
    } yield {
      assert(bootstrap.left.exists(_.contains("capacity")))
      assert(failure.left.exists(_.contains("overflow")))
    })
  }

  for (cause, contentLength, offers, queuedEvents) <- List(
      ("event_too_large", 400000, 1, 0),
      ("queued_bytes_limit", 100000, 4, 3),
      ("queued_events_limit", 10, OrchestrationEvents.MaxQueuedEvents + 1, OrchestrationEvents.MaxQueuedEvents)
    )
  do
    test(s"overflow diagnostics identify $cause once without exposing message contents") {
      val logs = new CopyOnWriteArrayList[String]()
      val capture = ZLogger.default.map(line => { logs.add(line); () })
      val (subscriptionId, streamId, failure, takeFailure) = run(ZIO.scoped(for {
        _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
        updates <- OrchestrationEvents.make
        subscriber <- updates.subscribe(EventScope.Session(id))
        message = Message(
          root.data.copy(agentId = AgentId("x" * contentLength), payload = MessagePayload.User("PRIVATE_TRANSCRIPT"))
        )
        origin = Some(EventOrigin(id))
        pending <- updates.begin(Chunk(message), origin)
        _ <- ZIO.foreachDiscard(1 to offers)(_ => updates.pending(pending, origin))
        failure <- subscriber.check.either
        takeFailure <- subscriber.take.either
        // A failed subscriber may still receive publications until socket cleanup; do not log each one.
        _ <- ZIO.foreachDiscard(1 to 3)(_ => updates.pending(pending, origin))
        _ <- updates.complete(pending, false, Chunk.empty, origin)
        _ <- subscriber.close
      } yield (subscriber.id, updates.streamId, failure, takeFailure)))
      assertEquals(failure, Left("Event buffer overflow; reconnect and resubscribe"))
      assertEquals(takeFailure, Left("Event buffer overflow; reconnect and resubscribe"))
      val warnings = logs.asScala.filter(_.contains("Event subscription buffer overflow")).toVector
      assertEquals(warnings.size, 1)
      val warning = warnings.head
      List(
        "level=WARN",
        s"cause=$cause",
        s"subscriptionId=$subscriptionId",
        s"streamId=$streamId",
        "scope=session",
        "graph-session",
        s"sequence=$offers",
        "eventType=pending",
        "messageCount=1",
        "sessionCount=0",
        "estimatedEventBytes=",
        "estimatedQueuedBytes=",
        s"maxQueuedBytes=${OrchestrationEvents.MaxQueuedBytes}",
        s"sampledQueuedEvents=$queuedEvents",
        s"maxQueuedEvents=${OrchestrationEvents.MaxQueuedEvents}"
      ).foreach(field => assert(warning.contains(field), s"Missing $field in $warning"))
      assert(!logs.asScala.exists(_.contains("PRIVATE_TRANSCRIPT")))
    }

  test("healthy delivery below the byte and count limits emits no overflow warnings") {
    val logs = new CopyOnWriteArrayList[String]()
    val capture = ZLogger.default.map(line => { logs.add(line); () })
    run(ZIO.scoped(for {
      _ <- (Runtime.removeDefaultLoggers >>> Runtime.addLogger(capture)).build
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      pending <- updates.begin(Chunk(root))
      _ <- ZIO.foreachDiscard(1 to OrchestrationEvents.MaxQueuedEvents + 1) { _ =>
        updates.pending(pending) *> subscriber.take
      }
      _ <- updates.complete(pending, false, Chunk.empty)
      _ <- subscriber.take
      _ <- subscriber.check
      _ <- subscriber.close
    } yield ()))
    assert(!logs.asScala.exists(_.contains("Event subscription buffer overflow")))
  }

  for assistantEnrolled <- List(true, false) do
    test(
      s"audit one plain managed turn with assistantEnrolled=$assistantEnrolled across both feeds using a real FIFO marker"
    ) {
      val human = AgentId("audit-human")
      val marker = AgentId("audit-marker")
      def throughMarker(subscription: OrchestrationEvents.Subscription): IO[String, List[SequencedEventUpdate]] = {
        def loop(events: List[SequencedEventUpdate]): IO[String, List[SequencedEventUpdate]] =
          subscription.take.flatMap { event =>
            val all = events :+ event
            event.change match {
              case EventUpdate.Confirmed(_, _, sessions) if sessions.exists(_.agentIds.contains(marker)) =>
                ZIO.succeed(all)
              case _ => loop(all)
            }
          }
        loop(Nil)
      }
      run(for {
        registry <- AgentCatalog.fromAgents(Chunk(new Agent[Any] {
          val id = author
          def turn(request: fmgp.yallmo.model.llm.AgentTurnRequest) = ZIO.dieMessage("No provider calls in event audit")
        }))
        _ <- registry.registerUser(human) *> registry.registerUser(marker)
        live <- OrchestratorLive.inMemory(registry)
        before <- live.createSession(id, if assistantEnrolled then Chunk(human, author) else Chunk(human))
        scoped <- live.events.subscribe(EventScope.Session(id))
        inventory <- live.events.subscribe(EventScope.Sessions)
        invocations <- Ref.make(0)
        execution = new AgentExecution[Any] {
          val agentId = author
          private[orchestration] def run(
              task: AgentTask,
              history: ManagedHistory,
              cacheKey: Option[fmgp.yallmo.model.CacheKey]
          ) =
            invocations.update(_ + 1) *> history
              .append(Chunk(MessagePayload.Assistant(task.prompt)))
              .as(AgentTurnResult(AgentResult(author, task.prompt), RunContext(executionId = None)))
        }
        turn <- live.submit(id, human, AgentTask("synthetic audit prompt"), execution)
        // A real later mutation is a FIFO barrier on each feed, not a sleep or a guess that queues have drained.
        _ <- live.addSessionAgent(id, marker)
        scopedAll <- throughMarker(scoped)
        inventoryAll <- throughMarker(inventory)
        scopedEvents = scopedAll.dropRight(2)
        inventoryEvents = inventoryAll.dropRight(1)
        count <- invocations.get
        _ <- scoped.close *> inventory.close
        _ <- ZIO.logInfo(
          s"Event audit plain turn: sessionUpdates=${scopedEvents.size} inventoryUpdates=${inventoryEvents.size} total=${scopedEvents.size + inventoryEvents.size}"
        )
      } yield {
        assertEquals(count, 1)
        assertEquals(turn.session.messages.size, 2)
        assertEquals(scopedEvents.size, if assistantEnrolled then 6 else 8)
        assertEquals(inventoryEvents.size, if assistantEnrolled then 2 else 3)
        assertEquals(scopedEvents.size + inventoryEvents.size, if assistantEnrolled then 8 else 11)
        assert(turn.session.agentIds.contains(author))
        assertEquals(
          scopedEvents.map(_.sequence),
          (scoped.startSequence + 1 until scopedAll(scopedEvents.size).sequence).toList
        )
        assertEquals(
          inventoryEvents.map(_.sequence),
          (inventory.startSequence + 1 until inventoryAll(inventoryEvents.size).sequence).toList
        )
        val canonical = scopedEvents.collect { case SequencedEventUpdate(_, EventUpdate.Confirmed(_, _, sessions), _) =>
          sessions
        }.flatten
        var previous = EventSession.from(before, 0L)
        var unchanged = 0
        canonical.foreach { update =>
          val selected = update.copy(revision = 0L)
          if selected == previous then unchanged += 1
          previous = selected
        }
        assertEquals(canonical.size, if assistantEnrolled then 2 else 3)
        assertEquals(unchanged, 0)
        println(
          s"Event audit classification: canonicalConfirmations=${canonical.size} unchangedSessionConfirmations=$unchanged emptyPending=${scopedEvents
              .count(_.change match { case EventUpdate.Pending(_, messages) => messages.isEmpty; case _ => false })}"
        )
        assert(inventoryEvents.forall(_.change match {
          case EventUpdate.Confirmed(_, messages, sessions) => messages.isEmpty && sessions.nonEmpty
          case _                                            => false
        }))
        val observations = scopedEvents.flatMap(_.change match {
          case EventUpdate.Pending(_, messages)      => messages.map(_.id)
          case EventUpdate.Confirmed(_, messages, _) => messages.map(_.id)
          case _                                     => Nil
        })
        assertEquals(observations.toSet, turn.session.messages.map(_.id).toSet)
        assertEquals(scopedEvents.flatMap(_.origin.flatMap(_.turnId)).distinct.size, 1)
      })
    }

  test("StorageEvents keeps no-op participant results and errors without publishing; real enrollment still publishes") {
    val participant = AgentId("new-participant")
    val missing = SessionId.unsafe("missing")
    run(for {
      base <- StorageInMemory.make
      before <- base.createSession(id, Chunk(author))
      updates <- OrchestrationEvents.make
      scoped <- updates.subscribe(EventScope.Session(id))
      inventory <- updates.subscribe(EventScope.Sessions)
      reject <- Ref.make(false)
      calls <- Ref.make(0)
      storage = new StorageEvents(
        new StorageProbe(base) {
          override def addSessionAgent(id: SessionId, agent: AgentId) = calls.update(_ + 1) *> reject.get.flatMap {
            case true  => ZIO.fail(problem)
            case false => base.addSessionAgent(id, agent)
          }
        },
        updates
      )
      first <- storage.addSessionAgent(id, author)
      second <- storage.addSessionAgent(id, author)
      absent <- storage.addSessionAgent(missing, author).either
      _ <- reject.set(true)
      rejected <- storage.addSessionAgent(id, author).either
      _ <- reject.set(false)
      enrolled <- storage.addSessionAgent(id, participant)
      // This genuinely new participant is also the FIFO marker for every preceding no-op/error.
      pending <- scoped.take
      confirmed <- scoped.take
      metadata <- inventory.take
      attempts <- calls.get
      _ <- scoped.close *> inventory.close
    } yield {
      assertEquals(first, before)
      assertEquals(second, before)
      assertEquals(absent, Left(YallmoError.SessionNotFound(missing)))
      assertEquals(rejected, Left(problem))
      assertEquals(attempts, 4)
      assertEquals(enrolled.agentIds, before.agentIds :+ participant)
      assertEquals(pending.sequence, scoped.startSequence + 1)
      assertEquals(confirmed.sequence, scoped.startSequence + 2)
      assertEquals(metadata.sequence, inventory.startSequence + 1)
      assert(pending.change.isInstanceOf[EventUpdate.Pending])
      val canonical = confirmed.change.asInstanceOf[EventUpdate.Confirmed]
      assertEquals(canonical.sessions.map(_.agentIds), Chunk(enrolled.agentIds))
      assertEquals(metadata.change, canonical)
    })
  }

  test("OrchestratorLive validates an already-enrolled participant before the storage no-op") {
    val unknown = AgentId("unknown-enrolled")
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(unknown))
      registry <- AgentCatalog.fromAgents(Chunk.empty[Agent[Any]])
      live <- OrchestratorLive.make(base, registry)
      expected <- registry.validateAuthor(unknown).either
      actual <- live.addSessionAgent(id, unknown).either
      saved <- base.loadSession(id)
    } yield {
      assert(expected.isLeft)
      assertEquals(actual.left.toOption, expected.left.toOption)
      assertEquals(saved.agentIds, Chunk(unknown))
    })
  }

  test("inventory delivers only confirmed metadata, with contiguous local sequences and no message retention") {
    run(for {
      base <- StorageInMemory.make
      updates <- OrchestrationEvents.make
      inventory <- updates.subscribe(EventScope.Sessions)
      storage = new StorageEvents(base, updates)
      _ <- storage.createSession(id, Chunk(author))
      _ <- storage.putMessagesAndUpdateSession(id, None, Chunk(root, child))
      _ <- storage.putMessage(Message(root.data.copy(payload = MessagePayload.User("not-in-inventory"))))
      _ <- storage.addSessionAgent(id, AgentId("participant"))
      events <- ZIO.collectAll(List.fill(3)(inventory.take))
      pending <- inventory.takePendingObservations
      _ <- inventory.check
      _ <- inventory.close
    } yield {
      assert(pending.isEmpty)
      assertEquals(events.map(_.sequence), (inventory.startSequence + 1 to inventory.startSequence + 3).toList)
      val changes = events.map(_.change.asInstanceOf[EventUpdate.Confirmed])
      assert(changes.forall(_.messages.isEmpty))
      assertEquals(changes.map(_.sessions.head.messageCount), List(0L, 2L, 2L))
      assert(changes.last.sessions.head.agentIds.contains(AgentId("participant")))
    })
  }

  test("large existing ancestry is not resent for a tiny append or metadata-only mutation") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      large = Message(root.data.copy(payload = MessagePayload.User("PRIVATE_HISTORY" + "x" * 400000)))
      _ <- base.putMessagesAndUpdateSession(id, None, Chunk(large))
      updates <- OrchestrationEvents.make
      scoped <- updates.subscribe(EventScope.Session(id))
      storage = new StorageEvents(base, updates)
      tiny = Message(child.data.copy(parentId = Some(large.id)))
      _ <- storage.putMessagesAndUpdateSession(id, Some(large.id), Chunk(tiny))
      pending <- scoped.take
      confirmed <- scoped.take
      _ <- storage.addSessionAgent(id, AgentId("participant"))
      _ <- scoped.take
      metadata <- scoped.take
      _ <- scoped.check
      _ <- scoped.close
    } yield {
      assertEquals(pending.change.asInstanceOf[EventUpdate.Pending].messages.map(_.id), Chunk(tiny.id))
      val delta = confirmed.change.asInstanceOf[EventUpdate.Confirmed]
      assertEquals(delta.messages.map(_.id), Chunk(tiny.id))
      assertEquals(delta.sessions.head.messageCount, 2L)
      assert(metadata.change.asInstanceOf[EventUpdate.Confirmed].messages.isEmpty)
    })
  }

  test("concurrent immutable puts retain both bootstrap observations without blocking a session append") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      updates <- OrchestrationEvents.make
      entered <- Queue.unbounded[Message]
      release <- Promise.make[Nothing, Unit]
      storage = new StorageEvents(
        new StorageProbe(base) {
          override def putMessage(message: Message) =
            entered.offer(message) *> release.await *> base.putMessage(message)
        },
        updates
      )
      other = Message(root.data.copy(timestamp = Instant.ofEpochSecond(2)))
      first <- storage.putMessage(root).fork
      second <- storage.putMessage(other).fork
      _ <- entered.take *> entered.take
      subscriber <- updates.subscribe
      bootstrap <- subscriber.takePending
      appended <- storage.putMessagesAndUpdateSession(id, None, Chunk(root))
      _ <- release.succeed(())
      _ <- first.join *> second.join
      _ <- subscriber.close
    } yield {
      assertEquals(bootstrap.flatMap(_.messages).map(_.id).toSet, Set(root.id, other.id))
      assertEquals(appended.messages, Chunk(root))
    })
  }

  test("lost session CAS acknowledgement publishes recovered canonical head with a new revision") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      _ <- base.putMessagesAndUpdateSession(id, None, Chunk(root, child))
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      storage = new StorageEvents(
        new StorageProbe(base) {
          override def compareAndSetSessionHead(id: SessionId, expected: Option[MessageId], head: Option[MessageId]) =
            base.compareAndSetSessionHead(id, expected, head) *> ZIO.fail(problem)
        },
        updates
      )
      result <- storage.compareAndSetSessionHead(id, Some(child.id), Some(root.id)).either
      _ <- subscriber.take
      event <- subscriber.take
      _ <- subscriber.close
    } yield {
      assertEquals(result, Left(problem))
      val confirmed = event.change.asInstanceOf[EventUpdate.Confirmed]
      assertEquals(confirmed.sessions.head.head, Some(root.id))
      assertEquals(confirmed.sessions.head.revision, event.sequence)
    })
  }

  test("bounded concurrent pending state rejects bootstrap until every untracked operation settles") {
    run(for {
      updates <- OrchestrationEvents.make
      pending <- ZIO.foreach(1 to OrchestrationEvents.MaxPendingEvents + 2)(_ => updates.begin(Chunk(root)))
      rejected <- updates.subscribe.either
      _ <- updates.complete(pending.head, true, Chunk.empty)
      stillRejected <- updates.subscribe.either
      _ <- updates.complete(pending.last, true, Chunk.empty)
      oneLeft <- updates.subscribe.either
      _ <- updates.complete(pending(pending.size - 2), true, Chunk.empty)
      ready <- updates.subscribe
      bootstrap <- ready.takePending
      _ <- ready.close
    } yield {
      assert(rejected.isLeft)
      assert(stillRejected.isLeft)
      assert(oneLeft.isLeft)
      assertEquals(bootstrap.size, OrchestrationEvents.MaxPendingEvents - 1)
    })
  }

  test("large tool names count toward public-byte bounds even when arguments and content are tiny") {
    run(for {
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      message = Message(
        root.data.copy(payload =
          MessagePayload.ToolCall(
            FunctionCall(
              FunctionCallId.unsafe("call"),
              FunctionKey.unsafe("t" * 800000),
              "{}",
              workspace = WorkspaceContext.Here
            )
          )
        )
      )
      pending <- updates.begin(Chunk(message))
      _ <- updates.pending(pending)
      failure <- subscriber.check.either
      rejected <- updates.subscribe.either
      _ <- updates.complete(pending, false, Chunk.empty)
      _ <- subscriber.close
      ready <- updates.subscribe
      bootstrap <- ready.takePending
      _ <- ready.close
    } yield {
      assert(failure.isLeft)
      assert(rejected.isLeft)
      assert(bootstrap.isEmpty)
    })
  }

  test("interruption during failed-ack recovery invalidates the feed and releases the session gate") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      reading <- Promise.make[Nothing, Unit]
      firstRead <- Ref.make(true)
      storage = new StorageEvents(
        new StorageProbe(base) {
          override def addSessionAgent(id: SessionId, author: AgentId) = { val _ = (id, author); ZIO.fail(problem) }
          override def loadSession(id: SessionId) = firstRead.getAndSet(false).flatMap {
            case true  => base.loadSession(id)
            case false => reading.succeed(()) *> ZIO.never
          }
        },
        updates
      )
      writer <- storage.addSessionAgent(id, AgentId("new-participant")).fork
      _ <- reading.await
      _ <- subscriber.take
      exit <- writer.interrupt
      event <- subscriber.take
      _ <- updates.snapshot(base.listMessages)
      _ <- subscriber.close
    } yield {
      assert(exit.isInterrupted)
      assert(event.change.isInstanceOf[EventUpdate.Uncertain])
    })
  }

  test("payload overflow and closed subscriptions release waiters without affecting another master") {
    run(for {
      updates <- OrchestrationEvents.make
      other <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      waiter <- subscriber.take.fork
      huge = Message(
        MessageData(
          AgentId("x" * OrchestrationEvents.MaxQueuedBytes.toInt),
          None,
          Instant.EPOCH,
          MessagePayload.User("private")
        )
      )
      pending <- updates.begin(Chunk(huge))
      rejected <- updates.subscribe.either
      _ <- updates.pending(pending)
      failure <- waiter.await
      _ <- updates.complete(pending, false, Chunk.empty)
      _ <- subscriber.close
      isolated <- other.subscribe
      clean <- isolated.check.either
      _ <- isolated.close
    } yield {
      assert(rejected.isLeft)
      assert(failure.isFailure)
      assertEquals(clean, Right(()))
      assertNotEquals(updates.streamId, other.streamId)
    })
  }

  test("session scope follows shared ancestry, CAS conflicts, A to B to A and participant changes without false gaps") {
    val shared = SessionId.unsafe("shared")
    val unrelated = SessionId.unsafe("unrelated")
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      _ <- base.putMessagesAndUpdateSession(id, None, Chunk(root, child))
      updates <- OrchestrationEvents.make
      scoped <- updates.subscribe(EventScope.Session(shared))
      storage = new StorageEvents(base, updates)
      _ <- storage.createSession(unrelated, Chunk(author))
      _ <- storage.putMessage(Message(root.data.copy(payload = MessagePayload.User("standalone"))))
      _ <- storage.fork(child.id, shared)
      _ <- storage.addSessionAgent(id, AgentId("not-shared"))
      _ <- storage.compareAndSetSessionHead(shared, Some(child.id), Some(root.id))
      conflict <- storage.compareAndSetSessionHead(shared, Some(child.id), None).either
      _ <- storage.compareAndSetSessionHead(shared, Some(root.id), Some(child.id))
      _ <- storage.addSessionAgent(shared, AgentId("participant"))
      events <- ZIO.collectAll(List.fill(10)(scoped.take))
      _ <- scoped.close
    } yield {
      assert(conflict.isLeft)
      assertEquals(events.map(_.sequence), (scoped.startSequence + 1 to scoped.startSequence + 10).toList)
      val canonical = events.collect {
        case event if event.change.isInstanceOf[EventUpdate.Confirmed] =>
          event.change.asInstanceOf[EventUpdate.Confirmed]
      }
      assertEquals(
        canonical.map(_.messages.map(_.id)),
        List(
          Chunk(root.id, child.id),
          Chunk.empty,
          Chunk.empty,
          Chunk(child.id),
          Chunk.empty
        )
      )
      assert(canonical.forall(_.sessions.map(_.id) == Chunk(shared)))
      assert(canonical.map(_.sessions.head.revision).sliding(2).forall(pair => pair.head < pair.last))
      assert(canonical.last.sessions.head.agentIds.contains(AgentId("participant")))
      assert(events.forall(_.origin.exists(_.sessionId == shared)))
      assert(canonical.last.sessions.head.revision > events.last.sequence)
    })
  }

  test("scoped pre-registration pending captures only its concurrent execution context and reconciles uncertainty") {
    val other = SessionId.unsafe("other-context")
    run(for {
      base <- StorageInMemory.make
      updates <- OrchestrationEvents.make
      entered <- Queue.unbounded[Unit]
      release <- Promise.make[Nothing, Unit]
      storage = new StorageEvents(
        new StorageProbe(base) {
          override def putMessage(message: Message) = entered.offer(()) *> release.await *> ZIO.fail(problem)
        },
        updates
      )
      first <- updates.executionOrigin
        .locally(Some(EventOrigin(id, Some("turn-one"))))(storage.putMessage(root))
        .either
        .fork
      second <- updates.executionOrigin
        .locally(Some(EventOrigin(other, Some("turn-two"))))(storage.putMessage(root))
        .either
        .fork
      _ <- entered.take *> entered.take
      scoped <- updates.subscribe(EventScope.Session(id))
      bootstrap <- scoped.takePendingObservations
      context <- updates.executionOrigin.get
      _ <- release.succeed(())
      _ <- first.join *> second.join
      event <- scoped.take
      terminal <- event.change match {
        case _: EventUpdate.Pending => scoped.take
        case _                      => ZIO.succeed(event)
      }
      _ <- scoped.close
      fresh <- updates.subscribe(EventScope.Session(id))
      empty <- fresh.takePendingObservations
      _ <- fresh.close
    } yield {
      assertEquals(context, None)
      assertEquals(bootstrap.map(_.origin), Chunk(Some(EventOrigin(id, Some("turn-one")))))
      assertEquals(bootstrap.head.change.messages, Chunk(EventMessage.from(root)))
      assertEquals(terminal.change, EventUpdate.Uncertain(bootstrap.head.change.operationId))
      assertEquals(terminal.origin, bootstrap.head.origin)
      assert(empty.isEmpty)
    })
  }

  test(
    "managed writer fibers stream real prompt, call, output and reply before terminal completion with isolated origins"
  ) {
    val other = SessionId.unsafe("second-turn")
    val key = FunctionKey.unsafe("event-probe")
    def throughReply(subscription: OrchestrationEvents.Subscription): IO[String, List[SequencedEventUpdate]] = {
      def loop(events: List[SequencedEventUpdate]): IO[String, List[SequencedEventUpdate]] = subscription.take.flatMap {
        next =>
          val all = events :+ next
          next.change match {
            case EventUpdate.Confirmed(_, messages, sessions)
                if messages.exists(_.role == "assistant") && sessions.exists(_.messageCount == 4L) =>
              ZIO.succeed(all)
            case _ => loop(all)
          }
      }
      loop(Nil)
    }
    run(for {
      registry <- AgentCatalog.fromAgents(Chunk(new Agent[Any] {
        val id = author
        def turn(request: fmgp.yallmo.model.llm.AgentTurnRequest) =
          ZIO.dieMessage("No provider calls in event tests")
      }))
      live <- OrchestratorLive.inMemory(registry)
      firstSub <- live.events.subscribe(EventScope.Session(id))
      secondSub <- live.events.subscribe(EventScope.Session(other))
      _ <- live.createSession(id, Chunk(author)) *> live.createSession(other, Chunk(author))
      execution = new AgentExecution[Any] {
        val agentId = author
        private[orchestration] def run(
            task: AgentTask,
            history: ManagedHistory,
            cacheKey: Option[fmgp.yallmo.model.CacheKey]
        ) = for {
          initial <- history.messages
          origin <- live.events.executionOrigin.get
          saved <- live.loadSession(origin.get.sessionId)
          _ <- ZIO.succeed(assertEquals(saved.messages, initial))
          _ <- live.invoke(
            Message(MessageData(author, None, Instant.EPOCH, MessagePayload.User("independent-" + task.prompt))),
            new AgentInvocation[Any] {
              val agentId = author
              private[orchestration] def invoke(input: MessagePayload) =
                ZIO.succeed(InvocationOutput(MessagePayload.Assistant(input.contentStr)))
            }
          )
          _ <- history.append(
            Chunk(
              MessagePayload.ToolCall(
                FunctionCall(FunctionCallId.unsafe(task.prompt), key, "{}", workspace = WorkspaceContext.Here)
              )
            )
          )
          _ <- history.append(
            Chunk(
              MessagePayload.ToolOutput(
                FunctionGenericOutput(
                  FunctionCallId.unsafe(task.prompt),
                  key,
                  task.prompt,
                  workspace = WorkspaceContext.Here
                )
              )
            )
          )
          _ <- history.append(Chunk(MessagePayload.Assistant(task.prompt)))
          result <- ZIO.never
        } yield result
      }
      first <- live.submit(id, author, AgentTask("first"), execution).fork
      second <- live.submit(other, author, AgentTask("second"), execution).fork
      observations <- throughReply(firstSub).zipPar(throughReply(secondSub))
      firstTerminal <- first.poll
      secondTerminal <- second.poll
      _ <- first.interrupt *> second.interrupt
      _ <- firstSub.close *> secondSub.close
    } yield {
      assertEquals(firstTerminal, None)
      assertEquals(secondTerminal, None)
      List((id, observations._1), (other, observations._2)).foreach { (session, events) =>
        val pending = events.collect {
          case event if event.change.isInstanceOf[EventUpdate.Pending] =>
            event.change.asInstanceOf[EventUpdate.Pending].messages
        }.flatten
        assertEquals(pending.map(_.role), List("user", "tool_call", "tool_result", "assistant"))
        assert(pending.forall(_.content.isEmpty))
        assertEquals(pending.map(_.id).distinct.size, 4)
        assert(events.forall(_.origin.exists(_.sessionId == session)))
        assertEquals(events.map(_.sequence), (events.head.sequence to events.last.sequence).toList)
        assertEquals(events.flatMap(_.origin.flatMap(_.turnId)).distinct.size, 1)
      }
      assertNotEquals(observations._1.last.origin.get.turnId, observations._2.last.origin.get.turnId)
    })
  }

  test("origin metadata participates in retained-pending and subscriber byte limits") {
    run(for {
      updates <- OrchestrationEvents.make
      scoped <- updates.subscribe(EventScope.Session(id))
      origin = Some(EventOrigin(id, Some("x" * 400000)))
      operation <- updates.begin(Chunk(root), origin)
      rejected <- updates.subscribe(EventScope.Session(id)).either
      _ <- updates.pending(operation, origin)
      overflow <- scoped.check.either
      _ <- updates.complete(operation, false, Chunk.empty, origin)
      _ <- scoped.close
      fresh <- updates.subscribe(EventScope.Session(id))
      pending <- fresh.takePendingObservations
      _ <- fresh.close
    } yield {
      assert(rejected.isLeft)
      assert(overflow.isLeft)
      assert(pending.isEmpty)
    })
  }

  test("a diverged managed turn confirms stored side branches without claiming they are canonical") {
    run(for {
      registry <- AgentCatalog.fromAgents(Chunk(new Agent[Any] {
        val id = author
        def turn(request: fmgp.yallmo.model.llm.AgentTurnRequest) = ZIO.dieMessage("No providers")
      }))
      live <- OrchestratorLive.inMemory(registry)
      _ <- live.createSession(id, Chunk(author))
      scoped <- live.events.subscribe(EventScope.Session(id))
      execution = new AgentExecution[Any] {
        val agentId = author
        private[orchestration] def run(
            task: AgentTask,
            history: ManagedHistory,
            cacheKey: Option[fmgp.yallmo.model.CacheKey]
        ) =
          live.append(id, author, Chunk(MessagePayload.User("competitor"))) *>
            history.append(Chunk(MessagePayload.Assistant("side-branch"))) *> ZIO.never
      }
      turn <- live.submit(id, author, AgentTask("prompt"), execution).fork
      observed <- {
        def loop(events: List[SequencedEventUpdate], sideBranchSeen: Boolean): IO[String, List[SequencedEventUpdate]] =
          scoped.take.flatMap { event =>
            val all = events :+ event
            event.change match {
              case EventUpdate.Confirmed(_, messages, sessions) =>
                if sideBranchSeen && sessions.nonEmpty then ZIO.succeed(all)
                else loop(all, sideBranchSeen || (messages.exists(_.role == "assistant") && sessions.isEmpty))
              case _ => loop(all, sideBranchSeen)
            }
          }
        loop(Nil, false)
      }
      canonical <- live.loadSession(id)
      _ <- turn.interrupt *> scoped.close
    } yield {
      val objectConfirmation = observed.collectFirst {
        case SequencedEventUpdate(_, confirmation: EventUpdate.Confirmed, _)
            if confirmation.messages.exists(_.role == "assistant") =>
          confirmation
      }.get
      assert(objectConfirmation.sessions.isEmpty)
      val pointer = observed.last.change.asInstanceOf[EventUpdate.Confirmed]
      assertEquals(pointer.sessions.head.head, canonical.messages.lastOption.map(_.id))
      assert(pointer.messages.isEmpty) // Unchanged canonical head does not retransmit known ancestry.
      assert(!pointer.messages.exists(_.role == "assistant"))
    })
  }

  test("scoped rebase publication carries previously unseen copied ancestors and missing targets never become heads") {
    run(for {
      base <- StorageInMemory.make
      registry <- AgentCatalog.fromAgents(Chunk(new Agent[Any] {
        val id = author
        def turn(request: fmgp.yallmo.model.llm.AgentTurnRequest) = ZIO.dieMessage("No providers")
      }))
      live <- OrchestratorLive.make(base, registry)
      _ <- live.createSession(id, Chunk(author))
      _ <- live.storage.putMessagesAndUpdateSession(id, None, Chunk(root, child))
      scoped <- live.events.subscribe(EventScope.Session(id))
      copies <- live.rebase(root.id, child.id, None)
      _ <- live.storage.compareAndSetSessionHead(id, Some(child.id), Some(copies.last.id))
      missing <- live.storage
        .compareAndSetSessionHead(id, Some(copies.last.id), Some(MessageId.sha256("absent")))
        .either
      events <- ZIO.collectAll(List.fill(4)(scoped.take))
      _ <- scoped.close
    } yield {
      assert(missing.isLeft)
      val confirmed = events.collect { case SequencedEventUpdate(_, change: EventUpdate.Confirmed, _) => change }
      assertEquals(copies.size, 1)
      assertEquals(copies.head.parentId, None)
      assertNotEquals(copies.head.id, child.id)
      assertEquals(confirmed.map(_.messages.map(_.id)), List(copies.map(_.id), Seq.empty))
      assert(confirmed.forall(_.sessions.head.head.contains(copies.last.id)))
      assertEquals(events.map(_.sequence), (scoped.startSequence + 1 to scoped.startSequence + 4).toList)
    })
  }

  test("scoped canonical ancestry excludes large bodies before queue retention") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      huge = Message(root.data.copy(payload = MessagePayload.User("x" * 400000)))
      _ <- base.putMessage(huge)
      updates <- OrchestrationEvents.make
      scoped <- updates.subscribe(EventScope.Session(id))
      storage = new StorageEvents(base, updates)
      saved <- storage.compareAndSetSessionHead(id, None, Some(huge.id))
      overflow <- scoped.check.either
      _ <- scoped.close
    } yield {
      assertEquals(saved.messages, Chunk(huge))
      assert(overflow.isRight)
    })
  }

  test("info and archive changes publish canonical metadata without inventing message appends") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      _ <- base.putMessagesAndUpdateSession(id, None, Chunk(root))
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      storage = new StorageEvents(base, updates)
      updated <- storage.updateSessionInfo(id, 0L, Some(SessionInfo(title = Some("New title"))))
      pending <- subscriber.take
      terminal <- subscriber.take
      archived <- storage.setSessionArchived(id, 1L, true)
      archivePending <- subscriber.take
      archiveTerminal <- subscriber.take
      _ <- subscriber.close
    } yield {
      assertEquals(pending.change, EventUpdate.Pending(operationId(pending), Chunk.empty))
      assertEquals(
        terminal.change,
        EventUpdate.Confirmed(operationId(pending), Chunk.empty, Chunk(EventSession.from(updated, terminal.sequence)))
      )
      assertEquals(
        archiveTerminal.change,
        EventUpdate.Confirmed(
          operationId(archivePending),
          Chunk.empty,
          Chunk(EventSession.from(archived, archiveTerminal.sequence))
        )
      )
      assertEquals(updated.messages, archived.messages)
      assertEquals(archived.meta.map(_.revision), Some(2L))
    })
  }

  test("descriptive session info participates in subscriber byte accounting") {
    run(for {
      base <- StorageInMemory.make
      _ <- base.createSession(id, Chunk(author))
      updates <- OrchestrationEvents.make
      subscriber <- updates.subscribe
      storage = new StorageEvents(base, updates)
      saved <- storage.updateSessionInfo(
        id,
        0L,
        Some(SessionInfo(goals = Some("x" * (OrchestrationEvents.MaxQueuedBytes.toInt + 1))))
      )
      overflow <- subscriber.check.either
      _ <- subscriber.close
    } yield {
      assertEquals(saved.meta.map(_.revision), Some(1L))
      assert(overflow.isLeft)
    })
  }

  private def operationId(event: SequencedEventUpdate): String = event.change match {
    case EventUpdate.Pending(id, _) => id
    case _                          => fail("Expected pending event")
  }

  private def run[A](effect: ZIO[Any, Any, A]): A = Unsafe.unsafe { unsafe ?=>
    Runtime.default.unsafe
      .run(effect.timeoutFail(new AssertionError("OrchestrationEventsSuite timed out"))(10.seconds))
      .getOrThrowFiberFailure()
  }

  private class StorageProbe(base: Storage) extends Storage {
    override def getMessage(id: MessageId) = base.getMessage(id)
    def listMessages = base.listMessages
    def putMessage(message: Message) = base.putMessage(message)
    def listBlobIds = base.listBlobIds
    def listSessions = base.listSessions
    def createSession(id: SessionId, authors: Seq[AgentId]) = base.createSession(id, authors)
    def createSession(id: SessionId, agents: Seq[AgentId], info: Option[SessionInfo]) =
      base.createSession(id, agents, info)
    def updateSessionInfo(id: SessionId, revision: Long, info: Option[SessionInfo]) =
      base.updateSessionInfo(id, revision, info)
    def setSessionArchived(id: SessionId, revision: Long, archived: Boolean) =
      base.setSessionArchived(id, revision, archived)
    def loadSession(id: SessionId) = base.loadSession(id)
    def addSessionAgent(id: SessionId, author: AgentId) = base.addSessionAgent(id, author)
    def putMessagesAndUpdateSession(id: SessionId, expected: Option[MessageId], messages: Seq[Message]) =
      base.putMessagesAndUpdateSession(id, expected, messages)
    def compareAndSetSessionHead(id: SessionId, expected: Option[MessageId], head: Option[MessageId]) =
      base.compareAndSetSessionHead(id, expected, head)
    def fork(at: MessageId, target: SessionId) = base.fork(at, target)
    def putBlob(blob: Blob) = base.putBlob(blob)
    def getBlob(id: BlobId) = base.getBlob(id)
    def readBlob(id: BlobId, timeout: Duration) = base.readBlob(id, timeout)
    def beginBlobUpload(id: BlobId, size: Long) = base.beginBlobUpload(id, size)
  }
}
