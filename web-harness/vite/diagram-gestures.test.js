import test from 'node:test';
import assert from 'node:assert/strict';
import { JSDOM } from 'jsdom';
import { attachDiagramGestures } from './diagram-gestures.js';

function fixture(fine = true) {
  const { window } = new JSDOM('<svg viewBox="0 0 600 300"><rect width="100" height="100"/><text>Label<tspan> text</tspan></text></svg>');
  const svg = window.document.querySelector('svg');
  Object.defineProperty(svg, 'viewBox', { value: { baseVal: { x: 0, y: 0, width: 600, height: 300 } } });
  svg.getBoundingClientRect = () => ({ left: 0, top: 0, width: 600, height: 300 });
  let captured = false;
  svg.setPointerCapture = () => { captured = true; };
  svg.hasPointerCapture = () => captured;
  svg.releasePointerCapture = () => { captured = false; };
  window.matchMedia = () => ({ matches: fine });
  let closes = 0;
  const dispose = attachDiagramGestures(window, svg, () => closes++);
  const pointer = (type, target, x, y, pointerType = 'mouse') => {
    const event = new window.MouseEvent(type, { bubbles: true, cancelable: true, clientX: x, clientY: y, button: 0 });
    Object.defineProperties(event, { pointerType: { value: pointerType }, pointerId: { value: 1 } });
    target.dispatchEvent(event); return event;
  };
  return { window, svg, pointer, dispose, captured: () => captured, closes: () => closes };
}

test('desktop text uses native selection; other SVG surfaces drag to navigate', () => {
  const f = fixture();
  const text = f.svg.querySelector('tspan');
  const rect = f.svg.querySelector('rect');
  assert.equal(f.pointer('pointerdown', text, 20, 20).defaultPrevented, false);
  assert.equal(f.captured(), false);
  f.pointer('pointermove', text, 100, 100);
  assert.equal(f.svg.getAttribute('viewBox'), '0 0 600 300');
  assert.equal(f.pointer('pointerdown', rect, 20, 20).defaultPrevented, true);
  assert.equal(f.captured(), true);
  f.pointer('pointermove', rect, 120, 70);
  assert.equal(f.svg.getAttribute('viewBox'), '-100 -50 600 300');
  f.pointer('pointerup', rect, 120, 70);
  assert.equal(f.captured(), false);
  f.dispose();
  assert.equal(f.pointer('pointerdown', rect, 20, 20).defaultPrevented, false);
});

test('touch/pen and mobile wheel/browser zoom are never captured or prevented', () => {
  for (const fine of [true, false]) {
    const f = fixture(fine);
    for (const type of ['touch', 'pen']) {
      assert.equal(f.pointer('pointerdown', f.svg, 20, 20, type).defaultPrevented, false);
      assert.equal(f.captured(), false);
    }
    const wheel = new f.window.WheelEvent('wheel', { ctrlKey: true, cancelable: true, deltaY: -100 });
    f.svg.dispatchEvent(wheel);
    assert.equal(wheel.defaultPrevented, false);
    assert.equal(f.svg.getAttribute('viewBox'), '0 0 600 300');
    if (!fine) {
      const nativeWheel = new f.window.WheelEvent('wheel', { cancelable: true, deltaY: -100 });
      f.svg.dispatchEvent(nativeWheel);
      assert.equal(nativeWheel.defaultPrevented, false);
    }
    f.dispose();
  }
});

test('desktop wheel/keyboard navigation is bounded; Escape closes even from text', () => {
  const f = fixture();
  const wheel = new f.window.WheelEvent('wheel', { cancelable: true, deltaY: -100, clientX: 300, clientY: 150 });
  f.svg.dispatchEvent(wheel);
  assert.equal(wheel.defaultPrevented, true);
  assert.ok(Number(f.svg.getAttribute('viewBox').split(' ')[2]) < 600);
  for (let i = 0; i < 50; i++) f.svg.dispatchEvent(new f.window.WheelEvent('wheel', { cancelable: true, deltaY: -100 }));
  assert.equal(Number(f.svg.getAttribute('viewBox').split(' ')[2]), 75);
  for (const key of ['0', 'ArrowRight', '+', '-']) f.window.document.dispatchEvent(new f.window.KeyboardEvent('keydown', { key }));
  f.svg.querySelector('text').dispatchEvent(new f.window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
  assert.equal(f.closes(), 1);
  f.dispose();
  f.window.document.dispatchEvent(new f.window.KeyboardEvent('keydown', { key: 'Escape' }));
  assert.equal(f.closes(), 1);
});
