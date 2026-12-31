package fmgp.yallmo.orchestration.config

import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.config.ProviderConfig.{ChatGPT, ChatGPTAuth}
import zio.http.URL

import java.net.URI
import scala.util.Try

/** Shared routing and credential policy for file loading, runtime initialization and subscription login. */
object ChatGPTConnectionConfig {
  val SubscriptionEndpoint = "https://chatgpt.com/backend-api/codex/responses"
  private val subscriptionUrl = URL.decode(SubscriptionEndpoint).fold(throw _, identity)

  private[yallmo] val ProxyAccessToken = "oai-oat01-proxy-managed"
  private[yallmo] val ProxyRefreshToken = "oai-ort01-proxy-managed"

  private[yallmo] enum Resolved(val url: URL) {
    case Subscription(credentials: Option[OAuthCredentialsConfig]) extends Resolved(subscriptionUrl)
    case Custom(endpoint: URL, bearerToken: Option[String]) extends Resolved(endpoint)

    override def toString: String = "ChatGPTConnectionConfig.Resolved(<redacted>)"
  }

  /** A validated profile is eligible for subscription login only on the canonical endpoint. Retain the legacy explicit
    * spelling with a trailing slash, but always use the canonical URL on the wire.
    */
  def isSubscription(config: ChatGPT): Boolean =
    config.endpoint.forall(_.trim.stripSuffix("/") == SubscriptionEndpoint)

  def validSubscriptionCredentials(value: OAuthCredentialsConfig): Boolean = {
    def validToken(token: String): Boolean = token.nonEmpty && !token.exists(c => c.isWhitespace || unsafeCharacter(c))
    def validAccountId(id: String): Boolean =
      id.nonEmpty && id.length <= 512 && id.forall(c => c > ' ' && c <= '~')

    validToken(value.accessToken) && value.refreshToken.forall(validToken) && value.expiresAtMillis >= 0 &&
    value.chatgptAccountId.forall(id => value.refreshToken.isEmpty && validAccountId(id))
  }

  private[yallmo] def resolveSubscription(config: ChatGPT): Either[YallmoError, Resolved.Subscription] =
    for {
      _ <- requireConfig(isSubscription(config), "Custom ChatGPT endpoints cannot use subscription credentials")
      _ <- requireConfig(config.auth.isEmpty, "Custom ChatGPT auth requires a custom endpoint")
      _ <- requireConfig(
        config.credentials.forall(validSubscriptionCredentials),
        "Invalid ChatGPT profile credentials"
      )
    } yield Resolved.Subscription(config.credentials)

  private[config] def resolve(config: ChatGPT, environment: Map[String, String]): Either[YallmoError, Resolved] =
    if isSubscription(config) then resolveSubscription(config)
    else
      for {
        _ <- requireConfig(config.credentials.isEmpty, "Custom ChatGPT endpoints cannot use subscription credentials")
        endpoint <- config.endpoint
          .flatMap(httpsUrl)
          .toRight(
            YallmoError.InvalidConfig(
              "Custom ChatGPT endpoint must be an absolute HTTPS URL without userinfo or fragment"
            )
          )
        auth <- config.auth.toRight(YallmoError.InvalidConfig("Custom ChatGPT endpoints require explicit auth"))
        bearer <- auth match {
          case ChatGPTAuth.Anonymous        => Right(None)
          case ChatGPTAuth.Bearer(tokenEnv) => BearerTokenEnvironment.resolve(tokenEnv, environment).map(Some(_))
        }
      } yield Resolved.Custom(endpoint, bearer)

  private def httpsUrl(value: String): Option[URL] =
    Try(new URI(value)).toOption
      .filter(uri =>
        uri.getScheme == "https" && uri.getHost != null && uri.getRawUserInfo == null && uri.getRawFragment == null &&
          (uri.getPort == -1 || (uri.getPort >= 1 && uri.getPort <= 65535)) && !value.exists(unsafeCharacter)
      )
      .flatMap(_ => URL.decode(value).toOption)

  private def requireConfig(ok: Boolean, message: String): Either[YallmoError, Unit] =
    Either.cond(ok, (), YallmoError.InvalidConfig(message))

  private def unsafeCharacter(char: Char): Boolean =
    Character.isISOControl(char) || (Character.getType(char) match {
      case Character.FORMAT | Character.LINE_SEPARATOR | Character.PARAGRAPH_SEPARATOR => true
      case _                                                                           => false
    })
}
