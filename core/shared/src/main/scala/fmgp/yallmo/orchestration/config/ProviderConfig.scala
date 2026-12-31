package fmgp.yallmo.orchestration.config

import zio.json.{JsonCodec, jsonDiscriminator, jsonHint}

/** A named connection/account configuration, shared independently of agent identity.
  *
  * JSON uses a `providerType` discriminator. Decoding is inert; AgentCatalog initializes the connection on first
  * lookup.
  */
@jsonDiscriminator("providerType")
sealed trait ProviderConfig derives JsonCodec

/** Resolved ChatGPT credentials. With no refresh token, Yallmo forwards the configured bearer as-is (it can be a
  * Sandbox placeholder) and does not decode it or refresh it. The JVM file reader resolves environment references
  * before decoding. JSON serialization includes secrets for persistence; do not log serialized configuration.
  *
  * @param expiresAtMillis
  *   access token expiry as Unix milliseconds, used only for locally refreshed OAuth; zero means refresh on first use
  * @param chatgptAccountId
  *   optional account header for access-only credentials; ordinary OAuth derives it from the access token instead
  */
final case class OAuthCredentialsConfig(
    accessToken: String,
    refreshToken: Option[String] = None,
    expiresAtMillis: Long = 0L,
    chatgptAccountId: Option[String] = None
) derives JsonCodec {
  override def toString: String = "OAuthCredentialsConfig(<redacted>)"
}

object OAuthCredentialsConfig {

  /** Constructs refreshable credentials obtained through OAuth. */
  def apply(accessToken: String, refreshToken: String, expiresAtMillis: Long): OAuthCredentialsConfig =
    OAuthCredentialsConfig(accessToken, Some(refreshToken), expiresAtMillis)
}

object ProviderConfig {

  /** The endpoint includes the versioned API base (/v1). The service defines which model IDs it accepts. */
  @jsonHint("LocalTts")
  final case class LocalTts(endpoint: String, model: String) extends ProviderConfig derives JsonCodec

  /** Standalone streaming recognition engine; token must never appear in display projections. */
  @jsonHint("SherpaOnnx")
  final case class SherpaOnnx(
      endpoint: String,
      authToken: Option[String] = None,
      connectionTimeoutSeconds: Int = 10,
      finalizationTimeoutSeconds: Int = 20
  ) extends ProviderConfig derives JsonCodec {
    override def toString: String = "SherpaOnnx(<redacted>)"
  }

  /** Compatible Chat Completions connection; endpoint is the base URL, not the final completion route. Use `authToken`
    * with a configuration reference (`${NAME}`) for HTTPS bearer authentication. The decoded token is sensitive; use
    * the raw document to preserve references on disk.
    */
  @jsonHint("OAI")
  final case class OAI(
      endpoint: String,
      authToken: Option[String] = None
  ) extends ProviderConfig derives JsonCodec {
    override def toString: String = "OAI(<redacted>)"
  }

  /** Authentication for a custom Codex Responses endpoint, independent of subscription OAuth. */
  @jsonDiscriminator("type")
  enum ChatGPTAuth derives JsonCodec {
    case Anonymous

    /** The name of a process environment variable, not a literal token or an interpolation expression. */
    case Bearer(tokenEnv: String)
  }

  /** Codex Responses connection. Without a custom endpoint, missing credentials means logged out.
    *
    * @param endpoint
    *   full inference URL; defaults to the official ChatGPT subscription endpoint
    * @param auth
    *   required for a custom endpoint, which must not have subscription credentials
    */
  @jsonHint("ChatGPT")
  final case class ChatGPT(
      credentials: Option[OAuthCredentialsConfig] = None,
      endpoint: Option[String] = None,
      auth: Option[ChatGPTAuth] = None
  ) extends ProviderConfig derives JsonCodec
}
