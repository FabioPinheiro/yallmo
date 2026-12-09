package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.Var
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

private[webharness] final case class ConversationArchiveAttempt(
    saving: Boolean = true,
    needsRefresh: Boolean = false,
    error: String = ""
)

/** Application-owned metadata mutation. A lost acknowledgement is reconciled explicitly, never replayed. */
private[webharness] final class ConversationArchiveModel(
    archive: SessionsArchive.Params => Future[SessionState],
    read: SessionId => Future[SessionState],
    connectionVersion: () => Long,
    updated: SessionState => Unit,
    notify: UiNotice => Unit
)(using ExecutionContext) {
  val enabled = Var(false)
  val attempts = Var(Map.empty[SessionId, ConversationArchiveAttempt])
  private var epoch = 0L

  def configure(info: Initialize.Result): Unit = {
    disable()
    enabled.set(info.identity.role == Role.Operator && info.methods.contains(SessionsArchive.method))
  }

  def disable(): Unit = {
    epoch += 1
    enabled.set(false)
    attempts.update(_.map { (id, attempt) =>
      id -> (if attempt.saving then uncertain else attempt)
    })
  }

  private def uncertain: ConversationArchiveAttempt = ConversationArchiveAttempt(
    saving = false,
    needsRefresh = true,
    error = "Archive status may have changed. Reload archive status before trying again."
  )

  def set(target: SessionState, archived: Boolean): Unit =
    if enabled.now() && !attempts.now().get(target.id).exists(a => a.saving || a.needsRefresh) then {
      val current = epoch
      val connection = connectionVersion()
      attempts.update(_.updated(target.id, ConversationArchiveAttempt()))
      archive(SessionsArchive.Params(target.id, target.meta.fold(0L)(_.revision), archived)).onComplete { result =>
        if current == epoch then {
          if connection != connectionVersion() then disable()
          else
            result match {
              case Success(snapshot)
                  if snapshot.id == target.id && snapshot.meta.flatMap(_.archivedAt).nonEmpty == archived =>
                updated(snapshot)
                attempts.update(_ - target.id)
                notify(UiNotice(if archived then "Conversation archived." else "Conversation unarchived."))
              case Failure(error: OrchestratorWSClient.RpcException)
                  if Set(ErrorCode.Forbidden, ErrorCode.Unauthorized, ErrorCode.NotFound, -32601, -32602).contains(
                    error.error.code
                  ) =>
                attempts.update(
                  _.updated(target.id, ConversationArchiveAttempt(saving = false, error = error.getMessage))
                )
              case _ => attempts.update(_.updated(target.id, uncertain))
            }
        }
      }
    }

  def refresh(id: SessionId): Unit =
    if enabled.now() && attempts.now().get(id).exists(a => a.needsRefresh && !a.saving) then {
      val current = epoch
      val connection = connectionVersion()
      attempts.update(_.updated(id, ConversationArchiveAttempt(needsRefresh = true)))
      read(id).onComplete { result =>
        if current == epoch then {
          if connection != connectionVersion() then disable()
          else
            result match {
              case Success(snapshot) if snapshot.id == id =>
                updated(snapshot)
                attempts.update(_ - id)
              case Failure(error) =>
                attempts.update(
                  _.updated(id, uncertain.copy(error = s"Could not reload archive status: ${error.getMessage}"))
                )
              case _ => attempts.update(_.updated(id, uncertain))
            }
        }
      }
    }
}
