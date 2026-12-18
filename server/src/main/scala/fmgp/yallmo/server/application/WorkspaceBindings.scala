package fmgp.yallmo.server.application

import fmgp.yallmo.model.{MachineId, WorkspaceContext, YallmoError}
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.RemoteTargetConfig
import fmgp.yallmo.tool.*
import zio.*

/** Stateless history binding. The cache owns only machine resources, never a conversation's selection. */
private[application] final class WorkspaceBindings private (
    targets: Map[MachineId, RemoteTargetConfig],
    local: WorkspaceContext.Local,
    transports: Map[MachineId, SshWorkspace]
) {
  import WorkspaceBindings.failure

  private def effective(workspace: WorkspaceContext): WorkspaceContext = workspace match {
    case WorkspaceContext.Here => local
    case other                 => other
  }

  private def transport(machine: MachineId, key: FunctionKey): IO[YallmoError, SshWorkspace] =
    ZIO.fromOption(transports.get(machine)).orElseFail(failure(key, "Unknown or unavailable remote target"))

  private def snapshot(workspace: WorkspaceContext): UIO[String] = effective(workspace) match {
    case WorkspaceContext.SSH(machine, cwd) =>
      transports.get(machine).fold[UIO[String]](ZIO.succeed("Unavailable"))(_.status.map(_.toString)).map { state =>
        s"Workspace: SSH target=${MachineId.value(machine)}, cwd=$cwd, transport=$state. Bash follows selection (separate permission required); project file/Git functions are blocked. Skills, storage and Scalamode remain host-side. No local fallback or command replay."
      }
    case WorkspaceContext.Local(cwd) =>
      ZIO.succeed(
        s"Workspace: local, Bash cwd=$cwd, transport=local. Bash/Git follow local cwd; readFile/listFiles retain their configured local roots (filesystem relocation deferred to V2). Remote targets: " + targets.keysIterator
          .map(MachineId.value)
          .toList
          .sorted
          .mkString(", ")
      )
    case WorkspaceContext.Here => ZIO.dieMessage("effective workspace must be explicit")
  }

  def bind(agent: ResolvedAgent, accepted: WorkspaceContext): UIO[ResolvedAgent] = {
    val authorized = agent.program.capabilities.allowsTool(RemoteToolDefinition.name)
    val selection = if authorized then effective(accepted) else local
    val prompt = if authorized && (targets.nonEmpty || accepted.isInstanceOf[WorkspaceContext.SSH]) then
      snapshot(selection).map(Some(_))
    else ZIO.none
    prompt.map(text =>
      agent.bindFunctions(
        function =>
          if RemoteToolDefinition.functions.exists(_.name == function.definition.name) then control(function.definition)
          else route(function, authorized),
        text
      )
    )
  }

  private def route(function: AgentFunction[RunContext], authorized: Boolean): AgentFunction[RunContext] =
    ApplicationTools.workspaceAware(function) match {
      case aware: WorkspaceFunction[RunContext] @unchecked =>
        new AgentFunction[RunContext] {
          val definition = aware.definition
          override private[yallmo] def workspaceFor(current: WorkspaceContext) =
            if authorized then effective(current) else local
          def execute(call: ExternalFunctionCall) = executeAt(call, WorkspaceContext.Here)
          override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) = {
            val destination = effective(workspace)
            val captured = destination match {
              case WorkspaceContext.SSH(machine, cwd) if authorized && definition.name == BashToolDefinition.Execute =>
                transport(machine, call.functionKey).map(ssh => CapturedWorkspace(destination, Some(ssh.at(cwd))))
              case _ => ZIO.succeed(CapturedWorkspace(destination))
            }
            captured.flatMap { value =>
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
    agent.bindFunctions { function =>
      val routed = route(function, authorized)
      if routed.definition.name != BashToolDefinition.Execute then routed
      else
        new AgentFunction[RunContext] {
          val definition = routed.definition
          def execute(call: ExternalFunctionCall) = routed.execute(call)
          override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) =
            workspace match {
              case WorkspaceContext.SSH(machine, cwd) =>
                if !authorized then ZIO.fail(failure(call.functionKey, "Remote connect permission required"))
                else
                  targets.get(machine) match {
                    case Some(target) if target.directory != cwd && !permits(RemoteToolDefinition.Chdir) =>
                      ZIO.fail(failure(call.functionKey, "Changing remote directory is not permitted"))
                    case _ => routed.executeAt(call, workspace)
                  }
              case _ => routed.executeAt(call, workspace)
            }
        }
    }
  }

  private def control(schema: FunctionToolDefinition): AgentFunction[Any] = new AgentFunction[Any] {
    val definition = schema
    override private[yallmo] def workspaceFor(current: WorkspaceContext) = effective(current)
    def execute(call: ExternalFunctionCall) = executeAt(call, WorkspaceContext.Here)
    override private[yallmo] def executeAt(call: ExternalFunctionCall, workspace: WorkspaceContext) = {
      def argument(key: String) = ZIO
        .attempt(ujson.read(call.argumentsJson)(key).str)
        .mapError(_ => YallmoError.InvalidToolArguments(call.functionKey, s"Expected string '$key'"))
      def validated(machine: MachineId, cwd: String): IO[YallmoError, WorkspaceContext] =
        for {
          ssh <- transport(machine, call.functionKey)
          _ <- ssh.validate(cwd).mapError(error => failure(call.functionKey, error.getMessage))
        } yield WorkspaceContext.SSH(machine, cwd)
      val change = call.functionKey match {
        case RemoteToolDefinition.Disconnect => ZIO.succeed(local)
        case RemoteToolDefinition.Connect    =>
          for {
            raw <- argument("target")
            machine <- ZIO
              .fromEither(MachineId.from(raw))
              .mapError(YallmoError.InvalidToolArguments(call.functionKey, _))
            target <- ZIO
              .fromOption(targets.get(machine))
              .orElseFail(failure(call.functionKey, "Unknown remote target"))
            next <- validated(machine, target.directory)
          } yield next
        case RemoteToolDefinition.Chdir =>
          effective(workspace) match {
            case WorkspaceContext.SSH(machine, _) => argument("directory").flatMap(validated(machine, _))
            case _                                => ZIO.fail(failure(call.functionKey, "No remote workspace selected"))
          }
        case _ => ZIO.fail(failure(call.functionKey, "Unknown remote control"))
      }
      if call.functionKey == RemoteToolDefinition.Status then snapshot(workspace).map(ExternalFunctionResult(_))
      else change.flatMap(next => snapshot(next).map(ExternalFunctionResult.WorkspaceChanged(_, next)))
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

  val unbound: Chunk[AgentFunction[Any]] =
    Chunk.fromIterable(RemoteToolDefinition.functions.toList.sortBy(_.name.value)).map { schema =>
      new AgentFunction[Any] {
        val definition = schema
        def execute(call: ExternalFunctionCall) =
          ZIO.fail(failure(call.functionKey, "Remote controls require accepted history execution"))
      }
    }
}
