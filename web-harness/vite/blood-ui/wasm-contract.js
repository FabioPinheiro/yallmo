export const MAX_WASM_BYTES = 8 * 1024 * 1024;
const MAX_MEMORY_PAGES = 1024; // 64 MiB ceiling on actual memory.grow, including during constructors.
const MAX_TABLE_ITEMS = 8192;

// ui.web Surface ABI v2 as lowered by Blood 0.0.26 (i = i32, I = i64, f = f32).
export const SURFACE_PLANES = [
  'quads', 'tris', 'icons', 'runs', 'glyphs', 'strokes', 'images', 'clips',
  'text', 'controls', 'names', 'surfaces',
];
const required = new Map([
  ['open_surface', 'ffi:I'], ['close_surface', 'I:i'], ['step_surface', 'IIiiiiii:i'],
  ['edit_surface', 'IIIIiiiii:i'], ['blood_alloc', 'ii:i'], ['blood_free', 'ii:'],
  ...SURFACE_PLANES.map(plane => [`read_surface_${plane}`, 'Iii:i']),
]);
const optional = new Map([['__wasm_call_ctors', ':'], ['__blood_last_trap_ptr', ':i']]);
const types = new Map([[0x7f, 'i'], [0x7e, 'I'], [0x7d, 'f'], [0x7c, 'd'], [0x7b, 'v']]);
const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });

function invalid(message) { throw new Error(`Invalid Blood UI Wasm: ${message}`); }

function reader(bytes) {
  let pos = 0;
  const byte = () => {
    if (pos >= bytes.length) invalid('truncated section');
    return bytes[pos++];
  };
  const uint = () => {
    let value = 0;
    for (let shift = 0; shift <= 28; shift += 7) {
      const x = byte();
      if (shift === 28 && x > 15) invalid('malformed unsigned integer');
      value += (x & 127) * 2 ** shift;
      if (x < 128) return value;
    }
  };
  const take = size => {
    if (size > bytes.length - pos) invalid('truncated section');
    const result = bytes.subarray(pos, pos + size);
    pos += size;
    return result;
  };
  const vector = (read, max = 65536) => {
    const n = uint();
    if (n > max || n > bytes.length - pos) invalid('oversized vector');
    return Array.from({ length: n }, read);
  };
  return { byte, uint, take, vector, get pos() { return pos; }, get done() { return pos === bytes.length; } };
}

function leb(n) {
  const result = [];
  while (n > 127) { result.push((n & 127) | 128); n >>>= 7; }
  result.push(n);
  return result;
}

function limits(section, cap, name) {
  const flags = section.byte();
  if (flags !== 0 && flags !== 1) invalid(`unsupported ${name} limits`);
  const min = section.uint();
  const max = flags ? section.uint() : cap;
  if (min > max || max > cap) invalid(`${name} exceeds the runtime limit`);
  return { min, max, bounded: flags === 1 };
}

// Validate layout and the typed exports before executing any code. The engine validates all
// other Wasm semantics at compilation. Only add a maximum to otherwise unbounded limits;
// Blood's freestanding linker emits memory without a maximum by default.
export function boundedSurfaceModule(bytes) {
  if (!(bytes instanceof Uint8Array) || bytes.byteLength < 8 || bytes.byteLength > MAX_WASM_BYTES) {
    invalid('expected a module of at most 8 MiB');
  }
  const module = reader(bytes);
  if ([0, 97, 115, 109, 1, 0, 0, 0].some(b => b !== module.byte())) invalid('unsupported header');
  let signatures = [], functions = [], memory = false, exports = false;
  const seen = new Set(), patches = [];
  while (!module.done) {
    const start = module.pos;
    const id = module.byte();
    const payload = module.take(module.uint());
    if (id === 0) continue; // Custom sections cannot declare resources or run code.
    if (seen.has(id)) invalid('duplicate section');
    seen.add(id);
    const section = reader(payload);
    const replace = body => patches.push([start, module.pos, Uint8Array.of(id, ...leb(body.length), ...body)]);
    switch (id) {
      case 1: {
        const type = () => types.get(section.byte()) ?? invalid('unsupported value type');
        signatures = section.vector(() => {
          if (section.byte() !== 0x60) invalid('expected function types');
          const params = section.vector(type, 1024).join('');
          return `${params}:${section.vector(type, 32).join('')}`;
        });
        break;
      }
      case 2:
        if (section.uint() !== 0) invalid('imports are not allowed');
        break;
      case 3:
        functions = section.vector(section.uint);
        break;
      case 4: {
        const count = section.uint();
        if (count === 0) break;
        if (count !== 1 || section.byte() !== 0x70) invalid('expected at most one funcref table');
        const { min, max, bounded } = limits(section, MAX_TABLE_ITEMS, 'table');
        if (!bounded) replace([1, 0x70, 1, ...leb(min), ...leb(max)]);
        break;
      }
      case 5: {
        if (section.uint() !== 1) invalid('expected one unshared wasm32 memory');
        const { min, max, bounded } = limits(section, MAX_MEMORY_PAGES, 'memory');
        if (!bounded) replace([1, 1, ...leb(min), ...leb(max)]);
        memory = true;
        break;
      }
      case 7: {
        const names = new Set();
        section.vector(() => {
          const length = section.uint();
          if (length > 64) invalid('unexpected export name');
          const name = decoder.decode(section.take(length));
          const kind = section.byte(), index = section.uint();
          if (names.has(name)) invalid('duplicate export');
          names.add(name);
          if (name === 'memory') {
            if (kind !== 2 || index !== 0) invalid('expected exported linear memory');
          } else {
            const signature = required.get(name) ?? optional.get(name);
            if (!signature || kind !== 0 || signatures[functions[index]] !== signature) {
              invalid(`unexpected export or signature: ${name}`);
            }
          }
        }, required.size + optional.size + 1);
        if (!names.has('memory') || [...required.keys()].some(name => !names.has(name))) {
          invalid('missing ui.web surface exports');
        }
        exports = true;
        break;
      }
      case 8:
        invalid('a Wasm start function is not allowed');
        break;
      default:
        continue;
    }
    if (!section.done) invalid('unexpected section data');
  }
  if (!memory || !exports) invalid('missing ui.web surface exports or memory');
  if (!patches.length) return bytes;
  const size = patches.reduce((n, [start, end, patch]) => n + patch.length - (end - start), bytes.length);
  const result = new Uint8Array(size);
  let read = 0, write = 0;
  for (const [start, end, patch] of patches) {
    result.set(bytes.subarray(read, start), write);
    write += start - read;
    result.set(patch, write);
    write += patch.length;
    read = end;
  }
  result.set(bytes.subarray(read), write);
  return result;
}
