package fmgp.yallmo.webharness

import fmgp.yallmo.model.{AgentId, MessageId}
import fmgp.yallmo.server.protocol.YallmoProtocol.MessageSnapshot
import java.time.Instant
import munit.FunSuite
import scala.concurrent.Future
import zio.*

final class MessageRepositorySuite extends FunSuite {
  import MessageRepository.*

  private val first =
    MessageSnapshot(
      MessageId.sha256("first"),
      AgentId("author"),
      None,
      Instant.EPOCH,
      "user",
      Some("content"),
      Chunk.empty
    )
  private val second = first.copy(id = MessageId.sha256("second"), parentId = Some(first.id))
  private val unused: MessageId => IO[Error, MessageSnapshot] = _ => ZIO.dieMessage("Unexpected RPC fetch")

  private final class Fixture(
      val context: Ref[Long],
      val events: Queue[Observation],
      read: MessageId => IO[Error, MessageSnapshot]
  ) extends Source {
    def version: UIO[Long] = context.get
    def get(id: MessageId): IO[Error, MessageSnapshot] = ZIO.suspendSucceed(read(id))
    def observe: ZIO[Scope, Nothing, Dequeue[Observation]] = ZIO.succeed(events)
  }
  private def fixture(read: MessageId => IO[Error, MessageSnapshot] = unused): ZIO[Scope, Nothing, Fixture] =
    for {
      context <- Ref.make(0L)
      events <- ZIO.acquireRelease(Queue.bounded[Observation](64))(_.shutdown)
    } yield new Fixture(context, events, read)

  private def suspended(fiber: Fiber.Runtime[?, ?]): UIO[Unit] =
    (ZIO.yieldNow *> fiber.status).repeatUntil {
      case _: Fiber.Status.Suspended => true
      case _                         => false
    }.unit

  private def run(effect: ZIO[Scope, Any, Unit]): Future[Unit] = Unsafe.unsafe { (unsafe: Unsafe) ?=>
    Runtime.default.unsafe.runToFuture(
      ZIO
        .scoped(effect)
        .mapError(error => new AssertionError(error.toString))
        .timeoutFail(new AssertionError("Message repository test timed out"))(5.seconds)
    )
  }

  test("headers are discoverable without body reads and enrich without overwriting complete cached content") {
    run(for {
      reads <- Ref.make(0)
      rpc <- fixture(_ => reads.update(_ + 1).as(first))
      repository <- MessageRepository.make(rpc)
      _ <- repository.remember(Chunk(first.copy(content = None)))
      header <- repository.getHeader(first.id)
      absent <- repository.cached(first.id)
      before <- reads.get
      full <- repository.get(first.id)
      _ <- repository.remember(Chunk(first.copy(content = None)))
      retained <- repository.cached(first.id)
      after <- reads.get
    } yield {
      assertEquals(header, Some(first.copy(content = None)))
      assertEquals(absent, None)
      assertEquals(before, 0)
      assertEquals(full, first)
      assertEquals(retained, Some(first))
      assertEquals(after, 1)
    })
  }

  test("rememberPage rejects retired versions and routes without admitting headers") {
    val firstHeader = first.copy(content = None)
    val secondHeader = second.copy(content = None)
    var active = true
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      _ <- repository.rememberPage(0L, Chunk(firstHeader), () => true)
      _ <- rpc.context.set(1L)
      stale <- repository.rememberPage(0L, Chunk(firstHeader, secondHeader), () => true).either
      baseline <- repository.revision
      admission = repository.rememberPage(1L, Chunk(firstHeader, secondHeader), () => active)
      _ <- ZIO.succeed { active = false }
      inactive <- admission.either
      rejectedIds <- repository.knownIds
      afterRejected <- repository.revision
      _ <- repository.rememberPage(1L, Chunk(secondHeader), () => true)
      acceptedIds <- repository.knownIds
      header <- repository.getHeader(second.id)
      body <- repository.cached(second.id)
    } yield {
      assertEquals(stale, Left(Error.Invalidated))
      assertEquals(inactive, Left(Error.Invalidated))
      assertEquals(rejectedIds, Chunk.empty)
      assertEquals(afterRejected, baseline)
      assertEquals(acceptedIds, Chunk(second.id))
      assertEquals(header, Some(secondHeader))
      assertEquals(body, None)
    })
  }

  test("a header and a full body in the same batch cache the complete value regardless of arrival order") {
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      _ <- repository.remember(Chunk(first.copy(content = None), first, first.copy(content = None)))
      cached <- repository.get(first.id)
      header <- repository.getHeader(first.id)
    } yield {
      assertEquals(cached, first)
      assertEquals(header, Some(first.copy(content = None)))
    })
  }

  test("omitted content does not complete an inflight read, while Some empty is a complete body") {
    val empty = first.copy(content = Some(""))
    run(for {
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      rpc <- fixture(_ => entered.succeed(()) *> release.await.as(empty))
      repository <- MessageRepository.make(rpc)
      reading <- repository.get(first.id).fork
      _ <- entered.await
      _ <- repository.remember(Chunk(first.copy(content = None)))
      pending <- reading.poll
      _ <- release.succeed(())
      complete <- reading.join
      _ <- repository.remember(Chunk(first.copy(content = None)))
      cached <- repository.get(first.id)
    } yield {
      assertEquals(pending, None)
      assertEquals(complete.content, Some(""))
      assertEquals(cached, empty)
    })
  }

  test("a header between two conflicting full values cannot mask a batch conflict") {
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      outcome <- repository
        .remember(Chunk(first, first.copy(content = None), first.copy(content = Some("different"))))
        .either
      ids <- repository.knownIds
    } yield {
      assertEquals(outcome, Left(Error.ConflictingMessage(first.id)))
      assert(ids.isEmpty)
    })
  }

  test("observed messages populate the cache without fetching content or ancestry") {
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      changes <- repository.subscribe
      _ <- rpc.events.offer(Observation(0, Chunk(second)))
      update <- changes.take
      value <- repository.get(second.id)
      parent <- repository.cached(first.id)
      ids <- repository.knownIds
    } yield {
      assertEquals(update, Change(1L, Chunk(second.id)))
      assertEquals(value, second)
      assertEquals(parent, None)
      assertEquals(ids.toSet, Set(second.id))
    })
  }

  test("effects are lazy, empty content is loaded, and repeated merges emit nothing") {
    val empty = first.copy(content = Some(""))
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      changes <- repository.subscribe
      write = repository.remember(Chunk(empty))
      clear = repository.clear
      before <- repository.knownIds
      _ <- write
      _ <- write
      added <- changes.take
      duplicate <- changes.poll
      value <- repository.get(empty.id)
      _ <- clear
      _ <- changes.take
      _ <- write
      _ <- changes.take
      _ <- clear
      reset <- changes.take
    } yield {
      assertEquals(before, Chunk.empty)
      assertEquals(added, Change(1L, Chunk(empty.id)))
      assertEquals(duplicate, None)
      assertEquals(value, empty)
      assertEquals(reset.revision, 4L)
    })
  }

  test("conflicting batches and duplicate identities are rejected without partial writes") {
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      _ <- repository.remember(Chunk(first))
      changes <- repository.subscribe
      rejected <- repository.remember(Chunk(second, first.copy(content = Some("conflict")))).either
      duplicates <- repository.remember(Chunk(second, second.copy(role = "assistant"))).either
      cached <- repository.cached(first.id)
      absent <- repository.cached(second.id)
      notification <- changes.poll
    } yield {
      assertEquals(rejected, Left(Error.ConflictingMessage(first.id)))
      assertEquals(duplicates, Left(Error.ConflictingMessage(second.id)))
      assertEquals(cached, Some(first))
      assertEquals(absent, None)
      assertEquals(notification, None)
    })
  }

  test("conflicting observations reject the whole batch without stopping later cache fills") {
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      _ <- repository.remember(Chunk(first))
      changes <- repository.subscribe
      _ <- rpc.events.offer(Observation(0, Chunk(second, first.copy(content = Some("conflict")))))
      _ <- rpc.events.offer(Observation(0, Chunk(second)))
      change <- changes.take
      existing <- repository.cached(first.id)
      added <- repository.cached(second.id)
    } yield {
      assertEquals(change, Change(2L, Chunk(second.id)))
      assertEquals(existing, Some(first))
      assertEquals(added, Some(second))
    })
  }

  test("concurrent requests share one RPC fetch and cache hits never refetch") {
    run(for {
      calls <- Ref.make(0)
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      rpc <- fixture(_ => calls.update(_ + 1) *> entered.succeed(()).unit *> release.await.as(first))
      repository <- MessageRepository.make(rpc)
      consumers <- ZIO.foreachPar(1 to 20)(_ => repository.get(first.id)).fork
      _ <- entered.await
      _ <- release.succeed(())
      values <- consumers.join
      cached <- repository.get(first.id)
      count <- calls.get
    } yield {
      assert(values.forall(_ == first))
      assertEquals(cached, first)
      assertEquals(count, 1)
    })
  }

  test("different IDs fetch sequentially without blocking cached reads") {
    run(for {
      started <- Queue.bounded[MessageId](2)
      release <- Promise.make[Nothing, Unit]
      active <- Ref.make(0)
      maximum <- Ref.make(0)
      rpc <- fixture(id =>
        (for {
          count <- active.updateAndGet(_ + 1)
          _ <- maximum.update(_.max(count))
          _ <- started.offer(id)
          _ <- ZIO.when(id == first.id)(release.await)
        } yield if id == first.id then first else second).ensuring(active.update(_ - 1))
      )
      repository <- MessageRepository.make(rpc)
      one <- repository.get(first.id).fork
      began <- started.take
      two <- repository.get(second.id).fork
      absent <- repository.cached(first.id)
      notStarted <- started.poll
      _ <- release.succeed(())
      next <- started.take
      value1 <- one.join
      value2 <- two.join
      max <- maximum.get
    } yield {
      assertEquals(began, first.id)
      assertEquals(notStarted, None)
      assertEquals(absent, None)
      assertEquals(next, second.id)
      assertEquals(value1, first)
      assertEquals(value2, second)
      assertEquals(max, 1)
    })
  }

  test("interrupting the original caller does not cancel shared repository-owned work") {
    run(for {
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      calls <- Ref.make(0)
      rpc <- fixture(_ => calls.update(_ + 1) *> entered.succeed(()).unit *> release.await.as(first))
      repository <- MessageRepository.make(rpc)
      original <- repository.get(first.id).fork
      _ <- entered.await
      _ <- original.interrupt
      other <- repository.get(first.id).fork
      _ <- release.succeed(())
      value <- other.join
      count <- calls.get
    } yield {
      assertEquals(value, first)
      assertEquals(count, 1)
    })
  }

  test("failed, missing and wrong-ID responses are not cached and may be explicitly retried") {
    run(for {
      calls <- Ref.make(0)
      rpc <- fixture(_ =>
        calls.updateAndGet(_ + 1).flatMap {
          case 1 => ZIO.fail(Error.NotFound(first.id))
          case 2 => ZIO.succeed(second)
          case 3 => ZIO.fail(Error.ReadFailed("temporarily unavailable"))
          case _ => ZIO.succeed(first)
        }
      )
      repository <- MessageRepository.make(rpc)
      missing <- repository.get(first.id).either
      wrong <- repository.get(first.id).either
      failure <- repository.get(first.id).either
      ids <- repository.knownIds
      retry <- repository.get(first.id)
    } yield {
      assertEquals(missing, Left(Error.NotFound(first.id)))
      assertEquals(wrong, Left(Error.UnexpectedMessage(first.id, second.id)))
      assertEquals(failure, Left(Error.ReadFailed("temporarily unavailable")))
      assertEquals(ids, Chunk.empty)
      assertEquals(retry, first)
    })
  }

  test("an RPC event satisfies a pending get and stops redundant source work") {
    run(for {
      entered <- Promise.make[Nothing, Unit]
      interrupted <- Promise.make[Nothing, Unit]
      rpc <- fixture(_ => (entered.succeed(()).unit *> ZIO.never).onInterrupt(interrupted.succeed(()).unit))
      repository <- MessageRepository.make(rpc)
      waiting <- repository.get(first.id).fork
      _ <- entered.await
      _ <- rpc.events.offer(Observation(0, Chunk(first)))
      value <- waiting.join
      _ <- interrupted.await
      cached <- repository.get(first.id)
    } yield {
      assertEquals(value, first)
      assertEquals(cached, first)
    })
  }

  test("lookup independently detects connection changes even if the invalidation event was dropped") {
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      _ <- repository.remember(Chunk(first))
      changes <- repository.subscribe
      _ <- rpc.context.set(1L)
      cached <- repository.cached(first.id)
      reset <- changes.take
      _ <- rpc.events.offer(Observation(0, Chunk(first)))
      _ <- rpc.events.offer(Observation(1, Chunk(second)))
      current <- changes.take
      ids <- repository.knownIds
    } yield {
      assertEquals(cached, None)
      assert(reset.cleared)
      assertEquals(current.messageIds, Chunk(second.id))
      assertEquals(ids.toSet, Set(second.id))
    })
  }

  test("late source completions cannot refill a cache from a different RPC context") {
    run(for {
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      calls <- Ref.make(0)
      rpc <- fixture(_ =>
        calls.updateAndGet(_ + 1).flatMap {
          case 1 => (entered.succeed(()).unit *> release.await.as(first)).uninterruptible
          case _ => ZIO.succeed(first)
        }
      )
      repository <- MessageRepository.make(rpc)
      old <- repository.get(first.id).either.fork
      _ <- entered.await
      _ <- rpc.context.set(1L)
      absent <- repository.cached(first.id)
      failed <- old.join
      fresh <- repository.get(first.id).fork
      _ <- suspended(fresh)
      _ <- release.succeed(())
      value <- fresh.join
      count <- calls.get
    } yield {
      assertEquals(absent, None)
      assertEquals(failed, Left(Error.Invalidated))
      assertEquals(value, first)
      assertEquals(count, 2)
    })
  }

  test("context changes during a read invalidate its result even without any other lookup") {
    run(for {
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      rpc <- fixture(_ => entered.succeed(()).unit *> release.await.as(first))
      repository <- MessageRepository.make(rpc)
      loading <- repository.get(first.id).either.fork
      _ <- entered.await
      _ <- rpc.context.set(1L)
      _ <- release.succeed(())
      failed <- loading.join
      ids <- repository.knownIds
    } yield {
      assertEquals(failed, Left(Error.Invalidated))
      assertEquals(ids, Chunk.empty)
    })
  }

  test("clear retires active loads and allows a fresh explicit fetch") {
    run(for {
      entered <- Promise.make[Nothing, Unit]
      calls <- Ref.make(0)
      rpc <- fixture(_ =>
        calls.updateAndGet(_ + 1).flatMap {
          case 1 => entered.succeed(()).unit *> ZIO.never
          case _ => ZIO.succeed(first)
        }
      )
      repository <- MessageRepository.make(rpc)
      waiting <- repository.get(first.id).either.fork
      _ <- entered.await
      _ <- repository.clear
      failed <- waiting.join
      value <- repository.get(first.id)
    } yield {
      assertEquals(failed, Left(Error.Invalidated))
      assertEquals(value, first)
    })
  }

  test("pending load admission is bounded while an existing ID can still be shared at capacity") {
    run(for {
      entered <- Promise.make[Nothing, Unit]
      full <- Promise.make[Nothing, Unit]
      rpc <- fixture(_ => entered.succeed(()).unit *> ZIO.never)
      repository <- MessageRepository.make(rpc)
      original <- repository.get(first.id).either.fork
      _ <- entered.await
      others <- ZIO
        .foreachPar(1 to 128)(index =>
          repository.get(MessageId.sha256(s"queued-$index")).either.tap {
            case Left(Error.Busy) => full.succeed(()).unit
            case _                => ZIO.unit
          }
        )
        .fork
      _ <- full.await
      shared <- repository.get(first.id).either.fork
      _ <- suspended(shared)
      _ <- repository.clear
      one <- original.join
      results <- others.join
      duplicate <- shared.join
    } yield {
      assertEquals(one, Left(Error.Invalidated))
      assertEquals(results.count(_ == Left(Error.Busy)), 1)
      assertEquals(results.count(_ == Left(Error.Invalidated)), 127)
      assertEquals(duplicate, Left(Error.Invalidated))
    })
  }

  test("source defects complete waiters and release their slot for an explicit retry") {
    run(for {
      calls <- Ref.make(0)
      rpc <- fixture(_ =>
        calls.updateAndGet(_ + 1).flatMap {
          case 1 => ZIO.dieMessage("broken source")
          case _ => ZIO.succeed(first)
        }
      )
      repository <- MessageRepository.make(rpc)
      failed <- repository.get(first.id).exit
      value <- repository.get(first.id)
    } yield {
      assert(failed.causeOption.exists(_.defects.nonEmpty))
      assertEquals(value, first)
    })
  }

  test("scope closure stops pending work, clears the cache and rejects later requests") {
    run(for {
      owner <- Scope.make
      entered <- Promise.make[Nothing, Unit]
      interrupted <- Promise.make[Nothing, Unit]
      rpc <- fixture(_ => (entered.succeed(()).unit *> ZIO.never).onInterrupt(interrupted.succeed(()).unit))
      repository <- owner.extend(MessageRepository.make(rpc))
      _ <- repository.remember(Chunk(second))
      waiting <- repository.get(first.id).exit.fork
      _ <- entered.await
      _ <- owner.close(Exit.unit)
      result <- waiting.join
      _ <- interrupted.await
      ids <- repository.knownIds
      rejected <- repository.get(second.id).either
    } yield {
      assert(result.isFailure)
      assertEquals(ids, Chunk.empty)
      assertEquals(rejected, Left(Error.Closed))
    })
  }

  test("slow observers never block writes and can detect a revision gap") {
    run(for {
      rpc <- fixture()
      repository <- MessageRepository.make(rpc)
      slow <- repository.subscribe
      fast <- repository.subscribe
      baseline <- repository.revision
      _ <- repository.remember(Chunk(first))
      initial <- fast.take
      _ <- ZIO.foreachDiscard(1 to 70)(_ => repository.clear)
      next <- slow.take
    } yield {
      assertEquals(initial.revision, baseline + 1)
      assert(next.revision > baseline + 1)
      assert(next.cleared)
    })
  }

  test("the scoped ZLayer provides one repository shared by its consumers") {
    run(for {
      rpc <- fixture()
      _ <- (for {
        writer <- ZIO.service[MessageRepository]
        _ <- writer.remember(Chunk(first))
        reader <- ZIO.service[MessageRepository]
        value <- reader.get(first.id)
      } yield assertEquals(value, first))
        .provideSomeLayer[Scope](ZLayer.succeed[Source](rpc) >>> MessageRepository.live)
    } yield ())
  }
}
