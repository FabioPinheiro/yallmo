import createDOMPurify from "dompurify";
import { prepareMermaid, validateSvgResources, MAX_SVG } from "./mermaid-policy.js";
import { readPalette } from "./mermaid-theme.js";
import { reportDiagramFailure } from "./mermaid-failure.js";
import { diagramViewer } from "./mermaid-viewer.js";

// Production rendering happens only in an opaque sandbox, never in the app DOM.
export function createMermaidEnhancer(window, loadRenderer = () => import("./mermaid-sandbox.js")) {
  const purifier = createDOMPurify(window);
  let renderer;
  const getRenderer = () => renderer ??= loadRenderer();

  // The caller owns the host and cancels on unmount. In-flight rendering can
  // finish, but must never update an old host or start its remaining diagrams.
  return host => {
    let cancelled = false;
    const controller = new window.AbortController();
    const cleanups = [];
    const codes = [...host.querySelectorAll("pre > code.language-mermaid")];
    const active = code => !cancelled && host.isConnected && host.contains(code);
    const enhance = async () => {
      for (const code of codes) {
        if (!active(code)) return;
        const source = code.textContent;
        let stage = 'unsupported-source';
        let viewer;
        try {
          const prepared = prepareMermaid(source);
          stage = 'runtime-load-failed';
          const adapter = await getRenderer();
          if (!active(code)) return;
          stage = 'renderer-failed';
          const svg = await adapter.render(window, prepared, readPalette(window), controller.signal);
          if (!active(code)) return;
          stage = 'svg-rejected';
          if (typeof svg !== "string" || svg.length > MAX_SVG) throw new Error("Invalid diagram result");
          const fragment = purifier.sanitize(svg, {
            RETURN_DOM_FRAGMENT: true,
            USE_PROFILES: { svg: true, svgFilters: true },
            FORBID_TAGS: ["foreignObject", "script", "image", "feImage", "a", "animate", "animateMotion", "animateTransform", "set"],
            FORBID_ATTR: ["xml:base", "tabindex", "autofocus", "contenteditable", "focusable"]
          });
          const root = fragment.querySelector("svg");
          if (!root) throw new Error("Missing diagram SVG");
          validateSvgResources(root);
          // Use viewBox dimensions to reserve an aspect-correct preview.
          const viewBox = root.getAttribute("viewBox")?.trim().split(/[\s,]+/).map(Number);
          const dimensions = viewBox?.length === 4 && viewBox.every(Number.isFinite) && viewBox[2] > 0 && viewBox[3] > 0
            ? viewBox.slice(2) : null;
          if (dimensions) {
            root.setAttribute("width", String(dimensions[0]));
            root.setAttribute("height", String(dimensions[1]));
            for (const property of ["width", "height", "max-width", "max-height"]) root.style.removeProperty(property);
          }
          const safeSvg = new window.XMLSerializer().serializeToString(root);
          const figure = window.document.createElement("figure");
          figure.className = "mermaid-diagram";
          const description = [root.querySelector("title")?.textContent, root.querySelector("desc")?.textContent]
            .filter(Boolean).join(" — ").trim() || "Mermaid diagram";
          const pre = code.parentElement;
          const unavailable = error => {
            if (cancelled || !host.contains(figure)) return;
            viewer.dispose();
            reportDiagramFailure(window, error, 'display-protocol-failed');
            const message = window.document.createElement("p");
            message.className = "mermaid-diagram-error";
            message.setAttribute("role", "status");
            message.textContent = "Diagram unavailable — Mermaid source shown below.";
            figure.replaceWith(message, pre);
          };
          stage = 'display-setup-failed';
          viewer = diagramViewer(window, safeSvg, description, dimensions, adapter.displayScript,
            () => !cancelled && host.isConnected && host.contains(figure), unavailable);
          cleanups.push(viewer.dispose);
          pre.replaceWith(figure);
          figure.append(viewer.element);
        } catch (error) {
          viewer?.dispose();
          if (!active(code)) return;
          reportDiagramFailure(window, error, stage);
          const message = window.document.createElement("p");
          message.className = "mermaid-diagram-error";
          message.setAttribute("role", "status");
          message.textContent = "Diagram unavailable — Mermaid source shown below.";
          code.parentElement.before(message);
        }
      }
    };
    void enhance();
    return () => {
      cancelled = true;
      controller.abort();
      for (const cleanup of cleanups) cleanup();
    };
  };
}
