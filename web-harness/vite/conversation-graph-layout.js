// Pure ordering and initial tree layout. Live reconciliation keeps the resulting lanes until an explicit reset.
export const rowSpacing = 110;
export const columnSpacing = 210;

// Protocol timestamps are ISO instants with up to nine fractional digits. Keep that precision in every browser.
export function timestampNanoseconds(value) {
  if (typeof value !== "string") return null;
  if (globalThis.Temporal?.Instant) {
    try { return globalThis.Temporal.Instant.from(value).epochNanoseconds; }
    catch { return null; }
  }
  // Bounded fallback for recorded ISO instants, not a calendar/time-zone library. Date parses only whole seconds;
  // the fractional part is handled separately as BigInt, never truncated to milliseconds or converted to Number.
  const match = /^([+-]?\d{4,6}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:\d{2})$/.exec(value);
  if (!match) return null;
  const milliseconds = Date.parse(match[1] + match[3]);
  return Number.isFinite(milliseconds)
    ? BigInt(milliseconds) * 1000000n + BigInt((match[2] ?? "").padEnd(9, "0")) : null;
}

export function chronologicalOrder(nodes) {
  const times = new Map([...nodes].map(([id, node]) => [id, timestampNanoseconds(node.timestamp)]));
  return (a, b) => {
    const left = times.get(a), right = times.get(b);
    if (left !== null && right !== null && left !== right) return left < right ? -1 : 1;
    if ((left === null) !== (right === null)) return left === null ? 1 : -1;
    return a < b ? -1 : a > b ? 1 : 0;
  };
}

// A message has at most one parent. Break only corrupt cycle back-links for layout; keep the real edges visible.
export function messageForest(nodes, compare = chronologicalOrder(nodes)) {
  const ids = [...nodes.values()].filter(node => node.kind !== "session").map(node => node.id).sort(compare);
  const available = new Map(ids.map(id => [id, []]));
  for (const id of ids) {
    const parent = `message:${nodes.get(id).parentId}`;
    if (nodes.get(id).parentId && available.has(parent)) available.get(parent).push(id);
  }
  for (const children of available.values()) children.sort(compare);
  const roots = [], order = [], depths = new Map(), children = new Map(ids.map(id => [id, []]));
  const visit = root => {
    roots.push(root);
    depths.set(root, 0);
    const queue = [root];
    for (let i = 0; i < queue.length; i++) {
      const id = queue[i];
      order.push(id);
      for (const child of available.get(id)) if (!depths.has(child)) {
        depths.set(child, depths.get(id) + 1);
        children.get(id).push(child);
        queue.push(child);
      }
    }
  };
  for (const id of ids) if (!nodes.get(id).parentId || !available.has(`message:${nodes.get(id).parentId}`)) visit(id);
  for (const id of ids) if (!depths.has(id)) visit(id);
  return { roots, children, depths, order };
}

// Tidy, ordered trees: compact the contours at both node rows and elbow rows, not just the sibling node centres.
// This keeps whole sibling branches left-to-right while allowing short, finished forks to reuse deeper columns.
export function planMessagePositions(nodes, compare = chronologicalOrder(nodes)) {
  const { roots, children, depths, order } = messageForest(nodes, compare);
  const contours = new Map(), offsets = new Map(), heights = new Map();
  for (const id of order.toReversed()) {
    let envelope = null, lastOffset = 0, anchor = null, height = -1;
    for (const child of children.get(id)) {
      const next = contours.get(child);
      if (heights.get(child) > height) { anchor = child; height = heights.get(child); }
      let shift = envelope ? lastOffset + 1 : 0;
      if (envelope) {
        const smaller = envelope.rows.size < next.rows.size ? envelope.rows : next.rows;
        for (const row of smaller.keys()) {
          const left = envelope.rows.get(row), right = next.rows.get(row);
          if (left && right) shift = Math.max(shift, left.right + envelope.bias - right.left - next.bias + 1);
        }
      }
      offsets.set(child, shift);
      lastOffset = shift;
      contours.delete(child);
      const shifted = { rows: next.rows, bias: next.bias + shift };
      if (!envelope) { envelope = shifted; continue; }
      // Consume child contours, merging the smaller map into the larger one. A long single-child chain stays linear.
      let target = envelope, source = shifted;
      if (target.rows.size < source.rows.size) [target, source] = [source, target];
      for (const [row, bounds] of source.rows) {
        const left = bounds.left + source.bias - target.bias, right = bounds.right + source.bias - target.bias;
        const existing = target.rows.get(row);
        target.rows.set(row, existing ? { left: Math.min(existing.left, left), right: Math.max(existing.right, right) } : { left, right });
      }
      envelope = target;
    }
    envelope ??= { rows: new Map(), bias: 0 };
    // Keep the longest continuation straight, whether it is the oldest or newest child. Finished forks then reuse
    // adjacent columns instead of pushing a newer active branch one column farther right on every turn.
    const anchorOffset = anchor === null ? 0 : offsets.get(anchor);
    for (const child of children.get(id)) offsets.set(child, offsets.get(child) - anchorOffset);
    envelope.bias -= anchorOffset;
    const row = depths.get(id) * 2;
    envelope.rows.set(row, { left: -envelope.bias, right: -envelope.bias });
    if (children.get(id).length) envelope.rows.set(row + 1, {
      left: Math.min(0, -anchorOffset) - envelope.bias, right: Math.max(0, lastOffset - anchorOffset) - envelope.bias
    });
    contours.set(id, envelope);
    heights.set(id, height + 1);
  }
  const positions = new Map();
  let column = 0;
  for (const root of roots) {
    const contour = contours.get(root);
    let left = 0, right = 0;
    for (const bounds of contour.rows.values()) {
      left = Math.min(left, bounds.left + contour.bias); right = Math.max(right, bounds.right + contour.bias);
    }
    positions.set(root, { x: (column - left) * columnSpacing, y: 0 });
    const queue = [root];
    for (let i = 0; i < queue.length; i++) {
      const parent = queue[i];
      for (const child of children.get(parent)) {
        positions.set(child, { x: positions.get(parent).x + offsets.get(child) * columnSpacing, y: depths.get(child) * rowSpacing });
        queue.push(child);
      }
    }
    column += right - left + 1;
  }
  return positions;
}
