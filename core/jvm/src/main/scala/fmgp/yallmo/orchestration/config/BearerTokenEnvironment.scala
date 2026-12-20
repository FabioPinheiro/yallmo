package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.YallmoError.InvalidConfig

private[yallmo] object BearerTokenEnvironment {
  def resolve(name: String, environment: Map[String, String]): Either[InvalidConfig, String] =
    for {
      _ <- Either.cond(
        name.matches("[A-Za-z_][A-Za-z0-9_]*"),
        (),
        InvalidConfig("Invalid bearer token environment name")
      )
      token <- environment.get(name).toRight(InvalidConfig(s"Missing bearer environment variable $name"))
      _ <- Either.cond(
        token.matches("[A-Za-z0-9._~+/-]+=*") &&
          token != ChatGPTConnectionConfig.ProxyAccessToken && token != ChatGPTConnectionConfig.ProxyRefreshToken,
        (),
        InvalidConfig("Invalid bearer token for a non-subscription provider")
      )
    } yield token
}
