package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.provider.oai.OAIConfig
import zio.{System, Task, ZIO}

/** Runtime-only provider settings. Never serialized back to the configuration file. */
private[yallmo] enum ProviderConnectionConfig {
  case OAI(settings: OAIConfig)
  case ChatGPT(settings: ChatGPTConnectionConfig.Resolved)
  case SherpaOnnx(settings: ProviderConfig.SherpaOnnx)
  case LocalTts(settings: ProviderConfig.LocalTts)

  override def toString: String = "ProviderConnectionConfig(<redacted>)"
}

private[yallmo] object ProviderConnectionConfig {
  private[config] def resolve(
      provider: ProviderConfig,
      environment: Map[String, String]
  ): Either[YallmoError, ProviderConnectionConfig] =
    provider match {
      case settings: ProviderConfig.LocalTts if settings.model.isBlank =>
        Left(YallmoError.InvalidConfig("LocalTts.model must not be blank"))
      case settings: ProviderConfig.LocalTts =>
        val endpoint = settings.endpoint.stripSuffix("/")
        val valid = scala.util.Try(new java.net.URI(endpoint)).toOption.exists { uri =>
          Set("http", "https").contains(uri.getScheme) && uri.getHost != null &&
          uri.getUserInfo == null && uri.getQuery == null && uri.getFragment == null &&
          (uri.getPort == -1 || (uri.getPort > 0 && uri.getPort <= 65535)) && uri.getRawPath.endsWith("/v1")
        }
        Either.cond(
          valid,
          LocalTts(settings.copy(endpoint = endpoint)),
          YallmoError.InvalidConfig(
            "LocalTts requires an HTTP(S) base URL ending in /v1 without credentials, query or fragment"
          )
        )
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
