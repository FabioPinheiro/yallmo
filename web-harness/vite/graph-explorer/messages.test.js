import assert from 'node:assert/strict';
import test from 'node:test';
import { BUILD_PAGES, BUILD_SESSIONS, mergeLoadedMessages, parentRelationOf } from './test-support/messages.js';

const record = (id, parent) => ({ id, parent, role: 'assistant', title: 'Title', preview: 'Preview', timestamp: id });

test('mergeLoadedMessages preserves an unloaded parent and attaches it when its page arrives', () => {
  const newest = mergeLoadedMessages([record(5, 2)]);
  assert.equal(newest[2], undefined);
  assert.deepEqual(parentRelationOf(newest[5]), { type: 'parent', from: 5, to: 2 });

  const loaded = mergeLoadedMessages([record(2, 0), record(0, -1)], newest);
  assert.equal(newest[2], undefined);
  assert.equal(loaded[5], newest[5]);
  assert.equal(loaded[2].parent, loaded[0].id);
  assert.equal(parentRelationOf(loaded[0]), null);
  assert.ok(Object.isFrozen(parentRelationOf(loaded[5])));
});

test('mergeLoadedMessages returns immutable snapshots and treats exact duplicates as no-ops', () => {
  const source = record(0, -1);
  const loaded = mergeLoadedMessages([source]);
  source.preview = 'Changed outside the snapshot';
  assert.equal(loaded[0].preview, 'Preview');
  assert.ok(Object.isFrozen(loaded));
  assert.ok(Object.isFrozen(loaded[0]));
  assert.throws(() => { loaded[0] = source; }, TypeError);
  assert.throws(() => { loaded[0].parent = 0; }, TypeError);
  const reordered = Object.fromEntries(Object.entries(record(0, -1)).reverse());
  assert.equal(mergeLoadedMessages([reordered, loaded[0]], loaded), loaded);
  assert.equal(mergeLoadedMessages([], loaded), loaded);
});

test('mergeLoadedMessages rejects conflicting duplicates without changing the prior snapshot', () => {
  const loaded = mergeLoadedMessages([record(0, -1)]);
  assert.throws(() => mergeLoadedMessages([record(1, 0), { ...loaded[0], responseId: 'different' }], loaded), /Conflicting duplicate message 0/);
  assert.equal(loaded[1], undefined);
  assert.throws(() => mergeLoadedMessages([record(2, 0), record(2, 1)]), /Conflicting duplicate message 2/);
});

test('mergeLoadedMessages rejects malformed records, including self links and cycles', () => {
  assert.throws(() => mergeLoadedMessages([record(-1, -1)]), /Invalid message id/);
  assert.throws(() => mergeLoadedMessages([record(0, -2)]), /Invalid parent/);
  assert.throws(() => mergeLoadedMessages([record(0, 0)]), /Invalid parent/);
  const loaded = mergeLoadedMessages([record(2, 1)]);
  assert.throws(() => mergeLoadedMessages([record(1, 2)], loaded), /Invalid parent/);
  assert.throws(() => mergeLoadedMessages([{ ...record(0, -1), role: 'system' }]), /Invalid role/);
  assert.throws(() => mergeLoadedMessages([{ ...record(0, -1), timestamp: 'today' }]), /Invalid timestamp/);
  assert.throws(() => mergeLoadedMessages([{ ...record(0, -1), role: 'call', callId: 'example', tool: 'shell' }]), /Invalid workspace/);
});

test('BUILD_PAGES and BUILD_SESSIONS describe individual exchanges, two forks, and three separate tips', () => {
  const newestFirst = BUILD_PAGES.flat();
  const ascending = newestFirst.reverse();
  const loaded = BUILD_PAGES.reduce((index, page) => mergeLoadedMessages(page, index), undefined);
  assert.equal(BUILD_PAGES.length, 4);
  assert.equal(ascending.length, 25);
  assert.equal(ascending[0].title, 'Fix the build');
  assert.ok(Object.isFrozen(BUILD_PAGES) && BUILD_PAGES.every(Object.isFrozen));
  assert.ok(Object.isFrozen(BUILD_SESSIONS) && BUILD_SESSIONS.every(Object.isFrozen));
  assert.equal(Object.keys(loaded).length, ascending.length);

  const children = ascending.map(() => []);
  const exchangeSizes = [];
  for (const [id, message] of ascending.entries()) {
    assert.equal(message.id, id);
    assert.ok(Object.isFrozen(message));
    if (id > 0) assert.ok(ascending[id - 1].timestamp < message.timestamp);
    if (message.parent !== -1) children[message.parent].push(message);
    if (message.role === 'user') assert.ok(message.sectionTitle);
    exchangeSizes[id] = message.role === 'user' ? 1 : exchangeSizes[message.parent] + 1;
    assert.ok(exchangeSizes[id] <= 8);
  }
  const forks = ascending.filter(({ id }) => children[id].length > 1);
  assert.deepEqual(forks.map(({ id }) => id), [6, 12]);
  for (const fork of forks) {
    assert.equal(fork.role, 'assistant');
    assert.ok(children[fork.id].every(({ role }) => role === 'user'));
  }
  assert.equal(new Set(BUILD_SESSIONS.map(({ id }) => id)).size, 3);
  const leafIds = ascending.filter(({ id }) => children[id].length === 0).map(({ id }) => id);
  assert.deepEqual(BUILD_SESSIONS.map(({ tip }) => tip).sort((a, b) => a - b), leafIds);
});

test('BUILD_PAGES includes an adjacent pair, a page-split result, and interleaved calls', () => {
  const [latest, previous, , oldest] = BUILD_PAGES;
  const [user, call, result, assistant] = latest.slice(0, 4).reverse();
  assert.equal(assistant.id, 24);
  assert.equal(BUILD_SESSIONS[0].tip, assistant.id);
  assert.deepEqual([user.role, call.role, result.role, assistant.role], ['user', 'call', 'result', 'assistant']);
  assert.deepEqual([call.parent, result.parent, assistant.parent], [user.id, call.id, result.id]);
  assert.equal(call.callId, result.callId);
  assert.equal(latest.indexOf(call), latest.indexOf(result) + 1);

  const splitResult = latest.at(-1);
  const [splitCall, splitUser] = previous;
  assert.equal(splitResult.role, 'result');
  assert.equal(splitCall.role, 'call');
  assert.equal(splitUser.role, 'user');
  assert.equal(splitResult.parent, splitCall.id);
  assert.equal(splitCall.parent, splitUser.id);
  assert.equal(splitResult.callId, splitCall.callId);
  assert.equal(mergeLoadedMessages(latest)[splitResult.parent], undefined);

  const interleaved = oldest.filter(({ role }) => role === 'call' || role === 'result').reverse();
  assert.deepEqual(interleaved.map(({ role }) => role), ['call', 'call', 'result', 'result']);
  assert.deepEqual(interleaved.map(({ callId }) => callId), ['reproduce', 'ui-config', 'reproduce', 'ui-config']);
  assert.equal(interleaved[0].responseId, interleaved[1].responseId);
  assert.ok(interleaved[0].responseId);
});
