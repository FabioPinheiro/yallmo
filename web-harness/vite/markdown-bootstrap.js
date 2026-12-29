import { createMarkdownRenderer } from "./markdown.js";
import { speechHighlight } from "./speech-highlight.js";
import { createMermaidEnhancer } from "./mermaid.js";

// Evaluated before the Scala.js entry point, following the voice bridge pattern.
globalThis.yallmoMarkdown = {
  speechHighlight,
  render: createMarkdownRenderer(window),
  renderBlocks: createMarkdownRenderer(window, { fencedOnly: true }),
  renderScala: createMarkdownRenderer(window, { codeLanguage: "scala" }),
  enhance: createMermaidEnhancer(window)
};
