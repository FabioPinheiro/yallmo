import { STRIDE } from './engine.js';

export const ATLAS = Object.freeze({ columns: 4, rows: 47, width: 480, height: 42 });

const LABELS_PER_HANDLE = 6;
const TURN_TITLE_PART = 5;
const TURN_SUMMARY_PART = 6;
const TURN_SUMMARY_BASE = 150_000;

function boundText(text, max) {
  return text.length > max ? `${text.slice(0, max - 1)}…` : text;
}

function roleText(role) {
  switch (role) {
    case 'reasoning': return 'Thinking';
    case 'tool_call': return 'Tool call';
    case 'tool_result': return 'Tool result';
    default: return boundText(role, 20);
  }
}

export function liveTitleText({ title, role, agentId, toolName }) {
  return title == null ? `${roleText(role)} · ${boundText(toolName || agentId, 48)}` : boundText(title, 71);
}

export function liveMessageText({ id, role, agentId, toolName }) {
  const displayId = /^sha256:[0-9a-f]{64}$/.test(id) ? id.slice('sha256:'.length) : id;
  return `${roleText(role)} · ${boundText(displayId, 12)} · ${boundText(toolName || agentId, 32)}`;
}

function liveSummaryText({ summary, timestamp }) {
  return summary == null
    ? `${new Date(timestamp).toISOString().slice(0, -5).replace('T', ' ')} UTC`
    : boundText(summary, 71);
}

const FOLDED_COUNT = ' · 2 messages';
const formatters = [liveTitleText, liveSummaryText, liveMessageText,
  ({ toolName }) => `▶ ${boundText(toolName, 48)}${FOLDED_COUNT}`,
  (header) => `▼ ${liveMessageText(header)}`,
  ({ turnTitle }) => turnTitle == null ? undefined : boundText(turnTitle, 71),
  ({ turnSummary }) => turnSummary == null ? undefined : boundText(turnSummary, 71)];
const fonts = ['650 16px system-ui, sans-serif', '600 11px ui-monospace, monospace', '500 14px system-ui, sans-serif'];

function fitText(ctx, text, width, suffix = '') {
  if (ctx.measureText(text).width <= width) return text;
  text = text.slice(0, text.length - suffix.length);
  do {
    text = text.slice(0, -1).trimEnd();
  } while (text.length && ctx.measureText(`${text}…${suffix}`).width > width);
  return `${text}…${suffix}`;
}

export function createLabelAtlas(headers, loadCaption = () => undefined) {
  const canvas = new OffscreenCanvas(ATLAS.columns * ATLAS.width, ATLAS.rows * ATLAS.height);
  const ctx = canvas.getContext('2d');
  if (!ctx) throw new Error('Worker text atlas is unavailable');
  ctx.scale(2, 2);
  ctx.textBaseline = 'middle';
  ctx.fillStyle = '#fff';

  const tiles = Array.from({ length: ATLAS.columns * ATLAS.rows }, (_, slot) => ({
    x: (slot % ATLAS.columns) * ATLAS.width,
    y: Math.floor(slot / ATLAS.columns) * ATLAS.height,
    revision: 0,
  }));
  const slots = new Map();
  const remapped = new Float32Array(tiles.length * STRIDE);

  function paint(slot, text, part) {
    const tile = tiles[slot];
    ctx.clearRect(tile.x / 2, tile.y / 2, ATLAS.width / 2, ATLAS.height / 2);
    const style = part === TURN_TITLE_PART ? 0 : part === TURN_SUMMARY_PART ? 1 : part;
    ctx.font = fonts[Math.min(style, 2)];
    const fitted = fitText(ctx, text, style < 2 ? 211 : 238, part === 3 ? FOLDED_COUNT : '');
    ctx.fillText(fitted, tile.x / 2, (tile.y + ATLAS.height / 2) / 2);
    tile.text = text;
    tile.part = part;
    tile.revision++;
  }

  return {
    canvas,
    tiles,
    // Consume each group synchronously: later groups may reuse its tiles and instance buffer.
    forEachBatch(labels, consume) {
      for (let start = 0; start < labels.length; start += remapped.length) {
        const end = Math.min(start + remapped.length, labels.length);
        // Refresh resident labels in this group before evicting any tiles for misses.
        for (let i = start; i < end; i += STRIDE) {
          const id = labels[i + STRIDE - 1];
          const slot = slots.get(id);
          if (slot !== undefined) {
            slots.delete(id);
            slots.set(id, slot);
          }
        }
        let written = 0;
        for (let i = start; i < end; i += STRIDE) {
          const id = labels[i + STRIDE - 1];
          const turnSummary = id >= TURN_SUMMARY_BASE;
          const part = turnSummary ? TURN_SUMMARY_PART : id % LABELS_PER_HANDLE;
          const handle = turnSummary ? id - TURN_SUMMARY_BASE : Math.floor(id / LABELS_PER_HANDLE);
          const header = headers[handle];
          if (!header || !formatters[part] || (part >= 2 && header.id == null)) continue;
          const text = (part === 1 ? loadCaption(handle) : undefined) ?? formatters[part](header);
          if (text == null) continue;
          let slot = slots.get(id);
          if (slot === undefined) {
            slot = slots.size;
            if (slot === tiles.length) {
              const [oldId, oldSlot] = slots.entries().next().value;
              slots.delete(oldId);
              slot = oldSlot;
            }
            slots.set(id, slot);
          }
          if (tiles[slot].text !== text || tiles[slot].part !== part) paint(slot, text, part);
          for (let j = 0; j < STRIDE - 1; j++) remapped[written + j] = labels[i + j];
          remapped[written + STRIDE - 1] = slot;
          written += STRIDE;
        }
        if (written) consume(remapped.subarray(0, written));
      }
    },
  };
}
