import scripts from "virtual:mermaid-frame-scripts";
import { renderFrame } from "./mermaid-frame-client.js";

// A shared queue bounds concurrency across all Markdown mounts. Each task gets
// a fresh document; failures/timeouts cannot poison a reusable renderer instance.
let queue = Promise.resolve();
export function render(window, source, palette, signal) {
  const result = queue.then(() => renderFrame(window, source, palette, signal, scripts.render));
  queue = result.catch(() => {});
  return result;
}

export const displayScript = scripts.display;
