package fmgp.yallmo.orchestration

import fmgp.yallmo.model.{Agent, AgentId, AudioAgent, StreamingAudioAgent, Blob, BlobId, YallmoError}
import fmgp.yallmo.agents.{CoachAgent, EchoAgent, FolderStructureAgent, StreamingTranscriberAgent}
import fmgp.yallmo.fs.{FileSystem, FsRead, FsWrite}
import fmgp.yallmo.model.llm.{LlmProvider, LlmProviderAudioStreaming, ProviderGenerateOptions}
import fmgp.yallmo.model.som.SOMProvider
import fmgp.yallmo.orchestration.config.{
  AgentConfig,
  Config,
  ConfigService,
  OAuthCredentialsConfig,
  ProviderConfig,
  ProviderId,
  ConfiguredAgentSettings,
  HasAgentCapabilities,
  StreamingTranscriberConfig
}
import fmgp.yallmo.provider.oai.{OAIAgent, OAIConfig, OAILlmProvider}
import fmgp.yallmo.provider.openai.{ChatGPTAgent, OpenAiCodexClient}
import fmgp.yallmo.tool.scalamode.{ScalaExecutionEnvironment, AgentToolWirings}
import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor, ScalaCodeExecutors}
import zio.*
import zio.http.Client

import java.nio.file.Path

/** Owns lazy runtime instances for one configuration snapshot with explicit ChatGPT credential replacement.
  *
  * Successful lookups are cached and concurrent initialization is serialized. Already-created agents retain their
  * identity and environment requirements; configured agents have their dependencies bound at initialization. Neither
  * construction nor lookup makes network requests or reads environment variables. Folder-agent lookup validates its
  * configured filesystem root after resolving its symbolic links, but does not review it or write state. Failures are
  * not cached.
  *
  * The captured HTTP client must outlive this registry. Reusing a Config with a new registry creates independent
  * caches; arbitrary configuration edits do not mutate existing instances. Explicit credential replacement publishes a
  * new connection for future lookups; callers already holding an agent/provider retain the previous generation.
  * Automatic ChatGPT refresh stays in connection-local memory.
  *
  * @tparam R
  *   per-turn environment required by caller-supplied agents; configured agents require no extra services
  * @param configuration
  *   read-only configuration dependency; the application shares its owned fixed service with this catalog. Focused
  *   reads supply definitions when needed; successful runtime selections remain cached
  * @param httpClient
  *   shared client captured at registry creation; absent only for registries containing already-created agents alone
  * @param registeredAgents
  *   already-initialized agents supplied by the caller, such as HumanAgent or test agents; returned as-is, never
  *   constructed by this registry. Their IDs must not overlap with configured agents or duplicate another supplied ID
  * @param initializationLock
  *   registry-local semaphore protecting cache lookups, construction and insertion against concurrent initialization
  */
final class AgentCatalog[-R] private (
    val configuration: ConfigService,
    httpClient: Option[Client],
    registeredAgents: Map[AgentId, Agent[R]],
    initializationLock: Semaphore,
    context: StaticContext[Any],
    functionsFor: Option[FsRead] => Chunk[AgentFunction[RunContext]],
    readBlob: BlobId => IO[YallmoError, Blob],
    scalaCodeExecutor: ScalaExecutor,
    workspaceFilesystem: Option[FsRead],
    workspaceFilesystemWrite: Option[FsWrite],
    scalaJsExecutor: Option[ScalaExecutor]
) {

  private var resolvedAgents = Map.empty[AgentId, ResolvedAgent]

  /** Environment-bound configured agents; supplied agents retain R in registeredAgents. */
  private var initializedAgents = Map.empty[AgentId, (Agent[Any], Option[FsRead])]

  /** Existing explicit credential replacement overrides the read-only configured provider definition. */
  private var providerOverrides = Map.empty[ProviderId, ProviderConfig.ChatGPT]

  /** Preserve rooted capabilities when dependent agents are rebound after login; never re-resolve their roots. */
  private var initializedFilesystems = Map.empty[AgentId, FileSystem]

  /** Connections constructed lazily from provider definitions and shared by agents referencing the same provider ID. */
  private var initializedProviders = Map.empty[ProviderId, LlmProvider | SOMProvider | LlmProviderAudioStreaming]

  /** Trusted user identities retained for this registry's lifetime, independently of connection presence. */
  private var users = Set.empty[AgentId]

  /** All configured, supplied and user IDs; does not initialize agents or inspect their workspaces. */
  def listAgentIds: UIO[Chunk[AgentId]] =
    initializationLock.withPermit {
      configuration.agents.map(definitions =>
        Chunk.fromIterable(
          (definitions.keySet ++ registeredAgents.keySet ++ users).toList.sortBy(AgentId.value)
        )
      )
    }

  /** Registers a trusted user identity for authorship, not an executable agent or an authenticated account.
    *
    * Idempotent for users registered by this operation. Configured and caller-supplied IDs cannot be overwritten.
    * Registration survives connection cleanup but does not create a turn implementation.
    */
  def registerUser(id: AgentId): IO[YallmoError, Unit] =
    initializationLock.withPermit {
      configuration.agents.flatMap { definitions =>
        if definitions.contains(id) || registeredAgents.contains(id) then
          ZIO.fail(
            YallmoError.InvalidConfig(s"User id '${AgentId.value(id)}' conflicts with an existing agent")
          )
        else ZIO.succeed { users = users + id }
      }
    }

  /** True only for identities registered by registerUser, not configured or caller-supplied agents. */
  def isUser(id: AgentId): UIO[Boolean] =
    initializationLock.withPermit(ZIO.succeed(users.contains(id)))

  /** Accepts registered users as authors without an agent; executable agents retain normal lookup validation. */
  def validateAuthor(id: AgentId): IO[YallmoError, Unit] = validateAuthor(id, None)

  private[orchestration] def validateAuthor(
      id: AgentId,
      scalamodeOverride: Option[ScalaExecutor]
  ): IO[YallmoError, Unit] =
    isUser(id).flatMap {
      case true  => ZIO.unit
      case false => getAgent(id, scalamodeOverride).unit
    }

  /** Resolves one connection, without authenticating or contacting its endpoint.
    *
    * @param id
    *   configured provider instance/account ID, not its adapter type
    */
  def getProvider(id: ProviderId): IO[YallmoError, LlmProvider | SOMProvider | LlmProviderAudioStreaming] =
    initializationLock.withPermit(getProviderNow(id))

  /** Capability-only lookup; no engine readiness request is performed here. */
  def getAudioStreamingProvider(id: ProviderId): IO[YallmoError, LlmProviderAudioStreaming] =
    getProvider(id).flatMap {
      case provider: LlmProviderAudioStreaming => ZIO.succeed(provider)
      case _ => ZIO.fail(YallmoError.InvalidConfig("Selected provider does not support streaming audio"))
    }

  /** Publishes a fresh ChatGPT connection and invalidates only its configured dependent agents. No network request,
    * config-file read/write, model-setting reload or filesystem reopening occurs. Existing in-flight bindings retain
    * their previous connection; all subsequent lookups share the replacement and its own serialized refresh state.
    * Invalid credentials, missing profiles and non-ChatGPT/untrusted definitions leave all runtime state unchanged.
    */
  def updateChatGptCredentials(id: ProviderId, credentials: OAuthCredentialsConfig): IO[YallmoError, Unit] =
    initializationLock.withPermit {
      for {
        definition <- providerDefinition(id)
          .orElseFail(YallmoError.InvalidConfig("Live login requires an existing ChatGPT runtime profile"))
          .flatMap {
            case value: ProviderConfig.ChatGPT => ZIO.succeed(value.copy(credentials = Some(credentials)))
            case _ => ZIO.fail(YallmoError.InvalidConfig("Live login requires an existing ChatGPT runtime profile"))
          }
        replacement <- initializeProvider(definition)
        agents <- configuration.agents
        _ <- ZIO.succeed {
          providerOverrides = providerOverrides.updated(id, definition)
          initializedProviders = initializedProviders.updated(id, replacement)
          resolvedAgents = resolvedAgents.filterNot { case (agentId, _) =>
            agents.get(agentId).exists(_.providerIds.contains(id))
          }
          initializedAgents = initializedAgents.filterNot { case (agentId, _) =>
            agents.get(agentId).exists(_.providerIds.contains(id))
          }
        }
      } yield ()
    }

  /** Returns a supplied or cached agent; otherwise initializes the configured agent lazily.
    *
    * Registered users have no executable agent and fail with UnknownAgent.
    *
    * @param id
    *   ID of a supplied or configured agent
    */
  def getAgent(id: AgentId): IO[YallmoError, Agent[R]] =
    getAgentWithFilesystem(id).map(_._1)

  private[orchestration] def getAgent(
      id: AgentId,
      scalamodeOverride: Option[ScalaExecutor]
  ): IO[YallmoError, Agent[R]] =
    initializationLock.withPermit(getAgentWithFilesystemNow(id, scalamodeOverride)).map(_._1)

  /** Retains the exact configured capability; None means no private root, not a failed open. */
  def getAgentWithFilesystem(id: AgentId): IO[YallmoError, (Agent[R], Option[FsRead])] =
    initializationLock.withPermit(getAgentWithFilesystemNow(id))

  private def getAgentWithFilesystemNow(
      id: AgentId,
      scalamodeOverride: Option[ScalaExecutor] = None
  ): IO[YallmoError, (Agent[R], Option[FsRead])] =
    ZIO.suspendSucceed {
      registeredAgents.get(id) match {
        case Some(agent) => ZIO.succeed((agent, None))
        case None        =>
          configuration.agent(id).flatMap { definition =>
            val selected = scalamodeOverride
              .fold(definition)(executor => definition.copy(scalamodeExecution = executor.executionEnvironment))
            configuredAgentNow(id, selected, scalamodeOverride)
          }
      }
    }

  private def configuredAgentNow(
      id: AgentId,
      definition: AgentConfig,
      scalamodeOverride: Option[ScalaExecutor]
  ): IO[YallmoError, (Agent[Any], Option[FsRead])] =
    ZIO.suspendSucceed {
      initializedAgents.get(id).filter(_ => scalamodeOverride.isEmpty) match {
        case Some(entry) => ZIO.succeed(entry)
        case None        =>
          for {
            fs <-
              if definition.filesystem.nonEmpty || Set("CoachAgent", "FolderStructureAgent").contains(
                  definition.agentType
                )
              then openAgentFileSystem(id, definition).map(Some(_))
              else ZIO.none
            executor <- scalamodeOverride.fold(scalamodeExecutor(definition.scalamodeExecution))(ZIO.succeed(_))
            underlying <- initializeAgent(id, definition, fs, executor)
            policy =
              if definition.agentType == "CoachAgent" then CoachAgent.Capabilities.intersect(definition.capabilities)
              else definition.capabilities
            agent = ConfiguredAgent(underlying, policy)
            entry = (agent, fs)
            _ <- ZIO.when(scalamodeOverride.isEmpty)(ZIO.succeed {
              initializedAgents = initializedAgents.updated(id, entry)
            })
          } yield entry
      }
    }

  /** Complete default selections are cached under the same generation lock as adapters/providers. Explicit invocation
    * overrides bypass both agent caches, so an unavailable default is not consulted or replaced by the override.
    */
  def resolve(id: AgentId): IO[YallmoError, ResolvedAgent] = resolve(id, None)

  def resolve(id: AgentId, scalamodeOverride: Option[ScalaExecutor]): IO[YallmoError, ResolvedAgent] =
    initializationLock.withPermit {
      ZIO.suspendSucceed {
        resolvedAgents.get(id).filter(_ => scalamodeOverride.isEmpty) match {
          case Some(agent) => ZIO.succeed(agent)
          case None        =>
            for {
              definition <- configuration
                .agent(id)
                .map(value =>
                  scalamodeOverride.fold(value)(executor =>
                    value.copy(scalamodeExecution = executor.executionEnvironment)
                  )
                )
              _ <- ZIO
                .fail(
                  YallmoError.InvalidConfig("Streaming transcription agents cannot execute chat turns; use audio.start")
                )
                .when(definition.agentType == StreamingTranscriberConfig.AgentType)
              budget <- ZIO.fromEither(definition.budget.toBudget)
              entry <- configuredAgentNow(id, definition, scalamodeOverride)
              adapter = entry._1
              filesystem = entry._2
              base = functionsFor(filesystem)
              settings <-
                if Set("EchoAgent", "FolderStructureAgent").contains(definition.agentType) then ZIO.none
                else
                  for {
                    defaultModel <-
                      if definition.agentType == "CoachAgent" && !definition.config.fields.exists(_._1 == "model") then
                        definition.providerIds.toList match {
                          case providerId :: Nil =>
                            getProviderNow(providerId).flatMap {
                              case provider: LlmProvider =>
                                ZIO.succeed(Option(provider.defaultModel).filter(_.trim.nonEmpty))
                              case _ => ZIO.fail(YallmoError.InvalidConfig("CoachAgent requires an LLM provider"))
                            }
                          case _ => ZIO.fail(YallmoError.InvalidConfig("CoachAgent requires exactly one provider id"))
                        }
                      else ZIO.none
                    decoded <- ZIO
                      .fromEither(
                        ConfiguredAgentSettings.decode(
                          definition,
                          defaultSystemPrompt = Some(context.systemPrompt),
                          defaultModel = defaultModel
                        )
                      )
                      .mapError(error =>
                        YallmoError.InvalidConfig(s"Agent '${AgentId.value(id)}': ${error.getMessage}")
                      )
                  } yield Some(decoded)
              selected = settings match {
                case Some(value) =>
                  NativeFunctionAgent[Agent[Any]](
                    id,
                    value.model,
                    ProviderGenerateOptions(responseMimeType = None, thinkingLevel = value.thinkingLevel),
                    value.parallelToolCalls
                  ).bind[Any](adapter, readBlob)
                case None => ProviderFreeAgentProgram(adapter, definition.capabilities, readBlob)
              }
              adapterPolicies = adapter match {
                case configured: HasAgentCapabilities => Chunk(configured.capabilities)
                case _                                => Chunk.empty
              }
              executor <- scalamodeOverride.fold(scalamodeExecutor(definition.scalamodeExecution))(ZIO.succeed(_))
              wired <- ToolWiringResolver.resolve(
                id,
                context.copy(systemPrompt = settings.fold("")(_.systemPrompt)),
                base,
                tools =>
                  adapter
                    .toolWirings(tools)
                    .flatMap(AgentToolWirings.withExecutionEnvironment(definition.scalamodeExecution, executor)),
                selected.capabilities,
                Chunk(definition.capabilities) ++ adapterPolicies
              )
              // IDs were checked against the accumulated available catalog. Later narrowing must not reclassify
              // legitimate, policy-denied IDs as typos when a runner prepares this cached generation.
              program = new AgentInstance[Any] {
                override val id: AgentId = selected.id
                override val capabilities = selected.capabilities
                override def configuredContext(current: StaticContext[Any]): IO[YallmoError, StaticContext[Any]] =
                  ZIO.succeed(capabilities.restrict(current))
                override def next(
                    task: AgentTask,
                    current: StaticContext[Any],
                    runContext: RunContext
                ): IO[YallmoError, AgentTurn] = selected.next(task, current, runContext)
              }
              resolved = ResolvedAgent(
                program,
                wired.context,
                wired.functions,
                adapter,
                filesystem,
                definition.providerIds.headOption,
                settings,
                budget
              )
              _ <- ZIO.when(scalamodeOverride.isEmpty)(ZIO.succeed {
                resolvedAgents = resolvedAgents.updated(id, resolved)
              })
            } yield resolved
        }
      }
    }

  /** Resolves a configured live transcription program, not a provider selected globally by the application. */
  def getStreamingAudioAgent(id: AgentId): IO[YallmoError, StreamingAudioAgent[R]] =
    getAgent(id).flatMap {
      case audio: StreamingAudioAgent[?] => ZIO.succeed(audio.asInstanceOf[StreamingAudioAgent[R]])
      case _ => ZIO.fail(YallmoError.InvalidConfig("Selected agent does not support streaming transcription"))
    }

  /** Checks local adapter capability only; endpoint/model audio support is verified only at invocation time. */
  def getAudioAgent(id: AgentId): IO[YallmoError, AudioAgent[R]] =
    getAgent(id).flatMap {
      // getAgent already preserves R; only the erased audio-capability marker needs checking here.
      case audio: AudioAgent[?] => ZIO.succeed(audio.asInstanceOf[AudioAgent[R]])
      case _                    =>
        ZIO.fail(
          YallmoError.InvalidConfig(
            s"Agent '${AgentId.value(id)}' does not support audio turns (requires an audio-capable agent and provider)"
          )
        )
    }

  // Explicit credential replacement remains a runtime override, not a configuration-service update.
  private def providerDefinition(id: ProviderId): IO[YallmoError, ProviderConfig] =
    ZIO.suspendSucceed {
      providerOverrides.get(id).fold(configuration.provider(id))(ZIO.succeed(_))
    }

  // Called with the initialization permit already held, including from agent initialization (no recursive locking).
  private def getProviderNow(id: ProviderId): IO[YallmoError, LlmProvider | SOMProvider | LlmProviderAudioStreaming] =
    ZIO.suspendSucceed {
      initializedProviders.get(id) match {
        case Some(provider) => ZIO.succeed(provider)
        case None           =>
          for {
            definition <- providerDefinition(id)
            provider <- initializeProvider(definition)
            _ <- ZIO.succeed { initializedProviders = initializedProviders.updated(id, provider) }
          } yield provider
      }
    }

  private def initializeProvider(definition: ProviderConfig): IO[YallmoError, LlmProvider | LlmProviderAudioStreaming] =
    for {
      client <- ZIO
        .fromOption(httpClient)
        .orElseFail(
          YallmoError.InvalidConfig("Configured providers require an HTTP client")
        )
      provider <- definition match {
        case settings: ProviderConfig.SherpaOnnx =>
          ZIO.fromEither(fmgp.yallmo.provider.sherpa.SherpaOnnxProvider.make(client, settings))
        case ProviderConfig.OAI(endpoint) =>
          for {
            config <- ZIO.fromEither(OAIConfig.fromEndpoint(endpoint))
            outgoing <- ZIO.fromEither(fmgp.yallmo.provider.SandboxProviderHttpClient.configure(client, endpoint))
          } yield OAILlmProvider(outgoing, config)
        case ProviderConfig.ChatGPT(credentials, endpoint) =>
          for {
            _ <- ZIO
              .fail(YallmoError.InvalidConfig("ChatGPT endpoint must be the trusted subscription endpoint"))
              .unless(endpoint.forall(_.trim.stripSuffix("/") == OpenAiCodexClient.CodexResponsesUrl))
            _ <- ZIO
              .fail(YallmoError.InvalidConfig("Invalid ChatGPT profile credentials"))
              .unless(
                credentials.forall(value =>
                  List(value.accessToken, value.refreshToken)
                    .forall(token => token.nonEmpty && !token.exists(_.isWhitespace)) && value.expiresAtMillis >= 0
                )
              )
            connection <- OpenAiCodexClient
              .make(credentials)
              .provideEnvironment(ZEnvironment(client))
          } yield connection
      }
    } yield provider

  def scalamodeExecutor(selected: ScalaExecutionEnvironment): IO[YallmoError, ScalaExecutor] =
    ZIO
      .fromOption(selected match {
        case ScalaExecutionEnvironment.JsNode => scalaJsExecutor
        case _                                => scalaCodeExecutor.forEnvironment(selected)
      })
      .orElseFail(YallmoError.InvalidConfig(s"Scalamode environment ${selected.wire} is unavailable; no fallback"))

  private def initializeAgent(
      id: AgentId,
      definition: AgentConfig,
      filesystem: Option[FileSystem],
      executor: ScalaExecutor
  ): IO[YallmoError, Agent[Any]] =
    definition.agentType match {
      case StreamingTranscriberConfig.AgentType =>
        for {
          settings <- ZIO.fromEither(StreamingTranscriberConfig.decode(definition))
          provider <- definition.providerIds.toList match {
            case providerId :: Nil =>
              getProviderNow(providerId).flatMap {
                case audio: LlmProviderAudioStreaming => ZIO.succeed(audio)
                case _                                =>
                  ZIO.fail(YallmoError.InvalidConfig("StreamingTranscriberAgent requires a streaming-audio provider"))
              }
            case _ => ZIO.fail(YallmoError.InvalidConfig("StreamingTranscriberAgent requires exactly one provider id"))
          }
        } yield new StreamingTranscriberAgent(id, provider, settings)
      case "OAIAgent" => // TODO make it type safe
        for {
          provider <- singleProvider(definition, "OAI")
          agent <- provider match {
            case connection: OAILlmProvider => ZIO.succeed(OAIAgent.make(id, connection))
            case _                          => ZIO.fail(YallmoError.InvalidConfig("OAIAgent requires an OAI provider"))
          }
        } yield agent
      case "ChatGPTAgent" => // TODO make it type safe
        for {
          provider <- singleProvider(definition, "ChatGPT")
          agent <- provider match {
            case connection: OpenAiCodexClient =>
              ZIO.succeed(
                new ChatGPTAgent(
                  id,
                  connection,
                  scalaCodeExecutor = executor,
                  filesystem = filesystem.orElse(workspaceFilesystem),
                  filesystemWrite = if filesystem.nonEmpty then filesystem else workspaceFilesystemWrite
                )
              )
            case _ => ZIO.fail(YallmoError.InvalidConfig("ChatGPTAgent requires a ChatGPT provider"))
          }
        } yield agent
      case "CoachAgent" =>
        for {
          provider <- definition.providerIds.toList match {
            case providerId :: Nil => getProviderNow(providerId)
            case _                 => ZIO.fail(YallmoError.InvalidConfig("CoachAgent requires exactly one provider id"))
          }
          delegate <- provider match {
            case connection: OAILlmProvider    => ZIO.succeed(OAIAgent.make(id, connection))
            case connection: OpenAiCodexClient =>
              ZIO.succeed(
                new ChatGPTAgent(
                  id,
                  connection,
                  scalaCodeExecutor = executor,
                  filesystem = filesystem.orElse(workspaceFilesystem),
                  filesystemWrite = if filesystem.nonEmpty then filesystem else workspaceFilesystemWrite
                )
              )
            case _ => ZIO.fail(YallmoError.InvalidConfig("CoachAgent requires an OAI or ChatGPT provider"))
          }
          fs <- ZIO.fromOption(filesystem).orElseFail(YallmoError.InvalidConfig("CoachAgent requires filesystem.root"))
          agent <- CoachAgent.make(delegate, fs)
        } yield agent
      case "EchoAgent"            => ZIO.succeed(new EchoAgent(id))
      case "FolderStructureAgent" =>
        ZIO
          .fromOption(filesystem)
          .orElseFail(YallmoError.InvalidConfig("FolderStructureAgent requires filesystem.root"))
          .map(fs => FolderStructureAgent.make(id, fs))
      case name =>
        ZIO.fail(
          YallmoError.InvalidConfig(
            s"Unsupported agentType ($name); expected OAIAgent, ChatGPTAgent, CoachAgent, EchoAgent, FolderStructureAgent or StreamingTranscriberAgent"
          )
        )
    }

  private def openAgentFileSystem(id: AgentId, definition: AgentConfig): IO[YallmoError, FileSystem] =
    ZIO.suspendSucceed {
      initializedFilesystems.get(id) match {
        case Some(fs) => ZIO.succeed(fs)
        case None     =>
          openAgentFileSystemNow(id, definition).tap(fs =>
            ZIO.succeed { initializedFilesystems = initializedFilesystems.updated(id, fs) }
          )
      }
    }

  private def openAgentFileSystemNow(id: AgentId, definition: AgentConfig): IO[YallmoError, FileSystem] =
    for {
      settings <- ZIO
        .fromOption(definition.filesystem)
        .orElseFail(YallmoError.InvalidConfig(s"${definition.agentType} requires filesystem.root"))
      _ <- ZIO
        .fail(YallmoError.InvalidConfig(s"Agent '${AgentId.value(id)}' filesystem.root must not be blank"))
        .when(settings.root.trim.isEmpty)
      // Resolve trusted configuration once; workspace operations still reject symbolic links.
      root <- ZIO
        .attemptBlocking(Path.of(settings.root).toRealPath())
        .mapError(error =>
          YallmoError.InvalidConfig(
            s"Agent '${AgentId.value(id)}' filesystem: Cannot resolve filesystem.root: ${error.getMessage}"
          )
        )
      fs <- FileSystem
        .open(root.toString)
        .mapError(error => YallmoError.InvalidConfig(s"Agent '${AgentId.value(id)}' filesystem: $error"))
    } yield fs

  private def singleProvider(
      definition: AgentConfig,
      expectedType: String
  ): IO[YallmoError, LlmProvider | SOMProvider | LlmProviderAudioStreaming] =
    definition.providerIds.toList match {
      case id :: Nil =>
        providerDefinition(id).flatMap {
          case _: ProviderConfig.OAI if expectedType != "OAI" =>
            ZIO.fail(YallmoError.InvalidConfig("ChatGPTAgent requires a ChatGPT provider"))
          case _: ProviderConfig.ChatGPT if expectedType != "ChatGPT" =>
            ZIO.fail(YallmoError.InvalidConfig("OAIAgent requires an OAI provider"))
          case _ => getProviderNow(id)
        }
      case _ => ZIO.fail(YallmoError.InvalidConfig("Native agents require exactly one provider id"))
    }
}

object AgentCatalog {

  /** Checks a candidate snapshot against startup availability without initializing agents, roots or private tools.
    * Private declarations are validation metadata only; resolution still validates the actual wired catalog.
    */
  def validateCapabilities(
      candidate: Config,
      available: StaticContext[Any]
  ): Either[YallmoError, Unit] =
    candidate.agents.toList.foldLeft[Either[YallmoError, Unit]](Right(())) { case (result, (id, definition)) =>
      result.flatMap { _ =>
        val declarations = if definition.agentType == "CoachAgent" then
          available.copy(
            tools = available.tools :+ fmgp.yallmo.tool.CoachToolDefinition,
            functions = available.functions ++ fmgp.yallmo.tool.CoachToolDefinition.Definitions
          )
        else available
        definition.capabilities.validateIds(id, declarations)
      }
    }

  /** Captures the shared HTTP client without eagerly initializing configured agents or providers.
    *
    * @param configuration
    *   configuration service; this overload supplies no already-initialized agents
    */
  def make(configuration: ConfigService): ZIO[Client, YallmoError, AgentCatalog[Any]] =
    make(configuration, Chunk.empty[Agent[Any]])

  /** Adds already-created agents (e.g. a human input channel) alongside configured agents.
    *
    * Duplicate supplied IDs and collisions with configured IDs are rejected rather than silently overwritten.
    *
    * @tparam R
    *   per-turn environment required by the supplied agents
    * @param configuration
    *   retained configuration dependency; focused reads supply definitions and successful lookups remain cached
    * @param agents
    *   already-initialized instances to register as-is, not configuration definitions; their IDs must be unique and
    *   absent from the configured agent IDs
    * @param scalaCodeExecutor
    *   shared executor captured by configured ChatGPT agents for their resolution-time Scalamode service bindings
    */
  def make[R](
      configuration: ConfigService,
      agents: Chunk[Agent[R]],
      context: StaticContext[Any] = StaticContext[Any](""),
      functionsFor: Option[FsRead] => Chunk[AgentFunction[RunContext]] = _ => Chunk.empty,
      readBlob: BlobId => IO[YallmoError, Blob] = Blob.unavailable,
      scalaCodeExecutor: ScalaExecutor = ScalaCodeExecutors.make(),
      workspaceFilesystem: Option[FsRead] = None,
      workspaceFilesystemWrite: Option[FsWrite] = None,
      scalaJsExecutor: Option[ScalaExecutor] = None
  ): ZIO[Client, YallmoError, AgentCatalog[R]] =
    for {
      client <- ZIO.service[Client]
      instances <- create(
        configuration,
        Some(client),
        agents,
        context,
        functionsFor,
        readBlob,
        scalaCodeExecutor,
        workspaceFilesystem,
        workspaceFilesystemWrite,
        scalaJsExecutor
      )
    } yield instances

  /** Builds a registry containing only already-created agents, without requiring an HTTP client.
    *
    * This supports existing application startup and offline/test agents. Its internal configuration catalogs are empty.
    *
    * @tparam R
    *   per-turn environment required by the supplied agents
    * @param agents
    *   already-initialized instances to register as-is; duplicate IDs are rejected
    */
  def fromAgents[R](agents: Chunk[Agent[R]]): IO[YallmoError, AgentCatalog[R]] =
    create(ConfigService.fixed(Config()), None, agents)

  private def create[R](
      configuration: ConfigService,
      client: Option[Client],
      agents: Chunk[Agent[R]],
      context: StaticContext[Any] = StaticContext[Any](""),
      functionsFor: Option[FsRead] => Chunk[AgentFunction[RunContext]] = _ => Chunk.empty,
      readBlob: BlobId => IO[YallmoError, Blob] = Blob.unavailable,
      scalaCodeExecutor: ScalaExecutor = ScalaCodeExecutors.make(),
      workspaceFilesystem: Option[FsRead] = None,
      workspaceFilesystemWrite: Option[FsWrite] = None,
      scalaJsExecutor: Option[ScalaExecutor] = None
  ): IO[YallmoError, AgentCatalog[R]] =
    for {
      definitions <- configuration.agents
      _ <- ZIO.fromEither(validateAgentIds(definitions.keySet, agents))
      lock <- Semaphore.make(1)
    } yield new AgentCatalog(
      configuration,
      client,
      agents.map(agent => agent.id -> agent).toMap,
      lock,
      context,
      functionsFor,
      readBlob,
      scalaCodeExecutor,
      workspaceFilesystem,
      workspaceFilesystemWrite,
      scalaJsExecutor
    )

  private def validateAgentIds[R](configuredIds: Set[AgentId], agents: Chunk[Agent[R]]): Either[YallmoError, Unit] = {
    val ids = agents.map(_.id)
    for {
      _ <- Either.cond(
        ids.distinct.size == ids.size,
        (),
        YallmoError.InvalidConfig("Duplicate already-created agent ids")
      )
      _ <- Either.cond(
        !ids.exists(configuredIds.contains),
        (),
        YallmoError.InvalidConfig("Already-created agent id conflicts with a configured agent")
      )
    } yield ()
  }
}
