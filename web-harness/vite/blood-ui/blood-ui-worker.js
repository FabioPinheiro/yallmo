import { EV } from './upstream/abi.js';
import { openWindow } from './upstream/window.js';
import { boundedSurfaceModule } from './wasm-contract.js';

let opened = false;
let ui;

// A single trusted client uses a dedicated worker with one in-flight request. The guest has
// no imports and cannot send messages. Never transfer its memory buffer to the main thread.
self.onmessage = async ({ data: { id, kind, args } }) => {
  try {
    let now, frame;
    if (kind === 'open' && !opened) {
      opened = true;
      const [bytes, width, height, reduced, time] = args;
      const module = await WebAssembly.compile(boundedSurfaceModule(bytes));
      if (WebAssembly.Module.imports(module).length) throw new Error('Blood UI imports are not allowed');
      ui = openWindow((await WebAssembly.instantiate(module, {})).exports, width, height, reduced);
      frame = ui.step(time, EV.resize, 0, Math.round(width * 16), Math.round(height * 16));
    } else if (ui && kind === 'step') {
      frame = ui.step(...args);
    } else if (ui && kind === 'edit') {
      [now] = args;
      ui.edit(...args);
      frame = ui.step(now);
    } else {
      throw new Error('Unexpected Blood UI worker request');
    }
    const { quit, modal, ring, wakeup, focus, focusRev, focusValue, selection, controls, runs, count, strokeCount, clipCount } = frame;
    const quads = frame.quads.slice(), strokes = frame.strokes.slice(), clips = frame.clips.slice();
    self.postMessage({ id, frame: {
      quit, modal, ring, wakeup, focus, focusRev, focusValue, selection, controls, runs,
      quads, count, strokes, strokeCount, clips, clipCount,
    } }, [quads.buffer, strokes.buffer, clips.buffer]);
  } catch (error) {
    self.postMessage({ id, error: (error?.message || 'Blood UI could not run').slice(0, 512) });
    self.close();
  }
};
