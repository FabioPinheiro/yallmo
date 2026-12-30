package fmgp.yallmo.orchestration.config

import zio.json.{JsonCodec, jsonDiscriminator, jsonHint}

/** A named connection/account configuration, shared independently of agent identity.
  *
  * JSON uses a `providerType` discriminator. Decoding is inert; AgentCatalog initializes the connection on first
  * lookup.
  */
@jsonDiscriminator("providerType")
sealed trait ProviderConfig derives JsonCodec

/** Resolved OAuth credential values. This data model performs no environment lookup; the JVM file reader resolves
  * explicit environment references before decoding it. Serializing this value includes credentials, not references.
  *
  * @param expiresAtMillis
  *   expiry as Unix milliseconds; expired values do not imply a usable authenticated profile
  *
  * JSON serialization intentionally includes secrets for persistence. Do not log serialized configuration.
  */
final case class OAuthCredentialsConfig(
    accessToken: String,
    refreshToken: String,
    expiresAtMillis: Long
) derives JsonCodec {
  override def toString: String = "OAuthCredentialsConfig(<redacted>)"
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
