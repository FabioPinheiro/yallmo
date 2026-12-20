package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.provider.oai.OAIConfig
import zio.{System, Task, ZIO}

/** Runtime-only provider settings. Never serialized back to the configuration file. */
private[yallmo] enum ProviderConnectionConfig {
  case OAI(settings: OAIConfig)
  case ChatGPT(settings: ChatGPTConnectionConfig.Resolved)
  case SherpaOnnx(settings: ProviderConfig.SherpaOnnx)

  override def toString: String = "ProviderConnectionConfig(<redacted>)"
}

private[yallmo] object ProviderConnectionConfig {
  private[config] def resolve(
      provider: ProviderConfig,
      environment: Map[String, String]
  ): Either[YallmoError, ProviderConnectionConfig] =
    provider match {
      case settings: ProviderConfig.OAI =>
        for {
          config <- OAIConfig.fromEndpoint(settings.endpoint)
          result <- settings.authTokenEnv match {
            case None       => Right(config)
            case Some(name) =>
              for {
                _ <- Either.cond(
                  config.baseUrl.startsWith("https://"),
                  (),
                  YallmoError.InvalidConfig("OAI bearer authentication requires an HTTPS endpoint")
                )
                bearer <- BearerTokenEnvironment.resolve(name, environment)
              } yield config.copy(bearerToken = Some(bearer))
          }
        } yield OAI(result)
      case settings: ProviderConfig.ChatGPT    => ChatGPTConnectionConfig.resolve(settings, environment).map(ChatGPT(_))
      case settings: ProviderConfig.SherpaOnnx => Right(SherpaOnnx(settings))
    }

  /** Compatibility settings for the standalone OAI layer, which does not load a config file. */
  def loadLegacyOAI: Task[OAIConfig] = {
    def required(name: String): Task[String] =
      System.env(name).someOrFail(YallmoError.InvalidConfig(s"$name is required"))

    for {
      url <- required(OAIConfig.UrlEnvironmentVariable)
      model <- required(OAIConfig.ModelEnvironmentVariable)
      config <- ZIO.fromEither(OAIConfig.from(url, model))
    } yield config
  }
}
