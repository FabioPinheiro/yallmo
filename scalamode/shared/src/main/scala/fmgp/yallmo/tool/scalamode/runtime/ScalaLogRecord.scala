package fmgp.yallmo.tool.scalamode.runtime

import zio.json.*

/** One runtime log format; platform runners own timestamps, bounded byte writes and file lifetime. */
private[scalamode] final case class ScalaLogRecord(
    timestamp: String,
    level: String,
    fiber: String,
    message: String,
    cause: Option[String],
    annotations: Map[String, String]
)
private[scalamode] object ScalaLogRecord {
  given JsonEncoder[ScalaLogRecord] = DeriveJsonEncoder.gen[ScalaLogRecord]
}
