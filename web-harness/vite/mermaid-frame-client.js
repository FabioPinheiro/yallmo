import { sandboxDocument } from './mermaid-document.js';
import { MAX_SVG } from './mermaid-policy.js';
import { DiagramFailure } from './mermaid-failure.js';

export function renderFrame(window, source, palette, signal, runtime, timeoutMs = 15000) {
  return new Promise((resolve, reject) => {
    if (signal.aborted) { reject(new DiagramFailure('cancelled')); return; }
    // Construction may reject without ever allocating ports, listeners or timers.
    const document = sandboxDocument(runtime);
    const frame = window.document.createElement('iframe');
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.setAttribute('aria-hidden', 'true');
    frame.title = 'Isolated diagram renderer';
    frame.tabIndex = -1;
    // display:none prevents SVG measurement; an offscreen viewport does not.
    frame.style.cssText = 'position:fixed;left:-100000px;top:0;width:1200px;height:900px;border:0;pointer-events:none';
    frame.referrerPolicy = 'no-referrer';
    const channel = new window.MessageChannel();
    let settled = false;
    let ready = false;
    let timer;
    const finish = (error, svg) => {
      if (settled) return;
      settled = true;
      window.clearTimeout(timer);
      signal.removeEventListener('abort', cancel);
      channel.port1.onmessage = null;
      channel.port1.close();
      channel.port2.close();
      frame.onload = null;
      frame.onerror = null;
      frame.remove();
      if (error) reject(error); else resolve(svg);
    };
    const fail = reason => finish(new DiagramFailure(reason));
    const cancel = () => fail('cancelled');
    try {
      timer = window.setTimeout(() => fail('render-timeout'), timeoutMs);
      signal.addEventListener('abort', cancel, { once: true });
      channel.port1.onmessage = ({ data }) => {
        if (settled) return;
        if (!ready && data?.ready === true) {
          ready = true;
          try { channel.port1.postMessage({ source, palette }); }
          catch { fail('render-setup-failed'); }
        } else if (ready && data?.ok === true && typeof data.svg === 'string' && data.svg.length <= MAX_SVG) {
          finish(null, data.svg);
        } else if (ready && data?.ok === false) {
          fail('renderer-failed');
        } else {
          fail('render-protocol-failed');
        }
      };
      channel.port1.start();
      frame.onload = () => {
        if (settled) return;
        frame.onload = null;
        // '*' is required by opaque origins; the dedicated port identifies replies.
        try { frame.contentWindow.postMessage('yallmo-mermaid-render', '*', [channel.port2]); }
        catch { fail('render-setup-failed'); }
      };
      frame.onerror = () => fail('render-load-failed');
      frame.srcdoc = document;
      window.document.body.append(frame);
    } catch {
      fail('render-setup-failed');
    }
  });
}
