package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import fmgp.yallmo.model.MachineId
import fmgp.yallmo.orchestration.config.RemoteTargetConfig
import zio.*

import net.schmizz.sshj.{DefaultConfig, SSHClient}
import net.schmizz.sshj.common.{Buffer, LoggerFactory}
import net.schmizz.sshj.transport.verification.{HostKeyVerifier, OpenSSHKnownHosts}
import net.schmizz.keepalive.{KeepAliveProvider, KeepAliveRunner}
import org.slf4j.helpers.NOPLogger
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.method.AuthMethod

import java.io.{ByteArrayOutputStream, File, IOException, InputStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.security.{MessageDigest, PublicKey}
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*

/** Application-scoped transport for one immutable configured machine. Invocation directories are never cached. Status
  * never dials. Idle expiry releases the socket; only pending readiness may retry, never dispatched commands.
  */
final class SshWorkspace private (
    target: (MachineId, RemoteTargetConfig),
    state: Ref[SshWorkspace.State],
    gate: Semaphore,
    idleTimeout: Duration
) extends BashExecutor.Workspace {
  import SshWorkspace.*

  private val (machine, config) = target
  val directory: String = config.directory

  def status: UIO[TransportState] = state.get.map { current =>
    if current.closed then TransportState.Closed
    else if current.blocked.nonEmpty then TransportState.Unavailable
    else if current.client.exists(healthy) then TransportState.Ready
    else TransportState.Disconnected
  }

  def at(cwd: String): BashExecutor.Workspace = new BashExecutor.Workspace {
    def execute(command: String, timeout: Duration, maxOutputBytes: Int) =
      executeIn(cwd, command, timeout, maxOutputBytes)
  }

  /** Only transport readiness may retry. The captured POSIX directory and the entire file callback belong to one SFTP
    * channel, including any edit validation and publication.
    */
  def filesAt(cwd: String): WorkspaceFiles = new WorkspaceFiles {
    def withFile[A](path: String)(use: WorkspaceFiles.File => IO[FsError, A]): IO[FsError, A] =
      if !RemoteTargetConfig.validDirectory(cwd) then ZIO.fail(FsError.InvalidArgument("Invalid SSH directory"))
      else if path.isEmpty || path.contains('\u0000') || !UTF_8.newEncoder().canEncode(path) then
        ZIO.fail(FsError.InvalidPath(path, "Invalid remote path"))
      else {
        val unavailable = FsError.IoFailure(path, "SSH workspace unavailable")
        ZIO
          .acquireReleaseWith(beginCall.mapError(_ => unavailable))(_ => endCall) { _ =>
            ready.mapError(_ => unavailable).timeoutFail(unavailable)(15.seconds).flatMap { client =>
              SftpWorkspaceFiles
                .withFile(client, cwd, path)(use)
                .timeoutFail(FsError.IoFailure(path, "SFTP deadline exceeded; remote outcome may be unknown"))(1.minute)
                .ensuring(ZIO.unless(healthy(client))(invalidate(client)))
            }
          }
      }
  }

  def validate(cwd: String): IO[Failure, Unit] = validatedDirectory(cwd).unit

  /** Resolve on the target, not with host Path semantics. Check the actual traversal before recording a physical cwd.
    */
  def resolveCwd(cwd: String, path: String): IO[Failure, String] =
    if path.isEmpty || !RemoteTargetConfig.validDirectory(cwd) then ZIO.fail(Failure.Directory)
    else validatedDirectory(if path.startsWith("/") then path else s"${cwd.stripSuffix("/")}/$path")

  private def validatedDirectory(directory: String): IO[Failure, String] =
    if !RemoteTargetConfig.validDirectory(directory) || !UTF_8.newEncoder().canEncode(directory) then
      ZIO.fail(Failure.Directory)
    else
      ZIO
        .acquireReleaseWith(beginCall)(_ => endCall) { _ =>
          for {
            client <- ready
            output <- run(client, validationCommand(directory) + " && pwd -P", 16384)
            resolved = output.output.stripSuffix("\n")
            _ <- ZIO
              .fail(Failure.Directory)
              .unless(output.exitCode == 0 && !output.truncated && RemoteTargetConfig.validDirectory(resolved))
          } yield resolved
        }
        .timeoutFail(Failure.Unavailable)(15.seconds)

  override def execute(command: String, timeout: Duration, maxOutputBytes: Int): Task[CommandOutput] =
    executeIn(directory, command, timeout, maxOutputBytes)

  private def executeIn(
      cwd: String,
      command: String,
      timeout: Duration,
      maxOutputBytes: Int
  ): IO[Failure, CommandOutput] =
    if !RemoteTargetConfig.validDirectory(cwd) then ZIO.fail(Failure.Directory)
    else if timeout <= Duration.Zero || timeout == Duration.Infinity || maxOutputBytes <= 0 || command.contains(
        '\u0000'
      )
    then ZIO.fail(Failure.InvalidCommand)
    else
      ZIO
        .acquireReleaseWith(beginCall)(_ => endCall) { _ =>
          ready.flatMap { client =>
            (for {
              validation <- run(client, validationCommand(cwd), 1024)
              _ <- ZIO.fail(Failure.Directory).unless(validation.exitCode == 0)
              output <- run(client, wrap(cwd, command, timeout), maxOutputBytes)
            } yield output).ensuring(ZIO.unless(healthy(client))(invalidate(client)))
          }
        }
        .timeoutFail(Failure.ClientDeadline)(timeout + 15.seconds)

  private def beginCall: IO[Failure, Unit] =
    state.modify { current =>
      if current.closed then (Left(Failure.Closed), current)
      else (Right(()), current.copy(active = current.active + 1))
    }.absolve

  private def endCall: UIO[Unit] =
    Clock.nanoTime.flatMap(now => state.update(s => s.copy(active = s.active - 1, lastUsed = now)))

  private def ready: IO[Failure, SSHClient] = gate.withPermit {
    for {
      current <- state.get
      _ <- ZIO.fail(Failure.Closed).when(current.closed)
      _ <- ZIO.foreachDiscard(current.blocked)(ZIO.fail(_))
      client <- current.client.filter(healthy) match {
        case Some(client) => ZIO.succeed(client)
        case None         =>
          for {
            _ <- ZIO.foreachDiscard(current.client)(close)
            _ <- state.update(_.copy(client = None))
            client <- connect
              .retry(
                (Schedule.exponential(100.millis).jittered && Schedule.recurs(2))
                  .whileInput[Failure](_ == Failure.Unavailable)
              )
              .tapError { error =>
                state.update(_.copy(blocked = Option.when(error != Failure.Unavailable)(error)))
              }
          } yield client
      }
    } yield client
  }

  private def invalidate(client: SSHClient): UIO[Unit] = gate.withPermit {
    ZIO.logAnnotate("ssh.target", MachineId.value(machine)) {
      ZIO.logWarning("SSH transport lost; subsequent calls must reconnect; dispatched commands are not replayed") *>
        state.update(s => s.copy(client = s.client.filterNot(_ eq client))) *> close(client)
    }
  }

  private def connect: IO[Failure, SSHClient] =
    ZIO.logAnnotate("ssh.target", MachineId.value(machine)) {
      ZIO
        .scoped {
          for {
            _ <- ZIO.logInfo("SSH connection attempt started")
            client <- ZIO.acquireReleaseExit(
              ZIO
                .attemptBlocking {
                  val config = new DefaultConfig()
                  config.setLoggerFactory(silentLoggerFactory)
                  config.setKeepAliveProvider(KeepAliveProvider.KEEP_ALIVE)
                  new SSHClient(config)
                }
                .mapError(_ => Failure.Unavailable)
            )((client, exit) => ZIO.when(exit.isFailure)(close(client)).unit)
            rejected <- ZIO.succeed(new AtomicBoolean(false))
            agentFailed <- ZIO.succeed(new AtomicBoolean(false))
            credential <- ZIO
              .attemptBlocking {
                client.addHostKeyVerifier(hostVerifier(rejected))
                credentialFor(client, agentFailed)
              }
              .mapError(_ => Failure.Credentials)
            _ <- ZIO
              .attemptBlockingCancelable {
                client.setConnectTimeout(10000)
                client.setTimeout(10000)
                client.getTransport.setTimeoutMs(10000)
                client.getConnection.setTimeoutMs(10000)
                client.connect(config.host, config.port)
                credential.authenticate(client, config.user)
                // Bound handshakes, not quiet commands: liveness after authentication is owned by keepalives.
                client.getSocket.setSoTimeout(0)
                client.getConnection.getKeepAlive.setKeepAliveInterval(15)
                client.getConnection.getKeepAlive.asInstanceOf[KeepAliveRunner].setMaxAliveCount(3)
              }(close(client))
              .mapError { error =>
                if rejected.get() then Failure.HostKey
                else if agentFailed.get() then Failure.Credentials
                else if error.isInstanceOf[UserAuthException] then Failure.Authentication
                else if !client.isConnected then Failure.Unavailable
                else Failure.Credentials
              }
            validation <- run(client, validationCommand("/"), 1024)
              .mapError(error => if !healthy(client) then Failure.Unavailable else error)
              .timeoutFail(Failure.Unavailable)(15.seconds)
            _ <- ZIO.fail(Failure.Directory).unless(validation.exitCode == 0)
            _ <- state.update(_.copy(client = Some(client)))
            _ <- ZIO.logInfo("SSH connection established and authenticated")
          } yield client
        }
        .tapError(error => ZIO.logWarning(s"SSH connection attempt failed: ${error.getMessage}"))
        .onInterrupt(ZIO.logInfo("SSH connection attempt interrupted"))
    }

  /** Exactly one host-key trust source: a configured known_hosts file or a pinned SHA-256 fingerprint. */
  private def hostVerifier(rejected: AtomicBoolean): HostKeyVerifier =
    val delegate: HostKeyVerifier = config.knownHosts match
      case Some(path) => new OpenSSHKnownHosts(new File(path), silentLoggerFactory)
      case None       => new PinnedHostKeyVerifier(config.hostKeyFingerprint.getOrElse(""))
    new HostKeyVerifier {
      override def verify(hostname: String, port: Int, key: PublicKey): Boolean = {
        val accepted = delegate.verify(hostname, port, key)
        if !accepted then rejected.set(true)
        accepted
      }
      override def findExistingAlgorithms(hostname: String, port: Int): java.util.List[String] =
        delegate.findExistingAlgorithms(hostname, port)
    }

  /** Exactly one credential source: a key file, or identities held by the configured SSH agent. */
  private def credentialFor(client: SSHClient, agentFailed: AtomicBoolean): Credential =
    config.privateKey match
      case Some(path) => Credential.KeyFile(client.loadKeys(path, Array.emptyCharArray))
      case None       =>
        val socket = agentSocket
        val identities = SshAgent.identities(socket)
        if identities.isEmpty then throw new IOException("SSH agent holds no identities")
        val methods = identities.map { identity =>
          val provider = SshAgent.AgentKeyProvider(socket, identity, agentFailed)
          new SshAgent.AgentAuthPublickey(provider).asInstanceOf[AuthMethod]
        }
        Credential.Agent(methods.asJava)

  /** `env` resolves the server process environment at connect time; a literal absolute socket path is used as given. */
  private def agentSocket: Path =
    val reference = config.sshAgent.getOrElse(throw new IOException("Missing SSH agent reference"))
    val value =
      if reference == RemoteTargetConfig.AgentEnvironment then
        sys.env.getOrElse("SSH_AUTH_SOCK", throw new IOException("SSH_AUTH_SOCK is not set"))
      else reference
    if value.isEmpty || value.exists(Character.isISOControl) then throw new IOException("Invalid SSH agent socket")
    else Path.of(value)

  private def run(client: SSHClient, command: String, maxOutputBytes: Int): IO[Failure, CommandOutput] =
    ZIO.scoped {
      for {
        session <- ZIO.acquireRelease(
          ZIO.attemptBlocking(client.startSession()).mapError(_ => Failure.OutcomeUnknown)
        )(session => ZIO.attemptBlocking(session.close()).ignore)
        cancel = ZIO.attemptBlocking(session.close()).ignore
        execution <- ZIO.attemptBlockingCancelable(session.exec(command))(cancel).mapError(_ => Failure.OutcomeUnknown)
        buffer <- ZIO.succeed(new OutputBuffer(maxOutputBytes))
        drain = (input: InputStream) =>
          ZIO.attemptBlockingCancelable(buffer.drain(input))(cancel).mapError(_ => Failure.OutcomeUnknown)
        _ <- drain(execution.getInputStream)
          .zipPar(drain(execution.getErrorStream))
          .zipPar(
            ZIO.attemptBlockingCancelable(execution.join())(cancel).mapError(_ => Failure.OutcomeUnknown)
          )
        code <- ZIO.fromOption(Option(execution.getExitStatus)).orElseFail(Failure.MissingExitStatus)
        _ <- ZIO.fail(Failure.OutcomeUnknown).unless(healthy(client))
      } yield CommandOutput(code.intValue, code == 124 || code == 137, buffer.output, buffer.truncated)
    }

  private def idleDelay: UIO[Duration] =
    for {
      now <- Clock.nanoTime
      current <- state.get
    } yield {
      if current.client.isEmpty then idleTimeout
      else if current.active > 0 then idleTimeout.min(1.second)
      else Duration.fromNanos(math.max(1L, idleTimeout.toNanos - (now - current.lastUsed)))
    }

  private def expireIdle: UIO[Unit] = gate.withPermit {
    for {
      now <- Clock.nanoTime
      current <- state.get
      _ <- ZIO.when(current.active == 0 && now - current.lastUsed >= idleTimeout.toNanos) {
        ZIO.foreachDiscard(current.client) { client =>
          ZIO.logAnnotate("ssh.target", MachineId.value(machine))(
            ZIO.logInfo("SSH idle timeout reached; closing transport")
          ) *>
            state.update(_.copy(client = None)) *> close(client)
        }
      }
    } yield ()
  }

  private def shutdown: UIO[Unit] = gate.withPermit {
    state.modify(s => (s.client, s.copy(client = None, closed = true))).flatMap(ZIO.foreachDiscard(_)(close))
  }
}

object SshWorkspace {
  enum TransportState {
    case Ready, Disconnected, Unavailable, Closed
  }

  /** One target's credential source; the SSH agent path never exports a private key. */
  private enum Credential {
    case KeyFile(provider: KeyProvider)
    case Agent(methods: java.util.List[AuthMethod])

    def authenticate(client: SSHClient, user: String): Unit = this match
      case KeyFile(provider) => client.authPublickey(user, provider)
      case Agent(methods)    => client.auth(user, methods)
  }

  /** Pins one host key by its OpenSSH SHA-256 fingerprint; unknown or changed keys fail closed. */
  private[tool] final class PinnedHostKeyVerifier(expected: String) extends HostKeyVerifier {
    override def verify(hostname: String, port: Int, key: PublicKey): Boolean = fingerprint(key) == expected

    override def findExistingAlgorithms(hostname: String, port: Int): java.util.List[String] =
      java.util.Collections.emptyList()
  }

  /** The `ssh-keygen -lf` rendering: SHA-256 over the SSH wire-format public key, unpadded base64. */
  private[tool] def fingerprint(key: PublicKey): String =
    val blob = new Buffer.PlainBuffer().putPublicKey(key).getCompactData
    "SHA256:" + Base64.getEncoder.withoutPadding.encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))

  /** Deliberately excludes underlying SSH exceptions, hosts, key paths and credential material. */
  enum Failure(message: String) extends RuntimeException(message) {
    case InvalidTarget extends Failure("Invalid SSH target configuration")
    case InvalidCommand extends Failure("Invalid remote command limits or command")
    case Unavailable extends Failure("SSH transport unavailable; command was not dispatched")
    case HostKey extends Failure("SSH host key verification failed")
    case Authentication extends Failure("SSH authentication rejected")
    case Credentials extends Failure("Unable to load SSH credentials, agent or known hosts")
    case Directory extends Failure("Remote directory is unavailable or Bash/GNU timeout is missing")
    case OutcomeUnknown extends Failure("SSH command failed; remote outcome may be unknown; command was not replayed")
    case MissingExitStatus extends Failure("SSH command did not report an exit status; remote outcome may be unknown")
    case ClientDeadline extends Failure("SSH client deadline exceeded; remote outcome may be unknown")
    case Closed extends Failure("SSH workspace is closed")
  }

  private case class State(
      client: Option[SSHClient] = None,
      active: Int = 0,
      lastUsed: Long,
      blocked: Option[Failure] = None,
      closed: Boolean = false
  )

  /** Bounded by configured machines, independent of sessions and history. Construction never loads keys or dials. */
  def cache(targets: Map[MachineId, RemoteTargetConfig]): ZIO[Scope, Failure, Map[MachineId, SshWorkspace]] =
    ZIO
      .foreach(targets.toList) { target =>
        make(target, 5.minutes).map(target._1 -> _)
      }
      .map(_.toMap)

  /** Open a named target and validate its configured directory. The machine ID is retained for transport logs. */
  def open(target: (MachineId, RemoteTargetConfig)): ZIO[Scope, Failure, SshWorkspace] = open(target, 5.minutes)

  private[tool] def open(
      target: (MachineId, RemoteTargetConfig),
      idleTimeout: Duration
  ): ZIO[Scope, Failure, SshWorkspace] =
    make(target, idleTimeout).tap(_.validate(target._2.directory))

  private def make(
      target: (MachineId, RemoteTargetConfig),
      idleTimeout: Duration
  ): ZIO[Scope, Failure, SshWorkspace] =
    for {
      _ <- ZIO.fail(Failure.InvalidTarget).unless(target._2.isValid)
      now <- Clock.nanoTime
      state <- Ref.make(State(lastUsed = now))
      gate <- Semaphore.make(1)
      workspace <- ZIO.acquireRelease(ZIO.succeed(new SshWorkspace(target, state, gate, idleTimeout)))(_.shutdown)
      _ <- (workspace.idleDelay.flatMap(ZIO.sleep(_)) *> workspace.expireIdle).forever.forkScoped
    } yield workspace

  // SSHJ diagnostics may contain credential paths; expose only sanitized service failures.
  private val silentLoggerFactory: LoggerFactory = new LoggerFactory {
    override def getLogger(name: String): org.slf4j.Logger = NOPLogger.NOP_LOGGER
    override def getLogger(clazz: Class[?]): org.slf4j.Logger = NOPLogger.NOP_LOGGER
  }

  private def healthy(client: SSHClient): Boolean = client.isConnected && client.isAuthenticated
  private def close(client: SSHClient): UIO[Unit] = ZIO.attemptBlocking(client.close()).ignore

  private[tool] def quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

  private[tool] def wrap(directory: String, command: String, timeout: Duration): String = {
    val seconds = BigDecimal(timeout.toNanos) / BigDecimal(1000000000)
    s"cd -P -- ${quote(directory)} && exec timeout --signal=TERM --kill-after=5s ${seconds.bigDecimal.toPlainString}s bash -c ${quote(command)}"
  }

  private def validationCommand(directory: String): String =
    s"cd -P -- ${quote(directory)} && test -d . && command -v bash >/dev/null && timeout --version >/dev/null 2>&1"

  private final class OutputBuffer(limit: Int) {
    private val bytes = new ByteArrayOutputStream(math.min(limit, 8192))
    private var discarded = false

    def drain(input: InputStream): Unit = {
      val chunk = new Array[Byte](8192)
      var size = input.read(chunk)
      while size != -1 do {
        synchronized {
          val retained = math.min(size, limit - bytes.size())
          bytes.write(chunk, 0, retained)
          if retained < size then discarded = true
        }
        size = input.read(chunk)
      }
    }

    def output: String = synchronized(new String(bytes.toByteArray, UTF_8))
    def truncated: Boolean = synchronized(discarded)
  }
}
