package fmgp.yallmo.tool.scalamode

import zio.json.JsonCodec

/** Trusted host selection, never a Scalamode argument. Checked JVM remains the default. */
enum ScalaExecutionEnvironment(val wire: String) {
  case Jvm extends ScalaExecutionEnvironment("jvm")
  case JsNode extends ScalaExecutionEnvironment("js-node")
  case JvmUnrestricted extends ScalaExecutionEnvironment("jvm-unrestricted")
}
object ScalaExecutionEnvironment {
  given JsonCodec[ScalaExecutionEnvironment] = JsonCodec.string.transformOrFail(
    value => values.find(_.wire == value).toRight("Expected jvm, js-node or jvm-unrestricted"),
    _.wire
  )
}
