package fmgp.yallmo.server.application

import fmgp.yallmo.model.{Agent, AgentId, AudioAgent, Message, MessageId, User, UserId, YallmoError}
import fmgp.yallmo.tool.ToolDefinition
import fmgp.yallmo.tool.utpc.{UTPCTool, UTPCHttpProviderImp}

import fmgp.yallmo.provider.openai.OpenAiCodexAuth
import fmgp.yallmo.tool.sdlc.SdlcService
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.orchestration.config.{ConfiguredAgentSettings, ProviderId, StreamingTranscriberConfig}
import fmgp.yallmo.fs.{FsRead, FsWrite}
import fmgp.yallmo.skill.{FileSkillService, SkillService, ReadSkillTool}
import fmgp.yallmo.model.llm.ProviderContinuation
import fmgp.yallmo.orchestration.config.ConfigService
import java.nio.channels.{FileChannel, OverlappingFileLockException}
import java.nio.file.{Files, LinkOption, Path, StandardOpenOption}
import scala.collection.immutable.VectorMap
import zio.json.ast.Json
import java.util.concurrent.ConcurrentHashMap
import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment
import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor, ScalaCodeExecutors}
import zio.*
import zio.http.Client

/** Shared application composition: one agent catalog, orchestration master and bound tool environment.
  *
  * This is the trusted in-process API for resolving agents and using core execution. The standalone factories
  * [[ServerApplication.open]] returns [[ServerExecutionService]], which adds server request policy and
  * application-owned execution lifetime around this same composition. Neither construction nor agent selection runs
  * inference. Embedded factories do not acquire the standalone storage lease. Ordinary configuration reads use the
  * service; port and authentication projections are captured at construction for lifetime-bound adapters.
  */
final class ServerApplication private (
    val master: OrchestratorLive[Any],
    val catalog: AgentCatalog[Any],
    val configuration: ConfigService,
    val browserAudioPort: Int,
    private[server] val webUsers: Map[UserId, User],
    availableContext: StaticContext[Any],
    val availability: ToolAvailability,
    val manualJs: ScalaJsRuntime,
    val skillService: SkillService,
    val liveAudio: LiveAudioService
) {
  import ServerApplication.*

  def registerUser(id: AgentId): IO[YallmoError, Unit] = catalog.registerUser(id)
  def isUser(id: AgentId): UIO[Boolean] = catalog.isUser(id)

  /** Display projection only: no provider definitions, credentials, prompts or filesystem roots. */
  def agentSummaries: UIO[Vector[AgentSummary]] =
    configuration.agents.map { definitions =>
      definitions.toVector.sortBy(pair => AgentId.value(pair._1)).map { case (id, definition) =>
        AgentSummary(
          id,
          displayText(definition.agentType),
          definition.providerIds.map(value => displayText(ProviderId.value(value))).toVector,
          definition.config.fields.collectFirst {
            case ("model", Json.Str(value)) if value.trim.nonEmpty => displayText(value.trim)
          }
        )
      }
    }

  /** Per-agent defaults only. No provider initialization or engine readiness query occurs here. */
  def streamingTranscribers
      : IO[YallmoError, Chunk[fmgp.yallmo.server.protocol.YallmoProtocol.StreamingTranscriberSettings]] =
    configuration.agents.flatMap { definitions =>
      ZIO
        .foreach(Chunk.fromIterable(definitions.toVector.sortBy(entry => AgentId.value(entry._1)))) {
          case (id, definition) if definition.agentType == StreamingTranscriberConfig.AgentType =>
            ZIO
              .fromEither(StreamingTranscriberConfig.decode(definition))
              .map(settings =>
                Some(
                  fmgp.yallmo.server.protocol.YallmoProtocol
                    .StreamingTranscriberSettings(id, settings.language, settings.persistAudio)
                )
              )
          case _ => ZIO.none
        }
        .map(_.flatten)
    }

  /** Trusted in-process audio adapter only; this is not a wire value or remote execution API. */
  def resolveTranscriber[R](
      id: AgentId,
      available: StaticContext[R]
  ): IO[YallmoError, (AudioAgent[Any], ConfiguredAgentSettings)] = {
    val checked = for {
      definition <- configuration
        .agent(id)
        .orElseFail(YallmoError.InvalidConfig("Transcriber must reference a configured agent"))
      settings <- ZIO.fromEither(ConfiguredAgentSettings.decode(definition))
      context <- ZIO.fromEither(definition.capabilities.resolve(id, available))
      _ <- ZIO
        .fail(
          YallmoError.InvalidConfig(
            "Transcription requires effectively empty capabilities.tools/skills; explicitly set each allowlist to [] to disable inherited capabilities"
          )
        )
        .unless(
          context.functions.isEmpty && context.skills.isEmpty
        )
      agent <- catalog
        .getAudioAgent(id)
        .mapError(_ => YallmoError.InvalidConfig("Selected agent requires an audio-capable agent and provider"))
    } yield (agent, settings)
    checked.mapError(error =>
      YallmoError.InvalidConfig(s"Transcriber '${displayText(AgentId.value(id))}': ${displayText(error.getMessage)}")
    )
  }

  def context(selection: Option[ResolvedAgent]): StaticContext[Any] = selection.fold(availableContext)(_.context)

  def resolve(id: AgentId): IO[YallmoError, ResolvedAgent] = resolve(id, None)

  def resolve(id: AgentId, scalamodeOverride: Option[ScalaExecutor]): IO[YallmoError, ResolvedAgent] =
    catalog
      .resolve(id, scalamodeOverride)
      .tapError(error =>
        ZIO.logError(s"Unable to load agent '${displayText(AgentId.value(id))}': ${displayText(error.getMessage)}")
      )

  def scalamodeExecutor(selected: ScalaExecutionEnvironment): IO[YallmoError, ScalaExecutor] =
    catalog.scalamodeExecutor(selected)

  def invoke(
      input: Message,
      selection: ResolvedAgent,
      manual: Option[ScalaExecutor] = None
  ): IO[YallmoError, Message] =
    (ZIO
      .fail(YallmoError.InvalidMessage("Backend-selected execution requires an explicit Scalamode ToolCall"))
      .when(manual.nonEmpty && !(input.payload match {
        case fmgp.yallmo.model.MessagePayload.ToolCall(call) => call.name == fmgp.yallmo.tool.FunctionKey.scalamode
        case _                                               => false
      })) *> master.invoke(input, AgentRunner.invocation(selection, manual), manual))

  def submitBranch(
      author: AgentId,
      parent: MessageId,
      prompt: String,
      selection: ResolvedAgent
  ): IO[BranchSubmitFailure, BranchTurn] =
    master.submitBranch(
      parent,
      author,
      AgentTask(prompt),
      AgentRunner.execution(selection, program => AgentContinuations.withCurrentContinuations(program, Int.MaxValue))
    )
}

object ServerApplication {
  val DefaultConfigPath: Path = Path.of("yallmo.json")

  /** IDs retain lookup identity; callers must sanitize IDs when rendering, as with catalog entries. Model reports only
    * a non-blank explicit setting; None does not imply a default, validation result or applicability.
    */
  final case class AgentSummary(id: AgentId, agentType: String, providerIds: Vector[String], model: Option[String])

  private def displayText(value: String): String = value.map { char =>
    if Character.isISOControl(char) || Set(
        Character.FORMAT.toInt,
        Character.LINE_SEPARATOR.toInt,
        Character.PARAGRAPH_SEPARATOR.toInt
      ).contains(Character.getType(char))
    then '?'
    else char
  }

  val DefaultSystemPrompt =
    "You are Yallmo, a concise terminal assistant. Answer the user's request concisely. Use an advertised tool only when it is needed."

  /** Captures the injected source once in an application-owned fixed service, shared with the catalog. Opens one
    * storage owner; selection stays lazy. No standalone lease is claimed.
    */
  def make(
      configuration: ConfigService,
      registeredAgents: Chunk[Agent[Any]],
      storageRoot: Option[Path] = None,
      availableFunctions: Chunk[AgentFunction[Any]] = Chunk.empty,
      workspaceFilesystem: Option[FsRead] = None,
      selectedFunctions: Option[FsRead] => Chunk[AgentFunction[Any]] = _ => Chunk.empty,
      toolDefinitions: Chunk[ToolDefinition] = ApplicationTools.ToolDefinitions,
      scalaCodeExecutor: ScalaExecutor = ScalaCodeExecutors.make(),
      workspaceFilesystemWrite: Option[FsWrite] = None,
      manualJs: ScalaJsRuntime = ScalaJsRuntime.disabled,
      skillService: Option[SkillService] = None
  ): ZIO[Client, YallmoError, ServerApplication] =
    for {
      snapshot <- configuration.snapshot
      _ <- ZIO.fromEither(StreamingTranscriberConfig.validate(snapshot))
      ownedConfiguration = ConfigService.fixed(snapshot)
      browserAudioPort <- ownedConfiguration.browserAudioPort
      webUsers <- ownedConfiguration.users
      skills <- skillService.fold(FileSkillService.make(storageRoot))(ZIO.succeed(_))
      skillFunctions =
        if skills.catalog.exists(!_.disableModelInvocation) && toolDefinitions.exists(
            _.functions.contains(fmgp.yallmo.tool.SkillsToolDefinition.ReadSkillDefinition)
          )
        then Chunk(ReadSkillTool(skills.catalog))
        else Chunk.empty
      functions =
        if availableFunctions.exists(_.definition.name == fmgp.yallmo.tool.SkillsToolDefinition.ReadSkill) then
          availableFunctions
        else availableFunctions ++ skillFunctions
      context = StaticContext[Any](
        DefaultSystemPrompt,
        skills = Chunk.fromIterable(skills.catalog),
        functions = functions.map(_.definition),
        tools = ToolDefinition
          .available(toolDefinitions, functions.map(_.definition))
      )
      _ <- ZIO.fromEither(AgentCatalog.validateCapabilities(snapshot, context))
      reader <- Promise.make[Nothing, OrchestratorLive[Any]]
      catalog <- AgentCatalog.make(
        ownedConfiguration,
        registeredAgents,
        context,
        fs => {
          val rebound = selectedFunctions(fs.orElse(workspaceFilesystem))
          if rebound.isEmpty then ApplicationTools.selected(functions, fs.orElse(workspaceFilesystem))
          else rebound
        },
        id => reader.await.flatMap(_.readBlob(id)),
        scalaCodeExecutor,
        workspaceFilesystem,
        workspaceFilesystemWrite,
        scalaJsExecutor = manualJs.executor
      )
      master <- storageRoot match {
        case None       => OrchestratorLive.inMemory(catalog)
        case Some(root) => OrchestratorLive.filesystem(root, catalog)
      }
      _ <- reader.succeed(master)
      liveAudio <- LiveAudioService.make(catalog.getStreamingAudioAgent, master)
    } yield new ServerApplication(
      master,
      catalog,
      ownedConfiguration,
      browserAudioPort,
      webUsers,
      context,
      ToolAvailability.from(functions.map(_.definition), Chunk.empty, toolDefinitions),
      manualJs,
      skills,
      liveAudio
    )

  /** Configuration file boundary for retained embedded callers; the captured client must outlive the application. */
  def load(
      registeredAgents: Chunk[Agent[Any]],
      configPath: Path = DefaultConfigPath,
      storageRoot: Option[Path] = None
  ): ZIO[Client, YallmoError, (ServerApplication, ProviderCatalog)] =
    for {
      configuration <- ConfigService.load(configPath)
      application <- make(configuration, registeredAgents, storageRoot)
      providers <- ProviderCatalog.make(configPath)
    } yield (application, providers)

  /** Bind startup services and selection-specific read tools once per cached agent generation. */
  def workspace(
      configuration: ConfigService,
      registeredAgents: Chunk[Agent[Any]],
      storageRoot: Option[Path],
      workspace: Path,
      services: ULayer[ApplicationTools.Environment] = ApplicationTools.live,
      sharedSdlc: Option[SdlcService] = None,
      manualJs: ScalaJsRuntime = ScalaJsRuntime.disabled
  ): ZIO[Scope & Client, YallmoError, ServerApplication] =
    for {
      environment <- services.build
      skills <- FileSkillService.make(storageRoot)
      client <- ZIO.service[Client]
      utpc <- UTPCTool.load(storageRoot, new UTPCHttpProviderImp(client))
      startup <- ApplicationTools
        .evaluate(workspace, storageRoot, sharedSdlc, skills, utpc)
        .provideEnvironment(environment)
      tools = startup.functions.map { tool =>
        tool match {
          case reader: ReadSkillTool => reader
          case other                 => AgentFunction.provideEnvironment(other, environment)
        }
      }
      application <- make(
        configuration,
        registeredAgents,
        storageRoot,
        tools,
        startup.filesystem,
        fs => ApplicationTools.selected(tools, fs),
        scalaCodeExecutor = environment.get[ScalaExecutor],
        workspaceFilesystemWrite = startup.filesystemWrite,
        manualJs = manualJs,
        skillService = Some(skills)
      )
    } yield new ServerApplication(
      application.master,
      application.catalog,
      application.configuration,
      application.browserAudioPort,
      application.webUsers,
      application.context(None),
      startup.availability,
      manualJs,
      application.skillService,
      application.liveAudio
    )

  type ToolEnvironment = ApplicationTools.Environment
  type Environment = Client & ToolEnvironment

  private val ownedRoots = ConcurrentHashMap.newKeySet[Path]()

  /** Provide around the entire open/listen/serve lifetime, not just registry construction: it captures the client. */
  val live: ZLayer[Any, Throwable, Environment] =
    Client.default ++ ApplicationTools.live

  /** Opens the standalone execution service and its shared application under a scoped storage lease. The returned
    * service owns admitted work beyond individual caller waits, but must not escape this scope or the lifetime of the
    * supplied HTTP/tool services. No agent is selected or executed at startup.
    */
  def open(
      storage: Path,
      configPath: Path,
      workspace: Option[Path] = None,
      sharedSdlc: Option[SdlcService] = None,
      manualJs: ScalaJsRuntime = ScalaJsRuntime.disabled
  ): ZIO[Scope & Environment, Throwable, ServerExecutionService] =
    openConfigured(storage, configPath, workspace, sharedSdlc, manualJs)

  private def openConfigured(
      storage: Path,
      configPath: Path,
      workspace: Option[Path],
      sharedSdlc: Option[SdlcService],
      manualJs: ScalaJsRuntime
  ): ZIO[Scope & Environment, Throwable, ServerExecutionService] =
    ZIO.uninterruptibleMask { restore =>
      for {
        parent <- ZIO.service[Scope]
        // Failed opens release ownership immediately, even if the caller catches the failure in a longer-lived scope.
        ownership <- parent.fork
        application <- restore(compose(storage, configPath, workspace, sharedSdlc, manualJs))
          .provideSomeEnvironment[Scope & Environment](_.add[Scope](ownership))
          .onExit {
            case Exit.Success(_) => ZIO.unit
            case failure         => ownership.close(failure)
          }
      } yield application
    }

  private def compose(
      storage: Path,
      configPath: Path,
      workspace: Option[Path],
      sharedSdlc: Option[SdlcService],
      manualJs: ScalaJsRuntime
  ): ZIO[Scope & Environment, Throwable, ServerExecutionService] =
    for {
      root <- existingDirectory(storage, "Storage directory must already exist and be accessible")
      _ <- lease(root)
      selectedWorkspace <- existingDirectory(
        workspace.getOrElse(Path.of("")),
        "Workspace directory must already exist and be accessible"
      )
      configuration <- ConfigService.load(configPath)
      environment <- ZIO.environment[ToolEnvironment]
      opened <- ServerApplication
        .workspace(
          configuration,
          Chunk.empty,
          Some(root),
          selectedWorkspace,
          ZLayer.succeedEnvironment(environment),
          sharedSdlc,
          manualJs
        )
        .mapError(error =>
          new IllegalStateException(
            s"Unable to initialize configured application: ${error.getMessage}",
            error
          )
        )
      // Registered after storage/tools: all application work finalizes before their ownership is released.
      scope <- ZIO.service[Scope].flatMap(_.fork)
      inFlight <- Ref.make(Set.empty[SessionId])
      continuations <- Ref.make(Map.empty[SessionId, (AgentId, Set[ProviderContinuation])])
      captures <- Ref.make(VectorMap.empty[SessionId, Path])
      recovery <- TurnRecoveryRegistry.make()
      catalog <- ProviderCatalog.make(configPath)
      client <- ZIO.service[Client]
      providers <- ProviderAdministration.make(
        catalog,
        OpenAiCodexAuth.oauthFlow(client),
        (id, credentials) => opened.catalog.updateChatGptCredentials(id, credentials).fold(_ => false, _ => true)
      )
    } yield new ServerExecutionService(
      opened,
      selectedWorkspace,
      providers,
      scope,
      inFlight,
      continuations,
      captures,
      recovery,
      root.resolve("logs").resolve("debug")
    )

  private def existingDirectory(path: Path, message: String): Task[Path] =
    ZIO
      .attemptBlocking {
        val canonical = path.toRealPath()
        if !Files.isDirectory(canonical) then throw new IllegalArgumentException(message)
        canonical
      }
      .mapError(_ => new IllegalArgumentException(message))

  /** Cooperative standalone ownership only, not a storage mutation mutex or an external-writer/auth boundary. Never
    * unlink the persistent lock file: another owner could otherwise lock a different inode at the same path.
    */
  private[server] def lease(root: Path): ZIO[Scope, Throwable, Unit] =
    for {
      // On some systems closing a second channel can release this JVM's existing OS lock. Reject before opening it.
      _ <- ZIO.acquireRelease(
        ZIO.attempt {
          if !ownedRoots.add(root) then
            throw new IllegalStateException("Storage directory is already owned by a standalone server")
        }
      )(_ => ZIO.succeed { ownedRoots.remove(root); () })
      channel <- ZIO.acquireRelease(
        ZIO
          .attemptBlocking {
            FileChannel.open(
              root.resolve(".yallmo-server.lock"),
              StandardOpenOption.CREATE,
              StandardOpenOption.WRITE,
              LinkOption.NOFOLLOW_LINKS
            )
          }
          .mapError(_ =>
            new IllegalStateException("Unable to acquire server storage lease; lock file must not be a symlink")
          )
      )(channel => ZIO.attemptBlocking(channel.close()).orDie)
      _ <- ZIO.acquireRelease(
        ZIO
          .attemptBlocking {
            val lock = try channel.tryLock()
            catch { case _: OverlappingFileLockException => null }
            if lock == null then
              throw new IllegalStateException("Storage directory is already owned by a standalone server")
            lock
          }
          .mapError(_ =>
            new IllegalStateException("Storage directory is already owned or its server lease is unavailable")
          )
      )(lock => ZIO.attemptBlocking(lock.release()).orDie)
    } yield ()
}
