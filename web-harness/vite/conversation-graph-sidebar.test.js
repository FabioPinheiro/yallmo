import test from "node:test";
import assert from "node:assert/strict";
import { JSDOM } from "jsdom";
import { readFileSync } from "node:fs";
import { GraphSidebar } from "./conversation-graph-sidebar.js";

const message = id => ({ id: `message:${id}`, rawId: id, kind: "message", confirmed: true });

test("message sidebar opens on selection, mounts safe content and restores search focus on Escape", () => {
  const dom = new JSDOM("<input id='search'><div id='viewport'></div>");
  const document = dom.window.document, search = document.querySelector("input");
  let mounts = 0, unmounts = 0;
  const sidebar = new GraphSidebar(document.querySelector("div"), (node, body) => {
    mounts++;
    body.textContent = node.rawId;
    return () => { unmounts++; };
  }, () => search.focus());
  assert.equal(document.querySelector(".graph-info-toggle"), null);
  assert.equal(sidebar.panel.inert, true);
  sidebar.setOpen(true);
  assert.equal(sidebar.isOpen, false, "empty details cannot open without a selection");
  assert.equal(sidebar.body.textContent, "", "empty panel has no instructional label");
  sidebar.open(message("<script>"));
  assert.equal(sidebar.panel.inert, false);
  assert.equal(sidebar.panel.getAttribute("aria-hidden"), "false");
  assert.equal(sidebar.body.querySelector("script"), null);
  assert.equal(document.activeElement, sidebar.focusButton);
  sidebar.update(message("<script>"));
  assert.equal(mounts, 1, "identical live snapshots preserve the mounted body");
  sidebar.panel.dispatchEvent(new dom.window.KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
  assert.equal(sidebar.isOpen, false);
  assert.equal(sidebar.panel.inert, true);
  assert.equal(document.activeElement, search);
  sidebar.open(message("<script>"));
  assert.equal(mounts, 1, "reselecting the same node retains the mounted message");
  sidebar.open(message("other"));
  assert.equal(unmounts, 1);
  sidebar.clear();
  assert.equal(unmounts, 2);
  assert.equal(sidebar.node, null);
  assert.equal(sidebar.body.textContent, "", "clearing does not restore the removed label");
  sidebar.open(message("last"));
  sidebar.destroy();
  assert.equal(mounts, unmounts);
  assert.equal(document.querySelector(".graph-message-sidebar"), null);
  dom.window.close();
});

test("clearing selection restores focus before hiding focused details", () => {
  const dom = new JSDOM("<input id='search'><div></div>");
  const document = dom.window.document;
  const search = document.querySelector("input");
  const sidebar = new GraphSidebar(document.querySelector("div"), () => () => {}, () => search.focus());
  sidebar.open(message("selected"));
  assert.equal(document.activeElement, sidebar.focusButton);
  sidebar.clear();
  assert.equal(document.activeElement, search);
  assert.equal(sidebar.isOpen, false);
  sidebar.setOpen(true);
  assert.equal(sidebar.isOpen, false, "an empty panel cannot reopen programmatically");
  sidebar.destroy();
  dom.window.close();
});

test("Focus is the only header action and always targets the current message or session", () => {
  const dom = new JSDOM("<div></div>");
  const focused = [];
  const sidebar = new GraphSidebar(dom.window.document.querySelector("div"), () => () => {}, () => {}, () => () => {}, node => focused.push(node));
  assert.deepEqual([...sidebar.panel.querySelectorAll(".graph-info-actions button")].map(button => button.textContent), ["Focus"]);
  assert(sidebar.focusButton.disabled);
  const selected = message("selected");
  sidebar.open(selected);
  sidebar.focusButton.click();
  assert.deepEqual(focused, [selected]);
  assert.equal(sidebar.isOpen, true, "focusing must not close details");
  const session = { id: "session:main", rawId: "main", kind: "session", head: "old" };
  sidebar.open(session);
  const updated = { ...session, head: "latest" };
  sidebar.update(updated);
  sidebar.focusButton.click();
  assert.deepEqual(focused, [selected, updated], "live session changes must not leave the Focus callback on an old target");
  sidebar.clear();
  assert(sidebar.focusButton.disabled);
  sidebar.focusButton.click();
  assert.equal(focused.length, 2);
  sidebar.destroy();
  dom.window.close();
});

test("confirmation refreshes pending details and each sidebar has a unique controlled panel", () => {
  const dom = new JSDOM("<div></div><div></div>");
  let mounts = 0, unmounts = 0;
  const inspect = () => { mounts++; return () => { unmounts++; }; };
  const [a, b] = [...dom.window.document.querySelectorAll("div")].map(host => new GraphSidebar(host, inspect, () => {}));
  assert.notEqual(a.panel.id, b.panel.id);
  a.open({ ...message("pending"), confirmed: false });
  a.update(message("pending"));
  assert.equal(mounts, 2);
  assert.equal(unmounts, 1);
  assert.equal(a.isOpen, true);
  a.destroy(); b.destroy();
  assert.equal(mounts, unmounts);
  dom.window.close();
});


test("the docked sidebar is a sibling of the graph viewport and takes layout space only while open", () => {
  const stylesheet = readFileSync(new URL("./style.css", import.meta.url), "utf8");
  const dom = new JSDOM(`<style>${stylesheet}</style><div class="graph-stage"><div class="graph-viewport"></div></div>`);
  const stage = dom.window.document.querySelector(".graph-stage");
  const viewport = stage.querySelector(".graph-viewport");
  const sidebar = new GraphSidebar(stage, () => () => {}, () => {});
  const style = node => dom.window.getComputedStyle(node);
  assert.equal(sidebar.panel.parentElement, viewport.parentElement);
  assert(!viewport.contains(sidebar.panel));
  assert.equal(style(sidebar.panel).position, "relative");
  assert.equal(style(sidebar.panel).display, "none");
  sidebar.open(message("selected"));
  assert.equal(style(sidebar.panel).display, "flex");
  sidebar.close();
  assert.equal(style(sidebar.panel).display, "none");
  sidebar.destroy();
  dom.window.close();
});


function resizeHarness() {
  const dom = new JSDOM("<input id='search'><div></div>");
  const search = dom.window.document.querySelector("input");
  const viewport = dom.window.document.querySelector("div");
  let viewportWidth = 1000, resized, disconnected = false;
  Object.defineProperty(viewport, "clientWidth", { get: () => viewportWidth });
  dom.window.ResizeObserver = class {
    constructor(callback) { resized = callback; }
    observe(target) { assert.equal(target, viewport); }
    disconnect() { disconnected = true; }
  };
  let mounts = 0;
  const sidebar = new GraphSidebar(viewport, () => { mounts++; return () => {}; }, () => search.focus());
  const captured = new Set();
  sidebar.handle.setPointerCapture = id => captured.add(id);
  sidebar.handle.hasPointerCapture = id => captured.has(id);
  sidebar.handle.releasePointerCapture = id => captured.delete(id);
  const pointer = (type, x, id = 1, button = 0) => {
    const event = new dom.window.MouseEvent(type, { clientX: x, button, bubbles: true, cancelable: true });
    Object.defineProperty(event, "pointerId", { value: id });
    sidebar.handle.dispatchEvent(event);
  };
  const key = (key, shiftKey = false) => {
    const event = new dom.window.KeyboardEvent("keydown", { key, shiftKey, bubbles: true, cancelable: true });
    sidebar.handle.dispatchEvent(event);
    return event;
  };
  return { dom, sidebar, pointer, key, captured, search, mounts: () => mounts,
    viewport: width => { viewportWidth = width; resized(); },
    disconnected: () => disconnected };
}

test("resize handle supports keyboard resizing, bounds and retained width without remounting content", () => {
  const h = resizeHarness(), { sidebar } = h;
  sidebar.open(message("first"));
  assert.equal(sidebar.currentWidth, 560, "default is wider than the former 390px");
  assert.equal(sidebar.handle.getAttribute("role"), "separator");
  assert.equal(sidebar.handle.getAttribute("aria-controls"), sidebar.panel.id);
  assert.equal(sidebar.handle.getAttribute("aria-orientation"), "vertical");
  assert.equal(h.key("ArrowLeft").defaultPrevented, true);
  assert.equal(sidebar.currentWidth, 584);
  h.key("ArrowRight", true);
  assert.equal(sidebar.currentWidth, 504);
  assert.equal(sidebar.handle.getAttribute("aria-valuenow"), "504");
  assert.equal(sidebar.handle.getAttribute("aria-valuetext"), "504 pixels wide");
  sidebar.close(); sidebar.open(message("first"));
  assert.equal(sidebar.currentWidth, 504);
  assert.equal(h.mounts(), 1);
  h.key("Home"); h.key("ArrowRight");
  assert.equal(sidebar.currentWidth, 320);
  h.key("End"); h.key("ArrowLeft");
  assert.equal(sidebar.currentWidth, 760, "keep at least 240px for the desktop graph");
  assert.equal(sidebar.handle.getAttribute("aria-valuemax"), "760");
  assert.equal(h.key("Tab").defaultPrevented, false);
  h.key("Escape");
  assert.equal(sidebar.isOpen, false);
  assert.equal(h.dom.window.document.activeElement, h.search);
  sidebar.destroy();
  assert(h.disconnected());
  h.dom.window.close();
});

test("pointer resizing captures the active pointer, clamps width and ends cleanly on cancel/close/destroy", () => {
  const h = resizeHarness(), { sidebar } = h;
  sidebar.open(message("first"));
  h.pointer("pointerdown", 440, 1, 2);
  assert.equal(sidebar.drag, null, "ignore non-primary mouse buttons");
  h.pointer("pointerdown", 440);
  assert(h.captured.has(1));
  assert.equal(h.dom.window.document.activeElement, sidebar.handle);
  h.pointer("pointermove", 200, 2);
  assert.equal(sidebar.currentWidth, 560, "ignore unrelated pointers");
  h.pointer("pointermove", 200);
  assert.equal(sidebar.currentWidth, 760, "dragging left grows the panel without collapsing the graph");
  h.pointer("pointermove", -1000);
  assert.equal(sidebar.currentWidth, 760);
  h.pointer("pointermove", 2000);
  assert.equal(sidebar.currentWidth, 320);
  h.pointer("pointerup", 2000);
  assert.equal(sidebar.drag, null);
  assert.equal(h.captured.size, 0);
  assert(!sidebar.panel.classList.contains("is-resizing"));
  for (const type of ["pointercancel", "lostpointercapture"]) {
    h.pointer("pointerdown", 500);
    h.pointer(type, 500);
    assert.equal(sidebar.drag, null);
  }
  h.pointer("pointerdown", 500);
  sidebar.close();
  assert.equal(h.captured.size, 0);
  sidebar.open(message("first"));
  h.pointer("pointerdown", 500);
  sidebar.destroy();
  assert.equal(sidebar.drag, null);
  assert.equal(h.captured.size, 0);
  h.dom.window.close();
});

test("viewport changes keep the panel and accessible range within mobile bounds and restore the chosen desktop width", () => {
  const h = resizeHarness(), { sidebar } = h;
  sidebar.resizeTo(720);
  h.viewport(280);
  assert(sidebar.stage.classList.contains("is-stacked"));
  assert.equal(sidebar.currentWidth, 280);
  assert.equal(sidebar.handle.getAttribute("aria-valuemin"), "280");
  assert.equal(sidebar.handle.getAttribute("aria-valuemax"), "280");
  assert.equal(sidebar.panel.style.getPropertyValue("--graph-info-width"), "280px");
  h.key("ArrowLeft");
  assert.equal(sidebar.currentWidth, 280);
  h.viewport(1000);
  sidebar.resizeTo(720);
  h.viewport(358);
  assert.equal(sidebar.currentWidth, 358);
  h.viewport(1000);
  assert(!sidebar.stage.classList.contains("is-stacked"));
  assert.equal(sidebar.currentWidth, 720, "shrinking the viewport does not overwrite the preferred width");
  sidebar.destroy();
  assert(h.disconnected());
  h.dom.window.close();
});


test("sessions share the sidebar, keep reactive editors through live updates and retain one reply footer", () => {
  const dom = new JSDOM("<div></div>");
  const document = dom.window.document;
  let mounts = 0, unmounts = 0, replyMounts = 0, replyUnmounts = 0;
  const sidebar = new GraphSidebar(document.querySelector("div"), (node, body) => {
    mounts++;
    const input = document.createElement("input");
    input.value = node.rawId;
    body.append(input);
    return () => { unmounts++; };
  }, () => {}, host => {
    replyMounts++;
    const textarea = document.createElement("textarea");
    textarea.value = "Unsent reply";
    host.append(textarea);
    return () => { replyUnmounts++; };
  });
  const session = { id: "session:main", rawId: "main", kind: "session", head: "a", title: "Main" };
  sidebar.open(session);
  assert.equal(sidebar.heading.textContent, "Session information");
  const editor = sidebar.body.querySelector("input");
  editor.value = "Retained target";
  editor.focus();
  sidebar.update({ ...session, head: "b", title: "Renamed" });
  assert.equal(mounts, 1);
  assert.equal(document.activeElement, editor);
  assert.equal(editor.value, "Retained target");
  assert.equal(sidebar.node.head, "b");
  sidebar.open(message("child"));
  assert.equal(sidebar.heading.textContent, "Message information");
  assert.equal(unmounts, 1);
  assert.equal(sidebar.reply.querySelector("textarea").value, "Unsent reply");
  sidebar.clear();
  sidebar.open(session);
  assert.equal(replyMounts, 1, "selection changes do not remount the reply box");
  assert.equal(replyUnmounts, 0);
  sidebar.destroy();
  assert.equal(replyUnmounts, 1);
  assert.equal(mounts, unmounts);
  dom.window.close();
});
