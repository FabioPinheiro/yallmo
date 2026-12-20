package fmgp.yallmo.model

import zio.json.JsonCodec

/** Full snapshot of content formats a client can render. */
final case class ClientCapabilities(
    markdown: Boolean,
    mermaid: Boolean, // Option[MermaidCapabilities],
    latex: Boolean,
    images: Boolean,
    video: Boolean,
    audio: Boolean,
    interactiveHtml: Boolean
) derives JsonCodec {
  def availableCapabilities: Set[String] = renderingFormats ++ ClientCapabilities.plainTextSnippetKinds

  private[model] def renderingFormats: Set[String] =
    Set(
      (this.markdown, "Markdown"),
      (this.mermaid, "Mermaid"),
      (this.latex, "LaTeX"),
      (this.images, "Images"),
      (this.video, "Video"),
      (this.audio, "Audio"),
      (this.interactiveHtml, "InteractiveHTML")
    ).collect { case (true, name) => name }
}

object ClientCapabilities {

  /** Always valid as plain text; these do not imply a renderer or enable Markdown. */
  private[model] val plainTextSnippetKinds: Set[String] = Set("diff", "git-patch", "scala")
}

///** Diagram types and rendering options supported by a client's Mermaid renderer. */
// final case class MermaidCapabilities(
//     supportedDiagrams: Set[String],
//     maxHorizontalNodes: Option[Int],
//     htmlLabels: Boolean,
//     customConfiguration: Boolean
// )
