package fmgp.yallmo.rag

import munit.ZSuite
import zio.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

final class OnnxEmbeddingServiceSuite extends ZSuite {
  private def await(condition: => Boolean): UIO[Unit] =
    ZIO.succeed(condition).repeatUntil(identity).unit.timeout(5.seconds).flatMap {
      case Some(_) => ZIO.unit
      case None    => ZIO.dieMessage("native lifetime state did not advance")
    }

  testZ("caller timeout does not free actual native capacity; close cancels queued work and drains running work") {
    val gate = new OnnxEmbeddingService.NativeInference(1)
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val active = new AtomicInteger(0)
    val queuedRuns = new AtomicInteger(0)
    (for {
      running <- gate
        .run {
          active.incrementAndGet()
          entered.countDown()
          try release.await()
          finally active.decrementAndGet()
        }
        .timeout(100.millis)
        .fork
      _ <- ZIO.attemptBlocking(entered.await())
      timeout <- running.join
      _ <- ZIO.succeed(assertEquals(active.get(), 1))
      queued <- gate.run(queuedRuns.incrementAndGet()).fork
      _ <- await(gate.outstanding == 2)
      rejected <- gate.run(queuedRuns.incrementAndGet()).either
      closing <- ZIO.attemptBlocking(gate.close()).fork
      _ <- await(gate.isClosing)
      _ <- await(gate.outstanding == 1)
      before <- closing.poll
      afterClose <- gate.run(queuedRuns.incrementAndGet()).either
      _ <- ZIO.succeed(release.countDown())
      _ <- closing.join
      _ <- queued.await
    } yield {
      assertEquals(timeout, None)
      assert(rejected.isLeft && afterClose.isLeft)
      assertEquals(before, None)
      assertEquals(queuedRuns.get(), 0)
      assertEquals(active.get(), 0)
      assertEquals(gate.outstanding, 0)
    }).ensuring(ZIO.succeed(release.countDown()))
  }

  testZ("cancelled queued native work never starts, and failure releases native admission") {
    val gate = new OnnxEmbeddingService.NativeInference(1)
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val queuedRuns = new AtomicInteger(0)
    (for {
      running <- gate.run { entered.countDown(); release.await() }.fork
      _ <- ZIO.attemptBlocking(entered.await())
      queued <- gate.run(queuedRuns.incrementAndGet()).fork
      _ <- await(gate.outstanding == 2)
      _ <- queued.interrupt
      _ <- await(gate.outstanding == 1)
      _ <- ZIO.succeed(release.countDown())
      _ <- running.join
      failed <- gate.run(throw new IllegalStateException("test native failure")).either
      recovered <- gate.run(42)
      _ <- ZIO.attemptBlocking(gate.close())
    } yield {
      assert(failed.isLeft)
      assertEquals(recovered, 42)
      assertEquals(queuedRuns.get(), 0)
      assertEquals(gate.outstanding, 0)
    }).ensuring(ZIO.succeed(release.countDown()))
  }
}
