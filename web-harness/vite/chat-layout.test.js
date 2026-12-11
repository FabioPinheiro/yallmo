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
