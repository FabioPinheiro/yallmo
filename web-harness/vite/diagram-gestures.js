// Desktop-only navigation on the SVG document itself. Touch/pen defaults remain
// native: no touch handlers, preventDefault, pointer capture or touch-action:none.
export function attachDiagramGestures(window, svg, close) {
  const document = window.document;
  const original = svg.viewBox.baseVal;
  const initial = { x: original.x, y: original.y, width: original.width, height: original.height };
  let view = { ...initial };
  let drag;
  const mouse = event => event.pointerType === 'mouse' && window.matchMedia('(any-hover: hover) and (any-pointer: fine)').matches;
  const isText = target => !!target?.closest?.('text, tspan, textPath');
  const paint = () => svg.setAttribute('viewBox', `${view.x} ${view.y} ${view.width} ${view.height}`);
  const down = event => {
    if (!mouse(event) || event.button !== 0 || isText(event.target)) return;
    const bounds = svg.getBoundingClientRect();
    drag = { id: event.pointerId, x: event.clientX, y: event.clientY, view: { ...view }, bounds };
    svg.setPointerCapture(event.pointerId);
    document.body.classList.add('panning');
    event.preventDefault();
  };
  const move = event => {
    if (!drag || event.pointerId !== drag.id) return;
    const units = Math.max(drag.view.width / drag.bounds.width, drag.view.height / drag.bounds.height);
    view.x = drag.view.x - (event.clientX - drag.x) * units;
    view.y = drag.view.y - (event.clientY - drag.y) * units;
    paint();
  };
  const up = event => {
    if (!drag || event.pointerId !== drag.id) return;
    if (svg.hasPointerCapture?.(event.pointerId)) svg.releasePointerCapture(event.pointerId);
    drag = undefined;
    document.body.classList.remove('panning');
  };
  const wheel = event => {
    if (!window.matchMedia('(hover: hover) and (pointer: fine)').matches || event.ctrlKey || event.metaKey) return;
    const factor = Math.exp(Math.max(-100, Math.min(100, event.deltaY)) * 0.002);
    const width = Math.max(initial.width / 8, Math.min(initial.width, view.width * factor));
    const bounds = svg.getBoundingClientRect();
    const units = Math.max(view.width / bounds.width, view.height / bounds.height);
    const left = view.x - (bounds.width * units - view.width) / 2;
    const top = view.y - (bounds.height * units - view.height) / 2;
    const x = left + (event.clientX - bounds.left) * units;
    const y = top + (event.clientY - bounds.top) * units;
    const ratio = width / view.width;
    view = { x: x - (x - view.x) * ratio, y: y - (y - view.y) * ratio, width, height: view.height * ratio };
    paint();
    event.preventDefault();
  };
  const keydown = event => {
    if (event.ctrlKey || event.metaKey || event.altKey) return;
    if (event.key === 'Escape') { close(); return; }
    const step = view.width / 10;
    switch (event.key) {
      case '0': view = { ...initial }; break;
      case '+': case '=': view.width = Math.max(initial.width / 8, view.width / 1.2); view.height = initial.height * view.width / initial.width; break;
      case '-': view.width = Math.min(initial.width, view.width * 1.2); view.height = initial.height * view.width / initial.width; break;
      case 'ArrowLeft': view.x -= step; break;
      case 'ArrowRight': view.x += step; break;
      case 'ArrowUp': view.y -= step; break;
      case 'ArrowDown': view.y += step; break;
      default: return;
    }
    paint();
    event.preventDefault();
  };
  svg.addEventListener('pointerdown', down);
  svg.addEventListener('pointermove', move);
  for (const type of ['pointerup', 'pointercancel', 'lostpointercapture']) svg.addEventListener(type, up);
  svg.addEventListener('wheel', wheel, { passive: false });
  document.addEventListener('keydown', keydown);
  return () => {
    if (drag && svg.hasPointerCapture?.(drag.id)) svg.releasePointerCapture(drag.id);
    drag = undefined;
    svg.removeEventListener('pointerdown', down);
    svg.removeEventListener('pointermove', move);
    for (const type of ['pointerup', 'pointercancel', 'lostpointercapture']) svg.removeEventListener(type, up);
    svg.removeEventListener('wheel', wheel);
    document.removeEventListener('keydown', keydown);
    document.body.classList.remove('panning');
  };
}
