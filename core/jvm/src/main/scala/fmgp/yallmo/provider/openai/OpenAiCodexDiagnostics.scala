package fmgp.yallmo.provider.openai

import fmgp.yallmo.LlmProviderPayloadDebug
import fmgp.yallmo.model.TurnId
import zio.*

/** Local failure evidence only: keep client errors payload-free and honor sensitive-workflow capture suppression. */
private[openai] object OpenAiCodexDiagnostics {
  val MaxPreviewChars = 16384
  private val SensitiveKeys = Set(
    "authorization",
    "accesstoken",
    "refreshtoken",
    "idtoken",
    "apikey",
    "cookie",
    "setcookie",
    "chatgptaccountid",
    "encryptedcontent"
  )

  def capture(
      turnId: TurnId,
      model: String,
      status: Int,
      reason: String,
      body: String,
      secrets: Seq[String]
  ): UIO[Unit] =
    LlmProviderPayloadDebug.captureFailure(
      turnId,
      "OpenAI Codex",
      model,
      reason,
      ujson.Obj("httpStatus" -> status, "response" -> preview(body, secrets))
    )

  /** Redact before truncating so a boundary cannot expose part of an encrypted continuation or credential. Keep both
    * ends: terminal provider errors normally arrive at the end of a long SSE stream. Unparseable frames are described,
    * not copied: they cannot be reliably field-redacted.
    */
  def preview(body: String, secrets: Seq[String] = Seq.empty): ujson.Obj = {
    val scrubbed = secrets.filter(_.nonEmpty).foldLeft(body)((text, secret) => text.replace(secret, "<redacted>"))
    def redact(value: ujson.Value): ujson.Value = value match {
      case obj: ujson.Obj =>
        ujson.Obj.from(obj.value.iterator.map { case (key, child) =>
          val normalized = key.toLowerCase(java.util.Locale.ROOT).filter(_.isLetterOrDigit)
          key -> (if SensitiveKeys.contains(normalized) then ujson.Str("<redacted>") else redact(child))
        })
      case array: ujson.Arr => ujson.Arr.from(array.value.map(redact))
      case other            => other
    }
    def jsonPreview(payload: String): String =
      scala.util
        .Try(ujson.write(redact(ujson.read(payload))))
        .getOrElse(
          s"<unparseable payload omitted; chars=${payload.length}>"
        )

    val normalized = scrubbed.replace("\r\n", "\n")
    val frames = normalized
      .split("\n\n")
      .iterator
      .flatMap { frame =>
        val data = frame.linesIterator
          .collect {
            case line if line.startsWith("data:") => line.drop(5).stripPrefix(" ")
          }
          .mkString("\n")
        Option.when(data.nonEmpty)(data)
      }
      .toVector
    val safe =
      if frames.nonEmpty then frames.map(data => if data == "[DONE]" then data else jsonPreview(data)).mkString("\n")
      else jsonPreview(scrubbed)
    val truncated = safe.length > MaxPreviewChars
    val marker = "\n<response preview truncated>\n"
    val budget = MaxPreviewChars - marker.length
    val bounded = if truncated then safe.take(budget / 2) + marker + safe.takeRight(budget - budget / 2) else safe
    ujson.Obj("bodyChars" -> body.length, "truncated" -> truncated, "bodyPreview" -> bounded)
  }
}
