import test from "node:test";
import assert from "node:assert/strict";
import { timestampNanoseconds, chronologicalOrder, planMessagePositions } from "./conversation-graph-layout.js";
import { ConversationGraphModel, messageKey as m } from "./conversation-graph-model.js";

const message = (id, parentId = null, seconds = 0) => ({ id, parentId, role: "user",
  timestamp: new Date(Date.UTC(2026, 0, 1) + seconds * 1000).toISOString() });
const point = (model, id) => model.positions.get(m(id));
const nodes = messages => new Map(messages.map(node => [m(node.id), { ...node, id: m(node.id), kind: "message" }]));

test("instant ordering preserves nanoseconds, variable fraction widths, offsets and pre-epoch values", () => {
  const second = timestampNanoseconds("2026-01-01T00:00:00Z");
  assert.equal(timestampNanoseconds("2026-01-01T00:00:00.000000001Z"), second + 1n);
  assert.equal(timestampNanoseconds("2026-01-01T00:00:00.1Z"), timestampNanoseconds("2026-01-01T00:00:00.100000000Z"));
  assert.equal(timestampNanoseconds("2026-01-01T01:00:00.000000001+01:00"), second + 1n);
  assert.equal(timestampNanoseconds("1969-12-31T23:59:59.000000001Z"), -999999999n);
  for (const value of ["invalid", "", undefined, null]) assert.equal(timestampNanoseconds(value), null);
});

test("the no-Temporal fallback retains exact recorded fractions", () => {
  const original = Object.getOwnPropertyDescriptor(globalThis, "Temporal");
  try {
    Object.defineProperty(globalThis, "Temporal", { value: undefined, configurable: true, writable: true });
    const second = timestampNanoseconds("2026-01-01T00:00:00Z");
    assert.equal(timestampNanoseconds("2026-01-01T00:00:00.000000009Z"), second + 9n);
    assert.equal(timestampNanoseconds("2026-01-01T01:00:00.000000009+01:00"), second + 9n);
  } finally {
    if (original) Object.defineProperty(globalThis, "Temporal", original);
    else delete globalThis.Temporal;
  }
});

test("identical instants use IDs only as tie-breakers; unknown timestamps sort last", () => {
  const inventory = nodes([
    { ...message("z-earlier"), timestamp: "2026-01-01T00:00:00.000000001Z" },
    { ...message("a-later"), timestamp: "2026-01-01T00:00:00.000000002Z" },
    { ...message("c-equal"), timestamp: "2026-01-01T00:00:00.1Z" },
    { ...message("b-equal"), timestamp: "2026-01-01T00:00:00.100000000Z" },
    { ...message("a-invalid"), timestamp: "invalid" }
  ]);
  assert.deepEqual([...inventory.keys()].sort(chronologicalOrder(inventory)),
    ["z-earlier", "a-later", "b-equal", "c-equal", "a-invalid"].map(m));
});

test("root times, not descendant IDs/timestamps or session heads, determine conversation order", () => {
  const model = new ConversationGraphModel();
  const inventory = [message("a-new", null, 300), message("z-old", null, 100), message("m-middle", null, 200),
    message("000-descendant", "a-new", -1e8), message("zzz-descendant", "z-old", 1e8)];
  model.reconcile(inventory, [{ id: "z-session", head: "a-new" }, { id: "a-session", head: "z-old" }]);
  assert(point(model, "z-old").x < point(model, "m-middle").x);
  assert(point(model, "m-middle").x < point(model, "a-new").x);
  const fixed = new Map([...model.positions].filter(([id]) => id.startsWith("message:")));
  model.reconcile([], [{ id: "renamed-session", title: "First", head: "000-descendant" }]);
  model.reorganize();
  for (const [id, position] of fixed) assert.deepEqual(model.positions.get(id), position);
});

test("three sibling branches and their nested forks are visually oldest-to-newest, independent of input order", () => {
  const inventory = [message("root"), message("z-first", "root", 1), message("m-second", "root", 2), message("a-third", "root", 3),
    message("z-first-left", "z-first", 10), message("z-first-right", "z-first", 11),
    message("second-tip", "m-second", 4), message("third-tip", "a-third", 5), message("deep", "z-first-left", 12)];
  const model = new ConversationGraphModel();
  model.reconcile(inventory.toReversed(), []);
  assert(point(model, "z-first").x < point(model, "m-second").x);
  assert(point(model, "m-second").x < point(model, "a-third").x);
  assert(point(model, "z-first-left").x < point(model, "z-first-right").x);
  assert(point(model, "z-first-right").x < point(model, "second-tip").x);
  assert(point(model, "second-tip").x < point(model, "third-tip").x);
  const reopened = new ConversationGraphModel();
  reopened.reconcile(inventory, []);
  assert.deepEqual(reopened.positions, model.positions);
  const fixed = new Map(model.positions);
  model.reorganize();
  assert.deepEqual(model.positions, fixed);
});

test("root and sibling ordering distinguishes separate events within the same millisecond", () => {
  const model = new ConversationGraphModel();
  const nano = (id, parent, fraction) => ({ ...message(id, parent), timestamp: `2026-01-01T00:00:00.${fraction}Z` });
  model.reconcile([nano("a-new-root", null, "000000002"), nano("z-old-root", null, "000000001"),
    nano("a-new-child", "z-old-root", "000000004"), nano("z-old-child", "z-old-root", "000000003")], []);
  assert(point(model, "z-old-root").x < point(model, "a-new-root").x);
  assert(point(model, "z-old-child").x < point(model, "a-new-child").x);
});

test("live historical arrivals append without moving old lanes; Reorganize alone restores chronological order", () => {
  const model = new ConversationGraphModel();
  model.reconcile([message("root"), message("first", "root", 20), message("second", "root", 30), message("other", null, 100)], []);
  const fixed = new Map(model.positions);
  model.reconcile([message("late-child", "root", 10), message("late-root", null, -100)], []);
  for (const [id, position] of fixed) assert.deepEqual(model.positions.get(id), position);
  assert(point(model, "late-child").x > point(model, "second").x);
  assert(point(model, "late-root").x > point(model, "other").x);
  model.reorganize();
  assert(point(model, "late-root").x < point(model, "root").x);
  assert(point(model, "root").x < point(model, "other").x);
  assert(point(model, "late-child").x < point(model, "first").x);
  assert(point(model, "first").x < point(model, "second").x);
  const sorted = new Map(model.positions);
  model.reconcile([], []);
  assert.deepEqual(model.positions, sorted);
});

for (const activeBranchIsOlder of [true, false]) {
  test(`chronological finished forks reuse two columns with the ${activeBranchIsOlder ? "older" : "newer"} continuation`, () => {
    const inventory = [message("spine-0")];
    for (let i = 1; i <= 100; i++) inventory.push(
      message(`spine-${i}`, `spine-${i - 1}`, i * 2 + (activeBranchIsOlder ? 0 : 1)),
      message(`leaf-${i}`, `spine-${i - 1}`, i * 2 + (activeBranchIsOlder ? 1 : 0))
    );
    inventory.push(message("tip", "spine-100", 300)); // Make the continuation unambiguous at the last fork too.
    const planned = planMessagePositions(nodes(inventory));
    assert.equal(new Set([...planned.values()].map(point => point.x)).size, 2);
    for (let i = 1; i <= 100; i++) {
      const spine = planned.get(m(`spine-${i}`)), leaf = planned.get(m(`leaf-${i}`));
      assert(activeBranchIsOlder ? spine.x < leaf.x : leaf.x < spine.x);
      assert.equal(spine.x, planned.get(m("spine-0")).x);
    }
  });
}

test("the ordered tree planner handles deep ancestry without recursion or copying every ancestor contour", { timeout: 5000 }, () => {
  const chain = Array.from({ length: 5000 }, (_, i) => message(`node-${i}`, i ? `node-${i - 1}` : null, i));
  const positions = planMessagePositions(nodes(chain));
  assert.equal(positions.size, 5000);
  assert.equal(positions.get(m("node-4999")).y, 4999 * 110);
  assert.equal(new Set([...positions.values()].map(point => point.x)).size, 1);
});
