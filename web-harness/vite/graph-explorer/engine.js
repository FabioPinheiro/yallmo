export const ACTION = Object.freeze({
  resize: 0, pan: 1, zoom: 2, activate: 3, mode: 4, reset: 5, focus: 6, toggle: 7, motion: 8, fit: 9, turn: 10, jump: 11,
});
export const STRIDE = 9;
export const SECTION_CAPACITY = 25_000;
export const DELTA_CAPACITY = 512;
// Reserve for an ordinary viewport; grow only to fit a larger draw batch.
export const INITIAL_SHAPE_CAPACITY = 128;
export const INITIAL_LABEL_CAPACITY = 64;
const INSTANCE_BYTES = STRIDE * Float32Array.BYTES_PER_ELEMENT;
const DELTA_STRIDE = 6;
const DELTA_ERRORS = ['invalid delta size', 'invalid section record', 'conflicting section record', 'parent cycle', 'restart required before applying legacy deltas'];
const FIXTURE_CAPACITY = 32;
const EXCHANGE_CAPACITY = 8;
const RECENCY_UNIT = 2 ** 30;
const PROJECTION_ERRORS = ['invalid projection size or restart flag', 'invalid exchange record'];
const isInt32 = (value) => Number.isInteger(value) && value === (value | 0);

// The checked-in Blood module has no imports. Draw views stay inside the
// worker and are only valid until the next frame.
export async function createEngine(bytes, width, height, reducedMotion, initialRecords = []) {
  const { instance: { exports: wasm } } = await WebAssembly.instantiate(bytes);
  wasm.__wasm_call_ctors();
  const allocate = (size) => {
    const pointer = wasm.blood_alloc(size, 16) >>> 0;
    if (!pointer) throw new Error('Blood allocation failed');
    return pointer;
  };
  const scene = allocate(wasm.scene_bytes());
  const plane = (capacity) => ({ capacity, pointer: allocate(capacity * INSTANCE_BYTES) });
  const shapes = plane(INITIAL_SHAPE_CAPACITY);
  const labels = plane(INITIAL_LABEL_CAPACITY);
  function reserve(target, count) {
    if (count <= target.capacity) return;
    wasm.blood_free(target.pointer, target.capacity * INSTANCE_BYTES);
    target.capacity = Math.max(count, target.capacity * 2);
    target.pointer = allocate(target.capacity * INSTANCE_BYTES);
  }
  const status = allocate(7 * 4);
  const delta = allocate(DELTA_CAPACITY * DELTA_STRIDE * 4);
  let projection = 0;
  let projectionCapacity = 0;
  wasm.init(scene, width, height, Number(reducedMotion));

  function apply(records, replace) {
    if (!Array.isArray(records) || records.length > DELTA_CAPACITY) throw new RangeError(DELTA_ERRORS[0]);
    const packed = new Int32Array(wasm.memory.buffer, delta, records.length * DELTA_STRIDE);
    for (let i = 0; i < records.length; i++) {
      const record = records[i];
      if (!record || typeof record !== 'object') throw new RangeError(DELTA_ERRORS[1]);
      const { handle, parent, messages, tip, recency, labelGroup } = record;
      const row = [handle, parent, messages, Number(tip), recency, labelGroup];
      if (typeof tip !== 'boolean' || row.some((value) => !Number.isInteger(value) || value !== (value | 0))) {
        throw new RangeError(DELTA_ERRORS[1]);
      }
      packed.set(row, i * DELTA_STRIDE);
    }
    const result = wasm.apply_delta(scene, delta, packed.length, Number(replace));
    if (result < 0) throw new RangeError(DELTA_ERRORS[-result - 1]);
    return result;
  }
  function project(snapshot, restart = false) {
    const { exchanges, partners, live = false } = snapshot ?? {};
    const capacity = live ? SECTION_CAPACITY : FIXTURE_CAPACITY;
    if (typeof live !== 'boolean' || !Array.isArray(exchanges) || exchanges.length > capacity || typeof restart !== 'boolean') {
      throw new RangeError(PROJECTION_ERRORS[0]);
    }
    if (!(partners instanceof Map)) throw new RangeError(PROJECTION_ERRORS[1]);
    const header = live ? 8 : 4;
    const stride = header + EXCHANGE_CAPACITY * 3;
    const length = exchanges.length * stride;
    const required = Math.max(4, length * 4);
    if (required > projectionCapacity) {
      if (projection) wasm.blood_free(projection, projectionCapacity);
      projectionCapacity = Math.min(capacity * stride * 4, Math.max(required, projectionCapacity * 2));
      projection = allocate(projectionCapacity);
    }
    const packed = new Int32Array(wasm.memory.buffer, projection, length);
    for (let i = 0; i < exchanges.length; i++) {
      const { handle, parent, tip, messages, recency, kind, turn = -1 } = exchanges[i] ?? {};
      if (!isInt32(handle) || !isInt32(parent) || typeof tip !== 'boolean' ||
          !Array.isArray(messages) || messages.length < 1 || messages.length > EXCHANGE_CAPACITY ||
          (live && (!Number.isSafeInteger(recency) || recency < 0 || !isInt32(kind) || !isInt32(turn)))) {
        throw new RangeError(PROJECTION_ERRORS[1]);
      }
      const base = i * stride;
      packed[base] = handle;
      packed[base + 1] = parent;
      packed[base + 2] = Number(tip);
      packed[base + 3] = messages.length;
      if (live) {
        packed[base + 4] = recency % RECENCY_UNIT;
        packed[base + 5] = Math.floor(recency / RECENCY_UNIT);
        packed[base + 6] = kind;
        packed[base + 7] = turn;
      }
      for (let row = 0; row < messages.length; row++) {
        const { id, parent: rawParent } = messages[row] ?? {};
        if (!isInt32(id) || !isInt32(rawParent)) throw new RangeError(PROJECTION_ERRORS[1]);
        const next = messages[row + 1]?.id;
        // Only adjacent, mutually verified partners in the same exchange fold.
        // Standalone pair cards expand as a unit and never fold an inner row.
        const paired = !(live && kind === 1) && row + 1 < messages.length && partners.get(id) === next && partners.get(next) === id;
        const at = base + header + row * 3;
        packed[at] = id;
        packed[at + 1] = rawParent;
        packed[at + 2] = Number(paired);
      }
    }
    const applyProjection = live ? wasm.apply_live_projection : wasm.apply_projection;
    const result = applyProjection(scene, projection, length, Number(restart));
    if (result < 0) throw new RangeError(PROJECTION_ERRORS[-result - 1]);
    return result;
  }
  const draw = (elapsed) => wasm.frame(scene, elapsed,
    shapes.pointer, shapes.capacity * STRIDE, labels.pointer, labels.capacity * STRIDE, status, 7);
  const frameStatus = () => new Float32Array(wasm.memory.buffer, status, 7);
  apply(initialRecords, true);

  return {
    get memoryBytes() { return wasm.memory.buffer.byteLength; },
    // Returns the number of newly admitted sections. Identical replay is a no-op.
    applyDelta(records) { return apply(records, false); },
    // Replaces grouped records, clearing semantic data and viewport state.
    restart(records = []) { return apply(records, true); },
    // Apply a complete snapshot. Returns the count of newly admitted exchange handles.
    project,
    input(action, a = action === ACTION.jump ? NaN : 0, b = 0, c = 0) {
      if (action === ACTION.jump && (!Number.isInteger(a) || a < 0 || a >= SECTION_CAPACITY)) return false;
      return Boolean(wasm.input(scene, action, a, b, c));
    },
    // Consume a lazy card activation after input, or return -1 if none.
    takeLoad() { return wasm.take_load(scene); },
    frame(elapsed) {
      let result = draw(elapsed);
      if (!result) return null;
      if (result === 3) {
        const [shapeCount, labelCount] = frameStatus();
        reserve(shapes, shapeCount);
        reserve(labels, labelCount);
        result = draw(elapsed); // Repaint the same geometry; do not advance easing twice.
        if (result !== 1 && result !== 2) throw new Error('Blood draw batch did not fit reported size');
      }
      const memory = wasm.memory.buffer;
      const [shapeCount, labelCount, zoom, mode, expanded, section, message] = frameStatus();
      return {
        shapes: new Float32Array(memory, shapes.pointer, shapeCount * STRIDE),
        labels: new Float32Array(memory, labels.pointer, labelCount * STRIDE),
        status: { zoom, mode, expanded, section, message },
        more: result === 2,
      };
    },
  };
}
