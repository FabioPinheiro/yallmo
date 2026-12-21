package fmgp.yallmo.model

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
    enableGitCommit: Boolean = false
) derives JsonCodec
