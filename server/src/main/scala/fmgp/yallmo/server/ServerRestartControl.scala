package fmgp.yallmo.server

import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit
import zio.*

/** Process-wide dev control for a validated systemd user unit. A submitted command (even an uncertain/failed one) is
  * never replayed in this process. systemd owns the stop/build/start job; this module owns only its bounded submission
  * and acknowledgment.
  */
private[server] final class ServerRestartControl private (
    submit: Task[Unit],
    outcome: Ref.Synchronized[Option[Exit[Throwable, Unit]]]
) {
  def request: Task[Unit] =
    outcome
      .modifyZIO {
        case Some(result) => ZIO.succeed((result, Some(result)))
        case None         => submit.exit.map(result => (result, Some(result)))
      }
      .flatMap(result => result)
      .uninterruptible
}

private[server] object ServerRestartControl {
  // Deliberately not configurable through RPC, PATH lookup, agent tools or the user's configuration file.
  val Command: List[String] =
    List("/usr/bin/systemctl", "--user", "restart", "--no-block", "yallmo-dev.service")

  private[server] def make(submit: Task[Unit]): UIO[ServerRestartControl] =
    Ref.Synchronized.make(Option.empty[Exit[Throwable, Unit]]).map(new ServerRestartControl(submit, _))

  /** Only a process already owned by the target user unit may request replacing it. This prevents a manually launched
    * backend from starting a second storage owner through systemd.
    */
  private[server] def managedByDevUnit(cgroup: String): Boolean =
    cgroup.linesIterator.exists { line =>
      line.split(":", 3).toList match {
        case hierarchy :: controllers :: path :: Nil
            if hierarchy.forall(_.isDigit) && hierarchy.nonEmpty &&
              (controllers.isEmpty || controllers.split(",").contains("name=systemd")) =>
          path.matches(
            "/user\\.slice/user-([0-9]+)\\.slice/user@\\1\\.service/(?:[^/]+\\.slice/)*yallmo-dev\\.service(?:/[^/]+)*"
          )
        case _ => false
      }
    }

  /** Capability detection must never make an otherwise supported standalone launch fail. */
  def detect: UIO[Option[ServerRestartControl]] =
    detect(
      java.lang.System.getProperty("os.name"),
      ZIO.attemptBlocking(Files.readString(Path.of("/proc/self/cgroup")))
    )

  private[server] def detect(osName: String, readCgroup: Task[String]): UIO[Option[ServerRestartControl]] =
    if osName != "Linux" then ZIO.none
    else
      readCgroup.option.flatMap {
        case Some(cgroup) if managedByDevUnit(cgroup) => systemd.map(Some(_))
        case _                                        => ZIO.none
      }

  private def systemd: UIO[ServerRestartControl] =
    make(
      ZIO
        .attemptBlocking {
          val process = new ProcessBuilder(Command*)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
          try {
            if !process.waitFor(5, TimeUnit.SECONDS) then
              throw new IllegalStateException("systemd restart submission timed out; outcome unknown")
            if process.exitValue() != 0 then throw new IllegalStateException("systemd rejected the restart submission")
          } finally {
            if process.isAlive then process.destroyForcibly()
          }
        }
        .tapErrorCause(cause => ZIO.logErrorCause("Dev restart submission failed; inspect the user journal", cause))
    )
}
