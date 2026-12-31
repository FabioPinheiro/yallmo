// ABI v2 plane caps apply before any guest copy, UTF-8 decode, DOM reconciliation or paint.
export const FRAME_LIMITS = Object.freeze({
  // Required ABI exports, but this Canvas 2D host cannot paint these GPU planes.
  tris: 0, icons: 0, glyphs: 0, images: 0,
  quads: 1024, runs: 512, strokes: 256, clips: 512, textBytes: 64 * 1024, controls: 256, nameBytes: 64 * 1024, surfaces: 256,
});
export const MAX_FRAME_GEOMETRY = 8192;
export const MAX_FIELD_UNITS = 16 * 1024;
export const MAX_EDIT_UNITS = 16 * 1024;
