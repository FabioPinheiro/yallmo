import { sandboxDocument } from './mermaid-document.js';
import { DiagramFailure } from './mermaid-failure.js';

// SVG has already crossed sanitization/resource validation. The only script
// allowed here is the build-owned display runtime; diagram scripts remain banned.
export function createDiagramDisplay(window, svg, title, runtime, mode, action, unavailable) {
  if (mode !== 'preview' && mode !== 'fullscreen') throw new DiagramFailure('display-setup-failed');
  // Validate/build before owning ports or timers: a malformed runtime cannot leak
  // resources or trigger an unrelated delayed callback after construction failed.
  const inheritedScheme = window.getComputedStyle(window.document.documentElement).colorScheme;
  const scheme = /^(?:normal|light|dark|light dark|dark light|only light|only dark)$/.test(inheritedScheme) ? inheritedScheme : 'normal';
  const document = sandboxDocument(runtime, svg, `
    :root{color-scheme:${scheme}}
    html,body{margin:0;width:100%;height:100%;background:transparent!important}
    body>svg{display:block;width:100%!important;height:100%!important;max-width:none!important;background:transparent!important}
    svg text,svg tspan,svg textPath{-webkit-user-select:text!important;user-select:text!important;cursor:text}
    *{animation:none!important}
    @media (hover:hover) and (pointer:fine){.fullscreen svg{cursor:grab}.panning svg{cursor:grabbing}}
  `);
  const frame = window.document.createElement('iframe');
  frame.className = 'mermaid-diagram-document';
  frame.setAttribute('sandbox', 'allow-scripts');
  frame.referrerPolicy = 'no-referrer';
  frame.title = title;
  const channel = new window.MessageChannel();
  let disposed = false;
  let connected = false;
  let ready = false;
  let timer;
  const dispose = () => {
    if (disposed) return;
    disposed = true;
    window.clearTimeout(timer);
    channel.port1.onmessage = null;
    channel.port1.close();
    channel.port2.close();
    frame.onload = null;
    frame.onerror = null;
    frame.remove();
  };
  const fail = reason => {
    if (disposed) return;
    dispose();
    unavailable(new DiagramFailure(reason));
  };
  try {
    timer = window.setTimeout(() => fail('display-timeout'), 15000);
    channel.port1.onmessage = ({ data }) => {
      if (disposed) return;
      if (!connected && data === 'connected') {
        connected = true;
        try { channel.port1.postMessage({ mode }); }
        catch { fail('display-setup-failed'); }
      } else if (connected && !ready && data === 'ready') {
        ready = true;
        frame.dataset.ready = 'true';
        window.clearTimeout(timer);
      } else if (ready && data === (mode === 'preview' ? 'open' : 'close')) {
        action();
      } else if (data === 'error') fail('display-protocol-failed');
    };
    channel.port1.start();
    frame.onload = () => {
      frame.onload = null;
      if (disposed) return;
      try { frame.contentWindow.postMessage('yallmo-diagram-display', '*', [channel.port2]); }
      catch { fail('display-setup-failed'); }
    };
    frame.onerror = () => fail('display-load-failed');
    // Mirror the embedding scheme: transparent light child canvases can otherwise
    // paint white in dark embeds (including Safari). Do not paint a substitute fill.
    frame.srcdoc = document;
  } catch {
    dispose();
    throw new DiagramFailure('display-setup-failed');
  }
  return { element: frame, dispose };
}
