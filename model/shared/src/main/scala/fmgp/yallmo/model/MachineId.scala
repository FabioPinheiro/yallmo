package fmgp.yallmo.model

import zio.json.{JsonCodec, JsonFieldDecoder, JsonFieldEncoder}

/** A key in `remotes`, not a host address. The workspace string reserves ':' as a delimiter. */
opaque type MachineId = String

object MachineId {
  def from(value: String): Either[String, MachineId] =
    Either.cond(
      value.nonEmpty && value == value.trim && value.length <= 128 && !value.contains(':') &&
        !value.exists(Character.isISOControl),
      value,
      "Machine ID must be 1–128 characters without ':', control characters or surrounding whitespace"
    )

  def apply(value: String): MachineId =
    from(value).fold(message => throw new IllegalArgumentException(message), identity)
  def value(id: MachineId): String = id

  given JsonCodec[MachineId] = JsonCodec.string.transformOrFail(from, value)
  given JsonFieldEncoder[MachineId] = JsonFieldEncoder.string.contramap(value)
  given JsonFieldDecoder[MachineId] = JsonFieldDecoder.string.mapOrFail(from)
}
