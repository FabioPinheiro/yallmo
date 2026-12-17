import { build } from "esbuild";
import { createHash } from "node:crypto";
import { fileURLToPath } from "node:url";

// Ship trusted scripts as a lazy JS module, not HTML/image/server endpoints.
// A build-only hash manifest authorizes exactly these runtimes in the app CSP.
export function mermaidRendererPlugin() {
  const sources = ["mermaid-frame.js", "mermaid-policy.js", "mermaid-theme.js", "mermaid-display-frame.js", "diagram-gestures.js", "mermaid-failure.js"]
    .map(name => fileURLToPath(new URL(name, import.meta.url)));
  let scripts;
  const compile = () => scripts ??= Promise.all([['render', 'mermaid-frame.js'], ['display', 'mermaid-display-frame.js']].map(async ([kind, entry]) => {
    const result = await build({
      entryPoints: [fileURLToPath(new URL(entry, import.meta.url))],
      bundle: true, write: false, format: "iife", platform: "browser", target: "es2022",
      minify: true, legalComments: "none",
    });
    if (result.outputFiles.length !== 1) throw new Error("Diagram script must be self-contained");
    const source = result.outputFiles[0].text.replace(/<\/script/gi, '<\\/script');
    const hash = 'sha256-' + createHash('sha256').update(source).digest('base64');
    return [kind, { source, hash }];
  })).then(Object.fromEntries);
  return {
    name: "yallmo-mermaid-renderer",
    resolveId(id) { if (id === "virtual:mermaid-frame-scripts") return "\0" + id; },
    async load(id) {
      if (id === "\0virtual:mermaid-frame-scripts") return `export default ${JSON.stringify(await compile())};`;
    },
    async generateBundle() {
      const hashes = Object.values(await compile()).map(script => script.hash).join('\n');
      this.emitFile({ type: "asset", fileName: 'diagram-script-hashes.txt', source: hashes });
    },
    async transformIndexHtml() {
      const hashes = Object.values(await compile()).map(script => `'${script.hash}'`).join(' ');
      return [{ tag: 'meta', attrs: { 'http-equiv': 'Content-Security-Policy', content: `script-src 'self' ${hashes}` }, injectTo: 'head-prepend' }];
    },
    handleHotUpdate({ file, server }) {
      if (!sources.includes(file)) return;
      scripts = undefined;
      const module = server.moduleGraph.getModuleById("\0virtual:mermaid-frame-scripts");
      if (module) server.moduleGraph.invalidateModule(module);
      server.ws.send({ type: "full-reload" });
      return [];
    },
    configureServer(server) { server.watcher.add(sources); },
  };
}
