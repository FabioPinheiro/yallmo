package fmgp.yallmo

import fmgp.yallmo.model.MessagePayload
import fmgp.yallmo.tool.FunctionCallId
import fmgp.yallmo.model.TurnId
import fmgp.yallmo.model.llm.AgentTurnResponse
import zio.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}
import java.time.Instant

/** Best-effort native-turn diagnostics. Provider continuations are protected; audio diagnostics are built from blob
  * references.
  */
object LlmProviderPayloadDebug {
  private val Redacted = "<redacted>"
  private val SensitiveKeys = Set("encrypted_content", "encryptedContent")
  private val ScopedRequestCapture: FiberRef[Option[Path]] =
    Unsafe.unsafe { unsafe ?=> FiberRef.unsafe.make(None) }

  private val CaptureEnabled: FiberRef[Boolean] =
    Unsafe.unsafe { unsafe ?=> FiberRef.unsafe.make(true) }

  /** Suppresses request/response payload files for sensitive workflows, including child fibers. */
  def withoutCapture[R, E, A](effect: ZIO[R, E, A]): ZIO[R, E, A] =
    CaptureEnabled.locally(false)(effect)

  /** Runs an operation while retaining its most recent successfully captured provider request. */
  def withRequestCapture[R, E, A](effect: ZIO[R, E, A]): ZIO[R, E, (A, Option[Path])] =
    ScopedRequestCapture.locally(None)(effect.zip(ScopedRequestCapture.get))

  def captureRequest(turnId: TurnId, provider: String, model: String, payload: ujson.Value): UIO[Unit] =
    CaptureEnabled.get.flatMap { enabled =>
      if !enabled then ZIO.unit
      else if containsInlineAudio(payload) then
        ZIO.logWarning("provider debug capture skipped: use blob references instead of inline audio")
      else
        write(turnId, "request", ujson.Obj("provider" -> provider, "model" -> model, "payload" -> redact(payload)))
          .flatMap(path => ScopedRequestCapture.set(Some(path)))
          .catchAll(logFailure)
    }

  def captureResponse(turnId: TurnId, provider: String, model: String, response: AgentTurnResponse): UIO[Unit] =
    write(
      turnId,
      "response",
      ujson.Obj(
        "provider" -> provider,
        "model" -> model,
        "responseId" -> response.responseId.map(ujson.Str(_)).getOrElse(ujson.Null),
        "stopReason" -> response.stopReason.toString,
        "text" -> response.output.collect { case MessagePayload.Assistant(text) => text }.mkString,
        "toolCalls" -> ujson.Arr.from(
          response.output
            .collect { case MessagePayload.ToolCall(call) => call }
            .map(call =>
              ujson.Obj(
                "callId" -> FunctionCallId.value(call.id),
                "providerItemId" -> call.providerItemId.map(ujson.Str(_)).getOrElse(ujson.Null),
                "name" -> call.name.value,
                "arguments" -> call.argumentsJson
              )
            )
        )
      )
    ).unit.catchAll(logFailure).whenZIO(CaptureEnabled.get).unit

  /** Retains provider-specific, already bounded failure evidence locally, never in client-facing errors. Honors the
    * same sensitive-workflow suppression as successful turn capture.
    */
  private[yallmo] def captureFailure(
      turnId: TurnId,
      provider: String,
      model: String,
      reason: String,
      payload: ujson.Value
  ): UIO[Unit] =
    write(
      turnId,
      "failure",
      ujson.Obj("provider" -> provider, "model" -> model, "reason" -> reason, "payload" -> redact(payload))
    ).flatMap(path =>
      ZIO.logError(s"Provider response failure turnId=${TurnId.value(turnId)} reason=$reason responseCapture=$path")
    ).catchAll(logFailure)
      .whenZIO(CaptureEnabled.get)
      .unit

  private def write(turnId: TurnId, kind: String, document: ujson.Obj): Task[Path] =
    for {
      directory <- LlmDebugCapture.directory
      path <- ZIO.attemptBlocking {
        Files.createDirectories(directory)
        // Keep capture metadata first for quick inspection, and the potentially large wire payload last.
        val payload = document.value.get("payload")
        val captured = ujson.Obj("turnId" -> TurnId.value(turnId), "capturedAt" -> Instant.now().toString)
        document.value.iterator
          .filterNot(_._1 == "payload")
          .foreach { case (key, value) =>
            captured(key) = value
          }
        payload.foreach(value => captured("payload") = value)
        val path = directory.resolve(s"${TurnId.value(turnId)}-$kind.json")
        Files.writeString(
          path,
          ujson.write(captured, indent = 2),
          UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING
        )
        path
      }
    } yield path

  private def logFailure(error: Throwable): UIO[Unit] =
    ZIO.logWarning(s"provider payload debug capture failed: ${error.getMessage}")

  /** Reject accidental wire-body capture rather than replacing or discarding content. */
  private def containsInlineAudio(value: ujson.Value): Boolean = value match {
    case obj: ujson.Obj =>
      obj.value.exists { case (key, child) =>
        (key == "input_audio" && child.objOpt.exists(_.contains("data"))) || containsInlineAudio(child)
      }
    case array: ujson.Arr => array.value.exists(containsInlineAudio)
    case _                => false
  }

  private[yallmo] def redact(value: ujson.Value): ujson.Value = value match
    case obj: ujson.Obj =>
      ujson.Obj.from(obj.value.iterator.map { case (key, child) =>
        key -> (if SensitiveKeys.contains(key) then ujson.Str(Redacted)
                else redact(child))
      })
    case array: ujson.Arr => ujson.Arr.from(array.value.map(redact))
    case other            => other

}
