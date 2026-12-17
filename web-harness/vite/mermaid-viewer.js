import { DiagramFailure } from './mermaid-failure.js';
import { createDiagramDisplay } from './mermaid-display.js';

export function diagramViewer(window, svg, title, dimensions, runtime, hostActive, unavailable) {
  let disposed = false;
  const active = () => !disposed && hostActive();
  const element = window.document.createElement('div');
  element.className = 'mermaid-diagram-preview';
  element.setAttribute('role', 'button');
  element.setAttribute('aria-label', 'Diagram — open fullscreen');
  element.setAttribute('aria-haspopup', 'dialog');
  element.tabIndex = 0;
  const [width, height] = dimensions || [600, 400];
  const ratio = width / height;
  element.style.aspectRatio = `${width} / ${height}`;
  element.style.width = `min(100%, ${width}px, ${24 * ratio}rem, ${55 * ratio}vh)`;
  let dialog;
  let fullDisplay;
  const close = () => { if (dialog?.open) dialog.close(); };
  const open = () => {
    if (!active() || dialog?.open) return;
    if (!dialog) {
      dialog = window.document.createElement('dialog');
      dialog.className = 'mermaid-diagram-viewer';
      dialog.setAttribute('aria-label', 'Diagram fullscreen viewer');
      const form = window.document.createElement('form');
      form.method = 'dialog';
      const button = window.document.createElement('button');
      button.type = 'submit';
      button.className = 'mermaid-diagram-close';
      button.setAttribute('aria-label', 'Close diagram');
      button.autofocus = true;
      button.textContent = '✕';
      form.append(button);
      dialog.append(form);
      dialog.addEventListener('close', () => {
        // A queued close event from a previous opening must not tear down a new one.
        if (dialog?.open) return;
        fullDisplay?.dispose();
        fullDisplay = undefined;
        if (active()) element.focus();
      });
      window.document.body.append(dialog);
    }
    fullDisplay?.dispose();
    fullDisplay = undefined;
    try {
      fullDisplay = createDiagramDisplay(window, svg, title, runtime, 'fullscreen', close, error => {
        if (!active()) return;
        close();
        unavailable(error);
      });
      dialog.prepend(fullDisplay.element);
      dialog.showModal();
    } catch {
      fullDisplay?.dispose();
      fullDisplay = undefined;
      close();
      if (active()) unavailable(new DiagramFailure('display-setup-failed'));
    }
  };
  const display = createDiagramDisplay(window, svg, title, runtime, 'preview', open, error => { if (active()) unavailable(error); });
  try { element.append(display.element); }
  catch (error) { display.dispose(); throw error; }
  // Events inside the iframe arrive over its private port; the outer surface
  // supplies normal keyboard activation without putting controls over SVG text.
  element.onclick = open;
  element.onkeydown = event => {
    if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); open(); }
  };
  return {
    element,
    dispose() {
      if (disposed) return;
      disposed = true;
      display.dispose();
      fullDisplay?.dispose();
      fullDisplay = undefined;
      close();
      dialog?.remove();
      dialog = undefined;
    },
  };
}
