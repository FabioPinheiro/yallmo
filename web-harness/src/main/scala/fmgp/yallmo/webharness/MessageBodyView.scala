package fmgp.yallmo.webharness

import com.raquo.laminar.api.L.*

/** Shared body and header disclosure for message cards; no separate text disclosure row. */
private[webharness] object MessageBodyView {
  def apply(text: String, markdown: Boolean = true): HtmlElement =
    if markdown then MarkdownView(text) else MarkdownView.blocks(text)

  /** Exact stored source, never parsed as Markdown, decoded as tool JSON or syntax-highlighted. */
  def raw(text: String): HtmlElement = pre(cls := "message-raw", text)

  def toggle(collapsed: Var[Boolean], metadata: HtmlElement*): HtmlElement =
    button(
      typ := "button",
      cls := "message-toggle",
      aria.expanded <-- collapsed.signal.map(!_),
      aria.label <-- collapsed.signal.map(if _ then "Expand message" else "Collapse message"),
      onClick --> (_ => collapsed.update(!_)),
      span(cls := "message-chevron", child.text <-- collapsed.signal.map(if _ then "▸" else "▾")),
      metadata
    )
}
