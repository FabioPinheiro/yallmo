import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { createEngine } from './engine.js';
import { createLiveProjection } from './live-projection.js';

const bytes = await readFile(new URL('./engine.wasm', import.meta.url));
const header = (id, parentId, fields) => ({
  id, parentId, agentId: 'agent-a', timestamp: '2026-07-07T21:16:17Z', role: 'assistant', ...fields,
});
const user = (id, parentId, fields) => header(id, parentId, { role: 'user', childCount: 1, ...fields });
const reasoning = (id, parentId, fields) => header(id, parentId, { role: 'reasoning', childCount: 1, ...fields });
const toolPair = (id, parentId, fields) => [
  header(`${id}-call`, parentId, { role: 'tool_call', toolName: 'build', toolCallId: id, childCount: 1 }),
  header(`${id}-result`, `${id}-call`, {
    role: 'tool_result', toolName: 'build', toolCallId: id, childCount: 1, pairedWithParent: true, ...fields,
  }),
];
const handleOf = ({ raw }, id) => raw.findIndex((entry) => entry?.id === id);
const exchangeAt = (live, handle) => live.snapshot().exchanges.find((exchange) => exchange.handle === handle);
const rawIds = (live, exchange) => exchange.messages.map(({ id }) => live.raw[id]?.id);

function project(engine, live) {
  const snapshot = live.snapshot();
  const seen = new Set([-1]);
  assert.equal(snapshot.live, true);
  for (const { handle, parent, messages } of snapshot.exchanges) {
    assert.ok(seen.has(parent), `parent ${parent} of ${handle} comes first`);
    assert.equal(messages[0].parent, parent);
    assert.equal(messages.at(-1).id, handle);
    for (const { id, parent: rawParent } of messages) {
      assert.ok(seen.has(rawParent));
      assert.ok(!seen.has(id) && Number.isInteger(id) && id >= 0 && id < 25_000);
      seen.add(id);
    }
  }
  engine.project(snapshot);
}

test('live-projection splits at forks and session heads, moves pointers, and resolves both lazy kinds', async () => {
  const engine = await createEngine(bytes, 1050, 400, false);
  const live = createLiveProjection();
  const { labels, raw, loads } = live;
  const b = reasoning('b', 'a', { childCount: 2, sessions: [{ id: 'review', title: 'Review' }], moreSessions: true });
  assert.ok(live.append([header('answer', 'b'), b]));
  project(engine, live);
  assert.equal(live.loadedMessages, 2);
  assert.equal(live.hasUnknownParents, true);
  const missing = loads.findIndex((load) => load?.kind === 'head');
  const branches = loads.findIndex((load) => load?.kind === 'parent');
  const pointer = labels.findIndex((label) => label?.title === 'Review');
  const bHandle = handleOf(live, 'b');
  assert.equal(raw[bHandle], b);
  assert.deepEqual(labels[bHandle], b);
  assert.deepEqual(loads[missing], { kind: 'head', id: 'a' });
  assert.deepEqual(loads[branches], { kind: 'parent', id: 'b' });
  assert.equal(labels[missing].title, 'Load older messages');
  assert.equal(labels[branches].title, 'Load branches');
  assert.equal(exchangeAt(live, missing).recency, 0);
  assert.equal(exchangeAt(live, bHandle).parent, missing);
  assert.equal(exchangeAt(live, branches).parent, bHandle);
  assert.equal(exchangeAt(live, pointer).kind, 3);
  assert.equal(exchangeAt(live, pointer).parent, bHandle);
  assert.match(labels[pointer].summary, /review.*More sessions/);
  assert.equal(missing in raw, false);
  assert.equal(pointer in loads, false);

  const a = reasoning('a', null);
  assert.ok(live.append([a], [{ id: 'review', head: 'a', title: 'Moved' }, { id: 'queued', head: 'later' }]));
  project(engine, live);
  assert.equal(live.hasUnknownParents, false);
  assert.equal(raw[missing], a, 'resolving a missing parent retains its handle');
  assert.equal(missing in loads, false);
  assert.equal(exchangeAt(live, missing).tip, true);
  assert.equal(exchangeAt(live, bHandle).kind, 0, 'session on parent prevents grouping');
  assert.equal(exchangeAt(live, pointer).parent, missing);
  assert.equal(labels[pointer].title, 'Moved');
  assert.equal(live.snapshot().exchanges.filter(({ kind }) => kind === 3).length, 1, 'unloaded head has no pointer card');

  assert.ok(live.append([], [{ id: 'review', head: 'b', title: 'Renamed' }]));
  project(engine, live);
  assert.equal(labels[pointer].title, 'Renamed');
  assert.equal(exchangeAt(live, pointer).parent, bHandle);
  assert.equal(exchangeAt(live, bHandle).kind, 2);
  assert.deepEqual(rawIds(live, exchangeAt(live, bHandle)), ['a', 'b']);

  // A stale page cannot move the pointer back; b's omitted graph metadata stays effective.
  const stale = { ...a, sessions: [{ id: 'review', title: 'Stale' }] };
  const plainB = reasoning('b', 'a', { childCount: undefined });
  assert.ok(live.append([stale, plainB, reasoning('fork', 'b'), header('later', null)]));
  project(engine, live);
  assert.equal(raw[bHandle], plainB);
  assert.equal(labels[branches], undefined);
  assert.equal(branches in loads, false);
  assert.equal(exchangeAt(live, handleOf(live, 'fork')).parent, bHandle);
  assert.match(labels[pointer].summary, /More sessions/);
  const queued = labels.findIndex((label) => label?.summary === 'Session ID: queued');
  assert.equal(exchangeAt(live, queued).parent, handleOf(live, 'later'));

  assert.ok(live.append([], [{ id: 'review', head: null }]));
  project(engine, live);
  assert.equal(labels[pointer], undefined);
  assert.equal(exchangeAt(live, bHandle).tip, true, 'overflow remains a boundary after the last visible pointer moves');
  assert.equal(live.labels, labels);
  assert.equal(live.raw, raw);
  assert.equal(live.loads, loads);
});

test('live-projection indexes real handles, ordered direct choices and strict ancestor forks', () => {
  const live = createLiveProjection();
  const outer = header('outer', 'older', { childCount: 3 });
  const inner = header('inner', outer.id, { childCount: 1 });
  const [call, result] = toolPair('branch', inner.id);
  const trail = header('trail', inner.id, { childCount: 1,
    sessions: [{ id: 'one', title: 'One' }, { id: 'two', title: 'Two' }] });
  const leaf = header('leaf', trail.id);
  assert.ok(live.append([leaf, trail, result, call, inner, outer, header('peer', 'older')]));
  assert.equal(live.handleForId('older'), undefined);
  assert.equal(live.handleForId('one'), undefined);
  assert.equal(live.navigationFor('older'), null, 'even a shared virtual parent is not a known fork');
  assert.equal(live.navigationFor(outer.id).forkId, null);
  assert.equal(live.navigationFor(inner.id).forkId, outer.id, 'known unloaded branches can establish a fork');
  assert.equal(live.navigationFor(leaf.id).forkId, inner.id, 'verified children beat a stale count; sessions are not branches');
  assert.deepEqual(live.navigationFor(inner.id), { id: inner.id, parentId: outer.id, parentLoaded: true, forkId: outer.id,
    offset: 0, loaded: 2, total: 2, children: [
      { id: call.id, label: 'Tool call · build · branch-call' }, { id: trail.id, label: 'assistant · agent-a · trail' },
    ] });
  assert.equal(live.raw[live.handleForId(result.id)], result, 'a grouped row has a real raw handle');
  assert.equal(live.navigationFor(result.id).forkId, inner.id, 'fork ancestry crosses both rows of a verified pair');

  const before = live.navigationFor(inner.id);
  const placeholder = live.loads.findIndex((load) => load?.id === 'older');
  assert.ok(live.append([header('older', null)], [{ id: 'one', title: 'Moved', head: outer.id }]));
  assert.equal(live.handleForId('older'), placeholder);
  assert.deepEqual(live.navigationFor(outer.id), { id: outer.id, parentId: 'older', parentLoaded: true, forkId: 'older',
    offset: 0, loaded: 1, total: 3, children: [{ id: inner.id, label: 'assistant · agent-a · inner' }] });
  assert.deepEqual(live.navigationFor(inner.id), before, 'a moved session does not affect real child navigation');
  assert.equal(live.navigationFor(leaf.id).forkId, inner.id);
});

test('live-projection packs nested and standalone tool pairs without splitting a pair at eight rows', async () => {
  const engine = await createEngine(bytes, 1050, 400, false);
  const live = createLiveProjection();
  const first = toolPair('first', null);
  const second = toolPair('second', 'r4');
  const third = toolPair('third', 'second-result');
  const standalone = toolPair('standalone', null);
  const reasoningRun = Array.from({ length: 5 }, (_, i) => reasoning(`r${i}`, i ? `r${i - 1}` : 'first-result'));
  const standaloneTail = Array.from({ length: 7 }, (_, i) => reasoning(`s${i}`, i ? `s${i - 1}` : 'standalone-result'));
  assert.ok(live.append([...first, ...reasoningRun, ...second, ...third, ...standalone, ...standaloneTail].reverse()));
  project(engine, live);
  const handle = (id) => handleOf(live, id);
  const activity = exchangeAt(live, handle('third-result'));
  assert.equal(activity.kind, 2);
  assert.deepEqual(rawIds(live, activity), ['r1', 'r2', 'r3', 'r4', 'second-call', 'second-result', 'third-call', 'third-result']);
  assert.equal(live.labels[activity.handle].title, 'Agent activity');
  assert.equal(live.labels[activity.handle].summary, '4 thoughts · 2 tool pairs');
  const pair = exchangeAt(live, handle('standalone-result'));
  assert.equal(pair.kind, 1);
  assert.match(live.labels[pair.handle].title, /build/);
  assert.deepEqual(rawIds(live, pair), ['standalone-call', 'standalone-result']);
  assert.equal(exchangeAt(live, handle('s6')).messages.length, 7);
  const expectedPartners = new Map();
  for (const id of ['first', 'second', 'third']) {
    expectedPartners.set(handle(`${id}-call`), handle(`${id}-result`));
    expectedPartners.set(handle(`${id}-result`), handle(`${id}-call`));
  }
  assert.deepEqual(live.snapshot().partners, expectedPartners);
});

test('live-projection does not guess about pairs, linear links, assistant runs, or timestamps', async () => {
  const engine = await createEngine(bytes, 1050, 400, false);
  const live = createLiveProjection();
  const duplicate = toolPair('duplicate', null);
  const [unprovenCall, unprovenResult] = toolPair('unproven', null, { pairedWithParent: false });
  const earlier = '2026-07-07T19:16:17.456001001Z';
  const later = '2026-07-07T21:16:17.456001002+02:00';
  assert.ok(live.append([
    ...duplicate, { ...duplicate[0], id: 'another-call' }, unprovenCall, unprovenResult,
    ...toolPair('mismatch', null, { toolName: 'not-build' }),
    ...toolPair('empty', null, { toolCallId: ' ' }),
    reasoning('unknown-count', null, { childCount: undefined }), reasoning('next', 'unknown-count'),
    reasoning('fork-root', null, { childCount: 2 }), reasoning('fork-one', 'fork-root'), reasoning('fork-two', 'fork-root'),
    header('z-old', null, { timestamp: earlier, childCount: 1 }), header('a-new', 'z-old', { timestamp: later }),
    header('b-new', null, { timestamp: '2026-07-07T19:16:17.456001002Z' }),
  ]));
  project(engine, live);
  assert.ok(live.snapshot().exchanges.every(({ kind, handle }) => !live.raw[handle] || kind === 0));
  assert.equal(live.snapshot().partners.size, 0);
  const exchange = (id) => exchangeAt(live, handleOf(live, id));
  assert.equal(exchange('b-new').parent, -1);
  assert.ok(exchange('z-old').recency < exchange('a-new').recency);
  assert.ok(exchange('a-new').recency < exchange('b-new').recency);
  assert.ok(Number.isSafeInteger(exchange('b-new').recency));
  assert.ok(live.append([{ ...unprovenResult, pairedWithParent: true }]));
  project(engine, live);
  assert.equal(exchange('unproven-result').kind, 1, 'duplicate page can refine graph metadata');
});

test('live-projection derives turns in ancestry order and counts raw rows and verified pairs', () => {
  const live = createLiveProjection();
  const id = `sha256:${'0123456789abcdef'.repeat(4)}`;
  const leader = user(id, 'older-reply', { timestamp: '2026-07-07T21:16:19Z', title: 'User question' });
  const reply = header('reply', 'nested-result', { timestamp: '2026-07-07T21:16:16Z', childCount: 1 });
  assert.ok(live.append([
    ...toolPair('standalone', reply.id), reply, ...toolPair('nested', 'thinking'), reasoning('thinking', id), leader,
  ]));
  const handle = (id) => handleOf(live, id);
  const lead = handle(id);
  const grouped = (turn) => live.snapshot().exchanges.filter((section) => section.turn === turn);
  assert.deepEqual(grouped(lead).map((section) => [section.handle, section.parent, section.kind, rawIds(live, section)]), [
    [lead, live.loads.findIndex((load) => load?.id === 'older-reply'), 0, [id]],
    [handle('nested-result'), lead, 2, ['thinking', 'nested-call', 'nested-result']],
    [handle('reply'), handle('nested-result'), 0, ['reply']],
    [handle('standalone-result'), handle('reply'), 1, ['standalone-call', 'standalone-result']],
  ]);
  assert.deepEqual(live.labels[lead], {
    ...leader, turnTitle: 'Exchange · 0123456789ab', turnSummary: '7 messages · 2 tools',
  });
  assert.equal(live.raw[lead], leader);
  assert.deepEqual(live.labels.filter((label) => Object.hasOwn(label, 'turnTitle')), [live.labels[lead]]);
  assert.ok(live.snapshot().exchanges.filter(({ kind }) => kind === 4).every((section) => !Object.hasOwn(section, 'turn')));

  const older = user('older', null);
  const next = user('next-user', 'extension');
  assert.ok(live.append([
    older, header('older-reply', 'older', { childCount: 1 }),
    header('extension', 'standalone-result', { childCount: 1 }), next,
    header('next-reply', next.id),
  ]));
  assert.equal(handle(id), lead);
  assert.deepEqual(grouped(lead).map(({ handle }) => live.raw[handle].id), [id, 'nested-result', 'reply', 'standalone-result', 'extension']);
  assert.equal(live.labels[lead].turnSummary, '8 messages · 2 tools');
  assert.deepEqual(grouped(handle(older.id)).map(({ handle }) => live.raw[handle].id), ['older', 'older-reply']);
  assert.deepEqual(grouped(handle(next.id)).map(({ handle }) => live.raw[handle].id), ['next-user', 'next-reply']);
  assert.equal(live.labels[handle(next.id)].turnSummary, '2 messages · 0 tools');
});

test('live-projection stops turns at forks, unknown links and nonconversational sections', () => {
  const live = createLiveProjection();
  const leader = user('user', null, { childCount: undefined });
  const terminal = header('terminal', 'first', { childCount: 2 });
  assert.ok(live.append([
    leader, header('first', leader.id, { childCount: 1 }), terminal, header('known-fork', terminal.id),
    user('tool-user', null), ...toolPair('unverified', 'tool-user', { pairedWithParent: false }),
    header('after-tool', 'unverified-result'),
    user('system-user', null), header('system', 'system-user', { role: 'system', childCount: 1 }),
    header('after-system', 'system'),
  ]));
  const sections = () => live.snapshot().exchanges;
  const grouped = () => sections().filter((section) => Object.hasOwn(section, 'turn')).map(({ handle }) => live.raw[handle].id);
  assert.deepEqual(grouped(), [], 'one loaded child is not evidence without an exact count');
  assert.ok(live.append([{ ...leader, childCount: 1 }]));
  assert.equal(handleOf(live, leader.id), 0);
  assert.deepEqual(grouped(), ['user', 'first', 'terminal']);
  const branch = live.loads.findIndex((load) => load?.id === terminal.id);
  assert.equal(exchangeAt(live, branch).parent, handleOf(live, terminal.id));
  assert.equal(Object.hasOwn(exchangeAt(live, branch), 'turn'), false);
  assert.ok(live.append([header('other-fork', terminal.id)]));
  assert.deepEqual(grouped(), ['user', 'first', 'terminal']);
  assert.ok(live.append([{ ...terminal, childCount: 1 }]));
  assert.deepEqual(grouped(), ['user', 'first', 'terminal'], 'a count of one cannot override two known children');
  assert.ok(live.append([{ ...live.raw[handleOf(live, 'unverified-result')], pairedWithParent: true }]));
  assert.deepEqual(grouped(), ['user', 'first', 'terminal', 'tool-user', 'unverified-result', 'after-tool']);
  assert.equal(live.labels[handleOf(live, 'tool-user')].turnSummary, '4 messages · 1 tool');
});

test('live-projection splits and restores the same turn as a session moves, retaining terminal attachments', () => {
  const live = createLiveProjection();
  const leader = user('user', null);
  const middle = header('middle', leader.id, { childCount: 1 });
  assert.ok(live.append([leader, middle, reasoning('end', middle.id), header('tail', 'end')], [{ id: 'one', head: 'end' }]));
  const lead = handleOf(live, leader.id);
  const pointer = live.labels.findIndex((label) => label?.summary === 'Session ID: one');
  const check = (head, expected) => {
    const { exchanges } = live.snapshot();
    assert.deepEqual(exchanges.filter(({ turn }) => turn === lead).map(({ handle }) => live.raw[handle].id), expected);
    assert.equal(exchangeAt(live, pointer).parent, handleOf(live, head));
    assert.equal(Object.hasOwn(exchangeAt(live, pointer), 'turn'), false);
    assert.equal(live.labels[lead].turnSummary, expected.length ? `${expected.length} messages · 0 tools` : undefined);
  };
  check('end', ['user', 'middle', 'end']);
  assert.ok(live.append([], [{ id: 'one', head: middle.id }]));
  check(middle.id, ['user', 'middle']);
  assert.ok(live.append([], [{ id: 'one', head: leader.id }]));
  check(leader.id, []);
  assert.deepEqual(live.labels[lead], leader);
  assert.ok(live.append([], [{ id: 'one', head: 'tail' }]));
  check('tail', ['user', 'middle', 'end', 'tail']);
  assert.ok(live.append([{ ...middle, moreSessions: true }]));
  check('tail', ['user', 'middle']);
});

test('live-projection capacity checks the entire append and reclaims retired virtual handles', () => {
  const live = createLiveProjection();
  const parent = header('parent', null, { childCount: 1 });
  assert.ok(live.append([parent, header('orphan', 'missing'),
    ...Array.from({ length: 24_996 }, (_, i) => header(`root-${i}`, null))]));
  const before = live.snapshot();
  const parentHandle = handleOf(live, 'parent');
  const branch = live.loads.findIndex((load) => load?.kind === 'parent');
  const missing = live.loads.findIndex((load) => load?.kind === 'head');
  assert.equal(before.exchanges.length, 25_000);
  assert.equal(live.append([{ ...parent, childCount: 2 }, header('not-admitted', null)], [{ id: 'p', head: 'parent' }]), false);
  assert.equal(live.snapshot(), before);
  assert.equal(live.raw[parentHandle], parent);
  assert.equal(live.loadedMessages, 24_998);
  assert.ok(live.append([header('child', 'parent'), header('missing', null)]));
  assert.equal(live.loadedMessages, 25_000);
  assert.equal(live.hasUnknownParents, false);
  assert.equal(live.raw[parentHandle], parent);
  assert.equal(live.raw[branch].id, 'child', 'retired branch handle is reused at capacity');
  assert.equal(live.raw[missing].id, 'missing');
  assert.equal(live.loads[branch], undefined);
  assert.equal(live.loads[missing], undefined);
  assert.equal(live.snapshot().exchanges.length, 25_000);
  assert.equal(live.append([], [{ id: 'p', head: 'parent' }]), false, 'sessions also count toward capacity');
});
