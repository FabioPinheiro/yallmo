// This entry is bundled into one self-contained, hash-authorized iframe script.
// Never import it into the application or accept configuration from diagram text.
import mermaid from "mermaid";
import { prepareMermaid, MAX_SVG } from "./mermaid-policy.js";
import { mermaidConfig } from "./mermaid-theme.js";

window.addEventListener("message", async function initialize(event) {
  if (event.source !== parent || event.data !== "yallmo-mermaid-render" || event.ports.length !== 1) return;
  window.removeEventListener("message", initialize);
  const port = event.ports[0];
  port.onmessage = async ({ data }) => {
    // One render per document. No general-purpose commands or application access.
    port.onmessage = null;
    try {
      const source = prepareMermaid(data?.source);
      mermaid.initialize(mermaidConfig(data?.palette));
      const { svg } = await mermaid.render("yallmo-diagram", source, document.body);
      if (typeof svg !== "string" || svg.length > MAX_SVG) throw new Error("Invalid diagram result");
      port.postMessage({ ok: true, svg });
    } catch {
      port.postMessage({ ok: false });
    } finally {
      port.close();
    }
  };
  port.start();
  port.postMessage({ ready: true });
});
