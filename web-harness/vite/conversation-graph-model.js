import { chronologicalOrder, messageForest, planMessagePositions, timestampNanoseconds,
  rowSpacing as spacing, columnSpacing as laneWidth } from "./conversation-graph-layout.js";

// Pure, ID-keyed state. Message artifacts accumulate; session pointers are replaceable snapshots.
export const messageKey = id => `message:${id}`;
export const sessionKey = id => `session:${id}`;
export const sessionDisplayName = session => session.title?.trim() || session.rawId || session.id;
const turnClearance = 55;

// The rendered ancestry elbow normally leaves below the parent label, then descends in the child lane.
export function ancestrySegments(source, target, departure = target.y > source.y ? turnClearance : -turnClearance) {
  const turn = source.y + departure;
  return [[source, { x: source.x, y: turn }],
    [{ x: source.x, y: turn }, { x: target.x, y: turn }],
    [{ x: target.x, y: turn }, target]];
}

export function ancestryBends(source, target, departure) {
  // Cytoscape cannot intersect a node with a bend at its own centre. Drop zero-length and
  // redundant straight-line bends, including the duplicate elbows of a vertical edge.
  const path = [source, ...ancestrySegments(source, target, departure).map(segment => segment[1])];
  const points = [];
  for (const point of path) {
    if (points.length && point.x === points.at(-1).x && point.y === points.at(-1).y) continue;
    while (points.length > 1) {
      const a = points.at(-2), b = points.at(-1);
      if ((b.x - a.x) * (point.y - b.y) !== (b.y - a.y) * (point.x - b.x) ||
          (b.x - a.x) * (point.x - b.x) + (b.y - a.y) * (point.y - b.y) < 0) break;
      points.pop();
    }
    points.push(point);
  }
  const bends = points.slice(1, -1);
  if (!bends.length) bends.push({ x: (source.x + target.x) / 2, y: (source.y + target.y) / 2 });
  const dx = target.x - source.x, dy = target.y - source.y;
  const length = Math.hypot(dx, dy) || 1;
  return {
    segmentWeights: bends.map(p => ((p.x - source.x) * dx + (p.y - source.y) * dy) / (length * length)).join(" "),
    segmentDistances: bends.map(p => (dx * (p.y - source.y) - dy * (p.x - source.x)) / length).join(" ")
  };
}

const overlaps = (a, b, c, d) => Math.max(Math.min(a, b), Math.min(c, d)) < Math.min(Math.max(a, b), Math.max(c, d));
const hitsNode = ([a, b], point) => a.x === b.x
  ? Math.abs(a.x - point.x) < 90 && overlaps(a.y, b.y, point.y - 42, point.y + 42)
  : Math.abs(a.y - point.y) < 42 && overlaps(a.x, b.x, point.x - 90, point.x + 90);


export class ConversationGraphModel {
  constructor() {
    this.messages = new Map();
    this.sessions = new Map();
    this.positions = new Map();
    this.nodes = new Map();
    this.edges = new Map();
    this.routes = new Map();
  }

  replaceInventory(messages, sessions) {
    const retained = new Set(messages.map(message => message.id));
    for (const id of this.messages.keys()) if (!retained.has(id)) this.messages.delete(id);
    const snapshot = this.reconcile(messages, sessions);
    for (const id of this.positions.keys()) if (!snapshot.nodes.has(id)) this.positions.delete(id);
    for (const id of this.routes.keys()) if (!snapshot.edges.has(id)) this.routes.delete(id);
    return snapshot;
  }

  reconcile(messages, sessions) {
    for (const message of messages) this.messages.set(message.id, message);
    this.sessions = new Map(sessions.map(session => {
      const previous = this.sessions.get(session.id);
      // An unreadable session is not an empty session. Keep the last known pointer, marked stale.
      return [session.id, session.error && previous ? { ...previous, error: session.error } : session];
    }));
    const nodes = new Map();
    const edges = new Map();
    const missing = id => {
      const key = messageKey(id);
      if (!nodes.has(key)) nodes.set(key, { id: key, rawId: id, kind: "missing", label: `Missing · ${id.slice(0, 16)}` });
    };
    for (const message of this.messages.values()) {
      const id = messageKey(message.id);
      nodes.set(id, { ...message, id, rawId: message.id, kind: "message", label: `${message.role} · ${message.id.slice(-10)}` });
    }
    for (const message of this.messages.values()) {
      if (message.parentId) {
        if (!this.messages.has(message.parentId)) missing(message.parentId);
        const id = `parent:${message.id}`;
        edges.set(id, { id, source: messageKey(message.parentId), target: messageKey(message.id), kind: "ancestry" });
      }
    }
    for (const session of this.sessions.values()) {
      const id = sessionKey(session.id);
      nodes.set(id, { ...session, id, rawId: session.id, kind: "session", label: sessionDisplayName(session) + (session.error ? " (unreadable)" : "") });
      if (session.head) {
        if (!this.messages.has(session.head)) missing(session.head);
        const edgeId = `head:${session.id}`;
        edges.set(edgeId, { id: edgeId, source: id, target: messageKey(session.head), kind: "head" });
      }
    }
    this.layout(nodes, edges);
    for (const edge of edges.values()) {
      const parent = nodes.get(edge.source), child = nodes.get(edge.target);
      const pt = timestampNanoseconds(parent.timestamp), ct = timestampNanoseconds(child.timestamp);
      if (edge.kind === "ancestry") {
        const route = this.routes.get(edge.id);
        Object.assign(edge, ancestryBends(this.positions.get(edge.source), this.positions.get(edge.target), route.departure));
        edge.layoutWarning = route.fallback;
      }
      edge.anomaly = edge.kind === "ancestry" && ((pt !== null && ct !== null && ct < pt) ||
        this.positions.get(edge.source).y >= this.positions.get(edge.target).y);
    }
    this.nodes = nodes;
    this.edges = edges;
    return { nodes, edges, positions: this.positions };
  }

  layout(nodes, edges) {
    // Allocate each previously unseen conversation as a whole, side by side on the same top row.
    // Otherwise an early fork can steal another root's column before that root's children are placed.
    const neighbors = new Map([...nodes.keys()].sort().map(id => [id, []]));
    for (const edge of edges.values()) {
      neighbors.get(edge.source).push(edge.target);
      neighbors.get(edge.target).push(edge.source);
    }
    const compare = chronologicalOrder(nodes);
    const remaining = new Set(neighbors.keys()), groups = [];
    while (remaining.size) {
      const first = remaining.values().next().value, pending = [first], members = new Set([first]);
      remaining.delete(first);
      for (let i = 0; i < pending.length; i++) for (const next of neighbors.get(pending[i])) {
        if (remaining.delete(next)) { members.add(next); pending.push(next); }
      }
      const groupNodes = new Map([...members].map(id => [id, nodes.get(id)]));
      const roots = messageForest(groupNodes, compare).roots;
      // A component is ordered by its root, never by its lowest descendant ID or latest activity/session head.
      groups.push({ members, nodes: groupNodes, key: roots[0] ?? first, hasMessages: roots.length > 0 });
    }
    groups.sort((a, b) => Number(b.hasMessages) - Number(a.hasMessages) || compare(a.key, b.key));
    let right = -laneWidth;
    for (const id of nodes.keys()) if (this.positions.has(id)) right = Math.max(right, this.positions.get(id).x);
    for (const group of groups) {
      const { members } = group;
      if ([...members].some(id => this.positions.has(id) && (!group.hasMessages || nodes.get(id).kind !== "session"))) continue;
      const planned = planMessagePositions(group.nodes, compare);
      if (!planned.size) {
        // Empty sessions have no creation timestamp or ancestry; keep them separate from message tree ordering.
        this.layoutGroup(group.nodes, new Map());
        for (const id of members) planned.set(id, this.positions.get(id));
      }
      let left = Infinity, extent = -Infinity;
      for (const point of planned.values()) { left = Math.min(left, point.x); extent = Math.max(extent, point.x); }
      const shift = right + laneWidth - left;
      for (const [id, point] of planned) this.positions.set(id, { x: point.x + shift, y: point.y });
      right = extent + shift;
    }
    this.layoutGroup(nodes, edges);
  }

  layoutGroup(nodes, edges) {
    const children = new Map();
    for (const node of nodes.values()) {
      if (node.kind === "message" && node.parentId) {
        const parent = messageKey(node.parentId);
        if (!children.has(parent)) children.set(parent, []);
        children.get(parent).push(node.id);
      }
    }
    // Topology, not clocks, determines vertical order. Walk iteratively so missing ancestors,
    // deep histories and corrupt cycles cannot overflow the stack or reverse valid parent links.
    const compare = chronologicalOrder(nodes);
    const ids = [...nodes.values()].filter(node => node.kind !== "session").map(node => node.id).sort(compare);
    const rows = new Map(), depths = new Map();
    const visit = root => {
      const queue = [root], members = [];
      depths.set(root, 0);
      for (let i = 0; i < queue.length; i++) {
        const id = queue[i];
        members.push(id);
        for (const child of (children.get(id) ?? []).toSorted(compare)) if (!depths.has(child)) {
          depths.set(child, depths.get(id) + 1);
          queue.push(child);
        }
      }
      // A late ancestor may extend above an existing tree without moving its descendants.
      // If two previously separate fragments join, repair their ranks instead of accepting an upward edge.
      let base = Infinity;
      for (const id of members) if (this.positions.has(id)) {
        base = Math.min(base, this.positions.get(id).y - depths.get(id) * spacing);
      }
      if (!Number.isFinite(base)) base = 0;
      for (const id of members) rows.set(id, base + depths.get(id) * spacing);
    };
    for (const id of ids) if (!nodes.get(id).parentId && !depths.has(id)) visit(id);
    for (const id of ids) if (!depths.has(id)) visit(id); // Cycles remain visible and explicitly anomalous.
    const preferredPositions = new Map(this.positions);
    for (const id of ids) if (this.positions.has(id) && this.positions.get(id).y !== rows.get(id)) this.positions.delete(id);
    const pending = ids.filter(id => !this.positions.has(id)).map(id => nodes.get(id))
      .sort((a, b) => depths.get(a.id) - depths.get(b.id) || compare(a.id, b.id));
    const placed = new Map([...nodes.values()].filter(n => n.kind !== "session" && this.positions.has(n.id))
      .map(n => [n.id, this.positions.get(n.id)]));
    const reserved = [];
    const clearRoute = (edge, segments, occupied, routes) =>
      ![...occupied].some(([id, p]) => id !== edge.source && id !== edge.target && segments.some(segment => hitsNode(segment, p))) &&
      !routes.some(old => segments.some(([a, b], i) => a.x === b.x && a.y !== b.y &&
        old.segments.some(([c, d], j) => !(edge.source === old.source && i === 0 && j === 0) && c.x === d.x && c.y !== d.y && a.x === c.x && overlaps(a.y, b.y, c.y, d.y))));
    const routeEdge = (edge, occupied, routes, fallback = false) => {
      const source = occupied.get(edge.source), target = occupied.get(edge.target);
      const normal = target.y > source.y ? turnClearance : -turnClearance;
      for (const departure of [normal, 0]) {
        const segments = ancestrySegments(source, target, departure);
        if (clearRoute(edge, segments, occupied, routes)) return { ...edge, departure, segments, fallback: false };
      }
      return fallback ? { ...edge, departure: normal, segments: ancestrySegments(source, target, normal), fallback: true } : null;
    };
    for (const edge of edges.values()) if (edge.kind === "ancestry" && placed.has(edge.source) && placed.has(edge.target)) {
      const saved = this.routes.get(edge.id);
      const segments = saved && ancestrySegments(placed.get(edge.source), placed.get(edge.target), saved.departure);
      const route = saved && clearRoute(edge, segments, placed, reserved)
        ? { ...edge, ...saved, segments, fallback: false } : routeEdge(edge, placed, reserved, true);
      reserved.push(route);
      this.routes.set(edge.id, { departure: route.departure, fallback: route.fallback });
    }
    // Iterative traversal: no stack/depth limit. A late missing ancestor sits above its fixed children.
    while (pending.length) {
      let index = pending.findIndex(n => !n.parentId || placed.has(messageKey(n.parentId)));
      if (index < 0) index = 0; // Corrupt cycles remain visible, with anomalous edges.
      const [node] = pending.splice(index, 1);
      const parentId = node.parentId ? messageKey(node.parentId) : null;
      const parent = placed.get(parentId);
      const fixedChildren = (children.get(node.id) ?? []).filter(id => placed.has(id)).sort(compare);
      const y = rows.get(node.id);
      let preferred = parent?.x ?? preferredPositions.get(node.id)?.x ?? placed.get(fixedChildren[0])?.x ?? 0;
      if (parent && !preferredPositions.has(node.id) && !fixedChildren.length) {
        // Append after already displayed siblings, even for an older late arrival. Reorganize applies historical order.
        for (const sibling of children.get(parentId)) if (placed.has(sibling)) {
          preferred = Math.max(preferred, placed.get(sibling).x + laneWidth);
        }
      }
      const directions = parent && !fixedChildren.length ? [1] : [-1, 1];
      const connected = [...(parent ? [edges.get(`parent:${node.rawId}`)] : []),
        ...fixedChildren.map(id => edges.get(`parent:${nodes.get(id).rawId}`))];
      let position, chosenRoutes;
      const outer = Math.max(0, ...[...placed.values()].map(p => Math.abs(p.x))) + laneWidth;
      const limit = Math.ceil((outer + Math.abs(preferred)) / laneWidth);
      for (let distance = 0; !position && distance <= limit; distance++) {
        for (const direction of distance ? directions : [0]) {
          const candidate = { x: preferred + distance * direction * laneWidth, y };
          if ([...placed.values()].some(p => Math.abs(p.x - candidate.x) < 150 && Math.abs(p.y - y) < 80)) continue;
          // A column is occupied only over an edge's actual vertical lifetime, not forever.
          if (reserved.some(edge => edge.source !== node.id && edge.target !== node.id && edge.segments.some(segment => hitsNode(segment, candidate)))) continue;
          const occupied = new Map(placed).set(node.id, candidate), routes = [];
          for (const edge of connected) {
            const route = routeEdge(edge, occupied, [...reserved, ...routes]);
            if (!route) break;
            routes.push(route);
          }
          if (routes.length !== connected.length) continue;
          position = candidate;
          chosenRoutes = routes;
          break;
        }
      }
      // Finite escape for dense/fixed constraints: nodes never collide; routing may have a crossing.
      if (!position) {
        position = { x: parent ? outer : -outer, y };
        const occupied = new Map(placed).set(node.id, position);
        chosenRoutes = [];
        for (const edge of connected) chosenRoutes.push(routeEdge(edge, occupied, [...reserved, ...chosenRoutes], true));
      }
      this.positions.set(node.id, position);
      placed.set(node.id, position);
      for (const route of chosenRoutes) {
        reserved.push(route);
        this.routes.set(route.id, { departure: route.departure, fallback: route.fallback });
      }
    }
    for (const edge of edges.values()) if (edge.kind === "ancestry" && !this.routes.has(edge.id)) {
      const route = routeEdge(edge, placed, reserved, true);
      reserved.push(route);
      this.routes.set(edge.id, { departure: route.departure, fallback: route.fallback });
    }
    // Session pointers sit below their heads in compact, collision-free slots; messages never move for them.
    const occupied = [...nodes.values()].filter(node => node.kind !== "session").map(node => this.positions.get(node.id));
    const sessions = [...nodes.values()].filter(node => node.kind === "session").sort((a, b) => a.id.localeCompare(b.id));
    for (const node of sessions) {
      const head = node.head ? this.positions.get(messageKey(node.head)) : null;
      const clear = candidate => !occupied.some(p => Math.abs(p.x - candidate.x) < 150 && Math.abs(p.y - candidate.y) < 80) &&
        !reserved.some(edge => edge.segments.some(segment => hitsNode(segment, candidate)));
      const previous = this.positions.get(node.id);
      const sameHead = !this.nodes.has(node.id) || this.nodes.get(node.id).head === node.head;
      let position = previous && sameHead && clear(previous) ? previous : null;
      for (let row = 0; !position; row++) {
        for (const column of [0, 1, -1, 2, -2]) {
          const candidate = { x: (head?.x ?? 0) + column * 160, y: (head ? head.y + spacing : 0) + row * spacing };
          if (clear(candidate)) {
            position = candidate;
            break;
          }
        }
      }
      this.positions.set(node.id, position);
      occupied.push(position);
    }
  }

  // Explicit chronological lane reset. Roots stay on the top row; sibling subtrees retain oldest-to-newest order.
  // Late historical arrivals are reordered here, not during ordinary live appends.
  reorganize() {
    this.positions = new Map();
    this.routes = new Map();
    return this.reconcile([], [...this.sessions.values()]);
  }

  // null means ALL; an empty author set matches nothing (e.g. ME before identity is available).
  // Match exact authors on whole connected conversations, regardless of message role.
  visible(mode, anchor, authors = null) {
    const visible = this.branchVisibility(mode, anchor);
    if (authors === null) return visible;
    const neighbors = new Map([...this.nodes.keys()].map(id => [id, []]));
    for (const edge of this.edges.values()) {
      neighbors.get(edge.source).push(edge.target);
      neighbors.get(edge.target).push(edge.source);
    }
    const involved = new Set([...this.nodes.values()]
      .filter(node => node.kind === "message" && authors.has(node.author)).map(node => node.id));
    const pending = [...involved];
    for (let i = 0; i < pending.length; i++) for (const id of neighbors.get(pending[i])) {
      if (!involved.has(id)) { involved.add(id); pending.push(id); }
    }
    return new Set([...visible].filter(id => involved.has(id)));
  }

  // Current = ancestry plus all descendants. Siblings retains alternatives at every ancestral split.
  branchVisibility(mode, anchor) {
    if (mode === "all" || !anchor || !this.nodes.has(anchor)) return new Set(this.nodes.keys());
    const selected = this.nodes.get(anchor);
    const head = selected.kind === "session" ? (selected.head ? messageKey(selected.head) : null) : anchor;
    const path = new Set();
    let id = head;
    while (id && this.nodes.has(id) && !path.has(id)) {
      path.add(id);
      const parent = this.nodes.get(id)?.parentId;
      id = parent ? messageKey(parent) : null;
    }
    const visible = new Set(path);
    const children = new Map();
    for (const node of this.nodes.values()) if (node.kind === "message" && node.parentId) {
      const parent = messageKey(node.parentId);
      if (!children.has(parent)) children.set(parent, []);
      children.get(parent).push(node.id);
    }
    // Traverse from every ancestor so a newer fork never hides alternatives from an earlier one.
    const pending = mode === "siblings" ? [...path] : head ? [head] : [];
    const visited = new Set();
    while (pending.length) {
      const key = pending.pop();
      if (visited.has(key)) continue;
      visited.add(key);
      visible.add(key);
      pending.push(...children.get(key) ?? []);
    }
    for (const session of this.sessions.values()) {
      if ((session.head && visible.has(messageKey(session.head))) || sessionKey(session.id) === anchor) visible.add(sessionKey(session.id));
    }
    return visible;
  }

  history(sessionId) {
    const path = new Set();
    let id = this.sessions.get(sessionId)?.head;
    while (id && !path.has(messageKey(id))) {
      path.add(messageKey(id));
      id = this.messages.get(id)?.parentId;
    }
    return path;
  }

  search(query) {
    const text = query.trim().toLocaleLowerCase();
    return [...this.nodes.values()].filter(node => !text ||
      [node.rawId, node.author, node.role, node.label].some(value => value?.toLocaleLowerCase().includes(text)));
  }
}

