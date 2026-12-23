package fmgp.yallmo.orchestration.config

import zio.json.*

/** Trusted host-side SSH settings. File references and agent references are never model-facing credentials. Decoding
  * does not connect.
  *
  * Exactly one authentication source is required: [[privateKey]] (an unencrypted key file) or [[sshAgent]] (the literal
  * [[RemoteTargetConfig.AgentEnvironment]] meaning the server's `SSH_AUTH_SOCK`, or an absolute socket path). Exactly
  * one host-key trust source is required: [[knownHosts]] (an OpenSSH known_hosts file) or [[hostKeyFingerprint]]
  * (`SHA256:<unpadded base64>`, as printed by `ssh-keygen -lf`).
  */
@jsonNoExtraFields
final case class RemoteTargetConfig(
    host: String,
    user: String,
    directory: String,
    privateKey: Option[String] = None,
    sshAgent: Option[String] = None,
    knownHosts: Option[String] = None,
    hostKeyFingerprint: Option[String] = None,
    port: Int = 22
) derives JsonCodec {
  def isValid: Boolean =
    RemoteTargetConfig.nonblank(host) && RemoteTargetConfig.nonblank(user) &&
      port >= 1 && port <= 65535 && RemoteTargetConfig.validDirectory(directory) &&
      RemoteTargetConfig.oneOf(
        privateKey,
        sshAgent,
        RemoteTargetConfig.nonblank,
        RemoteTargetConfig.validAgentReference
      ) &&
      RemoteTargetConfig.oneOf(
        knownHosts,
        hostKeyFingerprint,
        RemoteTargetConfig.nonblank,
        RemoteTargetConfig.validFingerprint
      )

  override def toString: String = "RemoteTargetConfig(<redacted>)"
}

object RemoteTargetConfig {

  /** SSH-agent reference resolved from the server process environment at connect time. */
  val AgentEnvironment = "env"

  /** `SHA256:` followed by the unpadded base64 SHA-256 digest of the SSH wire-format host public key. */
  private val FingerprintPattern = "SHA256:[A-Za-z0-9+/]{43}"

  private def nonblank(value: String): Boolean =
    value.trim.nonEmpty && !value.exists(Character.isISOControl)

  def validDirectory(value: String): Boolean =
    value.startsWith("/") && !value.exists(Character.isISOControl)

  /** Only the environment reference or a literal absolute Unix socket path; never a relative or inline path. */
  def validAgentReference(value: String): Boolean =
    value == AgentEnvironment || value.startsWith("/") && !value.exists(Character.isISOControl)

  def validFingerprint(value: String): Boolean =
    value.matches(FingerprintPattern)

  /** True only when exactly one alternative is present: selection is never ambiguous and never implicit. */
  private def oneOf(
      first: Option[String],
      second: Option[String],
      validFirst: String => Boolean,
      validSecond: String => Boolean
  ): Boolean =
    (first, second) match
      case (Some(value), None) => validFirst(value)
      case (None, Some(value)) => validSecond(value)
      case _                   => false
}
