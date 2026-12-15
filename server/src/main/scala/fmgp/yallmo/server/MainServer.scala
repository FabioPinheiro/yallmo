package fmgp.yallmo.server

import java.nio.file.Path
import java.util.Locale
import scala.util.Try
import fmgp.yallmo.server.application.{ServerApplication, ScalaJsRuntime}
import zio.*
import fmgp.yallmo.fs.FileSystem
import fmgp.yallmo.tool.sdlc.SdlcService

/** Standalone authenticated WebSocket/SPA host; execution requires a configured backend and web login. Embedded
  * applications should supply their configured backend instead.
  */
object MainServer extends ZIOAppDefault {
  override def gracefulShutdownTimeout: Duration = 20.seconds

  private val Levels = "trace|debug|info|warning|error|fatal|off"
  private val Usage =
    s"Usage: server/run --storage <existing-directory> --config <path> [--workspace <existing-directory>] [--port <1-65535>] [--log-level <$Levels>]"

  private[server] final case class Options(
      storage: Path,
      config: Path,
      port: Int = 8080,
      logLevel: LogLevel = LogLevel.Info,
      workspace: Option[Path] = None
  )

  override val run: ZIO[ZIOAppArgs & Scope, Throwable, Unit] =
    for {
      args <- ZIOAppArgs.getArgs
      options <- ZIO.fromEither(parse(args.toList)).mapError(new IllegalArgumentException(_))
      // Install before creating the HTTP runtime so its connection fibers inherit the configured logger.
      _ <- configureLogging(options.logLevel).build
      _ <- Console.printLine(
        """  ██╗   ██╗ █████╗ ██╗     ██╗     ███╗   ███╗ ██████╗
          |  ╚██╗ ██╔╝██╔══██╗██║     ██║     ████╗ ████║██╔═══██╗
          |   ╚████╔╝ ███████║██║     ██║     ██╔████╔██║██║   ██║
          |    ╚██╔╝  ██╔══██║██║     ██║     ██║╚██╔╝██║██║   ██║
          |     ██║   ██║  ██║███████╗███████╗██║ ╚═╝ ██║╚██████╔╝
          |     ╚═╝   ╚═╝  ╚═╝╚══════╝╚══════╝╚═╝     ╚═╝ ╚═════╝
          | AI Server Orchestrator
          |""".stripMargin
      )
      _ <- ZIO.logInfo(s"Starting YALLMO server (log-level=${options.logLevel.label})")
      _ <- ZIO.addFinalizer(ZIO.logInfo("YALLMO server stopped"))
      _ <- ZIO
        .logWarning("TRACE logs include full RPC payloads. Use only for private local debugging.")
        .when(options.logLevel == LogLevel.Trace)
      _ <- ZIO.logInfo(s"Serve storage path: '${options.storage.toAbsolutePath.normalize()}'")
      _ <- ZIO
        .scoped(for {
          storageRoot <- ZIO.attemptBlocking(options.storage.toRealPath())
          filesystem <- FileSystem.open(storageRoot.toString).mapError(error => new java.io.IOException(error.toString))
          // Exactly one planning service is shared by agent tools and HTTP routes.
          sdlc <- SdlcService.make(filesystem, filesystem)
          // Acquired before the application: its work shuts down before bundled artifacts are removed.
          manualJs <- ScalaJsRuntime.provisionBundled
          configured <- ServerApplication
            .open(
              storageRoot,
              options.config,
              options.workspace,
              Some(sdlc),
              manualJs
            )
          _ <- ZIO
            .fail(
              new IllegalArgumentException(
                "Configure at least one users.<username>.secretHash before starting the web server"
              )
            )
            .when(configured.application.webUsers.isEmpty)
          restart <- ServerRestartControl.detect
          _ <- ZIO
            .logWarning("Dev rebuild/restart is available to authenticated administrators on this host.")
            .when(restart.nonEmpty)
          bound <- new OrchestratorWSServer(configured, Some(sdlc), restart = restart)
            .start(options.port)
          _ <- ZIO.logInfo(s"Orchestrator listening at http://0.0.0.0:$bound (JSON-RPC WebSocket: /rpc)") // loopback
          _ <- ZIO.never
        } yield ())
        .provideLayer(ServerApplication.live)
    } yield ()

  /** Replace ZIO's INFO-filtered default logger and give cause-only runtime failures a readable message. */
  private[server] def configureLogging(
      minimum: LogLevel,
      logger: ZLogger[String, Any] = ZLogger.default.map(line => scala.Console.println(line))
  ): ULayer[Unit] =
    Runtime.removeDefaultLoggers >>> Runtime.addLogger(
      new ZLogger[String, Any] {
        override def apply(
            trace: Trace,
            fiberId: FiberId,
            logLevel: LogLevel,
            message: () => String,
            cause: Cause[Any],
            context: FiberRefs,
            spans: List[LogSpan],
            annotations: Map[String, String]
        ): Any = {
          val renderedMessage = () => {
            val text = message()
            if text.nonEmpty || cause.isEmpty then text
            else
              cause.failureOption
                .map(_.asInstanceOf[Matchable])
                .collect { case error: Throwable => error }
                .orElse(cause.dieOption)
                .flatMap(error => Option(error.getMessage).filter(_.nonEmpty))
                .getOrElse("Unhandled application failure")
          }
          logger(trace, fiberId, logLevel, renderedMessage, cause, context, spans, annotations)
        }
      }.filterLogLevel(level => minimum != LogLevel.None && level >= minimum)
    )

  private[server] def parse(args: List[String]): Either[String, Options] = {
    def collect(rest: List[String], values: Map[String, String]): Either[String, Map[String, String]] = rest match {
      case Nil              => Right(values)
      case argument :: tail =>
        val (key, value, remaining) = argument.split("=", 2).toList match {
          case key :: value :: Nil => (key, Some(value), tail)
          case _                   =>
            tail match {
              case value :: more if !value.startsWith("--") => (argument, Some(value), more)
              case _                                        => (argument, None, tail)
            }
        }
        for {
          _ <- Either.cond(
            Set("--storage", "--port", "--log-level", "--config", "--workspace").contains(key),
            (),
            "Unknown server option"
          )
          _ <- Either.cond(!values.contains(key), (), s"$key may appear only once")
          supplied <- value.filter(_.trim.nonEmpty).toRight(s"$key requires a value")
          parsed <- collect(remaining, values.updated(key, supplied))
        } yield parsed
    }

    (for {
      values <- collect(args, Map.empty)
      storage <- values.get("--storage").toRight("--storage is required")
      root <- Try(Path.of(storage)).toEither.left.map(_ => "Invalid --storage path")
      configValue <- values.get("--config").toRight("--config is required")
      config <- Try(Path.of(configValue)).toEither.left.map(_ => "Invalid --config path")
      workspace <- values.get("--workspace").traversePath("--workspace")
      port <- values.get("--port").fold[Either[String, Int]](Right(8080)) { value =>
        value.toIntOption.filter(port => port >= 1 && port <= 65535).toRight("Invalid --port; expected 1-65535")
      }
      level <- values.get("--log-level").fold[Either[String, LogLevel]](Right(LogLevel.Info)) { value =>
        value.trim.toLowerCase(Locale.ROOT) match {
          case "trace"   => Right(LogLevel.Trace)
          case "debug"   => Right(LogLevel.Debug)
          case "info"    => Right(LogLevel.Info)
          case "warning" => Right(LogLevel.Warning)
          case "error"   => Right(LogLevel.Error)
          case "fatal"   => Right(LogLevel.Fatal)
          case "off"     => Right(LogLevel.None)
          case _         => Left(s"Invalid --log-level; expected $Levels")
        }
      }
    } yield Options(root, config, port, level, workspace)).left.map(error => s"$error\n$Usage")
  }

  extension (value: Option[String])
    private def traversePath(option: String): Either[String, Option[Path]] =
      value match {
        case None       => Right(None)
        case Some(path) => Try(Path.of(path)).toEither.left.map(_ => s"Invalid $option path").map(Some(_))
      }
}
