package fmgp.yallmo.model

import fmgp.yallmo.orchestration.config.ProviderId
import zio.json.{JsonCodec, jsonNoExtraFields}

/** Configured login and account permissions. The default recipient is a preference, not an owned acting agent.
  * `enableGitCommit` grants the native signed-commit function independently of `admin` and agent capabilities.
  */
@jsonNoExtraFields
final case class User(
    id: UserId,
    secretHash: String,
    defaultAgentId: Option[AgentId] = None,
    admin: Boolean = false,
    enableGitCommit: Boolean = false,
    defaultTTS: Option[User.DefaultTTS] = None
) derives JsonCodec

object User {

  /** Initial Read/Auto-read selection. The reserved `browser` provider and an omitted provider use browser speech. */
  @jsonNoExtraFields
  final case class DefaultTTS(
      providerId: Option[ProviderId] = None,
      voice: Option[String] = None,
      autoRead: Boolean = false
  ) derives JsonCodec {
    def localProviderId: Option[ProviderId] = providerId.filterNot(ProviderId.value(_) == "browser")
  }
}
