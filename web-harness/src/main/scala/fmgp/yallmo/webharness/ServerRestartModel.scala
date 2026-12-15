package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.server.protocol.YallmoProtocol.*
import org.scalajs.dom
import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js.timers.{clearTimeout, setTimeout}
import scala.util.{Failure, Success, Try}

private[webharness] enum ServerRestartPhase {
  case Idle, Confirming, Requesting, Waiting, Uncertain, Failed, TimedOut

  def restarting: Boolean = this match {
    case Requesting | Waiting | Uncertain | TimedOut => true
    case _                                           => false
  }
}

/** One explicit mutation, followed only by bounded, read-only session checks. A missing acknowledgment is never a
  * reason to replay restart. Normal socket recovery is paused until reload or an explicit protocol rejection.
  */
private[webharness] final class ServerRestartModel(
    request: () => Future[ServerRestart.Result],
    readyForLogin: () => Future[Boolean],
    onStarting: () => Unit,
    onRejected: () => Unit,
    onReady: () => Unit,
    schedule: (Int, () => Unit) => (() => Unit) = ConnectionRecovery.schedule
)(using ExecutionContext) {
  import ServerRestartPhase.*
  val available = Var(false)
  val phase = Var(ServerRestartPhase.Idle)
  private var active = true
  private var epoch = 0L
  private var cancelPoll = Option.empty[() => Unit]
  private var cancelDeadline = Option.empty[() => Unit]

  def configure(info: Initialize.Result): Unit =
    available.set(
      info.identity.admin && info.identity.role == Role.Operator && info.methods.contains(ServerRestart.method)
    )

  def disconnected(): Unit = {
    available.set(false)
    cancelConfirmation()
  }

  def restarting: Boolean = phase.now().restarting

  def begin(): Unit = if active && available.now() && phase.now() == Idle then phase.set(Confirming)
  def cancelConfirmation(): Unit = if phase.now() == Confirming then phase.set(Idle)

  def confirm(): Unit = if active && available.now() && phase.now() == Confirming then {
    phase.set(Requesting) // Set synchronously before any callback can report a disconnect or a second click.
    epoch += 1
    val version = epoch
    onStarting()
    cancelDeadline = Some(
      schedule(
        20 * 60 * 1000,
        () => {
          if active && epoch == version then {
            retire()
            phase.set(TimedOut)
          }
        }
      )
    )
    queueProbe(version)
    Try(request()).fold(Future.failed, identity).onComplete {
      case Success(result) if current(version) => phase.set(if result.accepted then Waiting else Uncertain)
      case Failure(error: OrchestratorWSClient.RpcException)
          if current(version) &&
            Set(-32601, -32602, ErrorCode.Forbidden, ErrorCode.Unauthorized).contains(error.error.code) =>
        retire()
        phase.set(Failed)
        onRejected()
      case Failure(_) if current(version) => phase.set(Uncertain)
      case _                              => ()
    }
  }

  private def current(version: Long): Boolean = active && epoch == version

  private def queueProbe(version: Long): Unit = if current(version) then {
    cancelPoll = Some(
      schedule(
        3000,
        () => {
          cancelPoll = None
          if current(version) then
            Try(readyForLogin()).fold(Future.failed, identity).onComplete {
              case Success(true) if current(version) => retire(); onReady()
              case _ if current(version)             => queueProbe(version)
              case _                                 => ()
            }
        }
      )
    )
  }

  private def retire(): Unit = {
    epoch += 1
    cancelPoll.foreach(_())
    cancelDeadline.foreach(_())
    cancelPoll = None
    cancelDeadline = None
  }

  def stop(): Unit = {
    active = false
    retire()
  }
}

private[webharness] object ServerRestartModel {

  /** Restart invalidates all in-memory sessions. A live old server returning 200 is not evidence of completion. */
  def readyForLogin()(using ExecutionContext): Future[Boolean] = {
    val controller = new dom.AbortController()
    val timeout = setTimeout(5000)(controller.abort())
    val options = new dom.RequestInit {
      method = dom.HttpMethod.GET
      credentials = dom.RequestCredentials.`same-origin`
      cache = dom.RequestCache.`no-store`
      signal = controller.signal
    }
    dom
      .fetch("/auth/session", options)
      .toFuture
      .map(_.status == 401)
      .andThen { case _ => clearTimeout(timeout) }
  }
}
