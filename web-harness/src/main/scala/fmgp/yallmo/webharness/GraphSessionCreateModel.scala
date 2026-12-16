package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.{EventBus, Var}
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import fmgp.yallmo.server.jsonrpc.JsonRpc
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

private[webharness] final case class GraphSessionCreation(
    name: SessionId,
    saving: Boolean = true,
    reviewRequired: Boolean = false,
    notice: String = ""
)

/** Captured source and editable title; opening or dismissing the dialog never publishes a session. */
private[webharness] final case class SessionCreationDraft(head: MessageId, title: String)

/** Each explicit creation captures a stable new ID and message. Unknown outcomes are never retried automatically. */
private[webharness] final class GraphSessionCreateModel(
    create: SessionsCreate.Params => Future[SessionState],
    connectionVersion: () => Long,
    otherBusy: () => Boolean
)(using ExecutionContext) {
  val enabled = Var(false)
  val draft = Var(Option.empty[SessionCreationDraft])
  val attempts = Var(Map.empty[MessageId, GraphSessionCreation])
  val created = new EventBus[SessionState]
  private var epoch = 0L

  def configure(info: Initialize.Result): Unit = {
    disable()
    enabled.set(info.identity.role == Role.Operator && info.methods.contains(SessionsCreate.method))
  }

  def disable(): Unit = {
    epoch += 1
    enabled.set(false)
    cancel()
    attempts.update(_.map { case (head, attempt) =>
      head -> (if attempt.saving then uncertain(attempt) else attempt)
    })
  }

  private def uncertain(attempt: GraphSessionCreation): GraphSessionCreation =
    attempt.copy(
      saving = false,
      reviewRequired = true,
      notice = s"Creation outcome unknown. Check session ${attempt.name.value} before creating another."
    )

  def reviewed(head: MessageId): Unit = attempts.update { values =>
    values
      .get(head)
      .filterNot(_.saving)
      .fold(values)(attempt => values.updated(head, attempt.copy(reviewRequired = false, notice = "")))
  }

  def canCreate(head: MessageId): Boolean =
    enabled.now() && !otherBusy() && !attempts.now().values.exists(_.saving) &&
      !attempts.now().get(head).exists(_.reviewRequired)

  def begin(head: MessageId): Unit = if draft.now().isEmpty && canCreate(head) then
    draft.set(Some(SessionCreationDraft(head, SessionsCreate.defaultTitle(head))))

  def changeTitle(value: String): Unit = draft.update(_.map(_.copy(title = value)))
  def cancel(): Unit = draft.set(None)

  def confirm(): Unit = draft.now().filter(d => canCreate(d.head) && SessionsCreate.validTitle(d.title)).foreach { d =>
    cancel()
    createAt(d.head, Some(d.title.trim))
  }

  def createAt(head: MessageId, title: Option[String] = None): Unit =
    if canCreate(head) && title.forall(SessionsCreate.validTitle) then {
      val attempt = GraphSessionCreation(SessionId.fresh())
      val current = epoch
      val connection = connectionVersion()
      attempts.update(_.updated(head, attempt))
      create(SessionsCreate.Params(attempt.name, head, title.map(_.trim))).onComplete { result =>
        if current == epoch then {
          if connection != connectionVersion() then disable()
          else
            result match {
              case Success(snapshot) if snapshot.id == attempt.name && snapshot.head.contains(head) =>
                attempts.update(_.updated(head, attempt.copy(saving = false, notice = "Session created.")))
                created.emit(snapshot)
              case Failure(error: OrchestratorWSClient.RpcException)
                  if Set(
                    ErrorCode.NotFound,
                    ErrorCode.Conflict,
                    ErrorCode.Forbidden,
                    ErrorCode.Unauthorized,
                    JsonRpc.Error.InvalidParams.code
                  ).contains(error.error.code) =>
                attempts.update(
                  _.updated(head, attempt.copy(saving = false, notice = s"Creation rejected: ${error.getMessage}"))
                )
              case _ => attempts.update(_.updated(head, uncertain(attempt)))
            }
        }
      }
    }
}
