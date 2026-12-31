package fmgp.yallmo.tool.bloodcode

import fmgp.yallmo.model.{Blob, BlobId, YallmoError}
import fmgp.yallmo.orchestration.ExternalFunctionResult.BloodCode
import fmgp.yallmo.orchestration.config.Config
import fmgp.yallmo.tool.*
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import zio.*
import zio.json.JsonCodec

/** A target is selected before wiring; the model can supply source, never a command or compiler flags. */
final class BloodCodeTool private (launcher: Path, target: BloodExecutionTarget)
    extends TypedAgentFunction[Any, BloodCodeTool.Source, BloodCode] {
  import BloodCodeTool.*

  override val contract = new FunctionContract[Source, BloodCode](
    BloodCodeToolDefinition.forTarget(target),
    identity,
    source =>
      Either.cond(
        source.code.trim.nonEmpty && FunctionContract
          .validText(source.code) && source.code.getBytes(UTF_8).length <= MaxSource,
        (),
        "Expected nonempty UTF-8 Blood source of at most 128 KiB"
      ),
    maxArgumentChars = MaxSource * 6 + 1024
  )

  protected def run(source: Source): IO[YallmoError, BloodCode] = {
    val native = target == BloodExecutionTarget.Native
    val limit = if native then 65536 else WasmArtifact.MaxFileBytes.toInt
    BloodCodeProcess
      .run(launcher, List(target.wire), source.code.getBytes(UTF_8), limit, 140.seconds)
      .mapError(_ =>
        YallmoError.ToolUnavailable(
          FunctionKey.bloodcode,
          "Isolated Blood launcher failed, timed out or exceeded its output limit"
        )
      )
      .map { result =>
        val diagnostics = new String(result.stderr, UTF_8).trim
        if native then
          val stdout = new String(result.stdout, UTF_8)
          val status = if result.exitCode == 0 then "Native exit 0"
          else s"Blood native build or run failed (launcher status ${result.exitCode})"
          val detail = if diagnostics.isEmpty then "" else s"\nDiagnostics:\n$diagnostics"
          BloodCode(s"$status\n$stdout$detail".trim, None, Chunk.empty)
        else if result.exitCode != 0 then
          BloodCode(s"Blood build failed (${result.exitCode}): $diagnostics", None, Chunk.empty)
        else if !result.stdout.startsWith(Array[Byte](0, 97, 115, 109, 1, 0, 0, 0)) then
          BloodCode("Blood build returned an invalid Wasm module", None, Chunk.empty)
        else {
          val blob = Blob(BlobId.fresh(), Chunk.fromArray(result.stdout))
          val file =
            WasmFile(WasmArtifact.BloodUiEntryPoint, WasmArtifact.WasmMediaType, blob.bytes.length.toLong, blob.id)
          val name = source.code.linesIterator
            .nextOption()
            .filter(_.startsWith("// Title:"))
            .map(_.stripPrefix("// Title:").trim)
            .filter(s =>
              s.nonEmpty && s.length <= WasmArtifact.MaxNameLength && !s.exists(c => Character.isISOControl(c))
            )
            .getOrElse("Blood UI")
          val artifact =
            WasmArtifact(name, WasmArtifact.BloodProducer, WasmArtifact.BloodUiRuntime, file.name, Seq(file))
          BloodCode(
            s"Built $name (${file.size} bytes). Open in WASM Apps to run locally. Not executed.",
            Some(artifact),
            Chunk(blob)
          )
        }
      }
  }
}

object BloodCodeTool {
  final case class Source(code: String) derives JsonCodec
  private val MaxSource = 128 * 1024

  /** A configured-but-unusable launcher is a configuration error, never a reason to run unsandboxed. */
  def provision(config: Config): IO[YallmoError, Map[BloodExecutionTarget, BloodCodeTool]] = {
    val targets = config.agents.values.flatMap(_.bloodcodeExecution).toList.distinct
    if targets.isEmpty then ZIO.succeed(Map.empty)
    else
      for {
        settings <- ZIO
          .fromOption(config.bloodcode)
          .orElseFail(YallmoError.InvalidConfig("bloodcodeExecution requires bloodcode.executable"))
        launcher <- BloodCodeProcess
          .executable(settings.executable)
          .mapError(_ => YallmoError.InvalidConfig("bloodcode.executable must be an absolute executable file"))
        tools <- ZIO.foreach(targets) { target =>
          val unavailable =
            YallmoError.InvalidConfig(s"BloodCode ${target.wire} isolation probe failed; check the kit installation")
          BloodCodeProcess
            .run(
              launcher,
              List("probe", target.wire),
              Array.emptyByteArray,
              4096,
              if target == BloodExecutionTarget.Wasm then 140.seconds else 30.seconds
            )
            .mapError(_ => unavailable)
            .flatMap(output => ZIO.fail(unavailable).unless(output.exitCode == 0 && output.stdout.isEmpty))
            .as(target -> new BloodCodeTool(launcher, target))
        }
      } yield tools.toMap
  }
}
