package fmgp.yallmo.webharness

import fmgp.yallmo.server.protocol.YallmoProtocol.Initialize
import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js.timers.{clearTimeout, setTimeout}
import scala.util.{Failure, Success, Try}

/** App-owned, bounded transport recovery. Only opens/initializes a socket: never retries an RPC or authoring operation.
  * Timer cancellation and an epoch guard prevent work after logout/unmount, including already-queued callbacks.
  */
private[webharness] final class ConnectionRecovery(
    connect: () => Future[Initialize.Result],
    onConnecting: () => Unit,
    onConnected: Initialize.Result => Unit,
    onWaiting: (Throwable, Int, Int) => Unit,
    onStopped: Throwable => Unit,
    schedule: (Int, () => Unit) => (() => Unit) = ConnectionRecovery.schedule,
    random: () => Double = () => scala.math.random(),
    notify: UiNotice => Unit = _ => ()
)(using ExecutionContext) {
  private val delays = List(1000, 2000, 4000, 8000, 16000)
  private var active = false
  private var inProgress = false
  private var retries = 0
  private var epoch = 0L
  private var cancel = Option.empty[() => Unit]
  private var attemptError = Option.empty[Throwable]

  /** Initial connection or explicit Retry starts a new bounded series. */
  def reconnect(): Unit = if !inProgress then {
    epoch += 1
    active = true
    retries = 0
    cancel.foreach(_())
    cancel = None
    attempt()
  }

  /** The client invokes this synchronously when the socket dies. Attempt failures are handled by their Future once. */
  def disconnected(error: Throwable): Unit = if active then {
    if inProgress then attemptError = Some(error)
    else if cancel.isEmpty then retry(error)
  }

  def stop(): Unit = {
    active = false
    epoch += 1
    inProgress = false
    cancel.foreach(_())
    cancel = None
  }

  private def attempt(): Unit = if active then {
    inProgress = true
    attemptError = None
    val version = epoch
    onConnecting()
    notify(UiNotice(if retries == 0 then "Connecting to server."
    else s"Reconnecting to server (attempt $retries/${delays.size})."))
    Try(connect()).fold(Future.failed, identity).onComplete {
      case Success(info) if active && version == epoch =>
        inProgress = false
        attemptError match {
          case Some(error) => retry(error)
          case None        =>
            notify(UiNotice(if retries == 0 then "Connected to server."
            else s"Reconnected to server on attempt $retries/${delays.size}. No requests were resent."))
            retries = 0
            onConnected(info)
        }
      case Failure(error) if active && version == epoch =>
        inProgress = false
        retry(error)
      case _ => ()
    }
  }

  private def retry(error: Throwable): Unit = {
    if !OrchestratorWSClient.retryable(error) || retries >= delays.size then {
      notify(UiNotice(s"Connection recovery stopped: ${error.getMessage}. Use Reconnect to try again.", "error"))
      onStopped(error)
    } else {
      val delay = (delays(retries) * (0.8 + random() * 0.4)).toInt
      retries += 1
      val version = epoch
      onWaiting(error, retries, delay)
      notify(
        UiNotice(
          f"${error.getMessage}. Reconnect attempt $retries/${delays.size} scheduled in ${delay / 1000.0}%.1f seconds; no requests will be resent.",
          "warn"
        )
      )
      cancel = Some(
        schedule(
          delay,
          () => {
            if active && version == epoch then {
              cancel = None
              attempt()
            }
          }
        )
      )
    }
  }
}

private[webharness] object ConnectionRecovery {
  def schedule(delay: Int, callback: () => Unit): () => Unit = {
    val timer = setTimeout(delay)(callback())
    () => clearTimeout(timer)
  }
}
