package fmgp.yallmo.tool

import fmgp.yallmo.model.BlobId
import zio.json.{DeriveJsonCodec, JsonCodec, jsonNoExtraFields}

/** A stored module reference, not its contents. `name` is a logical filename, not a path or URL. */
@jsonNoExtraFields
final case class WasmFile(name: String, mediaType: String, size: Long, blobId: BlobId) {
  def validate: Either[String, WasmFile] =
    if name.length > 128 || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]*\\.wasm") then
      Left("Wasm file name must be a plain .wasm filename of at most 128 characters")
    else if mediaType != WasmArtifact.WasmMediaType then Left("Wasm file media type must be application/wasm")
    else if size <= 0L || size > WasmArtifact.MaxFileBytes then Left("Wasm file size must be from 1 byte to 8 MiB")
    else Right(this)
}

object WasmFile {
  given JsonCodec[WasmFile] = DeriveJsonCodec.gen[WasmFile].transformOrFail(_.validate, identity)
}

/** Inspectable metadata for one build. The runtime identifies the host contract; producer is only provenance.
  * `entryPoint` names the artifact file, not a Wasm export.
  */
@jsonNoExtraFields
final case class WasmArtifact(
    name: String,
    producer: String,
    runtime: String,
    entryPoint: String,
    files: Seq[WasmFile]
) {
  def validate: Either[String, WasmArtifact] = {
    import WasmArtifact.*

    if name.length > MaxNameLength || name.trim.isEmpty || name.exists(ch => Character.isISOControl(ch)) then
      Left(
        s"Wasm artifact display name must be non-blank, at most $MaxNameLength characters and contain no control characters"
      )
    else if !validToken(producer) || !validToken(runtime) then
      Left("Wasm artifact producer and runtime must be lowercase tokens of at most 64 characters")
    else if runtime == BloodUiRuntime && (producer != BloodProducer || entryPoint != BloodUiEntryPoint) then
      Left(s"$BloodUiRuntime requires producer $BloodProducer and entry point $BloodUiEntryPoint")
    else
      files match {
        case Seq(file) if file.name == entryPoint => file.validate.map(_ => this)
        case _ => Left("Wasm artifact requires exactly one file matching its entry point")
      }
  }
}

object WasmArtifact {
  val BloodUiRuntime = "blood-ui-v1"
  val BloodProducer = "blood"
  val BloodUiEntryPoint = "surface.wasm"
  val WasmMediaType = "application/wasm"
  val MaxFileBytes: Long = 8L * 1024 * 1024
  val MaxNameLength = 128

  private def validToken(value: String): Boolean = value.length <= 64 && value.matches("[a-z0-9][a-z0-9-]*")

  given JsonCodec[WasmArtifact] = DeriveJsonCodec.gen[WasmArtifact].transformOrFail(_.validate, identity)
}
