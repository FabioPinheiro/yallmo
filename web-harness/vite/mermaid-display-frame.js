import { attachDiagramGestures } from './diagram-gestures.js';

// The sole trusted display script. No eval, fetch, storage or diagram callbacks.
window.addEventListener('message', function initialize(event) {
  if (event.source !== parent || event.data !== 'yallmo-diagram-display' || event.ports.length !== 1) return;
  window.removeEventListener('message', initialize);
  const port = event.ports[0];
  let dispose = () => {};
  port.onmessage = ({ data }) => {
    if (data?.mode !== 'preview' && data?.mode !== 'fullscreen') return;
    port.onmessage = null;
    const svg = document.querySelector('body > svg');
    if (!svg) { port.postMessage('error'); return; }
    if (data.mode === 'fullscreen') {
      document.body.classList.add('fullscreen');
      dispose = attachDiagramGestures(window, svg, () => port.postMessage('close'));
    } else {
      // Click/tap opens; a selection drag/double-click must keep native selection.
      let origin;
      svg.addEventListener('pointerdown', event => {
        origin = event.isPrimary ? { id: event.pointerId, x: event.clientX, y: event.clientY, time: performance.now(), moved: false } : undefined;
      });
      svg.addEventListener('pointermove', event => {
        if (origin && Math.hypot(event.clientX - origin.x, event.clientY - origin.y) > 5) origin.moved = true;
      });
      svg.addEventListener('pointercancel', () => { origin = undefined; });
      // Some mobile browsers do not synthesize click on selectable SVG text.
      // Recognize only a short primary tap; never cancel or capture touch input.
      svg.addEventListener('pointerup', event => {
        if (event.pointerType !== 'touch') return;
        if (origin && event.pointerId === origin.id && !origin.moved && performance.now() - origin.time < 450
          && getSelection()?.isCollapsed) port.postMessage('open');
        origin = undefined;
      });
      svg.addEventListener('click', event => {
        if (event.detail > 1 || !origin || Math.hypot(event.clientX - origin.x, event.clientY - origin.y) > 5
          || !getSelection()?.isCollapsed) return;
        port.postMessage('open');
      });
      document.addEventListener('keydown', event => {
        if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); port.postMessage('open'); }
      });
    }
    port.postMessage('ready');
  };
  port.start();
  port.postMessage('connected');
  window.addEventListener('pagehide', () => { dispose(); port.close(); }, { once: true });
});
