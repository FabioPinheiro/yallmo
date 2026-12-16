import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { JSDOM } from "jsdom";

const stylesheet = readFileSync(new URL("./style.css", import.meta.url), "utf8");

test("chat transcript uses compact vertical spacing without changing shared cards", () => {
  const dom = new JSDOM(`<!doctype html>
    <style>${stylesheet}</style>
    <section class="chat-main">
      <div class="messages"><article class="message message-user"></article></div>
    </section>
    <div class="messages"><article class="message"></article></div>
  `);
  try {
    const style = selector => dom.window.getComputedStyle(dom.window.document.querySelector(selector));
    const messages = style(".chat-main .messages");
    assert.equal(messages.gap, "0.5rem");
    assert.equal(messages.marginTop, "0.5rem");

    const card = style(".chat-main .message");
    assert.equal(card.paddingBlock, "0.5rem");
    assert.equal(card.paddingLeft, "1.1rem");
    assert.equal(card.paddingRight, "1.1rem");

    const sharedMessages = style("body > .messages");
    assert.equal(sharedMessages.gap, "1rem");
    assert.equal(sharedMessages.marginTop, "1.5rem");
    const sharedCard = style("body > .messages .message");
    assert.equal(sharedCard.padding, "1.1rem");
    assert.equal(sharedCard.paddingBlock, "");
  } finally {
    dom.window.close();
  }
});

test("debug identity stays compact and wraps long IDs in normal body flow", () => {
  const dom = new JSDOM(`<!doctype html><style>${stylesheet}</style>
    <article class="message"><div class="message-body">
      <div class="message-debug-identity"><code>Message ID: sha256:${"a".repeat(64)}</code><code>Parent: (root)</code></div>
    </div></article>`);
  try {
    const panel = dom.window.document.querySelector(".message-debug-identity");
    const style = dom.window.getComputedStyle(panel);
    assert(!["absolute", "fixed"].includes(style.position));
    const code = dom.window.getComputedStyle(panel.querySelector("code"));
    assert.equal(code.marginTop, "0px");
    assert.equal(code.overflowWrap, "anywhere");
    assert.equal(code.whiteSpace, "normal");
  } finally {
    dom.window.close();
  }
});

test("debug inference uses compact inline label/value pairs like identity", () => {
  const dom = new JSDOM(`<!doctype html><style>${stylesheet}</style>
    <article class="message"><div class="message-body">
      <div class="message-debug-identity"><code>Message ID: fixture</code></div>
      <div class="message-debug-inference"><strong>Inference details</strong>
        <dl><div><dt>Turn ID</dt><dd>${"a".repeat(100)}</dd></div>
          <div><dt>outputTokens</dt><dd>0</dd></div></dl>
      </div>
    </div></article>`);
  try {
    const style = selector => dom.window.getComputedStyle(dom.window.document.querySelector(selector));
    const identity = style(".message-debug-identity");
    const inference = style(".message-debug-inference");
    for (const property of ["marginTop", "fontSize", "color", "overflowWrap"]) {
      assert.equal(inference[property], identity[property]);
    }
    assert.equal(inference.overflowWrap, "anywhere");
    assert.equal(style(".message-debug-inference dl").marginTop, "0px");
    assert.match(style(".message-debug-inference dl").fontFamily, /monospace/);
    assert.notEqual(style(".message-debug-inference dl > div").display, "grid");
    for (const tag of ["dt", "dd"]) {
      const field = style(`.message-debug-inference ${tag}`);
      assert.equal(field.display, "inline");
      assert.equal(field.marginLeft, "0px");
      assert.equal(field.whiteSpace, "normal");
    }
  } finally {
    dom.window.close();
  }
});

test("routed page controls stack in the settings panel without a top-bar border", () => {
  const dom = new JSDOM(`<!doctype html><style>${stylesheet}</style>
    <aside class="settings-host"><div class="settings-drawer">
      <div class="settings-page-controls">
        <div class="conversation-header chat-heading"><div class="conversation-title"></div><button>Reload history</button></div>
        <div class="conversation-header graph-toolbar"><div class="graph-search"><input type="search"><ul class="graph-search-results"></ul></div>
          <div class="graph-filters"><label class="graph-filter"><select></select></label></div>
        </div>
      </div>
    </div></aside>`);
  try {
    const style = selector => dom.window.getComputedStyle(dom.window.document.querySelector(selector));
    for (const selector of [".chat-heading", ".graph-toolbar"]) {
      assert.equal(style(selector).flexDirection, "column");
      assert.equal(style(selector).alignItems, "stretch");
      assert.equal(style(selector).borderBottomWidth, "0px");
    }
    assert.equal(style(".graph-filter").flexDirection, "column");
    assert.equal(style(".graph-search").width, "100%");
    assert.equal(style(".graph-search-results").position, "static");
    assert.equal(style("button").minBlockSize, "44px");
  } finally {
    dom.window.close();
  }
});

test("session name sits above a single action row, followed by the settings separator", () => {
  const dom = new JSDOM(`<!doctype html><style>${stylesheet}</style>
    <div class="settings-page-controls"><div class="conversation-title-display has-actions">
      <h2>Session name</h2><div class="conversation-session-actions">
        <button>Edit</button><button>Reload</button><span class="conversation-archive"><button>Archive</button></span><button>Fork</button>
      </div>
    </div></div><hr class="settings-page-separator"><h2 class="settings-general-title">Controls &amp; settings</h2>`);
  try {
    const style = selector => dom.window.getComputedStyle(dom.window.document.querySelector(selector));
    assert.equal(style(".conversation-title-display").flexDirection, "column");
    assert.equal(style(".conversation-session-actions").display, "flex");
    assert.equal(style(".conversation-session-actions").flexWrap, "nowrap");
    assert.equal(style(".conversation-session-actions").overflowX, "auto");
    assert.equal(style(".conversation-archive").flexGrow, "0", "Archive must not push Fork away from the action group");
    assert.equal(style("button").whiteSpace, "nowrap");
    assert.equal(style("button").minBlockSize, "44px");
    assert.match(style(".settings-page-separator").borderBlockStart, /^1px solid /);
  } finally {
    dom.window.close();
  }
});

test("shared settings actions have no internal section borders and account keeps username casing", () => {
  const dom = new JSDOM(`<!doctype html><style>${stylesheet}</style>
    <section class="settings-section settings-actions"><span>Connected</span><button>Reconnect</button>
      <div class="server-restart"><button>Rebuild &amp; restart</button></div><button>DEBUG</button><button>Commands</button>
    </section><section class="settings-section"><h2>Account <span class="username">TestUser</span></h2></section>`);
  try {
    const style = selector => dom.window.getComputedStyle(dom.window.document.querySelector(selector));
    assert.equal(style(".settings-actions").display, "grid");
    assert.equal(style(".server-restart").display, "grid");
    assert.equal(style(".server-restart").borderTopStyle, "none");
    assert.equal(parseFloat(style(".server-restart").paddingTop), 0);
    assert.equal(style(".server-restart > button").inlineSize, "100%");
    assert.equal(style(".username").textTransform, "none");
    assert.equal(style(".username").overflowWrap, "anywhere");
  } finally {
    dom.window.close();
  }
});

test("session creation uses a bounded scrollable native modal and touch-sized actions", () => {
  const dom = new JSDOM(`<!doctype html><style>${stylesheet}</style>
    <dialog class="session-create-dialog"><form><label>Session title<input></label>
      <div class="session-create-actions"><button>Cancel</button><button>Create Session</button></div></form></dialog>`);
  try {
    const style = selector => dom.window.getComputedStyle(dom.window.document.querySelector(selector));
    assert.equal(style("dialog").display, "none", "closed native dialogs must not be forced visible");
    assert.equal(style("dialog").overflow, "auto");
    assert.equal(style("form").display, "grid");
    assert.equal(style(".session-create-actions").display, "flex");
    assert.equal(style("button").minBlockSize, "44px");
    assert.equal(style("input").minBlockSize, "44px");
  } finally {
    dom.window.close();
  }
});
