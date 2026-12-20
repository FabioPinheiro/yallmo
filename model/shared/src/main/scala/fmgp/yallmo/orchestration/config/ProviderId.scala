package fmgp.yallmo.orchestration.config

import zio.json.*

/** A configured connection identity, not a company, endpoint or credential. Shared with message metadata; the concrete
  * provider configuration remains in core.
  */
// Retain the source filename: the opaque type's package-class owner stays ProviderConfig$package after the move.
opaque type ProviderId = String
object ProviderId {
  def from(value: String): Either[String, ProviderId] =
    Either.cond(value.trim.nonEmpty, value, "provider configuration id must not be blank")
  def unsafe(value: String): ProviderId = value
  def value(id: ProviderId): String = id
  given JsonCodec[ProviderId] = JsonCodec.string.transformOrFail(from, value)
  given JsonFieldEncoder[ProviderId] = JsonFieldEncoder.string.contramap(value)
  given JsonFieldDecoder[ProviderId] = JsonFieldDecoder.string.mapOrFail(from)
}
