import { test } from "node:test";
import assert from "node:assert/strict";
import { allowedOrigin, backendOrigin, backendProxy, backendRequestGuard } from "../backend-proxy.js";

const request = (origin = "http://localhost:15173", method = "POST", extra = {}) => ({
  method, url: "/auth/login",
  headers: {host: "localhost:15173", origin, ...extra},
});
const response = () => ({status: null, body: "", writableEnded: false, writeHead(status, headers) { this.status = status; this.headers = headers; }, end(body) { this.body = body; this.writableEnded = true; }});
const configuredProxy = websocket => ({options: backendProxy(websocket)});

test("the only upstream is the requested HTTPS domain, with TLS and cookie flags preserved", () => {
  for (const ws of [false, true]) {
    const {options} = configuredProxy(ws);
    assert.equal(options.target, "https://yallmo.fabiopinheiro.com");
    assert.equal(options.secure, true);
    assert.equal(options.changeOrigin, true);
    assert.equal(options.rewriteWsOrigin, false);
    assert.equal(options.ws, ws);
    assert.equal(options.cookieDomainRewrite, undefined);
    assert.equal(options.cookiePathRewrite, undefined);
    assert.deepEqual(options.headers, {Origin: backendOrigin});
    if (ws) assert.equal(options.proxyTimeout, undefined);
  }
});

test("exact same origins including mapped ports, HTTPS and IPv6 are accepted", () => {
  assert.equal(allowedOrigin(request()), true);
  assert.equal(allowedOrigin(request("https://localhost:15173")), true);
  assert.equal(allowedOrigin(request("http://[::1]:5173", "POST", {host: "[::1]:5173"})), true);
  assert.equal(allowedOrigin(request("https://example.test", "POST", {host: "example.test:443"})), true);
});

test("opaque, foreign, spoofed, malformed and missing privileged origins are rejected", () => {
  for (const origin of [undefined, "null", "https://evil.example", "http://localhost:15174", "http://localhost:15173.evil.example", "http://localhost:15173/path", "http://user@localhost:15173", ["http://localhost:15173"]]) {
    const incoming = request();
    incoming.headers.origin = origin;
    assert.equal(allowedOrigin(incoming), false, String(origin));
  }
  assert.equal(allowedOrigin(request(undefined, "POST", {host: "evil@example.test"})), false);
  assert.equal(allowedOrigin(request("http://localhost:15173", "POST", {"sec-fetch-site": "cross-site"})), false);
});

test("only safe reads may omit Origin; WebSocket upgrades always require it", () => {
  const incoming = request();
  delete incoming.headers.origin;
  incoming.method = "GET";
  assert.equal(allowedOrigin(incoming), true);
  assert.equal(allowedOrigin(incoming, true), false);
});

test("HTTP guard rejects foreign requests before proxying, without exposing CORS permission", () => {
  const out = response();
  let forwarded = false;
  backendRequestGuard(request("https://evil.example"), out, () => { forwarded = true; });
  assert.equal(forwarded, false);
  assert.equal(out.status, 403);
  assert.equal(out.body, "Forbidden origin");
  assert.equal(out.headers["Access-Control-Allow-Origin"], undefined);
  const asset = request("https://evil.example");
  asset.url = "/style.css";
  backendRequestGuard(asset, response(), () => { forwarded = true; });
  assert.equal(forwarded, true);
});

test("HTTP admission runs before proxy construction, retaining CSRF and cookie headers", () => {
  const {options} = configuredProxy(false);
  const incoming = request(undefined, "POST", {cookie: "yallmo-session=synthetic", "x-yallmo-csrf": "1"});
  assert.equal(options.bypass(incoming, response()), undefined);
  assert.deepEqual(options.headers, {Origin: backendOrigin});
  assert.equal(incoming.headers.cookie, "yallmo-session=synthetic");
  assert.equal(incoming.headers["x-yallmo-csrf"], "1");
  const out = response();
  assert.equal(options.bypass(request("https://evil.example"), out), "/auth/login");
  assert.equal(out.status, 403);
  assert.equal(out.writableEnded, true);
});

test("WebSocket admission rejects hostile/missing origins before any upstream connection", () => {
  const {options} = configuredProxy(true);
  assert.equal(options.bypass(request(), undefined), undefined);
  for (const origin of [undefined, "null", "https://evil.example"]) {
    const incoming = request();
    incoming.url = "/rpc";
    incoming.headers.origin = origin;
    incoming.method = "GET";
    let rejection = "";
    incoming.socket = {end(text) { rejection = text; }};
    assert.equal(options.bypass(incoming, undefined), "/rpc");
    assert.match(rejection, /^HTTP\/1\.1 403 Forbidden/);
    assert.equal(options.configure, undefined); // No unsafe late setHeader hook.
  }
});
