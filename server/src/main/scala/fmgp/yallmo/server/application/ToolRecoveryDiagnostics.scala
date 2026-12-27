package fmgp.yallmo.server.application

import fmgp.yallmo.orchestration.{Session, ToolExchangeLog}
import fmgp.yallmo.server.jsonrpc.JsonRpc
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import zio.*

/** Do not render session, provider, tool or error payloads, even for an unexpected storage failure. */
private[application] object ToolRecoveryDiagnostics {
  def details(session: Session, status: ToolRecovery): String = {
    def calls(missing: Seq[MissingToolCall]) =
      missing.take(32).map(c => ToolExchangeLog.call(c.callId, c.name)).mkString(",")
    status match {
      case r: ToolRecovery.Rewind =>
        s"ancestor=${r.targetHead} excluded=${r.excludedCount} calls=${calls(r.missing)}"
      case r: ToolRecovery.NoPoint => s"reason=no-point calls=${calls(r.missing)}"
      case _: ToolRecovery.Invalid => s"reason=invalid calls=${ToolExchangeLog.history(session.messages, None)}"
      case _: ToolRecovery.Active  => "reason=active"
    }
  }

  def detected(session: Session, status: Option[ToolRecovery]): UIO[Unit] = status match {
    case Some(_: ToolRecovery.Active) | None => ZIO.unit
    case Some(issue)                         =>
      ZIO.logError(
        s"Tool exchange incomplete session=${session.id.value} head=${issue.observedHead} ${details(session, issue)}"
      )
  }

  def requested(request: SessionsMoveHead.Params): UIO[Unit] =
    ZIO.logInfo(s"Tool recovery requested ${fields(request)}")

  def finished(request: SessionsMoveHead.Params, details: String, exit: Exit[JsonRpc.Error, Session]): UIO[Unit] = {
    val context = s"${fields(request)} $details"
    exit match {
      case Exit.Success(_)     => ZIO.logInfo(s"Tool recovery outcome=moved $context")
      case Exit.Failure(cause) =>
        cause.failureOption.map(_.code) match {
          case Some(ErrorCode.Conflict) => ZIO.logWarning(s"Tool recovery outcome=conflict $context")
          case Some(code) if TurnSubmit.isKnownRejection(code) =>
            ZIO.logWarning(s"Tool recovery outcome=blocked code=$code $context")
          case _ => ZIO.logError(s"Tool recovery outcome=failed $context")
        }
    }
  }

  private def fields(request: SessionsMoveHead.Params): String =
    s"session=${request.sessionId.value} head=${request.expectedHead} proposed=${request.head}"
}
