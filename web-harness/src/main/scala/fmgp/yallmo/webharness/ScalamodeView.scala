package fmgp.yallmo.webharness

import fmgp.yallmo.tool.scalamode.ScalaExecutionEnvironment

import com.raquo.laminar.api.L.*
import fmgp.yallmo.model.AgentId

private[webharness] object ScalamodeView {
  def apply(model: ScalamodeModel, selectedAgent: Signal[Option[AgentId]]): HtmlElement = {
    val state = model.state.signal
    val blockedReason = state.combineWith(selectedAgent).map { case (s, agent) => s.blockedReason(agent) }
    div(
      cls := "page scalamode-page",
      h1("Scalamode"),
      p(
        cls := "muted",
        "Send a ToolCall to a configured agent and receive its ToolOutput. No LLM inference or chat session is needed. The server checks tool permissions."
      ),
      label(
        "Scala code",
        textArea(
          idAttr := "scalamode-code",
          cls := "scalamode-editor",
          aria.label := "Scala code",
          rows := 12,
          spellCheck := false,
          value <-- state.map(_.code),
          onInput.mapToValue --> model.code
        )
      ),
      label(
        "Execution",
        select(
          idAttr := "scalamode-execution",
          aria.label := "Scalamode execution",
          value <-- state.map(_.execution.fold("agent")(_.wire)),
          disabled <-- state.map(s => !s.enabled || s.pending || s.branchBusy),
          onChange.mapToValue --> (value =>
            if value == "agent" then model.useAgentConfiguration()
            else ScalaExecutionEnvironment.values.find(_.wire == value).foreach(model.execution)
          ),
          option(value := "agent", "Use agent configuration"),
          option(value := "jvm", "Checked JVM"),
          option(value := "jvm-unrestricted", "Unrestricted JVM — server OS-user authority"),
          option(
            value := "js-node",
            disabled <-- state.map(s => !s.jsNodeAvailable),
            "Scala.js / Node (retained linker)"
          )
        )
      ),
      p(
        cls := "muted",
        child.text <-- state.map(_.execution match {
          case Some(ScalaExecutionEnvironment.JvmUnrestricted) =>
            "Ordinary JVM with real import zio.*; use Console.printLine. Direct filesystem, network, process and inherited environment access use the server OS user's authority. Not a sandbox. Bound RPC services and approval are preserved."
          case Some(ScalaExecutionEnvironment.JsNode) =>
            "Checked Scala.js / Node with the restricted ScalaToolApi facade and reviewed Scala.js dependencies."
          case Some(ScalaExecutionEnvironment.Jvm) => "Checked JVM with the restricted ScalaToolApi facade."
          case None                                =>
            "Uses the selected agent's configured execution environment, imports and bound services. See its effective tool definition in Agent tools."
        })
      ),
      p(cls := "muted", child.text <-- state.map(_.jsReason)),
      p(
        cls := "muted",
        hidden <-- state.map(!_.execution.contains(ScalaExecutionEnvironment.JsNode)),
        "Selected-agent services, rooted permissions, original limits and approval are preserved. Custom functions must opt in to executor rebinding and provide reviewed Scala.js products. Server-scoped incremental linker; cold first link, fresh Node process on every Run. No runtime state is retained."
      ),
      div(
        cls := "composer-actions",
        button(
          idAttr := "scalamode-run",
          typ := "button",
          disabled <-- blockedReason.map(_.nonEmpty),
          child.text <-- state.map(s => if s.pending then "Running scalamode…" else "Run scalamode"),
          onClick --> (_ => model.run())
        )
      ),
      p(cls := "muted", role := "status", child.text <-- blockedReason.map(_.getOrElse(""))),
      p(cls := "error", role := "alert", hidden <-- state.map(_.notice.isEmpty), child.text <-- state.map(_.notice)),
      child <-- state.map(_.result).map {
        case None         => emptyNode
        case Some(result) =>
          sectionTag(
            cls := "message scalamode-result",
            h2(result.title),
            p(
              cls := "muted",
              result.execution.fold("Unknown environment (legacy output)")(_.wire)
            ),
            result.fields match {
              case Some(fields) =>
                div(
                  dl(
                    cls := "result-fields",
                    fields.metadata.map(field => div(cls := "result-field", dt(field.name), dd(field.text)))
                  ),
                  fields.blocks.map(field =>
                    div(cls := "result-block", strong(field.name), MessageBodyView(field.text, markdown = false))
                  )
                )
              case None => MessageBodyView(result.output, markdown = false)
            },
            if result.logs.isEmpty then emptyNode
            else
              detailsTag(
                summaryTag(s"Logs (${result.logs.size})"),
                MarkdownView.blocks(result.logs.mkString("\n"))
              )
            ,
            p(cls := "muted", s"Saved response: ${result.message.id}")
          )
      }
    )
  }
}
