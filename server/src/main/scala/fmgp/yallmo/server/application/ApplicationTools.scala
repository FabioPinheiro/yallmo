package fmgp.yallmo.server.application

import fmgp.yallmo.tool.bloodcode.BloodCodeToolDefinition
import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor, ScalaCodeExecutors}
import fmgp.yallmo.tool.scalamode.{ScalamodeTool, ScalamodeToolDefinition}

import fmgp.yallmo.skill.{ReadSkillTool, SkillService}
import fmgp.yallmo.tool.*
import fmgp.yallmo.tool.utpc.UTPCToolDefinition

import fmgp.yallmo.fs.{FileSystem, FsRead, FsWrite}
import fmgp.yallmo.orchestration.{AgentFunction, AgentTool, RunContext}
import fmgp.yallmo.tool.sdlc.{SdlcService, SdlcTools}
import zio.*

import java.nio.file.Path

/** Tools selected for one application startup.
  *
  * Only these tools are put in both the agent context and the runner. The availability value is retained for clients to
  * display.
  */
final case class StartupTools(
    functions: Chunk[AgentFunction[ApplicationTools.Environment]],
    availability: ToolAvailability,
    filesystem: Option[FsRead] = None,
    filesystemWrite: Option[FsWrite] = None
) {
  def tools: Chunk[AgentTool[ApplicationTools.Environment]] =
    AgentTool.group(ApplicationTools.ToolDefinitions, functions)
}

/** Client-neutral availability: individual functions retain their own failure reasons and explicit tool ownership. */
final case class ToolAvailability(
    availableFunctions: Chunk[FunctionKey],
    unavailableFunctions: Chunk[(FunctionKey, Chunk[String])],
    ownership: Map[FunctionKey, ToolKey] = Map.empty
) {
  def availableTools: Chunk[(ToolKey, Chunk[FunctionKey])] =
    availableFunctions.flatMap(ownership.get).distinct.map { toolKey =>
      toolKey -> availableFunctions.filter(key => ownership.get(key).contains(toolKey))
    }
}

object ToolAvailability {
  def from(
      available: Chunk[FunctionToolDefinition],
      unavailable: Chunk[(FunctionKey, Chunk[String])],
      catalog: Chunk[ToolDefinition] = Chunk.empty
  ): ToolAvailability = ToolAvailability(
    available.map(_.name),
    unavailable,
    catalog.flatMap(tool => tool.functions.map(function => function.name -> tool.name)).toMap
  )
}

/** Core tool composition: project files and processes use the workspace; SDLC uses server storage.
  */
object ApplicationTools {
  type Environment = BashExecutor & GitClient & ScalaExecutor

  val Definitions: Chunk[FunctionToolDefinition] =
    Chunk.empty
      ++ Chunk(
        FilesystemToolDefinition.ReadDefinition,
        FilesystemToolDefinition.LsDefinition,
        FilesystemWriteToolDefinition.WriteDefinition,
        FilesystemWriteToolDefinition.EditDefinition,
        WorkspaceToolDefinition.CwdDefinition,
        BashToolDefinition.ExecuteDefinition,
        RepositoryChangesTool.definition,
        RepositoryChangesToolDefinition.CommitDefinition,
        ScalamodeTool.definition,
        BloodCodeToolDefinition.Definition
      )
      ++ SdlcTools.Definitions
      ++ Chunk(
        SkillsToolDefinition.ReadSkillDefinition,
        SkillsToolDefinition.SearchSkillsDefinition,
        UTPCToolDefinition.Definition
      )
      ++ Chunk.fromIterable(RemoteToolDefinition.functions)

  val ToolDefinitions: Chunk[ToolDefinition] = Chunk(
    FilesystemToolDefinition,
    FilesystemWriteToolDefinition,
    WorkspaceToolDefinition,
    BashToolDefinition,
    RepositoryChangesToolDefinition,
    ScalamodeToolDefinition,
    BloodCodeToolDefinition,
    SdlcToolDefinition,
    SkillsToolDefinition,
    UTPCToolDefinition,
    RemoteToolDefinition,
  )

  val live: ULayer[Environment] =
    BashExecutor.live ++ GitClient.live ++ ScalaCodeExecutors.live

  /** Probes requirements without executing tools and logs availability once at startup. */
  def evaluate(
      workspace: Path,
      storageRoot: Option[Path],
      sharedSdlc: Option[SdlcService] = None,
      skills: SkillService = SkillService.empty,
      utpc: Option[fmgp.yallmo.tool.utpc.UTPCTool] = None,
      hasRemotes: Boolean = false,
      includeGitCommit: Boolean = false
  ): URIO[Environment, StartupTools] =
    for {
      filesystem <- FileSystem.open(workspace.toString).option
      files = filesystem.map(_ => LocalWorkspaceFiles.at(workspace))
      storage <- ZIO.foreach(storageRoot)(root => FileSystem.open(root.toString).option).map(_.flatten)
      service <- sharedSdlc match {
        case Some(value) => ZIO.some(value)
        case None        => ZIO.foreach(storage)(fs => SdlcService.make(fs, fs))
      }
      sdlc = service.map(SdlcTools.make)
      storageReason =
        if storageRoot.isEmpty then "SDLC tools require server filesystem storage"
        else "server storage is not an accessible directory"
      hasBash <- ZIO.serviceWithZIO[BashExecutor](_.isAvailable)
      gitStatus <- ZIO.serviceWithZIO[GitClient] { git =>
        git.isAvailable.flatMap {
          case false => ZIO.succeed(Left("git is not available on PATH"))
          case true  =>
            git.isWorkTree(workspace).map(isWorkTree => Either.cond(isWorkTree, (), "workspace is not a Git work tree"))
        }
      }
      hasScala <- ZIO.serviceWithZIO[ScalaExecutor](_.isAvailable)
      fileTools = Chunk(new ReadTool, new LsTool, new WriteTool, new EditTool)
      unavailable = (if files.isEmpty then
                       fileTools.map(_.definition.name -> Chunk("workspace is not an accessible directory"))
                     else Chunk.empty) ++ Chunk.fromIterable(
        List(
          Option.unless(hasBash)(BashToolDefinition.Execute -> Chunk("bash is not available on PATH")),
          gitStatus.left.toOption.map(reason => RepositoryChangesToolDefinition.Inspect -> Chunk(reason)),
          Option
            .when(includeGitCommit)(gitStatus.left.toOption)
            .flatten
            .map(reason => RepositoryChangesToolDefinition.Commit -> Chunk(reason)),
          Option.unless(hasScala)(
            ScalamodeToolDefinition.Execute -> Chunk("Scala CLI (scala-cli) is not available on PATH")
          ),
          Some(
            SkillsToolDefinition.SearchSkills -> Chunk("Skill search requires an enabled scoped application runtime")
          ),
        ).flatten
      ) ++ (if service.isEmpty then SdlcTools.Definitions.map(definition => definition.name -> Chunk(storageReason))
            else Chunk.empty)
      available = Chunk.fromIterable(files).flatMap(adapter => fileTools.map(bindFilesystem(_, adapter))) ++
        Chunk(WorkspaceBindings.cwd) ++ Chunk.fromIterable(
          List[Option[AgentFunction[Environment]]](
            Option.when(hasBash)(new BashTool(workspace)),
            gitStatus.toOption.map(_ => new RepositoryChangesTool(workspace)),
            Option.when(includeGitCommit && gitStatus.isRight)(new GitCommitTool(workspace)),
            Option.when(hasScala)(new ScalamodeTool()),
          ).flatten
        )
      reader =
        if skills.catalog.exists(!_.disableModelInvocation) then Chunk(ReadSkillTool(skills.catalog)) else Chunk.empty
      allAvailable = available ++ sdlc.fold(Chunk.empty[AgentFunction[Any]])(_.functions) ++ reader ++ Chunk
        .fromIterable(utpc) ++ (if hasRemotes then WorkspaceBindings.remoteControls else Chunk.empty)
      startupTools = StartupTools(
        allAvailable,
        ToolAvailability.from(allAvailable.map(_.definition), unavailable, ToolDefinitions),
        filesystem,
        filesystem
      )
      summary = startupTools.availability.availableTools
        .map { case (key, functions) =>
          s"${key.value}[${functions.map(_.value).mkString(", ")}]"
        }
        .mkString(", ")
      _ <- ZIO.logDebug(s"Startup tool availability: ${startupTools.availability}")
      _ <- ZIO.logInfo(
        s"Available tools (${startupTools.tools.size}), functions (${allAvailable.size}): $summary"
      )
    } yield startupTools

  /** Only stock files can be rebound to a private root. Keep the binding local-only even after a cwd change. */
  private[application] def selected(
      tools: Chunk[AgentFunction[RunContext]],
      filesystem: Option[FsRead],
      filesystemWrite: Option[FsWrite] = None
  ): Chunk[AgentFunction[RunContext]] = tools.map { tool =>
    tool match {
      case bound: WorkspaceFunction.Bound[?] if filesystem.nonEmpty || filesystemWrite.nonEmpty =>
        bound.original match {
          case stock: WorkspaceFileTool[?, ?] =>
            WorkspaceFunction.localOnly(bindFilesystem(stock, LocalWorkspaceFiles.rooted(filesystem, filesystemWrite)))
          case _ => tool
        }
      case _ => workspaceAware(tool)
    }
  }

  private[application] val fileFunctions =
    (FilesystemToolDefinition.functions ++ FilesystemWriteToolDefinition.functions).map(_.name)

  /** Opaque project-tool replacements remain local-only; never reconstruct them from a function key. */
  private[application] def workspaceAware(tool: AgentFunction[RunContext]): AgentFunction[RunContext] = tool match {
    case aware: WorkspaceFunction[RunContext] @unchecked => aware
    case other
        if fileFunctions.contains(other.definition.name) || Set(
          RepositoryChangesToolDefinition.Inspect,
          RepositoryChangesToolDefinition.Commit,
          BashToolDefinition.Execute
        ).contains(other.definition.name) =>
      WorkspaceFunction.localOnly(other)
    case other => other
  }

  private def bindFilesystem(tool: WorkspaceFileTool[?, ?], files: WorkspaceFiles): AgentFunction[Any] =
    AgentFunction.provideEnvironment(tool, ZEnvironment(files))
}
