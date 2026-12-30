package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.Var
import fmgp.yallmo.model.MessageId
import fmgp.yallmo.orchestration.SessionId
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Success

private[webharness] final case class GraphSessionHeadDraft(
    head: String,
    expectedHead: Option[MessageId],
    saving: Boolean = false,
    needsRefresh: Boolean = false,
    notice: String = ""
)

/** Retained, explicit pointer edits. A conflict or uncertain result requires a read and review, never a mutation retry.
  */
private[webharness] final class GraphSessionHeadModel(
    move: SessionsMoveHead.Params => Future[SessionState],
    read: SessionId => Future[SessionState],
    connectionVersion: () => Long,
    otherBusy: () => Boolean,
    updated: SessionState => Unit,
    sessionBusy: SessionId => Boolean = _ => false
)(using ExecutionContext) {
  val enabled = Var(false)
  val drafts = Var(Map.empty[SessionId, GraphSessionHeadDraft])
  private var epoch = 0L

  def configure(info: Initialize.Result): Unit = {
    disable()
    enabled.set(info.identity.role == Role.Operator && info.methods.contains(SessionsMoveHead.method))
  }

  def disable(): Unit = {
    epoch += 1
    enabled.set(false)
    drafts.update(
      _.view
        .mapValues { draft =>
          if draft.saving then
            draft.copy(
              saving = false,
              needsRefresh = true,
              notice = "Outcome unknown. Reload the current head and review before updating again."
            )
          else draft
        }
        .toMap
    )
  }

  def change(id: SessionId, expected: Option[MessageId], head: String): Unit = {
    val draft = drafts.now().getOrElse(id, GraphSessionHeadDraft("", expected))
    if !draft.saving then drafts.update(_.updated(id, draft.copy(head = head)))
  }

  def save(id: SessionId): Unit =
    drafts
      .now()
      .get(id)
      .filter(d => enabled.now() && !otherBusy() && !sessionBusy(id) && !d.saving && !d.needsRefresh)
      .foreach { draft =>
        MessageId.from(draft.head).toOption.filterNot(head => draft.expectedHead.contains(head)).foreach { head =>
          val current = epoch
          val connection = connectionVersion()
          edit(id)(_.copy(saving = true, notice = ""))
          move(SessionsMoveHead.Params(id, draft.expectedHead, head)).onComplete { result =>
            if current == epoch then {
              if connection != connectionVersion() then disable()
              else
                result match {
                  case Success(snapshot) if snapshot.id == id && snapshot.head.contains(head) =>
                    updated(snapshot)
                    edit(id)(_.copy(saving = false, expectedHead = snapshot.head, notice = "Session head updated."))
                  case _ =>
                    edit(id)(
                      _.copy(
                        saving = false,
                        needsRefresh = true,
                        notice =
                          "The head changed or the outcome is unknown. Reload the current head, then review your target before updating again."
                      )
                    )
                }
            }
          }
        }
      }

  def refresh(id: SessionId): Unit =
    drafts.now().get(id).filter(d => enabled.now() && !d.saving).foreach { _ =>
      val current = epoch
      val connection = connectionVersion()
      edit(id)(_.copy(saving = true))
      read(id).onComplete { result =>
        if current == epoch then {
          if connection != connectionVersion() then disable()
          else
            result match {
              case Success(snapshot) if snapshot.id == id =>
                updated(snapshot)
                edit(id)(
                  _.copy(
                    saving = false,
                    needsRefresh = false,
                    expectedHead = snapshot.head,
                    notice = "Current head reloaded. Your target is retained; review it before updating."
                  )
                )
              case _ =>
                edit(id)(
                  _.copy(
                    saving = false,
                    needsRefresh = true,
                    notice = "Could not reload the current head. Try the read again."
                  )
                )
            }
        }
      }
    }

  private def edit(id: SessionId)(f: GraphSessionHeadDraft => GraphSessionHeadDraft): Unit =
    drafts.update(values => values.get(id).fold(values)(draft => values.updated(id, f(draft))))
}
