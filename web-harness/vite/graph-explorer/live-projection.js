import { liveTitleText } from './labels.js';

const CAPACITY = 25_000;
const MAX_ROWS = 8;
const BRANCH_PAGE_SIZE = 16;
const messageKey = (id) => `message:${id}`;
const nonblank = (text) => typeof text === 'string' && text.trim() !== '';

function addChild(parent, child) {
  child.parent = parent;
  parent.children.push(child);
}

function makeGraph(records, pagePointers, livePointers) {
  const nodes = new Map();
  const roots = [];
  let hasUnknownParents = false;
  function virtual(key, kind, title, summary, load) {
    const node = { key, kind, label: { title, summary }, load, children: [] };
    nodes.set(key, node);
    return node;
  }
  for (const [id, record] of records) {
    const key = messageKey(id);
    nodes.set(key, { key, record, children: [], childChoices: [], attachments: [], tip: record.moreSessions === true });
  }
  for (const [id, record] of records) {
    const node = nodes.get(messageKey(id));
    const { parentId } = record.header;
    if (parentId === null) {
      roots.push(node);
    } else {
      const key = messageKey(parentId);
      let parent = nodes.get(key);
      if (!parent) {
        parent = virtual(key, 4, 'Load older messages', 'Earlier messages are not loaded', { kind: 'head', id: parentId });
        roots.push(parent);
        hasUnknownParents = true;
      }
      addChild(parent, node);
    }
  }
  for (const [id, record] of records) {
    const node = nodes.get(messageKey(id));
    if (node.children.length < record.childCount) {
      const missing = record.childCount - node.children.length;
      const branch = virtual(`branches:${id}`, 4, 'Load branches', `${missing} unloaded ${missing === 1 ? 'branch' : 'branches'}`,
        { kind: 'parent', id });
      branch.parent = node;
      node.attachments.push(branch);
    }
  }
  function attachSession({ id, head, title }) {
    if (head === null || !records.has(head)) return;
    const node = nodes.get(messageKey(head));
    const summary = `Session ID: ${id}${node.record.moreSessions ? ' · More sessions' : ''}`;
    const pointer = virtual(`session:${id}`, 3, nonblank(title) ? title : 'Session', summary);
    pointer.parent = node;
    node.attachments.push(pointer);
    node.tip = true;
  }
  for (const pointer of pagePointers.values()) {
    if (!livePointers.has(pointer.id)) attachSession(pointer);
  }
  for (const pointer of livePointers.values()) attachSession(pointer);
  return { nodes, roots, hasUnknownParents };
}

function project(graph, handles, navigationById) {
  const exchanges = [];
  const partners = new Map();
  const turns = [];
  const real = [...graph.nodes.values()].filter((node) => node.record);
  const callCounts = new Map();
  for (const { record: { header } } of real) {
    if (header.role === 'tool_call' && nonblank(header.toolCallId)) {
      callCounts.set(header.toolCallId, (callCounts.get(header.toolCallId) ?? 0) + 1);
    }
  }
  // Ordered ranks preserve nanosecond and ID ordering without packing epoch nanos into a Number.
  real.sort(({ record: a }, { record: b }) => a.millis - b.millis ||
    (a.submillis < b.submillis ? -1 : a.submillis > b.submillis ? 1 : 0) ||
    (a.header.id < b.header.id ? -1 : a.header.id > b.header.id ? 1 : 0));
  real.forEach((node, i) => {
    node.recency = i + 1;
    if (!node.parent?.record) return;
    const { id, role, agentId, toolName } = node.record.header;
    const shortId = id.replace(/^sha256:/, '').slice(0, 12);
    node.parent.childChoices.push({ id, label: `${liveTitleText({ role, agentId, toolName })} · ${shortId}` });
  });

  function recordNavigation(node) {
    const { id, parentId } = node.record.header;
    // Real rows are emitted parent-first, including the rows within a grouped section.
    const parent = navigationById.get(parentId);
    const loaded = node.childChoices.length;
    navigationById.set(id, { id, parentId, parentLoaded: parent !== undefined,
      forkId: parent?.total > 1 ? parentId : parent?.forkId ?? null,
      children: node.childChoices, total: Math.max(loaded, node.record.childCount ?? 0), loaded });
  }
  function linearChild(node) {
    if (node.record.childCount === 1 && node.children.length === 1 && !node.tip) return node.children[0];
  }
  function isPair(call, result) {
    const a = call.record.header;
    const b = result?.record.header;
    return a.role === 'tool_call' && b?.role === 'tool_result' && result.record.pairedWithParent === true &&
      nonblank(a.toolName) && a.toolName === b.toolName && a.toolCallId === b.toolCallId && callCounts.get(a.toolCallId) === 1;
  }
  const handleOf = (node) => node ? handles.get(node.key) : -1;
  let projectedReal = 0;
  function emit(rows, kind, pairs = 0) {
    const first = rows[0];
    const last = rows.at(-1);
    const section = { handle: handleOf(last), parent: handleOf(first.parent), tip: last.tip === true,
      recency: Math.max(...rows.map((node) => node.recency ?? 0)), kind,
      messages: rows.map((node) => ({ id: handleOf(node), parent: handleOf(node.parent) })) };
    exchanges.push(section);
    if (last.record) {
      projectedReal += rows.length;
      for (const node of rows) recordNavigation(node);
      recordTurn(section, first, last, pairs);
      for (const attachment of last.attachments) emit([attachment], attachment.kind);
    }
  }
  function recordTurn(section, first, last, pairs) {
    const { role } = first.record.header;
    if (role === 'user') {
      last.turnEvidence = { leader: section, user: first, messages: section.messages.length, tools: 0 };
      return;
    }
    if (!pairs && role !== 'assistant' && role !== 'reasoning') return;
    // Sections are emitted parent-first. Only carry evidence across a verified raw edge.
    const turn = first.parent?.turnEvidence;
    if (!turn || linearChild(first.parent) !== first) return;
    if (turn.leader.turn === undefined) {
      turns.push(turn);
      turn.leader.turn = turn.leader.handle;
    }
    section.turn = turn.leader.handle;
    turn.messages += section.messages.length;
    turn.tools += pairs;
    last.turnEvidence = turn;
  }
  function emitActivity(units) {
    // Pack from the terminal end so loading older history doesn't shift existing cuts.
    const chunks = [];
    for (let end = units.length; end > 0;) {
      let start = end;
      let size = 0;
      while (start && size + units[start - 1].length <= MAX_ROWS) size += units[--start].length;
      chunks.push(units.slice(start, end));
      end = start;
    }
    for (let i = chunks.length - 1; i >= 0; i--) {
      const chunk = chunks[i];
      const rows = chunk.flat();
      const last = rows.at(-1);
      let kind = 0;
      let pairs = 0;
      if (chunk.length === 1 && rows.length === 2) {
        kind = 1;
        pairs = 1;
        last.label = { title: `Tool exchange · ${rows[0].record.header.toolName}`, summary: 'Tool call and result' };
      } else if (rows.length >= 2) {
        kind = 2;
        for (const unit of chunk) {
          if (unit.length !== 2) continue;
          const [call, result] = unit.map(handleOf);
          partners.set(call, result);
          partners.set(result, call);
          pairs++;
        }
        const reasoning = rows.length - pairs * 2;
        last.label = {
          title: 'Agent activity',
          summary: `${reasoning} ${reasoning === 1 ? 'thought' : 'thoughts'} · ${pairs} tool ${pairs === 1 ? 'pair' : 'pairs'}`,
        };
      }
      emit(rows, kind, pairs);
    }
  }

  const pending = [...graph.roots];
  for (let i = 0; i < pending.length; i++) {
    let node = pending[i];
    if (!node.record) {
      emit([node], node.kind);
      for (const child of node.children) pending.push(child);
      continue;
    }
    let units = [];
    while (node) {
      let next = linearChild(node);
      if (isPair(node, next)) {
        units.push([node, next]);
        node = next;
        next = linearChild(node);
      } else if (node.record.header.role === 'reasoning') {
        units.push([node]);
      } else {
        emitActivity(units);
        units = [];
        emit([node], 0);
      }
      if (!next) for (const child of node.children) pending.push(child);
      node = next;
    }
    emitActivity(units);
  }
  if (projectedReal !== real.length) throw new RangeError('Cyclic live graph ancestry');
  for (const { user, messages, tools } of turns) {
    const shortId = user.record.header.id.replace(/^sha256:/, '').slice(0, 12);
    user.label = {
      turnTitle: `Exchange · ${shortId}`,
      turnSummary: `${messages} messages · ${tools} ${tools === 1 ? 'tool' : 'tools'}`,
    };
  }
  return { live: true, exchanges, partners };
}

export function createLiveProjection() {
  const labels = [];
  const raw = [];
  const loads = [];
  let records = new Map();
  let pagePointers = new Map();
  let livePointers = new Map();
  let handles = new Map();
  let navigationById = new Map();
  let nextHandle = 0;
  let hasUnknownParents = false;
  let snapshot = { live: true, exchanges: [], partners: new Map() };

  function append(headers, sessions = []) {
    const nextRecords = new Map(records);
    const updatedPages = new Map();
    for (const header of headers) {
      const { id, timestamp, childCount, moreSessions, pairedWithParent } = header;
      const millis = Date.parse(timestamp);
      if (!Number.isFinite(millis)) throw new TypeError('Invalid live graph timestamp');
      const submillis = timestamp.match(/\.\d{3}(\d+)/)?.[1].replace(/0+$/, '') ?? '';
      const previous = nextRecords.get(id);
      nextRecords.set(id, { header, millis, submillis,
        childCount: childCount ?? previous?.childCount,
        moreSessions: moreSessions ?? (header.sessions ? false : previous?.moreSessions),
        pairedWithParent: pairedWithParent ?? previous?.pairedWithParent });
      if (nextRecords.size > CAPACITY) return false;
      if (header.sessions) {
        updatedPages.delete(id);
        updatedPages.set(id, new Map(header.sessions.map((pointer) => [pointer.id, { ...pointer, head: id }])));
      }
    }
    const nextPagePointers = new Map(pagePointers);
    for (const [id, pointer] of pagePointers) {
      const page = updatedPages.get(pointer.head);
      if (page && !nextRecords.get(pointer.head).moreSessions && !page.has(id)) nextPagePointers.delete(id);
    }
    for (const page of updatedPages.values()) {
      for (const [id, pointer] of page) nextPagePointers.set(id, pointer);
    }
    const nextLivePointers = new Map(livePointers);
    for (const pointer of sessions) nextLivePointers.set(pointer.id, { ...pointer });
    const graph = makeGraph(nextRecords, nextPagePointers, nextLivePointers);
    if (graph.nodes.size > CAPACITY) return false;

    const nextHandles = new Map();
    const used = new Uint8Array(CAPACITY);
    for (const key of graph.nodes.keys()) {
      const handle = handles.get(key);
      if (handle !== undefined) {
        nextHandles.set(key, handle);
        used[handle] = 1;
      }
    }
    let highWater = nextHandle;
    let free = 0;
    for (const key of graph.nodes.keys()) {
      if (nextHandles.has(key)) continue;
      while (highWater === CAPACITY && used[free]) free++;
      const handle = highWater < CAPACITY ? highWater++ : free++;
      nextHandles.set(key, handle);
      used[handle] = 1;
    }
    const nextNavigation = new Map();
    const nextSnapshot = project(graph, nextHandles, nextNavigation);

    for (const [key, handle] of handles) {
      if (!nextHandles.has(key)) {
        delete labels[handle];
        delete raw[handle];
        delete loads[handle];
      }
    }
    for (const [key, node] of graph.nodes) {
      const handle = nextHandles.get(key);
      if (node.record) raw[handle] = node.record.header;
      else delete raw[handle];
      if (node.load) loads[handle] = node.load;
      else delete loads[handle];
      labels[handle] = { ...raw[handle], ...node.label };
    }
    records = nextRecords;
    pagePointers = nextPagePointers;
    livePointers = nextLivePointers;
    handles = nextHandles;
    navigationById = nextNavigation;
    nextHandle = highWater;
    hasUnknownParents = graph.hasUnknownParents;
    snapshot = nextSnapshot;
    return true;
  }

  function handleForId(id) {
    return records.has(id) ? handles.get(messageKey(id)) : undefined;
  }

  function navigationFor(id, offset = 0) {
    const navigation = navigationById.get(id);
    if (!navigation) return null;
    const lastPage = Math.floor(Math.max(0, navigation.loaded - 1) / BRANCH_PAGE_SIZE) * BRANCH_PAGE_SIZE;
    offset = Math.max(0, Math.min(lastPage, offset));
    return { ...navigation, offset, children: navigation.children.slice(offset, offset + BRANCH_PAGE_SIZE) };
  }

  return { append, snapshot: () => snapshot, labels, raw, loads, handleForId, navigationFor,
    get loadedMessages() { return records.size; }, get hasUnknownParents() { return hasUnknownParents; } };
}
