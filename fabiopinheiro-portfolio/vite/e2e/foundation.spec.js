import { test, expect } from "@playwright/test";
import { createHash } from "node:crypto";

const prompt = "Hello from Fábio Pinheiro's CV website.";
const actor = "web-user-fabiopinheiro_portfolio";
const methods = ["turn.submit", "sessions.state", "messages.ancestors", "messages.read", "events.read"];
const hash = (value) => `sha256:${createHash("sha256").update(JSON.stringify(value)).digest("hex")}`;

// Synthetic sessions survive browser reloads; no live storage, user credentials or provider are accessed.
async function mockBackend(page, { loginStatus = 200, mode = "success", text, chunked = false, defaultAgentId = "portfolio-test-assistant" } = {}) {
  const logins = [], requests = [], sessions = new Map(), continuations = new Map();
  let sockets = 0, closed = 0, sequence = 0, authenticated = false;
  const connections = [], authUrls = [];
  await page.route("**/auth/session", route => {
    authUrls.push(route.request().url());
    return route.fulfill({ status: authenticated ? 200 : 401, json: authenticated ? { username: "fabiopinheiro_portfolio" } : {} });
  });
  const state = (id) => ({ id, agentIds: [actor, defaultAgentId], messageCount: sessions.get(id).length, head: sessions.get(id).at(-1)?.id });
  await page.route("**/auth/login", async (route) => {
    const request = route.request();
    authUrls.push(request.url());
    if (request.method() === "OPTIONS") return route.fulfill({status: 204, headers: {}});
    logins.push(request);
    if (mode === "login-timeout") return;
    authenticated = loginStatus === 200;
    await route.fulfill({ status: loginStatus, json: { username: "fabiopinheiro_portfolio" } });
  });
  await page.routeWebSocket("**/rpc", (ws) => {
    sockets++;
    connections.push(ws);
    expect(ws.url()).toBe(`${new URL(page.url()).origin.replace(/^http/, "ws")}/rpc`);
    ws.onClose(() => closed++);
    ws.onMessage((raw) => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const p = request.params;
      const reply = (result) => ws.send(JSON.stringify({ jsonrpc: "2.0", id: request.id, result }));
      const error = (code = -32603) => ws.send(JSON.stringify({ jsonrpc: "2.0", id: request.id, error: { code, message: "Synthetic rejection" } }));
      switch (request.method) {
        case "initialize":
          if (mode === "handshake-timeout") return;
          return reply({
          serverInstanceId: "synthetic-server",
          identity: { id: "fabiopinheiro_portfolio", role: "operator", agentIds: mode === "no-actor" ? [] : [actor] },
          methods, notifications: [], maxBlobChunkBytes: 16384,
          configuredAgentIds: mode === "no-catalog" ? undefined : ["unused-first-agent", defaultAgentId],
          defaultAgentId: mode === "no-default" ? undefined : mode === "unknown-default" ? "not-configured" : defaultAgentId,
        });
        case "sessions.state": return sessions.has(p.sessionId) ? reply(state(p.sessionId)) : error(-32004);
        case "turn.submit": {
          if (mode === "timeout") return;
          if (mode === "rpc-error") return error();
          if (mode === "wrong-id") return ws.send(JSON.stringify({ jsonrpc: "2.0", id: "other", result: {} }));
          if (mode === "conflict" && p.target.kind === "existing") return error(-32009);
          const id = p.target.kind === "new" ? p.target.name : p.target.sessionId;
          if (p.target.kind === "new") {
            expect(sessions.has(id)).toBe(false);
            expect(p.expectedHead).toBeUndefined();
            sessions.set(id, []);
          } else {
            expect(sessions.has(id)).toBe(true);
            expect(p.expectedHead).toBe(state(id).head);
          }
          expect(p.agentId).toBe(defaultAgentId);
          expect(p.actingAgentId).toBe(actor);
          const history = sessions.get(id);
          const make = (role, content, phase) => {
            const message = { id: hash(++sequence), agentId: role === "user" ? actor : defaultAgentId,
              parentId: history.at(-1)?.id, timestamp: "2026-01-01T00:00:00Z", role, content, phase, blobIds: [] };
            history.push(message);
          };
          make("user", p.task.prompt);
          if (mode === "skill-lookup") {
            make("assistant", "Internal lookup: reading the experience skill.", "Commentary");
            make("tool_call", JSON.stringify({name: "fabiopinheiro-portfolio-experiences", section: "README.md"}));
            make("tool_result", "Internal lookup: raw skill instructions and project notes.");
            make("context", "Internal lookup: background reference.");
            make("reasoning", "Internal lookup: reasoning summary.");
            make("system", "Internal lookup: system instructions.");
          }
          if (mode !== "turn-failed") make("assistant", text ?? `Reply: ${p.task.prompt}`, mode === "skill-lookup" ? "FinalAnswer" : undefined);
          if (mode === "disconnect") return ws.close({ code: 1011, reason: "Synthetic lost terminal reply" });
          const result = mode === "turn-failed"
            ? { status: "failed", acceptance: "accepted", session: state(id), error: { code: "synthetic", message: "Execution failed after saving input" } }
            : { status: "succeeded", session: state(id), result: { agentId: defaultAgentId, text: history.at(-1).content } };
          if (mode === "continuation") { continuations.set("terminal", JSON.stringify(result)); return reply({ continuation: "terminal" }); }
          return reply(result);
        }
        case "events.read": {
          const body = continuations.get(p.token);
          const offset = p.offset ?? 0, end = Math.min(offset + 80, body.length);
          return reply({ offset, text: body.slice(offset, end), total: body.length, eof: end === body.length });
        }
        case "messages.ancestors": {
          const history = [...sessions.values()].find((messages) => messages.some((m) => m.id === p.head));
          const end = history.findIndex((m) => m.id === p.head) + 1;
          const messages = history.slice(Math.max(0, end - (chunked ? 2 : 64)), end).map((m) => {
            const header = { ...m }; if (chunked) delete header.content; return header;
          });
          if (mode === "invalid-history") messages.at(-1).id = hash("wrong");
          return reply({ messages, next: messages[0].parentId });
        }
        case "messages.read": {
          const message = [...sessions.values()].flat().find((m) => m.id === p.id);
          const header = { ...message }; delete header.content;
          const offset = p.offset ?? 0, end = Math.min(offset + 7, message.content.length);
          return reply({ header, offset, text: message.content.slice(offset, end), total: message.content.length, eof: end === message.content.length });
        }
        default: throw new Error(`Unexpected RPC: ${request.method}`);
      }
    });
  });
  return {
    logins, requests, sessions, authUrls, sockets: () => sockets, closed: () => closed,
    setMode: value => { mode = value; },
    setLoginStatus: value => { loginStatus = value; },
    disconnect: () => connections.forEach(ws => ws.close({code: 1011, reason: "Synthetic idle disconnect"})),
  };
}

async function send(page, text = prompt) {
  await expect(page.getByRole("textbox", { name: "Message", exact: true })).toBeEnabled();
  await page.getByRole("textbox", { name: "Message", exact: true }).fill(text);
  await page.getByRole("button", { name: "Send", exact: true }).click();
}

test("creates one conversation, chains later turns and restores it after reload", async ({ page }) => {
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("console", (message) => {
    // An unauthenticated cookie probe intentionally returns 401 before the first login.
    if (message.type() === "error" && !(message.location().url.endsWith("/auth/session") && message.text().includes("401"))) errors.push(message.text());
  });
  const text = `Reply: ${prompt}\n<img src=x onerror=alert(1)>`;
  const recipient = "dynamic-portfolio-recipient";
  const backend = await mockBackend(page, { text, chunked: true, defaultAgentId: recipient });
  await page.goto("/");
  await expect(page.getByRole("textbox", { name: "Message", exact: true })).toBeEnabled();
  expect(backend.logins).toHaveLength(1);
  expect(backend.sessions.size).toBe(0);
  expect(backend.authUrls.every(url => new URL(url).origin === new URL(page.url()).origin)).toBe(true);
  await expect(page.locator(".page-footnote")).toHaveText("You’re chatting with an AI assistant about Fábio’s work. Ask for clarification whenever you need it.");
  await expect(page.locator("body")).not.toContainText(/\b(draft|preview)\b/i);
  await expect(page.locator(".draft-badge, .preview-notice")).toHaveCount(0);
  await page.getByRole("button", { name: /What have you built/ }).click();
  await expect(page.getByRole("textbox", { name: "Message", exact: true })).toHaveValue("What have you built?");
  await expect(page.getByRole("textbox", { name: "Message", exact: true })).toBeFocused();
  expect(backend.logins).toHaveLength(1);
  expect(backend.requests.map(r => r.method)).toEqual(["initialize"]);
  await send(page);
  const log = page.getByRole("log", { name: "Conversation history" });
  await expect(log.locator(".message p")).toHaveText([prompt, text]);
  await expect(log.locator(".author").last()).toHaveText(recipient);
  const url = page.url();
  expect(url).toContain("#conversation=portfolio-");
  const first = await log.locator(".message").first().elementHandle();
  await page.getByRole("textbox").fill("Second message");
  await page.getByRole("textbox").press("Enter");
  await expect(log.locator(".message p")).toHaveText([prompt, text, "Second message", text]);
  expect(await first.evaluate(el => el.isConnected)).toBe(true);
  expect(backend.sockets()).toBe(1);
  expect(backend.closed()).toBe(0);
  const turns = backend.requests.filter(r => r.method === "turn.submit");
  expect(turns).toHaveLength(2);
  expect(turns[0].params.target.kind).toBe("new");
  const id = turns[0].params.target.name;
  expect(turns[1].params.target).toEqual({ kind: "existing", sessionId: id });
  const saved = backend.sessions.get(id);
  expect(saved[0].parentId).toBeUndefined();
  expect(saved[2].parentId).toBe(saved[1].id);
  expect(turns[1].params.expectedHead).toBe(saved[1].id);
  await page.reload();
  await expect(page.getByRole("status")).toHaveText("Conversation restored. Continue the conversation.");
  await expect(log.locator(".message p")).toHaveText([prompt, text, "Second message", text]);
  expect(page.url()).toBe(url);
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(2);
  await send(page, "Third message");
  await expect(log.locator(".message p")).toHaveCount(6);
  expect(backend.sessions.size).toBe(1);
  expect(backend.logins).toHaveLength(1); // Cookie reused for later turns and reload.
  expect(backend.requests.some(r => r.method === "agents.invoke")).toBe(false);
  expect(backend.logins[0].postDataJSON()).toEqual({ username: "fabiopinheiro_portfolio", password: "nopassword" });
  expect(backend.logins[0].headers()["x-yallmo-csrf"]).toBe("1");
  expect(backend.requests[0].params).toEqual({ clientName: "fabiopinheiro-portfolio" });
  await expect(page.locator("img")).toHaveCount(0);
  await expect(page).toHaveTitle("Fábio Pinheiro · Portfolio");
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  const layout = await page.getByRole("main").boundingBox(), viewport = page.viewportSize();
  const column = await page.locator(".chat-column").boundingBox();
  expect(Math.abs(layout.x - column.x)).toBeLessThan(1);
  expect(Math.abs(layout.width - column.width)).toBeLessThan(1);
  if (viewport.width >= 960) {
    const profile = await page.getByRole("complementary").boundingBox();
    expect(layout.width).toBeGreaterThan(profile.width);
  } else {
    expect(Math.abs(layout.x + layout.width / 2 - viewport.width / 2)).toBeLessThan(1);
  }
  await page.getByRole("link", { name: "Skip to message" }).focus();
  await page.getByRole("link", { name: "Skip to message" }).press("Enter");
  await expect(page.getByRole("textbox", { name: "Message", exact: true })).toBeFocused();
  expect(page.url()).toBe(url);
  expect(errors).toEqual([]);
});

test("skill lookups stay in saved context, not visitor chat bubbles, including after reload", async ({ page }) => {
  const text = "Yallmo is Fábio's latest public project. What would you like to know about it?";
  const backend = await mockBackend(page, {mode: "skill-lookup", text, chunked: true});
  await page.goto("/");
  await send(page, "What is Yallmo?");
  const log = page.getByRole("log", {name: "Conversation history"});
  await expect(log.locator(".message p")).toHaveText(["What is Yallmo?", text]);
  await expect(log).not.toContainText("Internal lookup:");
  await expect(log).not.toContainText("fabiopinheiro-portfolio-experiences");
  const id = backend.requests.find(r => r.method === "turn.submit").params.target.name;
  expect(backend.sessions.get(id)).toHaveLength(8);
  expect(backend.sessions.get(id).some(message => message.role === "tool_result")).toBe(true);
  const firstHead = backend.sessions.get(id).at(-1).id;
  await page.reload();
  await expect(page.getByRole("status")).toHaveText("Conversation restored. Continue the conversation.");
  await expect(log.locator(".message p")).toHaveText(["What is Yallmo?", text]);
  await expect(log).not.toContainText("Internal lookup:");
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(1);
  await send(page, "Tell me about its architecture.");
  await expect(log.locator(".message p")).toHaveText(["What is Yallmo?", text, "Tell me about its architecture.", text]);
  const turns = backend.requests.filter(r => r.method === "turn.submit");
  expect(turns[1].params.expectedHead).toBe(firstHead);
  expect(backend.sessions.get(id)).toHaveLength(16);
  await expect(log).not.toContainText("Internal lookup:");
});

test("blank messages never submit or create a session", async ({ page }) => {
  const backend = await mockBackend(page);
  await page.goto("/"); await send(page, "   ");
  await expect(page.getByRole("status")).toHaveText("Write a message before sending.");
  expect(backend.logins).toHaveLength(1);
  expect(backend.requests.map(r => r.method)).toEqual(["initialize"]);
  expect(backend.sessions.size).toBe(0);
  expect(page.url()).not.toContain("#conversation");
});

test("long conversations keep their earlier history and scroll", async ({ page }) => {
  await mockBackend(page);
  await page.goto("/");
  for (let i = 0; i < 6; i++) {
    await send(page, `${i} ${"word".repeat(150)}`);
    await expect(page.getByRole("status")).toHaveText("Assistant replied.");
  }
  await expect(page.locator(".message")).toHaveCount(12);
  expect(await page.getByRole("log").evaluate(el => el.scrollHeight > el.clientHeight && el.scrollTop > 0 && el.scrollWidth <= el.clientWidth)).toBe(true);
});

test("lost reply restores saved turns without replaying on reload", async ({ page }) => {
  const backend = await mockBackend(page, { mode: "disconnect" });
  await page.goto("/"); await send(page);
  await expect(page.getByRole("status")).toContainText("closed before completion");
  await expect(page.getByRole("textbox")).toBeDisabled();
  await expect(page.getByRole("button", {name: "Retry connection"})).toBeEnabled();
  await page.reload();
  await expect(page.getByRole("status")).toContainText("Conversation restored");
  await expect(page.locator(".message p")).toHaveText([prompt, `Reply: ${prompt}`]);
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(1);
});

test("head conflict pauses sends and reload reconciles saved history", async ({ page }) => {
  const backend = await mockBackend(page, { mode: "conflict" });
  await page.goto("/"); await send(page);
  await expect(page.getByRole("status")).toHaveText("Assistant replied.");
  await send(page, "Conflicting message");
  await expect(page.getByRole("status")).toContainText("RPC request rejected");
  await expect(page.getByRole("textbox")).toBeDisabled();
  await expect(page.getByRole("button", {name: "Retry connection"})).toBeEnabled();
  await page.reload();
  await expect(page.getByRole("status")).toContainText("Conversation restored");
  await expect(page.locator(".message p")).toHaveText([prompt, `Reply: ${prompt}`]);
  expect(backend.sessions.size).toBe(1);
});

for (const mode of ["continuation", "turn-failed"]) {
  test(`${mode} retains the allocated session and actual saved messages`, async ({ page }) => {
    const backend = await mockBackend(page, { mode });
    await page.goto("/"); await send(page);
    await expect(page.getByRole("status")).toContainText(mode === "turn-failed" ? "Turn failed" : "Assistant replied");
    await expect(page.locator(".message p")).toHaveText(mode === "turn-failed" ? [prompt] : [prompt, `Reply: ${prompt}`]);
    await expect(page.getByRole("button", { name: "Send", exact: true })).toBeEnabled();
    expect(backend.sessions.size).toBe(1);
  });
}

for (const [mode, error] of [
  ["no-actor", /website actor/], ["no-default", /defaultAgentId/],
  ["unknown-default", /defaultAgentId/], ["no-catalog", /defaultAgentId/],
  ["rpc-error", /RPC request rejected/], ["wrong-id", /uncorrelated RPC response/],
  ["invalid-history", /Invalid or oversized conversation ancestry/],
]) {
  test(`${mode} pauses sending without replay`, async ({ page }) => {
    const backend = await mockBackend(page, { mode });
    await page.goto("/");
    if (["no-actor", "no-default", "unknown-default", "no-catalog"].includes(mode)) {
      await expect(page.locator("#connection-status")).toHaveText("Backend https://yallmo.fabiopinheiro.com not connected.");
    } else {
      await send(page);
      await expect(page.getByRole("status")).toContainText(error);
    }
    await expect(page.getByRole("textbox")).toBeDisabled();
    await expect(page.getByRole("button", {name: "Retry connection"})).toBeEnabled();
    expect(backend.requests.filter(r => r.method === "turn.submit").length).toBeLessThanOrEqual(1);
  });
}

test("rejected login never opens RPC", async ({ page }) => {
  const backend = await mockBackend(page, { loginStatus: 401 });
  await page.goto("/");
  await expect(page.locator("#connection-status")).toHaveText("Backend https://yallmo.fabiopinheiro.com not connected.");
  await expect(page.getByRole("textbox")).toHaveAttribute("placeholder", "Backend https://yallmo.fabiopinheiro.com not connected.");
  await expect(page.locator("#chat-status")).toBeEmpty();
  await expect(page.locator(".connection-info")).toHaveCount(0);
  await expect(page.getByRole("button", {name: "Retry connection"})).toBeEnabled();
  await expect(page.getByRole("button", {name: "Send", exact: true})).toHaveCount(0);
  await expect(page.getByRole("textbox")).toBeDisabled();
  expect(backend.sockets()).toBe(0);
});

for (const mode of ["timeout"]) {
  test(`${mode} preserves draft and never retries`, async ({ page }) => {
    await page.clock.install();
    const backend = await mockBackend(page, { mode });
    await page.goto("/"); await send(page);
    await expect.poll(() => mode === "timeout" ? backend.requests.filter(r => r.method === "turn.submit").length : backend.logins.length).toBe(1);
    await page.getByRole("textbox").fill("Next draft");
    await page.getByRole("textbox").press("Enter");
    await page.clock.fastForward(30001);
    await expect(page.getByRole("status")).toContainText("timed out");
    await expect(page.getByRole("textbox")).toHaveValue("Next draft");
    await expect(page.getByRole("textbox")).toBeDisabled();
    await expect(page.getByRole("button", {name: "Retry connection"})).toBeEnabled();
    expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(mode === "timeout" ? 1 : 0);
  });
}

test("unknown session URL never silently creates a replacement", async ({ page }) => {
  const backend = await mockBackend(page);
  await page.goto("/#conversation=missing");
  await expect(page.getByRole("status")).toContainText("RPC request rejected");
  await expect(page.getByRole("textbox")).toBeDisabled();
  await expect(page.getByRole("button", {name: "Retry connection"})).toBeEnabled();
  expect(backend.sessions.size).toBe(0);
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(0);
});

for (const mode of ["login-timeout", "handshake-timeout"]) {
  test(`${mode} locks the composer until an explicit retry`, async ({ page }) => {
    await page.clock.install();
    const backend = await mockBackend(page, { mode });
    await page.goto("/");
    await expect.poll(() => mode === "login-timeout" ? backend.logins.length : backend.requests.length).toBe(1);
    await expect(page.getByRole("textbox")).toBeDisabled();
    await expect(page.locator("#connection-action")).toBeDisabled();
    await expect(page.getByRole("button", {name: /What have you built/})).toBeDisabled();
    await page.clock.fastForward(15001);
    await expect(page.locator("#connection-status")).toHaveText("Backend https://yallmo.fabiopinheiro.com not connected.");
    await expect(page.getByRole("button", {name: "Retry connection"})).toBeVisible();
    await page.clock.fastForward(60000);
    expect(backend.logins).toHaveLength(1);
    expect(backend.sessions.size).toBe(0);
    expect(backend.requests.some(r => r.method === "turn.submit")).toBe(false);
  });
}

test("explicit retry can recover a failed initial login without submitting", async ({ page }) => {
  const backend = await mockBackend(page, {loginStatus: 503});
  await page.goto("/");
  await expect(page.locator("#connection-status")).toHaveText("Backend https://yallmo.fabiopinheiro.com not connected.");
  await expect(page.getByRole("button", {name: "Retry connection"})).toBeVisible();
  await expect(page.getByRole("textbox")).toBeDisabled();
  backend.setLoginStatus(200);
  await page.getByRole("button", {name: "Retry connection"}).click();
  await expect(page.getByRole("textbox")).toBeEnabled();
  expect(backend.requests.map(r => r.method)).toEqual(["initialize"]);
  expect(backend.sessions.size).toBe(0);
  expect(page.url()).not.toContain("#conversation");
});

test("idle socket loss locks the composer and keeps the unsent draft", async ({ page }) => {
  const backend = await mockBackend(page);
  await page.goto("/");
  await expect(page.getByRole("textbox")).toBeEnabled();
  await page.getByRole("textbox").fill("Keep this unsent draft");
  backend.disconnect();
  await expect(page.getByRole("textbox")).toBeDisabled();
  await expect(page.getByRole("textbox")).toHaveValue("Keep this unsent draft");
  await expect(page.getByRole("button", {name: "Retry connection"})).toBeEnabled();
  await expect(page.locator("#connection-status")).toHaveText("Backend https://yallmo.fabiopinheiro.com not connected.");
  await page.getByRole("button", {name: "Retry connection"}).click();
  await expect(page.getByRole("textbox")).toBeEnabled();
  await expect(page.getByRole("textbox")).toHaveValue("Keep this unsent draft");
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(0);
  expect(backend.sessions.size).toBe(0);
  expect(backend.sockets()).toBe(2);
});

test("browser offline locks messaging without losing the draft", async ({ page }) => {
  const backend = await mockBackend(page);
  await page.goto("/");
  await expect(page.getByRole("textbox")).toBeEnabled();
  await page.getByRole("textbox").fill("Still here");
  await page.evaluate(() => window.dispatchEvent(new Event("offline")));
  await expect(page.getByRole("textbox")).toBeDisabled();
  await expect(page.getByRole("textbox")).toHaveValue("Still here");
  await expect(page.locator("#connection-status")).toHaveText("Backend https://yallmo.fabiopinheiro.com not connected.");
  expect(backend.sessions.size).toBe(0);
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(0);
});

test("explicit reconnect reconciles a lost reply without replaying the prompt", async ({ page }) => {
  const backend = await mockBackend(page, {mode: "disconnect"});
  await page.goto("/");
  await send(page);
  await expect(page.getByRole("textbox")).toBeDisabled();
  await expect(page.locator(".message p")).toHaveText([prompt]);
  const url = page.url();
  backend.setMode("success");
  await page.getByRole("button", {name: "Retry connection"}).click();
  await expect(page.getByRole("status")).toHaveText("Conversation restored. Continue the conversation.");
  await expect(page.locator(".message p")).toHaveText([prompt, `Reply: ${prompt}`]);
  await expect(page.getByRole("textbox")).toBeEnabled();
  expect(page.url()).toBe(url);
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(1);
  expect(backend.sessions.size).toBe(1);
});

test("development proxy rejects foreign HTTP origins before contacting the backend", async ({ request }) => {
  const response = await request.post("/auth/login", {
    headers: {Origin: "https://untrusted.example", "X-Yallmo-CSRF": "1"},
    data: {username: "synthetic", password: "synthetic"},
  });
  expect(response.status()).toBe(403);
  expect(await response.text()).toBe("Forbidden origin");
  expect(response.headers()["access-control-allow-origin"]).toBeUndefined();
});

test.describe("JavaScript-disabled page", () => {
  test.use({ javaScriptEnabled: false });
  test("explains its current limitation", async ({ page }) => {
    await page.goto("/");
    await expect(page.locator("noscript")).toBeVisible();
    expect(await page.locator("noscript").textContent()).toBe("Enable JavaScript to use this conversational portfolio.");
  });
});
