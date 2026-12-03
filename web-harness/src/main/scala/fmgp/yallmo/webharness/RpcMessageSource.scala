package fmgp.yallmo.webharness

import fmgp.yallmo.model.MessageId
import fmgp.yallmo.server.protocol.YallmoProtocol.{ErrorCode, MessageSnapshot}
import zio.*

/** Observes confirmed headers on the application's existing RPC connection. Explicit reads assemble all body chunks
  * before returning Some(content); neither pending observations nor incomplete chunks enrich the complete cache.
  */
private[webharness] final class RpcMessageSource(client: OrchestratorWSClient) extends MessageRepository.Source {
  import MessageRepository.*

  def version: UIO[Long] = ZIO.succeed(client.connectionVersion)

  def get(id: MessageId): IO[Error, MessageSnapshot] = ZIO.suspendSucceed {
    var cancelled = false
    ZIO
      .fromFuture(_ => client.readMessage(id, () => cancelled))
      .onInterrupt(ZIO.succeed { cancelled = true })
      .mapError {
        case error: OrchestratorWSClient.RpcException if error.error.code == ErrorCode.NotFound => Error.NotFound(id)
        case error => Error.ReadFailed(Option(error.getMessage).getOrElse("Message RPC failed"))
      }
  }

  def observe: ZIO[Scope, Nothing, Dequeue[Observation]] =
    for {
      // Observations are opportunistic cache fills, not a replication log. Dropped batches remain available by ID;
      // every batch is context-tagged and lookups independently check version, so a dropped reset cannot expose stale data.
      queue <- ZIO.acquireRelease(Queue.sliding[Observation](64))(_.shutdown)
      runtime <- ZIO.runtime[Any]
      _ <- ZIO.acquireRelease(ZIO.succeed {
        client.observeMessages { (version, messages) =>
          Unsafe.unsafe { (unsafe: Unsafe) ?=>
            val _ = runtime.unsafe.fork(queue.offer(Observation(version, messages)))
          }
        }
      })(remove => ZIO.succeed(remove()))
    } yield queue
}
