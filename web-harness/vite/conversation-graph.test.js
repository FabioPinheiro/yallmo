import test from "node:test";
import assert from "node:assert/strict";
import cytoscape from "cytoscape";
import { JSDOM } from "jsdom";
import { ConversationGraphModel, messageKey as m } from "./conversation-graph-model.js";
import { patchGraph, applyGraphVisibility, GraphSessionNavigation } from "./conversation-graph.js";
import { GraphFilter, GraphSearch } from "./conversation-graph-search.js";

const message = (id, parentId = null) => ({ id, parentId, role: "user", content: "hello", timestamp: "2026-01-01T00:00:00Z" });

test("headless Cytoscape patches preserve selection, pan, zoom and positions, and move session edges", () => {
  const cy = cytoscape({ headless: true });
  try {
    const model = new ConversationGraphModel();
    const baseline = [message("a"), message("b", "a")];
    patchGraph(cy, model.replaceInventory(baseline, [{ id: "main", head: "a" }]));
    const a = cy.getElementById(m("a"));
    a.select();
    const before = { ...a.position() };
    cy.pan({ x: 17, y: 34 });
    cy.zoom(1.4);
    const pan = { ...cy.pan() }, zoom = cy.zoom();
    const updated = [...baseline, message("c", "a")];
    patchGraph(cy, model.replaceInventory(updated, [{ id: "main", head: "b" }]));
    assert.equal(cy.getElementById(m("a")), a);
    assert(a.selected());
    assert.deepEqual(a.position(), before);
    assert.deepEqual(cy.pan(), pan);
    assert.equal(cy.zoom(), zoom);
    assert.equal(cy.getElementById("head:main").target().id(), m("b"));
    let mutations = 0;
    const changed = () => { mutations++; };
    cy.on("add remove data position", changed);
    patchGraph(cy, model.replaceInventory(updated, [{ id: "main", head: "b" }]));
    assert.equal(mutations, 0, "identical pushed inventory must not mutate renderer elements");
    cy.off("add remove data position", changed);
    patchGraph(cy, model.replaceInventory(updated, []));
    assert(cy.getElementById("session:main").empty());
    assert.equal(cy.nodes().length, 3);
  } finally { cy.destroy(); }
});

test("Cytoscape replaces missing placeholder in place without dropping incident edges", () => {
  const cy = cytoscape({ headless: true });
  try {
    const model = new ConversationGraphModel();
    patchGraph(cy, model.reconcile([message("b", "a")], []));
    const placeholder = cy.getElementById(m("a"));
    const before = { ...placeholder.position() };
    patchGraph(cy, model.reconcile([message("a")], []));
    assert.equal(cy.getElementById(m("a")), placeholder);
    assert.equal(placeholder.data("kind"), "message");
    assert.deepEqual(placeholder.position(), before);
    assert.equal(cy.edges().length, 1);
  } finally { cy.destroy(); }
});

test("session navigation queues only the latest prebootstrap request and focuses repeated selections", () => {
  const available = new Set(), focused = [], selected = [];
  const navigation = new GraphSessionNavigation(id => available.has(id), id => focused.push(id), id => selected.push(id));
  navigation.request("old");
  navigation.request("latest");
  assert.deepEqual(focused, []);
  available.add("old");
  navigation.reconcile();
  assert.deepEqual(focused, []);
  available.add("latest");
  navigation.reconcile();
  assert.deepEqual(focused, ["latest"]);
  assert.equal(navigation.pending, null);
  navigation.reconcile();
  navigation.reconcile();
  assert.deepEqual(focused, ["latest"], "background reconciliation must not re-focus the selected session");
  navigation.request("latest");
  assert.deepEqual(focused, ["latest", "latest"], "same-ID clicks are actions, not distinct state changes");
  assert.deepEqual(selected, ["old", "latest"]);
});

test("empty/unreadable sessions navigate without a head and unknown sessions wait safely", () => {
  const model = new ConversationGraphModel(), focused = [];
  const navigation = new GraphSessionNavigation(id => model.sessions.has(id), id => focused.push(id));
  model.reconcile([], [{ id: "empty", head: null }, { id: "unreadable", head: null, error: "unavailable" }]);
  navigation.request("empty");
  navigation.request("unreadable");
  navigation.request("unknown");
  navigation.reconcile();
  assert.deepEqual(focused, ["empty", "unreadable"]);
  assert.equal(navigation.pending, "unknown");
  model.reconcile([], [{ id: "unknown", head: null }]);
  navigation.reconcile();
  assert.deepEqual(focused, ["empty", "unreadable", "unknown"]);
  model.reconcile([], []);
  navigation.reconcile();
  assert.equal(navigation.selected, null);
});

test("canvas/search selection cancels queued sidebar requests and reports shared selection", () => {
  const available = new Set(), focused = [], selected = [];
  const navigation = new GraphSessionNavigation(id => available.has(id), id => focused.push(id), id => selected.push(id));
  navigation.request("pending-sidebar");
  navigation.select("canvas-session");
  available.add("pending-sidebar");
  available.add("canvas-session");
  navigation.reconcile();
  assert.deepEqual(focused, []);
  assert.equal(navigation.selected, "canvas-session");
  navigation.select(null);
  assert.deepEqual(selected, ["pending-sidebar", "canvas-session", undefined]);
  assert.equal(navigation.pending, null);
});

test("search toolbar retains accessible Live toggle and only exposes keyboard results for nonempty queries", () => {
  const dom = new JSDOM("<div></div>");
  const model = new ConversationGraphModel(), opened = [];
  model.reconcile([message("message-id")], [{ id: "research", head: null }]);
  const live = [];
  const search = new GraphSearch(dom.window.document, query => model.search(query), id => opened.push(id), value => live.push(value));
  dom.window.document.body.append(search.root);
  assert(search.root.classList.contains("conversation-header"), "graph controls reuse the Chat header layout");
  assert.equal(search.root.firstChild.firstChild, search.input);
  assert.equal(search.root.lastChild.textContent, "Live");
  assert(search.live.checked);
  assert.equal(search.root.querySelectorAll("button").length, 0);
  assert(search.results.hidden);
  search.input.value = "research";
  search.input.dispatchEvent(new dom.window.Event("input"));
  const result = search.results.querySelector("button");
  assert.equal(result.textContent, "session: research");
  result.focus();
  assert.equal(dom.window.document.activeElement, result);
  search.update();
  assert.equal(search.results.querySelector("button"), result, "unchanged snapshots retain a focused search result");
  result.click();
  assert.deepEqual(opened, ["session:research"]);
  assert.equal(search.input.value, "");
  assert(search.results.hidden);
  search.input.value = "message-id";
  search.update();
  search.results.querySelector("button").click();
  assert.deepEqual(opened, ["session:research", m("message-id")]);
  model.reconcile([], [{ id: "research", head: null, title: "Research title" }]);
  search.input.value = "Research title";
  search.update();
  assert.equal(search.results.querySelector("button").textContent, "session: Research title (research)");
  assert.equal(search.results.querySelector("button").title, "research");
  search.input.value = "no-such-text";
  search.update();
  assert(search.results.textContent.includes("No matches"));
  search.input.value = "";
  search.update();
  assert(search.results.hidden);
  search.live.click();
  assert.deepEqual(live, [false]);
  search.update();
  assert.equal(search.live.checked, false);
  search.live.click();
  assert.deepEqual(live, [false, true]);
  dom.window.close();
});

test("visibility patches keep hidden elements, coordinates, selection and viewport across filters and snapshots", () => {
  const cy = cytoscape({ headless: true, styleEnabled: true, style: [{ selector: ".filtered", style: { display: "none" } }] });
  try {
    const model = new ConversationGraphModel();
    patchGraph(cy, model.reconcile([message("root"), message("a", "root"), message("b", "root"), message("other")], [{ id: "work", head: "a" }]));
    const a = cy.getElementById(m("a")), b = cy.getElementById(m("b"));
    a.select();
    const before = cy.nodes().map(node => [node.id(), { ...node.position() }]);
    cy.pan({ x: 12, y: 23 }); cy.zoom(1.2);
    const pan = { ...cy.pan() }, zoom = cy.zoom();
    applyGraphVisibility(cy, model.visible("current", m("a")));
    assert.equal(b.style("display"), "none");
    assert.equal(cy.getElementById("parent:b").style("display"), "none");
    assert.equal(cy.getElementById("head:work").style("display"), "element");
    patchGraph(cy, model.reconcile([message("new", "b")], [{ id: "work", head: "a" }]));
    applyGraphVisibility(cy, model.visible("current", m("a")));
    assert(cy.getElementById(m("new")).hasClass("filtered"));
    applyGraphVisibility(cy, model.visible("all", m("a")));
    assert.equal(cy.getElementById(m("b")), b);
    assert.equal(cy.getElementById(m("a")), a);
    assert(a.selected());
    assert.equal(cy.elements(".filtered").length, 0);
    for (const [id, position] of before) assert.deepEqual(cy.getElementById(id).position(), position);
    assert.deepEqual(cy.pan(), pan); assert.equal(cy.zoom(), zoom);
  } finally { cy.destroy(); }
});

test("Current + fork keeps earlier fork nodes, edges and session markers visible when selection advances", () => {
  const cy = cytoscape({ headless: true, styleEnabled: true, style: [{ selector: ".filtered", style: { display: "none" } }] });
  try {
    const model = new ConversationGraphModel();
    patchGraph(cy, model.reconcile([
      message("root"), message("earlier-fork", "root"), message("earlier-tip", "earlier-fork"),
      message("first", "root"), message("newer-fork", "first"), message("left", "newer-fork"),
      message("right", "newer-fork"), message("tip", "left"), message("unrelated")
    ], [{ id: "earlier", head: "earlier-tip" }, { id: "active", head: "tip" }, { id: "unrelated", head: "unrelated" }]));
    const before = cy.nodes().map(node => [node.id(), { ...node.position() }]);
    cy.pan({ x: 25, y: 40 }); cy.zoom(1.3);
    const pan = { ...cy.pan() }, zoom = cy.zoom();
    for (const id of ["root", "first", "newer-fork", "left", "tip"]) {
      cy.elements().unselect(); cy.getElementById(m(id)).select();
      applyGraphVisibility(cy, model.visible("siblings", m(id)));
      for (const key of [m("earlier-fork"), m("earlier-tip"), "parent:earlier-fork", "parent:earlier-tip", "session:earlier", "head:earlier"]) {
        assert.equal(cy.getElementById(key).style("display"), "element", `${key} should remain visible after selecting ${id}`);
      }
      assert.equal(cy.getElementById(m("unrelated")).style("display"), "none");
      assert.equal(cy.getElementById("session:unrelated").style("display"), "none");
      assert(cy.getElementById(m(id)).selected());
      for (const [key, position] of before) assert.deepEqual(cy.getElementById(key).position(), position);
      assert.deepEqual(cy.pan(), pan); assert.equal(cy.zoom(), zoom);
    }
  } finally { cy.destroy(); }
});

test("native author filter defaults to ALL and keeps author IDs separate from ALL and ME", () => {
  const dom = new JSDOM("<div></div>");
  const changes = [], filter = new GraphFilter(dom.window.document, () => changes.push(filter.author.value));
  dom.window.document.body.append(filter.root);
  assert.equal(filter.select.value, "siblings");
  assert.equal(filter.author.closest("label").firstChild.textContent, "Author");
  assert.equal(filter.author.value, "all");
  assert.equal(filter.selectedAuthors([]), null);
  filter.updateAuthors(["bot", "human", "bot", "me", "all", undefined, ""]);
  assert.deepEqual([...filter.author.options].map(option => option.textContent), ["ALL", "ME", "all", "bot", "human", "me"]);
  filter.author.value = "me";
  filter.author.dispatchEvent(new dom.window.Event("change"));
  assert.deepEqual(filter.selectedAuthors(["user-fabio", "web-user-fabio"]), new Set(["user-fabio", "web-user-fabio"]));
  assert.deepEqual(filter.selectedAuthors([]), new Set(), "ME does not broaden to ALL before initialization");
  filter.author.value = "author:me";
  assert.deepEqual(filter.selectedAuthors(["user-fabio"]), new Set(["me"]));
  filter.author.value = "author:all";
  assert.deepEqual(filter.selectedAuthors([]), new Set(["all"]));
  filter.author.value = "author:human";
  filter.author.dispatchEvent(new dom.window.Event("change"));
  filter.updateAuthors(["new-bot", "bot"]);
  assert.equal(filter.author.value, "author:human", "a disappearing author never silently switches to ALL");
  assert.equal(filter.select.value, "siblings", "author filtering leaves the branch preference alone");
  const option = filter.author.selectedOptions[0];
  filter.updateAuthors(["bot", "new-bot"]);
  assert.equal(filter.author.selectedOptions[0], option, "unchanged options retain DOM identity");
  assert.deepEqual(changes, ["me", "author:human"]);
  dom.window.close();
});

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
test("optimistic removal patches renderer without removing confirmed branch, changing selection or viewport", () => {
  const cy = cytoscape({ headless: true });
  try {
    const model = new ConversationGraphModel();
    patchGraph(cy, model.reconcile([message("stored"), message("branch", "stored"), message("ghost", "stored")], []));
    const branch = cy.getElementById(m("branch"));
    const position = { ...branch.position() };
    branch.select(); cy.pan({ x: 33, y: 44 }); cy.zoom(1.3);
    const pan = { ...cy.pan() }, zoom = cy.zoom();
    patchGraph(cy, model.replaceInventory([message("stored"), message("branch", "stored")], []));
    assert(cy.getElementById(m("ghost")).empty());
    assert(cy.getElementById("parent:ghost").empty());
    assert.equal(cy.getElementById(m("branch")), branch);
    assert(branch.selected());
    assert.deepEqual(branch.position(), position);
    assert.deepEqual(cy.pan(), pan); assert.equal(cy.zoom(), zoom);
  } finally { cy.destroy(); }
});
