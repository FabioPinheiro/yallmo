package fmgp.yallmo.tool.bloodcode

import fmgp.yallmo.model.llm.JsonSchema
import fmgp.yallmo.tool.*
import zio.json.JsonCodec

/** Trusted per-agent selection, never an argument to the tool. */
enum BloodExecutionTarget(val wire: String) {
  case Wasm extends BloodExecutionTarget("wasm")
  case Native extends BloodExecutionTarget("native")
}
object BloodExecutionTarget {
  given JsonCodec[BloodExecutionTarget] = JsonCodec.string.transformOrFail(
    value => values.find(_.wire == value).toRight("Expected wasm or native"),
    _.wire
  )
}

object BloodCodeToolDefinition extends ToolDefinition {
  override val name: ToolKey = ToolKey.BloodCode

  val Definition: FunctionToolDefinition = FunctionToolDefinition(
    name = FunctionKey.bloodcode,
    description = "Build one Blood source file using the trusted agent's configured target.",
    inputSchema = JsonSchema.ObjectSchema(
      Map("code" -> JsonSchema.StringSchema(Some("One UTF-8 Blood source file (at most 128 KiB)"))),
      required = Set("code"),
      additionalProperties = false
    )
  )
  override val functions: Set[FunctionToolDefinition] = Set(Definition)

  def forTarget(target: BloodExecutionTarget): FunctionToolDefinition = Definition.copy(description = target match {
    case BloodExecutionTarget.Wasm =>
      "Compile one interactive Blood UI to a browser Wasm artifact; this does not run it. " +
        "Use a single `namespace preview` with Copy types `Model` and `Msg`. Define `pub fn draw(s: Model, mut v: ui.View<Msg>)` " +
        "and `pub fn on(mut s: Model, move change: Msg, move cmds: ui.Cmds<Msg>) -> ui.Cmds<Msg>`. " +
        "For example, draw a toggle with `ui.kit.switch(mut v, \"enabled\", \"Enabled\", s.enabled, Msg.Toggle, .Dark)` inside a " +
        "container such as `v.col`; in `on`, handle `Msg.Toggle` with `s.enabled = !s.enabled` and return `cmds`. " +
        "The host supplies the preview frame, package, locked UI dependencies and exports. Do not include your own. " +
        "Use controls, quads, strokes and text runs. Avoid triangle, icon, image and raw glyph planes in the Canvas host. " +
        "Optional: set the artifact title with `// Title: My app` on the first line. Browser interaction stays local."
    case BloodExecutionTarget.Native =>
      "Compile and run one Blood program natively in the configured Linux isolation environment. It returns text, not a browser artifact. " +
        "Supply one namespace and a `pub fn main()`; to print, declare `needs { std.sys.Stdio } fails { std.sys.IoError }` " +
        "and call `std.sys.Stdio.write_out(\"Hello\\n\")?`. The host supplies the package and execution environment."
  })
}
