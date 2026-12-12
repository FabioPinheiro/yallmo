package fmgp.yallmo.server.protocol

import java.util.UUID
import scala.util.Try

import zio.json.JsonCodec

/** Connection-owned recording identity, not authority, recognition segment identity or stored blob identity. */
opaque type AudioRecordingId = String
object AudioRecordingId {
  def from(value: String): Either[String, AudioRecordingId] =
    Try(UUID.fromString(value)).toEither.left.map(_ => "recording id must be a canonical UUID").flatMap { uuid =>
      Either.cond(uuid.toString == value, value, "recording id must be a canonical lowercase UUID")
    }
  def fresh(): AudioRecordingId = UUID.randomUUID().toString
  extension (id: AudioRecordingId) def value: String = id
  given JsonCodec[AudioRecordingId] = JsonCodec.string.transformOrFail(from, _.value)
}
