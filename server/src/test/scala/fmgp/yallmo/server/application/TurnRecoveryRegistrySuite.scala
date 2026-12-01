package fmgp.yallmo.server.application

import fmgp.yallmo.model.{AgentId, UserId}
import fmgp.yallmo.orchestration.{AgentResult, SessionId}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import munit.ZSuite
import zio.*

final class TurnRecoveryRegistrySuite extends ZSuite {
  private val owner = UserId("alice")
  private val id = "00000000-0000-0000-0000-000000000001"
  private val next = "00000000-0000-0000-0000-000000000002"
  private val success: TurnOutcome = TurnOutcome.Succeeded(
    SessionState.from(SessionSnapshot(SessionId.unsafe("test"), Chunk.empty, Chunk.empty)),
    AgentResult(AgentId("assistant"), "not retained")
  )

  testZ("active records are owner-scoped, bounded and never evicted; duplicate IDs cannot execute twice") {
    ZIO.scoped(for {
      registry <- TurnRecoveryRegistry.make(capacity = 1)
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      worker <- registry.track(owner, id)(entered.succeed(()) *> release.await.as(success)).forkScoped
      _ <- entered.await
      running <- registry.get(owner, id)
      other <- registry.get(UserId("bob"), id)
      duplicate <- registry.track(owner, id)(ZIO.dieMessage("must not execute")).either
      full <- registry.track(owner, next)(ZIO.dieMessage("must not execute")).either
      _ <- release.succeed(())
      _ <- worker.join
      terminal <- registry.get(owner, id)
      retained <- registry.track(owner, next)(ZIO.dieMessage("must not evict terminal record")).either
    } yield {
      assertEquals(running, TurnRecover.Result.Running())
      assertEquals(other, TurnRecover.Result.Unknown())
      assertEquals(duplicate.left.toOption.map(_.code), Some(ErrorCode.Conflict))
      assertEquals(full.left.toOption.map(_.code), Some(ErrorCode.Busy))
      assertEquals(terminal, TurnRecover.Result.Succeeded())
      assertEquals(retained.left.toOption.map(_.code), Some(ErrorCode.Busy))
    })
  }

  testZ("terminal records expire and free capacity; active work never expires even with zero retention") {
    ZIO.scoped(for {
      registry <- TurnRecoveryRegistry.make(capacity = 1, retention = Duration.Zero)
      entered <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      worker <- registry.track(owner, id)(entered.succeed(()) *> release.await.as(success)).forkScoped
      _ <- entered.await
      running <- registry.get(owner, id)
      _ <- release.succeed(())
      _ <- worker.join
      expired <- registry.get(owner, id)
      admitted <- registry.track(owner, next)(ZIO.succeed(success))
    } yield {
      assertEquals(running, TurnRecover.Result.Running())
      assertEquals(expired, TurnRecover.Result.Unknown())
      assertEquals(admitted, success)
    })
  }

  testZ("interrupted application work settles Unknown rather than leaving a permanent Running record") {
    ZIO.scoped(for {
      registry <- TurnRecoveryRegistry.make()
      entered <- Promise.make[Nothing, Unit]
      worker <- registry.track(owner, id)(entered.succeed(()) *> ZIO.never).forkScoped
      _ <- entered.await
      _ <- worker.interrupt
      status <- registry.get(owner, id)
    } yield assertEquals(status, TurnRecover.Result.Unknown()))
  }

  testZ("typed failures and defects settle status without retaining error causes or hanging as running") {
    for {
      registry <- TurnRecoveryRegistry.make()
      _ <- registry.track(owner, id)(ZIO.fail(JsonRpc.Error(ErrorCode.Rejected, "not retained"))).either
      rejected <- registry.get(owner, id)
      _ <- registry.track(owner, next)(ZIO.dieMessage("not retained")).exit
      defect <- registry.get(owner, next)
      invalid <- registry.get(owner, "not-an-id").either
    } yield {
      assertEquals(rejected, TurnRecover.Result.Failed())
      assertEquals(defect, TurnRecover.Result.Unknown())
      assertEquals(invalid, Left(JsonRpc.Error.InvalidParams))
    }
  }
}
