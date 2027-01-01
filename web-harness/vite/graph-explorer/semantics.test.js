import assert from 'node:assert/strict';
import test from 'node:test';
import { BUILD_PAGES, BUILD_SESSIONS, mergeLoadedMessages } from './test-support/messages.js';
import { analyzeMessages } from './test-support/semantics.js';

const message = (id, parent, role = 'assistant', fields = {}) => ({
  id, parent, role, timestamp: 100 - id, title: `Message ${id}`, preview: `Preview ${id}`, ...fields,
});
const toolMessage = (id, parent, role, fields = {}) =>
  message(id, parent, role, { callId: 'tool-call', tool: 'read_file', workspace: 'web', ...fields });
const exchangeIds = ({ exchanges }) => exchanges.map(({ messages }) => messages.map(({ id }) => id));
const analyze = (messages, sessions = []) => analyzeMessages(mergeLoadedMessages(messages), sessions);

test('analyzeMessages partitions the build snapshot and pairs interleaved calls without reordering', () => {
  const loaded = BUILD_PAGES.reduce((snapshot, page) => mergeLoadedMessages(page, snapshot), undefined);
  const result = analyzeMessages(loaded, BUILD_SESSIONS);
  assert.deepEqual(exchangeIds(result), [
    [0, 1, 2, 3, 4, 5, 6], [7, 8, 9, 10, 11, 12], [16, 17, 18, 19], [13, 14, 15, 20], [21, 22, 23, 24],
  ]);
  assert.deepEqual(result.exchanges.map(({ handle, parent, tip, title }) => [handle, parent, tip, title]), [
    [6, -1, false, 'Build diagnosis'], [12, 6, false, 'Config fix'], [19, 12, true, 'CI coverage'],
    [20, 6, true, 'Generator option'], [24, 12, true, 'Clean build'],
  ]);
  assert.deepEqual(result.partners, new Map([
    [2, 4], [4, 2], [3, 5], [5, 3], [8, 9], [9, 8], [10, 11], [11, 10],
    [14, 15], [15, 14], [17, 18], [18, 17], [22, 23], [23, 22],
  ]));
  for (const exchange of result.exchanges) {
    for (const entry of exchange.messages) assert.strictEqual(entry, loaded[entry.id]);
  }
  const replayed = mergeLoadedMessages(BUILD_PAGES.flat().reverse(), loaded);
  assert.strictEqual(replayed, loaded);
  assert.deepEqual(analyzeMessages(replayed, BUILD_SESSIONS), result);
});

test('analyzeMessages refuses unsafe or ambiguous pairings', () => {
  const call = toolMessage(1, -1, 'call');
  const result = toolMessage(3, 1, 'result');
  const cases = [
    ['result precedes call', [toolMessage(1, -1, 'result'), toolMessage(3, 1, 'call')]],
    ['different call ID', [call, { ...result, callId: 'other' }]],
    ['different tool', [call, { ...result, tool: 'shell' }]],
    ['different workspace', [call, { ...result, workspace: 'other' }]],
    ['next user task', [call, message(2, 1, 'user'), { ...result, parent: 2 }]],
    ['call and result on different branches', [message(0, -1), { ...call, parent: 0 }, { ...result, parent: 0 }]],
    ['fork between call and result', [call, message(2, 1), { ...result, parent: 2 }, message(4, 2)]],
    ['unloaded parent', [call, { ...result, parent: 2 }]],
    ['duplicate call ID in another workspace and branch', [call, result, toolMessage(4, -1, 'call', { workspace: 'other' })]],
    ['ambiguous results', [call, result, toolMessage(4, 3, 'result')]],
    ['duplicate result in another branch', [call, result, toolMessage(4, -1, 'result')]],
  ];
  for (const [description, entries] of cases) assert.equal(analyze(entries).partners.size, 0, description);
});

test('analyzeMessages joins gaps when ancestors arrive, preserving the terminal handle', () => {
  const user = message(1, -1, 'user', { sectionTitle: 'Investigate' });
  const call = toolMessage(4, 1, 'call');
  const middle = message(6, 4);
  const result = toolMessage(8, 6, 'result');
  const partial = mergeLoadedMessages([result, call]);
  const before = analyzeMessages(partial, []);
  assert.deepEqual(exchangeIds(before), [[4], [8]]);
  assert.deepEqual(before.exchanges.map(({ handle, parent, title }) => [handle, parent, title]), [
    [4, 1, 'Continuation: Message 4'], [8, 6, 'Continuation: Message 8'],
  ]);
  assert.equal(before.partners.size, 0);

  const joined = analyzeMessages(mergeLoadedMessages([middle, user], partial), []);
  assert.deepEqual(exchangeIds(joined), [[1, 4, 6, 8]]);
  assert.equal(joined.exchanges[0].handle, before.exchanges[1].handle);
  assert.equal(joined.exchanges[0].parent, -1);
  assert.equal(joined.exchanges[0].title, 'Investigate');
  assert.deepEqual(joined.partners, new Map([[4, 8], [8, 4]]));
});

test('analyzeMessages cuts at a newly loaded fork even without a new user', () => {
  const call = toolMessage(1, -1, 'call');
  const result = toolMessage(3, 2, 'result');
  const interior = message(2, 1);
  const loaded = mergeLoadedMessages([result, interior, call]);
  assert.deepEqual(analyzeMessages(loaded, []).partners, new Map([[1, 3], [3, 1]]));

  const fork = analyzeMessages(mergeLoadedMessages([message(4, 2)], loaded), []);
  assert.deepEqual(exchangeIds(fork), [[1, 2], [3], [4]]);
  assert.deepEqual(fork.exchanges.map(({ handle, parent }) => [handle, parent]), [[2, -1], [3, 2], [4, 2]]);
  assert.equal(fork.partners.size, 0);
});

test('analyzeMessages cuts exchanges at session tips and every eight records from the terminal end', () => {
  const entries = Array.from({ length: 14 }, (_, index) => message(index + 1, index));
  entries[0] = message(1, -1, 'user');
  entries[1] = toolMessage(2, 1, 'call');
  entries[4] = toolMessage(5, 4, 'result');
  entries[9] = toolMessage(10, 9, 'call', { callId: 'another' });
  entries[11] = toolMessage(12, 11, 'result', { callId: 'another' });
  const sessions = [{ tip: 11 }, { tip: 14 }, { tip: 99 }];
  const partial = mergeLoadedMessages(entries.slice(2).reverse());
  const before = analyzeMessages(partial, sessions);
  assert.deepEqual(exchangeIds(before), [[3], [4, 5, 6, 7, 8, 9, 10, 11], [12, 13, 14]]);
  assert.deepEqual(before.partners, new Map([[10, 12], [12, 10]]));

  const joined = analyzeMessages(mergeLoadedMessages(entries.slice(0, 2), partial), sessions);
  assert.deepEqual(exchangeIds(joined), [[1, 2, 3], [4, 5, 6, 7, 8, 9, 10, 11], [12, 13, 14]]);
  assert.deepEqual(joined.exchanges.map(({ handle }) => handle), before.exchanges.map(({ handle }) => handle));
  assert.deepEqual(joined.exchanges.map(({ parent, tip, title }) => [parent, tip, title]), [
    [-1, false, 'Message 1'], [3, true, 'Continuation: Message 4'], [11, true, 'Continuation: Message 12'],
  ]);
  assert.deepEqual(joined.partners, new Map([[2, 5], [5, 2], [10, 12], [12, 10]]));
});
