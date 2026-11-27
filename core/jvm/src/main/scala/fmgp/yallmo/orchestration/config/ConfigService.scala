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

  def users: UIO[Map[UserId, User]] = snapshot.map(_.users)

  def browserAudioPort: UIO[Int] = snapshot.map(_.browserAudioPort)
}

object ConfigService {
  def fixed(config: Config): ConfigService = new ConfigService {
    override def snapshot: UIO[Config] = ZIO.succeed(config)
  }

  /** Loads once through the existing private-file loader; later file edits require application restart. */
  def load(path: Path): IO[YallmoError, ConfigService] =
    ConfigFile.loadOrInitialize(path).map(fixed)
}
