package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.{UserId, YallmoError}
import zio.{Config as _, *}
import zio.json.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileAlreadyExistsException, Files, NoSuchFileException, Path}
import java.nio.file.attribute.PosixFilePermissions

/** Reads a single private JSON or YAML configuration file, initializing an empty catalog when it is missing.
  *
  * Explicit `${NAME}` references in string values resolve from the server process environment; no runtime instances are
  * constructed. Error messages never include file contents, decoder diagnostics or environment values. Existing files
  * are never rewritten by loading.
  */
object ConfigFile {

  /** Loads/validates the file, or atomically publishes a new owner-readable configuration without overwriting a winner
    * from another process. Initial publication requires filesystem hard-link support; failure leaves the target alone.
    *
    * @param path
    *   explicitly selected configuration file; parent directories are created only when initializing a missing file
    */
  def loadOrInitialize(path: Path): IO[YallmoError, Config] =
    loadDocumentOrInitialize(path).map(_.config)

  private[config] def loadDocumentOrInitialize(path: Path): IO[YallmoError, ConfigDocument] =
    for {
      text <- ZIO
        .attemptBlocking {
          val target = path.toAbsolutePath.normalize
          try Files.readString(target, UTF_8)
          catch {
            case _: NoSuchFileException =>
              val initial = Config()
              val parent = target.getParent
              Files.createDirectories(parent)
              val posix = Files.getFileStore(parent).supportsFileAttributeView("posix")
              val attributes =
                if posix then Seq(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                else Seq.empty
              val temporary = Files.createTempFile(parent, ".yallmo-config-", ".json", attributes*)
              try {
                val contents =
                  if ConfigDocument.isYaml(path) then
                    ConfigDocument
                      .yaml(initial.toJsonAST.toOption.get.asInstanceOf[zio.json.ast.Json.Obj])
                      .fold(_ => throw new IllegalArgumentException("Unable to encode configuration"), identity)
                  else initial.toJsonPretty + "\n"
                Files.writeString(temporary, contents, UTF_8)
                // Creating a hard link publishes the complete file atomically and cannot replace an existing target.
                try Files.createLink(target, temporary)
                catch { case _: FileAlreadyExistsException => () }
                Files.readString(target, UTF_8)
              } finally Files.deleteIfExists(temporary)
          }
        }
        .mapError(_ => YallmoError.InvalidConfig("Unable to read or initialize the configuration file"))
      document <- ZIO.fromEither(ConfigDocument.parse(path, text))
      _ <- ZIO
        .logWarning(
          "Ignoring removed top-level configuration keys userName, defaultAgentId, transcriberAgent; use users.<name>.defaultAgentId for per-user defaults or REPL flags --user-name, --agent, --transcriber-agent"
        )
        .when(
          document.json.fields.exists { case (name, _) =>
            Set("userName", "defaultAgentId", "transcriberAgent").contains(name)
          }
        )
    } yield document

  /** Explicit JSON → YAML migration. Reads and validates an existing source, preserves unknown fields, and privately
    * publishes a new file. Neither the source nor an existing destination is ever overwritten; loading never migrates.
    */
  def migrateJsonToYaml(source: Path, destination: Path): IO[YallmoError, Unit] =
    for {
      _ <- ZIO
        .fail(YallmoError.InvalidConfig("Migration requires a JSON source and a .yaml or .yml destination"))
        .unless(
          Option(source.getFileName).exists(_.toString.toLowerCase(java.util.Locale.ROOT).endsWith(".json")) &&
            ConfigDocument.isYaml(destination)
        )
      text <- ZIO
        .attemptBlocking(Files.readString(source, UTF_8))
        .mapError(_ => YallmoError.InvalidConfig("Unable to read migration source"))
      document <- ZIO.fromEither(ConfigDocument.parse(source, text))
      yaml <- ZIO.fromEither(ConfigDocument.yaml(document.json))
      _ <- ZIO
        .attemptBlocking {
          val target = destination.toAbsolutePath.normalize
          val parent = target.getParent
          Files.createDirectories(parent)
          val attributes =
            if Files.getFileStore(parent).supportsFileAttributeView("posix") then
              Seq(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            else Seq.empty
          val temporary = Files.createTempFile(parent, ".yallmo-migration-", ".yaml", attributes*)
          try {
            Files.writeString(temporary, yaml, UTF_8)
            Files.createLink(target, temporary)
            ()
          } finally Files.deleteIfExists(temporary)
        }
        .mapError(_ =>
          YallmoError.InvalidConfig("Unable to publish YAML migration; destination must not already exist")
        )
    } yield ()

  /** Validates the configuration without contacting providers. Rejects it if a provider references a bearer token that
    * is missing from `environment` or invalid for that provider.
    */
  def validate(config: Config, environment: Map[String, String] = sys.env): Either[YallmoError, Unit] =
    prepare(config, environment).map(_ => ())

  private[config] def prepare(config: Config, environment: Map[String, String]): Either[YallmoError, ConfigService] =
    for {
      _ <- validateStructure(config)
      connections = config.providers.map { case (id, definition) =>
        id -> ProviderConnectionConfig.resolve(definition, environment)
      }
      _ <- config.providers.iterator.foldLeft[Either[YallmoError, Unit]](Right(())) { case (result, (id, definition)) =>
        result.flatMap { _ =>
          definition match {
            // Preserve lazy endpoint errors for existing unauthenticated OAI connections.
            case settings: ProviderConfig.OAI if settings.authTokenEnv.isEmpty => Right(())
            case _                                                             => connections(id).map(_ => ())
          }
        }
      }
    } yield ConfigService.prepared(config, connections)

  private def validateUserTts(config: Config): Either[YallmoError, Unit] = {
    val localDefaults = for {
      user <- config.users.valuesIterator
      preference <- user.defaultTTS
      id <- preference.localProviderId
    } yield (id, preference.voice)

    localDefaults
      .collectFirst {
        case (id, _) if !config.tts.exists(_.providerId == id) =>
          YallmoError.InvalidConfig(
            "users.<name>.defaultTTS.providerId is not in the top-level tts list. Use a listed providerId or omit it for browser speech."
          )
        case (_, Some(voice)) if voice.isBlank =>
          YallmoError.InvalidConfig(
            "users.<name>.defaultTTS.voice cannot be blank. Omit voice to use the provider's first voice in tts."
          )
        case (id, Some(voice)) if !config.tts.contains(Config.Tts(id, voice)) =>
          val reason =
            if voice == ProviderId.value(id) then "repeats the providerId" else "does not match this provider"
          YallmoError.InvalidConfig(
            s"users.<name>.defaultTTS.voice $reason. Use a voice listed for that provider in tts or omit voice to use its first entry."
          )
      }
      .toLeft(())
  }

  private def validateStructure(config: Config): Either[YallmoError, Unit] =
    for {
      _ <- Either.cond(
        config.users.forall { case (id, user) =>
          val name = UserId.value(id)
          id == user.id && name.nonEmpty && name.length <= 128 && name == name.trim && !name.exists(
            Character.isISOControl
          ) &&
          (user.secretHash.length == 118 || user.secretHash.length == 92) &&
          user.secretHash.matches("pbkdf2-sha256\\$600000\\$(?:[0-9a-f]{32}|yallmo)\\$[0-9a-f]{64}")
        },
        (),
        YallmoError.InvalidConfig(
          "Web users require a nonblank name matching User.id (up to 128 characters) and secretHash (pbkdf2-sha256$600000$<32 lowercase hex salt>$<64 lowercase hex hash>; legacy salt yallmo is also accepted)"
        )
      )
      _ <- Either.cond(
        config.users.values.forall(
          _.defaultAgentId.forall(id =>
            config.agents.get(id).exists(_.agentType != StreamingTranscriberConfig.AgentType)
          )
        ),
        (),
        YallmoError.InvalidConfig("User defaultAgentId must reference a configured non-streaming-transcriber agent")
      )
      _ <- Either.cond(
        config.browserAudioPort >= 1 && config.browserAudioPort <= 65535,
        (),
        YallmoError.InvalidConfig("browserAudioPort must be between 1 and 65535")
      )
      _ <- Either.cond(
        config.agents.values.forall(_.budget.toBudget.isRight),
        (),
        YallmoError.InvalidConfig(
          "Agent budget.maxTurns, budget.maxActions and budget.timeoutSeconds must be positive integers"
        )
      )
      _ <- Either.cond(
        config.agents.values.forall(_.filesystem.forall(_.root.trim.nonEmpty)),
        (),
        YallmoError.InvalidConfig("Agent filesystem.root must not be blank")
      )
      _ <- Either.cond(
        config.agents.values.forall(_.providerIds.forall(config.providers.contains)),
        (),
        YallmoError.InvalidConfig("Agent providerIds must reference configured providers")
      )
      localTtsIds = config.providers.collect { case (id, _: ProviderConfig.LocalTts) => id }.toSet
      _ <- Either.cond(
        config.tts.distinct.size == config.tts.size,
        (),
        YallmoError.InvalidConfig("tts must not repeat a providerId and voice pair")
      )
      _ <- Either.cond(
        config.tts.forall(selection => localTtsIds.contains(selection.providerId)),
        (),
        YallmoError.InvalidConfig(
          "tts provider IDs must reference a configured LocalTts provider"
        )
      )
      _ <- Either.cond(
        config.tts.forall(_.voice.trim.nonEmpty),
        (),
        YallmoError.InvalidConfig("tts voices must not be blank")
      )
      _ <- validateUserTts(config)
      _ <- Either.cond(
        !config.agents.values.exists(agent =>
          agent.agentType != TtsAgentConfig.AgentType && agent.providerIds.exists(localTtsIds.contains)
        ),
        (),
        YallmoError.InvalidConfig("LocalTts providers can only be used by TtsAgent")
      )
      _ <- Either.cond(
        config.remotes.values.forall(_.isValid),
        (),
        YallmoError.InvalidConfig(
          "Remotes require a nonblank host, user and absolute POSIX directory, a valid port, exactly one of privateKey or sshAgent (env or an absolute socket path), and exactly one of knownHosts or a SHA256 hostKeyFingerprint"
        )
      )
      _ <- config.skillSearch.validate
      _ <- config.agents.toList.foldLeft[Either[YallmoError, Unit]](Right(())) { case (result, (id, agent)) =>
        result.flatMap(_ => agent.capabilities.validateSkillSelection(id))
      }
      _ <- StreamingTranscriberConfig.validate(config)
      _ <- TtsAgentConfig.validate(config)
    } yield ()
}
