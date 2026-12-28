package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.{AgentId, User, UserId, YallmoError}
import java.nio.file.Path
import zio.{IO, UIO, ZIO}

/** Read-only configuration with focused field accessors. Applications own a fixed snapshot shared with their catalog;
  * ordinary consumers do not retain the whole Config. No updates, reload or runtime refresh are implemented.
  */
trait ConfigService {

  /** Whole configuration for construction and validation; ordinary consumers use the focused reads below. */
  def snapshot: UIO[Config]

  /** Captures this source once, preserving any provider settings already resolved at file load. */
  private[yallmo] def freeze: UIO[ConfigService] = snapshot.map(ConfigService.fixed)

  def agents: UIO[Map[AgentId, AgentConfig]] = snapshot.map(_.agents)

  def agent(id: AgentId): IO[YallmoError, AgentConfig] =
    agents.flatMap(values => ZIO.fromOption(values.get(id)).orElseFail(YallmoError.UnknownAgent(id)))

  /** Trusted host definition, potentially containing credentials; not a display projection. */
  def provider(id: ProviderId): IO[YallmoError, ProviderConfig] =
    snapshot.flatMap(config =>
      ZIO
        .fromOption(config.providers.get(id))
        .orElseFail(
          YallmoError.InvalidConfig(s"No provider is configured with id '${ProviderId.value(id)}'")
        )
    )

  /** Runtime settings only; this read never consults the process environment. */
  private[yallmo] def providerConnection(id: ProviderId): IO[YallmoError, ProviderConnectionConfig] =
    provider(id).flatMap(definition => ZIO.fromEither(ProviderConnectionConfig.resolve(definition, Map.empty)))

  /** The backend uses the first configured voice when no explicit selection is requested. */
  def firstTts: IO[YallmoError, Option[ConfigService.ResolvedTts]] =
    for {
      config <- freeze
      current <- config.snapshot
      selected <- ZIO.foreach(current.tts.headOption)(config.resolveTts)
    } yield selected

  private[yallmo] def resolveTts(selection: Config.Tts): IO[YallmoError, ConfigService.ResolvedTts] =
    providerConnection(selection.providerId).flatMap {
      case ProviderConnectionConfig.LocalTts(settings) =>
        ZIO.succeed(ConfigService.ResolvedTts(selection.providerId, settings, selection.voice))
      case _ => ZIO.fail(YallmoError.InvalidConfig("Speech selection must reference a LocalTts provider"))
    }

  def users: UIO[Map[UserId, User]] = snapshot.map(_.users)

  def browserAudioPort: UIO[Int] = snapshot.map(_.browserAudioPort)
}

object ConfigService {

  final case class ResolvedTts(providerId: ProviderId, provider: ProviderConfig.LocalTts, voice: String)

  /** In-memory configuration for embedded callers. Environment references are resolved only when loading a file. */
  def fixed(config: Config): ConfigService = prepared(config, Map.empty)

  private[config] def prepared(
      config: Config,
      connections: Map[ProviderId, Either[YallmoError, ProviderConnectionConfig]]
  ): ConfigService = new ConfigService {
    override def snapshot: UIO[Config] = ZIO.succeed(config)
    override private[yallmo] def freeze: UIO[ConfigService] = ZIO.succeed(this)
    override private[yallmo] def providerConnection(id: ProviderId): IO[YallmoError, ProviderConnectionConfig] =
      connections.get(id) match {
        case Some(connection) => ZIO.fromEither(connection)
        case None             => super.providerConnection(id)
      }
  }

  /** Loads once through the existing private-file loader; later file edits require application restart. */
  def load(path: Path): IO[YallmoError, ConfigService] =
    ConfigFile.loadDocumentOrInitialize(path).map(_.configuration)
}
