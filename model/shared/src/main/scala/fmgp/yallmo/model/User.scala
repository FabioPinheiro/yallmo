package fmgp.yallmo.model

import zio.json.{JsonCodec, jsonNoExtraFields}

/** Configured login and optional initial recipient; the default is a preference, not an owned acting agent. */
@jsonNoExtraFields
final case class User(
    id: UserId,
    secretHash: String,
    defaultAgentId: Option[AgentId] = None,
    admin: Boolean = false
) derives JsonCodec
