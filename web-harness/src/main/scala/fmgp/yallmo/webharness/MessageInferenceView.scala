package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.{ExecutionId, InferenceMetadata, RequestId}
import fmgp.yallmo.orchestration.config.ProviderId

private[webharness] object MessageInferenceView {
  def apply(inference: Option[InferenceMetadata]): HtmlElement =
    div(
      cls := "message-debug-inference",
      strong("Inference details"),
      inference.fold[HtmlElement](p("No inference metadata")) { value =>
        dl(fields(value).map { (label, text) => div(dt(label), dd(text)) })
      }
    )

  private[webharness] def fields(value: InferenceMetadata): Seq[(String, String)] = {
    val identity = Seq(
      "Request ID" -> RequestId.value(value.requestId),
      "Execution ID" -> ExecutionId.value(value.executionId),
      "Configured provider ID" -> value.providerId.fold("Unavailable")(ProviderId.value),
      "Model" -> value.model
    )
    identity ++ value.usage.fold(Seq.empty) { usage =>
      Seq(
        "inputTokens" -> usage.inputTokens,
        "cachedInputTokens" -> usage.cachedInputTokens,
        "outputTokens" -> usage.outputTokens,
        "cacheWriteTokens" -> usage.cacheWriteTokens,
        "cacheWrite30mTokens" -> usage.cacheWrite30mTokens,
        "cacheWrite12hTokens" -> usage.cacheWrite12hTokens,
        "reasoningOutputTokens" -> usage.reasoningOutputTokens,
        "reportedTotalTokens" -> usage.reportedTotalTokens
      ).map { (label, count) => label -> count.fold("Unknown")(_.toString) }
    }
  }
}
