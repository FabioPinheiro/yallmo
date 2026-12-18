package fmgp.yallmo.orchestration.config

import zio.json.*

/** Trusted host-side SSH settings. File references are never model-facing credentials. Decoding does not connect. */
@jsonNoExtraFields
final case class RemoteTargetConfig(
    host: String,
    user: String,
    privateKey: String,
    knownHosts: String,
    directory: String,
    port: Int = 22
) derives JsonCodec {
  def isValid: Boolean =
    Seq(host, user, privateKey, knownHosts).forall(RemoteTargetConfig.nonblank) &&
      port >= 1 && port <= 65535 && RemoteTargetConfig.validDirectory(directory)

  override def toString: String = "RemoteTargetConfig(<redacted>)"
}

object RemoteTargetConfig {
  private def nonblank(value: String): Boolean =
    value.trim.nonEmpty && !value.exists(Character.isISOControl)

  def validDirectory(value: String): Boolean =
    value.startsWith("/") && !value.exists(Character.isISOControl)
}
