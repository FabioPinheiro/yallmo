// Exercise the real compiled switches module through the blood-ui-v1 wire ABI.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const module = new WebAssembly.Module(readFileSync(process.argv[2]));
assert.deepEqual(WebAssembly.Module.imports(module), []);
const { exports: app } = new WebAssembly.Instance(module);
app.__wasm_call_ctors();
const header = app.blood_alloc(128, 16);
const controls = app.blood_alloc(64 * 3, 16);
const names = app.blood_alloc(512, 16);
const decode = new TextDecoder('utf-8', { fatal: true });
let handle = app.open_surface(440, 134, 0);
let now = 0n;

function step(kind = 0, mods = 0, a = 0, b = 0) {
  now += 1_000_000n;
  assert.equal(app.step_surface(handle, now, kind, mods, a, b, header, 32), 1);
  let view = new DataView(app.memory.buffer);
  assert.equal(view.getUint32(header, true), 2);
  assert.equal(view.getUint32(header + 44, true), 3);
  const nameLength = view.getUint32(header + 48, true);
  const focus = view.getBigUint64(header + 56, true);
  assert.ok(nameLength <= 512);
  assert.equal(app.read_surface_controls(handle, controls, 3), 3);
  assert.equal(app.read_surface_names(handle, names, 512), nameLength);
  view = new DataView(app.memory.buffer);
  return {
    focus,
    switches: Array.from({ length: 3 }, (_, i) => {
      const p = controls + i * 64;
      const labelAt = view.getUint32(p + 32, true);
      const labelLen = view.getUint32(p + 36, true);
      const flags = view.getUint8(p + 57);
      assert.equal(view.getUint8(p + 56), 9); // accessible switch role
      return {
        id: view.getBigUint64(p, true),
        y: view.getFloat32(p + 20, true),
        label: decode.decode(new Uint8Array(app.memory.buffer, names + labelAt, labelLen)),
        checked: Boolean(flags & 1), disabled: Boolean(flags & 8),
      };
    }),
  };
}

const byName = (frame, label) => frame.switches.find((control) => control.label === label);
const initial = step();
const cleanup = byName(initial, 'Clean up speech');
const aliases = byName(initial, 'Show aliases');
assert.equal(cleanup.checked, true);
assert.equal(aliases.checked, false);
assert.ok(cleanup.y < aliases.y);
assert.equal(step(17, 2, Number(cleanup.id & 0xffffffffn), Number(cleanup.id >> 32n)).focus, cleanup.id);
const reversed = step(7, 0, 'r'.codePointAt(0));
assert.equal(reversed.focus, cleanup.id);
assert.equal(byName(reversed, cleanup.label).id, cleanup.id);
assert.ok(byName(reversed, aliases.label).y < byName(reversed, cleanup.label).y);
const activated = step(7, 0, 32);
assert.equal(byName(activated, cleanup.label).checked, false);
assert.equal(byName(activated, aliases.label).checked, false);
assert.equal(byName(step(7, 0, 'd'.codePointAt(0)), aliases.label).disabled, true);
assert.equal(app.close_surface(handle), 1);
handle = app.open_surface(440, 134, 0);
assert.equal(byName(step(), cleanup.label).checked, true);
assert.equal(app.close_surface(handle), 1);
app.blood_free(names, 512);
app.blood_free(controls, 64 * 3);
app.blood_free(header, 128);
console.log('switches: wire ABI, focus, reorder, keyboard toggle, disabled state, restart');
