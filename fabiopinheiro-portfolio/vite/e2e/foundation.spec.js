import { test, expect } from "@playwright/test";
import { createHash } from "node:crypto";

const prompt = "Hello from Fábio Pinheiro's CV website.";
const actor = "web-user-fabiopinheiro_portfolio";
const methods = ["turn.submit", "sessions.state", "messages.ancestors", "messages.read", "events.read"];
const hash = (value) => `sha256:${createHash("sha256").update(JSON.stringify(value)).digest("hex")}`;

// Synthetic sessions survive browser reloads; no live storage, user credentials or provider are accessed.
async function mockBackend(page, { loginStatus = 200, mode = "success", text, chunked = false } = {}) {
  const logins = [], requests = [], sessions = new Map(), continuations = new Map();
  let sockets = 0, closed = 0, sequence = 0, authenticated = false;
  await page.route("**/auth/session", route => route.fulfill({ status: authenticated ? 200 : 401, json: authenticated ? { username: "fabiopinheiro_portfolio" } : {} }));
  const state = (id) => ({ id, agentIds: [actor, "Echo"], messageCount: sessions.get(id).length, head: sessions.get(id).at(-1)?.id });
  await page.route("**/auth/login", async (route) => {
    logins.push(route.request());
    if (mode === "login-timeout") return;
    authenticated = loginStatus === 200;
    await route.fulfill({ status: loginStatus, json: { username: "fabiopinheiro_portfolio" } });
  });
  await page.routeWebSocket("**/rpc", (ws) => {
    sockets++;
    ws.onClose(() => closed++);
    ws.onMessage((raw) => {
      const request = JSON.parse(String(raw));
      requests.push(request);
      const p = request.params;
      const reply = (result) => ws.send(JSON.stringify({ jsonrpc: "2.0", id: request.id, result }));
      const error = (code = -32603) => ws.send(JSON.stringify({ jsonrpc: "2.0", id: request.id, error: { code, message: "Synthetic rejection" } }));
      switch (request.method) {
        case "initialize": return reply({
          serverInstanceId: "synthetic-server",
          identity: { id: "fabiopinheiro_portfolio", role: "operator", agentIds: mode === "no-actor" ? [] : [actor] },
          methods, notifications: [], maxBlobChunkBytes: 16384,
          configuredAgentIds: [mode === "no-echo" ? "Other" : "Echo"],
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
          expect(p.agentId).toBe("Echo");
          expect(p.actingAgentId).toBe(actor);
          const history = sessions.get(id);
          const make = (role, content) => {
            const message = { id: hash(++sequence), agentId: role === "user" ? actor : "Echo",
              parentId: history.at(-1)?.id, timestamp: "2026-01-01T00:00:00Z", role, content, blobIds: [] };
            history.push(message);
          };
          make("user", p.task.prompt);
          if (mode !== "turn-failed") make("assistant", text ?? `ECHO: ${p.task.prompt}`);
          if (mode === "disconnect") return ws.close({ code: 1011, reason: "Synthetic lost terminal reply" });
          const result = mode === "turn-failed"
            ? { status: "failed", acceptance: "accepted", session: state(id), error: { code: "synthetic", message: "Execution failed after saving input" } }
            : { status: "succeeded", session: state(id), result: { agentId: "Echo", text: history.at(-1).content } };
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
  return { logins, requests, sessions, sockets: () => sockets, closed: () => closed };
}

async function send(page, text = prompt) {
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
  const text = `ECHO: ${prompt}\n<img src=x onerror=alert(1)>`;
  const backend = await mockBackend(page, { text, chunked: true });
  await page.goto("/");
  expect(backend.logins).toHaveLength(0);
  await send(page);
  const log = page.getByRole("log", { name: "Conversation history" });
  await expect(log.locator(".message p")).toHaveText([prompt, text]);
  const url = page.url();
  expect(url).toContain("#conversation=portfolio-");
  const first = await log.locator(".message").first().elementHandle();
  await page.getByRole("textbox").fill("Second message");
  await page.getByRole("textbox").press("Enter");
  await expect(log.locator(".message p")).toHaveText([prompt, text, "Second message", text]);
  expect(await first.evaluate(el => el.isConnected)).toBe(true);
  await expect.poll(backend.closed).toBe(2);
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
  await expect(page.getByRole("status")).toHaveText("Conversation restored. Continue with Echo.");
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
  expect(Math.abs(layout.x + layout.width / 2 - viewport.width / 2)).toBeLessThan(1);
  if (viewport.width >= 960) expect(Math.abs(layout.width - viewport.width / 3)).toBeLessThan(1);
  expect(errors).toEqual([]);
});

test("blank messages never contact the backend", async ({ page }) => {
  const backend = await mockBackend(page);
  await page.goto("/"); await send(page, "   ");
  await expect(page.getByRole("status")).toHaveText("Write a message before sending.");
  expect(backend.logins).toHaveLength(0);
  expect(page.url()).not.toContain("#conversation");
});

test("long conversations keep their earlier history and scroll", async ({ page }) => {
  await mockBackend(page);
  await page.goto("/");
  for (let i = 0; i < 6; i++) {
    await send(page, `${i} ${"word".repeat(150)}`);
    await expect(page.getByRole("status")).toHaveText("Echo replied.");
  }
  await expect(page.locator(".message")).toHaveCount(12);
  expect(await page.getByRole("log").evaluate(el => el.scrollHeight > el.clientHeight && el.scrollTop > 0 && el.scrollWidth <= el.clientWidth)).toBe(true);
});

test("lost reply restores saved turns without replaying on reload", async ({ page }) => {
  const backend = await mockBackend(page, { mode: "disconnect" });
  await page.goto("/"); await send(page);
  await expect(page.getByRole("status")).toContainText("closed before completion");
  await expect(page.getByRole("button", { name: "Send", exact: true })).toBeDisabled();
  await page.reload();
  await expect(page.getByRole("status")).toContainText("Conversation restored");
  await expect(page.locator(".message p")).toHaveText([prompt, `ECHO: ${prompt}`]);
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(1);
});

test("head conflict pauses sends and reload reconciles saved history", async ({ page }) => {
  const backend = await mockBackend(page, { mode: "conflict" });
  await page.goto("/"); await send(page);
  await expect(page.getByRole("status")).toHaveText("Echo replied.");
  await send(page, "Conflicting message");
  await expect(page.getByRole("status")).toContainText("RPC request rejected");
  await expect(page.getByRole("button", { name: "Send", exact: true })).toBeDisabled();
  await page.reload();
  await expect(page.getByRole("status")).toContainText("Conversation restored");
  await expect(page.locator(".message p")).toHaveText([prompt, `ECHO: ${prompt}`]);
  expect(backend.sessions.size).toBe(1);
});

for (const mode of ["continuation", "turn-failed"]) {
  test(`${mode} retains the allocated session and actual saved messages`, async ({ page }) => {
    const backend = await mockBackend(page, { mode });
    await page.goto("/"); await send(page);
    await expect(page.getByRole("status")).toContainText(mode === "turn-failed" ? "Turn failed" : "Echo replied");
    await expect(page.locator(".message p")).toHaveText(mode === "turn-failed" ? [prompt] : [prompt, `ECHO: ${prompt}`]);
    await expect(page.getByRole("button", { name: "Send", exact: true })).toBeEnabled();
    expect(backend.sessions.size).toBe(1);
  });
}

for (const [mode, error] of [
  ["no-actor", /website actor/], ["no-echo", /provide Echo/],
  ["rpc-error", /RPC request rejected/], ["wrong-id", /uncorrelated RPC response/],
  ["invalid-history", /Invalid or oversized conversation ancestry/],
]) {
  test(`${mode} pauses sending without replay`, async ({ page }) => {
    const backend = await mockBackend(page, { mode });
    await page.goto("/"); await send(page);
    await expect(page.getByRole("status")).toContainText(error);
    await expect(page.getByRole("button", { name: "Send", exact: true })).toBeDisabled();
    expect(backend.requests.filter(r => r.method === "turn.submit").length).toBeLessThanOrEqual(1);
  });
}

test("rejected login never opens RPC", async ({ page }) => {
  const backend = await mockBackend(page, { loginStatus: 401 });
  await page.goto("/"); await send(page);
  await expect(page.getByRole("status")).toContainText("Sign in failed");
  expect(backend.sockets()).toBe(0);
});

for (const mode of ["timeout", "login-timeout"]) {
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
    await expect(page.getByRole("button", { name: "Send", exact: true })).toBeDisabled();
    expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(mode === "timeout" ? 1 : 0);
  });
}

test("unknown session URL never silently creates a replacement", async ({ page }) => {
  const backend = await mockBackend(page);
  await page.goto("/#conversation=missing");
  await expect(page.getByRole("status")).toContainText("RPC request rejected");
  await expect(page.getByRole("button", { name: "Send", exact: true })).toBeDisabled();
  expect(backend.sessions.size).toBe(0);
  expect(backend.requests.filter(r => r.method === "turn.submit")).toHaveLength(0);
});

test.describe("JavaScript-disabled preview", () => {
  test.use({ javaScriptEnabled: false });
  test("explains its current limitation", async ({ page }) => {
    await page.goto("/");
    await expect(page.locator("noscript")).toBeVisible();
    expect(await page.locator("noscript").textContent()).toContain("This website preview requires JavaScript.");
  });
});
