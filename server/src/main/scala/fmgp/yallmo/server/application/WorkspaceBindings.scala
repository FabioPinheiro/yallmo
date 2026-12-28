package fmgp.yallmo.server.application

import fmgp.yallmo.model.{MachineId, WorkspaceContext, YallmoError}
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.RemoteTargetConfig
import fmgp.yallmo.tool.*
import java.nio.file.Path
import zio.*

/** Stateless history binding. The cache owns only machine resources, never a conversation's selection. */
private[application] final class WorkspaceBindings private (
    targets: Map[MachineId, RemoteTargetConfig],
    local: WorkspaceContext.Local,
    transports: Map[MachineId, SshWorkspace]
) {
  import WorkspaceBindings.failure

  private def effective(workspace: WorkspaceContext, remote: Boolean): WorkspaceContext = workspace match {
    case WorkspaceContext.Here              => local
    case _: WorkspaceContext.SSH if !remote => local
    case other                              => other
  }

  private def transport(machine: MachineId, key: FunctionKey): IO[YallmoError, SshWorkspace] =
    ZIO.fromOption(transports.get(machine)).orElseFail(failure(key, "Unknown or unavailable remote target"))

  // Keep the actual captured path unchanged, but never let a directory inject extra prompt lines.
  private def displayPath(path: String): String = path.flatMap { c =>
    if c.isControl || c == '\u2028' || c == '\u2029' then f"\\u${c.toInt}%04x" else c.toString
  }

  private def snapshot(workspace: WorkspaceContext, remote: Boolean): UIO[String] = effective(workspace, remote) match {
    case WorkspaceContext.SSH(machine, cwd) =>
      transports.get(machine).fold[UIO[String]](ZIO.succeed("Unavailable"))(_.status.map(_.toString)).map { state =>
        s"Workspace: SSH target=${MachineId.value(machine)}, cwd=${displayPath(cwd)}, transport=$state. Authorized read/ls/write/edit and Bash follow selection; private rooted files and Git are blocked. Skills, storage and Scalamode remain host-side. No local fallback or replay."
      }
    case WorkspaceContext.Local(cwd) =>
      val names = if remote && targets.nonEmpty then
        " Remote targets: " + targets.keysIterator.map(MachineId.value).toList.sorted.mkString(", ")
      else ""
      ZIO.succeed(
        s"Workspace: local, cwd=${displayPath(cwd)}, transport=local. Authorized read/ls/write/edit, Bash and Git follow cwd; private filesystem roots stay fixed. Skills, storage and Scalamode remain host-side.$names"
      )
    case WorkspaceContext.Here => ZIO.dieMessage("effective workspace must be explicit")
  }

  def bind(agent: ResolvedAgent, accepted: WorkspaceContext): UIO[ResolvedAgent] = {
    val remote = agent.program.capabilities.allowsTool(RemoteToolDefinition.name)
    val selection = effective(accepted, remote)
    val fixedLocal = !remote && accepted.isInstanceOf[WorkspaceContext.SSH]
    val hasCwd = agent.context.functions.exists(_.name == WorkspaceToolDefinition.Cwd)
    val prompt = if fixedLocal then
      ZIO.succeed(Option.when(hasCwd)("Only fixed local operations are available. Directory changes are disabled."))
    else if hasCwd || accepted != WorkspaceContext.Here || (remote && targets.nonEmpty)
    then snapshot(selection, remote).map(Some(_))
    else ZIO.none
    prompt.map(text =>
      agent.bindFunctions(
        {
          case function: WorkspaceBindings.Unbound => control(function.definition, remote, accepted)
          case other                               => route(other, remote, selection, allowOtherDirectories = true)
        },
        text
      )
    )
  }

  /** Supply only the operation associated with this function, never an SSH executor for a file permission. */
  private def capture(
      key: FunctionKey,
      destination: WorkspaceContext,
      remote: Boolean,
      allowOtherDirectories: Boolean
  ): IO[YallmoError, CapturedWorkspace] =
    destination match {
      case _: WorkspaceContext.SSH if !remote => ZIO.fail(failure(key, "Remote connect permission required"))
      case WorkspaceContext.SSH(machine, cwd)
          if !allowOtherDirectories && targets.get(machine).exists(_.directory != cwd) =>
        ZIO.fail(failure(key, "Changing remote directory is not permitted"))
      case WorkspaceContext.SSH(machine, cwd) if key == BashToolDefinition.Execute =>
        transport(machine, key).map(ssh => CapturedWorkspace(destination, bash = Some(ssh.at(cwd))))
      case WorkspaceContext.SSH(machine, cwd) if ApplicationTools.fileFunctions.contains(key) =>
        transport(machine, key).map(ssh => CapturedWorkspace(destination, files = Some(ssh.filesAt(cwd))))
      case WorkspaceContext.Local(cwd) if ApplicationTools.fileFunctions.contains(key) =>
        ZIO
          .attempt(CapturedWorkspace(destination, files = Some(LocalWorkspaceFiles.at(Path.of(cwd)))))
          .mapError(_ => YallmoError.InvalidToolArguments(key, "Invalid workspace directory"))
      case _ => ZIO.succeed(CapturedWorkspace(destination))
    }

  private def route(
      function: AgentFunction[RunContext],
      remote: Boolean,
      selection: WorkspaceContext,
      allowOtherDirectories: Boolean
  ): AgentFunction[RunContext] =
    ApplicationTools.workspaceAware(function) match {
      case aware: WorkspaceFunction[RunContext] @unchecked =>
        new AgentFunction[RunContext] {
          val definition = aware.definition
          override private[yallmo] def workspaceFor(current: WorkspaceContext) = effective(current, remote)
          def execute(call: ExternalFunctionCall) = executeAt(call, selection)
          override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) = {
            val destination = if workspace == WorkspaceContext.Here then local else workspace
            capture(definition.name, destination, remote, allowOtherDirectories).flatMap { value =>
              ZIO
                .attempt(aware.inWorkspace(value))
                .mapError(_ => YallmoError.InvalidToolArguments(call.functionKey, "Invalid workspace directory"))
                .flatMap(_.execute(call))
            }
          }
        }
      case other => other
    }

  /** Direct explicit invokes retain stricter control permissions, not the history workflow's selection authority. */
  def direct(agent: ResolvedAgent): ResolvedAgent = {
    def permits(key: FunctionKey) = agent.context.functions.exists(_.name == key)
    val authorized =
      agent.program.capabilities.allowsTool(RemoteToolDefinition.name) && permits(RemoteToolDefinition.Connect)
    val allowOtherDirectories = permits(WorkspaceToolDefinition.Cwd)
    agent.bindFunctions(route(_, authorized, local, allowOtherDirectories))
  }

  private def changeDirectory(workspace: WorkspaceContext, path: String): IO[YallmoError, WorkspaceContext] = {
    val key = WorkspaceToolDefinition.Cwd
    workspace match {
      case WorkspaceContext.SSH(machine, cwd) =>
        for {
          ssh <- transport(machine, key)
          directory <- ssh.resolveCwd(cwd, path).mapError(error => failure(key, error.getMessage))
        } yield WorkspaceContext.SSH(machine, directory)
      case WorkspaceContext.Local(cwd) =>
        for {
          base <- ZIO.attempt(Path.of(cwd)).mapError(_ => failure(key, "Invalid workspace directory"))
          directory <- LocalWorkspaceFiles.resolveCwd(base, path).mapError(error => failure(key, error.toString))
        } yield WorkspaceContext.Local(directory.toString)
      case WorkspaceContext.Here => ZIO.dieMessage("effective workspace must be explicit")
    }
  }

  private def control(schema: FunctionToolDefinition, remote: Boolean, accepted: WorkspaceContext): AgentFunction[Any] =
    new AgentFunction[Any] {
      val definition = schema
      override private[yallmo] def workspaceFor(current: WorkspaceContext) = effective(current, remote)
      def execute(call: ExternalFunctionCall) = executeAt(call, accepted)
      override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) = {
        def changed(next: WorkspaceContext) =
          snapshot(next, remote).map(ExternalFunctionResult.WorkspaceChanged(_, next))
        val sshSelected = accepted.isInstanceOf[WorkspaceContext.SSH] || workspace.isInstanceOf[WorkspaceContext.SSH]
        if call.functionKey != schema.name || (!remote && call.functionKey != WorkspaceToolDefinition.Cwd) then
          ZIO.fail(failure(call.functionKey, "Workspace control is not permitted"))
        else
          call.functionKey match {
            case WorkspaceToolDefinition.Cwd if !remote && sshSelected =>
              ZIO.fail(failure(call.functionKey, "Cannot change an SSH workspace without remote permission"))
            case WorkspaceToolDefinition.Cwd =>
              WorkspaceToolDefinition.cwd.invoke(call) { args =>
                changeDirectory(effective(workspace, remote), args.path).flatMap(changed)
              }
            case RemoteToolDefinition.Status =>
              RemoteToolDefinition.status.invoke(call)(_ => snapshot(workspace, remote))
            case RemoteToolDefinition.Disconnect =>
              RemoteToolDefinition.disconnect.invoke(call) { _ =>
                ZIO.logInfo(
                  "remoteDisconnect requested; returning to local workspace routing (shared SSH transport retained)"
                ) *>
                  changed(local)
              }
            case RemoteToolDefinition.Connect =>
              RemoteToolDefinition.connect.invoke(call) { args =>
                ZIO.logAnnotate("ssh.target", MachineId.value(args.target)) {
                  (for {
                    _ <- ZIO.logInfo("remoteConnect requested; validating SSH target and directory")
                    target <- ZIO
                      .fromOption(targets.get(args.target))
                      .orElseFail(failure(call.functionKey, "Unknown remote target"))
                    ssh <- transport(args.target, call.functionKey)
                    directory <- ssh
                      .resolveCwd("/", target.directory)
                      .mapError(error => failure(call.functionKey, error.getMessage))
                    result <- changed(WorkspaceContext.SSH(args.target, directory))
                    _ <- ZIO.logInfo(
                      "remoteConnect succeeded; SSH target and directory validated for workspace selection"
                    )
                  } yield result)
                    .tapError(error =>
                      ZIO.logWarning(s"remoteConnect failed; workspace unchanged: ${error.getMessage}")
                    )
                    .onInterrupt(ZIO.logInfo("remoteConnect interrupted; workspace unchanged"))
                }
              }
            case _ => ZIO.fail(failure(call.functionKey, "Unknown workspace control"))
          }
      }
    }
}

private[application] object WorkspaceBindings {
  def make(
      targets: Map[MachineId, RemoteTargetConfig],
      localDirectory: String
  ): ZIO[Scope, YallmoError, WorkspaceBindings] =
    SshWorkspace
      .cache(targets)
      .mapError(error => YallmoError.InvalidConfig(error.getMessage))
      .map(new WorkspaceBindings(targets, WorkspaceContext.Local(localDirectory), _))

  private def failure(key: FunctionKey, message: String): YallmoError =
    YallmoError.ToolExecutionFailed(key, message, new IllegalStateException(message))

  // Only bind runtime controls here, never over a trusted custom implementation.
  private final class Unbound(val definition: FunctionToolDefinition) extends AgentFunction[Any] {
    override private[yallmo] def bindEnvironment[R](environment: ZEnvironment[R]): AgentFunction[Any] = this
    def execute(call: ExternalFunctionCall) =
      ZIO.fail(failure(call.functionKey, "Workspace controls require accepted history execution"))
  }

  val cwd: AgentFunction[Any] = new Unbound(WorkspaceToolDefinition.CwdDefinition)
  val remoteControls: Chunk[AgentFunction[Any]] =
    Chunk.fromIterable(RemoteToolDefinition.functions.toList.sortBy(_.name.value)).map(new Unbound(_))
}
